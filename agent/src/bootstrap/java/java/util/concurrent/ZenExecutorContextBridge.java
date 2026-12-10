package java.util.concurrent;

import java.util.function.BiFunction;

/** Defined in java.base at agent startup. Only bootstrap-visible types cross the boundary. */
public final class ZenExecutorContextBridge {
    private static volatile BiFunction<Object, String, Object> wrap;
    private static volatile BiFunction<ThreadPoolExecutor, Runnable, Runnable> poolCommand;
    private static volatile BiFunction<ThreadPoolExecutor, Runnable, Boolean> remove;

    private ZenExecutorContextBridge() {}

    static void initialize(
            BiFunction<Object, String, Object> wrapTask,
            BiFunction<ThreadPoolExecutor, Runnable, Runnable> wrapPoolCommand,
            BiFunction<ThreadPoolExecutor, Runnable, Boolean> removePoolCommand) {
        wrap = wrapTask;
        poolCommand = wrapPoolCommand;
        remove = removePoolCommand;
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
}
