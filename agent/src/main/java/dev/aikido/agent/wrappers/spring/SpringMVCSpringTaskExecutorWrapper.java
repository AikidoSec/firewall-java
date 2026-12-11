package dev.aikido.agent.wrappers.spring;

import static net.bytebuddy.implementation.bytecode.assign.Assigner.Typing.DYNAMIC;
import static net.bytebuddy.matcher.ElementMatchers.is;
import static net.bytebuddy.matcher.ElementMatchers.isDeclaredBy;
import static net.bytebuddy.matcher.ElementMatchers.named;
import static net.bytebuddy.matcher.ElementMatchers.namedOneOf;
import static net.bytebuddy.matcher.ElementMatchers.takesArguments;

import dev.aikido.agent.wrappers.Wrapper;
import dev.aikido.agent.wrappers.spring.SpringMVCExecutorWrapper.TaskContext;
import java.lang.reflect.Constructor;
import java.lang.reflect.InvocationHandler;
import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Method;
import java.lang.reflect.Proxy;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.Callable;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.Executor;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.LinkedBlockingDeque;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.LinkedTransferQueue;
import java.util.concurrent.SynchronousQueue;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.ZenExecutorContextBridge;
import net.bytebuddy.asm.Advice;
import net.bytebuddy.description.method.MethodDescription;
import net.bytebuddy.description.type.TypeDescription;
import net.bytebuddy.matcher.ElementMatcher;

public final class SpringMVCSpringTaskExecutorWrapper {
    private static final String SIMPLE = "org.springframework.core.task.SimpleAsyncTaskExecutor";
    private static final String POOL = "org.springframework.scheduling.concurrent.ThreadPoolTaskExecutor";
    private static final String ADAPTER = "org.springframework.core.task.support.TaskExecutorAdapter";
    private static final String ASYNC_ASPECT = "org.springframework.aop.interceptor.AsyncExecutionAspectSupport";
    private static final String FUTURE_UTILS = "org.springframework.util.concurrent.FutureUtils";

    private SpringMVCSpringTaskExecutorWrapper() {}

    public static class Computation implements Wrapper {
        @Override
        public String getName() {
            return ComputationAdvice.class.getName();
        }

        @Override
        public ElementMatcher<? super MethodDescription> getMatcher() {
            // Pool submit goes through AbstractExecutorService.newTaskFor. Scheduler submit/execute
            // (including submitListenable) goes through ScheduledFutureTask. ThreadPoolTaskExecutor
            // creates its own ListenableFutureTask and dispatches it directly.
            return isDeclaredBy(named(POOL))
                    .and(named("submitListenable").and(takesArguments(1)))
                    .or(isDeclaredBy(named(ASYNC_ASPECT)).and(named("doSubmit")).and(takesArguments(3)))
                    // Spring 6 submitCompletable(Callable) uses FutureUtils and completeAsync, not supplyAsync.
                    .or(isDeclaredBy(named(FUTURE_UTILS))
                            .and(named("callAsync"))
                            .and(takesArguments(Callable.class, Executor.class)));
        }

        @Override
        public ElementMatcher<? super TypeDescription> getTypeMatcher() {
            return namedOneOf(POOL, ASYNC_ASPECT, FUTURE_UTILS);
        }
    }

    public static class ComputationAdvice {
        @Advice.OnMethodEnter(suppress = Throwable.class)
        public static void before(
                @Advice.Origin("#d") String descriptor,
                @Advice.Origin("#m") String method,
                @Advice.Argument(value = 1, optional = true, typing = DYNAMIC) Object executor,
                @Advice.Argument(value = 2, optional = true) Class<?> returnType,
                @Advice.Argument(value = 0, readOnly = false, typing = DYNAMIC) Object task) {
            // CompletableFuture dispatches an internal completion task, which the executor hooks skip.
            // For ordinary submits on these known Spring types, let the executor take the snapshot once.
            if (!method.equals("doSubmit")
                    || executor == null
                    || returnType == null
                    || CompletableFuture.class.isAssignableFrom(returnType)
                    || !Decorators.capturesOnSubmit(executor.getClass())) {
                task = TaskContext.wrap(task, descriptor);
            }
        }
    }

    public static class SimpleExecution implements Wrapper {
        @Override
        public String getName() {
            return SimpleExecutionAdvice.class.getName();
        }

        @Override
        public ElementMatcher<? super MethodDescription> getMatcher() {
            // All Spring submits reach this boundary, after decoration and throttling.
            return isDeclaredBy(getTypeMatcher()).and(named("doExecute")).and(takesArguments(Runnable.class));
        }

        @Override
        public ElementMatcher<? super TypeDescription> getTypeMatcher() {
            return named(SIMPLE);
        }
    }

