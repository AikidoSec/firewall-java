package background;

import static org.mockito.Mockito.*;

import dev.aikido.agent_api.background.RealtimeSSETask;
import dev.aikido.agent_api.background.cloud.RealtimeSSEAPI;
import dev.aikido.agent_api.background.cloud.SSEParser;
import dev.aikido.agent_api.background.cloud.api.APIResponse;
import dev.aikido.agent_api.background.cloud.api.ReportingApiHTTP;
import dev.aikido.agent_api.helpers.env.Token;
import java.util.List;
import java.util.Optional;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

public class RealtimeSSETaskTest {
    private ReportingApiHTTP reportingApi;
    private RealtimeSSETask task;

    @BeforeEach
    public void setUp() {
        reportingApi = mock(ReportingApiHTTP.class);
        task = new RealtimeSSETask(new RealtimeSSEAPI(new Token("token")), reportingApi);
    }

    private APIResponse sampleConfig(long configUpdatedAt) {
        return new APIResponse(
                true,
                null,
                configUpdatedAt,
                List.of(),
                List.of(),
                List.of(),
                false,
                List.of(),
                true,
                true,
                List.of(),
                0);
    }

    @Test
    public void testIgnoresEventsThatAreNotConfigUpdated() {
        task.onEvent(new SSEParser.Event("ping", ""));

        verify(reportingApi, never()).fetchNewConfig();
    }

    @Test
    public void testIgnoresInvalidJsonPayload() {
        task.onEvent(new SSEParser.Event("config-updated", "not json"));

        verify(reportingApi, never()).fetchNewConfig();
    }

    @Test
    public void testIgnoresPayloadMissingConfigUpdatedAt() {
        task.onEvent(new SSEParser.Event("config-updated", "{\"foo\":\"bar\"}"));

        verify(reportingApi, never()).fetchNewConfig();
    }

    @Test
    public void testFetchesAndAppliesNewConfigOnNewerEvent() {
        when(reportingApi.fetchNewConfig()).thenReturn(Optional.of(sampleConfig(200)));
        when(reportingApi.fetchBlockedLists()).thenReturn(Optional.empty());

        task.onEvent(new SSEParser.Event("config-updated", "{\"configUpdatedAt\":200}"));

        verify(reportingApi, times(1)).fetchNewConfig();
        verify(reportingApi, times(1)).fetchBlockedLists();
    }

    @Test
    public void testIgnoresEventThatIsNotNewer() {
        when(reportingApi.fetchNewConfig()).thenReturn(Optional.of(sampleConfig(200)));
        when(reportingApi.fetchBlockedLists()).thenReturn(Optional.empty());

        task.onEvent(new SSEParser.Event("config-updated", "{\"configUpdatedAt\":200}"));
        task.onEvent(new SSEParser.Event("config-updated", "{\"configUpdatedAt\":150}"));

        verify(reportingApi, times(1)).fetchNewConfig();
    }

    @Test
    public void testHandlesFetchFailureGracefully() {
        when(reportingApi.fetchNewConfig()).thenReturn(Optional.empty());
        when(reportingApi.fetchBlockedLists()).thenReturn(Optional.empty());

        task.onEvent(new SSEParser.Event("config-updated", "{\"configUpdatedAt\":200}"));

        verify(reportingApi, times(1)).fetchNewConfig();
        verify(reportingApi, never()).fetchBlockedLists();
    }

    @Test
    public void testThrottlesRepeatedEventAfterFetchFailure() {
        when(reportingApi.fetchNewConfig()).thenReturn(Optional.empty()).thenReturn(Optional.of(sampleConfig(200)));
        when(reportingApi.fetchBlockedLists()).thenReturn(Optional.empty());

        SSEParser.Event event = new SSEParser.Event("config-updated", "{\"configUpdatedAt\":200}");
        task.onEvent(event);
        task.onEvent(event);

        verify(reportingApi, times(1)).fetchNewConfig();
        verify(reportingApi, never()).fetchBlockedLists();
    }

    @Test
    public void testThrottlesNewerEvents() {
        when(reportingApi.fetchNewConfig()).thenReturn(Optional.of(sampleConfig(200)));
        when(reportingApi.fetchBlockedLists()).thenReturn(Optional.empty());

        task.onEvent(new SSEParser.Event("config-updated", "{\"configUpdatedAt\":200}"));
        task.onEvent(new SSEParser.Event("config-updated", "{\"configUpdatedAt\":300}"));

        verify(reportingApi, times(1)).fetchNewConfig();
        verify(reportingApi, times(1)).fetchBlockedLists();
    }

    @Test
    public void testUsesFetchedConfigTimestamp() {
        when(reportingApi.fetchNewConfig()).thenReturn(Optional.of(sampleConfig(250)));
        when(reportingApi.fetchBlockedLists()).thenReturn(Optional.empty());

        task.onEvent(new SSEParser.Event("config-updated", "{\"configUpdatedAt\":200}"));
        task.onEvent(new SSEParser.Event("config-updated", "{\"configUpdatedAt\":225}"));

        verify(reportingApi, times(1)).fetchNewConfig();
    }
}
