package dev.aikido.agent.wrappers.sidequest;

import dev.aikido.agent_api.collectors.WebRequestCollector;
import dev.aikido.agent_api.context.Context;
import dev.aikido.agent_api.context.ContextObject;
import dev.aikido.agent_api.helpers.logging.LogManager;
import dev.aikido.agent_api.helpers.logging.Logger;
import dev.aikido.agent_api.sidequest.Sidequest;
import dev.aikido.agent_api.storage.SidequestWatchlist;
import java.io.ByteArrayOutputStream;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.concurrent.Executor;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Supplier;
import org.reactivestreams.Subscription;
import org.springframework.core.io.buffer.DataBuffer;
import org.springframework.core.io.buffer.DataBufferUtils;
import org.springframework.core.io.buffer.DefaultDataBufferFactory;
import org.springframework.http.server.reactive.ServerHttpRequest;
import org.springframework.http.server.reactive.ServerHttpRequestDecorator;
import org.springframework.http.server.reactive.ServerHttpResponse;
import org.springframework.web.server.adapter.HttpWebHandlerAdapter;
import reactor.core.publisher.BaseSubscriber;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;
import reactor.core.publisher.Sinks;
import reactor.core.scheduler.Scheduler;
import reactor.core.scheduler.Schedulers;
import reactor.netty.http.server.HttpServerRequest;

