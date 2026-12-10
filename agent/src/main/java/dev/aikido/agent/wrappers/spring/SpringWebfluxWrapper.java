package dev.aikido.agent.wrappers.spring;

import static net.bytebuddy.implementation.bytecode.assign.Assigner.Typing.DYNAMIC;
import static net.bytebuddy.matcher.ElementMatchers.isDeclaredBy;
import static net.bytebuddy.matcher.ElementMatchers.named;
import static net.bytebuddy.matcher.ElementMatchers.takesArgument;

import dev.aikido.agent.Agent;
import dev.aikido.agent.wrappers.Wrapper;
import dev.aikido.agent.wrappers.sidequest.WebFluxSidequest;
import dev.aikido.agent.wrappers.spring.ReactorContextBridge.Request;
import dev.aikido.agent_api.collectors.WebRequestCollector;
import dev.aikido.agent_api.context.Context;
import dev.aikido.agent_api.context.ContextObject;
import dev.aikido.agent_api.context.SpringWebfluxContextObject;
import dev.aikido.agent_api.sidequest.Sidequest;
import java.lang.reflect.Method;
import java.nio.charset.StandardCharsets;
import java.util.HashMap;
import java.util.List;
import java.util.function.BooleanSupplier;
import java.util.function.Consumer;
import java.util.function.Supplier;
import net.bytebuddy.asm.Advice;
import net.bytebuddy.description.method.MethodDescription;
import net.bytebuddy.description.type.TypeDescription;
import net.bytebuddy.matcher.ElementMatcher;
import org.springframework.http.HttpCookie;
import org.springframework.http.server.reactive.ServerHttpRequest;
import org.springframework.http.server.reactive.ServerHttpResponse;
import org.springframework.web.server.adapter.HttpWebHandlerAdapter;
import reactor.core.publisher.Mono;
import reactor.core.publisher.SignalType;

public class SpringWebfluxWrapper implements Wrapper {

    @Override
    public String getName() {
        return SpringWebfluxAdvice.class.getName();
    }

    @Override
    public ElementMatcher<? super MethodDescription> getMatcher() {
        return isDeclaredBy(getTypeMatcher())
                .and(named("handle"))
                .and(takesArgument(0, named("org.springframework.http.server.reactive.ServerHttpRequest")))
                .and(takesArgument(1, named("org.springframework.http.server.reactive.ServerHttpResponse")));
    }

    @Override
    public ElementMatcher<? super TypeDescription> getTypeMatcher() {
        return named("org.springframework.web.server.adapter.HttpWebHandlerAdapter");
    }

    @Override
    public List<String> getAuxiliaryTypes() {
        String adapter = "dev.aikido.agent.wrappers.sidequest.WebFluxSidequest";
        return List.of(adapter, adapter + "$BodyReplay");
    }

    public static class SpringWebfluxAdvice {
        @Advice.OnMethodEnter(skipOn = Advice.OnNonDefaultValue.class, suppress = Throwable.class)
        public static boolean onEnter(
                @Advice.Origin Class<?> instrumentedType,
                @Advice.This HttpWebHandlerAdapter adapter,
                @Advice.Argument(0) ServerHttpRequest req,
                @Advice.Argument(1) ServerHttpResponse res,
                @Advice.Local("restoreRequestScope") Runnable restoreRequestScope,
                @Advice.Local("requestContext") ContextObject requestContext,
                @Advice.Local("bypassed") boolean bypassed,
                @Advice.Local("replacementResponse") Object replacementResponse) {
            if (req == null) {
                return false;
            }
            boolean sidequestAvailable = Agent.canLoadRequestAdapters(instrumentedType);
            boolean resuming = false;
            try {
                resuming = sidequestAvailable && WebFluxSidequest.isResuming();
            } catch (LinkageError ignored) {
                sidequestAvailable = false;
            }
            if (resuming) {
                // Sidequest already opened the request scope and counted the request.
                requestContext = Context.get();
                bypassed = Context.isBypassed();
                ReactorContextBridge.install(Mono.class);
                return false;
            }

            var cookies = new HashMap<String, List<String>>();
            for (var entry : req.getCookies().entrySet()) {
                cookies.put(
                        entry.getKey(),
                        entry.getValue().stream().map(HttpCookie::getValue).toList());
            }
            var headers = new HashMap<String, List<String>>();
            req.getHeaders().forEach(headers::put);
            var method = req.getMethod();
            var request = new SpringWebfluxContextObject(
                    method == null ? req.getMethodValue() : method.toString(),
                    req.getURI().toString(),
                    req.getRemoteAddress(),
                    cookies,
                    req.getQueryParams(),
                    headers);

            restoreRequestScope = Context.openAsyncScope(null, false);
            WebRequestCollector.Res blocked = WebRequestCollector.reportWithoutCounting(request);
            requestContext = Context.get();
            bypassed = Context.isBypassed();
            if (blocked != null) {
                WebRequestCollector.countRequest(request);
                res.setRawStatusCode(blocked.status());
                var buffer = res.bufferFactory().wrap(blocked.msg().getBytes(StandardCharsets.UTF_8));
                replacementResponse = res.writeWith(Mono.just(buffer));
                return true;
            }

            String path = req.getURI().getRawPath();
            var settings = sidequestAvailable && !res.isCommitted() ? Sidequest.settingsFor(request, path) : null;
            if (settings != null) {
                replacementResponse = WebFluxSidequest.handle(adapter, req, res, request, path, settings);
                return true;
            }

            WebRequestCollector.countRequest(request);
            // Resolve Mono in the application class loader and install before Spring assembles the handler.
            ReactorContextBridge.install(Mono.class);
            return false;
        }

