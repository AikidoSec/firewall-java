package dev.aikido.agent.wrappers.javalin;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertSame;

import com.google.gson.Gson;
import dev.aikido.agent.ByteBuddyInitializer;
import dev.aikido.agent_api.context.Context;
import dev.aikido.agent_api.context.JavalinContextObject;
import dev.aikido.agent_api.vulnerabilities.StringsFromContext;
import io.javalin.Javalin;
import io.javalin.json.JsonMapper;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.lang.instrument.Instrumentation;
import java.lang.reflect.Type;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.Charset;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import net.bytebuddy.agent.ByteBuddyAgent;
import net.bytebuddy.agent.builder.AgentBuilder;
import net.bytebuddy.agent.builder.ResettableClassFileTransformer;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

class JavalinDataWrapperTest {
    private Instrumentation instrumentation;
    private ResettableClassFileTransformer transformer;
    private Javalin app;

    @BeforeEach
    void setUp() {
        var wrapper = new JavalinDataWrapper();
        instrumentation = ByteBuddyAgent.install();
        transformer = ByteBuddyInitializer.createAgentBuilder(false)
                .type(wrapper.getTypeMatcher())
                .transform(new AgentBuilder.Transformer.ForAdvice()
                        .include(JavalinDataWrapper.class.getClassLoader())
                        .advice(wrapper.getMatcher(), wrapper.getName()))
                .installOn(instrumentation);

        var gson = new Gson();
        app = Javalin.create(config -> config.jsonMapper(new JsonMapper() {
            @Override
            public <T> T fromJsonString(String json, Type targetType) {
                return gson.fromJson(json, targetType);
            }

            @Override
            public <T> T fromJsonStream(InputStream json, Type targetType) {
                return gson.fromJson(new InputStreamReader(json, StandardCharsets.UTF_8), targetType);
            }
        }));
        app.before(ctx -> Context.set(new JavalinContextObject(
                ctx.method().name(), ctx.fullUrl(), ctx.ip(), Map.of(), new HashMap<>(), ctx.headerMap())));
        app.after(ctx -> Context.reset());
    }

    @AfterEach
    void tearDown() {
        try {
            if (app != null) {
                app.stop();
            }
        } finally {
            if (transformer != null) {
                transformer.reset(instrumentation, AgentBuilder.RedefinitionStrategy.RETRANSFORMATION);
            }
        }
    }

    @Test
    void capturesRawTextWithJavalinsDecoding() throws Exception {
        app.post("/body", ctx -> {
            assertEquals(Set.of(), bodyValues());
            String text = ctx.body();
            assertEquals(text, Context.get().getBody());
            assertEquals(Set.of(text), bodyValues());
            ctx.result(text);
        });

        app.start("127.0.0.1", 0);
        post("/body", "text/plain", "café", StandardCharsets.UTF_8, "café");
        post("/body", "text/plain; charset=ISO-8859-1", "café", StandardCharsets.ISO_8859_1, "café");
    }

    @Test
    void capturesStreamDeserializedBody() throws Exception {
        app.post("/stream", ctx -> {
            Payload parsed = ctx.bodyStreamAsClass(Payload.class);
            assertSame(parsed, Context.get().getBody());
            assertEquals(Set.of(parsed.name), bodyValues());
            ctx.result(parsed.name);
        });

        app.start("127.0.0.1", 0);
        post("/stream", "application/json", "{\"name\":\"Bobby\"}", StandardCharsets.UTF_8, "Bobby");
    }

    @Test
    void prefersDeserializedBodyOverRawText() throws Exception {
        app.post("/json", ctx -> {
            assertEquals(Set.of(ctx.body()), bodyValues());
            Payload parsed = ctx.bodyAsClass(Payload.class);
            ctx.body();
            assertSame(parsed, Context.get().getBody());
            assertEquals(Set.of(parsed.name), bodyValues());
            ctx.result(parsed.name);
        });

        app.start("127.0.0.1", 0);
        post("/json", "application/json", "{\"name\":\"Bobby\"}", StandardCharsets.UTF_8, "Bobby");
    }

    @Test
    void prefersDecodedFormOverRawText() throws Exception {
        app.post("/form", ctx -> {
            assertEquals(Set.of(ctx.body()), bodyValues());
            String name = ctx.formParam("name");
            ctx.body();
            assertEquals(Map.of("name", List.of("Bobby Smith")), Context.get().getBody());
            assertEquals(Set.of("name", "Bobby Smith"), bodyValues());
            ctx.result(name);
        });

        app.start("127.0.0.1", 0);
        post("/form", "application/x-www-form-urlencoded", "name=Bobby+Smith", StandardCharsets.UTF_8, "Bobby Smith");
    }

    private static Set<String> bodyValues() {
        return new StringsFromContext(Context.get())
                .getExtractions()
                .get("body")
                .values();
    }

    private void post(String path, String contentType, String body, Charset charset, String expected) throws Exception {
        var request = HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + app.port() + path))
                .timeout(Duration.ofSeconds(5))
                .header("Content-Type", contentType)
                .POST(HttpRequest.BodyPublishers.ofString(body, charset))
                .build();
        var response = HttpClient.newHttpClient().send(request, HttpResponse.BodyHandlers.ofString());
        assertEquals(200, response.statusCode(), response.body());
        assertEquals(expected, response.body());
    }

    private static class Payload {
        private String name;
    }
}
