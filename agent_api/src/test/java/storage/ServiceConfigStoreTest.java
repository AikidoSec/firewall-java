package storage;

import static org.junit.jupiter.api.Assertions.*;

import dev.aikido.agent_api.background.cloud.api.APIResponse;
import dev.aikido.agent_api.storage.ServiceConfigStore;
import dev.aikido.agent_api.storage.service_configuration.Domain;
import java.util.List;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

public class ServiceConfigStoreTest {

    @BeforeEach
    public void setUp() {
        // Reset to a known state: no domains, blockNewOutgoingRequests=false
        ServiceConfigStore.updateFromAPIResponse(
                new APIResponse(true, null, 0L, null, null, null, false, null, true, false, null, 0));
    }

    @Test
    public void testShouldBlockOutgoingRequestNotBlockedByDefault() {
        assertFalse(ServiceConfigStore.shouldBlockOutgoingRequest("example.com"));
    }

    @Test
    public void testShouldBlockOutgoingRequestBlockedDomain() {
        ServiceConfigStore.updateFromAPIResponse(new APIResponse(
                true,
                null,
                0L,
                null,
                null,
                null,
                false,
                List.of(new Domain("blocked.com", "block")),
                true,
                false,
                null,
                0));
        assertTrue(ServiceConfigStore.shouldBlockOutgoingRequest("blocked.com"));
    }

    @Test
    public void testShouldBlockOutgoingRequestAllowedDomain() {
        ServiceConfigStore.updateFromAPIResponse(new APIResponse(
                true,
                null,
                0L,
                null,
                null,
                null,
                true,
                List.of(new Domain("allowed.com", "allow")),
                true,
                false,
                null,
                0));
        assertFalse(ServiceConfigStore.shouldBlockOutgoingRequest("allowed.com"));
    }

    @Test
    public void testShouldBlockOutgoingRequestUnknownWhenBlockNewEnabled() {
        ServiceConfigStore.updateFromAPIResponse(new APIResponse(
                true,
                null,
                0L,
                null,
                null,
                null,
                true,
                List.of(new Domain("allowed.com", "allow")),
                true,
                false,
                null,
                0));
        assertTrue(ServiceConfigStore.shouldBlockOutgoingRequest("unknown.com"));
    }

    @Test
    public void testIsRealtimeUpdatesEnabledFalseByDefault() {
        assertFalse(ServiceConfigStore.isRealtimeUpdatesEnabled());
    }

    @Test
    public void testIsRealtimeUpdatesEnabledTrueWhenEnabled() {
        ServiceConfigStore.updateFromAPIResponse(new APIResponse(
                true, null, 0L, null, null, null, false, null, true, false, null, List.of("realtime_updates"), 0));
        assertTrue(ServiceConfigStore.isRealtimeUpdatesEnabled());
    }
}
