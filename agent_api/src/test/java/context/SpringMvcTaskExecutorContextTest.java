package context;

import static org.junit.jupiter.api.Assertions.*;
import static org.junit.jupiter.api.Assumptions.assumeTrue;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;
import static utils.EmptyAPIResponses.emptyAPIResponse;

import dev.aikido.agent_api.context.Context;
import dev.aikido.agent_api.context.SpringMVCContextObject;
import dev.aikido.agent_api.storage.ServiceConfigStore;
import dev.aikido.agent_api.storage.routes.RoutesStore;
import dev.aikido.agent_api.vulnerabilities.SkipVulnerabilityScanDecider;
import dev.aikido.agent_api.vulnerabilities.StringsFromContext;
import java.lang.reflect.Method;
import java.net.URL;
import java.net.URLClassLoader;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.Iterator;
import java.util.List;
import java.util.Map;
import java.util.concurrent.BlockingQueue;
import java.util.concurrent.Callable;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.Executor;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.LinkedBlockingDeque;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.LinkedTransferQueue;
import java.util.concurrent.PriorityBlockingQueue;
import java.util.concurrent.ThreadFactory;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.context.annotation.AnnotationConfigApplicationContext;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.context.event.EventListener;
import org.springframework.core.SpringVersion;
import org.springframework.core.task.AsyncTaskExecutor;
import org.springframework.core.task.SimpleAsyncTaskExecutor;
import org.springframework.core.task.TaskRejectedException;
import org.springframework.core.task.support.TaskExecutorAdapter;
import org.springframework.http.MediaType;
import org.springframework.scheduling.annotation.Async;
import org.springframework.scheduling.annotation.EnableAsync;
import org.springframework.scheduling.concurrent.ConcurrentTaskExecutor;
import org.springframework.scheduling.concurrent.ThreadPoolTaskExecutor;
import org.springframework.scheduling.concurrent.ThreadPoolTaskScheduler;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.filter.RequestContextFilter;

class SpringMvcTaskExecutorContextTest {
    private static final String MARKER = "request-marker";

