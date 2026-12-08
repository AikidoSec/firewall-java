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
import org.springframework.http.MediaType;
import org.springframework.http.ResponseCookie;
import org.springframework.http.server.reactive.ServerHttpRequest;
import org.springframework.http.server.reactive.ServerHttpResponse;
import org.springframework.mock.http.server.reactive.MockServerHttpRequest;
import org.springframework.mock.http.server.reactive.MockServerHttpResponse;
import org.springframework.web.server.adapter.HttpWebHandlerAdapter;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;
import reactor.core.publisher.Sinks;
import reactor.core.scheduler.Schedulers;

class WebFluxSidequestTest {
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
