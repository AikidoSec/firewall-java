package dev.aikido.agent_api.vulnerabilities.nosql_injection;

import static dev.aikido.agent_api.vulnerabilities.nosql_injection.NoSQLInjectionDetector.detect;
import static org.junit.jupiter.api.Assertions.*;

import dev.aikido.agent_api.context.ContextObject;
import dev.aikido.agent_api.context.SpringMVCContextObject;
import dev.aikido.agent_api.helpers.extraction.StructuredRequestBody;
import java.math.BigInteger;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.LinkedList;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;

class NoSQLInjectionDetectorTest {
    @Test
    void reportsSourcePathAndOnlyMatchedOperatorsFromOneDocument() {
        var request = Map.of("$gte", 18, "$lte", 65, "label", "age");
        var body = Map.of("groups", List.of(Map.of("age", 25), Map.of("age", request)));
        var filter = Map.of("$and", List.of(Map.of("age", Map.of("$gte", 18, "$lte", 65, "$exists", true))));

        var finding = detect(Map.of("body", body, "query", Map.of("page", "1")), filter)
                .orElseThrow();

        assertEquals("body", finding.source());
        assertEquals(".groups.[1].age", finding.pathToPayload());
        assertEquals(Map.of("$gte", 18, "$lte", 65), finding.operators());
        assertEquals("age", request.get("label"));
        assertThrows(
                UnsupportedOperationException.class, () -> finding.operators().clear());
    }

    @Test
    void comparesNestedDocumentsByKeyAndArraysInOrder() {
        var requestElement = new LinkedHashMap<String, Object>();
        requestElement.put("enabled", true);
        requestElement.put("quantity", 2);
        var filterElement = new LinkedHashMap<String, Object>();
        filterElement.put("quantity", 2);
        filterElement.put("enabled", true);
        var sources = Map.of("body", Map.of("$in", List.of(requestElement, "standard")));
        var filter = Map.of("options", Map.of("$in", new LinkedList<>(List.of(filterElement, "standard"))));

        assertEquals(".", detect(sources, filter).orElseThrow().pathToPayload());
        assertTrue(detect(sources, Map.of("options", Map.of("$in", List.of("standard", filterElement))))
                .isEmpty());
        assertTrue(detect(
                        sources,
                        Map.of(
                                "options",
                                Map.of("$in", List.of(Map.of("enabled", true, "quantity", 2, "extra", 1), "standard"))))
                .isEmpty());
    }

    @Test
    void requiresMatchingValuesAndScalarTypes() {
        var sources = Map.of("body", Map.of("quantity", Map.of("$gte", 2, "$exists", true)));
        for (var filterOperators : List.of(
                Map.of("$gte", 3, "$exists", true),
                Map.of("$gte", "2", "$exists", true),
                Map.of("$gte", 2L, "$exists", true),
                Map.of("$gte", 2, "$exists", "true"),
                Map.of("$gte", 2, "$exists", 1),
                Map.of("$gte", 2))) {
            assertTrue(detect(sources, Map.of("quantity", filterOperators)).isEmpty());
        }
    }

    @Test
    void matchesExplicitNullButNotAnAbsentKey() {
        var operators = Collections.singletonMap("$eq", null);
        var sources = Map.of("body", operators);

        assertEquals(
                operators,
                detect(sources, Map.of("category", operators)).orElseThrow().operators());
        assertTrue(detect(sources, Map.of("category", Collections.singletonMap("$ne", null)))
                .isEmpty());
    }

    @Test
    void doesNotCombineOperatorsFromSeparateFilterObjects() {
        var sources = Map.of("body", Map.of("$gte", 18, "$lte", 65));
        var filter = Map.of("$and", List.of(Map.of("age", Map.of("$gte", 18)), Map.of("age", Map.of("$lte", 65))));

        assertTrue(detect(sources, filter).isEmpty());
    }

    @Test
    void ignoresOrdinaryFiltersAndOperatorsWithNoMatchingRequestStructure() {
        assertTrue(detect(Map.of("body", Map.of("$eq", "active")), Map.of("status", "active"))
                .isEmpty());
        assertTrue(detect(Map.of("body", Map.of("status", "active")), Map.of("status", Map.of("$eq", "active")))
                .isEmpty());
        assertTrue(detect(Map.of("body", "{\"$eq\":\"active\"}"), Map.of("status", Map.of("$eq", "active")))
                .isEmpty());
    }