    public static class SimpleExecutionAdvice {
        @Advice.OnMethodEnter(suppress = Throwable.class)
        public static void before(@Advice.Argument(value = 0, readOnly = false) Runnable task) {
            task = (Runnable) TaskContext.wrap(task, "(Ljava/lang/Runnable;");
        }
    }

    public static class AdapterExecution implements Wrapper {
        @Override
        public String getName() {
            return AdapterExecutionAdvice.class.getName();
        }

        @Override
        public ElementMatcher<? super MethodDescription> getMatcher() {
            return isDeclaredBy(getTypeMatcher()).and(named("doExecute")).and(takesArguments(3));
        }

        @Override
        public ElementMatcher<? super TypeDescription> getTypeMatcher() {
            return named(ADAPTER);
        }
    }

    public static class AdapterSubmit implements Wrapper {
        @Override
        public String getName() {
            return AdapterSubmitAdvice.class.getName();
        }

        @Override
        public ElementMatcher<? super MethodDescription> getMatcher() {
            return isDeclaredBy(getTypeMatcher()).and(named("submit")).and(takesArguments(1));
        }

        @Override
        public ElementMatcher<? super TypeDescription> getTypeMatcher() {
            return named(ADAPTER);
        }
    }

    public static class AdapterSubmitAdvice {
        @Advice.OnMethodEnter(suppress = Throwable.class)
        public static void before(
                @Advice.Origin("#d") String descriptor,
                @Advice.FieldValue("concurrentExecutor") Executor executor,
                @Advice.FieldValue(value = "taskDecorator", typing = DYNAMIC) Object decorator,
                @Advice.Argument(value = 0, readOnly = false, typing = DYNAMIC) Object task) {
            // With no decorator the adapter calls ExecutorService.submit directly, bypassing doExecute.
            if (decorator == null && executor instanceof ExecutorService) {
                task = TaskContext.wrap(task, descriptor);
            }
        }
    }

    public static class AdapterExecutionAdvice {
        @Advice.OnMethodEnter(suppress = Throwable.class)
        public static Runnable before(
                @Advice.Origin Class<?> adapterType,
                @Advice.Argument(0) Executor executor,
                @Advice.Argument(value = 1, readOnly = false, typing = DYNAMIC) Object decorator,
                @Advice.Argument(value = 2, readOnly = false) Runnable task)
                throws ReflectiveOperationException {
            boolean queueHidden = !(executor instanceof ThreadPoolExecutor);
            if (executor instanceof ThreadPoolExecutor pool && !Decorators.acceptsWrappedCommands(pool)) {
                return null;
            }
            if (decorator == null) {
                if (queueHidden && task instanceof Comparable<?>) {
                    return Decorators.captureAdapterCommand(task);
                }
                task = (Runnable) TaskContext.wrap(task, "(Ljava/lang/Runnable;");
            } else {
                Object scopedDecorator = Decorators.forExecution(adapterType, decorator, task, queueHidden);
                if (scopedDecorator != decorator) {
                    decorator = scopedDecorator;
                    return queueHidden ? Decorators.restoreSubmissionOnExit() : null;
                }
            }
            return null;
        }

        @Advice.OnMethodExit(onThrowable = Throwable.class, suppress = Throwable.class)
        public static void after(@Advice.Enter Runnable restore) {
            if (restore != null) {
                restore.run();
            }
        }
    }

    public static class PoolDecorator implements Wrapper {
        @Override
        public String getName() {
            return PoolDecoratorAdvice.class.getName();
        }

        @Override
        public ElementMatcher<? super MethodDescription> getMatcher() {
            return isDeclaredBy(getTypeMatcher()).and(named("setTaskDecorator")).and(takesArguments(1));
        }

        @Override
        public ElementMatcher<? super TypeDescription> getTypeMatcher() {
            return named(POOL);
        }
    }

    public static class PoolDecoratorAdvice {
        @Advice.OnMethodEnter(suppress = Throwable.class)
        public static void before(
                @Advice.Origin Class<?> poolType,
                @Advice.Argument(value = 0, readOnly = false, typing = DYNAMIC) Object decorator)
                throws ReflectiveOperationException {
            if (decorator != null) {
                decorator = Decorators.forPool(poolType.getClassLoader(), decorator);
            }
        }
    }

    public static class PoolExecution implements Wrapper {
        @Override
        public String getName() {
            return PoolExecutionAdvice.class.getName();
        }

        @Override
        public ElementMatcher<? super MethodDescription> getMatcher() {
            return isDeclaredBy(getTypeMatcher()).and(named("execute")).and(takesArguments(Runnable.class));
        }

        @Override
        public ElementMatcher<? super TypeDescription> getTypeMatcher() {
            return named(POOL);
        }
    }

