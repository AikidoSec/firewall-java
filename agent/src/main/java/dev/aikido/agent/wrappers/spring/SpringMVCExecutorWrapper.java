package dev.aikido.agent.wrappers.spring;

import static net.bytebuddy.implementation.bytecode.assign.Assigner.Typing.DYNAMIC;
import static net.bytebuddy.matcher.ElementMatchers.is;
import static net.bytebuddy.matcher.ElementMatchers.isDeclaredBy;
import static net.bytebuddy.matcher.ElementMatchers.named;
import static net.bytebuddy.matcher.ElementMatchers.namedOneOf;

import dev.aikido.agent.wrappers.Wrapper;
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
        public static Object wrap(Object task, String descriptor) {
            if (isCompletableFutureRoot(task)) {
                return task;
            }
            SpringMVCContextSnapshot snapshot = SpringMVCContextSnapshot.capture();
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
}
