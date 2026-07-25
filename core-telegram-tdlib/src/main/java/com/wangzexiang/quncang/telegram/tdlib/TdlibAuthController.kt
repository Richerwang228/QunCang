package com.wangzexiang.quncang.telegram.tdlib

import com.wangzexiang.quncang.telegram.api.AuthState
import com.wangzexiang.quncang.telegram.api.TdlibParameters
import com.wangzexiang.quncang.telegram.api.TelegramEngine
import com.wangzexiang.quncang.telegram.api.TelegramRequest
import com.wangzexiang.quncang.telegram.api.TelegramRequestException
import java.io.IOException
import java.util.concurrent.atomic.AtomicBoolean
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull

/** Safe, displayable authorization failures. Server text is deliberately excluded. */
enum class AuthProblem(val userMessage: String) {
    INVALID_PHONE("手机号格式不正确，请检查国家代码后重试。"),
    INVALID_CODE("验证码不正确或已过期，请重试。"),
    INVALID_PASSWORD("两步验证密码不正确，请重试。"),
    INVALID_EMAIL("邮箱地址或邮箱验证码不正确，请重试。"),
    TOO_MANY_ATTEMPTS("尝试次数过多，请稍后再试。"),
    CONNECTION("网络连接失败，请检查网络后重试。"),
    RESPONSE_TIMEOUT("服务器暂未确认这次操作，请稍后重试。"),
    GENERIC("操作没有完成，请稍后重试。"),
}

data class AuthUiState(
    val authorizationState: AuthState,
    val isSubmitting: Boolean = false,
    val problem: AuthProblem? = null,
    val resendAvailableInSeconds: Int = 0,
)

fun interface MonotonicClock {
    fun nowMillis(): Long
}

/**
 * Drives authentication without predicting TDLib state changes. An `Ok` response only finishes
 * the spinner; page navigation is exclusively driven by [TelegramEngine.authorizationState].
 */
