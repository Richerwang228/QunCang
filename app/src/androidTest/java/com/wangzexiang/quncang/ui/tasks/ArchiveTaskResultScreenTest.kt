package com.wangzexiang.quncang.ui.tasks

import androidx.compose.material3.MaterialTheme
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.width
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertCountEquals
import androidx.compose.ui.test.hasProgressBarRangeInfo
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.dp
import com.wangzexiang.quncang.jobs.JobResultVerdict
import com.wangzexiang.quncang.jobs.db.dao.DownloadResultAggregate
import com.wangzexiang.quncang.jobs.db.dao.JobResultDetail
import com.wangzexiang.quncang.jobs.db.dao.JobResultSummary
import com.wangzexiang.quncang.jobs.db.entity.ExportJobEntity
import com.wangzexiang.quncang.jobs.model.JobState
import com.wangzexiang.quncang.jobs.model.JobPurpose
import com.wangzexiang.quncang.jobs.model.FailureCode
import com.wangzexiang.quncang.jobs.model.ResourcePauseReason
import com.wangzexiang.quncang.jobs.model.ExecutionStopReason
import com.wangzexiang.quncang.jobs.security.EncryptedValue
import com.wangzexiang.quncang.storage.OutputMode
import java.util.concurrent.atomic.AtomicInteger
import androidx.compose.ui.semantics.ProgressBarRangeInfo
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test

@OptIn(androidx.compose.material3.ExperimentalMaterial3Api::class)
class ArchiveTaskResultScreenTest {
    @get:Rule val composeRule = createComposeRule()

    @Test fun completeResultOpensAndBackButtonWorks() {
        val opened = AtomicInteger()
        val backed = AtomicInteger()
        setScreen(
            state(JobState.COMPLETED, JobResultVerdict.COMPLETE),
            onBack = backed::incrementAndGet,
            onOpen = { opened.incrementAndGet() },
        )

        composeRule.onNodeWithText("保存已完成").assertIsDisplayed()
        composeRule.onNodeWithText("打开保存文件夹").assertIsDisplayed().performClick()
        composeRule.onNodeWithText("返回").performClick()
        assertEquals(1, opened.get())
        assertEquals(1, backed.get())
    }

    @Test fun partialResultOffersFailedOnlyRetry() {
        val retried = AtomicInteger()
        setScreen(
            state(
                JobState.PARTIAL,
                JobResultVerdict.PARTIAL,
                retryable = 2,
                networkMediaFailures = 1,
                integrityMediaFailures = 1,
            ),
            onRetry = { retried.incrementAndGet() },
        )
        composeRule.onNodeWithText("部分内容已保存").assertIsDisplayed()
        composeRule.onNodeWithText("查看详细原因").performScrollTo().performClick()
        composeRule.onNodeWithText("媒体失败原因：文件不完整（1 项）").performScrollTo().assertIsDisplayed()
        composeRule.onNodeWithText("媒体失败原因：网络中断（1 项）").performScrollTo().assertIsDisplayed()
        composeRule.onNodeWithText("只重试失败的 2 项").performScrollTo().performClick()
        assertEquals(1, retried.get())
    }

    @Test fun failedResultDoesNotClaimVerifiedOutputButCanRetry() {
        setScreen(state(JobState.FAILED, JobResultVerdict.NO_VERIFIED_RESULT, retryable = 1))
        composeRule.onNodeWithText("还没有可打开的结果").assertIsDisplayed()
        composeRule.onNodeWithText("只重试失败的 1 项").performScrollTo().assertIsDisplayed()
    }

    @Test fun pausedResultOffersResume() {
        setScreen(state(JobState.PAUSED_USER, JobResultVerdict.IN_PROGRESS))
        composeRule.onNodeWithText("已暂停").assertIsDisplayed()
        composeRule.onNodeWithText("继续任务").performScrollTo().assertIsDisplayed()
    }

