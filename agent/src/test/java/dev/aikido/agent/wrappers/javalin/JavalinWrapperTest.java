package dev.aikido.agent.wrappers.javalin;

import static org.junit.jupiter.api.Assertions.*;

import dev.aikido.agent_api.background.cloud.api.ReportingApi.APIListsResponse;
import dev.aikido.agent_api.context.Context;
import dev.aikido.agent_api.context.JavalinContextObject;
import dev.aikido.agent_api.storage.ServiceConfigStore;
import dev.aikido.agent_api.storage.statistics.StatisticsStore;
import io.javalin.Javalin;
import io.javalin.http.servlet.JavalinServlet;
import jakarta.servlet.DispatcherType;
import jakarta.servlet.Filter;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.util.EnumSet;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import net.bytebuddy.ByteBuddy;
import net.bytebuddy.agent.ByteBuddyAgent;
import net.bytebuddy.asm.Advice;
import net.bytebuddy.dynamic.loading.ClassReloadingStrategy;
import org.eclipse.jetty.servlet.FilterHolder;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

class JavalinWrapperTest {
    private Javalin app;
    private ClassReloadingStrategy reloading;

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
    void blockedRequestsSkipTheHandlerAndAreNotCounted() throws Exception {
        ServiceConfigStore.updateFromAPIListsResponse(new APIListsResponse(null, null, null, "test-bot", null, null));
        try {
            startApp(null, true).get("/matched", ctx -> fail("Application ran after blocking"));
            long hitsBefore = StatisticsStore.getStatsRecord().requests().total();
            for (String path : List.of("/matched", "/missing")) {
                var response = get(path);
                assertEquals(403, response.statusCode());
                assertTrue(response.body().contains("identified as a bot"), response.body());
            }
            assertEquals(hitsBefore, StatisticsStore.getStatsRecord().requests().total());
        } finally {
            ServiceConfigStore.updateFromAPIListsResponse(new APIListsResponse(null, null, null, null, null, null));
        }
    }

    @Test
    void countsTheRequestOnceWhenAsyncHandlingResumes() throws Exception {
        startApp(null, true)
                .get("/async", ctx -> ctx.future(() -> CompletableFuture.runAsync(() -> ctx.result("async"))));
        long hitsBefore = StatisticsStore.getStatsRecord().requests().total();

        var response = get("/async");

        assertEquals(200, response.statusCode());
        assertEquals("async", response.body());
        assertEquals(hitsBefore + 1, StatisticsStore.getStatsRecord().requests().total());
    }

    @Test
    void keepsAnExistingContext() throws Exception {
        var originalContext =
                new JavalinContextObject("GET", "http://localhost/", "127.0.0.1", Map.of(), new HashMap<>(), Map.of());
        startApp(
                        (req, res, chain) -> {
                            Context.set(originalContext);
                            try {
                                chain.doFilter(req, res);
                            } finally {
                                Context.reset();
                            }
                        },
                        false)
                .get("/", ctx -> {
                    assertSame(originalContext, Context.get());
                    ctx.result("ok");
                });

        assertEquals("ok", get("/").body());
    }

    private Javalin startApp(Filter filter, boolean instrumentContextLifecycle) {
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
        return app.start("127.0.0.1", 0);
    }

    private HttpResponse<String> get(String path) throws Exception {
        var request = HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + app.port() + path))
                .header("User-Agent", "test-bot")
                .timeout(Duration.ofSeconds(5))
                .build();
        return HttpClient.newHttpClient().send(request, HttpResponse.BodyHandlers.ofString());
    }
}
