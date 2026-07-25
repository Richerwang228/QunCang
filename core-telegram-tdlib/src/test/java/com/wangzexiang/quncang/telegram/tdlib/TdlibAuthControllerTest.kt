package com.wangzexiang.quncang.telegram.tdlib

import com.wangzexiang.quncang.telegram.api.AuthState
import com.wangzexiang.quncang.telegram.api.EngineLifecycleState
import com.wangzexiang.quncang.telegram.api.TelegramEngine
import com.wangzexiang.quncang.telegram.api.TelegramRequest
import com.wangzexiang.quncang.telegram.api.TelegramRequestException
import com.wangzexiang.quncang.telegram.api.TelegramResult
import com.wangzexiang.quncang.telegram.api.TelegramUpdate
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.async
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class TdlibAuthControllerTest {
    @Test
    fun okResponseDoesNotNavigateUntilAuthorizationUpdateArrives() = runTest {
        val engine = FakeAuthEngine(AuthState.AwaitingPhoneNumber)
        val controller = TdlibAuthController(engine, backgroundScope)
        runCurrent()

        val submission = async { controller.submitPhoneNumber("+8613800000000") }
        runCurrent()
        assertFalse(submission.isCompleted)
        assertEquals(AuthState.AwaitingPhoneNumber, controller.uiState.value.authorizationState)
        assertTrue(controller.uiState.value.isSubmitting)
        assertFalse(controller.submitPhoneNumber("+8613900000000"))

        engine.authorization.value = AuthState.AwaitingCode("+86******0000", 5, 30)
        runCurrent()
        assertTrue(submission.await())
        assertTrue(controller.uiState.value.authorizationState is AuthState.AwaitingCode)
    }

    @Test
    fun onlyOneRequestMayBeInFlight() = runTest {
        val gate = CompletableDeferred<TelegramResult>()
        val calls = AtomicInteger()
        val engine = FakeAuthEngine(AuthState.AwaitingPhoneNumber) {
            calls.incrementAndGet()
            gate.await()
        }
        val controller = TdlibAuthController(engine, backgroundScope)
        val first = async { controller.submitPhoneNumber("+8613800000000") }
        advanceUntilIdle()

        assertFalse(controller.submitPhoneNumber("+8613900000000"))
        assertEquals(1, calls.get())
        gate.complete(TelegramResult.Ok)
        runCurrent()
        assertFalse(first.isCompleted)
        engine.authorization.value = AuthState.AwaitingCode("+86******0000", 5, 30)
        assertTrue(first.await())
    }

    @Test
    fun authoritativeStateTimeoutReleasesGateWithSafeProblem() = runTest {
        val engine = FakeAuthEngine(AuthState.AwaitingPhoneNumber)
        val controller = TdlibAuthController(
            engine = engine,
            scope = backgroundScope,
            stateChangeTimeoutMillis = 1_000L,
        )
        val submission = async { controller.submitPhoneNumber("+8613800000000") }
        runCurrent()

        advanceTimeBy(1_000L)
        runCurrent()

        assertFalse(submission.await())
        assertEquals(AuthProblem.RESPONSE_TIMEOUT, controller.uiState.value.problem)
        assertFalse(controller.uiState.value.isSubmitting)
    }

    @Test
    fun resendCountdownUsesInjectedMonotonicClockAndEnablesAtZero() = runTest {
        val calls = AtomicInteger()
        val engine = FakeAuthEngine(AuthState.AwaitingCode("+86******0000", 5, 3)) {
            calls.incrementAndGet()
            throw TelegramRequestException(400, "safe test failure")
        }
        val controller = TdlibAuthController(
            engine = engine,
            scope = backgroundScope,
            clock = MonotonicClock { testScheduler.currentTime },
        )
        runCurrent()

        assertEquals(3, controller.uiState.value.resendAvailableInSeconds)
        assertFalse(controller.resendCode())
        assertEquals(0, calls.get())
        advanceTimeBy(1_000L)
        runCurrent()
        assertEquals(2, controller.uiState.value.resendAvailableInSeconds)
        advanceTimeBy(2_000L)
        runCurrent()
        assertEquals(0, controller.uiState.value.resendAvailableInSeconds)

        assertFalse(controller.resendCode())
        assertEquals(1, calls.get())
    }

    @Test
    fun serverTextAndCode406NeverReachDisplayState() = runTest {
        val rawSecret = "PHONE_NUMBER_FLOOD +8613800000000"
        val engine = FakeAuthEngine(AuthState.AwaitingPhoneNumber) {
            throw TelegramRequestException(406, rawSecret)
        }
        val controller = TdlibAuthController(engine, backgroundScope)

        assertFalse(controller.submitPhoneNumber("+8613800000000"))
        runCurrent()
        assertEquals(AuthProblem.GENERIC, controller.uiState.value.problem)
        assertFalse(controller.uiState.value.toString().contains(rawSecret))
        assertFalse(controller.uiState.value.problem!!.userMessage.contains("406"))
    }

    @Test
    fun timeoutKeepsSubmissionLockedUntilExplicitRetry() = runTest {
        val calls = AtomicInteger()
        val engine = FakeAuthEngine(AuthState.AwaitingPhoneNumber) {
            calls.incrementAndGet()
            TelegramResult.Ok
        }
        val controller = TdlibAuthController(
            engine,
            backgroundScope,
            stateChangeTimeoutMillis = 100,
        )

        val first = async { controller.submitPhoneNumber("+8613800000000") }
        runCurrent()
        advanceTimeBy(100)
        runCurrent()
        assertFalse(first.await())
        assertFalse(controller.submitPhoneNumber("+8613800000000"))
        assertEquals(1, calls.get())

        assertTrue(controller.allowRetryAfterTimeout())
        val retry = async { controller.submitPhoneNumber("+8613800000000") }
        runCurrent()
        assertEquals(2, calls.get())
        engine.authorization.value = AuthState.AwaitingCode("***0000", 5, 0)
        runCurrent()
        assertTrue(retry.await())
    }

    @Test
    fun logOutUsesTypedRequestAndWaitsForAuthoritativeState() = runTest {
        var request: TelegramRequest? = null
        val engine = FakeAuthEngine(AuthState.Ready) {
            request = it
            TelegramResult.Ok
        }
        val controller = TdlibAuthController(engine, backgroundScope)

        val result = async { controller.logOut() }
        runCurrent()
        assertEquals(TelegramRequest.LogOut, request)
        engine.authorization.value = AuthState.LoggingOut
        runCurrent()
        assertTrue(result.await())
    }

    @Test
    fun lateFailureFromPreviousPageIsIgnored() = runTest {
        val gate = CompletableDeferred<Unit>()
        val engine = FakeAuthEngine(AuthState.AwaitingPhoneNumber) {
            gate.await()
            throw TelegramRequestException(400, "old request raw text")
        }
        val controller = TdlibAuthController(engine, backgroundScope)
        val result = async { controller.submitPhoneNumber("+8613800000000") }
        advanceUntilIdle()

        engine.authorization.value = AuthState.AwaitingCode("+86******0000", 5, 30)
        advanceUntilIdle()
        gate.complete(Unit)
        assertFalse(result.await())
        advanceUntilIdle()

        assertTrue(controller.uiState.value.authorizationState is AuthState.AwaitingCode)
        assertNull(controller.uiState.value.problem)
    }

    private class FakeAuthEngine(
        initialState: AuthState,
        private val executeBlock: suspend (TelegramRequest) -> TelegramResult = { TelegramResult.Ok },
    ) : TelegramEngine {
        override val engineName: String = "fake"
        override val lifecycleState = MutableStateFlow<EngineLifecycleState>(EngineLifecycleState.Running)
        val authorization = MutableStateFlow(initialState)
        override val authorizationState = authorization
        override val updates = MutableSharedFlow<TelegramUpdate>()

        override suspend fun start() = Unit
        override suspend fun execute(request: TelegramRequest): TelegramResult = executeBlock(request)
        override suspend fun close() = Unit
    }
}
