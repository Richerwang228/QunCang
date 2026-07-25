@file:OptIn(androidx.compose.material3.ExperimentalMaterial3Api::class)

package com.wangzexiang.quncang.ui.probe

import android.content.Intent
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.Checkbox
import androidx.compose.material3.FilterChip
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBar
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.viewmodel.compose.viewModel
import com.wangzexiang.quncang.integrity.GateDecision
import com.wangzexiang.quncang.integrity.ProbeFailureReason
import com.wangzexiang.quncang.integrity.ProbeOutcomeStatus
import com.wangzexiang.quncang.integrity.ProbeSampleKind
import com.wangzexiang.quncang.integrity.ProbeStage
import com.wangzexiang.quncang.probe.ProbeRecord
import com.wangzexiang.quncang.probe.ProbeUiState
import com.wangzexiang.quncang.probe.ProbeViewModel
import com.wangzexiang.quncang.probe.ProtectedMediaProbeGateway
import com.wangzexiang.quncang.probe.TELEGRAM_LINK_INPUT_REJECTED_MESSAGE
import com.wangzexiang.quncang.probe.TelegramMessageLinkParser
import com.wangzexiang.quncang.probe.ViewerLaunchPhase
import com.wangzexiang.quncang.probe.ViewerOpenState
import com.wangzexiang.quncang.probe.displayName
import com.wangzexiang.quncang.probe.freshConsumerCompatibilityEvidenceEpochMillis
import com.wangzexiang.quncang.probe.userMessage

enum class ProbeDisplayMode {
    SIMPLE,
    ADVANCED,
}

data class ProbeCallbacks(
    val onLinkChange: (String) -> Unit = {},
    val onKindSelected: (ProbeSampleKind) -> Unit = {},
    val onStageSelected: (ProbeStage) -> Unit = {},
    val onColdStateConfirmed: (Boolean) -> Unit = {},
    val onRun: () -> Unit = {},
    val onBeginOfflineCheck: (Long) -> Unit = {},
    val onOpenFile: (ProbeRecord, ViewerLaunchPhase) -> Unit = { _, _ -> },
    val onOfflineConfirmed: (Boolean) -> Unit = {},
    val onRestartStable: (Boolean) -> Unit = {},
    val onExportReport: () -> Unit = {},
    val onLogOut: () -> Unit = {},
    val onBack: () -> Unit = {},
)

@Composable
fun ProbeRoute(
    gateway: ProtectedMediaProbeGateway,
    onLogOut: () -> Unit,
    onBack: () -> Unit = {},
    displayMode: ProbeDisplayMode = ProbeDisplayMode.SIMPLE,
) {
    val context = LocalContext.current
    val probeViewModel: ProbeViewModel = viewModel(
        factory = ProbeViewModel.Factory.android(context.applicationContext, gateway),
    )
    val state by probeViewModel.uiState.collectAsStateWithLifecycle()
    ProbeScreen(
        state,
        ProbeCallbacks(
            onLinkChange = probeViewModel::updateLink,
            onKindSelected = probeViewModel::selectKind,
            onStageSelected = probeViewModel::selectStage,
            onColdStateConfirmed = probeViewModel::setColdStateConfirmed,
            onRun = probeViewModel::runProbe,
            onBeginOfflineCheck = probeViewModel::beginOfflineConfirmation,
            onOpenFile = { record, phase ->
                val launched = record.evidence?.storedFile?.let { stored ->
                    runCatching {
                        context.startActivity(
                            Intent(Intent.ACTION_VIEW).apply {
                                setDataAndType(android.net.Uri.parse(stored.uri), stored.mimeType)
                                addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
                            },
                        )
                    }.isSuccess
                } ?: false
                probeViewModel.recordViewerLaunchResult(record.id, phase, launched)
            },
            onOfflineConfirmed = probeViewModel::confirmOfflineOpened,
            onRestartStable = probeViewModel::confirmRestartStable,
            onExportReport = probeViewModel::exportReport,
            onLogOut = onLogOut,
            onBack = onBack,
        ),
        displayMode = displayMode,
    )
}

