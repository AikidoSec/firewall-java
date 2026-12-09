package dev.aikido.agent.wrappers.sidequest;

import static org.junit.jupiter.api.Assertions.*;

import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import dev.aikido.agent_api.background.cloud.api.ReportingApiHTTP;
import dev.aikido.agent_api.context.Context;
import dev.aikido.agent_api.context.SpringWebfluxContextObject;
import dev.aikido.agent_api.sidequest.Sidequest;
import dev.aikido.agent_api.storage.SidequestWatchlist.Settings;
import java.net.InetSocketAddress;
import java.time.Duration;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.stream.Stream;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.MethodSource;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseCookie;
import org.springframework.http.server.reactive.ServerHttpRequest;
import org.springframework.http.server.reactive.ServerHttpResponse;
import org.springframework.http.server.reactive.ServerHttpResponseDecorator;
import org.springframework.mock.http.server.reactive.MockServerHttpRequest;
import org.springframework.mock.http.server.reactive.MockServerHttpResponse;
import org.springframework.util.MultiValueMap;
import org.springframework.web.server.adapter.HttpWebHandlerAdapter;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;
import reactor.core.publisher.Sinks;
import reactor.core.scheduler.Schedulers;

class WebFluxSidequestTest {
    @Test
    void usesTheConfiguredConcurrencyLimitInsteadOfAnEightWorkerCeiling() throws Exception {
        int limit = 9;
        var lookupsStarted = new CountDownLatch(limit);
        var releaseLookups = new CountDownLatch(1);
        var lookups = new AtomicInteger();
        var appCalls = new AtomicInteger();
        var settings = new Settings(10_000, 32768, limit);
        var address = new InetSocketAddress("127.0.0.1", 1234);
        var handler = new HttpWebHandlerAdapter(exchange -> {
            appCalls.incrementAndGet();
            return Mono.empty();
        });
        Sidequest.useApi(new ReportingApiHTTP("", 1, null) {
            @Override
            public JsonObject fetchSidequestResponse(Object payload, long deadline) {
                lookups.incrementAndGet();
                lookupsStarted.countDown();
                try {
                    assertTrue(releaseLookups.await(5, TimeUnit.SECONDS));
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                    return null;
                }
                return JsonParser.parseString("{\"kind\":\"decoy\",\"status\":202}")
                        .getAsJsonObject();
            }
        });
        var pending = new ArrayList<CompletableFuture<Void>>();
        try {
            for (int i = 0; i < limit; i++) {
                var context =
                        new SpringWebfluxContextObject("GET", "/decoy", address, new HashMap<>(), Map.of(), Map.of());
                pending.add(WebFluxSidequest.handle(
                                handler,
                                MockServerHttpRequest.get("/decoy").build(),
                                new MockServerHttpResponse(),
                                context,
                                "/decoy",
                                settings)
                        .toFuture());
            }
            assertTrue(lookupsStarted.await(5, TimeUnit.SECONDS), "The ninth lookup never reached the API");

            var context = new SpringWebfluxContextObject("GET", "/decoy", address, new HashMap<>(), Map.of(), Map.of());
            var request = MockServerHttpRequest.get("/decoy").build();
            WebFluxSidequest.handle(handler, request, new MockServerHttpResponse(), context, "/decoy", settings)
                    .block(Duration.ofSeconds(2));
            assertEquals(limit, lookups.get());
            assertEquals(1, appCalls.get());

            releaseLookups.countDown();
            for (var result : pending) {
                result.get(5, TimeUnit.SECONDS);
            }
            var response = new MockServerHttpResponse();
            WebFluxSidequest.handle(handler, request, response, context, "/decoy", settings)
                    .block(Duration.ofSeconds(2));
            assertEquals(202, response.getRawStatusCode());
            assertEquals(limit + 1, lookups.get());
            assertEquals(1, appCalls.get());
        } finally {
            releaseLookups.countDown();
            pending.forEach(result -> result.cancel(true));
            Sidequest.useApi(null);
        }
    }

