package dev.aikido.agent.wrappers.spring;

import static net.bytebuddy.implementation.bytecode.assign.Assigner.Typing.DYNAMIC;
import static net.bytebuddy.matcher.ElementMatchers.*;

import dev.aikido.agent.wrappers.Wrapper;
import dev.aikido.agent_api.collectors.SpringAnnotationCollector;
import java.lang.reflect.Executable;
import java.lang.reflect.Parameter;
import net.bytebuddy.asm.Advice;
import net.bytebuddy.description.method.MethodDescription;
import net.bytebuddy.description.type.TypeDescription;
import net.bytebuddy.matcher.ElementMatcher;

/* We wrap the controller functions annotated with an @RequestMapping
 * We check the input for @RequestBody, @RequestParam, @PathVariable, ...
 */
public class SpringControllerWrapper implements Wrapper {
    @Override
    public String getName() {
        return SpringAnnotationWrapperAdvice.class.getName();
    }

    @Override
    public ElementMatcher<? super MethodDescription> getMatcher() {
        // https://docs.spring.io/spring-framework/docs/current/javadoc-api/org/springframework/web/bind/annotation/package-summary.html
        return isAnnotatedWith(nameContainsIgnoreCase("org.springframework.web.bind.annotation")
                .and(nameContainsIgnoreCase("DeleteMapping"))
                .or(nameContainsIgnoreCase("GetMapping"))
                .or(nameContainsIgnoreCase("PatchMapping"))
                .or(nameContainsIgnoreCase("PostMapping"))
                .or(nameContainsIgnoreCase("PutMapping"))
                .or(nameContainsIgnoreCase("RequestMapping")));
    }

    @Override
    public ElementMatcher<? super TypeDescription> getTypeMatcher() {
        return hasSuperType(declaresMethod(getMatcher()));
    }

    private static class SpringAnnotationWrapperAdvice {
        /* We intercept the call to the controller, arguments given to it contain user input
         * We check if it's annotated by @RequestBody, @PathVariable, ... and add it as a key to our body.
         */
        @Advice.OnMethodEnter(suppress = Throwable.class)
        public static void before(
                @Advice.Origin Executable method,
                @Advice.AllArguments(readOnly = false, typing = DYNAMIC) Object[] args)
                throws Exception {
            Parameter[] parameters = method.getParameters();
            int last = parameters.length - 1;
            if (last >= 0
                    && parameters[last].getType().getName().equals("kotlin.coroutines.Continuation")
                    && args[last] != null
                    && method.equals(args[last].getClass().getEnclosingMethod())) {
                // Kotlin re-enters this method from its own continuation using placeholder arguments.
                // Only the original invocation has the request body and route values.
                return;
            }
            SpringAnnotationCollector.report(parameters, args);
        }
    }
}
