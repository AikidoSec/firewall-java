package ratelimiting;

import static dev.aikido.agent_api.helpers.url.BuildRouteFromUrl.buildRouteFromUrl;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static utils.EmptyAPIResponses.emptyAPIResponse;
import static utils.EmptyAPIResponses.setEmptyConfigWithEndpointList;

import dev.aikido.agent_api.background.Endpoint;
import dev.aikido.agent_api.context.RouteMetadata;
import dev.aikido.agent_api.context.User;
import dev.aikido.agent_api.ratelimiting.ShouldRateLimit;
import dev.aikido.agent_api.storage.RateLimiterStore;
import dev.aikido.agent_api.storage.ServiceConfigStore;
import java.util.*;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

public class ShouldRateLimitTest {
    private RouteMetadata createRouteMetadata(String method, String route) {
        return new RouteMetadata(route, route, method);
    }

    @AfterAll
    public static void cleanup() {
        ServiceConfigStore.updateFromAPIResponse(emptyAPIResponse);
        RateLimiterStore.clear();
    }

    @BeforeEach
    public void clearRateLimiter() {
        RateLimiterStore.clear();
    }

    @Test
    public void testRateLimitsByIp() {
        List<Endpoint> endpoints = new ArrayList<>();
        endpoints.add(new Endpoint(
                "POST", "/login", /*maxRequests*/ 3, /*windowSizeMS*/ 1000, List.of(), false, false, true));
        setEmptyConfigWithEndpointList(endpoints);

        RouteMetadata routeMetadata = createRouteMetadata("POST", "/login");
        String remoteAddress = "1.2.3.4";

        assertEquals(
                new ShouldRateLimit.RateLimitDecision(false, null),
                ShouldRateLimit.shouldRateLimit(routeMetadata, null, null, remoteAddress));
        assertEquals(
                new ShouldRateLimit.RateLimitDecision(false, null),
                ShouldRateLimit.shouldRateLimit(routeMetadata, null, null, remoteAddress));
        assertEquals(
                new ShouldRateLimit.RateLimitDecision(false, null),
                ShouldRateLimit.shouldRateLimit(routeMetadata, null, null, remoteAddress));
        assertEquals(
                new ShouldRateLimit.RateLimitDecision(true, "ip", 1),
                ShouldRateLimit.shouldRateLimit(routeMetadata, null, null, remoteAddress));
    }

    @Test
    void testEmbeddedIpv4PathUsesSameExactRouteLimitAsHexIpv6Path() {
        setEmptyConfigWithEndpointList(
                List.of(new Endpoint("GET", "/lookup/:ip", 1, 60_000, List.of(), false, false, true)));

        String remoteAddress = "198.51.100.10";
        String hexPath = "/lookup/::ffff:c000:201";
        var hexRoute = new RouteMetadata(buildRouteFromUrl(hexPath), hexPath, "GET");
        assertFalse(ShouldRateLimit.shouldRateLimit(hexRoute, null, null, remoteAddress)
                .block());

        String mixedPath = "/lookup/[::0ffff:192.0.2.001]";
        var mixedRoute = new RouteMetadata(buildRouteFromUrl(mixedPath), mixedPath, "GET");
        assertTrue(ShouldRateLimit.shouldRateLimit(mixedRoute, null, null, remoteAddress)
                .block());
    }

    @Test
    public void testLiteralIpPathRateLimitWorksWithOrWithoutNormalizedRule() {
        String path = "/lookup/192.0.2.0001";
        String requestPath = path + "/";
        var metadata = new RouteMetadata(buildRouteFromUrl(requestPath), requestPath, "GET");
        var literal = new Endpoint("GET", path, 1, 60_000, List.of(), false, false, true);
        var normalized = new Endpoint("GET", "/lookup/:ip", 10, 60_000, List.of(), false, false, true);
        String remoteAddress = "198.51.100.10";

        for (var endpoints : List.of(List.of(literal), List.of(normalized, literal))) {
            RateLimiterStore.clear();
            setEmptyConfigWithEndpointList(endpoints);

            assertFalse(ShouldRateLimit.shouldRateLimit(metadata, null, null, remoteAddress)
                    .block());
            assertTrue(ShouldRateLimit.shouldRateLimit(metadata, null, null, remoteAddress)
                    .block());
        }
    }

