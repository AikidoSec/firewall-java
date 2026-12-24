package dev.aikido.agent.wrappers.javalin;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.google.gson.Gson;
import dev.aikido.agent.ByteBuddyInitializer;
import dev.aikido.agent_api.api_discovery.DataSchemaType;
import dev.aikido.agent_api.api_discovery.GetApiInfo;
import dev.aikido.agent_api.context.Context;
import dev.aikido.agent_api.context.JavalinContextObject;
import dev.aikido.agent_api.vulnerabilities.StringsFromContext;
import dev.aikido.agent_api.vulnerabilities.path_traversal.PathTraversalDetector;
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
import java.util.Arrays;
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
    void capturesBodyBytesWithQuotedOrInvalidCharset() throws Exception {
        app.post("/bytes", ctx -> {
            ctx.bodyAsBytes();
            assertEquals(Set.of("café"), bodyValues());
            ctx.result("ok");
        });

        app.start("127.0.0.1", 0);
        post("/bytes", "text/plain; charset=\"ISO-8859-1\"", "café", StandardCharsets.ISO_8859_1, "ok");
        post("/bytes", "text/plain; charset=bogus", "café", StandardCharsets.UTF_8, "ok");
        post("/bytes", "text/plain; charset", "café", StandardCharsets.UTF_8, "ok");
    }

    @Test
    void capturesOriginalBodyBytesWhenHandlerMutatesTheArray() throws Exception {
        app.post("/mutable", ctx -> {
            byte[] bytes = ctx.bodyAsBytes();
            Arrays.fill(bytes, (byte) 'x');
            assertEquals(Set.of("{\"name\":\"Bobby\"}", "name", "Bobby"), bodyValues());
            var schema = GetApiInfo.getApiInfo(Context.get()).body().schema();
            assertEquals(DataSchemaType.STRING, schema.properties().get("name").type());
            ctx.result("ok");
        });

        app.start("127.0.0.1", 0);
        post("/mutable", "application/json", "{\"name\":\"Bobby\"}", StandardCharsets.UTF_8, "ok");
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
    void exposesManuallyParsedJsonFieldsToTheDetector() throws Exception {
        app.post("/manual", ctx -> {
            String raw = ctx.body();
            Payload parsed = new Gson().fromJson(raw, Payload.class);
            assertEquals(Set.of("name", parsed.name, raw), bodyValues());
            String[] arguments = {"virtual-root/" + parsed.name};
            assertTrue(bodyValues().stream()
                    .anyMatch(value ->
                            PathTraversalDetector.INSTANCE.run(value, arguments).isDetectedAttack()));
            ctx.result("ok");
        });

        app.start("127.0.0.1", 0);
        post("/manual", "text/plain", "{\"name\":\"../fixture.txt\"}", StandardCharsets.UTF_8, "ok");
    }

    @Test
    void infersJsonSchemasOnlyFromParsedBodies() throws Exception {
        app.post("/schema", ctx -> {
            String text = ctx.body();
            var schema = GetApiInfo.getApiInfo(Context.get()).body();
            switch (text) {
                case "" -> {
                    assertNull(schema);
                    assertEquals(Set.of(), bodyValues());
                }
                case "{" -> {
                    assertNull(schema);
                    assertEquals(Set.of(text), bodyValues());
                }
                case "\"Bobby\"" ->
                    assertEquals(DataSchemaType.STRING, schema.schema().type());
                default -> {
                    assertEquals(DataSchemaType.OBJECT, schema.schema().type());
                    assertEquals(
                            DataSchemaType.STRING,
                            schema.schema().properties().get("name").type());
                }
            }
            ctx.result("ok");
        });

        app.start("127.0.0.1", 0);
        for (String text : List.of("", "{", "{\"name\":\"Bobby\"}", "\"Bobby\"")) {
            post("/schema", "application/json", text, StandardCharsets.UTF_8, "ok");
        }
    }

    @Test
    void prefersDeserializedBodyOverRawText() throws Exception {
        app.post("/json", ctx -> {
            String raw = ctx.body();
            assertEquals(Set.of("name", "Bobby", raw), bodyValues());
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