    @Test
    void skipsOverdeepBranchesInBothTreesAndBoundsStructuralEquality() {
        var operators = Map.of("$eq", "standard");
        int limit = NoSQLInjectionDetector.MAX_DEPTH;
        assertTrue(detect(Map.of("body", nest(operators, limit - 1)), operators).isPresent());
        assertTrue(detect(Map.of("body", nest(operators, limit)), operators).isEmpty());
        assertTrue(detect(Map.of("body", operators), nest(operators, limit)).isEmpty());

        var deepValue = Map.of("$eq", nest("standard", limit));
        assertTrue(detect(Map.of("body", deepValue), deepValue).isEmpty());
    }

    @Test
    void skipsCyclesButStillFindsMatchesOnOtherBranches() {
        var cycle = new HashMap<String, Object>();
        cycle.put("child", List.of(cycle));
        var cyclicOperator = Map.of("$eq", cycle);
        assertTrue(detect(Map.of("body", cyclicOperator), cyclicOperator).isEmpty());

        var operators = Map.of("$eq", "standard");
        var inputs = Map.of("body", List.of(cycle, operators));
        var filter = Map.of("fields", List.of(cycle, operators));
        assertEquals(".[1]", detect(inputs, filter).orElseThrow().pathToPayload());
    }

    @Test
    void revisitsSharedObjectsReachedByAShallowerPath() {
        var operators = Map.of("$eq", "standard");
        var shared = Map.of("child", operators);
        var tree = List.of(nest(shared, NoSQLInjectionDetector.MAX_DEPTH - 2), shared);

        assertEquals(
                ".[1].child",
                detect(Map.of("body", tree), operators).orElseThrow().pathToPayload());
        assertTrue(detect(Map.of("body", operators), Map.of("fields", List.of(tree.get(0), shared)))
                .isPresent());
    }

    @Test
    void scansPastPaddingAndComparesWideOperatorValues() {
        var operators = Map.of("$eq", "standard");
        var wide = Collections.nCopies(12_000, "ordinary");
        assertTrue(detect(Map.of("body", List.of(wide, operators)), operators).isPresent());

        var shared = Collections.nCopies(100, "standard");
        var repeated = Map.of("$in", Collections.nCopies(120, shared));
        assertTrue(detect(Map.of("body", repeated), repeated).isPresent());
    }

    @Test
    void findsOperatorsInJwtPayload() {
        String claims = java.util.Base64.getUrlEncoder()
                .withoutPadding()
                .encodeToString("{\"quantity\":{\"$eq\":7}}".getBytes(java.nio.charset.StandardCharsets.UTF_8));
        var jwt = "e30." + claims + ".signature";
        var finding =
                detect(Map.of("body", Map.of("token", jwt)), Map.of("$eq", 7)).orElseThrow();
        assertEquals(".token<jwt>.quantity", finding.pathToPayload());
    }

    @Test
    void capturesJacksonTreesAndCollectionsWithScalarTypesIntact() throws Exception {
        String json = "{\"items\":[{\"$in\":[7,true,null]}]}";
        var jackson2 = new com.fasterxml.jackson.databind.ObjectMapper().readTree(json);
        var jackson3 = new tools.jackson.databind.ObjectMapper().readTree(json);
        var values = java.util.Arrays.asList(7, true, null);
        var collection = Map.of("items", new LinkedHashSet<>(List.of(Map.of("$in", values))));
        for (Object body : List.of(jackson2, jackson3, collection)) {
            var finding = detect(Map.of("body", StructuredRequestBody.capture(body)), Map.of("$in", values))
                    .orElseThrow();
            assertEquals(".items.[0]", finding.pathToPayload());
        }
    }

    @Test
    void cachesStructuredBodiesAndSkipsPrimitiveArrays() {
        var context = new ContextObject();
        context.setBody(Map.of("binary", new byte[10_000_000], "query", Map.of("$eq", 7)));
        Object captured = context.getStructuredBody();
        assertSame(captured, context.getStructuredBody());
        assertFalse(((Map<?, ?>) captured).get("binary") instanceof List<?>);
        context.setBody(Map.of("query", Map.of("$eq", 8)));
        assertEquals(Map.of("query", Map.of("$eq", 8)), context.getStructuredBody());
    }

