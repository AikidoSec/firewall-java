package dev.aikido.agent_api.background;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

import com.google.gson.JsonParser;
import dev.aikido.agent_api.background.cloud.SSEParser;
import dev.aikido.agent_api.background.cloud.api.ReportingApiHTTP;
import dev.aikido.agent_api.storage.SidequestWatchlist;
import java.util.Optional;
import java.util.concurrent.ScheduledExecutorService;
import org.junit.jupiter.api.Test;

class SidequestConfigTaskTest {
    private final ReportingApiHTTP api = mock(ReportingApiHTTP.class);
    private final SidequestWatchlist watchlist = new SidequestWatchlist();
    private final SidequestConfigTask task =
            new SidequestConfigTask(api, mock(ScheduledExecutorService.class), watchlist);

    @Test
    void appliesIpChangesFromTheSseHandler() {
        when(api.fetchSidequestConfig())
                .thenReturn(Optional.of(JsonParser.parseString("""
                {"enabled":true,"updatedAt":1,"sidequestIPs":["192.0.2.1"],
                 "responseTimeoutMs":200,"maxBodySizeBytes":1024,"maxInflightRequests":2}
                """).getAsJsonObject()));
        task.start();
        var sse = new RealtimeSSETask(null, api, task);

        sse.onEvent(new SSEParser.Event("sidequest-ips-changed", """
                {"updatedAt":2,"added":["192.0.2.2"],"removed":["192.0.2.1"]}
                """));

        assertFalse(watchlist.isSidequestIp("192.0.2.1"));
        assertTrue(watchlist.isSidequestIp("192.0.2.2"));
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
}
