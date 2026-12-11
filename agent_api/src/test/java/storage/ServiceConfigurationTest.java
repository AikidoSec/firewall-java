package storage;

import com.google.gson.Gson;
import dev.aikido.agent_api.background.Endpoint;
import dev.aikido.agent_api.background.cloud.api.APIResponse;
import dev.aikido.agent_api.background.cloud.api.ReportingApi;
import dev.aikido.agent_api.storage.ServiceConfiguration;
import dev.aikido.agent_api.storage.statistics.StatisticsStore;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import dev.aikido.agent_api.storage.service_configuration.Domain;

import java.util.Collections;
import java.util.List;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.mock;

public class ServiceConfigurationTest {

    private ServiceConfiguration serviceConfiguration;

    @BeforeEach
    public void setUp() {
        serviceConfiguration = new ServiceConfiguration();
        StatisticsStore.clear();
    }

    @Test
    public void testUpdateConfig() {
        APIResponse apiResponse = new APIResponse(
                true,
                null,
                12345L,
                List.of(mock(Endpoint.class)),
                List.of("user1", "user2"),
                List.of("192.168.1.1"),
                false,
                null,
                true,
                true,
                null, 0
        );

        serviceConfiguration.updateConfig(apiResponse);

        assertTrue(serviceConfiguration.isBlockingEnabled());
        assertTrue(serviceConfiguration.hasReceivedAnyStats());
        assertEquals(1, serviceConfiguration.getEndpoints().size());
        assertTrue(serviceConfiguration.isUserBlocked("user1"));
        assertTrue(serviceConfiguration.isIpBypassed("192.168.1.1"));
    }

    @Test
    public void testUpdateConfigWithNullResponse() {
        serviceConfiguration.updateConfig(null);
        assertFalse(serviceConfiguration.isBlockingEnabled());
    }

    @Test
    public void testUpdateConfigWithUnsuccessfulResponse() {
        APIResponse apiResponse = new APIResponse(
                false,
                "Error",
                0L,
                null,
                null,
                null,
                false,
                null,
                false,
                false,
                null, 0
        );

        serviceConfiguration.updateConfig(apiResponse);
        assertFalse(serviceConfiguration.isBlockingEnabled());
    }

    @Test
    public void testIsIpBlocked() {
        ReportingApi.ListsResponseEntry blockedEntry = new ReportingApi.ListsResponseEntry("my-key", "source", "blocked", List.of("192.168.1.1"));
        ReportingApi.APIListsResponse listsResponse = new ReportingApi.APIListsResponse(
            List.of(blockedEntry), List.of(), List.of(),
            "", "", List.of()
        );

        serviceConfiguration.updateBlockedLists(listsResponse);

        ServiceConfiguration.BlockedResult result = serviceConfiguration.isIpBlocked("192.168.1.1");
        assertTrue(result.blocked());
        assertEquals("blocked", result.description());
        assertEquals(1, StatisticsStore.getStatsRecord().ipAddresses().get("breakdown").get("my-key"));
    }

    @Test
    public void testIsIpBlockedOrMonitored() {
        var blockedEntry = new ReportingApi.ListsResponseEntry("blocked-key", "source", "blocked", List.of("192.168.1.1"));
        var monitoredEntry = new ReportingApi.ListsResponseEntry("monitored-key", "source", "blocked", List.of("192.168.2.0/24"));

        ReportingApi.APIListsResponse listsResponse = new ReportingApi.APIListsResponse(
            List.of(blockedEntry), List.of(monitoredEntry),
            List.of(), null, null, List.of()
        );

        serviceConfiguration.updateBlockedLists(listsResponse);

        ServiceConfiguration.BlockedResult result = serviceConfiguration.isIpBlocked("192.168.1.1");
        assertTrue(result.blocked());
        assertEquals("blocked", result.description());
        assertEquals(1, StatisticsStore.getStatsRecord().ipAddresses().get("breakdown").get("blocked-key"));
        assertNull(StatisticsStore.getStatsRecord().ipAddresses().get("monitored-key"));

        // now test with multiple ip that are only monitored
        assertFalse(serviceConfiguration.isIpBlocked("192.168.2.20").blocked());
        assertFalse(serviceConfiguration.isIpBlocked("192.168.2.128").blocked());
        assertFalse(serviceConfiguration.isIpBlocked("192.168.3.20").blocked());
        assertFalse(serviceConfiguration.isIpBlocked("192.168.2.5").blocked());
        assertEquals(1, StatisticsStore.getStatsRecord().ipAddresses().get("breakdown").get("blocked-key"));
        assertEquals(3, StatisticsStore.getStatsRecord().ipAddresses().get("breakdown").get("monitored-key"));
    }

