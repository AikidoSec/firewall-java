package dev.aikido.agent.wrappers.spring;

import dev.aikido.agent.wrappers.spring.ReactorContextBridge.InstalledHooks;
import dev.aikido.agent.wrappers.spring.ReactorContextBridge.Request;
import dev.aikido.agent_api.collectors.WebResponseCollector;
import dev.aikido.agent_api.context.Context;
import dev.aikido.agent_api.context.SpringWebfluxContextObject;
import dev.aikido.agent_api.helpers.logging.LogManager;
import org.reactivestreams.Subscription;
import reactor.core.CoreSubscriber;
import reactor.core.Fuseable;
import reactor.core.Fuseable.ConditionalSubscriber;
import reactor.core.Fuseable.QueueSubscription;
import reactor.core.Scannable;
import reactor.core.publisher.Hooks;
import reactor.core.publisher.Mono;
import reactor.core.publisher.Operators;
import reactor.core.scheduler.Schedulers;

public final class ReactorRequestPropagation {
    private static final String KEY = "dev.aikido.zen.requestContext";
    private static final Request NO_REQUEST = new Request(null, false);
    private static final Runnable NOOP = () -> {};
    private static final ThreadLocal<Request> activeRequest = new ThreadLocal<>();

    private ReactorRequestPropagation() {}

    public static InstalledHooks install() {
        Schedulers.onScheduleHook(KEY, ReactorRequestPropagation::schedule);
        Hooks.onEachOperator(
                KEY,
                Operators.lift(
                        operator -> !(operator instanceof Fuseable.ScalarCallable<?>),
                        (operator, actual) -> scopeSubscriber(actual)));
        return new InstalledHooks(
                pipeline -> new RequestMono<>(
                        ((Mono<?>) pipeline.publisher()).doOnSuccess(ignored -> {
                            try {
                                Integer status = pipeline.status().get();
                                WebResponseCollector.report(status != null ? status : 200);
                            } catch (RuntimeException failure) {
                                LogManager.getLogger(ReactorRequestPropagation.class)
                                        .debug(failure);
                            }
                        }),
                        pipeline.request()),
                subscriber -> subscriber instanceof ScopeSubscriber<?>
                        ? subscriber
                        : scopeSubscriber((CoreSubscriber<?>) subscriber));
    }

    private static <T> CoreSubscriber<? super T> scopeSubscriber(CoreSubscriber<? super T> actual) {
        Request request = requestOf(actual);
        return request == NO_REQUEST && !hasActiveRequest() ? actual : new ScopeSubscriber<>(actual, request);
    }

    private static Request requestOf(CoreSubscriber<?> subscriber) {
        Object value = subscriber.currentContext().getOrDefault(KEY, null);
        return value instanceof Request request ? request : NO_REQUEST;
    }

    private static boolean hasActiveRequest() {
        return activeRequest.get() != null
                || Context.get() instanceof SpringWebfluxContextObject
                || Context.isBypassed();
    }

    private static Runnable schedule(Runnable task) {
        if (task instanceof ScopeTask) {
            return task;
        }
        // Even a preassembled subscribeOn(callable) can carry the context on its subscription.
        // Prefer that to the scheduling thread (e.g. a shared source waking two requests).
        Object target = task instanceof Scannable scannable ? scannable.scan(Scannable.Attr.ACTUAL) : null;
        Request active = activeRequest.get();
        Request request = task instanceof CoreSubscriber<?> subscriber
                ? requestOf(subscriber)
                : target instanceof CoreSubscriber<?> subscriber ? requestOf(subscriber) : active;
        if (request == null || (request == NO_REQUEST && !hasActiveRequest())) {
            return task;
        }
        return new ScopeTask(task, request);
    }

    private record ScopeTask(Runnable task, Request request) implements Runnable {
        @Override
        public void run() {
            Runnable restore = open(request);
            try {
                task.run();
            } finally {
                restore.run();
            }
        }
    }

    private static Runnable open(Request request) {
        Request previous = activeRequest.get();
        if (previous == request && Context.get() == request.context() && Context.isBypassed() == request.bypassed()
                || request == NO_REQUEST && !hasActiveRequest()) {
            return NOOP;
        }
        Runnable restore = request.open();
        activeRequest.set(request);
        return () -> {
            restore.run();
            if (previous == null) {
                activeRequest.remove();
            } else {
                activeRequest.set(previous);
            }
        };
    }

