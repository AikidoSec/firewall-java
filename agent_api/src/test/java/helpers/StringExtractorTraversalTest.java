package helpers;

import static dev.aikido.agent_api.helpers.extraction.StringExtractor.extractStringsFromObject;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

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
        for (int i = 0; i < 63; i++) {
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
    void testDecodedJwtSharesTraversalDepthWithItsParent() {
        String token = "header.eyJzdWIiOiJzYW1wbGUifQ.signature"; // {"sub":"sample"}
        Object nested = token;
        for (int i = 0; i < 62; i++) {
            nested = List.of(nested);
        }

        Map<String, String> result = extractStringsFromObject(nested);

        assertEquals(".[0]".repeat(62), result.get(token));
        assertEquals(".[0]".repeat(62) + "<jwt>", result.get("sub"));
        assertFalse(result.containsKey("sample"));
    }

    @Test
    void testExtractsJwtClaimsFromShallowerOccurrence() {
        String token = "header.eyJzdWIiOiJzYW1wbGUifQ.signature"; // {"sub":"sample"}
        Object nested = token;
        for (int i = 0; i < 62; i++) {
            nested = List.of(nested);
        }
        Map<String, Object> input = new LinkedHashMap<>();
        input.put("nested", nested);
        input.put("token", token);

        Map<String, String> result = extractStringsFromObject(input);

        assertEquals(".token<jwt>.sub", result.get("sample"));
        assertEquals(".nested" + ".[0]".repeat(62), result.get(token));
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
        for (int i = 0; i < 62; i++) {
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
        for (int i = 0; i < 64; i++) {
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
