package dev.aikido.agent.wrappers.tomcat;

import static org.junit.jupiter.api.Assertions.*;

import dev.aikido.agent_api.background.cloud.api.ReportingApi;
import dev.aikido.agent_api.background.cloud.api.events.DetectedAttack.DetectedAttackEvent;
import dev.aikido.agent_api.context.Context;
import dev.aikido.agent_api.context.ContextObject;
import dev.aikido.agent_api.storage.AttackQueue;
import dev.aikido.agent_api.storage.ServiceConfigStore;
import dev.aikido.agent_api.storage.attack_wave_detector.AttackWaveDetectorStore;
import dev.aikido.agent_api.storage.routes.RoutesStore;
import dev.aikido.agent_api.storage.statistics.StatisticsStore;
import dev.aikido.agent_api.vulnerabilities.AikidoException;
import dev.aikido.agent_api.vulnerabilities.Detector;
import dev.aikido.agent_api.vulnerabilities.Scanner;
import dev.aikido.agent_api.vulnerabilities.Vulnerabilities;
import jakarta.servlet.Filter;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpServlet;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import jakarta.servlet.http.HttpServletResponseWrapper;
import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.io.StringWriter;
import java.net.URI;
import java.net.URLEncoder;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.TimeUnit;
import org.apache.catalina.connector.Request;
import org.apache.catalina.connector.Response;
import org.apache.catalina.startup.Tomcat;
import org.apache.catalina.util.ServerInfo;
import org.apache.catalina.valves.ValveBase;
import org.apache.jasper.servlet.JasperInitializer;
import org.apache.jasper.servlet.JspServlet;
import org.apache.tomcat.util.descriptor.web.FilterDef;
import org.apache.tomcat.util.descriptor.web.FilterMap;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.web.servlet.FrameworkServlet;

public class PlainTomcatTest {
    private static final String SCAN_MARKER = "zen-fixture-marker";
    private static final String FORM_MARKER = "zen-form-fixture-marker";
    private static final boolean AGENT_ENABLED = !Boolean.parseBoolean(System.getenv("AIKIDO_DISABLE"));
    private final LinkedBlockingQueue<RequestExit> exits = new LinkedBlockingQueue<>();
    private final HttpClient client = HttpClient.newHttpClient();
    private Tomcat tomcat;
    private URI baseUri;
    private final LinkedBlockingQueue<Object> formsAtJsp = new LinkedBlockingQueue<>();