    @Test
    public void testIsIpAllowed() {
        ReportingApi.ListsResponseEntry allowedEntry = new ReportingApi.ListsResponseEntry("key", "source", "allowed", List.of("192.168.1.1"));
        ReportingApi.APIListsResponse listsResponse = new ReportingApi.APIListsResponse(
            List.of(), List.of(),
                List.of(allowedEntry),
            null, null, List.of()
        );

        serviceConfiguration.updateBlockedLists(listsResponse);

        ServiceConfiguration.BlockedResult result = serviceConfiguration.isIpBlocked("192.168.1.1");
        assertFalse(result.blocked());
    }

    @Test
    public void testIsBlockedUserAgent() {
        ReportingApi.APIListsResponse listsResponse = new ReportingApi.APIListsResponse(
            List.of(), List.of(), List.of(),
            "blocked-agent", null, List.of(
            new ReportingApi.UserAgentDetail("blocked-bots", "blocked-agent")
        )
        );

        serviceConfiguration.updateBlockedLists(listsResponse);

        assertTrue(serviceConfiguration.isBlockedUserAgent("blocked-agent"));
        assertFalse(serviceConfiguration.isBlockedUserAgent("allowed-agent"));
        assertEquals(1, StatisticsStore.getStatsRecord().userAgents().get("breakdown").get("blocked-bots"));
    }

    @Test
    public void testMonitoredAndBlockedUserAgents() {
        ReportingApi.APIListsResponse listsResponse = new ReportingApi.APIListsResponse(
            List.of(), List.of(), List.of(),
            "blocked-agent|blocked*",
            "blocked-agent|allowed*",
            List.of(
                new ReportingApi.UserAgentDetail("monitoring1", "blocked-agent"),
                new ReportingApi.UserAgentDetail("blocking1", "blocked-agent"),
                new ReportingApi.UserAgentDetail("monitoring2", "allowed*"),
                new ReportingApi.UserAgentDetail("blocking2", "blocked*")
            )
        );

        serviceConfiguration.updateBlockedLists(listsResponse);

        assertTrue(serviceConfiguration.isBlockedUserAgent("blocked-agent"));
        assertTrue(serviceConfiguration.isBlockedUserAgent("blocked-a2"));
        assertFalse(serviceConfiguration.isBlockedUserAgent("allowed-agent"));
        assertFalse(serviceConfiguration.isBlockedUserAgent("allowed-a2"));
        assertFalse(serviceConfiguration.isBlockedUserAgent("allowed-a3"));
        var uas = StatisticsStore.getStatsRecord().userAgents().get("breakdown");
        assertEquals(1, uas.get("blocking1"));
        assertEquals(2, uas.get("blocking2"));
        assertEquals(1, uas.get("monitoring1"));
        assertEquals(3, uas.get("monitoring2"));
    }

    @Test
    public void testMiddlewareInstalled() {
        assertFalse(serviceConfiguration.isMiddlewareInstalled());
        serviceConfiguration.setMiddlewareInstalled(true);
        assertTrue(serviceConfiguration.isMiddlewareInstalled());
    }


