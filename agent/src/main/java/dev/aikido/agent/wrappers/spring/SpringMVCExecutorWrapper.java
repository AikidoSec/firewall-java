package dev.aikido.agent.wrappers.spring;

import static net.bytebuddy.implementation.bytecode.assign.Assigner.Typing.DYNAMIC;
import static net.bytebuddy.matcher.ElementMatchers.is;
import static net.bytebuddy.matcher.ElementMatchers.isConstructor;
import static net.bytebuddy.matcher.ElementMatchers.isDeclaredBy;
import static net.bytebuddy.matcher.ElementMatchers.named;
import static net.bytebuddy.matcher.ElementMatchers.namedOneOf;
import static net.bytebuddy.matcher.ElementMatchers.takesArgument;
import static net.bytebuddy.matcher.ElementMatchers.takesArguments;

import dev.aikido.agent.wrappers.Wrapper;
import dev.aikido.agent_api.context.Context;
import dev.aikido.agent_api.context.SpringMVCContextObject;
import java.util.concurrent.AbstractExecutorService;
import java.util.concurrent.Callable;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.function.Supplier;
import net.bytebuddy.asm.Advice;
import net.bytebuddy.description.method.MethodDescription;
import net.bytebuddy.description.type.TypeDescription;
import net.bytebuddy.matcher.ElementMatcher;

public class SpringMVCExecutorWrapper implements Wrapper {
    private static final String SCHEDULED_TASK = "java.util.concurrent.ScheduledThreadPoolExecutor$ScheduledFutureTask";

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

    public static class ScheduledTaskAdvice {
        @Advice.OnMethodEnter(suppress = Throwable.class)
        public static void before(
                @Advice.Origin("#d") String descriptor,
                @Advice.Argument(value = 1, readOnly = false, typing = DYNAMIC) Object task)
                throws Exception {
            // The synthetic enclosing-instance argument precedes the computation. Leave decorateTask's
            // argument and the JDK's queued RunnableScheduledFuture alone.
            if (task == null) {
                return;
            }
            Class<?> bridge = Class.forName(
                    "dev.aikido.agent.wrappers.spring.SpringMVCExecutorWrapper$TaskContext",
                    false,
                    ClassLoader.getSystemClassLoader());
            task = bridge.getMethod("wrap", Object.class, String.class)
                    .invoke(null, task, "(" + descriptor.substring(descriptor.indexOf(';') + 1));
        }
    }

    public static class ScheduledTasks implements Wrapper {
        @Override
        public String getName() {
            return ScheduledTaskAdvice.class.getName();
        }

        @Override
        public ElementMatcher<? super MethodDescription> getMatcher() {
            // One-shot tasks only: periodic work must not retain a request across runs.
            return isDeclaredBy(named(SCHEDULED_TASK))
                    .and(isConstructor())
                    .and(takesArguments(5)
                            .and(takesArgument(1, Runnable.class))
                            .or(takesArguments(4).and(takesArgument(1, Callable.class))));
        }

        @Override
        public ElementMatcher<? super TypeDescription> getTypeMatcher() {
            return named(SCHEDULED_TASK);
        }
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
            Class<?> bridge = Class.forName(
                    "dev.aikido.agent.wrappers.spring.SpringMVCExecutorWrapper$TaskContext",
                    false,
                    ClassLoader.getSystemClassLoader());
            task = bridge.getMethod("wrap", Object.class, String.class).invoke(null, task, descriptor);
        }
    }

    public static class TaskContext {
        public static Object wrap(Object task, String descriptor) {
            if (isCompletableFutureRoot(task)) {
                return task;
            }
            ContextSnapshot snapshot = ContextSnapshot.capture();
            if (snapshot == null) {
                return task;
            }

            // Decorate the user computation before the JDK creates its FutureTask or AsyncSupply.
            // Queue identity, cancellation, and completion callbacks stay under JDK control.
            // A task can implement more than one of these interfaces; respect the submitted overload.
            if (descriptor.startsWith("(Ljava/util/concurrent/Callable;")) {
                Callable<?> callable = (Callable<?>) task;
                return (Callable<Object>) () -> {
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
                return (Supplier<Object>) () -> {
                    Runnable restore = snapshot.open();
                    try {
                        return supplier.get();
                    } finally {
                        restore.run();
                    }
                };
            }
            Runnable runnable = (Runnable) task;
            return (Runnable) () -> {
                Runnable restore = snapshot.open();
                try {
                    runnable.run();
                } finally {
                    restore.run();
                }
            };
        }
    }

    static boolean isCompletableFutureRoot(Object task) {
        // These carriers already scope their user computation at supplyAsync/runAsync.
        String name = task.getClass().getName();
        return name.equals("java.util.concurrent.CompletableFuture$AsyncSupply")
                || name.equals("java.util.concurrent.CompletableFuture$AsyncRun");
    }

    record ContextSnapshot(SpringMVCContextObject context, boolean bypassed) {
        static ContextSnapshot capture() {
            if (Context.isBypassed()) {
                return new ContextSnapshot(null, true);
            }
            return Context.get() instanceof SpringMVCContextObject context
                    ? new ContextSnapshot(context.copyForAsyncTask(), false)
                    : null;
        }

        Runnable open() {
            return Context.openAsyncScope(context, bypassed);
        }
    }
}
