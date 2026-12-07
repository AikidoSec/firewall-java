package dev.aikido.agent_api.background;

import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.*;

import com.google.gson.JsonParser;
import dev.aikido.agent_api.background.cloud.SSEParser;
import dev.aikido.agent_api.background.cloud.api.ReportingApiHTTP;
import dev.aikido.agent_api.storage.SidequestWatchlist;
import java.util.Optional;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.Test;

class SidequestConfigTaskTest {
    private final ReportingApiHTTP api = mock(ReportingApiHTTP.class);
    private final SidequestWatchlist watchlist = mock(SidequestWatchlist.class);
    private final SidequestConfigTask task =
            new SidequestConfigTask(api, mock(ScheduledExecutorService.class), watchlist);

    @Test
    void appliesIpChangesFromTheSseHandler() {
        when(watchlist.isEnabled()).thenReturn(true);
        task.start();
        var sse = new RealtimeSSETask(null, api, task);

        sse.onEvent(new SSEParser.Event("sidequest-ips-changed", """
                {"updatedAt":2,"added":["192.0.2.2"],"removed":["192.0.2.1"]}
                """));

        verify(watchlist).applyIpChanges(JsonParser.parseString("""
                {"updatedAt":2,"added":["192.0.2.2"],"removed":["192.0.2.1"]}
                """).getAsJsonObject());
        task.run();
        verify(api, times(2)).fetchSidequestConfig();
    }

    @Test
    void backsOffWhenConfigIsUnavailable() {
        when(api.fetchSidequestConfig()).thenReturn(Optional.empty());
        task.start();
        task.run();
        verify(api).fetchSidequestConfig();
    }

    @Test
    void configEventsDoNotWaitForAnInProgressFetch() throws Exception {
        var fetchStarted = new CountDownLatch(1);
        var finishFetch = new CountDownLatch(1);
        when(api.fetchSidequestConfig()).thenAnswer(invocation -> {
            fetchStarted.countDown();
            assertTrue(finishFetch.await(5, TimeUnit.SECONDS));
            return Optional.empty();
        });
        var threads = Executors.newFixedThreadPool(2);
        try {
            var fetch = threads.submit(task::start);
            assertTrue(fetchStarted.await(5, TimeUnit.SECONDS));
            threads.submit(task::onConfigUpdated).get(2, TimeUnit.SECONDS);
            finishFetch.countDown();
            fetch.get(5, TimeUnit.SECONDS);
        } finally {
            finishFetch.countDown();
            threads.shutdownNow();
        }
    }
}
