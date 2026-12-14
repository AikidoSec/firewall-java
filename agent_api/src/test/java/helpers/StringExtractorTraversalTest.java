package helpers;

import static dev.aikido.agent_api.helpers.extraction.StringExtractor.extractStringsFromObject;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;

class StringExtractorTraversalTest {
    @Test
    void testDepthLimitKeepsScanningSiblingFields() {
        Object nested = "deep leaf";
        for (int i = 0; i < 64; i++) {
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
        for (int i = 0; i < 63; i++) {
            nested = List.of(nested);
        }

        Map<String, String> result = extractStringsFromObject(nested);

        assertEquals(".[0]".repeat(63), result.get(token));
        assertEquals(".[0]".repeat(63) + "<jwt>", result.get("sub"));
        assertFalse(result.containsKey("sample"));
    }

    @Test
    void testExtractsStringsFromSelfReferentialCollection() {
        List<Object> input = new ArrayList<>();
        input.add(input);
        input.add("list value");

        assertEquals(Map.of("list value", ".[1]"), extractStringsFromObject(input));
    }
}
