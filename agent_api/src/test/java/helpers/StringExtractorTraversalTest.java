package helpers;

import static dev.aikido.agent_api.helpers.extraction.StringExtractor.extractStringsFromObject;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.fasterxml.jackson.databind.ObjectMapper;
import dev.aikido.agent_api.helpers.extraction.StringExtractor;
import dev.aikido.agent_api.vulnerabilities.StringsFromContext;
import dev.aikido.agent_api.vulnerabilities.path_traversal.PathTraversalDetector;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Base64;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import utils.EmptySampleContextObject;

class StringExtractorTraversalTest {
    @Test
    void testDepthLimitKeepsScanningSiblingFields() {
        Object nested = "deep leaf";
        for (int i = 0; i < 256; i++) {
            nested = List.of(nested);
        }
        Map<String, Object> input = new LinkedHashMap<>();
        input.put("nested", nested);
        input.put("label", "sibling value");

        Map<String, String> result = extractStringsFromObject(input);

        assertFalse(result.containsKey("deep leaf"));
        assertEquals(".label", result.get("sibling value"));
    }

    @Test
    void testMapKeysAndValuesShareInclusiveDepthLimit() {
        Object nested = Map.of("at limit", "visible", "container", Map.of("past limit", "hidden"));
        for (int i = 0; i < 255; i++) {
            nested = Map.of("child", nested);
        }
        var extraction = StringExtractor.extract(nested);

        assertEquals(".child".repeat(255), extraction.strings().get("at limit"));
        assertEquals(".child".repeat(255) + ".at limit", extraction.strings().get("visible"));
        assertFalse(extraction.strings().containsKey("past limit"));
        assertFalse(extraction.strings().containsKey("hidden"));
        assertTrue(extraction.depthLimitReached());
    }

    @Test
    void testJacksonTreeCountsLogicalChildren() throws Exception {
        String json = "{\"child\":[".repeat(128) + "\"visible\"" + "]}".repeat(128);
        var mapper = new ObjectMapper();
        var within = extractFromDeepCaller(mapper.readTree(json), 320);
        var beyond = StringExtractor.extract(mapper.readTree("[" + json + "]"));

        assertEquals(".child.[0]".repeat(128), within.strings().get("visible"));
        assertFalse(within.depthLimitReached());
        assertFalse(beyond.strings().containsKey("visible"));
        assertTrue(beyond.depthLimitReached());
    }

    private static StringExtractor.Extraction extractFromDeepCaller(Object body, int remainingFrames) {
        if (remainingFrames == 0) {
            return StringExtractor.extract(body);
        }
        return extractFromDeepCaller(body, remainingFrames - 1);
    }

    private record Dto(List<Object> child) {}

    @Test
    void testDtoFieldAndArrayElementEachCountAsOneLevel() {
        Object dto = "visible";
        for (int i = 0; i < 128; i++) {
            dto = new Dto(List.of(dto));
        }
        var within = extractFromDeepCaller(dto, 320);
        var beyond = StringExtractor.extract(new Object[] {dto});

        assertEquals(".child.[0]".repeat(128), within.strings().get("visible"));
        assertFalse(within.depthLimitReached());
        assertFalse(beyond.strings().containsKey("visible"));
        assertTrue(beyond.depthLimitReached());
    }

    @Test
    void testDecodedJwtSharesTraversalDepthWithItsParent() {
        String token = "header.eyJzdWIiOiJzYW1wbGUifQ.signature"; // {"sub":"sample"}
        Object nested = token;
        for (int i = 0; i < 254; i++) {
            nested = List.of(nested);
        }

        var within = StringExtractor.extract(nested);
        var beyond = StringExtractor.extract(List.of(nested));

        assertEquals(".[0]".repeat(254) + "<jwt>", within.strings().get("sub"));
        assertEquals(".[0]".repeat(254) + "<jwt>.sub", within.strings().get("sample"));
        assertFalse(within.depthLimitReached());
        assertEquals(".[0]".repeat(255), beyond.strings().get(token));
        assertFalse(beyond.strings().containsKey("sub"));
        assertFalse(beyond.strings().containsKey("sample"));
        assertTrue(beyond.depthLimitReached());
    }

