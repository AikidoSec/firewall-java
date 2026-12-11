package context;

import static dev.aikido.agent_api.helpers.UnixTimeMS.getUnixTimeMS;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotSame;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;
import static utils.EmptyAPIResponses.emptyAPIResponse;

import dev.aikido.agent_api.background.cloud.api.APIResponse;
import dev.aikido.agent_api.context.Context;
import dev.aikido.agent_api.context.ContextObject;
import dev.aikido.agent_api.helpers.net.TrustProxy;
import dev.aikido.agent_api.storage.PendingHostnamesStore;
import dev.aikido.agent_api.storage.ServiceConfigStore;
import dev.aikido.agent_api.storage.routes.RoutesStore;
import dev.aikido.agent_api.vulnerabilities.StringsFromContext;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.CancellationException;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.RunnableScheduledFuture;
import java.util.concurrent.ScheduledThreadPoolExecutor;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Supplier;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;
import org.junitpioneer.jupiter.SetEnvironmentVariable;
import org.springframework.http.MediaType;
import org.springframework.scheduling.concurrent.ThreadPoolTaskExecutor;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.filter.RequestContextFilter;

class SpringMvcExecutorContextTest {
    private ExecutorService executor;
    private Thread worker;
    private MockMvc mvc;
    private Supplier<Observation> requestWork = SpringMvcExecutorContextTest::observe;
    private Observation synchronous;
    private Future<Observation> submitted;
    private Future<Future<Map<String, String>>> nested;
    private Runnable requestCommand;
    private final CompletableFuture<String> stageSource = new CompletableFuture<>();
    private CompletableFuture<Observation> dependentStage;

    enum Pool {
        FIXED,
        SINGLE
    }

    private void setUp(ExecutorService executor) throws Exception {
        this.executor = executor;
        ServiceConfigStore.updateFromAPIResponse(emptyAPIResponse);
        worker = await(executor.submit(Thread::currentThread));
        assertNotSame(Thread.currentThread(), worker);
        mvc = MockMvcBuilders.standaloneSetup(new ContextController())
                .addFilters(new RequestContextFilter())
                .build();
    }

    private void setUp(Pool pool) throws Exception {
        setUp(pool == Pool.FIXED ? Executors.newFixedThreadPool(1) : Executors.newSingleThreadExecutor());
    }

    @AfterEach
    void tearDown() {
        if (executor != null) {
            executor.shutdownNow();
        }
        Context.reset();
        RoutesStore.clear();
        ServiceConfigStore.updateFromAPIResponse(emptyAPIResponse);
    }

    @ParameterizedTest
    @EnumSource(Pool.class)
    void propagatesSubmitToExistingWorker(Pool pool) throws Exception {
        setUp(pool);
        performRequest("submit", "submitted-marker");
        assertWorkerMarker("submitted-marker");
    }

    @ParameterizedTest
    @EnumSource(Pool.class)
    void propagatesSupplyAsyncWithExplicitExecutorToExistingWorker(Pool pool) throws Exception {
        setUp(pool);
        performRequest("supply", "supplied-marker");
        assertWorkerMarker("supplied-marker");
    }

    @Test
    void propagatesSubmitThroughSpringDecoratedExecutorSubclass() throws Exception {
        var springExecutor = new ThreadPoolTaskExecutor();
        springExecutor.setCorePoolSize(1);
        var decoratedRuns = new AtomicInteger();
        springExecutor.setTaskDecorator(task -> () -> {
            decoratedRuns.incrementAndGet();
            task.run();
        });
        springExecutor.initialize();
        try {
            setUp(springExecutor.getThreadPoolExecutor());
            performRequest("submit", "decorated-marker");
            assertWorkerMarker("decorated-marker");
            assertEquals(3, decoratedRuns.get());
        } finally {
            springExecutor.shutdown();
        }
    }

    @Test
    void propagatesScheduledSubmitAndExecuteWithoutChangingDecoratorArgumentOrQueueIdentity() throws Exception {
        var original = new CompletableFuture<Observation>();
        Runnable command = () -> original.complete(observe());
        requestCommand = command;
        var pool = new ScheduledThreadPoolExecutor(1) {
            @Override
            protected <V> RunnableScheduledFuture<V> decorateTask(Runnable task, RunnableScheduledFuture<V> future) {
                assertSame(command, task);
                return future;
            }
        };
        setUp(pool);
        var release = new CountDownLatch(1);
        try {
            blockWorker(release);
            performRequest("execute", "scheduled-marker");
        } finally {
            release.countDown();
        }
        assertEquals(new Observation(worker, "scheduled-marker", false), await(original));

        var releaseSubmit = new CountDownLatch(1);
        try {
            blockWorker(releaseSubmit);
            performRequest("submit", "scheduled-submit-marker");
            assertSame(submitted, pool.getQueue().peek());
        } finally {
            releaseSubmit.countDown();
        }
        assertWorkerMarker("scheduled-submit-marker");
    }

