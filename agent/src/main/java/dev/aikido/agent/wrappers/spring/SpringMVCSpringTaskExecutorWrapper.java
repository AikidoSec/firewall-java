package dev.aikido.agent.wrappers.spring;

import static dev.aikido.agent.wrappers.spring.SpringMVCExecutorWrapper.TASK_CONTEXT_BRIDGE;
import static net.bytebuddy.implementation.bytecode.assign.Assigner.Typing.DYNAMIC;
import static net.bytebuddy.matcher.ElementMatchers.is;
import static net.bytebuddy.matcher.ElementMatchers.isDeclaredBy;
import static net.bytebuddy.matcher.ElementMatchers.named;
import static net.bytebuddy.matcher.ElementMatchers.namedOneOf;
import static net.bytebuddy.matcher.ElementMatchers.takesArguments;

import dev.aikido.agent.wrappers.Wrapper;
import dev.aikido.agent.wrappers.spring.SpringMVCExecutorWrapper.TaskContext;
import java.lang.reflect.InvocationHandler;
import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Method;
import java.lang.reflect.Proxy;
import java.util.concurrent.Callable;
import java.util.concurrent.Executor;
import java.util.concurrent.ThreadPoolExecutor;
import net.bytebuddy.asm.Advice;
import net.bytebuddy.description.method.MethodDescription;
import net.bytebuddy.description.type.TypeDescription;
import net.bytebuddy.matcher.ElementMatcher;

