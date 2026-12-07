package java.util.concurrent;

import java.util.function.Consumer;
import java.util.function.Function;

/** Defined in java.base at agent startup. Callback types must be visible to the bootstrap loader. */
public final class ZenForkJoinContextBridge {
    private static volatile Function<ForkJoinTask<?>, Runnable> capture;
    private static volatile Function<ForkJoinTask<?>, Runnable> open;
    private static volatile Consumer<ForkJoinTask<?>> discard;

    private ZenForkJoinContextBridge() {}

    static void initialize(
            Function<ForkJoinTask<?>, Runnable> captureTask,
            Function<ForkJoinTask<?>, Runnable> openTask,
            Consumer<ForkJoinTask<?>> discardTask) {
        capture = captureTask;
        open = openTask;
        discard = discardTask;
    }

    public static Runnable capture(ForkJoinTask<?> task) {
        return capture.apply(task);
    }

    public static Runnable open(ForkJoinTask<?> task) {
        return open.apply(task);
    }

    public static void discard(ForkJoinTask<?> task) {
        discard.accept(task);
    }
}