    @Test
    public void testIsIpBlockedWithPrivateIp() {
        // Private IPs should never be blocked
        ServiceConfiguration.BlockedResult result = serviceConfiguration.isIpBlocked("127.0.0.1");
        assertFalse(result.blocked());
    }

    @Test
    public void testIsIpBlockedWithEmptyAllowedList() {
        // If allowed IPs list is empty, any IP should not be blocked by allowed list logic
        ReportingApi.APIListsResponse listsResponse = new ReportingApi.APIListsResponse(
            List.of(), List.of(), List.of(),
            null, null, List.of()
        );

        serviceConfiguration.updateBlockedLists(listsResponse);

        ServiceConfiguration.BlockedResult result = serviceConfiguration.isIpBlocked("192.168.1.1");
        assertFalse(result.blocked());
    }

    @Test
    public void testIsIpBlockedWithMultipleBlockedEntries() {
        ReportingApi.ListsResponseEntry blockedEntry1 = new ReportingApi.ListsResponseEntry("key", "source", "blocked", List.of("192.168.1.1"));
        ReportingApi.ListsResponseEntry blockedEntry2 = new ReportingApi.ListsResponseEntry("key", "source", "blocked", List.of("192.168.1.2"));
        ReportingApi.APIListsResponse listsResponse = new ReportingApi.APIListsResponse(
            List.of(blockedEntry1, blockedEntry2), List.of(), List.of(),
            null, null, List.of()
        );

        serviceConfiguration.updateBlockedLists(listsResponse);

        ServiceConfiguration.BlockedResult result1 = serviceConfiguration.isIpBlocked("192.168.1.1");
        ServiceConfiguration.BlockedResult result2 = serviceConfiguration.isIpBlocked("192.168.1.2");
        assertTrue(result1.blocked());
        assertTrue(result2.blocked());
    }

    @Test
    public void testIsIpBlockedWithMixedAllowedAndBlockedEntries() {
        ReportingApi.ListsResponseEntry allowedEntry = new ReportingApi.ListsResponseEntry("key", "source", "allowed", List.of("192.168.1.1"));
        ReportingApi.ListsResponseEntry blockedEntry = new ReportingApi.ListsResponseEntry("key", "source", "blocked", List.of("192.168.1.2"));
        ReportingApi.APIListsResponse listsResponse = new ReportingApi.APIListsResponse(
            List.of(blockedEntry), List.of(), List.of(allowedEntry),
            null, null, List.of()
        );

        serviceConfiguration.updateBlockedLists(listsResponse);

        ServiceConfiguration.BlockedResult resultAllowed = serviceConfiguration.isIpBlocked("192.168.1.1");
        ServiceConfiguration.BlockedResult resultBlocked = serviceConfiguration.isIpBlocked("192.168.1.2");
        assertFalse(resultAllowed.blocked());
        assertTrue(resultBlocked.blocked());
    }

    @Test
    public void testIsBlockedUserAgentWithNullRegex() {
        ReportingApi.APIListsResponse listsResponse = new ReportingApi.APIListsResponse(
            List.of(), List.of(), List.of(),
            null, null, List.of(
            new ReportingApi.UserAgentDetail("key", "any-agent")
        )
        );

        serviceConfiguration.updateBlockedLists(listsResponse);

        assertFalse(serviceConfiguration.isBlockedUserAgent("any-agent"));
    }

