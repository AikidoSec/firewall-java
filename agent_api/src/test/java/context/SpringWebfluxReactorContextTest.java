package context;

import static dev.aikido.agent_api.helpers.UnixTimeMS.getUnixTimeMS;
import static org.junit.jupiter.api.Assertions.*;
import static utils.EmptyAPIResponses.emptyAPIResponse;

import dev.aikido.agent_api.SetRateLimitGroup;
import dev.aikido.agent_api.SetUser;
import dev.aikido.agent_api.ShouldBlockRequest;
import dev.aikido.agent_api.Track;
import dev.aikido.agent_api.background.cloud.api.APIResponse;
import dev.aikido.agent_api.background.cloud.api.events.CustomEvent;
import dev.aikido.agent_api.background.cloud.api.events.DetectedAttack;
import dev.aikido.agent_api.collectors.SQLCollector;
import dev.aikido.agent_api.context.Context;
import dev.aikido.agent_api.context.ContextObject;
import dev.aikido.agent_api.context.RouteMetadata;
import dev.aikido.agent_api.context.SpringWebfluxContextObject;
import dev.aikido.agent_api.storage.AttackQueue;
import dev.aikido.agent_api.storage.PendingHostnamesStore;
import dev.aikido.agent_api.storage.ServiceConfigStore;
import dev.aikido.agent_api.storage.routes.RoutesStore;
import dev.aikido.agent_api.vulnerabilities.StringsFromContext;
import dev.aikido.agent_api.vulnerabilities.sql_injection.SQLInjectionException;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.Callable;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Consumer;
import java.util.function.Function;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.junitpioneer.jupiter.SetEnvironmentVariable;
import org.reactivestreams.Publisher;
import org.reactivestreams.Subscriber;
import org.reactivestreams.Subscription;
import org.springframework.context.annotation.AnnotationConfigApplicationContext;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.http.server.reactive.ReactorHttpHandlerAdapter;
import org.springframework.mock.http.server.reactive.MockServerHttpRequest;
import org.springframework.mock.http.server.reactive.MockServerHttpResponse;
import org.springframework.scheduling.annotation.Async;
import org.springframework.scheduling.annotation.EnableAsync;
import org.springframework.scheduling.concurrent.ThreadPoolTaskExecutor;
import org.springframework.test.web.reactive.server.WebTestClient;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.reactive.config.EnableWebFlux;
import org.springframework.web.server.adapter.HttpWebHandlerAdapter;
import org.springframework.web.server.adapter.WebHttpHandlerBuilder;
import reactor.core.Disposable;
import reactor.core.Scannable;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Hooks;
import reactor.core.publisher.Mono;
import reactor.core.publisher.Sinks;
import reactor.core.scheduler.Scheduler;
import reactor.core.scheduler.Schedulers;
import reactor.netty.DisposableServer;
import reactor.netty.http.server.HttpServer;
import reactor.netty.resources.LoopResources;

class SpringWebfluxReactorContextTest {
    @ParameterizedTest
    @ValueSource(strings = {"handled-error", "committed-error", "committed-cancel", "uncommitted-cancel"})
    void reportsOnlyCommittedResponsesWhenHandlingEndsEarly(String outcome) {
        var failure = new IllegalStateException("Test response failure");
        var request = MockServerHttpRequest.get("/response-report-" + outcome).build();
        var response = new MockServerHttpResponse();
        var adapter = new HttpWebHandlerAdapter(exchange -> Mono.defer(() -> {
            if (outcome.equals("handled-error")) {
                return Mono.error(failure);
            }
            response.setStatusCode(HttpStatus.ACCEPTED);
            return switch (outcome) {
                case "committed-error" -> response.setComplete().then(Mono.error(failure));
                case "committed-cancel" -> response.setComplete().then(Mono.never());
                default -> Mono.never();
            };
        }));

        int routeCountBefore = RoutesStore.getRoutesAsList().length;
        var previous = new ContextObject();
        Runnable restore = Context.openAsyncScope(previous, true);
        try {
            PendingHostnamesStore.add("test.invalid", 80);
            var completion = adapter.handle(request, response);
            switch (outcome) {
                case "handled-error" -> {
                    completion.block(WAIT);
                    assertEquals(HttpStatus.INTERNAL_SERVER_ERROR, response.getStatusCode());
                }
                case "committed-error" ->
                    assertSame(failure, assertThrows(IllegalStateException.class, () -> completion.block(WAIT)));
                default -> completion.subscribe().dispose();
            }

            assertEquals(!outcome.equals("uncommitted-cancel"), response.isCommitted());
            if (outcome.startsWith("committed")) {
                var route = new RouteMetadata(
                        request.getURI().getPath(), request.getURI().toString(), "GET");
                assertEquals(1, RoutesStore.getRouteHits(route));
            } else {
                assertEquals(routeCountBefore, RoutesStore.getRoutesAsList().length);
            }
            assertSame(previous, Context.get());
            assertTrue(Context.isBypassed());
            assertEquals(Set.of(80), PendingHostnamesStore.getPorts("test.invalid"));
        } finally {
            restore.run();
        }
    }