        @Advice.OnMethodExit(onThrowable = Throwable.class, suppress = Throwable.class)
        public static void onExit(
                @Advice.Argument(1) ServerHttpResponse response,
                @Advice.Local("restoreRequestScope") Runnable restoreRequestScope,
                @Advice.Local("requestContext") ContextObject requestContext,
                @Advice.Local("bypassed") boolean bypassed,
                @Advice.Local("replacementResponse") Object replacementResponse,
                @Advice.Return(readOnly = false, typing = DYNAMIC) Object result) {
            if (restoreRequestScope == null && requestContext == null) {
                return;
            }
            try {
                if (replacementResponse != null) {
                    result = replacementResponse;
                } else if (result != null) {
                    var request = new Request(requestContext, bypassed);
                    if (requestContext != null) {
                        // Reporting is independent of propagation, including when helper installation fails.
                        result = ((Mono<?>) result)
                                .doFinally(responseReporter(
                                        request,
                                        responseStatus(ServerHttpResponse.class, response),
                                        response::isCommitted,
                                        SignalType.ON_COMPLETE));
                    }
                    result = ReactorContextBridge.bind(Mono.class, result, request);
                }
            } finally {
                if (restoreRequestScope != null) {
                    restoreRequestScope.run();
                }
            }
        }
    }

    private record StatusReader(Method getter, Method value) {
        Integer read(Object response) {
            try {
                Object status = getter.invoke(response);
                return status == null || value == null ? (Integer) status : (Integer) value.invoke(status);
            } catch (ReflectiveOperationException failure) {
                throw new IllegalStateException("Could not read the WebFlux response status", failure);
            }
        }
    }

    // Resolve against the application's interface: Spring 7 removed the raw getter,
    // and getStatusCode() has a different return type in Spring 5 than in Spring 6+.
    private static final ClassValue<StatusReader> statusReaders = new ClassValue<>() {
        @Override
        protected StatusReader computeValue(Class<?> responseType) {
            try {
                try {
                    return new StatusReader(responseType.getMethod("getRawStatusCode"), null);
                } catch (NoSuchMethodException removedInSpring7) {
                    var statusGetter = responseType.getMethod("getStatusCode");
                    return new StatusReader(
                            statusGetter, statusGetter.getReturnType().getMethod("value"));
                }
            } catch (NoSuchMethodException failure) {
                throw new IllegalStateException("Could not resolve the WebFlux response status API", failure);
            }
        }
    };

    public static Supplier<Integer> responseStatus(Class<?> responseType, Object response) {
        return () -> statusReaders.get(responseType).read(response);
    }

    public static <T> Consumer<T> responseReporter(
            Request request, Supplier<Integer> status, BooleanSupplier committed, T completeSignal) {
        return signal -> {
            // Before commit, the status may still change or never be sent. Reporting here could count a false 200.
            if (signal != completeSignal && !committed.getAsBoolean()) {
                return;
            }
            Runnable restore = request.open();
            try {
                ReactorContextBridge.reportResponse(status);
            } finally {
                restore.run();
            }
        };
    }
}
