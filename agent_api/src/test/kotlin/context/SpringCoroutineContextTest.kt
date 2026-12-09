package context

import dev.aikido.agent_api.context.Context
import dev.aikido.agent_api.context.ContextObject
import dev.aikido.agent_api.context.SpringMVCContextObject
import dev.aikido.agent_api.context.User
import dev.aikido.agent_api.storage.PendingHostnamesStore
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.DelicateCoroutinesApi
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.GlobalScope
import kotlinx.coroutines.ObsoleteCoroutinesApi
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.asContextElement
import kotlinx.coroutines.asCoroutineDispatcher
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.channels.actor
import kotlinx.coroutines.channels.produce
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.channelFlow
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.flowOn
import kotlinx.coroutines.flow.single
import kotlinx.coroutines.launch
import kotlinx.coroutines.newFixedThreadPoolContext
import kotlinx.coroutines.newSingleThreadContext
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.supervisorScope
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.yield
import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.Timeout
import java.util.concurrent.CompletableFuture
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit.SECONDS
import kotlin.coroutines.EmptyCoroutineContext
import kotlin.coroutines.coroutineContext

@Timeout(15)
@OptIn(DelicateCoroutinesApi::class, ExperimentalCoroutinesApi::class)
class SpringCoroutineContextTest {
    @Test
    fun `restores request and application thread local across hops and nested builders`() {
        val request = request("hops")
        val local = ThreadLocal<String>()
        val caller = Thread.currentThread()
        val restore = Context.openAsyncScope(request, false)
        try {
            PendingHostnamesStore.add("caller.invalid", 80)
            runBlocking(local.asContextElement("app-value")) {
                assertSame(caller, Thread.currentThread())
                assertSame(request, Context.get())
                assertEquals("app-value", local.get())
                assertTrue(PendingHostnamesStore.getPorts("caller.invalid").isEmpty())
                val contextSize = coroutineContext.fold(0) { size, _ -> size + 1 }
                withContext(Dispatchers.Unconfined) {
                    assertSame(caller, Thread.currentThread())
                    delay(5)
                    assertSame(request, Context.get())
                    assertEquals(contextSize, coroutineContext.fold(0) { size, _ -> size + 1 })
                }
                assertSame(caller, Thread.currentThread())
                coroutineScope {
                    launch(Dispatchers.Default) {
                        assertNotSame(caller, Thread.currentThread())
                        assertSame(request, Context.get())
                        supervisorScope {
                            async(Dispatchers.IO) {
                                repeat(3) {
                                    delay(5)
                                    yield()
                                    assertSame(request, Context.get())
                                    assertEquals("app-value", local.get())
                                }
                                Context.get().user = User("nested", "Nested coroutine", "127.0.0.1", 0)
                            }.await()
                        }
                    }.join()
                }
                assertEquals("nested", Context.get().user.id)
                assertEquals("app-value", local.get())
            }
            assertSame(request, Context.get())
            assertEquals(setOf(80), PendingHostnamesStore.getPorts("caller.invalid"))
            assertNull(local.get())
        } finally {
            restore.run()
        }
    }

    @Test
    fun `scope factories and flow builders capture at launch or collection`() {
        val request = request("flow")
        val scope = CoroutineScope(Dispatchers.Default)
        val upstream = flow {
            delay(5)
            assertSame(request, Context.get())
            emit("flow")
        }.flowOn(Dispatchers.IO)
        val channel = channelFlow {
            launch(Dispatchers.Default) {
                delay(5)
                assertSame(request, Context.get())
                send("channel")
            }
        }
        withinRequest(request) {
            runBlocking {
                val check = CompletableDeferred<ContextObject?>()
                scope.launch { check.complete(Context.get()) }.join()
                assertSame(request, check.await())
                assertSame(request, GlobalScope.async(Dispatchers.Default) { Context.get() }.await())
                assertEquals("flow", upstream.single())
                assertEquals("channel", channel.single())
            }
        }
        // Inspect raw worker tasks so a no-request coroutine element cannot mask a leak.
        val workers = listOf(Dispatchers.Default, Dispatchers.IO).flatMap { dispatcher ->
            List(16) {
                val clean = CompletableFuture<Boolean>()
                dispatcher.dispatch(EmptyCoroutineContext) {
                    clean.complete(Context.get() == null && !Context.isBypassed())
                }
                clean
            }
        }
        workers.forEach { assertTrue(it.get(5, SECONDS)) }
    }

    @Test
    @OptIn(ObsoleteCoroutinesApi::class)
    fun `produce and actor inherit the request after suspension`() {
        val request = request("channels")
        withinRequest(request) {
            runBlocking {
                val produced = produce<ContextObject>(Dispatchers.Default) {
                    delay(5)
                    send(Context.get())
                }
                assertSame(request, produced.receive())

                val observed = CompletableDeferred<ContextObject>()
                val consumer = actor<Unit>(Dispatchers.IO) {
                    channel.receive()
                    delay(5)
                    observed.complete(Context.get())
                }
                consumer.send(Unit)
                consumer.close()
                assertSame(request, observed.await())
            }
        }
    }

