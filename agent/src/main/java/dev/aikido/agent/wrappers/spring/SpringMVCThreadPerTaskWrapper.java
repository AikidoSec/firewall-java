package dev.aikido.agent.wrappers.spring;

import static net.bytebuddy.implementation.bytecode.assign.Assigner.Typing.DYNAMIC;
import static net.bytebuddy.matcher.ElementMatchers.isDeclaredBy;
import static net.bytebuddy.matcher.ElementMatchers.named;
import static net.bytebuddy.matcher.ElementMatchers.none;
import static net.bytebuddy.matcher.ElementMatchers.takesArguments;

import dev.aikido.agent.wrappers.Wrapper;
import java.util.concurrent.Callable;
import java.util.concurrent.ZenExecutorContextBridge;
import net.bytebuddy.asm.Advice;
import net.bytebuddy.description.method.MethodDescription;
import net.bytebuddy.description.type.TypeDescription;
import net.bytebuddy.matcher.ElementMatcher;

public class SpringMVCThreadPerTaskWrapper implements Wrapper {
    private static final String EXECUTOR = "java.util.concurrent.ThreadPerTaskExecutor";

    @Override
    public String getName() {
        return TaskAdvice.class.getName();
    }

    @Override
    public ElementMatcher<? super MethodDescription> getMatcher() {
        // The Runnable submit overloads delegate to submit(Callable). execute and invokeAny use start(Runnable).
        return isDeclaredBy(named(EXECUTOR))
                .and(named("start")
                        .and(takesArguments(Runnable.class))
                        .or(named("submit").and(takesArguments(Callable.class))));
    }

    @Override
    public ElementMatcher<? super TypeDescription> getTypeMatcher() {
        return Runtime.version().feature() >= 21 ? named(EXECUTOR) : none();
    }

    public static class TaskAdvice {
        @Advice.OnMethodEnter(suppress = Throwable.class)
        public static void before(
                @Advice.Origin("#d") String descriptor,
                @Advice.Argument(value = 0, readOnly = false, typing = DYNAMIC) Object task) {
            task = ZenExecutorContextBridge.wrap(task, descriptor);
        }
    }
}
