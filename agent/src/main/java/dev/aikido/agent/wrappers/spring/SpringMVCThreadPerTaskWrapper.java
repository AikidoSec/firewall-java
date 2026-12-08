package dev.aikido.agent.wrappers.spring;

import static dev.aikido.agent.wrappers.spring.SpringMVCExecutorWrapper.TASK_CONTEXT_BRIDGE;
import static net.bytebuddy.implementation.bytecode.assign.Assigner.Typing.DYNAMIC;
import static net.bytebuddy.matcher.ElementMatchers.isDeclaredBy;
import static net.bytebuddy.matcher.ElementMatchers.named;
import static net.bytebuddy.matcher.ElementMatchers.namedOneOf;
import static net.bytebuddy.matcher.ElementMatchers.none;
import static net.bytebuddy.matcher.ElementMatchers.takesArguments;

import dev.aikido.agent.wrappers.Wrapper;
import java.util.concurrent.Callable;
import net.bytebuddy.asm.Advice;
import net.bytebuddy.description.method.MethodDescription;
import net.bytebuddy.description.type.TypeDescription;
import net.bytebuddy.matcher.ElementMatcher;

public class SpringMVCThreadPerTaskWrapper implements Wrapper {
    private static final String EXECUTOR = "java.util.concurrent.ThreadPerTaskExecutor";
    private static final String VIRTUAL_BUILDER = "java.lang.ThreadBuilders$VirtualThreadBuilder";

    @Override
    public String getName() {
        return TaskAdvice.class.getName();
    }

    @Override
    public ElementMatcher<? super MethodDescription> getMatcher() {
        // The Runnable submit overloads delegate to submit(Callable). execute and invokeAny use start(Runnable).
        // Builder.start delegates to unstarted; the static entry point does not.
        return isDeclaredBy(named(EXECUTOR))
                .and(named("start")
                        .and(takesArguments(Runnable.class))
                        .or(named("submit").and(takesArguments(Callable.class))))
                .or(isDeclaredBy(named(VIRTUAL_BUILDER)).and(named("unstarted")).and(takesArguments(Runnable.class)))
                .or(isDeclaredBy(Thread.class).and(named("startVirtualThread")).and(takesArguments(Runnable.class)));
    }

    @Override
    public ElementMatcher<? super TypeDescription> getTypeMatcher() {
        // Match by name; the executor and builder do not exist on Java 17.
        return Runtime.version().feature() >= 21 ? namedOneOf(EXECUTOR, VIRTUAL_BUILDER, "java.lang.Thread") : none();
    }

    public static class TaskAdvice {
        @Advice.OnMethodEnter(suppress = Throwable.class)
        public static void before(
                @Advice.Origin("#d") String descriptor,
                @Advice.Argument(value = 0, readOnly = false, typing = DYNAMIC) Object task)
                throws ReflectiveOperationException {
            // A custom pool ThreadFactory can use the virtual builder directly. Its Worker
            // runnable owns the entire pool loop, not a single submission.
            if (task == null || task.getClass().getName().equals("java.util.concurrent.ThreadPoolExecutor$Worker")) {
                return;
            }
            Class<?> bridge = Class.forName(TASK_CONTEXT_BRIDGE, false, ClassLoader.getSystemClassLoader());
            task = bridge.getMethod("wrap", Object.class, String.class).invoke(null, task, descriptor);
        }
    }
}
