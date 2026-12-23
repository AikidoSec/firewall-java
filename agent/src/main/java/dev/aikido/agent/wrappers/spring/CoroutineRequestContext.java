package dev.aikido.agent.wrappers.spring;

import static dev.aikido.agent.wrappers.spring.ReactorContextBridge.REQUEST_KEY;

import dev.aikido.agent.wrappers.spring.ReactorContextBridge.Request;
import dev.aikido.agent_api.context.Context;
import dev.aikido.agent_api.context.PropagatedRequest;
import dev.aikido.agent_api.context.ServletContextObject;
import java.util.function.BiFunction;
import java.util.function.Supplier;
import kotlin.coroutines.AbstractCoroutineContextElement;
import kotlin.coroutines.CoroutineContext;
import kotlinx.coroutines.ThreadContextElement;
import kotlinx.coroutines.reactor.ReactorContext;
import reactor.core.CoreSubscriber;

/** Loaded with the application's Kotlin and kotlinx.coroutines classes. */
public final class CoroutineRequestContext implements BiFunction<Object, Object, Object> {
    private static final CoroutineContext.Key<RequestElement> KEY = new CoroutineContext.Key<>() {};
    private static final RequestElement NO_REQUEST = new RequestElement(new Request(null, false));
    private static final Runnable NOOP = () -> {};
    private final boolean reactorAvailable = hasReactorContext();

    @Override
    public Object apply(Object value, Object subscriber) {
        CoroutineContext context = (CoroutineContext) value;
        RequestElement inherited = context.get(KEY);
        Request request = reactorAvailable ? ReactorRequest.find(context, subscriber) : null;
        if (request != null) {
            // The subscription is authoritative even when a different request is active on this thread.
            return inherited != null && inherited.request == request
                    ? context
                    : context.plus(new RequestElement(request));
        }
        if (inherited != null && inherited != NO_REQUEST) {
            return context;
        }
        if (Context.isBypassed()) {
            return context.plus(new RequestElement(new Request(null, true)));
        }
        var current = Context.get();
        if (current instanceof PropagatedRequest) {
            // Keep late controller inputs and SetUser changes visible after suspension, including
            // when Spring creates the coroutine before it invokes the controller method.
            return context.plus(new RequestElement(new Request(current, false)));
        }
        // An unrelated coroutine may resume inline on a request thread, or on an executor
        // whose submission hook captured that thread's request. Mask it during the resume.
        return inherited == null ? context.plus(NO_REQUEST) : context;
    }

    private static boolean hasReactorContext() {
        try {
            Class.forName(
                    "kotlinx.coroutines.reactor.ReactorContext", false, CoroutineRequestContext.class.getClassLoader());
            Class.forName("reactor.core.CoreSubscriber", false, CoroutineRequestContext.class.getClassLoader());
            return true;
        } catch (ClassNotFoundException | LinkageError absent) {
            return false;
        }
    }

    private static final class ReactorRequest {
        private static Request find(CoroutineContext context, Object subscriber) {
            ReactorContext element = context.get(ReactorContext.Key);
            Object request = subscriber instanceof CoreSubscriber<?> core
                    ? core.currentContext().getOrDefault(REQUEST_KEY, null)
                    : null;
            if (request == null && element != null) {
                request = element.getContext().getOrDefault(REQUEST_KEY, null);
            }
            return request instanceof Request reactorRequest ? reactorRequest : null;
        }
    }

    // Inheriting this immutable element keeps the same request across children. Each resume has
    // its own restore token; update and restore of the same element can overlap on separate threads.
    private static final class RequestElement extends AbstractCoroutineContextElement
            implements ThreadContextElement<Runnable> {
        private final Request request;
        private final Supplier<Runnable> forwardQuery;

        RequestElement(Request request) {
            super(KEY);
            this.request = request;
            // Share live request inputs, but keep the query visible even after a forward returns.
            forwardQuery = request.context() instanceof ServletContextObject servlet
                    ? servlet.captureForwardQueryScope()
                    : null;
        }

        @Override
        public Runnable updateThreadContext(CoroutineContext context) {
            if (this == NO_REQUEST && !(Context.get() instanceof PropagatedRequest) && !Context.isBypassed()) {
                return NOOP;
            }
            var restoreRequest = request.open();
            if (forwardQuery == null) {
                return restoreRequest;
            }
            var restoreQuery = forwardQuery.get();
            return () -> {
                try {
                    restoreQuery.run();
                } finally {
                    restoreRequest.run();
                }
            };
        }

        @Override
        public void restoreThreadContext(CoroutineContext context, Runnable restore) {
            restore.run();
        }
    }
}
