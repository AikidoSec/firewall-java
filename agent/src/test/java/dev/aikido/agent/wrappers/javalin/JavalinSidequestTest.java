package dev.aikido.agent.wrappers.javalin;

import static org.junit.jupiter.api.Assertions.*;

import com.google.gson.Gson;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import dev.aikido.agent.wrappers.sidequest.JakartaSidequestRequest;
import dev.aikido.agent.wrappers.sidequest.SidequestFormTestSupport;
import dev.aikido.agent_api.background.cloud.api.ReportingApi.APIListsResponse;
import dev.aikido.agent_api.background.cloud.api.ReportingApiHTTP;
import dev.aikido.agent_api.context.Context;
import dev.aikido.agent_api.context.JavalinContextObject;
import dev.aikido.agent_api.sidequest.Sidequest;
import dev.aikido.agent_api.storage.ServiceConfigStore;
import io.javalin.Javalin;
import io.javalin.http.servlet.JavalinServlet;
import jakarta.servlet.DispatcherType;
import jakarta.servlet.Filter;
import jakarta.servlet.ServletOutputStream;
import jakarta.servlet.http.HttpServletResponse;
import jakarta.servlet.http.HttpServletResponseWrapper;
import java.io.IOException;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.util.EnumSet;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import net.bytebuddy.ByteBuddy;
import net.bytebuddy.agent.ByteBuddyAgent;
import net.bytebuddy.asm.Advice;
import net.bytebuddy.dynamic.loading.ClassReloadingStrategy;
import org.eclipse.jetty.servlet.FilterHolder;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

class JavalinSidequestTest extends SidequestFormTestSupport {
    private static final String DECOY = """
            {"kind":"decoy","status":202,"bodyBase64":"ZGVjb3k=","headers":{"X-Decoy":"yes"}}
            """;

    private Javalin app;
    private int port;
    private ClassReloadingStrategy reloading;
    private final AtomicReference<String> submittedChallenge = new AtomicReference<>();

    @AfterEach
    void stopApp() throws Exception {
        try {
            if (app != null) {
                app.stop();
            }
        } finally {
            if (reloading != null) {
                reloading.reset(JavalinServlet.class);
            }
        }
    }

    @Test
    void replacesTheRequestBeforeTheHandlerReadsIt() throws Exception {
        createApp(null, true).post("/form", ctx -> {
            assertInstanceOf(JakartaSidequestRequest.class, ctx.req());
            assertEquals("a+b z", ctx.req().getParameter("challenge"));
            ctx.result(ctx.bodyAsBytes());
        });

        String response = request("POST", "/form", CONTENT_TYPE, FORM);
        assertStatus(200, response);
        assertEquals(FORM, body(response));
        assertEquals(1, submissionCount());
    }

    @Test
    void servesDecoysBeforeHandlersAndOnUnmatchedRoutes() throws Exception {
        useDecoy(false);
        createApp(null, true)
                .get("/matched", ctx -> fail("Application ran after decoy takeover"))
                .error(404, ctx -> fail("404 handler ran after decoy takeover"));

        for (String path : List.of("/matched", "/missing")) {
            String response = request("GET", path, null, "");
            assertStatus(202, response);
            assertTrue(response.contains("\r\nX-Decoy: yes\r\n"), response);
            assertEquals("decoy", body(response));
        }
    }

    @Test
    void submitsAndCollectsFormParametersUsingJavalinsEncoding() throws Exception {
        useDecoy(true);
        var collectedBody = new AtomicReference<>();
        var reported = new CountDownLatch(1);
        createApp(
                        (req, res, chain) ->
                                chain.doFilter(req, new HttpServletResponseWrapper((HttpServletResponse) res) {
                                    @Override
                                    public int getStatus() {
                                        collectedBody.set(Context.get().getBody());
                                        reported.countDown();
                                        return super.getStatus();
                                    }
                                }),
                        true)
                .post("/form", ctx -> fail("Application ran after decoy takeover"));

        assertStatus(202, request("POST", "/form", CONTENT_TYPE, "challenge=%C3%A9&extra=ignored"));
        assertTrue(reported.await(5, TimeUnit.SECONDS));
        assertEquals("é", submittedChallenge.get());
        assertEquals(Map.of("challenge", List.of("é"), "extra", List.of("ignored")), collectedBody.get());

        submittedChallenge.set(null);
        assertStatus(202, request("POST", "/form", CONTENT_TYPE + "; charset=ISO-8859-1", "challenge=%E9"));
        assertEquals("é", submittedChallenge.get());
    }

    @Test
    void skipsHandlersAndDoesNotAttemptAnotherWriteAfterTakeoverFails() throws Exception {
        useDecoy(false);
        var writes = new AtomicInteger();
        createApp(
                        (req, res, chain) ->
                                chain.doFilter(req, new HttpServletResponseWrapper((HttpServletResponse) res) {
                                    @Override
                                    public ServletOutputStream getOutputStream() throws IOException {
                                        writes.incrementAndGet();
                                        throw new IOException("Test write failure");
                                    }
                                }),
                        true)
                .get("/matched", ctx -> fail("Application ran after decoy takeover"));

        String response = request("GET", "/matched", null, "");
        assertStatus(500, response);
        assertEquals("", body(response));
        assertEquals(1, writes.get());
    }

