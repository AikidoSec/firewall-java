package dev.aikido.agent.wrappers.sidequest;

import static org.junit.jupiter.api.Assertions.*;

import com.google.gson.Gson;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import dev.aikido.agent.wrappers.spring.SpringWebfluxWrapper;
import dev.aikido.agent_api.background.cloud.api.ReportingApi.APIListsResponse;
import dev.aikido.agent_api.background.cloud.api.ReportingApiHTTP;
import dev.aikido.agent_api.sidequest.Sidequest;
import dev.aikido.agent_api.storage.ServiceConfigStore;
import dev.aikido.agent_api.storage.statistics.StatisticsStore;
import java.io.ByteArrayInputStream;
import java.net.Socket;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import net.bytebuddy.ByteBuddy;
import net.bytebuddy.agent.ByteBuddyAgent;
import net.bytebuddy.asm.Advice;
import net.bytebuddy.dynamic.loading.ClassReloadingStrategy;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.core.io.buffer.DataBufferUtils;
import org.springframework.http.server.reactive.ReactorHttpHandlerAdapter;
import org.springframework.web.server.WebHandler;
import org.springframework.web.server.adapter.HttpWebHandlerAdapter;
import reactor.core.publisher.Flux;
import reactor.netty.DisposableServer;
import reactor.netty.http.server.HttpServer;

class WebFluxSidequestHttpTest extends SidequestFormTestSupport {
    private static final String DECOY = """
            {"kind":"decoy","status":202,"bodyBase64":"ZGVjb3k=","headers":{"X-Decoy":"yes"}}
            """;
    private static final String FORM_ACTION = """
            {"kind":"form","continuationId":"test","bodyFields":["challenge"]}
            """;
    private final AtomicReference<Thread> requestThread = new AtomicReference<>();
    private ClassReloadingStrategy reloading;
    private DisposableServer server;

    @BeforeEach
    void instrumentAdapter() {
        reloading = ClassReloadingStrategy.of(ByteBuddyAgent.install());
        new ByteBuddy()
                .redefine(HttpWebHandlerAdapter.class)
                .visit(Advice.to(SpringWebfluxWrapper.SpringWebfluxAdvice.class)
                        .on(new SpringWebfluxWrapper().getMatcher()))
                .make()
                .load(HttpWebHandlerAdapter.class.getClassLoader(), reloading);
    }

    @AfterEach
    void stopServer() throws Exception {
        try {
            if (server != null) {
                server.disposeNow();
            }
        } finally {
            if (reloading != null) {
                reloading.reset(HttpWebHandlerAdapter.class);
            }
        }
    }

    @Test
    void writesDecoysWithoutCallingTheApp() throws Exception {
        var submissions = new AtomicInteger();
        var gson = new Gson();
        Sidequest.useApi(new ReportingApiHTTP("", 1, null) {
            @Override
            public JsonObject fetchSidequestResponse(Object payload, long deadline) {
                String path =
                        gson.toJsonTree(payload).getAsJsonObject().get("path").getAsString();
                return json("/form".equals(path) ? FORM_ACTION : DECOY);
            }

            @Override
            public JsonObject submitSidequestForm(Object payload, long deadline) {
                var fields = gson.toJsonTree(payload).getAsJsonObject().getAsJsonObject("bodyFields");
                assertEquals(json("""
                        {"challenge":"a+b z"}
                        """), fields);
                submissions.incrementAndGet();
                return json(DECOY);
            }
        });
        startServer(exchange -> {
            fail("App ran for a decoy");
            return exchange.getResponse().setComplete();
        });

        long hitsBefore = StatisticsStore.getStatsRecord().requests().total();
        var get = request("/decoy", "GET", HttpRequest.BodyPublishers.noBody());
        assertDecoy(get, "decoy");
        assertEquals("5", get.headers().firstValue("Content-Length").orElseThrow());
        assertDecoy(request("/decoy", "HEAD", HttpRequest.BodyPublishers.noBody()), "");
        assertDecoy(request("/form", "POST", HttpRequest.BodyPublishers.ofString(FORM)), "decoy");
        assertEquals(1, submissions.get());
        assertEquals(hitsBefore, StatisticsStore.getStatsRecord().requests().total());
    }

