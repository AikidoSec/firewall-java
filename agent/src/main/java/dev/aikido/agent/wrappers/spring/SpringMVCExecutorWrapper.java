package dev.aikido.agent.wrappers.spring;

import static net.bytebuddy.implementation.bytecode.assign.Assigner.Typing.DYNAMIC;
import static net.bytebuddy.matcher.ElementMatchers.is;
import static net.bytebuddy.matcher.ElementMatchers.isDeclaredBy;
import static net.bytebuddy.matcher.ElementMatchers.named;
import static net.bytebuddy.matcher.ElementMatchers.namedOneOf;

import dev.aikido.agent.wrappers.Wrapper;
import dev.aikido.agent_api.context.Context;
import dev.aikido.agent_api.context.SpringWebfluxContextObject;
import java.lang.ref.ReferenceQueue;
import java.lang.ref.WeakReference;
import java.util.Set;
import java.util.concurrent.AbstractExecutorService;
import java.util.concurrent.Callable;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.Future;
import java.util.concurrent.ScheduledThreadPoolExecutor;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.function.Supplier;
import net.bytebuddy.asm.Advice;
import net.bytebuddy.description.method.MethodDescription;
import net.bytebuddy.description.type.TypeDescription;
import net.bytebuddy.matcher.ElementMatcher;

public class SpringMVCExecutorWrapper implements Wrapper {
    static final String TASK_CONTEXT_BRIDGE = "dev.aikido.agent.wrappers.spring.SpringMVCExecutorWrapper$TaskContext";

    @Override
    public String getName() {
        return SubmissionAdvice.class.getName();
    }

    @Override
    public ElementMatcher<? super MethodDescription> getMatcher() {
        return isDeclaredBy(AbstractExecutorService.class)
                .and(named("newTaskFor"))
                .or(isDeclaredBy(CompletableFuture.class).and(namedOneOf("supplyAsync", "runAsync")));
    }

    @Override
    public ElementMatcher<? super TypeDescription> getTypeMatcher() {
        // Resolve the classes before transformer installation, including on JVMs that load them lazily.
        return is(AbstractExecutorService.class).or(is(CompletableFuture.class));
    }

    public static class SubmissionAdvice {
        @Advice.OnMethodEnter(suppress = Throwable.class)
        public static void before(
                @Advice.This(optional = true) Object receiver,
                @Advice.Origin("#d") String descriptor,
                @Advice.Argument(value = 0, readOnly = false, typing = DYNAMIC) Object task)
                throws Exception {
            if (task == null || (receiver != null && !(receiver instanceof ThreadPoolExecutor))) {
                return;
            }

            // Inlined advice runs in java.base; use the premain loader to share the application's Zen state.
            Class<?> bridge = Class.forName(TASK_CONTEXT_BRIDGE, false, ClassLoader.getSystemClassLoader());
            task = bridge.getMethod("wrap", Object.class, String.class).invoke(null, task, descriptor);
        }
    }

    public static class TaskContext {
        private static final ReferenceQueue<ThreadPoolExecutor> collectedPools = new ReferenceQueue<>();
        // Remember pools that have seen a wrapper without retaining the pools or tracking each queued task.
        private static final Set<PoolKey> poolsWithWrappedCommands = ConcurrentHashMap.newKeySet();

        private interface ScopedTask {}

        public static Object wrap(Object task, String descriptor) {
            // Root computations are wrapped at supplyAsync/runAsync. Dependent stages are dispatched by the
            // thread completing the previous stage, which may serve another request, so their callbacks
            // are wrapped when they are registered instead (see StageCallbacks).
            if (!canWrap(task)) {
                return task;
            }
            SpringRequestSnapshot snapshot = SpringRequestSnapshot.capture();
            if (snapshot == null) {
                return task;
            }

            // Decorate the user computation before the JDK creates its FutureTask or AsyncSupply.
            // Queue identity, cancellation, and completion callbacks stay under JDK control.
            // A task can implement more than one of these interfaces; respect the submitted overload.
            if (descriptor.startsWith("(Ljava/util/concurrent/Callable;")) {
                Callable<?> callable = (Callable<?>) task;
                return (Callable<Object> & ScopedTask) () -> {
                    Runnable restore = snapshot.open();
                    try {
                        return callable.call();
                    } finally {
                        restore.run();
                    }
                };
            }
            if (descriptor.startsWith("(Ljava/util/function/Supplier;")) {
                Supplier<?> supplier = (Supplier<?>) task;
                return (Supplier<Object> & ScopedTask) () -> {
                    Runnable restore = snapshot.open();
                    try {
                        return supplier.get();
                    } finally {
                        restore.run();
                    }
                };
            }
            return scope((Runnable) task, (Runnable) task, snapshot);
        }

