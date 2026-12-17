package ratelimiting;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static utils.EmptyAPIResponses.emptyAPIResponse;
import static utils.EmptyAPIResponses.setEmptyConfigWithEndpointList;

import dev.aikido.agent_api.background.Endpoint;
import dev.aikido.agent_api.context.RouteMetadata;
import dev.aikido.agent_api.ratelimiting.ShouldRateLimit;
import dev.aikido.agent_api.storage.RateLimiterStore;
import dev.aikido.agent_api.storage.ServiceConfigStore;
import java.util.List;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

class IpRateLimitBucketsTest {
    @AfterEach
    void resetRateLimiting() {
        ServiceConfigStore.updateFromAPIResponse(emptyAPIResponse);
        RateLimiterStore.clear();
    }

    @ParameterizedTest
    @CsvSource({
        "2001:db8:0:1::1, 2001:0DB8:0000:0001:abcd:0:0:2, true",
        "2001:db8:0:1::1, 2001:db8:0:2::1, false",
        "fe80::1%en0, fe80::2%2, true",
        "192.0.2.1, 192.0.2.2, false",
        "::ffff:192.0.2.1, 192.0.2.1, true",
        "192.0.2.1, 0:0:0:0:0:ffff:c000:201, true",
        "::ffff:192.0.2.1, 0:0:0:0:0:ffff:c000:202, false",
        "2001:db8::1/64, 2001:db8::2, false"
    })
    void groupsIpRateLimitsBySubnet(String firstAddress, String secondAddress, boolean shareBucket) {
        setEmptyConfigWithEndpointList(List.of(new Endpoint(
                "POST", "/login", /*maxRequests*/ 1, /*windowSizeMS*/ 60_000, List.of(), false, false, true)));
        RouteMetadata routeMetadata = new RouteMetadata("/login", "/login", "POST");

        assertFalse(ShouldRateLimit.shouldRateLimit(routeMetadata, null, null, firstAddress)
                .block());
        var secondDecision = ShouldRateLimit.shouldRateLimit(routeMetadata, null, null, secondAddress);
        assertEquals(shareBucket, secondDecision.block());
        assertEquals(shareBucket ? "ip" : null, secondDecision.trigger());
        assertEquals(
                "ip",
                ShouldRateLimit.shouldRateLimit(routeMetadata, null, null, secondAddress)
                        .trigger());
    }
}
