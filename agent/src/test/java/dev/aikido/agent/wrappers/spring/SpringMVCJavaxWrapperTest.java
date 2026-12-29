package dev.aikido.agent.wrappers.spring;

import static org.junit.jupiter.api.Assertions.*;

import dev.aikido.agent_api.background.cloud.api.ReportingApi.APIListsResponse;
import dev.aikido.agent_api.context.Context;
import dev.aikido.agent_api.storage.ServiceConfigStore;
import dev.aikido.agent_api.storage.statistics.StatisticsStore;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicReference;
import javax.servlet.Filter;
import net.bytebuddy.ByteBuddy;
import net.bytebuddy.asm.Advice;
import net.bytebuddy.dynamic.loading.ClassLoadingStrategy;
import org.junit.jupiter.api.Test;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.mock.web.MockHttpServletResponse;
import org.springframework.web.filter.RequestContextFilter;

class SpringMVCJavaxWrapperTest {
    @Test
    void collectsFormParameters() throws Exception {
        var request = formRequest(new MockHttpServletRequest("POST", "/form"));
        request.addParameter("name", "Robert'; DROP TABLE users");

        assertEquals(
                List.of("Robert'; DROP TABLE users"),
                queryDuringRequest(request).get("name"));
    }

    @Test
    void keepsTheQueryWhenParameterParsingFails() throws Exception {
        var request = formRequest(new MockHttpServletRequest("POST", "/form") {
            @Override
            public Map<String, String[]> getParameterMap() {
                throw new IllegalStateException("Test parameter parsing failure");
            }
        });
        request.setQueryString("source=caf%C3%A9&bad=%&source=home");

        assertEquals(Map.of("source", List.of("café", "home")), queryDuringRequest(request));
    }

    @Test
    void blockedRequestsAreNotCounted() throws Exception {
        ServiceConfigStore.updateFromAPIListsResponse(new APIListsResponse(null, null, null, "test-bot", null, null));
        try {
            var request = new MockHttpServletRequest("GET", "/blocked");
            request.setRemoteAddr("127.0.0.1");
            request.addHeader("User-Agent", "test-bot");
            var response = new MockHttpServletResponse();
            long hitsBefore = StatisticsStore.getStatsRecord().requests().total();

            instrumentedFilter().doFilter(request, response, (req, res) -> fail("Application ran after blocking"));

            assertEquals(403, response.getStatus());
            assertTrue(response.getContentAsString().contains("identified as a bot"));
            assertEquals(hitsBefore, StatisticsStore.getStatsRecord().requests().total());
        } finally {
            ServiceConfigStore.updateFromAPIListsResponse(new APIListsResponse(null, null, null, null, null, null));
        }
    }

    private static MockHttpServletRequest formRequest(MockHttpServletRequest request) {
        request.setRemoteAddr("127.0.0.1");
        request.setContentType("application/x-www-form-urlencoded");
        return request;
    }

    private static Map<String, List<String>> queryDuringRequest(MockHttpServletRequest request) throws Exception {
        var query = new AtomicReference<Map<String, List<String>>>();
        instrumentedFilter()
                .doFilter(
                        request,
                        new MockHttpServletResponse(),
                        (req, res) -> query.set(Context.get().getQuery()));
        return query.get();
    }

    private static Filter instrumentedFilter() throws ReflectiveOperationException {
        var wrapper = new SpringMVCJavaxWrapper();
        return (Filter) new ByteBuddy()
                .redefine(RequestContextFilter.class)
                .visit(Advice.to(SpringMVCJavaxWrapper.SpringMVCAdvice.class).on(wrapper.getMatcher()))
                .make()
                .load(RequestContextFilter.class.getClassLoader(), ClassLoadingStrategy.Default.CHILD_FIRST)
                .getLoaded()
                .getConstructor()
                .newInstance();
    }
}