    @Test
    void sharedPublisherDoesNotInstallTheResumedRequestContextForOtherSubscribers() throws Exception {
        var address = new InetSocketAddress("127.0.0.1", 1234);
        var resumedContext =
                new SpringWebfluxContextObject("GET", "/resumed", address, new HashMap<>(), Map.of(), Map.of());
        var request = MockServerHttpRequest.get("/resumed").build();
        var sink = Sinks.many().multicast().<String>directBestEffort();
        var firstSubscribed = new CompletableFuture<Flux<String>>();
        var otherSubscriberSawContext = new CompletableFuture<Boolean>();
        var handler = new HttpWebHandlerAdapter(exchange -> Mono.empty()) {
            @Override
            public Mono<Void> handle(ServerHttpRequest req, ServerHttpResponse res) {
                var shared = sink.asFlux().map(value -> value).share();
                return Mono.fromDirect(subscriber -> {
                    shared.take(1).then().subscribe(subscriber);
                    firstSubscribed.complete(shared);
                });
            }
        };
        Sidequest.useApi(new ReportingApiHTTP("", 1, null) {
            @Override
            public JsonObject fetchSidequestResponse(Object payload, long deadline) {
                return null;
            }
        });
        try {
            var result = WebFluxSidequest.handle(
                            handler,
                            request,
                            new MockServerHttpResponse(),
                            resumedContext,
                            "/resumed",
                            new Settings(1000, 32768, 1))
                    .toFuture();
            var shared = firstSubscribed.get(5, TimeUnit.SECONDS);
            Runnable restore = Context.openAsyncScope(null, false);
            try {
                shared.take(1).subscribe(value -> otherSubscriberSawContext.complete(Context.get() != null));
                sink.emitNext("shared value", Sinks.EmitFailureHandler.FAIL_FAST);
                assertFalse(otherSubscriberSawContext.get(5, TimeUnit.SECONDS));
                result.get(5, TimeUnit.SECONDS);
            } finally {
                restore.run();
                result.cancel(true);
            }
        } finally {
            Sidequest.useApi(null);
        }
    }

    @Test
    void emptyDecoyDropsStaleHeadersAndCookies() {
        var response = new MockServerHttpResponse();
        response.getHeaders().setContentLength(100);
        response.getHeaders().set("Content-Encoding", "gzip");
        response.getHeaders().set("X-Content-Type-Options", "nosniff");
        response.addCookie(ResponseCookie.from("session", "upstream").build());
        var adapter = new HttpWebHandlerAdapter(exchange -> Mono.error(new AssertionError("App handler ran")));
        serveEmptyDecoy();
        try {
            handleDecoy(adapter, response).block(Duration.ofSeconds(5));
            assertEquals(202, response.getRawStatusCode());
            assertEquals("", response.getBodyAsString().block(Duration.ofSeconds(5)));
            assertFalse(response.getHeaders().containsKey("Content-Length"));
            assertFalse(response.getHeaders().containsKey("Content-Encoding"));
            assertTrue(response.getCookies().isEmpty());
            assertEquals("nosniff", response.getHeaders().getFirst("X-Content-Type-Options"));
        } finally {
            Sidequest.useApi(null);
        }
    }

    @Test
    void resumesWithTheOriginalResponseWhenDecoyPreparationFails() {
        var response = new MockServerHttpResponse();
        response.setRawStatusCode(201);
        response.getHeaders().set("Content-Encoding", "gzip");
        var cookie = ResponseCookie.from("session", "upstream").build();
        response.addCookie(cookie);
        var preparationCalls = new AtomicInteger();
        var appCalls = new AtomicInteger();
        var decorated = new ServerHttpResponseDecorator(response) {
            @Override
            public MultiValueMap<String, ResponseCookie> getCookies() {
                preparationCalls.incrementAndGet();
                throw new NoSuchMethodError("Decoy preparation linkage failure");
            }
        };
        var adapter = new HttpWebHandlerAdapter(exchange -> Mono.empty()) {
            @Override
            public Mono<Void> handle(ServerHttpRequest req, ServerHttpResponse res) {
                appCalls.incrementAndGet();
                return res.setComplete();
            }
        };

        serveEmptyDecoy();
        try {
            handleDecoy(adapter, decorated).block(Duration.ofSeconds(5));
            assertEquals(1, preparationCalls.get());
            assertEquals(1, appCalls.get());
            assertEquals(201, response.getRawStatusCode());
            assertEquals("gzip", response.getHeaders().getFirst("Content-Encoding"));
            assertEquals(cookie, response.getCookies().getFirst("session"));
        } finally {
            Sidequest.useApi(null);
        }
    }

    @Test
    void doesNotResumeWhenDecoyWriteFailsAfterChangingTheResponse() {
        var response = new MockServerHttpResponse();
        var failure = new IllegalStateException("Decoy write failed");
        var decorated = new ServerHttpResponseDecorator(response) {
            @Override
            public Mono<Void> setComplete() {
                return Mono.error(failure);
            }
        };
        var appCalls = new AtomicInteger();
        var adapter = new HttpWebHandlerAdapter(exchange -> {
            appCalls.incrementAndGet();
            return Mono.empty();
        });

        serveEmptyDecoy();
        try {
            assertSame(
                    failure,
                    assertThrows(
                            IllegalStateException.class,
                            () -> handleDecoy(adapter, decorated).block(Duration.ofSeconds(5))));
            assertFalse(response.isCommitted());
            assertEquals(202, response.getRawStatusCode());
            assertEquals(0, appCalls.get());
        } finally {
            Sidequest.useApi(null);
        }
    }

