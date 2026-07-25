package com.wangzexiang.quncang.session

import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.ViewModelStore
import com.wangzexiang.quncang.telegram.api.AuthState
import com.wangzexiang.quncang.telegram.api.ArchiveRequest
import com.wangzexiang.quncang.telegram.api.ArchiveUserIdentityResult
import com.wangzexiang.quncang.telegram.api.SenderIdentityState
import com.wangzexiang.quncang.telegram.api.SenderRef
import com.wangzexiang.quncang.telegram.api.EngineLifecycleState
import com.wangzexiang.quncang.telegram.api.TdlibParameters
import com.wangzexiang.quncang.telegram.api.TelegramApiCredentials
import com.wangzexiang.quncang.telegram.api.TelegramEngine
import com.wangzexiang.quncang.telegram.api.TelegramRequest
import com.wangzexiang.quncang.telegram.api.TelegramResult
import com.wangzexiang.quncang.telegram.api.TelegramUpdate
import com.wangzexiang.quncang.telegram.api.TelegramValue
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class TelegramSessionViewModelTest {
    private val dispatcher = StandardTestDispatcher()

    @Before
    fun setUp() {
        Dispatchers.setMain(dispatcher)
    }

    @After
    fun tearDown() {
        Dispatchers.resetMain()
    }

    @Test
    fun readySessionBindsArchiveNamespaceToAuthoritativeTelegramUser() = runTest(dispatcher) {
        val engine = FakeSessionEngine().apply {
            authorizationState.value = AuthState.Ready
            myId = 99887766L
        }
        var boundUserId: Long? = null
        var bindingWrites = 0
        var cleanedPrevious: String? = null
        val viewModel = TelegramSessionViewModel(
            TelegramSessionDependencies(
                credentials = TelegramApiCredentials(12345, "test-hash"),
                engineFactory = { engine },
                parametersProvider = TdlibParametersProvider { parameters(it) },
                accountLocalId = null,
                accountLocalIdResolver = { "hashed-account" },
                accountLocalIdBinder = { id -> boundUserId = id; bindingWrites++; "hashed-account" },
                previousArchiveAccount = { "legacy-or-other-account" },
                archiveAccountSwitcher = { cleanedPrevious = it; true },
            ),
        )

        advanceUntilIdle()

        assertEquals(null, boundUserId)
        assertEquals("hashed-account", viewModel.accountLocalId.value)
        assertEquals(null, cleanedPrevious)
        assertEquals(0, bindingWrites)
        assertTrue(engine.requests.contains(TelegramRequest.GetOption("my_id")))
        assertEquals("测试账号", viewModel.accountProfile.value?.displayName)
        assertEquals("test_user", viewModel.accountProfile.value?.username)
        assertEquals("***7766", viewModel.accountProfile.value?.maskedPhoneNumber)

        viewModel.confirmSelectedAccount()
        advanceUntilIdle()
        assertEquals("legacy-or-other-account", cleanedPrevious)
        assertEquals(99887766L, boundUserId)
        assertEquals(1, bindingWrites)
    }

    @Test
    fun accountRequiresExplicitConfirmationAndPersistsOnlyLocalIdentifier() = runTest(dispatcher) {
        val engine = FakeSessionEngine().apply {
            authorizationState.value = AuthState.Ready
            myId = 99887766L
        }
        var confirmed: String? = null
        val viewModel = TelegramSessionViewModel(
            TelegramSessionDependencies(
                credentials = TelegramApiCredentials(12345, "test-hash"),
                engineFactory = { engine },
                parametersProvider = TdlibParametersProvider { parameters(it) },
                accountLocalId = null,
                accountLocalIdResolver = { "hashed-account" },
                accountLocalIdBinder = { "hashed-account" },
                accountConfirmedChecker = { false },
                accountConfirmationWriter = { confirmed = it; true },
            ),
        )
        advanceUntilIdle()

        assertTrue(!viewModel.accountConfirmed.value)
        viewModel.confirmSelectedAccount()
        advanceUntilIdle()
        assertEquals("hashed-account", confirmed)
        assertTrue(viewModel.accountConfirmed.value)
    }

    @Test
    fun binderFailureKeepsDurableCandidateAndProcessRecreationRetriesOnlyConfirmationTail() = runTest(dispatcher) {
        var durableCandidate: String? = null
        var binderFails = true
        var confirmed: String? = null
        var logoutRequests = 0
        fun engine() = FakeSessionEngine().apply {
            authorizationState.value = AuthState.Ready
            myId = 99887766L
        }
        fun dependencies(sessionEngine: FakeSessionEngine) = TelegramSessionDependencies(
            credentials = TelegramApiCredentials(12345, "test-hash"),
            engineFactory = { sessionEngine },
            parametersProvider = TdlibParametersProvider { parameters(it) },
            accountLocalId = null,
            accountLocalIdResolver = { "candidate" },
            accountLocalIdBinder = {
                if (binderFails) error("injected disk failure")
                "candidate"
            },
            pendingAccountConfirmationReader = { durableCandidate },
            pendingAccountConfirmationWriter = { durableCandidate = it; true },
            pendingAccountConfirmationClearer = { durableCandidate = null; true },
            accountConfirmationWriter = { confirmed = it; true },
        )

        val firstEngine = engine()
        val first = TelegramSessionViewModel(dependencies(firstEngine))
        advanceUntilIdle()
        first.confirmSelectedAccount()
        advanceUntilIdle()

        assertEquals("candidate", durableCandidate)
        assertTrue(first.cleanupPending.value)
        assertTrue(!first.accountConfirmed.value)

        binderFails = false
        val secondEngine = engine()
        val rebuilt = TelegramSessionViewModel(dependencies(secondEngine))
        advanceUntilIdle()
        assertTrue(rebuilt.cleanupPending.value)
        rebuilt.retryPendingAccountOperation()
        advanceUntilIdle()

        logoutRequests += secondEngine.requests.count { it == TelegramRequest.LogOut }
        assertEquals(0, logoutRequests)
        assertEquals("candidate", confirmed)
        assertEquals(null, durableCandidate)
        assertTrue(rebuilt.accountConfirmed.value)
        assertTrue(!rebuilt.cleanupPending.value)
    }

    @Test
    fun confirmationCommitFalseDoesNotClearBindingOrLogOutAndRetrySucceeds() = runTest(dispatcher) {
        val engine = FakeSessionEngine().apply {
            authorizationState.value = AuthState.Ready
            myId = 99887766L
        }
        var pending: String? = null
        var confirmationWrites = 0
        var bound: String? = null
        val viewModel = TelegramSessionViewModel(
            TelegramSessionDependencies(
                credentials = TelegramApiCredentials(12345, "test-hash"),
                engineFactory = { engine },
                parametersProvider = TdlibParametersProvider { parameters(it) },
                accountLocalId = null,
                accountLocalIdResolver = { "candidate" },
                accountLocalIdBinder = { "candidate" },
                sessionAccountBinder = { bound = it },
                pendingAccountConfirmationReader = { pending },
                pendingAccountConfirmationWriter = { pending = it; true },
                pendingAccountConfirmationClearer = { pending = null; true },
                accountConfirmationWriter = { ++confirmationWrites > 1 },
            ),
        )
        advanceUntilIdle()
        viewModel.confirmSelectedAccount()
        advanceUntilIdle()
        assertEquals("candidate", bound)
        assertEquals("candidate", pending)
        assertTrue(viewModel.cleanupPending.value)

        viewModel.retryPendingAccountOperation()
        advanceUntilIdle()
        assertEquals(2, confirmationWrites)
        assertEquals(null, pending)
        assertTrue(viewModel.accountConfirmed.value)
        assertTrue(TelegramRequest.LogOut !in engine.requests)
    }

    @Test
    fun candidateMarkerFalseOrThrowNeverStartsOldAccountCleanupAndRetryNeverLogsOut() = runTest(dispatcher) {
        for (failure in listOf("false", "throw")) {
            val engine = FakeSessionEngine().apply {
                authorizationState.value = AuthState.Ready
                myId = 99887766L
            }
            var previous: String? = "old-account"
            var durableCandidate: String? = null
            var markerWrites = 0
            var switchCalls = 0
            var bound: String? = null
            var confirmed: String? = null
            val order = mutableListOf<String>()
            val viewModel = TelegramSessionViewModel(
                TelegramSessionDependencies(
                    credentials = TelegramApiCredentials(12345, "test-hash"),
                    engineFactory = { engine },
                    parametersProvider = TdlibParametersProvider { parameters(it) },
                    accountLocalId = null,
                    accountLocalIdResolver = { "candidate" },
                    accountLocalIdBinder = { order += "bind"; "candidate" },
                    sessionAccountBinder = { bound = it },
                    previousArchiveAccount = { previous },
                    archiveAccountSwitcher = {
                        switchCalls++
                        order += "switch"
                        previous = null
                        true
                    },
                    pendingAccountConfirmationReader = { durableCandidate },
                    pendingAccountConfirmationWriter = {
                        markerWrites++
                        if (markerWrites == 1) {
                            if (failure == "throw") error("injected marker failure") else false
                        } else {
                            order += "marker"
                            durableCandidate = it
                            true
                        }
                    },
                    pendingAccountConfirmationClearer = { durableCandidate = null; true },
                    accountConfirmationWriter = { confirmed = it; true },
                ),
            )
            advanceUntilIdle()

            viewModel.confirmSelectedAccount()
            advanceUntilIdle()
            assertEquals(0, switchCalls)
            assertEquals(null, bound)
            assertEquals(null, durableCandidate)
            assertTrue(viewModel.cleanupPending.value)
            assertTrue(TelegramRequest.LogOut !in engine.requests)

            viewModel.retryPendingAccountOperation()
            advanceUntilIdle()
            assertEquals(listOf("marker", "switch", "bind"), order)
            assertEquals(1, switchCalls)
            assertEquals("candidate", bound)
            assertEquals("candidate", confirmed)
            assertEquals(null, durableCandidate)
            assertTrue(viewModel.accountConfirmed.value)
            assertTrue(!viewModel.cleanupPending.value)
            assertTrue(TelegramRequest.LogOut !in engine.requests)
        }
    }

    @Test
    fun processRecreationResumesDurableCandidateThroughSwitchBeforeBindWithoutLogout() = runTest(dispatcher) {
        var previous: String? = "old-account"
        var durableCandidate: String? = null
        var allowSwitch = false
        val order = mutableListOf<String>()
        fun engine() = FakeSessionEngine().apply {
            authorizationState.value = AuthState.Ready
            myId = 99887766L
        }
        fun dependencies(sessionEngine: FakeSessionEngine) = TelegramSessionDependencies(
            credentials = TelegramApiCredentials(12345, "test-hash"),
            engineFactory = { sessionEngine },
            parametersProvider = TdlibParametersProvider { parameters(it) },
            accountLocalId = null,
            accountLocalIdResolver = { "candidate" },
            accountLocalIdBinder = { order += "bind"; "candidate" },
            previousArchiveAccount = { previous },
            archiveAccountSwitcher = {
                order += "switch"
                if (allowSwitch) {
                    previous = null
                    true
                } else false
            },
            pendingAccountConfirmationReader = { durableCandidate },
            pendingAccountConfirmationWriter = {
                order += "marker"
                durableCandidate = it
                true
            },
            pendingAccountConfirmationClearer = { durableCandidate = null; true },
            accountConfirmationWriter = { true },
        )

        val firstEngine = engine()
        val first = TelegramSessionViewModel(dependencies(firstEngine))
        advanceUntilIdle()
        first.confirmSelectedAccount()
        advanceUntilIdle()
        assertEquals(listOf("marker", "switch"), order)
        assertEquals("candidate", durableCandidate)
        assertTrue(first.cleanupPending.value)
        assertTrue(TelegramRequest.LogOut !in firstEngine.requests)

        allowSwitch = true
        val secondEngine = engine()
        val rebuilt = TelegramSessionViewModel(dependencies(secondEngine))
        advanceUntilIdle()
        assertTrue(rebuilt.cleanupPending.value)
        rebuilt.retryPendingAccountOperation()
        advanceUntilIdle()

        assertEquals(listOf("marker", "switch", "switch", "bind"), order)
        assertEquals(null, previous)
        assertEquals(null, durableCandidate)
        assertTrue(rebuilt.accountConfirmed.value)
        assertTrue(!rebuilt.cleanupPending.value)
        assertTrue(TelegramRequest.LogOut !in secondEngine.requests)
    }

    @Test
    fun rejectedAccountSwitchKeepsOldNamespaceAndCandidateUnconfirmed() = runTest(dispatcher) {
        val engine = FakeSessionEngine().apply {
            authorizationState.value = AuthState.Ready
            myId = 99887766L
        }
        var bindingWrites = 0
        val viewModel = TelegramSessionViewModel(
            TelegramSessionDependencies(
                credentials = TelegramApiCredentials(12345, "test-hash"),
                engineFactory = { engine },
                parametersProvider = TdlibParametersProvider { parameters(it) },
                accountLocalId = null,
                accountLocalIdResolver = { "candidate" },
                accountLocalIdBinder = { bindingWrites++; "candidate" },
                previousArchiveAccount = { "old-account" },
                archiveAccountSwitcher = { false },
                accountConfirmedChecker = { false },
            ),
        )
        advanceUntilIdle()

        viewModel.confirmSelectedAccount()
        advanceUntilIdle()

        assertEquals(0, bindingWrites)
        assertTrue(!viewModel.accountConfirmed.value)
        assertTrue(viewModel.cleanupPending.value)
    }

    @Test
    fun restartIncompleteLoginClosesAndClearsPrivateSessionWithoutRemoteLogout() = runTest(dispatcher) {
        val engine = FakeSessionEngine().apply {
            authorizationState.value = AuthState.AwaitingCode("***0000", 5, 0)
        }
        val order = mutableListOf<String>()
        val viewModel = TelegramSessionViewModel(
            TelegramSessionDependencies(
                credentials = TelegramApiCredentials(12345, "test-hash"),
                engineFactory = { engine },
                parametersProvider = TdlibParametersProvider { parameters(it) },
                accountLocalId = null,
                explicitEngineCloser = {
                    order += "close"
                    SessionEngineCloseOutcome.CLOSED
                },
                sessionDataCleaner = SessionDataCleaner { order += "clear-private" },
                accountConfirmationClearer = { order += "clear-confirmation"; true },
            ),
        )
        advanceUntilIdle()

        viewModel.restartIncompleteLogin()
        advanceUntilIdle()

        assertEquals(listOf("close", "clear-private"), order)
        assertTrue(viewModel.restartRequested.value)
        assertTrue(TelegramRequest.LogOut !in engine.requests)
    }

    @Test
    fun narrowRestartRetriesCloseAfterClosingOrLateClosedState() = runTest(dispatcher) {
        for (stateAfterTimeout in listOf(AuthState.Closing, AuthState.Closed)) {
            val engine = FakeSessionEngine().apply {
                authorizationState.value = AuthState.AwaitingCode("***0000", 5, 0)
            }
            var closeCalls = 0
            var privateClears = 0
            val viewModel = TelegramSessionViewModel(
                TelegramSessionDependencies(
                    credentials = TelegramApiCredentials(12345, "test-hash"),
                    engineFactory = { engine },
                    parametersProvider = TdlibParametersProvider { parameters(it) },
                    accountLocalId = null,
                    explicitEngineCloser = {
                        closeCalls++
                        if (closeCalls == 1) {
                            engine.authorizationState.value = stateAfterTimeout
                            SessionEngineCloseOutcome.PENDING_RETRY
                        } else {
                            SessionEngineCloseOutcome.CLOSED
                        }
                    },
                    sessionDataCleaner = SessionDataCleaner { privateClears++ },
                ),
            )
            advanceUntilIdle()

            viewModel.restartIncompleteLogin()
            advanceUntilIdle()
            assertEquals(1, closeCalls)
            assertTrue(viewModel.cleanupPending.value)

            viewModel.retryPendingAccountOperation()
            advanceUntilIdle()

            assertEquals(2, closeCalls)
            assertEquals(1, privateClears)
            assertTrue(viewModel.restartRequested.value)
        }
    }

    @Test
    fun damagedSessionRepairWithKnownAccountNeverRunsArchiveCleanup() = runTest(dispatcher) {
        val engine = FakeSessionEngine().apply { authorizationState.value = AuthState.AwaitingPhoneNumber }
        val order = mutableListOf<String>()
        val viewModel = TelegramSessionViewModel(
            TelegramSessionDependencies(
                credentials = TelegramApiCredentials(12345, "test-hash"),
                engineFactory = { engine },
                parametersProvider = TdlibParametersProvider { parameters(it) },
                accountLocalId = "existing-account",
                archiveAccountStopper = { _, _ -> order += "stop-archive"; true },
                archiveAccountFinisher = { order += "clear-archive"; true },
                explicitEngineCloser = { order += "close"; SessionEngineCloseOutcome.CLOSED },
                sessionDataCleaner = SessionDataCleaner { order += "clear-private-session" },
            ),
        )
        advanceUntilIdle()

        viewModel.clearDamagedSessionAndRestart()
        advanceUntilIdle()

        assertEquals(listOf("close", "clear-private-session"), order)
        assertTrue(viewModel.restartRequested.value)
    }

    @Test
    fun accountSwitchTailRetryClearsPendingMarkerBeforeBindingCandidate() = runTest(dispatcher) {
        val engine = FakeSessionEngine().apply {
            authorizationState.value = AuthState.Ready
            myId = 99887766L
        }
        var previous: String? = null
        var switchPending = true
        val order = mutableListOf<String>()
        val viewModel = TelegramSessionViewModel(
            TelegramSessionDependencies(
                credentials = TelegramApiCredentials(12345, "test-hash"),
                engineFactory = { engine },
                parametersProvider = TdlibParametersProvider { parameters(it) },
                accountLocalId = null,
                accountLocalIdResolver = { "candidate" },
                accountLocalIdBinder = {
                    check(!switchPending)
                    order += "bind-candidate"
                    "candidate"
                },
                previousArchiveAccount = { previous },
                pendingOperationIsAccountSwitch = { switchPending },
                pendingOperationAccount = { "old-account" },
                pendingNeedsOnlyLocalFinish = { true },
                archiveAccountFinisher = {
                    assertEquals("old-account", it)
                    order += "finish-old-transaction"
                    switchPending = false
                    previous = null
                    true
                },
                accountConfirmedChecker = { false },
            ),
        )
        advanceUntilIdle()

        viewModel.retryPendingAccountOperation()
        advanceUntilIdle()

        assertEquals(listOf("finish-old-transaction", "bind-candidate"), order)
        assertTrue(viewModel.accountConfirmed.value)
    }

    @Test
    fun injectedFactoryStartsConfiguresAndClosesEngineBeforeLocalLogoutCleanup() = runTest(dispatcher) {
        val engine = FakeSessionEngine()
        val credentials = TelegramApiCredentials(12345, "test-hash")
        var parametersCreated = 0
        var cleanedAccount: String? = null
        var released = false
        val factory = TelegramSessionViewModel.Factory(
            TelegramSessionDependencies(
                credentials = credentials,
                engineFactory = { engine },
                parametersProvider = TdlibParametersProvider {
                    parametersCreated++
                    parameters(credentials)
                },
                accountLocalId = "local-account-a",
                archiveAccountCleaner = { cleanedAccount = it; true },
                onViewModelCleared = { released = true },
            ),
        )
        val store = ViewModelStore()
        val viewModel = ViewModelProvider(store, factory)[TelegramSessionViewModel::class.java]

        dispatcher.scheduler.runCurrent()
        assertEquals(1, engine.startCalls)
        assertEquals(0, parametersCreated)
        assertTrue(engine.requests.isEmpty())

        engine.authorizationState.value = AuthState.Initializing
        advanceUntilIdle()
        assertEquals(1, parametersCreated)
        val configureRequest = engine.requests.single() as TelegramRequest.SetTdlibParameters
        assertTrue(runCatching { configureRequest.parameters.databaseEncryptionKeyCopy() }.isFailure)
        assertEquals(AuthState.AwaitingPhoneNumber, viewModel.authUiState.value.authorizationState)

        viewModel.submitPhoneNumber("+8613800000000")
        advanceUntilIdle()
        val phoneRequest = engine.requests.filterIsInstance<TelegramRequest.Authentication.SetPhoneNumber>().single()
        assertEquals("+8613800000000", phoneRequest.phoneNumber)
        assertTrue(viewModel.authUiState.value.authorizationState is AuthState.AwaitingCode)

        engine.authorizationState.value = AuthState.Ready
        advanceUntilIdle()
        viewModel.logOut()
        advanceUntilIdle()
        assertTrue(engine.requests.contains(TelegramRequest.LogOut))
        assertEquals(AuthState.LoggingOut, engine.authorizationState.value)
        assertEquals("local-account-a", cleanedAccount)

        store.clear()
        assertTrue(released)
        assertTrue(engine.closed.await(100, TimeUnit.MILLISECONDS))
    }

    @Test
    fun stopFailureBlocksTelegramLogoutAndExposesPendingState() = runTest(dispatcher) {
        val engine = FakeSessionEngine().apply { authorizationState.value = AuthState.Ready }
        val viewModel = TelegramSessionViewModel(
            TelegramSessionDependencies(
                credentials = TelegramApiCredentials(12345, "test-hash"),
                engineFactory = { engine },
                parametersProvider = TdlibParametersProvider { parameters(it) },
                archiveAccountStopper = { _, _ -> false },
            ),
        )
        advanceUntilIdle()

        viewModel.logOut()
        advanceUntilIdle()

        assertTrue(viewModel.cleanupPending.value)
        assertTrue(TelegramRequest.LogOut !in engine.requests)
    }

    @Test
    fun clearLocalStopsAndClosesWithoutRemoteLogout() = runTest(dispatcher) {
        val engine = FakeSessionEngine().apply { authorizationState.value = AuthState.Ready }
        val order = mutableListOf<String>()
        val viewModel = TelegramSessionViewModel(
            TelegramSessionDependencies(
                credentials = TelegramApiCredentials(12345, "test-hash"),
                engineFactory = { engine },
                parametersProvider = TdlibParametersProvider { parameters(it) },
                archiveAccountStopper = { _, remote -> order += "stop:$remote"; true },
                explicitEngineCloser = {
                    order += "close"; it.close(); SessionEngineCloseOutcome.CLOSED
                },
                archiveAccountFinisher = { order += "clear"; true },
            ),
        )
        advanceUntilIdle()

        viewModel.clearLocalDataOnly()
        advanceUntilIdle()

        assertEquals(listOf("stop:false", "close", "clear"), order)
        assertTrue(TelegramRequest.LogOut !in engine.requests)
        assertTrue(viewModel.restartRequested.value)
    }

    @Test
    fun closePendingStopsDestructiveTailAndLeavesOperationRecoverable() = runTest(dispatcher) {
        val engine = FakeSessionEngine().apply { authorizationState.value = AuthState.Ready }
        var finished = 0
        val viewModel = TelegramSessionViewModel(
            TelegramSessionDependencies(
                credentials = TelegramApiCredentials(12345, "test-hash"),
                engineFactory = { engine },
                parametersProvider = TdlibParametersProvider { parameters(it) },
                archiveAccountStopper = { _, _ -> true },
                explicitEngineCloser = { SessionEngineCloseOutcome.PENDING_RETRY },
                archiveAccountFinisher = { finished++; true },
            ),
        )
        advanceUntilIdle()

        viewModel.clearLocalDataOnly()
        advanceUntilIdle()

        assertEquals(0, finished)
        assertTrue(viewModel.cleanupPending.value)
        assertTrue(!viewModel.restartRequested.value)
    }

    @Test
    fun logoutWaitsForRemoteCloseThenClosesRuntimeBeforeLocalClear() = runTest(dispatcher) {
        val engine = FakeSessionEngine().apply { authorizationState.value = AuthState.Ready }
        val order = mutableListOf<String>()
        val viewModel = TelegramSessionViewModel(
            TelegramSessionDependencies(
                credentials = TelegramApiCredentials(12345, "test-hash"),
                engineFactory = { engine },
                parametersProvider = TdlibParametersProvider { parameters(it) },
                archiveAccountStopper = { _, remote -> order += "stop:$remote"; true },
                awaitRemoteClosed = { order += "remote-closed" },
                explicitEngineCloser = {
                    order += "close"; it.close(); SessionEngineCloseOutcome.CLOSED
                },
                remoteClosedMarker = { order += "mark"; true },
                archiveAccountFinisher = { order += "clear"; true },
            ),
        )
        advanceUntilIdle()

        viewModel.logOut()
        advanceUntilIdle()

        assertTrue(TelegramRequest.LogOut in engine.requests)
        assertEquals(listOf("stop:true", "remote-closed", "mark", "close", "clear"), order)
    }

    private fun parameters(credentials: TelegramApiCredentials) = TdlibParameters(
        credentials = credentials,
        databaseDirectory = "/private/database",
        filesDirectory = "/private/files",
        databaseEncryptionKey = ByteArray(32) { it.toByte() },
        systemLanguageCode = "zh-CN",
        deviceModel = "test",
        systemVersion = "test",
        applicationVersion = "test",
    )

    private class FakeSessionEngine : TelegramEngine {
        override val engineName = "fake"
        override val lifecycleState = MutableStateFlow<EngineLifecycleState>(EngineLifecycleState.New)
        override val authorizationState = MutableStateFlow<AuthState>(AuthState.Starting)
        override val updates = MutableSharedFlow<TelegramUpdate>()
        val requests = mutableListOf<TelegramRequest>()
        val closed = CountDownLatch(1)
        var startCalls = 0
        var myId: Long? = null

        override suspend fun start() {
            startCalls++
            lifecycleState.value = EngineLifecycleState.Running
        }

        override suspend fun execute(request: TelegramRequest): TelegramResult {
            requests += request
            when (request) {
                is TelegramRequest.SetTdlibParameters -> authorizationState.value = AuthState.AwaitingPhoneNumber
                is TelegramRequest.Authentication.SetPhoneNumber -> {
                    authorizationState.value = AuthState.AwaitingCode("+86******0000", 5, 0)
                }
                TelegramRequest.LogOut -> authorizationState.value = AuthState.LoggingOut
                else -> Unit
            }
            return if (request is TelegramRequest.GetOption && request.name == "my_id" && myId != null) {
                TelegramResult.Option("my_id", TelegramValue.Number(myId!!))
            } else if (request is ArchiveRequest.GetUser && myId == request.userId) {
                ArchiveUserIdentityResult(
                    SenderRef.User(request.userId), SenderIdentityState.ACTIVE,
                    "测试账号", "test_user", null, "***7766",
                )
            } else {
                TelegramResult.Ok
            }
        }

        override suspend fun close() {
            lifecycleState.value = EngineLifecycleState.Closed
            closed.countDown()
        }
    }
}
