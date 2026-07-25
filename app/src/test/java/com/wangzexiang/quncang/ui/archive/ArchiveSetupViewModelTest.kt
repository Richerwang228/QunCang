package com.wangzexiang.quncang.ui.archive

import android.net.Uri
import android.net.TestUri
import com.wangzexiang.quncang.jobs.MessageScanSummary
import com.wangzexiang.quncang.jobs.db.entity.ExportJobEntity
import com.wangzexiang.quncang.jobs.model.JobState
import com.wangzexiang.quncang.jobs.model.NetworkPolicy
import com.wangzexiang.quncang.jobs.security.EncryptedValue
import com.wangzexiang.quncang.storage.ByteCount
import com.wangzexiang.quncang.storage.OutputMode
import com.wangzexiang.quncang.storage.SpaceReadiness
import com.wangzexiang.quncang.storage.SpaceReadinessStatus
import com.wangzexiang.quncang.storage.VolumeRelationship
import com.wangzexiang.quncang.telegram.api.ChatKind
import com.wangzexiang.quncang.telegram.api.ChatListKind
import com.wangzexiang.quncang.telegram.api.ChatPosition
import com.wangzexiang.quncang.telegram.api.ChatSearchResult
import com.wangzexiang.quncang.telegram.api.ChatSummary
import com.wangzexiang.quncang.telegram.api.CurrentMember
import com.wangzexiang.quncang.telegram.api.CurrentMemberDirectory
import com.wangzexiang.quncang.telegram.api.HistoricalSenderScanRequest
import com.wangzexiang.quncang.telegram.api.MemberCoverage
import com.wangzexiang.quncang.telegram.api.MemberCoverageReason
import com.wangzexiang.quncang.telegram.api.MemberStatus
import com.wangzexiang.quncang.telegram.api.SenderIdentityKind
import com.wangzexiang.quncang.telegram.api.SenderIdentitySnapshot
import com.wangzexiang.quncang.telegram.api.SenderIdentityState
import com.wangzexiang.quncang.telegram.api.SenderRef
import com.wangzexiang.quncang.telegram.api.SenderScanPage
import com.wangzexiang.quncang.telegram.api.TelegramChatService
import com.wangzexiang.quncang.telegram.api.MessageContentKind
import com.wangzexiang.quncang.settings.ArchiveDownloadPreferences
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.async
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.setMain
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import java.time.Clock
import java.time.Instant
import java.time.ZoneId

@OptIn(ExperimentalCoroutinesApi::class)
class ArchiveSetupViewModelTest {
    private val dispatcher = StandardTestDispatcher()

    @Before fun setUp() = Dispatchers.setMain(dispatcher)
    @After fun tearDown() = Dispatchers.resetMain()

    @Test
    fun firstArchiveDefaultsToRecentThirtyDays() {
        assertEquals(ArchiveDateRange.LAST_30_DAYS, ArchiveSetupState().dateRange)
    }

    @Test
    fun setupOwnershipExcludesReadyAndExportRuntimeStates() {
        fun row(state: JobState, resumeFrom: JobState? = null) = ExportJobEntity(
            jobId = "ownership-${state.name}-${resumeFrom?.name ?: "none"}",
            accountLocalId = "account-a",
            chatId = 1,
            includedTypeFlags = 1,
            encryptedTargetTreeUri = EncryptedValue.fromCiphertext(byteArrayOf(1)),
            state = state,
            resumeFromState = resumeFrom,
            createdAtEpochMillis = 1,
            updatedAtEpochMillis = 1,
        )

        assertTrue(isSetupManagedJob(row(JobState.SCANNING)))
        assertTrue(isSetupManagedJob(row(JobState.INTERRUPTED, JobState.PROBING)))
        assertFalse(isSetupManagedJob(row(JobState.READY)))
        assertFalse(isSetupManagedJob(row(JobState.DOWNLOADING)))
        assertFalse(isSetupManagedJob(row(JobState.INTERRUPTED, JobState.DOWNLOADING)))
    }

    @Test
    fun dateBoundsUseInjectedDeviceCivilDayAcrossUtcOffset() {
        val zone = ZoneId.of("Asia/Shanghai")
        val clock = Clock.fixed(Instant.parse("2026-07-16T16:30:00Z"), zone)
        val (start, end) = ArchiveDateBounds.compute(
            ArchiveSetupState(
                dateRange = ArchiveDateRange.CUSTOM,
                customStartDate = "2026-07-17",
                customEndDate = "2026-07-17",
            ),
            zone,
            clock,
        )

        assertEquals(Instant.parse("2026-07-16T16:00:00Z").epochSecond.toInt(), start)
        assertEquals(Instant.parse("2026-07-17T15:59:59Z").epochSecond.toInt(), end)
    }

    @Test
    fun relativeDateBoundsUseInjectedLocalToday() {
        val zone = ZoneId.of("America/Los_Angeles")
        val clock = Clock.fixed(Instant.parse("2026-01-01T07:30:00Z"), zone)
        val (start, end) = ArchiveDateBounds.compute(
            ArchiveSetupState(dateRange = ArchiveDateRange.LAST_30_DAYS), zone, clock,
        )

        assertEquals(Instant.parse("2025-12-02T08:00:00Z").epochSecond.toInt(), start)
        assertEquals(Instant.parse("2026-01-01T07:59:59Z").epochSecond.toInt(), end)
    }