    @Test
    public void testIsBlockedUserAgentWithInvalidRegex() {
        ReportingApi.APIListsResponse listsResponse = new ReportingApi.APIListsResponse(
            List.of(), List.of(), List.of(),
            "valid", "a{2,1}", List.of(
            new ReportingApi.UserAgentDetail("invalid-pattern-1", "a{2,1}"),
            new ReportingApi.UserAgentDetail("invalid-pattern-2", "[abc"),
            new ReportingApi.UserAgentDetail("valid-pattern", "valid")
        )
        );

        serviceConfiguration.updateBlockedLists(listsResponse);
        assertFalse(serviceConfiguration.isBlockedUserAgent("[abc"));
        assertFalse(serviceConfiguration.isBlockedUserAgent("a"));
        assertFalse(serviceConfiguration.isBlockedUserAgent("a{2,1}"));
        assertNull(StatisticsStore.getStatsRecord().ipAddresses().get("invalid-pattern-1"));
        assertNull(StatisticsStore.getStatsRecord().ipAddresses().get("invalid-pattern-2z"));

        assertTrue(serviceConfiguration.isBlockedUserAgent("valid pattern matches"));

    }

    @Test
    public void testIsBlockedUserAgentWithCaseInsensitiveMatch() {
        ReportingApi.APIListsResponse listsResponse = new ReportingApi.APIListsResponse(
            List.of(), List.of(), List.of(),
            "blocked-agent|blockwhatever",
            "", List.of()
        );

        serviceConfiguration.updateBlockedLists(listsResponse);

        assertTrue(serviceConfiguration.isBlockedUserAgent("BLOCKED-AGENT"));
    }

    @Test
    public void testBlockingEnabled() {
        assertFalse(serviceConfiguration.isBlockingEnabled());
        serviceConfiguration.setBlocking(true);
        assertTrue(serviceConfiguration.isBlockingEnabled());
    }

    @Test
    public void testReceivedAnyStats() {
        assertTrue(serviceConfiguration.hasReceivedAnyStats());
        APIResponse apiResponse = new APIResponse(
                true,
                null,
                12345L,
                null,
                null,
                null,
                false,
                null,
                false,
                true,
                null, 0
        );

        serviceConfiguration.updateConfig(apiResponse);
        assertFalse(serviceConfiguration.hasReceivedAnyStats());
    }

    @Test
    public void testIsIpBypassedWithEmptyBypassedList() {
        // If bypassed IPs list is empty, no IP should be bypassed
        serviceConfiguration.updateConfig(new APIResponse(
                true,
                null,
                12345L,
                null,
                null,
                Collections.emptyList(),
                false,
                null,
                true,
                true,
                null, 0
        ));

        assertFalse(serviceConfiguration.isIpBypassed("192.168.1.1"));
    }

    @Test
    public void testIsIpBypassedWithMultipleBypassedEntries() {
        APIResponse apiResponse = new APIResponse(
                true,
                null,
                12345L,
                null,
                null,
                List.of("192.168.1.1", "192.168.1.2"),
                false,
                null,
                true,
                true,
                null, 0
        );

        serviceConfiguration.updateConfig(apiResponse);

        assertTrue(serviceConfiguration.isIpBypassed("192.168.1.1"));
        assertTrue(serviceConfiguration.isIpBypassed("192.168.1.2"));
    }

    @Test
    public void testIsUserBlockedWithEmptyBlockedUserList() {
        // If blocked user IDs list is empty, no user should be blocked
        serviceConfiguration.updateConfig(new APIResponse(
                true,
                null,
                12345L,
                null,
                Collections.emptyList(),
                null,
                false,
                null,
                true,
                true,
                null, 0
        ));

        assertFalse(serviceConfiguration.isUserBlocked("user1"));
    }

    @Test
    public void testExcludedUserIdsFromRateLimiting() {
        // Initially empty
        assertFalse(serviceConfiguration.isUserExcludedFromRateLimiting("user1"));

        // Populated via updateConfig
        serviceConfiguration.updateConfig(new APIResponse(
                true, null, 12345L, null, null, null,
                false, null, true, true,
                List.of("user1", "user2"), 0
        ));
        assertTrue(serviceConfiguration.isUserExcludedFromRateLimiting("user1"));
        assertTrue(serviceConfiguration.isUserExcludedFromRateLimiting("user2"));
        assertFalse(serviceConfiguration.isUserExcludedFromRateLimiting("user3"));

        // Subsequent update replaces the set
        serviceConfiguration.updateConfig(new APIResponse(
                true, null, 12345L, null, null, null,
                false, null, true, true,
                List.of("user3"), 0
        ));
        assertFalse(serviceConfiguration.isUserExcludedFromRateLimiting("user1"));
        assertTrue(serviceConfiguration.isUserExcludedFromRateLimiting("user3"));

        // Empty list clears all
        serviceConfiguration.updateConfig(new APIResponse(
                true, null, 12345L, null, null, null,
                false, null, true, true,
                Collections.emptyList(), 0
        ));
        assertFalse(serviceConfiguration.isUserExcludedFromRateLimiting("user3"));
    }

