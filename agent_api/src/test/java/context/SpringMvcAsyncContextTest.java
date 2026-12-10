package context;

import static dev.aikido.agent_api.helpers.UnixTimeMS.getUnixTimeMS;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertNotSame;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.request;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;
import static utils.EmptyAPIResponses.emptyAPIResponse;

import dev.aikido.agent_api.background.cloud.api.APIResponse;
import dev.aikido.agent_api.context.Context;
import dev.aikido.agent_api.context.ContextObject;
import dev.aikido.agent_api.helpers.net.TrustProxy;
import dev.aikido.agent_api.storage.PendingHostnamesStore;
import dev.aikido.agent_api.storage.ServiceConfigStore;
import dev.aikido.agent_api.storage.routes.RoutesStore;
import dev.aikido.agent_api.vulnerabilities.StringsFromContext;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.Callable;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.FutureTask;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junitpioneer.jupiter.SetEnvironmentVariable;
import org.springframework.core.task.support.TaskExecutorAdapter;
import org.springframework.http.MediaType;
import org.springframework.scheduling.concurrent.ThreadPoolTaskExecutor;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.context.request.async.WebAsyncTask;
import org.springframework.web.filter.RequestContextFilter;
import org.springframework.web.servlet.mvc.method.annotation.RequestMappingHandlerAdapter;

class SpringMvcAsyncContextTest {
    private static final long TIMEOUT_MILLIS = 5000;
    private final ExecutorService executor = Executors.newSingleThreadExecutor();
    private MockMvc mvc;
    private Thread worker;

    @BeforeEach
    void setUp() throws Exception {
        TrustProxy.clearCache();
        ServiceConfigStore.updateFromAPIResponse(emptyAPIResponse);
        // Start the worker before the request, as with a reused pool thread.
        worker = executor.submit(Thread::currentThread).get(TIMEOUT_MILLIS, TimeUnit.MILLISECONDS);
        mvc = MockMvcBuilders.standaloneSetup(new ContextController())
                .addFilters(new RequestContextFilter())
                .setAsyncRequestTimeout(TIMEOUT_MILLIS)
                .build();
        mvc.getDispatcherServlet()
                .getWebApplicationContext()
                .getBean(RequestMappingHandlerAdapter.class)
                .setTaskExecutor(new TaskExecutorAdapter(executor));
    }

    @AfterEach
    void tearDown() {
        TrustProxy.clearCache();
        executor.shutdownNow();
        Context.reset();
        RoutesStore.clear();
        ServiceConfigStore.updateFromAPIResponse(emptyAPIResponse);
    }

    @Test
    void collectsContextOnServletThread() throws Exception {
        var result = mvc.perform(get("/context").param("marker", "sync-request"))
                .andExpect(status().isOk())
                .andReturn();

        assertEquals("sync-request", result.getResponse().getContentAsString());
    }

    @Test
    @SetEnvironmentVariable(key = "AIKIDO_TRUST_PROXY", value = "127.0.0.1/32")
    void propagatesRequestContextToCallableOnReusedWorker() throws Exception {
        Thread servletThread = Thread.currentThread();
        var result = mvc.perform(
                        get("/async-context").param("marker", "async-request").header("X-Forwarded-For", "8.8.8.8"))
                .andExpect(request().asyncStarted())
                .andReturn();

        var observation = (ContextObservation) result.getAsyncResult(TIMEOUT_MILLIS);
        assertNotSame(servletThread, observation.thread());
        assertSame(worker, observation.thread());
        assertEquals(
                "async-request", observation.marker(), "The Callable should see the current request's query parameter");
        assertEquals("8.8.8.8", observation.remoteAddress());
        assertTrue(observation.behindTrustedProxy());
        assertNull(
                executor.submit(Context::get).get(TIMEOUT_MILLIS, TimeUnit.MILLISECONDS),
                "Request context should not leak into unrelated work on the same worker");
    }

    @Test
    void propagatesWebAsyncTaskBodyAndPathInputs() throws Exception {
        var result = mvc.perform(post("/async-task/body-route")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"marker\":\"body-marker\"}"))
                .andExpect(request().asyncStarted())
                .andReturn();

