package dev.aikido.agent_api.helpers.extraction;

import static dev.aikido.agent_api.helpers.extraction.PathBuilder.buildPathToPayload;
import static dev.aikido.agent_api.helpers.patterns.PrimitiveType.isPrimitiveType;

import dev.aikido.agent_api.helpers.patterns.LooksLikeJWT;
import java.lang.reflect.Field;
import java.lang.reflect.Modifier;
import java.net.URLDecoder;
import java.nio.charset.StandardCharsets;
import java.util.*;

public class StringExtractor {
    private static final int MAX_URL_DECODE_PASSES = 5;
    private final UrlDecodeBudget urlDecodeBudget;

    // Ensures that we don't get recursion :
    private final Set<Object> scanned = new HashSet<>();
    // Reused for the whole traversal so the path isn't copied at every level :
    private final ArrayList<PathBuilder.PathPart> path = new ArrayList<>();

    private StringExtractor(UrlDecodeBudget urlDecodeBudget) {
        this.urlDecodeBudget = urlDecodeBudget;
    }

    public static Map<String, String> extractStringsFromObject(Object obj) {
        return extractStringsFromObject(obj, new UrlDecodeBudget());
    }

    public static Map<String, String> extractStringsFromObject(Object obj, UrlDecodeBudget urlDecodeBudget) {
        HashMap<String, String> results = new HashMap<>();
        new StringExtractor(urlDecodeBudget).extractStringsRecursive(obj, results);
        return results;
    }

    private void extractStringsRecursive(Object target, Map<String, String> results) {
        if (target == null || scanned.contains(target)) {
            return; // Do not rescan objects, because this might lead to recursion.
        }
        scanned.add(target);

        if (target instanceof String targetString) {
            extractStringsFromString(targetString, results);
        } else if (target instanceof Collection<?> || target.getClass().isArray()) {
            extractStringsFromArray(target, results);
        } else if (target instanceof Map<?, ?> targetMap) {
            extractStringsFromMap(targetMap, results);
        } else if (!isPrimitiveType(target)) { // Stop algorithm if it's a primitive type.
            extractStringsFromStructure(target, results);
        }
    }

    private void extractStringsFromString(String target, Map<String, String> results) {
        addStringWithDecodedVariants(target, buildPathToPayload(path), results);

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

    private void addStringWithDecodedVariants(String input, String path, Map<String, String> results) {
        results.put(input, path);

        String current = input;
        for (int pass = 0; pass < MAX_URL_DECODE_PASSES && current.indexOf('%') >= 0; pass++) {
            if (!urlDecodeBudget.tryReservePass(current.length())) {
                break;
            }
            String decoded;
            try {
                // URLDecoder uses form semantics. Preserve literal plus signs during percent-decoding.
                decoded = URLDecoder.decode(current.replace("+", "%2B"), StandardCharsets.UTF_8);
            } catch (IllegalArgumentException e) {
                // A malformed escape ends decoding; the original and earlier variants are still usable.
                break;
            }
            if (decoded.equals(current)) {
                break;
            }

            // Prefer the path of a string that was actually present in the request.
            results.putIfAbsent(decoded, path);
            current = decoded;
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
                addStringWithDecodedVariants(stringKey, currentPath, results);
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
