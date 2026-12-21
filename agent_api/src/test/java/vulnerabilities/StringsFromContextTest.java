package vulnerabilities;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import dev.aikido.agent_api.context.SpringMVCContextObject;
import dev.aikido.agent_api.vulnerabilities.StringsFromContext;
import java.util.*;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

public class StringsFromContextTest {
    private SpringMVCContextObject springContextObject;

    @Test
    void decodePassBudgetIsSharedByAsyncCopiesAndRequestSources() {
        List<String> body = new ArrayList<>();
        for (int index = 0; index < 1_024; index++) {
            body.add("item%20" + index);
        }
        springContextObject.setBody(body);
        springContextObject.setParameter("page", "next%20page");

        SpringMVCContextObject firstCopy = springContextObject.copyForAsyncTask();
        SpringMVCContextObject secondCopy = springContextObject.copyForAsyncTask();
        Map<String, Map<String, String>> firstStrings = new StringsFromContext(firstCopy).getAll();
        assertEquals(2 * body.size(), firstStrings.get("body").size());
        assertEquals(
                firstStrings.get("body"),
                new StringsFromContext(secondCopy).getAll().get("body"));

        Map<String, Map<String, String>> originalStrings = new StringsFromContext(springContextObject).getAll();
        assertEquals(firstStrings.get("body"), originalStrings.get("body"));
        assertEquals(".page", originalStrings.get("routeParams").get("next%20page"));
        assertFalse(originalStrings.get("routeParams").containsKey("next page"));
    }

    @Test
    void textBudgetSkipsOversizedPassesAndKeepsRawInputAfterExhaustion() {
        String oversized = "a".repeat(256 * 1_024) + "%20";
        String fitsExactly = "b".repeat(256 * 1_024 - 3) + "%20";
        springContextObject.setBody(List.of(oversized, fitsExactly, "last%20item"));

        Map<String, String> body =
                new StringsFromContext(springContextObject).getAll().get("body");
        assertEquals(4, body.size());
        assertTrue(body.containsKey(oversized));
        assertTrue(body.containsKey(fitsExactly));
        assertEquals(".[1]", body.get("b".repeat(256 * 1_024 - 3) + " "));
        assertTrue(body.containsKey("last%20item"));
    }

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
