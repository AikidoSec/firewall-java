package dev.aikido.agent_api.background;

import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.*;

import com.google.gson.JsonParser;
import dev.aikido.agent_api.background.cloud.SSEParser;
import dev.aikido.agent_api.background.cloud.api.ReportingApiHTTP;
import dev.aikido.agent_api.storage.SidequestWatchlist;
import dev.aikido.agent_api.storage.SidequestWatchlist.IpChangeResult;
import java.util.Optional;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;

class SidequestConfigTaskTest {
    private static final String IP_DELTA = """
            {"updatedAt":2,"added":["192.0.2.2"],"removed":["192.0.2.1"]}
            """;
    private final ReportingApiHTTP api = mock(ReportingApiHTTP.class);
    private final SidequestWatchlist watchlist = mock(SidequestWatchlist.class);
    private final ScheduledExecutorService scheduler = mock(ScheduledExecutorService.class);
    private final AtomicLong nanoTime = new AtomicLong();
    private final SidequestConfigTask task = new SidequestConfigTask(api, scheduler, watchlist, nanoTime::get);

    @Test
    void appliesIpChangesFromTheSseHandler() {
        var sse = new RealtimeSSETask(null, api, task);
        var delta = JsonParser.parseString(IP_DELTA).getAsJsonObject();
        when(watchlist.applyIpChanges(delta)).thenReturn(IpChangeResult.APPLIED);

        sse.onEvent(new SSEParser.Event("sidequest-ips-changed", IP_DELTA));

        verify(watchlist).applyIpChanges(delta);
        verifyNoInteractions(scheduler);
    }

    @Test
    void ipDeltaWithoutBaselineQueuesAFullRefreshAfterStartupFailure() {
        var delta = JsonParser.parseString(IP_DELTA).getAsJsonObject();
        var config =
                JsonParser.parseString("{\"enabled\":true,\"updatedAt\":2}").getAsJsonObject();
        when(watchlist.applyIpChanges(delta)).thenReturn(IpChangeResult.MISSING_BASELINE);
        when(api.fetchSidequestConfig()).thenReturn(Optional.empty()).thenReturn(Optional.of(config));
        task.start();
        var sse = new RealtimeSSETask(null, api, task);
        var event = new SSEParser.Event("sidequest-ips-changed", IP_DELTA);

        nanoTime.set(TimeUnit.SECONDS.toNanos(5));
        sse.onEvent(event);
        sse.onEvent(event);

        var refresh = ArgumentCaptor.forClass(Runnable.class);
        verify(scheduler).scheduleWithFixedDelay(task, 60L, 60L, TimeUnit.SECONDS);
        verify(scheduler).schedule(refresh.capture(), eq(TimeUnit.SECONDS.toNanos(4)), eq(TimeUnit.NANOSECONDS));
        verifyNoMoreInteractions(scheduler);
        verify(api).fetchSidequestConfig();

        nanoTime.set(TimeUnit.SECONDS.toNanos(9));
        refresh.getValue().run();
        verify(watchlist).applyConfig(config);
    }

    @Test
    void ignoredOrMalformedIpDeltasDoNotQueueARefresh() {
        when(watchlist.applyIpChanges(JsonParser.parseString(IP_DELTA).getAsJsonObject()))
                .thenReturn(IpChangeResult.IGNORED);

        task.onIpsChanged(IP_DELTA);
        task.onIpsChanged("{");

        verifyNoInteractions(scheduler);
    }

    @Test
    void pollsWhenEnabledWithoutWaitingForBackoff() {
        when(watchlist.isEnabled()).thenReturn(true);
        task.start();
        task.run();
        verify(api, times(2)).fetchSidequestConfig();
    }

    @Test
    void coalescesThrottledEventsWithoutExtendingTheWindow() {
        task.start();
        nanoTime.set(TimeUnit.SECONDS.toNanos(5));
        task.scheduleEventRefresh();
        nanoTime.set(TimeUnit.SECONDS.toNanos(8));
        task.scheduleEventRefresh();

        var refresh = ArgumentCaptor.forClass(Runnable.class);
        verify(scheduler).scheduleWithFixedDelay(task, 60L, 60L, TimeUnit.SECONDS);
        verify(scheduler).schedule(refresh.capture(), eq(TimeUnit.SECONDS.toNanos(4)), eq(TimeUnit.NANOSECONDS));
        verifyNoMoreInteractions(scheduler);
        verify(api).fetchSidequestConfig();

        nanoTime.set(TimeUnit.SECONDS.toNanos(9));
        refresh.getValue().run();
        verify(api, times(2)).fetchSidequestConfig();
        task.scheduleEventRefresh();
        verify(scheduler).schedule(any(Runnable.class), eq(TimeUnit.SECONDS.toNanos(9)), eq(TimeUnit.NANOSECONDS));
    }

