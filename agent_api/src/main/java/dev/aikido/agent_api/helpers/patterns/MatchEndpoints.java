package dev.aikido.agent_api.helpers.patterns;

import static dev.aikido.agent_api.helpers.url.BuildRouteFromUrl.buildRouteFromPath;
import static dev.aikido.agent_api.helpers.url.UrlParser.hasDotSegments;
import static dev.aikido.agent_api.helpers.url.UrlParser.resolveDotSegments;
import static dev.aikido.agent_api.helpers.url.UrlParser.tryParseUrlPath;

import dev.aikido.agent_api.background.Endpoint;
import dev.aikido.agent_api.context.RouteMetadata;
import java.util.ArrayList;
import java.util.List;
import java.util.regex.Pattern;

public final class MatchEndpoints {
    private MatchEndpoints() {}

    public record RouteCandidate(String route, List<Endpoint> matches) {}

    public static List<Endpoint> matchEndpoints(RouteMetadata routeMetadata, List<Endpoint> endpoints) {
        List<RouteCandidate> candidates = matchEndpointCandidates(routeMetadata, endpoints);
        if (candidates.isEmpty()) {
            return null;
        }

        List<Endpoint> results = candidates.get(0).matches();
        if (candidates.size() == 2) {
            for (Endpoint endpoint : candidates.get(1).matches()) {
                if (!results.contains(endpoint)) {
                    results.add(endpoint);
                }
            }
        }

        return results.isEmpty() ? null : results;
    }

    /**
     * Returns the literal route candidate first, followed by the resolved route candidate when applicable.
     * A path with dot segments can be handled literally by the framework or resolved by the container before dispatch.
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

        // Parse URL:
        String path = tryParseUrlPath(routeMetadata.url());
        if (path == null) {
            return List.of();
        }

        String literalRoute = routeMetadata.route();
        var literal = new RouteCandidate(literalRoute, matchRouteAndPath(possible, literalRoute, path));
        if (!hasDotSegments(path)) {
            return List.of(literal);
        }

        String resolvedPath = resolveDotSegments(path);
        String resolvedRoute = buildRouteFromPath(resolvedPath);
        return List.of(
                literal, new RouteCandidate(resolvedRoute, matchRouteAndPath(possible, resolvedRoute, resolvedPath)));
    }

    private static List<Endpoint> matchRouteAndPath(List<Endpoint> possible, String route, String path) {
        // If routes match exact add to results
        List<Endpoint> results = new ArrayList<>();
        for (Endpoint endpoint : possible) {
            if (endpoint.getRoute().equals(route)) {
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
}
