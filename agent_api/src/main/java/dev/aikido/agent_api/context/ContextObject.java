package dev.aikido.agent_api.context;

import dev.aikido.agent_api.helpers.extraction.StringExtractor;
import dev.aikido.agent_api.helpers.extraction.StringExtractor.Extraction;
import dev.aikido.agent_api.helpers.logging.LogManager;
import dev.aikido.agent_api.helpers.logging.Logger;
import dev.aikido.agent_api.storage.RedirectNode;
import java.util.*;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Supplier;

public class ContextObject {
    private static final Logger logger = LogManager.getLogger(ContextObject.class);
    private static final Extraction EXTRACTING = Extraction.empty(false);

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
    protected transient AtomicBoolean reportedDeepNesting = new AtomicBoolean();
    protected transient volatile Optional<Boolean> forcedProtectionOff = Optional.empty();
    protected transient AtomicInteger trackedEventCount = new AtomicInteger();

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

    public synchronized void setBody(Object body) {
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

    public HashMap<String, List<String>> getCookies() {
        return cookies;
    }

    public synchronized Extraction getOrExtractRequestStrings(String name, Supplier<?> source) {
        Extraction cached = cache.get(name);
        if (cached != null) {
            return cached;
        }

        // Host code can re-enter instrumentation during extraction. Treat only this source as empty in that scan.
        cache.put(name, EXTRACTING);
        Extraction result = null;
        try {
            result = StringExtractor.extract(source.get());
        } catch (StackOverflowError failure) {
            logger.warn("Stack overflow while reading request source %s", name);
            result = Extraction.empty(true);
        } catch (RuntimeException | LinkageError failure) {
            logger.debug(
                    "Could not extract request source %s: %s",
                    name, failure.getClass().getName());
            result = Extraction.empty(false);
        } finally {
            // A reentrant update can invalidate the source while it is being read.
            if (cache.get(name) == EXTRACTING) {
                // A later operation on a shallower stack may be able to read this source.
                if (result == null || result.stackOverflow()) {
                    cache.remove(name);
                } else {
                    cache.put(name, result);
                }
            }
        }
        return result;
    }

    public boolean markDeepNestingReported() {
        return reportedDeepNesting.compareAndSet(false, true);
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

    @Override
    public String toString() {
        return "ContextObject{" + "method='"
                + method + '\'' + ", route='"
                + route + '\'' + ", source='"
                + source + '\'' + '}';
    }
}