    @Test
    void pollingSurvivesAConfigApplicationFailure() {
        var config = JsonParser.parseString("{\"enabled\":true}").getAsJsonObject();
        when(api.fetchSidequestConfig()).thenReturn(Optional.empty()).thenReturn(Optional.of(config));
        when(watchlist.applyConfig(config))
                .thenThrow(new IllegalStateException("test failure"))
                .thenReturn(true);
        task.start();
        nanoTime.set(TimeUnit.MINUTES.toNanos(10));

        var poll = ArgumentCaptor.forClass(Runnable.class);
        verify(scheduler).scheduleWithFixedDelay(poll.capture(), eq(60L), eq(60L), eq(TimeUnit.SECONDS));
        poll.getValue().run();
        poll.getValue().run();

        verify(watchlist, times(2)).applyConfig(config);
    }

    @Test
    void schedulesPollingAfterAStartupRefreshFailure() {
        when(api.fetchSidequestConfig()).thenThrow(new IllegalStateException("test failure"));
        task.start();
        verify(scheduler).scheduleWithFixedDelay(task, 60L, 60L, TimeUnit.SECONDS);
    }

    @Test
    void backsOffWhenConfigIsUnavailable() {
        when(api.fetchSidequestConfig()).thenReturn(Optional.empty());
        task.start();
        task.run();
        verify(api).fetchSidequestConfig();
    }

    @Test
    void pollsAtTheNormalCadenceUntilTheMissingBaselineIsRecovered() {
        var olderConfig =
                JsonParser.parseString("{\"enabled\":false,\"updatedAt\":2}").getAsJsonObject();
        var currentConfig =
                JsonParser.parseString("{\"enabled\":false,\"updatedAt\":3}").getAsJsonObject();
        String newerDelta = """
                {"updatedAt":3,"added":["192.0.2.3"],"removed":[]}
                """;
        when(api.fetchSidequestConfig())
                .thenReturn(Optional.empty())
                .thenReturn(Optional.of(olderConfig))
                .thenReturn(Optional.of(currentConfig));
        when(watchlist.applyIpChanges(any())).thenReturn(IpChangeResult.MISSING_BASELINE);
        when(watchlist.needsBaselineRefresh()).thenReturn(true, false);
        when(watchlist.applyConfig(currentConfig)).thenReturn(true);
        task.start();
        task.onIpsChanged(IP_DELTA);
        task.onIpsChanged(newerDelta);

        var refresh = ArgumentCaptor.forClass(Runnable.class);
        verify(scheduler).schedule(refresh.capture(), eq(TimeUnit.SECONDS.toNanos(9)), eq(TimeUnit.NANOSECONDS));
        nanoTime.set(TimeUnit.SECONDS.toNanos(9));
        refresh.getValue().run();

        nanoTime.set(TimeUnit.SECONDS.toNanos(60));
        task.run();
        nanoTime.set(TimeUnit.SECONDS.toNanos(120));
        task.run();

        verify(api, times(3)).fetchSidequestConfig();
        verify(watchlist).applyConfig(olderConfig);
        verify(watchlist).applyConfig(currentConfig);
    }

    @Test
    void configEventsDoNotWaitForAnInProgressFetch() throws Exception {
        var fetchStarted = new CountDownLatch(1);
        var finishFetch = new CountDownLatch(1);
        var eventFetchStarted = new CountDownLatch(1);
        when(api.fetchSidequestConfig())
                .thenAnswer(invocation -> {
                    fetchStarted.countDown();
                    assertTrue(finishFetch.await(5, TimeUnit.SECONDS));
                    return Optional.empty();
                })
                .thenAnswer(invocation -> {
                    eventFetchStarted.countDown();
                    return Optional.empty();
                });
        var threads = Executors.newFixedThreadPool(2);
        var eventScheduler = Executors.newSingleThreadScheduledExecutor();
        var runningTask = new SidequestConfigTask(api, eventScheduler, watchlist, nanoTime::get);
        try {
            var fetch = threads.submit(runningTask::start);
            assertTrue(fetchStarted.await(5, TimeUnit.SECONDS));
            nanoTime.set(TimeUnit.SECONDS.toNanos(9));
            threads.submit(runningTask::scheduleEventRefresh).get(2, TimeUnit.SECONDS);
            finishFetch.countDown();
            fetch.get(5, TimeUnit.SECONDS);
            assertTrue(eventFetchStarted.await(5, TimeUnit.SECONDS));
        } finally {
            finishFetch.countDown();
            threads.shutdownNow();
            eventScheduler.shutdownNow();
        }
    }
}
