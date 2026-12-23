package context;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotSame;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;
import static utils.EmptyAPIResponses.emptyAPIResponse;

import dev.aikido.agent_api.SetUser;
import dev.aikido.agent_api.collectors.SQLCollector;
import dev.aikido.agent_api.context.Context;
import dev.aikido.agent_api.context.ContextObject;
import dev.aikido.agent_api.context.ServletContextObject;
import dev.aikido.agent_api.context.SpringMVCContextObject;
import dev.aikido.agent_api.storage.PendingHostnamesStore;
import dev.aikido.agent_api.storage.ServiceConfigStore;
import dev.aikido.agent_api.storage.routes.RoutesStore;
import dev.aikido.agent_api.vulnerabilities.sql_injection.SQLInjectionException;
import java.lang.reflect.InaccessibleObjectException;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.Callable;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionException;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.Executor;
import java.util.concurrent.ForkJoinPool;
import java.util.concurrent.ForkJoinTask;
import java.util.concurrent.Future;
import java.util.concurrent.RecursiveAction;
import java.util.concurrent.RecursiveTask;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.BiConsumer;
import java.util.stream.IntStream;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.http.MediaType;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.filter.RequestContextFilter;

class SpringMvcForkJoinContextTest {
    private final ForkJoinPool pool = new ForkJoinPool(1);

    @AfterEach
    void tearDown() throws Exception {
        Context.reset();
        pool.shutdownNow();
        assertTrue(pool.awaitTermination(5, TimeUnit.SECONDS));
        RoutesStore.clear();
        ServiceConfigStore.updateFromAPIResponse(emptyAPIResponse);
    }

    @Test
    void bridgeDoesNotOpenForkJoinInternalsToApplicationCode() throws Exception {
        Class<?> bridge = Class.forName("java.util.concurrent.ZenForkJoinContextBridge", false, null);
        Module javaBase = ForkJoinPool.class.getModule();
        assertSame(javaBase, bridge.getModule());
        assertFalse(
                javaBase.isOpen(ForkJoinPool.class.getPackageName(), getClass().getModule()));
        var exec = ForkJoinTask.class.getDeclaredMethod("exec");
        assertThrows(InaccessibleObjectException.class, () -> exec.setAccessible(true));
    }

    @Test
    void propagatesDefaultSupplyAsync() throws Exception {
        setRequest();
        Thread caller = Thread.currentThread();
        assertNotSame(caller, await(CompletableFuture.supplyAsync(() -> {
            assertEquals("request-marker", marker());
            return Thread.currentThread();
        })));
    }

    @Test
    void propagatesDefaultRunAsync() throws Exception {
        setRequest();
        Thread caller = Thread.currentThread();
        await(CompletableFuture.runAsync(() -> {
            assertNotSame(caller, Thread.currentThread());
            assertEquals("request-marker", marker());
        }));
    }

    enum DependentStage {
        THEN_APPLY_ASYNC,
        THEN_ACCEPT_ASYNC,
        THEN_RUN_ASYNC,
        THEN_COMPOSE_ASYNC,
        HANDLE_ASYNC,
        WHEN_COMPLETE_ASYNC,
        EXCEPTIONALLY_ASYNC,
        THEN_COMBINE_ASYNC,
        THEN_ACCEPT_BOTH_ASYNC,
        RUN_AFTER_BOTH_ASYNC,
        APPLY_TO_EITHER_ASYNC,
        ACCEPT_EITHER_ASYNC,
        RUN_AFTER_EITHER_ASYNC
    }

