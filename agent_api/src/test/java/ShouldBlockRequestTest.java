import static dev.aikido.agent_api.helpers.UnixTimeMS.getUnixTimeMS;
import static org.junit.jupiter.api.Assertions.*;
import static utils.EmptyAPIResponses.emptyAPIResponse;
import static utils.EmptyAPIResponses.setEmptyConfigWithEndpointList;

import dev.aikido.agent_api.SetRateLimitGroup;
import dev.aikido.agent_api.SetUser;
import dev.aikido.agent_api.ShouldBlockRequest;
import dev.aikido.agent_api.background.Endpoint;
import dev.aikido.agent_api.background.cloud.api.APIResponse;
import dev.aikido.agent_api.context.Context;
import dev.aikido.agent_api.context.ContextObject;
import dev.aikido.agent_api.context.SpringMVCContextObject;
import dev.aikido.agent_api.context.SpringWebfluxContextObject;
import dev.aikido.agent_api.context.User;
import dev.aikido.agent_api.storage.RateLimiterStore;
import dev.aikido.agent_api.storage.ServiceConfigStore;
import dev.aikido.agent_api.storage.statistics.StatisticsStore;
import java.net.InetSocketAddress;
import java.sql.SQLException;
import java.util.*;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

public class ShouldBlockRequestTest {
    public static class SampleContextObject extends ContextObject {
        public SampleContextObject() {
            this.method = "GET";
            this.source = "web";
            this.url = "https://example.com/api/resource";
            this.route = "/api/resource";
            this.remoteAddress = "192.168.1.1";
            this.headers = new HashMap<>();
            this.query = new HashMap<>();
            this.cookies = new HashMap<>();
            this.body = "{\"key\":\"value\"}"; // Body as a JSON string
            this.executedMiddleware = false; // Start with "executed middleware" as false
        }
    }

    @BeforeAll
    public static void clean() {
        Context.set(null);
        ServiceConfigStore.updateFromAPIResponse(emptyAPIResponse);
        StatisticsStore.clear();
        RateLimiterStore.clear();
    }

    @AfterEach
    public void tearDown() throws SQLException {
        Context.set(null);
        ServiceConfigStore.updateFromAPIResponse(emptyAPIResponse);
        StatisticsStore.clear();
        RateLimiterStore.clear();
    }

    @Test
    public void testNoContext() throws SQLException {
        Context.set(null);
        // Test with thread cache set :
        var res1 = ShouldBlockRequest.shouldBlockRequest();
        assertFalse(res1.block());

        Context.set(null);
        ServiceConfigStore.updateFromAPIResponse(emptyAPIResponse);

        // Test with thread cache not set :
        var res2 = ShouldBlockRequest.shouldBlockRequest();
        assertFalse(res2.block());
    }

    @Test
    public void testUserSet() throws SQLException {
        ContextObject ctx = new SampleContextObject();

        ctx.setUser(new User("ID1", "John Doe", "127.0.0.1", 100));
        Context.set(ctx);
        // Test with user set but not blocked :
        var res1 = ShouldBlockRequest.shouldBlockRequest();
        assertFalse(res1.block());
        assertTrue(Context.get().middlewareExecuted());
        assertTrue(ServiceConfigStore.getConfig().isMiddlewareInstalled());

        // Test with user set and blocked :
        ctx = new SampleContextObject();
        ctx.setUser(new User("ID1", "John Doe", "127.0.0.1", 100));
        Context.set(ctx);

        ServiceConfigStore.updateFromAPIResponse(new APIResponse(
                true,
                "",
                getUnixTimeMS(),
                List.of(),
                /* blockedUserIds */ List.of("ID1", "ID2", "ID3"),
                List.of(),
                false,
                null,
                false,
                true,
                List.of(),
                0));
        var res2 = ShouldBlockRequest.shouldBlockRequest();
        assertTrue(res2.block());
        assertTrue(Context.get().middlewareExecuted());
        assertTrue(ServiceConfigStore.getConfig().isMiddlewareInstalled());
        assertEquals("user", res2.data().trigger());
        assertEquals("blocked", res2.data().type());
        assertEquals("192.168.1.1", res2.data().ip());

        // Test users blocked but no user set :
        Context.set(new SampleContextObject());
        var res3 = ShouldBlockRequest.shouldBlockRequest();
        assertFalse(res3.block());
        assertTrue(Context.get().middlewareExecuted());
        assertTrue(ServiceConfigStore.getConfig().isMiddlewareInstalled());

        // Test users blocked but user not blocked :
        ctx = new SampleContextObject();
        ctx.setUser(new User("ID4", "John Doe", "127.0.0.1", 100));
        Context.set(ctx);
        var res4 = ShouldBlockRequest.shouldBlockRequest();
        assertFalse(res4.block());
        assertTrue(Context.get().middlewareExecuted());
        assertTrue(ServiceConfigStore.getConfig().isMiddlewareInstalled());
    }

