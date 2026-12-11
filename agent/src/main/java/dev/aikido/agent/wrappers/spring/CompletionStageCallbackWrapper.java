package dev.aikido.agent.wrappers.spring;

import static net.bytebuddy.implementation.bytecode.assign.Assigner.Typing.DYNAMIC;
import static net.bytebuddy.matcher.ElementMatchers.is;
import static net.bytebuddy.matcher.ElementMatchers.isDeclaredBy;
import static net.bytebuddy.matcher.ElementMatchers.isPublic;
import static net.bytebuddy.matcher.ElementMatchers.isStatic;
import static net.bytebuddy.matcher.ElementMatchers.namedOneOf;
import static net.bytebuddy.matcher.ElementMatchers.not;
import static net.bytebuddy.matcher.ElementMatchers.takesArgument;

import dev.aikido.agent.wrappers.Wrapper;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionStage;
import java.util.concurrent.ZenExecutorContextBridge;
import net.bytebuddy.asm.Advice;
import net.bytebuddy.description.method.MethodDescription;
import net.bytebuddy.description.type.TypeDescription;
import net.bytebuddy.matcher.ElementMatcher;

/**
 * Scopes CompletableFuture dependent-stage callbacks to the request that registers them, so sinks in
 * thenApplyAsync and similar stages see the same request as the code that composed the chain.
 */
public final class CompletionStageCallbackWrapper {
    private CompletionStageCallbackWrapper() {}

    private static ElementMatcher.Junction<MethodDescription> stageMethods(String... names) {
        return isDeclaredBy(CompletableFuture.class)
                .and(isPublic())
                .and(not(isStatic()))
                .and(namedOneOf(names));
    }

    public static class FirstArgument implements Wrapper {
        @Override
        public String getName() {
            return FirstArgumentAdvice.class.getName();
        }

        @Override
        public ElementMatcher<? super MethodDescription> getMatcher() {
            return stageMethods(
                    "thenApply",
                    "thenApplyAsync",
                    "thenAccept",
                    "thenAcceptAsync",
                    "thenRun",
                    "thenRunAsync",
                    "thenCompose",
                    "thenComposeAsync",
                    "handle",
                    "handleAsync",
                    "whenComplete",
                    "whenCompleteAsync",
                    "exceptionally",
                    "exceptionallyAsync",
                    "exceptionallyCompose",
                    "exceptionallyComposeAsync");
        }

        @Override
        public ElementMatcher<? super TypeDescription> getTypeMatcher() {
            return is(CompletableFuture.class);
        }
    }

    public static class SecondArgument implements Wrapper {
        @Override
        public String getName() {
            return SecondArgumentAdvice.class.getName();
        }

        @Override
        public ElementMatcher<? super MethodDescription> getMatcher() {
            return stageMethods(
                            "thenCombine",
                            "thenCombineAsync",
                            "thenAcceptBoth",
                            "thenAcceptBothAsync",
                            "runAfterBoth",
                            "runAfterBothAsync",
                            "applyToEither",
                            "applyToEitherAsync",
                            "acceptEither",
                            "acceptEitherAsync",
                            "runAfterEither",
                            "runAfterEitherAsync")
                    .and(takesArgument(0, CompletionStage.class));
        }

        @Override
        public ElementMatcher<? super TypeDescription> getTypeMatcher() {
            return is(CompletableFuture.class);
        }
    }

    public static class FirstArgumentAdvice {
        @Advice.OnMethodEnter(suppress = Throwable.class)
        public static Object before(
                @Advice.Origin("#d") String descriptor,
                @Advice.Argument(value = 0, readOnly = false, typing = DYNAMIC) Object callback) {
            callback = ZenExecutorContextBridge.stageCallback(callback, descriptor);
            return callback;
        }

        @Advice.OnMethodExit(onThrowable = Throwable.class, suppress = Throwable.class)
        public static void after(@Advice.Enter Object callback, @Advice.Return(typing = DYNAMIC) Object dependent) {
            ZenExecutorContextBridge.stageRegistered(callback, dependent);
        }
    }

    public static class SecondArgumentAdvice {
        @Advice.OnMethodEnter(suppress = Throwable.class)
        public static Object before(
                @Advice.Origin("#d") String descriptor,
                @Advice.Argument(value = 1, readOnly = false, typing = DYNAMIC) Object callback) {
            callback = ZenExecutorContextBridge.stageCallback(callback, descriptor);
            return callback;
        }

        @Advice.OnMethodExit(onThrowable = Throwable.class, suppress = Throwable.class)
        public static void after(@Advice.Enter Object callback, @Advice.Return(typing = DYNAMIC) Object dependent) {
            ZenExecutorContextBridge.stageRegistered(callback, dependent);
        }
    }
}