@Composable
fun ProbeScreen(
    state: ProbeUiState,
    callbacks: ProbeCallbacks,
    displayMode: ProbeDisplayMode = ProbeDisplayMode.SIMPLE,
) {
    var confirmLogOut by remember { mutableStateOf(false) }
    var linkInputRejected by remember { mutableStateOf(false) }
    var showAdvanced by remember { mutableStateOf(false) }
    var showLinkHelp by remember { mutableStateOf(false) }
    LaunchedEffect(displayMode, state.selectedStage) {
        if (displayMode == ProbeDisplayMode.SIMPLE &&
            state.selectedStage != ProbeStage.S2_PROTECTED_DOWNLOAD
        ) {
            callbacks.onStageSelected(ProbeStage.S2_PROTECTED_DOWNLOAD)
        }
    }
    if (confirmLogOut) {
        AlertDialog(
            onDismissRequest = { confirmLogOut = false },
            title = { Text("退出 Telegram 账号？") },
            text = { Text("退出后需要重新输入手机号和验证码。已导出的文件不会被删除。") },
            confirmButton = {
                TextButton(onClick = {
                    confirmLogOut = false
                    callbacks.onLogOut()
                }) { Text("确认退出") }
            },
            dismissButton = { TextButton(onClick = { confirmLogOut = false }) { Text("取消") } },
        )
    }
    Scaffold(
        topBar = {
            TopAppBar(
                title = {
                    Text(
                        if (displayMode == ProbeDisplayMode.SIMPLE) {
                            "保存兼容性检查"
                        } else {
                            "完整兼容性诊断"
                        },
                    )
                },
                navigationIcon = { TextButton(onClick = callbacks.onBack) { Text("返回") } },
            )
        },
    ) { paddingValues ->
    Column(
        modifier = Modifier.fillMaxSize().padding(paddingValues).verticalScroll(rememberScrollState()).padding(20.dp),
    ) {
        Text(
            if (displayMode == ProbeDisplayMode.SIMPLE) {
                "先确认这类内容能完整保存"
            } else {
                "检查这部手机能否可靠保存媒体"
            },
            style = MaterialTheme.typography.headlineSmall,
        )
        Spacer(Modifier.height(8.dp))
        Text(
            if (displayMode == ProbeDisplayMode.SIMPLE) {
                "这类文件需要先做一次兼容性检查，避免最后得到损坏文件。"
            } else {
                "只处理你已有权查看的消息。按下面步骤准备一条消息链接，应用会下载、校验并让你断网打开确认。"
            },
        )
        Spacer(Modifier.height(12.dp))
        OutlinedTextField(
            value = state.messageLink,
            onValueChange = { value ->
                if (TelegramMessageLinkParser.isAcceptableInput(value)) {
                    linkInputRejected = false
                    callbacks.onLinkChange(value)
                } else {
                    linkInputRejected = true
                    // Clear any prior valid link without forwarding the rejected text into UI state.
                    callbacks.onLinkChange("")
                }
            },
            label = { Text("Telegram 消息链接") },
            placeholder = { Text("https://t.me/c/123456/789") },
            isError = linkInputRejected,
            supportingText = if (linkInputRejected) {
                { Text(TELEGRAM_LINK_INPUT_REJECTED_MESSAGE) }
            } else {
                null
            },
            singleLine = true,
            modifier = Modifier.fillMaxWidth(),
        )
        Spacer(Modifier.height(16.dp))
        if (displayMode == ProbeDisplayMode.SIMPLE) {
            TextButton(
                onClick = { showLinkHelp = !showLinkHelp },
                modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp),
            ) {
                Text(if (showLinkHelp) "收起复制方法" else "如何复制消息链接？")
            }
            if (showLinkHelp) {
                Card(Modifier.fillMaxWidth()) {
                    Column(Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                        Text("1. 在 Telegram 打开要检查的图片或视频。")
                        Text("2. 点消息旁的菜单，选择“复制链接”。")
                        Text("3. 回到群藏，长按上方输入框并粘贴。")
                    }
                }
                Spacer(Modifier.height(12.dp))
            }
        } else {
            TextButton(
                onClick = { showAdvanced = !showAdvanced },
                modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp),
            ) { Text(if (showAdvanced) "收起技术详情" else "支持人员：查看技术详情") }
        }
        if (displayMode == ProbeDisplayMode.ADVANCED && showAdvanced) {
            Text("1. 选择检查步骤", style = MaterialTheme.typography.titleMedium)
            Text("先做基础检查，再检查原文件，最后检查下载兼容性。同一组检查请使用同一条消息。")
            ProbeStage.entries.forEach { stage ->
                FilterChip(
                    selected = state.selectedStage == stage,
                    onClick = { callbacks.onStageSelected(stage) },
                    enabled = state.selectedKind != ProbeSampleKind.CONTINUOUS_MEDIA ||
                        stage == ProbeStage.S2_PROTECTED_DOWNLOAD,
                    label = { Text(stage.simpleName) },
                )
            }
            Spacer(Modifier.height(12.dp))
            Text("2. 选择样本类型", style = MaterialTheme.typography.titleMedium)
            ProbeSampleKind.entries.forEach { kind ->
                FilterChip(
                    selected = state.selectedKind == kind,
                    onClick = { callbacks.onKindSelected(kind) },
                    label = { Text(kind.displayName) },
                )
            }
        }
        if (displayMode == ProbeDisplayMode.ADVANCED &&
            (state.selectedKind == ProbeSampleKind.COLD_ORIGINAL_PHOTO ||
            state.selectedKind == ProbeSampleKind.COLD_SHORT_VIDEO
            )
        ) {
            Row(
                Modifier.fillMaxWidth().toggleable(
                    value = state.coldStateConfirmed,
                    role = Role.Checkbox,
                    onValueChange = callbacks.onColdStateConfirmed,
                ).semantics {
                    stateDescription = if (state.coldStateConfirmed) "已确认从未打开" else "尚未确认"
                },
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                Checkbox(
                    checked = state.coldStateConfirmed,
                    onCheckedChange = null,
                )
                Text("我确认这条原图/短视频从未在 Telegram 中打开")
            }
        }
        Button(
            onClick = callbacks.onRun,
            enabled = state.messageLink.isNotBlank() && !state.isRunning,
            modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp),
        ) {
            Text(
                if (state.isRunning) {
                    "正在检查…"
                } else if (displayMode == ProbeDisplayMode.SIMPLE) {
                    "粘贴消息链接并检查"
                } else {
                    "下载并检查这个样本"
                },
            )
        }
        if (displayMode == ProbeDisplayMode.ADVANCED) state.userMessage?.let {
            Spacer(Modifier.height(8.dp))
            Text(
                it,
                color = MaterialTheme.colorScheme.primary,
                modifier = Modifier.semantics { liveRegion = LiveRegionMode.Polite },
            )
        }
        Spacer(Modifier.height(16.dp))
        if (displayMode == ProbeDisplayMode.SIMPLE) {
            SimpleProbeResult(state)
        } else {
            state.records.forEach { record -> ProbeRecordCard(record, callbacks, showAdvanced) }
            state.pendingOfflineRecordId?.let { pendingId ->
                state.records.firstOrNull { it.id == pendingId }?.let {
                    OfflineConfirmationCard(state, it, callbacks)
                }
            }
            state.pendingRestartRecordId?.let { pendingId ->
                state.records.firstOrNull { it.id == pendingId }?.let {
                    RestartConfirmationCard(state, it, callbacks)
                }
            }
            if (state.records.isNotEmpty()) {
                Spacer(Modifier.height(12.dp))
                GateSummary(state)
                if (showAdvanced) {
                    Text("阶段代码、哈希值和匿名 JSON 主要用于排查问题。")
                    Button(
                        onClick = callbacks.onExportReport,
                        enabled = !state.isRunning,
                        modifier = Modifier.fillMaxWidth(),
                    ) { Text("导出匿名诊断 JSON") }
                }
            }
        }
        Spacer(Modifier.height(20.dp))
        if (displayMode == ProbeDisplayMode.SIMPLE) {
            TextButton(
                onClick = callbacks.onBack,
                modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp),
            ) { Text("暂不处理这个群") }
        } else TextButton(
            onClick = callbacks.onBack,
            modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp),
        ) { Text("返回设置") }
    }
    }
}