    public static class PoolExecutionAdvice {
        @Advice.OnMethodEnter(suppress = Throwable.class)
        public static Runnable before(
                @Advice.FieldValue("threadPoolExecutor") ThreadPoolExecutor pool, @Advice.Argument(0) Runnable task) {
            return Decorators.capture(pool, task);
        }

        @Advice.OnMethodExit(onThrowable = Throwable.class, suppress = Throwable.class)
        public static void after(@Advice.Enter Runnable restore) {
            if (restore != null) {
                restore.run();
            }
        }
    }

    public static class PoolDispatch implements Wrapper {
        @Override
        public String getName() {
            return PoolDispatchAdvice.class.getName();
        }

        @Override
        public ElementMatcher<? super MethodDescription> getMatcher() {
            return isDeclaredBy(ThreadPoolExecutor.class).and(named("execute")).and(takesArguments(Runnable.class));
        }

        @Override
        public ElementMatcher<? super TypeDescription> getTypeMatcher() {
            // Spring 5 can use a plain ThreadPoolExecutor. Retransform the JDK class to see the
            // final command after Spring's decorator, if any, has run.
            return is(ThreadPoolExecutor.class);
        }
    }

    public static class PoolDispatchAdvice {
        @Advice.OnMethodEnter(suppress = Throwable.class)
        public static void before(
                @Advice.This ThreadPoolExecutor pool, @Advice.Argument(value = 0, readOnly = false) Runnable task) {
            task = ZenExecutorContextBridge.poolCommand(pool, task);
        }
    }

    public static class PoolRemoval implements Wrapper {
        @Override
        public String getName() {
            return PoolRemovalAdvice.class.getName();
        }

        @Override
        public ElementMatcher<? super MethodDescription> getMatcher() {
            return isDeclaredBy(ThreadPoolExecutor.class).and(named("remove")).and(takesArguments(Runnable.class));
        }

        @Override
        public ElementMatcher<? super TypeDescription> getTypeMatcher() {
            return is(ThreadPoolExecutor.class);
        }
    }

    public static class PoolRemovalAdvice {
        @Advice.OnMethodExit(suppress = Throwable.class)
        public static void after(
                @Advice.This ThreadPoolExecutor pool,
                @Advice.Argument(0) Runnable task,
                @Advice.Return(readOnly = false) boolean removed) {
            if (!removed) {
                removed = ZenExecutorContextBridge.remove(pool, task);
            }
        }
    }

    public static class Decorators {
        private static final String TASK_DECORATOR = "org.springframework.core.task.TaskDecorator";
        // Carry the snapshot through synchronous dispatch without replacing the command before Spring can decorate it.
        // For hidden pools, it also lets us check the queue before wrapping a comparable command.
        private static final ThreadLocal<Submission> poolSubmission = new ThreadLocal<>();

        public static Runnable poolCommand(ThreadPoolExecutor pool, Runnable task) {
            Submission submission = poolSubmission.get();
            if (submission != null && submission.task() == task && submission.snapshot() != null) {
                boolean matchingPool = submission.pool() == pool;
                boolean compatibleHiddenPool = submission.pool() == null && acceptsWrappedCommands(pool);
                if (matchingPool || compatibleHiddenPool) {
                    task = TaskContext.scope(task, submission.original(), submission.snapshot());
                }
            }
            TaskContext.rememberWrappedCommand(pool, task);
            return task;
        }

        public static boolean capturesOnSubmit(Class<?> type) {
            // Only skip the @Async snapshot for known implementations. Subclasses may override dispatch.
            String name = type.getName();
            return name.equals(SIMPLE)
                    || name.equals(ADAPTER)
                    || name.equals("org.springframework.scheduling.concurrent.ThreadPoolTaskScheduler")
                    || name.equals("org.springframework.scheduling.concurrent.ConcurrentTaskExecutor");
        }

        public static Runnable capture(ThreadPoolExecutor pool, Runnable task) {
            Submission previous = poolSubmission.get();
            SpringRequestSnapshot snapshot =
                    TaskContext.canWrap(task) && acceptsWrappedCommands(pool) ? SpringRequestSnapshot.capture() : null;
            if (snapshot == null && previous == null) {
                return null;
            }
            poolSubmission.set(new Submission(pool, task, task, snapshot));
            return restoreSubmission(previous);
        }

        public static Runnable captureAdapterCommand(Runnable task) {
            SpringRequestSnapshot snapshot = TaskContext.canWrap(task) ? SpringRequestSnapshot.capture() : null;
            if (snapshot == null) {
                return null;
            }
            Runnable restore = restoreSubmissionOnExit();
            poolSubmission.set(new Submission(null, task, task, snapshot));
            return restore;
        }

