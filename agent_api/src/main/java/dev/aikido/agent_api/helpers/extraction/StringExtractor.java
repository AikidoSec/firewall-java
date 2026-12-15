package dev.aikido.agent_api.helpers.extraction;

import static dev.aikido.agent_api.helpers.extraction.PathBuilder.buildPathToPayload;
import static dev.aikido.agent_api.helpers.patterns.PrimitiveType.isPrimitiveType;

import dev.aikido.agent_api.helpers.logging.LogManager;
import dev.aikido.agent_api.helpers.logging.Logger;
import dev.aikido.agent_api.helpers.patterns.LooksLikeJWT;
import java.lang.reflect.Array;
import java.lang.reflect.Field;
import java.lang.reflect.Modifier;
import java.util.*;

public class StringExtractor {
    public static final int MAX_TRAVERSAL_DEPTH = 256;
    private static final Logger logger = LogManager.getLogger(StringExtractor.class);

    // Collection and map hash codes can recurse through their contents.
    // Only a strictly shallower visit can have more depth remaining, so retries are bounded by the depth limit.
    private final Map<Object, Integer> scannedObjects = new IdentityHashMap<>();
    private final Map<String, Integer> scannedStrings = new HashMap<>();
    private final Map<String, Path> strings = new HashMap<>();
    private Path pathToPayload = new Path(null, null, 0, false);
    private boolean depthLimitReached;
    private Throwable traversalFailure;

    public static final class Extraction {
        private final Map<String, Path> paths;
        private final boolean depthLimitReached;
        private final boolean stackOverflow;

        private Extraction(Map<String, Path> paths, boolean depthLimitReached, boolean stackOverflow) {
            // The extractor hands off ownership when the walk completes. Async snapshots can share it.
            this.paths = Collections.unmodifiableMap(paths);
            this.depthLimitReached = depthLimitReached;
            this.stackOverflow = stackOverflow;
        }

        public static Extraction empty(boolean stackOverflow) {
            return new Extraction(Map.of(), false, stackOverflow);
        }

        public Set<String> values() {
            return paths.keySet();
        }

        public String pathFor(String value) {
            Path path = paths.get(value);
            return path == null ? null : path.render();
        }

        public Map<String, String> strings() {
            Map<String, String> strings = new HashMap<>();
            paths.forEach((value, path) -> strings.put(value, path.render()));
            return strings;
        }

        public boolean depthLimitReached() {
            return depthLimitReached;
        }

        public boolean stackOverflow() {
            return stackOverflow;
        }
    }

    // Render only paths that survive deduplication. Nested maps often overwrite the same key at every level.
    private record Path(Path parent, PathBuilder.PathPart part, int depth, boolean inJwt) {
        String render() {
            var parts = new PathBuilder.PathPart[depth];
            for (Path path = this; path.depth > 0; path = path.parent) {
                parts[path.depth - 1] = path.part;
            }
            return buildPathToPayload(Arrays.asList(parts));
        }
    }

    public static Map<String, String> extractStringsFromObject(Object obj) {
        return extract(obj).strings();
    }

    public static Extraction extract(Object obj) {
        StringExtractor extractor = new StringExtractor();
        try {
            extractor.extractStringsRecursive(obj);
        } catch (StackOverflowError failure) {
            // Log after unwinding the traversal, when the thread has stack space again.
            logger.warn("Stack overflow while traversing request input");
            return new Extraction(extractor.strings, extractor.depthLimitReached, true);
        }
        if (extractor.traversalFailure != null) {
            logger.debug(
                    "Could not fully traverse request input: %s",
                    extractor.traversalFailure.getClass().getName());
        }
        return new Extraction(extractor.strings, extractor.depthLimitReached, false);
    }

    private void extractStringsRecursive(Object target) {
        try {
            extractBranch(target);
        } catch (RuntimeException | LinkageError failure) {
            // Keep strings found before the failure and let the caller continue with sibling branches.
            if (traversalFailure == null) {
                traversalFailure = failure;
            }
        }
    }

    private void extractBranch(Object target) {
        if (target == null) {
            return;
        }
        if (target instanceof String targetString) {
            extractStringsFromString(targetString);
        } else if (isPrimitiveType(target) || !shouldScan(scannedObjects, target, pathToPayload.depth)) {
            return;
        } else if (target instanceof Collection<?> collection) {
            extractElements(collection.iterator());
        } else if (target.getClass().isArray()) {
            extractStringsFromArray(target);
        } else if (target instanceof Map<?, ?> targetMap) {
            extractStringsFromMap(targetMap.entrySet().iterator());
        } else {
            var jackson = JacksonTreeAccess.forType(target.getClass());
            if (jackson == null) {
                extractStringsFromStructure(target);
            } else {
                try {
                    extractStringsFromJackson(target, jackson);
                } catch (RuntimeException | LinkageError failure) {
                    // A broken node should not prevent scanning the rest of the request input.
                    logger.debug(
                            "Could not read Jackson tree node: %s",
                            failure.getClass().getName());
                }
            }
        }
    }

    private static <T> boolean shouldScan(Map<T, Integer> scanned, T target, int depth) {
        // A shallower occurrence can expose descendants that were previously beyond the limit.
        Integer previousDepth = scanned.get(target);
        if (wasScannedAtEqualOrShallowerDepth(previousDepth, depth)) {
            return false;
        }
        scanned.put(target, depth);
        return true;
    }

