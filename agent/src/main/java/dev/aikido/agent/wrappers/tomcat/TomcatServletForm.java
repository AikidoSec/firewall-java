package dev.aikido.agent.wrappers.tomcat;

import static net.bytebuddy.matcher.ElementMatchers.*;

import dev.aikido.agent.wrappers.Wrapper;
import dev.aikido.agent_api.context.Context;
import dev.aikido.agent_api.context.ServletContextObject;
import dev.aikido.agent_api.sidequest.Sidequest;
import jakarta.servlet.http.HttpServletRequest;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import net.bytebuddy.asm.Advice;
import net.bytebuddy.description.method.MethodDescription;
import net.bytebuddy.description.type.TypeDescription;
import net.bytebuddy.matcher.ElementMatcher;

public final class TomcatServletForm {
    // Use Tomcat's default maxPostSize as an inspection ceiling even if the connector allows more.
    private static final int MAX_FORM_BYTES = 2 * 1024 * 1024;
    private static final ThreadLocal<TomcatServletForm> activeParse = new ThreadLocal<>();

    private final ServletContextObject context;
    private Map<String, List<String>> form;

    private TomcatServletForm(ServletContextObject context) {
        this.context = context;
    }

    public static TomcatServletForm begin(ServletContextObject context) {
        if (activeParse.get() != null || context.getBody() != null) {
            return null;
        }
        var parse = new TomcatServletForm(context);
        activeParse.set(parse);
        return parse;
    }

    public void finish(boolean successful) {
        activeParse.remove();
        if (successful && form != null && Context.get() == context) {
            synchronized (context) {
                // A sink may already have cached the empty body before the first parameter access.
                context.setBody(form);
            }
        }
    }

    public static Map<String, Integer> queryValueCounts(int length, Map<String, List<String>> parameters) {
        if (activeParse.get() == null || length <= 0 || length > MAX_FORM_BYTES) {
            return null;
        }
        var counts = new HashMap<String, Integer>();
        parameters.forEach((name, values) -> counts.put(name, values.size()));
        return counts;
    }

    public static void captureForm(Map<String, Integer> queryCounts, Map<String, List<String>> parameters) {
        var form = new HashMap<String, List<String>>();
        parameters.forEach((name, values) -> {
            int queryCount = queryCounts.getOrDefault(name, 0);
            if (values.size() > queryCount) {
                form.put(name, List.copyOf(values.subList(queryCount, values.size())));
            }
        });
        if (!form.isEmpty()) {
            activeParse.get().form = form;
        }
    }

    public static class RequestParser implements Wrapper {
        @Override
        public String getName() {
            return RequestAdvice.class.getName();
        }

        @Override
        public ElementMatcher<? super MethodDescription> getMatcher() {
            return isDeclaredBy(getTypeMatcher())
                    .and(named("parseParameters"))
                    .and(takesArguments(0))
                    .and(returns(void.class));
        }

        @Override
        public ElementMatcher<? super TypeDescription> getTypeMatcher() {
            return named("org.apache.catalina.connector.Request")
                    .and(hasSuperType(named("jakarta.servlet.http.HttpServletRequest")));
        }
    }

    public static class BodyParser implements Wrapper {
        @Override
        public String getName() {
            return BodyAdvice.class.getName();
        }

        @Override
        public ElementMatcher<? super MethodDescription> getMatcher() {
            return isDeclaredBy(getTypeMatcher())
                    .and(named("processParameters"))
                    .and(takesArguments(byte[].class, int.class, int.class))
                    .and(returns(void.class));
        }

        @Override
        public ElementMatcher<? super TypeDescription> getTypeMatcher() {
            return named("org.apache.tomcat.util.http.Parameters");
        }
    }

    public static class RequestAdvice {
        @Advice.OnMethodEnter(suppress = Throwable.class)
        public static TomcatServletForm enter(@Advice.This HttpServletRequest request) {
            if (!(Context.get() instanceof ServletContextObject context)
                    || !"POST".equals(request.getMethod())
                    || request.isAsyncStarted()
                    || !Sidequest.isUrlEncodedForm(request.getContentType())) {
                return null;
            }
            return begin(context);
        }

        @Advice.OnMethodExit(onThrowable = Throwable.class, suppress = Throwable.class)
        public static void exit(
                @Advice.This HttpServletRequest request,
                @Advice.Enter TomcatServletForm parse,
                @Advice.Thrown Throwable failure) {
            if (parse == null) {
                return;
            }
            boolean successful = false;
            try {
                // Tomcat 10 records a failure even when it returns partial parameters. Tomcat 11 throws.
                successful = failure == null
                        && !Boolean.TRUE.equals(request.getAttribute("org.apache.catalina.parameter_parse_failed"));
            } finally {
                parse.finish(successful);
            }
        }
    }

    public static class BodyAdvice {
        @Advice.OnMethodEnter(suppress = Throwable.class)
        public static Map<String, Integer> enter(
                @Advice.Argument(2) int length,
                @Advice.FieldValue("paramHashValues") Map<String, List<String>> parameters) {
            // Tomcat's query parser uses a different overload. At this point the map contains only the query.
            return queryValueCounts(length, parameters);
        }

        @Advice.OnMethodExit(suppress = Throwable.class)
        public static void exit(
                @Advice.Enter Map<String, Integer> queryCounts,
                @Advice.FieldValue("paramHashValues") Map<String, List<String>> parameters) {
            if (queryCounts != null) {
                captureForm(queryCounts, parameters);
            }
        }
    }
}
