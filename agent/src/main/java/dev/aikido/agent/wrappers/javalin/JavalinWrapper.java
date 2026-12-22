package dev.aikido.agent.wrappers.javalin;

import static dev.aikido.agent_api.helpers.net.ProxyForwardedParser.getIpHeaderName;
import static net.bytebuddy.matcher.ElementMatchers.*;

import dev.aikido.agent.Agent;
import dev.aikido.agent.wrappers.Wrapper;
import dev.aikido.agent.wrappers.sidequest.DecoyWriteResult;
import dev.aikido.agent.wrappers.sidequest.JakartaSidequestRequest;
import dev.aikido.agent_api.collectors.WebRequestCollector;
import dev.aikido.agent_api.context.Context;
import dev.aikido.agent_api.context.JavalinContextObject;
import dev.aikido.agent_api.sidequest.Sidequest;
import io.javalin.http.servlet.JavalinServletContext;
import java.util.ArrayList;
import java.util.Enumeration;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.StringJoiner;
import net.bytebuddy.asm.Advice;
import net.bytebuddy.description.method.MethodDescription;
import net.bytebuddy.description.type.TypeDescription;
import net.bytebuddy.matcher.ElementMatcher;

/** Intercepts Javalin's HTTP task loop before it runs handlers or the unmatched-route fallback. */
public class JavalinWrapper implements Wrapper {
    public static final String DECOY_RESPONSE_ATTRIBUTE = "dev.aikido.agent.javalin.decoyResponse";

    public String getName() {
        return JavalinAdvice.class.getName();
    }

    public ElementMatcher<? super MethodDescription> getMatcher() {
        return isDeclaredBy(getTypeMatcher())
                .and(named("handleSync"))
                .and(takesArguments(1))
                .and(takesArgument(0, named("io.javalin.http.servlet.JavalinServletContext")));
    }

    @Override
    public ElementMatcher<? super TypeDescription> getTypeMatcher() {
        return named("io.javalin.http.servlet.JavalinServlet");
    }

    @Override
    public List<String> getAuxiliaryTypes() {
        String adapter = "dev.aikido.agent.wrappers.sidequest.JakartaSidequestRequest";
        return List.of(adapter, adapter + "$ReplayStream", adapter + "$ReplayReadListener");
    }

    public static class JavalinAdvice {
        @Advice.OnMethodEnter(suppress = Throwable.class)
        public static void before(
                @Advice.Origin Class<?> instrumentedType, @Advice.Argument(0) JavalinServletContext ctx) {
            // The task loop can re-enter after an async handler finishes, even on a different thread.
            // Compare context identity so a new servlet dispatch can still be checked.
            String checked = "dev.aikido.agent.javalin.requestChecked";
            if (ctx.req().getAttribute(checked) == ctx) {
                return;
            }
            ctx.req().setAttribute(checked, ctx);
            if (Context.get() != null || Context.isBypassed()) {
                return;
            }

            // cookieMap() returns the last value if the key is the same for the cookie, however cookie(str key) returns
            // the first one (in accordance with IETF rules), We merge both values to ensure full coverage :
            HashMap<String, List<String>> cookies = new HashMap<>();
            for (Map.Entry<String, String> cookie : ctx.cookieMap().entrySet()) {
                List<String> cookieValues = new ArrayList<>();
                cookieValues.add(cookie.getValue()); // Add the value from ctx.cookieMap()
                if (!ctx.cookie(cookie.getKey()).equals(cookie.getValue())) {
                    cookieValues.add(ctx.cookie(cookie.getKey())); // Add the value from ctx.cookie(str key)
                }
                cookies.put(cookie.getKey(), cookieValues); // Store
            }

            Map<String, String> headers = ctx.headerMap();
            String ipHeaderName = getIpHeaderName();
            Enumeration<String> ipHeaders = ctx.req().getHeaders(ipHeaderName);
            if (ipHeaders != null && ipHeaders.hasMoreElements()) {
                StringJoiner chain = new StringJoiner(",");
                while (ipHeaders.hasMoreElements()) {
                    chain.add(ipHeaders.nextElement());
                }
                headers = new HashMap<>(headers);
                headers.keySet().removeIf(ipHeaderName::equalsIgnoreCase);
                headers.put(ipHeaderName, chain.toString());
            }

            // Keep the method Javalin routes on and the original method for scan detection.
            JavalinContextObject context = new JavalinContextObject(
                    ctx.method().name(),
                    ctx.req().getMethod(),
                    ctx.fullUrl(),
                    ctx.ip(),
                    ctx.queryParamMap(),
                    cookies,
                    headers);
            WebRequestCollector.Res response = WebRequestCollector.reportWithoutCounting(context);

            // Write a response if necessary :
            if (response != null) {
                ctx.result(response.msg());
                ctx.status(response.status());
                ctx.skipRemainingHandlers();
                return;
            }
            String path = ctx.req().getRequestURI();
            var settings = ctx.res().isCommitted() || !Agent.canLoadRequestAdapters(instrumentedType)
                    ? null
                    : Sidequest.settingsFor(context, path);
            if (settings == null) {
                WebRequestCollector.countRequest(context);
                return;
            }
            var replay = new JakartaSidequestRequest(ctx.req());
            var decoy = replay.tryDecoy(settings, context, path, ctx::characterEncoding);
            if (replay.acquiredInputStream()) {
                ctx.changeBaseRequest(replay);
            }
            if (decoy != null && JakartaSidequestRequest.writeDecoy(ctx.res(), decoy) != DecoyWriteResult.NOT_STARTED) {
                ctx.req().setAttribute(DECOY_RESPONSE_ATTRIBUTE, Boolean.TRUE);
                ctx.getResponseWritten().set(true);
                ctx.skipRemainingHandlers();
                return;
            }
            WebRequestCollector.countRequest(context);
        }
    }
}