    @Test
    fun noviceDateShortcutsUseInclusiveLocalDayBounds() {
        val zone = ZoneId.of("UTC")
        val clock = Clock.fixed(Instant.parse("2026-07-18T12:00:00Z"), zone)

        assertEquals(
            Instant.parse("2026-07-12T00:00:00Z").epochSecond.toInt() to
                Instant.parse("2026-07-18T23:59:59Z").epochSecond.toInt(),
            ArchiveDateBounds.compute(
                ArchiveSetupState(dateRange = ArchiveDateRange.LAST_7_DAYS), zone, clock,
            ),
        )
        assertEquals(
            Instant.parse("2026-07-01T00:00:00Z").epochSecond.toInt() to
                Instant.parse("2026-07-18T23:59:59Z").epochSecond.toInt(),
            ArchiveDateBounds.compute(
                ArchiveSetupState(dateRange = ArchiveDateRange.THIS_MONTH), zone, clock,
            ),
        )
    }

    @Test
    fun accountScopeUsesCompleteIdWithoutExposingIt() {
        val accountA = "same-prefix-account-A-sensitive"
        val accountB = "same-prefix-account-B-sensitive"
        val keyA = accountScopedViewModelKey(accountA)
        val keyB = accountScopedViewModelKey(accountB)

        assertFalse(keyA == keyB)
        assertFalse(keyA.contains(accountA))
        assertFalse(keyB.contains(accountB))
        assertEquals(64, keyA.length)
    }

    @Test
    fun currentMemberSearchDebouncesAndUsesLatestGeneration() = runTest(dispatcher) {
        val service = FakeChatService()
        val viewModel = ArchiveSetupViewModel(service, FakeCheckpointStore(), "account-a")
        viewModel.requestChat(chat(1, "一群"))
        viewModel.confirmChat()
        advanceUntilIdle()
        service.memberQueries.clear()

        viewModel.updateMemberQuery("旧")
        advanceTimeBy(299)
        runCurrent()
        assertTrue(service.memberQueries.isEmpty())
        viewModel.updateMemberQuery("新")
        advanceTimeBy(300)
        runCurrent()
        advanceUntilIdle()

        assertEquals(listOf("新"), service.memberQueries)
        assertEquals(service.latestSender, viewModel.state.value.currentDirectory?.members?.single()?.sender)
    }

    @Test
    fun currentMemberLoadingEmptyAndFailureAreDistinctStates() = runTest(dispatcher) {
        val gate = CompletableDeferred<Unit>()
        val service = FakeChatService().apply {
            memberGate = gate
            memberResults = emptyList()
        }
        val viewModel = ArchiveSetupViewModel(service, FakeCheckpointStore(), "account-a")
        viewModel.requestChat(chat(2, "空成员群"))
        viewModel.confirmChat()
        runCurrent()

        assertTrue(viewModel.state.value.loadingMembers)
        assertNull(viewModel.state.value.currentDirectory)
        gate.complete(Unit)
        advanceUntilIdle()
        assertFalse(viewModel.state.value.loadingMembers)
        assertEquals(emptyList<CurrentMember>(), viewModel.state.value.currentDirectory?.members)
        assertFalse(viewModel.state.value.memberLoadFailed)

        service.memberSearchFails = true
        viewModel.updateMemberQuery("不存在")
        advanceTimeBy(300)
        advanceUntilIdle()
        assertFalse(viewModel.state.value.loadingMembers)
        assertTrue(viewModel.state.value.memberLoadFailed)
        assertTrue(viewModel.state.value.messageIsError)
    }

    @Test
    fun chatLoadFailureIsMarkedAsAnErrorButStopNoticeIsNot() = runTest(dispatcher) {
        val service = FakeChatService().apply { loadMoreFails = true }
        val viewModel = ArchiveSetupViewModel(service, FakeCheckpointStore(), "account-a")
        advanceUntilIdle()
        assertTrue(viewModel.state.value.messageIsError)

        service.loadMoreFails = false
        viewModel.requestChat(chat(7, "历史群"))
        viewModel.confirmChat()
        advanceUntilIdle()
        viewModel.startOrResumeHistoryScan()
        runCurrent()
        viewModel.stopHistoryScan()
        advanceUntilIdle()
        assertFalse(viewModel.state.value.messageIsError)
    }

    @Test
    fun stoppedHistoricalScanPersistsAndResumesOpaqueCursorAndSenderSet() = runTest(dispatcher) {
        val service = FakeChatService()
        val store = FakeCheckpointStore()
        val viewModel = ArchiveSetupViewModel(service, store, "account-a")
        viewModel.requestChat(chat(7, "历史群"))
        viewModel.confirmChat()
        advanceUntilIdle()

        viewModel.startOrResumeHistoryScan()
        runCurrent()
        assertEquals(25, viewModel.state.value.scannedRawMessages)
        assertEquals(1, viewModel.state.value.historySenders.size)
        assertEquals(9876L, store.saved?.cursor)
        viewModel.stopHistoryScan()
        runCurrent()
        assertFalse(viewModel.state.value.scanningHistory)

        viewModel.startOrResumeHistoryScan()
        runCurrent()
        assertEquals(9876L, service.scanRequests.last().fromMessageId)
        assertEquals(store.saved?.senders, service.scanRequests.last().existingSenders)
    }

    @Test
    fun changingChatCancelsOldScanAndClearsSenderSelectionAndIdentity() = runTest(dispatcher) {
        val service = FakeChatService()
        val viewModel = ArchiveSetupViewModel(service, FakeCheckpointStore(), "account-a")
        viewModel.requestChat(chat(1, "旧群"))
        viewModel.confirmChat()
        advanceUntilIdle()
        viewModel.selectSender(service.latestSender)
        viewModel.startOrResumeHistoryScan()
        runCurrent()
        assertTrue(viewModel.state.value.identities.isNotEmpty())

        viewModel.requestChat(chat(2, "新群"))
        viewModel.confirmChat()
        runCurrent()

        assertEquals("新群", viewModel.state.value.selectedChat?.title)
        assertNull(viewModel.state.value.selectedSender)
        assertTrue(viewModel.state.value.historySenders.isEmpty())
        assertFalse(viewModel.state.value.scanningHistory)
    }

