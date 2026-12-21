package dev.aikido.agent_api;

import dev.aikido.agent_api.context.Context;
import dev.aikido.agent_api.context.ContextObject;
import dev.aikido.agent_api.context.User;
import dev.aikido.agent_api.ratelimiting.ShouldRateLimit;
import dev.aikido.agent_api.storage.ServiceConfigStore;
import dev.aikido.agent_api.storage.ServiceConfiguration;
import dev.aikido.agent_api.storage.statistics.StatisticsStore;

public final class ShouldBlockRequest {
    private ShouldBlockRequest() {}

    private static final ShouldBlockRequestResult NO_BLOCK = new ShouldBlockRequestResult(false, null);

    /**
     * shouldBlockRequest() checks user-blocking and rate-limiting.
     * Repeated calls recheck the current user and reuse the first rate-limit decision.
     * Set the user and rate-limit group before the first call so the limiter uses the intended bucket.
     * Returns {
     *      block: boolean,
     *      data: {
     *          type: "blocked" | "ratelimited",
     *          trigger: "ip" | "user" | "group",
     *          ip?: string,
     *          retryAfterSeconds: long (zero when there is no retry delay)
     *      }
     *  }
     */
    public static ShouldBlockRequestResult shouldBlockRequest() {
        ContextObject context = Context.get();
        if (context == null) {
            return NO_BLOCK;
        }

        // These indicators allow us to check in core whether the middleware is installed correctly,
        // and to display a warning when a user or group is set after this has run.
        context.setExecutedMiddleware(true);
        ServiceConfigStore.setMiddlewareInstalled(true);

        ServiceConfiguration config = ServiceConfigStore.getConfig();
        /* User blocking allows customers to easily take action when attacks are coming from specific accounts. */
        User currentUser = context.getUser();
        if (currentUser != null && config.isUserBlocked(currentUser.id())) {
            BlockedRequestResult blockedRequestResult = new BlockedRequestResult(
                    /* type */ "blocked", /* trigger */ "user", /* ip */ context.getRemoteAddress());
            return new ShouldBlockRequestResult(true, blockedRequestResult);
        }

        return context.getOrEvaluateRateLimitDecision(() -> evaluateRateLimitDecision(context, currentUser));
    }

    private static ShouldBlockRequestResult evaluateRateLimitDecision(ContextObject context, User user) {
        // Rate-limiting for group, user, or IP.
        ShouldRateLimit.RateLimitDecision rateLimitDecision = ShouldRateLimit.shouldRateLimit(
                context.getRouteMetadata(), user, context.getRateLimitGroup(), context.getRemoteAddress());
        if (rateLimitDecision.block()) {
            StatisticsStore.incrementRateLimitedStats();
            BlockedRequestResult blockedRequestResult = new BlockedRequestResult(
                    /* type */ "ratelimited",
                    /* trigger */ rateLimitDecision.trigger(),
                    /* ip */ context.getRemoteAddress(),
                    rateLimitDecision.retryAfterSeconds());
            return new ShouldBlockRequestResult(true, blockedRequestResult);
        }

        return NO_BLOCK;
    }

    public record ShouldBlockRequestResult(boolean block, BlockedRequestResult data) {}

    public record BlockedRequestResult(String type, String trigger, String ip, long retryAfterSeconds) {
        public BlockedRequestResult(String type, String trigger, String ip) {
            this(type, trigger, ip, 0);
        }
    }
}