    @Test
    public void testNormalizedRateLimitForExactMethodWinsOverLiteralRuleForAnyMethod() {
        String path = "/lookup/192.0.2.0001";
        var metadata = new RouteMetadata(buildRouteFromUrl(path), path, "GET");
        setEmptyConfigWithEndpointList(List.of(
                new Endpoint("*", path, 1, 60_000, List.of(), false, false, true),
                new Endpoint("GET", "/lookup/:ip", 2, 60_000, List.of(), false, false, true)));
        String remoteAddress = "198.51.100.10";

        assertFalse(ShouldRateLimit.shouldRateLimit(metadata, null, null, remoteAddress)
                .block());
        assertFalse(ShouldRateLimit.shouldRateLimit(metadata, null, null, remoteAddress)
                .block());
        assertTrue(ShouldRateLimit.shouldRateLimit(metadata, null, null, remoteAddress)
                .block());
    }

    @Test
    public void testRateLimitingByUser() {
        List<Endpoint> endpoints = new ArrayList<>();
        endpoints.add(new Endpoint(
                "POST", "/login", /*maxRequests*/ 3, /*windowSizeMS*/ 1000, List.of(), false, false, true));
        setEmptyConfigWithEndpointList(endpoints);

        RouteMetadata routeMetadata = createRouteMetadata("POST", "/login");
        User user = new User("user123", "John Doe", "1.1.1.1", 0);

        assertEquals(
                new ShouldRateLimit.RateLimitDecision(false, null),
                ShouldRateLimit.shouldRateLimit(routeMetadata, user, null, "1.2.3.4"));
        assertEquals(
                new ShouldRateLimit.RateLimitDecision(false, null),
                ShouldRateLimit.shouldRateLimit(routeMetadata, user, null, "1.2.3.5"));
        assertEquals(
                new ShouldRateLimit.RateLimitDecision(false, null),
                ShouldRateLimit.shouldRateLimit(routeMetadata, user, null, "1.2.3.6"));
        assertEquals(
                new ShouldRateLimit.RateLimitDecision(true, "user", 1),
                ShouldRateLimit.shouldRateLimit(routeMetadata, user, null, "1.2.3.7"));
    }

    @Test
    public void testRateLimitingWithWildcard() {
        List<Endpoint> endpoints = new ArrayList<>();
        endpoints.add(new Endpoint(
                "POST", "/api/*", /*maxRequests*/ 3, /*windowSizeMS*/ 1000, List.of(), false, false, true));
        setEmptyConfigWithEndpointList(endpoints);

        // Test requests to different API endpoints
        RouteMetadata routeMetadataLogin = createRouteMetadata("POST", "/api/login");
        RouteMetadata routeMetadataLogout = createRouteMetadata("POST", "/api/logout");
        RouteMetadata routeMetadataResetPassword = createRouteMetadata("POST", "/api/reset-password");

        assertEquals(
                new ShouldRateLimit.RateLimitDecision(false, null),
                ShouldRateLimit.shouldRateLimit(routeMetadataLogin, null, null, "1.2.3.4"));
        assertEquals(
                new ShouldRateLimit.RateLimitDecision(false, null),
                ShouldRateLimit.shouldRateLimit(routeMetadataLogout, null, null, "1.2.3.4"));
        assertEquals(
                new ShouldRateLimit.RateLimitDecision(false, null),
                ShouldRateLimit.shouldRateLimit(routeMetadataResetPassword, null, null, "1.2.3.4"));

        // This request should trigger the rate limit
        assertEquals(
                new ShouldRateLimit.RateLimitDecision(true, "ip", 1),
                ShouldRateLimit.shouldRateLimit(routeMetadataLogin, null, null, "1.2.3.4"));
    }

