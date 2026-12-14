package java.util.concurrent;

import java.lang.invoke.MethodHandle;
import java.lang.invoke.MethodHandles;
import java.lang.invoke.MethodType;
import java.util.function.BiConsumer;
import java.util.function.BiFunction;

/** Defined in java.base at agent startup. Only bootstrap-visible types cross the boundary. */
public final class ZenExecutorContextBridge {
    private static volatile BiFunction<Object, String, Object> wrap;
    private static volatile BiFunction<ThreadPoolExecutor, Runnable, Runnable> poolCommand;
    private static volatile BiFunction<ThreadPoolExecutor, Runnable, Boolean> remove;
    private static volatile BiFunction<Object, String, Object> stageCallback;
    private static volatile BiConsumer<Object, Object> stageRegistered;

    private ZenExecutorContextBridge() {}

    static void initialize(
            BiFunction<Object, String, Object> wrapTask,
            BiFunction<ThreadPoolExecutor, Runnable, Runnable> wrapPoolCommand,
            BiFunction<ThreadPoolExecutor, Runnable, Boolean> removePoolCommand,
            BiFunction<Object, String, Object> wrapStageCallback,
            BiConsumer<Object, Object> trackStageCallback) {
        wrap = wrapTask;
        poolCommand = wrapPoolCommand;
        remove = removePoolCommand;
        stageCallback = wrapStageCallback;
        stageRegistered = trackStageCallback;
    }

    public static Object wrap(Object task, String descriptor) {
        return wrap.apply(task, descriptor);
    }

    public static Runnable poolCommand(ThreadPoolExecutor pool, Runnable task) {
        return poolCommand.apply(pool, task);
    }

    public static boolean remove(ThreadPoolExecutor pool, Runnable task) {
        return remove.apply(pool, task);
    }

    public static Object stageCallback(Object callback, String descriptor) {
        return stageCallback.apply(callback, descriptor);
    }

    public static void stageRegistered(Object callback, Object dependent) {
        stageRegistered.accept(callback, dependent);
    }

    /**
     * Calls {@code onComplete} once {@code stage} is complete, including by cancellation. Uses the JDK's
     * own completion node rather than whenComplete() or isDone(), which applications can override and
     * which MinimalStage rejects. Returns false if this JDK lacks the expected internals.
     */
    public static boolean runWhenComplete(CompletableFuture<?> stage, BiConsumer<Object, Throwable> onComplete) {
        if (PUSH == null) {
            return false;
        }
        try {
            if ((Object) RESULT.invokeExact(stage) != null) {
                onComplete.accept(null, null);
                return true;
            }
            // The node's own dependent is a plain CompletableFuture that nothing else observes.
            Object node =
                    (Object) NEW_NODE.invokeExact((Executor) null, new CompletableFuture<Object>(), stage, onComplete);
            PUSH.invokeExact(stage, node);
            return true;
        } catch (Throwable failure) {
            return false;
        }
    }

    // Only this class file is defined in java.base, so these cannot live in a nested holder class.
    private static final MethodHandle RESULT;
    private static final MethodHandle NEW_NODE;
    private static final MethodHandle PUSH;

    static {
        MethodHandle result = null;
        MethodHandle newNode = null;
        MethodHandle push = null;
        try {
            var lookup = MethodHandles.lookup();
            Class<?> completion = Class.forName("java.util.concurrent.CompletableFuture$Completion");
            Class<?> whenComplete = Class.forName("java.util.concurrent.CompletableFuture$UniWhenComplete");
            MethodType nodeArguments = MethodType.methodType(
                    void.class, Executor.class, CompletableFuture.class, CompletableFuture.class, BiConsumer.class);
            result = lookup.findGetter(CompletableFuture.class, "result", Object.class)
                    .asType(MethodType.methodType(Object.class, CompletableFuture.class));
            newNode = lookup.findConstructor(whenComplete, nodeArguments)
                    .asType(nodeArguments.changeReturnType(Object.class));
            // unipush is final, so it cannot dispatch to an application override.
            push = lookup.findVirtual(CompletableFuture.class, "unipush", MethodType.methodType(void.class, completion))
                    .asType(MethodType.methodType(void.class, CompletableFuture.class, Object.class));
        } catch (ReflectiveOperationException | RuntimeException failure) {
            // Leave cleanup disabled: snapshots then live as long as the JDK keeps the callback.
            result = null;
            newNode = null;
            push = null;
        }
        RESULT = result;
        NEW_NODE = newNode;
        PUSH = push;
    }
}
