package vulnerabilities;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import dev.aikido.agent_api.context.Context;
import dev.aikido.agent_api.context.ContextObject;
import dev.aikido.agent_api.context.ServletContextObject;
import dev.aikido.agent_api.context.SpringMVCContextObject;
import dev.aikido.agent_api.vulnerabilities.Detector;
import dev.aikido.agent_api.vulnerabilities.Scanner;
import dev.aikido.agent_api.vulnerabilities.StringsFromContext;
import dev.aikido.agent_api.vulnerabilities.Vulnerabilities;
import java.util.*;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

public class StringsFromContextTest {
    private SpringMVCContextObject springContextObject;

    @BeforeEach
    void setUp() {
        springContextObject = new SpringMVCContextObject(
                "GET",
                new StringBuffer("http://localhost/test"),
                "192.168.1.1",
                /* query: */ Map.of("param1", new String[] {"value1"}, "param2", new String[] {"value2"}),
                /* cookies: */ new HashMap<>(Map.of(
                        "sessionId", List.of("abc123"),
                        "userId", List.of("user1"))),
                /* headers: */ new HashMap<>(Map.of(
                        "content-type", new Vector<>(List.of("application/json")).elements(),
                        "authorization", new Vector<>(List.of("Bearer token")).elements())),
                null);
    }

    @Test
    public void testExtractsFromRequest() {
        Map<String, Map<String, String>> strings = new StringsFromContext(springContextObject).getAll();
        assertEquals(
                Map.of(
                        "body", Map.of(),
                        "headers",
                                Map.of(
                                        "content-type", ".",
                                        "authorization", ".",
                                        "application/json", ".content-type.[0]",
                                        "Bearer token", ".authorization.[0]"),
                        "cookies",
                                Map.of(
                                        "user1",
                                        ".userId.[0]",
                                        "abc123",
                                        ".sessionId.[0]",
                                        "sessionId",
                                        ".",
                                        "userId",
                                        "."),
                        "routeParams", Map.of(),
                        "query",
                                Map.of(
                                        "value2", ".param2.[0]",
                                        "value1", ".param1.[0]",
                                        "param1", ".",
                                        "param2", ".")),
                strings);
    }

    @Test
    public void testExtractsFromRequestAndBody() {
        springContextObject.setBody(List.of("1", "20", "2"));
        Map<String, Map<String, String>> strings = new StringsFromContext(springContextObject).getAll();
        assertEquals(
                Map.of(
                        "body", Map.of("1", ".[0]", "2", ".[2]", "20", ".[1]"),
                        "headers",
                                Map.of(
                                        "content-type", ".",
                                        "authorization", ".",
                                        "application/json", ".content-type.[0]",
                                        "Bearer token", ".authorization.[0]"),
                        "cookies",
                                Map.of(
                                        "user1",
                                        ".userId.[0]",
                                        "abc123",
                                        ".sessionId.[0]",
                                        "sessionId",
                                        ".",
                                        "userId",
                                        "."),
                        "routeParams", Map.of(),
                        "query",
                                Map.of(
                                        "value2", ".param2.[0]",
                                        "value1", ".param1.[0]",
                                        "param1", ".",
                                        "param2", ".")),
                strings);
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void extractsBodyWhenReadingItTriggersAnotherScan(boolean servletSnapshot) {
        var nestedInputs = new HashSet<String>();
        var probe = new Vulnerabilities.Vulnerability() {
            @Override
            public Detector getDetector() {
                return (input, arguments) -> {
                    nestedInputs.add(input);
                    return new Detector.DetectorResult();
                };
            }

            @Override
            public String getKind() {
                return "test-probe";
            }
        };
        var body = new AbstractList<String>() {
            private boolean scanned;

            @Override
            public String get(int index) {
                if (!scanned) {
                    scanned = true;
                    Scanner.scanForGivenVulnerability(probe, "read-body", new String[0]);
                }
                return "lazy-value";
            }

            @Override
            public int size() {
                return 1;
            }
        };

        ContextObject context = springContextObject;
        if (servletSnapshot) {
            var servlet = new ServletContextObject(
                    "POST", "http://localhost/test", "192.168.1.1", Map.of(), new HashMap<>(), new HashMap<>());
            servlet.setParsedForm(Map.of("original", List.of("captured-value")));
            var snapshot = servlet.copyForAsyncTask();
            snapshot.setBodyElement("bound", body);
            context = snapshot;
        } else {
            springContextObject.setBody(body);
        }

        var restore = Context.openAsyncScope(context, false);
        try {
            var extracted = new StringsFromContext(context).getExtractions().get("body");
            assertTrue(nestedInputs.contains("lazy-value"));
            assertTrue(extracted.values().contains("lazy-value"));
            if (servletSnapshot) {
                assertTrue(extracted.values().contains("captured-value"));
            }
        } finally {
            restore.run();
        }
    }

    @Test
    public void testExtractsFromRequestAndRouteParams() {
        springContextObject.setParameter("1", "one");
        springContextObject.setParameter("2", "two");
        springContextObject.setParameter("20", "twenty");
        Map<String, Map<String, String>> strings = new StringsFromContext(springContextObject).getAll();
        assertEquals(
                Map.of(
                        "body", Map.of(),
                        "headers",
                                Map.of(
                                        "content-type", ".",
                                        "authorization", ".",
                                        "application/json", ".content-type.[0]",
                                        "Bearer token", ".authorization.[0]"),
                        "cookies",
                                Map.of(
                                        "user1",
                                        ".userId.[0]",
                                        "abc123",
                                        ".sessionId.[0]",
                                        "sessionId",
                                        ".",
                                        "userId",
                                        "."),
                        "routeParams", Map.of("1", ".", "2", ".", "two", ".2", "20", ".", "one", ".1", "twenty", ".20"),
                        "query",
                                Map.of(
                                        "value2", ".param2.[0]",
                                        "value1", ".param1.[0]",
                                        "param1", ".",
                                        "param2", ".")),
                strings);
    }
}
