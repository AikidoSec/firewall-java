package dev.aikido.agent_api.ratelimiting;

import java.util.ArrayList;
import java.util.List;

import static dev.aikido.agent_api.helpers.UnixTimeMS.getUnixTimeMS;

public class SlidingWindowRateLimiter implements RateLimiter {
    private static final long RETRY_NOT_POSSIBLE = -1;
    private final LRUCache<String, List<Long>> rateLimitedItems;

    public SlidingWindowRateLimiter(int maxItems, long timeToLiveInMs) {
        this.rateLimitedItems = new LRUCache<String, List<Long>>(maxItems, timeToLiveInMs);
    }

    @Override
    public void clear() {
        this.rateLimitedItems.clear();
    }

    @Override
    public boolean isAllowed(String key, long windowSizeInMs, long maxRequests) {
        return getRetryAfterSeconds(key, windowSizeInMs, maxRequests) == 0;
    }

    /** Returns zero if allowed, a positive retry delay in seconds, or a negative value if no retry can succeed. */
    public long getRetryAfterSeconds(String key, long windowSizeInMs, long maxRequests) {
        if (maxRequests < 1) {
            return RETRY_NOT_POSSIBLE;
        }

        long currentTime = getUnixTimeMS();
        List<Long> requestTimestamps = rateLimitedItems.get(key);
        if (requestTimestamps == null) {
            requestTimestamps = new ArrayList<>();
        }

        // clear entries that are not in the rate-limiting window anymore
        requestTimestamps.removeIf(entry -> entry <= currentTime - windowSizeInMs);

        // Ensure the number of entries exceeds maxRequests by only 1
        while (requestTimestamps.size() - 1L > maxRequests) {
            // We remove the oldest entry, since this one has become useless if the limit is already exceeded
            requestTimestamps.remove(0);
        }

        // Update entries by adding the new timestamp and storing it in the LRU Cache
        requestTimestamps.add(currentTime);
        rateLimitedItems.set(key, requestTimestamps);

        if (requestTimestamps.size() <= maxRequests) {
            return 0;
        }

        // Count blocked attempts too. Enough entries must expire to leave room for the next request.
        int lastEntryToExpire = requestTimestamps.size() - (int) maxRequests;
        long elapsedMs = currentTime - requestTimestamps.get(lastEntryToExpire);
        long remainingMs = Math.max(1, windowSizeInMs - elapsedMs);
        return 1 + (remainingMs - 1) / 1000;
    }
}