    @Test
    public void testRateLimitingByUserWithSameIp() {
        List<Endpoint> endpoints = new ArrayList<>();
        endpoints.add(new Endpoint(
                "POST", "/login", /*maxRequests*/ 3, /*windowSizeMS*/ 1000, List.of(), false, false, true));
        setEmptyConfigWithEndpointList(endpoints);

        RouteMetadata routeMetadata = createRouteMetadata("POST", "/login");
        User user = new User("user123", "John Doe", "1.2.3.4", 0);

        // First three requests should not be blocked
        assertEquals(
                new ShouldRateLimit.RateLimitDecision(false, null),
                ShouldRateLimit.shouldRateLimit(routeMetadata, user, null, "1.2.3.4"));
        assertEquals(
                new ShouldRateLimit.RateLimitDecision(false, null),
                ShouldRateLimit.shouldRateLimit(routeMetadata, user, null, "1.2.3.4"));
        assertEquals(
                new ShouldRateLimit.RateLimitDecision(false, null),
                ShouldRateLimit.shouldRateLimit(routeMetadata, user, null, "1.2.3.4"));

        // This request should trigger the rate limit
        assertEquals(
                new ShouldRateLimit.RateLimitDecision(true, "user", 1),
                ShouldRateLimit.shouldRateLimit(routeMetadata, user, null, "1.2.3.4"));
    }

    @Test
    public void testRateLimitingWithWildcard2() {
        List<Endpoint> endpoints = new ArrayList<>();
        endpoints.add(
                new Endpoint("*", "/api/*", /*maxRequests*/ 3, /*windowSizeMS*/ 1000, List.of(), false, false, true));
        setEmptyConfigWithEndpointList(endpoints);

        // Test requests to different API endpoints with various methods
        RouteMetadata metadata = createRouteMetadata("POST", "/api/login");
        assertEquals(
                new ShouldRateLimit.RateLimitDecision(false, null),
                ShouldRateLimit.shouldRateLimit(metadata, null, null, "1.2.3.4"));

        metadata = createRouteMetadata("GET", "/api/logout");
        assertEquals(
                new ShouldRateLimit.RateLimitDecision(false, null),
                ShouldRateLimit.shouldRateLimit(metadata, null, null, "1.2.3.4"));

        metadata = createRouteMetadata("PUT", "/api/reset-password");
        assertEquals(
                new ShouldRateLimit.RateLimitDecision(false, null),
                ShouldRateLimit.shouldRateLimit(metadata, null, null, "1.2.3.4"));

        // This request should trigger the rate limit
        metadata = createRouteMetadata("GET", "/api/login");
        assertEquals(
                new ShouldRateLimit.RateLimitDecision(true, "ip", 1),
                ShouldRateLimit.shouldRateLimit(metadata, null, null, "1.2.3.4"));
    }

    @Test
    public void testRateLimitingByUserWithDifferentIps() {
        List<Endpoint> endpoints = new ArrayList<>();
        endpoints.add(new Endpoint(
                "POST", "/login", /*maxRequests*/ 3, /*windowSizeMS*/ 1000, List.of(), false, false, true));
        setEmptyConfigWithEndpointList(endpoints);

        // First request from first IP
        RouteMetadata metadata = createRouteMetadata("POST", "/login");
        assertEquals(
                new ShouldRateLimit.RateLimitDecision(false, null),
                ShouldRateLimit.shouldRateLimit(metadata, new User("123", "User 123", "1.2.3.4", 0), null, "1.2.3.4"));

        // First request from second IP
        assertEquals(
                new ShouldRateLimit.RateLimitDecision(false, null),
                ShouldRateLimit.shouldRateLimit(metadata, new User("123", "User 123", "4.3.2.1", 0), null, "4.3.2.1"));

        // Second request from first IP
        assertEquals(
                new ShouldRateLimit.RateLimitDecision(false, null),
                ShouldRateLimit.shouldRateLimit(metadata, new User("123", "User 123", "1.2.3.4", 0), null, "1.2.3.4"));

        // This request from second IP should trigger the rate limit
        assertEquals(
                new ShouldRateLimit.RateLimitDecision(true, "user", 1),
                ShouldRateLimit.shouldRateLimit(metadata, new User("123", "User 123", "4.3.2.1", 0), null, "4.3.2.1"));
    }

