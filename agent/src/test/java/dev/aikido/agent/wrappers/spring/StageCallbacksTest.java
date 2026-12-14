package dev.aikido.agent.wrappers.spring;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNotSame;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import dev.aikido.agent.bootstrap.ForkJoinContextBridgeInstaller;
import dev.aikido.agent_api.SetUser;
import dev.aikido.agent_api.context.Context;
import dev.aikido.agent_api.context.ContextObject;
import dev.aikido.agent_api.context.SpringMVCContextObject;
import dev.aikido.agent_api.storage.PendingHostnamesStore;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CancellationException;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionStage;
import java.util.concurrent.Executor;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.BiConsumer;
import java.util.function.Consumer;
import java.util.function.Function;
import net.bytebuddy.agent.ByteBuddyAgent;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

class StageCallbacksTest {
    private static final String FUNCTION = "(Ljava/util/function/Function;)Ljava/util/concurrent/CompletableFuture;";
    private static final String CONSUMER = "(Ljava/util/function/Consumer;)Ljava/util/concurrent/CompletableFuture;";
    private static final String CONSUMER_WITH_EXECUTOR =
            "(Ljava/util/function/Consumer;Ljava/util/concurrent/Executor;)Ljava/util/concurrent/CompletableFuture;";

    private final ExecutorService executor = Executors.newSingleThreadExecutor();

    @BeforeAll
    static void installBridge() {
        // Cleanup goes through the java.base bridge, which the agent normally defines at startup.
        try {
            Class.forName("java.util.concurrent.ZenExecutorContextBridge", false, null);
        } catch (ClassNotFoundException missing) {
            assertTrue(ForkJoinContextBridgeInstaller.installExecutorBridge(ByteBuddyAgent.install()));
        }
    }

    @AfterEach
    void tearDown() {
        executor.shutdownNow();
        PendingHostnamesStore.clear();
        Context.reset();
    }

    @Test
    void inlineCallbackUpdatesTheLiveRequest() {
        ContextObject live = setRequest();
        Consumer<Object> setUser = value -> SetUser.setUser(new SetUser.UserObject("user-id", "User"));
        Object callback = StageCallbacks.wrap(setUser, CONSUMER);
        var dependent = CompletableFuture.completedFuture("value").thenAccept(consumer(callback));
        StageCallbacks.track(callback, dependent);

        assertSame(live, Context.get());
        assertNotNull(live.getUser());
        assertEquals("user-id", live.getUser().id());
        assertFalse(StageCallbacks.holdsRequest(callback));
    }

    @Test
    void callbackOnAnotherThreadUsesADetachedSnapshot() throws Exception {
        ContextObject live = setRequest();
        var source = new CompletableFuture<String>();
        Function<Object, Object> observe = value -> {
            SetUser.setUser(new SetUser.UserObject("user-id", "User"));
            return Context.get();
        };
        Object callback = StageCallbacks.wrap(observe, FUNCTION);
        var dependent = source.thenApply(function(callback));
        StageCallbacks.track(callback, dependent);
        Context.reset();

        executor.submit(() -> source.complete("value")).get(5, TimeUnit.SECONDS);
        var observed = (ContextObject) dependent.get(5, TimeUnit.SECONDS);
        assertNotNull(observed);
        assertNotSame(live, observed);
        assertEquals("request-marker", observed.getQuery().get("marker").get(0));
        assertNull(live.getUser());
        assertNull(executor.submit(Context::get).get(5, TimeUnit.SECONDS));
        assertFalse(StageCallbacks.holdsRequest(callback));
    }

    @Test
    void bypassedCallbackDoesNotShareAnotherBypassedRequestsThreadState() throws Exception {
        Context.markBypassed();
        var source = new CompletableFuture<String>();
        Function<Object, Object> observe = value -> {
            boolean sawOtherHostname =
                    !PendingHostnamesStore.getPorts("other.example").isEmpty();
            PendingHostnamesStore.add("callback.example", 443);
            return List.of(sawOtherHostname, Context.isBypassed(), Context.get() == null);
        };
        Object callback = StageCallbacks.wrap(observe, FUNCTION);
        assertNotSame(observe, callback);
        var dependent = source.thenApply(function(callback));
        StageCallbacks.track(callback, dependent);
        Context.reset();

        executor.submit(() -> {
                    // A different bypassed request owns this thread when it completes the stage.
                    Context.markBypassed();
                    PendingHostnamesStore.add("other.example", 80);
                    try {
                        source.complete("value");
                        assertTrue(Context.isBypassed());
                        assertNull(Context.get());
                        assertEquals(Set.of(80), PendingHostnamesStore.getPorts("other.example"));
                        assertTrue(PendingHostnamesStore.getPorts("callback.example")
                                .isEmpty());
                    } finally {
                        PendingHostnamesStore.clear();
                        Context.reset();
                    }
                    return null;
                })
                .get(5, TimeUnit.SECONDS);
        assertEquals(List.of(false, true, true), dependent.get(5, TimeUnit.SECONDS));
        assertFalse(StageCallbacks.holdsRequest(callback));
    }

