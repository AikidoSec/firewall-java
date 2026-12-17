package dev.aikido.agent_api.vulnerabilities;

import dev.aikido.agent_api.context.ContextObject;
import dev.aikido.agent_api.helpers.extraction.StringExtractor.Extraction;
import java.util.Map;

public class StringsFromContext {
    private final Map<String, Extraction> sources;

    public StringsFromContext(ContextObject contextObject) {
        synchronized (contextObject) {
            sources = Map.of(
                    "body", contextObject.getOrExtractRequestStrings("body", contextObject::getBody),
                    "query", contextObject.getOrExtractRequestStrings("query", contextObject::getQuery),
                    "headers", contextObject.getOrExtractRequestStrings("headers", contextObject::getHeaders),
                    "cookies", contextObject.getOrExtractRequestStrings("cookies", contextObject::getCookies),
                    "routeParams", contextObject.getOrExtractRequestStrings("routeParams", contextObject::getParams));
        }
    }

    public Map<String, Map<String, String>> getAll() {
        return Map.of(
                "body", sources.get("body").strings(),
                "query", sources.get("query").strings(),
                "headers", sources.get("headers").strings(),
                "cookies", sources.get("cookies").strings(),
                "routeParams", sources.get("routeParams").strings());
    }

    public boolean hadStackOverflow() {
        return sources.values().stream().anyMatch(Extraction::stackOverflow);
    }

    public Map<String, Extraction> getExtractions() {
        return sources;
    }
}