    private static final Duration WAIT = Duration.ofSeconds(5);
    private static final String USER_HOOK = "test.userHook";
    private final ExecutorService executor = Executors.newSingleThreadExecutor();
    private final Scheduler fromExecutor = Schedulers.fromExecutorService(executor);
    private final Scheduler worker = Schedulers.newSingle("request-worker");
    private final CompletableFuture<Void> customSchedulerRestored = new CompletableFuture<>();
    private final Scheduler withoutScheduleHook = new Scheduler() {
        @Override
        public Disposable schedule(Runnable task) {
            var submitted = executor.submit(() -> {
                var foreign = new ContextObject();
                Runnable restore = Context.openAsyncScope(foreign, true);
                try {
                    task.run();
                    assertSame(foreign, Context.get());
                    assertTrue(Context.isBypassed());
                    customSchedulerRestored.complete(null);
                } catch (Throwable failure) {
                    customSchedulerRestored.completeExceptionally(failure);
                } finally {
                    restore.run();
                }
            });
            return () -> submitted.cancel(false);
        }

        @Override
        public Worker createWorker() {
            throw new AssertionError("expected Reactor's callable subscribeOn fast path");
        }
    };
    private final LoopResources loops = LoopResources.create("request-loop", 1, true);
    private final AtomicReference<Thread> eventLoop = new AtomicReference<>();
    private final AtomicInteger hookCalls = new AtomicInteger();
    private final AtomicInteger scheduleCalls = new AtomicInteger();
    private final CountDownLatch waitingForCancel = new CountDownLatch(1);
    private final CompletableFuture<String> cancelled = new CompletableFuture<>();
    private final Sinks.One<String> shared = Sinks.one();
    private final CountDownLatch sharedSubscribers = new CountDownLatch(2);
    private final Sinks.One<String> startupSource = Sinks.one();
    private final CompletableFuture<String> startupFuture = new CompletableFuture<>();
    private final ConcurrentLinkedQueue<Consumer<String>> startupListeners = new ConcurrentLinkedQueue<>();
    private final Map<String, Publisher<String>> startupPipelines = assembleStartupPipelines();
    private final CountDownLatch startupSubscribers = new CountDownLatch(2);

    private Map<String, Publisher<String>> assembleStartupPipelines() {
        var source = startupSource.asMono();
        var flux = withoutLift(source.flux());
        return Map.of(
                "cache", withoutLift(source.cache()),
                "share", withoutLift(source.share()),
                "replay", withoutLift(withoutLift(flux.replay(1)).autoConnect()),
                "publish", withoutLift(withoutLift(flux.publish()).refCount()),
                "future", withoutLift(Mono.fromFuture(startupFuture)),
                "completion-stage", withoutLift(Mono.fromCompletionStage(startupFuture)),
                "mono-create", withoutLift(Mono.<String>create(sink -> startupListeners.add(sink::success))),
                "flux-create", withoutLift(Flux.<String>create(sink -> startupListeners.add(sink::next))),
                "flux-push", withoutLift(Flux.<String>push(sink -> startupListeners.add(sink::next))));
    }

