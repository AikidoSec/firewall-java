package dev.aikido.agent_api.helpers.extraction;

import dev.aikido.agent_api.helpers.logging.LogManager;
import dev.aikido.agent_api.helpers.logging.Logger;
import java.lang.invoke.MethodHandle;
import java.lang.invoke.MethodHandles;
import java.lang.invoke.MethodType;
import java.util.Iterator;
import java.util.Map;
import java.util.concurrent.atomic.AtomicReference;

// Jackson belongs to the host application. Resolve its public API once per node type without linking against it.
record JacksonTreeAccess(
        MethodHandle fields,
        MethodHandle isTextual,
        MethodHandle textValue,
        MethodHandle pojo,
        MethodHandle isNumber,
        MethodHandle numberValue,
        MethodHandle isBoolean,
        MethodHandle booleanValue,
        MethodHandle isObject,
        MethodHandle isArray,
        MethodHandle isNull) {
    private static final Logger logger = LogManager.getLogger(JacksonTreeAccess.class);

    private static final ClassValue<JacksonTreeAccess> accessors = new ClassValue<>() {
        @Override
        protected JacksonTreeAccess computeValue(Class<?> type) {
            for (Class<?> nodeType = type; nodeType != null; nodeType = nodeType.getSuperclass()) {
                String name = nodeType.getName();
                if (name.equals("tools.jackson.databind.node.POJONode")
                        || name.equals("com.fasterxml.jackson.databind.node.POJONode")) {
                    return baseAccessors.get(nodeType).get();
                }
                if (name.equals("tools.jackson.databind.JsonNode")
                        || name.equals("com.fasterxml.jackson.databind.JsonNode")) {
                    return baseAccessors.get(nodeType).get();
                }
            }
            return null;
        }
    };

    private static final ClassValue<Lookup> baseAccessors = new ClassValue<>() {
        @Override
        protected Lookup computeValue(Class<?> type) {
            try {
                return new Lookup(create(type, type.getName().equals("tools.jackson.databind.JsonNode")), null);
            } catch (ReflectiveOperationException | RuntimeException | LinkageError failure) {
                return new Lookup(null, new AtomicReference<>(failure.getClass().getName()));
            }
        }
    };

    private record Lookup(JacksonTreeAccess access, AtomicReference<String> lookupFailure) {
        JacksonTreeAccess get() {
            // ClassValue can compute concurrently, so log only from the selected cached result.
            String failure = lookupFailure == null ? null : lookupFailure.getAndSet(null);
            if (failure != null) {
                logger.debug("Cannot access Jackson tree nodes: %s", failure);
            }
            return access;
        }
    }

    static JacksonTreeAccess forType(Class<?> type) {
        return accessors.get(type);
    }

    private static JacksonTreeAccess create(Class<?> type, boolean jackson3) throws ReflectiveOperationException {
        if (type.getSimpleName().equals("POJONode")) {
            return new JacksonTreeAccess(
                    null,
                    null,
                    null,
                    accessor(type, "getPojo", Object.class),
                    null,
                    null,
                    null,
                    null,
                    null,
                    null,
                    null);
        }
        return new JacksonTreeAccess(
                accessor(type, jackson3 ? "properties" : "fields", Object.class),
                accessor(type, jackson3 ? "isString" : "isTextual", boolean.class),
                accessor(type, jackson3 ? "stringValue" : "textValue", String.class),
                null,
                accessor(type, "isNumber", boolean.class),
                accessor(type, "numberValue", Object.class),
                accessor(type, "isBoolean", boolean.class),
                accessor(type, "booleanValue", boolean.class),
                accessor(type, "isObject", boolean.class),
                accessor(type, "isArray", boolean.class),
                accessor(type, "isNull", boolean.class));
    }

    private static MethodHandle accessor(Class<?> type, String name, Class<?> returnType)
            throws ReflectiveOperationException {
        return MethodHandles.publicLookup()
                .unreflect(type.getMethod(name))
                .asType(MethodType.methodType(returnType, Object.class));
    }

    Object readPojo(Object node) {
        try {
            return pojo.invokeExact(node);
        } catch (RuntimeException | Error failure) {
            throw failure;
        } catch (Throwable failure) {
            throw new IllegalStateException("Cannot read Jackson wrapped object", failure);
        }
    }

    Object readStructuredValue(Object node, Object unsupported) {
        try {
            if ((boolean) isObject.invokeExact(node)) {
                return readFields(node);
            }
            if ((boolean) isArray.invokeExact(node)) {
                return node;
            }
            if ((boolean) isNull.invokeExact(node)) {
                return null;
            }
            if ((boolean) isNumber.invokeExact(node)) {
                return numberValue.invokeExact(node);
            }
            if ((boolean) isBoolean.invokeExact(node)) {
                return (boolean) booleanValue.invokeExact(node);
            }
            String text = readText(node);
            return text == null ? unsupported : text;
        } catch (RuntimeException | Error failure) {
            throw failure;
        } catch (Throwable failure) {
            throw new IllegalStateException("Cannot read Jackson scalar", failure);
        }
    }

    String readText(Object node) {
        try {
            if ((boolean) isTextual.invokeExact(node)) {
                return (String) textValue.invokeExact(node);
            }
            return null;
        } catch (RuntimeException | Error failure) {
            throw failure;
        } catch (Throwable failure) {
            throw new IllegalStateException("Cannot read Jackson tree node", failure);
        }
    }

    @SuppressWarnings("unchecked")
    Iterator<? extends Map.Entry<?, ?>> readFields(Object node) {
        try {
            Object children = fields.invokeExact(node);
            if (children instanceof Iterable<?> iterable) {
                children = iterable.iterator();
            }
            return (Iterator<? extends Map.Entry<?, ?>>) children;
        } catch (RuntimeException | Error failure) {
            throw failure;
        } catch (Throwable failure) {
            throw new IllegalStateException("Cannot read Jackson tree fields", failure);
        }
    }
}
