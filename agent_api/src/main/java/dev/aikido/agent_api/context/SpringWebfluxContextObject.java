package dev.aikido.agent_api.context;

import static dev.aikido.agent_api.helpers.net.ProxyForwardedParser.getIpFromRequest;
import static dev.aikido.agent_api.helpers.net.ProxyForwardedParser.isTrustedProxyRequest;
import static dev.aikido.agent_api.helpers.url.BuildRouteFromUrl.buildRouteFromUrl;

import java.net.InetSocketAddress;
import java.util.*;
import java.util.concurrent.CopyOnWriteArrayList;

public class SpringWebfluxContextObject extends SpringContextObject implements PropagatedRequest {
    public SpringWebfluxContextObject(
            String method,
            String uri,
            InetSocketAddress rawIp,
            HashMap<String, List<String>> cookies,
            Map<String, List<String>> query,
            Map<String, List<String>> headers) {

        this.method = method;
        this.url = uri;
        this.cookies = copyValues(cookies);
        this.query = copyValues(query);
        this.headers = extractHeaders(headers);

        this.route = buildRouteFromUrl(this.url);
        String remoteIp = rawIp == null ? "" : rawIp.getHostString();
        if (rawIp != null && rawIp.getAddress() != null) {
            remoteIp = rawIp.getAddress().getHostAddress();
        }
        this.remoteAddress = getIpFromRequest(remoteIp, this.headers);
        this.isBehindTrustedProxy = isTrustedProxyRequest(remoteIp);
        this.source = "SpringWebflux";
        this.redirectStartNodes = new CopyOnWriteArrayList<>();
    }

    private static HashMap<String, List<String>> extractHeaders(Map<String, List<String>> map) {
        HashMap<String, List<String>> newMap = new HashMap<>();
        for (Map.Entry<String, List<String>> entry : map.entrySet()) {
            newMap.put(entry.getKey().toLowerCase(Locale.ROOT), List.copyOf(entry.getValue()));
        }
        return newMap;
    }

    private SpringWebfluxContextObject(SpringWebfluxContextObject request) {
        redirectStartNodes = new CopyOnWriteArrayList<>();
        copyAsyncStateFrom(request);
    }

    @Override
    public synchronized SpringWebfluxContextObject copyForAsyncTask() {
        return new SpringWebfluxContextObject(this);
    }

    // Signal delivery can happen concurrently on different rails. Use the same lock for
    // late controller input, extraction/cache invalidation, and detached executor snapshots.
    @Override
    public synchronized void setBody(Object body) {
        super.setBody(body);
    }

    @Override
    public synchronized void setBodyElement(String key, Object value) {
        super.setBodyElement(key, value);
    }

    @Override
    public synchronized void setParameter(String key, String value) {
        super.setParameter(key, value);
    }

    @Override
    public synchronized Object getBody() {
        if (body != null || bodyMap.isEmpty()) {
            return body;
        }
        return new HashMap<>(bodyMap);
    }

    @Override
    public synchronized Map<String, String> getParams() {
        return new HashMap<>(params);
    }
}
