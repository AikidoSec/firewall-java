package dev.aikido.agent.wrappers.spring;

import static org.junit.jupiter.api.Assertions.*;

import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import dev.aikido.agent.wrappers.sidequest.JavaxSidequestRequest;
import dev.aikido.agent.wrappers.sidequest.SidequestFormTestSupport;
import dev.aikido.agent_api.background.cloud.api.ReportingApi.APIListsResponse;
import dev.aikido.agent_api.background.cloud.api.ReportingApiHTTP;
import dev.aikido.agent_api.context.Context;
import dev.aikido.agent_api.sidequest.Sidequest;
import dev.aikido.agent_api.storage.ServiceConfigStore;
import dev.aikido.agent_api.storage.statistics.StatisticsStore;
import java.io.BufferedReader;
import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.io.UnsupportedEncodingException;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;
import javax.servlet.Filter;
import javax.servlet.ReadListener;
import javax.servlet.ServletInputStream;
import javax.servlet.ServletOutputStream;
import javax.servlet.WriteListener;
import javax.servlet.http.HttpServletRequest;
import net.bytebuddy.ByteBuddy;
import net.bytebuddy.asm.Advice;
import net.bytebuddy.dynamic.loading.ClassLoadingStrategy;
import org.junit.jupiter.api.Test;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.mock.web.MockHttpServletResponse;
import org.springframework.web.filter.RequestContextFilter;

class SpringMVCJavaxSidequestTest extends SidequestFormTestSupport {
    @Test
    void emptyFormStillAllowsTheApplicationToUseItsReader() throws Exception {
        var request = new MockHttpServletRequest("POST", "/empty") {
            private boolean inputStreamOpened;

            @Override
            public ServletInputStream getInputStream() {
                inputStreamOpened = true;
                return super.getInputStream();
            }

            @Override
            public BufferedReader getReader() throws UnsupportedEncodingException {
                if (inputStreamOpened) {
                    throw new IllegalStateException("getInputStream() has already been called");
                }
                return super.getReader();
            }
        };
        request.setContentType(CONTENT_TYPE);
        request.setContent(new byte[0]);
        request.setRemoteAddr("127.0.0.1");

        instrumentedFilter().doFilter(request, new MockHttpServletResponse(), (req, res) -> {
            assertInstanceOf(JavaxSidequestRequest.class, req);
            assertEquals(-1, req.getReader().read());
        });
        assertEquals(1, submissionCount());
    }

    @Test
    void passesReplayedRequestToSpring() throws Exception {
        var filter = instrumentedFilter();
        byte[] bytes = FORM.getBytes(StandardCharsets.UTF_8);
        var request = new MockHttpServletRequest("POST", "/form") {
            private final ServletInputStream stream = new FormInputStream(bytes);

            @Override
            public ServletInputStream getInputStream() {
                return stream;
            }
        };
        request.setContentType(CONTENT_TYPE);
        request.setRemoteAddr("127.0.0.1");
        request.setContent(bytes);
        var handled = new AtomicInteger();

        filter.doFilter(request, new MockHttpServletResponse(), (req, res) -> {
            handled.incrementAndGet();
            assertInstanceOf(JavaxSidequestRequest.class, req);
            assertEquals("a+b z", req.getParameter("challenge"));
            assertEquals(List.of("a+b z"), Context.get().getQuery().get("challenge"));
            assertArrayEquals(bytes, ((HttpServletRequest) req).getInputStream().readAllBytes());
        });

        assertEquals(1, handled.get());
        assertEquals(1, submissionCount());
    }