    @Test
    void asyncCopyDoesNotCaptureStructuredBodyWithoutMongoInstrumentation() {
        var request =
                new SpringMVCContextObject(
                        "POST",
                        new StringBuffer("http://localhost/users"),
                        "127.0.0.1",
                        Map.of(),
                        new HashMap<>(),
                        new HashMap<>(),
                        null) {
                    @Override
                    public synchronized Object getStructuredBody() {
                        fail("Async copy should not capture a structured body without MongoDB instrumentation");
                        return null;
                    }
                };
        request.setBody(Map.of("query", Map.of("$eq", 7)));
        assertNotNull(request.copyForAsyncTask());
    }

    @Test
    void skipsDecoysWithTheSameOperatorButDifferentValues() {
        var request = new ArrayList<Map<String, ?>>();
        var filter = new ArrayList<Map<String, ?>>();
        for (int i = 0; i < 20_000; i++) {
            request.add(Map.of("$ne", Map.of("value", i)));
            filter.add(Map.of("$ne", Map.of("value", -i - 1)));
        }
        var operators = Map.of("$nin", Collections.nCopies(10_001, "unused"));
        request.add(operators);
        filter.add(operators);
        var finding = assertTimeout(
                Duration.ofSeconds(3),
                () -> detect(Map.of("body", request), Map.of("$and", filter)).orElseThrow());
        assertEquals(".[20000]", finding.pathToPayload());
    }

    @Test
    void largeIntegerFallbackIsLimitedToOverflow() {
        var large = new BigInteger("99999999999999999999");
        var sources = Map.of("body", Map.of("$ne", large));
        var filter = Map.of("$ne", large.toString());
        assertEquals(large, detect(sources, filter).orElseThrow().operators().get("$ne"));
        assertTrue(detect(Map.of("body", Map.of("$ne", BigInteger.TEN)), Map.of("$ne", "10"))
                .isEmpty());
    }

    @Test
    void reusesFailedOperatorSetsAcrossDistinctRequestObjects() {
        var request = new ArrayList<Map<String, ?>>();
        var filter = new ArrayList<Map<String, ?>>();
        for (int i = 0; i < 20_000; i++) {
            request.add(Map.of("$gt", 1, "$lt", 2));
            filter.add(Map.of("$gt", 1, "$lt", 3, "field", i));
            filter.add(Map.of("$gt", 0, "$lt", 2, "field", i));
        }
        assertTimeout(
                Duration.ofSeconds(3),
                () -> assertTrue(detect(Map.of("body", request), Map.of("filter", filter))
                        .isEmpty()));
    }

    @Test
    void fingerprintsDocumentsWithCollidingKeysWithoutUsingTheirMapHashCode() {
        var request = new LinkedHashMap<String, Object>();
        for (int i = 0; i < 20_000; i++) {
            request.put(collidingName(i), 1);
        }
        var sources = Map.of("body", Map.of("$in", List.of(request)));
        var filter = Map.of("status", Map.of("$in", List.of("active", "pending")));
        assertTimeout(
                Duration.ofSeconds(3), () -> assertTrue(detect(sources, filter).isEmpty()));
    }

    @Test
    void indexesCollidingOperatorNamesInSeparateBuckets() {
        var request = new ArrayList<Map<String, Integer>>();
        var filter = new ArrayList<Map<String, Integer>>();
        for (int i = 0; i < 20_000; i++) {
            String operator = "$" + collidingName(i);
            request.add(Map.of(operator, 2));
            filter.add(Map.of(operator, 1));
        }
        request.add(filter.get(filter.size() - 1));
        var finding = assertTimeout(
                Duration.ofSeconds(3),
                () -> detect(Map.of("body", request), Map.of("$and", filter)).orElseThrow());
        assertEquals(".[20000]", finding.pathToPayload());
    }

    private static String collidingName(int index) {
        var name = new StringBuilder();
        for (int bit = 0; bit < 15; bit++) {
            name.append((index & (1 << bit)) == 0 ? "Aa" : "BB");
        }
        return name.toString();
    }

    private static Map<String, ?> nest(Object value, int depth) {
        var document = Map.of("nested", value);
        for (int level = 1; level < depth; level++) {
            document = Map.of("nested", document);
        }
        return document;
    }

    @Test
    void capturesDeepStructuredBodiesOnSmallStacks() {
        var operators = Map.of("$eq", "active");
        var body = StructuredRequestBody.capture(nest(operators, 250));
        assertTrue(detect(Map.of("body", body), operators).isPresent());
    }
}