    @Test fun setupOwnedCheckpointReturnsToArchiveSetupInsteadOfOfferingDeadResume() {
        val continued = AtomicInteger()
        setScreen(
            state(
                JobState.INTERRUPTED,
                JobResultVerdict.IN_PROGRESS,
                resumeFrom = JobState.SCANNING,
            ),
            onContinueSetup = { continued.incrementAndGet() },
        )

        composeRule.onNodeWithText("返回群聊保存继续").performScrollTo().performClick()
        composeRule.onNodeWithText("继续任务").assertDoesNotExist()
        assertEquals(1, continued.get())
    }

    @Test fun lostArchiveFolderOffersReauthorizationInsteadOfDeadEndResume() {
        val reauthorized = AtomicInteger()
        setScreen(
            state(JobState.PAUSED_PERMISSION, JobResultVerdict.IN_PROGRESS).let { current ->
                current.copy(detail = current.detail?.copy(needsStorageReauthorization = true))
            },
            onReauthorizeStorage = { reauthorized.incrementAndGet() },
        )

        composeRule.onNodeWithText("重新授权保存文件夹").performScrollTo().performClick()
        composeRule.onNodeWithText("原保存位置已无法访问；已下载的进度不会丢失。").assertIsDisplayed()
        composeRule.onNodeWithText("继续任务").assertDoesNotExist()
        assertEquals(1, reauthorized.get())
    }

    @Test fun detailShowsDecryptedTitleOutputModeAndActionableReasons() {
        setScreen(
            state(
                JobState.PAUSED_RESOURCE,
                JobResultVerdict.IN_PROGRESS,
                outputMode = OutputMode.FOLDER_AND_ZIP,
                failure = FailureCode.STORAGE_FULL,
                pause = ResourcePauseReason.THERMAL,
                stop = ExecutionStopReason.CONSTRAINTS,
            ),
        )
        composeRule.onNodeWithText("测试群聊").assertIsDisplayed()
        composeRule.onNodeWithText("输出方式：文件夹 + ZIP").assertDoesNotExist()
        composeRule.onNodeWithText("查看详细原因").performScrollTo().performClick()
        composeRule.onNodeWithText("输出方式：文件夹 + ZIP").performScrollTo().assertIsDisplayed()
        composeRule.onNodeWithText("失败分类：存储空间不足").performScrollTo().assertIsDisplayed()
        composeRule.onNodeWithText("等待原因：手机温度较高，请等待降温。").performScrollTo().assertIsDisplayed()
        composeRule.onNodeWithText("上次停止：设备条件不符合任务设置。").performScrollTo().assertIsDisplayed()
    }

    @Test fun detailReadFailureOffersRetryInsteadOfClaimingTaskIsMissing() {
        val retried = AtomicInteger()
        setScreen(
            ArchiveTasksUiState(
                recentLoading = false,
                detailError = true,
                detailNotFound = false,
            ),
            onRetryDetail = retried::incrementAndGet,
        )

        composeRule.onNodeWithText("暂时无法读取这个任务，你的文件和进度不会受影响。").assertIsDisplayed()
        composeRule.onNodeWithText("这个任务已不在当前账号中，可能已被清理。").assertDoesNotExist()
        composeRule.onNodeWithText("重试").performClick()
        assertEquals(1, retried.get())
    }

    @Test fun quickSaveItemFailureIsRetryableWhileItemDetailsStayCollapsedByDefault() {
        val retried = AtomicInteger()
        setScreen(
            state(
                JobState.COMPLETED,
                JobResultVerdict.COMPLETE,
                purpose = JobPurpose.QUICK_SAVE,
            ).copy(quickSaveItemsError = true),
            onRetryQuickSaveItems = retried::incrementAndGet,
        )

        composeRule.onNodeWithText("查看每项结果").performScrollTo().assertIsDisplayed()
        composeRule.onNodeWithText("暂时无法读取每项保存结果。").performScrollTo().assertIsDisplayed()
        composeRule.onNodeWithText("重试").performScrollTo().performClick()
        assertEquals(1, retried.get())
    }

