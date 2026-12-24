package dev.aikido.agent.wrappers.mongo;

import static net.bytebuddy.matcher.ElementMatchers.*;

import dev.aikido.agent.wrappers.Wrapper;
import dev.aikido.agent_api.helpers.logging.LogManager;
import dev.aikido.agent_api.helpers.logging.Logger;
import dev.aikido.agent_api.vulnerabilities.nosql_injection.NoSQLInjectionException;
import java.util.List;
import net.bytebuddy.asm.Advice;
import net.bytebuddy.description.method.MethodDescription;
import net.bytebuddy.description.type.TypeDescription;
import net.bytebuddy.matcher.ElementMatcher;

public final class MongoReadWrapper implements Wrapper {
    public static final Logger logger = LogManager.getLogger(MongoReadWrapper.class);
    private static final String CLIENT_EXECUTOR =
            "com.mongodb.client.internal.MongoClientDelegate$DelegateOperationExecutor";
    private static final String CLUSTER_EXECUTOR = "com.mongodb.client.internal.MongoClusterImpl$OperationExecutorImpl";

    public static boolean isReadExecutor(String typeName) {
        return CLIENT_EXECUTOR.equals(typeName) || CLUSTER_EXECUTOR.equals(typeName);
    }

    @Override
    public String getName() {
        return MongoReadAdvice.class.getName();
    }

    @Override
    public ElementMatcher<? super TypeDescription> getTypeMatcher() {
        return type -> isReadExecutor(type.getName());
    }

    @Override
    public ElementMatcher<? super MethodDescription> getMatcher() {
        // The three-argument read overload delegates here; matching both would report twice.
        return isDeclaredBy(getTypeMatcher())
                .and(named("execute"))
                .and(takesArguments(4))
                .and(takesArgument(0, named("com.mongodb.internal.operation.ReadOperation")))
                .and(takesArgument(1, named("com.mongodb.ReadPreference")))
                .and(takesArgument(2, named("com.mongodb.ReadConcern")))
                .and(takesArgument(3, named("com.mongodb.client.ClientSession")));
    }

    @Override
    public List<String> getAuxiliaryTypes() {
        return List.of("dev.aikido.agent.wrappers.mongo.MongoReadAdapter");
    }

    public static class MongoReadAdvice {
        @Advice.OnMethodEnter
        public static void before(@Advice.Argument(0) Object operation) {
            try {
                MongoReadAdapter.scan(operation);
            } catch (NoSQLInjectionException blocked) {
                throw blocked;
            } catch (Throwable failure) {
                logger.debug(failure);
            }
        }
    }
}
