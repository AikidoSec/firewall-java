package dev.aikido.agent.wrappers.spring;

import static net.bytebuddy.implementation.bytecode.assign.Assigner.Typing.DYNAMIC;
import static net.bytebuddy.matcher.ElementMatchers.isDeclaredBy;
import static net.bytebuddy.matcher.ElementMatchers.named;
import static net.bytebuddy.matcher.ElementMatchers.namedOneOf;
import static net.bytebuddy.matcher.ElementMatchers.takesArgument;
import static net.bytebuddy.matcher.ElementMatchers.takesArguments;

import dev.aikido.agent.wrappers.Wrapper;
import net.bytebuddy.asm.Advice;
import net.bytebuddy.description.method.MethodDescription;
import net.bytebuddy.description.type.TypeDescription;
import net.bytebuddy.matcher.ElementMatcher;
import reactor.core.publisher.Mono;

/** Scope signals at source and fan-out boundaries that can bypass the assembly hook. */
public final class ReactorSourceWrapper implements Wrapper {
    static final String MONO_CALLABLE = "reactor.core.publisher.MonoCallable";

    @Override
    public String getName() {
        return SourceAdvice.class.getName();
    }

    @Override
    public ElementMatcher<? super MethodDescription> getMatcher() {
        return isDeclaredBy(getTypeMatcher())
                .and(namedOneOf("subscribe", "subscribeOrReturn"))
                .and(takesArguments(1))
                .and(takesArgument(0, named("reactor.core.CoreSubscriber")));
    }

    @Override
    public ElementMatcher<? super TypeDescription> getTypeMatcher() {
        return namedOneOf(
                MONO_CALLABLE,
                "reactor.core.publisher.MonoCompletionStage",
                "reactor.core.publisher.MonoCreate",
                "reactor.core.publisher.FluxCreate", // Both Flux.create() and Flux.push().
                "reactor.core.publisher.SinkEmptyMulticast",
                "reactor.core.publisher.SinkOneMulticast",
                "reactor.core.publisher.SinkManyBestEffort",
                "reactor.core.publisher.SinkManyEmitterProcessor",
                "reactor.core.publisher.SinkManyReplayProcessor",
                "reactor.core.publisher.SinkManyUnicast",
                "reactor.core.publisher.SinkManyUnicastNoBackpressure",
                "reactor.core.publisher.FluxSource",
                "reactor.core.publisher.FluxSourceFuseable",
                "reactor.core.publisher.MonoFromPublisher",
                "reactor.core.publisher.MonoSource",
                "reactor.core.publisher.MonoSourceFuseable",
                // Fan-out can deliver to several requests on one thread. Scope each subscriber
                // separately so a waiter cannot inherit the request that connected the source.
                "reactor.core.publisher.NextProcessor", // Mono.share() bypasses the assembly hook.
                "reactor.core.publisher.EmitterProcessor",
                "reactor.core.publisher.ReplayProcessor",
                "reactor.core.publisher.DirectProcessor",
                "reactor.core.publisher.UnicastProcessor",
                "reactor.core.publisher.MonoCacheTime",
                "reactor.core.publisher.MonoCacheInvalidateIf",
                "reactor.core.publisher.MonoCacheInvalidateWhen",
                "reactor.core.publisher.FluxReplay",
                "reactor.core.publisher.FluxPublish",
                "reactor.core.publisher.MonoPublishMulticast$MonoPublishMulticaster",
                "reactor.core.publisher.FluxPublishMulticast$FluxPublishMulticaster",
                "reactor.netty.channel.FluxReceive");
    }

    public static class SourceAdvice {
        @Advice.OnMethodEnter(suppress = Throwable.class)
        public static void onEnter(@Advice.Argument(value = 0, readOnly = false, typing = DYNAMIC) Object subscriber) {
            subscriber = ReactorContextBridge.scopeSourceSubscriber(Mono.class, subscriber);
        }
    }

    /** Scope the native subscribeOn callable even on schedulers that don't use Reactor's schedule hook. */
    public static final class ScheduledCallable implements Wrapper {
        @Override
        public String getName() {
            return ScheduledCallableAdvice.class.getName();
        }

        @Override
        public ElementMatcher<? super MethodDescription> getMatcher() {
            return isDeclaredBy(getTypeMatcher())
                    .and(namedOneOf("run", "emitValue"))
                    .and(takesArguments(0));
        }

        @Override
        public ElementMatcher<? super TypeDescription> getTypeMatcher() {
            return named("reactor.core.publisher.FluxSubscribeOnCallable$CallableSubscribeOnSubscription");
        }

        public static class ScheduledCallableAdvice {
            @Advice.OnMethodEnter(suppress = Throwable.class)
            public static Runnable onEnter(@Advice.FieldValue("actual") Object subscriber) {
                return ReactorContextBridge.openSubscriberScope(Mono.class, subscriber);
            }

            @Advice.OnMethodExit(onThrowable = Throwable.class, suppress = Throwable.class)
            public static void onExit(@Advice.Enter Runnable restore) {
                if (restore != null) {
                    restore.run();
                }
            }
        }
    }
}