    @BeforeEach
    void startTomcat(@TempDir Path directory) throws Exception {
        assertEquals("Apache Tomcat/" + System.getProperty("expectedTomcatVersion"), ServerInfo.getServerInfo());
        ServiceConfigStore.updateBlocking(false);
        AttackQueue.clear();
        RoutesStore.clear();
        StatisticsStore.clear();
        Path webRoot = Files.createDirectory(directory.resolve("web"));
        try (var jsp = getClass().getResourceAsStream("/index.jsp")) {
            Files.copy(jsp, webRoot.resolve("index.jsp"));
        }
        tomcat = new Tomcat();
        tomcat.setBaseDir(directory.resolve("tomcat").toString());
        tomcat.setPort(0);
        var connector = tomcat.getConnector();
        connector.setProperty("address", "127.0.0.1");
        connector.setProperty("maxThreads", "1");
        var webapp = tomcat.addContext("", webRoot.toString());
        webapp.addServletContainerInitializer(new JasperInitializer(), null);
        Tomcat.addServlet(webapp, "jsp", new JspServlet());
        webapp.addServletMappingDecoded("*.jsp", "jsp");
        Tomcat.addServlet(webapp, "app", new ForwardingServlet());
        webapp.addServletMappingDecoded("/view", "app");
        webapp.addServletMappingDecoded("/filtered-view", "app");
        webapp.addServletMappingDecoded("/filter-forward", "app");
        webapp.addServletMappingDecoded("/stream-view", "app");
        webapp.addServletMappingDecoded("/unwritable-view", "app");
        webapp.addServletMappingDecoded("/throw", "app");
        webapp.addServletMappingDecoded("/filter-missing.php", "app");
        webapp.addServletMappingDecoded("/servlet-missing.php", "app");
        Tomcat.addServlet(webapp, "form", new FormServlet(formsAtJsp));
        webapp.addServletMappingDecoded("/form/*", "form");
        var asyncServlet = Tomcat.addServlet(webapp, "async", new HttpServlet() {
            @Override
            protected void doGet(HttpServletRequest request, HttpServletResponse response)
                    throws IOException, ServletException {
                switch (request.getDispatcherType()) {
                    case REQUEST -> request.startAsync().dispatch("/async");
                    case ASYNC ->
                        request.getRequestDispatcher("/dispatch-target").forward(request, response);
                    default -> throw new ServletException("Unexpected fixture dispatcher");
                }
            }
        });
        asyncServlet.setAsyncSupported(true);
        webapp.addServletMappingDecoded("/async", "async");
        Tomcat.addServlet(webapp, "framework", new FrameworkServlet() {
            @Override
            protected void doGet(HttpServletRequest request, HttpServletResponse response)
                    throws IOException, ServletException {
                response.setHeader("X-Controller", "ran");
                request.getRequestDispatcher("/dispatch-target").forward(request, response);
            }
        });
        webapp.addServletMappingDecoded("/framework", "framework");
        Tomcat.addServlet(webapp, "dispatch-target", new HttpServlet() {
            @Override
            protected void doGet(HttpServletRequest request, HttpServletResponse response) throws IOException {
                response.getWriter().write(Context.get() == null ? "no request context" : "unexpected request context");
            }
        });
        webapp.addServletMappingDecoded("/dispatch-target", "dispatch-target");
        FilterDef filter = new FilterDef();
        filter.setFilterName("fixture");
        filter.setFilter((Filter) (request, response, chain) -> {
            var path = ((HttpServletRequest) request).getServletPath();
            switch (path) {
                case "/filter-forward" ->
                    request.getRequestDispatcher("/view?sample=" + SCAN_MARKER).forward(request, response);
                case "/stream-view" -> {
                    response.setContentLength(20);
                    ((HttpServletResponse) response).setHeader("Content-Encoding", "gzip");
                    response.getOutputStream().write("filter buffer".getBytes(StandardCharsets.UTF_8));
                    chain.doFilter(request, response);
                }
                case "/unwritable-view" ->
                    chain.doFilter(request, new HttpServletResponseWrapper((HttpServletResponse) response) {
                        @Override
                        public java.io.PrintWriter getWriter() throws IOException {
                            throw new IOException("Fixture response write failed");
                        }
                    });
                case "/filter-missing.php" -> {
                    ((HttpServletResponse) response).setStatus(404);
                    response.flushBuffer();
                    chain.doFilter(request, response);
                }
                default -> chain.doFilter(request, response);
            }
        });
        webapp.addFilterDef(filter);
        FilterMap filterMapping = new FilterMap();
        filterMapping.setFilterName(filter.getFilterName());
        filterMapping.addURLPattern("/filtered-view");
        filterMapping.addURLPattern("/filter-forward");
        filterMapping.addURLPattern("/stream-view");
        filterMapping.addURLPattern("/unwritable-view");
        filterMapping.addURLPattern("/filter-missing.php");
        webapp.addFilterMap(filterMapping);
        webapp.getPipeline().addValve(new ValveBase(true) {
            @Override
            public void invoke(Request request, Response response) throws IOException, ServletException {
                ContextObject before = Context.get();
                ContextObject prior = "/throw".equals(request.getRequestURI()) ? new ContextObject() : before;
                if (prior != before) {
                    Context.set(prior);
                }
                try {
                    getNext().invoke(request, response);
                } finally {
                    exits.add(new RequestExit(Thread.currentThread(), before, prior, Context.get()));
                    if (prior != before) {
                        Context.reset();
                    }
                }
            }
        });
        tomcat.start();
        baseUri = URI.create("http://127.0.0.1:" + connector.getLocalPort());
    }