public final class SpringMVCSpringTaskExecutorWrapper {
    private static final String SIMPLE = "org.springframework.core.task.SimpleAsyncTaskExecutor";
    private static final String POOL = "org.springframework.scheduling.concurrent.ThreadPoolTaskExecutor";
    private static final String SCHEDULER = "org.springframework.scheduling.concurrent.ThreadPoolTaskScheduler";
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
            // goes through ScheduledFutureTask. ListenableFutureTask is created by Spring itself.
            return isDeclaredBy(getTypeMatcher())
                    .and(named("submitListenable").and(takesArguments(1)))
                    .or(isDeclaredBy(namedOneOf(SIMPLE, ADAPTER))
                            .and(named("submit"))
                            .and(takesArguments(1)))
                    .or(isDeclaredBy(named(ASYNC_ASPECT)).and(named("doSubmit")).and(takesArguments(3)))
                    // Spring 6 submitCompletable(Callable) uses FutureUtils and completeAsync, not supplyAsync.
                    .or(isDeclaredBy(named(FUTURE_UTILS))
                            .and(named("callAsync"))
                            .and(takesArguments(Callable.class, Executor.class)));
        }

        @Override
        public ElementMatcher<? super TypeDescription> getTypeMatcher() {
            return namedOneOf(SIMPLE, POOL, SCHEDULER, ADAPTER, ASYNC_ASPECT, FUTURE_UTILS);
        }
    }

    public static class ComputationAdvice {
        @Advice.OnMethodEnter(suppress = Throwable.class)
        public static void before(
                @Advice.Origin("#d") String descriptor,
                @Advice.Argument(value = 0, readOnly = false, typing = DYNAMIC) Object task) {
            task = TaskContext.wrap(task, descriptor);
        }
    }

    public static class SimpleExecution implements Wrapper {
        @Override
        public String getName() {
            return SimpleExecutionAdvice.class.getName();
        }

        @Override
        public ElementMatcher<? super MethodDescription> getMatcher() {
            // submit already scopes the computation; this also picks up plain execute, after
            // decoration and after Spring has decided whether it needs to throttle the caller.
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

    public static class AdapterExecutionAdvice {
        @Advice.OnMethodEnter(suppress = Throwable.class)
        public static void before(
                @Advice.Origin Class<?> adapterType,
                @Advice.Argument(value = 1, readOnly = false, typing = DYNAMIC) Object decorator,
                @Advice.Argument(2) Runnable task)
                throws ReflectiveOperationException {
            decorator = Decorators.forExecution(adapterType.getClassLoader(), decorator, task);
        }
    }

    public static class PoolDecorator implements Wrapper {
        @Override
        public String getName() {
            return PoolDecoratorAdvice.class.getName();
        }

        @Override
        public ElementMatcher<? super MethodDescription> getMatcher() {
            return isDeclaredBy(getTypeMatcher())
                    .and(named("initializeExecutor")
                            .and(takesArguments(2))
                            .or(named("setTaskDecorator").and(takesArguments(1))));
        }

        @Override
        public ElementMatcher<? super TypeDescription> getTypeMatcher() {
            return named(POOL);
        }
    }

    public static class PoolDecoratorAdvice {
        @Advice.OnMethodEnter(suppress = Throwable.class)
        public static void initialize(
                @Advice.Origin("#m") String method,
                @Advice.Origin Class<?> poolType,
                @Advice.FieldValue(value = "taskDecorator", readOnly = false, typing = DYNAMIC) Object decorator)
                throws ReflectiveOperationException {
            if (method.equals("initializeExecutor")) {
                decorator = Decorators.forPool(poolType.getClassLoader(), decorator);
            }
        }

        @Advice.OnMethodExit(suppress = Throwable.class)
        public static void afterSetter(
                @Advice.Origin("#m") String method,
                @Advice.Origin Class<?> poolType,
                @Advice.FieldValue(value = "taskDecorator", readOnly = false, typing = DYNAMIC) Object decorator)
                throws ReflectiveOperationException {
            if (method.equals("setTaskDecorator")) {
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
        public static Runnable before(@Advice.Argument(0) Runnable task) {
            return Decorators.capture(task);
        }

        @Advice.OnMethodExit(onThrowable = Throwable.class, suppress = Throwable.class)
        public static void after(@Advice.Enter Runnable restore) {
            if (restore != null) {
                restore.run();
            }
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
        @Advice.OnMethodEnter(suppress = Throwable.class)
        public static void before(
                @Advice.This ThreadPoolExecutor pool, @Advice.Argument(value = 0, readOnly = false) Runnable task)
                throws ReflectiveOperationException {
            if (pool.getClass()
                    .getName()
                    .startsWith("org.springframework.scheduling.concurrent.ThreadPoolTaskExecutor$")) {
                Class<?> bridge = Class.forName(TASK_CONTEXT_BRIDGE, false, ClassLoader.getSystemClassLoader());
                task = (Runnable) bridge.getMethod("queuedCommand", ThreadPoolExecutor.class, Runnable.class)
                        .invoke(null, pool, task);
            }
        }
    }

    public static class Decorators {
        private static final String TASK_DECORATOR = "org.springframework.core.task.TaskDecorator";
        private static final ThreadLocal<Submission> poolSubmission = new ThreadLocal<>();

        public static Runnable capture(Runnable task) {
            Submission previous = poolSubmission.get();
            SpringMVCContextSnapshot snapshot = TaskContext.canWrap(task) ? SpringMVCContextSnapshot.capture() : null;
            if (snapshot == null && previous == null) {
                return null;
            }
            poolSubmission.set(new Submission(task, snapshot));
            return () -> {
                if (previous == null) {
                    poolSubmission.remove();
                } else {
                    poolSubmission.set(previous);
                }
            };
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

        public static Object forExecution(ClassLoader loader, Object delegate, Runnable task)
                throws ReflectiveOperationException {
            SpringMVCContextSnapshot snapshot = TaskContext.canWrap(task) ? SpringMVCContextSnapshot.capture() : null;
            if (snapshot == null) {
                return delegate;
            }
            Class<?> type = Class.forName(TASK_DECORATOR, false, loader);
            return Proxy.newProxyInstance(type.getClassLoader(), new Class<?>[] {type}, (proxy, method, args) -> {
                if (method.getDeclaringClass() == Object.class) {
                    return objectMethod(proxy, method, args);
                }
                return decorate(delegate, method, (Runnable) args[0], snapshot);
            });
        }

        private record PoolTaskDecorator(Object delegate) implements InvocationHandler {
            @Override
            public Object invoke(Object proxy, Method method, Object[] args) throws Throwable {
                if (method.getDeclaringClass() == Object.class) {
                    return objectMethod(proxy, method, args);
                }
                Runnable original = (Runnable) args[0];
                Submission submission = poolSubmission.get();
                SpringMVCContextSnapshot snapshot =
                        submission != null && submission.task() == original ? submission.snapshot() : null;
                return decorate(delegate, method, original, snapshot);
            }
        }

        private static Runnable decorate(
                Object delegate, Method method, Runnable original, SpringMVCContextSnapshot snapshot) throws Throwable {
            Runnable decorated;
            try {
                decorated = delegate == null ? original : (Runnable) method.invoke(delegate, original);
            } catch (InvocationTargetException failure) {
                throw failure.getCause();
            }
            // Let Spring write the actual queued command -> original mapping itself.
            return snapshot == null || decorated == null ? decorated : TaskContext.scope(decorated, original, snapshot);
        }

        private static Object objectMethod(Object proxy, Method method, Object[] args) {
            return switch (method.getName()) {
                case "equals" -> proxy == args[0];
                case "hashCode" -> System.identityHashCode(proxy);
                default -> "Zen Spring TaskDecorator";
            };
        }

        private record Submission(Runnable task, SpringMVCContextSnapshot snapshot) {}
    }
}