public final class WebFluxSidequest extends ServerHttpRequestDecorator {
    private static final Logger logger = LogManager.getLogger(WebFluxSidequest.class);
    private static final ThreadLocal<Boolean> RESUMING = new ThreadLocal<>();
    private static final Scheduler LOOKUP_SCHEDULER =
            Schedulers.fromExecutorService(Executors.newCachedThreadPool(work -> {
                Thread thread = new Thread(null, work, "zen-sidequest-webflux", 0, false);
                thread.setDaemon(true);
                thread.setContextClassLoader(WebFluxSidequest.class.getClassLoader());
                return thread;
            }));
    private volatile BodyReplay replay;
    private volatile boolean finished;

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
        long deadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(settings.responseTimeoutMs());
        WebFluxSidequest decorated = new WebFluxSidequest(request);
        Mono<Sidequest.Decoy> lookup = Mono.defer(() -> {
                    var attempt = Sidequest.reserveAttempt(settings);
                    if (attempt == null) {
                        return Mono.empty();
                    }
                    return Mono.using(
                            () -> attempt,
                            reserved -> decorated.scheduleLookup(reserved, context, path, deadline),
                            Sidequest.Attempt::close);
                })
                .onErrorResume(error -> {
                    logger.debug(
                            "WebFlux Sidequest lookup failed: %s",
                            error.getClass().getName());
                    return Mono.empty();
                });
        Executor eventLoop = nettyEventLoop(request);
        if (eventLoop != null) {
            lookup = lookup.publishOn(Schedulers.fromExecutor(eventLoop));
        }
        return lookup.filter(decoy -> deadline - System.nanoTime() > 0)
                .flatMap(decoy -> tryWriteDecoy(response, decoy))
                .switchIfEmpty(decorated.resume(adapter, response, context).thenReturn(false))
                .doFinally(signal -> decorated.finish())
                .then();
    }

    private Mono<Sidequest.Decoy> scheduleLookup(
            Sidequest.Attempt attempt, ContextObject context, String path, long deadline) {
        return Mono.fromCallable(() -> attempt.resolve(
                        context,
                        path,
                        context.getMethod(),
                        getHeaders().getFirst("Content-Type"),
                        this::readForm,
                        () -> StandardCharsets.UTF_8,
                        deadline))
                .subscribeOn(LOOKUP_SCHEDULER);
    }

    private static Executor nettyEventLoop(ServerHttpRequest request) {
        try {
            if (getNativeRequest(request) instanceof HttpServerRequest nettyRequest) {
                var eventLoop = new AtomicReference<Executor>();
                nettyRequest.withConnection(
                        connection -> eventLoop.set(connection.channel().eventLoop()));
                return eventLoop.get();
            }
        } catch (IllegalStateException | LinkageError ignored) {
            return null;
        }
        return null;
    }

    private Mono<Void> resume(HttpWebHandlerAdapter adapter, ServerHttpResponse response, ContextObject context) {
        // Re-enter the adapter with the original request or its replayable body and skip the already-run advice.
        return Mono.fromDirect(subscriber -> {
            Runnable restore = null;
            try {
                Mono<Void> result;
                try {
                    restore = Context.openAsyncScope(context, false);
                    WebRequestCollector.countRequest(context);
                    RESUMING.set(true);
                    try {
                        result = adapter.handle(replay == null ? getDelegate() : this, response);
                    } finally {
                        RESUMING.remove();
                    }
                } catch (RuntimeException error) {
                    result = Mono.error(error);
                } catch (LinkageError error) {
                    // Reactor treats LinkageError as fatal; wrap it so the request receives an error signal.
                    result = Mono.error(new IllegalStateException("WebFlux Sidequest could not resume the app", error));
                }
                result.subscribe(subscriber);
            } finally {
                if (restore != null) {
                    restore.run();
                }
            }
        });
    }

    private byte[] readForm(int limit, long deadline) {
        long length = getHeaders().getContentLength();
        if (!Sidequest.canReadForm(
                getHeaders().getFirst("Content-Type"), getHeaders().getFirst("Content-Encoding"), length, limit)) {
            return null;
        }
        if (deadline - System.nanoTime() <= 0) {
            return null;
        }
        var bodyReplay = new BodyReplay(limit);
        replay = bodyReplay;
        if (finished) {
            return null;
        }
        super.getBody().subscribe(bodyReplay);
        byte[] body = bodyReplay.inspected.asMono().block(Duration.ofNanos(Math.max(1, deadline - System.nanoTime())));
        return body != null && (length < 0 || body.length == length) ? body : null;
    }

    @Override
    public Flux<DataBuffer> getBody() {
        BodyReplay body = replay;
        return body == null
                ? super.getBody()
                : body.forApplication().map(DefaultDataBufferFactory.sharedInstance::wrap);
    }

    private void finish() {
        finished = true;
        BodyReplay body = replay;
        if (body != null) {
            body.cancel();
        }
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

    private static Mono<Boolean> tryWriteDecoy(ServerHttpResponse response, Sidequest.Decoy decoy) {
        Supplier<Mono<Void>> write;
        try {
            write = prepareDecoy(response, decoy);
        } catch (RuntimeException | LinkageError error) {
            logger.debug("WebFlux Sidequest could not prepare decoy response: %s", error.toString());
            return Mono.empty();
        }

        // Once the response starts changing, even an uncommitted response may contain decoy state.
        try {
            return write.get().thenReturn(true);
        } catch (LinkageError error) {
            return Mono.error(new IllegalStateException("WebFlux Sidequest could not write decoy response", error));
        }
    }

    private static Supplier<Mono<Void>> prepareDecoy(ServerHttpResponse response, Sidequest.Decoy decoy) {
        var headers = response.getHeaders();
        var headersToRemove = headers.keySet().stream()
                .filter(name -> !Sidequest.keepOriginalResponseHeader(name))
                .toList();
        var cookies = response.getCookies();
        byte[] body = decoy.body();
        var bufferFactory = body.length == 0 ? null : response.bufferFactory();
        return () -> {
            response.setRawStatusCode(decoy.status());
            headersToRemove.forEach(headers::remove);
            cookies.clear();
            decoy.headers().forEach(headers::set);
            if (body.length == 0) {
                return response.setComplete();
            }
            headers.setContentLength(body.length);
            return response.writeWith(Mono.fromSupplier(() -> bufferFactory.wrap(body)));
        };
    }

    // The request body can only be consumed once. On fallthrough, replay the inspected bytes so the app can
    // read the full body, then let it consume the remaining bytes from the same upstream subscription.
    public static final class BodyReplay extends BaseSubscriber<DataBuffer> {
        private final Sinks.One<byte[]> inspected = Sinks.one();
        private final Sinks.Many<byte[]> tail = Sinks.many().unicast().onBackpressureBuffer();
        private final ByteArrayOutputStream prefix = new ByteArrayOutputStream();
        private final int limit;
        private byte[] completeBody;
        private boolean handedOff;

        public BodyReplay(int limit) {
            this.limit = limit;
        }

        @Override
        protected void hookOnSubscribe(Subscription subscription) {
            request(1);
        }

        @Override
        protected void hookOnNext(DataBuffer buffer) {
            byte[] bytes = copyAndRelease(buffer);
            synchronized (this) {
                if (!handedOff && bytes.length <= limit - prefix.size()) {
                    prefix.writeBytes(bytes);
                    request(1);
                    return;
                }
                handedOff = true;
                tail.tryEmitNext(bytes);
                inspected.tryEmitEmpty();
            }
        }

        @Override
        protected synchronized void hookOnComplete() {
            if (handedOff) {
                inspected.tryEmitEmpty();
            } else {
                completeBody = prefix.toByteArray();
                inspected.tryEmitValue(completeBody);
            }
            tail.tryEmitComplete();
        }

        @Override
        protected synchronized void hookOnError(Throwable error) {
            inspected.tryEmitEmpty();
            tail.tryEmitError(error);
        }

        private synchronized Flux<byte[]> forApplication() {
            if (completeBody != null) {
                if (completeBody.length == 0) {
                    return Flux.empty();
                }
                return Mono.fromSupplier(completeBody::clone).flux();
            }
            handedOff = true;
            byte[] buffered = prefix.toByteArray();
            return Flux.concat(
                            buffered.length == 0 ? Flux.empty() : Mono.just(buffered),
                            tail.asFlux().doOnRequest(this::request))
                    .doOnCancel(this::cancel);
        }
    }
}