    @Test
    public void testIsUserBlockedWithMultipleBlockedUsers() {
        APIResponse apiResponse = new APIResponse(
                true,
                null,
                12345L,
                null,
                List.of("user1", "user2"),
                null,
                false,
                null,
                true,
                true,
                null, 0
        );

        serviceConfiguration.updateConfig(apiResponse);

        assertTrue(serviceConfiguration.isUserBlocked("user1"));
        assertTrue(serviceConfiguration.isUserBlocked("user2"));
    }

    @Test
    public void testGetEndpoints() {
        APIResponse apiResponse = new APIResponse(
                true,
                null,
                12345L,
                List.of(mock(Endpoint.class)),
                null,
                null,
                false,
                null,
                true,
                true,
                null, 0
        );

        serviceConfiguration.updateConfig(apiResponse);

        assertEquals(1, serviceConfiguration.getEndpoints().size());
    }

    @Test
    public void testGetEndpointsWithEmptyList() {
        APIResponse apiResponse = new APIResponse(
                true,
                null,
                12345L,
                Collections.emptyList(),
                null,
                null,
                false,
                null,
                true,
                true,
                null, 0
        );

        serviceConfiguration.updateConfig(apiResponse);

        assertTrue(serviceConfiguration.getEndpoints().isEmpty());
    }

    @Test
    public void testIsIpBlockedWithSubnet() {
        ReportingApi.ListsResponseEntry blockedEntry = new ReportingApi.ListsResponseEntry("key", "source", "blocked", List.of("192.168.1.0/24"));
        ReportingApi.APIListsResponse listsResponse = new ReportingApi.APIListsResponse(
                List.of(blockedEntry),
            List.of(), List.of(), null, null, List.of()
        );

        serviceConfiguration.updateBlockedLists(listsResponse);

        ServiceConfiguration.BlockedResult result = serviceConfiguration.isIpBlocked("192.168.1.100");
        assertTrue(result.blocked());
        assertEquals("blocked", result.description());
    }

    @Test
    public void testIsIpBlockedWithMixedSubnetAndSingleIP() {
        ReportingApi.ListsResponseEntry blockedEntry1 = new ReportingApi.ListsResponseEntry("key", "source", "blocked", List.of("192.168.1.0/24"));
        ReportingApi.ListsResponseEntry blockedEntry2 = new ReportingApi.ListsResponseEntry("key", "source", "blocked", List.of("10.0.0.1"));
        ReportingApi.APIListsResponse listsResponse = new ReportingApi.APIListsResponse(
                List.of(blockedEntry1, blockedEntry2),
            List.of(), List.of(), null, null, List.of()
        );

        serviceConfiguration.updateBlockedLists(listsResponse);

        ServiceConfiguration.BlockedResult result1 = serviceConfiguration.isIpBlocked("192.168.1.100");
        ServiceConfiguration.BlockedResult result2 = serviceConfiguration.isIpBlocked("10.0.0.1");
        assertTrue(result1.blocked());
        assertTrue(result2.blocked());
    }

