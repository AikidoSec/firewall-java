package dev.aikido.agent.wrappers.spring;

import dev.aikido.agent.wrappers.Wrapper;
import dev.aikido.agent_api.helpers.logging.LogManager;
import dev.aikido.agent_api.helpers.logging.Logger;
import dev.aikido.agent_api.helpers.net.TrustProxy;
import net.bytebuddy.asm.Advice;
import net.bytebuddy.description.method.MethodDescription;
import net.bytebuddy.description.type.TypeDescription;
import net.bytebuddy.matcher.ElementMatcher;
import org.springframework.core.env.EnvironmentCapable;

import static net.bytebuddy.matcher.ElementMatchers.isDeclaredBy;
import static net.bytebuddy.matcher.ElementMatchers.named;
import static net.bytebuddy.matcher.ElementMatchers.takesArguments;

public class SpringBootForwardedHeadersWrapper implements Wrapper {
    private static final Logger logger = LogManager.getLogger(SpringBootForwardedHeadersWrapper.class);

    @Override
    public String getName() {
        return SpringBootAdvice.class.getName();
    }

    @Override
    public ElementMatcher<? super MethodDescription> getMatcher() {
        return isDeclaredBy(getTypeMatcher()).and(named("run")).and(takesArguments(String[].class));
    }

    @Override
    public ElementMatcher<? super TypeDescription> getTypeMatcher() {
        return named("org.springframework.boot.SpringApplication");
    }

    public static class SpringBootAdvice {
        @Advice.OnMethodExit(suppress = Throwable.class)
        public static void after(@Advice.Origin Class<?> springApplicationClass,
                                 @Advice.This Object application,
                                 @Advice.Return EnvironmentCapable context) throws ReflectiveOperationException {
            String strategy = context.getEnvironment().getProperty("server.forward-headers-strategy");
            if (strategy == null) {
                return;
            }
            // Spring Boot is optional; resolve its application type without linking to Boot classes.
            Object webType = springApplicationClass.getMethod("getWebApplicationType").invoke(application);
            if (webType instanceof Enum<?> type) {
                warnIfForwardingEnabled(strategy.trim(), type.name());
            }
        }
    }

    public static void warnIfForwardingEnabled(String strategy, String webType) {
        boolean servlet = "SERVLET".equals(webType);
        boolean reactive = "REACTIVE".equals(webType);
        if (!servlet && !reactive) {
            return;
        }
        if (TrustProxy.getConfig() instanceof TrustProxy.BooleanConfig config && !config.value()) {
            return;
        }

        String setting;
        String effect;
        if ("NATIVE".equalsIgnoreCase(strategy)) {
            setting = "NATIVE";
            effect = "The web server may rewrite the remote address or forwarded headers before Zen reads them.";
        } else if ("FRAMEWORK".equalsIgnoreCase(strategy)) {
            setting = "FRAMEWORK";
            effect = servlet
                    ? "Spring MVC may rewrite the remote address and hide forwarded headers before Zen reads them."
                    : "Zen reads the request before Spring WebFlux applies forwarded headers, so they may use different client IPs.";
        } else {
            return;
        }

        logger.warn("Spring Boot forwarded-header handling is enabled (server.forward-headers-strategy=%s). %s "
                        + "To let Zen resolve the client IP, set server.forward-headers-strategy=NONE.", setting, effect);
    }
}
