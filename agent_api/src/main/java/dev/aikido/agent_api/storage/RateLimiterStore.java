package dev.aikido.agent_api.storage;

import dev.aikido.agent_api.helpers.logging.LogManager;
import dev.aikido.agent_api.helpers.logging.Logger;
import dev.aikido.agent_api.ratelimiting.SlidingWindowRateLimiter;
import java.util.concurrent.locks.ReentrantLock;

public final class RateLimiterStore {
    private static final Logger logger = LogManager.getLogger(RateLimiterStore.class);
    private static final ReentrantLock mutex = new ReentrantLock();
    private static final SlidingWindowRateLimiter rateLimiter = new SlidingWindowRateLimiter(
            /*maxItems:*/ 5000, /*TTL in ms:*/ 120 * 60 * 1000 // 120 minutes
            );

    private RateLimiterStore() {}

    public static boolean isAllowed(String key, long windowSizeInMS, long maxRequests) {
        return getRetryAfterSeconds(key, windowSizeInMS, maxRequests) == 0;
    }

    /** Returns zero if allowed, a positive retry delay in seconds, or a negative value if no retry can succeed. */
    public static long getRetryAfterSeconds(String key, long windowSizeInMS, long maxRequests) {
        mutex.lock();
        try {
            logger.trace("Checking rate-limiting for: %s", key);
            return rateLimiter.getRetryAfterSeconds(key, windowSizeInMS, maxRequests);
        } catch (Throwable e) {
            logger.debug("Error occurred checking rate-limiting for %s, %s", key, e.getMessage());
            return 0;
        } finally {
            mutex.unlock();
        }
    }

    public static void clear() {
        mutex.lock();
        try {
            rateLimiter.clear();
        } catch (Throwable e) {
            logger.debug("Clearing of rate-limiter failed: %s", e.getMessage());
        } finally {
            mutex.unlock();
        }
    }
}