    @Test
    public void testEndpointsExistButNoMatch() throws SQLException {
        Context.set(null);
        setEmptyConfigWithEndpointList(
                List.of(new Endpoint("POST", "/api2/*", 1, 1000, Collections.emptyList(), false, false, false)));

        // Test with thread cache set & rate-limiting disabled :
        var res1 = ShouldBlockRequest.shouldBlockRequest();
        assertFalse(res1.block());

        Context.set(null);
        setEmptyConfigWithEndpointList(
                List.of(new Endpoint("POST", "/api2/*", 1, 1000, Collections.emptyList(), false, false, true)));

        // Test with thread cache set & rate-limiting enabled :
        var res2 = ShouldBlockRequest.shouldBlockRequest();
        assertFalse(res2.block());
    }

    @Test
    public void testEndpointsExistWithMatch() throws SQLException {
        Context.set(null);
        setEmptyConfigWithEndpointList(
                List.of(new Endpoint("GET", "/api/*", 1, 1000, Collections.emptyList(), false, false, false)));

        // Test with match & rate-limiting disabled :
        var res1 = ShouldBlockRequest.shouldBlockRequest();
        assertFalse(res1.block());

        Context.set(null);
        setEmptyConfigWithEndpointList(
                List.of(new Endpoint("GET", "/api/*", 1, 1000, Collections.emptyList(), false, false, true)));

        // Test with match & rate-limiting enabled :
        var res2 = ShouldBlockRequest.shouldBlockRequest();
        assertFalse(res2.block());
    }

    @Test
    public void testEndpointsExistAndGetsRateLimited() throws SQLException {
        setEmptyConfigWithEndpointList(
                List.of(new Endpoint("GET", "/api/*", 2, 60_000, Collections.emptyList(), false, false, true)));

        Context.set(new SampleContextObject());
        assertFalse(ShouldBlockRequest.shouldBlockRequest().block());
        assertFalse(ShouldBlockRequest.shouldBlockRequest().block());

        Context.set(new SampleContextObject());
        assertFalse(ShouldBlockRequest.shouldBlockRequest().block());
        assertEquals(0, StatisticsStore.getStatsRecord().requests().rateLimited());

        Context.set(new SampleContextObject());
        var res3 = ShouldBlockRequest.shouldBlockRequest();
        var res4 = ShouldBlockRequest.shouldBlockRequest();
        assertTrue(res3.block());
        assertEquals(res3, res4);
        assertEquals("ip", res3.data().trigger());
        assertEquals("192.168.1.1", res3.data().ip());
        assertEquals("ratelimited", res3.data().type());
        assertTrue(res3.data().retryAfterSeconds() > 0);
        assertEquals(1, StatisticsStore.getStatsRecord().requests().rateLimited());
    }

    @Test
    public void testUserBlockingIsRecheckedWithoutConsumingMoreQuota() {
        ServiceConfigStore.updateFromAPIResponse(new APIResponse(
                true,
                "",
                getUnixTimeMS(),
                List.of(new Endpoint("GET", "/api/*", 1, 60_000, Collections.emptyList(), false, false, true)),
                List.of("blocked-user"),
                List.of(),
                false,
                null,
                false,
                true,
                List.of(),
                0));
        var request = new SampleContextObject();
        Context.set(request);
        assertFalse(ShouldBlockRequest.shouldBlockRequest().block());

        request.setUser(new User("blocked-user", "Blocked User", request.getRemoteAddress(), 100));
        var blocked = ShouldBlockRequest.shouldBlockRequest();
        assertTrue(blocked.block());
        assertEquals("blocked", blocked.data().type());
        assertEquals("user", blocked.data().trigger());

        request.setUser(null);
        assertFalse(ShouldBlockRequest.shouldBlockRequest().block());

        Context.set(new SampleContextObject());
        var rateLimited = ShouldBlockRequest.shouldBlockRequest();
        assertTrue(rateLimited.block());
        assertEquals("ratelimited", rateLimited.data().type());
        assertEquals(1, StatisticsStore.getStatsRecord().requests().rateLimited());
    }

    @Test
    public void testLateUserAndGroupChangesDoNotReevaluateRateLimit() {
        setEmptyConfigWithEndpointList(
                List.of(new Endpoint("GET", "/api/*", 1, 60_000, Collections.emptyList(), false, false, true)));

        Context.set(new SampleContextObject());
        assertFalse(ShouldBlockRequest.shouldBlockRequest().block());

        Context.set(new SampleContextObject());
        var ipDecision = ShouldBlockRequest.shouldBlockRequest();
        assertTrue(ipDecision.block());
        assertEquals("ip", ipDecision.data().trigger());

        var user = new SetUser.UserObject("user-1", "Test User");
        SetUser.setUser(user);
        assertEquals(ipDecision, ShouldBlockRequest.shouldBlockRequest());

        SetRateLimitGroup.setRateLimitGroup("group-1");
        assertEquals(ipDecision, ShouldBlockRequest.shouldBlockRequest());

        Context.set(new SampleContextObject());
        SetUser.setUser(user);
        assertFalse(ShouldBlockRequest.shouldBlockRequest().block());

        Context.set(new SampleContextObject());
        SetRateLimitGroup.setRateLimitGroup("group-1");
        assertFalse(ShouldBlockRequest.shouldBlockRequest().block());
        assertEquals(1, StatisticsStore.getStatsRecord().requests().rateLimited());
    }

