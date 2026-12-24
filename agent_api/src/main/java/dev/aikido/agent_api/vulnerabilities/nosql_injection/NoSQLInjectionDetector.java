package dev.aikido.agent_api.vulnerabilities.nosql_injection;

import static dev.aikido.agent_api.helpers.extraction.PathBuilder.buildPathToPayload;

import dev.aikido.agent_api.helpers.extraction.PathBuilder.PathPart;
import dev.aikido.agent_api.helpers.patterns.LooksLikeJWT;
import java.math.BigDecimal;
import java.math.BigInteger;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.ArrayList;
import java.util.Base64;
import java.util.Collections;
import java.util.HashMap;
import java.util.HashSet;
import java.util.IdentityHashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.TreeMap;
import java.util.function.Predicate;

public final class NoSQLInjectionDetector {
    public static final int MAX_DEPTH = 256;
    private static final int MAX_COMPARISONS = 250_000;
    private static final Set<Class<?>> SCALAR_TYPES = Set.of(
            String.class,
            Boolean.class,
            Byte.class,
            Short.class,
            Integer.class,
            Long.class,
            Float.class,
            Double.class,
            BigInteger.class,
            BigDecimal.class);

    private final Map<Object, Map<Object, Integer>> equalContainers = new IdentityHashMap<>();
    private final Map<Object, Fingerprint> fingerprints = new IdentityHashMap<>();
    private final Set<Object> fingerprintAncestors = Collections.newSetFromMap(new IdentityHashMap<>());
    private final Set<String> failedOperatorSets = new HashSet<>();
    private final MessageDigest digest = sha256();
    private int comparisonsRemaining = MAX_COMPARISONS;

    private NoSQLInjectionDetector() {}

    private record Fingerprint(byte[] bytes, int height, boolean hasLargeIntegerOrString) {}

    /** The detector returns a read-only map of matched request operators, with nested values borrowed from the input. */
    public record Finding(String source, String pathToPayload, Map<String, Object> operators) {}

    public static final class ComparisonLimitExceeded extends RuntimeException {
        private final Finding finding;

        private ComparisonLimitExceeded(Finding finding) {
            this.finding = finding;
        }

        public Finding finding() {
            return finding;
        }
    }

    /**
     * Finds the first match in source iteration order. Supply source names (such as {@code body} or {@code query})
     * mapped to normalized values, and a normalized filter document. Use string-keyed maps, ordered lists,
     * strings, booleans, boxed numbers, BigInteger, BigDecimal, or null. Use the same scalar representation
     * on both sides for values intended to compare equal. A BigInteger outside the signed 64-bit range can
     * also match its exact decimal string in the filter.
     * Unsupported values are opaque and never compare equal. Inputs must remain stable during the scan.
     * Depth limits skip branches. If candidate comparisons exhaust the scan budget, throws
     * {@link ComparisonLimitExceeded} so the caller can apply its protection policy.
     */
    public static Optional<Finding> detect(Map<String, ?> requestSources, Map<String, ?> filter) {
        return new NoSQLInjectionDetector().findMatch(requestSources, filter);
    }

    private Optional<Finding> findMatch(Map<String, ?> requestSources, Map<String, ?> filter) {
        var filterParts = new HashMap<String, Map<String, List<Map<String, Object>>>>();
        walk(
                filter,
                new ArrayList<>(),
                new IdentityHashMap<>(),
                operators -> {
                    for (var entry : operators.entrySet()) {
                        var key = operatorFingerprint(entry.getValue());
                        if (key != null) {
                            filterParts
                                    .computeIfAbsent(entry.getKey(), ignored -> new HashMap<>())
                                    .computeIfAbsent(key, ignored -> new ArrayList<>())
                                    .add(operators);
                        }
                    }
                    return false;
                },
                false);
        if (filterParts.isEmpty()) {
            return Optional.empty();
        }

        for (var source : requestSources.entrySet()) {
            var path = new ArrayList<PathPart>();
            var matchedOperators = walk(
                    source.getValue(),
                    path,
                    new IdentityHashMap<>(),
                    operators -> {
                        if (!filterParts.keySet().containsAll(operators.keySet())) {
                            return false;
                        }
                        try {
                            return matchesFilterPart(operators, filterParts);
                        } catch (ComparisonLimitReached limit) {
                            throw new ComparisonLimitExceeded(new Finding(
                                    source.getKey(), buildPathToPayload(path), Collections.unmodifiableMap(operators)));
                        }
                    },
                    true);
            if (matchedOperators != null) {
                return Optional.of(new Finding(
                        source.getKey(), buildPathToPayload(path), Collections.unmodifiableMap(matchedOperators)));
            }
        }
        return Optional.empty();
    }

