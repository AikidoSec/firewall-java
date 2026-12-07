package dev.aikido.agent.wrappers.spring;

import static net.bytebuddy.implementation.bytecode.assign.Assigner.Typing.DYNAMIC;
import static net.bytebuddy.matcher.ElementMatchers.is;
import static net.bytebuddy.matcher.ElementMatchers.isDeclaredBy;
import static net.bytebuddy.matcher.ElementMatchers.named;
import static net.bytebuddy.matcher.ElementMatchers.namedOneOf;
import static net.bytebuddy.matcher.ElementMatchers.takesArguments;

import dev.aikido.agent.wrappers.Wrapper;
import dev.aikido.agent_api.context.Context;
import dev.aikido.agent_api.context.SpringMVCContextObject;
import java.lang.ref.ReferenceQueue;
import java.lang.ref.WeakReference;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ForkJoinPool;
import java.util.concurrent.ForkJoinTask;
import net.bytebuddy.asm.Advice;
import net.bytebuddy.description.method.MethodDescription;
import net.bytebuddy.description.type.TypeDescription;
import net.bytebuddy.matcher.ElementMatcher;

public final class SpringMVCForkJoinWrapper {
    private static final String BRIDGE = "dev.aikido.agent.wrappers.spring.SpringMVCForkJoinWrapper$TaskContexts";

    private SpringMVCForkJoinWrapper() {}

    public static class PoolSubmission implements Wrapper {
        @Override
        public String getName() {
            return SubmissionAdvice.class.getName();
        }

        @Override
        public ElementMatcher<? super MethodDescription> getMatcher() {
            // Java 17's externalSubmit handles both local and shared queues. In later JDKs,
            // poolSubmit does that work, and the public externalSubmit bypasses it.
            return isDeclaredBy(ForkJoinPool.class)
                    .and(named("externalSubmit")
                            .and(takesArguments(ForkJoinTask.class))
                            .or(named("poolSubmit").and(takesArguments(boolean.class, ForkJoinTask.class))))
                    .or(isDeclaredBy(ForkJoinTask.class).and(named("fork")).and(takesArguments(0)));
        }

        @Override
        public ElementMatcher<? super TypeDescription> getTypeMatcher() {
            return is(ForkJoinPool.class).or(is(ForkJoinTask.class));
        }
    }

    public static class SubmissionAdvice {
        @Advice.OnMethodEnter(suppress = Throwable.class)
        public static Runnable enter(
                @Advice.This Object receiver,
                @Advice.Argument(value = 0, optional = true, typing = DYNAMIC) Object first,
                @Advice.Argument(value = 1, optional = true, typing = DYNAMIC) Object second)
                throws Exception {
            // Take the snapshot before the pool acquires an external submission queue's lock.
            Object task = receiver instanceof ForkJoinTask<?> ? receiver : second != null ? second : first;
            if (!(task instanceof ForkJoinTask<?>)) {
                return null;
            }
            Class<?> bridge = Class.forName(BRIDGE, false, ClassLoader.getSystemClassLoader());
            return (Runnable) bridge.getMethod("capture", ForkJoinTask.class).invoke(null, task);
        }

        @Advice.OnMethodExit(onThrowable = Throwable.class, suppress = Throwable.class)
        public static void exit(@Advice.Enter Runnable discard, @Advice.Thrown Throwable failure) {
            if (failure != null && discard != null) {
                discard.run();
            }
        }
    }

    public static class TaskExecution implements Wrapper {
        @Override
        public String getName() {
            return ExecutionAdvice.class.getName();
        }

        @Override
        public ElementMatcher<? super MethodDescription> getMatcher() {
            // The return type changed from int to void in newer JDKs.
            return isDeclaredBy(ForkJoinTask.class).and(named("doExec")).and(takesArguments(0));
        }

        @Override
        public ElementMatcher<? super TypeDescription> getTypeMatcher() {
            return is(ForkJoinTask.class);
        }
    }

    public static class ExecutionAdvice {
        @Advice.OnMethodEnter(suppress = Throwable.class)
        public static Runnable enter(@Advice.This ForkJoinTask<?> task) throws Exception {
            Class<?> bridge = Class.forName(BRIDGE, false, ClassLoader.getSystemClassLoader());
            return (Runnable) bridge.getMethod("open", ForkJoinTask.class).invoke(null, task);
        }