    @Test
    public void testSpringAsyncCopiesShareRateLimitDecision() throws Exception {
        setEmptyConfigWithEndpointList(
                List.of(new Endpoint("GET", "/api/*", 1, 60_000, Collections.emptyList(), false, false, true)));

        String url = "https://example.com/api/resource";
        var mvc = new SpringMVCContextObject(
                "GET", new StringBuffer(url), "192.168.1.1", Map.of(), new HashMap<>(), new HashMap<>(), null);
        var webflux = new SpringWebfluxContextObject(
                "GET", url, new InetSocketAddress("192.168.1.2", 8080), new HashMap<>(), Map.of(), Map.of());

        assertAsyncCopySharesDecision(mvc, mvc.copyForAsyncTask());
        assertAsyncCopySharesDecision(webflux, webflux.copyForAsyncTask());
    }

    @Test
    public void testZeroRequestLimitBlocksWithoutRetryDelay() {
        setEmptyConfigWithEndpointList(
                List.of(new Endpoint("GET", "/api/*", 0, 1000, Collections.emptyList(), false, false, true)));
        Context.set(new SampleContextObject());

        var result = ShouldBlockRequest.shouldBlockRequest();

        assertTrue(result.block());
        assertEquals("ratelimited", result.data().type());
        assertEquals(0, result.data().retryAfterSeconds());
    }

    @Test
    public void testThreadClientInvalid() throws SQLException {
        Context.set(new SampleContextObject());
        setEmptyConfigWithEndpointList(
                List.of(new Endpoint("GET", "/api/*", 1, 1000, Collections.emptyList(), false, false, true)));

        // Test with match & rate-limiting enabled :
        var res1 = ShouldBlockRequest.shouldBlockRequest();
        assertFalse(res1.block());
    }

    @Test
    public void testNoEndpointsConfigured() throws SQLException {
        // Set up context with a user
        ContextObject ctx = new SampleContextObject();
        ctx.setUser(new User("ID3", "Alice", "192.168.1.3", 100));
        Context.set(ctx);

        // Set up thread cache with no endpoints
        setEmptyConfigWithEndpointList(List.of());

        // Call the method
        var res = ShouldBlockRequest.shouldBlockRequest();

        // Assert that the request is not blocked
        assertFalse(res.block());
    }

    @Test
    public void testBlockedUserWithMultipleEndpoints() throws SQLException {
        // Set up context with a blocked user
        ContextObject ctx = new SampleContextObject();
        ctx.setUser(new User("ID1", "John Doe", "192.168.1.1", 100));
        Context.set(ctx);

        // Set up thread cache with multiple endpoints and a blocked user
        List<Endpoint> endpoints = List.of(
                new Endpoint("GET", "/api/resource", 1, 1000, Collections.emptyList(), false, false, true),
                new Endpoint("POST", "/api/resource", 1, 1000, Collections.emptyList(), false, false, true));
        List<String> blockedUserIds = List.of("ID1");
        ServiceConfigStore.updateFromAPIResponse(new APIResponse(
                true,
                "",
                getUnixTimeMS(),
                endpoints,
                blockedUserIds,
                List.of(),
                false,
                null,
                true,
                false,
                List.of(),
                0));

        // Call the method
        var res = ShouldBlockRequest.shouldBlockRequest();

        // Assert that the request is blocked due to the user being blocked
        assertTrue(res.block());
        assertEquals("user", res.data().trigger());
        assertEquals("blocked", res.data().type());
        assertEquals("192.168.1.1", res.data().ip());
    }

    @Test
    public void testNoUserWithEndpoints() throws SQLException {
        // Set up context without a user
        Context.set(new SampleContextObject());

        // Set up thread cache with endpoints
        setEmptyConfigWithEndpointList(
                List.of(new Endpoint("GET", "/api/resource", 1, 1000, Collections.emptyList(), false, false, true)));

        // Call the method
        var res = ShouldBlockRequest.shouldBlockRequest();

        // Assert that the request is not blocked
        assertFalse(res.block());
    }

    private void assertAsyncCopySharesDecision(ContextObject request, ContextObject copy) throws Exception {
        var executor = Executors.newSingleThreadExecutor();
        var start = new CountDownLatch(1);
        try {
            var asyncDecision = executor.submit(() -> {
                Context.set(copy);
                try {
                    assertTrue(start.await(5, TimeUnit.SECONDS));
                    return ShouldBlockRequest.shouldBlockRequest();
                } finally {
                    Context.reset();
                }
            });

            Context.set(request);
            start.countDown();
            assertFalse(ShouldBlockRequest.shouldBlockRequest().block());
            assertFalse(asyncDecision.get(5, TimeUnit.SECONDS).block());
        } finally {
            executor.shutdownNow();
        }
    }
}