    private Map<String, Object> walk(
            Object value,
            List<PathPart> path,
            Map<Object, Integer> visited,
            Predicate<Map<String, Object>> match,
            boolean decodeJwt) {
        int depth = path.size();
        if (depth >= MAX_DEPTH) {
            return null;
        }
        if (decodeJwt && value instanceof String text && LooksLikeJWT.hasJwtShape(text)) {
            var decoded = LooksLikeJWT.tryDecodeStructuredJwt(text);
            if (decoded.success()) {
                return walkChild(decoded.payload(), new PathPart("jwt"), path, visited, match, true);
            }
        }
        if (!(value instanceof Map<?, ?>) && !(value instanceof List<?>)) {
            return null;
        }
        Integer previousDepth = visited.get(value);
        if (previousDepth != null && previousDepth <= depth) {
            return null;
        }
        // A shared object may expose more descendants when reached by a shorter path.
        visited.put(value, depth);

        if (value instanceof Map<?, ?> document) {
            var operators = new LinkedHashMap<String, Object>();
            for (var entry : document.entrySet()) {
                if (entry.getKey() instanceof String key && key.startsWith("$")) {
                    operators.put(key, entry.getValue());
                }
            }
            if (!operators.isEmpty() && match.test(operators)) {
                return operators;
            }
            for (var entry : document.entrySet()) {
                if (entry.getKey() instanceof String key) {
                    var found =
                            walkChild(entry.getValue(), new PathPart("object", key), path, visited, match, decodeJwt);
                    if (found != null) {
                        return found;
                    }
                }
            }
        } else if (value instanceof List<?> list) {
            int index = 0;
            for (Object element : list) {
                var found = walkChild(element, new PathPart("array", index++), path, visited, match, decodeJwt);
                if (found != null) {
                    return found;
                }
            }
        }
        return null;
    }

    private Map<String, Object> walkChild(
            Object value,
            PathPart part,
            List<PathPart> path,
            Map<Object, Integer> visited,
            Predicate<Map<String, Object>> match,
            boolean decodeJwt) {
        path.add(part);
        var found = walk(value, path, visited, match, decodeJwt);
        // Keep the successful route intact for PathBuilder.
        if (found == null) {
            path.remove(path.size() - 1);
        }
        return found;
    }

    private boolean matchesFilterPart(
            Map<String, Object> operators, Map<String, Map<String, List<Map<String, Object>>>> filterParts) {
        List<Map<String, Object>> candidates = null;
        var operatorFingerprints = new TreeMap<String, String>();
        boolean cacheable = true;
        for (var entry : operators.entrySet()) {
            var key = operatorFingerprint(entry.getValue());
            var parts = key == null ? null : filterParts.get(entry.getKey()).get(key);
            if (parts == null) {
                return false;
            }
            operatorFingerprints.put(entry.getKey(), key);
            cacheable &= !fingerprints.get(entry.getValue()).hasLargeIntegerOrString();
            if (candidates == null || parts.size() < candidates.size()) {
                candidates = parts;
            }
        }
        String signature = cacheable ? operatorSetFingerprint(operatorFingerprints) : null;
        if (cacheable && failedOperatorSets.contains(signature)) {
            return false;
        }
        for (var filterPart : candidates) {
            spendComparison();
            if (operators.size() <= filterPart.size() && entriesMatch(operators, filterPart, 0)) {
                return true;
            }
        }
        if (cacheable) {
            failedOperatorSets.add(signature);
        }
        return false;
    }

    private String operatorSetFingerprint(Map<String, String> operatorFingerprints) {
        // Do not put raw operator names back into a composite hash key in the failure cache.
        for (var entry : operatorFingerprints.entrySet()) {
            updateText(entry.getKey());
            updateText(entry.getValue());
        }
        return Base64.getEncoder().encodeToString(digest.digest());
    }

    private String operatorFingerprint(Object operatorValue) {
        var value = fingerprint(operatorValue, 1);
        return value == null ? null : Base64.getEncoder().encodeToString(value.bytes());
    }

    private Fingerprint fingerprint(Object value, int depth) {
        if (depth >= MAX_DEPTH) {
            return null;
        }
        var existing = fingerprints.get(value);
        if (existing != null) {
            return depth + existing.height() < MAX_DEPTH ? existing : null;
        }
        if (!fingerprintAncestors.add(value)) {
            return null;
        }
        try {
            var result = computeFingerprint(value, depth);
            if (result != null) {
                fingerprints.put(value, result);
            }
            return result;
        } finally {
            fingerprintAncestors.remove(value);
        }
    }

