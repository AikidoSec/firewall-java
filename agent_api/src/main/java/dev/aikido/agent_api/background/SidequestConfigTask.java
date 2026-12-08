package dev.aikido.agent_api.background;

import com.google.gson.JsonParser;
import dev.aikido.agent_api.background.cloud.api.ReportingApiHTTP;
import dev.aikido.agent_api.helpers.logging.LogManager;
import dev.aikido.agent_api.helpers.logging.Logger;
import dev.aikido.agent_api.storage.SidequestWatchlist;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.function.LongSupplier;

final class SidequestConfigTask implements Runnable {
    private static final Logger logger = LogManager.getLogger(SidequestConfigTask.class);
    private static final long POLL_INTERVAL_SECONDS = 60;
    private static final long UNAVAILABLE_POLL_INTERVAL_NANOS = TimeUnit.MINUTES.toNanos(10);
    private static final long EVENT_REFRESH_THROTTLE_NANOS = TimeUnit.SECONDS.toNanos(9);

    private final ReportingApiHTTP api;
    private final ScheduledExecutorService scheduler;
    private final SidequestWatchlist watchlist;
    private final LongSupplier nanoTime;
    private final Object eventRefreshLock = new Object();
    private long lastEventRefreshAt;
    private boolean eventRefreshPending;
    private volatile long nextPollAt;

    SidequestConfigTask(ReportingApiHTTP api, ScheduledExecutorService scheduler, SidequestWatchlist watchlist) {
        this(api, scheduler, watchlist, System::nanoTime);
    }

    SidequestConfigTask(
            ReportingApiHTTP api,
            ScheduledExecutorService scheduler,
            SidequestWatchlist watchlist,
            LongSupplier nanoTime) {
        this.api = api;
        this.scheduler = scheduler;
        this.watchlist = watchlist;
        this.nanoTime = nanoTime;
    }

    void start() {
        synchronized (eventRefreshLock) {
            lastEventRefreshAt = nanoTime.getAsLong();
        }
        refresh();
        scheduler.scheduleWithFixedDelay(this, POLL_INTERVAL_SECONDS, POLL_INTERVAL_SECONDS, TimeUnit.SECONDS);
    }

    @Override
    public void run() {
        if (watchlist.isEnabled() || watchlist.needsBaselineRefresh() || nanoTime.getAsLong() - nextPollAt >= 0) {
            refresh();
        }
    }

    private synchronized void refresh() {
        try {
            api.fetchSidequestConfig().ifPresent(config -> {
                if (watchlist.applyConfig(config)) {
                    logger.debug("Sidequest config updated");
                }
            });
            nextPollAt = nanoTime.getAsLong() + UNAVAILABLE_POLL_INTERVAL_NANOS;
        } catch (RuntimeException e) {
            logger.warn("Failed to refresh Sidequest config: %s", e.toString());
            nextPollAt = nanoTime.getAsLong();
        }
    }

    void scheduleEventRefresh() {
        synchronized (eventRefreshLock) {
            if (eventRefreshPending) {
                return;
            }
            long elapsed = nanoTime.getAsLong() - lastEventRefreshAt;
            long delay = Math.max(0, EVENT_REFRESH_THROTTLE_NANOS - elapsed);
            scheduler.schedule(this::refreshFromEvent, delay, TimeUnit.NANOSECONDS);
            eventRefreshPending = true;
        }
    }

    private synchronized void refreshFromEvent() {
        // Keep coalescing while waiting for an in-progress fetch; the SSE receiver never takes the fetch lock.
        synchronized (eventRefreshLock) {
            lastEventRefreshAt = nanoTime.getAsLong();
            eventRefreshPending = false;
        }
        refresh();
    }

    void onIpsChanged(String data) {
        SidequestWatchlist.IpChangeResult result;
        try {
            result = watchlist.applyIpChanges(JsonParser.parseString(data).getAsJsonObject());
        } catch (RuntimeException e) {
            logger.debug("Ignoring malformed Sidequest SSE event");
            return;
        }
        if (result == SidequestWatchlist.IpChangeResult.APPLIED) {
            logger.debug("Sidequest watchlist updated via SSE");
        } else if (result == SidequestWatchlist.IpChangeResult.MISSING_BASELINE) {
            scheduleEventRefresh();
        }
    }
}
