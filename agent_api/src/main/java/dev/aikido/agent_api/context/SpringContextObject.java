package dev.aikido.agent_api.context;

import dev.aikido.agent_api.helpers.extraction.StringExtractor;
import dev.aikido.agent_api.helpers.logging.LogManager;
import java.util.HashMap;
import java.util.Map;

public class SpringContextObject extends ContextObject implements SpringControllerInput {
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

    public void setBodyElement(String key, Object value) {
        bodyMap.put(key, value);
        cache.remove("body"); // Reset body cache.
    }

    protected void copyAsyncStateFrom(SpringContextObject request) {
        copyRequestMetadataFrom(request);
        params = new HashMap<>(request.params);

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
    }
}
