package dev.aikido.agent.wrappers.spring;

import static org.junit.jupiter.api.Assertions.*;

import dev.aikido.agent_api.background.cloud.api.ReportingApi.APIListsResponse;
import dev.aikido.agent_api.storage.ServiceConfigStore;
import dev.aikido.agent_api.storage.statistics.StatisticsStore;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.util.concurrent.atomic.AtomicInteger;
import net.bytebuddy.ByteBuddy;
import net.bytebuddy.agent.ByteBuddyAgent;
import net.bytebuddy.asm.Advice;
import net.bytebuddy.dynamic.loading.ClassReloadingStrategy;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.http.server.reactive.ReactorHttpHandlerAdapter;
import org.springframework.web.server.adapter.HttpWebHandlerAdapter;
import reactor.netty.DisposableServer;
import reactor.netty.http.server.HttpServer;

class SpringWebfluxWrapperTest {
    private final AtomicInteger appCalls = new AtomicInteger();
    private ClassReloadingStrategy reloading;
    private DisposableServer server;

    @BeforeEach
    void startServer() {
        reloading = ClassReloadingStrategy.of(ByteBuddyAgent.install());
        new ByteBuddy()
                .redefine(HttpWebHandlerAdapter.class)
                .visit(Advice.to(SpringWebfluxWrapper.SpringWebfluxAdvice.class)
                        .on(new SpringWebfluxWrapper().getMatcher()))
                .make()
                .load(HttpWebHandlerAdapter.class.getClassLoader(), reloading);
        var handler = new HttpWebHandlerAdapter(exchange -> {
            appCalls.incrementAndGet();
            return exchange.getResponse().setComplete();
        });
        server = HttpServer.create()
                .host("127.0.0.1")
                .port(0)
                .handle(new ReactorHttpHandlerAdapter(handler))
                .bindNow();
    }

    @AfterEach
    void stopServer() throws Exception {
        try {
            if (server != null) {
                server.disposeNow();
            }
        } finally {
            reloading.reset(HttpWebHandlerAdapter.class);
        }
    }

    @Test
    void onlyCountsRequestsThatReachTheApp() throws Exception {
        long hitsBefore = StatisticsStore.getStatsRecord().requests().total();
        assertEquals(200, get().statusCode());
        assertEquals(1, appCalls.get());
        assertEquals(hitsBefore + 1, StatisticsStore.getStatsRecord().requests().total());

        ServiceConfigStore.updateFromAPIListsResponse(new APIListsResponse(null, null, null, "test-bot", null, null));
        try {
            var blocked = get();
            assertEquals(403, blocked.statusCode());
            assertTrue(blocked.body().contains("identified as a bot"), blocked.body());
            assertEquals(1, appCalls.get());
            assertEquals(
                    hitsBefore + 1, StatisticsStore.getStatsRecord().requests().total());
        } finally {
            ServiceConfigStore.updateFromAPIListsResponse(new APIListsResponse(null, null, null, null, null, null));
        }
    }

    private HttpResponse<String> get() throws Exception {
        var request = HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + server.port() + "/"))
                .header("User-Agent", "test-bot")
                .timeout(Duration.ofSeconds(5))
                .build();
        return HttpClient.newHttpClient().send(request, HttpResponse.BodyHandlers.ofString());
    }
}
