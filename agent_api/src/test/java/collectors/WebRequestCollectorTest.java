package collectors;

import static dev.aikido.agent_api.helpers.UnixTimeMS.getUnixTimeMS;
import static org.junit.jupiter.api.Assertions.*;
import static utils.EmptyAPIResponses.*;

import com.google.gson.JsonParser;
import dev.aikido.agent_api.background.Endpoint;
import dev.aikido.agent_api.background.cloud.api.APIResponse;
import dev.aikido.agent_api.background.cloud.api.ReportingApi;
import dev.aikido.agent_api.collectors.WebRequestCollector;
import dev.aikido.agent_api.context.Context;
import dev.aikido.agent_api.context.SpringMVCContextObject;
import dev.aikido.agent_api.storage.AttackQueue;
import dev.aikido.agent_api.storage.ServiceConfigStore;
import dev.aikido.agent_api.storage.SidequestWatchlist;
import dev.aikido.agent_api.storage.statistics.StatisticsStore;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import utils.EmptySampleContextObject;

class WebRequestCollectorTest {

    private EmptySampleContextObject contextObject;

    @BeforeEach
    void setUp() {
        contextObject = new EmptySampleContextObject();
        contextObject.getHeaders().put("content-type", List.of("application/json"));
        contextObject
                .getHeaders()
                .put("user-agent", List.of("Mozilla/5.0 (compatible) AI2Bot (+https://www.allenai.org/crawler)"));
        StatisticsStore.clear();
        ServiceConfigStore.updateFromAPIResponse(emptyAPIResponse);
        ServiceConfigStore.updateFromAPIListsResponse(emptyAPIListsResponse);
        AttackQueue.clear();
    }

    @Test
    void testReport_contextSet() {
        WebRequestCollector.Res response = WebRequestCollector.report(contextObject);

        assertNull(response);
        assertEquals(Context.get(), contextObject);
        assertEquals(1, StatisticsStore.getStatsRecord().requests().total());
        // Increment total hits with same context object :
        WebRequestCollector.report(contextObject);
        assertEquals(2, StatisticsStore.getStatsRecord().requests().total());
    }

    @Test
    void testReport_bypassedIpIsMarkedUntilNextRequest() {
        List<String> bypassedIps = List.of("192.168.1.1");
        ServiceConfigStore.updateFromAPIResponse(new APIResponse(
                true, "", getUnixTimeMS(), List.of(), List.of(), bypassedIps, false, null, true, false, List.of(), 0));

        WebRequestCollector.report(contextObject);
        assertNull(Context.get());
        assertTrue(Context.isBypassed());

        contextObject.setIp("10.0.0.1");
        WebRequestCollector.report(contextObject);
        assertNotNull(Context.get());
        assertFalse(Context.isBypassed());
    }

    @Test
    void testReport_ipNotAllowed() {
        setEmptyConfigWithEndpointList(
                List.of(new Endpoint("GET", "/api/resource", 100, 100, List.of("192.168.0.1"), false, false, false)));

        WebRequestCollector.Res response = WebRequestCollector.report(contextObject);

        assertNotNull(response);
        assertEquals("Your IP address is not allowed to access this resource. (Your IP: 192.168.1.1)", response.msg());
        assertEquals(403, response.status());
    }

    @Test
    void testReport_endpointAndIpAllowed() {
        // Mock ThreadCache
        setEmptyConfigWithEndpointList(
                List.of(new Endpoint("GET", "/api/resource", 100, 100, List.of("192.168.1.1"), false, false, false)));

        WebRequestCollector.Res response = WebRequestCollector.report(contextObject);

        assertNull(response);
    }

