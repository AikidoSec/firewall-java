package dev.aikido.agent_api.vulnerabilities;

import dev.aikido.agent_api.context.ContextObject;
import dev.aikido.agent_api.helpers.extraction.StringExtractor;
import dev.aikido.agent_api.helpers.extraction.StringExtractor.Extraction;
import dev.aikido.agent_api.helpers.logging.LogManager;
import dev.aikido.agent_api.helpers.logging.Logger;
import java.util.Map;
import java.util.function.Supplier;

public class StringsFromContext {
    private static final Logger logger = LogManager.getLogger(StringsFromContext.class);
    private static final Extraction FAILED_EXTRACTION = new Extraction(Map.of(), true);
    private final Map<String, Extraction> sources;

    public StringsFromContext(ContextObject contextObject) {
        synchronized (contextObject) {
            Extraction body = contextObject.didBodyExtractionFail()
                    ? FAILED_EXTRACTION
                    : loadFromCache(contextObject, "body", contextObject::getBody);
            sources = Map.of(
                    "body", body,
                    "query", loadFromCache(contextObject, "query", contextObject::getQuery),
                    "headers", loadFromCache(contextObject, "headers", contextObject::getHeaders),
                    "cookies", loadFromCache(contextObject, "cookies", contextObject::getCookies),
                    "routeParams", loadFromCache(contextObject, "routeParams", contextObject::getParams));
        }
    }

    private static Extraction loadFromCache(ContextObject contextObject, String prop, Supplier<?> source) {
        Map<String, Extraction> cache = contextObject.getCache();
        Extraction cached = cache.get(prop);
        if (cached != null) {
            return cached;
        }

        // Extraction can re-enter instrumentation on this thread and populate the request cache.
        Extraction extracted;
        try {
            extracted = StringExtractor.extract(source.get());
        } catch (Throwable failure) {
            logger.debug(
                    "Could not extract request source %s: %s",
                    prop, failure.getClass().getName());
            // A later scan can retry the failed source without re-extracting the other sources.
            return FAILED_EXTRACTION;
        }
        cache.put(prop, extracted);
        return extracted;
    }

    public Map<String, Map<String, String>> getAll() {
        return Map.of(
                "body", sources.get("body").strings(),
                "query", sources.get("query").strings(),
                "headers", sources.get("headers").strings(),
                "cookies", sources.get("cookies").strings(),
                "routeParams", sources.get("routeParams").strings());
    }

    public boolean isIncomplete() {
        return sources.values().stream().anyMatch(Extraction::incomplete);
    }
}
