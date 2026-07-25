package com.wangzexiang.quncang.ui.tasks

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material3.Button
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Card
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBar
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import com.wangzexiang.quncang.jobs.JobResultVerdict
import com.wangzexiang.quncang.jobs.JobResultIntegrityReducer
import com.wangzexiang.quncang.jobs.db.dao.DownloadResultAggregate
import com.wangzexiang.quncang.jobs.model.ExecutionStopReason
import com.wangzexiang.quncang.jobs.model.FailureCode
import com.wangzexiang.quncang.jobs.model.ResourcePauseReason
import com.wangzexiang.quncang.storage.OutputMode
import com.wangzexiang.quncang.jobs.model.JobState
import com.wangzexiang.quncang.jobs.model.JobPurpose
import com.wangzexiang.quncang.jobs.model.JobTransitionPolicy
import com.wangzexiang.quncang.jobs.model.DownloadItemState
import com.wangzexiang.quncang.jobs.model.OutputArtifactKind
import com.wangzexiang.quncang.ui.quicksave.QuickSaveResultItem
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

@Composable
internal fun RecentArchiveTasks(
    state: ArchiveTasksUiState,
    onTask: (String) -> Unit,
    onHistory: () -> Unit,
    onRetry: () -> Unit = {},
    onUpdateArchive: (String) -> Unit = {},
) {
    Text("最近进度", style = MaterialTheme.typography.titleLarge)
    Spacer(Modifier.height(8.dp))
    when {
        state.recentLoading -> LoadingMessage("正在读取本地任务…")
        state.recentError -> RetryableMessage("暂时无法读取最近进度。", onRetry)
        state.recent.isEmpty() -> StatusMessage("还没有保存任务。可以从“快速保存”或“保存一个群聊”开始。")
        else -> state.recent.forEach { summary ->
            ArchiveTaskCard(summary, onClick = { onTask(summary.jobId) }, onUpdateArchive = onUpdateArchive)
            Spacer(Modifier.height(8.dp))
        }
    }
    TextButton(onClick = onHistory, modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp)) {
        Text("查看全部任务")
    }
}

@androidx.compose.material3.ExperimentalMaterial3Api
@Composable
internal fun ArchiveHistoryScreen(
    state: ArchiveTasksUiState,
    onBack: () -> Unit,
    onTask: (String) -> Unit,
    onLoadMore: () -> Unit,
    onRetry: () -> Unit = {},
    onUpdateArchive: (String) -> Unit = {},
) {
    BackHandler(onBack = onBack)
    Scaffold(topBar = {
        TopAppBar(title = { Text("保存任务") }, navigationIcon = {
            TextButton(onClick = onBack, modifier = Modifier.heightIn(min = 48.dp)) { Text("返回") }
        })
    }) { padding ->
        LazyColumn(
            Modifier.fillMaxSize().padding(padding).padding(horizontal = 16.dp),
            verticalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            if (state.history.isEmpty()) {
                if (state.historyError) {
                    item { RetryableMessage("暂时无法读取历史任务。", onRetry) }
                } else if (!state.historyLoading) {
                    item { StatusMessage("还没有历史任务。") }
                }
            } else {
                items(state.history, key = { it.jobId }) { row ->
                    ArchiveTaskCard(row, onClick = { onTask(row.jobId) }, onUpdateArchive = onUpdateArchive)
                }
                if (state.historyError) {
                    item { RetryableMessage("加载更多任务时中断了，上面已显示的记录仍会保留。", onRetry) }
                }
            }
            if (state.historyLoading) item { LoadingMessage("正在读取…") }
            if (!state.historyLoading && state.historyCanLoadMore && state.history.isNotEmpty()) {
                item {
                    OutlinedButton(
                        onClick = onLoadMore,
                        modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp),
                    ) { Text("加载更多") }
                }
            }
            item { Spacer(Modifier.height(16.dp)) }
        }
    }
}

