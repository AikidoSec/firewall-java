package dev.aikido.agent.wrappers.spring;

import static net.bytebuddy.implementation.bytecode.assign.Assigner.Typing.DYNAMIC;
import static net.bytebuddy.matcher.ElementMatchers.is;
import static net.bytebuddy.matcher.ElementMatchers.isDeclaredBy;
import static net.bytebuddy.matcher.ElementMatchers.named;
import static net.bytebuddy.matcher.ElementMatchers.takesArguments;

import dev.aikido.agent.wrappers.Wrapper;
import dev.aikido.agent_api.context.Context;
import dev.aikido.agent_api.context.SpringMVCContextObject;
import java.util.concurrent.AbstractExecutorService;
import java.util.concurrent.Callable;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.Executor;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.function.Supplier;
import net.bytebuddy.asm.Advice;
import net.bytebuddy.description.method.MethodDescription;
import net.bytebuddy.description.type.TypeDescription;
import net.bytebuddy.matcher.ElementMatcher;

public class SpringMVCExecutorWrapper implements Wrapper {
    @Override
    public String getName() {
        return SubmissionAdvice.class.getName();
    }

    @Override
    public ElementMatcher<? super MethodDescription> getMatcher() {
        return isDeclaredBy(AbstractExecutorService.class)
                .and(named("submit"))
                .or(isDeclaredBy(CompletableFuture.class)
                        .and(named("supplyAsync"))
                        .and(takesArguments(Supplier.class, Executor.class)));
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
                @Advice.Argument(value = 0, readOnly = false, typing = DYNAMIC) Object task,
                @Advice.Argument(value = 1, optional = true) Object secondArgument)
                throws Exception {
            Object executor = receiver != null ? receiver : secondArgument;
            if (task == null || executor == null) {
                return;
            }
            Class<?> executorType = executor.getClass();
            String executorName = executorType.getName();
            // submit reaches the underlying pool directly. supplyAsync can see the single-thread facade.
            if (executorType != ThreadPoolExecutor.class
                    && !executorName.equals("java.util.concurrent.Executors$FinalizableDelegatedExecutorService")
                    && !executorName.equals("java.util.concurrent.Executors$AutoShutdownDelegatedExecutorService")) {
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
            boolean bypassed = Context.isBypassed();
            ContextSnapshot snapshot;
            if (bypassed) {
                snapshot = new ContextSnapshot(null, true);
            } else if (Context.get() instanceof SpringMVCContextObject context) {
                snapshot = new ContextSnapshot(context.copyForAsyncTask(), false);
            } else {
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

        private record ContextSnapshot(SpringMVCContextObject context, boolean bypassed) {
            Runnable open() {
                return Context.openAsyncScope(context, bypassed);
            }
        }
    }
}
