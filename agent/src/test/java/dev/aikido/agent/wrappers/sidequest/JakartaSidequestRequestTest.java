package dev.aikido.agent.wrappers.sidequest;

import static org.junit.jupiter.api.Assertions.assertEquals;

import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import dev.aikido.agent_api.background.cloud.api.ReportingApiHTTP;
import dev.aikido.agent_api.context.SpringMVCContextObject;
import dev.aikido.agent_api.sidequest.Sidequest;
import dev.aikido.agent_api.storage.SidequestWatchlist.Settings;
import jakarta.servlet.http.HttpServlet;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import java.io.IOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.time.Duration;
import java.util.HashMap;
import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;
import org.apache.catalina.startup.Tomcat;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class JakartaSidequestRequestTest {
    @Test
    void readsAndReplaysARealServletFormAndPreservesPreviouslyParsedParameters(@TempDir Path directory)
            throws Exception {
        Tomcat tomcat = new Tomcat();
        tomcat.setBaseDir(directory.toString());
        tomcat.setPort(0);
        tomcat.getConnector().setProperty("address", "127.0.0.1");
        var context = tomcat.addContext("", directory.toString());
        var submitted = new AtomicInteger();
        Tomcat.addServlet(context, "form", new HttpServlet() {
            @Override
            protected void doPost(HttpServletRequest request, HttpServletResponse response) throws IOException {
                boolean parsedEarlier = request.getRequestURI().equals("/parsed");
                if (parsedEarlier) {
                    request.getParameterMap();
                }
                var replay = new JakartaSidequestRequest(request);
                var requestContext = new SpringMVCContextObject(
                        "POST",
                        request.getRequestURL(),
                        request.getRemoteAddr(),
                        Map.of(),
                        new HashMap<>(),
                        new HashMap<>(),
                        request.getQueryString());
                var decoy = replay.tryDecoy(new Settings(1000, 32768, 1), requestContext, request.getRequestURI());
                if (decoy != null && JakartaSidequestRequest.writeDecoy(response, decoy)) {
                    return;
                }
                HttpServletRequest applicationRequest = replay.started() ? replay : request;
                var writer = response.getWriter();
                writer.println(applicationRequest.getParameter("challenge"));
                writer.println(applicationRequest.getParameter("source"));
                if (!parsedEarlier) {
                    writer.println(
                            new String(applicationRequest.getInputStream().readAllBytes(), StandardCharsets.UTF_8));
                }
            }
        });
        context.addServletMappingDecoded("/", "form");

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
            tomcat.start();
            String url = "http://127.0.0.1:" + tomcat.getConnector().getLocalPort();
            HttpClient client = HttpClient.newHttpClient();
            String body = "challenge=a%2Bb+z&extra=ignored";
            assertEquals("a+b z\nhome\n" + body + "\n", postForm(client, url + "/form", body));
            assertEquals(1, submitted.get());
            assertEquals("a+b z\nhome\n", postForm(client, url + "/parsed", body));
            assertEquals(1, submitted.get());
        } finally {
            Sidequest.useApi(null);
            tomcat.stop();
            tomcat.destroy();
        }
    }

    private static String postForm(HttpClient client, String url, String body) throws Exception {
        var request = HttpRequest.newBuilder(URI.create(url + "?source=home"))
                .timeout(Duration.ofSeconds(5))
                .header("Content-Type", "application/x-www-form-urlencoded")
                .POST(HttpRequest.BodyPublishers.ofString(body))
                .build();
        var response = client.send(request, HttpResponse.BodyHandlers.ofString());
        assertEquals(200, response.statusCode());
        return response.body();
    }
}