    @AfterEach
    void stopTomcat() throws Exception {
        if (tomcat != null) {
            try {
                tomcat.stop();
            } finally {
                tomcat.destroy();
            }
        }
    }

    @Test
    void rendersJspWithOneRequestScopeWithoutParsingAFormBody() throws Exception {
        var query = "?sample=one&sample=two+words&caf%C3%A9=%E2%98%95&empty&bad=%FF";
        var response = send(HttpRequest.newBuilder(baseUri.resolve("/filtered-view" + query))
                .header("X-Fixture", "first")
                .header("X-Fixture", "second")
                .header("X-Forwarded-For", "203.0.113.15")
                .header("X-Forwarded-For", "127.0.0.1")
                .header("Cookie", "fixture=first; fixture=second")
                .header("Content-Type", "application/x-www-form-urlencoded")
                .POST(HttpRequest.BodyPublishers.ofString("body-only=still-readable")));
        assertEquals(200, response.statusCode());
        assertEquals("JSP rendered", response.body().trim());
        assertEquals("POST", header(response, "X-Method"));
        assertEquals(baseUri.resolve("/filtered-view" + query).toString(), header(response, "X-Url"));
        assertEquals("one,two words", header(response, "X-Query"));
        assertEquals("true", header(response, "X-Decoded"));
        assertEquals("first,second", header(response, "X-Headers"));
        assertEquals("first,second", header(response, "X-Cookies"));
        assertEquals("203.0.113.15", header(response, "X-Client-IP"));
        assertEquals("body-only=still-readable", header(response, "X-Body"));
        assertNull(takeExit().after());
        assertEquals(1, StatisticsStore.getStatsRecord().requests().total());
    }

    @Test
    void reportsAndBlocksThroughTheScannerInsideTheForward() throws Exception {
        var reportOnly = send(HttpRequest.newBuilder(baseUri.resolve("/view?sample=" + SCAN_MARKER)));
        assertEquals(200, reportOnly.statusCode());
        assertEquals("JSP rendered", reportOnly.body().trim());
        assertNull(takeExit().after());
        assertEquals(1, AttackQueue.getSize());
        assertEquals(
                0, StatisticsStore.getStatsRecord().requests().attacksDetected().blocked());

        ServiceConfigStore.updateBlocking(true);
        var blocked = send(HttpRequest.newBuilder(baseUri.resolve("/view?sample=" + SCAN_MARKER)));
        assertEquals(403, blocked.statusCode());
        assertFalse(blocked.body().contains("JSP rendered"));
        assertNull(takeExit().after());
        assertEquals(2, AttackQueue.getSize());
        assertEquals(
                1, StatisticsStore.getStatsRecord().requests().attacksDetected().blocked());
    }

    @ParameterizedTest
    @ValueSource(strings = {"parameter", "values", "names", "map", "jsp", "chunked"})
    void reportsAndBlocksAFormOnlyMarker(String access) throws Exception {
        var report = sendForm("/form/" + access, "sample=first&sample=" + FORM_MARKER, access.equals("chunked"));
        assertEquals(200, report.statusCode());
        assertEquals("JSP rendered", report.body().trim());
        assertNull(takeExit().after());
        assertEquals(Map.of("sample", List.of("first", FORM_MARKER)), formsAtJsp.remove());
        assertEquals(1, AttackQueue.getSize());
        var reported = assertInstanceOf(DetectedAttackEvent.class, AttackQueue.get());
        assertEquals("body", reported.attack().source());
        assertEquals(FORM_MARKER, reported.attack().payload());
        assertFalse(reported.attack().blocked());
        assertEquals(1, StatisticsStore.getStatsRecord().requests().total());
        assertEquals(
                0, StatisticsStore.getStatsRecord().requests().attacksDetected().blocked());

        ServiceConfigStore.updateBlocking(true);
        var block = sendForm("/form/" + access, "sample=" + FORM_MARKER, access.equals("chunked"));
        assertEquals(403, block.statusCode());
        assertFalse(block.body().contains("JSP rendered"));
        assertNull(takeExit().after());
        assertEquals(1, AttackQueue.getSize());
        var blocked = assertInstanceOf(DetectedAttackEvent.class, AttackQueue.get());
        assertEquals("body", blocked.attack().source());
        assertTrue(blocked.attack().blocked());
        assertEquals(
                1, StatisticsStore.getStatsRecord().requests().attacksDetected().blocked());
    }