    @Test
    void testJwtAtLimitIsKeptWithoutVisitingPayload() {
        String token = tokenWithClaims("{\"sub\":\"sample\"}");
        Object nested = token;
        for (int i = 0; i < 256; i++) {
            nested = List.of(nested);
        }

        var extraction = StringExtractor.extract(nested);

        assertEquals(".[0]".repeat(256), extraction.strings().get(token));
        assertFalse(extraction.strings().containsKey("sub"));
        assertTrue(extraction.depthLimitReached());
    }

    @Test
    void testExtractsJwtClaimsFromShallowerOccurrence() {
        String token = "header.eyJzdWIiOiJzYW1wbGUifQ.signature"; // {"sub":"sample"}
        Object nested = token;
        for (int i = 0; i < 255; i++) {
            nested = List.of(nested);
        }
        Map<String, Object> input = new LinkedHashMap<>();
        input.put("nested", nested);
        input.put("token", token);

        Map<String, String> result = extractStringsFromObject(input);

        assertEquals(".token<jwt>.sub", result.get("sample"));
        assertEquals(".nested" + ".[0]".repeat(255), result.get(token));
    }

    @Test
    void testIgnoredJwtIssuerDoesNotSuppressSameValueInAnotherField() {
        String value = "shared value";
        String claims = "{\"iss\":\"" + value + "\",\"sub\":\"sample\"}";
        Map<String, String> input = new LinkedHashMap<>();
        input.put("token", tokenWithClaims(claims));
        input.put("label", value);

        Map<String, String> result = extractStringsFromObject(input);

        assertEquals(".label", result.get(value));
        assertEquals(".token<jwt>.sub", result.get("sample"));
        assertFalse(result.containsKey("iss"));
    }

    @ParameterizedTest
    @CsvSource({"'{\"label\":\"sample\"}', .token<jwt>.iss.label", "'[\"sample\"]', .token<jwt>.iss.[0]"})
    void testExtractsDescendantsOfStructuredJwtIssuer(String issuer, String expectedPath) {
        String token = tokenWithClaims("{\"iss\":" + issuer + "}");

        Map<String, String> result = extractStringsFromObject(Map.of("token", token));

        assertEquals(expectedPath, result.get("sample"));
        assertFalse(result.containsKey("iss"));
    }

    private static String tokenWithClaims(String claims) {
        return "header."
                + Base64.getUrlEncoder().withoutPadding().encodeToString(claims.getBytes(StandardCharsets.UTF_8))
                + ".signature";
    }

    @Test
    void testScansShallowerOccurrenceOfSharedContainer() {
        List<String> shared = List.of("shared value");
        Object nested = shared;
        for (int i = 0; i < 255; i++) {
            nested = List.of(nested);
        }
        Map<String, Object> input = new LinkedHashMap<>();
        input.put("nested", nested);
        input.put("shared", shared);

        assertEquals(".shared.[0]", extractStringsFromObject(input).get("shared value"));
    }

    @Test
    void testPathTraversalDetectionAfterDepthLimitInRequestBody() {
        Object padding = "nested value";
        for (int i = 0; i < 256; i++) {
            padding = List.of(padding);
        }
        String filename = "../fixture.txt";
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("padding", padding);
        body.put("fileName", filename);
        var context = new EmptySampleContextObject();
        context.setBody(body);

        Map<String, String> bodyStrings =
                new StringsFromContext(context).getAll().get("body");

        assertFalse(bodyStrings.containsKey("nested value"));
        assertEquals(".fileName", bodyStrings.get(filename));
        assertTrue(bodyStrings.keySet().stream()
                .anyMatch(value -> PathTraversalDetector.INSTANCE
                        .run(value, new String[] {filename})
                        .isDetectedAttack()));
    }

    @Test
    void testExtractsStringsFromSelfReferentialCollection() {
        List<Object> input = new ArrayList<>();
        input.add(input);
        input.add("list value");

        assertEquals(Map.of("list value", ".[1]"), extractStringsFromObject(input));
    }
}
