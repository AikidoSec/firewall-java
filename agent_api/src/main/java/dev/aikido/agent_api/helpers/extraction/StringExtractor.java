package dev.aikido.agent_api.helpers.extraction;

import static dev.aikido.agent_api.helpers.extraction.PathBuilder.buildPathToPayload;
import static dev.aikido.agent_api.helpers.patterns.PrimitiveType.isPrimitiveType;

import dev.aikido.agent_api.helpers.logging.LogManager;
import dev.aikido.agent_api.helpers.logging.Logger;
import dev.aikido.agent_api.helpers.patterns.LooksLikeJWT;
import java.lang.reflect.Field;
import java.lang.reflect.Modifier;
import java.util.*;

public class StringExtractor {
    public static final int MAX_TRAVERSAL_DEPTH = 64;
    private static final Logger logger = LogManager.getLogger(StringExtractor.class);

    // Collection and map hash codes can recurse through their contents.
    // Only a strictly shallower visit can have more depth remaining, so retries are bounded by the depth limit.
    private final Map<Object, Integer> scannedObjects = new IdentityHashMap<>();
    private final Map<String, Integer> scannedStrings = new HashMap<>();
    // Keep strings found before a branch fails, including values already marked as visited.
    private final Map<String, String> strings = new HashMap<>();
    private Throwable traversalFailure;
    private boolean depthLimitReached;

    public record Extraction(Map<String, String> strings, boolean depthLimitReached) {}

    public static Map<String, String> extractStringsFromObject(Object obj) {
        return extract(obj).strings();
    }

    public static Extraction extract(Object obj) {
        StringExtractor extractor = new StringExtractor();
        extractor.extractStringsRecursive(obj, new ArrayList<>());
        if (extractor.traversalFailure != null) {
            logger.debug(
                    "Could not fully traverse request input: %s",
                    extractor.traversalFailure.getClass().getName());
        }
        return new Extraction(extractor.strings, extractor.depthLimitReached);
    }

    private void extractStringsRecursive(Object target, ArrayList<PathBuilder.PathPart> pathToPayload) {
        try {
            extractBranch(target, pathToPayload);
        } catch (RuntimeException | LinkageError failure) {
            // An unreadable branch should not discard strings already found or prevent visiting siblings.
            recordTraversalFailure(failure);
        }
    }

    private void recordTraversalFailure(Throwable failure) {
        if (traversalFailure == null) {
            traversalFailure = failure;
        }
    }

    private void extractBranch(Object target, ArrayList<PathBuilder.PathPart> pathToPayload) {
        // Each descent adds a path part, including the transition into a decoded JWT.
        int depth = pathToPayload.size();
        if (target == null) {
            return;
        }
        if (depth >= MAX_TRAVERSAL_DEPTH) {
            depthLimitReached = true;
            return;
        }
        if (target instanceof String targetString) {
            Integer previousDepth = scannedStrings.get(targetString);
            if (wasScannedAtEqualOrShallowerDepth(previousDepth, depth)) {
                return;
            }
            scannedStrings.put(targetString, depth);
            extractStringsFromString(targetString, pathToPayload, previousDepth == null);
        } else if (isPrimitiveType(target) || !shouldScan(scannedObjects, target, depth)) {
            return;
        } else if (target instanceof Collection<?> || target.getClass().isArray()) {
            extractStringsFromArray(target, pathToPayload);
        } else if (target instanceof Map<?, ?> targetMap) {
            extractStringsFromMap(targetMap, pathToPayload);
        } else {
            extractStringsFromStructure(target, pathToPayload);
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

    private void extractStringsFromString(
            String target, ArrayList<PathBuilder.PathPart> pathToPayload, boolean firstOccurrence) {
        // Revisiting a JWT can reveal more claims, but keep the first path for its raw string.
        if (firstOccurrence) {
            strings.put(target, buildPathToPayload(pathToPayload));
        }
        Map<String, Object> claims = LooksLikeJWT.tryDecodeAsJwt(target).payload();
        if (claims != null) {
            ArrayList<PathBuilder.PathPart> newPathToPayload = new ArrayList<>(pathToPayload);
            newPathToPayload.add(new PathBuilder.PathPart("jwt"));
            extractStringsRecursive(claims, newPathToPayload);
        }
    }

    private void extractStringsFromArray(Object target, ArrayList<PathBuilder.PathPart> pathToPayload) {
        if (target instanceof Collection<?> targetCollection) {
            int index = 0;
            for (Object element : (Collection<?>) targetCollection) {
                ArrayList<PathBuilder.PathPart> newPathToPayload = new ArrayList<>(pathToPayload);
                newPathToPayload.add(new PathBuilder.PathPart("array", index));
                extractStringsRecursive(element, newPathToPayload);
                index++;
            }
        } else if (target instanceof Object[] targetArray) {
            for (int i = 0; i < targetArray.length; i++) {
                ArrayList<PathBuilder.PathPart> newPathToPayload = new ArrayList<>(pathToPayload);
                newPathToPayload.add(new PathBuilder.PathPart("array", i));
                extractStringsRecursive(targetArray[i], newPathToPayload);
            }
        }
    }

    private void extractStringsFromMap(Map<?, ?> target, ArrayList<PathBuilder.PathPart> pathToPayload) {
        boolean jwtClaims = !pathToPayload.isEmpty()
                && "jwt".equals(pathToPayload.get(pathToPayload.size() - 1).getType());
        for (Map.Entry<?, ?> entry : target.entrySet()) {
            Object key = entry.getKey();
            Object value = entry.getValue();
            if (jwtClaims && "iss".equals(key)) {
                // Ignore scalar issuers before deduplication, but still inspect nonstandard structured claims.
                if (!(value instanceof Map<?, ?>) && !(value instanceof Collection<?>)) {
                    continue;
                }
            } else if (key instanceof String stringKey) {
                strings.put(stringKey, buildPathToPayload(pathToPayload));
            }
            ArrayList<PathBuilder.PathPart> newPathToPayload = new ArrayList<>(pathToPayload);
            if (!isPrimitiveType(key)) {
                newPathToPayload.add(new PathBuilder.PathPart("object", "?")); // Use question mark for non-primitives
            } else {
                newPathToPayload.add(new PathBuilder.PathPart("object", key.toString()));
            }
            extractStringsRecursive(value, newPathToPayload);
        }
    }

    private void extractStringsFromStructure(Object target, ArrayList<PathBuilder.PathPart> pathToPayload) {
        Field[] fields = target.getClass().getDeclaredFields();
        for (Field field : fields) {
            if (Modifier.isTransient(field.getModifiers())) {
                continue;
            }
            Object fieldValue;
            try {
                if (!field.trySetAccessible()) {
                    continue; // Closed modules can prevent access to implementation details.
                }
                fieldValue = field.get(target);
            } catch (IllegalAccessException | SecurityException ignored) {
                // A host access restriction can prevent inspection of an individual field.
                continue;
            } catch (RuntimeException | LinkageError failure) {
                recordTraversalFailure(failure);
                continue;
            }
            ArrayList<PathBuilder.PathPart> newPathToPayload = new ArrayList<>(pathToPayload);
            newPathToPayload.add(new PathBuilder.PathPart("object", field.getName()));
            extractStringsRecursive(fieldValue, newPathToPayload);
        }
    }
}