    @Test
    void parameterCollectionFailureKeepsTheReplayAndQueryAvailable() throws Exception {
        byte[] bytes = FORM.getBytes(StandardCharsets.UTF_8);
        var request = new MockHttpServletRequest("POST", "/form") {
            private final ServletInputStream stream = new FormInputStream(bytes);

            @Override
            public ServletInputStream getInputStream() {
                return stream;
            }

            @Override
            public Map<String, String[]> getParameterMap() {
                throw new IllegalStateException("Test parameter parsing failure");
            }
        };
        request.setRemoteAddr("127.0.0.1");
        request.setContentType(CONTENT_TYPE);
        request.setContent(bytes);
        request.setQueryString("source=home");

        instrumentedFilter().doFilter(request, new MockHttpServletResponse(), (req, res) -> {
            assertInstanceOf(JavaxSidequestRequest.class, req);
            assertEquals(List.of("home"), Context.get().getQuery().get("source"));
            assertArrayEquals(bytes, req.getInputStream().readAllBytes());
        });
        assertEquals(1, submissionCount());
    }

    @Test
    void leavesChunkedPostFormParametersToTheContainerAfterLookup() throws Exception {
        var lookups = new AtomicInteger();
        Sidequest.useApi(new ReportingApiHTTP("", 1, null) {
            @Override
            public JsonObject fetchSidequestResponse(Object payload, long deadline) {
                lookups.incrementAndGet();
                return JsonParser.parseString("""
                        {"kind":"form","continuationId":"test","bodyFields":["challenge"]}
                        """).getAsJsonObject();
            }

            @Override
            public JsonObject submitSidequestForm(Object payload, long deadline) {
                return fail("Chunked POST form reached /submit");
            }
        });
        var streamOpens = new AtomicInteger();
        var request = new MockHttpServletRequest("POST", "/form") {
            @Override
            public ServletInputStream getInputStream() {
                streamOpens.incrementAndGet();
                return super.getInputStream();
            }
        };
        request.setRemoteAddr("127.0.0.1");
        request.setContentType(CONTENT_TYPE);
        request.addHeader("Transfer-Encoding", "chunked");
        request.addParameter("challenge", "container value");
        assertEquals(-1, request.getContentLengthLong());

        instrumentedFilter().doFilter(request, new MockHttpServletResponse(), (req, res) -> {
            assertSame(request, req);
            assertEquals("container value", req.getParameter("challenge"));
            assertEquals(List.of("container value"), Context.get().getQuery().get("challenge"));
        });
        assertEquals(1, lookups.get());
        assertEquals(0, streamOpens.get());
    }

    @Test
    void submitsNonPostContinuationsAndReplaysTheOriginalBodyOnAMiss() throws Exception {
        var filter = instrumentedFilter();
        var request = new MockHttpServletRequest("PATCH", "/form");
        request.setRemoteAddr("127.0.0.1");
        request.setContentType(CONTENT_TYPE);
        request.setContent(FORM.getBytes(StandardCharsets.UTF_8));
        filter.doFilter(request, new MockHttpServletResponse(), (req, res) -> {
            assertNull(req.getParameter("challenge"));
            assertArrayEquals(
                    FORM.getBytes(StandardCharsets.UTF_8), req.getInputStream().readAllBytes());
        });

        String json = "{\"challenge\":true}";
        var jsonRequest = new MockHttpServletRequest("PUT", "/form");
        jsonRequest.setRemoteAddr("127.0.0.1");
        jsonRequest.setContentType("application/json");
        jsonRequest.setContent(json.getBytes(StandardCharsets.UTF_8));
        long hitsBefore = StatisticsStore.getStatsRecord().requests().total();
        filter.doFilter(jsonRequest, new MockHttpServletResponse(), (req, res) -> {
            assertNull(req.getParameter("challenge"));
            assertEquals(json, req.getReader().readLine());
        });
        assertEquals(hitsBefore + 1, StatisticsStore.getStatsRecord().requests().total());
        assertEquals(2, submissionCount());
    }