@androidx.compose.material3.ExperimentalMaterial3Api
@Composable
internal fun ArchiveTaskResultScreen(
    state: ArchiveTasksUiState,
    onBack: () -> Unit,
    onPause: (String) -> Unit,
    onResume: (String) -> Unit,
    onReschedule: (String) -> Unit,
    onCancel: (String) -> Unit,
    onRetry: (String) -> Unit,
    onOpen: (String) -> Unit,
    onReauthorizeStorage: (String) -> Unit = {},
    onOpenQuickSaveItem: (String, Long, Long) -> Unit = { _, _, _ -> },
    onOpenArchiveArtifact: (String, String, OutputArtifactKind) -> Unit = { _, _, _ -> },
    onShareArchiveArtifact: (String, String, OutputArtifactKind) -> Unit = { _, _, _ -> },
    onShareArchiveVolumes: (String, List<String>) -> Unit = { _, _ -> },
    onRetryDetail: () -> Unit = {},
    onRetryQuickSaveItems: () -> Unit = {},
    onContinueSetup: () -> Unit = {},
    onDownloadSettings: () -> Unit = {},
    onUpdateArchive: (String) -> Unit = {},
    onNewArchive: () -> Unit = {},
) {
    BackHandler(onBack = onBack)
    val quickSave = state.detail?.detail?.job?.jobPurpose == JobPurpose.QUICK_SAVE
    var pendingCancelJobId by rememberSaveable { mutableStateOf<String?>(null) }
    var detailsExpanded by rememberSaveable { mutableStateOf(false) }
    var itemsExpanded by rememberSaveable { mutableStateOf(false) }
    pendingCancelJobId?.let { jobId ->
        CancelTaskConfirmationDialog(
            quickSave = quickSave,
            onDismiss = { pendingCancelJobId = null },
            onConfirm = {
                pendingCancelJobId = null
                onCancel(jobId)
            },
        )
    }
    Scaffold(topBar = {
        TopAppBar(title = { Text(if (quickSave) "保存详情" else "任务详情") }, navigationIcon = {
            TextButton(onClick = onBack, modifier = Modifier.heightIn(min = 48.dp)) { Text("返回") }
        })
    }) { padding ->
        val data = state.detail
        LazyColumn(
            Modifier.fillMaxSize().padding(padding).padding(horizontal = 20.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            when {
                state.detailLoading -> item { LoadingMessage("正在确认这个账号的任务…") }
                state.detailError -> item {
                    RetryableMessage("暂时无法读取这个任务，你的文件和进度不会受影响。", onRetryDetail)
                }
                state.detailNotFound || data == null -> item {
                    StatusMessage("这个任务已不在当前账号中，可能已被清理。")
                }
                else -> {
                    val job = data.detail.job
                    val hasArchiveSet = job.jobPurpose == JobPurpose.ARCHIVE &&
                        data.artifacts.any { it.artifactKey == JobResultIntegrityReducer.ARCHIVE_SET_ARTIFACT_KEY }
                    val validVolumeSet = hasArchiveSet && JobResultIntegrityReducer.hasValidIndependentVolumeSet(
                        job.archiveVolumePlanCount, data.volumes, data.artifacts,
                    )
                    item {
                        Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                            Text(data.chatTitle, style = MaterialTheme.typography.titleLarge)
                            Text(job.state.chineseLabel(), style = MaterialTheme.typography.headlineSmall)
                            Text(job.state.chineseExplanation(), color = MaterialTheme.colorScheme.onSurfaceVariant)
                            if (job.state in JobTransitionPolicy.activeStates) {
                                BackgroundContinuationHint(job.jobPurpose)
                            }
                        }
                    }
                    item { ResultVerdictCard(data.verdict, job.jobPurpose) }
                    if (job.jobPurpose == JobPurpose.ARCHIVE && job.seriesId != null &&
                        data.verdict == JobResultVerdict.COMPLETE
                    ) item {
                        Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                            Button(
                                onClick = { onUpdateArchive(job.jobId) },
                                modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp),
                            ) { Text("保存新增内容") }
                            OutlinedButton(
                                onClick = onNewArchive,
                                modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp),
                            ) { Text("重新选择并保存") }
                        }
                    }
                    item {
                        TaskPrimaryAction(
                            jobId = job.jobId,
                            purpose = job.jobPurpose,
                            state = job.state,
                            resumeFromState = job.resumeFromState,
                            verdict = data.verdict,
                            outputMode = job.outputMode,
                            retryable = data.detail.retryableFailedItems,
                            resourcePauseReason = job.resourcePauseReason,
                            busy = state.busyJobId != null || state.openingJobId != null,
                            openBusy = state.openingJobId == job.jobId,
                            schedulingDeferred = state.schedulingDeferredJobId == job.jobId,
                            needsStorageReauthorization = data.needsStorageReauthorization,
                            onPause = onPause,
                            onResume = onResume,
                            onReschedule = onReschedule,
                            onRetry = onRetry,
                            onOpen = onOpen,
                            onReauthorizeStorage = onReauthorizeStorage,
                            onContinueSetup = onContinueSetup,
                            onDownloadSettings = onDownloadSettings,
                        )
                    }
                    item {
                        Card(Modifier.fillMaxWidth()) {
                            Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                                Text(
                                    if (job.jobPurpose == JobPurpose.QUICK_SAVE) "保存到系统相册/下载目录"
                                    else "媒体处理",
                                    style = MaterialTheme.typography.titleMedium,
                                )
                                TaskProgress(
                                    completed = data.downloads.settledItems(),
                                    total = data.downloads.totalItems.takeIf {
                                        job.scannedItems > 0 && it > 0
                                    },
                                )
                                Text(
                                    if (job.jobPurpose == JobPurpose.QUICK_SAVE) "已保存 ${data.downloads.successfulItems} 项"
                                    else "已保存 ${data.downloads.successfulItems} 项",
                                )
                                if (data.downloads.failedItems + data.downloads.missingItems + data.downloads.partialItems > 0) {
                                    Text("未完成 ${data.downloads.failedItems + data.downloads.missingItems + data.downloads.partialItems} 项")
                                }
                                Text(
                                    if (job.jobPurpose == JobPurpose.QUICK_SAVE) "共 ${formatBytes(job.copiedBytes)}"
                                    else "已写入 ${formatBytes(job.copiedBytes)}",
                                )
                            }
                        }
                    }
                    if (hasArchiveSet && !validVolumeSet) {
                        item {
                            Card(Modifier.fillMaxWidth()) {
                                Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                                    Text("分卷需要修复", style = MaterialTheme.typography.titleMedium)
                                    Text(
                                        "分卷数量或完整性记录不一致。为避免分享损坏文件，群藏已停止打开和分享这些分卷。请重新运行这次保存。",
                                        style = MaterialTheme.typography.bodySmall,
                                    )
                                }
                            }
                        }
                    } else if (validVolumeSet && job.archiveVolumePlanCount == 0) {
                        item {
                            Card(Modifier.fillMaxWidth()) {
                                Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                                    Text("这批没有媒体分卷", style = MaterialTheme.typography.titleMedium)
                                    Text("这批内容只有文字或没有需要单独打包的媒体。聊天页面仍保存在保存文件夹中。")
                                }
                            }
                        }
                    } else if (validVolumeSet) {
                        item {
                            Card(Modifier.fillMaxWidth()) {
                                Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                                    Text("便携分卷", style = MaterialTheme.typography.titleMedium)
                                    Text("${data.volumes.size} 个分卷已全部校验完整")
                                    Text("每个分卷都能单独解压；也可以一次分享全部分卷。聊天页面保存在保存文件夹中。")
                                    Button(
                                        onClick = { onShareArchiveVolumes(job.jobId, data.volumes.map { it.archiveArtifactKey }) },
                                        modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp),
                                    ) { Text("分享全部分卷") }
                                }
                            }
                        }
                        items(data.volumes, key = { it.volumeIndex }) { volume ->
                            val friendlyName = "第 ${volume.volumeIndex} 卷（共 ${volume.expectedVolumeCount} 卷）"
                            Card(Modifier.fillMaxWidth()) {
                                Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                                    Text(friendlyName, style = MaterialTheme.typography.titleMedium)
                                    Text("已校验完整")
                                    OutlinedButton(
                                        onClick = { onOpenArchiveArtifact(job.jobId, volume.archiveArtifactKey, OutputArtifactKind.ZIP) },
                                        modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp),
                                    ) { Text("打开此卷") }
                                    OutlinedButton(
                                        onClick = { onShareArchiveArtifact(job.jobId, volume.archiveArtifactKey, OutputArtifactKind.ZIP) },
                                        modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp),
                                    ) { Text("分享此卷") }
                                }
                            }
                        }
                    }
                    item {
                        TextButton(
                            onClick = { detailsExpanded = !detailsExpanded },
                            modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp),
                        ) {
                            Text(if (detailsExpanded) "收起详细原因" else "查看详细原因")
                        }
                    }
                    if (detailsExpanded) item {
                        Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                            TaskContextCard(
                                job.jobPurpose,
                                job.outputMode,
                                job.lastFailureCode,
                                job.resourcePauseReason,
                                job.lastStopReason,
                                data.downloads,
                            )
                            if (validVolumeSet) {
                                OutlinedButton(
                                    onClick = {
                                        onOpenArchiveArtifact(
                                            job.jobId,
                                            JobResultIntegrityReducer.ARCHIVE_SET_ARTIFACT_KEY,
                                            OutputArtifactKind.MANIFEST,
                                        )
                                    },
                                    modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp),
                                ) { Text("查看技术清单") }
                            }
                        }
                    }
                    if (job.jobPurpose == JobPurpose.QUICK_SAVE) {
                        item {
                            TextButton(
                                onClick = { itemsExpanded = !itemsExpanded },
                                modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp),
                            ) {
                                Text(if (itemsExpanded) "收起每项结果" else "查看每项结果")
                            }
                        }
                        if (state.quickSaveItemsError) item {
                            RetryableMessage("暂时无法读取每项保存结果。", onRetryQuickSaveItems)
                        }
                        if (itemsExpanded && !state.quickSaveItemsError) {
                            when {
                                state.quickSaveItemsLoading -> item { LoadingMessage("正在读取每一项结果…") }
                                state.quickSaveItems.isEmpty() -> item {
                                    StatusMessage(
                                        if (job.state in JobTransitionPolicy.terminalStates) {
                                            "没有可显示的逐项保存记录。"
                                        } else "保存项目正在准备中。",
                                    )
                                }
                                else -> items(
                                    state.quickSaveItems,
                                    key = { "${it.jobId}:${it.chatId}:${it.messageId}" },
                                ) { resultItem ->
                                    QuickSaveResultItemCard(
                                        resultItem,
                                        opening = state.openingQuickSaveItem == QuickSaveOpenKey(
                                            resultItem.jobId, resultItem.chatId, resultItem.messageId,
                                        ),
                                        busy = state.busyJobId != null || state.openingJobId != null ||
                                            state.openingQuickSaveItem != null,
                                        onOpen = {
                                            onOpenQuickSaveItem(
                                                resultItem.jobId, resultItem.chatId, resultItem.messageId,
                                            )
                                        },
                                    )
                                }
                            }
                        }
                    }
                    if (data.retryChildren.isNotEmpty()) item {
                        Text("已创建 ${data.retryChildren.size} 个失败项重试任务")
                    }
                    item {
                        TaskSecondaryActions(
                            jobId = job.jobId,
                            purpose = job.jobPurpose,
                            state = job.state,
                            busy = state.busyJobId != null || state.openingJobId != null,
                            onCancel = { pendingCancelJobId = it },
                        )
                    }
                }
            }
            state.announcement?.let { message -> item { StatusMessage(message) } }
            // Leave enough trailing room for the final action to scroll fully above gesture or
            // three-button navigation, including with large accessibility text.
            item { Spacer(Modifier.height(96.dp)) }
        }
    }
}

