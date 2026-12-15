package dev.aikido.agent_api.vulnerabilities;

import static dev.aikido.agent_api.helpers.StackTrace.getCurrentStackTrace;
import static dev.aikido.agent_api.helpers.extraction.StringExtractor.MAX_TRAVERSAL_DEPTH;
import static dev.aikido.agent_api.storage.AttackQueue.attackDetected;

import dev.aikido.agent_api.context.ContextObject;
import dev.aikido.agent_api.helpers.extraction.StringExtractor.Extraction;
import dev.aikido.agent_api.helpers.logging.LogManager;
import dev.aikido.agent_api.helpers.logging.Logger;
import java.util.Map;

public class StringsFromContext {
    private static final Logger logger = LogManager.getLogger(StringsFromContext.class);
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

    public void reportDeepNesting(String operation, ContextObject context) {
        String source = getDeepNestingSource();
        if (source == null || !context.markDeepNestingReported()) {
            return;
        }
        try {
            attackDetected(
                    new Attack(
                            operation,
                            "suspicious_payload",
                            source,
                            null,
                            Map.of(
                                    "type",
                                    "deep_nesting",
                                    "isBeta",
                                    "true",
                                    "maxDepth",
                                    Integer.toString(MAX_TRAVERSAL_DEPTH)),
                            null,
                            getCurrentStackTrace(),
                            context.getUser()),
                    context,
                    false);
        } catch (Throwable failure) {
            // Report-only telemetry must not stop the vulnerability scan.
            logger.debug(failure);
        }
    }

    private String getDeepNestingSource() {
        for (Map.Entry<String, Extraction> source : sources.entrySet()) {
            if (source.getValue().depthLimitReached()) {
                return source.getKey();
            }
        }
        return null;
    }
}