    private static Mono<Void> handleDecoy(HttpWebHandlerAdapter adapter, ServerHttpResponse response) {
        var request = MockServerHttpRequest.get("/decoy").build();
        var context = new SpringWebfluxContextObject(
                "GET", "/decoy", new InetSocketAddress("127.0.0.1", 1234), new HashMap<>(), Map.of(), Map.of());
        return WebFluxSidequest.handle(adapter, request, response, context, "/decoy", new Settings(1000, 32768, 1));
    }

    private static void serveEmptyDecoy() {
        Sidequest.useApi(new ReportingApiHTTP("", 1, null) {
            @Override
            public JsonObject fetchSidequestResponse(Object payload, long deadline) {
                return JsonParser.parseString("""
                        {"kind":"decoy","status":202}
                        """).getAsJsonObject();
            }
        });
    }

    @ParameterizedTest
    @MethodSource("synchronousAppFailures")
    void signalsSynchronousAppFailureWhenResumingAfterALookupMiss(Throwable failure) throws Exception {
        var lookups = new AtomicInteger();
        var adapter = new HttpWebHandlerAdapter(exchange -> Mono.empty()) {
            @Override
            public Mono<Void> handle(ServerHttpRequest req, ServerHttpResponse res) {
                if (failure instanceof LinkageError linkageError) {
                    throw linkageError;
                }
                throw (RuntimeException) failure;
            }
        };
        Sidequest.useApi(new ReportingApiHTTP("", 1, null) {
            @Override
            public JsonObject fetchSidequestResponse(Object payload, long deadline) {
                lookups.incrementAndGet();
                return null;
            }
        });
        try {
            var result = handleDecoy(adapter, new MockServerHttpResponse()).toFuture();
            var signal = assertThrows(ExecutionException.class, () -> result.get(5, TimeUnit.SECONDS));
            if (failure instanceof LinkageError) {
                var wrapped = assertInstanceOf(IllegalStateException.class, signal.getCause());
                assertSame(failure, wrapped.getCause());
            } else {
                assertSame(failure, signal.getCause());
            }
            assertEquals(1, lookups.get());
        } finally {
            Sidequest.useApi(null);
        }
    }

    private static Stream<Throwable> synchronousAppFailures() {
        return Stream.of(
                new IllegalStateException("App handler failed before returning a publisher"),
                new NoSuchMethodError("App handler could not link a method"));
    }

    @Test
    void resumesWithTheOriginalFormAndInitialRequestContextAfterAnUnsuccessfulSubmit() {
        String body = "challenge=a%2Bb&extra=ignored";
        var request = MockServerHttpRequest.post("/form")
                .contentType(MediaType.APPLICATION_FORM_URLENCODED)
                .contentLength(body.length())
                .body(body);
        var response = new MockServerHttpResponse();
        var context = new SpringWebfluxContextObject(
                "POST", "/form", new InetSocketAddress("127.0.0.1", 1234), new HashMap<>(), Map.of(), Map.of());
        var submitted = new AtomicInteger();
        var worker = Schedulers.newSingle("sidequest-test");
        var adapter = new HttpWebHandlerAdapter(exchange -> Mono.empty()) {
            @Override
            public Mono<Void> handle(ServerHttpRequest req, ServerHttpResponse res) {
                assertTrue(WebFluxSidequest.isResuming());
                return Mono.defer(() -> {
                    assertSame(context, Context.get());
                    assertFalse(WebFluxSidequest.isResuming());
                    return res.writeWith(req.getBody().publishOn(worker));
                });
            }
        };
        Sidequest.useApi(new ReportingApiHTTP("", 1, null) {
            @Override
            public JsonObject fetchSidequestResponse(Object payload, long deadline) {
                return JsonParser.parseString("""
                        {"kind":"form","continuationId":"test","bodyFields":["challenge"]}
                        """).getAsJsonObject();
            }

            @Override
            public JsonObject submitSidequestForm(Object payload, long deadline) {
                submitted.incrementAndGet();
                return null;
            }
        });
        try {
            WebFluxSidequest.handle(adapter, request, response, context, "/form", new Settings(1000, 32768, 1))
                    .block(Duration.ofSeconds(5));
            assertEquals(1, submitted.get());
            assertEquals(body, response.getBodyAsString().block(Duration.ofSeconds(5)));
            assertTrue(Mono.fromCallable(() -> Context.get() == null && !Context.isBypassed())
                    .subscribeOn(worker)
                    .block(Duration.ofSeconds(5)));
        } finally {
            worker.dispose();
            Sidequest.useApi(null);
        }
    }
}