    private static final class RequestMono<T> extends Mono<T> implements Scannable {
        private final Mono<T> source;
        private final Request request;

        RequestMono(Mono<T> source, Request request) {
            this.source = source;
            this.request = request;
        }

        @Override
        public void subscribe(CoreSubscriber<? super T> actual) {
            // Like contextWrite, expose the key upstream only. Also scope the initial subscribe:
            // defer and scalar sources can run application code before sending onSubscribe.
            var context = actual.currentContext().put(KEY, request);
            var subscriber = new ScopeSubscriber<T>(actual, request) {
                @Override
                public reactor.util.context.Context currentContext() {
                    return context;
                }

                @Override
                Runnable openDownstream() {
                    return open(requestOf(actual));
                }
            };
            Runnable restore = open(request);
            try {
                source.subscribe(subscriber);
            } finally {
                restore.run();
            }
        }

        @Override
        public Object scanUnsafe(Attr key) {
            return key == Attr.PARENT ? source : null;
        }
    }

    private static class ScopeSubscriber<T> implements ConditionalSubscriber<T>, QueueSubscription<T>, Scannable {
        private final CoreSubscriber<? super T> downstream;
        private final Request request;
        private Subscription upstream;
        private QueueSubscription<T> queue;

        ScopeSubscriber(CoreSubscriber<? super T> downstream, Request request) {
            this.downstream = downstream;
            this.request = request;
        }

        @Override
        public reactor.util.context.Context currentContext() {
            return downstream.currentContext();
        }

        @Override
        public Object scanUnsafe(Attr key) {
            if (key == Attr.ACTUAL) {
                return downstream;
            }
            return key == Attr.PARENT ? upstream : null;
        }

        Runnable openDownstream() {
            return open(request);
        }

        @Override
        @SuppressWarnings("unchecked")
        public void onSubscribe(Subscription subscription) {
            Runnable restore = openDownstream();
            try {
                if (Operators.validate(upstream, subscription)) {
                    upstream = subscription;
                    if (subscription instanceof QueueSubscription<?>) {
                        queue = (QueueSubscription<T>) subscription;
                    }
                    downstream.onSubscribe(this);
                }
            } finally {
                restore.run();
            }
        }

        @Override
        public void onNext(T value) {
            Runnable restore = openDownstream();
            try {
                downstream.onNext(value);
            } finally {
                restore.run();
            }
        }

        @Override
        public boolean tryOnNext(T value) {
            Runnable restore = openDownstream();
            try {
                if (downstream instanceof ConditionalSubscriber<? super T> conditional) {
                    return conditional.tryOnNext(value);
                }
                downstream.onNext(value);
                return true;
            } finally {
                restore.run();
            }
        }

        @Override
        public void onError(Throwable failure) {
            Runnable restore = openDownstream();
            try {
                downstream.onError(failure);
            } finally {
                restore.run();
            }
        }

        @Override
        public void onComplete() {
            Runnable restore = openDownstream();
            try {
                downstream.onComplete();
            } finally {
                restore.run();
            }
        }

        @Override
        public void request(long amount) {
            Runnable restore = open(request);
            try {
                upstream.request(amount);
            } finally {
                restore.run();
            }
        }

        @Override
        public void cancel() {
            Runnable restore = open(request);
            try {
                upstream.cancel();
            } finally {
                restore.run();
            }
        }

        @Override
        public int requestFusion(int mode) {
            Runnable restore = open(request);
            try {
                return queue == null ? Fuseable.NONE : queue.requestFusion(mode);
            } finally {
                restore.run();
            }
        }

        @Override
        public T poll() {
            Runnable restore = open(request);
            try {
                return queue == null ? null : queue.poll();
            } finally {
                restore.run();
            }
        }

        @Override
        public boolean isEmpty() {
            return queue == null || queue.isEmpty();
        }

        @Override
        public int size() {
            return queue == null ? 0 : queue.size();
        }

        @Override
        public void clear() {
            if (queue != null) {
                Runnable restore = open(request);
                try {
                    queue.clear();
                } finally {
                    restore.run();
                }
            }
        }
    }
}