    @Test
    public void testIsIpBlockedWithEmptyBlockedList() {
        ReportingApi.APIListsResponse listsResponse = new ReportingApi.APIListsResponse(
            List.of(), List.of(), List.of(),
            "", "", List.of()
        );

        serviceConfiguration.updateBlockedLists(listsResponse);

        ServiceConfiguration.BlockedResult result = serviceConfiguration.isIpBlocked("192.168.1.1");
        assertFalse(result.blocked());
    }

    @Test
    public void testIsBlockedUserAgentWithEmptyRegex() {
        ReportingApi.APIListsResponse listsResponse = new ReportingApi.APIListsResponse(
            List.of(), List.of(), List.of(),
            "", "", List.of(
            new ReportingApi.UserAgentDetail("key", "any-agent")
        )
        );

        serviceConfiguration.updateBlockedLists(listsResponse);

        assertFalse(serviceConfiguration.isBlockedUserAgent("any-agent"));
    }

    @Test
    public void testIsBlockedUserAgentWithComplexRegex() {
        ReportingApi.APIListsResponse listsResponse = new ReportingApi.APIListsResponse(
            List.of(), List.of(), List.of(),
            "blocked.*agent|another.*pattern", "",
                List.of(
                    new ReportingApi.UserAgentDetail("block1", "blocked.*agent"),
                    new ReportingApi.UserAgentDetail("block2", "another.*pattern")
                )
        );

        serviceConfiguration.updateBlockedLists(listsResponse);

        assertTrue(serviceConfiguration.isBlockedUserAgent("blocked-agent"));
        assertTrue(serviceConfiguration.isBlockedUserAgent("blocked-agent2"));
        assertTrue(serviceConfiguration.isBlockedUserAgent("another-pattern"));
        assertFalse(serviceConfiguration.isBlockedUserAgent("allowed-agent"));
        assertEquals(2, StatisticsStore.getStatsRecord().userAgents().get("breakdown").get("block1"));
        assertEquals(1, StatisticsStore.getStatsRecord().userAgents().get("breakdown").get("block2"));
        assertNull(StatisticsStore.getStatsRecord().userAgents().get("breakdown").get("unknownblock"));
    }

    @Test
    public void testIsIpBlockedWithAllowedAndBlockedIPs() {
        ReportingApi.ListsResponseEntry allowedEntry = new ReportingApi.ListsResponseEntry("key", "source", "allowed", List.of("10.0.0.1"));
        ReportingApi.ListsResponseEntry blockedEntry = new ReportingApi.ListsResponseEntry("key", "source", "blocked", List.of("192.168.1.1"));
        ReportingApi.APIListsResponse listsResponse = new ReportingApi.APIListsResponse(
            List.of(blockedEntry), List.of(), List.of(allowedEntry),
            null, null, List.of()
        );

        serviceConfiguration.updateBlockedLists(listsResponse);

        ServiceConfiguration.BlockedResult resultAllowed = serviceConfiguration.isIpBlocked("10.0.0.1");
        ServiceConfiguration.BlockedResult resultBlocked = serviceConfiguration.isIpBlocked("192.168.1.1");
        assertFalse(resultAllowed.blocked());
        assertTrue(resultBlocked.blocked());
    }

    @Test
    public void testIsIpBlockedWithOnlyAllowedIPs() {
        ReportingApi.ListsResponseEntry allowedEntry = new ReportingApi.ListsResponseEntry("key", "source", "allowed", List.of("10.0.0.1"));
        ReportingApi.APIListsResponse listsResponse = new ReportingApi.APIListsResponse(
            List.of(), List.of(),
                List.of(allowedEntry),
            null, null, List.of()
        );

        serviceConfiguration.updateBlockedLists(listsResponse);

        ServiceConfiguration.BlockedResult resultAllowed = serviceConfiguration.isIpBlocked("10.0.0.1");
        ServiceConfiguration.BlockedResult resultNotAllowed = serviceConfiguration.isIpBlocked("2.2.2.2");
        assertFalse(resultAllowed.blocked());
        assertTrue(resultNotAllowed.blocked());
    }