    @Test
    fun changingSenderDirectoryClearsPreviouslySelectedInvisibleSender() = runTest(dispatcher) {
        val service = FakeChatService()
        val viewModel = ArchiveSetupViewModel(service, FakeCheckpointStore(), "account-a")
        viewModel.requestChat(chat(4, "切换成员群"))
        viewModel.confirmChat()
        advanceUntilIdle()
        viewModel.selectSender(service.latestSender)
        assertEquals(service.latestSender, viewModel.state.value.selectedSender)

        viewModel.selectSenderSource(SenderSource.HISTORY)
        advanceUntilIdle()

        assertEquals(SenderSource.HISTORY, viewModel.state.value.senderSource)
        assertNull(viewModel.state.value.selectedSender)
    }

    @Test
    fun chatChangeSerializesBehindInFlightCheckpointAndOldPageCannotRepopulateUi() = runTest(dispatcher) {
        val service = FakeChatService()
        val store = BlockingWriteStore()
        val viewModel = ArchiveSetupViewModel(service, store, "account-a")
        viewModel.requestChat(chat(11, "旧群"))
        viewModel.confirmChat()
        advanceUntilIdle()
        viewModel.startOrResumeHistoryScan()
        runCurrent()
        assertTrue(store.writeStarted.isCompleted)

        viewModel.clearSelectedChat()
        runCurrent()
        assertEquals("旧群", viewModel.state.value.selectedChat?.title)
        store.allowWrite.complete(Unit)
        advanceUntilIdle()

        assertNull(viewModel.state.value.selectedChat)
        assertTrue(viewModel.state.value.historySenders.isEmpty())
        assertEquals(0L, viewModel.state.value.scannedRawMessages)
    }

    @Test
    fun failedIdentityIsExplicitAndRetryResolvesIt() = runTest(dispatcher) {
        val service = FakeChatService().apply { resolveFailuresRemaining = 1 }
        val viewModel = ArchiveSetupViewModel(service, FakeCheckpointStore(), "account-a")
        viewModel.requestChat(chat(3, "群"))
        viewModel.confirmChat()
        advanceUntilIdle()
        assertTrue(service.latestSender in viewModel.state.value.failedIdentities)

        viewModel.retryIdentity(service.latestSender)
        advanceUntilIdle()
        assertFalse(service.latestSender in viewModel.state.value.failedIdentities)
        assertEquals("测试成员", viewModel.state.value.identities[service.latestSender]?.displayName)
    }

    @Test
    fun selectedSenderUnlocksRangeAndAtLeastOneContentKindIsRequired() = runTest(dispatcher) {
        val service = FakeChatService()
        val viewModel = ArchiveSetupViewModel(service, FakeCheckpointStore(), "account-a")
        viewModel.requestChat(chat(9, "范围群"))
        viewModel.confirmChat()
        advanceUntilIdle()

        assertEquals(ArchiveSetupStep.SENDERS, viewModel.state.value.step)
        viewModel.openRangeSetup()
        assertEquals(ArchiveSetupStep.SENDERS, viewModel.state.value.step)
        viewModel.selectSender(service.latestSender)
        viewModel.openRangeSetup()
        assertEquals(ArchiveSetupStep.RANGE, viewModel.state.value.step)

        MessageContentKind.entries.forEach { viewModel.toggleContentKind(it, false) }
        viewModel.startMessageScan()
        assertEquals("请至少选择一种要保存的内容", viewModel.state.value.message)
        assertTrue(viewModel.state.value.messageIsError)
        assertFalse(viewModel.state.value.scanningMessages)
    }

    @Test
    fun logoutMidScanWaitsForInFlightWriteThenPermanentlyBlocksNewWrites() = runTest(dispatcher) {
        val service = FakeChatService()
        val store = BlockingWriteStore()
        val viewModel = ArchiveSetupViewModel(service, store, "account-a")
        viewModel.requestChat(chat(12, "群"))
        viewModel.confirmChat()
        advanceUntilIdle()
        viewModel.startOrResumeHistoryScan()
        runCurrent()
        assertTrue(store.writeStarted.isCompleted)

        val shutdown = async { viewModel.shutdownAccount("account-a") }
        runCurrent()
        assertFalse(shutdown.isCompleted)
        store.allowWrite.complete(Unit)
        advanceUntilIdle()
        assertTrue(shutdown.await() is CheckpointResult.Success)
        val scansAtShutdown = service.scanRequests.size

        viewModel.startOrResumeHistoryScan()
        advanceUntilIdle()
        assertEquals(scansAtShutdown, service.scanRequests.size)
        assertTrue(viewModel.isAccountShutdown())
    }

