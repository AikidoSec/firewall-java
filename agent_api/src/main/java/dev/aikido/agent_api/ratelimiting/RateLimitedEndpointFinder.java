package dev.aikido.agent_api.ratelimiting;

import dev.aikido.agent_api.background.Endpoint;
import java.util.ArrayList;
import java.util.List;

public final class RateLimitedEndpointFinder {
    private RateLimitedEndpointFinder() {}

    public static Endpoint getRateLimitedEndpoint(List<Endpoint> endpoints, String route) {
        return getRateLimitedEndpoint(endpoints, route, null, null);
    }

    static Endpoint getRateLimitedEndpoint(List<Endpoint> endpoints, String route, String path, String method) {
        if (endpoints == null || endpoints.isEmpty()) {
            return null;
        }

        Endpoint normalizedMatch = null;
        Endpoint anyMethodLiteralMatch = null;
        Endpoint anyMethodNormalizedMatch = null;
        List<Endpoint> matches = new ArrayList<>();
        for (Endpoint endpoint : endpoints) {
            Endpoint.RateLimitingConfig rateLimiting = endpoint.getRateLimiting();
            if (rateLimiting == null || !rateLimiting.enabled()) {
                continue;
            }
            if (endpoint.getRoute().equals(path)) {
                if (endpoint.getMethod().equals(method)) {
                    return endpoint;
                }
                if (anyMethodLiteralMatch == null) {
                    anyMethodLiteralMatch = endpoint;
                }
            } else if (endpoint.getRoute().equals(route)) {
                if (method == null || endpoint.getMethod().equals(method)) {
                    if (normalizedMatch == null) {
                        normalizedMatch = endpoint;
                    }
                } else if (anyMethodNormalizedMatch == null) {
                    anyMethodNormalizedMatch = endpoint;
                }
            } else {
                matches.add(endpoint);
            }
        }
        if (normalizedMatch != null) {
            return normalizedMatch;
        }
        if (anyMethodLiteralMatch != null) {
            return anyMethodLiteralMatch;
        }
        if (anyMethodNormalizedMatch != null) {
            return anyMethodNormalizedMatch;
        }
        if (matches.isEmpty()) {
            return null;
        }
        matches.sort((a, b) -> {
            double rateA = getEndpointRateLimitingRate(a);
            double rateB = getEndpointRateLimitingRate(b);
            return Double.compare(rateA, rateB);
        });

        return matches.get(0);
    }

    public static double getEndpointRateLimitingRate(Endpoint endpoint) {
        Endpoint.RateLimitingConfig rateLimiting = endpoint.getRateLimiting();
        long maxRequests = rateLimiting.maxRequests();
        long windowMs = rateLimiting.windowSizeInMS();
        return (double) maxRequests / windowMs;
    }
}
