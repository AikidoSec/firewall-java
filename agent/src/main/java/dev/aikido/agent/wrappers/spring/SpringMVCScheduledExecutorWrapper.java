package dev.aikido.agent.wrappers.spring;

import static dev.aikido.agent.wrappers.spring.SpringMVCExecutorWrapper.TASK_CONTEXT_BRIDGE;
import static net.bytebuddy.implementation.bytecode.assign.Assigner.Typing.DYNAMIC;
import static net.bytebuddy.matcher.ElementMatchers.isConstructor;
import static net.bytebuddy.matcher.ElementMatchers.isDeclaredBy;
import static net.bytebuddy.matcher.ElementMatchers.named;
import static net.bytebuddy.matcher.ElementMatchers.takesArgument;
import static net.bytebuddy.matcher.ElementMatchers.takesArguments;

import dev.aikido.agent.wrappers.Wrapper;
import java.util.concurrent.Callable;
import net.bytebuddy.asm.Advice;
import net.bytebuddy.description.method.MethodDescription;
import net.bytebuddy.description.type.TypeDescription;
import net.bytebuddy.matcher.ElementMatcher;

public class SpringMVCScheduledExecutorWrapper implements Wrapper {
    private static final String SCHEDULED_TASK = "java.util.concurrent.ScheduledThreadPoolExecutor$ScheduledFutureTask";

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
            Class<?> bridge = Class.forName(TASK_CONTEXT_BRIDGE, false, ClassLoader.getSystemClassLoader());
            task = bridge.getMethod("wrap", Object.class, String.class)
                    .invoke(null, task, "(" + descriptor.substring(descriptor.indexOf(';') + 1));
        }
    }
}
