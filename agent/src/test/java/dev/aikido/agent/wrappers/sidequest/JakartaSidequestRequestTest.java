package dev.aikido.agent.wrappers.sidequest;

import static org.junit.jupiter.api.Assertions.*;

import com.google.gson.Gson;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import dev.aikido.agent.wrappers.spring.SpringMVCJakartaWrapper;
import dev.aikido.agent_api.background.cloud.api.ReportingApiHTTP;
import dev.aikido.agent_api.context.Context;
import dev.aikido.agent_api.context.SpringMVCContextObject;
import dev.aikido.agent_api.sidequest.Sidequest;
import dev.aikido.agent_api.storage.SidequestWatchlist.Settings;
import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.ServletInputStream;
import jakarta.servlet.ServletOutputStream;
import jakarta.servlet.http.HttpServlet;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletRequestWrapper;
import jakarta.servlet.http.HttpServletResponse;
import jakarta.servlet.http.HttpServletResponseWrapper;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.net.Socket;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.time.Duration;
import java.util.Base64;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import java.util.zip.GZIPOutputStream;
import net.bytebuddy.ByteBuddy;
import net.bytebuddy.asm.Advice;
import net.bytebuddy.dynamic.loading.ClassLoadingStrategy;
import net.bytebuddy.implementation.SuperMethodCall;
import org.apache.catalina.startup.Tomcat;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class JakartaSidequestRequestTest extends SidequestFormTestSupport {
    @Test
    void servesEncodedDecoyBytesAndOnlyTheDecoyCookie(@TempDir Path directory) throws Exception {
        var buffer = new ByteArrayOutputStream();
        try (var gzip = new GZIPOutputStream(buffer)) {
            gzip.write("decoy".getBytes(StandardCharsets.UTF_8));
        }
        byte[] encoded = buffer.toByteArray();
        Sidequest.useApi(new ReportingApiHTTP("", 1, null) {
            @Override
            public JsonObject fetchSidequestResponse(Object payload, long deadline) {
                return JsonParser.parseString("""
                        {"kind":"decoy","status":202,"bodyBase64":"%s",
                         "headers":{"Content-Encoding":"gzip","Set-Cookie":"session=decoy; Path=/",
                                    "Content-Length":"999","Cache-Control":"public","rEfReSh":"0"}}
                        """.formatted(Base64.getEncoder().encodeToString(encoded)))
                        .getAsJsonObject();
            }
        });

        var filter = instrumentedFilter();
        Tomcat tomcat = localTomcat(directory);
        var context = tomcat.addContext("", directory.toString());
        Tomcat.addServlet(context, "decoy", new HttpServlet() {
            @Override
            protected void doGet(HttpServletRequest request, HttpServletResponse response)
                    throws IOException, ServletException {
                response.setHeader("Set-Cookie", "session=upstream");
                response.setHeader("Content-Encoding", "br");
                response.setHeader("Refresh", "5");
                response.setHeader("X-Content-Type-Options", "nosniff");
                filter.doFilterInternal(request, response, (req, res) -> fail("Application ran after decoy takeover"));
            }
        });
        context.addServletMappingDecoded("/decoy", "decoy");
        try {
            tomcat.start();
            var request = HttpRequest.newBuilder(URI.create(
                            "http://127.0.0.1:" + tomcat.getConnector().getLocalPort() + "/decoy"))
                    .timeout(Duration.ofSeconds(5))
                    .build();
            var response = HttpClient.newHttpClient().send(request, HttpResponse.BodyHandlers.ofByteArray());
            assertEquals(202, response.statusCode());
            assertArrayEquals(encoded, response.body());
            assertEquals(
                    encoded.length,
                    response.headers().firstValueAsLong("Content-Length").orElseThrow());
            assertEquals(List.of("gzip"), response.headers().allValues("Content-Encoding"));
            assertEquals(List.of("session=decoy; Path=/"), response.headers().allValues("Set-Cookie"));
            assertEquals(List.of("no-store"), response.headers().allValues("Cache-Control"));
            assertTrue(response.headers().allValues("Refresh").isEmpty());
            assertEquals(List.of("nosniff"), response.headers().allValues("X-Content-Type-Options"));
        } finally {
            tomcat.stop();
            tomcat.destroy();
        }
    }

    @Test
    void failedDecoyTakeoverSkipsAppAndResponseReportingWithoutReadingTheBody(@TempDir Path directory)
            throws Exception {
        Sidequest.useApi(new ReportingApiHTTP("", 1, null) {
            @Override
            public JsonObject fetchSidequestResponse(Object payload, long deadline) {
                return JsonParser.parseString("""
                        {"kind":"decoy","status":202,"bodyBase64":"ZGVjb3k="}
                        """).getAsJsonObject();
            }
        });
        var filter = instrumentedFilter();
        var writes = new AtomicInteger();
        var applicationCalls = new AtomicInteger();
        var reportedStatuses = new AtomicInteger();
        Tomcat tomcat = localTomcat(directory);
        var context = tomcat.addContext("", directory.toString());
        Tomcat.addServlet(context, "decoy", new HttpServlet() {
            @Override
            protected void doPost(HttpServletRequest request, HttpServletResponse response)
                    throws IOException, ServletException {
                var unreadForm = new HttpServletRequestWrapper(request) {
                    @Override
                    public ServletInputStream getInputStream() {
                        return fail("Generic decoy tried to read the body");
                    }

                    @Override
                    public Map<String, String[]> getParameterMap() {
                        return fail("Generic decoy tried to parse the body");
                    }
                };
                var failingResponse = new HttpServletResponseWrapper(response) {
                    @Override
                    public ServletOutputStream getOutputStream() throws IOException {
                        writes.incrementAndGet();
                        throw new IOException("Test write failure");
                    }

                    @Override
                    public int getStatus() {
                        if (Context.get() != null) {
                            reportedStatuses.incrementAndGet();
                        }
                        return super.getStatus();
                    }
                };
                filter.doFilterInternal(unreadForm, failingResponse, (req, res) -> applicationCalls.incrementAndGet());
            }
        });
        context.addServletMappingDecoded("/decoy", "decoy");
        try {
            tomcat.start();
            var request = HttpRequest.newBuilder(URI.create("http://127.0.0.1:"
                            + tomcat.getConnector().getLocalPort() + "/decoy?source=caf%C3%A9&source=home"))
                    .timeout(Duration.ofSeconds(5))
                    .header("Content-Type", CONTENT_TYPE)
                    .header("Content-Encoding", "gzip")
                    .POST(HttpRequest.BodyPublishers.ofString(FORM))
                    .build();
            var response = HttpClient.newHttpClient().send(request, HttpResponse.BodyHandlers.ofString());
            assertEquals(500, response.statusCode());
            assertEquals("", response.body());
            assertEquals(1, writes.get());
            assertEquals(0, applicationCalls.get());
            assertEquals(0, reportedStatuses.get());
        } finally {
            tomcat.stop();
            tomcat.destroy();
        }
    }

    @Test
    void readsAndReplaysARealServletFormAndPreservesPreviouslyParsedParameters(@TempDir Path directory)
            throws Exception {
        Tomcat tomcat = localTomcat(directory);
        tomcat.getConnector().setURIEncoding("ISO-8859-1");
        var context = tomcat.addContext("", directory.toString());
        var submitted = new AtomicInteger();
        var submittedChallenge = new AtomicReference<String>();
        var lookupFinished = new CountDownLatch(1);
        var filter = instrumentedFilter();
        Tomcat.addServlet(context, "form", new HttpServlet() {
            @Override
            protected void doPut(HttpServletRequest request, HttpServletResponse response)
                    throws IOException, ServletException {
                filter.doFilterInternal(request, response, (req, res) -> {
                    assertInstanceOf(JakartaSidequestRequest.class, req);
                    byte[] body = req.getInputStream().readAllBytes();
                    res.setContentLength(body.length);
                    res.getOutputStream().write(body);
                });
            }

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
            protected void doPost(HttpServletRequest request, HttpServletResponse response)
                    throws IOException, ServletException {
                if (request.getRequestURI().equals("/empty")) {
                    filter.doFilterInternal(request, response, (req, res) -> {
                        assertInstanceOf(JakartaSidequestRequest.class, req);
                        assertEquals(-1, req.getReader().read());
                        res.getWriter().write("empty");
                    });
                    return;
                }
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
                HttpServletRequest applicationRequest = replay.acquiredInputStream() ? replay : request;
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
                var fields = new Gson().toJsonTree(payload).getAsJsonObject().getAsJsonObject("bodyFields");
                submittedChallenge.set(
                        fields.has("challenge") ? fields.get("challenge").getAsString() : null);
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
            String latin1Body = "challenge=caf%E9";
            assertTrue(postFormTogether(port, latin1Body).endsWith("\r\n\r\ncafé\ncafé\n" + latin1Body + "\n"));
            assertEquals("café", submittedChallenge.get());
            assertEquals(2, submitted.get());
            assertEquals("empty", postForm(client, url + "/empty", ""));
            assertEquals(3, submitted.get());
            assertEquals("{\"challenge\":42}", putChunkedJson(port));
            assertEquals("42.0", submittedChallenge.get());
            assertEquals(4, submitted.get());
        } finally {
            Sidequest.useApi(null);
            tomcat.stop();
            tomcat.destroy();
        }
    }

    private static Tomcat localTomcat(Path directory) {
        Tomcat tomcat = new Tomcat();
        tomcat.setBaseDir(directory.toString());
        tomcat.setPort(0);
        tomcat.getConnector().setProperty("address", "127.0.0.1");
        return tomcat;
    }

    private static JakartaFilterFixture instrumentedFilter() throws ReflectiveOperationException {
        return new ByteBuddy()
                .subclass(JakartaFilterFixture.class)
                .method(new SpringMVCJakartaWrapper().getMatcher())
                .intercept(
                        Advice.to(SpringMVCJakartaWrapper.SpringMVCAdvice.class).wrap(SuperMethodCall.INSTANCE))
                .make()
                .load(JakartaFilterFixture.class.getClassLoader(), ClassLoadingStrategy.Default.WRAPPER)
                .getLoaded()
                .getConstructor()
                .newInstance();
    }

    public static class JakartaFilterFixture {
        public void doFilterInternal(HttpServletRequest request, HttpServletResponse response, FilterChain chain)
                throws IOException, ServletException {
            chain.doFilter(request, response);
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

    private static String putChunkedJson(int port) throws IOException {
        String body = "{\"challenge\":42}";
        try (var socket = new Socket("127.0.0.1", port)) {
            socket.setSoTimeout(5000);
            String request = "PUT /form HTTP/1.1\r\nHost: localhost\r\nConnection: close\r\n"
                    + "Content-Type: application/json\r\nTransfer-Encoding: chunked\r\n\r\n"
                    + Integer.toHexString(body.length()) + "\r\n" + body + "\r\n0\r\n\r\n";
            socket.getOutputStream().write(request.getBytes(StandardCharsets.US_ASCII));
            String response = new String(socket.getInputStream().readAllBytes(), StandardCharsets.US_ASCII);
            assertTrue(response.startsWith("HTTP/1.1 200"), response);
            return response.substring(response.indexOf("\r\n\r\n") + 4);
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