        static Runnable scope(Runnable task, Runnable original, SpringRequestSnapshot snapshot) {
            return task instanceof Future<?> future
                    ? new ScopedFuture(task, original, snapshot, future)
                    : new ScopedRunnable(task, original, snapshot);
        }

        static void rememberWrappedCommand(ThreadPoolExecutor pool, Runnable task) {
            if (task instanceof ScopedRunnable) {
                expungeCollectedPools();
                poolsWithWrappedCommands.add(new PoolKey(pool, collectedPools));
            }
        }

        public static boolean removeWrappedCommand(ThreadPoolExecutor pool, Runnable task) {
            // Scheduled executors queue their own futures, never Zen's pool command wrappers.
            if (task == null || task instanceof ScopedTask || pool instanceof ScheduledThreadPoolExecutor) {
                return false;
            }
            expungeCollectedPools();
            if (poolsWithWrappedCommands.isEmpty() || !poolsWithWrappedCommands.contains(new PoolKey(pool, null))) {
                return false;
            }
            for (Runnable queued : pool.getQueue()) {
                if (queued instanceof ScopedRunnable scoped && scoped.wraps(task) && pool.remove(queued)) {
                    return true;
                }
            }
            return false;
        }

        private static void expungeCollectedPools() {
            PoolKey key;
            while ((key = (PoolKey) collectedPools.poll()) != null) {
                poolsWithWrappedCommands.remove(key);
            }
        }

        private static final class PoolKey extends WeakReference<ThreadPoolExecutor> {
            private final int hash;

            PoolKey(ThreadPoolExecutor pool, ReferenceQueue<ThreadPoolExecutor> queue) {
                super(pool, queue);
                hash = System.identityHashCode(pool);
            }

            @Override
            public int hashCode() {
                return hash;
            }

            @Override
            public boolean equals(Object other) {
                ThreadPoolExecutor pool = get();
                return this == other || (pool != null && other instanceof PoolKey key && key.refersTo(pool));
            }
        }

        static boolean canWrap(Object task) {
            if (task == null
                    || task instanceof ScopedTask
                    || task instanceof CompletableFuture.AsynchronousCompletionTask) {
                return false;
            }

            // Reactor decorates the runnable before these adapters submit it. Copying at
            // this outer boundary is redundant and can attach the dispatcher's request.
            return !(task.getClass().getName().startsWith("reactor.core.scheduler.")
                    && Context.get() instanceof SpringWebfluxContextObject);
        }

        private static class ScopedRunnable implements Runnable, ScopedTask {
            private final Runnable task;
            private final Runnable original;
            private final SpringRequestSnapshot snapshot;

            ScopedRunnable(Runnable task, Runnable original, SpringRequestSnapshot snapshot) {
                this.task = task;
                this.original = original;
                this.snapshot = snapshot;
            }

            boolean wraps(Runnable command) {
                return command == task || command == original;
            }

            @Override
            public void run() {
                Runnable restore = snapshot.open();
                try {
                    task.run();
                } finally {
                    restore.run();
                }
            }
        }

        // Keep purge(), shutdown and rejection handlers able to see the same Future operations.
        private static final class ScopedFuture extends ScopedRunnable implements Future<Object> {
            private final Future<?> future;

            ScopedFuture(Runnable task, Runnable original, SpringRequestSnapshot snapshot, Future<?> future) {
                super(task, original, snapshot);
                this.future = future;
            }

            @Override
            public boolean cancel(boolean mayInterruptIfRunning) {
                return future.cancel(mayInterruptIfRunning);
            }

            @Override
            public boolean isCancelled() {
                return future.isCancelled();
            }

            @Override
            public boolean isDone() {
                return future.isDone();
            }

            @Override
            public Object get() throws InterruptedException, ExecutionException {
                return future.get();
            }

            @Override
            public Object get(long timeout, TimeUnit unit)
                    throws InterruptedException, ExecutionException, TimeoutException {
                return future.get(timeout, unit);
            }
        }
    }
}