    @Tag("tomcat-form-parity")
    @Test
    void preservesRepeatedParametersAndTomcatDecodingAcrossAForward() throws Exception {
        var response = sendForm("/form/echo?sample=query", "sample=one&sample=one&sample=caf%E9&other=a+b", false);
        assertEquals(200, response.statusCode());
        assertEquals("JSP rendered", response.body().trim());
        assertEquals("query%7Cone%7Cone%7Ccaf%C3%A9/a+b", header(response, "X-Fixture-Input"));
        assertNull(takeExit().after());
        if (AGENT_ENABLED) {
            assertEquals(Map.of("sample", List.of("one", "one", "café"), "other", List.of("a b")), formsAtJsp.remove());
            assertEquals(1, StatisticsStore.getStatsRecord().requests().total());
        }
    }

    @Tag("tomcat-form-parity")
    @ParameterizedTest
    @ValueSource(strings = {"stream", "reader"})
    void preservesRawBodyAndSubsequentParameterAccess(String access) throws Exception {
        String body = "sample=" + FORM_MARKER + "&other=a+b";
        var response = sendForm("/form/" + access + "?sample=query", body, false);
        assertEquals(200, response.statusCode());
        assertEquals("JSP rendered", response.body().trim());
        assertEquals(body + "/query", header(response, "X-Fixture-Input"));
        assertNull(takeExit().after());
        assertEquals(0, AttackQueue.getSize());
        assertTrue(formsAtJsp.isEmpty());
    }

    @Tag("tomcat-form-parity")
    @ParameterizedTest
    @CsvSource({"bad-value, '&bad=%GG'", "missing-name, '&=value'", "bad-query, ''", "parameter-limit, '&extra=value'"})
    void inspectsRetainedValuesWithoutChangingTomcatParseFailures(String fixture, String suffix) throws Exception {
        String path = "/form/retry";
        if (fixture.equals("bad-query")) {
            path += "?=query";
        } else if (fixture.equals("parameter-limit")) {
            tomcat.getConnector().setMaxParameterCount(1);
        }
        String body = "sample=" + FORM_MARKER + suffix;
        boolean throwsOnFirstAccess =
                System.getProperty("expectedTomcatVersion").startsWith("11.");
        boolean retainsForm = !throwsOnFirstAccess || !fixture.equals("bad-query");
        String expected = retainsForm ? FORM_MARKER : "null";

        var report = sendForm(path, body, false);
        assertEquals(200, report.statusCode());
        assertEquals("JSP rendered", report.body().trim());
        assertEquals(expected, header(report, "X-Fixture-Input"));
        assertEquals(throwsOnFirstAccess ? "InvalidParameterException" : "none", header(report, "X-Parse-Exception"));
        assertNull(takeExit().after());
        assertEquals(AGENT_ENABLED && retainsForm ? 1 : 0, AttackQueue.getSize());
        if (AGENT_ENABLED && retainsForm) {
            assertEquals(Map.of("sample", List.of(FORM_MARKER)), formsAtJsp.remove());
            ServiceConfigStore.updateBlocking(true);
            var blocked = sendForm(path, body, false);
            assertEquals(403, blocked.statusCode());
            assertEquals(expected, header(blocked, "X-Fixture-Input"));
            assertNull(takeExit().after());
            assertEquals(2, AttackQueue.getSize());
        }
    }

