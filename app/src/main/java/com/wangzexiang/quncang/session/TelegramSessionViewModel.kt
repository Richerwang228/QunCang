package com.wangzexiang.quncang.session

import android.content.Context
import androidx.lifecycle.ViewModel
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.viewModelScope
import com.wangzexiang.quncang.TelegramBuildConfiguration
import com.wangzexiang.quncang.probe.PendingProtectedMediaProbeGateway
import com.wangzexiang.quncang.probe.ProtectedMediaProbeGateway
import com.wangzexiang.quncang.probe.TdlibProtectedMediaProbeGateway
import com.wangzexiang.quncang.probe.AndroidCanonicalTargetIdentity
import com.wangzexiang.quncang.telegram.api.AuthState
import com.wangzexiang.quncang.telegram.api.ArchiveRequest
import com.wangzexiang.quncang.telegram.api.ArchiveUserIdentityResult
import com.wangzexiang.quncang.telegram.api.TelegramApiCredentials
import com.wangzexiang.quncang.telegram.api.TelegramEngine
import com.wangzexiang.quncang.telegram.tdlib.AuthUiState
import com.wangzexiang.quncang.telegram.tdlib.TdlibAuthController
import com.wangzexiang.quncang.telegram.tdlib.TdlibModule
import com.wangzexiang.quncang.telegram.tdlib.TdlibArchiveServices
import com.wangzexiang.quncang.telegram.tdlib.TdlibProxyController
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeout
import com.wangzexiang.quncang.ui.archive.ArchiveAccountCoordinator
import com.wangzexiang.quncang.ui.archive.PendingAccountRecovery

enum class SessionStartupProblem(val userMessage: String) {
    START_FAILED("Telegram 连接启动失败，请完全退出应用后重试。"),
    ACCOUNT_CLEANUP_PENDING("上次账号清理尚未完成。为避免混用账号数据，应用已暂停连接，请重试清理。"),
}

data class SessionAccountProfile(
    val displayName: String,
    val username: String?,
    val maskedPhoneNumber: String?,
    val stableAccountTail: String,
) {
    override fun toString(): String =
        "SessionAccountProfile(displayName=***, username=***, maskedPhoneNumber=***, stableAccountTail=***)"
}

data class TelegramSessionDependencies(
    val credentials: TelegramApiCredentials,
    val engineFactory: () -> TelegramEngine,
    val parametersProvider: TdlibParametersProvider,
    val probeGatewayFactory: (TelegramEngine) -> ProtectedMediaProbeGateway = {
        PendingProtectedMediaProbeGateway
    },
    val archiveServicesFactory: (TelegramEngine, CoroutineScope) -> TdlibArchiveServices =
        TdlibModule::createArchiveServices,
    val sessionDataCleaner: SessionDataCleaner = SessionDataCleaner { },
    val accountLocalId: String? = "test-account",
    val accountLocalIdResolver: (Long) -> String = { "test-account-$it" },
    val accountLocalIdBinder: (Long) -> String = { "test-account-$it" },
    val previousArchiveAccount: () -> String? = { null },
    val archiveAccountStopper: suspend (String, Boolean) -> Boolean = { _, _ -> true },
    val archiveAccountCleaner: suspend (String) -> Boolean = { true },
    val archiveAccountSwitcher: suspend (String) -> Boolean = archiveAccountCleaner,
    val archiveAccountFinisher: suspend (String) -> Boolean = archiveAccountCleaner,
    val remoteClosedMarker: suspend (String) -> Boolean = { true },
    val awaitRemoteClosed: suspend (TelegramEngine) -> Unit = { },
    val pendingCleanupRecovery: suspend () -> PendingAccountRecovery = { PendingAccountRecovery.NONE },
    val pendingOperationIsLogout: () -> Boolean? = { null },
    val pendingOperationIsAccountSwitch: () -> Boolean = { false },
    val pendingOperationAccount: () -> String? = { null },
    val pendingNeedsOnlyLocalFinish: () -> Boolean = { false },
    val engineStarter: suspend (TelegramEngine) -> Unit = { it.start() },
    val explicitEngineCloser: suspend (TelegramEngine) -> SessionEngineCloseOutcome = {
        runCatching { it.close() }.fold(
            onSuccess = { SessionEngineCloseOutcome.CLOSED },
            onFailure = { SessionEngineCloseOutcome.PENDING_RETRY },
        )
    },
    val sessionAccountBinder: (String) -> Unit = { },
    val onViewModelCleared: () -> Unit = { },
    val postLogoutCleanup: suspend () -> Unit = { },
    val accountConfirmedChecker: (String) -> Boolean = { true },
    val accountConfirmationWriter: (String) -> Boolean = { true },
    val accountConfirmationClearer: () -> Boolean = { true },
    val pendingAccountConfirmationReader: () -> String? = { null },
    val pendingAccountConfirmationWriter: (String) -> Boolean = { true },
    val pendingAccountConfirmationClearer: () -> Boolean = { true },
)