    @Test
    void inlineBypassedCallbackKeepsPendingHostnamesOnTheRegisteringRequest() {
        Context.markBypassed();
        Consumer<Object> recordUrl = value -> PendingHostnamesStore.add("api.example", 8443);
        Object callback = StageCallbacks.wrap(recordUrl, CONSUMER);
        assertNotSame(recordUrl, callback);
        var dependent = CompletableFuture.completedFuture("value").thenAccept(consumer(callback));
        StageCallbacks.track(callback, dependent);

        // A DNS lookup later in the same request must still find the port recorded inside the callback.
        assertEquals(Set.of(8443), PendingHostnamesStore.getPorts("api.example"));
        assertTrue(Context.isBypassed());
        assertFalse(StageCallbacks.holdsRequest(callback));
    }

    @Test
    void bypassedCallbackOnDirectExecutorKeepsPendingHostnamesOnTheRegisteringRequest() {
        Context.markBypassed();
        Consumer<Object> recordUrl = value -> PendingHostnamesStore.add("api.example", 8443);
        Object callback = StageCallbacks.wrap(recordUrl, CONSUMER_WITH_EXECUTOR);
        Executor direct = Runnable::run;
        var dependent = CompletableFuture.completedFuture("value").thenAcceptAsync(consumer(callback), direct);
        StageCallbacks.track(callback, dependent);

        assertEquals(Set.of(8443), PendingHostnamesStore.getPorts("api.example"));
        assertTrue(Context.isBypassed());
    }

    @Test
    void bypassedCallbackIsIsolatedWhenASynchronousExecutorSwitchesToAnotherRequest() {
        Context.markBypassed();
        var sawOtherHostname = new AtomicBoolean(true);
        Consumer<Object> recordUrl = value -> {
            sawOtherHostname.set(
                    !PendingHostnamesStore.getPorts("other.example").isEmpty());
            PendingHostnamesStore.add("callback.example", 8443);
        };
        Object callback = StageCallbacks.wrap(recordUrl, CONSUMER_WITH_EXECUTOR);
        var otherRequestHostnames = new AtomicReference<Map<String, Set<Integer>>>();
        Executor switchesRequest = command -> {
            // Runs the command synchronously, but on another bypassed request's thread state.
            Runnable restore = Context.openAsyncScope(null, true);
            try {
                PendingHostnamesStore.add("other.example", 80);
                command.run();
                otherRequestHostnames.set(Map.of(
                        "other.example", PendingHostnamesStore.getPorts("other.example"),
                        "callback.example", PendingHostnamesStore.getPorts("callback.example")));
            } finally {
                restore.run();
            }
        };
        var dependent = CompletableFuture.completedFuture("value").thenAcceptAsync(consumer(callback), switchesRequest);
        StageCallbacks.track(callback, dependent);

        assertTrue(dependent.isDone());
        assertFalse(sawOtherHostname.get());
        assertEquals(Set.of(80), otherRequestHostnames.get().get("other.example"));
        assertTrue(otherRequestHostnames.get().get("callback.example").isEmpty());
        assertTrue(Context.isBypassed());
        assertTrue(PendingHostnamesStore.getPorts("other.example").isEmpty());
    }