@Composable
private fun QuickSaveResultItemCard(
    item: QuickSaveResultItem,
    opening: Boolean,
    busy: Boolean,
    onOpen: () -> Unit,
) {
    val successful = item.status == DownloadItemState.COPIED
    val (statusTitle, statusBody) = when {
        successful -> "已保存" to "打开前会再确认文件没有损坏。"
        item.status in setOf(
            DownloadItemState.FAILED, DownloadItemState.MISSING, DownloadItemState.PARTIAL,
        ) -> item.failureCode?.chineseAdvice(JobPurpose.QUICK_SAVE)
            ?: ("未保存成功" to "可以在下方重新保存失败项。")
        else -> "正在处理" to "可以锁屏或切换应用，保存会继续。"
    }
    Card(Modifier.fillMaxWidth()) {
        Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(5.dp)) {
            Text(item.displayName, style = MaterialTheme.typography.titleMedium)
            Text(
                listOfNotNull(item.mediaKind.quickSaveKindLabel(), item.byteLength?.let(::formatBytes))
                    .joinToString(" · "),
                style = MaterialTheme.typography.bodySmall,
            )
            Text(statusTitle, color = if (successful) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.onSurface)
            Text(statusBody, style = MaterialTheme.typography.bodySmall)
            if (successful) {
                OutlinedButton(
                    onClick = onOpen,
                    enabled = !busy,
                    modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp),
                ) { Text(if (opening) "正在确认文件…" else "打开") }
            }
        }
    }
}

