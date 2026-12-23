package dev.aikido.agent.wrappers.sidequest;

import dev.aikido.agent_api.context.SpringMVCContextObject;
import dev.aikido.agent_api.helpers.logging.LogManager;
import dev.aikido.agent_api.sidequest.Sidequest;
import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.net.URLDecoder;
import java.nio.charset.Charset;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.function.BooleanSupplier;
import java.util.function.Supplier;

public final class ServletForm {
    private final ByteArrayOutputStream prefix = new ByteArrayOutputStream();
    private byte[] fullBody;
    private boolean complete;

    static boolean leaveUnknownLengthPostToContainer(long length, String method, String contentType) {
        // After a partial read, rebuilding servlet POST parameters would drain the rest without a size limit.
        return length < 0 && "POST".equals(method) && Sidequest.isUrlEncodedForm(contentType);
    }

    public byte[] read(InputStream stream, long length, int limit, long deadline, BooleanSupplier finished)
            throws IOException {
        long readLimit = length >= 0 ? length : (long) limit + 1;
        byte[] buffer = new byte[(int) Math.min(readLimit, 4096)];
        boolean eof = false;
        while (prefix.size() < readLimit && deadline - System.nanoTime() > 0) {
            // Servlet isReady() is only meaningful after a nonblocking ReadListener has been installed.
            int available = stream.available();
            if (available == 0) {
                break;
            }
            int count = stream.read(buffer, 0, (int)
                    Math.min(available, Math.min(buffer.length, readLimit - prefix.size())));
            if (count <= 0) {
                eof = count == -1;
                break;
            }
            prefix.write(buffer, 0, count);
        }
        complete = length >= 0 ? prefix.size() == length : prefix.size() <= limit && (eof || finished.getAsBoolean());
        if (complete) {
            fullBody = prefix.toByteArray();
        }
        return fullBody;
    }

    public boolean complete() {
        return complete;
    }

    public Map<String, String[]> parameters(
            Supplier<Map<String, String[]>> containerParameters,
            String encoding,
            boolean parseBody,
            Supplier<byte[]> body) {
        if (!parseBody) {
            return containerParameters.get();
        }
        Charset charset = charset(encoding);
        byte[] formBody = body.get();
        Map<String, List<String>> fields = new LinkedHashMap<>();
        // Keep the container's query decoding. The original stream has already been read, so add the replayed form.
        containerParameters.get().forEach((name, values) -> fields.put(name, new ArrayList<>(List.of(values))));
        addParameters(fields, new String(formBody, charset), charset);
        return parameterMap(fields);
    }

    public static Charset charset(String encoding) {
        return encoding == null ? StandardCharsets.ISO_8859_1 : Charset.forName(encoding);
    }

    public static void collectParameters(
            SpringMVCContextObject context, String query, Supplier<Map<String, String[]>> parameters) {
        if (parameters != null) {
            try {
                context.setRequestParameters(parameters.get());
                return;
            } catch (RuntimeException e) {
                LogManager.getLogger(ServletForm.class).debug("Could not collect servlet form parameters: %s", e);
            }
        }
        // Servlet has no query-only parameter API or connector charset accessor. Use best-effort UTF-8
        // decoding for scanning when the form is unread or unavailable.
        context.setRequestParameters(parameterMap(queryParameters(query)));
    }

    public static Map<String, List<String>> queryParameters(String query) {
        Map<String, List<String>> fields = new LinkedHashMap<>();
        addParameters(fields, query, StandardCharsets.UTF_8);
        return fields;
    }

    public byte[] readRemaining(InputStream stream) throws IOException {
        if (!complete) {
            stream.transferTo(prefix);
            fullBody = prefix.toByteArray();
            complete = true;
        }
        return fullBody;
    }

    private static Map<String, String[]> parameterMap(Map<String, List<String>> fields) {
        Map<String, String[]> parameters = new LinkedHashMap<>();
        fields.forEach((name, values) -> parameters.put(name, values.toArray(String[]::new)));
        return Collections.unmodifiableMap(parameters);
    }

    public InputStream bufferedBody() {
        return new ByteArrayInputStream(fullBody == null ? prefix.toByteArray() : fullBody);
    }

    public int bufferedLength() {
        return prefix.size();
    }

    private static void addParameters(Map<String, List<String>> fields, String encoded, Charset charset) {
        if (encoded == null || encoded.isEmpty()) {
            return;
        }
        for (String pair : encoded.split("&")) {
            if (pair.isEmpty()) {
                continue;
            }
            String[] parts = pair.split("=", 2);
            try {
                String name = URLDecoder.decode(parts[0], charset);
                String value = parts.length == 2 ? URLDecoder.decode(parts[1], charset) : "";
                fields.computeIfAbsent(name, ignored -> new ArrayList<>()).add(value);
            } catch (IllegalArgumentException e) {
                // Leave malformed parameters out of the parsed map; raw bytes remain available.
            }
        }
    }
}
