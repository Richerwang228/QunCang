package com.wangzexiang.quncang.telegram.tdlib

import com.wangzexiang.quncang.telegram.api.AuthState
import com.wangzexiang.quncang.telegram.api.EngineLifecycleState
import com.wangzexiang.quncang.telegram.api.TelegramEngineCloseTimeoutException
import com.wangzexiang.quncang.telegram.api.TelegramEngineClosedException
import com.wangzexiang.quncang.telegram.api.TelegramEngineException
import com.wangzexiang.quncang.telegram.api.TelegramEngineNotRunningException
import com.wangzexiang.quncang.telegram.api.TelegramRequest
import com.wangzexiang.quncang.telegram.api.TelegramResult
import com.wangzexiang.quncang.telegram.api.TelegramUpdate
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.async
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runTest
import java.util.concurrent.atomic.AtomicInteger
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class TdlibEngineTest {
    @Test
    fun defaultWorkerSerializesTransportCallsOnDedicatedThread() = runBlocking {
        val transport = FakeTdlibTransport()
        val engine = TdlibEngine(transport)

        engine.start()
        engine.execute(TelegramRequest.GetOption("version"))
        engine.close()

        assertEquals(1, transport.callThreadNames.distinct().size)
        assertTrue(transport.callThreadNames.first().startsWith("tdlib-engine"))
    }

    @Test
    fun startAndCloseAreIdempotent() = runTest {
        val transport = FakeTdlibTransport()
        val engine = engine(transport)

        engine.start()
        engine.start()
        engine.close()
        engine.close()

        assertEquals(1, transport.startCalls)
        assertEquals(1, transport.requests.count { it == TelegramRequest.Close })
        assertEquals(1, transport.disposeCalls)
        assertEquals(EngineLifecycleState.Closed, engine.lifecycleState.value)
    }

    @Test
    fun requestBeforeStartAndAfterCloseIsRejected() = runTest {
        val engine = engine(FakeTdlibTransport())

        assertFailsWith<TelegramEngineNotRunningException> {
            engine.execute(TelegramRequest.GetOption("version"))
        }
        engine.close()
        assertFailsWith<TelegramEngineClosedException> {
            engine.execute(TelegramRequest.GetOption("version"))
        }
    }

    @Test
    fun typedRequestResultAndOrdinaryEventTravelThroughBoundary() = runTest {
        val transport = FakeTdlibTransport()
        val engine = engine(transport)
        engine.start()

        val event = async { engine.updates.first() }
        advanceUntilIdle()
        transport.emitUpdate(TelegramUpdate.DiagnosticEvent("connected"))
        advanceUntilIdle()

        val result = engine.execute(TelegramRequest.GetOption("version"))
        assertTrue(result is TelegramResult.Option)
        assertEquals("connected", (event.await() as TelegramUpdate.DiagnosticEvent).name)
        engine.close()
    }

    @Test
    fun closingFailsAnOutstandingRequest() = runTest {
        val transport = FakeTdlibTransport().apply { deferResults = true }
        val engine = engine(transport)
        engine.start()
        val result = async { runCatching { engine.execute(TelegramRequest.GetOption("slow")) } }
        advanceUntilIdle()

        engine.close()
        assertTrue(result.await().exceptionOrNull() is TelegramEngineClosedException)
    }

    @Test
    fun closeWaitsForClosedUpdateAndTimesOutWithoutBlockingWorker() = runTest {
        val transport = FakeTdlibTransport().apply { emitClosedOnCloseRequest = false }
        val engine = engine(transport, closeTimeoutMillis = 100)
        engine.start()
        val closeResult = async { runCatching { engine.close() } }
        advanceTimeBy(99)
        assertTrue(!closeResult.isCompleted)
        advanceTimeBy(1)
        advanceUntilIdle()

        assertTrue(closeResult.await().exceptionOrNull() is TelegramEngineCloseTimeoutException)
        assertEquals(0, transport.disposeCalls)
        assertEquals(EngineLifecycleState.CloseTimedOut, engine.lifecycleState.value)
    }

    @Test
    fun lateClosedUpdateAndRequestCallbackAfterTimeoutAreIgnored() = runTest {
        val transport = FakeTdlibTransport().apply {
            emitClosedOnCloseRequest = false
            deferResults = true
        }
        val engine = engine(transport, closeTimeoutMillis = 1)
        engine.start()
        val request = async { runCatching { engine.execute(TelegramRequest.GetOption("slow")) } }
        advanceUntilIdle()
        runCatching { engine.close() }

        transport.emitUpdate(TelegramUpdate.AuthorizationStateChanged(AuthState.Closed))
        transport.completeNextRequest()
        advanceUntilIdle()

        assertTrue(request.await().exceptionOrNull() is TelegramEngineClosedException)
        assertEquals(EngineLifecycleState.CloseTimedOut, engine.lifecycleState.value)
        engine.close()
        assertEquals(1, transport.disposeCalls)
        assertEquals(1, transport.requests.count { it == TelegramRequest.Close })
        assertEquals(EngineLifecycleState.Closed, engine.lifecycleState.value)
    }

    @Test
    fun startCancellationIsRethrownAndResourcesAreReleased() = runTest {
        val cancellation = CancellationException("cancel start")
        val transport = FakeTdlibTransport().apply { startFailure = cancellation }
        val engine = engine(transport)

        val thrown = runCatching { engine.start() }.exceptionOrNull()

        assertTrue(thrown is CancellationException)
        assertEquals("cancel start", thrown?.message)
        assertEquals(1, transport.disposeCalls)
        assertEquals(EngineLifecycleState.Closed, engine.lifecycleState.value)
    }

    @Test
    fun startFailureReleasesResourcesAndReportsFailure() = runTest {
        val transport = FakeTdlibTransport().apply {
            startFailure = IllegalStateException("native start failed")
        }
        val workerCloseCalls = AtomicInteger()
        val engine = engine(transport, workerClose = { workerCloseCalls.incrementAndGet() })

        val thrown = runCatching { engine.start() }.exceptionOrNull()

        assertTrue(thrown is TelegramEngineException)
        assertEquals(1, transport.disposeCalls)
        assertEquals(1, workerCloseCalls.get())
        assertTrue(engine.lifecycleState.value is EngineLifecycleState.Failed)
    }

    private fun TestScope.engine(
        transport: FakeTdlibTransport,
        closeTimeoutMillis: Long = TdlibEngine.DEFAULT_CLOSE_TIMEOUT_MILLIS,
        workerClose: (() -> Unit)? = null,
    ) = TdlibEngine(
        transport = transport,
        dispatcher = StandardTestDispatcher(testScheduler),
        closeTimeoutMillis = closeTimeoutMillis,
        workerClose = workerClose,
    )

    private suspend inline fun <reified T : Throwable> assertFailsWith(
        crossinline block: suspend () -> Unit,
    ) {
        val error = runCatching { block() }.exceptionOrNull()
        assertTrue("Expected ${T::class.simpleName}, got $error", error is T)
    }
}