    @Test fun readySchedulingFailureOffersMatchingRescheduleAction() {
        val retried = AtomicInteger()
        setScreen(
            state(JobState.READY, JobResultVerdict.IN_PROGRESS).copy(
                schedulingDeferredJobId = "job-1",
            ),
            onReschedule = { retried.incrementAndGet() },
        )
        composeRule.onNodeWithText("重新开始保存").performScrollTo().performClick()
        assertEquals(1, retried.get())
    }

    @Test fun quickSaveUsesPlainSaveAndOpenWording() {
        setScreen(
            state(
                JobState.COMPLETED,
                JobResultVerdict.COMPLETE,
                purpose = JobPurpose.QUICK_SAVE,
            ),
        )

        composeRule.onNodeWithText("保存详情").assertIsDisplayed()
        composeRule.onNodeWithText("保存已完成").assertIsDisplayed()
        composeRule.onNodeWithText("保存到系统相册/下载目录").performScrollTo().assertIsDisplayed()
        composeRule.onNodeWithText("查看已保存内容").performScrollTo().assertIsDisplayed()
    }

    @Test fun quickSaveSchedulingFailureSaysRestartSave() {
        setScreen(
            state(
                JobState.READY,
                JobResultVerdict.IN_PROGRESS,
                purpose = JobPurpose.QUICK_SAVE,
            ).copy(schedulingDeferredJobId = "job-1"),
        )

        composeRule.onNodeWithText("重新启动保存").performScrollTo().assertIsDisplayed()
    }

    @Test fun quickSaveCancelRequiresExplicitConfirmation() {
        val cancelled = AtomicInteger()
        setScreen(
            state(
                JobState.DOWNLOADING,
                JobResultVerdict.IN_PROGRESS,
                purpose = JobPurpose.QUICK_SAVE,
            ),
            onCancel = { cancelled.incrementAndGet() },
        )

        composeRule.onNodeWithText("取消保存").performScrollTo().performClick()
        assertEquals(0, cancelled.get())
        composeRule.onNodeWithText("取消这次保存？").assertIsDisplayed()
        composeRule.onNodeWithText(
            "取消后不会再继续保存；已经保存到系统相册或下载目录的内容会保留。",
        ).assertIsDisplayed()
        composeRule.onNodeWithText("继续保存").performClick()
        assertEquals(0, cancelled.get())

        composeRule.onNodeWithText("取消保存").performScrollTo().performClick()
        composeRule.onNodeWithText("确认取消保存").performClick()
        assertEquals(1, cancelled.get())
    }

    @Test fun archiveCancelExplainsExportedFilesAreKept() {
        val cancelled = AtomicInteger()
        setScreen(
            state(JobState.DOWNLOADING, JobResultVerdict.IN_PROGRESS),
            onCancel = { cancelled.incrementAndGet() },
        )

        composeRule.onNodeWithText("取消任务").performScrollTo().performClick()
        assertEquals(0, cancelled.get())
        composeRule.onNodeWithText("取消群聊保存？").assertIsDisplayed()
        composeRule.onNodeWithText("取消后不会再继续处理；已经导出的文件会保留。").assertIsDisplayed()
        composeRule.onNodeWithText("确认取消保存").performClick()
        assertEquals(1, cancelled.get())
    }

    @Test fun activeDetailShowsSettledMediaPercentageAndBackgroundHint() {
        setScreen(
            state(
                JobState.DOWNLOADING,
                JobResultVerdict.IN_PROGRESS,
                scannedItems = 8,
                totalItems = 4,
                successfulItems = 2,
                failedItems = 1,
                pendingItems = 1,
            ),
        )

        composeRule.onNodeWithText("正在下载").assertIsDisplayed()
        composeRule.onNodeWithText("已完成 3 / 4 项（75%）").performScrollTo().assertIsDisplayed()
        composeRule.onAllNodes(hasProgressBarRangeInfo(ProgressBarRangeInfo(0.75f, 0f..1f)))
            .assertCountEquals(1)
        composeRule.onNodeWithText("可以锁屏或切换应用，任务会继续").performScrollTo().assertIsDisplayed()
        composeRule.onNodeWithText("已写入 1.0 KB").performScrollTo().assertIsDisplayed()
    }

