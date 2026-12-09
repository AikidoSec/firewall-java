package dev.aikido.agent.wrappers.spring;

import static net.bytebuddy.implementation.bytecode.assign.Assigner.Typing.DYNAMIC;
import static net.bytebuddy.matcher.ElementMatchers.*;

import dev.aikido.agent.Agent;
import dev.aikido.agent.wrappers.Wrapper;
import dev.aikido.agent.wrappers.sidequest.WebFluxSidequest;
import dev.aikido.agent_api.collectors.WebRequestCollector;
import dev.aikido.agent_api.collectors.WebResponseCollector;
import dev.aikido.agent_api.context.ContextObject;
import dev.aikido.agent_api.context.SpringWebfluxContextObject;
import dev.aikido.agent_api.helpers.logging.LogManager;
import dev.aikido.agent_api.helpers.logging.Logger;
import dev.aikido.agent_api.sidequest.Sidequest;
import java.nio.charset.StandardCharsets;
import java.util.*;
import java.util.stream.Collectors;
import net.bytebuddy.asm.Advice;
import net.bytebuddy.description.method.MethodDescription;
import net.bytebuddy.description.type.TypeDescription;
import net.bytebuddy.matcher.ElementMatcher;
import org.springframework.core.io.buffer.DataBuffer;
import org.springframework.core.io.buffer.DataBufferFactory;
import org.springframework.http.HttpCookie;
import org.springframework.http.server.reactive.ServerHttpRequest;
import org.springframework.http.server.reactive.ServerHttpResponse;
import org.springframework.web.server.adapter.HttpWebHandlerAdapter;
import reactor.core.publisher.Mono;

/**
 * Wraps handle() function on HttpWebHandlerAdapter for Spring Webflux.
 * Creates context object, writes a response (e.g. ip blocking), and reports status code.
 * [github link](https://github.com/spring-projects/spring-framework/blob/7405e2069098400a01ee1e84ce72c45c6498b28d/spring-web/src/main/java/org/springframework/web/server/adapter/HttpWebHandlerAdapter.java#L269)
 */
public class SpringWebfluxWrapper implements Wrapper {
    public static final Logger logger = LogManager.getLogger(SpringWebfluxWrapper.class);

    @Override
    public String getName() {
        return SpringWebfluxAdvice.class.getName();
    }

    @Override
    public ElementMatcher<? super MethodDescription> getMatcher() {

        return isDeclaredBy(getTypeMatcher())
                .and(named("handle"))
                .and(takesArgument(0, nameContains("ServerHttpRequest")))
                .and(takesArgument(1, nameContains("ServerHttpResponse")));
    }

    @Override
    public ElementMatcher<? super TypeDescription> getTypeMatcher() {
        return nameContainsIgnoreCase("org.springframework.web.server.adapter.HttpWebHandlerAdapter");
    }

    @Override
    public List<String> getAuxiliaryTypes() {
        String adapter = "dev.aikido.agent.wrappers.sidequest.WebFluxSidequest";
        return List.of(adapter, adapter + "$BodyReplay");
    }

    public record SkipOnWrapper(Mono<Void> newReturnValue) {}

    public static class SpringWebfluxAdvice {
        @Advice.OnMethodEnter(skipOn = SkipOnWrapper.class, suppress = Throwable.class)
        public static Object onEnter(
                @Advice.Origin Class<?> instrumentedType,
                @Advice.This HttpWebHandlerAdapter adapter,
                @Advice.Argument(value = 0, typing = DYNAMIC, optional = true) ServerHttpRequest req,
                @Advice.Argument(value = 1, typing = DYNAMIC, optional = true) ServerHttpResponse res) {
            if (req == null) {
                return null;
            }
            try {
                if (Agent.canLoadRequestAdapters(instrumentedType) && WebFluxSidequest.isResuming()) {
                    return res;
                }
            } catch (LinkageError ignored) {
                // Keep normal WebFlux protection available if an optional adapter cannot load.
            }
            // Extract headers & query parameters :
            Map<String, List<String>> headers = req.getHeaders();
            Map<String, List<String>> query = req.getQueryParams();

            // Extract cookies :
            HashMap<String, List<String>> cookieMap = new HashMap<>();
            for (Map.Entry<String, List<HttpCookie>> entry : req.getCookies().entrySet()) {
                List<String> values =
                        entry.getValue().stream().map(HttpCookie::getValue).collect(Collectors.toList());
                cookieMap.put(entry.getKey(), values);
            }

            // Create context object :
            var method = req.getMethod();
            ContextObject context = new SpringWebfluxContextObject(
                    method == null ? req.getMethodValue() : method.toString(),
                    req.getURI().toString(),
                    Objects.requireNonNull(req.getRemoteAddress()),
                    cookieMap,
                    query,
                    headers);

            // If the request gets blocked (e.g. IP Blocking), write a response here :
            WebRequestCollector.Res zenResponse = WebRequestCollector.reportWithoutCounting(context);
            if (zenResponse != null && res != null) {
                WebRequestCollector.countRequest(context);
                // Write message :
                DataBufferFactory dataBufferFactory = res.bufferFactory();
                DataBuffer dataBuffer = dataBufferFactory.wrap(zenResponse.msg().getBytes(StandardCharsets.UTF_8));

                res.setRawStatusCode(zenResponse.status()); // Set status code
                return new SkipOnWrapper(res.writeWith(Mono.just(dataBuffer)));
            }

            String path = req.getURI().getRawPath();
            var settings = res != null && !res.isCommitted() && Agent.canLoadRequestAdapters(instrumentedType)
                    ? Sidequest.settingsFor(context, path)
                    : null;
            if (settings != null) {
                return new SkipOnWrapper(WebFluxSidequest.handle(adapter, req, res, context, path, settings));
            }

            WebRequestCollector.countRequest(context);
            return res; // Return to analyze status code in OnMethodExit.
        }

        /** onExit()
         * We can use @Advice.Return to overwrite the returned value of handle(...) i.e. to block requests.
         */
        @Advice.OnMethodExit(onThrowable = Throwable.class, suppress = Throwable.class)
        public static void onExit(
                @Advice.Enter Object enterResult, @Advice.Return(readOnly = false) Mono<Void> returnValue) {
            // enterResult can be two things : Either the SkipOnWrapper or the ServerHttpResponse
            // ServerHttpResponse -> Extract status code.
            // SkipOnWrapper -> we blocked a request (e.g. IP Blocking), and are returning the value below
            if (enterResult instanceof SkipOnWrapper wrapper && wrapper.newReturnValue() != null) {
                returnValue = wrapper.newReturnValue();
            } else if (enterResult instanceof ServerHttpResponse res) {
                // Report status code of response :
                Integer statusCode = res.getRawStatusCode();
                if (statusCode != null) {
                    WebResponseCollector.report(statusCode);
                }
            }
        }
    }
}
