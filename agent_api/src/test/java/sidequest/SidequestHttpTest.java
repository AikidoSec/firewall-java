package dev.aikido.agent_api.sidequest;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import com.sun.net.httpserver.HttpServer;
import dev.aikido.agent_api.background.cloud.api.ReportingApiHTTP;
import dev.aikido.agent_api.context.ContextObject;
import dev.aikido.agent_api.context.User;
import dev.aikido.agent_api.helpers.env.Token;
import dev.aikido.agent_api.storage.SidequestWatchlist.Settings;
import java.io.IOException;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.util.Queue;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

class SidequestHttpTest {
    private static final String LOOKUP = "/api/runtime/sidequest/response";
    private static final String SUBMIT = "/api/runtime/sidequest/submit";
    private static final Settings SETTINGS = new Settings(5_000, 1_024, 1);

    private record Request(String path, String method, String authorization, String contentType, JsonObject body) {}

    private final Queue<Request> requests = new ConcurrentLinkedQueue<>();
    private final ContextObject context = mock(ContextObject.class);
    private HttpServer server;
    private ReportingApiHTTP api;

    @BeforeEach
    void startServer() throws IOException {
        server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.start();
        api = new ReportingApiHTTP("http://127.0.0.1:" + server.getAddress().getPort() + "/", 2, new Token("token"));
        Sidequest.useApi(api);
        when(context.getMethod()).thenReturn("POST");
        when(context.getRemoteAddress()).thenReturn("192.0.2.1");
    }

    @AfterEach
    void stopServer() {
        Sidequest.useApi(null);
        server.stop(0);
    }

    @Test
    void postsLookupAndSubmitsOnlyRequestedFields() {
        when(context.getUser()).thenReturn(new User("demo-user", "Demo User", "192.0.2.1", 0));
        respond(LOOKUP, 200, """
                {"kind":"form","continuationId":"test-id","bodyFields":["challenge","empty"]}
                """);
        respond(SUBMIT, 200, """
                {"kind":"decoy","status":201,"headers":{"Content-Type":"text/plain"},"bodyBase64":"b2s="}
                """);

        var decoy = Sidequest.tryRequest(
                SETTINGS,
                context,
                "/form",
                (limit, deadline) -> "challenge=hello+world&&empty&ignored=other".getBytes(StandardCharsets.UTF_8));

        assertRequest(LOOKUP, """
                {"ipAddress":"192.0.2.1","userId":"demo-user","method":"POST","path":"/form"}
                """);
        assertRequest(SUBMIT, """
                {"ipAddress":"192.0.2.1","continuationId":"test-id","bodyFields":{"challenge":"hello world","empty":""}}
                """);
        assertTrue(requests.isEmpty());
        assertNotNull(decoy, "Sidequest did not return the cloud response");
        assertEquals(201, decoy.status());
        assertEquals("text/plain", decoy.headers().get("Content-Type"));
        assertEquals("ok", new String(decoy.body(), StandardCharsets.UTF_8));
    }

    @ParameterizedTest
    @ValueSource(ints = {204, 503})
    void fallsThroughWithoutReadingBodyWhenLookupReturnsNoAction(int status) {
        respond(LOOKUP, status, "");

        assertNull(Sidequest.tryRequest(SETTINGS, context, "/form", (limit, deadline) -> fail("Read form body")));

        assertRequest(LOOKUP, """
                {"ipAddress":"192.0.2.1","method":"POST","path":"/form"}
                """);
        assertTrue(requests.isEmpty());
    }

    @Test
    void fallsThroughWhenCloudReturnsMalformedJson() {
        respond(LOOKUP, 200, "{");

        assertNull(Sidequest.tryRequest(SETTINGS, context, "/form", null));

        assertRequest(LOOKUP, """
                {"ipAddress":"192.0.2.1","method":"POST","path":"/form"}
                """);
    }

    @Test
    void doesNotSendAnExpiredRequest() {
        respond(LOOKUP, 200, "{\"kind\":\"decoy\",\"status\":204}");

        assertNull(api.fetchSidequestResponse(new JsonObject(), System.nanoTime() - TimeUnit.SECONDS.toNanos(1)));
        assertTrue(requests.isEmpty());
    }

    private void assertRequest(String path, String body) {
        assertEquals(new Request(path, "POST", "token", "application/json", json(body)), requests.poll());
    }

    private void respond(String path, int status, String response) {
        byte[] body = response.getBytes(StandardCharsets.UTF_8);
        server.createContext(path, exchange -> {
            try (exchange) {
                var headers = exchange.getRequestHeaders();
                requests.add(new Request(
                        exchange.getRequestURI().getPath(),
                        exchange.getRequestMethod(),
                        headers.getFirst("Authorization"),
                        headers.getFirst("Content-Type"),
                        json(new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8))));
                exchange.sendResponseHeaders(status, body.length == 0 ? -1 : body.length);
                if (body.length > 0) {
                    exchange.getResponseBody().write(body);
                }
            }
        });
    }

    private static JsonObject json(String body) {
        return JsonParser.parseString(body).getAsJsonObject();
    }
}
