@file:OptIn(androidx.compose.material3.ExperimentalMaterial3Api::class)

package com.wangzexiang.quncang.ui.quicksave

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.clickable
import androidx.compose.foundation.background
import androidx.compose.foundation.selection.toggleable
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
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Card
import androidx.compose.material3.Checkbox
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBar
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.error
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.lifecycle.viewmodel.compose.viewModel
import com.wangzexiang.quncang.telegram.api.QuickSaveMediaItem
import com.wangzexiang.quncang.telegram.api.QuickSaveMediaKind
import com.wangzexiang.quncang.telegram.api.TelegramQuickSaveService
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter

internal data class QuickSaveCallbacks(
    val onLinkChange: (String) -> Unit = {},
    val onPreview: () -> Unit = {},
    val onToggle: (QuickSaveItemKey) -> Unit = {},
    val onAlbumSelectionAction: () -> Unit = {},
    val onSave: () -> Unit = {},
    val onCancel: () -> Unit = {},
    val onBrowseMedia: () -> Unit = {},
    val onBack: () -> Unit = {},
)

@Composable
internal fun QuickSaveRoute(
    quickSave: TelegramQuickSaveService,
    accountLocalId: String,
    viewModelKey: String,
    sharedLink: SharedTelegramLink? = null,
    queuedShareCount: Int = 0,
    onSharedLinkConsumed: (Long) -> Unit = {},
    onJobCreated: (String) -> Unit = {},
    onBrowseMedia: () -> Unit = {},
    onBack: () -> Unit,
) {
    val context = LocalContext.current
    val gateway = remember(context.applicationContext, quickSave, accountLocalId) {
        AndroidQuickSaveGateway(
            quickSave,
            QuickSaveJobCreator(context.applicationContext),
            accountLocalId,
        )
    }
    val quickSaveViewModel: QuickSaveViewModel = viewModel(
        key = viewModelKey,
        factory = QuickSaveViewModel.Factory(gateway),
    )
    val state by quickSaveViewModel.state.collectAsState()
    val waitingShareCount = when {
        sharedLink == null -> 0
        state.acceptedShareEventId == sharedLink.eventId -> (queuedShareCount - 1).coerceAtLeast(0)
        else -> queuedShareCount
    }
    LaunchedEffect(sharedLink?.eventId, state.isBusy) {
        sharedLink?.let { event ->
            quickSaveViewModel.acceptSharedLink(event.eventId, event.canonicalLink)
        }
    }
    LaunchedEffect(state.acknowledgedShareEventId) {
        state.acknowledgedShareEventId?.let { eventId ->
            onSharedLinkConsumed(eventId)
            quickSaveViewModel.consumeAcknowledgedShare(eventId)
        }
    }
    LaunchedEffect(state.createdJobId) {
        state.createdJobId?.let { jobId ->
            onJobCreated(jobId)
            quickSaveViewModel.consumeCreatedJob()
        }
    }
    QuickSaveScreen(
        state,
        callbacks = QuickSaveCallbacks(
            onLinkChange = quickSaveViewModel::updateLink,
            onPreview = quickSaveViewModel::preview,
            onToggle = quickSaveViewModel::toggle,
            onAlbumSelectionAction = quickSaveViewModel::toggleAlbumSelection,
            onSave = quickSaveViewModel::saveSelected,
            onCancel = quickSaveViewModel::cancel,
            onBrowseMedia = onBrowseMedia,
            onBack = onBack,
        ),
        queuedShare = state.isBusy && waitingShareCount > 0,
        queuedShareCount = waitingShareCount,
    )
}