@Composable
private fun SimpleProbeResult(state: ProbeUiState) {
    val record = state.records.lastOrNull { it.stage == ProbeStage.S2_PROTECTED_DOWNLOAD }
    val successful = freshConsumerCompatibilityEvidenceEpochMillis(state.records) != null
    val title: String
    val detail: String
    when {
        successful -> {
            title = "可以继续"
            detail = "检查完成，可以返回继续。群藏已确认文件下载完整，并且保存后的内容一致。"
        }
        record?.outcome?.status == ProbeOutcomeStatus.FAILED -> {
            title = "暂时不能可靠保存"
            detail = "这次检查发现文件无法完整保存。请不要继续处理这个群，稍后可换一条图片或视频再试。"
        }
        record != null -> {
            title = "需要重试"
            detail = "这次没有得到完整结果。请检查网络、手机空间和消息链接，然后再试一次。"
        }
        state.userMessage != null -> {
            title = "需要重试"
            detail = "请检查消息链接、网络和手机空间，然后再试一次。"
        }
        else -> return
    }
    Card(Modifier.fillMaxWidth().semantics { liveRegion = LiveRegionMode.Polite }) {
        Column(Modifier.padding(16.dp)) {
            Text(title, style = MaterialTheme.typography.titleMedium)
            Spacer(Modifier.height(4.dp))
            Text(detail)
        }
    }
}