    @SuppressWarnings("unchecked")
    private static <P extends Publisher<String>> P withoutLift(P publisher) {
        // Other tests can have installed the hook already. Keep the same operator chain
        // a startup bean would have had, by stripping the lift at each assembly step.
        if (publisher.getClass().getSimpleName().contains("Lift")) {
            return (P) Scannable.from(publisher).scan(Scannable.Attr.PARENT);
        }
        return publisher;
    }

    private final Sinks.One<String> inlineSink = Sinks.one();
    private final CountDownLatch inlineSubscribed = new CountDownLatch(1);
    private final AtomicReference<Subscriber<? super String>> externalSubscriber = new AtomicReference<>();
    // Model a startup-assembled adapter even when another test has already installed the hook.
    private final Publisher<String> externalSource = subscriber -> {
        externalSubscriber.set(subscriber);
        subscriber.onSubscribe(new Subscription() {
            @Override
            public void request(long demand) {
                inlineSubscribed.countDown();
            }

            @Override
            public void cancel() {}
        });
    };
    private final Flux<String> adaptedFlux = Hooks.convertToFluxBypassingHooks(externalSource);
    private final Mono<String> adaptedMono = Hooks.convertToMonoBypassingHooks(externalSource, true);
    // Assembled before the first request installs Zen's hook. Reactor's callable
    // subscribeOn fast path runs the computation before emitting a value.
    private final Mono<ContextObject> preassembledCallable = Mono.fromCallable(Context::get);
    private final Mono<ContextObject> preassembled = preassembledCallable.subscribeOn(Schedulers.boundedElastic());
    private final Mono<ContextObject> preassembledWithoutScheduleHook =
            preassembledCallable.subscribeOn(withoutScheduleHook);
    private final Mono<ContextObject> inlineCallable =
            adaptedFlux.flatMap(ignored -> preassembledCallable).next();
    private AnnotationConfigApplicationContext spring;
    private DisposableServer server;
    private WebTestClient client;
    private boolean wasBlocking;

    @BeforeEach
    void setUp() {
        wasBlocking = ServiceConfigStore.getConfig().isBlockingEnabled();
        ServiceConfigStore.updateFromAPIResponse(emptyAPIResponse);
        ServiceConfigStore.updateBlocking(true);
        Hooks.onEachOperator(USER_HOOK, publisher -> {
            hookCalls.incrementAndGet();
            return publisher;
        });
        Schedulers.onScheduleHook(USER_HOOK, task -> () -> {
            scheduleCalls.incrementAndGet();
            task.run();
        });
        spring = new AnnotationConfigApplicationContext();
        spring.register(WebConfiguration.class);
        spring.registerBean(RequestController.class, () -> new RequestController(spring.getBean(AsyncWork.class)));
        spring.refresh();
        var handler = new ReactorHttpHandlerAdapter(WebHttpHandlerBuilder.applicationContext(spring)
                .filter((exchange, chain) -> {
                    eventLoop.set(Thread.currentThread());
                    if (Context.get() != null) {
                        SetUser.setUser(new SetUser.UserObject("webflux-user", "WebFlux user"));
                        SetRateLimitGroup.setRateLimitGroup("webflux-group");
                        ShouldBlockRequest.shouldBlockRequest();
                    }
                    return chain.filter(exchange).contextWrite(context -> context.put("test.userKey", "user-value"));
                })
                .build());
        server = HttpServer.create()
                .host("127.0.0.1")
                .runOn(loops, false)
                .handle(handler)
                .bindNow(WAIT);
        client = WebTestClient.bindToServer()
                .baseUrl("http://127.0.0.1:" + server.port())
                .responseTimeout(WAIT)
                .build();
        // Install Zen's hook, then assemble some publishers outside any request below.
        client.get().uri("/probe/complete").exchange().expectStatus().isOk();
    }

    @AfterEach
    void tearDown() {
        if (server != null) {
            server.disposeNow(WAIT);
        }
        loops.disposeLater(Duration.ZERO, WAIT).block(WAIT);
        fromExecutor.dispose();
        worker.dispose();
        if (spring != null) {
            spring.close();
        }
        Hooks.resetOnEachOperator(USER_HOOK);
        Schedulers.resetOnScheduleHook(USER_HOOK);
        Context.reset();
        AttackQueue.clear();
        ServiceConfigStore.updateFromAPIResponse(emptyAPIResponse);
        ServiceConfigStore.updateBlocking(wasBlocking);
    }

