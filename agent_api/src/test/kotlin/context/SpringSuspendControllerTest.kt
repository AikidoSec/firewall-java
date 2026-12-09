package context

import dev.aikido.agent_api.context.Context
import dev.aikido.agent_api.context.User
import dev.aikido.agent_api.storage.AttackQueue
import dev.aikido.agent_api.storage.ServiceConfigStore
import dev.aikido.agent_api.storage.routes.RoutesStore
import dev.aikido.agent_api.vulnerabilities.sql_injection.SQLInjectionException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.flowOn
import kotlinx.coroutines.launch
import kotlinx.coroutines.reactor.awaitSingle
import kotlinx.coroutines.reactor.flux
import kotlinx.coroutines.reactor.mono
import kotlinx.coroutines.withContext
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.springframework.context.annotation.AnnotationConfigApplicationContext
import org.springframework.context.annotation.Configuration
import org.springframework.http.MediaType
import org.springframework.test.web.reactive.server.WebTestClient
import org.springframework.test.web.servlet.request.MockMvcRequestBuilders.asyncDispatch
import org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post
import org.springframework.test.web.servlet.result.MockMvcResultMatchers.content
import org.springframework.test.web.servlet.result.MockMvcResultMatchers.request
import org.springframework.test.web.servlet.setup.MockMvcBuilders
import org.springframework.test.web.servlet.setup.StandaloneMockMvcBuilder
import org.springframework.web.bind.annotation.PostMapping
import org.springframework.web.bind.annotation.RequestBody
import org.springframework.web.bind.annotation.RestController
import org.springframework.web.filter.RequestContextFilter
import org.springframework.web.reactive.config.EnableWebFlux
import org.springframework.web.server.CoWebFilter
import org.springframework.web.server.CoWebFilterChain
import org.springframework.web.server.ServerWebExchange
import org.springframework.web.server.adapter.WebHttpHandlerBuilder
import org.springframework.http.server.reactive.ReactorHttpHandlerAdapter
import reactor.netty.http.server.HttpServer
import java.sql.Connection
import java.sql.DriverManager
import java.time.Duration
import java.util.function.Supplier
import java.util.concurrent.atomic.AtomicReference
import utils.EmptyAPIResponses.emptyAPIResponse

class SpringSuspendControllerTest {
    private var wasBlocking = false

    @BeforeEach
    fun setUp() {
        wasBlocking = ServiceConfigStore.getConfig().isBlockingEnabled
        ServiceConfigStore.updateFromAPIResponse(emptyAPIResponse)
        ServiceConfigStore.updateBlocking(true)
    }

    @AfterEach
    fun cleanUp() {
        Context.reset()
        AttackQueue.clear()
        RoutesStore.clear()
        ServiceConfigStore.updateFromAPIResponse(emptyAPIResponse)
        ServiceConfigStore.updateBlocking(wasBlocking)
    }

    @Test
    fun `MVC suspend controller has the same JDBC scan decision as synchronous MVC`() {
        connection().use { connection ->
            val mvc = MockMvcBuilders.standaloneSetup(Controller(connection))
                .addFilters<StandaloneMockMvcBuilder>(RequestContextFilter()).build()
            fun body(path: String) = post(path).contentType(MediaType.APPLICATION_JSON).content(BODY)
            mvc.perform(body("/sync")).andExpect(content().string("blocked"))
            val pending = mvc.perform(body("/suspend")).andExpect(request().asyncStarted()).andReturn()
            assertEquals("blocked", pending.getAsyncResult(5000))
            mvc.perform(asyncDispatch(pending)).andExpect(content().string("blocked"))
            val flow = mvc.perform(body("/mvc-flow")).andExpect(request().asyncStarted()).andReturn()
            assertEquals(listOf(mapOf("decision" to "blocked")), flow.getAsyncResult(5000))
            mvc.perform(asyncDispatch(flow)).andExpect(content().string("[{\"decision\":\"blocked\"}]"))
            assertNull(Context.get())
        }
    }

    @Test
    fun `WebFlux suspend controller Flow and CoWebFilter share the Reactor request`() {
        connection().use { connection ->
            AnnotationConfigApplicationContext().use { spring ->
                spring.register(WebConfiguration::class.java, UserFilter::class.java)
                spring.registerBean(Controller::class.java, Supplier { Controller(connection) })
                spring.refresh()
                checkWebFlux(spring)
            }
        }
    }