private fun String.quickSaveKindLabel(): String = when (lowercase()) {
    "photo", "image" -> "图片"
    "video" -> "视频"
    else -> "文件"
}

@Composable
private fun CancelTaskConfirmationDialog(
    quickSave: Boolean,
    onDismiss: () -> Unit,
    onConfirm: () -> Unit,
) {
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(if (quickSave) "取消这次保存？" else "取消群聊保存？") },
        text = {
            Text(
                if (quickSave) {
                    "取消后不会再继续保存；已经保存到系统相册或下载目录的内容会保留。"
                } else {
                    "取消后不会再继续处理；已经导出的文件会保留。"
                },
            )
        },
        confirmButton = {
            TextButton(onClick = onConfirm, modifier = Modifier.heightIn(min = 48.dp)) {
                Text(if (quickSave) "确认取消保存" else "确认取消保存")
            }
        },
        dismissButton = {
            TextButton(onClick = onDismiss, modifier = Modifier.heightIn(min = 48.dp)) {
                Text(if (quickSave) "继续保存" else "继续保存")
            }
        },
    )
}

@Composable
private fun TaskPrimaryAction(
    jobId: String,
    purpose: JobPurpose,
    state: JobState,
    resumeFromState: JobState?,
    verdict: JobResultVerdict,
    outputMode: OutputMode,
    retryable: Long,
    resourcePauseReason: ResourcePauseReason?,
    busy: Boolean,
    openBusy: Boolean,
    schedulingDeferred: Boolean,
    needsStorageReauthorization: Boolean,
    onPause: (String) -> Unit,
    onResume: (String) -> Unit,
    onReschedule: (String) -> Unit,
    onRetry: (String) -> Unit,
    onOpen: (String) -> Unit,
    onReauthorizeStorage: (String) -> Unit,
    onContinueSetup: () -> Unit,
    onDownloadSettings: () -> Unit,
) {
    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
        when {
            needsStorageReauthorization && purpose == JobPurpose.ARCHIVE -> {
                Button(
                    onClick = { onReauthorizeStorage(jobId) }, enabled = !busy,
                    modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp),
                ) { Text("重新授权保存文件夹") }
                Text("原保存位置已无法访问；已下载的进度不会丢失。")
            }
            verdict == JobResultVerdict.COMPLETE || verdict == JobResultVerdict.PARTIAL -> {
            Button(
                onClick = { onOpen(jobId) }, enabled = !busy,
                modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp),
            ) {
                Text(
                    if (openBusy) "正在确认文件…"
                    else if (purpose == JobPurpose.QUICK_SAVE) "查看已保存内容"
                    else if (outputMode == OutputMode.FOLDER_AND_ZIP) "打开已保存内容"
                    else "打开保存文件夹",
                )
            }
            if (retryable > 0) {
                OutlinedButton(
                    onClick = { onRetry(jobId) }, enabled = !busy,
                    modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp),
                ) {
                    Text(
                        if (purpose == JobPurpose.QUICK_SAVE) "重新保存失败的 $retryable 项"
                        else "只重试失败的 $retryable 项",
                    )
                }
            }
            }
            state == JobState.READY -> {
            Button(
                onClick = { onReschedule(jobId) }, enabled = !busy,
                modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp),
            ) {
                Text(
                    when {
                        schedulingDeferred && purpose == JobPurpose.QUICK_SAVE -> "重新启动保存"
                        schedulingDeferred -> "重新开始保存"
                        purpose == JobPurpose.QUICK_SAVE -> "立即开始保存"
                        else -> "立即开始保存"
                    },
                )
            }
            if (schedulingDeferred) {
                Text("系统刚才没有启动成功，可以保持群藏在前台后再试。")
            }
            }
            purpose == JobPurpose.ARCHIVE &&
                state in setOf(JobState.PAUSED_USER, JobState.INTERRUPTED) &&
                resumeFromState in setOf(JobState.SCANNING, JobState.PROBING) -> {
                Button(
                    onClick = onContinueSetup, enabled = !busy,
                    modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp),
                ) { Text("返回群聊保存继续") }
                Text("上次的读取进度已保留，需要回到群聊保存完成这一步。")
            }
            state in JobTransitionPolicy.pausedStates -> {
                Button(
                    onClick = { onResume(jobId) }, enabled = !busy,
                    modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp),
                ) { Text(if (purpose == JobPurpose.QUICK_SAVE) "继续保存" else "继续任务") }
                if (purpose == JobPurpose.ARCHIVE && resourcePauseReason in setOf(
                        ResourcePauseReason.NETWORK_POLICY,
                        ResourcePauseReason.CHARGING_REQUIRED,
                    )
                ) {
                    OutlinedButton(
                        onClick = onDownloadSettings,
                        enabled = !busy,
                        modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp),
                    ) { Text("修改下载条件") }
                }
            }
            retryable > 0 && state in JobTransitionPolicy.terminalStates -> {
                Button(
                    onClick = { onRetry(jobId) }, enabled = !busy,
                    modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp),
                ) {
                    Text(
                        if (purpose == JobPurpose.QUICK_SAVE) "重新保存失败的 $retryable 项"
                        else "只重试失败的 $retryable 项",
                    )
                }
            }
            state in JobTransitionPolicy.activeStates -> {
            OutlinedButton(
                onClick = { onPause(jobId) }, enabled = !busy,
                modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp),
            ) { Text(if (purpose == JobPurpose.QUICK_SAVE) "暂停保存" else "暂停任务") }
            }
        }
        if (busy) LoadingMessage("正在处理…")
    }
}