    @Tag("tomcat-form-parity")
    @ParameterizedTest
    @ValueSource(strings = {"connector-limit", "inspection-limit"})
    void preservesTomcatHandlingOfOversizedForms(String fixture) throws Exception {
        String body = "sample=" + FORM_MARKER;
        boolean inspectionLimit = fixture.equals("inspection-limit");
        if (inspectionLimit) {
            tomcat.getConnector().setMaxPostSize(3 * 1024 * 1024);
            body += "&padding=" + "x".repeat(2 * 1024 * 1024);
        } else {
            tomcat.getConnector().setMaxPostSize(16);
        }
        var response = sendForm("/form/invalid?sample=" + SCAN_MARKER, body, inspectionLimit);
        assertEquals(200, response.statusCode());
        assertEquals("JSP rendered", response.body().trim());
        String expected = fixture.equals("connector-limit") ? SCAN_MARKER : SCAN_MARKER + "|" + FORM_MARKER;
        if (System.getProperty("expectedTomcatVersion").startsWith("11.") && !inspectionLimit) {
            expected = "InvalidParameterException";
        }
        assertEquals(expected, header(response, "X-Fixture-Input"));
        assertNull(takeExit().after());
        assertEquals(AGENT_ENABLED ? 1 : 0, AttackQueue.getSize());
        assertTrue(formsAtJsp.isEmpty());
    }

    @Test
    void restoresThePriorContextWhenTheServletThrows() throws Exception {
        var failed = send(HttpRequest.newBuilder(baseUri.resolve("/throw?sample=previous"))
                .method("BADMETHOD", HttpRequest.BodyPublishers.noBody())
                .header("X-Forwarded-For", "203.0.113.20, 127.0.0.1"));
        assertEquals(500, failed.statusCode());
        assertEquals("true", header(failed, "X-Context-Before-Throw"));
        var failedExit = takeExit();
        assertNull(failedExit.before());
        assertNotNull(failedExit.prior());
        assertSame(failedExit.prior(), failedExit.after());
        assertEquals(1, AttackWaveDetectorStore.getSamplesForIp("203.0.113.20").size());

        var next = send(HttpRequest.newBuilder(baseUri.resolve("/view?sample=next")));
        assertEquals(200, next.statusCode());
        assertEquals("next", header(next, "X-Query"));
        var nextExit = takeExit();
        assertSame(failedExit.thread(), nextExit.thread());
        assertNull(nextExit.before());
        assertNull(nextExit.after());
    }

    @ParameterizedTest
    @CsvSource({
        "/filter-missing.php, 203.0.113.22, zen-blocked-fixture, 0",
        "/servlet-missing.php, 203.0.113.23, zen-fixture, 1"
    })
    void reportsCommittedNotFoundResponsesForAttackWaves(String path, String ip, String userAgent, int requestCount)
            throws Exception {
        var config = ServiceConfigStore.getConfig();
        config.updateBlockedLists(new ReportingApi.APIListsResponse(
                List.of(), List.of(), List.of(), "zen-blocked-fixture", null, List.of()));
        try {
            var url = baseUri.resolve(path);
            var response = send(HttpRequest.newBuilder(url)
                    .header("X-Forwarded-For", ip + ", 127.0.0.1")
                    .header("User-Agent", userAgent));
            assertEquals(404, response.statusCode());
            assertNull(takeExit().after());
            var samples = AttackWaveDetectorStore.getSamplesForIp(ip);
            assertEquals(1, samples.size());
            assertEquals(url.toString(), samples.get(0).url());
            assertEquals(
                    requestCount, StatisticsStore.getStatsRecord().requests().total());
            assertEquals(0, RoutesStore.getRoutesAsList().length);
        } finally {
            config.updateBlockedLists(
                    new ReportingApi.APIListsResponse(List.of(), List.of(), List.of(), null, null, List.of()));
        }
    }

