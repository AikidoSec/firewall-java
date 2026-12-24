package dev.aikido.agent_api.context;

import static dev.aikido.agent_api.helpers.net.ProxyForwardedParser.getIpFromRequest;
import static dev.aikido.agent_api.helpers.net.ProxyForwardedParser.isTrustedProxyRequest;
import static dev.aikido.agent_api.helpers.url.BuildRouteFromUrl.buildRouteFromUrl;

import java.nio.charset.Charset;
import java.nio.charset.StandardCharsets;
import java.util.*;

public class JavalinContextObject extends ContextObject {
    // We use this map for when @RequestBody does not get used :
    protected transient Map<String, Object> bodyMap = new HashMap<>();
    private String rawBody;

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
        return body != null ? body : rawBody;
    }

    @Override
    public synchronized void setBody(Object body) {
        rawBody = null;
        super.setBody(body);
    }

    public synchronized void setRawBodyIfAbsent(byte[] bytes, String encoding) {
        if (body == null && rawBody == null) {
            // Match the text Javalin returns from Context.body().
            Charset charset = encoding == null ? StandardCharsets.UTF_8 : Charset.forName(encoding);
            rawBody = new String(bytes, charset);
            cache.remove("body");
        }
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
