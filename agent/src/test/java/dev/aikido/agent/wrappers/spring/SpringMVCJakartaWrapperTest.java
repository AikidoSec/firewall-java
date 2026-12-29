package dev.aikido.agent.wrappers.spring;

import static org.junit.jupiter.api.Assertions.*;

import dev.aikido.agent_api.background.cloud.api.ReportingApi.APIListsResponse;
import dev.aikido.agent_api.context.Context;
import dev.aikido.agent_api.storage.ServiceConfigStore;
import dev.aikido.agent_api.storage.statistics.StatisticsStore;
import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpServlet;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import java.io.IOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.file.Path;
import java.time.Duration;
import net.bytebuddy.ByteBuddy;
import net.bytebuddy.asm.Advice;
import net.bytebuddy.dynamic.loading.ClassLoadingStrategy;
import net.bytebuddy.implementation.SuperMethodCall;
import org.apache.catalina.startup.Tomcat;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class SpringMVCJakartaWrapperTest {
    private Tomcat tomcat;

    @BeforeEach
    void startServer(@TempDir Path directory) throws Exception {
        var filter = instrumentedFilter();
        tomcat = new Tomcat();
        tomcat.setBaseDir(directory.toString());
        tomcat.setPort(0);
        tomcat.getConnector().setProperty("address", "127.0.0.1");
        var context = tomcat.addContext("", directory.toString());
        Tomcat.addServlet(context, "app", new HttpServlet() {
            @Override
            protected void doPost(HttpServletRequest request, HttpServletResponse response)
                    throws IOException, ServletException {
                filter.doFilterInternal(
                        request,
                        response,
                        (req, res) -> res.getWriter().write(Context.get().getQuery() + " " + req.getParameter("name")));
            }
        });
        context.addServletMappingDecoded("/", "app");
        tomcat.start();
    }

    @AfterEach
    void stopServer() throws Exception {
        tomcat.stop();
        tomcat.destroy();
    }

    @Test
    void collectsFormParametersAndLeavesThemAvailableToTheApplication() throws Exception {
        var response = postForm();

        assertEquals(200, response.statusCode());
        assertEquals("{name=[a+b z]} a+b z", response.body());
    }

    @Test
    void blockedRequestsAreNotCounted() throws Exception {
        ServiceConfigStore.updateFromAPIListsResponse(new APIListsResponse(null, null, null, "test-bot", null, null));
        try {
            long hitsBefore = StatisticsStore.getStatsRecord().requests().total();
            var response = postForm();

            assertEquals(403, response.statusCode());
            assertTrue(response.body().contains("identified as a bot"), response.body());
            assertEquals(hitsBefore, StatisticsStore.getStatsRecord().requests().total());
        } finally {
            ServiceConfigStore.updateFromAPIListsResponse(new APIListsResponse(null, null, null, null, null, null));
        }
    }

    private HttpResponse<String> postForm() throws Exception {
        int port = tomcat.getConnector().getLocalPort();
        var request = HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + port + "/form"))
                .header("User-Agent", "test-bot")
                .header("Content-Type", "application/x-www-form-urlencoded")
                .timeout(Duration.ofSeconds(5))
                .POST(HttpRequest.BodyPublishers.ofString("name=a%2Bb+z"))
                .build();
        return HttpClient.newHttpClient().send(request, HttpResponse.BodyHandlers.ofString());
    }

    private static JakartaFilterFixture instrumentedFilter() throws ReflectiveOperationException {
        return new ByteBuddy()
                .subclass(JakartaFilterFixture.class)
                .method(new SpringMVCJakartaWrapper().getMatcher())
                .intercept(
                        Advice.to(SpringMVCJakartaWrapper.SpringMVCAdvice.class).wrap(SuperMethodCall.INSTANCE))
                .make()
                .load(JakartaFilterFixture.class.getClassLoader(), ClassLoadingStrategy.Default.WRAPPER)
                .getLoaded()
                .getConstructor()
                .newInstance();
    }

    public static class JakartaFilterFixture {
        public void doFilterInternal(HttpServletRequest request, HttpServletResponse response, FilterChain chain)
                throws IOException, ServletException {
            chain.doFilter(request, response);
        }
    }
}