    @ParameterizedTest
    @ValueSource(strings = {"elastic", "parallel", "single", "executor"})
    void scopesBothSchedulerHopsAndSharesControllerAndFilterState(String scheduler) {
        post("/hop/" + scheduler, "request-body")
                .expectStatus()
                .isOk()
                .expectBody(String.class)
                .isEqualTo("request-body");
        assertTrue(hookCalls.get() > 0);
        assertTrue(scheduleCalls.get() > 0);
        assertCleanThreads();
    }

    @Test
    void blocksTheSameBodyDerivedSqlOperationBeforeAndAfterSubscribeOn() throws InterruptedException {
        // The fixed, read-only query exercises the real JDBC scanner without sending SQL to a database.
        AttackQueue.clear();
        for (String mode : List.of("sync", "async", "dependent-stage")) {
            post("/sql/" + mode, "* FROM pets")
                    .expectStatus()
                    .is5xxServerError()
                    .expectBody(String.class)
                    .isEqualTo("blocked");
            assertEquals(1, AttackQueue.getSize());
            var event = assertInstanceOf(DetectedAttack.DetectedAttackEvent.class, AttackQueue.get());
            assertEquals("body", event.attack().source());
            assertTrue(event.attack().blocked());
        }
        assertCleanThreads();
    }

    @Test
    void overlappingRequestsOnOneEventLoopUseTheirOwnContextWhenSharedSourceSignals() throws Exception {
        var first = CompletableFuture.supplyAsync(() -> post("/shared", "first")
                .expectStatus()
                .isOk()
                .expectBody(String.class)
                .returnResult()
                .getResponseBody());
        var second = CompletableFuture.supplyAsync(() -> post("/shared", "second")
                .expectStatus()
                .isOk()
                .expectBody(String.class)
                .returnResult()
                .getResponseBody());
        assertTrue(sharedSubscribers.await(WAIT.toMillis(), TimeUnit.MILLISECONDS));
        var foreign = new ContextObject();
        Runnable restore = Context.openAsyncScope(foreign, true);
        try {
            PendingHostnamesStore.add("test.invalid", 80);
            assertEquals(Sinks.EmitResult.OK, shared.tryEmitValue("go"));
            assertSame(foreign, Context.get());
            assertTrue(Context.isBypassed());
            assertEquals(Set.of(80), PendingHostnamesStore.getPorts("test.invalid"));
        } finally {
            restore.run();
        }
        assertEquals("first", first.get(WAIT.toMillis(), TimeUnit.MILLISECONDS));
        assertEquals("second", second.get(WAIT.toMillis(), TimeUnit.MILLISECONDS));
        assertCleanThreads();
    }

    @Test
    void restoresWorkerAfterErrorAndTimeout() {
        for (String signal : List.of("error", "timeout")) {
            client.get()
                    .uri("/probe/" + signal)
                    .exchange()
                    .expectStatus()
                    .isOk()
                    .expectBody(String.class)
                    .isEqualTo(signal);
            assertCleanThreads();
        }
    }