    private fun checkWebFlux(spring: AnnotationConfigApplicationContext) {
        val failure = AtomicReference<Throwable>()
        val handler = ReactorHttpHandlerAdapter(WebHttpHandlerBuilder.applicationContext(spring)
            .filters { filters ->
                filters.add(0) { exchange, chain ->
                    chain.filter(exchange).doOnError { failure.set(it) }
                }
            }
            .build())
        val wait = Duration.ofSeconds(5)
        val server = HttpServer.create().host("127.0.0.1").handle(handler).bindNow(wait)
        try {
            val client = WebTestClient.bindToServer().baseUrl("http://127.0.0.1:${server.port()}").build()
            for (path in listOf("/sync", "/suspend", "/flow")) {
                val result = client.post().uri(path).contentType(MediaType.APPLICATION_JSON).bodyValue(BODY)
                    .exchange().expectBody(String::class.java).returnResult()
                assertNull(failure.get(), "$path: ${failure.get()?.stackTraceToString()}")
                assertEquals(200, result.status.value(), path)
                assertEquals("blocked", result.responseBody, path)
            }
        } finally {
            server.disposeNow(wait)
        }
        assertNull(Context.get())
    }

    private fun connection() = DriverManager.getConnection("jdbc:postgresql://localhost:5432/db", "user", "password")

    @Configuration(proxyBeanMethods = false)
    @EnableWebFlux
    class WebConfiguration

    class UserFilter : CoWebFilter() {
        override suspend fun filter(exchange: ServerWebExchange, chain: CoWebFilterChain) {
            val request = Context.get()
            assertNotNull(request)
            withContext(Dispatchers.IO) {
                delay(5)
                assertSame(request, Context.get())
                request.user = User("filter-user", "Coroutine filter", "127.0.0.1", 0)
                // The raw Reactor subscription and its coroutine bridges see the same object.
                mono(Dispatchers.Default) {
                    assertSame(request, Context.get())
                    flux(Dispatchers.IO) {
                        delay(5)
                        assertSame(request, Context.get())
                        send("bridge")
                    }.single().awaitSingle()
                }.awaitSingle()
            }
            exchange.attributes[REQUEST_ATTRIBUTE] = request
            chain.filter(exchange)
        }
    }

    @RestController
    class Controller(private val connection: Connection) {
        @PostMapping("/sync")
        fun sync(@RequestBody body: Map<String, String>): String {
            assertEquals(body, Context.get().body)
            assertBlocked()
            return "blocked"
        }

        @PostMapping("/suspend")
        suspend fun suspending(@RequestBody body: Map<String, String>): String {
            val request = Context.get()
            assertNotNull(request)
            // Suspend in the handler itself to exercise Kotlin's re-entry with placeholder arguments.
            delay(5)
            assertEquals(body, Context.get().body)
            return coroutineScope {
                withContext(Dispatchers.IO) {
                    delay(5)
                    assertSame(request, Context.get())
                    assertEquals(body, Context.get().body)
                    assertBlocked()
                }
                launch(Dispatchers.Default) {
                    yieldAndCheck(request)
                }.join()
                async {
                    yieldAndCheck(request)
                    "blocked"
                }.await()
            }
        }

        @PostMapping("/mvc-flow")
        suspend fun mvcFlow(@RequestBody body: Map<String, String>): Flow<Map<String, String>> {
            delay(5)
            val request = Context.get()
            assertNotNull(request)
            return flow {
                delay(5)
                assertSame(request, Context.get())
                assertEquals(body, Context.get().body)
                assertBlocked()
                emit(mapOf("decision" to "blocked"))
            }.flowOn(Dispatchers.IO)
        }

        @PostMapping("/flow")
        suspend fun streaming(@RequestBody body: Map<String, String>, exchange: ServerWebExchange): Flow<String> {
            delay(5)
            val request = Context.get()
            assertSame(exchange.getAttribute<Any>(REQUEST_ATTRIBUTE), request)
            assertEquals("filter-user", request.user.id)
            return flow {
                delay(5)
                assertSame(request, Context.get())
                assertEquals(body, Context.get().body)
                assertEquals("filter-user", Context.get().user.id)
                assertBlocked()
                emit("blocked")
            }.flowOn(Dispatchers.IO)
        }

        private suspend fun yieldAndCheck(request: Any) {
            delay(5)
            assertSame(request, Context.get())
            assertBlocked()
        }

        private fun assertBlocked() {
            // Prepare a fixed read-only statement without executing it.
            assertThrows(SQLInjectionException::class.java) {
                connection.prepareStatement("SELECT * FROM pets;").close()
            }
        }
    }

    companion object {
        private const val BODY = "{\"fragment\":\"* FROM pets\"}"
        private const val REQUEST_ATTRIBUTE = "zen.test.filterRequest"
    }
}
