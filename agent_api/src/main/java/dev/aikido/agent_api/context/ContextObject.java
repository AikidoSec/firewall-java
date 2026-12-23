package dev.aikido.agent_api.context;

import dev.aikido.agent_api.ShouldBlockRequest.ShouldBlockRequestResult;
import dev.aikido.agent_api.helpers.extraction.StringExtractor;
import dev.aikido.agent_api.helpers.extraction.StringExtractor.Extraction;
import dev.aikido.agent_api.storage.RedirectNode;
import java.util.*;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Supplier;

public class ContextObject {
    protected String method;
    protected String source;
    protected String url;
    protected String route;
    protected String remoteAddress;
    protected boolean isBehindTrustedProxy;
    protected HashMap<String, List<String>> headers;
    protected HashMap<String, List<String>> query;
    protected HashMap<String, List<String>> cookies;
    protected Object params;
    protected Object body;
    // Auxiliary :
    protected volatile User user;
    protected volatile String rateLimitGroup;
    protected volatile boolean executedMiddleware;
    protected transient List<RedirectNode> redirectStartNodes;
    protected transient Map<String, Extraction> cache = new HashMap<>();
    protected transient volatile Optional<Boolean> forcedProtectionOff = Optional.empty();
    protected transient AtomicInteger trackedEventCount = new AtomicInteger();
    protected transient RequestRateLimitDecision requestRateLimitDecision = new RequestRateLimitDecision();

    public ShouldBlockRequestResult getOrEvaluateRateLimitDecision(Supplier<ShouldBlockRequestResult> evaluate) {
        return requestRateLimitDecision.getOrEvaluate(evaluate);
    }

    public boolean middlewareExecuted() {
        return executedMiddleware;
    }

    public void setExecutedMiddleware(boolean value) {
        executedMiddleware = value;
    }

    public User getUser() {
        return user;
    }

    public void setUser(User user) {
        this.user = user;
    }

    public String getRateLimitGroup() {
        return rateLimitGroup;
    }

    public void setRateLimitGroup(String groupId) {
        this.rateLimitGroup = groupId;
    }

    public Object getBody() {
        return body;
    }

    public Object getBodyForApiDiscovery() {
        return getBody();
    }

    public void setBody(Object body) {
        this.body = body;
        this.cache.remove("body"); // Reset cache
    }

    public String getMethod() {
        return method;
    }

    public String getSource() {
        return source;
    }

    public List<RedirectNode> getRedirectStartNodes() {
        return redirectStartNodes;
    }

    public void addRedirectNode(RedirectNode node) {
        this.redirectStartNodes.add(node);
    }

    public Object getParams() {
        return params;
    }

    public String getUrl() {
        return url;
    }

    public String getRoute() {
        return route;
    }

    public String getRemoteAddress() {
        return remoteAddress;
    }

    public boolean isBehindTrustedProxy() {
        return isBehindTrustedProxy;
    }

    public HashMap<String, List<String>> getHeaders() {
        return headers;
    }

    public String getHeader(String key) {
        return getHeader(this.headers, key);
    }

    public static String getHeader(HashMap<String, List<String>> headers, String key) {
        if (headers == null || headers.isEmpty()) {
            return null;
        }
        for (Map.Entry<String, List<String>> entry : headers.entrySet()) {
            if (entry.getKey().equalsIgnoreCase(key)) {
                List<String> headerValues = entry.getValue();
                if (headerValues != null && !headerValues.isEmpty()) {
                    return headerValues.get(headerValues.size() - 1); // Last header is default
                }
            }
        }
        return null;
    }

    public HashMap<String, List<String>> getQuery() {
        return query;
    }

    public Extraction getQueryExtraction() {
        return loadExtraction("query", () -> StringExtractor.extract(getQuery()));
    }

    public Extraction getBodyExtraction() {
        return loadExtraction("body", () -> StringExtractor.extract(getBody()));
    }

    public Extraction getPathExtraction() {
        return loadExtraction("routeParams", () -> StringExtractor.extract(getParams()));
    }

    protected Extraction loadExtraction(String source, Supplier<Extraction> extract) {
        Extraction cached = cache.get(source);
        if (cached != null) {
            return cached;
        }
        // Reading input can trigger a nested scan that populates this same cache.
        Extraction extraction = extract.get();
        cache.put(source, extraction);
        return extraction;
    }

    public HashMap<String, List<String>> getCookies() {
        return cookies;
    }

    public Map<String, Extraction> getCache() {
        return cache;
    }

    public void setForcedProtectionOff(boolean forcedProtectionOff) {
        this.forcedProtectionOff = Optional.of(forcedProtectionOff);
    }

    public Optional<Boolean> getForcedProtectionOff() {
        return this.forcedProtectionOff;
    }

    public RouteMetadata getRouteMetadata() {
        return new RouteMetadata(route, url, method);
    }

    public int incrementTrackedEventCount() {
        return trackedEventCount.incrementAndGet();
    }

    protected void copyRequestMetadataFrom(ContextObject request) {
        method = request.method;
        source = request.source;
        url = request.url;
        route = request.route;
        remoteAddress = request.remoteAddress;
        isBehindTrustedProxy = request.isBehindTrustedProxy;
        headers = copyValues(request.headers);
        query = copyValues(request.getQuery());
        cookies = copyValues(request.cookies);
        user = request.user;
        rateLimitGroup = request.rateLimitGroup;
        executedMiddleware = request.executedMiddleware;
        forcedProtectionOff = request.forcedProtectionOff;
        trackedEventCount = request.trackedEventCount;
        // Worker copies still belong to the same request and must share its rate-limit decision.
        requestRateLimitDecision = request.requestRateLimitDecision;
        for (RedirectNode start : request.redirectStartNodes) {
            redirectStartNodes.add(start.copyChain());
        }
    }

    protected static HashMap<String, List<String>> copyValues(Map<String, List<String>> values) {
        HashMap<String, List<String>> copy = new HashMap<>();
        values.forEach((key, value) -> copy.put(key, new ArrayList<>(value)));
        return copy;
    }

    @Override
    public String toString() {
        return "ContextObject{" + "method='"
                + method + '\'' + ", route='"
                + route + '\'' + ", source='"
                + source + '\'' + '}';
    }

    protected static final class RequestRateLimitDecision {
        private ShouldBlockRequestResult result;

        private synchronized ShouldBlockRequestResult getOrEvaluate(Supplier<ShouldBlockRequestResult> evaluate) {
            if (result == null) {
                result = evaluate.get();
            }
            return result;
        }
    }
}
