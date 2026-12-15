package dev.aikido.agent_api.helpers.extraction;

import java.lang.invoke.MethodHandle;
import java.lang.invoke.MethodHandles;
import java.lang.invoke.MethodType;
import java.util.Iterator;
import java.util.Map;

// Jackson belongs to the host application. Resolve its public API once per node type without linking against it.
record JacksonTreeAccess(MethodHandle fields, MethodHandle isTextual, MethodHandle textValue) {
    private static final ClassValue<JacksonTreeAccess> accessors = new ClassValue<>() {
        @Override
        protected JacksonTreeAccess computeValue(Class<?> type) {
            for (Class<?> nodeType = type; nodeType != null; nodeType = nodeType.getSuperclass()) {
                String name = nodeType.getName();
                boolean jackson3 = name.equals("tools.jackson.databind.JsonNode");
                if (jackson3 || name.equals("com.fasterxml.jackson.databind.JsonNode")) {
                    return create(nodeType, jackson3);
                }
            }
            return null;
        }
    };

    static JacksonTreeAccess forType(Class<?> type) {
        return accessors.get(type);
    }

    private static JacksonTreeAccess create(Class<?> type, boolean jackson3) {
        try {
            return new JacksonTreeAccess(
                    accessor(type, jackson3 ? "properties" : "fields", Object.class),
                    accessor(type, jackson3 ? "isString" : "isTextual", boolean.class),
                    accessor(type, jackson3 ? "stringValue" : "textValue", String.class));
        } catch (ReflectiveOperationException failure) {
            throw new IllegalStateException("Cannot access Jackson tree nodes", failure);
        }
    }

    private static MethodHandle accessor(Class<?> type, String name, Class<?> returnType)
            throws ReflectiveOperationException {
        return MethodHandles.publicLookup()
                .unreflect(type.getMethod(name))
                .asType(MethodType.methodType(returnType, Object.class));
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
