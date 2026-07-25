package com.wangzexiang.quncang.probe

import com.wangzexiang.quncang.integrity.GateDecision
import com.wangzexiang.quncang.integrity.GateReport
import com.wangzexiang.quncang.integrity.MediaStructureKind
import com.wangzexiang.quncang.integrity.MediaVerification
import com.wangzexiang.quncang.integrity.ProbeFailureReason
import com.wangzexiang.quncang.integrity.ProbeOutcome
import com.wangzexiang.quncang.integrity.ProbeOutcomeStatus
import com.wangzexiang.quncang.integrity.ProbeSampleKind
import com.wangzexiang.quncang.integrity.ProbeStage
import com.wangzexiang.quncang.integrity.StructuralMediaVerification
import java.io.ByteArrayInputStream
import java.io.InputStream
import java.io.OutputStream
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class ProbeViewModelTest {
    private val dispatcher = StandardTestDispatcher()

    @Before
    fun setUp() = Dispatchers.setMain(dispatcher)

    @After
    fun tearDown() = Dispatchers.resetMain()

    @Test
    fun rejectedLinkInputIsNotRetainedAndShowsOrdinaryUserMessage() {
        val viewModel = ProbeViewModel(
            gateway = PendingProtectedMediaProbeGateway,
            targetStore = unusedStore(),
            reportExporter = ProbeReportExporter { _, _ -> "content://downloads/report" },
            networkStatusSource = FakeNetworkStatusSource(true),
        )
        viewModel.updateLink("https://t.me/example_channel/42")
        viewModel.updateLink("x".repeat(TelegramMessageLinkParser.MAX_INPUT_CHARACTERS + 1))

        assertEquals("", viewModel.uiState.value.messageLink)
        assertEquals(TELEGRAM_LINK_INPUT_REJECTED_MESSAGE, viewModel.uiState.value.userMessage)
    }

    @Test
    fun protectedProbeRequiresRealOfflineAndSecondOpenBeforePassing() = runTest(dispatcher) {
        val network = FakeNetworkStatusSource(true)
        var capturedRequest: ProbeRequest? = null
        val gateway = ProtectedMediaProbeGateway { request, _ ->
            capturedRequest = request
            ProbeGatewayResult.Success("canonical-large", evidence(request.sampleKind))
        }
        var exportedReport: GateReport? = null
        var exportedAttemptCount = 0
        val viewModel = ProbeViewModel(
            gateway = gateway,
            targetStore = unusedStore(),
            reportExporter = ProbeReportExporter { report, attempts ->
                exportedReport = report
                exportedAttemptCount = attempts.size
                "content://downloads/gate-report"
            },
            networkStatusSource = network,
        )

        viewModel.updateLink("not a telegram link")
        viewModel.runProbe()
        assertNotNull(viewModel.uiState.value.userMessage)
        assertTrue(viewModel.uiState.value.records.isEmpty())

        viewModel.updateLink("https://t.me/c/123456/789")
        viewModel.selectKind(ProbeSampleKind.LARGE_VIDEO)
        viewModel.selectStage(ProbeStage.S2_PROTECTED_DOWNLOAD)
        viewModel.runProbe()
        advanceUntilIdle()

        assertEquals(789L, capturedRequest!!.message.messageId)
        assertEquals(ProbeStage.S2_PROTECTED_DOWNLOAD, capturedRequest!!.stage)
        assertEquals(ProbeOutcomeStatus.INCONCLUSIVE, viewModel.uiState.value.records.single().outcome.status)
        assertNotNull(viewModel.uiState.value.pendingOfflineRecordId)

        viewModel.confirmOfflineOpened(true)
        assertNull(viewModel.uiState.value.records.single().outcome.offlineOpened)
        assertTrue(viewModel.uiState.value.userMessage!!.contains("仍检测到"))

        network.online.value = false
        advanceUntilIdle()
        viewModel.recordViewerLaunchResult(
            1,
            ViewerLaunchPhase.FIRST_OFFLINE_OPEN,
            launched = false,
        )
        viewModel.confirmOfflineOpened(true)
        assertNull(viewModel.uiState.value.records.single().outcome.offlineOpened)
        viewModel.recordViewerLaunchResult(
            1,
            ViewerLaunchPhase.FIRST_OFFLINE_OPEN,
            launched = true,
        )
        viewModel.confirmOfflineOpened(true)
        assertEquals(true, viewModel.uiState.value.records.single().outcome.offlineOpened)
        assertNotNull(viewModel.uiState.value.pendingRestartRecordId)

        viewModel.recordViewerLaunchResult(
            1,
            ViewerLaunchPhase.SECOND_STABILITY_OPEN,
            launched = true,
        )
        viewModel.confirmRestartStable(true)
        assertEquals(ProbeOutcomeStatus.PASSED, viewModel.uiState.value.records.single().outcome.status)
        assertEquals(true, viewModel.uiState.value.records.single().outcome.restartStable)
        assertEquals(GateDecision.B_RETEST, viewModel.uiState.value.report.decision)

        viewModel.exportReport()
        advanceUntilIdle()
        assertEquals("content://downloads/gate-report", viewModel.uiState.value.reportUri)
        assertEquals(GateDecision.B_RETEST, exportedReport!!.decision)
        assertEquals(1, exportedAttemptCount)
        assertFalse(viewModel.uiState.value.isRunning)
    }

    @Test
    fun oneFreshProtectedByteIdenticalSampleUnlocksConsumerFlowButNotFullGate() = runTest(dispatcher) {
        val completedAt = 1_000_000L
        val viewModel = ProbeViewModel(
            gateway = ProtectedMediaProbeGateway { request, _ ->
                ProbeGatewayResult.Success("canonical-consumer", evidence(request.sampleKind))
            },
            targetStore = unusedStore(),
            reportExporter = ProbeReportExporter { _, _ -> "content://downloads/report" },
            networkStatusSource = FakeNetworkStatusSource(true),
            clock = { completedAt },
        )
        viewModel.updateLink("https://t.me/c/123456/789")
        viewModel.selectKind(ProbeSampleKind.VIEWED_ORIGINAL_PHOTO)
        viewModel.selectStage(ProbeStage.S2_PROTECTED_DOWNLOAD)
        viewModel.runProbe()
        advanceUntilIdle()

        val records = viewModel.uiState.value.records
        assertEquals(GateDecision.B_RETEST, evaluateProbeRecords(records).decision)
        assertNull(freshApprovedGateEvidenceEpochMillis(records, now = completedAt + 1))
        assertEquals(
            completedAt,
            freshConsumerCompatibilityEvidenceEpochMillis(records, now = completedAt + 1),
        )
        assertNull(
            freshConsumerCompatibilityEvidenceEpochMillis(
                records,
                now = completedAt + 24 * 60 * 60 * 1_000L + 1,
            ),
        )
    }

    @Test
    fun coldProtectedSampleIsNotDownloadedUntilUserConfirmsColdState() = runTest(dispatcher) {
        var calls = 0
        val viewModel = ProbeViewModel(
            gateway = ProtectedMediaProbeGateway { request, _ ->
                calls++
                ProbeGatewayResult.Success("canonical-cold", evidence(request.sampleKind))
            },
            targetStore = unusedStore(),
            reportExporter = ProbeReportExporter { _, _ -> "content://downloads/report" },
            networkStatusSource = FakeNetworkStatusSource(true),
        )
        viewModel.updateLink("https://t.me/c/123/456")
        viewModel.selectKind(ProbeSampleKind.COLD_ORIGINAL_PHOTO)
        viewModel.selectStage(ProbeStage.S2_PROTECTED_DOWNLOAD)
        viewModel.runProbe()
        advanceUntilIdle()

        assertEquals(0, calls)
        assertTrue(viewModel.uiState.value.userMessage!!.contains("从未打开"))

        viewModel.setColdStateConfirmed(true)
        viewModel.updateLink("https://t.me/c/123/457")
        assertFalse(viewModel.uiState.value.coldStateConfirmed)
        viewModel.updateLink("https://t.me/c/123/456")
        viewModel.setColdStateConfirmed(true)
        viewModel.runProbe()
        advanceUntilIdle()
        assertEquals(1, calls)
        assertEquals(true, viewModel.uiState.value.records.single().outcome.coldStateConfirmed)
    }

    @Test
    fun repeatedEnvironmentFailuresNeverBecomeNoGoOrLeakExceptionText() = runTest(dispatcher) {
        val viewModel = ProbeViewModel(
            gateway = ProtectedMediaProbeGateway { _, _ ->
                throw IllegalStateException("secret message link and backend detail")
            },
            targetStore = unusedStore(),
            reportExporter = ProbeReportExporter { _, _ -> "content://downloads/report" },
            networkStatusSource = FakeNetworkStatusSource(true),
        )
        viewModel.updateLink("https://t.me/example_channel/42")
        viewModel.selectStage(ProbeStage.S0_ENVIRONMENT)
        repeat(3) {
            viewModel.runProbe()
            advanceUntilIdle()
        }

        assertEquals(GateDecision.B_RETEST, viewModel.uiState.value.report.decision)
        assertTrue(viewModel.uiState.value.records.all {
            it.outcome.failureReason == ProbeFailureReason.OTHER &&
                it.outcome.status == ProbeOutcomeStatus.INCONCLUSIVE &&
                !it.outcome.retriesExhausted
        })
        assertFalse(viewModel.uiState.value.toString().contains("secret message link and backend detail"))
    }

    @Test
    fun continuousMediaAlwaysUsesProtectedStage() {
        val viewModel = ProbeViewModel(
            gateway = PendingProtectedMediaProbeGateway,
            targetStore = unusedStore(),
            reportExporter = ProbeReportExporter { _, _ -> "content://downloads/report" },
            networkStatusSource = FakeNetworkStatusSource(true),
        )
        viewModel.selectKind(ProbeSampleKind.CONTINUOUS_MEDIA)
        assertEquals(ProbeStage.S2_PROTECTED_DOWNLOAD, viewModel.uiState.value.selectedStage)
        viewModel.selectStage(ProbeStage.S0_ENVIRONMENT)
        assertEquals(ProbeStage.S2_PROTECTED_DOWNLOAD, viewModel.uiState.value.selectedStage)
    }

    @Test
    fun requiredStagesOnlyBindWhenServerCanonicalIdentityMatches() = runTest(dispatcher) {
        val viewModel = ProbeViewModel(
            gateway = ProtectedMediaProbeGateway { request, _ ->
                val identity = if (request.message.messageId == 1L) "canonical-a" else "canonical-b"
                ProbeGatewayResult.Success(
                    identity,
                    evidence(request.sampleKind, protected = request.stage != ProbeStage.S0_ENVIRONMENT),
                )
            },
            targetStore = unusedStore(),
            reportExporter = ProbeReportExporter { _, _ -> "content://report" },
            networkStatusSource = FakeNetworkStatusSource(false),
        )
        viewModel.selectKind(ProbeSampleKind.LARGE_VIDEO)
        suspend fun run(stage: ProbeStage, messageId: Long) {
            viewModel.selectStage(stage)
            viewModel.updateLink("https://t.me/c/123/$messageId")
            viewModel.runProbe()
            advanceUntilIdle()
            if (stage == ProbeStage.S2_PROTECTED_DOWNLOAD) {
                val id = viewModel.uiState.value.records.last().id
                viewModel.recordViewerLaunchResult(id, ViewerLaunchPhase.FIRST_OFFLINE_OPEN, true)
                viewModel.confirmOfflineOpened(true)
                viewModel.recordViewerLaunchResult(id, ViewerLaunchPhase.SECOND_STABILITY_OPEN, true)
                viewModel.confirmRestartStable(true)
            }
        }

        run(ProbeStage.S0_ENVIRONMENT, 1)
        run(ProbeStage.S1_ORIGINAL_SELECTION, 2)
        assertTrue(viewModel.uiState.value.userMessage!!.contains("同一条"))
        run(ProbeStage.S2_PROTECTED_DOWNLOAD, 1)
        assertEquals(0, viewModel.uiState.value.report.requiredSampleCount)

        run(ProbeStage.S1_ORIGINAL_SELECTION, 1)
        assertEquals(1, viewModel.uiState.value.report.requiredSampleCount)
    }

    @Test
    fun hardFailureRetryBudgetUsesCanonicalIdentityAndNotRawLinkText() = runTest(dispatcher) {
        var canonical = "canonical-a"
        val viewModel = ProbeViewModel(
            gateway = ProtectedMediaProbeGateway { _, _ ->
                ProbeGatewayResult.Failure(
                    ProbeFailureReason.PERMISSION_REJECTED,
                    protectedContent = true,
                    canonicalIdentity = canonical,
                )
            },
            targetStore = unusedStore(),
            reportExporter = ProbeReportExporter { _, _ -> "content://report" },
            networkStatusSource = FakeNetworkStatusSource(true),
        )
        viewModel.selectKind(ProbeSampleKind.LARGE_VIDEO)
        viewModel.selectStage(ProbeStage.S2_PROTECTED_DOWNLOAD)
        repeat(3) { attempt ->
            viewModel.updateLink("https://t.me/c/123/${attempt + 1}")
            viewModel.runProbe()
            advanceUntilIdle()
        }
        assertFalse(viewModel.uiState.value.records[0].outcome.retriesExhausted)
        assertFalse(viewModel.uiState.value.records[1].outcome.retriesExhausted)
        assertTrue(viewModel.uiState.value.records[2].outcome.retriesExhausted)

        canonical = "canonical-b"
        viewModel.updateLink("https://t.me/c/123/99")
        viewModel.runProbe()
        advanceUntilIdle()
        assertFalse(viewModel.uiState.value.records.last().outcome.retriesExhausted)
    }

    @Test
    fun restoredNextIdAndPendingViewerStateContinueAfterProcessRecreation() = runTest(dispatcher) {
        val oldOutcome = ProbeOutcome(
            ProbeSampleKind.LARGE_VIDEO,
            ProbeStage.S2_PROTECTED_DOWNLOAD,
            ProbeOutcomeStatus.INCONCLUSIVE,
        )
        val oldRecord = ProbeRecord(
            48,
            ProbeSampleKind.LARGE_VIDEO,
            ProbeStage.S2_PROTECTED_DOWNLOAD,
            false,
            "canonical-old",
            oldOutcome,
            evidence(ProbeSampleKind.LARGE_VIDEO),
            ViewerOpenState.FIRST_LAUNCHED,
        )
        var saved: ProbeSessionSnapshot? = null
        val sessionStore = object : ProbeSessionStore {
            override fun load() = ProbeSessionSnapshot(listOf(oldRecord), 49, 48, null)
            override fun save(snapshot: ProbeSessionSnapshot) { saved = snapshot }
        }
        val viewModel = ProbeViewModel(
            gateway = ProtectedMediaProbeGateway { _, _ ->
                ProbeGatewayResult.Failure(ProbeFailureReason.NETWORK_UNSTABLE, canonicalIdentity = "new")
            },
            targetStore = unusedStore(),
            reportExporter = ProbeReportExporter { _, _ -> "content://report" },
            networkStatusSource = FakeNetworkStatusSource(true),
            sessionStore = sessionStore,
        )
        assertEquals(48L, viewModel.uiState.value.pendingOfflineRecordId)
        assertEquals(ViewerOpenState.FIRST_LAUNCHED, viewModel.uiState.value.records.single().viewerOpenState)
        viewModel.updateLink("https://t.me/c/123/49")
        viewModel.runProbe()
        advanceUntilIdle()
        assertEquals(49L, viewModel.uiState.value.records.last().id)
        assertEquals(50L, saved!!.nextId)
    }

    @Test
    fun restoredPendingIdsFailClosedWhenViewerStateOrRecordTypeDoesNotMatch() {
        val wrongType = ProbeRecord(
            1,
            ProbeSampleKind.LARGE_VIDEO,
            ProbeStage.S1_ORIGINAL_SELECTION,
            false,
            "canonical",
            ProbeOutcome(ProbeSampleKind.LARGE_VIDEO, ProbeStage.S1_ORIGINAL_SELECTION, ProbeOutcomeStatus.PASSED),
            evidence(ProbeSampleKind.LARGE_VIDEO),
            ViewerOpenState.FIRST_LAUNCHED,
        )
        val wrongState = ProbeRecord(
            2,
            ProbeSampleKind.LARGE_VIDEO,
            ProbeStage.S2_PROTECTED_DOWNLOAD,
            false,
            "canonical",
            ProbeOutcome(ProbeSampleKind.LARGE_VIDEO, ProbeStage.S2_PROTECTED_DOWNLOAD, ProbeOutcomeStatus.PASSED),
            evidence(ProbeSampleKind.LARGE_VIDEO),
            ViewerOpenState.COMPLETE,
        )
        val store = object : ProbeSessionStore {
            override fun load() = ProbeSessionSnapshot(listOf(wrongType, wrongState), 3, 1, 2)
            override fun save(snapshot: ProbeSessionSnapshot) = Unit
        }
        val viewModel = ProbeViewModel(
            PendingProtectedMediaProbeGateway,
            unusedStore(),
            ProbeReportExporter { _, _ -> "content://report" },
            FakeNetworkStatusSource(false),
            store,
        )
        assertNull(viewModel.uiState.value.pendingOfflineRecordId)
        assertNull(viewModel.uiState.value.pendingRestartRecordId)
    }

    @Test
    fun restoredContradictoryPendingOutcomesAreClearedAndCannotBeConfirmedPassed() {
        val base = ProbeOutcome(
            ProbeSampleKind.LARGE_VIDEO,
            ProbeStage.S2_PROTECTED_DOWNLOAD,
            ProbeOutcomeStatus.INCONCLUSIVE,
            ProbeFailureReason.NONE,
            offlineOpened = null,
            restartStable = null,
        )
        val cases = listOf(
            Triple(base.copy(status = ProbeOutcomeStatus.FAILED), ViewerOpenState.FIRST_LAUNCHED, true),
            Triple(base.copy(status = ProbeOutcomeStatus.PASSED), ViewerOpenState.FIRST_LAUNCHED, true),
            Triple(base.copy(offlineOpened = false), ViewerOpenState.FIRST_LAUNCHED, true),
            Triple(
                base.copy(failureReason = ProbeFailureReason.OFFLINE_OPEN_FAILED),
                ViewerOpenState.FIRST_LAUNCHED,
                true,
            ),
            Triple(
                base.copy(status = ProbeOutcomeStatus.FAILED, offlineOpened = true),
                ViewerOpenState.SECOND_LAUNCHED,
                false,
            ),
            Triple(
                base.copy(status = ProbeOutcomeStatus.PASSED, offlineOpened = true),
                ViewerOpenState.SECOND_LAUNCHED,
                false,
            ),
            Triple(
                base.copy(offlineOpened = true, restartStable = false),
                ViewerOpenState.SECOND_LAUNCHED,
                false,
            ),
        )
        cases.forEachIndexed { index, (outcome, viewer, isOfflinePending) ->
            val record = ProbeRecord(
                index + 1L,
                ProbeSampleKind.LARGE_VIDEO,
                ProbeStage.S2_PROTECTED_DOWNLOAD,
                false,
                "canonical-$index",
                outcome,
                evidence(ProbeSampleKind.LARGE_VIDEO),
                viewer,
            )
            val store = object : ProbeSessionStore {
                override fun load() = ProbeSessionSnapshot(
                    listOf(record),
                    index + 2L,
                    record.id.takeIf { isOfflinePending },
                    record.id.takeUnless { isOfflinePending },
                )
                override fun save(snapshot: ProbeSessionSnapshot) = Unit
            }
            val viewModel = ProbeViewModel(
                PendingProtectedMediaProbeGateway,
                unusedStore(),
                ProbeReportExporter { _, _ -> "content://report" },
                FakeNetworkStatusSource(false),
                store,
            )
            assertNull(viewModel.uiState.value.pendingOfflineRecordId)
            assertNull(viewModel.uiState.value.pendingRestartRecordId)
            if (isOfflinePending) viewModel.confirmOfflineOpened(true)
            else viewModel.confirmRestartStable(true)
            assertEquals(outcome.status, viewModel.uiState.value.records.single().outcome.status)
            assertEquals(outcome.offlineOpened, viewModel.uiState.value.records.single().outcome.offlineOpened)
            assertEquals(outcome.restartStable, viewModel.uiState.value.records.single().outcome.restartStable)
        }
    }

    @Test
    fun gatewayFailurePartialEvidenceIsRetainedInAttemptAndOutcome() = runTest(dispatcher) {
        val partial = ProbePartialEvidence(
            protectedContent = true,
            canBeSaved = false,
            declaredSize = 99,
            downloadedSize = 50,
            mediaSummary = "video 10s",
            telegramFileCount = 2,
            isDownloadingCompleted = false,
            downloadTrace = listOf(DownloadTracePoint(50, 99, false, false)),
        )
        val viewModel = ProbeViewModel(
            ProtectedMediaProbeGateway { _, _ ->
                ProbeGatewayResult.Failure(
                    ProbeFailureReason.DOWNLOAD_INCOMPLETE,
                    true,
                    "canonical",
                    partial,
                )
            },
            unusedStore(),
            ProbeReportExporter { _, _ -> "content://report" },
            FakeNetworkStatusSource(true),
        )
        viewModel.updateLink("https://t.me/c/123/1")
        viewModel.selectKind(ProbeSampleKind.LARGE_VIDEO)
        viewModel.selectStage(ProbeStage.S2_PROTECTED_DOWNLOAD)
        viewModel.runProbe()
        advanceUntilIdle()
        val record = viewModel.uiState.value.records.single()
        assertEquals(99L, record.partialEvidence?.declaredSize)
        assertEquals(2, record.partialEvidence?.telegramFileCount)
        assertEquals(false, record.outcome.downloadCompleted)
        assertEquals(true, record.outcome.hasProtectedContent)
    }

    private fun evidence(kind: ProbeSampleKind, protected: Boolean = true): ProbeEvidence {
        val verification = MediaVerification(
            byteLength = 4,
            sha256 = "a".repeat(64),
            expectedSize = 4,
            structural = StructuralMediaVerification(MediaStructureKind.VIDEO, isValid = true),
        )
        return ProbeEvidence(
            protectedContent = protected,
            canBeSaved = false,
            declaredSize = 4,
            downloadedSize = 4,
            mediaSummary = kind.displayName,
            storedFile = StoredProbeFile("content://downloads/media", "media.bin", "video/mp4", 4),
            sourceVerification = verification,
            verification = verification,
            sourceMatchesTarget = true,
            originalFileSelected = true,
            mediaParsed = true,
            telegramFileCount = 1,
            isDownloadingCompleted = true,
            downloadTrace = listOf(DownloadTracePoint(4, 4, false, true)),
        )
    }

    private fun unusedStore() = object : ProbeTargetStore {
        override suspend fun write(
            displayName: String,
            mimeType: String,
            block: suspend (OutputStream) -> Unit,
        ): StoredProbeFile = error("gateway shouldn't write in this test")

        override suspend fun open(file: StoredProbeFile): InputStream = ByteArrayInputStream(byteArrayOf())
        override suspend fun delete(file: StoredProbeFile) = Unit
    }

    private class FakeNetworkStatusSource(initial: Boolean) : NetworkStatusSource {
        val online = MutableStateFlow(initial)
        override val isOnline = online
    }
}