    @ParameterizedTest
    @ValueSource(strings = {"/filter-forward", "/filter-forward?sample=original"})
    void reportsTheOriginalUrlAndScansRewrittenQueryWhenAFilterForwards(String path) throws Exception {
        var url = baseUri.resolve(path);
        var response = send(HttpRequest.newBuilder(url));
        assertEquals(200, response.statusCode());
        assertEquals("JSP rendered", response.body().trim());
        assertEquals(url.toString(), header(response, "X-Url"));
        assertEquals(url.getQuery() == null ? SCAN_MARKER : SCAN_MARKER + ",original", header(response, "X-Query"));
        assertNull(takeExit().after());
        assertEquals(1, StatisticsStore.getStatsRecord().requests().total());
        assertEquals(1, AttackQueue.getSize());
    }

    @Test
    void countsAnAsyncRequestThatForwardsOnlyOnce() throws Exception {
        var response = send(HttpRequest.newBuilder(baseUri.resolve("/async")));
        assertEquals(200, response.statusCode());
        assertEquals("no request context", response.body());
        assertNull(takeExit().after());
        assertEquals(1, StatisticsStore.getStatsRecord().requests().total());
    }

    @Test
    void leavesAFrameworkOwnedForwardAloneWithoutAFrameworkFilter() throws Exception {
        var config = ServiceConfigStore.getConfig();
        config.updateBlockedLists(new ReportingApi.APIListsResponse(
                List.of(), List.of(), List.of(), "zen-blocked-fixture", null, List.of()));
        try {
            var response = send(
                    HttpRequest.newBuilder(baseUri.resolve("/framework")).header("User-Agent", "zen-blocked-fixture"));
            assertEquals(200, response.statusCode());
            assertEquals("ran", header(response, "X-Controller"));
            assertEquals("no request context", response.body());
            assertNull(takeExit().after());
            assertEquals(0, StatisticsStore.getStatsRecord().requests().total());
        } finally {
            config.updateBlockedLists(
                    new ReportingApi.APIListsResponse(List.of(), List.of(), List.of(), null, null, List.of()));
        }
    }

    @ParameterizedTest
    @CsvSource({"/view, true", "/filter-forward, true", "/stream-view, true", "/unwritable-view, false"})
    void returnsACollectorBlockBeforeInvokingTheServlet(String path, boolean writesMessage) throws Exception {
        var config = ServiceConfigStore.getConfig();
        config.updateBlockedLists(new ReportingApi.APIListsResponse(
                List.of(), List.of(), List.of(), "zen-blocked-fixture", null, List.of()));
        try {
            var blocked = send(HttpRequest.newBuilder(baseUri.resolve(path))
                    .method("BADMETHOD", HttpRequest.BodyPublishers.noBody())
                    .header("X-Forwarded-For", "203.0.113.21, 127.0.0.1")
                    .header("User-Agent", "zen-blocked-fixture"));
            assertEquals(403, blocked.statusCode());
            assertEquals(writesMessage, blocked.body().contains("identified as a bot"));
            assertFalse(blocked.body().contains("filter buffer"));
            assertTrue(blocked.headers().firstValue("Content-Encoding").isEmpty());
            assertTrue(blocked.headers().firstValue("X-Method").isEmpty());
            assertNull(takeExit().after());
            assertTrue(AttackWaveDetectorStore.getSamplesForIp("203.0.113.21").stream()
                    .anyMatch(
                            sample -> sample.url().equals(baseUri.resolve(path).toString())));
            assertEquals(0, StatisticsStore.getStatsRecord().requests().total());
        } finally {
            config.updateBlockedLists(
                    new ReportingApi.APIListsResponse(List.of(), List.of(), List.of(), null, null, List.of()));
        }
    }

