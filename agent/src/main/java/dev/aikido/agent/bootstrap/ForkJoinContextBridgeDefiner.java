package dev.aikido.agent.bootstrap;

import java.lang.invoke.MethodHandles;
import java.lang.invoke.MethodType;
import java.util.concurrent.ForkJoinTask;
import java.util.function.BiConsumer;
import java.util.function.BiFunction;
import java.util.function.Consumer;
import java.util.function.Function;

/** Defined in an isolated loader so the package opening is not shared with application code. */
public final class ForkJoinContextBridgeDefiner {
    private ForkJoinContextBridgeDefiner() {}

    public static void defineAndInitialize(
            byte[] bytes,
            Function<ForkJoinTask<?>, Runnable> capture,
            Function<ForkJoinTask<?>, Runnable> open,
            Consumer<ForkJoinTask<?>> discard)
            throws Throwable {
        var lookup = MethodHandles.privateLookupIn(ForkJoinTask.class, MethodHandles.lookup());
        Class<?> bridge = lookup.defineClass(bytes);
        var signature = MethodType.methodType(void.class, Function.class, Function.class, Consumer.class);
        lookup.findStatic(bridge, "initialize", signature).invokeExact(capture, open, discard);
    }

    public static void defineExecutorBridge(
            byte[] bytes,
            BiFunction<?, ?, ?> wrap,
            BiFunction<?, ?, ?> command,
            BiFunction<?, ?, ?> remove,
            BiFunction<?, ?, ?> stageCallback,
            BiConsumer<?, ?> stageRegistered)
            throws Throwable {
        var lookup = MethodHandles.privateLookupIn(ForkJoinTask.class, MethodHandles.lookup());
        Class<?> bridge = lookup.defineClass(bytes);
        var signature = MethodType.methodType(
                void.class, BiFunction.class, BiFunction.class, BiFunction.class, BiFunction.class, BiConsumer.class);
        lookup.findStatic(bridge, "initialize", signature)
                .invokeExact(wrap, command, remove, stageCallback, stageRegistered);
    }
}