    @Test
    public void testRateLimitingSameIpDifferentUsers() {
        List<Endpoint> endpoints = new ArrayList<>();
        endpoints.add(new Endpoint(
                "POST", "/login", /*maxRequests*/ 3, /*windowSizeMS*/ 1000, List.of(), false, false, true));
        setEmptyConfigWithEndpointList(endpoints);

        // First request from user 1
        RouteMetadata metadata = createRouteMetadata("POST", "/login");
        assertEquals(
                new ShouldRateLimit.RateLimitDecision(false, null),
                ShouldRateLimit.shouldRateLimit(metadata, new User("123", "User 123", "1.2.3.4", 0), null, "1.2.3.4"));

        // First request from user 2
        assertEquals(
                new ShouldRateLimit.RateLimitDecision(false, null),
                ShouldRateLimit.shouldRateLimit(
                        metadata, new User("123456", "User 456", "1.2.3.4", 0), null, "1.2.3.4"));

        // Second request from user 1
        assertEquals(
                new ShouldRateLimit.RateLimitDecision(false, null),
                ShouldRateLimit.shouldRateLimit(metadata, new User("123", "User 123", "1.2.3.4", 0), null, "1.2.3.4"));

        // Second request from user 2
        assertEquals(
                new ShouldRateLimit.RateLimitDecision(false, null),
                ShouldRateLimit.shouldRateLimit(
                        metadata, new User("123456", "User 456", "1.2.3.4", 0), null, "1.2.3.4"));
    }

    @Test
    public void testRateLimitsByUserWithDifferentIps() {
        List<Endpoint> endpoints = new ArrayList<>();
        endpoints.add(new Endpoint(
                "POST", "/login", /*maxRequests*/ 3, /*windowSizeMS*/ 1000, List.of(), false, false, true));
        setEmptyConfigWithEndpointList(endpoints);
        RouteMetadata metadata = createRouteMetadata("POST", "/login");

        // First request from user 123, IP 1.2.3.4
        assertEquals(
                new ShouldRateLimit.RateLimitDecision(false, null),
                ShouldRateLimit.shouldRateLimit(
                        metadata, new User("123", "User 123", "1.2.3.4", 0), "group1", "1.2.3.4"));
        // First request from user 123, IP 4.3.2.1
        assertEquals(
                new ShouldRateLimit.RateLimitDecision(false, null),
                ShouldRateLimit.shouldRateLimit(
                        metadata, new User("123", "User 123", "4.3.2.1", 0), "group1", "4.3.2.1"));
        // Second request from user 123, IP 1.2.3.4
        assertEquals(
                new ShouldRateLimit.RateLimitDecision(false, null),
                ShouldRateLimit.shouldRateLimit(
                        metadata, new User("123", "User 123", "1.2.3.4", 0), "group1", "1.2.3.4"));
        // This request should trigger the rate limit by group
        assertEquals(
                new ShouldRateLimit.RateLimitDecision(true, "group", 1),
                ShouldRateLimit.shouldRateLimit(
                        metadata, new User("123", "User 123", "4.3.2.1", 0), "group1", "4.3.2.1"));
    }