    @ParameterizedTest
    @EnumSource(DependentStage.class)
    void propagatesDefaultDependentStages(DependentStage stage) throws Exception {
        var observed = new CompletableFuture<String>();
        var source = new CompletableFuture<String>();
        var other = CompletableFuture.completedFuture("other");
        setRequest();
        switch (stage) {
            case THEN_APPLY_ASYNC -> source.thenApplyAsync(value -> observed.complete(marker()));
            case THEN_ACCEPT_ASYNC -> source.thenAcceptAsync(value -> observed.complete(marker()));
            case THEN_RUN_ASYNC -> source.thenRunAsync(() -> observed.complete(marker()));
            case THEN_COMPOSE_ASYNC ->
                source.thenComposeAsync(value -> CompletableFuture.completedFuture(observed.complete(marker())));
            case HANDLE_ASYNC -> source.handleAsync((value, error) -> observed.complete(marker()));
            case WHEN_COMPLETE_ASYNC -> source.whenCompleteAsync((value, error) -> observed.complete(marker()));
            case EXCEPTIONALLY_ASYNC ->
                source.exceptionallyAsync(error -> {
                    observed.complete(marker());
                    return null;
                });
            case THEN_COMBINE_ASYNC -> source.thenCombineAsync(other, (a, b) -> observed.complete(marker()));
            case THEN_ACCEPT_BOTH_ASYNC -> source.thenAcceptBothAsync(other, (a, b) -> observed.complete(marker()));
            case RUN_AFTER_BOTH_ASYNC -> source.runAfterBothAsync(other, () -> observed.complete(marker()));
            case APPLY_TO_EITHER_ASYNC ->
                source.applyToEitherAsync(new CompletableFuture<>(), value -> observed.complete(marker()));
            case ACCEPT_EITHER_ASYNC ->
                source.acceptEitherAsync(new CompletableFuture<>(), value -> observed.complete(marker()));
            case RUN_AFTER_EITHER_ASYNC ->
                source.runAfterEitherAsync(new CompletableFuture<>(), () -> observed.complete(marker()));
        }
        Context.reset();
        // Complete from a worker without a request, as an unrelated completion would.
        await(pool.submit(() -> {
            if (stage == DependentStage.EXCEPTIONALLY_ASYNC) {
                source.completeExceptionally(new IllegalStateException("failed"));
            } else {
                source.complete("value");
            }
        }));
        assertEquals("request-marker", await(observed));
        assertNull(marker());
    }

    @Test
    void propagatesChainedDefaultAsyncStages() throws Exception {
        setRequest();
        var chained = CompletableFuture.supplyAsync(SpringMvcForkJoinContextTest::marker)
                .thenApplyAsync(first -> first + "," + marker())
                .thenApplyAsync(second -> second + "," + marker());
        Context.reset();
        assertEquals("request-marker,request-marker,request-marker", await(chained));
    }

    @Test
    void synchronousDependentStageKeepsTheRegisteringRequestOnCompletingThread() throws Exception {
        var source = new CompletableFuture<String>();
        setRequest();
        var observed = source.thenApply(value -> marker());
        Context.reset();
        await(pool.submit(() -> source.complete("value")));
        assertEquals("request-marker", await(observed));
    }

    @Test
    void inlineDependentStageUpdatesTheLiveRequest() throws Exception {
        setRequest();
        ContextObject live = Context.get();
        await(CompletableFuture.completedFuture("value")
                .thenAccept(value -> SetUser.setUser(new SetUser.UserObject("user-id", "User"))));
        assertSame(live, Context.get());
        assertEquals("user-id", live.getUser().id());
    }

    @Test
    void bypassedDependentStageSharesPendingHostnamesOnlyWhenRunInline() throws Exception {
        try {
            Context.markBypassed();
            await(CompletableFuture.completedFuture("value")
                    .thenAccept(value -> PendingHostnamesStore.add("inline.example", 8443)));
            assertEquals(Set.of(8443), PendingHostnamesStore.getPorts("inline.example"));

            var source = new CompletableFuture<String>();
            var later = source.thenAccept(value -> PendingHostnamesStore.add("later.example", 8443));
            source.complete("value");
            await(later);
            assertTrue(PendingHostnamesStore.getPorts("later.example").isEmpty());
            assertTrue(Context.isBypassed());
        } finally {
            PendingHostnamesStore.clear();
        }
    }

    @Test
    void bypassedDependentStageIsIsolatedWhenASynchronousExecutorSwitchesToAnotherRequest() throws Exception {
        try {
            Context.markBypassed();
            var otherRequestSawCallbackHostname = new AtomicBoolean(true);
            Executor switchesRequest = command -> {
                Runnable restore = Context.openAsyncScope(null, true);
                try {
                    PendingHostnamesStore.add("other.example", 80);
                    command.run();
                    otherRequestSawCallbackHostname.set(
                            !PendingHostnamesStore.getPorts("callback.example").isEmpty());
                } finally {
                    restore.run();
                }
            };
            var sawOtherHostname = await(CompletableFuture.completedFuture("value")
                    .thenApplyAsync(
                            value -> {
                                PendingHostnamesStore.add("callback.example", 8443);
                                return !PendingHostnamesStore.getPorts("other.example")
                                        .isEmpty();
                            },
                            switchesRequest));
            assertFalse(sawOtherHostname);
            assertFalse(otherRequestSawCallbackHostname.get());
            assertTrue(Context.isBypassed());
        } finally {
            PendingHostnamesStore.clear();
        }
    }