    private HttpResponse<String> send(HttpRequest.Builder request) throws Exception {
        return client.send(request.timeout(Duration.ofSeconds(15)).build(), HttpResponse.BodyHandlers.ofString());
    }

    private HttpResponse<String> sendForm(String path, String body, boolean chunked) throws Exception {
        var publisher = chunked
                ? HttpRequest.BodyPublishers.ofInputStream(
                        () -> new ByteArrayInputStream(body.getBytes(StandardCharsets.UTF_8)))
                : HttpRequest.BodyPublishers.ofString(body);
        return send(HttpRequest.newBuilder(baseUri.resolve(path))
                .header("Content-Type", "application/x-www-form-urlencoded")
                .POST(publisher));
    }

    private RequestExit takeExit() throws InterruptedException {
        var exit = exits.poll(5, TimeUnit.SECONDS);
        assertNotNull(exit);
        return exit;
    }

    private static String header(HttpResponse<String> response, String name) {
        return response.headers().firstValue(name).orElseThrow();
    }

    private record RequestExit(Thread thread, ContextObject before, ContextObject prior, ContextObject after) {}

    private static class ForwardingServlet extends HttpServlet {
        @Override
        protected void service(HttpServletRequest request, HttpServletResponse response)
                throws IOException, ServletException {
            var context = Context.get();
            if (context == null || !"Servlet".equals(context.getSource())) {
                throw new ServletException("Missing servlet context");
            }
            if ("/throw".equals(request.getServletPath())) {
                if (!List.of("previous").equals(context.getQuery().get("sample"))) {
                    throw new AssertionError("Wrong request context before the exception");
                }
                response.setHeader("X-Context-Before-Throw", "true");
                throw new ServletException("Fixture servlet failure");
            }
            if ("/servlet-missing.php".equals(request.getServletPath())) {
                response.setStatus(404);
                response.setContentLength(0);
                response.flushBuffer();
                throw new ServletException("Fixture servlet failure after committing a 404");
            }
            response.setHeader("X-Method", context.getMethod());
            response.setHeader("X-Url", context.getUrl());
            response.setHeader("X-Query", String.join(",", context.getQuery().getOrDefault("sample", List.of())));
            response.setHeader(
                    "X-Decoded",
                    Boolean.toString(List.of("☕").equals(context.getQuery().get("café"))
                            && List.of("").equals(context.getQuery().get("empty"))));
            response.setHeader(
                    "X-Headers", String.join(",", context.getHeaders().getOrDefault("x-fixture", List.of())));
            response.setHeader(
                    "X-Cookies", String.join(",", context.getCookies().getOrDefault("fixture", List.of())));
            response.setHeader("X-Client-IP", context.getRemoteAddress());
            if ("POST".equals(request.getMethod())) {
                if (context.getBody() != null || context.getQuery().containsKey("body-only")) {
                    throw new AssertionError("Request source captured the body");
                }
                response.setHeader(
                        "X-Body", new String(request.getInputStream().readAllBytes(), StandardCharsets.UTF_8));
            }
            request.setAttribute("fixture.context", context);
            request.getRequestDispatcher("/index.jsp").forward(request, response);
        }
    }

    private static class FormServlet extends HttpServlet {
        private final LinkedBlockingQueue<Object> formsAtJsp;

        FormServlet(LinkedBlockingQueue<Object> formsAtJsp) {
            this.formsAtJsp = formsAtJsp;
        }

