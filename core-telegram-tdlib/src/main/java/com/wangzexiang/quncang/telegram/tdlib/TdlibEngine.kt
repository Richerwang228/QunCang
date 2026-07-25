package com.wangzexiang.quncang.telegram.tdlib

import com.wangzexiang.quncang.telegram.api.AuthState
import com.wangzexiang.quncang.telegram.api.EngineLifecycleState
import com.wangzexiang.quncang.telegram.api.TelegramEngine
import com.wangzexiang.quncang.telegram.api.TelegramEngineCloseTimeoutException
import com.wangzexiang.quncang.telegram.api.TelegramEngineClosedException
import com.wangzexiang.quncang.telegram.api.TelegramEngineException
import com.wangzexiang.quncang.telegram.api.TelegramEngineNotRunningException
import com.wangzexiang.quncang.telegram.api.TelegramRequest
import com.wangzexiang.quncang.telegram.api.TelegramResult
import com.wangzexiang.quncang.telegram.api.TelegramUpdate
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException
import kotlinx.coroutines.CancellableContinuation
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.asCoroutineDispatcher
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout

class TdlibEngine private constructor(
    private val transport: TdlibTransport,
    private val worker: EngineWorker,
    private val updateRouter: TdlibUpdateRouter,
    private val closeTimeoutMillis: Long,
) : TelegramEngine {
    constructor(transport: TdlibTransport) : this(
        transport = transport,
        worker = EngineWorker.createOwned(),
        updateRouter = TdlibUpdateRouter(),
        closeTimeoutMillis = DEFAULT_CLOSE_TIMEOUT_MILLIS,
    )

    internal constructor(
        transport: TdlibTransport,
        dispatcher: CoroutineDispatcher,
        updateRouter: TdlibUpdateRouter = TdlibUpdateRouter(),
        closeTimeoutMillis: Long = DEFAULT_CLOSE_TIMEOUT_MILLIS,
        workerClose: (() -> Unit)? = null,
    ) : this(
        transport = transport,
        worker = EngineWorker(dispatcher = dispatcher, close = workerClose),
        updateRouter = updateRouter,
        closeTimeoutMillis = closeTimeoutMillis,
    )

    init {
        require(closeTimeoutMillis > 0) { "close timeout must be positive" }
    }

    override val engineName: String = "TDLib"

    private val mutableLifecycleState = MutableStateFlow<EngineLifecycleState>(EngineLifecycleState.New)
    override val lifecycleState: StateFlow<EngineLifecycleState> = mutableLifecycleState.asStateFlow()
    override val authorizationState: StateFlow<AuthState> = updateRouter.authorizationState
    override val updates: SharedFlow<TelegramUpdate> = updateRouter.updates

    private val scope = CoroutineScope(SupervisorJob() + worker.dispatcher)
    private val lifecycleMutex = Mutex()
    private val nextRequestId = AtomicLong(1)
    private val pendingRequests = ConcurrentHashMap<Long, CancellableContinuation<TelegramResult>>()
    private val resourcesDisposed = AtomicBoolean(false)
    private var closedUpdate = CompletableDeferred<Unit>()

    override suspend fun start() {
        lifecycleMutex.withLock {
            when (val state = mutableLifecycleState.value) {
                EngineLifecycleState.Running -> return
                EngineLifecycleState.New -> Unit
                EngineLifecycleState.Closed,
                EngineLifecycleState.Closing,
                -> throw TelegramEngineClosedException()
                else -> throw TelegramEngineException("Telegram engine can't start from state: $state")
            }

            try {
                withContext(worker.dispatcher) {
                    mutableLifecycleState.value = EngineLifecycleState.Starting
                    transport.start(::onTransportUpdate)
                    mutableLifecycleState.value = EngineLifecycleState.Running
                }
            } catch (cancelled: CancellationException) {
                mutableLifecycleState.value = EngineLifecycleState.Closed
                disposeResources()
                throw cancelled
            } catch (error: Throwable) {
                mutableLifecycleState.value = EngineLifecycleState.Failed(
                    error.message ?: error::class.simpleName.orEmpty(),
                )
                disposeResources()
                throw TelegramEngineException("Unable to start TDLib transport", error)
            }
        }
    }

    override suspend fun execute(request: TelegramRequest): TelegramResult {
        val stateBeforeDispatch = mutableLifecycleState.value
        if (stateBeforeDispatch == EngineLifecycleState.Closed ||
            stateBeforeDispatch == EngineLifecycleState.Closing ||
            stateBeforeDispatch == EngineLifecycleState.CloseTimedOut
        ) {
            throw TelegramEngineClosedException()
        }

        return try {
            withContext(worker.dispatcher) {
                val state = mutableLifecycleState.value
                if (state != EngineLifecycleState.Running) {
                    throw TelegramEngineNotRunningException(state)
                }
                sendAndAwait(request)
            }
        } catch (error: Throwable) {
            if (mutableLifecycleState.value == EngineLifecycleState.Closed ||
                mutableLifecycleState.value == EngineLifecycleState.Closing ||
                mutableLifecycleState.value == EngineLifecycleState.CloseTimedOut
            ) {
                throw TelegramEngineClosedException()
            }
            throw error
        }
    }

    override suspend fun close() {
        lifecycleMutex.withLock {
            if (mutableLifecycleState.value == EngineLifecycleState.Closed) return
            if (resourcesDisposed.get()) {
                mutableLifecycleState.value = EngineLifecycleState.Closed
                return
            }

            val wasStarted = mutableLifecycleState.value != EngineLifecycleState.New
            mutableLifecycleState.value = EngineLifecycleState.Closing
            failPendingRequests()

            if (wasStarted) {
                try {
                    if (!closedUpdate.isCompleted) {
                        withContext(worker.dispatcher) {
                            transport.send(TelegramRequest.Close) { /* Closed update is authoritative. */ }
                        }
                    }
                    withTimeout(closeTimeoutMillis) { closedUpdate.await() }
                } catch (_: TimeoutCancellationException) {
                    // A timeout is not proof that native TDLib is closed. Keep the worker and
                    // transport alive so a later authoritative Closed update can be observed and
                    // close() can be retried; callers must not reuse this engine's directories.
                    mutableLifecycleState.value = EngineLifecycleState.CloseTimedOut
                    throw TelegramEngineCloseTimeoutException(closeTimeoutMillis)
                } catch (cancelled: CancellationException) {
                    mutableLifecycleState.value = EngineLifecycleState.CloseTimedOut
                    throw cancelled
                } catch (error: Throwable) {
                    mutableLifecycleState.value = EngineLifecycleState.CloseTimedOut
                    throw TelegramEngineException("Unable to confirm TDLib close", error)
                }
            }

            mutableLifecycleState.value = EngineLifecycleState.Closed
            disposeResources()
        }
    }

    private suspend fun sendAndAwait(request: TelegramRequest): TelegramResult =
        suspendCancellableCoroutine { continuation ->
            val requestId = nextRequestId.getAndIncrement()
            pendingRequests[requestId] = continuation
            continuation.invokeOnCancellation { pendingRequests.remove(requestId) }
            try {
                transport.send(request) { result ->
                    scope.launch {
                        val pending = pendingRequests.remove(requestId) ?: return@launch
                        result.fold(pending::resume, pending::resumeWithException)
                    }
                }
            } catch (error: Throwable) {
                pendingRequests.remove(requestId)?.resumeWithException(error)
            }
        }

    private fun onTransportUpdate(update: TelegramUpdate) {
        scope.launch {
            updateRouter.route(update)
            if (update is TelegramUpdate.AuthorizationStateChanged &&
                update.state == AuthState.Closed
            ) {
                closedUpdate.complete(Unit)
            }
        }
    }

    private fun failPendingRequests() {
        val closedError = TelegramEngineClosedException()
        pendingRequests.values.forEach { continuation ->
            if (continuation.isActive) continuation.resumeWithException(closedError)
        }
        pendingRequests.clear()
    }

    private suspend fun disposeResources() {
        if (!resourcesDisposed.compareAndSet(false, true)) return
        withContext(NonCancellable + worker.dispatcher) {
            runCatching { transport.dispose() }
        }
        scope.cancel()
        worker.close?.invoke()
    }

    private data class EngineWorker(
        val dispatcher: CoroutineDispatcher,
        val close: (() -> Unit)?,
    ) {
        companion object {
            fun createOwned(): EngineWorker {
                val executor = Executors.newSingleThreadExecutor { runnable ->
                    Thread(runnable, "tdlib-engine").apply { isDaemon = true }
                }
                return EngineWorker(executor.asCoroutineDispatcher(), executor::shutdown)
            }
        }
    }

    internal companion object {
        const val DEFAULT_CLOSE_TIMEOUT_MILLIS = 10_000L
    }
}
