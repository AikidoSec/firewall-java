package dev.aikido.agent.wrappers.sidequest;

import dev.aikido.agent_api.context.Context;
import dev.aikido.agent_api.context.ContextObject;
import org.reactivestreams.Subscription;
import reactor.core.CoreSubscriber;
import reactor.core.Fuseable;
import reactor.core.Fuseable.QueueSubscription;
import reactor.core.publisher.Hooks;
import reactor.core.publisher.Mono;
import reactor.core.publisher.Operators;
import reactor.core.scheduler.Schedulers;

final class WebFluxRequestContext<T> implements CoreSubscriber<T>, QueueSubscription<T> {
    private static final String KEY = WebFluxRequestContext.class.getName();
    private static final ThreadLocal<ContextObject> active = new ThreadLocal<>();

    static {
        // Install before assembling the resumed handler. Only subscriptions carrying our key are scoped.
        Hooks.onEachOperator(KEY, Operators.lift((operator, subscriber) -> {
            ContextObject context = subscriber.currentContext().getOrDefault(KEY, null);
            return context == null ? subscriber : new WebFluxRequestContext<>(subscriber, context);
        }));
        Schedulers.onScheduleHook(KEY, task -> {
            // Some operators run user code in a scheduled task before sending their first signal.
            ContextObject context = Context.get();
            return context == null || context != active.get() || Context.isBypassed()
                    ? task
                    : () -> inScope(context, task);
        });
    }

    static Mono<Void> resume(ContextObject context, Mono<Void> handler) {
        return handler.contextWrite(reactorContext -> reactorContext.put(KEY, context));
    }

    private final CoreSubscriber<? super T> downstream;
    private final ContextObject context;
    private Subscription upstream;

    private WebFluxRequestContext(CoreSubscriber<? super T> downstream, ContextObject context) {
        this.downstream = downstream;
        this.context = context;
    }

    @Override
    public reactor.util.context.Context currentContext() {
        return downstream.currentContext();
    }

    @Override
    public void onSubscribe(Subscription subscription) {
        if (Operators.validate(upstream, subscription)) {
            upstream = subscription;
            inScope(context, () -> downstream.onSubscribe(this));
        }
    }

    @Override
    public void request(long count) {
        inScope(context, () -> upstream.request(count));
    }

    @Override
    public void cancel() {
        inScope(context, upstream::cancel);
    }

    @Override
    public int requestFusion(int mode) {
        // Reactor operators may rely on their upstream exposing its queue for fusion.
        return upstream instanceof QueueSubscription<?> queue ? queue.requestFusion(mode) : Fuseable.NONE;
    }

    @Override
    @SuppressWarnings("unchecked")
    public T poll() {
        if (active.get() == context && Context.get() == context && !Context.isBypassed()) {
            return (T) ((QueueSubscription<?>) upstream).poll();
        }
        Runnable restore = Context.openAsyncScope(context, false);
        try {
            return (T) ((QueueSubscription<?>) upstream).poll();
        } finally {
            restore.run();
        }
    }

    @Override
    public boolean isEmpty() {
        return ((QueueSubscription<?>) upstream).isEmpty();
    }

    @Override
    public int size() {
        return ((QueueSubscription<?>) upstream).size();
    }

    @Override
    public void clear() {
        inScope(context, ((QueueSubscription<?>) upstream)::clear);
    }

    @Override
    public void onNext(T value) {
        inScope(context, () -> downstream.onNext(value));
    }

    @Override
    public void onError(Throwable error) {
        inScope(context, () -> downstream.onError(error));
    }

    @Override
    public void onComplete() {
        inScope(context, downstream::onComplete);
    }

    static void inScope(ContextObject context, Runnable callback) {
        // Synchronous signals within this request should keep the existing pending-hostname scope.
        ContextObject previous = active.get();
        if (previous == context && Context.get() == context && !Context.isBypassed()) {
            callback.run();
            return;
        }
        Runnable restore = Context.openAsyncScope(context, false);
        active.set(context);
        try {
            callback.run();
        } finally {
            if (previous == null) {
                active.remove();
            } else {
                active.set(previous);
            }
            restore.run();
        }
    }
}
