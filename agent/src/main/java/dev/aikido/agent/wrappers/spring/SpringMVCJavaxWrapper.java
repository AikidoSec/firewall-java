package dev.aikido.agent.wrappers.spring;

import static net.bytebuddy.implementation.bytecode.assign.Assigner.Typing.DYNAMIC;
import static net.bytebuddy.matcher.ElementMatchers.nameContains;
import static net.bytebuddy.matcher.ElementMatchers.takesArgument;

import dev.aikido.agent.wrappers.Wrapper;
import dev.aikido.agent.wrappers.sidequest.JavaxSidequestRequest;
import dev.aikido.agent.wrappers.sidequest.ServletForm;
import dev.aikido.agent_api.collectors.WebRequestCollector;
import dev.aikido.agent_api.collectors.WebResponseCollector;
import dev.aikido.agent_api.context.Context;
import dev.aikido.agent_api.context.SpringMVCContextObject;
import dev.aikido.agent_api.helpers.logging.LogManager;
import dev.aikido.agent_api.helpers.logging.Logger;
import dev.aikido.agent_api.sidequest.Sidequest;
import java.lang.reflect.Executable;
import java.util.ArrayList;
import java.util.Enumeration;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import javax.servlet.DispatcherType;
import javax.servlet.http.Cookie;
import javax.servlet.http.HttpServletRequest;
import javax.servlet.http.HttpServletResponse;
import net.bytebuddy.asm.Advice;
import net.bytebuddy.description.method.MethodDescription;
import net.bytebuddy.description.type.TypeDescription;
import net.bytebuddy.matcher.ElementMatcher;
import net.bytebuddy.matcher.ElementMatchers;

public class SpringMVCJavaxWrapper implements Wrapper {
    public static final Logger logger = LogManager.getLogger(SpringMVCJavaxWrapper.class);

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
                .and(takesArgument(0, nameContains("javax")))
                .and(takesArgument(1, nameContains("javax")));
    }

    @Override
    public ElementMatcher<? super TypeDescription> getTypeMatcher() {
        return nameContains("org.springframework.web.filter.RequestContextFilter");
    }

    @Override
    public List<String> getAuxiliaryTypes() {
        String adapter = "dev.aikido.agent.wrappers.sidequest.JavaxSidequestRequest";
        return List.of(adapter, adapter + "$ReplayStream", adapter + "$ReplayReadListener");
    }

    public static class SpringMVCAdvice {
        // Wrapper to skip if it's inside this wrapper (i.e. our own response : )
        public record SkipOnWrapper(HttpServletResponse response) {}

        /**
         * @return the first value of Object is used as a boolean, if it's true code will
         * not execute (skip execution). The second value is the servlet request.
         */
        @Advice.OnMethodEnter(skipOn = SkipOnWrapper.class, suppress = Throwable.class)
        public static Object interceptOnEnter(
                @Advice.Origin Executable method,
                @Advice.Argument(value = 0, typing = DYNAMIC, readOnly = false) HttpServletRequest request,
                @Advice.Argument(value = 1, typing = DYNAMIC, optional = true) HttpServletResponse response,
                @Advice.Local("restoreRequestScope") Runnable restoreRequestScope)
                throws Throwable {
            if (request == null) {
                logger.debug("@OnMethodEnter: request is null, not parsing request.");
                return response;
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

            // Reading servlet parameters for a POST form can consume the stream before Sidequest sees it.
            boolean form = Sidequest.canReadForm(
                    request.getContentType(),
                    request.getHeader("Content-Encoding"),
                    request.getContentLengthLong(),
                    Integer.MAX_VALUE);
            SpringMVCContextObject contextObject = new SpringMVCContextObject(
                    request.getMethod(),
                    request.getRequestURL(),
                    request.getRemoteAddr(),
                    form ? Map.of() : request.getParameterMap(),
                    cookiesMap,
                    headersMap,
                    request.getQueryString());

            // Keep the request state within this filter invocation.
            restoreRequestScope = Context.openAsyncScope(null, false);
            WebRequestCollector.Res res = WebRequestCollector.report(contextObject);
            if (res != null) {
                logger.trace("Writing a new response");
                response.setStatus(res.status());
                response.setContentType("text/plain");
                response.getWriter().write(res.msg());
                return new SkipOnWrapper(response);
            }
            String path = request.getRequestURI();
            var settings =
                    response != null && !response.isCommitted() && request.getDispatcherType() == DispatcherType.REQUEST
                            ? Sidequest.settingsFor(contextObject, path)
                            : null;
            if (settings != null) {
                var replay = new JavaxSidequestRequest(request);
                var decoy = replay.tryDecoy(settings, contextObject, path);
                if (replay.started()) {
                    request = replay;
                }
                if (decoy != null && JavaxSidequestRequest.writeDecoy(response, decoy)) {
                    WebResponseCollector.report(decoy.status());
                    return new SkipOnWrapper(response);
                }
            }
            if (form) {
                if (settings == null) {
                    contextObject.setRequestParameters(request.getParameterMap());
                } else {
                    contextObject.setRequestParameters(ServletForm.queryParameters(request.getQueryString()));
                }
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