@Composable
private fun GateSummary(state: ProbeUiState) {
    val text = when (state.report.decision) {
        GateDecision.A_GO -> "检测通过：文件可以完整保存"
        GateDecision.A_PENDING_EXTENSION -> "基础检测通过，还需要完成稳定性检查"
        GateDecision.B_RETEST -> "暂时无法确认：请按提示补充样本或重试"
        GateDecision.C_NO_GO -> "检测未通过：当前文件无法可靠保存"
    }
    Text(text, style = MaterialTheme.typography.titleMedium)
    Text("样本进度：${state.report.requiredSampleCount}/6；稳定性检查：${state.report.stableExtensionCount}/30")
}

@Composable
private fun ProbeRecordCard(record: ProbeRecord, callbacks: ProbeCallbacks, showAdvanced: Boolean) {
    Card(Modifier.fillMaxWidth().padding(bottom = 10.dp)) {
        Column(Modifier.padding(14.dp)) {
            Text("${record.sampleReference}  ${record.sampleKind.displayName}", style = MaterialTheme.typography.titleMedium)
            Text(record.stage.simpleName)
            Text("状态：${record.outcome.status.userLabel}")
            if (record.outcome.failureReason != ProbeFailureReason.NONE) {
                Text("结果：${record.outcome.failureReason.userMessage}")
            }
            record.evidence?.let { evidence ->
                Text("${record.fileReference}  已写入并重新读取目标文件")
                Text("源/目标字节一致：${if (evidence.sourceMatchesTarget) "通过" else "失败"}")
                if (showAdvanced) {
                    Text("阶段：${record.stage.name}")
                    Text("长度：${evidence.verification.byteLength} bytes")
                    Text("SHA-256：${evidence.verification.sha256}")
                }
                Text("媒体结构：${if (evidence.mediaParsed) "通过" else "失败"}")
                Text("断网打开：${record.outcome.offlineOpened.booleanLabel}")
                Text("重新打开稳定：${record.outcome.restartStable.booleanLabel}")
                if (record.stage == ProbeStage.S2_PROTECTED_DOWNLOAD &&
                    record.outcome.offlineOpened == null
                ) {
                    TextButton(onClick = { callbacks.onBeginOfflineCheck(record.id) }) {
                        Text("进行断网打开验证")
                    }
                }
            }
        }
    }
}