    @Test
    public void testIsIpBlockedWithOnlyBlockedIPs() {
        ReportingApi.ListsResponseEntry blockedEntry = new ReportingApi.ListsResponseEntry("key", "source", "blocked", List.of("192.168.1.1"));
        ReportingApi.APIListsResponse listsResponse = new ReportingApi.APIListsResponse(
                List.of(blockedEntry),
            List.of(), List.of(), null, null, List.of()
        );

        serviceConfiguration.updateBlockedLists(listsResponse);

        ServiceConfiguration.BlockedResult resultBlocked = serviceConfiguration.isIpBlocked("192.168.1.1");
        ServiceConfiguration.BlockedResult resultNotBlocked = serviceConfiguration.isIpBlocked("10.0.0.1");
        assertTrue(resultBlocked.blocked());
        assertFalse(resultNotBlocked.blocked());
    }

    @Test
    public void testShouldBlockOutgoingRequest() {
        APIResponse apiResponse = new APIResponse(
                true, null, 0L, null, null, null,
                true,
                List.of(new Domain("example.com", "block"), new Domain("allowed.com", "allow")),
                true, true, null, 0
        );
        serviceConfiguration.updateConfig(apiResponse);

        // blockNewOutgoingRequests=true: unknown hostname gets blocked
        assertTrue(serviceConfiguration.shouldBlockOutgoingRequest("unknown.com"));
        // blockNewOutgoingRequests=true: "allow" mode is not blocked
        assertFalse(serviceConfiguration.shouldBlockOutgoingRequest("allowed.com"));
        // blockNewOutgoingRequests=true: "block" mode is blocked
        assertTrue(serviceConfiguration.shouldBlockOutgoingRequest("example.com"));

        APIResponse apiResponse2 = new APIResponse(
                true, null, 0L, null, null, null,
                false,
                List.of(new Domain("example.com", "block"), new Domain("allowed.com", "allow")),
                true, true, null, 0
        );
        serviceConfiguration.updateConfig(apiResponse2);

        // blockNewOutgoingRequests=false: unknown hostname is not blocked
        assertFalse(serviceConfiguration.shouldBlockOutgoingRequest("unknown.com"));
        // blockNewOutgoingRequests=false: "allow" mode is not blocked
        assertFalse(serviceConfiguration.shouldBlockOutgoingRequest("allowed.com"));
        // blockNewOutgoingRequests=false: "block" mode is blocked
        assertTrue(serviceConfiguration.shouldBlockOutgoingRequest("example.com"));
    }

    @Test
    public void testIsIpBlockedWithAllowedIPsAndBlockedIPs() {
        ReportingApi.ListsResponseEntry allowedEntry1 = new ReportingApi.ListsResponseEntry("key", "source", "allowed", List.of("10.0.0.1"));
        ReportingApi.ListsResponseEntry allowedEntry2 = new ReportingApi.ListsResponseEntry("key", "source", "allowed", List.of("10.0.0.2"));
        ReportingApi.ListsResponseEntry allowedEntry3 = new ReportingApi.ListsResponseEntry("key", "source", "allowed", List.of("10.0.0.3"));
        ReportingApi.ListsResponseEntry blockedEntry = new ReportingApi.ListsResponseEntry("key", "source", "blocked", List.of("10.0.0.2"));
        ReportingApi.APIListsResponse listsResponse = new ReportingApi.APIListsResponse(
            List.of(blockedEntry), List.of(),
                List.of(allowedEntry1, allowedEntry2, allowedEntry3),
            null, null, List.of()
        );

        serviceConfiguration.updateBlockedLists(listsResponse);

        ServiceConfiguration.BlockedResult resultAllowed = serviceConfiguration.isIpBlocked("10.0.0.1");
        ServiceConfiguration.BlockedResult resultAllowed2 = serviceConfiguration.isIpBlocked("10.0.0.3");
        ServiceConfiguration.BlockedResult resultBlocked = serviceConfiguration.isIpBlocked("10.0.0.2");
        ServiceConfiguration.BlockedResult resultNotAllowedLocal = serviceConfiguration.isIpBlocked("192.168.1.2");
        assertFalse(resultAllowed.blocked());
        assertFalse(resultAllowed2.blocked());
        assertTrue(resultBlocked.blocked());
        assertFalse(resultNotAllowedLocal.blocked());
    }