    @Test
    void bypassedCallbackIsIsolatedWhenASynchronousExecutorStartsAnotherRequestWithoutAScope() {
        Context.markBypassed();
        var sawOtherHostname = new AtomicBoolean(true);
        Consumer<Object> recordUrl = value -> {
            sawOtherHostname.set(
                    !PendingHostnamesStore.getPorts("other.example").isEmpty());
            PendingHostnamesStore.add("callback.example", 8443);
        };
        Object callback = StageCallbacks.wrap(recordUrl, CONSUMER_WITH_EXECUTOR);
        var otherRequestSawCallbackHostname = new AtomicBoolean(true);
        Executor startsRequest = command -> {
            // Javalin starts a request by resetting the thread's state in place, without opening a scope.
            Context.reset();
            PendingHostnamesStore.clear();
            Context.markBypassed();
            PendingHostnamesStore.add("other.example", 80);
            command.run();
            otherRequestSawCallbackHostname.set(
                    !PendingHostnamesStore.getPorts("callback.example").isEmpty());
        };
        var dependent = CompletableFuture.completedFuture("value").thenAcceptAsync(consumer(callback), startsRequest);
        StageCallbacks.track(callback, dependent);

        assertTrue(dependent.isDone());
        assertFalse(sawOtherHostname.get());
        assertFalse(otherRequestSawCallbackHostname.get());
        assertEquals(Set.of(80), PendingHostnamesStore.getPorts("other.example"));
    }

    @Test
    void bypassedCallbackRunAfterRegistrationReturnedIsIsolatedEvenOnTheSameThread() {
        Context.markBypassed();
        var source = new CompletableFuture<String>();
        Consumer<Object> recordUrl = value -> PendingHostnamesStore.add("api.example", 8443);
        Object callback = StageCallbacks.wrap(recordUrl, CONSUMER);
        var dependent = source.thenAccept(consumer(callback));
        StageCallbacks.track(callback, dependent);

        // The thread may serve another bypassed request by now, so the callback gets its own state.
        source.complete("value");
        assertTrue(dependent.isDone());
        assertTrue(PendingHostnamesStore.getPorts("api.example").isEmpty());
        assertTrue(Context.isBypassed());
    }

    @Test
    void cancelledDependentsReleaseTheirRequestWhileTheSourceStaysIncomplete() {
        setRequest();
        var source = new CompletableFuture<String>();
        List<Object> callbacks = new ArrayList<>();
        for (int i = 0; i < 100; i++) {
            Function<Object, Object> identity = value -> value;
            Object callback = StageCallbacks.wrap(identity, FUNCTION);
            var dependent = source.thenApplyAsync(function(callback), executor);
            StageCallbacks.track(callback, dependent);
            assertTrue(StageCallbacks.holdsRequest(callback));
            assertTrue(dependent.cancel(false));
            callbacks.add(callback);
        }

        assertFalse(source.isDone());
        for (Object callback : callbacks) {
            assertFalse(StageCallbacks.holdsRequest(callback));
        }
    }

    @Test
    void composeReleasesItsRequestWhenTheCallbackReturnsWhileTheInnerStageIsPending() {
        setRequest();
        var inner = new CompletableFuture<Object>();
        Function<Object, Object> compose = value -> inner;
        Object callback = StageCallbacks.wrap(compose, FUNCTION);
        var source = new CompletableFuture<String>();
        @SuppressWarnings("unchecked")
        var dependent = source.thenCompose(
                value -> (CompletableFuture<Object>) function(callback).apply(value));
        StageCallbacks.track(callback, dependent);
        Context.reset();

        source.complete("value");
        assertFalse(dependent.isDone());
        assertFalse(StageCallbacks.holdsRequest(callback));
        inner.complete("done");
        assertEquals("done", dependent.join());
    }

    @Test
    void exceptionallyComposeReleasesItsRequestWhenTheCallbackReturnsWhileTheInnerStageIsPending() {
        setRequest();
        var inner = new CompletableFuture<Object>();
        Function<Object, Object> recover = failure -> inner;
        Object callback = StageCallbacks.wrap(recover, FUNCTION);
        var source = new CompletableFuture<Object>();
        @SuppressWarnings("unchecked")
        var dependent = source.exceptionallyCompose(
                failure -> (CompletableFuture<Object>) function(callback).apply(failure));
        StageCallbacks.track(callback, dependent);
        Context.reset();

        source.completeExceptionally(new IllegalStateException("failed"));
        assertFalse(dependent.isDone());
        assertFalse(StageCallbacks.holdsRequest(callback));
        inner.complete("recovered");
        assertEquals("recovered", dependent.join());
    }