    @Test
    public void testRateLimitsDifferentUsersInSameGroup() {
        List<Endpoint> endpoints = new ArrayList<>();
        endpoints.add(new Endpoint(
                "POST", "/login", /*maxRequests*/ 3, /*windowSizeMS*/ 1000, List.of(), false, false, true));
        setEmptyConfigWithEndpointList(endpoints);
        RouteMetadata metadata = createRouteMetadata("POST", "/login");

        // First request from user 123, IP 1.2.3.4
        assertEquals(
                new ShouldRateLimit.RateLimitDecision(false, null),
                ShouldRateLimit.shouldRateLimit(
                        metadata, new User("123", "User 123", "1.2.3.4", 0), "group1", "1.2.3.4"));
        // First request from user 456, IP 4.3.2.1
        assertEquals(
                new ShouldRateLimit.RateLimitDecision(false, null),
                ShouldRateLimit.shouldRateLimit(
                        metadata, new User("456", "User 456", "4.3.2.1", 0), "group1", "4.3.2.1"));
        // Second request from user 789, IP 1.2.3.4
        assertEquals(
                new ShouldRateLimit.RateLimitDecision(false, null),
                ShouldRateLimit.shouldRateLimit(
                        metadata, new User("789", "User 789", "1.2.3.4", 0), "group1", "1.2.3.4"));
        // This request should trigger the rate limit by group
        assertEquals(
                new ShouldRateLimit.RateLimitDecision(true, "group", 1),
                ShouldRateLimit.shouldRateLimit(
                        metadata, new User("101112", "User 101112", "4.3.2.1", 0), "group1", "4.3.2.1"));
    }

    @Test
    public void testWorksWithMultipleRateLimitGroupsAndDifferentUsers() {
        List<Endpoint> endpoints = new ArrayList<>();
        endpoints.add(new Endpoint(
                "POST", "/login", /*maxRequests*/ 2, /*windowSizeMS*/ 1000, List.of(), false, false, true));
        setEmptyConfigWithEndpointList(endpoints);
        RouteMetadata metadata = createRouteMetadata("POST", "/login");

        // First request from user 123, group1
        assertEquals(
                new ShouldRateLimit.RateLimitDecision(false, null),
                ShouldRateLimit.shouldRateLimit(
                        metadata, new User("123", "User 123", "1.2.3.4", 0), "group1", "1.2.3.4"));
        // Second request from user 789, group1
        assertEquals(
                new ShouldRateLimit.RateLimitDecision(false, null),
                ShouldRateLimit.shouldRateLimit(
                        metadata, new User("789", "User 789", "1.2.3.4", 0), "group1", "1.2.3.4"));
        // First request from user 101112, group2
        assertEquals(
                new ShouldRateLimit.RateLimitDecision(false, null),
                ShouldRateLimit.shouldRateLimit(
                        metadata, new User("101112", "User 101112", "4.3.2.1", 0), "group2", "4.3.2.1"));
        // This request should trigger the rate limit for group1
        assertEquals(
                new ShouldRateLimit.RateLimitDecision(true, "group", 1),
                ShouldRateLimit.shouldRateLimit(
                        metadata, new User("789", "User 789", "1.2.3.4", 0), "group1", "1.2.3.4"));
        // This request should also trigger the rate limit for group1
        assertEquals(
                new ShouldRateLimit.RateLimitDecision(true, "group", 1),
                ShouldRateLimit.shouldRateLimit(
                        metadata, new User("4321", "User 4321", "1.2.3.4", 0), "group1", "1.2.3.4"));
        // First request from user 953, group2
        assertEquals(
                new ShouldRateLimit.RateLimitDecision(false, null),
                ShouldRateLimit.shouldRateLimit(
                        metadata, new User("953", "User 953", "4.3.2.1", 0), "group2", "4.3.2.1"));
        // This request should trigger the rate limit for group2
        assertEquals(
                new ShouldRateLimit.RateLimitDecision(true, "group", 1),
                ShouldRateLimit.shouldRateLimit(
                        metadata, new User("1563", "User 1563", "4.3.2.1", 0), "group2", "4.3.2.1"));
    }

    @Test
    public void testRateLimitsByGroupIfUserIsNotSet() {
        List<Endpoint> endpoints = new ArrayList<>();
        endpoints.add(new Endpoint(
                "POST", "/login", /*maxRequests*/ 3, /*windowSizeMS*/ 1000, List.of(), false, false, true));
        setEmptyConfigWithEndpointList(endpoints);
        RouteMetadata metadata = createRouteMetadata("POST", "/login");

        // First request, no user, IP 1.2.3.4
        assertEquals(
                new ShouldRateLimit.RateLimitDecision(false, null),
                ShouldRateLimit.shouldRateLimit(metadata, null, "group1", "1.2.3.4"));
        // Second request, no user, IP 4.3.2.1
        assertEquals(
                new ShouldRateLimit.RateLimitDecision(false, null),
                ShouldRateLimit.shouldRateLimit(metadata, null, "group1", "4.3.2.1"));
        // Third request, no user, IP 1.2.3.4
        assertEquals(
                new ShouldRateLimit.RateLimitDecision(false, null),
                ShouldRateLimit.shouldRateLimit(metadata, null, "group1", "1.2.3.4"));
        // This request should trigger the rate limit by group
        assertEquals(
                new ShouldRateLimit.RateLimitDecision(true, "group", 1),
                ShouldRateLimit.shouldRateLimit(metadata, null, "group1", "4.3.2.1"));
    }