    @Test
    void dependentStageOnAnotherThreadDoesNotUpdateTheLiveRequest() throws Exception {
        setRequest();
        ContextObject live = Context.get();
        var source = new CompletableFuture<String>();
        var observed = source.thenApply(value -> {
            SetUser.setUser(new SetUser.UserObject("user-id", "User"));
            return Context.get();
        });
        await(pool.submit(() -> source.complete("value")));
        assertNotSame(live, await(observed));
        assertEquals("user-id", await(observed).getUser().id());
        assertNull(live.getUser());
    }

    @Test
    void dependentStageOnSubclassDoesNotCallItsOverrides() throws Exception {
        var source = new CountingFuture<String>();
        setRequest();
        var dependent = (CountingFuture<String>) source.thenApply(value -> marker());
        Context.reset();
        await(pool.submit(() -> source.complete("value")));
        assertEquals("request-marker", dependent.join());
        assertEquals(1, source.newIncompleteFutureCalls.get());
        assertEquals(0, dependent.newIncompleteFutureCalls.get());
        assertEquals(0, dependent.whenCompleteCalls.get());
        assertEquals(0, dependent.isDoneCalls.get());
    }

    @Test
    void dependentStageOnMinimalCompletionStageKeepsTheRegisteringRequest() throws Exception {
        var source = new CompletableFuture<String>();
        setRequest();
        var dependent = source.minimalCompletionStage().thenApply(value -> marker());
        Context.reset();
        await(pool.submit(() -> source.complete("value")));
        assertEquals("request-marker", await(dependent.toCompletableFuture()));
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

    @Test
    void dependentStageRegisteredWithoutRequestDoesNotPickUpACompletingRequest() throws Exception {
        var source = new CompletableFuture<String>();
        var observed = source.thenApplyAsync(value -> marker(), pool);
        setRequest();
        source.complete("value");
        assertNull(await(observed));
    }

    @Test
    void propagatesExplicitRunAsyncAndRestoresBeforeCompletion() throws Exception {
        var release = new CountDownLatch(1);
        var started = new CountDownLatch(1);
        var previous = new ContextObject();
        pool.execute(() -> {
            Context.set(previous);
            started.countDown();
            awaitLatch(release);
        });
        try {
            awaitLatch(started);
            setRequest();
            CompletableFuture<Void> failed = CompletableFuture.runAsync(
                    () -> {
                        assertEquals("request-marker", marker());
                        throw new IllegalStateException("failed");
                    },
                    pool);
            // Register without a request, so the callback observes the worker's own restored context.
            Context.reset();
            var after = failed.handle((result, error) -> Context.get());
            release.countDown();
            // A thread waiting in get() can help run handle(); wait for the callback first.
            assertSame(previous, await(after));
            assertEquals(
                    "failed",
                    assertThrows(ExecutionException.class, () -> await(failed))
                            .getCause()
                            .getMessage());
        } finally {
            release.countDown();
        }
        Context.reset();
        assertSame(previous, await(pool.submit(Context::get)));
    }

    enum EntryPoint {
        SUBMIT_CALLABLE,
        SUBMIT_RUNNABLE,
        SUBMIT_RUNNABLE_WITH_RESULT,
        SUBMIT_TASK,
        EXECUTE_RUNNABLE,
        EXECUTE_TASK,
        INVOKE_TASK
    }

    @ParameterizedTest
    @EnumSource(EntryPoint.class)
    void propagatesForkJoinEntryPointsToReusedWorker(EntryPoint entryPoint) throws Exception {
        Thread worker = await(pool.submit(Thread::currentThread));
        setRequest();
        var observed = new CompletableFuture<String>();
        Runnable runnable = () -> {
            assertSame(worker, Thread.currentThread());
            observed.complete(marker());
        };
        var task = ForkJoinTask.adapt(runnable);
        switch (entryPoint) {
            case SUBMIT_CALLABLE ->
                await(pool.submit(() -> {
                    runnable.run();
                    return null;
                }));
            case SUBMIT_RUNNABLE -> await(pool.submit(runnable));
            case SUBMIT_RUNNABLE_WITH_RESULT -> assertEquals("result", await(pool.submit(runnable, "result")));
            case SUBMIT_TASK -> assertSame(task, pool.submit(task));
            case EXECUTE_RUNNABLE -> pool.execute(runnable);
            case EXECUTE_TASK -> pool.execute(task);
            case INVOKE_TASK -> pool.invoke(task);
        }
        assertEquals("request-marker", await(observed));
        Context.reset();
        assertNull(await(pool.submit(Context::get)));
    }

    @Test
    void propagatesDirectForkAndCommonPoolExecution() throws Exception {
        setRequest();
        var result = new CompletableFuture<String>();
        ForkJoinPool.commonPool().execute(() -> result.complete(marker()));
        assertEquals("request-marker", await(result));
        var task = ForkJoinTask.adapt((Callable<String>) SpringMvcForkJoinContextTest::marker);
        assertSame(task, task.fork());
        Context.reset();
        assertEquals("request-marker", await(task));
    }

    @Test
    void propagatesNestedForkJoinAndBypassAndRestoresAfterFailure() throws Exception {
        try {
            setRequest();
            var failed = pool.submit(() -> {
                assertEquals("request-marker", marker());
                Context.reset();
                Context.markBypassed();
                var child = new RecursiveAction() {
                    @Override
                    protected void compute() {
                        assertNull(Context.get());
                        assertTrue(Context.isBypassed());
                        Context.reset();
                    }
                };
                child.fork().join();
                assertTrue(Context.isBypassed());
                throw new IllegalStateException("failed");
            });
            assertTrue(
                    assertThrows(ExecutionException.class, () -> await(failed)).getCause()
                            instanceof IllegalStateException);
            assertEquals("request-marker", marker());
        } finally {
            Context.reset();
        }
        assertNull(await(pool.submit(Context::get)));
        assertFalse(await(pool.submit(Context::isBypassed)));
    }

    @Test
    void cancelledAndRejectedForkJoinTasksCanBeReusedWithoutStaleContext() throws Exception {
        var release = new CountDownLatch(1);
        var started = new CountDownLatch(1);
        pool.execute(() -> {
            started.countDown();
            awaitLatch(release);
        });
        var task = new RecursiveTask<String>() {
            @Override
            protected String compute() {
                return marker();
            }
        };
        try {
            awaitLatch(started);
            setRequest();
            pool.execute(task);
            assertTrue(task.cancel(false));
        } finally {
            Context.reset();
            release.countDown();
        }
        await(pool.submit(() -> {}));
        task.reinitialize();
        assertNull(await(pool.submit(task)));

        var rejected = ForkJoinTask.adapt((Callable<String>) SpringMvcForkJoinContextTest::marker);
        var stoppedPool = new ForkJoinPool(1);
        stoppedPool.shutdown();
        setRequest();
        assertThrows(RejectedExecutionException.class, () -> stoppedPool.execute(rejected));
        Context.reset();
        assertNull(await(pool.submit(rejected)));
    }

    @ParameterizedTest
    @ValueSource(strings = {"spring", "servlet"})
    void helpingWorkerDoesNotShareItsRequestContextWithUnrelatedTasks(String source) throws Exception {
        var release = new CountDownLatch(1);
        var started = new CountDownLatch(1);
        if (source.equals("servlet")) {
            Context.set(new ServletContextObject(
                    "GET",
                    "http://localhost/test",
                    "127.0.0.1",
                    Map.of("marker", List.of("request-marker")),
                    new HashMap<>(),
                    new HashMap<>()));
        } else {
            setRequest();
        }
        var outer = pool.submit(() -> {
            assertEquals("request-marker", marker());
            started.countDown();
            awaitLatch(release);
            ForkJoinTask.helpQuiesce();
            assertEquals("request-marker", marker());
        });
        Future<ContextObject> unrelated;
        try {
            awaitLatch(started);
            Context.reset();
            unrelated = pool.submit(Context::get);
        } finally {
            release.countDown();
        }
        await(outer);
        assertNull(await(unrelated));
    }

    @Test
    void servletSnapshotKeepsCapturedInputsWhenNewInputsAreAdded() {
        var request = new ServletContextObject(
                "POST", "http://localhost/test", "127.0.0.1", Map.of(), new HashMap<>(), new HashMap<>());
        request.setParsedForm(Map.of("original", List.of("first-form", "second-form")));
        request.setParameter("original", "first-path");
        var snapshot = request.copyForAsyncTask();
        assertEquals(
                Set.of("original", "first-form", "second-form"),
                snapshot.getBodyExtraction().values());
        assertEquals(
                Set.of("original", "first-path"), snapshot.getPathExtraction().values());

        snapshot.setBodyElement("bound", "added-form");
        snapshot.setParameter("bound", "added-path");
        assertEquals(
                Set.of("original", "bound", "first-form", "second-form", "added-form"),
                snapshot.getBodyExtraction().values());
        assertEquals(
                Set.of("original", "bound", "first-path", "added-path"),
                snapshot.getPathExtraction().values());
    }

    @Test
    void servletSnapshotKeepsQueryWhenBodyExtractionFails() throws Exception {
        Context.set(
                new ServletContextObject(
                        "POST",
                        "http://localhost/test",
                        "127.0.0.1",
                        Map.of("marker", List.of("request-marker")),
                        new HashMap<>(),
                        new HashMap<>()) {
                    @Override
                    public Object getBody() {
                        throw new IllegalStateException("Fixture body unavailable");
                    }
                });
        assertEquals("request-marker", await(pool.submit(SpringMvcForkJoinContextTest::marker)));
    }

    @Test
    void cancelledRunAsyncDoesNotRunOrLeakContext() throws Exception {
        var release = new CountDownLatch(1);
        var started = new CountDownLatch(1);
        pool.execute(() -> {
            started.countDown();
            awaitLatch(release);
        });
        var ran = new CountDownLatch(1);
        try {
            awaitLatch(started);
            setRequest();
            assertTrue(CompletableFuture.runAsync(ran::countDown, pool).cancel(false));
        } finally {
            Context.reset();
            release.countDown();
        }
        assertNull(await(pool.submit(Context::get)));
        assertEquals(1, ran.getCount());
    }

    @Test
    void propagatesToStolenParallelStreamSubtasks() {
        setRequest();
        Thread caller = Thread.currentThread();
        var workerObserved = new CountDownLatch(1);
        // Make the caller wait until a worker has processed an element, rather than relying on timing.
        IntStream.range(0, 16384).boxed().toList().parallelStream().forEach(value -> {
            assertEquals("request-marker", marker());
            if (Thread.currentThread() != caller) {
                workerObserved.countDown();
            } else {
                awaitLatch(workerObserved);
            }
        });
        assertEquals("request-marker", marker());
    }

    @Test
    void defaultSupplyAsyncEnforcesSameSqlDecisionAsSynchronousMvcRequest() throws Exception {
        boolean wasBlocking = ServiceConfigStore.getConfig().isBlockingEnabled();
        ServiceConfigStore.updateFromAPIResponse(emptyAPIResponse);
        ServiceConfigStore.updateBlocking(true);
        try {
            var mvc = MockMvcBuilders.standaloneSetup(new SqlController())
                    .addFilters(new RequestContextFilter())
                    .build();
            mvc.perform(post("/sql-check")
                            .contentType(MediaType.APPLICATION_JSON)
                            .content("{\"fragment\":\"* FROM pets\"}"))
                    .andExpect(status().isOk());
        } finally {
            ServiceConfigStore.updateBlocking(wasBlocking);
        }
    }

    @RestController
    static class SqlController {
        @PostMapping("/sql-check")
        public void check(@RequestBody Map<String, String> body) {
            // Use a fixed read-only query and the same sink collector used by JDBC prepareStatement.
            Runnable check =
                    () -> SQLCollector.report("SELECT * FROM pets;", "hsql database engine", "prepareStatement");
            var sync = assertThrows(SQLInjectionException.class, check::run);
            var async = assertThrows(
                    CompletionException.class,
                    () -> CompletableFuture.supplyAsync(() -> {
                                check.run();
                                return null;
                            })
                            .join());
            assertEquals(sync.getClass(), async.getCause().getClass());
            assertEquals(sync.getMessage(), async.getCause().getMessage());
            var dependent = assertThrows(
                    CompletionException.class,
                    () -> CompletableFuture.supplyAsync(() -> "value")
                            .thenApplyAsync(value -> {
                                check.run();
                                return null;
                            })
                            .join());
            assertEquals(sync.getClass(), dependent.getCause().getClass());
            assertEquals(sync.getMessage(), dependent.getCause().getMessage());
        }
    }

    private static void setRequest() {
        Context.set(new SpringMVCContextObject(
                "GET",
                new StringBuffer("http://localhost/test"),
                "127.0.0.1",
                Map.of("marker", new String[] {"request-marker"}),
                new HashMap<>(),
                new HashMap<>(),
                null));
    }

    private static String marker() {
        var context = Context.get();
        return context == null ? null : context.getQuery().get("marker").get(0);
    }

    private static <T> T await(Future<T> future) throws Exception {
        return future.get(5, TimeUnit.SECONDS);
    }

    private static void awaitLatch(CountDownLatch latch) {
        try {
            assertTrue(latch.await(5, TimeUnit.SECONDS));
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new AssertionError(e);
        }
    }
}