    @AfterEach
    void resetContext() {
        Context.reset();
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void poolPropagatesAllSubmissionsAndRetainsQueueIdentity(boolean decorate) throws Exception {
        var executor = new ThreadPoolTaskExecutor();
        var decoratorInput = new AtomicReference<Runnable>();
        if (decorate) {
            executor.setTaskDecorator(task -> {
                decoratorInput.set(task);
                return task::run;
            });
        }
        executor.setMaxPoolSize(1);
        executor.setQueueCapacity(1);
        executor.initialize();
        var release = new CountDownLatch(1);
        try {
            if (!decorate && SpringVersion.getVersion().startsWith("5.")) {
                assertSame(
                        ThreadPoolExecutor.class,
                        executor.getThreadPoolExecutor().getClass());
            }
            assertNull(await(executor.submit(SpringMvcTaskExecutorContextTest::marker)));
            setRequest();
            assertEntries(executor);
            assertEquals(MARKER, await(executor.submitListenable(SpringMvcTaskExecutorContextTest::marker)));
            assertEquals(
                    MARKER,
                    await(executor.submitListenable(() -> assertEquals(MARKER, marker()))
                            .completable()
                            .thenApply(ignored -> MARKER)));
            var failed = executor.submit((Callable<String>) () -> {
                throw new IllegalStateException(marker());
            });
            assertEquals(
                    MARKER,
                    assertThrows(ExecutionException.class, () -> await(failed))
                            .getCause()
                            .getMessage());

            var started = new CountDownLatch(1);
            executor.execute(() -> {
                started.countDown();
                awaitLatch(release);
            });
            awaitLatch(started);
            Runnable removable = () -> fail("Removed work ran");
            executor.execute(removable);
            if (decorate) {
                assertSame(removable, decoratorInput.get());
            }
            assertThrows(TaskRejectedException.class, () -> executor.execute(() -> {}));
            assertTrue(executor.getThreadPoolExecutor().remove(removable));
            assertEquals(MARKER, marker());

            Future<?> cancelled = executor.submit(() -> {
                fail("Cancelled work ran");
            });
            if (decorate) {
                assertSame(cancelled, decoratorInput.get());
            } else {
                assertSame(
                        cancelled, executor.getThreadPoolExecutor().getQueue().peek());
            }
            assertTrue(cancelled.cancel(false));
            if (decorate) {
                // The user's decorator hides the Future from purge, as in uninstrumented Spring.
                assertTrue(executor.getThreadPoolExecutor()
                        .remove(executor.getThreadPoolExecutor().getQueue().peek()));
            } else {
                executor.getThreadPoolExecutor().purge();
                assertTrue(executor.getThreadPoolExecutor().getQueue().isEmpty());
                var listenable = executor.submitListenable(() -> {
                    fail("Cancelled listenable work ran");
                });
                assertTrue(listenable.cancel(false));
                executor.getThreadPoolExecutor().purge();
                assertTrue(executor.getThreadPoolExecutor().getQueue().isEmpty());
            }
            release.countDown();
            Context.reset();
            await(executor.submit(() -> {}));
            assertNull(await(executor.submit(SpringMvcTaskExecutorContextTest::marker)));
            assertFalse(await(executor.submit(Context::isBypassed)));
        } finally {
            release.countDown();
            executor.shutdown();
        }
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void priorityQueueKeepsComparableCommandsDuringARequest(boolean decorate) throws Exception {
        var executor = new ThreadPoolTaskExecutor() {
            @Override
            protected BlockingQueue<Runnable> createQueue(int queueCapacity) {
                return new PriorityBlockingQueue<>(queueCapacity);
            }
        };
        var decoratedCommand = new AtomicReference<ComparableCommand>();
        if (decorate) {
            executor.setTaskDecorator(task -> {
                var decorated = new ComparableCommand(task);
                decoratedCommand.set(decorated);
                return decorated;
            });
        }
        executor.setQueueCapacity(1);
        executor.initialize();
        try {
            assertQueueKeepsCommandWithoutContext(
                    executor, executor.getThreadPoolExecutor(), decoratedCommand, decorate);
        } finally {
            executor.shutdown();
        }
    }

    @ParameterizedTest
    @ValueSource(
            strings = {"adapter", "decorated adapter", "concurrent executor", "wrapped pool", "decorated wrapped pool"})
    void priorityQueueKeepsComparableCommandsThroughAdapters(String adapterType) throws Exception {
        var pool = new ThreadPoolExecutor(1, 1, 0, TimeUnit.SECONDS, new PriorityBlockingQueue<>());
        var decoratedCommand = new AtomicReference<ComparableCommand>();
        boolean decorate = adapterType.startsWith("decorated");
        Executor delegate = adapterType.endsWith("wrapped pool") ? Executors.unconfigurableExecutorService(pool) : pool;
        try {
            Executor executor;
            if (adapterType.equals("concurrent executor") || adapterType.equals("wrapped pool")) {
                executor = new ConcurrentTaskExecutor(delegate);
            } else {
                var adapter = new TaskExecutorAdapter(delegate);
                if (decorate) {
                    adapter.setTaskDecorator(task -> {
                        var decorated = new ComparableCommand(task);
                        decoratedCommand.set(decorated);
                        return decorated;
                    });
                }
                executor = adapter;
            }
            assertQueueKeepsCommandWithoutContext(executor, pool, decoratedCommand, decorate);
        } finally {
            pool.shutdown();
        }
    }

    @Test
    void fifoQueueSubclassKeepsCommandWithoutContext() throws Exception {
        var queue = new LinkedBlockingQueue<Runnable>() {};
        var pool = new ThreadPoolExecutor(1, 1, 0, TimeUnit.SECONDS, queue);
        try {
            assertQueueKeepsCommandWithoutContext(new TaskExecutorAdapter(pool), pool, new AtomicReference<>(), false);
        } finally {
            pool.shutdown();
        }
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void hiddenPriorityPoolRunsCommandsInPriorityOrder(boolean decorate) throws Exception {
        var pool = new ThreadPoolExecutor(1, 1, 0, TimeUnit.SECONDS, new PriorityBlockingQueue<>());
        var delegate = Executors.unconfigurableExecutorService(pool);
        Executor executor = new ConcurrentTaskExecutor(delegate);
        if (decorate) {
            var adapter = new TaskExecutorAdapter(delegate);
            adapter.setTaskDecorator(task -> {
                var job = (PriorityJob) task;
                return new ComparableCommand(job, job.priority());
            });
            executor = adapter;
        }

        var started = new CountDownLatch(1);
        var release = new CountDownLatch(1);
        var finished = new CountDownLatch(3);
        var executionOrder = new ArrayList<Integer>();
        try {
            pool.execute(() -> {
                started.countDown();
                awaitLatch(release);
            });
            awaitLatch(started);
            setRequest();
            for (int priority : List.of(3, 2, 1)) {
                var job = new PriorityJob(priority, () -> {
                    executionOrder.add(priority);
                    finished.countDown();
                });
                executor.execute(decorate ? job : new ComparableCommand(job, priority));
            }
            release.countDown();
            awaitLatch(finished);
            assertEquals(List.of(1, 2, 3), executionOrder);
        } finally {
            release.countDown();
            pool.shutdown();
        }
    }

    private record PriorityJob(int priority, Runnable task) implements Runnable {
        @Override
        public void run() {
            task.run();
        }
    }

    private static void assertQueueKeepsCommandWithoutContext(
            Executor executor,
            ThreadPoolExecutor pool,
            AtomicReference<ComparableCommand> decoratedCommand,
            boolean decorate)
            throws Exception {
        var started = new CountDownLatch(1);
        var release = new CountDownLatch(1);
        try {
            executor.execute(() -> {
                started.countDown();
                awaitLatch(release);
            });
            awaitLatch(started);
            decoratedCommand.set(null);

            setRequest();
            var observed = new CompletableFuture<String>();
            Runnable task = () -> observed.complete(marker());
            Runnable command = decorate ? task : new ComparableCommand(task);
            executor.execute(command);
            var decorated = decoratedCommand.get();
            assertSame(decorated == null ? command : decorated, pool.getQueue().peek());
            release.countDown();
            assertNull(await(observed));
        } finally {
            release.countDown();
        }
    }

    @Test
    void comparableCommandsPropagateContextOnVisibleFifoQueues() throws Exception {
        var springPool = new ThreadPoolTaskExecutor();
        springPool.initialize();
        var fixedPool = Executors.newFixedThreadPool(1);
        try {
            var adapter = new TaskExecutorAdapter(fixedPool);
            setRequest();
            assertComparableCommandPropagates(springPool);
            assertComparableCommandPropagates(adapter);

            adapter.setTaskDecorator(ComparableCommand::new);
            var observed = new CompletableFuture<String>();
            adapter.execute(() -> observed.complete(marker()));
            assertEquals(MARKER, await(observed));
        } finally {
            springPool.shutdown();
            fixedPool.shutdown();
        }
    }

    private static void assertComparableCommandPropagates(Executor executor) throws Exception {
        var observed = new CompletableFuture<String>();
        executor.execute(new ComparableCommand(() -> observed.complete(marker())));
        assertEquals(MARKER, await(observed));
    }

    @ParameterizedTest
    @ValueSource(strings = {"method reference", "unconfigurable", "single thread", "blocking deque", "transfer queue"})
    void comparableCommandsPropagateThroughFifoAdapters(String executorType) throws Exception {
        ExecutorService pool = switch (executorType) {
            case "single thread" -> Executors.newSingleThreadExecutor();
            case "blocking deque" -> new ThreadPoolExecutor(1, 1, 0, TimeUnit.SECONDS, new LinkedBlockingDeque<>());
            case "transfer queue" -> new ThreadPoolExecutor(1, 1, 0, TimeUnit.SECONDS, new LinkedTransferQueue<>());
            default -> Executors.newFixedThreadPool(1);
        };
        Executor delegate = switch (executorType) {
            case "method reference" -> pool::execute;
            case "unconfigurable" -> Executors.unconfigurableExecutorService(pool);
            default -> pool;
        };
        var adapter = new TaskExecutorAdapter(delegate);
        var started = new CountDownLatch(1);
        var release = new CountDownLatch(1);
        try {
            pool.execute(() -> {
                started.countDown();
                awaitLatch(release);
            });
            awaitLatch(started);
            setRequest();
            var direct = new CompletableFuture<String>();
            adapter.execute(new ComparableCommand(() -> direct.complete(marker())));
            adapter.setTaskDecorator(ComparableCommand::new);
            var decorated = new CompletableFuture<String>();
            adapter.execute(() -> decorated.complete(marker()));
            release.countDown();
            assertEquals(MARKER, await(direct));
            assertEquals(MARKER, await(decorated));
        } finally {
            release.countDown();
            pool.shutdown();
        }
    }

    @Test
    void failedAdapterDispatchDoesNotLeakComparableCommandContext() throws Exception {
        var pool = Executors.newFixedThreadPool(1);
        var adapter = new TaskExecutorAdapter(command -> {
            throw new IllegalStateException("dispatch failed");
        });
        try {
            await(pool.submit(() -> {}));
            setRequest();
            var observed = new CompletableFuture<String>();
            var command = new ComparableCommand(() -> observed.complete(marker()));
            assertThrows(IllegalStateException.class, () -> adapter.execute(command));
            Context.reset();
            pool.execute(command);
            assertNull(await(observed));
        } finally {
            pool.shutdown();
        }
    }

    private record ComparableCommand(Runnable task, int priority) implements Runnable, Comparable<ComparableCommand> {
        ComparableCommand(Runnable task) {
            this(task, 0);
        }

        @Override
        public void run() {
            task.run();
        }

        @Override
        public int compareTo(ComparableCommand other) {
            return Integer.compare(priority, other.priority);
        }
    }

    @Test
    void removeMissDoesNotIterateAnOrdinaryPoolQueue() {
        var iterations = new AtomicInteger();
        var queue = new LinkedBlockingQueue<Runnable>() {
            @Override
            public Iterator<Runnable> iterator() {
                iterations.incrementAndGet();
                return super.iterator();
            }
        };
        var pool = new ThreadPoolExecutor(1, 1, 0, TimeUnit.SECONDS, queue);
        try {
            queue.add(() -> {});
            assertFalse(pool.remove(() -> {}));
            assertEquals(0, iterations.get());
        } finally {
            pool.shutdownNow();
        }
    }

    @Test
    void springShutdownCancelsOriginalDecoratedFuture() throws Exception {
        var executor = new ThreadPoolTaskExecutor();
        executor.setTaskDecorator(task -> task::run);
        executor.initialize();
        var started = new CountDownLatch(1);
        var release = new CountDownLatch(1);
        try {
            executor.execute(() -> {
                started.countDown();
                try {
                    release.await();
                } catch (InterruptedException expected) {
                    Thread.currentThread().interrupt();
                }
            });
            awaitLatch(started);
            setRequest();
            Future<?> queued = executor.submitListenable(SpringMvcTaskExecutorContextTest::marker);
            executor.shutdown();
            assertTrue(queued.isCancelled());
        } finally {
            release.countDown();
            executor.shutdown();
        }
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void simpleExecutorPropagatesWithDecorationAndThrottling(boolean virtual) throws Exception {
        var executor = new SimpleAsyncTaskExecutor();
        if (virtual) {
            assumeTrue(Runtime.version().feature() >= 21
                    && !SpringVersion.getVersion().startsWith("5."));
            SimpleAsyncTaskExecutor.class
                    .getMethod("setVirtualThreads", boolean.class)
                    .invoke(executor, true);
        }
        executor.setConcurrencyLimit(1);
        executor.setTaskDecorator(task -> task::run);
        setRequest();
        assertEntries(executor);
        assertEquals(MARKER, await(executor.submitListenable(SpringMvcTaskExecutorContextTest::marker)));
        if (virtual) {
            var thread = await(executor.submit(Thread::currentThread));
            assertEquals(true, Thread.class.getMethod("isVirtual").invoke(thread));
        }

        Context.reset();
        Context.markBypassed();
        var observed = new CompletableFuture<Boolean>();
        executor.execute(() -> observed.complete(Context.isBypassed() && Context.get() == null));
        assertTrue(await(observed));
        Context.reset();
        assertFalse(await(executor.submit(Context::isBypassed)));
    }

    @Test
    void adapterAndConcurrentExecutorPropagateEvenWhenDelegateIsOnlyAnExecutor() throws Exception {
        ExecutorService delegate = Executors.newSingleThreadExecutor();
        try {
            var adapter = new TaskExecutorAdapter(delegate::execute);
            var concurrent = new ConcurrentTaskExecutor(delegate::execute);
            concurrent.setTaskDecorator(task -> task::run);
            for (AsyncTaskExecutor executor : new AsyncTaskExecutor[] {adapter, concurrent}) {
                setRequest();
                assertEntries(executor);
                Context.reset();
                assertNull(await(delegate.submit(Context::get)));
            }
        } finally {
            delegate.shutdownNow();
        }
    }

    @Test
    void poolDecoratorIsCreatedInTheSpringClassLoader() throws Exception {
        URL springContext = ThreadPoolTaskExecutor.class
                .getProtectionDomain()
                .getCodeSource()
                .getLocation();
        URL springCore =
                AsyncTaskExecutor.class.getProtectionDomain().getCodeSource().getLocation();
        try (var applicationLoader =
                new URLClassLoader(
                        new URL[] {springContext, springCore}, getClass().getClassLoader()) {
                    @Override
                    protected Class<?> loadClass(String name, boolean resolve) throws ClassNotFoundException {
                        if (!name.startsWith("org.springframework.scheduling.concurrent.")
                                && !name.startsWith("org.springframework.core.task.")) {
                            return super.loadClass(name, resolve);
                        }
                        synchronized (getClassLoadingLock(name)) {
                            Class<?> type = findLoadedClass(name);
                            if (type == null) {
                                type = findClass(name);
                            }
                            if (resolve) {
                                resolveClass(type);
                            }
                            return type;
                        }
                    }
                }) {
            Class<?> type = applicationLoader.loadClass(ThreadPoolTaskExecutor.class.getName());
            Object pool = type.getConstructor().newInstance();
            type.getMethod("initialize").invoke(pool);
            try {
                setRequest();
                var observed = new CompletableFuture<String>();
                type.getMethod("execute", Runnable.class).invoke(pool, (Runnable) () -> observed.complete(marker()));
                assertEquals(MARKER, await(observed));
            } finally {
                type.getMethod("shutdown").invoke(pool);
            }
        }
    }

    @Test
    void schedulerUsedAsAsyncExecutorPropagatesOneShotTasks() throws Exception {
        var executor = new ThreadPoolTaskScheduler();
        executor.initialize();
        try {
            setRequest();
            assertEntries(executor);
            assertEquals(MARKER, await(executor.submitListenable(SpringMvcTaskExecutorContextTest::marker)));
            Context.reset();
            assertNull(await(executor.submit(Context::get)));
        } finally {
            executor.shutdown();
        }
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void asyncMethodsAndEventListenerRunWithTheSubmittingRequest(boolean simple) throws Exception {
        try (var application = new AnnotationConfigApplicationContext()) {
            application.register(AsyncConfiguration.class);
            application.registerBean(
                    "taskExecutor",
                    AsyncTaskExecutor.class,
                    () -> simple ? new SimpleAsyncTaskExecutor() : new ThreadPoolTaskExecutor());
            application.refresh();
            var service = application.getBean(AsyncService.class);
            var voidResult = new CompletableFuture<String>();
            var eventResult = new CompletableFuture<String>();
            var executor = application.getBean(AsyncTaskExecutor.class);
            Thread worker = await(executor.submit(Thread::currentThread));
            setRequest();
            service.runVoid(voidResult);
            var future = service.runFuture();
            var completable = service.runCompletable();
            application.publishEvent(new AsyncEvent(eventResult));
            Context.reset();
            assertEquals(MARKER, await(voidResult));
            assertEquals(MARKER, await(future));
            assertEquals(MARKER, await(completable));
            assertEquals(MARKER, await(eventResult));
            if (!simple) {
                assertSame(worker, await(executor.submit(Thread::currentThread)));
            }
            assertNull(await(executor.submit(Context::get)));
        }
    }

    @Test
    void asyncRequestBodyReachesTheSameScanGateAsSynchronousMvc() throws Exception {
        ServiceConfigStore.updateFromAPIResponse(emptyAPIResponse);
        try (var application = new AnnotationConfigApplicationContext()) {
            application.register(AsyncConfiguration.class);
            application.registerBean("taskExecutor", ThreadPoolTaskExecutor.class, ThreadPoolTaskExecutor::new);
            application.refresh();
            var mvc = MockMvcBuilders.standaloneSetup(new ScanController(application.getBean(AsyncService.class)))
                    .addFilters(new RequestContextFilter())
                    .build();
            mvc.perform(post("/scan-check")
                            .contentType(MediaType.APPLICATION_JSON)
                            .content("{\"marker\":\"body-marker\"}"))
                    .andExpect(status().isOk());
        } finally {
            RoutesStore.clear();
            ServiceConfigStore.updateFromAPIResponse(emptyAPIResponse);
        }
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void threadPerTaskExecutorsPropagateOnJava21(boolean virtual) throws Exception {
        assumeTrue(Runtime.version().feature() >= 21);
        var executor = (ExecutorService)
                (virtual
                        ? Executors.class
                                .getMethod("newVirtualThreadPerTaskExecutor")
                                .invoke(null)
                        : Executors.class
                                .getMethod("newThreadPerTaskExecutor", ThreadFactory.class)
                                .invoke(null, (ThreadFactory) Thread::new));
        try {
            setRequest();
            var observed = new CompletableFuture<String>();
            executor.execute(() -> observed.complete(marker()));
            assertEquals(MARKER, await(observed));
            assertEquals(MARKER, await(executor.submit(SpringMvcTaskExecutorContextTest::marker)));
            assertEquals("done", await(executor.submit(() -> assertEquals(MARKER, marker()), "done")));
            assertEquals(
                    MARKER, await(CompletableFuture.supplyAsync(SpringMvcTaskExecutorContextTest::marker, executor)));
            Context.reset();
            assertNull(await(executor.submit(Context::get)));
        } finally {
            executor.shutdownNow();
        }
    }

    @Test
    void directVirtualThreadApisDoNotCaptureTheLaunchingRequest() throws Exception {
        assumeTrue(Runtime.version().feature() >= 21);
        Object builder = Thread.class.getMethod("ofVirtual").invoke(null);
        Class<?> builderType = Class.forName("java.lang.Thread$Builder");
        for (Method method : new Method[] {
            builderType.getMethod("start", Runnable.class),
            builderType.getMethod("unstarted", Runnable.class),
            Thread.class.getMethod("startVirtualThread", Runnable.class)
        }) {
            for (boolean bypassed : new boolean[] {false, true}) {
                if (bypassed) {
                    Context.markBypassed();
                } else {
                    setRequest();
                }
                var result = new CompletableFuture<Boolean>();
                var thread = (Thread) method.invoke(
                        builder, (Runnable) () -> result.complete(Context.get() == null && !Context.isBypassed()));
                Context.reset();
                if (thread.getState() == Thread.State.NEW) {
                    thread.start();
                }
                assertTrue(await(result));
                thread.join(5000);
                assertFalse(thread.isAlive());
            }
        }
    }

    @Test
    void lazyPoolWorkersDoNotInheritTheLaunchingRequest() throws Exception {
        for (ThreadFactory factory : new ThreadFactory[] {Thread::new, virtualBuilderFactory()}) {
            var pool = new ThreadPoolExecutor(1, 1, 0, TimeUnit.SECONDS, new LinkedBlockingQueue<>(), factory);
            try {
                setRequest();
                assertEquals(MARKER, await(pool.submit(SpringMvcTaskExecutorContextTest::marker)));
                Context.reset();
                assertNull(await(pool.submit(Context::get)));
            } finally {
                pool.shutdownNow();
            }
        }
    }

    private static ThreadFactory virtualBuilderFactory() throws Exception {
        if (Runtime.version().feature() < 21) {
            return Executors.defaultThreadFactory();
        }
        Object builder = Thread.class.getMethod("ofVirtual").invoke(null);
        Method unstarted = Class.forName("java.lang.Thread$Builder").getMethod("unstarted", Runnable.class);
        return task -> {
            try {
                return (Thread) unstarted.invoke(builder, task);
            } catch (ReflectiveOperationException failure) {
                throw new AssertionError(failure);
            }
        };
    }

    private static void assertEntries(AsyncTaskExecutor executor) throws Exception {
        var observed = new CompletableFuture<String>();
        executor.execute(() -> observed.complete(marker()));
        assertEquals(MARKER, await(observed));
        assertEquals(MARKER, await(executor.submit(SpringMvcTaskExecutorContextTest::marker)));
        await(executor.submit(() -> assertEquals(MARKER, marker())));
        if (!SpringVersion.getVersion().startsWith("5.")) {
            Method callable = AsyncTaskExecutor.class.getMethod("submitCompletable", Callable.class);
            Method runnable = AsyncTaskExecutor.class.getMethod("submitCompletable", Runnable.class);
            assertEquals(MARKER, await((Future<?>)
                    callable.invoke(executor, (Callable<String>) SpringMvcTaskExecutorContextTest::marker)));
            await((Future<?>) runnable.invoke(executor, (Runnable) () -> assertEquals(MARKER, marker())));
        }
    }

    private static void setRequest() {
        Context.set(new SpringMVCContextObject(
                "GET",
                new StringBuffer("http://localhost/test"),
                "127.0.0.1",
                Map.of("marker", new String[] {MARKER}),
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
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
            throw new AssertionError(interrupted);
        }
    }

    @Configuration
    @EnableAsync
    static class AsyncConfiguration {
        @Bean
        AsyncService asyncService() {
            return new AsyncService();
        }
    }

    static class AsyncService {
        @Async
        public void runVoid(CompletableFuture<String> result) {
            result.complete(marker());
        }

        @Async
        public Future<String> runFuture() {
            return CompletableFuture.completedFuture(marker());
        }

        @Async
        public CompletableFuture<String> runCompletable() {
            return CompletableFuture.completedFuture(marker());
        }

        @Async
        @EventListener
        public void onEvent(AsyncEvent event) {
            event.result().complete(marker());
        }

        @Async
        public CompletableFuture<Map<String, String>> scanInputs() {
            return CompletableFuture.completedFuture(scanBody());
        }
    }

    record AsyncEvent(CompletableFuture<String> result) {}

    @RestController
    static class ScanController {
        private final AsyncService service;

        ScanController(AsyncService service) {
            this.service = service;
        }

        @PostMapping("/scan-check")
        public void check(@RequestBody Map<String, String> body) throws Exception {
            var synchronous = scanBody();
            assertEquals(".marker", synchronous.get("body-marker"));
            assertEquals(synchronous, await(service.scanInputs()));
        }
    }

    private static Map<String, String> scanBody() {
        assertFalse(SkipVulnerabilityScanDecider.shouldSkipVulnerabilityScan(Context.get()));
        return new StringsFromContext(Context.get()).getAll().get("body");
    }
}