        public static Runnable restoreSubmissionOnExit() {
            return restoreSubmission(poolSubmission.get());
        }

        private static Runnable restoreSubmission(Submission previous) {
            return () -> {
                if (previous == null) {
                    poolSubmission.remove();
                } else {
                    poolSubmission.set(previous);
                }
            };
        }

        public static boolean acceptsWrappedCommands(ThreadPoolExecutor pool) {
            if (pool == null) {
                return false;
            }
            // Use exact classes: even a FIFO subclass can override offer() and require a specific task type.
            // Skipping Zen's wrapping on custom queues preserves their insertion behavior at the cost of
            // request-context propagation through this execution path.
            Class<?> queueType = pool.getQueue().getClass();
            return queueType == LinkedBlockingQueue.class
                    || queueType == LinkedBlockingDeque.class
                    || queueType == LinkedTransferQueue.class
                    || queueType == SynchronousQueue.class
                    || queueType == ArrayBlockingQueue.class;
        }

        public static Object forPool(ClassLoader loader, Object delegate) throws ReflectiveOperationException {
            if (delegate != null
                    && Proxy.isProxyClass(delegate.getClass())
                    && Proxy.getInvocationHandler(delegate) instanceof PoolTaskDecorator) {
                return delegate;
            }
            Class<?> type = Class.forName(TASK_DECORATOR, false, loader);
            return Proxy.newProxyInstance(
                    type.getClassLoader(), new Class<?>[] {type}, new PoolTaskDecorator(delegate));
        }

        public static Object forExecution(Class<?> adapterType, Object delegate, Runnable task, boolean queueHidden)
                throws ReflectiveOperationException {
            SpringRequestSnapshot snapshot = TaskContext.canWrap(task) ? SpringRequestSnapshot.capture() : null;
            if (snapshot == null) {
                return delegate;
            }
            return adapterProxy.get(adapterType).newInstance((InvocationHandler) (proxy, method, args) -> {
                if (method.getDeclaringClass() == Object.class) {
                    return objectMethod(proxy, method, args);
                }
                return decorate(delegate, method, (Runnable) args[0], snapshot, queueHidden);
            });
        }

        private static final ClassValue<Constructor<?>> adapterProxy = new ClassValue<>() {
            @Override
            @SuppressWarnings("deprecation")
            protected Constructor<?> computeValue(Class<?> adapterType) {
                try {
                    ClassLoader loader = adapterType.getClassLoader();
                    Class<?> type = Class.forName(TASK_DECORATOR, false, loader);
                    return Proxy.getProxyClass(loader, type).getConstructor(InvocationHandler.class);
                } catch (ReflectiveOperationException failure) {
                    throw new IllegalStateException(failure);
                }
            }
        };

        private record PoolTaskDecorator(Object delegate) implements InvocationHandler {
            @Override
            public Object invoke(Object proxy, Method method, Object[] args) throws Throwable {
                if (method.getDeclaringClass() == Object.class) {
                    return objectMethod(proxy, method, args);
                }
                Runnable original = (Runnable) args[0];
                Submission submission = poolSubmission.get();
                SpringRequestSnapshot snapshot =
                        submission != null && submission.pool() != null && submission.task() == original
                                ? submission.snapshot()
                                : null;
                return decorate(delegate, method, original, snapshot, false);
            }
        }

        private static Runnable decorate(
                Object delegate, Method method, Runnable original, SpringRequestSnapshot snapshot, boolean queueHidden)
                throws Throwable {
            Runnable decorated;
            try {
                decorated = delegate == null ? original : (Runnable) method.invoke(delegate, original);
            } catch (InvocationTargetException failure) {
                throw failure.getCause();
            }
            if (snapshot == null || decorated == null) {
                return decorated;
            }
            // Defer wrapping a comparable command until the pool's actual queue is visible. A delegate that
            // replaces the command or never reaches ThreadPoolExecutor keeps the command unwrapped.
            // A hidden custom comparator for non-comparable commands remains undetectable here.
            if (queueHidden && decorated instanceof Comparable<?>) {
                poolSubmission.set(new Submission(null, decorated, original, snapshot));
                return decorated;
            }
            // Let Spring write the actual queued command -> original mapping itself.
            return TaskContext.scope(decorated, original, snapshot);
        }

        private static Object objectMethod(Object proxy, Method method, Object[] args) {
            return switch (method.getName()) {
                case "equals" -> proxy == args[0];
                case "hashCode" -> System.identityHashCode(proxy);
                default -> "Zen Spring TaskDecorator";
            };
        }

        private record Submission(
                ThreadPoolExecutor pool, Runnable task, Runnable original, SpringRequestSnapshot snapshot) {}
    }
}