    @Test
    void submitsNonPostFormsAndReplaysThemOnAMiss() throws Exception {
        var lookups = new AtomicInteger();
        var submissions = new AtomicInteger();
        var lookupMethod = new AtomicReference<String>();
        Sidequest.useApi(new ReportingApiHTTP("", 1, null) {
            @Override
            public JsonObject fetchSidequestResponse(Object payload, long deadline) {
                lookups.incrementAndGet();
                lookupMethod.set(new Gson()
                        .toJsonTree(payload)
                        .getAsJsonObject()
                        .get("method")
                        .getAsString());
                return json(FORM_ACTION);
            }

            @Override
            public JsonObject submitSidequestForm(Object payload, long deadline) {
                submissions.incrementAndGet();
                return null;
            }
        });
        startServer(exchange -> {
            assertInstanceOf(WebFluxSidequest.class, exchange.getRequest());
            return exchange.getResponse().writeWith(exchange.getRequest().getBody());
        });

        long hitsBefore = StatisticsStore.getStatsRecord().requests().total();
        for (String method : List.of("PUT", "PATCH", "PROPFIND")) {
            var response = request("/form", method, HttpRequest.BodyPublishers.ofString(FORM));
            assertEquals(200, response.statusCode(), method);
            assertEquals(FORM, response.body(), method);
            assertEquals(method, lookupMethod.get());
        }
        assertEquals(3, lookups.get());
        assertEquals(3, submissions.get());
        assertEquals(hitsBefore + 3, StatisticsStore.getStatsRecord().requests().total());
    }

    @Test
    void replaysTheCompleteFormAcrossApplicationSubscriptions() throws Exception {
        startServer(exchange -> {
            var request = exchange.getRequest();
            var body = request.getBody();
            return DataBufferUtils.join(body)
                    .doOnNext(buffer -> {
                        try {
                            assertEquals(FORM, buffer.toString(StandardCharsets.UTF_8));
                            buffer.asByteBuffer().put(0, (byte) '!');
                        } finally {
                            DataBufferUtils.release(buffer);
                        }
                    })
                    .thenMany(body)
                    .concatWith(Flux.defer(request::getBody))
                    .as(exchange.getResponse()::writeWith);
        });

        var response = request("/form", "POST", HttpRequest.BodyPublishers.ofString(FORM));
        assertEquals(200, response.statusCode());
        assertEquals(FORM + FORM, response.body());
        assertEquals(1, submissionCount());
    }

    @Test
    void submitsBoundedChunkedJsonAndStreamsOversizedBodiesToTheApp() throws Exception {
        var submitted = new AtomicReference<JsonObject>();
        var submissions = new AtomicInteger();
        Sidequest.useApi(new ReportingApiHTTP("", 1, null) {
            @Override
            public JsonObject fetchSidequestResponse(Object payload, long deadline) {
                return json(FORM_ACTION);
            }

            @Override
            public JsonObject submitSidequestForm(Object payload, long deadline) {
                submitted.set(new Gson().toJsonTree(payload).getAsJsonObject().getAsJsonObject("bodyFields"));
                submissions.incrementAndGet();
                return null;
            }
        });
        startServer(exchange ->
                exchange.getResponse().writeWith(exchange.getRequest().getBody()));

        String small = "{\"challenge\":true}";
        String oversized = "{\"challenge\":\"" + "a".repeat(48 * 1024) + "\"}";
        for (String body : List.of(small, oversized)) {
            var response = request(
                    "/form",
                    "PATCH",
                    "application/json",
                    HttpRequest.BodyPublishers.ofInputStream(
                            () -> new ByteArrayInputStream(body.getBytes(StandardCharsets.UTF_8))));
            assertEquals(200, response.statusCode());
            assertEquals(body, response.body());
        }
        assertEquals(json(small), submitted.get());
        assertEquals(1, submissions.get());
    }

