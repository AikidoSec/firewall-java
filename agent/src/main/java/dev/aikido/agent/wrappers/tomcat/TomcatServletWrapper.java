package dev.aikido.agent.wrappers.tomcat;

import static net.bytebuddy.matcher.ElementMatchers.*;

import dev.aikido.agent.wrappers.Wrapper;
import dev.aikido.agent.wrappers.sidequest.ServletForm;
import dev.aikido.agent_api.collectors.WebRequestCollector;
import dev.aikido.agent_api.collectors.WebResponseCollector;
import dev.aikido.agent_api.context.Context;
import dev.aikido.agent_api.context.JavalinContextObject;
import dev.aikido.agent_api.context.ServletContextObject;
import dev.aikido.agent_api.context.SpringContextObject;
import dev.aikido.agent_api.helpers.logging.LogManager;
import jakarta.servlet.DispatcherType;
import jakarta.servlet.Servlet;
import jakarta.servlet.ServletRequest;
import jakarta.servlet.ServletResponse;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import java.lang.invoke.MethodHandle;
import java.lang.invoke.MethodHandles;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Enumeration;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import net.bytebuddy.asm.Advice;
import net.bytebuddy.description.method.MethodDescription;
import net.bytebuddy.description.type.TypeDescription;
import net.bytebuddy.matcher.ElementMatcher;
import org.apache.catalina.core.ApplicationFilterConfig;

public class TomcatServletWrapper implements Wrapper {
    private static final String SPRING_REQUEST_FILTER = "org.springframework.web.filter.RequestContextFilter";

    private static final ClassValue<MethodHandle> FILTER_GETTERS = new ClassValue<>() {
        @Override
        protected MethodHandle computeValue(Class<?> configType) {
            try {
                // Read the instance Tomcat has already initialized, without calling getFilter().
                return MethodHandles.privateLookupIn(configType, MethodHandles.lookup())
                        .unreflectGetter(configType.getDeclaredField("filter"));
            } catch (ReflectiveOperationException failure) {
                LogManager.getLogger(TomcatServletWrapper.class).debug(failure);
                return null;
            }
        }
    };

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

    public static boolean isSpringRequestFilter(Object config, String filterClass) {
        if (SPRING_REQUEST_FILTER.equals(filterClass)) {
            return true;
        }
        try {
            var getter = FILTER_GETTERS.get(config.getClass());
            if (getter != null) {
                Object filter = getter.invoke(config);
                for (Class<?> type = filter == null ? null : filter.getClass();
                        type != null;
                        type = type.getSuperclass()) {
                    if (SPRING_REQUEST_FILTER.equals(type.getName())) {
                        return true;
                    }
                }
            }
        } catch (Throwable failure) {
            LogManager.getLogger(TomcatServletWrapper.class).debug(failure);
        }
        return false;
    }

    public static Runnable openForwardQuery(ServletContextObject context, String query) {
        var target = ServletForm.queryParameters(query);
        return target.isEmpty() ? null : context.openForwardQuery(target);
    }

    public static class Forward implements Wrapper {
        @Override
        public String getName() {
            return ForwardAdvice.class.getName();
        }

        @Override
        public ElementMatcher<? super MethodDescription> getMatcher() {
            return isDeclaredBy(getTypeMatcher())
                    .and(named("invoke"))
                    .and(returns(void.class))
                    .and(takesArguments(3))
                    .and(takesArgument(0, named("jakarta.servlet.ServletRequest")))
                    .and(takesArgument(1, named("jakarta.servlet.ServletResponse")))
                    .and(takesArgument(2, named("org.apache.catalina.core.ApplicationDispatcher$State")));
        }

        @Override
        public ElementMatcher<? super TypeDescription> getTypeMatcher() {
            return named("org.apache.catalina.core.ApplicationDispatcher");
        }
    }

    public static class ForwardAdvice {
        @Advice.OnMethodEnter(suppress = Throwable.class)
        public static Runnable enter(
                @Advice.Argument(0) ServletRequest request, @Advice.FieldValue("queryString") String targetQuery) {
            // The dispatcher has prepared the forward wrapper, but has not started the target chain yet.
            if (targetQuery == null
                    || request.getDispatcherType() != DispatcherType.FORWARD
                    || request.isAsyncStarted()) {
                return null;
            }
            if (Context.get() instanceof ServletContextObject context) {
                return openForwardQuery(context, targetQuery);
            }
            return null;
        }

        @Advice.OnMethodExit(onThrowable = Throwable.class, suppress = Throwable.class)
        public static void exit(@Advice.Enter Runnable restoreQuery) {
            if (restoreQuery != null) {
                restoreQuery.run();
            }
        }
    }

    public static class ServletAdvice {
        @Advice.OnMethodEnter(skipOn = Advice.OnNonDefaultValue.class, suppress = Throwable.class)
        public static boolean enter(
                @Advice.FieldValue("pos") int position,
                @Advice.FieldValue("n") int filterCount,
                @Advice.FieldValue("filters") ApplicationFilterConfig[] filters,
                @Advice.FieldValue("servlet") Servlet servlet,
                @Advice.Argument(0) ServletRequest servletRequest,
                @Advice.Argument(1) ServletResponse servletResponse,
                @Advice.Local("restoreRequestScope") Runnable restoreRequestScope,
                @Advice.Local("requestContext") ServletContextObject context) {
            // Tomcat advances pos before calling each filter. The first call encloses the whole chain.
            if (position != 0 || servlet == null) {
                return false;
            }
            if (!(servletRequest instanceof HttpServletRequest request)
                    || !(servletResponse instanceof HttpServletResponse response)) {
                return false;
            }
            // A forward can extend a Tomcat scope, but must not start one late for a framework-owned request.
            if (request.getDispatcherType() != DispatcherType.REQUEST || request.isAsyncStarted()) {
                return false;
            }
            var currentContext = Context.get();
            if (currentContext instanceof SpringContextObject
                    || currentContext instanceof JavalinContextObject
                    || currentContext instanceof ServletContextObject
                    || Context.isBypassed()) {
                return false;
            }
            if (hasFrameworkSource(servlet.getClass())) {
                return false;
            }
            // Spring's request filter can also be mapped to a plain servlet or JSP.
            for (int i = 0; i < filterCount; i++) {
                if (isSpringRequestFilter(filters[i], filters[i].getFilterClass())) {
                    return false;
                }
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
                String query = request.getQueryString();
                String url = request.getRequestURL().toString();
                if (query != null && !query.isEmpty()) {
                    url += "?" + query;
                }
                context = new ServletContextObject(
                        request.getMethod(),
                        url,
                        request.getRemoteAddr(),
                        ServletForm.queryParameters(query),
                        cookies,
                        headers);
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

            // A container component may already have committed the response before the application chain.
            try {
                if (!response.isCommitted()) {
                    // The block replaces the entire response, including any framing already set.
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
                @Advice.Local("restoreRequestScope") Runnable restoreRequestScope,
                @Advice.Local("requestContext") ServletContextObject context) {
            if (restoreRequestScope == null) {
                return;
            }
            try {
                if (Context.get() != context) {
                    return;
                }
                var httpResponse = (HttpServletResponse) response;
                int status = httpResponse.getStatus();
                boolean chainCompleted = !skipped && failure == null;
                // Committed errors still inform attack-wave detection without adding route hits.
                boolean committedError = status >= 400 && httpResponse.isCommitted();
                WebResponseCollector.report(chainCompleted || committedError ? status : 0);
            } finally {
                restoreRequestScope.run();
            }
        }
    }
}
