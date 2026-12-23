package dev.aikido.agent.wrappers.tomcat;

import static net.bytebuddy.matcher.ElementMatchers.*;

import dev.aikido.agent.wrappers.Wrapper;
import dev.aikido.agent.wrappers.sidequest.ServletForm;
import dev.aikido.agent_api.collectors.WebRequestCollector;
import dev.aikido.agent_api.collectors.WebResponseCollector;
import dev.aikido.agent_api.context.Context;
import dev.aikido.agent_api.context.ServletContextObject;
import dev.aikido.agent_api.context.SpringContextObject;
import dev.aikido.agent_api.helpers.logging.LogManager;
import jakarta.servlet.AsyncContext;
import jakarta.servlet.DispatcherType;
import jakarta.servlet.RequestDispatcher;
import jakarta.servlet.Servlet;
import jakarta.servlet.ServletRequest;
import jakarta.servlet.ServletResponse;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Enumeration;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import net.bytebuddy.asm.Advice;
import net.bytebuddy.description.method.MethodDescription;
import net.bytebuddy.description.type.TypeDescription;
import net.bytebuddy.matcher.ElementMatcher;

public class TomcatServletWrapper implements Wrapper {
    @Override
    public String getName() {
        return ServletAdvice.class.getName();
    }

    @Override
    public ElementMatcher<? super MethodDescription> getMatcher() {
        return isDeclaredBy(getTypeMatcher())
                .and(named("doFilter"))
                .and(returns(void.class))
                .and(takesArguments(2))
                .and(takesArgument(0, named("jakarta.servlet.ServletRequest")))
                .and(takesArgument(1, named("jakarta.servlet.ServletResponse")));
    }

    @Override
    public ElementMatcher<? super TypeDescription> getTypeMatcher() {
        return named("org.apache.catalina.core.ApplicationFilterChain");
    }

    // Helpers called by inlined advice must not depend on Jakarta Servlet types from Tomcat's classloader.
    public static boolean hasFrameworkSource(Class<?> servletType) {
        for (Class<?> type = servletType; type != null; type = type.getSuperclass()) {
            switch (type.getName()) {
                case "org.springframework.web.servlet.FrameworkServlet",
                        "org.springframework.http.server.reactive.ServletHttpHandlerAdapter",
                        "io.javalin.http.servlet.JavalinServlet":
                    return true;
                default:
                    break;
            }
        }
        return false;
    }

