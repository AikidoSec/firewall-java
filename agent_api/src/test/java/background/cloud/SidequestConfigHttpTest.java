package background.cloud;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.sun.net.httpserver.HttpServer;
import dev.aikido.agent_api.background.cloud.api.ReportingApiHTTP;
import dev.aikido.agent_api.helpers.env.Token;
import java.io.IOException;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

class SidequestConfigHttpTest {
    private static final String PATH = "/api/runtime/sidequest/config";
    private static final String CONFIG = "{\"enabled\":true,\"updatedAt\":42}";

    private HttpServer server;
    private String baseUrl;
    private ReportingApiHTTP api;

    @BeforeEach
    void startServer() throws IOException {
        server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.start();
        baseUrl = "http://127.0.0.1:" + server.getAddress().getPort() + "/";
        api = new ReportingApiHTTP(baseUrl, 10, new Token("token"));
    }

    @AfterEach
    void stopServer() {
        server.stop(0);
    }

    @Test
    void readsConfigFromAnOkResponse() {
        respondWith(200, CONFIG);

        var config = api.fetchSidequestConfig().orElseThrow();
        assertTrue(config.get("enabled").getAsBoolean());
        assertEquals(42, config.get("updatedAt").getAsLong());
    }

    @ParameterizedTest
    @ValueSource(ints = {204, 500})
    void returnsNoConfigForNonOkResponses(int status) {
        respondWith(status, status == 204 ? "" : CONFIG);

        assertTrue(api.fetchSidequestConfig().isEmpty());
    }

    @Test
    void returnsNoConfigForMalformedJson() {
        respondWith(200, "{");

        assertTrue(api.fetchSidequestConfig().isEmpty());
    }

    @Test
    void skipsTheRequestWithoutAToken() {
        var requests = new AtomicInteger();
        server.createContext(PATH, exchange -> {
            try (exchange) {
                requests.incrementAndGet();
                exchange.sendResponseHeaders(204, -1);
            }
        });

        assertTrue(
                new ReportingApiHTTP(baseUrl, 10, null).fetchSidequestConfig().isEmpty());
        assertEquals(0, requests.get());
    }

    @Test
    void timesOutWhenTheBodyStallsAfterHeaders() throws Exception {
        var bodyStarted = new CountDownLatch(1);
        var finishBody = new CountDownLatch(1);
        byte[] body = CONFIG.getBytes(StandardCharsets.UTF_8);
        server.createContext(PATH, exchange -> {
            try (exchange) {
                exchange.sendResponseHeaders(200, body.length);
                var output = exchange.getResponseBody();
                output.write(body[0]);
                output.flush();
                bodyStarted.countDown();
                if (finishBody.await(10, TimeUnit.SECONDS)) {
                    output.write(body, 1, body.length - 1);
                }
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
        });

        var executor = Executors.newSingleThreadExecutor();
        try {
            var fetch = executor.submit(api::fetchSidequestConfig);
            assertTrue(bodyStarted.await(5, TimeUnit.SECONDS));
            assertTrue(fetch.get(15, TimeUnit.SECONDS).isEmpty());
        } finally {
            finishBody.countDown();
            executor.shutdownNow();
        }
    }

    private void respondWith(int status, String response) {
        byte[] body = response.getBytes(StandardCharsets.UTF_8);
        server.createContext(PATH, exchange -> {
            try (exchange) {
                exchange.sendResponseHeaders(status, body.length == 0 ? -1 : body.length);
                if (body.length > 0) {
                    exchange.getResponseBody().write(body);
                }
            }
        });
    }
}