    @Test
    fun `two requests share an executor without leaving state after completion cancellation or failure`() {
        val executor = Executors.newSingleThreadScheduledExecutor()
        executor.asCoroutineDispatcher().use { dispatcher ->
            val original = ContextObject()
            val worker = executor.submit<Thread> {
                Context.set(original)
                PendingHostnamesStore.add("worker.invalid", 81)
                Thread.currentThread()
            }.get(5, SECONDS)
            val first = request("first")
            val second = request("second")
            val entered = CompletableDeferred<Unit>()
            val release = CompletableDeferred<Unit>()
            runBlocking {
                val one = withinRequest(first) {
                    async(dispatcher) {
                        assertSame(worker, Thread.currentThread())
                        assertSame(first, Context.get())
                        entered.complete(Unit)
                        release.await()
                        assertSame(first, Context.get())
                    }
                }
                entered.await()
                val two = withinRequest(second) {
                    async(dispatcher) {
                        assertSame(worker, Thread.currentThread())
                        assertSame(second, Context.get())
                        release.complete(Unit)
                        delay(5)
                        assertSame(second, Context.get())
                    }
                }
                one.await()
                two.await()
                val started = CompletableDeferred<Unit>()
                withinRequest(first) {
                    launch(dispatcher) {
                        try {
                            started.complete(Unit)
                            awaitCancellation()
                        } finally {
                            assertSame(first, Context.get())
                        }
                    }
                }.also {
                    started.await()
                    it.cancelAndJoin()
                }
            }
            withinRequest(second) {
                assertThrows(IllegalStateException::class.java) {
                    runBlocking(dispatcher) {
                        delay(5)
                        assertSame(second, Context.get())
                        error("expected failure")
                    }
                }
                assertThrows(TimeoutCancellationException::class.java) {
                    runBlocking(dispatcher) {
                        withTimeout(50) {
                            try {
                                awaitCancellation()
                            } finally {
                                assertSame(second, Context.get())
                            }
                        }
                    }
                }
            }
            executor.submit {
                assertSame(original, Context.get())
                assertFalse(Context.isBypassed())
                assertEquals(setOf(81), PendingHostnamesStore.getPorts("worker.invalid"))
            }.get(5, SECONDS)
        }
    }

    @Test
    fun `bypass and no-request coroutines keep their own state`() {
        val restore = Context.openAsyncScope(null, true)
        try {
            runBlocking {
                launch(Dispatchers.Default) {
                    delay(5)
                    assertNull(Context.get())
                    assertTrue(Context.isBypassed())
                }.join()
            }
            assertTrue(Context.isBypassed())
        } finally {
            restore.run()
        }

        runBlocking {
            assertNoRequest()
            val started = CompletableDeferred<Unit>()
            val wakeup = CompletableDeferred<Unit>()
            val unrelated = launch(Dispatchers.Unconfined) {
                started.complete(Unit)
                wakeup.await()
                assertNoRequest()
            }
            started.await()
            withinRequest(request("foreign")) {
                wakeup.complete(Unit) // Resume inline while a different request is on the thread.
                assertNotNull(Context.get())
            }
            unrelated.join()
            repeat(16) {
                launch(Dispatchers.Default) { assertNoRequest() }
                launch(Dispatchers.IO) { assertNoRequest() }
            }
        }

        val otherFramework = ContextObject()
        withinRequest(otherFramework) {
            runBlocking { assertSame(otherFramework, Context.get()) }
        }
    }

    @Test
    fun `single fixed and virtual-thread dispatchers carry request across delay`() {
        fun checkDispatcher(dispatcher: kotlinx.coroutines.ExecutorCoroutineDispatcher, virtual: Boolean = false) {
            dispatcher.use {
                val request = request("dispatcher")
                withinRequest(request) {
                    runBlocking(it) {
                        delay(5)
                        assertSame(request, Context.get())
                        if (virtual) {
                            assertEquals(true, Thread::class.java.getMethod("isVirtual").invoke(Thread.currentThread()))
                        }
                    }
                }
                runBlocking(it) { assertNoRequest() }
            }
        }
        checkDispatcher(newSingleThreadContext("zen-single"))
        checkDispatcher(newFixedThreadPoolContext(2, "zen-fixed"))
        if (Runtime.version().feature() >= 21) {
            val executor = Executors::class.java.getMethod("newVirtualThreadPerTaskExecutor").invoke(null)
            checkDispatcher((executor as java.util.concurrent.ExecutorService).asCoroutineDispatcher(), virtual = true)
        }
    }

    private fun request(marker: String) = SpringMVCContextObject(
        "GET", StringBuffer("http://localhost/$marker"), "127.0.0.1", emptyMap(), hashMapOf(), hashMapOf(), null
    )

    private inline fun <T> withinRequest(request: ContextObject, block: () -> T): T {
        val restore = Context.openAsyncScope(request, false)
        try {
            return block()
        } finally {
            restore.run()
        }
    }

    private fun assertNoRequest() {
        assertNull(Context.get())
        assertFalse(Context.isBypassed())
    }
}
