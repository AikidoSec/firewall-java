package dev.aikido.agent_api.helpers.extraction;

import static dev.aikido.agent_api.helpers.extraction.PathBuilder.buildPathToPayload;
import static dev.aikido.agent_api.helpers.patterns.PrimitiveType.isPrimitiveType;

import dev.aikido.agent_api.helpers.patterns.LooksLikeJWT;
import java.lang.reflect.Field;
import java.lang.reflect.Modifier;
import java.util.*;

public class StringExtractor {
    private static final int MAX_TRAVERSAL_DEPTH = 64;

    // Collection and map hash codes can recurse through their contents.
    // Only a strictly shallower visit can have more depth remaining, so retries are bounded by the depth limit.
    private final Map<Object, Integer> scannedObjects = new IdentityHashMap<>();
    private final Map<String, Integer> scannedStrings = new HashMap<>();

    public static Map<String, String> extractStringsFromObject(Object obj) {
        return new StringExtractor().extractStringsRecursive(obj, new ArrayList<>());
    }

    private Map<String, String> extractStringsRecursive(Object target, ArrayList<PathBuilder.PathPart> pathToPayload) {
        // Each descent adds a path part, including the transition into a decoded JWT.
        int depth = pathToPayload.size();
        if (target == null || depth >= MAX_TRAVERSAL_DEPTH) {
            return Map.of();
        }
        if (target instanceof String targetString) {
            Integer previousDepth = scannedStrings.get(targetString);
            if (wasScannedAtEqualOrShallowerDepth(previousDepth, depth)) {
                return Map.of();
            }
            scannedStrings.put(targetString, depth);
            return extractStringsFromString(targetString, pathToPayload, previousDepth == null);
        }
        if (isPrimitiveType(target) || !shouldScan(scannedObjects, target, depth)) {
            return Map.of();
        }
        if (target instanceof Collection<?> || target.getClass().isArray()) {
            return extractStringsFromArray(target, pathToPayload);
        }
        if (target instanceof Map<?, ?> targetMap) {
            return extractStringsFromMap(targetMap, pathToPayload);
        }
        return extractStringsFromStructure(target, pathToPayload);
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

    private Map<String, String> extractStringsFromString(
            String target, ArrayList<PathBuilder.PathPart> pathToPayload, boolean firstOccurrence) {
        HashMap<String, String> result = new HashMap<>();
        // Revisiting a JWT can reveal more claims, but keep the first path for its raw string.
        if (firstOccurrence) {
            result.put(target, buildPathToPayload(pathToPayload));
        }
        if (pathToPayload.size() + 1 == MAX_TRAVERSAL_DEPTH) {
            return result;
        }

        Map<String, Object> claims = LooksLikeJWT.tryDecodeAsJwt(target).payload();
        if (claims != null) {
            ArrayList<PathBuilder.PathPart> newPathToPayload = new ArrayList<>(pathToPayload);
            newPathToPayload.add(new PathBuilder.PathPart("jwt"));
            result.putAll(extractStringsRecursive(claims, newPathToPayload));
        }
        return result;
    }

    private Map<String, String> extractStringsFromArray(Object target, ArrayList<PathBuilder.PathPart> pathToPayload) {
        HashMap<String, String> result = new HashMap<>();
        if (target instanceof Collection<?> targetCollection) {
            int index = 0;
            for (Object element : (Collection<?>) targetCollection) {
                ArrayList<PathBuilder.PathPart> newPathToPayload = new ArrayList<>(pathToPayload);
                newPathToPayload.add(new PathBuilder.PathPart("array", index));
                result.putAll(extractStringsRecursive(element, newPathToPayload));
                index++;
            }
        } else if (target instanceof Object[] targetArray) {
            for (int i = 0; i < targetArray.length; i++) {
                ArrayList<PathBuilder.PathPart> newPathToPayload = new ArrayList<>(pathToPayload);
                newPathToPayload.add(new PathBuilder.PathPart("array", i));
                result.putAll(extractStringsRecursive(targetArray[i], newPathToPayload));
            }
        }
        return result;
    }

    private Map<String, String> extractStringsFromMap(Map<?, ?> target, ArrayList<PathBuilder.PathPart> pathToPayload) {
        HashMap<String, String> result = new HashMap<>();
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
                result.put(stringKey, buildPathToPayload(pathToPayload));
            }
            ArrayList<PathBuilder.PathPart> newPathToPayload = new ArrayList<>(pathToPayload);
            if (!isPrimitiveType(key)) {
                newPathToPayload.add(new PathBuilder.PathPart("object", "?")); // Use question mark for non-primitives
            } else {
                newPathToPayload.add(new PathBuilder.PathPart("object", key.toString()));
            }
            result.putAll(extractStringsRecursive(value, newPathToPayload));
        }
        return result;
    }

    private Map<String, String> extractStringsFromStructure(
            Object target, ArrayList<PathBuilder.PathPart> pathToPayload) {
        HashMap<String, String> result = new HashMap<>();
        Field[] fields = target.getClass().getDeclaredFields();
        for (Field field : fields) {
            try {
                if (Modifier.isTransient(field.getModifiers())) {
                    continue; // Do not scan transient fields.
                }
                field.setAccessible(true); // Allow access to private fields
                Object fieldValue = field.get(target);
                ArrayList<PathBuilder.PathPart> newPathToPayload = new ArrayList<>(pathToPayload);
                newPathToPayload.add(new PathBuilder.PathPart("object", field.getName()));
                result.putAll(extractStringsRecursive(fieldValue, newPathToPayload));
            } catch (IllegalAccessException | RuntimeException e) {
                // pass-through
            }
        }
        return result;
    }
}