    private Fingerprint computeFingerprint(Object value, int depth) {
        int height = 0;
        boolean ambiguous = false;
        if (value instanceof Map<?, ?> document) {
            var children = new TreeMap<String, Fingerprint>();
            for (var entry : document.entrySet()) {
                var child = fingerprint(entry.getValue(), depth + 1);
                if (child == null || !(entry.getKey() instanceof String key)) {
                    return null;
                }
                children.put(key, child);
            }
            digest.update((byte) 1);
            for (var entry : children.entrySet()) {
                updateText(entry.getKey());
                var child = entry.getValue();
                digest.update(child.bytes());
                height = Math.max(height, 1 + child.height());
                ambiguous |= child.hasLargeIntegerOrString();
            }
        } else if (value instanceof List<?> list) {
            var children = new ArrayList<Fingerprint>(list.size());
            for (var element : list) {
                var child = fingerprint(element, depth + 1);
                if (child == null) {
                    return null;
                }
                children.add(child);
                height = Math.max(height, 1 + child.height());
                ambiguous |= child.hasLargeIntegerOrString();
            }
            digest.update((byte) 2);
            for (var child : children) {
                digest.update(child.bytes());
            }
        } else if (value == null) {
            digest.update((byte) 3);
        } else if (SCALAR_TYPES.contains(value.getClass())) {
            Object normalized = largeIntegerAsString(value);
            digest.update((byte) 4);
            updateText(normalized.getClass().getName());
            updateText(normalized.toString());
            ambiguous = normalized instanceof String text && text.length() >= 19;
        } else {
            return null;
        }
        return new Fingerprint(digest.digest(), height, ambiguous);
    }

    private void updateText(String text) {
        int length = text.length();
        for (int shift = 24; shift >= 0; shift -= 8) {
            digest.update((byte) (length >>> shift));
        }
        for (int index = 0; index < length; index++) {
            char character = text.charAt(index);
            digest.update((byte) (character >>> 8));
            digest.update((byte) character);
        }
    }

    private static MessageDigest sha256() {
        try {
            return MessageDigest.getInstance("SHA-256");
        } catch (NoSuchAlgorithmException impossible) {
            throw new IllegalStateException("SHA-256 is unavailable", impossible);
        }
    }

    private Object largeIntegerAsString(Object value) {
        if (value instanceof BigInteger integer && integer.bitLength() > 63) {
            return integer.toString();
        }
        return value;
    }

    private boolean entriesMatch(Map<?, ?> request, Map<?, ?> filter, int depth) {
        for (var entry : request.entrySet()) {
            if (!(entry.getKey() instanceof String key)) {
                return false;
            }
            if (!filter.containsKey(key) || !valuesMatch(entry.getValue(), filter.get(key), depth + 1)) {
                return false;
            }
        }
        return true;
    }

    private boolean valuesMatch(Object request, Object filter, int depth) {
        spendComparison();
        if (depth >= MAX_DEPTH) {
            return false;
        }
        // Container equals can recurse without limits, even when both sides reference the same input.
        if (request instanceof Map<?, ?> || request instanceof List<?>) {
            return containersMatch(request, filter, depth);
        }
        if (request == null) {
            return filter == null;
        }
        if (filter instanceof String && request instanceof BigInteger) {
            return filter.equals(largeIntegerAsString(request));
        }
        return filter != null
                && request.getClass() == filter.getClass()
                && SCALAR_TYPES.contains(request.getClass())
                && request.equals(filter);
    }

    private void spendComparison() {
        if (comparisonsRemaining-- <= 0) {
            throw new ComparisonLimitReached();
        }
    }

    private static final class ComparisonLimitReached extends RuntimeException {}

    private boolean containersMatch(Object request, Object filter, int depth) {
        var matches = equalContainers.computeIfAbsent(request, ignored -> new IdentityHashMap<>());
        Integer matchedDepth = matches.get(filter);
        if (matchedDepth != null && matchedDepth >= depth) {
            return true;
        }
        boolean equal = false;
        if (request instanceof Map<?, ?> requestMap && filter instanceof Map<?, ?> filterMap) {
            equal = requestMap.size() == filterMap.size() && entriesMatch(requestMap, filterMap, depth);
        } else if (request instanceof List<?> requestList && filter instanceof List<?> filterList) {
            equal = listsMatch(requestList, filterList, depth);
        }
        if (equal) {
            matches.put(filter, depth);
        }
        return equal;
    }

    private boolean listsMatch(List<?> request, List<?> filter, int depth) {
        if (request.size() != filter.size()) {
            return false;
        }
        var filterElements = filter.iterator();
        for (Object element : request) {
            if (!valuesMatch(element, filterElements.next(), depth + 1)) {
                return false;
            }
        }
        return true;
    }
}