    @Test
    fun shutdownClearsEveryAccountSelectionConfigurationAndTaskField() = runTest(dispatcher) {
        val service = FakeChatService()
        val coordinator = FakeSetupCoordinator()
        val viewModel = ArchiveSetupViewModel(
            service, FakeCheckpointStore(), "account-a", scanCoordinator = coordinator,
        )
        val selected = chat(91, "sensitive chat")
        advanceUntilIdle()
        service.mainChats.value = listOf(selected)
        viewModel.requestChat(selected)
        viewModel.confirmChat()
        advanceUntilIdle()
        viewModel.selectSender(service.latestSender)
        viewModel.openRangeSetup()
        viewModel.selectDateRange(ArchiveDateRange.CUSTOM)
        viewModel.updateCustomStartDate("2026-01-02")
        viewModel.updateCustomEndDate("2026-02-03")
        viewModel.selectOutputMode(OutputMode.FOLDER_AND_ZIP)
        viewModel.toggleContentKind(MessageContentKind.TEXT, false)
        viewModel.setTargetTreeUri(TestUri("content://private.authority/tree/sensitive"))
        viewModel.startMessageScan()
        advanceUntilIdle()
        viewModel.requestChat(chat(92, "pending sensitive chat"))
        viewModel.prepareExport()
        advanceUntilIdle()
        assertEquals("job-ready", viewModel.state.value.startedJobId)

        assertTrue(viewModel.shutdownAccount("account-a") is CheckpointResult.Success)
        val state = viewModel.state.value
        assertEquals(ArchiveSetupStep.CHATS, state.step)
        assertNull(state.pendingChat)
        assertNull(state.selectedChat)
        assertTrue(state.visibleChats.isEmpty())
        assertTrue(state.historySenders.isEmpty())
        assertTrue(state.identities.isEmpty())
        assertNull(state.currentDirectory)
        assertNull(state.selectedSender)
        assertEquals(ArchiveDateRange.LAST_30_DAYS, state.dateRange)
        assertEquals("", state.customStartDate)
        assertEquals("", state.customEndDate)
        assertEquals(MessageContentKind.entries.toSet(), state.includedKinds)
        assertEquals(OutputMode.FOLDER_ONLY, state.outputMode)
        assertNull(state.targetTreeUri)
        assertNull(state.scanResult)
        assertNull(state.restoredTask)
        assertNull(state.startedJobId)
        assertFalse(state.scanningHistory)
        assertFalse(state.scanningMessages)
        assertFalse(state.preparingExport)
        assertFalse(state.readyForExport)
        assertFalse(state.notificationProgressLimited)

        viewModel.requestChat(chat(95, "must stay absent"))
        viewModel.updateChatQuery("must stay absent")
        viewModel.selectOutputMode(OutputMode.FOLDER_AND_ZIP)
        assertNull(viewModel.state.value.pendingChat)
        assertEquals("", viewModel.state.value.chatQuery)
        assertEquals(OutputMode.FOLDER_ONLY, viewModel.state.value.outputMode)
    }

    @Test
    fun queuedMessageScanCannotStartAfterShutdownCompletes() = runTest(dispatcher) {
        val service = FakeChatService()
        val coordinator = FakeSetupCoordinator()
        val viewModel = ArchiveSetupViewModel(
            service, FakeCheckpointStore(), "account-a", scanCoordinator = coordinator,
        )
        val selected = chat(96, "must never be scanned after shutdown")
        advanceUntilIdle()
        service.mainChats.value = listOf(selected)
        viewModel.requestChat(selected)
        viewModel.confirmChat()
        advanceUntilIdle()
        viewModel.selectSender(service.latestSender)
        viewModel.openRangeSetup()
        viewModel.setTargetTreeUri(TestUri("content://private.authority/tree/queued-scan"))

        // startMessageScan mutates the busy flag synchronously but its scanMutex owner is still queued.
        viewModel.startMessageScan()
        assertTrue(viewModel.state.value.scanningMessages)
        assertTrue(viewModel.shutdownAccount("account-a") is CheckpointResult.Success)
        advanceUntilIdle()

        assertNull(coordinator.lastRequest)
        assertNull(viewModel.state.value.selectedChat)
        assertNull(viewModel.state.value.targetTreeUri)
        assertFalse(viewModel.state.value.scanningMessages)
    }

    @Test
    fun queuedConfigurationTransformCannotRefillStateAfterShutdown() = runTest(dispatcher) {
        val service = FakeChatService()
        val coordinator = FakeSetupCoordinator()
        val viewModel = ArchiveSetupViewModel(
            service, FakeCheckpointStore(), "account-a", scanCoordinator = coordinator,
        )
        advanceUntilIdle()
        configureReadyScan(viewModel, service, chat(97, "sensitive queued configuration"))
        advanceUntilIdle()

        // An active setup task makes updateConfiguration queue behind scanMutex.
        viewModel.setTargetTreeUri(TestUri("content://private.authority/tree/must-not-refill"))
        assertTrue(viewModel.shutdownAccount("account-a") is CheckpointResult.Success)
        advanceUntilIdle()

        assertNull(viewModel.state.value.targetTreeUri)
        assertNull(viewModel.state.value.selectedChat)
        assertTrue(viewModel.isAccountShutdown())
    }

    @Test
    fun rapidConfigurationChangesPreserveEveryLatestUserIntent() = runTest(dispatcher) {
        val service = FakeChatService()
        val coordinator = FakeSetupCoordinator()
        val viewModel = ArchiveSetupViewModel(
            service, FakeCheckpointStore(), "account-a", scanCoordinator = coordinator,
        )
        advanceUntilIdle()
        configureReadyScan(viewModel, service, chat(98, "rapid changes"))
        advanceUntilIdle()

        viewModel.updateCustomStartDate("2026-07-01")
        viewModel.updateCustomEndDate("2026-07-19")
        advanceUntilIdle()

        assertEquals("2026-07-01", viewModel.state.value.customStartDate)
        assertEquals("2026-07-19", viewModel.state.value.customEndDate)
        assertNull(viewModel.state.value.scanResult)
        assertEquals(1, coordinator.cancelledTasks.count { it?.jobId == "job-ready" })
    }

