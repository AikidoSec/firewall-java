package dev.aikido.agent_api.collectors;

import static dev.aikido.agent_api.helpers.ShouldBlockHelper.shouldBlock;
import static dev.aikido.agent_api.helpers.StackTrace.getCurrentStackTrace;
import static dev.aikido.agent_api.vulnerabilities.SkipVulnerabilityScanDecider.shouldSkipVulnerabilityScan;

import com.google.gson.Gson;
import com.google.gson.GsonBuilder;
import dev.aikido.agent_api.context.Context;
import dev.aikido.agent_api.storage.AttackQueue;
import dev.aikido.agent_api.storage.statistics.OperationKind;
import dev.aikido.agent_api.storage.statistics.StatisticsStore;
import dev.aikido.agent_api.vulnerabilities.Attack;
import dev.aikido.agent_api.vulnerabilities.Vulnerabilities;
import dev.aikido.agent_api.vulnerabilities.nosql_injection.NoSQLInjectionDetector;
import dev.aikido.agent_api.vulnerabilities.nosql_injection.NoSQLInjectionException;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.function.Supplier;

public final class NoSQLCollector {
    private static final Gson GSON = new GsonBuilder().serializeNulls().create();
    private static volatile boolean mongoReadInstrumentationActive;

    private NoSQLCollector() {}

    public static void markMongoReadInstrumentationActive() {
        mongoReadInstrumentationActive = true;
    }

    public static boolean isMongoReadInstrumentationActive() {
        return mongoReadInstrumentationActive;
    }

    public static void report(String operation, Supplier<Map<String, ?>> normalizedFilter) {
        StatisticsStore.registerCall(operation, OperationKind.NOSQL_OP);
        var context = Context.get();
        if (shouldSkipVulnerabilityScan(context)) {
            return;
        }
        var sources = new LinkedHashMap<String, Object>();
        sources.put("body", context.getStructuredBody());
        sources.put("query", context.getQuery());
        sources.put("headers", context.getHeaders());
        sources.put("cookies", context.getCookies());
        sources.put("routeParams", context.getParams());
        NoSQLInjectionDetector.Finding match;
        boolean comparisonLimit = false;
        try {
            var finding = NoSQLInjectionDetector.detect(sources, normalizedFilter.get());
            if (finding.isEmpty()) {
                return;
            }
            match = finding.get();
        } catch (NoSQLInjectionDetector.ComparisonLimitExceeded limit) {
            match = limit.finding();
            comparisonLimit = true;
        }
        AttackQueue.attackDetected(
                new Attack(
                        operation,
                        Vulnerabilities.NOSQL_INJECTION,
                        match.source(),
                        match.pathToPayload(),
                        comparisonLimit ? Map.of("reason", "comparison_limit_exceeded") : Map.of(),
                        comparisonLimit ? "" : GSON.toJson(match.operators()),
                        getCurrentStackTrace(),
                        context.getUser()),
                context);
        if (shouldBlock()) {
            throw new NoSQLInjectionException();
        }
    }
}