        @Advice.OnMethodExit(onThrowable = Throwable.class, suppress = Throwable.class)
        public static void exit(@Advice.Enter Runnable restore) {
            if (restore != null) {
                restore.run();
            }
        }
    }

    public static class TaskDiscard implements Wrapper {
        @Override
        public String getName() {
            return DiscardAdvice.class.getName();
        }

        @Override
        public ElementMatcher<? super MethodDescription> getMatcher() {
            return isDeclaredBy(ForkJoinTask.class)
                    .and(namedOneOf("reinitialize", "tryUnfork")
                            .or(named("cancel").and(takesArguments(boolean.class))));
        }

        @Override
        public ElementMatcher<? super TypeDescription> getTypeMatcher() {
            return is(ForkJoinTask.class);
        }
    }

    public static class DiscardAdvice {
        @Advice.OnMethodExit(suppress = Throwable.class)
        public static void exit(
                @Advice.This ForkJoinTask<?> task,
                @Advice.Origin("#m") String method,
                @Advice.Return(typing = DYNAMIC) Object result)
                throws Exception {
            if (method.equals("reinitialize") || Boolean.TRUE.equals(result)) {
                Class<?> bridge = Class.forName(BRIDGE, false, ClassLoader.getSystemClassLoader());
                bridge.getMethod("discard", ForkJoinTask.class).invoke(null, task);
            }
        }
    }

    public static class TaskContexts {
        private static final ReferenceQueue<ForkJoinTask<?>> collected = new ReferenceQueue<>();
        private static final ConcurrentHashMap<TaskKey, SpringMVCContextSnapshot> snapshots = new ConcurrentHashMap<>();
        private static final SpringMVCContextSnapshot NO_REQUEST = new SpringMVCContextSnapshot(null, false);

        public static Runnable capture(ForkJoinTask<?> task) {
            expungeCollectedTasks();
            if (task == null || task.isDone()) {
                return null;
            }
            // Root CompletableFuture computations are scoped separately. Dependent stages are out of scope:
            // the thread that dispatches them may be completing a future for another request.
            SpringMVCContextSnapshot captured = task instanceof CompletableFuture.AsynchronousCompletionTask
                    ? null
                    : SpringMVCContextSnapshot.capture();
            SpringMVCContextSnapshot snapshot = captured != null ? captured : NO_REQUEST;
            // ForkJoinTask requires that a task is not forked again until it completes and is reinitialized.
            // Publish before the queue entry can be stolen. No replacement of task identity is necessary.
            TaskKey key = new TaskKey(task, collected);
            if (snapshots.putIfAbsent(key, snapshot) != null) {
                return null;
            }
            if (task.isDone()) {
                snapshots.remove(key, snapshot);
                return null;
            }
            return () -> snapshots.remove(key, snapshot);
        }

        public static Runnable open(ForkJoinTask<?> task) {
            expungeCollectedTasks();
            if (snapshots.isEmpty()) {
                return null;
            }
            SpringMVCContextSnapshot snapshot = snapshots.remove(new TaskKey(task, null));
            if (snapshot == null || task.isDone()) {
                return null;
            }
            // A joining worker can help execute queued tasks. Unrelated queued work must not
            // inherit that worker's MVC context, while a direct invoke (no entry) stays inline.
            if (snapshot == NO_REQUEST && !(Context.get() instanceof SpringMVCContextObject) && !Context.isBypassed()) {
                return null;
            }
            return snapshot.open();
        }

        public static void discard(ForkJoinTask<?> task) {
            expungeCollectedTasks();
            if (!snapshots.isEmpty()) {
                snapshots.remove(new TaskKey(task, null));
            }
        }

        private static void expungeCollectedTasks() {
            TaskKey key;
            while ((key = (TaskKey) collected.poll()) != null) {
                snapshots.remove(key);
            }
        }
    }

    private static final class TaskKey extends WeakReference<ForkJoinTask<?>> {
        private final int hash;

        TaskKey(ForkJoinTask<?> task, ReferenceQueue<ForkJoinTask<?>> collected) {
            super(task, collected);
            hash = System.identityHashCode(task);
        }

        @Override
        public int hashCode() {
            return hash;
        }

        @Override
        public boolean equals(Object other) {
            ForkJoinTask<?> task = get();
            return this == other || (task != null && other instanceof TaskKey key && key.refersTo(task));
        }
    }
}