    @Test
    fun continueRestoredScanningTaskActuallyResumesAndShowsCompletedSummary() = runTest(dispatcher) {
        val service = FakeChatService()
        val task = RestoredArchiveTask(
            "job-resume", JobState.INTERRUPTED, JobState.SCANNING, 2, 4,
        )
        val coordinator = FakeSetupCoordinator().apply {
            latestTask = task
            resumedSetup = setupFor(task)
        }
        val viewModel = ArchiveSetupViewModel(
            service, FakeCheckpointStore(), "account-a", scanCoordinator = coordinator,
        )
        advanceUntilIdle()
        assertEquals("job-resume", viewModel.state.value.restoredTask?.jobId)

        viewModel.continueRestoredTask()
        advanceUntilIdle()

        assertEquals(1, coordinator.resumeCalls)
        assertEquals(ArchiveSetupStep.SUMMARY, viewModel.state.value.step)
        assertEquals("job-resume", viewModel.state.value.scanResult?.jobId)
        assertTrue(viewModel.state.value.restoredSummary)
        assertFalse(viewModel.state.value.scanningMessages)
    }

    @Test
    fun preparingExportBlocksViewModelBackUntilDurableHandoffFinishes() = runTest(dispatcher) {
        val service = FakeChatService()
        val coordinator = FakeSetupCoordinator().apply { markReadyGate = CompletableDeferred() }
        val viewModel = ArchiveSetupViewModel(
            service, FakeCheckpointStore(), "account-a", scanCoordinator = coordinator,
        )
        advanceUntilIdle()
        configureReadyScan(viewModel, service, chat(93, "busy chat"))
        advanceUntilIdle()

        viewModel.prepareExport()
        runCurrent()
        assertTrue(viewModel.state.value.preparingExport)
        viewModel.backFromRange()
        assertEquals(ArchiveSetupStep.SUMMARY, viewModel.state.value.step)
        viewModel.notifyBusyBackBlocked()
        assertTrue(viewModel.state.value.message.orEmpty().contains("暂时不能返回"))

        coordinator.markReadyGate?.complete(Unit)
        advanceUntilIdle()
        assertFalse(viewModel.state.value.preparingExport)
    }

    @Test
    fun failedTaskCancellationStillRemovesSensitiveUiState() = runTest(dispatcher) {
        val service = FakeChatService()
        val coordinator = FakeSetupCoordinator().apply { cancelAccepted = false }
        val viewModel = ArchiveSetupViewModel(
            service, FakeCheckpointStore(), "account-a", scanCoordinator = coordinator,
        )
        advanceUntilIdle()
        configureReadyScan(viewModel, service, chat(94, "must disappear"))
        advanceUntilIdle()

        assertTrue(viewModel.shutdownAccount("account-a") is CheckpointResult.Failure)
        assertNull(viewModel.state.value.selectedChat)
        assertNull(viewModel.state.value.targetTreeUri)
        assertTrue(viewModel.state.value.visibleChats.isEmpty())
        assertNull(viewModel.state.value.restoredTask)
    }

    @Test
    fun scheduledArchiveDetachesFromSetupAndNotificationDenialDoesNotBlockStart() = runTest(dispatcher) {
        val service = FakeChatService()
        val coordinator = FakeSetupCoordinator()
        val viewModel = ArchiveSetupViewModel(
            service,
            FakeCheckpointStore(),
            "account-a",
            scanCoordinator = coordinator,
        )
        advanceUntilIdle()
        configureReadyScan(viewModel, service, chat(21, "归档群"))
        advanceUntilIdle()

        viewModel.prepareExport(notificationPermissionGranted = false)
        advanceUntilIdle()

        assertEquals("job-ready", viewModel.state.value.startedJobId)
        assertTrue(viewModel.state.value.readyForExport)
        assertTrue(viewModel.state.value.notificationProgressLimited)
        assertTrue(viewModel.state.value.message.orEmpty().contains("任务已经开始"))
        assertTrue(viewModel.state.value.message.orEmpty().contains("通知栏可能不显示进度"))
        assertEquals(1, coordinator.scheduleCalls)

        // Editing the next setup after the background hand-off must not cancel this job.
        viewModel.updateCustomStartDate("2026-07-01")
        advanceUntilIdle()
        assertTrue(coordinator.cancelledTasks.none { it?.jobId == "job-ready" })

        viewModel.consumeStartedJob()
        assertNull(viewModel.state.value.startedJobId)
    }

    @Test
    fun deferredSchedulerStillReleasesSetupOwnershipAndNavigatesToSavedTask() = runTest(dispatcher) {
        val service = FakeChatService()
        val coordinator = FakeSetupCoordinator().apply { scheduleAccepted = false }
        val viewModel = ArchiveSetupViewModel(
            service,
            FakeCheckpointStore(),
            "account-a",
            scanCoordinator = coordinator,
        )
        advanceUntilIdle()
        configureReadyScan(viewModel, service, chat(23, "稍后启动群"))
        advanceUntilIdle()

        viewModel.prepareExport()
        advanceUntilIdle()

        assertEquals("job-ready", viewModel.state.value.startedJobId)
        assertTrue(viewModel.state.value.readyForExport)
        assertTrue(viewModel.state.value.message.orEmpty().contains("已安排自动恢复"))
        viewModel.updateCustomStartDate("2026-07-02")
        advanceUntilIdle()
        assertTrue(coordinator.cancelledTasks.none { it?.jobId == "job-ready" })
    }

    @Test
    fun protectedChatNeedsNoGlobalCapabilityEvidenceToScanAndPrepare() = runTest(dispatcher) {
        val service = FakeChatService()
        val coordinator = FakeSetupCoordinator()
        val viewModel = ArchiveSetupViewModel(
            service,
            FakeCheckpointStore(),
            "account-a",
            scanCoordinator = coordinator,
        )
        advanceUntilIdle()
        configureReadyScan(viewModel, service, chat(22, "受保护群", protected = true))
        advanceUntilIdle()

        assertTrue(coordinator.lastRequest?.protectedContent == true)
        assertEquals(ArchiveSetupStep.SUMMARY, viewModel.state.value.step)

        viewModel.prepareExport()
        advanceUntilIdle()
        assertEquals("job-ready", viewModel.state.value.startedJobId)
        assertEquals(1, coordinator.scheduleCalls)
    }