@Composable
private fun TaskSecondaryActions(
    jobId: String,
    purpose: JobPurpose,
    state: JobState,
    busy: Boolean,
    onCancel: (String) -> Unit,
) {
    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
        if (state !in JobTransitionPolicy.terminalStates) {
            TextButton(
                onClick = { onCancel(jobId) }, enabled = !busy,
                modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp),
            ) { Text(if (purpose == JobPurpose.QUICK_SAVE) "取消保存" else "取消任务") }
        }
    }
}

@Composable
private fun ResultVerdictCard(verdict: JobResultVerdict, purpose: JobPurpose) {
    val quickSave = purpose == JobPurpose.QUICK_SAVE
    val (title, body) = when (verdict) {
        JobResultVerdict.COMPLETE -> if (quickSave) {
            "保存已完成" to "内容已保存到系统相册或下载目录。"
        } else "保存已完成" to "文件检查已通过，可以打开结果。"
        JobResultVerdict.PARTIAL -> if (quickSave) {
            "部分内容已保存" to "可以查看成功保存的内容，或重新保存失败项。"
        } else "部分内容已保存" to "已保留成功项，你可打开结果或仅重试失败项。"
        JobResultVerdict.IN_PROGRESS -> if (quickSave) {
            "正在保存" to "可以锁屏或切换应用，保存会继续。"
        } else "任务进行中" to "结果尚未完全写入。"
        JobResultVerdict.NO_VERIFIED_RESULT -> if (quickSave) {
            "还没有已保存内容" to "完成保存后，可以在这里直接查看。"
        } else "还没有可打开的结果" to "文件保存完成后会显示在这里。"
        JobResultVerdict.INCONSISTENT -> if (quickSave) {
            "已保存内容需要确认" to "内容可能被移动、删除或修改，本次不会直接打开。"
        } else "结果需要检查" to "文件可能被移动、删除或修改，本次不会直接打开。"
        JobResultVerdict.LOCAL_DATA_UNAVAILABLE -> if (quickSave) {
            "无法读取保存记录" to "请重新打开群藏后再试。"
        } else "无法读取任务记录" to "请重试；已保存的文件不会受影响。"
    }
    Card(Modifier.fillMaxWidth().semantics { liveRegion = LiveRegionMode.Polite }) {
        Column(Modifier.padding(16.dp)) {
            Text(title, style = MaterialTheme.typography.titleMedium)
            Spacer(Modifier.height(4.dp))
            Text(body)
        }
    }
}

