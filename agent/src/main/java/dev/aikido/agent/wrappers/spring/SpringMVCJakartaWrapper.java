package dev.aikido.agent.wrappers.spring;

import static net.bytebuddy.implementation.bytecode.assign.Assigner.Typing.DYNAMIC;
import static net.bytebuddy.matcher.ElementMatchers.nameContains;
import static net.bytebuddy.matcher.ElementMatchers.takesArgument;

import dev.aikido.agent.Agent;
import dev.aikido.agent.wrappers.Wrapper;
import dev.aikido.agent.wrappers.sidequest.DecoyWriteResult;
import dev.aikido.agent.wrappers.sidequest.JakartaSidequestRequest;
import dev.aikido.agent.wrappers.sidequest.ServletForm;
import dev.aikido.agent_api.collectors.WebRequestCollector;
import dev.aikido.agent_api.collectors.WebResponseCollector;
import dev.aikido.agent_api.context.Context;
import dev.aikido.agent_api.context.ServletContextObject;
import dev.aikido.agent_api.context.SpringMVCContextObject;
import dev.aikido.agent_api.helpers.logging.LogManager;
import dev.aikido.agent_api.helpers.logging.Logger;
import dev.aikido.agent_api.sidequest.Sidequest;
import jakarta.servlet.DispatcherType;
import jakarta.servlet.http.Cookie;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import java.util.ArrayList;
import java.util.Enumeration;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import net.bytebuddy.asm.Advice;
import net.bytebuddy.description.method.MethodDescription;
import net.bytebuddy.description.type.TypeDescription;
import net.bytebuddy.matcher.ElementMatcher;
import net.bytebuddy.matcher.ElementMatchers;

public class SpringMVCJakartaWrapper implements Wrapper {
    public static final Logger logger = LogManager.getLogger(SpringMVCJakartaWrapper.class);

    @Override
    public String getName() {
        // We wrap the function doFilterInternal which gets called with
        // HttpServletRequest request, HttpServletResponse response
        // And is part of org.springframework.web.filter.RequestContextFilter
        // See:
        // https://github.com/spring-projects/spring-framework/blob/4749d810db0261ce16ae5f32da6d375bb8087430/spring-web/src/main/java/org/springframework/web/filter/RequestContextFilter.java#L92
        return SpringMVCAdvice.class.getName();
    }

    @Override
    public ElementMatcher<? super MethodDescription> getMatcher() {
        return ElementMatchers.nameContainsIgnoreCase("doFilterInternal")
                .and(takesArgument(0, nameContains("jakarta")))
                .and(takesArgument(1, nameContains("jakarta")));
    }

    @Override
    public ElementMatcher<? super TypeDescription> getTypeMatcher() {
        return nameContains("org.springframework.web.filter.RequestContextFilter");
    }

    @Override
    public List<String> getAuxiliaryTypes() {
        String adapter = "dev.aikido.agent.wrappers.sidequest.JakartaSidequestRequest";
        return List.of(adapter, adapter + "$ReplayStream", adapter + "$ReplayReadListener");
    }

    public static class SpringMVCAdvice {
        // Avoid linking this agent-loaded marker against the application's servlet API.
        public record SkipOnWrapper() {}

        /**
         * @return a skip marker for an agent response, or the response to report on exit
         */
        @Advice.OnMethodEnter(skipOn = SkipOnWrapper.class, suppress = Throwable.class)
        public static Object interceptOnEnter(
                @Advice.Origin Class<?> instrumentedType,
                @Advice.Argument(value = 0, typing = DYNAMIC, readOnly = false) HttpServletRequest request,
                @Advice.Argument(value = 1, typing = DYNAMIC, optional = true) HttpServletResponse response,
                @Advice.Local("restoreRequestScope") Runnable restoreRequestScope)
                throws Throwable {
            // A forward from a Tomcat-owned application chain stays in that request scope.
            if (request == null) {
                return response;
            }
            if (Context.get() instanceof ServletContextObject) {
                return null;
            }
            if (request.getDispatcherType() == DispatcherType.FORWARD && Context.isBypassed()) {
                return null;
            }
            // extract headers :
            HashMap<String, Enumeration<String>> headersMap = new HashMap<>();
            Enumeration<String> headerNames = request.getHeaderNames();
            while (headerNames != null && headerNames.hasMoreElements()) {
                String headerName = headerNames.nextElement();
                Enumeration<String> headerValue = request.getHeaders(headerName);
                headersMap.put(headerName, headerValue);
            }
            // extract cookies :
            HashMap<String, List<String>> cookiesMap = new HashMap<>();
            Cookie[] cookies = request.getCookies();
            if (cookies != null) {
                for (Cookie cookie : cookies) {
                    // If no entry exists, create a new empty entry
                    if (!cookiesMap.containsKey(cookie.getName())) {
                        cookiesMap.put(cookie.getName(), new ArrayList<>());
                    }
                    cookiesMap.get(cookie.getName()).add(cookie.getValue());
                }
            }

            // A container may consume URL-encoded bodies while resolving servlet parameters.
            boolean deferParameters = Sidequest.isUrlEncodedForm(request.getContentType());
            String queryString = request.getQueryString();
            SpringMVCContextObject contextObject = new SpringMVCContextObject(
                    request.getMethod(),
                    request.getRequestURL(),
                    request.getRemoteAddr(),
                    deferParameters ? Map.of() : request.getParameterMap(),
                    cookiesMap,
                    headersMap,
                    queryString);

            // Keep the request state within this filter invocation.
            restoreRequestScope = Context.openAsyncScope(null, false);
            // The collector's entry checks use metadata; form parameters are filled in after the lookup.
            WebRequestCollector.Res res = WebRequestCollector.reportWithoutCounting(contextObject);
            if (res != null) {
                logger.trace("Writing a new response");
                response.setStatus(res.status());
                response.setContentType("text/plain");
                response.getWriter().write(res.msg());
                return new SkipOnWrapper();
            }
            String path = request.getRequestURI();
            var settings = response != null
                            && !response.isCommitted()
                            && request.getDispatcherType() == DispatcherType.REQUEST
                            && Agent.canLoadRequestAdapters(instrumentedType)
                    ? Sidequest.settingsFor(contextObject, path)
                    : null;
            if (settings != null) {
                var replay = new JakartaSidequestRequest(request);
                var decoy = replay.tryDecoy(settings, contextObject, path);
                if (replay.acquiredInputStream()) {
                    request = replay;
                }
                if (decoy != null) {
                    var result = JakartaSidequestRequest.writeDecoy(response, decoy);
                    if (result != DecoyWriteResult.NOT_STARTED) {
                        return new SkipOnWrapper();
                    }
                }
            }
            WebRequestCollector.countRequest(contextObject);
            if (deferParameters) {
                ServletForm.collectParameters(contextObject, queryString, request::getParameterMap);
            }
            return response;
        }

        @Advice.OnMethodExit(onThrowable = Throwable.class, suppress = Throwable.class)
        public static void interceptOnExit(
                @Advice.Enter Object response, @Advice.Local("restoreRequestScope") Runnable restoreRequestScope) {
            try {
                if (response instanceof HttpServletResponse httpServletResponse) {
                    WebResponseCollector.report(httpServletResponse.getStatus());
                }
            } finally {
                if (restoreRequestScope != null) {
                    restoreRequestScope.run();
                }
            }
        }
    }
}