@Composable
private fun OfflineConfirmationCard(
    state: ProbeUiState,
    record: ProbeRecord,
    callbacks: ProbeCallbacks,
) {
    Card(Modifier.fillMaxWidth().padding(vertical = 10.dp)) {
        Column(Modifier.padding(16.dp)) {
            Text("断网人工确认 ${record.sampleReference}", style = MaterialTheme.typography.titleMedium)
            Text("1. 关闭 Wi-Fi 和移动数据。2. 打开已导出副本。3. 回到本应用确认。")
            Text(if (state.isOnline) "当前：仍检测到经过验证的网络" else "当前：已断网，可开始验证")
            Button(
                onClick = { callbacks.onOpenFile(record, ViewerLaunchPhase.FIRST_OFFLINE_OPEN) },
                modifier = Modifier.fillMaxWidth(),
            ) {
                Text("打开手机中的已导出副本")
            }
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                Button(
                    onClick = { callbacks.onOfflineConfirmed(true) },
                    enabled = !state.isOnline && record.viewerOpenState == ViewerOpenState.FIRST_LAUNCHED,
                    modifier = Modifier.weight(1f),
                ) { Text("可正常打开") }
                Button(
                    onClick = { callbacks.onOfflineConfirmed(false) },
                    enabled = !state.isOnline && record.viewerOpenState == ViewerOpenState.FIRST_LAUNCHED,
                    modifier = Modifier.weight(1f),
                ) { Text("无法打开") }
            }
        }
    }
}

@Composable
private fun RestartConfirmationCard(
    state: ProbeUiState,
    record: ProbeRecord,
    callbacks: ProbeCallbacks,
) {
    Card(Modifier.fillMaxWidth().padding(vertical = 10.dp)) {
        Column(Modifier.padding(16.dp)) {
            Text("重新打开稳定性 ${record.sampleReference}", style = MaterialTheme.typography.titleMedium)
            Text("保持断网，关闭文件查看器，再次点击下方按钮打开同一副本。")
            Button(
                onClick = { callbacks.onOpenFile(record, ViewerLaunchPhase.SECOND_STABILITY_OPEN) },
                modifier = Modifier.fillMaxWidth(),
            ) {
                Text("重新打开同一副本")
            }
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                Button(
                    onClick = { callbacks.onRestartStable(true) },
                    enabled = !state.isOnline && record.viewerOpenState == ViewerOpenState.SECOND_LAUNCHED,
                    modifier = Modifier.weight(1f),
                ) { Text("仍可正常打开") }
                Button(
                    onClick = { callbacks.onRestartStable(false) },
                    enabled = !state.isOnline && record.viewerOpenState == ViewerOpenState.SECOND_LAUNCHED,
                    modifier = Modifier.weight(1f),
                ) { Text("第二次失败") }
            }
        }
    }
}

private val ProbeRecord.sampleReference: String get() = "S${id.toString().padStart(3, '0')}"
private val ProbeRecord.fileReference: String get() = "F${id.toString().padStart(3, '0')}"

private val ProbeStage.simpleName: String
    get() = when (this) {
        ProbeStage.S0_ENVIRONMENT -> "基础环境检查"
        ProbeStage.S1_ORIGINAL_SELECTION -> "原文件检查"
        ProbeStage.S2_PROTECTED_DOWNLOAD -> "下载兼容性检查"
    }

private val ProbeOutcomeStatus.userLabel: String
    get() = when (this) {
        ProbeOutcomeStatus.PASSED -> "通过"
        ProbeOutcomeStatus.FAILED -> "失败"
        ProbeOutcomeStatus.INCONCLUSIVE -> "待补证/重测"
    }

private val Boolean?.booleanLabel: String
    get() = when (this) {
        true -> "通过"
        false -> "失败"
        null -> "待确认"
    }