    @Test
    void scheduledDependentStageKeepsTheRegisteringRequest() throws Exception {
        setUp(new ScheduledThreadPoolExecutor(1));
        performRequest("register-stage", "registering-request");
        performRequest("complete-stage", "completing-request");
        assertEquals(new Observation(worker, "registering-request", false), await(dependentStage));
    }

    @ParameterizedTest
    @EnumSource(Pool.class)
    void dependentStageOnExplicitExecutorKeepsTheRegisteringRequest(Pool pool) throws Exception {
        setUp(pool);
        performRequest("register-stage", "registering-request");
        performRequest("complete-stage", "completing-request");
        assertEquals(new Observation(worker, "registering-request", false), await(dependentStage));
        assertNull(await(executor.submit(Context::get)));
    }

    @Test
    @SetEnvironmentVariable(key = "AIKIDO_TRUST_PROXY", value = "127.0.0.1/32")
    void preservesTrustedProxyFlagOnWorker() throws Exception {
        TrustProxy.clearCache();
        try {
            setUp(Pool.SINGLE);
            requestWork = () -> {
                assertTrue(Context.get().isBehindTrustedProxy());
                return observe();
            };
            mvc.perform(get("/submit").param("marker", "proxy-marker").with(request -> {
                        request.setRemoteAddr("127.0.0.1");
                        return request;
                    }))
                    .andExpect(status().isOk());
            assertWorkerMarker("proxy-marker");
        } finally {
            TrustProxy.clearCache();
        }
    }

    @Test
    void propagatesRunnableOverloadsAndReturnValue() throws Exception {
        setUp(Pool.FIXED);
        performRequest("runnables", "runnable-marker");
        assertWorkerMarker("runnable-marker");
    }

    @Test
    void keepsBodyInputsAcrossNestedSubmissions() throws Exception {
        setUp(Pool.SINGLE);
        mvc.perform(post("/nested")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"marker\":\"nested-body-marker\"}"))
                .andExpect(status().isOk());

