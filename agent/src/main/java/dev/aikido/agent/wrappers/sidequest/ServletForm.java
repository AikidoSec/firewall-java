package dev.aikido.agent.wrappers.sidequest;

import dev.aikido.agent_api.context.SpringMVCContextObject;
import dev.aikido.agent_api.helpers.logging.LogManager;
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
    public static boolean isUrlEncodedForm(String contentType) {
        return contentType != null
                && "application/x-www-form-urlencoded".equalsIgnoreCase(contentType.split(";", 2)[0].trim());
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
        Map<String, List<String>> fields = new LinkedHashMap<>();
        addParameters(fields, query, StandardCharsets.UTF_8);
        context.setRequestParameters(parameterMap(fields));
    }

    private static Map<String, String[]> parameterMap(Map<String, List<String>> fields) {
        Map<String, String[]> parameters = new LinkedHashMap<>();
        fields.forEach((name, values) -> parameters.put(name, values.toArray(String[]::new)));
        return Collections.unmodifiableMap(parameters);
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
