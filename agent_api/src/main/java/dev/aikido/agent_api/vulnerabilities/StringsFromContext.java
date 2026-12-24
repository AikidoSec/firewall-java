package dev.aikido.agent_api.vulnerabilities;

import dev.aikido.agent_api.context.ContextObject;
import dev.aikido.agent_api.helpers.extraction.StringExtractor;
import dev.aikido.agent_api.helpers.extraction.StringExtractor.Extraction;
import java.util.HashMap;
import java.util.Map;

public class StringsFromContext {
    private final Map<String, Extraction> sources;

    public StringsFromContext(ContextObject contextObject) {
        synchronized (contextObject) {
            Extraction body = contextObject.getCache().get("body");
            if (body == null) {
                // Extraction can call application code that re-enters the scanner and updates this cache.
                body = contextObject.extractBodyStrings();
                contextObject.getCache().put("body", body);
            }
            sources = Map.of(
                    "body", body,
                    "query", loadFromCache(contextObject, "query", contextObject.getQuery()),
                    "headers", loadFromCache(contextObject, "headers", contextObject.getHeaders()),
                    "cookies", loadFromCache(contextObject, "cookies", contextObject.getCookies()),
                    "routeParams", loadFromCache(contextObject, "routeParams", contextObject.getParams()));
        }
    }

    private static Extraction loadFromCache(ContextObject contextObject, String prop, Object data) {
        Extraction cached = contextObject.getCache().get(prop);
        if (cached != null) {
            return cached;
        }
        Extraction extraction = StringExtractor.extract(data);
        contextObject.getCache().put(prop, extraction);
        return extraction;
    }

    public Map<String, Extraction> getExtractions() {
        return sources;
    }

    public Map<String, Map<String, String>> getAll() {
        Map<String, Map<String, String>> result = new HashMap<>();
        sources.forEach((source, extraction) -> result.put(source, extraction.strings()));
        return Map.copyOf(result);
    }
}