class TelegramSessionViewModel(
    dependencies: TelegramSessionDependencies,
) : ViewModel() {
    private val engine = dependencies.engineFactory()
    private val controller = TdlibAuthController(engine, viewModelScope)
    private val parametersProvider = dependencies.parametersProvider
    private val credentials = dependencies.credentials
    val probeGateway: ProtectedMediaProbeGateway = dependencies.probeGatewayFactory(engine)
    val archiveServices: TdlibArchiveServices = dependencies.archiveServicesFactory(engine, viewModelScope)
    val proxyController = TdlibProxyController(engine)
    private val sessionDataCleaner = dependencies.sessionDataCleaner
    @Volatile private var activeAccountLocalId = dependencies.accountLocalId
    @Volatile private var pendingTelegramUserId: Long? = null
    private val accountLocalIdBinder = dependencies.accountLocalIdBinder
    private val accountLocalIdResolver = dependencies.accountLocalIdResolver
    private val previousArchiveAccount = dependencies.previousArchiveAccount
    private val mutableAccountLocalId = MutableStateFlow(dependencies.accountLocalId)
    val accountLocalId: StateFlow<String?> = mutableAccountLocalId.asStateFlow()
    private val archiveAccountCleaner = dependencies.archiveAccountCleaner
    private val archiveAccountSwitcher = dependencies.archiveAccountSwitcher
    private val archiveAccountFinisher = dependencies.archiveAccountFinisher
    private val archiveAccountStopper = dependencies.archiveAccountStopper
    private val remoteClosedMarker = dependencies.remoteClosedMarker
    private val awaitRemoteClosed = dependencies.awaitRemoteClosed
    private val pendingCleanupRecovery = dependencies.pendingCleanupRecovery
    private val pendingOperationIsLogout = dependencies.pendingOperationIsLogout
    private val pendingOperationIsAccountSwitch = dependencies.pendingOperationIsAccountSwitch
    private val pendingOperationAccount = dependencies.pendingOperationAccount
    private val pendingNeedsOnlyLocalFinish = dependencies.pendingNeedsOnlyLocalFinish
    private val engineStarter = dependencies.engineStarter
    private val explicitEngineCloser = dependencies.explicitEngineCloser
    private val sessionAccountBinder = dependencies.sessionAccountBinder
    private val onViewModelCleared = dependencies.onViewModelCleared
    private val postLogoutCleanup = dependencies.postLogoutCleanup
    private val accountConfirmedChecker = dependencies.accountConfirmedChecker
    private val accountConfirmationWriter = dependencies.accountConfirmationWriter
    private val accountConfirmationClearer = dependencies.accountConfirmationClearer
    @Volatile private var pendingConfirmationAccount = dependencies.pendingAccountConfirmationReader()
    private val pendingAccountConfirmationWriter = dependencies.pendingAccountConfirmationWriter
    private val pendingAccountConfirmationClearer = dependencies.pendingAccountConfirmationClearer
    private val mutableCleanupPending = MutableStateFlow(false)
    @Volatile private var pendingNarrowSessionRestart = false
    val cleanupPending: StateFlow<Boolean> = mutableCleanupPending.asStateFlow()
    private val mutableAccountProfile = MutableStateFlow<SessionAccountProfile?>(null)
    val accountProfile: StateFlow<SessionAccountProfile?> = mutableAccountProfile.asStateFlow()
    private val mutableAccountConfirmed = MutableStateFlow(
        dependencies.accountLocalId?.let(dependencies.accountConfirmedChecker) ?: false,
    )
    val accountConfirmed: StateFlow<Boolean> = mutableAccountConfirmed.asStateFlow()

    val authUiState: StateFlow<AuthUiState> = controller.uiState
    private val mutableStartupProblem = MutableStateFlow<SessionStartupProblem?>(null)
    val startupProblem: StateFlow<SessionStartupProblem?> = mutableStartupProblem.asStateFlow()
    private val mutableRestartRequested = MutableStateFlow(false)
    val restartRequested: StateFlow<Boolean> = mutableRestartRequested.asStateFlow()

    init {
        viewModelScope.launch {
            try {
                when (pendingCleanupRecovery()) {
                    PendingAccountRecovery.FAILED -> {
                        mutableCleanupPending.value = true
                        mutableStartupProblem.value = SessionStartupProblem.ACCOUNT_CLEANUP_PENDING
                        return@launch
                    }
                    PendingAccountRecovery.REMOTE_REQUIRED -> mutableCleanupPending.value = true
                    PendingAccountRecovery.NONE, PendingAccountRecovery.COMPLETED -> Unit
                }
                engineStarter(engine)
                val authoritativeState = engine.authorizationState.first { it != AuthState.Starting }
                if (authoritativeState == AuthState.Initializing) {
                    controller.configure(parametersProvider.create(credentials))
                }
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (_: Throwable) {
                mutableStartupProblem.value = SessionStartupProblem.START_FAILED
            }
        }
        viewModelScope.launch {
            engine.authorizationState.collectLatest { state ->
                when {
                    state == AuthState.Ready && mutableAccountLocalId.value == null -> runCatching {
                        resolveTelegramAccountIdentity()
                    }.onFailure { mutableStartupProblem.value = SessionStartupProblem.START_FAILED }
                    state == AuthState.Closed -> {
                        activeAccountLocalId = null
                        mutableAccountLocalId.value = null
                        mutableAccountProfile.value = null
                        mutableAccountConfirmed.value = false
                    }
                }
            }
        }
    }

    fun submitPhoneNumber(value: String) = launchAuth { controller.submitPhoneNumber(value) }
    fun submitCode(value: String) = launchAuth { controller.submitCode(value) }
    fun submitPassword(value: String) = launchAuth { controller.submitPassword(value) }
    fun submitEmail(value: String) = launchAuth { controller.submitEmailAddress(value) }
    fun submitEmailCode(value: String) = launchAuth { controller.submitEmailCode(value) }
    fun register(firstName: String, lastName: String) =
        launchAuth { controller.register(firstName, lastName) }
    fun resendCode() = launchAuth { controller.resendCode() }
    fun requestQrCode() = launchAuth { controller.requestQrCode() }
    fun allowRetryAfterTimeout() { controller.allowRetryAfterTimeout() }

    fun confirmSelectedAccount() {
        val account = mutableAccountLocalId.value ?: return
        if (mutableCleanupPending.value) return
        // Close the double-tap window before dispatching. More importantly, persist the
        // candidate intent before any old-account cleanup can begin: a failed commit must leave
        // the old namespace untouched and the UI able to retry this exact confirmation.
        mutableCleanupPending.value = true
        viewModelScope.launch {
            if (!runCatching { pendingAccountConfirmationWriter(account) }.getOrDefault(false)) return@launch
            pendingConfirmationAccount = account
            continuePendingAccountConfirmation()
        }
    }

    /** Completes an old-account switch before binding the durably persisted candidate. */
    private suspend fun continuePendingAccountConfirmation() {
        val account = pendingConfirmationAccount ?: return
        val previous = previousArchiveAccount()
        if (previous != null && previous != account && !archiveAccountSwitcher(previous)) return
        retryAccountConfirmationTail()
    }

    private suspend fun retryAccountConfirmationTail() {
        val account = pendingConfirmationAccount ?: return
        val userId = pendingTelegramUserId ?: return
        val bound = runCatching { accountLocalIdBinder(userId) }.getOrNull() ?: return
        if (bound != account) return
        if (runCatching { sessionAccountBinder(bound) }.isFailure) return
        activeAccountLocalId = bound
        if (!runCatching { accountConfirmationWriter(bound) }.getOrDefault(false)) return
        mutableAccountConfirmed.value = true
        mutableCleanupPending.value = false
        if (runCatching { pendingAccountConfirmationClearer() }.getOrDefault(false)) {
            pendingConfirmationAccount = null
        }
    }

    /** Explicit recovery for a wrong number or an authorization state with no in-place back action. */
    fun restartIncompleteLogin() {
        if (!pendingNarrowSessionRestart && engine.authorizationState.value in setOf(
                AuthState.Ready, AuthState.LoggingOut, AuthState.Closing, AuthState.Closed,
            )
        ) return
        viewModelScope.launch {
            mutableCleanupPending.value = true
            pendingNarrowSessionRestart = true
            if (explicitEngineCloser(engine) != SessionEngineCloseOutcome.CLOSED) return@launch
            try {
                sessionDataCleaner.clear()
                pendingNarrowSessionRestart = false
                mutableCleanupPending.value = false
                mutableRestartRequested.value = true
            } catch (_: Throwable) {
                mutableCleanupPending.value = false
                mutableStartupProblem.value = SessionStartupProblem.START_FAILED
            }
        }
    }
    fun logOut() = launchAuth {
        mutableCleanupPending.value = true
        val account = activeAccountLocalId ?: previousArchiveAccount() ?: return@launchAuth
        if (pendingNeedsOnlyLocalFinish()) {
            if (archiveAccountFinisher(account)) mutableCleanupPending.value = false
            return@launchAuth
        }
        if (!archiveAccountStopper(account, true)) return@launchAuth
        when (engine.authorizationState.value) {
            AuthState.Ready -> if (!controller.logOut()) return@launchAuth
            AuthState.LoggingOut, AuthState.Closing, AuthState.Closed -> Unit
            else -> return@launchAuth
        }
        if (engine.authorizationState.value != AuthState.Closed) awaitRemoteClosed(engine)
        if (!remoteClosedMarker(account)) return@launchAuth
        // Persist the authoritative remote-close fact before local engine teardown. If the
        // process dies in the next instruction, startup recovery can safely finish local-only.
        if (explicitEngineCloser(engine) != SessionEngineCloseOutcome.CLOSED) return@launchAuth
        if (!archiveAccountFinisher(account)) return@launchAuth
        accountConfirmationClearer()
        mutableAccountConfirmed.value = false
        mutableCleanupPending.value = false
        postLogoutCleanup()
    }

    /** Removes this app's session and private data without revoking the Telegram device remotely. */
    fun clearLocalDataOnly() = launchAuth {
        mutableCleanupPending.value = true
        val account = activeAccountLocalId ?: previousArchiveAccount() ?: return@launchAuth
        if (pendingNeedsOnlyLocalFinish()) {
            if (archiveAccountFinisher(account)) {
                mutableCleanupPending.value = false
                mutableRestartRequested.value = true
            }
            return@launchAuth
        }
        if (!archiveAccountStopper(account, false)) return@launchAuth
        if (explicitEngineCloser(engine) != SessionEngineCloseOutcome.CLOSED) return@launchAuth
        if (!archiveAccountFinisher(account)) return@launchAuth
        accountConfirmationClearer()
        mutableAccountConfirmed.value = false
        mutableCleanupPending.value = false
        mutableRestartRequested.value = true
    }

    fun retryPendingAccountOperation() {
        when {
            pendingNarrowSessionRestart -> restartIncompleteLogin()
            pendingOperationIsAccountSwitch() -> {
                if (pendingNeedsOnlyLocalFinish()) {
                    viewModelScope.launch {
                        val previous = pendingOperationAccount() ?: return@launch
                        if (!archiveAccountFinisher(previous)) return@launch
                        if (pendingConfirmationAccount != null) {
                            continuePendingAccountConfirmation()
                        } else {
                            retryUnpersistedAccountConfirmation()
                        }
                    }
                } else {
                    if (pendingConfirmationAccount != null) {
                        viewModelScope.launch { continuePendingAccountConfirmation() }
                    } else {
                        retryUnpersistedAccountConfirmation()
                    }
                }
            }
            pendingConfirmationAccount != null -> viewModelScope.launch {
                continuePendingAccountConfirmation()
            }
            pendingOperationIsLogout() == true -> logOut()
            pendingOperationIsLogout() == false -> clearLocalDataOnly()
            else -> retryUnpersistedAccountConfirmation()
        }
    }

    /** Unknown state is never authority for a remote logout; it can only retry local intent. */
    private fun retryUnpersistedAccountConfirmation() {
        mutableCleanupPending.value = false
        if (engine.authorizationState.value == AuthState.Ready &&
            mutableAccountLocalId.value != null && !mutableAccountConfirmed.value
        ) confirmSelectedAccount()
    }

    fun bindArchiveAccount(accountLocalId: String) {
        require(accountLocalId.isNotBlank())
        sessionAccountBinder(accountLocalId)
        activeAccountLocalId = accountLocalId
        mutableAccountLocalId.value = accountLocalId
    }

    private suspend fun resolveTelegramAccountIdentity() {
        val result = engine.execute(com.wangzexiang.quncang.telegram.api.TelegramRequest.GetOption("my_id"))
        val userId = ((result as? com.wangzexiang.quncang.telegram.api.TelegramResult.Option)?.value as?
            com.wangzexiang.quncang.telegram.api.TelegramValue.Number)?.value
        if (userId == null || userId <= 0) {
            mutableStartupProblem.value = SessionStartupProblem.START_FAILED
            return
        }
        val previous = previousArchiveAccount()
        val localId = accountLocalIdResolver(userId)
        pendingTelegramUserId = userId
        val identity = runCatching { engine.execute(ArchiveRequest.GetUser(userId)) }.getOrNull() as?
            ArchiveUserIdentityResult
        mutableAccountProfile.value = SessionAccountProfile(
            displayName = identity?.displayName.orEmpty(),
            username = identity?.username,
            maskedPhoneNumber = identity?.maskedPhoneNumber,
            stableAccountTail = userId.toString().takeLast(4),
        )
        val isExistingConfirmedAccount = previous == localId && accountConfirmedChecker(localId)
        mutableAccountConfirmed.value = isExistingConfirmedAccount
        if (isExistingConfirmedAccount) {
            activeAccountLocalId = localId
            sessionAccountBinder(localId)
            if (pendingConfirmationAccount == localId) {
                runCatching { pendingAccountConfirmationClearer() }
                pendingConfirmationAccount = null
            }
        } else if (pendingConfirmationAccount == localId) {
            mutableCleanupPending.value = true
        }
        mutableAccountLocalId.value = localId
    }

    fun requestReconnect() {
        mutableRestartRequested.value = true
    }

    fun clearDamagedSessionAndRestart() {
        viewModelScope.launch {
            try {
                // Startup/session repair is deliberately narrow even when an archive account is
                // known. Destructive archive cleanup requires its own explicit account operation.
                mutableCleanupPending.value = true
                pendingNarrowSessionRestart = true
                if (explicitEngineCloser(engine) != SessionEngineCloseOutcome.CLOSED) return@launch
                sessionDataCleaner.clear()
                pendingNarrowSessionRestart = false
                mutableRestartRequested.value = true
            } catch (_: Throwable) {
                mutableStartupProblem.value = SessionStartupProblem.START_FAILED
            }
        }
    }

    private fun launchAuth(block: suspend () -> Unit) {
        viewModelScope.launch { block() }
    }

    override fun onCleared() {
        // TDLib is process-owned because an export may continue after this ViewModel disappears.
        onViewModelCleared()
    }

    class Factory(
        private val dependencies: TelegramSessionDependencies,
    ) : ViewModelProvider.Factory {
        @Suppress("UNCHECKED_CAST")
        override fun <T : ViewModel> create(modelClass: Class<T>): T {
            require(modelClass.isAssignableFrom(TelegramSessionViewModel::class.java))
            return TelegramSessionViewModel(dependencies) as T
        }

        companion object {
            fun android(context: Context): Factory {
                val credentials = checkNotNull(TelegramBuildConfiguration.credentialsOrNull()) {
                    "Telegram credentials are not configured"
                }
                val applicationContext = context.applicationContext
                val coordinator = ArchiveAccountCoordinator.get(applicationContext)
                val onboarding = ConsumerOnboardingStore(applicationContext)
                val runtime = TelegramSessionRuntime.get(applicationContext)
                val reference = runtime.retain("session-ui-${java.util.UUID.randomUUID()}")
                return Factory(
                    TelegramSessionDependencies(
                        credentials = credentials,
                        engineFactory = { reference.engine },
                        parametersProvider = AndroidTdlibParametersProvider(context.applicationContext),
                        sessionDataCleaner = AndroidSessionDataCleaner(context.applicationContext),
                        accountLocalId = null,
                        accountLocalIdResolver = AccountLocalIdProvider::localIdForTelegramUser,
                        accountLocalIdBinder = coordinator.accountIdProvider::bindTelegramUser,
                        previousArchiveAccount = coordinator.accountIdProvider::currentOrNull,
                        archiveAccountStopper = { account, remote ->
                            coordinator.prepareAccountOperation(
                                account,
                                if (remote) com.wangzexiang.quncang.ui.archive.AccountOperationType.LOGOUT
                                else com.wangzexiang.quncang.ui.archive.AccountOperationType.CLEAR_LOCAL,
                            )
                        },
                        archiveAccountCleaner = coordinator::cleanupForLogout,
                        archiveAccountSwitcher = coordinator::cleanupForAccountSwitch,
                        archiveAccountFinisher = coordinator::finishLocalAccountOperation,
                        remoteClosedMarker = coordinator::markRemoteClosed,
                        pendingCleanupRecovery = coordinator::recoverPendingCleanup,
                        pendingOperationIsLogout = coordinator::pendingOperationIsLogout,
                        pendingOperationIsAccountSwitch = coordinator::pendingOperationIsAccountSwitch,
                        pendingOperationAccount = coordinator::pendingOperationAccount,
                        pendingNeedsOnlyLocalFinish = coordinator::pendingNeedsOnlyLocalFinish,
                        engineStarter = { runtime.start(credentials) },
                        explicitEngineCloser = { runtime.shutdownForAccountCleanup() },
                        awaitRemoteClosed = { telegramEngine ->
                            withTimeout(15_000) {
                                telegramEngine.authorizationState.first { it == AuthState.Closed }
                            }
                        },
                        sessionAccountBinder = runtime::bindAccount,
                        onViewModelCleared = reference::close,
                        postLogoutCleanup = { },
                        accountConfirmedChecker = onboarding::accountConfirmed,
                        accountConfirmationWriter = onboarding::confirmAccount,
                        accountConfirmationClearer = onboarding::clearAccountConfirmation,
                        pendingAccountConfirmationReader = onboarding::pendingAccountConfirmation,
                        pendingAccountConfirmationWriter = onboarding::writePendingAccountConfirmation,
                        pendingAccountConfirmationClearer = onboarding::clearPendingAccountConfirmation,
                        archiveServicesFactory = { _, _ -> reference.archiveServices },
                        probeGatewayFactory = { engine ->
                            TdlibProtectedMediaProbeGateway(
                                engine,
                                AndroidCanonicalTargetIdentity(context.applicationContext),
                            )
                        },
                    ),
                )
            }
        }
    }
}