@Composable
private fun ArchiveTaskCard(
    data: ArchiveTaskSummaryData,
    onClick: () -> Unit,
    onUpdateArchive: (String) -> Unit = {},
) {
    val summary = data.summary
    Card(onClick = onClick, modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp)) {
        Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
            Text(data.chatTitle, style = MaterialTheme.typography.titleMedium)
            Text(
                if (summary.jobPurpose == JobPurpose.QUICK_SAVE) "快速保存" else "群聊保存",
                style = MaterialTheme.typography.labelMedium,
            )
            Text(summary.state.chineseLabel(), style = MaterialTheme.typography.bodyLarge)
            Text(formatTime(summary.updatedAtEpochMillis), style = MaterialTheme.typography.bodySmall)
            val settled = saturatedAdd(summary.copiedItems, summary.failedItems)
            val displayCompleted = when (summary.state) {
                JobState.COMPLETED, JobState.PARTIAL -> summary.scannedItems
                else -> settled.coerceAtMost(summary.scannedItems.coerceAtLeast(settled))
            }
            TaskProgress(
                completed = displayCompleted,
                total = summary.scannedItems.takeIf {
                    it > 0 && summary.state != JobState.SCANNING
                },
            )
            Text(
                if (summary.jobPurpose == JobPurpose.QUICK_SAVE) "已保存 ${formatBytes(summary.copiedBytes)}"
                else "已写入 ${formatBytes(summary.copiedBytes)}",
            )
            if (summary.state in JobTransitionPolicy.activeStates) BackgroundContinuationHint(summary.jobPurpose)
            summary.state.cardAdvice(summary.jobPurpose)?.let {
                Text(it, color = MaterialTheme.colorScheme.onSurfaceVariant)
            }
            if (summary.retryableFailedItems > 0) {
                Text("有 ${summary.retryableFailedItems} 项可重试", color = MaterialTheme.colorScheme.error)
            }
            if (summary.parentJobId != null) Text("失败项重试任务", style = MaterialTheme.typography.labelMedium)
            if (summary.jobPurpose == JobPurpose.ARCHIVE && data.seriesId != null &&
                summary.state == JobState.COMPLETED
            ) {
                OutlinedButton(
                    onClick = { onUpdateArchive(data.jobId) },
                    modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp),
                ) { Text("保存新增内容") }
            }
        }
    }
}

@Composable
private fun TaskProgress(completed: Long, total: Long?) {
    val safeCompleted = completed.coerceAtLeast(0)
    if (total == null || total <= 0) {
        Text("已完成 $safeCompleted 项")
        return
    }
    val bounded = safeCompleted.coerceAtMost(total)
    val fraction = (bounded.toDouble() / total.toDouble()).toFloat().coerceIn(0f, 1f)
    val percent = (fraction * 100f).toInt().coerceIn(0, 100)
    Column(
        Modifier.fillMaxWidth().semantics { liveRegion = LiveRegionMode.Polite },
        verticalArrangement = Arrangement.spacedBy(6.dp),
    ) {
        Text("已完成 $bounded / $total 项（$percent%）")
        LinearProgressIndicator(progress = { fraction }, modifier = Modifier.fillMaxWidth())
    }
}

@Composable
private fun BackgroundContinuationHint(purpose: JobPurpose = JobPurpose.ARCHIVE) {
    Text(
        if (purpose == JobPurpose.QUICK_SAVE) "可以锁屏或切换应用，保存会继续"
        else "可以锁屏或切换应用，任务会继续",
        style = MaterialTheme.typography.bodySmall,
        color = MaterialTheme.colorScheme.onSurfaceVariant,
    )
}

private fun DownloadResultAggregate.settledItems(): Long =
    saturatedAdd(successfulItems, failedItems, missingItems, partialItems)

private fun saturatedAdd(vararg values: Long): Long {
    var result = 0L
    values.forEach { value ->
        if (value <= 0) return@forEach
        result = if (Long.MAX_VALUE - result < value) Long.MAX_VALUE else result + value
    }
    return result
}

