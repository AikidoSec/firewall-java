package dev.aikido.agent.wrappers.javalin;

import static org.junit.jupiter.api.Assertions.*;

import dev.aikido.agent.wrappers.javalin.JavalinWrapper.JavalinAdvice;
import dev.aikido.agent.wrappers.sidequest.JakartaSidequestRequest;
import dev.aikido.agent.wrappers.sidequest.SidequestFormTestSupport;
import io.javalin.Javalin;
import io.javalin.http.servlet.JavalinServletContext;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import org.junit.jupiter.api.Test;

class JavalinSidequestTest extends SidequestFormTestSupport {
    @Test
    void replacesTheRequestBeforeTheHandlerReadsIt() throws Exception {
        var app = Javalin.create();
        try {
            app.post("/form", ctx -> {
                        assertFalse(JavalinAdvice.before(Javalin.class, (JavalinServletContext) ctx));
                        assertInstanceOf(JakartaSidequestRequest.class, ctx.req());
                        assertEquals("a+b z", ctx.req().getParameter("challenge"));
                        ctx.result(ctx.bodyAsBytes());
                    })
                    .start("127.0.0.1", 0);
            try (var socket = new Socket("127.0.0.1", app.port())) {
                socket.setSoTimeout(5000);
                // Send headers and body together so the servlet's availability check can read the form.
                String request = "POST /form HTTP/1.0\r\nContent-Type: " + CONTENT_TYPE + "\r\nContent-Length: "
                        + FORM.length() + "\r\n\r\n" + FORM;
                socket.getOutputStream().write(request.getBytes(StandardCharsets.US_ASCII));
                String response = new String(socket.getInputStream().readAllBytes(), StandardCharsets.US_ASCII);
                assertTrue(response.startsWith("HTTP/1.1 200") || response.startsWith("HTTP/1.0 200"), response);
                assertEquals(FORM, response.split("\r\n\r\n", 2)[1]);
            }
            assertEquals(1, submissionCount());
        } finally {
            app.stop();
        }
    }
}