    private static boolean wasScannedAtEqualOrShallowerDepth(Integer previousDepth, int depth) {
        return previousDepth != null && previousDepth <= depth;
    }

    private void extractStringsFromString(String target) {
        int depth = pathToPayload.depth;
        Integer previousDepth = scannedStrings.get(target);
        // Revisiting a JWT can reveal more claims, but keep the first path for its raw string.
        if (previousDepth == null && !isFilteredJwtString(target)) {
            strings.put(target, pathToPayload);
        }
        if (depth == MAX_TRAVERSAL_DEPTH) {
            // Check the token shape without parsing a payload that is already out of bounds.
            depthLimitReached |= LooksLikeJWT.hasJwtShape(target);
        }
        if (wasScannedAtEqualOrShallowerDepth(previousDepth, depth)) {
            return;
        }
        scannedStrings.put(target, depth);
        if (depth == MAX_TRAVERSAL_DEPTH) {
            return;
        }
        Map<String, Object> claims = LooksLikeJWT.tryDecodeAsJwt(target).payload();
        if (claims != null) {
            extractChild(claims, new PathBuilder.PathPart("jwt"));
        }
    }

    private boolean isFilteredJwtString(String value) {
        return pathToPayload.inJwt && "iss".equals(value);
    }

    private void extractChild(Object child, PathBuilder.PathPart pathPart) {
        Path parent = pathToPayload;
        pathToPayload = new Path(parent, pathPart, parent.depth + 1, parent.inJwt || "jwt".equals(pathPart.getType()));
        try {
            extractStringsRecursive(child);
        } finally {
            pathToPayload = parent;
        }
    }

    private void extractStringsFromArray(Object target) {
        if (pathToPayload.depth == MAX_TRAVERSAL_DEPTH) {
            depthLimitReached |= Array.getLength(target) != 0;
        } else if (target instanceof Object[] targetArray) {
            for (int i = 0; i < targetArray.length; i++) {
                extractChild(targetArray[i], new PathBuilder.PathPart("array", i));
            }
        }
    }

    private void extractElements(Iterator<?> elements) {
        int index = 0;
        while (elements.hasNext()) {
            if (pathToPayload.depth == MAX_TRAVERSAL_DEPTH) {
                depthLimitReached = true;
                return;
            }
            extractChild(elements.next(), new PathBuilder.PathPart("array", index++));
        }
    }

    private void extractStringsFromMap(Iterator<? extends Map.Entry<?, ?>> entries) {
        boolean jwtClaims = pathToPayload.part != null && "jwt".equals(pathToPayload.part.getType());
        while (entries.hasNext()) {
            if (pathToPayload.depth == MAX_TRAVERSAL_DEPTH) {
                depthLimitReached = true;
                return;
            }
            Map.Entry<?, ?> entry = entries.next();
            Object key = entry.getKey();
            Object value = entry.getValue();
            if (jwtClaims && "iss".equals(key)) {
                // Ignore scalar issuers before deduplication, but still inspect nonstandard structured claims.
                if (!(value instanceof Map<?, ?>) && !(value instanceof Collection<?>)) {
                    continue;
                }
            }
            if (key instanceof String stringKey && !(pathToPayload.inJwt && "iss".equals(stringKey))) {
                strings.put(stringKey, pathToPayload);
            }
            String pathKey = key != null && isPrimitiveType(key) ? key.toString() : "?";
            extractChild(value, new PathBuilder.PathPart("object", pathKey));
        }
    }

    private void extractStringsFromJackson(Object target, JacksonTreeAccess jackson) {
        if (jackson.pojo() != null) {
            extractStringsFromWrappedPojo(target, jackson);
            return;
        }
        String text = jackson.readText(target);
        if (text != null) {
            extractStringsFromString(text);
            return;
        }
        var fields = jackson.readFields(target);
        if (fields.hasNext()) {
            extractStringsFromMap(fields);
        } else {
            extractElements(((Iterable<?>) target).iterator());
        }
    }

    private void extractStringsFromWrappedPojo(Object node, JacksonTreeAccess jackson) {
        Object value = jackson.readPojo(node);
        while (value != null) {
            var access = JacksonTreeAccess.forType(value.getClass());
            if (access == null || access.pojo() == null) {
                extractStringsRecursive(value);
                return;
            }
            // Consecutive wrappers add no logical depth, so still track cycles without adding stack frames.
            if (!shouldScan(scannedObjects, value, pathToPayload.depth)) {
                return;
            }
            value = access.readPojo(value);
        }
    }

    private void extractStringsFromStructure(Object target) {
        Field[] fields = target.getClass().getDeclaredFields();
        for (Field field : fields) {
            int modifiers = field.getModifiers();
            if (Modifier.isTransient(modifiers) || Modifier.isStatic(modifiers) || field.isSynthetic()) {
                continue;
            }
            if (pathToPayload.depth == MAX_TRAVERSAL_DEPTH) {
                depthLimitReached = true;
                return;
            }
            try {
                if (!field.trySetAccessible()) {
                    continue; // Closed modules can prevent access to implementation details.
                }
                extractChild(field.get(target), new PathBuilder.PathPart("object", field.getName()));
            } catch (IllegalAccessException | RuntimeException failure) {
                logger.debug(
                        "Could not extract strings from field %s: %s",
                        field.getName(), failure.getClass().getName());
            }
        }
    }
}
