package dev.aikido.agent_api.helpers.patterns;

import static dev.aikido.agent_api.helpers.url.BuildRouteFromUrl.buildRouteFromPath;
import static dev.aikido.agent_api.helpers.url.UrlParser.extractRawPath;
import static dev.aikido.agent_api.helpers.url.UrlParser.hasDotSegments;
import static dev.aikido.agent_api.helpers.url.UrlParser.resolveDotSegments;
import static dev.aikido.agent_api.helpers.url.UrlParser.tryParseUrlPath;

import dev.aikido.agent_api.background.Endpoint;
import dev.aikido.agent_api.context.RouteMetadata;
import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.regex.Pattern;

public final class MatchEndpoints {
    private MatchEndpoints() {}

    public record RouteCandidate(String route, List<Endpoint> matches) {}

    public static List<Endpoint> matchEndpoints(RouteMetadata routeMetadata, List<Endpoint> endpoints) {
        var matches = new LinkedHashSet<Endpoint>();
        for (RouteCandidate candidate : matchEndpointCandidates(routeMetadata, endpoints)) {
            matches.addAll(candidate.matches());
        }

        return matches.isEmpty() ? null : new ArrayList<>(matches);
    }

    /**
     * Includes the raw path because a router may preserve parts of the path that Zen normalizes.
     */
    public static List<RouteCandidate> matchEndpointCandidates(RouteMetadata routeMetadata, List<Endpoint> endpoints) {
        if (routeMetadata == null
                || routeMetadata.method() == null
                || routeMetadata.url() == null
                || routeMetadata.route() == null
                || endpoints == null) {
            return List.of();
        }

        // First filter based on method:
        List<Endpoint> exactMethodMatches = new ArrayList<>();
        List<Endpoint> possible = new ArrayList<>();
        for (Endpoint endpoint : endpoints) {
            if (endpoint.getMethod().equals(routeMetadata.method())) {
                exactMethodMatches.add(endpoint);
            } else if ("*".equals(endpoint.getMethod())) {
                possible.add(endpoint);
            }
        }
        // Make sure the exact matches come first:
        possible.addAll(0, exactMethodMatches);

        String path = tryParseUrlPath(routeMetadata.url());
        if (path == null) {
            return List.of();
        }

        List<RouteCandidate> candidates = new ArrayList<>(3);
        String route = routeMetadata.route();
        candidates.add(new RouteCandidate(route, matchRouteAndPath(possible, route, path)));

        if (hasDotSegments(path)) {
            String resolvedPath = resolveDotSegments(path);
            String resolvedRoute = buildRouteFromPath(resolvedPath);
            candidates.add(new RouteCandidate(resolvedRoute, matchRouteAndPath(possible, resolvedRoute, resolvedPath)));
        }

        String rawPath = extractRawPath(routeMetadata.url());
        if (!path.equals(rawPath)) {
            String rawRoute = buildRouteFromPath(rawPath);
            candidates.add(new RouteCandidate(rawRoute, matchRouteAndPath(possible, rawRoute, rawPath)));
        }

        return candidates;
    }

    private static List<Endpoint> matchRouteAndPath(List<Endpoint> possible, String route, String path) {
        // Keep literal endpoint rules eligible even when route discovery replaces a segment with a parameter.
        List<Endpoint> results = new ArrayList<>();
        for (Endpoint endpoint : possible) {
            if (endpoint.getRoute().equals(route) || matchesLiteralPath(endpoint.getRoute(), path)) {
                results.add(endpoint);
            }
        }

        List<Endpoint> wildcards = new ArrayList<>();
        for (Endpoint endpoint : possible) {
            if (endpoint.getRoute().contains("*")) {
                wildcards.add(endpoint);
            }
        }

        wildcards.sort((e1, e2) -> Integer.compare(
                e2.getRoute().split("\\*").length - 1, e1.getRoute().split("\\*").length - 1));

        for (Endpoint wildcard : wildcards) {
            String regexString = "^" + wildcard.getRoute().replace("*", "(.*)") + "/?$";
            Pattern regex = Pattern.compile(regexString, Pattern.CASE_INSENSITIVE);

            if (regex.matcher(path).matches()) {
                results.add(wildcard);
            }
        }

        return results;
    }

    public static boolean matchesLiteralPath(String route, String path) {
        if (path == null) {
            return false;
        }
        if (route.equals(path)) {
            return true;
        }
        // Route discovery removes the trailing slash from non-root paths.
        return path.length() > 1 && path.endsWith("/") && route.equals(path.substring(0, path.length() - 1));
    }
}