@Composable
internal fun QuickSaveScreen(
    state: QuickSaveUiState,
    callbacks: QuickSaveCallbacks,
    queuedShare: Boolean = false,
    queuedShareCount: Int = 0,
) {
    var showLinkHelp by rememberSaveable { mutableStateOf(false) }
    var confirmCancel by rememberSaveable { mutableStateOf(false) }
    BackHandler(enabled = state.isBusy) { confirmCancel = true }
    Scaffold(
        modifier = Modifier.fillMaxSize(),
        topBar = {
            TopAppBar(
                title = { Text("快速保存") },
                navigationIcon = {
                    TextButton(onClick = callbacks.onBack, enabled = !state.isBusy) { Text("返回") }
                },
                actions = {
                    TextButton(onClick = callbacks.onBrowseMedia, enabled = !state.isBusy) {
                        Text("挑群媒体")
                    }
                },
            )
        },
    ) { paddingValues ->
        Column(
            Modifier.fillMaxSize()
                .padding(paddingValues)
                .verticalScroll(rememberScrollState())
                .padding(20.dp),
        ) {
            Text("保存一条 Telegram 消息", style = MaterialTheme.typography.headlineSmall)
            Spacer(Modifier.height(10.dp))
            Text(
                "查看内容后，请至少选择一项要保存的内容。",
                color = MaterialTheme.colorScheme.onSecondaryContainer,
                modifier = Modifier.fillMaxWidth()
                    .background(
                        MaterialTheme.colorScheme.secondaryContainer,
                        MaterialTheme.shapes.medium,
                    )
                    .padding(horizontal = 16.dp, vertical = 12.dp),
            )
            Text("最快用法：在 Telegram 里点“分享” → 选择“群藏”。链接会自动带入，也可以在下方手动粘贴。")
            if (queuedShare) {
                Spacer(Modifier.height(8.dp))
                Text(
                    if (queuedShareCount > 1) {
                        "还有 $queuedShareCount 条分享已加密排队，将按收到顺序逐条打开。"
                    } else {
                        "已收到新的分享，当前操作结束后会按顺序自动打开。"
                    },
                    color = MaterialTheme.colorScheme.primary,
                )
            }
            TextButton(
                onClick = { showLinkHelp = !showLinkHelp },
                modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp),
            ) {
                Text(if (showLinkHelp) "收起复制链接帮助" else "如何复制消息链接")
            }
            if (showLinkHelp) {
                Card(Modifier.fillMaxWidth()) {
                    Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                        Text("在 Telegram 中长按要保存的消息，点“复制链接”，再回到这里粘贴。")
                        Text("如果菜单中没有“复制链接”，直接点“分享”并选择“群藏”会更方便。")
                    }
                }
            }
            Spacer(Modifier.height(16.dp))
            OutlinedTextField(
                value = state.link,
                onValueChange = callbacks.onLinkChange,
                enabled = !state.isBusy,
                label = { Text("Telegram 消息链接") },
                placeholder = { Text("https://t.me/c/123456/789") },
                singleLine = true,
                modifier = Modifier.fillMaxWidth(),
            )
            Spacer(Modifier.height(10.dp))
            Button(
                onClick = callbacks.onPreview,
                enabled = state.link.isNotBlank() && !state.isBusy,
                modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp),
            ) {
                Text(if (state.isPreviewing) "正在查看…" else "查看可保存内容")
            }
            if (state.isBusy) {
                Spacer(Modifier.height(10.dp))
                OutlinedButton(
                    onClick = { confirmCancel = true },
                    modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp),
                ) { Text("取消当前操作") }
            }

            if (state.items.isNotEmpty()) {
                Spacer(Modifier.height(22.dp))
                Column(
                    Modifier.fillMaxWidth(),
                    verticalArrangement = Arrangement.spacedBy(4.dp),
                ) {
                    Text("找到 ${state.items.size} 项内容", style = MaterialTheme.typography.titleMedium)
                    if (state.isAlbum) TextButton(
                        onClick = callbacks.onAlbumSelectionAction,
                        enabled = !state.isBusy,
                        modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp),
                    ) {
                        Text(if (state.selectedCount == state.items.size) "只保存这一项" else "保存整个相册")
                    }
                }
                state.items.forEachIndexed { index, item ->
                    QuickSaveItemRow(
                        item = item,
                        index = index,
                        isLinkTarget = state.isAlbum && item.key == state.requestedItem,
                        selected = item.key in state.selected,
                        enabled = !state.isBusy,
                        onToggle = { callbacks.onToggle(item.key) },
                    )
                }
                Spacer(Modifier.height(12.dp))
                Text(
                    "图片和视频会保存到系统相册，其他文件会保存到系统下载目录。",
                    style = MaterialTheme.typography.bodySmall,
                )
                Spacer(Modifier.height(8.dp))
                Text("保存任务开始后可以锁屏或切换应用，下载会在后台继续。", style = MaterialTheme.typography.bodySmall)
            }

            if (state.compatibilityRequired) {
                Spacer(Modifier.height(16.dp))
                Card(Modifier.fillMaxWidth()) {
                    Column(Modifier.padding(16.dp)) {
                        Text("将自动检查内容完整性", style = MaterialTheme.typography.titleMedium)
                        Spacer(Modifier.height(4.dp))
                        Text("群藏会在本次保存中自动校验文件；有问题的文件不会存入相册。")
                    }
                }
            }
            if (state.items.isNotEmpty()) {
                Spacer(Modifier.height(16.dp))
                Button(
                    onClick = callbacks.onSave,
                    enabled = state.selectedCount > 0 && !state.isBusy,
                    modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp),
                ) {
                    Text(
                        if (state.compatibilityRequired) "自动检查并保存 ${state.selectedCount} 项"
                        else "保存选中的 ${state.selectedCount} 项",
                    )
                }
            }

            if (state.isSaving) {
                Spacer(Modifier.height(14.dp))
                LinearProgressIndicator(modifier = Modifier.fillMaxWidth())
                Spacer(Modifier.height(8.dp))
                Text("正在创建后台保存任务…")
            }

            state.message?.let { message ->
                Spacer(Modifier.height(14.dp))
                Text(
                    message,
                    color = if (state.messageSeverity == QuickSaveMessageSeverity.ERROR) {
                        MaterialTheme.colorScheme.error
                    } else {
                        MaterialTheme.colorScheme.primary
                    },
                    modifier = Modifier.semantics {
                        if (state.messageSeverity == QuickSaveMessageSeverity.ERROR) {
                            liveRegion = LiveRegionMode.Assertive
                            error(message)
                        } else {
                            liveRegion = LiveRegionMode.Polite
                        }
                    },
                )
            }
        }
    }
    if (confirmCancel && state.isBusy) {
        AlertDialog(
            onDismissRequest = { confirmCancel = false },
            title = { Text("取消当前操作？") },
            text = { Text("已选内容会保留在页面上；取消后可以继续修改或返回。") },
            confirmButton = {
                TextButton(onClick = {
                    confirmCancel = false
                    callbacks.onCancel()
                }, modifier = Modifier.heightIn(min = 48.dp)) { Text("确认取消") }
            },
            dismissButton = {
                TextButton(onClick = { confirmCancel = false }, modifier = Modifier.heightIn(min = 48.dp)) {
                    Text("继续当前操作")
                }
            },
        )
    }
}