    @Test
    public void testDoesNotRateLimitExcludedUsers() {
        List<Endpoint> endpoints = new ArrayList<>();
        endpoints.add(new Endpoint(
                "POST", "/login", /*maxRequests*/ 3, /*windowSizeMS*/ 1000, List.of(), false, false, true));
        utils.EmptyAPIResponses.setEmptyConfigWithEndpointListAndExcludedUsers(endpoints, List.of("excluded-user-id"));

        RouteMetadata routeMetadata = createRouteMetadata("POST", "/login");
        User excludedUser = new User("excluded-user-id", "John Doe", "1.1.1.1", 0);

        for (int i = 0; i < 5; i++) {
            assertEquals(
                    new ShouldRateLimit.RateLimitDecision(false, null),
                    ShouldRateLimit.shouldRateLimit(routeMetadata, excludedUser, null, "1.2.3.4"));
        }
    }

    @Test
    public void testDoesNotRateLimitExcludedUsersInGroup() {
        List<Endpoint> endpoints = new ArrayList<>();
        endpoints.add(new Endpoint(
                "POST", "/login", /*maxRequests*/ 3, /*windowSizeMS*/ 1000, List.of(), false, false, true));
        utils.EmptyAPIResponses.setEmptyConfigWithEndpointListAndExcludedUsers(endpoints, List.of("excluded-user-id"));

        RouteMetadata routeMetadata = createRouteMetadata("POST", "/login");
        User excludedUser = new User("excluded-user-id", "John Doe", "1.1.1.1", 0);

        for (int i = 0; i < 5; i++) {
            assertEquals(
                    new ShouldRateLimit.RateLimitDecision(false, null),
                    ShouldRateLimit.shouldRateLimit(routeMetadata, excludedUser, "group1", "1.2.3.4"));
        }
    }

    // Builds the metadata the way the context objects do: the route is derived from the request URL.
    private void assertBlockedAfterThreeRequests(String url) {
        RateLimiterStore.clear();
        RouteMetadata routeMetadata = new RouteMetadata(buildRouteFromUrl(url), url, "GET");
        for (int i = 0; i < 3; i++) {
            assertEquals(
                    new ShouldRateLimit.RateLimitDecision(false, null),
                    ShouldRateLimit.shouldRateLimit(routeMetadata, null, null, "1.2.3.4"),
                    url);
        }
        var decision = ShouldRateLimit.shouldRateLimit(routeMetadata, null, null, "1.2.3.4");
        assertTrue(decision.block(), url);
        assertEquals("ip", decision.trigger(), url);
    }

    @Test
    public void testDotSegmentsDoNotEscapeTheRouteTheyAreServedUnder() {
        // Spring MVC, Spring WebFlux and Javalin match dot segments literally: these reach the /files/** handler.
        setEmptyConfigWithEndpointList(
                List.of(new Endpoint("GET", "/files/*", 3, 60000, List.of(), false, false, true)));

        assertBlockedAfterThreeRequests("http://localhost:8080/files/../admin/delete");
        assertBlockedAfterThreeRequests("http://localhost:8080/files/x/../../admin/delete");
        assertBlockedAfterThreeRequests("http://localhost:8080/files/%2e%2e/admin/delete");
        assertBlockedAfterThreeRequests("http://localhost:8080/files/..;/admin/delete");
    }