    @Test
    void callbackEnteredAfterItsStageCompletedDoesNotRunUnscoped() {
        setRequest();
        var ran = new AtomicBoolean();
        Function<Object, Object> sideEffect = value -> {
            ran.set(true);
            return value;
        };
        Object callback = StageCallbacks.wrap(sideEffect, FUNCTION);
        var dependent = new CompletableFuture<String>().thenApply(function(callback));
        StageCallbacks.track(callback, dependent);
        assertTrue(dependent.cancel(false));
        Context.reset();

        // Models the JDK checking that the dependent is incomplete, then losing the race to cancel().
        assertThrows(CancellationException.class, () -> function(callback).apply("value"));
        assertFalse(ran.get());
        assertNull(Context.get());
    }

    @Test
    void cleanupDoesNotCallSubclassOverrides() {
        setRequest();
        var source = new CountingFuture<String>();
        Function<Object, Object> identity = value -> value;
        Object callback = StageCallbacks.wrap(identity, FUNCTION);
        var dependent = (CountingFuture<Object>) source.thenApply(function(callback));
        int sourceNewIncomplete = source.newIncompleteFutureCalls.get();
        StageCallbacks.track(callback, dependent);

        assertEquals(sourceNewIncomplete, source.newIncompleteFutureCalls.get());
        assertEquals(0, dependent.newIncompleteFutureCalls.get());
        assertEquals(0, dependent.whenCompleteCalls.get());
        assertEquals(0, dependent.isDoneCalls.get());
        assertTrue(StageCallbacks.holdsRequest(callback));

        source.complete("value");
        assertFalse(StageCallbacks.holdsRequest(callback));
        assertEquals(0, dependent.whenCompleteCalls.get());
        assertEquals(0, dependent.isDoneCalls.get());
    }

    @Test
    void cleanupWorksForMinimalCompletionStages() {
        setRequest();
        var source = new CompletableFuture<String>();
        CompletionStage<String> minimal = source.minimalCompletionStage();
        Function<Object, Object> identity = value -> value;
        Object callback = StageCallbacks.wrap(identity, FUNCTION);
        @SuppressWarnings("unchecked")
        CompletionStage<Object> dependent =
                ((CompletionStage<Object>) (CompletionStage<?>) minimal).thenApply(function(callback));
        StageCallbacks.track(callback, dependent);
        assertTrue(StageCallbacks.holdsRequest(callback));

        source.complete("value");
        assertFalse(StageCallbacks.holdsRequest(callback));
    }

    @Test
    void callbacksRegisteredWithoutRequestAreNotWrapped() {
        Function<Object, Object> identity = value -> value;
        assertSame(identity, StageCallbacks.wrap(identity, FUNCTION));
    }

    @Test
    void wrappedCallbacksAreNotWrappedAgain() {
        setRequest();
        Function<Object, Object> identity = value -> value;
        Object callback = StageCallbacks.wrap(identity, FUNCTION);
        assertNotSame(identity, callback);
        assertSame(callback, StageCallbacks.wrap(callback, FUNCTION));
    }

    @SuppressWarnings("unchecked")
    private static Function<Object, Object> function(Object callback) {
        return (Function<Object, Object>) callback;
    }

    @SuppressWarnings("unchecked")
    private static Consumer<Object> consumer(Object callback) {
        return (Consumer<Object>) callback;
    }

    private static ContextObject setRequest() {
        var context = new SpringMVCContextObject(
                "GET",
                new StringBuffer("http://localhost/test"),
                "127.0.0.1",
                Map.of("marker", new String[] {"request-marker"}),
                new HashMap<>(),
                new HashMap<>(),
                null);
        Context.set(context);
        return context;
    }

    private static final class CountingFuture<T> extends CompletableFuture<T> {
        final AtomicInteger newIncompleteFutureCalls = new AtomicInteger();
        final AtomicInteger whenCompleteCalls = new AtomicInteger();
        final AtomicInteger isDoneCalls = new AtomicInteger();

        @Override
        public <U> CompletableFuture<U> newIncompleteFuture() {
            newIncompleteFutureCalls.incrementAndGet();
            return new CountingFuture<>();
        }

        @Override
        public CompletableFuture<T> whenComplete(BiConsumer<? super T, ? super Throwable> action) {
            whenCompleteCalls.incrementAndGet();
            return super.whenComplete(action);
        }

        @Override
        public boolean isDone() {
            isDoneCalls.incrementAndGet();
            return super.isDone();
        }
    }
}
