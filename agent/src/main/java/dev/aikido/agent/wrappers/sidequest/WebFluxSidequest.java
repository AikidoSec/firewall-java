package dev.aikido.agent.wrappers.sidequest;

import dev.aikido.agent_api.collectors.WebResponseCollector;
import dev.aikido.agent_api.context.Context;
import dev.aikido.agent_api.context.ContextObject;
import dev.aikido.agent_api.sidequest.Sidequest;
import dev.aikido.agent_api.storage.SidequestWatchlist;
import java.io.ByteArrayOutputStream;
import java.time.Duration;
import java.util.List;
import org.springframework.core.io.buffer.DataBuffer;
import org.springframework.core.io.buffer.DataBufferUtils;
import org.springframework.core.io.buffer.DefaultDataBufferFactory;
import org.springframework.http.server.reactive.ServerHttpRequest;
import org.springframework.http.server.reactive.ServerHttpRequestDecorator;
import org.springframework.http.server.reactive.ServerHttpResponse;
import org.springframework.web.server.adapter.HttpWebHandlerAdapter;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;
import reactor.core.scheduler.Schedulers;

public final class WebFluxSidequest extends ServerHttpRequestDecorator {
    private static final ThreadLocal<Boolean> RESUMING = new ThreadLocal<>();
    private volatile Flux<byte[]> replay;

    private WebFluxSidequest(ServerHttpRequest request) {
        super(request);
    }

    public static boolean isResuming() {
        return Boolean.TRUE.equals(RESUMING.get());
    }

    /** Returns a publisher that attempts to serve a decoy, or resumes the original WebFlux handler on fallthrough. */
    public static Mono<Void> handle(
            HttpWebHandlerAdapter adapter,
            ServerHttpRequest request,
            ServerHttpResponse response,
            ContextObject context,
            String path,
            SidequestWatchlist.Settings settings) {
        WebFluxSidequest decorated = new WebFluxSidequest(request);
        return Mono.fromCallable(() -> Sidequest.tryRequest(settings, context, path, decorated::readForm))
                .subscribeOn(Schedulers.boundedElastic())
                .flatMap(decoy -> writeDecoy(response, decoy, context).thenReturn(true))
                .switchIfEmpty(decorated.resume(adapter, response, context).thenReturn(false))
                .then();
    }

    private Mono<Void> resume(HttpWebHandlerAdapter adapter, ServerHttpResponse response, ContextObject context) {
        // Re-enter the adapter with the original request or its replayable body and skip the already-run advice.
        return WebFluxRequestContext.resume(
                context,
                Mono.fromDirect(subscriber -> WebFluxRequestContext.inScope(context, () -> {
                    Mono<Void> result;
                    RESUMING.set(true);
                    try {
                        result = adapter.handle(replay == null ? getDelegate() : this, response);
                    } finally {
                        RESUMING.remove();
                    }
                    result.subscribe(subscriber);
                })));
    }

    private byte[] readForm(int limit, long deadline) {
        long length = getHeaders().getContentLength();
        if (!Sidequest.canReadForm(
                getHeaders().getFirst("Content-Type"), getHeaders().getFirst("Content-Encoding"), length, limit)) {
            return null;
        }
        // The server frames this stream using the known, bounded Content-Length. Cache bytes rather than pooled buffers
        // so the application's subscription can replay them even after a timed-out continuation.
        replay = super.getBody().map(WebFluxSidequest::copyAndRelease).cache();
        long remaining = deadline - System.nanoTime();
        if (remaining <= 0) {
            return null;
        }
        byte[] body = replay.collect(ByteArrayOutputStream::new, ByteArrayOutputStream::writeBytes)
                .map(ByteArrayOutputStream::toByteArray)
                .block(Duration.ofNanos(remaining));
        return body != null && body.length == length ? body : null;
    }

    @Override
    public Flux<DataBuffer> getBody() {
        Flux<byte[]> body = replay;
        return body == null ? super.getBody() : body.map(DefaultDataBufferFactory.sharedInstance::wrap);
    }

    private static byte[] copyAndRelease(DataBuffer buffer) {
        try {
            byte[] bytes = new byte[buffer.readableByteCount()];
            buffer.read(bytes);
            return bytes;
        } finally {
            DataBufferUtils.release(buffer);
        }
    }

    private static Mono<Void> writeDecoy(ServerHttpResponse response, Sidequest.Decoy decoy, ContextObject context) {
        response.setRawStatusCode(decoy.status());
        var headers = response.getHeaders();
        List.copyOf(headers.keySet()).stream()
                .filter(name -> !Sidequest.keepOriginalResponseHeader(name))
                .forEach(headers::remove);
        response.getCookies().clear();
        decoy.headers().forEach(response.getHeaders()::set);
        Runnable restore = Context.openAsyncScope(context, false);
        try {
            WebResponseCollector.report(decoy.status());
        } finally {
            restore.run();
        }
        if (decoy.body().length == 0) {
            return response.setComplete();
        }
        response.getHeaders().setContentLength(decoy.body().length);
        return response.writeWith(
                Mono.fromSupplier(() -> response.bufferFactory().wrap(decoy.body())));
    }
}
