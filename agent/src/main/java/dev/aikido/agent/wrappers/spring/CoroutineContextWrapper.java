package dev.aikido.agent.wrappers.spring;

import static net.bytebuddy.implementation.bytecode.assign.Assigner.Typing.DYNAMIC;
import static net.bytebuddy.matcher.ElementMatchers.isConstructor;
import static net.bytebuddy.matcher.ElementMatchers.isDeclaredBy;
import static net.bytebuddy.matcher.ElementMatchers.named;
import static net.bytebuddy.matcher.ElementMatchers.returns;
import static net.bytebuddy.matcher.ElementMatchers.takesArgument;
import static net.bytebuddy.matcher.ElementMatchers.takesArguments;

import dev.aikido.agent.bootstrap.ApplicationHelperLoader;
import dev.aikido.agent.wrappers.Wrapper;
import dev.aikido.agent_api.helpers.logging.LogManager;
import java.util.function.BiFunction;
import kotlinx.coroutines.ThreadContextElement;
import net.bytebuddy.asm.Advice;
import net.bytebuddy.description.method.MethodDescription;
import net.bytebuddy.description.type.TypeDescription;
import net.bytebuddy.matcher.ElementMatcher;

public final class CoroutineContextWrapper implements Wrapper {
    private static final String COROUTINE_CONTEXT = "kotlin.coroutines.CoroutineContext";

    @Override
    public String getName() {
        return NewContextAdvice.class.getName();
    }

    @Override
    public ElementMatcher<? super MethodDescription> getMatcher() {
        // Scope overload: launch, async, produce, actor, runBlocking, mono/flux and Rx builders.
        // Context overload: withContext and flowOn's undispatched path (1.6.1+).
        return isDeclaredBy(getTypeMatcher())
                .and(named("newCoroutineContext"))
                .and(takesArguments(2))
                .and(takesArgument(1, named(COROUTINE_CONTEXT)))
                .and(returns(named(COROUTINE_CONTEXT)));
    }

    @Override
    public ElementMatcher<? super TypeDescription> getTypeMatcher() {
        return named("kotlinx.coroutines.CoroutineContextKt");
    }

    public static class NewContextAdvice {
        @Advice.OnMethodExit(suppress = Throwable.class)
        public static void onExit(@Advice.Return(readOnly = false, typing = DYNAMIC) Object context) {
            context = attach(ThreadContextElement.class, context, null);
        }
    }

    /** Flow.asFlux/asPublisher builds this coroutine directly, bypassing newCoroutineContext. */
    public static final class FlowSubscription implements Wrapper {
        @Override
        public String getName() {
            return FlowSubscriptionAdvice.class.getName();
        }

        @Override
        public ElementMatcher<? super MethodDescription> getMatcher() {
            return isDeclaredBy(getTypeMatcher())
                    .and(isConstructor())
                    .and(takesArguments(3))
                    .and(takesArgument(1, named("org.reactivestreams.Subscriber")))
                    .and(takesArgument(2, named(COROUTINE_CONTEXT)));
        }

        @Override
        public ElementMatcher<? super TypeDescription> getTypeMatcher() {
            return named("kotlinx.coroutines.reactive.FlowSubscription");
        }
    }

    public static class FlowSubscriptionAdvice {
        @Advice.OnMethodEnter(suppress = Throwable.class)
        public static void onEnter(
                @Advice.Argument(1) Object subscriber,
                @Advice.Argument(value = 2, readOnly = false, typing = DYNAMIC) Object context) {
            context = attach(ThreadContextElement.class, context, subscriber);
        }
    }

    private static final ClassValue<BiFunction<Object, Object, Object>> helpers = new ClassValue<>() {
        @Override
        @SuppressWarnings("unchecked")
        protected BiFunction<Object, Object, Object> computeValue(Class<?> elementType) {
            try {
                String name = "dev.aikido.agent.wrappers.spring.CoroutineRequestContext";
                Class<?> helper = new ApplicationHelperLoader(elementType.getClassLoader(), name).loadClass(name);
                return (BiFunction<Object, Object, Object>)
                        helper.getConstructor().newInstance();
            } catch (ReflectiveOperationException | RuntimeException | LinkageError failure) {
                LogManager.getLogger(CoroutineContextWrapper.class)
                        .warn("Could not install coroutine context propagation: %s", failure);
                return (context, subscriber) -> context;
            }
        }
    };

    public static Object attach(Class<?> elementType, Object context, Object subscriber) {
        return helpers.get(elementType).apply(context, subscriber);
    }
}
