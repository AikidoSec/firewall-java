package dev.aikido.agent;

import dev.aikido.agent.wrappers.*;
import dev.aikido.agent.wrappers.file.FileConstructorMultiArgumentWrapper;
import dev.aikido.agent.wrappers.file.FileConstructorSingleArgumentWrapper;
import dev.aikido.agent.wrappers.javalin.*;
import dev.aikido.agent.wrappers.jdbc.*;
import dev.aikido.agent.wrappers.spring.CompletionStageCallbackWrapper;
import dev.aikido.agent.wrappers.spring.CoroutineContextWrapper;
import dev.aikido.agent.wrappers.spring.ReactorSourceWrapper;
import dev.aikido.agent.wrappers.spring.SpringBootForwardedHeadersWrapper;
import dev.aikido.agent.wrappers.spring.SpringControllerWrapper;
import dev.aikido.agent.wrappers.spring.SpringMVCAsyncWrapper;
import dev.aikido.agent.wrappers.spring.SpringMVCExecutorWrapper;
import dev.aikido.agent.wrappers.spring.SpringMVCForkJoinWrapper;
import dev.aikido.agent.wrappers.spring.SpringMVCJakartaWrapper;
import dev.aikido.agent.wrappers.spring.SpringMVCJavaxWrapper;
import dev.aikido.agent.wrappers.spring.SpringMVCScheduledExecutorWrapper;
import dev.aikido.agent.wrappers.spring.SpringMVCSpringTaskExecutorWrapper;
import dev.aikido.agent.wrappers.spring.SpringMVCThreadPerTaskWrapper;
import dev.aikido.agent.wrappers.spring.SpringWebfluxWrapper;
import dev.aikido.agent.wrappers.tomcat.TomcatServletForm;
import dev.aikido.agent.wrappers.tomcat.TomcatServletWrapper;
import java.util.Arrays;
import java.util.List;

public final class Wrappers {
    private Wrappers() {}

    public static final List<Wrapper> WRAPPERS = Arrays.asList(
            new PostgresWrapper(),
            new SpringBootForwardedHeadersWrapper(),
            new SpringMVCJakartaWrapper(),
            new SpringMVCJavaxWrapper(),
            new TomcatServletWrapper(),
            new TomcatServletWrapper.Forward(),
            new TomcatServletForm.RequestParser(),
            new TomcatServletForm.BodyParser(),
            new SpringMVCAsyncWrapper(),
            new SpringMVCExecutorWrapper(),
            new SpringMVCScheduledExecutorWrapper(),
            new SpringMVCSpringTaskExecutorWrapper.Computation(),
            new SpringMVCSpringTaskExecutorWrapper.SimpleExecution(),
            new SpringMVCSpringTaskExecutorWrapper.AdapterExecution(),
            new SpringMVCSpringTaskExecutorWrapper.AdapterSubmit(),
            new SpringMVCSpringTaskExecutorWrapper.PoolDecorator(),
            new SpringMVCSpringTaskExecutorWrapper.PoolExecution(),
            new SpringWebfluxWrapper(),
            new ReactorSourceWrapper(),
            new ReactorSourceWrapper.ScheduledCallable(),
            new CoroutineContextWrapper(),
            new CoroutineContextWrapper.FlowSubscription(),
            new SpringControllerWrapper(),
            new FileConstructorSingleArgumentWrapper(),
            new FileConstructorMultiArgumentWrapper(),
            new RuntimeExecWrapper(),
            new MysqlCJWrapper(),
            new MSSQLWrapper(),
            new MariaDBWrapper(),
            // SSRF/HTTP wrappers
            new HttpURLConnectionWrapper(),
            new InetAddressWrapper(),
            new HttpClientWrapper(),
            new HttpConnectionRedirectWrapper(),
            new HttpClientSendWrapper(),
            new OkHttpWrapper(),
            new ApacheHttpClientWrapper(),
            new PathWrapper(),
            new PathsWrapper(),
            new JavalinWrapper(),
            new JavalinDataWrapper(),
            new JavalinContextClearWrapper(),
            new SQLiteWrapper(),
            new HyperSQLWrapper());

    static final List<Wrapper> FORK_JOIN_WRAPPERS = List.of(
            new SpringMVCForkJoinWrapper.PoolSubmission(),
            new SpringMVCForkJoinWrapper.TaskExecution(),
            new SpringMVCForkJoinWrapper.TaskDiscard());

    static final List<Wrapper> EXECUTOR_BRIDGE_WRAPPERS = List.of(
            new SpringMVCSpringTaskExecutorWrapper.PoolDispatch(),
            new SpringMVCSpringTaskExecutorWrapper.PoolRemoval(),
            new SpringMVCThreadPerTaskWrapper(),
            new CompletionStageCallbackWrapper.FirstArgument(),
            new CompletionStageCallbackWrapper.SecondArgument());
}