    @Test
    void replaysABodyThatArrivesAfterTheLookupDeadlineOnTheOriginalEventLoop() throws Exception {
        var appEntered = new CountDownLatch(1);
        var lookups = new AtomicInteger();
        Sidequest.useApi(new ReportingApiHTTP("", 1, null) {
            @Override
            public JsonObject fetchSidequestResponse(Object payload, long deadline) {
                lookups.incrementAndGet();
                return json(FORM_ACTION);
            }
        });
        startServer(exchange -> {
            assertSame(requestThread.get(), Thread.currentThread());
            assertInstanceOf(WebFluxSidequest.class, exchange.getRequest());
            appEntered.countDown();
            exchange.getResponse().getHeaders().setContentLength(FORM.length());
            return exchange.getResponse().writeWith(exchange.getRequest().getBody());
        });

        try (var socket = new Socket("127.0.0.1", server.port())) {
            socket.setSoTimeout(5000);
            var output = socket.getOutputStream();
            output.write(("POST /form HTTP/1.1\r\nHost: localhost\r\nConnection: close\r\n" + "Content-Type: "
                            + CONTENT_TYPE + "\r\nContent-Length: " + FORM.length() + "\r\n\r\n")
                    .getBytes(StandardCharsets.US_ASCII));
            assertTrue(appEntered.await(5, TimeUnit.SECONDS), "App did not resume after the form read timed out");
            output.write(FORM.getBytes(StandardCharsets.US_ASCII));
            String response = new String(socket.getInputStream().readAllBytes(), StandardCharsets.US_ASCII);
            assertTrue(response.startsWith("HTTP/1.1 200"), response);
            assertEquals(FORM, response.split("\r\n\r\n", 2)[1]);
        }
        assertEquals(1, lookups.get());
    }

    @Test
    void resumesTheAppWhenTheLookupPublisherFails() throws Exception {
        Sidequest.useApi(new ReportingApiHTTP("", 1, null) {
            @Override
            public JsonObject fetchSidequestResponse(Object payload, long deadline) {
                throw new AssertionError("Broken lookup");
            }
        });
        var appCalls = new AtomicInteger();
        startServer(exchange -> {
            assertSame(requestThread.get(), Thread.currentThread());
            appCalls.incrementAndGet();
            return exchange.getResponse().setComplete();
        });
        assertEquals(
                200,
                request("/fallback", "GET", HttpRequest.BodyPublishers.noBody()).statusCode());
        assertEquals(1, appCalls.get());
    }

    @Test
    void blockedRequestsAreNotCounted() throws Exception {
        ServiceConfigStore.updateFromAPIListsResponse(new APIListsResponse(null, null, null, "test-bot", null, null));
        try {
            startServer(exchange -> {
                fail("App ran after blocking");
                return exchange.getResponse().setComplete();
            });
            long hitsBefore = StatisticsStore.getStatsRecord().requests().total();

            var request = HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + server.port() + "/blocked"))
                    .header("User-Agent", "test-bot")
                    .timeout(Duration.ofSeconds(5))
                    .GET()
                    .build();
            var response = HttpClient.newHttpClient().send(request, HttpResponse.BodyHandlers.ofString());

            assertEquals(403, response.statusCode());
            assertTrue(response.body().contains("identified as a bot"), response.body());
            assertEquals(hitsBefore, StatisticsStore.getStatsRecord().requests().total());
        } finally {
            ServiceConfigStore.updateFromAPIListsResponse(new APIListsResponse(null, null, null, null, null, null));
        }
    }

    private void startServer(WebHandler handler) {
        var httpHandler = new ReactorHttpHandlerAdapter(new HttpWebHandlerAdapter(handler));
        server = HttpServer.create()
                .host("127.0.0.1")
                .port(0)
                .handle((request, response) -> {
                    requestThread.set(Thread.currentThread());
                    return httpHandler.apply(request, response);
                })
                .bindNow();
    }

    private HttpResponse<String> request(String path, String method, HttpRequest.BodyPublisher body) throws Exception {
        return request(path, method, CONTENT_TYPE, body);
    }

    private HttpResponse<String> request(String path, String method, String contentType, HttpRequest.BodyPublisher body)
            throws Exception {
        var request = HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + server.port() + path))
                .header("Content-Type", contentType)
                .timeout(Duration.ofSeconds(5))
                .method(method, body)
                .build();
        return HttpClient.newHttpClient().send(request, HttpResponse.BodyHandlers.ofString());
    }

    private static void assertDecoy(HttpResponse<String> response, String body) {
        assertEquals(202, response.statusCode());
        assertEquals("yes", response.headers().firstValue("X-Decoy").orElseThrow());
        assertEquals(body, response.body());
    }

    private static JsonObject json(String value) {
        return JsonParser.parseString(value).getAsJsonObject();
    }
}
