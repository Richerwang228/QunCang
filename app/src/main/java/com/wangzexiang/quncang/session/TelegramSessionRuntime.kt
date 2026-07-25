package com.wangzexiang.quncang.session

import android.content.Context
import com.wangzexiang.quncang.telegram.api.AuthState
import com.wangzexiang.quncang.telegram.api.TelegramApiCredentials
import com.wangzexiang.quncang.telegram.api.TelegramEngine
import com.wangzexiang.quncang.telegram.tdlib.TdlibArchiveServices
import com.wangzexiang.quncang.telegram.tdlib.TdlibAuthController
import com.wangzexiang.quncang.telegram.tdlib.TdlibModule
import java.io.Closeable
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicBoolean
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withTimeoutOrNull

enum class SessionEngineCloseOutcome { CLOSED, PENDING_RETRY }

/**
 * Process-wide TDLib owner. Activity/ViewModel recreation only releases a reference; it never
 * closes TDLib while an OS background backend can still own an export.
 */
class TelegramSessionRuntime private constructor(private val appContext: Context) {
    private val lifecycleMutex = Mutex()
    private val references = ConcurrentHashMap<String, String>()
    private val processScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    @Volatile private var activeAccountLocalId: String? = null
    @Volatile private var engineInstance: TelegramEngine = TdlibModule.createEngine()
    @Volatile private var servicesInstance = TdlibModule.createArchiveServices(engineInstance, processScope)
    private var configuredEngine: TelegramEngine? = null

    fun engine(): TelegramEngine = engineInstance
    fun archiveServices(): TdlibArchiveServices = servicesInstance

    fun retain(clientId: String, expectedAccountLocalId: String? = null): SessionReference {
        require(clientId.isNotBlank())
        val active = activeAccountLocalId
        require(expectedAccountLocalId == null || active == null || expectedAccountLocalId == active) {
            "Background task belongs to a different Telegram account"
        }
        check(references.putIfAbsent(clientId, expectedAccountLocalId ?: UNBOUND_REFERENCE) == null) {
            "Duplicate session reference"
        }
        return SessionReference(this, clientId, engineInstance, servicesInstance)
    }

    fun bindAccount(accountLocalId: String) {
        require(accountLocalId.isNotBlank())
        synchronized(this) {
            val current = activeAccountLocalId
            require(current == null || current == accountLocalId) { "A different Telegram account is active" }
            activeAccountLocalId = accountLocalId
        }
    }

    fun requireAccount(accountLocalId: String) {
        require(accountLocalId.isNotBlank() && activeAccountLocalId == accountLocalId) {
            "Telegram session/account mismatch"
        }
    }

    suspend fun start(credentials: TelegramApiCredentials) = lifecycleMutex.withLock {
        val engine = engineInstance
        engine.start()
        if (configuredEngine === engine) return@withLock
        val state = engine.authorizationState.first { it != AuthState.Starting }
        if (state == AuthState.Initializing) {
            TdlibAuthController(engine, processScope).configure(
                AndroidTdlibParametersProvider(appContext).create(credentials),
            )
        }
        configuredEngine = engine
    }

    /** Explicit account cleanup is the only normal path that tears down the process owner. */
    suspend fun shutdownForAccountCleanup(): SessionEngineCloseOutcome = lifecycleMutex.withLock {
        val engine = engineInstance
        if (runCatching { engine.close() }.isFailure ||
            engine.lifecycleState.value != com.wangzexiang.quncang.telegram.api.EngineLifecycleState.Closed
        ) {
            return@withLock SessionEngineCloseOutcome.PENDING_RETRY
        }
        references.clear()
        activeAccountLocalId = null
        configuredEngine = null
        engineInstance = TdlibModule.createEngine()
        servicesInstance = TdlibModule.createArchiveServices(engineInstance, processScope)
        SessionEngineCloseOutcome.CLOSED
    }

    suspend fun resetAfterLogout() {
        val engine = engineInstance
        withTimeoutOrNull(15_000) { engine.authorizationState.first { it == AuthState.Closed } }
        lifecycleMutex.withLock {
            if (engineInstance !== engine) return@withLock
            if (runCatching { engine.close() }.isFailure ||
                engine.lifecycleState.value != com.wangzexiang.quncang.telegram.api.EngineLifecycleState.Closed
            ) return@withLock
            references.clear()
            activeAccountLocalId = null
            configuredEngine = null
            engineInstance = TdlibModule.createEngine()
            servicesInstance = TdlibModule.createArchiveServices(engineInstance, processScope)
        }
    }

    internal fun release(clientId: String) { references.remove(clientId) }

    class SessionReference internal constructor(
        private val runtime: TelegramSessionRuntime,
        private val clientId: String,
        val engine: TelegramEngine,
        val archiveServices: TdlibArchiveServices,
    ) : Closeable {
        private val closed = AtomicBoolean(false)
        override fun close() { if (closed.compareAndSet(false, true)) runtime.release(clientId) }
    }

    companion object {
        private const val UNBOUND_REFERENCE = "<unbound>"
        @Volatile private var instance: TelegramSessionRuntime? = null
        fun get(context: Context): TelegramSessionRuntime = instance ?: synchronized(this) {
            instance ?: TelegramSessionRuntime(context.applicationContext).also { instance = it }
        }
    }
}