    public static class ServletAdvice {
        @Advice.OnMethodEnter(skipOn = Advice.OnNonDefaultValue.class, suppress = Throwable.class)
        public static boolean enter(
                @Advice.FieldValue("pos") int position,
                @Advice.FieldValue("n") int filterCount,
                @Advice.FieldValue("servlet") Servlet servlet,
                @Advice.Argument(0) ServletRequest servletRequest,
                @Advice.Argument(1) ServletResponse servletResponse,
                @Advice.Local("restoreRequestScope") Runnable restoreRequestScope) {
            // At the end of the chain the framework filters have had a chance to install their own context.
            if (position < filterCount || servlet == null) {
                return false;
            }
            if (!(servletRequest instanceof HttpServletRequest request)
                    || !(servletResponse instanceof HttpServletResponse response)) {
                return false;
            }
            var dispatcher = request.getDispatcherType();
            String servletReached = "dev.aikido.agent.tomcat.servletReached";
            if (dispatcher != DispatcherType.REQUEST && dispatcher != DispatcherType.FORWARD) {
                return false;
            }
            if (request.getAttribute(servletReached) != null) {
                return false;
            }
            // Remember framework-owned requests too: their forwards must not start Tomcat protection late.
            request.setAttribute(servletReached, Boolean.TRUE);
            boolean initialForward = dispatcher == DispatcherType.FORWARD;
            var currentContext = Context.get();
            boolean forwardAlreadyScoped =
                    currentContext != null || request.getAttribute(AsyncContext.ASYNC_REQUEST_URI) != null;
            if (initialForward && forwardAlreadyScoped) {
                return false;
            }
            if (currentContext instanceof SpringContextObject || Context.isBypassed()) {
                return false;
            }
            if (hasFrameworkSource(servlet.getClass())) {
                return false;
            }

            WebRequestCollector.Res result;
            try {
                var headers = new HashMap<String, List<String>>();
                for (Enumeration<String> names = request.getHeaderNames(); names != null && names.hasMoreElements(); ) {
                    String name = names.nextElement();
                    headers.put(name.toLowerCase(Locale.ROOT), Collections.list(request.getHeaders(name)));
                }
                var cookies = new HashMap<String, List<String>>();
                var requestCookies = request.getCookies();
                if (requestCookies != null) {
                    for (var cookie : requestCookies) {
                        var values = cookies.get(cookie.getName());
                        if (values == null) {
                            values = new ArrayList<>();
                            cookies.put(cookie.getName(), values);
                        }
                        values.add(cookie.getValue());
                    }
                }
                String targetQuery = request.getQueryString();
                String originalQuery = targetQuery;
                String targetUrl = request.getRequestURL().toString();
                String targetUri = null;
                String originalUri = null;
                if (initialForward
                        && request.getAttribute(RequestDispatcher.FORWARD_REQUEST_URI) instanceof String forwardUri) {
                    targetUri = request.getRequestURI();
                    originalUri = forwardUri;
                    originalQuery = (String) request.getAttribute(RequestDispatcher.FORWARD_QUERY_STRING);
                }
                String url = requestUrlForReporting(targetUrl, targetUri, originalUri, originalQuery);
                var queryParameters = queryParametersForScanning(targetQuery, originalQuery);
                var context = new ServletContextObject(
                        request.getMethod(), url, request.getRemoteAddr(), queryParameters, cookies, headers);
                restoreRequestScope = Context.openAsyncScope(null, false);
                result = WebRequestCollector.reportWithoutCounting(context);
                if (result == null) {
                    WebRequestCollector.countRequest(context);
                    return false;
                }
            } catch (Throwable failure) {
                LogManager.getLogger(TomcatServletWrapper.class).debug(failure);
                return false;
            }

            // Once blocked, skip the servlet even if a filter has already committed the response or writing fails.
            try {
                if (!response.isCommitted()) {
                    // The block replaces the entire response, including any framing set by filters.
                    response.reset();
                    response.setStatus(result.status());
                    response.setContentType("text/plain");
                    response.setCharacterEncoding(StandardCharsets.UTF_8.name());
                    response.getWriter().write(result.msg());
                }
            } catch (Throwable failure) {
                LogManager.getLogger(TomcatServletWrapper.class).debug(failure);
            }
            return true;
        }

        @Advice.OnMethodExit(onThrowable = Throwable.class, suppress = Throwable.class)
        public static void exit(
                @Advice.Argument(1) ServletResponse response,
                @Advice.Thrown Throwable failure,
                @Advice.Enter boolean skipped,
                @Advice.Local("restoreRequestScope") Runnable restoreRequestScope) {
            if (restoreRequestScope == null) {
                return;
            }
            try {
                var httpResponse = (HttpServletResponse) response;
                int status = httpResponse.getStatus();
                boolean servletCompleted = !skipped && failure == null;
                // Committed errors still inform attack-wave detection without adding route hits.
                boolean committedError = status >= 400 && httpResponse.isCommitted();
                WebResponseCollector.report(servletCompleted || committedError ? status : 0);
            } finally {
                restoreRequestScope.run();
            }
        }
    }

    public static String requestUrlForReporting(String targetUrl, String targetUri, String originalUri, String query) {
        // Keep the scheme and authority; path-based forwards replace the raw request URI and query.
        String url = targetUrl;
        if (originalUri != null && targetUrl.endsWith(targetUri)) {
            url = targetUrl.substring(0, targetUrl.length() - targetUri.length()) + originalUri;
        }
        return query == null || query.isEmpty() ? url : url + "?" + query;
    }

    public static Map<String, List<String>> queryParametersForScanning(String targetQuery, String originalQuery) {
        var parameters = ServletForm.queryParameters(targetQuery);
        if (!Objects.equals(targetQuery, originalQuery)) {
            ServletForm.queryParameters(originalQuery).forEach((name, values) -> {
                var targetValues = parameters.putIfAbsent(name, values);
                if (targetValues != null) {
                    targetValues.addAll(values);
                }
            });
        }
        return parameters;
    }
}