    @Test
    public void testIsRealtimeUpdatesEnabledDefaultsFalse() {
        assertFalse(serviceConfiguration.isRealtimeUpdatesEnabled());
    }

    @Test
    public void testUpdateConfigWithNullEnabledFeaturesDoesNotThrow() {
        APIResponse apiResponse = new APIResponse(
                true, null, 0L, null, null, null,
                false, null, true, false, null, null, 0
        );
        assertDoesNotThrow(() -> serviceConfiguration.updateConfig(apiResponse));
        assertFalse(serviceConfiguration.isRealtimeUpdatesEnabled());
    }

    @Test
    public void testIsRealtimeUpdatesEnabledTrueWhenPresent() {
        APIResponse apiResponse = new APIResponse(
                true, null, 0L, null, null, null,
                false, null, true, false, null, List.of("realtime_updates"), 0
        );
        serviceConfiguration.updateConfig(apiResponse);

        assertTrue(serviceConfiguration.isRealtimeUpdatesEnabled());
    }

    @Test
    public void testIsRealtimeUpdatesEnabledFalseWhenRemoved() {
        APIResponse enabled = new APIResponse(
                true, null, 0L, null, null, null,
                false, null, true, false, null, List.of("realtime_updates"), 0
        );
        serviceConfiguration.updateConfig(enabled);
        assertTrue(serviceConfiguration.isRealtimeUpdatesEnabled());

        APIResponse disabled = new APIResponse(
                true, null, 0L, null, null, null,
                false, null, true, false, null, List.of(), 0
        );
        serviceConfiguration.updateConfig(disabled);
        assertFalse(serviceConfiguration.isRealtimeUpdatesEnabled());
    }

    @Test
    public void testIsRealtimeUpdatesEnabledFalseForUnrelatedFeature() {
        APIResponse apiResponse = new APIResponse(
                true, null, 0L, null, null, null,
                false, null, true, false, null, List.of("some_other_feature"), 0
        );
        serviceConfiguration.updateConfig(apiResponse);

        assertFalse(serviceConfiguration.isRealtimeUpdatesEnabled());
    }

    @Test
    public void testRequestCountExclusionsFromCloudConfig() {
        Gson gson = new Gson();
        serviceConfiguration.updateConfig(gson.fromJson("""
                {"success":true,"requestCountExclusions":{"exact":["/api/create"],"suffix":["","/pets"]}}
                """, APIResponse.class));

        assertTrue(serviceConfiguration.isExcludedFromRequestCount("/api/create"));
        assertTrue(serviceConfiguration.isExcludedFromRequestCount("/api/pets"));
        assertFalse(serviceConfiguration.isExcludedFromRequestCount("/other/api/create"));
        assertFalse(serviceConfiguration.isExcludedFromRequestCount("/"));
        assertFalse(serviceConfiguration.isExcludedFromRequestCount(null));

        serviceConfiguration.updateConfig(gson.fromJson("""
                {"success":true}
                """, APIResponse.class));
        assertTrue(serviceConfiguration.isExcludedFromRequestCount("/api/create"));
        assertTrue(serviceConfiguration.isExcludedFromRequestCount("/api/pets"));

        serviceConfiguration.updateConfig(gson.fromJson("""
                {"success":true,"requestCountExclusions":{}}
                """, APIResponse.class));
        assertFalse(serviceConfiguration.isExcludedFromRequestCount("/api/create"));
        assertFalse(serviceConfiguration.isExcludedFromRequestCount("/api/pets"));
    }
}
