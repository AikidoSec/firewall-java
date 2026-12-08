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

import dev.aikido.agent_api.collectors.SQLCollector;
import dev.aikido.agent_api.context.Context;
import dev.aikido.agent_api.context.ContextObject;
import dev.aikido.agent_api.context.SpringMVCContextObject;
import dev.aikido.agent_api.storage.ServiceConfigStore;
import dev.aikido.agent_api.storage.routes.RoutesStore;
import dev.aikido.agent_api.vulnerabilities.sql_injection.SQLInjectionException;
import java.lang.reflect.InaccessibleObjectException;
import java.util.HashMap;
import java.util.Map;
import java.util.concurrent.Callable;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionException;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ForkJoinPool;
import java.util.concurrent.ForkJoinTask;
import java.util.concurrent.Future;
import java.util.concurrent.RecursiveAction;
import java.util.concurrent.RecursiveTask;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.stream.IntStream;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;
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

    @Test
    void helpingWorkerDoesNotShareItsRequestContextWithUnrelatedTasks() throws Exception {
        var release = new CountDownLatch(1);
        var started = new CountDownLatch(1);
        setRequest();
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
