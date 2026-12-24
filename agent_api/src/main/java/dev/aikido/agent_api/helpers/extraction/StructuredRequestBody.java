package dev.aikido.agent_api.helpers.extraction;

import dev.aikido.agent_api.helpers.logging.LogManager;
import dev.aikido.agent_api.helpers.logging.Logger;
import dev.aikido.agent_api.vulnerabilities.nosql_injection.NoSQLInjectionDetector;
import java.lang.reflect.Array;
import java.lang.reflect.Modifier;
import java.math.BigDecimal;
import java.math.BigInteger;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Collections;
import java.util.HashMap;
import java.util.IdentityHashMap;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Set;

/** Captures structured data without retaining application objects or calling their getters. */
public final class StructuredRequestBody {
    private static final Logger logger = LogManager.getLogger(StructuredRequestBody.class);
    private static final Object UNSUPPORTED = new Object();
    private static final Set<Class<?>> SCALARS = Set.of(
            String.class,
            Boolean.class,
            Byte.class,
            Short.class,
            Integer.class,
            Long.class,
            Float.class,
            Double.class,
            BigDecimal.class,
            BigInteger.class);

    private final Map<Object, Map<Integer, Object>> copies = new IdentityHashMap<>();
    private final Set<Object> ancestors = Collections.newSetFromMap(new IdentityHashMap<>());

    private StructuredRequestBody() {}

    public static Object capture(Object body) {
        return new StructuredRequestBody().copy(body, 0);
    }

    private Object copy(Object value, int depth) {
        if (depth >= NoSQLInjectionDetector.MAX_DEPTH) {
            return UNSUPPORTED;
        }
        if (value == null || SCALARS.contains(value.getClass())) {
            return value;
        }
        if (!ancestors.add(value)) {
            return UNSUPPORTED;
        }
        try {
            // A shared object can have a different remaining depth at each occurrence.
            return copies.computeIfAbsent(value, ignored -> new HashMap<>())
                    .computeIfAbsent(depth, ignored -> copyContainer(value, depth));
        } finally {
            ancestors.remove(value);
        }
    }

    private Object copyContainer(Object value, int depth) {
        var jackson = JacksonTreeAccess.forType(value.getClass());
        if (jackson != null) {
            if (jackson.pojo() != null) {
                return copy(jackson.readPojo(value), depth + 1);
            }
            Object node = jackson.readStructuredValue(value, UNSUPPORTED);
            if (node instanceof Iterator<?> entries) {
                return copyEntries(entries, depth);
            }
            if (node == value) {
                return copyElements((Iterable<?>) value, depth);
            }
            return node;
        }
        if (value instanceof Map<?, ?> map) {
            return copyEntries(map.entrySet().iterator(), depth);
        }
        if (value instanceof Collection<?> collection) {
            return copyElements(collection, depth);
        }
        if (value.getClass().isArray()) {
            if (value.getClass().getComponentType().isPrimitive()) {
                return UNSUPPORTED;
            }
            var elements = new ArrayList<>();
            for (int index = 0; index < Array.getLength(value); index++) {
                elements.add(copy(Array.get(value, index), depth + 1));
            }
            return Collections.unmodifiableList(elements);
        }
        return copyFields(value, depth);
    }

    private Map<String, Object> copyEntries(Iterator<?> entries, int depth) {
        var result = new LinkedHashMap<String, Object>();
        while (entries.hasNext()) {
            if (entries.next() instanceof Map.Entry<?, ?> entry && entry.getKey() instanceof String key) {
                result.put(key, copy(entry.getValue(), depth + 1));
            }
        }
        return Collections.unmodifiableMap(result);
    }

    private Object copyElements(Iterable<?> iterable, int depth) {
        var elements = new ArrayList<>();
        for (Object element : iterable) {
            elements.add(copy(element, depth + 1));
        }
        return Collections.unmodifiableList(elements);
    }

    private Object copyFields(Object value, int depth) {
        var result = new LinkedHashMap<String, Object>();
        for (Class<?> type = value.getClass();
                type != null && type.getClassLoader() != null;
                type = type.getSuperclass()) {
            for (var field : type.getDeclaredFields()) {
                int modifiers = field.getModifiers();
                if (Modifier.isStatic(modifiers) || Modifier.isTransient(modifiers) || field.isSynthetic()) {
                    continue;
                }
                try {
                    if (!result.containsKey(field.getName()) && field.trySetAccessible()) {
                        result.put(field.getName(), copy(field.get(value), depth + 1));
                    }
                } catch (IllegalAccessException | RuntimeException failure) {
                    logger.debug(failure);
                }
            }
        }
        return result.isEmpty() ? UNSUPPORTED : Collections.unmodifiableMap(result);
    }
}
