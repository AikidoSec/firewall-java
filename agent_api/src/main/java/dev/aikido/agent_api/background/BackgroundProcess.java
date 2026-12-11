package dev.aikido.agent_api.background;

import static dev.aikido.agent_api.helpers.env.Endpoints.getAikidoAPIEndpoint;

import dev.aikido.agent_api.background.cloud.RealtimeAPI;
import dev.aikido.agent_api.background.cloud.RealtimeSSEAPI;
import dev.aikido.agent_api.background.cloud.api.APIResponse;
import dev.aikido.agent_api.background.cloud.api.ReportingApi;
import dev.aikido.agent_api.background.cloud.api.ReportingApiHTTP;
import dev.aikido.agent_api.background.cloud.api.events.Started;
import dev.aikido.agent_api.helpers.env.FeatureFlags;
import dev.aikido.agent_api.helpers.env.Token;
import dev.aikido.agent_api.helpers.logging.LogManager;
import dev.aikido.agent_api.helpers.logging.Logger;
import dev.aikido.agent_api.sidequest.Sidequest;
import dev.aikido.agent_api.storage.ServiceConfigStore;
import dev.aikido.agent_api.storage.SidequestWatchlist;
import java.util.Optional;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ThreadFactory;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

public class BackgroundProcess extends Thread {
    private static final int API_TIMEOUT = 10; // 10 seconds
    private static final int POLLING_INTERVAL_SECONDS = 60; // Check for realtime config changes every 1 minute
    private static final int FIRST_HEARTBEAT_INTERVAL_SECONDS = 30;
    private static final int SECOND_HEARTBEAT_INTERVAL_SECONDS = 120;
    private static final int SCHEDULER_POOL_SIZE = 3;
    private final Token token;
    private final ScheduledExecutorService scheduler = createScheduler();
    private static final Logger logger = LogManager.getLogger(BackgroundProcess.class);

    public BackgroundProcess(String name, Token token) {
        super(name);
        this.token = token;
    }

    @Override
    public void run() {
        if (!Thread.currentThread().isDaemon() && token == null) {
            return; // Can only run if thread is daemon and token needs to be defined.
        }
        logger.trace("Starting agent thread: %s", Thread.currentThread());

        ReportingApiHTTP api = new ReportingApiHTTP(getAikidoAPIEndpoint(token), API_TIMEOUT, token);
        RealtimeAPI realtimeApi = new RealtimeAPI(token);
        SidequestConfigTask sidequest = null;
        if (token != null) {
            Sidequest.useApi(api);
            sidequest = new SidequestConfigTask(api, scheduler, SidequestWatchlist.getInstance());
            sidequest.start();
        }

        // make api calls on start
        Optional<APIResponse> res = api.report(Started.get());
        res.ifPresent(ServiceConfigStore::updateFromAPIResponse);
        // Fetch blocked lists using separate API call
        Optional<ReportingApi.APIListsResponse> listsRes = api.fetchBlockedLists();
        listsRes.ifPresent(ServiceConfigStore::updateFromAPIListsResponse);

        // Schedule tasks using ScheduledExecutorService
        scheduler.scheduleAtFixedRate(
                new RealtimeTask(realtimeApi, api),
                POLLING_INTERVAL_SECONDS,
                POLLING_INTERVAL_SECONDS,
                TimeUnit.SECONDS);
        scheduler.scheduleAtFixedRate(new AttackQueueConsumerTask(api), 0, 2, TimeUnit.SECONDS);

        // Start heartbeats
        scheduler.schedule(
                createHeartbeatTask(api, scheduler, true), FIRST_HEARTBEAT_INTERVAL_SECONDS, TimeUnit.SECONDS);

        boolean realtimeEnabled =
                FeatureFlags.AIKIDO_FEATURE_SSE.isEnabled() || ServiceConfigStore.isRealtimeUpdatesEnabled();
        if (token != null && realtimeEnabled) {
            new RealtimeSSETask(new RealtimeSSEAPI(token), api, sidequest).start();
        }
    }

    static ScheduledExecutorService createScheduler() {
        return Executors.newScheduledThreadPool(SCHEDULER_POOL_SIZE, daemonThreadFactory());
    }

    // Daemon threads, so Zen never keeps the JVM alive after the application's main thread has finished.
    // Builds on the default factory so threads keep its normal priority instead of inheriting the caller's.
    private static ThreadFactory daemonThreadFactory() {
        ThreadFactory defaultFactory = Executors.defaultThreadFactory();
        AtomicInteger threadCount = new AtomicInteger();
        return task -> {
            Thread thread = defaultFactory.newThread(task);
            thread.setName("zen-background-" + threadCount.incrementAndGet());
            thread.setDaemon(true);
            return thread;
        };
    }

    public void shutdown() {
        scheduler.shutdownNow();
    }

    static Runnable createHeartbeatTask(ReportingApiHTTP api, ScheduledExecutorService scheduler, boolean initial) {
        return () -> {
            new HeartbeatTask(api).run();
            long nextIntervalInMS;
            if (initial) {
                nextIntervalInMS = TimeUnit.SECONDS.toMillis(SECOND_HEARTBEAT_INTERVAL_SECONDS);
            } else {
                nextIntervalInMS = ServiceConfigStore.getConfig().getHeartbeatIntervalInMS();
            }
            scheduler.schedule(createHeartbeatTask(api, scheduler, false), nextIntervalInMS, TimeUnit.MILLISECONDS);
        };
    }
}
