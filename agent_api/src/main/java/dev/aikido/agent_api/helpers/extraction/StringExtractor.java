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
    private final Map<Object, Integer> scannedObjects = new IdentityHashMap<>();
    private final Map<String, Integer> scannedStrings = new HashMap<>();
    // Reused for the whole traversal so the path isn't copied at every level :
    private final ArrayList<PathBuilder.PathPart> path = new ArrayList<>();

    public static Map<String, String> extractStringsFromObject(Object obj) {
        HashMap<String, String> results = new HashMap<>();
        new StringExtractor().extractStringsRecursive(obj, results);
        return results;
    }

    private void extractStringsRecursive(Object target, Map<String, String> results) {
        // Each descent adds a path part, including the transition into a decoded JWT.
        int depth = path.size();
        if (target == null || depth >= MAX_TRAVERSAL_DEPTH) {
            return;
        }

        if (target instanceof String targetString) {
            Integer previousDepth = scannedStrings.get(targetString);
            if (wasScannedAtEqualOrShallowerDepth(previousDepth, depth)) {
                return;
            }
            scannedStrings.put(targetString, depth);
            extractStringsFromString(targetString, results, previousDepth == null);
        } else if (isPrimitiveType(target) || !shouldScan(scannedObjects, target, depth)) {
            return;
        } else if (target instanceof Collection<?> || target.getClass().isArray()) {
            extractStringsFromArray(target, results);
        } else if (target instanceof Map<?, ?> targetMap) {
            extractStringsFromMap(targetMap, results);
        } else {
            extractStringsFromStructure(target, results);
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

    private void extractStringsFromString(String target, Map<String, String> results, boolean firstOccurrence) {
        // Revisiting a JWT can reveal more claims, but keep the first path for its raw string.
        if (firstOccurrence) {
            results.put(target, buildPathToPayload(path));
        }
        if (path.size() + 1 == MAX_TRAVERSAL_DEPTH) {
            return;
        }

        // Extract JWT Tokens :
        LooksLikeJWT.Result jwtResult = LooksLikeJWT.tryDecodeAsJwt(target);
        if (jwtResult.success()) {
            // JWT needs a temporary map for iss filtering before merging.
            HashMap<String, String> resultsFromJWT = new HashMap<>();
            withPathPart(new PathBuilder.PathPart("jwt"), jwtResult.payload(), resultsFromJWT);

            for (Map.Entry<String, String> entry : resultsFromJWT.entrySet()) {
                String key = entry.getKey();
                String value = entry.getValue();
                if (key.equals("iss") || value.endsWith("<jwt>.iss")) {
                    // Do not add the issuer of the JWT as a string because it can contain a
                    // domain / url and produce false positives
                    continue;
                }
                results.put(key, value);
            }
        }
    }

    private void extractStringsFromArray(Object target, Map<String, String> results) {
        if (target instanceof Collection<?> targetCollection) {
            int index = 0;
            for (Object element : targetCollection) {
                withPathPart(new PathBuilder.PathPart("array", index), element, results);
                index++;
            }
        } else if (target instanceof Object[] targetArray) {
            for (int i = 0; i < targetArray.length; i++) {
                withPathPart(new PathBuilder.PathPart("array", i), targetArray[i], results);
            }
        }
    }

    private void extractStringsFromMap(Map<?, ?> target, Map<String, String> results) {
        String currentPath = buildPathToPayload(path);
        for (Map.Entry<?, ?> entry : target.entrySet()) {
            Object key = entry.getKey();
            if (key instanceof String stringKey) {
                results.put(stringKey, currentPath);
            }

            PathBuilder.PathPart part = isPrimitiveType(key)
                    ? new PathBuilder.PathPart("object", key.toString())
                    : new PathBuilder.PathPart("object", "?"); // Use question mark for non-primitives
            withPathPart(part, entry.getValue(), results);
        }
    }

    private void extractStringsFromStructure(Object target, Map<String, String> results) {
        Field[] fields = target.getClass().getDeclaredFields();
        for (Field field : fields) {
            try {
                if (Modifier.isTransient(field.getModifiers())) {
                    continue; // Do not scan transient fields.
                }
                field.setAccessible(true); // Allow access to private fields
                Object fieldValue = field.get(target);
                withPathPart(new PathBuilder.PathPart("object", field.getName()), fieldValue, results);
            } catch (IllegalAccessException | RuntimeException e) {
                // pass-through
            }
        }
    }

    private void withPathPart(PathBuilder.PathPart part, Object target, Map<String, String> results) {
        path.add(part);
        try {
            extractStringsRecursive(target, results);
        } finally {
            path.remove(path.size() - 1);
        }
    }
}
