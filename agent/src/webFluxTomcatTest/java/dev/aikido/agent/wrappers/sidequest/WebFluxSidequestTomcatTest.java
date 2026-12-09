package dev.aikido.agent.wrappers.sidequest;

import static org.junit.jupiter.api.Assertions.*;

import com.google.gson.Gson;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import dev.aikido.agent.wrappers.spring.SpringWebfluxWrapper;
import dev.aikido.agent_api.background.cloud.api.ReportingApiHTTP;
import dev.aikido.agent_api.sidequest.Sidequest;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.file.Path;
import java.time.Duration;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import net.bytebuddy.ByteBuddy;
import net.bytebuddy.agent.ByteBuddyAgent;
import net.bytebuddy.asm.Advice;
import net.bytebuddy.dynamic.loading.ClassReloadingStrategy;
import org.apache.catalina.startup.Tomcat;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.http.server.reactive.TomcatHttpHandlerAdapter;
import org.springframework.web.server.adapter.HttpWebHandlerAdapter;

class WebFluxSidequestTomcatTest extends SidequestFormTestSupport {
    private static final String DECOY = """
            {"kind":"decoy","status":202,"bodyBase64":"ZGVjb3k=","headers":{"X-Decoy":"yes"}}
            """;
    private static final String FORM_ACTION = """
            {"kind":"form","continuationId":"test","bodyFields":["challenge"]}
            """;
    private final AtomicInteger appCalls = new AtomicInteger();
    private ClassReloadingStrategy reloading;
    private Tomcat tomcat;

    @BeforeEach
    void startServer(@TempDir Path directory) throws Exception {
        reloading = ClassReloadingStrategy.of(ByteBuddyAgent.install());
        new ByteBuddy()
                .redefine(HttpWebHandlerAdapter.class)
                .visit(Advice.to(SpringWebfluxWrapper.SpringWebfluxAdvice.class)
                        .on(new SpringWebfluxWrapper().getMatcher()))
                .make()
                .load(HttpWebHandlerAdapter.class.getClassLoader(), reloading);

        var handler = new HttpWebHandlerAdapter(exchange -> {
            appCalls.incrementAndGet();
            exchange.getResponse().getHeaders().set("X-App", "yes");
            return exchange.getResponse().writeWith(exchange.getRequest().getBody());
        });
        tomcat = new Tomcat();
        tomcat.setBaseDir(directory.toString());
        tomcat.setPort(0);
        tomcat.getConnector().setProperty("address", "127.0.0.1");
        var context = tomcat.addContext("", directory.toString());
        Tomcat.addServlet(context, "webflux", new TomcatHttpHandlerAdapter(handler))
                .setAsyncSupported(true);
        context.addServletMappingDecoded("/", "webflux");
        tomcat.start();
    }

    @AfterEach
    void stopServer() throws Exception {
        try {
            if (tomcat != null) {
                try {
                    tomcat.stop();
                } finally {
                    tomcat.destroy();
                }
            }
        } finally {
            if (reloading != null) {
                reloading.reset(HttpWebHandlerAdapter.class);
            }
        }
    }

    @Test
    void writesADecoyAndReplaysAFormOnAMissWithoutReactorNetty() throws Exception {
        assertThrows(ClassNotFoundException.class, () -> Class.forName("reactor.netty.http.server.HttpServerRequest"));

        var submittedFields = new AtomicReference<JsonObject>();
        var gson = new Gson();
        Sidequest.useApi(new ReportingApiHTTP("", 1, null) {
            @Override
            public JsonObject fetchSidequestResponse(Object payload, long deadline) {
                String path =
                        gson.toJsonTree(payload).getAsJsonObject().get("path").getAsString();
                return JsonParser.parseString("/decoy".equals(path) ? DECOY : FORM_ACTION)
                        .getAsJsonObject();
            }

            @Override
            public JsonObject submitSidequestForm(Object payload, long deadline) {
                submittedFields.set(gson.toJsonTree(payload).getAsJsonObject().getAsJsonObject("bodyFields"));
                return null;
            }
        });

        var baseUri = URI.create("http://127.0.0.1:" + tomcat.getConnector().getLocalPort());
        var client = HttpClient.newHttpClient();
        var decoy = client.send(
                HttpRequest.newBuilder(baseUri.resolve("/decoy"))
                        .timeout(Duration.ofSeconds(5))
                        .build(),
                HttpResponse.BodyHandlers.ofString());
        assertEquals(202, decoy.statusCode());
        assertEquals("yes", decoy.headers().firstValue("X-Decoy").orElseThrow());
        assertEquals("decoy", decoy.body());
        assertEquals(0, appCalls.get());

        var miss = client.send(
                HttpRequest.newBuilder(baseUri.resolve("/form"))
                        .timeout(Duration.ofSeconds(5))
                        .header("Content-Type", CONTENT_TYPE)
                        .POST(HttpRequest.BodyPublishers.ofString(FORM))
                        .build(),
                HttpResponse.BodyHandlers.ofString());
        assertEquals(200, miss.statusCode());
        assertEquals("yes", miss.headers().firstValue("X-App").orElseThrow());
        assertEquals(FORM, miss.body());
        assertEquals(1, appCalls.get());
        assertEquals(JsonParser.parseString("{\"challenge\":\"a+b z\"}"), submittedFields.get());
    }
}
