package com.wangzexiang.quncang.ui.tasks

import android.net.Uri
import androidx.lifecycle.ViewModel
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.viewModelScope
import com.wangzexiang.quncang.background.AppJobDatabaseRuntime
import com.wangzexiang.quncang.jobs.model.ResourcePauseReason
import com.wangzexiang.quncang.jobs.model.JobPurpose
import com.wangzexiang.quncang.jobs.model.JobState
import com.wangzexiang.quncang.ui.quicksave.QuickSaveResultItem
import com.wangzexiang.quncang.ui.quicksave.QuickSaveResultRepository
import com.wangzexiang.quncang.ui.quicksave.RoomQuickSaveResultRepository
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.catch
import kotlinx.coroutines.launch

internal data class ArchiveTasksUiState(
    val recent: List<ArchiveTaskSummaryData> = emptyList(),
    val recentLoading: Boolean = true,
    val recentError: Boolean = false,
    val history: List<ArchiveTaskSummaryData> = emptyList(),
    val historyLoading: Boolean = false,
    val historyError: Boolean = false,
    val historyCanLoadMore: Boolean = true,
    val detail: ArchiveTaskDetailData? = null,
    val detailLoading: Boolean = false,
    val detailError: Boolean = false,
    val detailNotFound: Boolean = false,
    val busyJobId: String? = null,
    val openingJobId: String? = null,
    val quickSaveItems: List<QuickSaveResultItem> = emptyList(),
    val quickSaveItemsLoading: Boolean = false,
    val quickSaveItemsError: Boolean = false,
    val openingQuickSaveItem: QuickSaveOpenKey? = null,
    val schedulingDeferredJobId: String? = null,
    val announcement: String? = null,
    val announcementVersion: Long = 0,
    val navigateToJobId: String? = null,
)

internal class QuickSaveOpenKey(
    val jobId: String,
    val chatId: Long,
    val messageId: Long,
) {
    override fun equals(other: Any?): Boolean = other is QuickSaveOpenKey &&
        jobId == other.jobId && chatId == other.chatId && messageId == other.messageId
    override fun hashCode(): Int = 31 * (31 * jobId.hashCode() + chatId.hashCode()) + messageId.hashCode()
    override fun toString(): String = "QuickSaveOpenKey(<redacted>)"
}