    @Test
    void testReport_requiresEveryMatchingAllowlistForDirectAndAmbiguousRoutes() {
        setEmptyConfigWithEndpointList(List.of(
                new Endpoint("GET", "/catalog/*", 0, 0, List.of("192.168.1.0/25"), false, false, false),
                new Endpoint(
                        "GET", "/reports/monthly", 0, 0, List.of("192.168.1.1", "192.168.1.129"), false, false, false),
                new Endpoint("GET", "/reports/*", 0, 0, List.of("192.168.1.0/24"), false, false, false)));

        for (String path : List.of("/reports/monthly", "/catalog/../reports/monthly")) {
            StringBuffer url = new StringBuffer("https://example.com" + path);
            var allowed = new SpringMVCContextObject(
                    "GET", url, "192.168.1.1", Map.of(), new HashMap<>(), new HashMap<>(), null);
            var denied = new SpringMVCContextObject(
                    "GET", url, "192.168.1.2", Map.of(), new HashMap<>(), new HashMap<>(), null);

            assertNull(WebRequestCollector.reportWithoutCounting(allowed), path);
            assertEquals(
                    new WebRequestCollector.Res(
                            "Your IP address is not allowed to access this resource. (Your IP: 192.168.1.2)", 403),
                    WebRequestCollector.reportWithoutCounting(denied),
                    path);
        }

        var direct = new SpringMVCContextObject(
                "GET",
                new StringBuffer("https://example.com/reports/monthly"),
                "192.168.1.129",
                Map.of(),
                new HashMap<>(),
                new HashMap<>(),
                null);
        var ambiguous = new SpringMVCContextObject(
                "GET",
                new StringBuffer("https://example.com/catalog/../reports/monthly"),
                "192.168.1.129",
                Map.of(),
                new HashMap<>(),
                new HashMap<>(),
                null);

        assertNull(WebRequestCollector.reportWithoutCounting(direct));
        assertEquals(
                new WebRequestCollector.Res(
                        "Your IP address is not allowed to access this resource. (Your IP: 192.168.1.129)", 403),
                WebRequestCollector.reportWithoutCounting(ambiguous));
    }

    @Test
    void testReport_no_endpoints() {
        // Act
        WebRequestCollector.Res response = WebRequestCollector.report(contextObject);

        // Assert
        assertNull(response);
    }

    @Test
    void testReportChecksAllowlistOnRawPathCandidate() {
        setEmptyConfigWithEndpointList(List.of(
                new Endpoint("GET", "/reports;view=full/*", 0, 0, List.of("192.168.1.1"), false, false, false)));

        var request = new SpringMVCContextObject(
                "GET",
                new StringBuffer("https://example.com/reports;view=full/monthly"),
                "192.168.1.2",
                Map.of(),
                new HashMap<>(),
                new HashMap<>(),
                null);

        var response = WebRequestCollector.reportWithoutCounting(request);
        assertNotNull(response);
        assertEquals(403, response.status());
    }

    @Test
    void testReport_ipBlockedTwice() {
        ReportingApi.APIListsResponse blockedListsRes = new ReportingApi.APIListsResponse(
                List.of(new ReportingApi.ListsResponseEntry(
                        "key", "geoip", "geoip restrictions", List.of("192.168.1.1"))),
                List.of(),
                List.of(),
                null,
                null,
                List.of());
        setEmptyConfigWithEndpointList(List.of(new Endpoint(
                "GET", "/api/resource", 100, 100, List.of("192.168.0.1", "5.6.7.8"), false, false, false)));
        ServiceConfigStore.updateFromAPIListsResponse(blockedListsRes);

        WebRequestCollector.Res response = WebRequestCollector.report(contextObject);

        assertNotNull(response);
        assertEquals("Your IP address is not allowed to access this resource. (Your IP: 192.168.1.1)", response.msg());
        assertEquals(403, response.status());

        contextObject.setIp("5.6.7.8");
        WebRequestCollector.Res response2 = WebRequestCollector.report(contextObject);
        assertNull(response2);
    }

    @Test
    void testReport_ipBlockedUsingLists() {
        ReportingApi.APIListsResponse blockedListsRes = new ReportingApi.APIListsResponse(
                List.of(new ReportingApi.ListsResponseEntry(
                        "key", "geoip", "geoip restrictions", List.of("bullshit.ip", "192.168.1.1"))),
                List.of(),
                List.of(),
                null,
                null,
                List.of());
        ServiceConfigStore.updateFromAPIListsResponse(blockedListsRes);

        WebRequestCollector.Res response = WebRequestCollector.report(contextObject);

        assertNotNull(response);
        assertEquals("Your IP address is blocked. Reason: geoip restrictions (Your IP: 192.168.1.1)", response.msg());
        assertEquals(403, response.status());
    }

