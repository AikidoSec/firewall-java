package attack_wave_detection;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import dev.aikido.agent_api.context.ContextObject;
import dev.aikido.agent_api.context.JavalinContextObject;
import dev.aikido.agent_api.context.SpringMVCContextObject;
import dev.aikido.agent_api.context.SpringWebfluxContextObject;
import dev.aikido.agent_api.vulnerabilities.attack_wave_detection.WebScanDetector;
import java.net.InetSocketAddress;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import utils.EmptySampleContextObject;

public class WebScanDetectorTest {

    private static ContextObject createTestContext(String path, String method, Map<String, List<String>> query) {
        return new EmptySampleContextObject(path, method, query);
    }

    @Test
    public void testIsWebScanner_PositiveCases() {
        // Test suspicious paths
        assertTrue(WebScanDetector.isWebScanner(createTestContext("/wp-config.php", "GET", Map.of()), 404));
        assertTrue(WebScanDetector.isWebScanner(createTestContext("/.env", "GET", Map.of()), 404));
        assertTrue(WebScanDetector.isWebScanner(createTestContext("/test/.env.bak", "GET", Map.of()), 404));
        assertTrue(WebScanDetector.isWebScanner(createTestContext("/.git/config", "GET", Map.of()), 404));
        assertTrue(WebScanDetector.isWebScanner(createTestContext("/.aws/config", "GET", Map.of()), 404));
        assertTrue(WebScanDetector.isWebScanner(createTestContext("/../secret", "GET", Map.of()), 404));

        // Test suspicious method
        assertTrue(WebScanDetector.isWebScanner(createTestContext("/", "BADMETHOD", Map.of()), 200));

        // Test suspicious query parameters
        assertTrue(WebScanDetector.isWebScanner(
                createTestContext("/", "GET", Map.of("test", List.of("SELECT * FROM admin"))), 200));
        assertTrue(WebScanDetector.isWebScanner(
                createTestContext("/", "GET", Map.of("test", List.of("../etc/passwd"))), 200));
    }

    @Test
    public void testIsWebScanner_NegativeCases() {
        // Test safe paths
        assertFalse(WebScanDetector.isWebScanner(createTestContext("graphql", "POST", Map.of()), 200));
        assertFalse(WebScanDetector.isWebScanner(createTestContext("/api/v1/users", "GET", Map.of()), 200));
        assertFalse(WebScanDetector.isWebScanner(createTestContext("/public/index.html", "GET", Map.of()), 200));
        assertFalse(WebScanDetector.isWebScanner(createTestContext("/static/js/app.js", "GET", Map.of()), 200));
        assertFalse(WebScanDetector.isWebScanner(createTestContext("/uploads/image.png", "GET", Map.of()), 200));

        // Test safe query parameters
        assertFalse(WebScanDetector.isWebScanner(createTestContext("/", "GET", Map.of("test", List.of("1'"))), 200));
        assertFalse(WebScanDetector.isWebScanner(createTestContext("/", "GET", Map.of("test", List.of("abcd"))), 200));
    }

    @ParameterizedTest
    @CsvSource({
        "/.git/?q=example, true",
        "/.git%2F, true",
        "/.git, false",
        "/.git/config, true",
        "/Cargo.lock/, true",
        "/api/uploads/tmp?q=/, false",
        "/api/uploads/tmp/, true"
    })
    void checksTrailingDirectoriesAcrossFrameworks(String pathAndQuery, boolean expected) {
        String url = "http://localhost" + pathAndQuery;
        var javalin = new JavalinContextObject("GET", url, "127.0.0.1", Map.of(), new HashMap<>(), Map.of());
        var mvc = new SpringMVCContextObject(
                "GET", new StringBuffer(url), "127.0.0.1", Map.of(), new HashMap<>(), new HashMap<>(), null);
        var webflux = new SpringWebfluxContextObject(
                "GET", url, new InetSocketAddress("127.0.0.1", 0), new HashMap<>(), Map.of(), Map.of());

        for (ContextObject context : List.of(javalin, mvc, webflux)) {
            assertEquals(expected, WebScanDetector.isWebScanner(context, 200), context.getSource());
        }
    }

    @Test
    public void testWithNull() {
        assertFalse(WebScanDetector.isWebScanner(createTestContext("graphql", "POST", Map.of()), 200));
        assertFalse(WebScanDetector.isWebScanner(createTestContext(null, "POST", Map.of()), 200));
        assertFalse(WebScanDetector.isWebScanner(createTestContext("graphql", null, Map.of()), 200));
        assertFalse(WebScanDetector.isWebScanner(createTestContext(null, null, Map.of()), 200));
    }
}