    @Test
    void leavesTheRequestAndExistingContextUnchanged() throws Exception {
        useDecoy(false);
        var originalContext = new JavalinContextObject(
                "POST", "http://localhost/form", "127.0.0.1", Map.of(), new HashMap<>(), Map.of());
        createApp(
                        (req, res, chain) -> {
                            Context.set(originalContext);
                            try {
                                chain.doFilter(req, res);
                            } finally {
                                Context.reset();
                            }
                        },
                        false)
                .post("/form", ctx -> {
                    assertSame(originalContext, Context.get());
                    assertFalse(ctx.req() instanceof JakartaSidequestRequest);
                    ctx.result(ctx.body());
                });

        String response = request("POST", "/form", CONTENT_TYPE, FORM);
        assertStatus(200, response);
        assertEquals(FORM, body(response));
    }

    @Test
    void doesNotReplaceGetOrNonFormPostAndKeepsTheDefault404() throws Exception {
        createApp(null, true)
                .get("/get", ctx -> {
                    assertFalse(ctx.req() instanceof JakartaSidequestRequest);
                    ctx.result("get");
                })
                .post("/post", ctx -> {
                    assertFalse(ctx.req() instanceof JakartaSidequestRequest);
                    ctx.result(ctx.body());
                });

        assertEquals("get", body(request("GET", "/get", null, "")));
        assertEquals("plain", body(request("POST", "/post", "text/plain", "plain")));
        assertStatus(404, request("GET", "/missing", null, ""));
        assertEquals(0, submissionCount());
    }

    @Test
    void blockedRequestsSkipTheHandlerAndTheDecoyLookup() throws Exception {
        Sidequest.useApi(new ReportingApiHTTP("", 1, null) {
            @Override
            public JsonObject fetchSidequestResponse(Object payload, long deadline) {
                return fail("Blocked request reached Sidequest");
            }
        });
        ServiceConfigStore.updateFromAPIListsResponse(new APIListsResponse(null, null, null, "test-bot", null, null));
        try {
            createApp(null, true).get("/matched", ctx -> fail("Application ran after blocking"));
            String response = request("GET", "/matched", null, "");
            assertStatus(403, response);
            assertTrue(body(response).contains("identified as a bot"), response);
        } finally {
            ServiceConfigStore.updateFromAPIListsResponse(new APIListsResponse(null, null, null, null, null, null));
        }
    }

    @Test
    void checksSidequestOnlyOnceWhenAsyncHandlingResumes() throws Exception {
        var lookups = new AtomicInteger();
        Sidequest.useApi(new ReportingApiHTTP("", 1, null) {
            @Override
            public JsonObject fetchSidequestResponse(Object payload, long deadline) {
                lookups.incrementAndGet();
                return null;
            }
        });
        createApp(null, true)
                .get("/async", ctx -> ctx.future(() -> CompletableFuture.runAsync(() -> ctx.result("async"))));

        String response = request("GET", "/async", null, "");
        assertStatus(200, response);
        assertEquals("async", body(response));
        assertEquals(1, lookups.get());
    }

    private void useDecoy(boolean afterForm) {
        Sidequest.useApi(new ReportingApiHTTP("", 1, null) {
            @Override
            public JsonObject fetchSidequestResponse(Object payload, long deadline) {
                return JsonParser.parseString(afterForm ? """
                                  {"kind":"form","continuationId":"test","bodyFields":["challenge"]}
                                  """ : DECOY).getAsJsonObject();
            }

            @Override
            public JsonObject submitSidequestForm(Object payload, long deadline) {
                var fields = new Gson().toJsonTree(payload).getAsJsonObject().getAsJsonObject("bodyFields");
                submittedChallenge.set(fields.get("challenge").getAsString());
                return JsonParser.parseString(DECOY).getAsJsonObject();
            }
        });
    }

    private Javalin createApp(Filter filter, boolean instrumentContextLifecycle) {
        reloading = ClassReloadingStrategy.of(ByteBuddyAgent.install());
        var builder = new ByteBuddy()
                .redefine(JavalinServlet.class)
                .visit(Advice.to(JavalinWrapper.JavalinAdvice.class).on(new JavalinWrapper().getMatcher()));
        if (instrumentContextLifecycle) {
            builder = builder.visit(Advice.to(JavalinContextClearWrapper.JavalinContextClearAdvice.class)
                    .on(new JavalinContextClearWrapper().getMatcher()));
        }
        builder.make().load(JavalinServlet.class.getClassLoader(), reloading);
        app = Javalin.create(config -> {
            if (filter != null) {
                config.jetty.modifyServletContextHandler(handler ->
                        handler.addFilter(new FilterHolder(filter), "/*", EnumSet.of(DispatcherType.REQUEST)));
            }
        });
        return app;
    }

    private String request(String method, String path, String contentType, String body) throws IOException {
        if (port == 0) {
            app.start("127.0.0.1", 0);
            port = app.port();
        }
        try (var socket = new Socket("127.0.0.1", port)) {
            socket.setSoTimeout(5000);
            // Send the headers and form together so the bounded read can see the complete body.
            String request = method + " " + path + " HTTP/1.0\r\nUser-Agent: test-bot\r\n"
                    + (contentType == null ? "" : "Content-Type: " + contentType + "\r\n")
                    + "Content-Length: " + body.length() + "\r\n\r\n" + body;
            socket.getOutputStream().write(request.getBytes(StandardCharsets.US_ASCII));
            return new String(socket.getInputStream().readAllBytes(), StandardCharsets.US_ASCII);
        }
    }

    private static void assertStatus(int status, String response) {
        assertTrue(response.startsWith("HTTP/1.1 " + status) || response.startsWith("HTTP/1.0 " + status), response);
    }

    private static String body(String response) {
        return response.split("\r\n\r\n", 2)[1];
    }
}