    @Test
    public void testDotSegmentsDoNotEscapeTheRouteTheyResolveTo() {
        // Servlet containers resolve dot segments before picking a servlet: these reach a servlet mapped on /admin/*.
        setEmptyConfigWithEndpointList(List.of(
                new Endpoint("GET", "/public/*", 100, 60000, List.of(), false, false, true),
                new Endpoint("GET", "/admin/*", 3, 60000, List.of(), false, false, true)));

        assertBlockedAfterThreeRequests("http://localhost:8080/admin/delete");
        assertBlockedAfterThreeRequests("http://localhost:8080/public/../admin/delete");
        assertBlockedAfterThreeRequests("http://localhost:8080/public/%2e%2e/admin/delete");
        assertBlockedAfterThreeRequests("http://localhost:8080/a/b/../../admin/delete");
        assertBlockedAfterThreeRequests("http://localhost:8080/public/..;/admin/delete");
    }

    @Test
    public void testLooserResolvedRuleDoesNotDisplaceStricterLiteralWildcard() {
        setEmptyConfigWithEndpointList(List.of(
                new Endpoint("GET", "/catalog/*", 1, 60000, List.of(), false, false, true),
                new Endpoint("GET", "/reports/monthly", 2, 60000, List.of(), false, false, true)));

        RouteMetadata direct = createRouteMetadata("GET", "/reports/monthly");
        RouteMetadata catalog = createRouteMetadata("GET", "/catalog/index");
        String ambiguousUrl = "http://localhost:8080/catalog/../reports/monthly";
        RouteMetadata ambiguous = new RouteMetadata(buildRouteFromUrl(ambiguousUrl), ambiguousUrl, "GET");
        String ip = "1.2.3.4";

        assertFalse(ShouldRateLimit.shouldRateLimit(catalog, null, null, ip).block());
        assertTrue(ShouldRateLimit.shouldRateLimit(ambiguous, null, null, ip).block());

        assertFalse(ShouldRateLimit.shouldRateLimit(direct, null, null, ip).block());
        assertFalse(ShouldRateLimit.shouldRateLimit(direct, null, null, ip).block());
        assertTrue(ShouldRateLimit.shouldRateLimit(direct, null, null, ip).block());
    }

    @Test
    public void testAlternativeSpellingsOfARouteAreRateLimited() {
        setEmptyConfigWithEndpointList(
                List.of(new Endpoint("GET", "/admin/delete", 3, 60000, List.of(), false, false, true)));

        assertBlockedAfterThreeRequests("http://localhost:8080/admin;x=y/delete");
        assertBlockedAfterThreeRequests("http://localhost:8080/admin/delete;x=y");
        assertBlockedAfterThreeRequests("http://localhost:8080//admin//delete");
        assertBlockedAfterThreeRequests("http://localhost:8080/%61dmin/delete");
    }

    @Test
    public void testRateLimitMatchesRawPath() {
        setEmptyConfigWithEndpointList(
                List.of(new Endpoint("GET", "/reports;view=full/*", 3, 60000, List.of(), false, false, true)));

        assertBlockedAfterThreeRequests("http://localhost:8080/reports;view=full/monthly");
        assertFalse(
                ShouldRateLimit.shouldRateLimit(createRouteMetadata("GET", "/reports/monthly"), null, null, "1.2.3.4")
                        .block());
    }

    @Test
    public void testUrlsRejectedByJavaNetUriAreStillRateLimited() {
        // Tomcat and Jetty serve these, although java.net.URI refuses to parse them.
        setEmptyConfigWithEndpointList(List.of(
                new Endpoint("GET", "/admin/delete", 3, 60000, List.of(), false, false, true),
                new Endpoint("GET", "/files/*", 3, 60000, List.of(), false, false, true)));

        assertBlockedAfterThreeRequests("http://localhost:8080/admin/delete?q=%zz");
        assertBlockedAfterThreeRequests("http://localhost:8080/admin/delete?q=a|b");
        assertBlockedAfterThreeRequests("http://localhost:8080/files/a|b");
        assertBlockedAfterThreeRequests("http://localhost:8080/files/{x}");
    }
}
