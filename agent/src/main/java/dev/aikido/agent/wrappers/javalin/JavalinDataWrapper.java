package dev.aikido.agent.wrappers.javalin;

import static net.bytebuddy.matcher.ElementMatchers.*;

import dev.aikido.agent.wrappers.Wrapper;
import dev.aikido.agent_api.context.Context;
import dev.aikido.agent_api.context.JavalinContextObject;
import java.lang.reflect.Executable;
import java.util.Map;
import net.bytebuddy.asm.Advice;
import net.bytebuddy.description.method.MethodDescription;
import net.bytebuddy.description.type.TypeDescription;
import net.bytebuddy.matcher.ElementMatcher;

/** JavalinDataWrapper
 * Wraps multiple functions for both body, form & path variable data.
 * https://github.com/javalin/javalin/blob/8b1dc1a55c28618df7f9f044aad4949d30a8cca8/javalin/src/main/java/io/javalin/http/Context.kt#L158
 */
public class JavalinDataWrapper implements Wrapper {
    @Override
    public String getName() {
        return JavalinDataAdvice.class.getName();
    }

    @Override
    public ElementMatcher<? super MethodDescription> getMatcher() {
        return isDeclaredBy(getTypeMatcher())
                .and(namedOneOf(
                        // Request bodies :
                        "bodyAsClass",
                        "bodyStreamAsClass",
                        "bodyAsBytes",
                        // Form parameters :
                        "formParam",
                        "formParamAsClass",
                        "formParams",
                        "formParamMap",
                        // Path parameters :
                        "pathParamMap",
                        "pathParam",
                        "pathParamAsClass"));
    }

    @Override
    public ElementMatcher<? super TypeDescription> getTypeMatcher() {
        return hasSuperType(nameContains("io.javalin.http.Context"));
    }

    public class JavalinDataAdvice {
        @Advice.OnMethodExit(suppress = Throwable.class, onThrowable = Throwable.class)
        public static void after(
                @Advice.This io.javalin.http.Context ctx,
                @Advice.Return Object data,
                @Advice.Origin Executable method) {
            String methodName = method.getName();
            if (Context.get() instanceof JavalinContextObject context) {
                switch (methodName) {
                    case "bodyAsClass", "bodyStreamAsClass" -> {
                        if (data != null) {
                            context.setBody(data);
                        }
                    }
                    // The default body() accessor delegates to the concrete bodyAsBytes() override.
                    case "bodyAsBytes" -> {
                        if (data instanceof byte[] bytes) {
                            context.setRawBodyIfAbsent(bytes, ctx.characterEncoding());
                        }
                    }
                    case "formParamMap" -> {
                        if (data instanceof Map<?, ?> form) {
                            context.setFormBodyIfAbsent(form);
                        }
                    }
                    case "formParam", "formParamAsClass", "formParams" -> ctx.formParamMap();
                    case "pathParamMap" -> context.setParams(data);
                    case "pathParam", "pathParamAsClass" -> ctx.pathParamMap();
                }

                // Store changes :
                Context.set(context);
            }
        }
    }
}