    @Test
    void testReport_publicIpBlockedUsingLists() {
        ReportingApi.APIListsResponse blockedListsRes = new ReportingApi.APIListsResponse(
                List.of(new ReportingApi.ListsResponseEntry(
                        "key", "geoip", "geoip restrictions", List.of("bullshit.ip", "2.2.2.0/24"))),
                List.of(),
                List.of(),
                null,
                null,
                List.of());
        ServiceConfigStore.updateFromAPIListsResponse(blockedListsRes);

        contextObject.setIp("2.2.2.7");
        WebRequestCollector.Res response = WebRequestCollector.report(contextObject);

        assertNotNull(response);
        assertEquals("Your IP address is blocked. Reason: geoip restrictions (Your IP: 2.2.2.7)", response.msg());
        assertEquals(403, response.status());
    }

    @Test
    void testReport_ipNotAllowedUsingLists() {
        ReportingApi.APIListsResponse blockedListsRes = new ReportingApi.APIListsResponse(
                List.of(),
                List.of(),
                List.of(new ReportingApi.ListsResponseEntry(
                        "key", "geoip", "geoip restrictions", List.of("192.168.2.1"))),
                null,
                null,
                List.of());
        ServiceConfigStore.updateFromAPIListsResponse(blockedListsRes);

        WebRequestCollector.Res response = WebRequestCollector.report(contextObject);

        assertNull(response); // Private IP

        contextObject.setIp("4.4.4.4");
        response = WebRequestCollector.report(contextObject);
        assertNotNull(response);
        assertEquals("Your IP address is blocked. Reason: not allowed (Your IP: 4.4.4.4)", response.msg());
        assertEquals(403, response.status());
    }

    @Test
    void testReport_ipInAllowlist() {
        ReportingApi.APIListsResponse blockedListsRes = new ReportingApi.APIListsResponse(
                List.of(),
                List.of(),
                List.of(new ReportingApi.ListsResponseEntry(
                        "key", "geoip", "geoip restrictions", List.of("192.168.1.1", "10.0.0.0/24"))),
                null,
                null,
                List.of());
        ServiceConfigStore.updateFromAPIListsResponse(blockedListsRes);

        WebRequestCollector.Res response = WebRequestCollector.report(contextObject);

        assertNull(response);
    }

    @Test
    void testReport_ipNotBlockedUsingListsNorUserAgent() {
        ReportingApi.APIListsResponse blockedListsRes = new ReportingApi.APIListsResponse(
                List.of(new ReportingApi.ListsResponseEntry(
                        "key", "geoip", "geoip restrictions", List.of("192.168.1.2", "192.168.1.3"))),
                List.of(),
                List.of(),
                "Unrelated|random",
                "test",
                List.of());
        ServiceConfigStore.updateFromAPIListsResponse(blockedListsRes);

        WebRequestCollector.Res response = WebRequestCollector.report(contextObject);

        assertNull(response);
    }

    @Test
    void testReport_userAgentBlocked() {
        ReportingApi.APIListsResponse blockedListsRes = new ReportingApi.APIListsResponse(
                List.of(new ReportingApi.ListsResponseEntry(
                        "key", "geoip", "geoip restrictions", List.of("192.168.1.2", "192.168.1.3"))),
                List.of(),
                List.of(),
                "AI2Bot|hacker",
                "",
                List.of());
        ServiceConfigStore.updateFromAPIListsResponse(blockedListsRes);

        WebRequestCollector.Res response = WebRequestCollector.report(contextObject);

        assertNotNull(response);
        assertEquals(
                "You are not allowed to access this resource because you have been identified as a bot.",
                response.msg());
        assertEquals(403, response.status());
    }

    @Test
    void testReport_userAgentBlocked_Ip_Bypassed() {
        ReportingApi.APIListsResponse blockedListsRes = new ReportingApi.APIListsResponse(
                List.of(new ReportingApi.ListsResponseEntry(
                        "key", "geoip", "geoip restrictions", List.of("192.168.1.2", "192.168.1.3"))),
                List.of(),
                List.of(),
                "AI2Bot|hacker",
                "",
                List.of());
        ServiceConfigStore.updateFromAPIListsResponse(blockedListsRes);

        List<String> bypassedIps = List.of("192.168.1.1");
        ServiceConfigStore.updateFromAPIResponse(new APIResponse(
                true, "", getUnixTimeMS(), List.of(), List.of(), bypassedIps, false, null, true, false, List.of(), 0));

        WebRequestCollector.Res response = WebRequestCollector.report(contextObject);

        assertNull(response);
        assertNull(Context.get());
    }

