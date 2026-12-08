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
import java.util.HashMap;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.Test;
import org.reactivestreams.Subscription;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseCookie;
import org.springframework.http.server.reactive.ServerHttpRequest;
import org.springframework.http.server.reactive.ServerHttpResponse;
import org.springframework.mock.http.server.reactive.MockServerHttpRequest;
import org.springframework.mock.http.server.reactive.MockServerHttpResponse;
import org.springframework.web.server.adapter.HttpWebHandlerAdapter;
import reactor.core.publisher.BaseSubscriber;
import reactor.core.publisher.Mono;
import reactor.core.scheduler.Schedulers;

class WebFluxSidequestTest {
    @Test
    void scopesDemandAndCancellationAfterSubscription() throws Exception {
        var address = new InetSocketAddress("127.0.0.1", 1234);
        var resumedContext =
                new SpringWebfluxContextObject("GET", "/resumed", address, new HashMap<>(), Map.of(), Map.of());
        var workerContext =
                new SpringWebfluxContextObject("GET", "/other", address, new HashMap<>(), Map.of(), Map.of());
        var demandContext = new CompletableFuture<SpringWebfluxContextObject>();
        var cancellationContext = new CompletableFuture<SpringWebfluxContextObject>();
        var handler = Mono.defer(() -> Mono.<Void>never()
                .doOnRequest(count -> demandContext.complete((SpringWebfluxContextObject) Context.get()))
                .doOnCancel(() -> cancellationContext.complete((SpringWebfluxContextObject) Context.get())));
        var subscriber = new BaseSubscriber<Void>() {
            @Override
            protected void hookOnSubscribe(Subscription subscription) {
                // Request later, after the initial subscription scope has closed.
            }
        };
        var worker = Schedulers.newSingle("sidequest-demand-test");
        try {
            WebFluxRequestContext.resume(resumedContext, handler).subscribe(subscriber);
            Mono.fromRunnable(() -> {
                        Runnable restore = Context.openAsyncScope(workerContext, false);
                        try {
                            subscriber.request(1);
                            assertSame(workerContext, Context.get());
                            subscriber.cancel();
                            assertSame(workerContext, Context.get());
                        } finally {
                            restore.run();
                        }
                    })
                    .subscribeOn(worker)
                    .block(Duration.ofSeconds(5));
            assertSame(resumedContext, demandContext.get(5, TimeUnit.SECONDS));
            assertSame(resumedContext, cancellationContext.get(5, TimeUnit.SECONDS));
        } finally {
            subscriber.cancel();
            worker.dispose();
        }
    }

    @Test
    void emptyDecoyDropsStaleHeadersAndCookies() {
        var request = MockServerHttpRequest.get("/decoy").build();
        var response = new MockServerHttpResponse();
        response.getHeaders().setContentLength(100);
        response.getHeaders().set("Content-Encoding", "gzip");
        response.getHeaders().set("X-Content-Type-Options", "nosniff");
        response.addCookie(ResponseCookie.from("session", "upstream").build());
        var context = new SpringWebfluxContextObject(
                "GET", "/decoy", new InetSocketAddress("127.0.0.1", 1234), new HashMap<>(), Map.of(), Map.of());
        var adapter = new HttpWebHandlerAdapter(exchange -> Mono.error(new AssertionError("App handler ran")));
        Sidequest.useApi(new ReportingApiHTTP("", 1, null) {
            @Override
            public JsonObject fetchSidequestResponse(Object payload, long deadline) {
                return JsonParser.parseString("""
                        {"kind":"decoy","status":202}
                        """).getAsJsonObject();
            }
        });
        try {
            WebFluxSidequest.handle(adapter, request, response, context, "/decoy", new Settings(1000, 32768, 1))
                    .block(Duration.ofSeconds(5));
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
    void resumesWithTheOriginalFormAndRequestContextAfterAnUnsuccessfulSubmit() throws Exception {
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
        var subscribed = new CompletableFuture<Void>();
        var deferredValue = new CompletableFuture<String>();
        var adapter = new HttpWebHandlerAdapter(exchange -> Mono.empty()) {
            @Override
            public Mono<Void> handle(ServerHttpRequest req, ServerHttpResponse res) {
                assertTrue(WebFluxSidequest.isResuming());
                return Mono.defer(() -> {
                    assertSame(context, Context.get());
                    assertFalse(WebFluxSidequest.isResuming());
                    return Mono.fromCallable(() -> {
                                assertSame(context, Context.get());
                                return true;
                            })
                            .subscribeOn(worker)
                            .then(Mono.fromFuture(deferredValue)
                                    .doOnSubscribe(subscription -> subscribed.complete(null))
                                    .doOnNext(value -> assertSame(context, Context.get())))
                            .then(Mono.defer(() -> res.writeWith(
                                    req.getBody().publishOn(worker).map(buffer -> {
                                        assertSame(context, Context.get());
                                        return buffer;
                                    }))));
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
            var result = WebFluxSidequest.handle(
                            adapter, request, response, context, "/form", new Settings(1000, 32768, 1))
                    .toFuture();
            subscribed.get(5, TimeUnit.SECONDS);
            worker.schedule(() -> deferredValue.complete("ready"));
            result.get(5, TimeUnit.SECONDS);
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
