package dev.aikido.agent.wrappers.spring;

import dev.aikido.agent_api.collectors.WebResponseCollector;
import dev.aikido.agent_api.context.Context;
import dev.aikido.agent_api.context.ContextObject;
import dev.aikido.agent_api.helpers.logging.LogManager;
import java.io.IOException;
import java.util.function.Function;
import java.util.function.Supplier;
import java.util.function.UnaryOperator;

/** Loader-neutral entry point for the helper that links to the application's Reactor classes. */
public final class ReactorContextBridge {
    private static final String HELPER = "dev.aikido.agent.wrappers.spring.ReactorRequestPropagation";

    private ReactorContextBridge() {}

    private static final ClassValue<Installation> installations = new ClassValue<>() {
        @Override
        protected Installation computeValue(Class<?> mono) {
            return new Installation();
        }
    };

    public static void install(Class<?> mono) {
        installations.get(mono).install(mono);
    }

    /** Returns null if the propagation helper is unavailable. */
    public static Object bind(Class<?> mono, Object publisher, Request request, Supplier<Integer> status) {
        var hooks = installations.get(mono).hooks;
        return hooks == null ? null : hooks.bind().apply(new Pipeline(publisher, request, status));
    }

    public static Object scopeSourceSubscriber(Class<?> mono, Object subscriber) {
        var hooks = installations.get(mono).hooks;
        return hooks == null ? subscriber : hooks.scopeSourceSubscriber().apply(subscriber);
    }

    public static Runnable openSubscriberScope(Class<?> mono, Object subscriber) {
        var hooks = installations.get(mono).hooks;
        return hooks == null ? null : hooks.openSubscriberScope().apply(subscriber);
    }

    public record InstalledHooks(
            Function<Pipeline, Object> bind,
            UnaryOperator<Object> scopeSourceSubscriber,
            Function<Object, Runnable> openSubscriberScope) {}

    public record Pipeline(Object publisher, Request request, Supplier<Integer> status) {
        public void reportResponse() {
            ReactorContextBridge.reportResponse(status);
        }
    }

    static void reportResponse(Supplier<Integer> statusReader) {
        try {
            Integer status = statusReader.get();
            WebResponseCollector.report(status != null ? status : 200);
        } catch (RuntimeException failure) {
            LogManager.getLogger(ReactorContextBridge.class).debug(failure);
        }
    }

    public record Request(ContextObject context, boolean bypassed) {
        public Runnable open() {
            return Context.openAsyncScope(context, bypassed);
        }
    }

    private static final class Installation {
        private volatile boolean attempted;
        private volatile InstalledHooks hooks;

        void install(Class<?> mono) {
            if (attempted) {
                return;
            }
            synchronized (this) {
                if (!attempted) {
                    try {
                        Class<?> helper = new HelperLoader(mono.getClassLoader()).loadClass(HELPER);
                        hooks = (InstalledHooks) helper.getMethod("install").invoke(null);
                    } catch (ReflectiveOperationException | RuntimeException | LinkageError failure) {
                        LogManager.getLogger(ReactorContextBridge.class)
                                .warn("Could not install Reactor context propagation: %s", failure);
                    } finally {
                        attempted = true;
                    }
                }
            }
        }
    }

    private static final class HelperLoader extends ClassLoader {
        HelperLoader(ClassLoader reactorLoader) {
            super(reactorLoader);
        }

        @Override
        protected synchronized Class<?> loadClass(String name, boolean resolve) throws ClassNotFoundException {
            if (!name.equals(HELPER) && !name.startsWith(HELPER + "$")) {
                return super.loadClass(name, resolve);
            }
            Class<?> helper = findLoadedClass(name);
            if (helper == null) {
                String resource = "/" + name.replace('.', '/') + ".class";
                try (var stream = ReactorContextBridge.class.getResourceAsStream(resource)) {
                    if (stream == null) {
                        throw new ClassNotFoundException(name);
                    }
                    byte[] bytes = stream.readAllBytes();
                    helper = defineClass(name, bytes, 0, bytes.length);
                } catch (IOException failure) {
                    throw new ClassNotFoundException(name, failure);
                }
            }
            if (resolve) {
                resolveClass(helper);
            }
            return helper;
        }
    }
}
