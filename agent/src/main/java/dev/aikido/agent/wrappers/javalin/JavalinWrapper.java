package dev.aikido.agent.wrappers.javalin;

import static dev.aikido.agent_api.helpers.net.ProxyForwardedParser.getIpHeaderName;
import static net.bytebuddy.implementation.bytecode.assign.Assigner.Typing.DYNAMIC;
import static net.bytebuddy.matcher.ElementMatchers.*;

import dev.aikido.agent.Agent;
import dev.aikido.agent.wrappers.Wrapper;
import dev.aikido.agent.wrappers.sidequest.DecoyWriteResult;
import dev.aikido.agent.wrappers.sidequest.JakartaSidequestRequest;
import dev.aikido.agent_api.collectors.WebRequestCollector;
import dev.aikido.agent_api.context.Context;
import dev.aikido.agent_api.context.ContextObject;
import dev.aikido.agent_api.context.JavalinContextObject;
import dev.aikido.agent_api.sidequest.Sidequest;
import io.javalin.http.servlet.JavalinServletContext;
import java.util.*;
import net.bytebuddy.asm.Advice;
import net.bytebuddy.description.method.MethodDescription;
import net.bytebuddy.description.type.TypeDescription;
import net.bytebuddy.matcher.*;

/** JavalinWrapper
 * We're wrapping io.javalin.router.ParsedEndpoint's handle(JavalinServletContext, ...) function.
 * See here: https://github.com/javalin/javalin/blob/8b1dc1a55c28618df7f9f044aad4949d30a8cca8/javalin/src/main/java/io/javalin/router/ParsedEndpoint.kt#L14
 */
public class JavalinWrapper implements Wrapper {
    public String getName() {
        return JavalinAdvice.class.getName();
    }

    public ElementMatcher<? super MethodDescription> getMatcher() {
        return isDeclaredBy(getTypeMatcher()).and(named("handle"));
    }

    @Override
    public ElementMatcher<? super TypeDescription> getTypeMatcher() {
        return nameContains("io.javalin.router.ParsedEndpoint");
    }

    @Override
    public List<String> getAuxiliaryTypes() {
        String adapter = "dev.aikido.agent.wrappers.sidequest.JakartaSidequestRequest";
        return List.of(adapter, adapter + "$ReplayStream", adapter + "$ReplayReadListener");
    }

    public class JavalinAdvice {
        @Advice.OnMethodEnter(skipOn = Advice.OnNonDefaultValue.class, suppress = Throwable.class)
        public static boolean before(
                @Advice.Origin Class<?> instrumentedType,
                @Advice.Argument(value = 0, typing = DYNAMIC, optional = true) JavalinServletContext ctx)
                throws java.io.IOException {
            if (Context.get() != null) {
                return false; // Do not extract if context already exists.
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

            // Create a context object for Javalin
            ContextObject context = new JavalinContextObject(
                    ctx.method().name(), ctx.fullUrl(), ctx.ip(), ctx.queryParamMap(), cookies, headers);
            WebRequestCollector.Res response = WebRequestCollector.report(context);

            // Write a response if necessary :
            if (response != null) {
                ctx.result(response.msg());
                ctx.status(response.status());
                ctx.skipRemainingHandlers();
                return false;
            }
            String path = ctx.req().getRequestURI();
            var settings = ctx.res().isCommitted() || !Agent.canLoadRequestAdapters(instrumentedType)
                    ? null
                    : Sidequest.settingsFor(context, path);
            if (settings == null) {
                return false;
            }
            var replay = new JakartaSidequestRequest(ctx.req());
            var decoy = replay.tryDecoy(settings, context, path);
            if (replay.started()) {
                ctx.changeBaseRequest(replay);
            }
            if (decoy != null && JakartaSidequestRequest.writeDecoy(ctx.res(), decoy) != DecoyWriteResult.NOT_STARTED) {
                ctx.getResponseWritten().set(true);
                ctx.skipRemainingHandlers();
                return true;
            }
            return false;
        }
    }
}
