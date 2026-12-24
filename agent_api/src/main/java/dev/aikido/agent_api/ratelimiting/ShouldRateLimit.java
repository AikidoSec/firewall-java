package dev.aikido.agent_api.ratelimiting;

import static dev.aikido.agent_api.helpers.patterns.MatchEndpoints.matchEndpoints;
import static dev.aikido.agent_api.helpers.url.UrlParser.tryParseUrlPath;
import static dev.aikido.agent_api.ratelimiting.RateLimitedEndpointFinder.getRateLimitedEndpoint;

import dev.aikido.agent_api.background.Endpoint;
import dev.aikido.agent_api.context.RouteMetadata;
import dev.aikido.agent_api.context.User;
import dev.aikido.agent_api.helpers.net.IPValidator;
import dev.aikido.agent_api.storage.RateLimiterStore;
import dev.aikido.agent_api.storage.ServiceConfigStore;
import inet.ipaddr.IPAddressString;
import inet.ipaddr.ipv6.IPv6Address;
import java.util.List;

public final class ShouldRateLimit {

    private static final RateLimitDecision NO_RATE_LIMIT = new RateLimitDecision(false, null, 0);

    private ShouldRateLimit() {}

    public record RateLimitDecision(boolean block, String trigger, long retryAfterSeconds) {
        public RateLimitDecision(boolean block, String trigger) {
            this(block, trigger, 0);
        }
    }

    public static RateLimitDecision shouldRateLimit(
            RouteMetadata routeMetadata, User user, String rateLimitGroup, String remoteAddress) {
        if (routeMetadata == null) {
            return NO_RATE_LIMIT;
        }

        List<Endpoint> endpoints = ServiceConfigStore.getConfig().getEndpoints();
        List<Endpoint> matches = matchEndpoints(routeMetadata, endpoints);
        // Alternate path candidates may match rules, but they don't establish which handler will run.
        Endpoint rateLimitedEndpoint = getRateLimitedEndpoint(
                matches, routeMetadata.route(), tryParseUrlPath(routeMetadata.url()), routeMetadata.method());
        if (rateLimitedEndpoint == null) {
            return NO_RATE_LIMIT;
        }

        if (user != null && ServiceConfigStore.getConfig().isUserExcludedFromRateLimiting(user.id())) {
            return NO_RATE_LIMIT;
        }

        long windowSizeInMS = rateLimitedEndpoint.getRateLimiting().windowSizeInMS();
        long maxRequests = rateLimitedEndpoint.getRateLimiting().maxRequests();

        // First check the group, then the user and finally the IP in that order.
        if (rateLimitGroup != null) {
            String key = getKeyForRateLimitGroup(rateLimitedEndpoint, rateLimitGroup);
            return recordRequestAndDecide(key, "group", windowSizeInMS, maxRequests);
        }
        if (user != null) {
            String key = getKeyForUser(rateLimitedEndpoint, user);
            return recordRequestAndDecide(key, "user", windowSizeInMS, maxRequests);
        }
        if (remoteAddress != null && !remoteAddress.isEmpty()) {
            String key = getKeyForIp(rateLimitedEndpoint, remoteAddress);
            return recordRequestAndDecide(key, "ip", windowSizeInMS, maxRequests);
        }
        return NO_RATE_LIMIT;
    }

    private static RateLimitDecision recordRequestAndDecide(
            String key, String trigger, long windowSizeInMS, long maxRequests) {
        long retryAfterSeconds = RateLimiterStore.getRetryAfterSeconds(key, windowSizeInMS, maxRequests);
        return retryAfterSeconds == 0
                ? NO_RATE_LIMIT
                : new RateLimitDecision(true, trigger, Math.max(0, retryAfterSeconds));
    }

    // Helpers to abstract the key creation logic
    private static String getKeyForRateLimitGroup(Endpoint endpoint, String groupId) {
        // `{method}:{route}:group:{groupId}`
        return String.format("%s:%s:group:%s", endpoint.getMethod(), endpoint.getRoute(), groupId);
    }

    private static String getKeyForUser(Endpoint endpoint, User user) {
        // `{method}:{route}:user:{userId}`
        return String.format("%s:%s:user:%s", endpoint.getMethod(), endpoint.getRoute(), user.id());
    }

    private static String getKeyForIp(Endpoint endpoint, String ip) {
        return String.format("%s:%s:%s", endpoint.getMethod(), endpoint.getRoute(), getIpBucket(ip));
    }

    private static String getIpBucket(String ip) {
        if (IPValidator.isIP(ip, "6")) {
            if (new IPAddressString(ip).getAddress() instanceof IPv6Address address) {
                if (address.isIPv4Mapped()) {
                    return "ip:" + address.getEmbeddedIPv4Address().toCanonicalString();
                }
                return "ipv6-subnet:" + address.removeZone().toPrefixBlock(64).toCanonicalString();
            }
        }
        return "ip:" + ip;
    }
}
