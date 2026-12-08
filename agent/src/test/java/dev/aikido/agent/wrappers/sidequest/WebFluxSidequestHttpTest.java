package dev.aikido.agent.wrappers.sidequest;

import static org.junit.jupiter.api.Assertions.*;

import com.google.gson.Gson;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import dev.aikido.agent.wrappers.spring.SpringWebfluxWrapper;
import dev.aikido.agent_api.background.cloud.api.ReportingApiHTTP;
import dev.aikido.agent_api.sidequest.Sidequest;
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
import org.springframework.http.server.reactive.ReactorHttpHandlerAdapter;
import org.springframework.web.server.WebHandler;
import org.springframework.web.server.adapter.HttpWebHandlerAdapter;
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

        var get = request("/decoy", "GET", HttpRequest.BodyPublishers.noBody());
        assertDecoy(get, "decoy");
        assertEquals("5", get.headers().firstValue("Content-Length").orElseThrow());
        assertDecoy(request("/decoy", "HEAD", HttpRequest.BodyPublishers.noBody()), "");
        assertDecoy(request("/form", "POST", HttpRequest.BodyPublishers.ofString(FORM)), "decoy");
        assertEquals(1, submissions.get());
    }

    @Test
    void leavesNonPostFormsForTheApp() throws Exception {
        var lookups = new AtomicInteger();
        var submissions = new AtomicInteger();
        Sidequest.useApi(new ReportingApiHTTP("", 1, null) {
            @Override
            public JsonObject fetchSidequestResponse(Object payload, long deadline) {
                lookups.incrementAndGet();
                return json(FORM_ACTION);
            }

            @Override
            public JsonObject submitSidequestForm(Object payload, long deadline) {
                submissions.incrementAndGet();
                return json(DECOY);
            }
        });
        startServer(exchange -> {
            assertFalse(exchange.getRequest() instanceof WebFluxSidequest);
            return exchange.getResponse().writeWith(exchange.getRequest().getBody());
        });

        for (String method : List.of("PUT", "PATCH")) {
            var response = request("/form", method, HttpRequest.BodyPublishers.ofString(FORM));
            assertEquals(200, response.statusCode(), method);
            assertEquals(FORM, response.body(), method);
        }
        assertEquals(2, lookups.get());
        assertEquals(0, submissions.get());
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
        var request = HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + server.port() + path))
                .header("Content-Type", CONTENT_TYPE)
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
