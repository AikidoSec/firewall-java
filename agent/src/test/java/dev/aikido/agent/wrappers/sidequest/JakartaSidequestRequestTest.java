package dev.aikido.agent.wrappers.sidequest;

import static org.junit.jupiter.api.Assertions.*;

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
import java.net.Socket;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.time.Duration;
import java.util.HashMap;
import java.util.Map;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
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
        tomcat.getConnector().setURIEncoding("ISO-8859-1");
        var context = tomcat.addContext("", directory.toString());
        var submitted = new AtomicInteger();
        var lookupFinished = new CountDownLatch(1);
        Tomcat.addServlet(context, "form", new HttpServlet() {
            @Override
            protected void doGet(HttpServletRequest request, HttpServletResponse response) throws IOException {
                response.setContentLength(100);
                response.setHeader("Content-Encoding", "gzip");
                response.setHeader("Set-Cookie", "session=upstream");
                response.setHeader("X-Content-Type-Options", "nosniff");
                response.getWriter().write("discarded");
                JakartaSidequestRequest.writeDecoy(response, new Sidequest.Decoy(202, Map.of(), new byte[0]));
            }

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
                if (decoy != null
                        && JakartaSidequestRequest.writeDecoy(response, decoy) != DecoyWriteResult.NOT_STARTED) {
                    return;
                }
                HttpServletRequest applicationRequest = replay.started() ? replay : request;
                if (request.getRequestURI().equals("/split")) {
                    lookupFinished.countDown();
                }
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
            int port = tomcat.getConnector().getLocalPort();
            String url = "http://127.0.0.1:" + port;
            HttpClient client = HttpClient.newHttpClient();
            var emptyDecoy = client.send(
                    HttpRequest.newBuilder(URI.create(url + "/decoy"))
                            .timeout(Duration.ofSeconds(5))
                            .build(),
                    HttpResponse.BodyHandlers.ofString());
            assertEquals(202, emptyDecoy.statusCode());
            assertEquals("", emptyDecoy.body());
            assertEquals(
                    0, emptyDecoy.headers().firstValueAsLong("Content-Length").orElse(0));
            assertTrue(emptyDecoy.headers().firstValue("Content-Encoding").isEmpty());
            assertTrue(emptyDecoy.headers().firstValue("Set-Cookie").isEmpty());
            assertEquals(
                    "nosniff",
                    emptyDecoy.headers().firstValue("X-Content-Type-Options").orElseThrow());
            String body = "challenge=a%2Bb+z&extra=ignored";
            assertTrue(postFormTogether(port, body).endsWith("\r\n\r\na+b z\ncaf\u00e9\n" + body + "\n"));
            assertEquals(1, submitted.get());
            assertEquals("a+b z\ncaf\u00e9\n", postForm(client, url + "/parsed", body));
            assertEquals(1, submitted.get());
            assertSplitBodyReachesApp(port, body, lookupFinished);
            assertEquals(1, submitted.get());
        } finally {
            Sidequest.useApi(null);
            tomcat.stop();
            tomcat.destroy();
        }
    }

    private static String postFormTogether(int port, String body) throws IOException {
        try (var socket = new Socket("127.0.0.1", port)) {
            socket.setSoTimeout(5000);
            // The continuation only reads ready bytes. Send the headers and body together for this case.
            String request = "POST /form?source=caf%E9 HTTP/1.0\r\n"
                    + "Content-Type: application/x-www-form-urlencoded\r\nContent-Length: " + body.length()
                    + "\r\n\r\n" + body;
            socket.getOutputStream().write(request.getBytes(StandardCharsets.US_ASCII));
            return new String(socket.getInputStream().readAllBytes(), StandardCharsets.ISO_8859_1);
        }
    }

    private static void assertSplitBodyReachesApp(int port, String body, CountDownLatch lookupFinished)
            throws Exception {
        try (var socket = new Socket("127.0.0.1", port)) {
            socket.setSoTimeout(5000);
            var output = socket.getOutputStream();
            var headers = "POST /split?source=home HTTP/1.0\r\n"
                    + "Content-Type: application/x-www-form-urlencoded\r\nContent-Length: " + body.length()
                    + "\r\n\r\n";
            int split = "challenge=".length();
            output.write((headers + body.substring(0, split)).getBytes(StandardCharsets.US_ASCII));
            output.flush();
            assertTrue(lookupFinished.await(5, TimeUnit.SECONDS));
            output.write(body.substring(split).getBytes(StandardCharsets.US_ASCII));
            output.flush();
            String response = new String(socket.getInputStream().readAllBytes(), StandardCharsets.US_ASCII);
            assertTrue(response.startsWith("HTTP/1.1 200"), response);
            assertTrue(response.endsWith("\r\n\r\na+b z\nhome\n" + body + "\n"), response);
        }
    }

    private static String postForm(HttpClient client, String url, String body) throws Exception {
        var request = HttpRequest.newBuilder(URI.create(url + "?source=caf%E9"))
                .timeout(Duration.ofSeconds(5))
                .header("Content-Type", "application/x-www-form-urlencoded")
                .POST(HttpRequest.BodyPublishers.ofString(body))
                .build();
        var response = client.send(request, HttpResponse.BodyHandlers.ofString(StandardCharsets.ISO_8859_1));
        assertEquals(200, response.statusCode());
        return response.body();
    }
}