    @Test
    void decoyWriteFailureAfterResetDoesNotRunTheApplication() throws Exception {
        Sidequest.useApi(new ReportingApiHTTP("", 1, null) {
            @Override
            public JsonObject fetchSidequestResponse(Object payload, long deadline) {
                return JsonParser.parseString("""
                        {"kind":"decoy","status":202,"bodyBase64":"ZGVjb3k=","headers":{"X-Decoy":"yes"}}
                        """).getAsJsonObject();
            }
        });
        var request = new MockHttpServletRequest("POST", "/decoy") {
            @Override
            public ServletInputStream getInputStream() {
                return fail("Generic decoy tried to read the body");
            }

            @Override
            public Map<String, String[]> getParameterMap() {
                return fail("Generic decoy tried to parse the body");
            }
        };
        request.setRemoteAddr("127.0.0.1");
        request.setContentType(CONTENT_TYPE);
        request.addHeader("Content-Encoding", "gzip");
        request.setQueryString("source=caf%C3%A9&source=home");
        var writes = new AtomicInteger();
        var reportedStatuses = new AtomicInteger();
        var response = new MockHttpServletResponse() {
            @Override
            public ServletOutputStream getOutputStream() {
                writes.incrementAndGet();
                return new FormOutputStream();
            }

            @Override
            public int getStatus() {
                if (Context.get() != null) {
                    reportedStatuses.incrementAndGet();
                }
                return super.getStatus();
            }
        };
        response.addHeader("X-Content-Type-Options", "nosniff");
        long hitsBefore = StatisticsStore.getStatsRecord().requests().total();

        instrumentedFilter().doFilter(request, response, (req, res) -> fail("Application ran after decoy takeover"));

        assertEquals(1, writes.get());
        assertEquals(500, response.getStatus());
        assertEquals(0, reportedStatuses.get());
        assertEquals(hitsBefore, StatisticsStore.getStatsRecord().requests().total());
        assertTrue(response.isCommitted());
        assertEquals(0, response.getContentAsByteArray().length);
        assertNull(response.getHeader("X-Decoy"));
        assertEquals("nosniff", response.getHeader("X-Content-Type-Options"));
    }

    @Test
    void blockedRequestsAreNotCounted() throws Exception {
        ServiceConfigStore.updateFromAPIListsResponse(new APIListsResponse(null, null, null, "test-bot", null, null));
        try {
            var request = new MockHttpServletRequest("GET", "/blocked");
            request.setRemoteAddr("127.0.0.1");
            request.addHeader("User-Agent", "test-bot");
            var response = new MockHttpServletResponse();
            long hitsBefore = StatisticsStore.getStatsRecord().requests().total();

            instrumentedFilter().doFilter(request, response, (req, res) -> fail("Application ran after blocking"));

            assertEquals(403, response.getStatus());
            assertTrue(response.getContentAsString().contains("identified as a bot"));
            assertEquals(hitsBefore, StatisticsStore.getStatsRecord().requests().total());
        } finally {
            ServiceConfigStore.updateFromAPIListsResponse(new APIListsResponse(null, null, null, null, null, null));
        }
    }

    private static Filter instrumentedFilter() throws ReflectiveOperationException {
        var wrapper = new SpringMVCJavaxWrapper();
        return (Filter) new ByteBuddy()
                .redefine(RequestContextFilter.class)
                .visit(Advice.to(SpringMVCJavaxWrapper.SpringMVCAdvice.class).on(wrapper.getMatcher()))
                .make()
                .load(RequestContextFilter.class.getClassLoader(), ClassLoadingStrategy.Default.CHILD_FIRST)
                .getLoaded()
                .getConstructor()
                .newInstance();
    }

    private static final class FormOutputStream extends ServletOutputStream {
        @Override
        public void write(int value) throws IOException {
            throw new IOException("Test write failure");
        }

        @Override
        public boolean isReady() {
            return true;
        }

        @Override
        public void setWriteListener(WriteListener listener) {
            throw new UnsupportedOperationException();
        }
    }

    private static final class FormInputStream extends ServletInputStream {
        private final ByteArrayInputStream bytes;

        private FormInputStream(byte[] bytes) {
            this.bytes = new ByteArrayInputStream(bytes);
        }

        @Override
        public int read() {
            return bytes.read();
        }

        @Override
        public int available() {
            return bytes.available();
        }

        @Override
        public boolean isFinished() {
            return available() == 0;
        }

        @Override
        public boolean isReady() {
            return !isFinished();
        }

        @Override
        public void setReadListener(ReadListener listener) {
            throw new UnsupportedOperationException();
        }
    }
}