    @Test
    fun newBatchSnapshotsCurrentDownloadConditionsIntoItsRequest() = runTest(dispatcher) {
        val service = FakeChatService()
        val coordinator = FakeSetupCoordinator()
        var preferences = ArchiveDownloadPreferences(NetworkPolicy.ANY, requiresCharging = false)
        val viewModel = ArchiveSetupViewModel(
            service,
            FakeCheckpointStore(),
            "account-a",
            scanCoordinator = coordinator,
            downloadPreferences = { preferences },
        )
        advanceUntilIdle()
        configureReadyScan(viewModel, service, chat(23, "策略快照群"))
        // A later settings change must not alter the already-created request.
        preferences = ArchiveDownloadPreferences(NetworkPolicy.UNMETERED, requiresCharging = true)
        advanceUntilIdle()

        assertEquals(NetworkPolicy.ANY, coordinator.lastRequest?.networkPolicy)
        assertFalse(requireNotNull(coordinator.lastRequest).requiresCharging)
    }

    @Test
    fun oneTapIncrementalUpdateRestoresConfigurationAndStartsNewContentLookup() = runTest(dispatcher) {
        val service = FakeChatService().apply { mainChats.value = listOf(chat(81, "增量群")) }
        val coordinator = FakeSetupCoordinator().apply {
            incremental = IncrementalArchivePreset(
                seriesId = "series-81", chatId = 81, chatTitle = "增量群",
                sender = SenderRef.User(123456), minDateInclusive = null, maxDateInclusive = null,
                contentKinds = setOf(MessageContentKind.PHOTO), outputMode = OutputMode.FOLDER_ONLY,
                targetTreeUri = TestUri("content://provider/tree/incremental"), targetPermissionValid = true,
                networkPolicy = NetworkPolicy.ANY, requiresCharging = false,
            )
        }
        val model = ArchiveSetupViewModel(service, FakeCheckpointStore(), "account-a", coordinator)
        advanceUntilIdle()

        model.prepareIncrementalUpdate("job-81")
        advanceUntilIdle()

        val request = requireNotNull(coordinator.lastRequest)
        assertEquals(81, request.chatId)
        assertEquals(setOf(MessageContentKind.PHOTO), request.contentKinds)
        assertTrue(request.keepSavingNewContent)
        assertEquals(NetworkPolicy.ANY, request.networkPolicy)
        assertFalse(request.requiresCharging)
        assertEquals(ArchiveSetupStep.SUMMARY, model.state.value.step)
    }

    @Test
    fun incrementalUpdateWithExpiredFolderPermissionOnlyRequestsFolderAgain() = runTest(dispatcher) {
        val service = FakeChatService().apply { mainChats.value = listOf(chat(82, "旧目标群")) }
        val coordinator = FakeSetupCoordinator().apply {
            incremental = IncrementalArchivePreset(
                seriesId = "series-82", chatId = 82, chatTitle = "旧目标群",
                sender = SenderRef.User(123456), minDateInclusive = null, maxDateInclusive = null,
                contentKinds = setOf(MessageContentKind.VIDEO), outputMode = OutputMode.FOLDER_ONLY,
                targetTreeUri = TestUri("content://provider/tree/expired"), targetPermissionValid = false,
                networkPolicy = NetworkPolicy.UNMETERED, requiresCharging = true,
            )
        }
        val model = ArchiveSetupViewModel(service, FakeCheckpointStore(), "account-a", coordinator)
        advanceUntilIdle()

        model.prepareIncrementalUpdate("job-82")
        advanceUntilIdle()

        assertEquals(ArchiveSetupStep.RANGE, model.state.value.step)
        assertNull(model.state.value.targetTreeUri)
        assertNull(coordinator.lastRequest)
        assertTrue(model.state.value.message.orEmpty().contains("重新选择文件夹"))
    }

    @Test
    fun deferredPresetAIsCancelledAndCanNeverOverwritePresetB() = runTest(dispatcher) {
        val service = FakeChatService().apply {
            mainChats.value = listOf(chat(91, "A群"), chat(92, "B群"))
        }
        val coordinator = FakeSetupCoordinator()
        val gateA = CompletableDeferred<IncrementalArchivePreset?>()
        coordinator.incrementalGates["job-a"] = gateA
        coordinator.incrementalByJob["job-b"] = incrementalPreset(
            seriesId = "series-b", chatId = 92, target = "content://provider/tree/b",
            targetPermissionValid = false,
        )
        val model = ArchiveSetupViewModel(service, FakeCheckpointStore(), "account-a", coordinator)
        advanceUntilIdle()

        model.prepareIncrementalUpdate("job-a")
        runCurrent()
        model.prepareIncrementalUpdate("job-b")
        advanceUntilIdle()
        gateA.complete(incrementalPreset("series-a", 91, "content://provider/tree/a", true))
        advanceUntilIdle()

        assertEquals(listOf("job-a", "job-b"), coordinator.incrementalRequests)
        assertEquals(92L, model.state.value.selectedChat?.chatId)
        assertNull(model.state.value.targetTreeUri)
        assertTrue(model.state.value.message.orEmpty().contains("重新选择文件夹"))
        assertFalse(model.state.value.preparingIncrementalUpdate)
        assertNull(coordinator.lastRequest)
    }