    @ParameterizedTest
    @ValueSource(
            strings = {
                "cache",
                "share",
                "replay",
                "publish",
                "future",
                "completion-stage",
                "mono-create",
                "flux-create",
                "flux-push"
            })
    void startupPipelineDeliversInlineUnderEachWaitingRequestsContext(String pipeline) throws Exception {
        var first = CompletableFuture.runAsync(() -> post("/startup/" + pipeline + "/first", "first")
                .expectStatus()
                .isOk()
                .expectBody(String.class)
                .isEqualTo("first"));
        var second = CompletableFuture.runAsync(() -> post("/startup/" + pipeline + "/second", "second")
                .expectStatus()
                .isOk()
                .expectBody(String.class)
                .isEqualTo("second"));
        assertTrue(startupSubscribers.await(WAIT.toMillis(), TimeUnit.MILLISECONDS));
        server.channel().eventLoop().submit(() -> {}).get(WAIT.toMillis(), TimeUnit.MILLISECONDS);

        var emitter = new ContextObject();
        Runnable restore = Context.openAsyncScope(emitter, true);
        try {
            PendingHostnamesStore.add("test.invalid", 80);
            switch (pipeline) {
                case "future", "completion-stage" -> assertTrue(startupFuture.complete("go"));
                case "mono-create", "flux-create", "flux-push" -> {
                    assertEquals(2, startupListeners.size());
                    startupListeners.forEach(listener -> listener.accept("go"));
                }
                default -> assertEquals(Sinks.EmitResult.OK, startupSource.tryEmitValue("go"));
            }
            assertSame(emitter, Context.get());
            assertTrue(Context.isBypassed());
            assertEquals(Set.of(80), PendingHostnamesStore.getPorts("test.invalid"));
        } finally {
            restore.run();
        }
        CompletableFuture.allOf(first, second).get(WAIT.toMillis(), TimeUnit.MILLISECONDS);
        assertCleanThreads();
    }

    @ParameterizedTest
    @ValueSource(strings = {"sink", "flux-adapter", "mono-adapter", "callable"})
    void scopesTheFirstCallbackAfterAnInlineSource(String source) throws Exception {
        var response = CompletableFuture.supplyAsync(() -> post("/inline/" + source, "receiver")
                .expectStatus()
                .isOk()
                .expectBody(String.class)
                .returnResult()
                .getResponseBody());
        assertTrue(inlineSubscribed.await(WAIT.toMillis(), TimeUnit.MILLISECONDS));
        // Demand can be signalled before the sink finishes registering its subscriber.
        server.channel().eventLoop().submit(() -> {}).get(WAIT.toMillis(), TimeUnit.MILLISECONDS);
        var emitter = new ContextObject();
        Runnable restore = Context.openAsyncScope(emitter, true);
        try {
            PendingHostnamesStore.add("test.invalid", 80);
            if (source.equals("sink")) {
                assertEquals(Sinks.EmitResult.OK, inlineSink.tryEmitValue("go"));
            } else {
                var subscriber = externalSubscriber.get();
                subscriber.onNext("go");
                subscriber.onComplete();
            }
            assertSame(emitter, Context.get());
            assertTrue(Context.isBypassed());
            assertEquals(Set.of(80), PendingHostnamesStore.getPorts("test.invalid"));
        } finally {
            restore.run();
        }
        assertEquals("receiver", response.get(WAIT.toMillis(), TimeUnit.MILLISECONDS));
        assertCleanThreads();
    }

    @ParameterizedTest
    @ValueSource(strings = {"flat-map", "subscribe-on", "custom-scheduler", "preassembled-custom-scheduler"})
    void keepsNativeCallableFastPaths(String mode) throws Exception {
        client.get()
                .uri("/callable/" + mode)
                .exchange()
                .expectStatus()
                .isOk()
                .expectBody(String.class)
                .isEqualTo("request");
        if (mode.endsWith("custom-scheduler")) {
            customSchedulerRestored.get(WAIT.toMillis(), TimeUnit.MILLISECONDS);
        }
        assertCleanThreads();
    }

    @Test
    void restoresWorkerAfterClientCancellation() throws Exception {
        var stream =
                client.get().uri("/cancel").exchange().expectStatus().isOk().returnResult(String.class);
        var subscription = stream.getResponseBody().subscribe();
        assertTrue(waitingForCancel.await(WAIT.toMillis(), TimeUnit.MILLISECONDS));
        subscription.dispose();
        assertEquals("/cancel", cancelled.get(WAIT.toMillis(), TimeUnit.MILLISECONDS));
        assertCleanThreads();
    }

    @Test
    void carriesBypassAcrossReactorAndExecutorHops() {
        ServiceConfigStore.updateFromAPIResponse(new APIResponse(
                true,
                "",
                getUnixTimeMS(),
                List.of(),
                List.of(),
                List.of("127.0.0.1"),
                false,
                null,
                true,
                false,
                List.of(),
                0));
        client.get()
                .uri("/bypass")
                .exchange()
                .expectStatus()
                .isOk()
                .expectBody(String.class)
                .isEqualTo("bypassed");
        assertCleanThreads();
    }