        var inputs = assertInstanceOf(Map.class, result.getAsyncResult(TIMEOUT_MILLIS));
        assertEquals(Map.of("body-marker", ".marker"), inputs.get("body"));
        assertEquals(Map.of("routeMarker", ".", "body-route", ".routeMarker"), inputs.get("routeParams"));
    }

    @Test
    void restoresPreviousWorkerStateAfterCallableThrows() throws Exception {
        ContextObject previousContext = new ContextObject();
        executor.submit(() -> {
                    Context.set(previousContext);
                    PendingHostnamesStore.add("previous.example", 443);
                })
                .get(TIMEOUT_MILLIS, TimeUnit.MILLISECONDS);

        var result = mvc.perform(get("/async-throw").param("marker", "throwing-request"))
                .andExpect(request().asyncStarted())
                .andReturn();

        var failure = assertInstanceOf(IllegalStateException.class, result.getAsyncResult(TIMEOUT_MILLIS));
        assertEquals("throwing-request", failure.getMessage());
        executor.submit(() -> {
                    assertSame(previousContext, Context.get());
                    assertEquals(Set.of(443), PendingHostnamesStore.getPorts("previous.example"));
                    assertTrue(PendingHostnamesStore.getPorts("task.example").isEmpty());
                })
                .get(TIMEOUT_MILLIS, TimeUnit.MILLISECONDS);
    }

    @Test
    void nestedCallableAndSpringExecutorScopesRestorePreviousWorkerState() throws Exception {
        var springExecutor = new ThreadPoolTaskExecutor() {
            @Override
            public Future<?> submit(Runnable task) {
                // Exercise the outer execute scope around MVC's internal Callable-processing Runnable.
                var future = new FutureTask<>(task, null);
                execute(future);
                return future;
            }
        };
        var afterDecorator = new CompletableFuture<ContextObject>();
        var previous = new ContextObject();
        springExecutor.setTaskDecorator(task -> () -> {
            ContextObject outer = Context.get();
            task.run();
            if (outer != null && outer != previous) {
                afterDecorator.complete(Context.get() == outer ? outer : null);
            }
        });
        springExecutor.initialize();
        try {
            springExecutor
                    .submit(() -> {
                        Context.set(previous);
                        Context.markBypassed();
                        PendingHostnamesStore.add("previous.example", 443);
                    })
                    .get(TIMEOUT_MILLIS, TimeUnit.MILLISECONDS);
            mvc.getDispatcherServlet()
                    .getWebApplicationContext()
                    .getBean(RequestMappingHandlerAdapter.class)
                    .setTaskExecutor(springExecutor);

            var result = mvc.perform(get("/async-throw").param("marker", "nested-request"))
                    .andExpect(request().asyncStarted())
                    .andReturn();
            var failure = assertInstanceOf(IllegalStateException.class, result.getAsyncResult(TIMEOUT_MILLIS));
            assertEquals("nested-request", failure.getMessage());
            assertEquals(
                    "nested-request",
                    afterDecorator
                            .get(TIMEOUT_MILLIS, TimeUnit.MILLISECONDS)
                            .getQuery()
                            .get("marker")
                            .get(0));
            springExecutor
                    .submit(() -> {
                        assertSame(previous, Context.get());
                        assertTrue(Context.isBypassed());
                        assertEquals(Set.of(443), PendingHostnamesStore.getPorts("previous.example"));
                        assertTrue(
                                PendingHostnamesStore.getPorts("task.example").isEmpty());
                    })
                    .get(TIMEOUT_MILLIS, TimeUnit.MILLISECONDS);
        } finally {
            springExecutor.shutdown();
        }
    }

    @Test
    void preservesRequestBypassOnlyForTheCallable() throws Exception {
        ServiceConfigStore.updateFromAPIResponse(new APIResponse(
                true,
                "",
                getUnixTimeMS(),
                List.of(),
                List.of(),
                List.of("192.168.1.1"),
                false,
                null,
                true,
                false,
                List.of(),
                0));
        var result = mvc.perform(get("/async-context").with(request -> {
                    request.setRemoteAddr("192.168.1.1");
                    return request;
                }))
                .andExpect(request().asyncStarted())
                .andReturn();

        var observation = assertInstanceOf(ContextObservation.class, result.getAsyncResult(TIMEOUT_MILLIS));
        assertEquals("no-context", observation.marker());
        assertTrue(observation.bypassed());
        assertFalse(executor.submit(Context::isBypassed).get(TIMEOUT_MILLIS, TimeUnit.MILLISECONDS));
    }

    private record ContextObservation(
            Thread thread, String marker, boolean bypassed, String remoteAddress, boolean behindTrustedProxy) {}

    private record Body(String marker) {}

    @RestController
    static class ContextController {
        @GetMapping("/context")
        public String marker() {
            ContextObject context = Context.get();
            if (context == null) {
                return "no-context";
            }
            return context.getQuery()
                    .getOrDefault("marker", List.of("no-marker"))
                    .get(0);
        }

        @GetMapping("/async-context")
        public Callable<ContextObservation> asyncMarker() {
            return () -> {
                ContextObject context = Context.get();
                return new ContextObservation(
                        Thread.currentThread(),
                        marker(),
                        Context.isBypassed(),
                        context == null ? null : context.getRemoteAddress(),
                        context != null && context.isBehindTrustedProxy());
            };
        }

        @PostMapping("/async-task/{routeMarker}")
        public WebAsyncTask<Map<String, Map<String, String>>> asyncTask(
                @PathVariable Map<String, String> routeParams, @RequestBody Body body) {
            return new WebAsyncTask<>(() -> new StringsFromContext(Context.get()).getAll());
        }

        @GetMapping("/async-throw")
        public Callable<String> throwingTask() {
            return () -> {
                boolean previousHostnameVisible =
                        !PendingHostnamesStore.getPorts("previous.example").isEmpty();
                PendingHostnamesStore.add("task.example", 443);
                if (previousHostnameVisible) {
                    throw new IllegalStateException("Previous worker state was visible in this request");
                }
                throw new IllegalStateException(marker());
            };
        }
    }
}