    @Test
    fun newArchiveAndRouteBackCancelDeferredPresetWithoutAutomaticScan() = runTest(dispatcher) {
        val service = FakeChatService().apply { mainChats.value = listOf(chat(93, "旧群")) }
        val coordinator = FakeSetupCoordinator()
        val first = CompletableDeferred<IncrementalArchivePreset?>()
        coordinator.incrementalGates["old-new"] = first
        val model = ArchiveSetupViewModel(service, FakeCheckpointStore(), "account-a", coordinator)
        advanceUntilIdle()

        model.prepareIncrementalUpdate("old-new")
        runCurrent()
        model.startNewArchive()
        first.complete(incrementalPreset("series-old", 93, "content://provider/tree/old", true))
        advanceUntilIdle()
        assertNull(model.state.value.selectedChat)
        assertFalse(model.state.value.incrementalUpdate)
        assertNull(coordinator.lastRequest)

        val second = CompletableDeferred<IncrementalArchivePreset?>()
        coordinator.incrementalGates["old-back"] = second
        model.prepareIncrementalUpdate("old-back")
        runCurrent()
        model.leaveSetup()
        second.complete(incrementalPreset("series-old", 93, "content://provider/tree/old", true))
        advanceUntilIdle()
        assertFalse(model.state.value.preparingIncrementalUpdate)
        assertNull(model.state.value.selectedChat)
        assertNull(coordinator.lastRequest)
    }

    private fun incrementalPreset(
        seriesId: String,
        chatId: Long,
        target: String,
        targetPermissionValid: Boolean,
    ) = IncrementalArchivePreset(
        seriesId = seriesId, chatId = chatId, chatTitle = "test",
        sender = SenderRef.User(123456), minDateInclusive = null, maxDateInclusive = null,
        contentKinds = setOf(MessageContentKind.PHOTO), outputMode = OutputMode.FOLDER_ONLY,
        targetTreeUri = TestUri(target), targetPermissionValid = targetPermissionValid,
        networkPolicy = NetworkPolicy.ANY, requiresCharging = false,
    )

    private fun TestScope.configureReadyScan(
        viewModel: ArchiveSetupViewModel,
        service: FakeChatService,
        selectedChat: ChatSummary,
    ) {
        service.mainChats.value = listOf(selectedChat)
        viewModel.requestChat(selectedChat)
        viewModel.confirmChat()
        advanceUntilIdle()
        viewModel.selectSender(service.latestSender)
        viewModel.openRangeSetup()
        viewModel.setTargetTreeUri(TestUri("content://provider/tree/test"))
        viewModel.startMessageScan()
    }

    private fun chat(id: Long, title: String, protected: Boolean = false) = ChatSummary(
        chatId = id,
        title = title,
        kind = ChatKind.SUPERGROUP,
        hasProtectedContent = protected,
        photo = null,
        lastMessageDate = null,
        positions = listOf(ChatPosition(ChatListKind.MAIN, id)),
        telegramTypeId = id,
    )

    private class FakeCheckpointStore : HistoricalSenderCheckpointStore {
        var saved: HistoricalSenderCheckpoint? = null
        override suspend fun read(accountLocalId: String, chatId: Long) =
            CheckpointResult.Success(saved?.takeIf { it.chatId == chatId })
        override suspend fun write(accountLocalId: String, checkpoint: HistoricalSenderCheckpoint): CheckpointResult<Unit> {
            saved = checkpoint
            return CheckpointResult.Success(Unit)
        }
        override suspend fun clear(accountLocalId: String, chatId: Long): CheckpointResult<Unit> {
            if (saved?.chatId == chatId) saved = null
            return CheckpointResult.Success(Unit)
        }
        override suspend fun clearAccount(accountLocalId: String): CheckpointResult<Unit> {
            saved = null
            return CheckpointResult.Success(Unit)
        }
        override suspend fun clearAll(): CheckpointResult<Unit> = clearAccount("")
        override suspend fun cryptoState() = CheckpointResult.Success(CheckpointCryptoState.READY)
        override suspend fun recoverFromCryptoFailure() = CheckpointResult.Success(Unit)
    }

    private class BlockingWriteStore : HistoricalSenderCheckpointStore {
        val writeStarted = CompletableDeferred<Unit>()
        val allowWrite = CompletableDeferred<Unit>()
        override suspend fun read(accountLocalId: String, chatId: Long) = CheckpointResult.Success(null)
        override suspend fun write(accountLocalId: String, checkpoint: HistoricalSenderCheckpoint): CheckpointResult<Unit> {
            writeStarted.complete(Unit)
            allowWrite.await()
            return CheckpointResult.Success(Unit)
        }
        override suspend fun clear(accountLocalId: String, chatId: Long) = CheckpointResult.Success(Unit)
        override suspend fun clearAccount(accountLocalId: String) = CheckpointResult.Success(Unit)
        override suspend fun clearAll() = CheckpointResult.Success(Unit)
        override suspend fun cryptoState() = CheckpointResult.Success(CheckpointCryptoState.READY)
        override suspend fun recoverFromCryptoFailure() = CheckpointResult.Success(Unit)
    }

    private class FakeSetupCoordinator : ArchiveSetupCoordinator {
        var lastRequest: ArchiveScanRequest? = null
        var scheduleCalls = 0
        var scheduleAccepted = true
        val cancelledTasks = mutableListOf<RestoredArchiveTask?>()
        var markReadyGate: CompletableDeferred<Unit>? = null
        var cancelAccepted = true
        var latestTask: RestoredArchiveTask? = null
        var resumedSetup: RestoredArchiveSetup? = null
        var resumeCalls = 0
        var incremental: IncrementalArchivePreset? = null
        val incrementalByJob = mutableMapOf<String, IncrementalArchivePreset?>()
        val incrementalGates = mutableMapOf<String, CompletableDeferred<IncrementalArchivePreset?>>()
        val incrementalRequests = mutableListOf<String>()