        @Override
        protected void doPost(HttpServletRequest request, HttpServletResponse response)
                throws IOException, ServletException {
            var context = Context.get();
            assertEquals(AGENT_ENABLED, context != null);
            // Exercise the scanner's empty-body cache before Tomcat has parsed any parameters.
            if (!"/invalid".equals(request.getPathInfo())) {
                Scanner.scanForGivenVulnerability(FIXTURE_VULNERABILITY, "before-form", new String[0]);
            }
            request.setCharacterEncoding("ISO-8859-1");
            switch (request.getPathInfo()) {
                case "/parameter" -> request.getParameter("sample");
                case "/values" -> request.getParameterValues("sample");
                case "/names" -> request.getParameterNames();
                case "/map", "/chunked" -> request.getParameterMap();
                case "/jsp" -> request.setAttribute("fixture.parseInJsp", Boolean.TRUE);
                case "/echo" -> {
                    var parameters = request.getParameterMap();
                    assertEquals(List.of("sample", "other"), Collections.list(request.getParameterNames()));
                    assertEquals("query", request.getParameter("sample"));
                    assertArrayEquals(parameters.get("sample"), request.getParameterValues("sample"));
                    assertEquals(-1, request.getInputStream().read());
                    response.setHeader(
                            "X-Fixture-Input",
                            URLEncoder.encode(String.join("|", parameters.get("sample")), StandardCharsets.UTF_8) + "/"
                                    + URLEncoder.encode(request.getParameter("other"), StandardCharsets.UTF_8));
                }
                case "/stream", "/reader" -> {
                    String raw;
                    if ("/stream".equals(request.getPathInfo())) {
                        raw = new String(request.getInputStream().readAllBytes(), StandardCharsets.ISO_8859_1);
                    } else {
                        var writer = new StringWriter();
                        request.getReader().transferTo(writer);
                        raw = writer.toString();
                    }
                    response.setHeader(
                            "X-Fixture-Input", raw + "/" + String.join("|", request.getParameterValues("sample")));
                }
                case "/invalid" -> {
                    String observed;
                    try {
                        observed = String.join("|", request.getParameterValues("sample"));
                    } catch (IllegalStateException failure) {
                        observed = failure.getClass().getSimpleName();
                    }
                    response.setHeader("X-Fixture-Input", observed);
                }
                case "/retry" -> {
                    String parseException = "none";
                    try {
                        request.getParameter("sample");
                    } catch (IllegalStateException failure) {
                        parseException = failure.getClass().getSimpleName();
                    }
                    response.setHeader("X-Parse-Exception", parseException);
                    response.setHeader("X-Fixture-Input", String.valueOf(request.getParameter("sample")));
                }
                default -> throw new ServletException("Unexpected form fixture path");
            }
            request.setAttribute("fixture.context", context);
            request.setAttribute("fixture.formObserver", formsAtJsp);
            request.getRequestDispatcher("/index.jsp").forward(request, response);
        }
    }

    public static boolean allowJspRender(HttpServletRequest request, HttpServletResponse response) {
        var context = Context.get();
        if (AGENT_ENABLED != (context != null) || context != request.getAttribute("fixture.context")) {
            throw new AssertionError("The forward did not preserve the servlet context");
        }
        if (Boolean.TRUE.equals(request.getAttribute("fixture.parseInJsp"))) {
            request.getParameter("sample");
        }
        if (context != null && context.getBody() != null && request.getAttribute("fixture.formObserver") != null) {
            @SuppressWarnings("unchecked")
            var observer = (LinkedBlockingQueue<Object>) request.getAttribute("fixture.formObserver");
            observer.add(context.getBody());
        }
        try {
            Scanner.scanForGivenVulnerability(FIXTURE_VULNERABILITY, "jsp-test", new String[0]);
            return true;
        } catch (AikidoException blocked) {
            // The fixture maps Zen's existing sink exception to an HTTP response.
            response.setStatus(403);
            return false;
        }
    }

    private static final Vulnerabilities.Vulnerability FIXTURE_VULNERABILITY = new Vulnerabilities.Vulnerability() {
        @Override
        public Detector getDetector() {
            return (input, arguments) -> (SCAN_MARKER.equals(input) || FORM_MARKER.equals(input))
                    ? new Detector.DetectorResult(true, Map.of(), new AikidoException("Blocked fixture marker"))
                    : new Detector.DetectorResult();
        }

        @Override
        public String getKind() {
            return "fixture";
        }
    };
}
