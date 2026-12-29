package dev.aikido.agent_api.collectors;

import static dev.aikido.agent_api.helpers.IPAccessController.ipAllowedToAccessRoute;
import static dev.aikido.agent_api.helpers.patterns.MatchEndpoints.matchEndpointCandidates;
import static dev.aikido.agent_api.storage.ServiceConfigStore.getConfig;

import dev.aikido.agent_api.context.Context;
import dev.aikido.agent_api.context.ContextObject;
import dev.aikido.agent_api.context.RouteMetadata;
import dev.aikido.agent_api.helpers.logging.LogManager;
import dev.aikido.agent_api.helpers.logging.Logger;
import dev.aikido.agent_api.storage.PendingHostnamesStore;
import dev.aikido.agent_api.storage.ServiceConfigStore;
import dev.aikido.agent_api.storage.ServiceConfiguration;
import dev.aikido.agent_api.storage.SidequestWatchlist;
import dev.aikido.agent_api.storage.statistics.StatisticsStore;

public final class WebRequestCollector {
    private WebRequestCollector() {}

    private static final Logger logger = LogManager.getLogger(WebRequestCollector.class);

    /**
     * This function gets called in the initial phases of a request.
     *
     * @param newContext is the new ContextObject that holds headers, query, ...
     *                   Also returns a response depending on blocking status :
     *                   1) If the IP is bypassed we just won't set the context object
     *                   2) IP allowed to access route (restricted /admin routes e.g.)
     *                   3) Blocked IP Lists: e.g. geo-blocking, crowdsec, ...
     *                   4) Sidequest IPs: IPs that caused an attack wave
     *                   5) UA Blocking: e.g. bot blocking, AI scraper blocking, ...
     */
    public static Res report(ContextObject newContext) {
        return report(newContext, true);
    }

    public static Res reportWithoutCounting(ContextObject newContext) {
        return report(newContext, false);
    }

    public static void countRequest(ContextObject context) {
        if (!Context.isBypassed() && !ServiceConfigStore.isExcludedFromRequestCount(context.getRoute())) {
            StatisticsStore.incrementHits();
        }
    }

    private static Res report(ContextObject newContext, boolean countImmediately) {
        ServiceConfiguration config = getConfig();

        // clear context
        Context.reset();

        // Flush pending hostnames on every context change to prevent the store from
        // growing unboundedly when a thread is reused across multiple requests.
        PendingHostnamesStore.clear();

        if (config.isIpBypassed(newContext.getRemoteAddress())) {
            Context.markBypassed();
            return null; // do not set context when the IP address is bypassed (zen = off)
        }

        Context.set(newContext);

        logger.debug("New context: %s", newContext);

        if (countImmediately) {
            countRequest(newContext);
        }

        Res endpointAllowlistRes =
                checkEndpointAllowlist(newContext.getRouteMetadata(), newContext.getRemoteAddress(), config);
        if (endpointAllowlistRes != null) return endpointAllowlistRes;

        Res blockedIpsRes = checkBlockedIps(newContext.getRemoteAddress());
        if (blockedIpsRes != null) return blockedIpsRes;

        Res sidequestIpRes = checkSidequestIp(newContext.getRemoteAddress());
        if (sidequestIpRes != null) return sidequestIpRes;

        Res blockedUARes = checkBlockedUserAgents(newContext.getHeader("user-agent"));
        if (blockedUARes != null) return blockedUARes;

        return null;
    }

    private static Res checkEndpointAllowlist(
            RouteMetadata routeMetadata, String remoteAddress, ServiceConfiguration config) {
        // Routing has not selected a handler yet, so each possible route must allow the IP independently.
        for (var candidate : matchEndpointCandidates(routeMetadata, config.getEndpoints())) {
            if (!ipAllowedToAccessRoute(remoteAddress, candidate.matches())) {
                String msg = "Your IP address is not allowed to access this resource.";
                msg += " (Your IP: " + remoteAddress + ")";
                return new Res(msg, 403);
            }
        }
        return null; // not blocked
    }

    private static Res checkBlockedIps(String remoteAddress) {
        ServiceConfiguration.BlockedResult ipBlocked = ServiceConfigStore.isIpBlocked(remoteAddress);
        if (ipBlocked.blocked()) {
            String msg = "Your IP address is blocked. Reason: " + ipBlocked.description();
            msg += " (Your IP: " + remoteAddress + ")";
            return new Res(msg, 403);
        }
        return null; // not blocked
    }

    private static Res checkSidequestIp(String remoteAddress) {
        if (SidequestWatchlist.getInstance().isSidequestIp(remoteAddress)) {
            String msg = "Your IP address is blocked due to suspicious activity.";
            msg += " (Your IP: " + remoteAddress + ")";
            return new Res(msg, 403);
        }
        return null; // not blocked
    }

    private static Res checkBlockedUserAgents(String userAgent) {
        if (userAgent == null || userAgent.isEmpty()) {
            return null; // not blocked
        }
        if (ServiceConfigStore.isBlockedUserAgent(userAgent)) {
            String msg = "You are not allowed to access this resource because you have been identified as a bot.";
            return new Res(msg, 403);
        }
        return null; // not blocked
    }

    public record Res(String msg, Integer status) {}
}