    @Test fun unknownMediaTotalShowsOnlyCompletedCountWithoutFakePercentage() {
        setScreen(
            state(
                JobState.SCANNING,
                JobResultVerdict.IN_PROGRESS,
                scannedItems = 3,
                totalItems = 0,
                successfulItems = 0,
                failedItems = 0,
                pendingItems = 0,
            ),
        )

        composeRule.onNodeWithText("已完成 0 项").performScrollTo().assertIsDisplayed()
        composeRule.onAllNodes(hasProgressBarRangeInfo(ProgressBarRangeInfo(0f, 0f..1f)))
            .assertCountEquals(0)
    }

    @Test fun recentCardShowsRealSettledProgressAndSurvivesLargeText() {
        val summary = JobResultSummary(
            jobId = "job-summary", parentJobId = null, encryptedChatTitle = null,
            state = JobState.DOWNLOADING, scannedItems = 10, copiedItems = 4, failedItems = 1,
            expectedBytes = 4096, copiedBytes = 2048, retryableFailedItems = 0,
            publishedArtifactCount = 0, createdAtEpochMillis = 1, updatedAtEpochMillis = 1,
        )
        composeRule.setContent {
            CompositionLocalProvider(LocalDensity provides Density(density = 1f, fontScale = 2f)) {
                Box(Modifier.width(240.dp)) {
                    MaterialTheme {
                        RecentArchiveTasks(
                            state = ArchiveTasksUiState(
                                recent = listOf(ArchiveTaskSummaryData(summary, "很长的测试群聊名称")),
                                recentLoading = false,
                            ),
                            onTask = {}, onHistory = {},
                        )
                    }
                }
            }
        }

        composeRule.onNodeWithText("正在下载").assertIsDisplayed()
        composeRule.onNodeWithText("已完成 5 / 10 项（50%）").assertIsDisplayed()
        composeRule.onNodeWithText("已写入 2.0 KB").assertIsDisplayed()
        composeRule.onNodeWithText("可以锁屏或切换应用，任务会继续").assertIsDisplayed()
        composeRule.onAllNodes(hasProgressBarRangeInfo(ProgressBarRangeInfo(0.5f, 0f..1f)))
            .assertCountEquals(1)
    }

    @Test fun recentReadFailureHasAnInPlaceRetryAction() {
        val retried = AtomicInteger()
        composeRule.setContent {
            MaterialTheme {
                RecentArchiveTasks(
                    state = ArchiveTasksUiState(recentLoading = false, recentError = true),
                    onTask = {},
                    onHistory = {},
                    onRetry = retried::incrementAndGet,
                )
            }
        }

        composeRule.onNodeWithText("暂时无法读取最近进度。").assertIsDisplayed()
        composeRule.onNodeWithText("重试").performClick()
        assertEquals(1, retried.get())
    }

    @Test fun loadMoreFailureKeepsAlreadyLoadedHistoryRowsAndOffersRetry() {
        val retried = AtomicInteger()
        val summary = JobResultSummary(
            jobId = "history-job", parentJobId = null, encryptedChatTitle = null,
            state = JobState.COMPLETED, scannedItems = 1, copiedItems = 1, failedItems = 0,
            expectedBytes = 1024, copiedBytes = 1024, retryableFailedItems = 0,
            publishedArtifactCount = 1, createdAtEpochMillis = 1, updatedAtEpochMillis = 1,
        )
        composeRule.setContent {
            MaterialTheme {
                ArchiveHistoryScreen(
                    state = ArchiveTasksUiState(
                        recentLoading = false,
                        history = listOf(ArchiveTaskSummaryData(summary, "已保留的群聊")),
                        historyError = true,
                    ),
                    onBack = {}, onTask = {}, onLoadMore = {}, onRetry = retried::incrementAndGet,
                )
            }
        }

        composeRule.onNodeWithText("已保留的群聊").assertIsDisplayed()
        composeRule.onNodeWithText("上面已显示的记录仍会保留", substring = true).assertIsDisplayed()
        composeRule.onNodeWithText("重试").performClick()
        assertEquals(1, retried.get())
    }

