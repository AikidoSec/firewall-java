package dev.aikido.agent_api.context;

import static dev.aikido.agent_api.api_discovery.GetBodyDataType.getBodyDataType;
import static dev.aikido.agent_api.helpers.net.ProxyForwardedParser.getIpFromRequest;
import static dev.aikido.agent_api.helpers.net.ProxyForwardedParser.isTrustedProxyRequest;
import static dev.aikido.agent_api.helpers.url.BuildRouteFromUrl.buildRouteFromUrl;

import com.google.gson.Gson;
import com.google.gson.GsonBuilder;
import com.google.gson.JsonSyntaxException;
import com.google.gson.Strictness;
import com.google.gson.ToNumberPolicy;
import dev.aikido.agent_api.helpers.extraction.StringExtractor;
import dev.aikido.agent_api.helpers.extraction.StringExtractor.Extraction;
import java.nio.charset.Charset;
import java.nio.charset.StandardCharsets;
import java.util.*;
import java.util.function.Supplier;

public class JavalinContextObject extends ContextObject {
    private static final Gson STRICT_JSON = new GsonBuilder()
            .setStrictness(Strictness.STRICT)
            .setObjectToNumberStrategy(ToNumberPolicy.LAZILY_PARSED_NUMBER)
            .create();
    private static final int MAX_RAW_JSON_CHARS = 1024 * 1024;

    // We use this map for when @RequestBody does not get used :
    protected transient Map<String, Object> bodyMap = new HashMap<>();
    private PendingRawBody pendingRawBody;
    private String rawBody;
    private Object parsedRawBody;

    private record PendingRawBody(byte[] bytes, Charset charset) {}

    public JavalinContextObject(
            String method,
            String url,
            String rawIp,
            Map<String, List<String>> queryParams,
            HashMap<String, List<String>> cookies,
            Map<String, String> headers) {
        this.method = method;
        if (url != null) {
            this.url = url.toString();
        }
        this.query = new HashMap<>(queryParams);
        this.cookies = cookies;
        this.headers = extractHeaders(headers);
        this.route = buildRouteFromUrl(this.url);
        this.remoteAddress = getIpFromRequest(rawIp, this.headers);
        this.isBehindTrustedProxy = isTrustedProxyRequest(rawIp);
        this.source = "Javalin";
        this.redirectStartNodes = new ArrayList<>();

        // We don't have access yet to the route parameters, will add once we have access.
        this.params = null;
    }

    @Override
    public synchronized Object getBody() {
        if (body != null) {
            return body;
        }
        decodeRawBody();
        return parsedRawBody != null ? parsedRawBody : rawBody;
    }

    @Override
    public synchronized Extraction extractBodyStrings() {
        if (body != null) {
            return StringExtractor.extract(body);
        }
        decodeRawBody();
        return StringExtractor.extract(parsedRawBody, rawBody);
    }

    @Override
    public synchronized Object getBodyForApiDiscovery(String dataType) {
        if (body != null) {
            return body;
        }
        if (!"json".equals(dataType)) {
            return null;
        }
        decodeRawBody();
        return parsedRawBody;
    }

    @Override
    public synchronized void setBody(Object body) {
        pendingRawBody = null;
        rawBody = null;
        parsedRawBody = null;
        super.setBody(body);
    }

    public synchronized void setRawBodyIfAbsent(byte[] bytes, Supplier<String> requestEncoding) {
        if (bytes.length > 0 && body == null && pendingRawBody == null && rawBody == null) {
            // Javalin returns its cached array to the handler, which can mutate it before we decode it.
            pendingRawBody = new PendingRawBody(bytes.clone(), resolveCharset(requestEncoding));
            cache.remove("body");
        }
    }

    private static Charset resolveCharset(Supplier<String> requestEncoding) {
        try {
            String encoding = requestEncoding.get();
            if (encoding != null) {
                if (encoding.length() >= 2 && encoding.startsWith("\"") && encoding.endsWith("\"")) {
                    encoding = encoding.substring(1, encoding.length() - 1);
                }
                return Charset.forName(encoding);
            }
        } catch (IllegalArgumentException | IndexOutOfBoundsException ignored) {
            // Javalin can return an invalid charset name or throw while parsing the header.
        }
        return StandardCharsets.UTF_8;
    }

    private void decodeRawBody() {
        if (pendingRawBody == null) {
            return;
        }
        var pending = pendingRawBody;
        pendingRawBody = null;
        rawBody = new String(pending.bytes(), pending.charset());

        // Ignore an initial BOM and surrounding JSON whitespace for parsing only.
        int start = rawBody.startsWith("\uFEFF") ? 1 : 0;
        int end = rawBody.length();
        while (start < end && isJsonWhitespace(rawBody.charAt(start))) {
            start++;
        }
        while (end > start && isJsonWhitespace(rawBody.charAt(end - 1))) {
            end--;
        }
        int length = end - start;
        if (length == 0 || length > MAX_RAW_JSON_CHARS) {
            return;
        }

        // Apps can parse JSON themselves even without a JSON Content-Type.
        char first = rawBody.charAt(start);
        boolean looksLikeJson = first == '{' || first == '[' || first == '"';
        if (looksLikeJson || "json".equals(getBodyDataType(getHeader("content-type")))) {
            try {
                parsedRawBody = STRICT_JSON.fromJson(rawBody.substring(start, end), Object.class);
            } catch (JsonSyntaxException ignored) {
                // Leave malformed JSON available as raw text for scanning, but not for schema inference.
            }
        }
    }

    private static boolean isJsonWhitespace(char character) {
        return character == ' ' || character == '\t' || character == '\r' || character == '\n';
    }

    public synchronized void setFormBodyIfAbsent(Map<?, ?> form) {
        // Javalin can call body() while parsing a form, but an empty form must not hide raw input.
        if (body == null && !form.isEmpty()) {
            setBody(form);
        }
    }

    public void setParams(Object params) {
        this.params = params;
        this.cache.remove("routeParams"); // Reset cache
    }

    private static HashMap<String, List<String>> extractHeaders(Map<String, String> rawHeaders) {
        HashMap<String, List<String>> headers = new HashMap<>();
        for (Map.Entry<String, String> entry : rawHeaders.entrySet()) {
            // Lower-case keys :
            headers.put(entry.getKey().toLowerCase(), List.of(entry.getValue()));
        }
        return headers;
    }
}