    @Test
    void executorAndSpringAsyncUseDetachedSnapshotsAndRestoreNestedScopes() {
        post("/executors", "executor-body")
                .expectStatus()
                .isOk()
                .expectBody(String.class)
                .isEqualTo("executor-body");
        assertCleanThreads();
    }

    @Test
    void propagatesToPreassembledCallableAndConcurrentParallelRails() {
        post("/rails", "rail-body")
                .expectStatus()
                .isOk()
                .expectBody(String.class)
                .isEqualTo("rail-body");
        assertCleanThreads();
    }

    @Test
    @SetEnvironmentVariable(key = "AIKIDO_TOKEN", value = "token")
    @SetEnvironmentVariable(key = "AIKIDO_LOG_LEVEL", value = "trace")
    void tracksWithTheRequestUserAfterASchedulerHop() throws InterruptedException {
        AttackQueue.clear();
        client.get().uri("/track").exchange().expectStatus().isOk();
        assertEquals(1, AttackQueue.getSize());
        var event = assertInstanceOf(CustomEvent.CustomEventEvent.class, AttackQueue.get());
        assertEquals("webflux-event", event.name());
        assertEquals("/track", event.request().route());
        assertEquals("webflux-user", event.user().id());
        assertCleanThreads();
    }

    private WebTestClient.ResponseSpec post(String path, String body) {
        return client.post()
                .uri(path)
                .contentType(MediaType.APPLICATION_JSON)
                .bodyValue(Map.of("value", body))
                .exchange();
    }

    private void assertCleanThreads() {
        Runnable check = () -> {
            assertNull(Context.get());
            assertFalse(Context.isBypassed());
            assertTrue(PendingHostnamesStore.getPorts("test.invalid").isEmpty());
        };
        var checked = new CompletableFuture<Void>();
        server.channel().eventLoop().execute(() -> {
            try {
                assertSame(eventLoop.get(), Thread.currentThread());
                check.run();
                checked.complete(null);
            } catch (AssertionError failure) {
                checked.completeExceptionally(failure);
            }
        });
        Mono.fromFuture(checked).block(WAIT);
        Mono.fromRunnable(check).subscribeOn(worker).block(WAIT);
    }

    private static String bodySource(String value) {
        return new StringsFromContext(Context.get()).getAll().get("body").get(value);
    }

    @Configuration(proxyBeanMethods = false)
    @EnableWebFlux
    @EnableAsync
    static class WebConfiguration {
        @Bean
        AsyncWork asyncWork() {
            return new AsyncWork();
        }

        @Bean
        ThreadPoolTaskExecutor taskExecutor() {
            var executor = new ThreadPoolTaskExecutor();
            executor.setCorePoolSize(1);
            executor.setMaxPoolSize(1);
            return executor;
        }
    }

    static class AsyncWork {
        @Async
        public CompletableFuture<ContextObject> context() {
            return CompletableFuture.completedFuture(Context.get());
        }
    }

    @RestController
    class RequestController {
        private final AsyncWork async;

        RequestController(AsyncWork async) {
            this.async = async;
        }

        @PostMapping("/hop/{scheduler}")
        Mono<String> hop(@PathVariable("scheduler") String name, @RequestBody Map<String, String> body) {
            Scheduler scheduler = switch (name) {
                case "elastic" -> Schedulers.boundedElastic();
                case "parallel" -> Schedulers.parallel();
                case "single" -> Schedulers.single();
                default -> fromExecutor;
            };
            String value = body.get("value");
            var request = assertInstanceOf(SpringWebfluxContextObject.class, Context.get());
            Thread caller = Thread.currentThread();
            return Mono.deferContextual(context -> {
                        assertEquals("user-value", context.get("test.userKey"));
                        assertNotSame(caller, Thread.currentThread());
                        assertSame(request, Context.get());
                        return Mono.fromSupplier(() -> bodySource(value));
                    })
                    .subscribeOn(scheduler)
                    .publishOn(worker)
                    .doOnNext(
                            path -> assertTrue(Thread.currentThread().getName().startsWith("request-worker")))
                    .publishOn(scheduler)
                    .doOnNext(path -> {
                        assertFalse(Thread.currentThread().getName().startsWith("request-worker"));
                        assertSame(request, Context.get());
                    })
                    .delayElement(Duration.ofMillis(1))
                    .map(path -> {
                        assertNotNull(path);
                        assertSame(request, Context.get());
                        assertEquals("webflux-user", request.getUser().id());
                        assertEquals("webflux-group", request.getRateLimitGroup());
                        assertTrue(request.middlewareExecuted());
                        return value;
                    });
        }