    private fun setScreen(
        state: ArchiveTasksUiState,
        onBack: () -> Unit = {},
        onOpen: (String) -> Unit = {},
        onReschedule: (String) -> Unit = {},
        onCancel: (String) -> Unit = {},
        onReauthorizeStorage: (String) -> Unit = {},
        onRetryDetail: () -> Unit = {},
        onRetryQuickSaveItems: () -> Unit = {},
        onContinueSetup: () -> Unit = {},
        onRetry: (String) -> Unit = {},
    ) {
        composeRule.setContent {
            MaterialTheme {
                ArchiveTaskResultScreen(
                    state = state,
                    onBack = onBack,
                    onPause = {}, onResume = {}, onReschedule = onReschedule,
                    onCancel = onCancel, onRetry = onRetry, onOpen = onOpen,
                    onReauthorizeStorage = onReauthorizeStorage,
                    onRetryDetail = onRetryDetail,
                    onRetryQuickSaveItems = onRetryQuickSaveItems,
                    onContinueSetup = onContinueSetup,
                )
            }
        }
    }

    private fun state(
        jobState: JobState,
        verdict: JobResultVerdict,
        retryable: Long = 0,
        outputMode: OutputMode = OutputMode.FOLDER_ONLY,
        failure: FailureCode? = null,
        pause: ResourcePauseReason? = null,
        stop: ExecutionStopReason? = null,
        networkMediaFailures: Long = 0,
        integrityMediaFailures: Long = 0,
        scannedItems: Long = 3,
        totalItems: Long = 3,
        successfulItems: Long = if (jobState == JobState.FAILED) 0 else 1,
        failedItems: Long = retryable,
        pendingItems: Long = if (jobState == JobState.PAUSED_USER) 2 else 0,
        purpose: JobPurpose = JobPurpose.ARCHIVE,
        resumeFrom: JobState? = null,
    ): ArchiveTasksUiState {
        val job = ExportJobEntity(
            jobId = "job-1", accountLocalId = "account", chatId = 1,
            includedTypeFlags = 1,
            encryptedTargetTreeUri = EncryptedValue.fromCiphertext(byteArrayOf(1)),
            jobPurpose = purpose, outputMode = outputMode, state = jobState,
            resumeFromState = resumeFrom,
            scannedItems = scannedItems,
            copiedBytes = 1024,
            lastFailureCode = failure, resourcePauseReason = pause, lastStopReason = stop,
            createdAtEpochMillis = 1, updatedAtEpochMillis = 1,
        )
        return ArchiveTasksUiState(
            detail = ArchiveTaskDetailData(
                detail = JobResultDetail(job, totalItems, retryable, 3, 0),
                downloads = DownloadResultAggregate(
                    totalItems = totalItems, pendingItems = pendingItems,
                    successfulItems = successfulItems,
                    failedItems = failedItems, missingItems = 0, partialItems = 0,
                    downloadedBytes = 1024, actualBytes = 1024, unverifiedSuccessfulItems = 0,
                    networkFailureItems = networkMediaFailures,
                    integrityFailureItems = integrityMediaFailures,
                ),
                artifacts = emptyList(), retryChildren = emptyList(), verdict = verdict,
                chatTitle = "测试群聊",
            ),
            recentLoading = false,
        )
    }
}
