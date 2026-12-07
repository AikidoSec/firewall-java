package dev.aikido.agent.wrappers.sidequest;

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
import java.util.function.Supplier;

public final class ServletForm {
    private final ByteArrayOutputStream prefix = new ByteArrayOutputStream();
    private byte[] fullBody;
    private boolean started;
    private boolean complete;

    public byte[] read(InputStream stream, int length, long deadline) throws IOException {
        started = true;
        byte[] buffer = new byte[Math.min(length, 4096)];
        while (prefix.size() < length && deadline - System.nanoTime() > 0) {
            // Servlet isReady() is only meaningful after a nonblocking ReadListener has been installed.
            int available = stream.available();
            if (available == 0) {
                break;
            }
            int count = stream.read(buffer, 0, Math.min(available, Math.min(buffer.length, length - prefix.size())));
            if (count <= 0) {
                break;
            }
            prefix.write(buffer, 0, count);
        }
        complete = prefix.size() == length;
        if (complete) {
            fullBody = prefix.toByteArray();
        }
        return fullBody;
    }

    public boolean started() {
        return started;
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
        byte[] formBody = body.get();
        Map<String, List<String>> fields = new LinkedHashMap<>();
        // Keep the container's query decoding. The original stream has already been read, so add the replayed form.
        containerParameters.get().forEach((name, values) -> fields.put(name, new ArrayList<>(List.of(values))));
        Charset charset = encoding == null ? StandardCharsets.ISO_8859_1 : Charset.forName(encoding);
        addParameters(fields, new String(formBody, charset), charset);
        return parameterMap(fields);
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