        assertEquals(Map.of("nested-body-marker", ".marker"), await(await(nested)));
        assertNull(await(executor.submit(Context::get)));
    }

    @Test
    void restoresPreviousWorkerStateAfterFailedTaskAndBeforeCompletionCallbacks() throws Exception {
        setUp(Pool.SINGLE);
        var previous = new ContextObject();
        await(executor.submit(() -> {
            Context.set(previous);
            Context.markBypassed();
            PendingHostnamesStore.add("previous.example", 443);
        }));

        for (String path : List.of("submit", "supply")) {
            var release = new CountDownLatch(1);
            requestWork = () -> {
                assertFalse(Context.isBypassed());
                assertTrue(PendingHostnamesStore.getPorts("previous.example").isEmpty());
                PendingHostnamesStore.add("task.example", 443);
                throw new IllegalStateException(observe().marker());
            };
            CompletableFuture<Boolean> afterSupply = null;
            try {
                blockWorker(release);
                performRequest(path, "failure-marker");
                if (submitted instanceof CompletableFuture<Observation> future) {
                    afterSupply = future.handle((value, error) ->
                            Thread.currentThread() == worker && Context.get() == previous && Context.isBypassed());
                }
            } finally {
                release.countDown();
            }
            if (afterSupply != null) {
                assertTrue(await(afterSupply));
            }
            var failure = assertThrows(ExecutionException.class, () -> await(submitted));
            assertEquals("failure-marker", failure.getCause().getMessage());
            await(executor.submit(() -> {
                assertSame(previous, Context.get());
                assertTrue(Context.isBypassed());
                assertEquals(Set.of(443), PendingHostnamesStore.getPorts("previous.example"));
                assertTrue(PendingHostnamesStore.getPorts("task.example").isEmpty());
            }));
        }
    }

    @Test
    void propagatesExplicitIpBypassOnlyWithinTask() throws Exception {
        setUp(Pool.SINGLE);
        ServiceConfigStore.updateFromAPIResponse(new APIResponse(
                true,
                "",
                getUnixTimeMS(),
                List.of(),
                List.of(),
                List.of("192.168.1.1"),
                false,
                null,
                true,
                false,
                List.of(),
                0));
        var previous = new ContextObject();
        await(executor.submit(() -> Context.set(previous)));
        for (String path : List.of("submit", "supply")) {
            mvc.perform(get("/" + path).with(request -> {
                        request.setRemoteAddr("192.168.1.1");
                        return request;
                    }))
                    .andExpect(status().isOk());
            assertTrue(synchronous.bypassed());
            assertEquals(new Observation(worker, null, true), await(submitted));
            assertSame(previous, await(executor.submit(Context::get)));
            assertFalse(await(executor.submit(Context::isBypassed)));
        }
    }

    @Test
    void keepsQueuedFutureIdentityAndCancellationAndPreservesRejectionPolicies() throws Exception {
        var pool = new ThreadPoolExecutor(1, 1, 0, TimeUnit.SECONDS, new ArrayBlockingQueue<>(1));
        setUp(pool);
        var release = new CountDownLatch(1);
        Future<?> cancelled;
        try {
            blockWorker(release);
            requestWork = () -> {
                throw new AssertionError("Cancelled work ran");
            };
            performRequest("submit", "cancelled-marker");
            cancelled = submitted;
            assertSame(cancelled, pool.getQueue().peek());
            assertTrue(cancelled.cancel(false));

            performRequest("rejected", "rejected-marker");

            pool.setRejectedExecutionHandler(new ThreadPoolExecutor.CallerRunsPolicy());
            requestWork = () -> {
                Observation observation = observe();
                Context.reset();
                return observation;
            };
            performRequest("inline", "inline-marker");
            assertEquals(synchronous, await(submitted));
            assertTrue(pool.remove((Runnable) cancelled));
        } finally {
            release.countDown();
        }
        assertThrows(CancellationException.class, () -> await(cancelled));
        assertNull(await(executor.submit(Context::get)));
    }

    @Test
    void skipsCancelledComputationsWithoutLeakingContext() throws Exception {
        setUp(Pool.FIXED);
        var runs = new AtomicInteger();
        requestWork = () -> {
            runs.incrementAndGet();
            return observe();
        };
        var release = new CountDownLatch(1);
        try {
            blockWorker(release);
            for (String path : List.of("submit", "supply")) {
                performRequest(path, "cancelled-marker");
                assertTrue(submitted.cancel(false));
                assertThrows(CancellationException.class, () -> await(submitted));
            }
        } finally {
            release.countDown();
        }
        assertNull(await(executor.submit(Context::get)));
        assertEquals(0, runs.get());
    }

    private void blockWorker(CountDownLatch release) throws Exception {
        var started = new CountDownLatch(1);
        executor.submit(() -> {
            started.countDown();
            release.await();
            return null;
        });
        assertTrue(started.await(5, TimeUnit.SECONDS));
    }

    private void assertWorkerMarker(String marker) throws Exception {
        Observation observation = await(submitted);
        assertSame(worker, observation.thread());
        assertEquals(marker, observation.marker());
        assertNull(await(executor.submit(Context::get)));
    }

    private void performRequest(String path, String marker) throws Exception {
        mvc.perform(get("/" + path).param("marker", marker)).andExpect(status().isOk());
        assertSame(Thread.currentThread(), synchronous.thread());
        assertEquals(marker, synchronous.marker());
    }

    private static Observation observe() {
        var context = Context.get();
        String marker = context == null
                ? null
                : context.getQuery().getOrDefault("marker", List.of("")).get(0);
        return new Observation(Thread.currentThread(), marker, Context.isBypassed());
    }

    private static <T> T await(Future<T> future) throws Exception {
        return future.get(5, TimeUnit.SECONDS);
    }

    private record Observation(Thread thread, String marker, boolean bypassed) {}

    private record Body(String marker) {}

    @RestController
    class ContextController {
        @GetMapping("/register-stage")
        public void registerStage() {
            synchronous = observe();
            dependentStage = stageSource.thenApplyAsync(result -> observe(), executor);
        }

        @GetMapping("/complete-stage")
        public void completeStage() {
            synchronous = observe();
            stageSource.complete("done");
        }

        @GetMapping("/execute")
        public void execute() {
            synchronous = observe();
            executor.execute(requestCommand);
        }

        @GetMapping("/submit")
        public void submit() {
            synchronous = observe();
            submitted = executor.submit(requestWork::get);
        }

        @GetMapping("/supply")
        public void supply() {
            synchronous = observe();
            submitted = CompletableFuture.supplyAsync(requestWork, executor);
        }

        @GetMapping("/runnables")
        public void runnables() throws Exception {
            synchronous = observe();
            await(executor.submit(() -> {
                assertEquals(synchronous.marker(), observe().marker());
            }));
            submitted = executor.submit(
                    () -> {
                        assertSame(worker, Thread.currentThread());
                        assertEquals(synchronous.marker(), observe().marker());
                    },
                    new Observation(worker, synchronous.marker(), false));
        }

        @PostMapping("/nested")
        public void nested(@RequestBody Body body) {
            nested = executor.submit(() -> CompletableFuture.supplyAsync(
                    () -> new StringsFromContext(Context.get()).getAll().get("body"), executor));
        }

        @GetMapping("/rejected")
        public void rejected() {
            synchronous = observe();
            assertThrows(RejectedExecutionException.class, () -> executor.submit(requestWork::get));
            assertThrows(
                    RejectedExecutionException.class,
                    () -> CompletableFuture.supplyAsync(SpringMvcExecutorContextTest::observe, executor));
            assertEquals(synchronous, observe());
        }

        @GetMapping("/inline")
        public void inline() throws Exception {
            submit();
            assertEquals(synchronous, observe());
            assertEquals(
                    synchronous,
                    await(CompletableFuture.supplyAsync(
                            () -> {
                                Observation observation = observe();
                                Context.reset();
                                return observation;
                            },
                            executor)));
            assertEquals(synchronous, observe());
        }
    }
}
