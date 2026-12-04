package dev.aikido.agent.wrappers.spring;

import static net.bytebuddy.matcher.ElementMatchers.isDeclaredBy;
import static net.bytebuddy.matcher.ElementMatchers.named;
import static net.bytebuddy.matcher.ElementMatchers.takesArgument;

import dev.aikido.agent.wrappers.Wrapper;
import dev.aikido.agent_api.context.Context;
import dev.aikido.agent_api.context.SpringMVCContextObject;
import dev.aikido.agent_api.helpers.logging.LogManager;
import dev.aikido.agent_api.helpers.logging.Logger;
import java.lang.reflect.InvocationHandler;
import java.lang.reflect.Method;
import java.lang.reflect.Proxy;
import net.bytebuddy.asm.Advice;
import net.bytebuddy.description.method.MethodDescription;
import net.bytebuddy.description.type.TypeDescription;
import net.bytebuddy.matcher.ElementMatcher;
import org.springframework.web.context.request.async.CallableProcessingInterceptor;
import org.springframework.web.context.request.async.WebAsyncManager;

public class SpringMVCAsyncWrapper implements Wrapper {
    @Override
    public String getName() {
        return RegisterInterceptorAdvice.class.getName();
    }

    @Override
    public ElementMatcher<? super MethodDescription> getMatcher() {
        // The Callable overload delegates to the WebAsyncTask overload.
        return isDeclaredBy(getTypeMatcher())
                .and(named("startCallableProcessing"))
                .and(takesArgument(0, named("org.springframework.web.context.request.async.WebAsyncTask")));
    }

    @Override
    public ElementMatcher<? super TypeDescription> getTypeMatcher() {
        return named("org.springframework.web.context.request.async.WebAsyncManager");
    }

    public static class RegisterInterceptorAdvice {
        @Advice.OnMethodEnter(suppress = Throwable.class)
        public static void before(@Advice.This WebAsyncManager manager) {
            // Spring can live in the application's class loader (e.g. a Spring Boot fat jar).
            // Resolve the interface in the inlined advice and implement it in that loader.
            Class<CallableProcessingInterceptor> type = CallableProcessingInterceptor.class;
            var interceptor = (CallableProcessingInterceptor)
                    Proxy.newProxyInstance(type.getClassLoader(), new Class<?>[] {type}, new ContextInterceptor());
            manager.registerCallableInterceptor("dev.aikido.zen.requestContext", interceptor);
        }
    }

    public static class ContextInterceptor implements InvocationHandler {
        private static final Logger logger = LogManager.getLogger(ContextInterceptor.class);
        private SpringMVCContextObject snapshot;
        private boolean bypassed;
        private Runnable restore;

        @Override
        public Object invoke(Object proxy, Method method, Object[] args) throws Throwable {
            switch (method.getName()) {
                case "beforeConcurrentHandling":
                    bypassed = Context.isBypassed();
                    if (Context.get() instanceof SpringMVCContextObject context) {
                        try {
                            snapshot = context.copyForAsyncTask();
                        } catch (Throwable e) {
                            logger.debug(e);
                        }
                    }
                    return null;
                case "preProcess":
                    restore = Context.openAsyncScope(snapshot, bypassed);
                    snapshot = null;
                    return null;
                case "postProcess":
                    restore.run();
                    restore = null;
                    return null;
                case "equals":
                    return proxy == args[0];
                case "hashCode":
                    return System.identityHashCode(proxy);
                case "toString":
                    return "Zen request context interceptor";
                default:
                    return InvocationHandler.invokeDefault(proxy, method, args);
            }
        }
    }
}
