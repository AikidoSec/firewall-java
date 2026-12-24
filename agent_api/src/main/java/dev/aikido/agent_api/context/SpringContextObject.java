package dev.aikido.agent_api.context;

import dev.aikido.agent_api.collectors.NoSQLCollector;
import dev.aikido.agent_api.helpers.extraction.StringExtractor;
import dev.aikido.agent_api.helpers.logging.LogManager;
import dev.aikido.agent_api.storage.RedirectNode;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

public class SpringContextObject extends ContextObject {
    // We use this map for when @RequestBody does not get used :
    protected transient Map<String, Object> bodyMap = new HashMap<>();

    // We don't have access yet to the route parameters: doFilter() is called before the Controller
    // So the parameters will be set later.
    protected transient Map<String, String> params = new HashMap<>();

    public void setParameter(String key, String value) {
        this.params.put(key, value);
        this.cache.remove("routeParams"); // Reset cache
    }

    @Override
    public Map<String, String> getParams() {
        return params;
    }

    public synchronized void setBodyElement(String key, Object value) {
        invalidateStructuredBody();
        bodyMap.put(key, value);
        cache.remove("body"); // Reset body cache.
    }

    protected void copyAsyncStateFrom(SpringContextObject request) {
        method = request.method;
        source = request.source;
        url = request.url;
        route = request.route;
        remoteAddress = request.remoteAddress;
        isBehindTrustedProxy = request.isBehindTrustedProxy;
        headers = copyValues(request.headers);
        query = copyValues(request.query);
        cookies = copyValues(request.cookies);
        params = new HashMap<>(request.params);
        user = request.user;
        rateLimitGroup = request.rateLimitGroup;
        executedMiddleware = request.executedMiddleware;
        forcedProtectionOff = request.forcedProtectionOff;
        trackedEventCount = request.trackedEventCount;
        // Async copies can check the rate limit concurrently for the same HTTP request.
        requestRateLimitDecision = request.requestRateLimitDecision;
        for (RedirectNode start : request.redirectStartNodes) {
            redirectStartNodes.add(start.copyChain());
        }

        // Keep extracted strings and paths rather than sharing the request's body object.
        try {
            var bodyStrings = request.cache.get("body");
            if (bodyStrings == null) {
                Object body = request.body == null && request.bodyMap.isEmpty() ? null : request.getBody();
                bodyStrings = StringExtractor.extract(body);
            }
            cache.put("body", bodyStrings);
        } catch (Throwable failure) {
            LogManager.getLogger(SpringContextObject.class).debug(failure);
        }
        if (NoSQLCollector.isMongoReadInstrumentationActive()) {
            try {
                copyStructuredBodyFrom(request);
            } catch (Throwable failure) {
                LogManager.getLogger(SpringContextObject.class).debug(failure);
            }
        }
    }

    protected static HashMap<String, List<String>> copyValues(Map<String, List<String>> values) {
        HashMap<String, List<String>> copy = new HashMap<>();
        values.forEach((key, value) -> copy.put(key, new ArrayList<>(value)));
        return copy;
    }
}