private fun JobState.cardAdvice(purpose: JobPurpose): String? = when (this) {
    JobState.READY -> if (purpose == JobPurpose.QUICK_SAVE) "任务已准备好，点击后可立即开始保存。"
        else "任务已准备好，点击后可立即开始保存。"
    JobState.PAUSED_USER -> "进度已保留，打开任务后可继续。"
    JobState.PAUSED_AUTH -> "请重新登录 Telegram 后继续。"
    JobState.PAUSED_PERMISSION -> if (purpose == JobPurpose.QUICK_SAVE) {
        "系统暂时不允许写入相册或下载目录，请保持群藏在前台后重试。"
    } else "请重新授权保存文件夹后继续。"
    JobState.PAUSED_RESOURCE -> "设备条件暂不满足，打开任务查看解决建议。"
    JobState.INTERRUPTED -> "系统中断了上次运行，打开任务即可继续。"
    JobState.PARTIAL -> "部分媒体未完成，可以只重试失败项。"
    JobState.FAILED -> "任务未完成，打开任务查看原因或重试。"
    JobState.CANCELLED -> "任务已取消，已经保存的文件仍会保留。"
    else -> null
}

@Composable
private fun TaskContextCard(
    purpose: JobPurpose,
    outputMode: OutputMode,
    failure: FailureCode?,
    pause: ResourcePauseReason?,
    stop: ExecutionStopReason?,
    downloads: DownloadResultAggregate,
) {
    Card(Modifier.fillMaxWidth()) {
        Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
            Text(
                if (purpose == JobPurpose.QUICK_SAVE) "保存位置与建议" else "任务设置与建议",
                style = MaterialTheme.typography.titleMedium,
            )
            Text(
                if (purpose == JobPurpose.QUICK_SAVE) "保存位置：系统相册/下载目录"
                else "输出方式：${outputMode.chineseLabel()}",
            )
            failure?.let {
                val advice = it.chineseAdvice(purpose)
                Text("失败分类：${advice.first}")
                Text(advice.second)
            }
            downloads.failureSummaries().forEach { (code, count) ->
                val advice = code.chineseAdvice(purpose)
                Text("媒体失败原因：${advice.first}（${count} 项）")
                Text(advice.second)
            }
            pause?.let { Text("等待原因：${it.chineseAdvice(purpose)}") }
            stop?.let { Text("上次停止：${it.chineseAdvice()}") }
        }
    }
}

internal fun DownloadResultAggregate.failureSummaries(): List<Pair<FailureCode, Long>> = listOf(
    FailureCode.STORAGE_PERMISSION to storagePermissionFailureItems,
    FailureCode.STORAGE_FULL to storageFullFailureItems,
    FailureCode.INTEGRITY_FAILED to integrityFailureItems,
    FailureCode.OUTPUT_FAILED to outputFailureItems,
    FailureCode.RATE_LIMITED to rateLimitedFailureItems,
    FailureCode.NETWORK to networkFailureItems,
    FailureCode.DOWNLOAD_INCOMPLETE to downloadIncompleteFailureItems,
    FailureCode.SOURCE_MISSING to sourceMissingFailureItems,
    FailureCode.INTERNAL to internalFailureItems,
    FailureCode.UNKNOWN to unknownFailureItems,
).filter { it.second > 0 }

internal fun OutputMode.chineseLabel(): String = when (this) {
    OutputMode.FOLDER_ONLY -> "文件夹"
    OutputMode.FOLDER_AND_ZIP -> "文件夹 + ZIP"
}

internal fun FailureCode.chineseAdvice(purpose: JobPurpose = JobPurpose.ARCHIVE): Pair<String, String> = when (this) {
    FailureCode.NETWORK -> "网络中断" to "请确认网络稳定后重试。"
    FailureCode.RATE_LIMITED -> "Telegram 限流" to "请等待一段时间后重试。"
    FailureCode.STORAGE_FULL -> "存储空间不足" to "请清理手机空间后重试。"
    FailureCode.STORAGE_PERMISSION -> "保存位置无权限" to if (purpose == JobPurpose.QUICK_SAVE) {
        "请保持群藏在前台后重试；快速保存无需重新选择文件夹。"
    } else "请重新选择并授权文件夹。"
    FailureCode.SOURCE_MISSING -> "原消息或媒体不可用" to "可仅重试失败项；若仍失败，请检查 Telegram 中原内容。"
    FailureCode.DOWNLOAD_INCOMPLETE -> "下载不完整" to "请保持网络稳定并重试失败项。"
    FailureCode.INTEGRITY_FAILED -> "文件不完整" to "这些文件没有保存成功，可以重试。"
    FailureCode.OUTPUT_FAILED -> if (purpose == JobPurpose.QUICK_SAVE) {
        "写入手机失败" to "请检查手机剩余空间，保持群藏在前台后重试。"
    } else "写入保存失败" to "请检查保存位置权限和剩余空间。"
    FailureCode.INTERNAL, FailureCode.UNKNOWN -> "本地处理异常" to "请保留已导出文件，重新启动应用后再试。"
}