@Composable
private fun QuickSaveItemRow(
    item: QuickSaveMediaItem,
    index: Int,
    isLinkTarget: Boolean,
    selected: Boolean,
    enabled: Boolean,
    onToggle: () -> Unit,
) {
    Card(
        Modifier.fillMaxWidth().padding(vertical = 5.dp)
            .heightIn(min = 64.dp)
            .toggleable(value = selected, enabled = enabled, role = Role.Checkbox, onValueChange = { onToggle() }),
    ) {
        Row(
            Modifier.fillMaxWidth().padding(14.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Checkbox(
                checked = selected,
                onCheckedChange = null,
                enabled = enabled,
                modifier = Modifier.clearAndSetSemantics { },
            )
            Column(Modifier.padding(start = 10.dp).weight(1f)) {
                Text(
                    "${item.kind.userLabel} ${index + 1}${if (isLinkTarget) " · 链接指向" else ""}",
                    style = MaterialTheme.typography.titleMedium,
                )
                Text(item.detailLabel, style = MaterialTheme.typography.bodySmall)
                item.sentAtEpochSeconds?.let {
                    Text("发送日期：${it.readableDate()}", style = MaterialTheme.typography.bodySmall)
                }
                item.caption.text.captionSummary()?.let {
                    Text("说明：$it", style = MaterialTheme.typography.bodySmall, maxLines = 2, overflow = TextOverflow.Ellipsis)
                }
            }
        }
    }
}

private val QuickSaveMediaKind.userLabel: String
    get() = when (this) {
        QuickSaveMediaKind.PHOTO -> "图片"
        QuickSaveMediaKind.VIDEO -> "视频"
        QuickSaveMediaKind.DOCUMENT -> "文件"
    }

private val QuickSaveMediaItem.detailLabel: String
    get() {
        val size = file.bestKnownSize.readableBytes()
        return when (kind) {
            QuickSaveMediaKind.PHOTO -> listOfNotNull(
                width?.takeIf { it > 0 }?.let { w -> height?.takeIf { it > 0 }?.let { h -> "${w}×$h" } },
                size,
            ).joinToString(" · ")
            QuickSaveMediaKind.VIDEO -> listOfNotNull(
                durationSeconds?.takeIf { it > 0 }?.let { "${it} 秒" },
                size,
            ).joinToString(" · ")
            QuickSaveMediaKind.DOCUMENT -> listOfNotNull(fileName?.takeIf(String::isNotBlank), size).joinToString(" · ")
        }
    }

private fun Long.readableBytes(): String? = when {
    this <= 0L -> null
    this < 1_024L -> "$this B"
    this < 1_048_576L -> "${this / 1_024L} KB"
    else -> "${this / 1_048_576L} MB"
}

private fun Long.readableDate(): String = runCatching {
    Instant.ofEpochSecond(this).atZone(ZoneId.systemDefault()).format(DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm"))
}.getOrElse { "日期不可用" }

private fun String.captionSummary(): String? = trim()
    .replace(Regex("\\s+"), " ")
    .takeIf(String::isNotBlank)
    ?.let { if (it.length > 80) it.take(80) + "…" else it }
