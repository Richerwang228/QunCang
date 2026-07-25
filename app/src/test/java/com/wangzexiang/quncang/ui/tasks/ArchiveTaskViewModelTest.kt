package com.wangzexiang.quncang.ui.tasks

import android.net.Uri
import android.net.TestUri
import com.wangzexiang.quncang.jobs.db.dao.JobResultSummary
import com.wangzexiang.quncang.jobs.db.entity.ExportJobEntity
import com.wangzexiang.quncang.jobs.model.JobState
import com.wangzexiang.quncang.jobs.model.JobPurpose
import com.wangzexiang.quncang.jobs.model.ResourcePauseReason
import com.wangzexiang.quncang.jobs.security.EncryptedValue
import com.wangzexiang.quncang.storage.OutputMode
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class ArchiveTaskViewModelTest {
    private val dispatcher = StandardTestDispatcher()

    @Before fun setUp() = Dispatchers.setMain(dispatcher)
    @After fun tearDown() = Dispatchers.resetMain()

    @Test fun actionDoesNotOptimisticallyChangePersistedDetail() = runTest(dispatcher) {
        val repository = FakeRepository()
        val viewModel = ArchiveTaskViewModel(repository)
        advanceUntilIdle()

        viewModel.pause("job-1")
        dispatcher.scheduler.runCurrent()

        assertEquals("job-1", viewModel.state.value.busyJobId)
        assertNull(viewModel.state.value.detail)
        repository.pauseResult.complete(ArchiveTaskActionResult.Stale)
        advanceUntilIdle()
        assertEquals("任务状态已变化，页面已按最新状态刷新", viewModel.state.value.announcement)
    }

    @Test fun missingOrWrongAccountDetailFailsClosed() = runTest(dispatcher) {
        val viewModel = ArchiveTaskViewModel(FakeRepository())
        viewModel.selectJob("other-account-job")
        advanceUntilIdle()
        assertTrue(viewModel.state.value.detailNotFound)
        assertNull(viewModel.state.value.detail)
    }

    @Test fun detailReadFailureIsRetryableAndNeverReportedAsMissing() = runTest(dispatcher) {
        val repository = FakeRepository().apply {
            detailFlows.add(flow { error("database unavailable") })
            detailFlows.add(flowOf(null))
        }
        val viewModel = ArchiveTaskViewModel(repository)

        viewModel.selectJob("job-1")
        advanceUntilIdle()
        assertTrue(viewModel.state.value.detailError)
        assertTrue(!viewModel.state.value.detailNotFound)

        viewModel.retryDetail()
        advanceUntilIdle()
        assertTrue(!viewModel.state.value.detailError)
        assertTrue(viewModel.state.value.detailNotFound)
        assertEquals(2, repository.detailObserveCalls)
    }

    @Test fun quickSaveReadFailureIsDifferentFromARealEmptyResultAndCanRetry() = runTest(dispatcher) {
        val repository = FakeRepository()
        val quickSaveResults = SequencedQuickSaveResults(
            flow { error("database unavailable") },
            flowOf(emptyList()),
        )
        val viewModel = ArchiveTaskViewModel(repository, quickSaveResults)

        viewModel.selectJob("job-1")
        advanceUntilIdle()
        assertTrue(viewModel.state.value.quickSaveItemsError)
        assertTrue(viewModel.state.value.quickSaveItems.isEmpty())

        viewModel.retryQuickSaveItems()
        advanceUntilIdle()
        assertTrue(!viewModel.state.value.quickSaveItemsError)
        assertTrue(viewModel.state.value.quickSaveItems.isEmpty())
        assertEquals(2, quickSaveResults.observeCalls)
    }

    @Test fun recentAndHistoryFailuresCanBeRetriedWithoutRestartingTheApp() = runTest(dispatcher) {
        val repository = FakeRepository(historyRows = listOf(summary(1))).apply {
            recentFlows.add(flow { error("recent unavailable") })
            recentFlows.add(flowOf(listOf(summary(1))))
            historyFailuresRemaining = 1
        }
        val viewModel = ArchiveTaskViewModel(repository)
        advanceUntilIdle()
        assertTrue(viewModel.state.value.recentError)

        viewModel.retryRecent()
        advanceUntilIdle()
        assertEquals(1, viewModel.state.value.recent.size)
        assertTrue(!viewModel.state.value.recentError)

        viewModel.loadHistory(reset = true)
        advanceUntilIdle()
        assertTrue(viewModel.state.value.historyError)
        viewModel.retryHistory()
        advanceUntilIdle()
        assertTrue(!viewModel.state.value.historyError)
        assertEquals(1, viewModel.state.value.history.size)
    }

    @Test fun retryNavigatesOnlyAfterRepositoryCreatesChild() = runTest(dispatcher) {
        val repository = FakeRepository()
        val viewModel = ArchiveTaskViewModel(repository)
        viewModel.retryFailed("job-1")
        dispatcher.scheduler.runCurrent()
        assertNull(viewModel.state.value.navigateToJobId)

        repository.retryResult.complete(ArchiveTaskActionResult.RetryCreated(job("child-1"), true))
        advanceUntilIdle()
        assertEquals("child-1", viewModel.state.value.navigateToJobId)
    }

    @Test fun keysetHistoryLoadsPastFiveHundredWithoutDuplicates() = runTest(dispatcher) {
        val repository = FakeRepository(historyRows = (1..520).map { index -> summary(index) })
        val viewModel = ArchiveTaskViewModel(repository)
        viewModel.loadHistory(reset = true)
        advanceUntilIdle()
        repeat(25) {
            viewModel.loadMoreHistory()
            advanceUntilIdle()
        }

        assertEquals(520, viewModel.state.value.history.size)
        assertEquals(520, viewModel.state.value.history.map { it.jobId }.distinct().size)
        assertTrue(!viewModel.state.value.historyCanLoadMore)
    }

    @Test fun openBusyRejectsDoubleClickAndClearsOnlyMatchingJob() {
        val viewModel = ArchiveTaskViewModel(FakeRepository())
        viewModel.selectJob("job-1")
        assertTrue(viewModel.beginOpen("job-1"))
        assertTrue(!viewModel.beginOpen("job-1"))
        viewModel.finishOpen("other", "wrong")
        assertEquals("job-1", viewModel.state.value.openingJobId)
        viewModel.finishOpen("job-1", "done")
        assertNull(viewModel.state.value.openingJobId)
        assertEquals("done", viewModel.state.value.announcement)
    }

    @Test fun navigatingFromAtoBClearsAOpenAndRejectsLateAResult() {
        val viewModel = ArchiveTaskViewModel(FakeRepository())
        viewModel.selectJob("job-a")
        assertTrue(viewModel.beginOpen("job-a"))

        viewModel.selectJob("job-b")
        assertNull(viewModel.state.value.openingJobId)
        viewModel.finishOpen("job-a", "stale a result")
        assertNull(viewModel.state.value.announcement)
        assertTrue(!viewModel.beginOpen("job-a"))
        assertTrue(viewModel.beginOpen("job-b"))
    }

    @Test fun navigatingFromAtoBReleasesBusyButRejectsLateAActionOutcome() = runTest(dispatcher) {
        val repository = FakeRepository()
        val viewModel = ArchiveTaskViewModel(repository)
        viewModel.selectJob("job-a")
        viewModel.pause("job-a")
        dispatcher.scheduler.runCurrent()
        assertEquals("job-a", viewModel.state.value.busyJobId)

        viewModel.selectJob("job-b")
        repository.pauseResult.complete(ArchiveTaskActionResult.Stale)
        advanceUntilIdle()

        assertNull(viewModel.state.value.busyJobId)
        assertNull(viewModel.state.value.announcement)
        assertNull(viewModel.state.value.navigateToJobId)
    }

    @Test fun staleResultDisposalCannotClearNewlySelectedJob() = runTest(dispatcher) {
        val repository = FakeRepository()
        val viewModel = ArchiveTaskViewModel(repository)

        viewModel.selectJob("job-a")
        viewModel.selectJob("job-b")
        dispatcher.scheduler.runCurrent()
        viewModel.clearSelectedJob("job-a")
        assertTrue(viewModel.state.value.detailNotFound)

        viewModel.retryDetail()
        dispatcher.scheduler.runCurrent()
        assertEquals(2, repository.detailObserveCalls)
    }

    @Test fun schedulingFailureExposesRetryAndSuccessfulRescheduleClearsIt() = runTest(dispatcher) {
        val repository = FakeRepository().apply {
            resumeResult = ArchiveTaskActionResult.SchedulingDeferred
            rescheduleResult = ArchiveTaskActionResult.Updated(job("job-1"))
        }
        val viewModel = ArchiveTaskViewModel(repository)
        viewModel.resume("job-1")
        advanceUntilIdle()
        assertEquals("job-1", viewModel.state.value.schedulingDeferredJobId)
        assertTrue(viewModel.state.value.announcement!!.contains("重新开始保存"))

        viewModel.reschedule("job-1")
        advanceUntilIdle()
        assertNull(viewModel.state.value.schedulingDeferredJobId)
    }

    @Test fun quickSaveReadyAndCancelMessagesNeverCallItArchive() = runTest(dispatcher) {
        val quickReady = job("job-1", JobPurpose.QUICK_SAVE, JobState.READY)
        val repository = FakeRepository(currentJob = quickReady).apply {
            resumeResult = ArchiveTaskActionResult.Updated(quickReady)
            cancelResult = ArchiveTaskActionResult.Updated(
                quickReady.copy(state = JobState.CANCELLED),
            )
        }
        val viewModel = ArchiveTaskViewModel(repository)

        viewModel.resume("job-1")
        advanceUntilIdle()
        assertEquals("已恢复，正在等待系统启动保存", viewModel.state.value.announcement)

        viewModel.cancel("job-1")
        advanceUntilIdle()
        assertEquals("已取消保存，已存入手机的内容会保留", viewModel.state.value.announcement)
        assertEquals(1, repository.cancelCalls)
    }

    @Test fun quickSaveDeferredAndPermissionMessagesDoNotSuggestArchiveFolder() = runTest(dispatcher) {
        val quick = job("job-1", JobPurpose.QUICK_SAVE, JobState.READY)
        val repository = FakeRepository(currentJob = quick).apply {
            resumeResult = ArchiveTaskActionResult.SchedulingDeferred
        }
        val viewModel = ArchiveTaskViewModel(repository)

        viewModel.resume("job-1")
        advanceUntilIdle()
        assertEquals(
            "保存已就绪，但系统刚才没有启动。请点“重新启动保存”。",
            viewModel.state.value.announcement,
        )

        repository.rescheduleResult = ArchiveTaskActionResult.StoragePermissionRequired
        viewModel.reschedule("job-1")
        advanceUntilIdle()
        assertEquals(
            "系统相册或下载目录暂时无法访问，请检查手机存储后重试",
            viewModel.state.value.announcement,
        )

        repository.rescheduleResult = ArchiveTaskActionResult.ResourceBlocked(
            ResourcePauseReason.PERMISSION_REQUIRED,
        )
        viewModel.reschedule("job-1")
        advanceUntilIdle()
        val message = viewModel.state.value.announcement.orEmpty()
        assertTrue(message.contains("系统相册或下载目录"))
        assertTrue(!message.contains("归档"))
        assertTrue(!message.contains("选择文件夹"))
    }

    @Test fun reauthorizationDelegatesSelectedTreeAndReportsRecoveredTask() = runTest(dispatcher) {
        val recovered = job("job-1", state = JobState.READY)
        val repository = FakeRepository(currentJob = recovered).apply {
            reauthorizeResult = ArchiveTaskActionResult.Updated(recovered)
        }
        val viewModel = ArchiveTaskViewModel(repository)
        val target = TestUri("content://provider/tree/new")

        viewModel.reauthorizeStorage("job-1", target)
        advanceUntilIdle()

        assertEquals("job-1" to target, repository.reauthorization)
        assertEquals("已恢复，正在等待系统启动保存", viewModel.state.value.announcement)
    }

    private class FakeRepository(
        private val historyRows: List<ArchiveTaskSummaryData> = emptyList(),
        private val currentJob: ExportJobEntity? = null,
    ) : ArchiveTaskRepository {
        val recent = MutableStateFlow<List<ArchiveTaskSummaryData>>(emptyList())
        val detail = MutableStateFlow<ArchiveTaskDetailData?>(null)
        val recentFlows = ArrayDeque<Flow<List<ArchiveTaskSummaryData>>>()
        val detailFlows = ArrayDeque<Flow<ArchiveTaskDetailData?>>()
        var detailObserveCalls = 0
        var historyFailuresRemaining = 0
        val pauseResult = CompletableDeferred<ArchiveTaskActionResult>()
        val retryResult = CompletableDeferred<ArchiveTaskActionResult>()
        var resumeResult: ArchiveTaskActionResult = ArchiveTaskActionResult.Stale
        var rescheduleResult: ArchiveTaskActionResult = ArchiveTaskActionResult.Stale
        var cancelResult: ArchiveTaskActionResult = ArchiveTaskActionResult.Stale
        var reauthorizeResult: ArchiveTaskActionResult = ArchiveTaskActionResult.Stale
        var reauthorization: Pair<String, Uri>? = null
        var cancelCalls: Int = 0
        override fun observeRecent(limit: Int): Flow<List<ArchiveTaskSummaryData>> =
            recentFlows.removeFirstOrNull() ?: recent
        override suspend fun loadHistoryPage(after: ArchiveHistoryCursor?, limit: Int): ArchiveHistoryPage {
            if (historyFailuresRemaining > 0) {
                historyFailuresRemaining -= 1
                error("history unavailable")
            }
            val start = if (after == null) 0 else historyRows.indexOfFirst { it.jobId == after.jobId } + 1
            val rows = historyRows.drop(start).take(limit)
            return ArchiveHistoryPage(
                rows,
                rows.lastOrNull()?.summary?.let { ArchiveHistoryCursor(it.createdAtEpochMillis, it.jobId) },
                start + rows.size < historyRows.size,
            )
        }
        override fun observeDetail(jobId: String): Flow<ArchiveTaskDetailData?> {
            detailObserveCalls += 1
            return detailFlows.removeFirstOrNull() ?: detail
        }
        override suspend fun get(jobId: String): ExportJobEntity? = currentJob?.takeIf { it.jobId == jobId }
        override suspend fun pause(jobId: String) = pauseResult.await()
        override suspend fun resume(jobId: String) = resumeResult
        override suspend fun reschedule(jobId: String) = rescheduleResult
        override suspend fun cancel(jobId: String): ArchiveTaskActionResult {
            cancelCalls += 1
            return cancelResult
        }
        override suspend fun retryFailed(jobId: String) = retryResult.await()
        override suspend fun reauthorizeStorage(jobId: String, targetTreeUri: Uri): ArchiveTaskActionResult {
            reauthorization = jobId to targetTreeUri
            return reauthorizeResult
        }
    }

    private class SequencedQuickSaveResults(
        vararg flows: Flow<List<com.wangzexiang.quncang.ui.quicksave.QuickSaveResultItem>>,
    ) : com.wangzexiang.quncang.ui.quicksave.QuickSaveResultRepository {
        private val flows = ArrayDeque(flows.toList())
        var observeCalls = 0
        override fun observe(jobId: String): Flow<List<com.wangzexiang.quncang.ui.quicksave.QuickSaveResultItem>> {
            observeCalls += 1
            return flows.removeFirstOrNull() ?: flowOf(emptyList())
        }
    }

    private companion object {
        fun job(
            id: String,
            purpose: JobPurpose = JobPurpose.ARCHIVE,
            state: JobState = JobState.READY,
        ) = ExportJobEntity(
            jobId = id,
            accountLocalId = "account",
            chatId = 1,
            includedTypeFlags = 1,
            encryptedTargetTreeUri = EncryptedValue.fromCiphertext(byteArrayOf(1)),
            jobPurpose = purpose,
            outputMode = OutputMode.FOLDER_ONLY,
            state = state,
            createdAtEpochMillis = 1,
            updatedAtEpochMillis = 1,
        )

        fun summary(index: Int): ArchiveTaskSummaryData {
            val id = "job-${index.toString().padStart(4, '0')}"
            return ArchiveTaskSummaryData(
                JobResultSummary(
                    jobId = id,
                    parentJobId = null,
                    encryptedChatTitle = null,
                    state = JobState.COMPLETED,
                    scannedItems = 1,
                    copiedItems = 1,
                    failedItems = 0,
                    expectedBytes = 1,
                    copiedBytes = 1,
                    retryableFailedItems = 0,
                    publishedArtifactCount = 3,
                    createdAtEpochMillis = 10_000L - index,
                    updatedAtEpochMillis = 10_000L - index,
                ),
                "群聊 $index",
            )
        }
    }
}