internal fun ResourcePauseReason.chineseAdvice(purpose: JobPurpose = JobPurpose.ARCHIVE): String = when (this) {
    ResourcePauseReason.NETWORK_POLICY -> "请连接可用 Wi-Fi。"
    ResourcePauseReason.CHARGING_REQUIRED -> "请连接充电器。"
    ResourcePauseReason.THERMAL -> "手机温度较高，请等待降温。"
    ResourcePauseReason.STORAGE -> "请清理手机剩余空间。"
    ResourcePauseReason.GATE_EVIDENCE_EXPIRED -> "点继续任务，群藏会自动重新检查内容。"
    ResourcePauseReason.BACKEND_STOPPED, ResourcePauseReason.EXECUTION_DEADLINE -> "系统中断了后台运行，现在可继续。"
    ResourcePauseReason.AUTH_REQUIRED -> "请重新登录 Telegram。"
    ResourcePauseReason.PERMISSION_REQUIRED -> if (purpose == JobPurpose.QUICK_SAVE) {
        "请保持群藏在前台后重试，无需重新选择文件夹。"
    } else "请重新授权保存文件夹。"
    ResourcePauseReason.UNKNOWN -> "无法确认设备条件，请稍后重试。"
}

internal fun ExecutionStopReason.chineseAdvice(): String = when (this) {
    ExecutionStopReason.USER_PAUSED -> "由你暂停，进度已保留。"
    ExecutionStopReason.USER_CANCELLED -> "由你取消，已导出文件未删除。"
    ExecutionStopReason.CONSTRAINTS -> "设备条件不符合任务设置。"
    ExecutionStopReason.PREEMPTED, ExecutionStopReason.PROCESS_STOPPED -> "系统中断了后台运行，可以继续。"
    ExecutionStopReason.LEASE_LOST -> "任务已在其他运行中继续，页面会显示最新进度。"
    ExecutionStopReason.COMPLETED -> "保存正常完成。"
    ExecutionStopReason.FAILED -> "保存因错误停止，请按失败分类处理。"
    ExecutionStopReason.UNKNOWN -> "上次停止原因不可用。"
}

@Composable
private fun LoadingMessage(message: String) {
    Row(
        Modifier.fillMaxWidth().heightIn(min = 48.dp).semantics { liveRegion = LiveRegionMode.Polite },
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        CircularProgressIndicator()
        Text(message)
    }
}

@Composable
private fun StatusMessage(message: String) {
    Text(
        message,
        modifier = Modifier.fillMaxWidth().padding(vertical = 8.dp)
            .semantics { liveRegion = LiveRegionMode.Polite },
    )
}

@Composable
private fun RetryableMessage(message: String, onRetry: () -> Unit) {
    Column(
        Modifier.fillMaxWidth().semantics { liveRegion = LiveRegionMode.Polite },
        verticalArrangement = Arrangement.spacedBy(4.dp),
    ) {
        Text(message, modifier = Modifier.padding(vertical = 8.dp))
        OutlinedButton(
            onClick = onRetry,
            modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp),
        ) { Text("重试") }
    }
}

internal fun JobState.chineseLabel(): String = when (this) {
    JobState.CREATED -> "正在创建"
    JobState.SCANNING -> "正在读取消息"
    JobState.PROBING -> "正在做保存前检查"
    JobState.READY -> "等待开始"
    JobState.DOWNLOADING -> "正在下载"
    JobState.VERIFYING -> "正在检查文件"
    JobState.WRITING_OUTPUT -> "正在写入文件"
    JobState.ZIPPING -> "正在生成 ZIP"
    JobState.VERIFYING_ZIP -> "正在检查 ZIP"
    JobState.PAUSED_USER -> "已暂停"
    JobState.PAUSED_AUTH -> "需要重新登录"
    JobState.PAUSED_PERMISSION -> "需要存储权限"
    JobState.PAUSED_RESOURCE -> "等待设备条件"
    JobState.INTERRUPTED -> "可继续"
    JobState.COMPLETED -> "已完成"
    JobState.PARTIAL -> "部分完成"
    JobState.FAILED -> "失败"
    JobState.CANCELLED -> "已取消"
    JobState.UNKNOWN -> "状态不可用"
}

private fun JobState.chineseExplanation(): String = when (this) {
    JobState.PAUSED_AUTH -> "登录后可以从保留的进度继续。"
    JobState.PAUSED_PERMISSION -> "原保存位置已不可用，需要重新授权。"
    JobState.PAUSED_RESOURCE -> "请检查网络、电量、温度或剩余空间。"
    JobState.PARTIAL -> "成功文件已保留，失败项可单独重试。"
    JobState.FAILED -> "任务没有完成，请查看下方的可用操作。"
    else -> "进度会安全保存在这部手机上。"
}

internal fun formatBytes(bytes: Long): String = when {
    bytes < 1024L -> "$bytes B"
    bytes < 1024L * 1024L -> String.format(Locale.CHINA, "%.1f KB", bytes / 1024.0)
    bytes < 1024L * 1024L * 1024L -> String.format(Locale.CHINA, "%.1f MB", bytes / 1024.0 / 1024.0)
    else -> String.format(Locale.CHINA, "%.1f GB", bytes / 1024.0 / 1024.0 / 1024.0)
}

private fun formatTime(epochMillis: Long): String =
    SimpleDateFormat("MM-dd HH:mm", Locale.CHINA).format(Date(epochMillis))
