package dev.aikido.agent_api.middleware;

import dev.aikido.agent_api.ShouldBlockRequest;
import io.javalin.http.Context;
import io.javalin.http.Handler;

public class AikidoJavalinMiddleware implements Handler {
    @Override
    public void handle(Context ctx) throws Exception {
        ShouldBlockRequest.ShouldBlockRequestResult shouldBlockRequestResult = ShouldBlockRequest.shouldBlockRequest();
        if (shouldBlockRequestResult.block()) {
            if (shouldBlockRequestResult.data().type().equals("ratelimited")) {
                String message = "You are rate limited by Zen.";
                if (shouldBlockRequestResult.data().trigger().equals("ip")) {
                    message += " (Your IP: " + shouldBlockRequestResult.data().ip() + ")";
                }
                long retryAfterSeconds = shouldBlockRequestResult.data().retryAfterSeconds();
                if (retryAfterSeconds > 0) {
                    ctx.header("Retry-After", Long.toString(retryAfterSeconds));
                }
                setResponse(ctx, message, 429);
            } else if (shouldBlockRequestResult.data().type().equals("blocked")) {
                setResponse(ctx, "You are blocked by Zen.", 403);
            }
        }
    }

    private void setResponse(Context ctx, String text, int statusCode) {
        ctx.status(statusCode);
        ctx.contentType("text/plain");
        ctx.result(text);
        ctx.skipRemainingHandlers(); // Make sure to send.
    }
}
