package dev.aikido.agent.wrappers.javalin;

import static net.bytebuddy.matcher.ElementMatchers.*;

import dev.aikido.agent.wrappers.Wrapper;
import dev.aikido.agent_api.collectors.WebResponseCollector;
import dev.aikido.agent_api.context.Context;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import net.bytebuddy.asm.Advice;
import net.bytebuddy.description.method.MethodDescription;
import net.bytebuddy.description.type.TypeDescription;
import net.bytebuddy.matcher.ElementMatcher;

public class JavalinContextClearWrapper implements Wrapper {

    @Override
    public String getName() {
        return JavalinContextClearAdvice.class.getName();
    }

    @Override
    public ElementMatcher<? super MethodDescription> getMatcher() {
        return isDeclaredBy(getTypeMatcher()).and(named("service"));
    }

    @Override
    public ElementMatcher<? super TypeDescription> getTypeMatcher() {
        return named("io.javalin.http.servlet.JavalinServlet");
    }

    public static class JavalinContextClearAdvice {
        @Advice.OnMethodEnter(suppress = Throwable.class)
        public static void before(@Advice.Argument(0) HttpServletRequest request) {
            Context.reset();
            request.removeAttribute(JavalinWrapper.DECOY_RESPONSE_ATTRIBUTE);
        }

        @Advice.OnMethodExit(onThrowable = Throwable.class, suppress = Throwable.class)
        public static void after(
                @Advice.Argument(0) HttpServletRequest request, @Advice.Argument(1) HttpServletResponse response) {
            try {
                if (request.getAttribute(JavalinWrapper.DECOY_RESPONSE_ATTRIBUTE) == null) {
                    WebResponseCollector.report(response.getStatus());
                }
            } finally {
                Context.reset();
            }
        }
    }
}
