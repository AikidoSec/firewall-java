package dev.aikido.agent_api.background;

import com.google.gson.JsonParser;
import dev.aikido.agent_api.background.cloud.api.ReportingApiHTTP;
import dev.aikido.agent_api.helpers.logging.LogManager;
import dev.aikido.agent_api.helpers.logging.Logger;
import dev.aikido.agent_api.storage.SidequestWatchlist;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;

final class SidequestConfigTask implements Runnable {
    private static final Logger logger = LogManager.getLogger(SidequestConfigTask.class);
    private static final long POLL_INTERVAL_SECONDS = 60;
    private static final long UNAVAILABLE_POLL_INTERVAL_NANOS = TimeUnit.MINUTES.toNanos(10);
    private static final long EVENT_REFRESH_THROTTLE_NANOS = TimeUnit.SECONDS.toNanos(9);

    private final ReportingApiHTTP api;
    private final ScheduledExecutorService scheduler;
    private final SidequestWatchlist watchlist;
    private final AtomicLong lastEventRefreshAt = new AtomicLong();
    private volatile long nextPollAt;

    SidequestConfigTask(ReportingApiHTTP api, ScheduledExecutorService scheduler, SidequestWatchlist watchlist) {
        this.api = api;
        this.scheduler = scheduler;
        this.watchlist = watchlist;
    }

    void start() {
        lastEventRefreshAt.set(System.nanoTime());
        refresh();
        scheduler.scheduleWithFixedDelay(this, POLL_INTERVAL_SECONDS, POLL_INTERVAL_SECONDS, TimeUnit.SECONDS);
    }

    @Override
    public void run() {
        if (watchlist.isEnabled() || System.nanoTime() - nextPollAt >= 0) {
            refresh();
        }
    }

    private synchronized void refresh() {
        // Serialize poll and SSE-triggered fetches. The SSE receiver only updates its atomic throttle.
        api.fetchSidequestConfig().ifPresent(config -> {
            if (watchlist.applyConfig(config)) {
                logger.debug("Sidequest config updated");
            }
        });
        nextPollAt = System.nanoTime() + UNAVAILABLE_POLL_INTERVAL_NANOS;
    }

    void onConfigUpdated() {
        long now = System.nanoTime();
        long lastRefresh = lastEventRefreshAt.get();
        if (now - lastRefresh >= EVENT_REFRESH_THROTTLE_NANOS && lastEventRefreshAt.compareAndSet(lastRefresh, now)) {
            scheduler.execute(this::refresh);
        }
    }

    void onIpsChanged(String data) {
        try {
            if (watchlist.applyIpChanges(JsonParser.parseString(data).getAsJsonObject())) {
                logger.debug("Sidequest watchlist updated via SSE");
            }
        } catch (RuntimeException e) {
            logger.debug("Ignoring malformed Sidequest SSE event");
        }
    }
}
