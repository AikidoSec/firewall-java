package dev.aikido.agent.wrappers.spring;

import dev.aikido.agent_api.context.Context;
import dev.aikido.agent_api.context.ContextObject;
import dev.aikido.agent_api.helpers.logging.LogManager;
import dev.aikido.agent_api.helpers.logging.Logger;
import dev.aikido.agent_api.storage.PendingHostnamesStore;
import java.lang.ref.WeakReference;
import java.util.concurrent.CancellationException;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ZenExecutorContextBridge;
import java.util.function.BiConsumer;
import java.util.function.BiFunction;
import java.util.function.Consumer;
import java.util.function.Function;
import java.util.function.Supplier;

/**
 * Scopes CompletableFuture dependent-stage callbacks to the request that registers them. The registering
 * thread is the only one known to act for that request; the thread that later runs the callback may be
 * completing the previous stage for an unrelated request.
 */
public final class StageCallbacks {
    private static final Logger logger = LogManager.getLogger(StageCallbacks.class);
    private static final String OTHER_STAGE_PREFIX = "(Ljava/util/concurrent/CompletionStage;";

    private StageCallbacks() {}

    @SuppressWarnings("unchecked")
    public static Object wrap(Object callback, String descriptor) {
        if (callback == null || callback instanceof ScopedCallback) {
            return callback;
        }
        SpringRequestSnapshot snapshot = SpringRequestSnapshot.capture();
        if (snapshot == null) {
            return callback;
        }
        Scope scope = new Scope(snapshot, Context.get());
        // Methods such as thenCombine take the other stage first; the callback type follows it.
        String parameters = descriptor.startsWith(OTHER_STAGE_PREFIX)
                ? descriptor.substring(OTHER_STAGE_PREFIX.length())
                : descriptor.substring(1);
        // A callback can implement more than one of these interfaces; respect the declared parameter.
        if (parameters.startsWith("Ljava/util/function/Function;")) {
            return new ScopedFunction(scope, (Function<Object, Object>) callback);
        }
        if (parameters.startsWith("Ljava/util/function/BiFunction;")) {
            return new ScopedBiFunction(scope, (BiFunction<Object, Object, Object>) callback);
        }
        if (parameters.startsWith("Ljava/util/function/Consumer;")) {
            return new ScopedConsumer(scope, (Consumer<Object>) callback);
        }
        if (parameters.startsWith("Ljava/util/function/BiConsumer;")) {
            return new ScopedBiConsumer(scope, (BiConsumer<Object, Object>) callback);
        }
        if (parameters.startsWith("Ljava/lang/Runnable;")) {
            return new ScopedRunnable(scope, (Runnable) callback);
        }
        return callback;
    }

    /**
     * Releases the request snapshot once the dependent stage reaches a terminal state, for callbacks that
     * never run. A cancelled dependent stays attached to an incomplete source, so the callback cannot
     * release it.
     */
    public static void track(Object callback, Object dependent) {
        if (!(callback instanceof ScopedCallback scoped)) {
            return;
        }
        scoped.scope.registrationReturned();
        if (!(dependent instanceof CompletableFuture<?> stage)) {
            // The stage method threw. Releasing could leave a callback the JDK still holds unscoped.
            return;
        }
        if (!ZenExecutorContextBridge.runWhenComplete(stage, new Release(scoped.scope))) {
            // Keep the snapshot: retaining it is safer than letting the callback run unprotected.
            logger.debug("Could not observe CompletableFuture completion; keeping the request snapshot");
        }
    }

    static boolean holdsRequest(Object callback) {
        return callback instanceof ScopedCallback scoped && scoped.scope.snapshot != null;
    }

    private static final class Scope {
        private volatile SpringRequestSnapshot snapshot;
        private volatile WeakReference<ContextObject> registering;
        // Bypassed requests have no context object to compare, so this is how a bypassed callback can tell that
        // it runs inline on its registering request. The hostname scope is thread-local and replaced by every
        // switch to another request, including one made by an executor that runs the callback synchronously.
        // Cleared once the stage method returns, because after that the thread may serve another request.
        private volatile Object registrationScope = PendingHostnamesStore.currentScope();