        override suspend fun scan(
            request: ArchiveScanRequest,
            onTaskCreated: (RestoredArchiveTask) -> Unit,
        ): ArchiveScanResult {
            lastRequest = request
            onTaskCreated(
                RestoredArchiveTask(
                    jobId = "job-ready",
                    state = JobState.PAUSED_USER,
                    resumeFromState = JobState.PROBING,
                    scannedItems = 1,
                    visitedItems = 1,
                ),
            )
            return resultFor(request.chatId, request.protectedContent)
        }

        private fun resultFor(chatId: Long, protected: Boolean = false, jobId: String = "job-ready") =
            ArchiveScanResult(
                jobId = jobId,
                chatId = chatId,
                runToken = "run-token",
                summary = MessageScanSummary(
                    visitedItems = 1,
                    matchedItems = 1,
                    textItems = 0,
                    photoItems = 1,
                    videoItems = 0,
                    documentItems = 0,
                    otherItems = 0,
                    mediaBytes = com.wangzexiang.quncang.storage.SizedBytes(ByteCount.ZERO),
                    spaceEstimate = com.wangzexiang.quncang.storage.SpaceEstimator().estimate(
                        com.wangzexiang.quncang.storage.SpaceEstimateInput(
                            com.wangzexiang.quncang.storage.SizedBytes(ByteCount.ZERO),
                            1,
                        ),
                    ),
                ),
                readiness = SpaceReadiness(
                    SpaceReadinessStatus.READY,
                    OutputMode.FOLDER_ONLY,
                    VolumeRelationship.DIFFERENT,
                    ByteCount.ZERO,
                    ByteCount.ZERO,
                    null,
                ),
                protectedContent = protected,
            )

        fun setupFor(task: RestoredArchiveTask) = RestoredArchiveSetup(
            task = task.copy(
                state = JobState.PAUSED_USER,
                resumeFromState = JobState.PROBING,
                scannedItems = 1,
                visitedItems = 1,
            ),
            result = resultFor(1, jobId = task.jobId),
            outputMode = OutputMode.FOLDER_ONLY,
            contentKinds = MessageContentKind.entries.toSet(),
            targetTreeUri = TestUri("content://provider/tree/restored"),
        )

        override suspend fun markReady(result: ArchiveScanResult) {
            markReadyGate?.await()
        }
        override suspend fun scheduleReady(jobId: String, accountLocalId: String): Boolean {
            scheduleCalls++
            return scheduleAccepted
        }
        override suspend fun cancelTask(task: RestoredArchiveTask?): Boolean {
            cancelledTasks += task
            return cancelAccepted
        }
        override suspend fun restoreLatest(accountLocalId: String): RestoredArchiveTask? = latestTask
        override suspend fun incrementalPreset(accountLocalId: String, jobId: String): IncrementalArchivePreset? {
            incrementalRequests += jobId
            return incrementalGates[jobId]?.await()
                ?: if (jobId in incrementalByJob) incrementalByJob[jobId] else incremental
        }
        override suspend fun resumeSetup(
            task: RestoredArchiveTask,
            onTaskChanged: (RestoredArchiveTask) -> Unit,
        ): RestoredArchiveSetup? {
            resumeCalls += 1
            resumedSetup?.task?.let(onTaskChanged)
            return resumedSetup
        }
    }

    private class FakeChatService : TelegramChatService {
        override val mainChats = MutableStateFlow<List<ChatSummary>>(emptyList())
        override val archivedChats = MutableStateFlow<List<ChatSummary>>(emptyList())
        val memberQueries = mutableListOf<String>()
        val scanRequests = mutableListOf<HistoricalSenderScanRequest>()
        val latestSender = SenderRef.User(123456)
        var resolveFailuresRemaining = 0
        var loadMoreFails = false
        var memberSearchFails = false
        var memberGate: CompletableDeferred<Unit>? = null
        var memberResults: List<CurrentMember>? = null

        override suspend fun loadMore(list: ChatListKind, limit: Int): Boolean {
            if (loadMoreFails) error("expected load failure")
            return true
        }

        override suspend fun searchCurrentMembers(chatId: Long, query: String, pageSize: Int): CurrentMemberDirectory {
            memberGate?.await()
            if (memberSearchFails) error("expected member failure")
            memberQueries += query
            return CurrentMemberDirectory(
                memberResults ?: listOf(CurrentMember(latestSender, "", 0, MemberStatus.MEMBER)),
                MemberCoverage.COMPLETE,
                MemberCoverageReason.NONE,
                1,
            )
        }

        override suspend fun resolveSender(sender: SenderRef): SenderIdentitySnapshot {
            if (resolveFailuresRemaining > 0) {
                resolveFailuresRemaining--
                error("expected test failure")
            }
            return SenderIdentitySnapshot(
                sender, SenderIdentityKind.USER, SenderIdentityState.ACTIVE, "测试成员", "tester", null, false,
            )
        }

        override fun searchLoadedChats(query: String, list: ChatListKind?): ChatSearchResult {
            val source = if (list == ChatListKind.ARCHIVE) archivedChats.value else mainChats.value
            return ChatSearchResult(source.filter { it.title.contains(query) }, canLoadMore = true)
        }

        override fun scanHistoricalSenders(chatId: Long, pageSize: Int): Flow<SenderScanPage> =
            scanHistoricalSenders(HistoricalSenderScanRequest(chatId, pageSize = pageSize))

        override fun scanHistoricalSenders(request: HistoricalSenderScanRequest): Flow<SenderScanPage> = flow {
            scanRequests += request
            emit(SenderScanPage(listOf(SenderRef.Chat(987654)), 25, 9876))
            awaitCancellation()
        }
    }
}