        @PostMapping("/rails")
        Mono<String> rails(@RequestBody Map<String, String> body) {
            var request = Context.get();
            var value = body.get("value");
            return preassembled
                    .switchIfEmpty(Mono.error(new IllegalStateException("missing preassembled context")))
                    .flatMapMany(observed -> {
                        assertSame(request, observed);
                        return Flux.range(0, 16)
                                .parallel(2)
                                .runOn(Schedulers.parallel())
                                .map(ignored -> {
                                    assertSame(request, Context.get());
                                    assertNotNull(bodySource(value));
                                    return value;
                                })
                                .sequential();
                    })
                    .last();
        }

        @PostMapping("/sql/{mode}")
        Mono<String> sql(@PathVariable("mode") String mode, @RequestBody Map<String, String> body) {
            Mono<String> query = Mono.fromCallable(() -> {
                assertNotNull(bodySource(body.get("value")));
                SQLCollector.report("SELECT * FROM pets;", "postgresql", "prepareStatement");
                return "allowed";
            });
            if (mode.equals("dependent-stage")) {
                return Mono.fromFuture(
                        CompletableFuture.supplyAsync(() -> body.get("value")).thenApplyAsync(value -> {
                            assertNotNull(bodySource(value));
                            SQLCollector.report("SELECT * FROM pets;", "postgresql", "prepareStatement");
                            return "allowed";
                        }));
            }
            return mode.equals("async") ? query.subscribeOn(Schedulers.boundedElastic()) : query;
        }

        @ExceptionHandler(SQLInjectionException.class)
        ResponseEntity<String> blocked() {
            assertNotNull(bodySource("* FROM pets"));
            return ResponseEntity.status(HttpStatus.INTERNAL_SERVER_ERROR).body("blocked");
        }

        @PostMapping("/shared")
        Mono<String> shared(@RequestBody Map<String, String> body) {
            var request = Context.get();
            return shared.asMono()
                    .doOnSubscribe(subscription -> sharedSubscribers.countDown())
                    .publishOn(worker)
                    .map(ignored -> {
                        assertSame(request, Context.get());
                        assertNotNull(bodySource(body.get("value")));
                        return body.get("value");
                    });
        }

        @PostMapping("/startup/{pipeline}/{id}")
        Mono<String> startupPipeline(@PathVariable("pipeline") String pipeline, @RequestBody Map<String, String> body) {
            var receiver = Context.get();
            Function<String, String> check = ignored -> {
                String value = body.get("value");
                return Context.get() == receiver && !Context.isBypassed() && bodySource(value) != null
                        ? value
                        : "wrong request context";
            };
            Publisher<String> source = startupPipelines.get(pipeline);
            Mono<String> result = source instanceof Mono<String> mono
                    ? mono.map(check)
                    : Flux.from(source).map(check).next();
            return result.doOnRequest(demand -> startupSubscribers.countDown());
        }

        @PostMapping("/inline/{source}")
        Mono<String> inline(@PathVariable("source") String source, @RequestBody Map<String, String> body) {
            var receiver = Context.get();
            Function<String, String> check = ignored ->
                    Context.get() == receiver && !Context.isBypassed() && bodySource(body.get("value")) != null
                            ? body.get("value")
                            : "wrong context";
            return switch (source) {
                case "sink" -> inlineSink.asMono().map(check).doOnRequest(demand -> inlineSubscribed.countDown());
                case "flux-adapter" -> adaptedFlux.map(check).next();
                case "callable" ->
                    inlineCallable.map(observed -> {
                        assertSame(receiver, observed);
                        return check.apply("go");
                    });
                default -> adaptedMono.map(check);
            };
        }