        Scope(SpringRequestSnapshot snapshot, ContextObject registering) {
            this.snapshot = snapshot;
            this.registering = registering == null ? null : new WeakReference<>(registering);
        }

        void registrationReturned() {
            registrationScope = null;
        }

        <T> T run(Supplier<T> callback) {
            SpringRequestSnapshot current = snapshot;
            if (current == null) {
                // The JDK invokes a stage callback at most once, so a released scope means the callback already
                // ran or the dependent is complete and the JDK discards this result. Skipping it matches the
                // outcome where that completion won the race, and nothing runs unscoped.
                throw new CancellationException("CompletableFuture dependent stage already completed");
            }
            try {
                if (isRunningUnderRegisteringRequest()) {
                    // Inline completion on the registering request: updates such as setUser must reach it.
                    return callback.get();
                }
                Runnable restore = current.open();
                try {
                    return callback.get();
                } finally {
                    restore.run();
                }
            } finally {
                // thenCompose can return while its dependent waits on a long-lived inner stage.
                release();
            }
        }

        private boolean isRunningUnderRegisteringRequest() {
            WeakReference<ContextObject> reference = registering;
            ContextObject live = reference == null ? null : reference.get();
            if (live != null) {
                return Context.get() == live;
            }
            // Inline runs (thenApply on a completed future) share the request's thread state so that outbound
            // ports recorded in the callback are still pending for the request's later DNS lookup.
            Object scope = registrationScope;
            return scope != null && scope == PendingHostnamesStore.currentScope();
        }

        void release() {
            snapshot = null;
            registering = null;
            registrationScope = null;
        }
    }

    private static final class Release implements BiConsumer<Object, Throwable> {
        private final Scope scope;

        Release(Scope scope) {
            this.scope = scope;
        }

        @Override
        public void accept(Object result, Throwable failure) {
            scope.release();
        }
    }

    private abstract static class ScopedCallback {
        final Scope scope;

        ScopedCallback(Scope scope) {
            this.scope = scope;
        }
    }

    private static final class ScopedFunction extends ScopedCallback implements Function<Object, Object> {
        private final Function<Object, Object> function;

        ScopedFunction(Scope scope, Function<Object, Object> function) {
            super(scope);
            this.function = function;
        }

        @Override
        public Object apply(Object value) {
            return scope.run(() -> function.apply(value));
        }
    }

    private static final class ScopedBiFunction extends ScopedCallback implements BiFunction<Object, Object, Object> {
        private final BiFunction<Object, Object, Object> function;

        ScopedBiFunction(Scope scope, BiFunction<Object, Object, Object> function) {
            super(scope);
            this.function = function;
        }

        @Override
        public Object apply(Object first, Object second) {
            return scope.run(() -> function.apply(first, second));
        }
    }

    private static final class ScopedConsumer extends ScopedCallback implements Consumer<Object> {
        private final Consumer<Object> consumer;

        ScopedConsumer(Scope scope, Consumer<Object> consumer) {
            super(scope);
            this.consumer = consumer;
        }

        @Override
        public void accept(Object value) {
            scope.run(() -> {
                consumer.accept(value);
                return null;
            });
        }
    }

    private static final class ScopedBiConsumer extends ScopedCallback implements BiConsumer<Object, Object> {
        private final BiConsumer<Object, Object> consumer;

        ScopedBiConsumer(Scope scope, BiConsumer<Object, Object> consumer) {
            super(scope);
            this.consumer = consumer;
        }

        @Override
        public void accept(Object first, Object second) {
            scope.run(() -> {
                consumer.accept(first, second);
                return null;
            });
        }
    }

    private static final class ScopedRunnable extends ScopedCallback implements Runnable {
        private final Runnable action;

        ScopedRunnable(Scope scope, Runnable action) {
            super(scope);
            this.action = action;
        }

        @Override
        public void run() {
            scope.run(() -> {
                action.run();
                return null;
            });
        }
    }
}