class TdlibAuthController(
    private val engine: TelegramEngine,
    private val scope: CoroutineScope,
    private val clock: MonotonicClock = MonotonicClock { System.nanoTime() / 1_000_000L },
    private val stateChangeTimeoutMillis: Long = 15_000L,
    private val countdownDelay: suspend (Long) -> Unit = { delay(it) },
) {
    init {
        require(stateChangeTimeoutMillis > 0) { "stateChangeTimeoutMillis must be positive" }
    }

    private val requestInFlight = AtomicBoolean(false)
    private val mutableUiState = MutableStateFlow(AuthUiState(engine.authorizationState.value))
    val uiState: StateFlow<AuthUiState> = mutableUiState.asStateFlow()
    private var resendDeadlineMillis: Long? = null
    private var countdownJob: Job? = null
    private var lastAuthorizationState: AuthState = engine.authorizationState.value

    init {
        onAuthorizationState(lastAuthorizationState)
        scope.launch {
            engine.authorizationState.collect { state ->
                if (state != lastAuthorizationState) {
                    lastAuthorizationState = state
                    onAuthorizationState(state)
                }
            }
        }
    }

    suspend fun configure(parameters: TdlibParameters): Boolean =
        try {
            submit(TelegramRequest.SetTdlibParameters(parameters)) {
                it == AuthState.Initializing
            }
        } finally {
            parameters.destroy()
        }

    suspend fun submitPhoneNumber(phoneNumber: String): Boolean =
        submit(TelegramRequest.Authentication.SetPhoneNumber(phoneNumber)) {
            it == AuthState.AwaitingPhoneNumber
        }

    suspend fun submitCode(code: String): Boolean =
        submit(TelegramRequest.Authentication.CheckCode(code)) {
            it is AuthState.AwaitingCode
        }

    suspend fun submitPassword(password: String): Boolean =
        submit(TelegramRequest.Authentication.CheckPassword(password)) {
            it is AuthState.AwaitingPassword
        }

    suspend fun submitEmailAddress(emailAddress: String): Boolean =
        submit(TelegramRequest.Authentication.SetEmailAddress(emailAddress)) {
            it is AuthState.AwaitingEmailAddress
        }

    suspend fun submitEmailCode(code: String): Boolean =
        submit(TelegramRequest.Authentication.CheckEmailCode(code)) {
            it is AuthState.AwaitingEmailCode
        }

    suspend fun resendCode(): Boolean =
        if (uiState.value.resendAvailableInSeconds > 0) {
            false
        } else {
            submit(TelegramRequest.Authentication.ResendCode) { it is AuthState.AwaitingCode }
        }

    suspend fun register(firstName: String, lastName: String): Boolean =
        submit(TelegramRequest.Authentication.RegisterUser(firstName, lastName)) {
            it is AuthState.AwaitingRegistration
        }

    suspend fun requestQrCode(): Boolean =
        submit(TelegramRequest.Authentication.RequestQrCodeAuthentication()) {
            it == AuthState.AwaitingPhoneNumber
        }

    suspend fun logOut(): Boolean = submit(TelegramRequest.LogOut) { it == AuthState.Ready }

    /** Explicit user action required before repeating a request whose result is still unknown. */
    fun allowRetryAfterTimeout(): Boolean {
        if (mutableUiState.value.problem != AuthProblem.RESPONSE_TIMEOUT) return false
        requestInFlight.set(false)
        mutableUiState.value = mutableUiState.value.copy(problem = null)
        return true
    }

    private suspend fun submit(
        request: TelegramRequest,
        isAllowed: (AuthState) -> Boolean,
    ): Boolean {
        val stateAtSubmission = engine.authorizationState.value
        if (!isAllowed(stateAtSubmission)) return false
        if (!requestInFlight.compareAndSet(false, true)) return false

        mutableUiState.value = AuthUiState(
            authorizationState = stateAtSubmission,
            isSubmitting = true,
        )
        var keepSubmissionLocked = false
        return try {
            engine.execute(request)
            val nextState = withTimeoutOrNull(stateChangeTimeoutMillis) {
                engine.authorizationState.first { it != stateAtSubmission }
            }
            if (nextState == null) {
                if (engine.authorizationState.value == stateAtSubmission) {
                    keepSubmissionLocked = true
                    mutableUiState.value = mutableUiState.value.copy(
                        isSubmitting = false,
                        problem = AuthProblem.RESPONSE_TIMEOUT,
                    )
                }
                false
            } else {
                true
            }
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (error: Throwable) {
            // A newer authorization update wins over a late response from the previous page.
            if (engine.authorizationState.value == stateAtSubmission) {
                mutableUiState.value = AuthUiState(
                    authorizationState = stateAtSubmission,
                    problem = classify(error, request),
                )
            }
            false
        } finally {
            if (!keepSubmissionLocked) requestInFlight.set(false)
            val current = mutableUiState.value
            if (current.isSubmitting) {
                mutableUiState.value = current.copy(isSubmitting = false)
            }
        }
    }

    private fun onAuthorizationState(state: AuthState) {
        requestInFlight.set(false)
        countdownJob?.cancel()
        resendDeadlineMillis = if (state is AuthState.AwaitingCode) {
            clock.nowMillis() + state.resendAfterSeconds.coerceAtLeast(0) * 1_000L
        } else {
            null
        }
        mutableUiState.value = mutableUiState.value.copy(
            authorizationState = state,
            problem = null,
            resendAvailableInSeconds = remainingResendSeconds(),
        )
        if (remainingResendSeconds() > 0) {
            countdownJob = scope.launch {
                while (true) {
                    countdownDelay(1_000L)
                    val remaining = remainingResendSeconds()
                    mutableUiState.value = mutableUiState.value.copy(
                        resendAvailableInSeconds = remaining,
                    )
                    if (remaining == 0) break
                }
            }
        }
    }

    private fun remainingResendSeconds(): Int {
        val remainingMillis = (resendDeadlineMillis ?: return 0) - clock.nowMillis()
        if (remainingMillis <= 0) return 0
        return ((remainingMillis + 999L) / 1_000L).coerceAtMost(Int.MAX_VALUE.toLong()).toInt()
    }

    private fun classify(error: Throwable, request: TelegramRequest): AuthProblem {
        if (error is IOException) return AuthProblem.CONNECTION
        if (error !is TelegramRequestException) return AuthProblem.GENERIC

        return when {
            error.code == 429 -> AuthProblem.TOO_MANY_ATTEMPTS
            error.code >= 500 -> AuthProblem.CONNECTION
            error.code == 406 -> AuthProblem.GENERIC
            request is TelegramRequest.Authentication.SetPhoneNumber -> AuthProblem.INVALID_PHONE
            request is TelegramRequest.Authentication.CheckCode -> AuthProblem.INVALID_CODE
            request is TelegramRequest.Authentication.CheckPassword -> AuthProblem.INVALID_PASSWORD
            request is TelegramRequest.Authentication.SetEmailAddress ||
                request is TelegramRequest.Authentication.CheckEmailCode -> AuthProblem.INVALID_EMAIL
            else -> AuthProblem.GENERIC
        }
    }
}
