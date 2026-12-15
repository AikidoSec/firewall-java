package dev.aikido.agent_api.vulnerabilities;

import dev.aikido.agent_api.context.ContextObject;
import java.util.Map;

public class StringsFromContext {
    private final Map<String, Map<String, String>> sources;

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
        return sources;
    }
}
