package dev.aikido.agent_api.ratelimiting;

import static dev.aikido.agent_api.helpers.patterns.MatchEndpoints.matchesLiteralPath;

import dev.aikido.agent_api.background.Endpoint;
import java.util.List;

public final class RateLimitedEndpointFinder {
    private static final int FALLBACK_PRIORITY = 4;

    private RateLimitedEndpointFinder() {}

    public static Endpoint getRateLimitedEndpoint(List<Endpoint> endpoints, String route) {
        return getRateLimitedEndpoint(endpoints, route, null, null);
    }

    static Endpoint getRateLimitedEndpoint(List<Endpoint> endpoints, String route, String path, String method) {
        if (endpoints == null || endpoints.isEmpty()) {
            return null;
        }

        Endpoint bestMatch = null;
        int bestPriority = Integer.MAX_VALUE;
        for (Endpoint endpoint : endpoints) {
            Endpoint.RateLimitingConfig rateLimiting = endpoint.getRateLimiting();
            if (rateLimiting == null || !rateLimiting.enabled()) {
                continue;
            }
            int priority = getPriority(endpoint, route, path, method);
            if (priority < bestPriority) {
                bestMatch = endpoint;
                bestPriority = priority;
            } else if (priority == FALLBACK_PRIORITY
                    && bestPriority == FALLBACK_PRIORITY
                    && Double.compare(getEndpointRateLimitingRate(endpoint), getEndpointRateLimitingRate(bestMatch))
                            < 0) {
                bestMatch = endpoint;
            }
        }
        return bestMatch;
    }

    private static int getPriority(Endpoint endpoint, String route, String path, String method) {
        // Method-specific rules come first; within each method, the literal path wins.
        int methodOffset = method == null || endpoint.getMethod().equals(method) ? 0 : 2;
        if (matchesLiteralPath(endpoint.getRoute(), path)) {
            return methodOffset;
        }
        if (endpoint.getRoute().equals(route)) {
            return methodOffset + 1;
        }
        return FALLBACK_PRIORITY;
    }

    public static double getEndpointRateLimitingRate(Endpoint endpoint) {
        Endpoint.RateLimitingConfig rateLimiting = endpoint.getRateLimiting();
        long maxRequests = rateLimiting.maxRequests();
        long windowMs = rateLimiting.windowSizeInMS();
        return (double) maxRequests / windowMs;
    }
}