        @GetMapping("/callable/{mode}")
        Mono<String> callable(@PathVariable("mode") String mode) {
            var request = Context.get();
            Thread caller = Thread.currentThread();
            Mono<String> computation = Mono.fromCallable(() -> {
                assertSame(request, Context.get());
                assertFalse(Context.isBypassed());
                assertNotSame(caller, Thread.currentThread());
                return "request";
            });
            assertInstanceOf(Callable.class, computation);
            return switch (mode) {
                case "flat-map" ->
                    Flux.range(1, 2)
                            .publishOn(worker)
                            .flatMap(ignored -> computation)
                            .last();
                case "custom-scheduler" -> computation.subscribeOn(withoutScheduleHook);
                case "preassembled-custom-scheduler" ->
                    preassembledWithoutScheduleHook.map(observed -> {
                        assertSame(request, observed);
                        assertFalse(Context.isBypassed());
                        return "request";
                    });
                default -> computation.subscribeOn(worker);
            };
        }

        @GetMapping("/probe/{signal}")
        Mono<String> probe(@PathVariable("signal") String signal) {
            if (signal.equals("timeout")) {
                return Mono.<String>never()
                        .timeout(Duration.ofMillis(10), worker)
                        .onErrorResume(
                                TimeoutException.class,
                                failure -> Mono.fromSupplier(() -> {
                                    assertEquals("/probe/timeout", Context.get().getRoute());
                                    return "timeout";
                                }));
            }
            return Mono.fromCallable(() -> {
                        assertEquals("/probe/" + signal, Context.get().getRoute());
                        PendingHostnamesStore.add("test.invalid", 443);
                        if (signal.equals("error")) {
                            throw new IllegalStateException("error");
                        }
                        return signal;
                    })
                    .subscribeOn(worker)
                    .onErrorResume(IllegalStateException.class, error -> {
                        assertEquals("/probe/error", Context.get().getRoute());
                        return Mono.just(error.getMessage());
                    });
        }

        @GetMapping(value = "/cancel", produces = MediaType.TEXT_EVENT_STREAM_VALUE)
        Flux<String> cancel() {
            return Flux.concat(Mono.just("started"), Mono.<String>never())
                    .subscribeOn(worker)
                    .doOnRequest(amount -> {
                        assertEquals("/cancel", Context.get().getRoute());
                        waitingForCancel.countDown();
                    })
                    .doOnCancel(() -> cancelled.complete(Context.get().getRoute()));
        }

        @GetMapping("/bypass")
        Mono<String> bypass() {
            return Mono.fromCallable(() -> {
                        assertNull(Context.get());
                        assertTrue(Context.isBypassed());
                        return "bypassed";
                    })
                    .subscribeOn(worker)
                    .flatMap(result -> Mono.fromFuture(CompletableFuture.supplyAsync(() -> {
                        assertNull(Context.get());
                        assertTrue(Context.isBypassed());
                        return result;
                    })));
        }

        @GetMapping("/track")
        Mono<Void> track() {
            return Mono.<Void>fromRunnable(() -> Track.track("webflux-event")).subscribeOn(worker);
        }

        @PostMapping("/executors")
        Mono<String> executors(@RequestBody Map<String, String> body) {
            var request = Context.get();
            var value = body.get("value");
            return Mono.fromFuture(async.context()).flatMap(copy -> {
                assertNotSame(request, copy);
                assertTrue(new StringsFromContext(copy).getAll().get("body").containsKey(value));
                assertSame(request, Context.get());
                return Mono.fromFuture(CompletableFuture.supplyAsync(() -> {
                    var snapshot = Context.get();
                    assertNotSame(request, snapshot);
                    assertNotNull(bodySource(value));
                    try {
                        return executor.submit(() -> {
                                    assertNotSame(snapshot, Context.get());
                                    assertNotNull(bodySource(value));
                                    return value;
                                })
                                .get(WAIT.toMillis(), TimeUnit.MILLISECONDS);
                    } catch (Exception failure) {
                        throw new IllegalStateException(failure);
                    } finally {
                        assertSame(snapshot, Context.get());
                    }
                }));
            });
        }
    }
}
