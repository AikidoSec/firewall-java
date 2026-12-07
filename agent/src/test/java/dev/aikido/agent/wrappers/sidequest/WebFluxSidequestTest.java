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
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.Test;
import org.springframework.http.MediaType;
import org.springframework.http.server.reactive.ServerHttpRequest;
import org.springframework.http.server.reactive.ServerHttpResponse;
import org.springframework.mock.http.server.reactive.MockServerHttpRequest;
import org.springframework.mock.http.server.reactive.MockServerHttpResponse;
import org.springframework.web.server.adapter.HttpWebHandlerAdapter;
import reactor.core.publisher.Mono;

class WebFluxSidequestTest {
    @Test
    void resumesWithTheOriginalFormAndRequestContextAfterAnUnsuccessfulSubmit() {
        String body = "challenge=a%2Bb&extra=ignored";
        var request = MockServerHttpRequest.post("/form")
                .contentType(MediaType.APPLICATION_FORM_URLENCODED)
                .contentLength(body.length())
                .body(body);
        var response = new MockServerHttpResponse();
        var context = new SpringWebfluxContextObject(
                "POST", "/form", new InetSocketAddress("127.0.0.1", 1234), new HashMap<>(), Map.of(), Map.of());
        var submitted = new AtomicInteger();
        var adapter = new HttpWebHandlerAdapter(exchange -> Mono.empty()) {
            @Override
            public Mono<Void> handle(ServerHttpRequest req, ServerHttpResponse res) {
                assertTrue(WebFluxSidequest.isResuming());
                return Mono.defer(() -> {
                    assertSame(context, Context.get());
                    assertFalse(WebFluxSidequest.isResuming());
                    return res.writeWith(req.getBody());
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
        } finally {
            Sidequest.useApi(null);
        }
    }
}