internal class ArchiveTaskViewModel(
    private val repository: ArchiveTaskRepository,
    private val quickSaveResults: QuickSaveResultRepository = QuickSaveResultRepository.Empty,
) : ViewModel() {
    private val mutableState = MutableStateFlow(ArchiveTasksUiState())
    val state: StateFlow<ArchiveTasksUiState> = mutableState.asStateFlow()
    private var historyCursor: ArchiveHistoryCursor? = null
    private var recentJob: Job? = null
    private var historyJob: Job? = null
    private var detailJob: Job? = null
    private var quickSaveItemsJob: Job? = null
    private var selectedJobId: String? = null

    init { observeRecent() }

    fun loadHistory(reset: Boolean = false) {
        if (reset) historyCursor = null
        historyJob?.cancel()
        mutableState.value = mutableState.value.copy(
            history = if (reset) emptyList() else mutableState.value.history,
            historyLoading = true,
            historyError = false,
            historyCanLoadMore = true,
        )
        historyJob = viewModelScope.launch {
            try {
                val page = repository.loadHistoryPage(historyCursor, HISTORY_PAGE_SIZE)
                val existing = if (historyCursor == null) emptyList() else mutableState.value.history
                val merged = (existing + page.rows).distinctBy(ArchiveTaskSummaryData::jobId)
                historyCursor = page.nextCursor ?: historyCursor
                mutableState.value = mutableState.value.copy(
                    history = merged,
                    historyLoading = false,
                    historyError = false,
                    historyCanLoadMore = page.canLoadMore,
                )
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (_: Throwable) {
                mutableState.value = mutableState.value.copy(historyLoading = false, historyError = true)
            }
        }
    }

    fun loadMoreHistory() {
        if (mutableState.value.historyLoading || !mutableState.value.historyCanLoadMore) return
        loadHistory()
    }

    fun retryRecent() = observeRecent()

    fun retryHistory() {
        if (mutableState.value.historyLoading) return
        loadHistory(reset = mutableState.value.history.isEmpty())
    }

    fun selectJob(jobId: String) {
        if (jobId.isBlank()) return
        selectedJobId = jobId
        mutableState.value = mutableState.value.copy(
            detail = null, detailLoading = true, detailError = false, detailNotFound = false,
            quickSaveItems = emptyList(), quickSaveItemsLoading = true, quickSaveItemsError = false,
            openingJobId = mutableState.value.openingJobId?.takeIf { it == jobId },
            openingQuickSaveItem = mutableState.value.openingQuickSaveItem?.takeIf { it.jobId == jobId },
        )
        observeDetail(jobId)
        observeQuickSaveItems(jobId)
    }

    fun retryDetail() {
        selectedJobId?.let(::observeDetail)
    }

    fun retryQuickSaveItems() {
        selectedJobId?.let(::observeQuickSaveItems)
    }

    private fun observeDetail(jobId: String) {
        detailJob?.cancel()
        mutableState.value = mutableState.value.copy(
            detailLoading = mutableState.value.detail == null,
            detailError = false,
            detailNotFound = false,
        )
        detailJob = viewModelScope.launch {
            repository.observeDetail(jobId)
                .catch {
                    if (selectedJobId != jobId) return@catch
                    mutableState.value = mutableState.value.copy(
                        detailLoading = false,
                        detailError = true,
                        detailNotFound = false,
                    )
                }
                .collect { detail ->
                    if (selectedJobId != jobId) return@collect
                    mutableState.value = mutableState.value.copy(
                        detail = detail,
                        detailLoading = false,
                        detailError = false,
                        detailNotFound = detail == null,
                    )
                }
        }
    }

    private fun observeQuickSaveItems(jobId: String) {
        quickSaveItemsJob?.cancel()
        mutableState.value = mutableState.value.copy(
            quickSaveItemsLoading = mutableState.value.quickSaveItems.isEmpty(),
            quickSaveItemsError = false,
        )
        quickSaveItemsJob = viewModelScope.launch {
            quickSaveResults.observe(jobId)
                .catch {
                    if (selectedJobId != jobId) return@catch
                    mutableState.value = mutableState.value.copy(
                        quickSaveItemsLoading = false,
                        quickSaveItemsError = true,
                    )
                }
                .collect { items ->
                    if (selectedJobId != jobId) return@collect
                    mutableState.value = mutableState.value.copy(
                        quickSaveItems = items,
                        quickSaveItemsLoading = false,
                        quickSaveItemsError = false,
                    )
                }
        }
    }

    fun clearSelectedJob(expectedJobId: String? = null) {
        if (expectedJobId != null && selectedJobId != expectedJobId) return
        selectedJobId = null
        detailJob?.cancel()
        detailJob = null
        quickSaveItemsJob?.cancel()
        quickSaveItemsJob = null
        mutableState.value = mutableState.value.copy(
            detail = null, detailLoading = false, detailError = false, detailNotFound = false,
            quickSaveItems = emptyList(), quickSaveItemsLoading = false, quickSaveItemsError = false,
            openingQuickSaveItem = null,
        )
    }

    fun pause(jobId: String) = act(jobId) { repository.pause(jobId) }
    fun resume(jobId: String) = act(jobId) { repository.resume(jobId) }
    fun reschedule(jobId: String) = act(jobId) { repository.reschedule(jobId) }
    fun cancel(jobId: String) = act(jobId) { repository.cancel(jobId) }
    fun retryFailed(jobId: String) = act(jobId) { repository.retryFailed(jobId) }
    fun reauthorizeStorage(jobId: String, targetTreeUri: Uri) =
        act(jobId) { repository.reauthorizeStorage(jobId, targetTreeUri) }

    fun beginOpen(jobId: String): Boolean {
        if (jobId.isBlank() || selectedJobId != jobId || mutableState.value.openingJobId != null) return false
        mutableState.value = mutableState.value.copy(openingJobId = jobId)
        return true
    }

    fun finishOpen(jobId: String, message: String) {
        if (mutableState.value.openingJobId != jobId) return
        mutableState.value = mutableState.value.copy(
            openingJobId = null,
            announcement = message,
            announcementVersion = mutableState.value.announcementVersion + 1,
        )
    }

    fun beginOpenQuickSaveItem(jobId: String, chatId: Long, messageId: Long): Boolean {
        if (jobId.isBlank() || selectedJobId != jobId || mutableState.value.openingJobId != null ||
            mutableState.value.openingQuickSaveItem != null
        ) return false
        mutableState.value = mutableState.value.copy(
            openingQuickSaveItem = QuickSaveOpenKey(jobId, chatId, messageId),
        )
        return true
    }

    fun finishOpenQuickSaveItem(
        jobId: String,
        chatId: Long,
        messageId: Long,
        message: String,
    ) {
        if (mutableState.value.openingQuickSaveItem != QuickSaveOpenKey(jobId, chatId, messageId)) return
        mutableState.value = mutableState.value.copy(
            openingQuickSaveItem = null,
            announcement = message,
            announcementVersion = mutableState.value.announcementVersion + 1,
        )
    }

    fun consumeNavigation() {
        mutableState.value = mutableState.value.copy(navigateToJobId = null)
    }

    fun clearAnnouncement() {
        mutableState.value = mutableState.value.copy(announcement = null)
    }

    fun announce(message: String) {
        mutableState.value = mutableState.value.copy(
            announcement = message,
            announcementVersion = mutableState.value.announcementVersion + 1,
        )
    }

    private fun observeRecent() {
        recentJob?.cancel()
        mutableState.value = mutableState.value.copy(
            recentLoading = mutableState.value.recent.isEmpty(),
            recentError = false,
        )
        recentJob = viewModelScope.launch {
            repository.observeRecent()
                .catch {
                    mutableState.value = mutableState.value.copy(
                        recentLoading = false, recentError = true,
                    )
                }
                .collect { rows ->
                    mutableState.value = mutableState.value.copy(
                        recent = rows, recentLoading = false, recentError = false,
                    )
                }
        }
    }

    private fun act(
        jobId: String,
        action: suspend () -> ArchiveTaskActionResult,
    ) {
        if (mutableState.value.busyJobId != null) return
        val selectionAtStart = selectedJobId
        mutableState.value = mutableState.value.copy(busyJobId = jobId)
        viewModelScope.launch {
            val purpose = resolvePurpose(jobId)
            val result = try {
                action()
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (_: Throwable) {
                ArchiveTaskActionResult.LocalDataUnavailable
            }
            val (message, destination) = result.toUserOutcome(purpose)
            val deferredJobId = when (result) {
                ArchiveTaskActionResult.SchedulingDeferred -> jobId
                is ArchiveTaskActionResult.RetryCreated -> if (result.scheduled) null else result.job.jobId
                is ArchiveTaskActionResult.Updated -> if (mutableState.value.schedulingDeferredJobId == jobId) null
                    else mutableState.value.schedulingDeferredJobId
                else -> mutableState.value.schedulingDeferredJobId
            }
            val current = mutableState.value
            val stillInOriginatingContext = selectedJobId == selectionAtStart
            mutableState.value = current.copy(
                busyJobId = current.busyJobId?.takeUnless { it == jobId },
                schedulingDeferredJobId = if (stillInOriginatingContext) {
                    deferredJobId
                } else {
                    current.schedulingDeferredJobId
                },
                announcement = if (stillInOriginatingContext) message else current.announcement,
                announcementVersion = if (stillInOriginatingContext) {
                    current.announcementVersion + 1
                } else {
                    current.announcementVersion
                },
                navigateToJobId = if (stillInOriginatingContext) destination else current.navigateToJobId,
            )
        }
    }

    private suspend fun resolvePurpose(jobId: String): JobPurpose {
        mutableState.value.detail?.detail?.job?.let { selected ->
            if (selected.jobId == jobId) return selected.jobPurpose
        }
        return try {
            repository.get(jobId)?.jobPurpose ?: JobPurpose.ARCHIVE
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: Throwable) {
            JobPurpose.ARCHIVE
        }
    }

    private fun ArchiveTaskActionResult.toUserOutcome(purpose: JobPurpose): Pair<String, String?> = when (this) {
        is ArchiveTaskActionResult.Updated -> when (job.state) {
            JobState.PAUSED_USER -> if (job.jobPurpose == JobPurpose.QUICK_SAVE) {
                "已暂停保存，进度已保留" to null
            } else "已暂停，进度已保留" to null
            JobState.CANCELLED -> if (job.jobPurpose == JobPurpose.QUICK_SAVE) {
                "已取消保存，已存入手机的内容会保留" to null
            } else "任务已取消，已导出的文件不会删除" to null
            JobState.READY -> if (job.jobPurpose == JobPurpose.QUICK_SAVE) {
                "已恢复，正在等待系统启动保存" to null
            } else "已恢复，正在等待系统启动保存" to null
            else -> "操作已确认" to null
        }
        is ArchiveTaskActionResult.RetryCreated -> if (scheduled) {
            "已建立仅包含失败媒体的重试任务" to job.jobId
        } else {
            "重试任务已保存，请保持应用在前台后再点恢复" to job.jobId
        }
        ArchiveTaskActionResult.NotFound -> "找不到该账号的任务，可能已清理或属于其他账号" to null
        ArchiveTaskActionResult.Stale -> "任务状态已变化，页面已按最新状态刷新" to null
        ArchiveTaskActionResult.AuthenticationRequired -> "需要重新登录 Telegram 后才能继续" to null
        ArchiveTaskActionResult.StoragePermissionRequired -> if (purpose == JobPurpose.QUICK_SAVE) {
            "系统相册或下载目录暂时无法访问，请检查手机存储后重试" to null
        } else "原保存位置已无权限，请重新选择文件夹" to null
        ArchiveTaskActionResult.GateApprovalRequired ->
            "保存前检查需要重新进行，请点继续任务" to null
        ArchiveTaskActionResult.RetryAlreadyRunning -> "这个任务已有一个重试任务在进行" to null
        ArchiveTaskActionResult.NothingToRetry -> "没有可重试的失败图片、视频或文件" to null
        is ArchiveTaskActionResult.RetrySourceUnavailable ->
            if (purpose == JobPurpose.QUICK_SAVE) {
                "有 $count 项缺少可重新保存的记录，请从 Telegram 再次分享消息" to null
            } else "有 $count 项缺少可安全重试的本地索引，请重新建立保存任务" to null
        ArchiveTaskActionResult.SchedulingDeferred -> if (purpose == JobPurpose.QUICK_SAVE) {
            "保存已就绪，但系统刚才没有启动。请点“重新启动保存”。" to null
        } else "任务已就绪，但系统未启动保存。请点“重新开始保存”。" to null
        ArchiveTaskActionResult.TargetChangeRequiresNewTask ->
            "原保存位置的记录不完整。请保留已有文件，再新建一个保存任务并选择文件夹。" to null
        is ArchiveTaskActionResult.ResourceBlocked -> reason.actionableMessage(purpose) to null
        ArchiveTaskActionResult.LocalDataUnavailable -> "暂时无法读取任务记录，请稍后重试" to null
    }

    private fun ResourcePauseReason.actionableMessage(purpose: JobPurpose): String = when (this) {
        ResourcePauseReason.NETWORK_POLICY -> "当前网络不符合任务设置，请连接可用 Wi-Fi 后重试"
        ResourcePauseReason.CHARGING_REQUIRED -> "请连接充电器后重试"
        ResourcePauseReason.THERMAL -> "手机温度较高，请等待降温后重试"
        ResourcePauseReason.STORAGE -> "手机剩余空间不足，请至少腾出 256 MB 后重试"
        ResourcePauseReason.GATE_EVIDENCE_EXPIRED ->
            "自动完整性检查需要重新确认，请点恢复任务"
        ResourcePauseReason.AUTH_REQUIRED -> "请重新登录 Telegram 后重试"
        ResourcePauseReason.PERMISSION_REQUIRED -> if (purpose == JobPurpose.QUICK_SAVE) {
            "系统相册或下载目录暂时无法访问，请检查手机存储后重试"
        } else "请重新授权保存文件夹"
        ResourcePauseReason.BACKEND_STOPPED, ResourcePauseReason.EXECUTION_DEADLINE ->
            "系统中断了上次运行，现在可以重试"
        ResourcePauseReason.UNKNOWN -> "暂时无法确认网络、充电或存储状态，请稍后重试"
    }

    internal class Factory(
        private val repository: ArchiveTaskRepository,
        private val quickSaveResults: QuickSaveResultRepository = QuickSaveResultRepository.Empty,
    ) : ViewModelProvider.Factory {
        @Suppress("UNCHECKED_CAST")
        override fun <T : ViewModel> create(modelClass: Class<T>): T =
            ArchiveTaskViewModel(repository, quickSaveResults) as T

        companion object {
            fun android(context: android.content.Context, accountLocalId: String): Factory {
                val database = AppJobDatabaseRuntime.get(context.applicationContext)
                return Factory(
                    AndroidArchiveTaskRepository(
                        context.applicationContext,
                        accountLocalId,
                        database,
                    ),
                    RoomQuickSaveResultRepository(database, accountLocalId),
                )
            }
        }
    }

    private companion object {
        const val HISTORY_PAGE_SIZE = 20
    }
}
