package dev.aikido.agent_api.background.cloud;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTimeoutPreemptively;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.sun.net.httpserver.HttpServer;
import dev.aikido.agent_api.helpers.env.Token;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

class RealtimeAPITimeoutTest {
    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void pollsAgainAfterAStalledResponse(boolean sendPartialBody) throws Exception {
        var server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        var requests = new AtomicInteger();
        byte[] body = "{\"configUpdatedAt\":42}".getBytes(StandardCharsets.UTF_8);
        server.createContext("/config", exchange -> {
            if (requests.incrementAndGet() == 1) {
                if (sendPartialBody) {
                    exchange.sendResponseHeaders(200, body.length);
                    exchange.getResponseBody().write(body[0]);
                    exchange.getResponseBody().flush();
                }
                // Leave the first exchange unfinished so only the client can time it out.
                return;
            }
            try (exchange) {
                exchange.sendResponseHeaders(200, body.length);
                exchange.getResponseBody().write(body);
            }
        });
        server.start();
        try {
            String endpoint = "http://127.0.0.1:" + server.getAddress().getPort() + "/";
            var api = new RealtimeAPI(new Token("token"), endpoint, Duration.ofSeconds(1));

            // Run both polls on the same dedicated thread, as the background scheduler does.
            assertTimeoutPreemptively(Duration.ofSeconds(5), () -> {
                assertTrue(api.getConfig().isEmpty());
                assertEquals(1, requests.get());
                var response = api.getConfig();
                assertEquals(2, requests.get());
                assertEquals(new RealtimeAPI.ConfigResponse(42), response.orElse(null));
            });
        } finally {
            server.stop(0);
        }
    }
}