    @Test
    void testReport_ipBlockedUsingLists_Ip_Bypassed() {
        ReportingApi.APIListsResponse blockedListsRes = new ReportingApi.APIListsResponse(
                List.of(new ReportingApi.ListsResponseEntry(
                        "key", "geoip", "geoip restrictions", List.of("bullshit.ip", "192.168.1.1"))),
                List.of(),
                List.of(),
                null,
                null,
                List.of());
        ServiceConfigStore.updateFromAPIListsResponse(blockedListsRes);

        List<String> bypassedIps = List.of("192.168.1.1");
        ServiceConfigStore.updateFromAPIResponse(new APIResponse(
                true, "", getUnixTimeMS(), List.of(), List.of(), bypassedIps, false, null, true, false, List.of(), 0));

        WebRequestCollector.Res response = WebRequestCollector.report(contextObject);

        assertNull(response);
        assertNull(Context.get());
    }

    @Test
    void testReport_ipBlockedUsingLists_IPv4MappedBypass() {
        contextObject.setIp("::ffff:192.168.1.1");

        ReportingApi.APIListsResponse blockedListsRes = new ReportingApi.APIListsResponse(
                List.of(new ReportingApi.ListsResponseEntry(
                        "key", "geoip", "geoip restrictions", List.of("192.168.1.1"))),
                List.of(),
                List.of(),
                null,
                null,
                List.of());
        ServiceConfigStore.updateFromAPIListsResponse(blockedListsRes);

        List<String> bypassedIps = List.of("192.168.1.1");
        ServiceConfigStore.updateFromAPIResponse(new APIResponse(
                true, "", getUnixTimeMS(), List.of(), List.of(), bypassedIps, false, null, true, false, List.of(), 0));

        WebRequestCollector.Res response = WebRequestCollector.report(contextObject);

        assertNull(response);
        assertNull(Context.get());
    }

    @Test
    void testReport_ipNotAllowedUsingLists_Ip_Bypassed() {
        ReportingApi.APIListsResponse blockedListsRes = new ReportingApi.APIListsResponse(
                List.of(),
                List.of(),
                List.of(new ReportingApi.ListsResponseEntry("key", "geoip", "geoip restrictions", List.of("1.2.3.4"))),
                null,
                null,
                List.of());
        ServiceConfigStore.updateFromAPIListsResponse(blockedListsRes);

        List<String> bypassedIps = List.of("192.168.1.1");
        ServiceConfigStore.updateFromAPIResponse(new APIResponse(
                true, "", getUnixTimeMS(), List.of(), List.of(), bypassedIps, false, null, true, false, List.of(), 0));

        WebRequestCollector.Res response = WebRequestCollector.report(contextObject);

        assertNull(response);
        assertNull(Context.get());
    }

    @Test
    void testReport_blocksSidequestIps() {
        long version = getUnixTimeMS();
        setSidequestConfig(version, true);
        try {
            assertEquals(
                    new WebRequestCollector.Res(
                            "Your IP address is blocked due to suspicious activity. (Your IP: 192.168.1.1)", 403),
                    WebRequestCollector.report(contextObject));

            contextObject.setIp("192.168.1.2");
            assertNull(WebRequestCollector.report(contextObject));

            contextObject.setIp("192.168.1.1");
            ServiceConfigStore.updateFromAPIResponse(new APIResponse(
                    true,
                    "",
                    getUnixTimeMS(),
                    List.of(),
                    List.of(),
                    List.of("192.168.1.1"),
                    false,
                    null,
                    true,
                    false,
                    List.of(),
                    0));
            assertNull(WebRequestCollector.report(contextObject));
            ServiceConfigStore.updateFromAPIResponse(emptyAPIResponse);
        } finally {
            setSidequestConfig(version + 1, false);
        }
        assertNull(WebRequestCollector.report(contextObject));
    }

    private static void setSidequestConfig(long updatedAt, boolean enabled) {
        assertTrue(SidequestWatchlist.getInstance()
                .applyConfig(JsonParser.parseString("""
                {"updatedAt": %d, "enabled": %b, "sidequestIPs": ["192.168.1.1"]}
                """.formatted(updatedAt, enabled))
                        .getAsJsonObject()));
    }
}
