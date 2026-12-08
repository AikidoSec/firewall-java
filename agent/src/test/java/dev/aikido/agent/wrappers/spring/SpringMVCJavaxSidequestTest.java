package dev.aikido.agent.wrappers.spring;

import static org.junit.jupiter.api.Assertions.*;

import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import dev.aikido.agent.wrappers.sidequest.JavaxSidequestRequest;
import dev.aikido.agent.wrappers.sidequest.SidequestFormTestSupport;
import dev.aikido.agent_api.background.cloud.api.ReportingApiHTTP;
import dev.aikido.agent_api.context.Context;
import dev.aikido.agent_api.sidequest.Sidequest;
import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.List;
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
    void decoyWriteFailureAfterResetDoesNotRunTheApplication() throws Exception {
        Sidequest.useApi(new ReportingApiHTTP("", 1, null) {
            @Override
            public JsonObject fetchSidequestResponse(Object payload, long deadline) {
                return JsonParser.parseString("""
                        {"kind":"decoy","status":202,"bodyBase64":"ZGVjb3k=","headers":{"X-Decoy":"yes"}}
                        """).getAsJsonObject();
            }
        });
        var request = new MockHttpServletRequest("GET", "/decoy");
        request.setRemoteAddr("127.0.0.1");
        var writes = new AtomicInteger();
        var response = new MockHttpServletResponse() {
            @Override
            public ServletOutputStream getOutputStream() {
                writes.incrementAndGet();
                return new FormOutputStream();
            }
        };
        response.addHeader("X-Content-Type-Options", "nosniff");

        instrumentedFilter().doFilter(request, response, (req, res) -> fail("Application ran after decoy takeover"));

        assertEquals(1, writes.get());
        assertEquals(500, response.getStatus());
        assertTrue(response.isCommitted());
        assertEquals(0, response.getContentAsByteArray().length);
        assertNull(response.getHeader("X-Decoy"));
        assertEquals("nosniff", response.getHeader("X-Content-Type-Options"));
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
