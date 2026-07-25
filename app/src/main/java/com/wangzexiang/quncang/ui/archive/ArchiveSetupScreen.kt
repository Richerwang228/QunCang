@file:OptIn(androidx.compose.material3.ExperimentalMaterial3Api::class)

package com.wangzexiang.quncang.ui.archive

import androidx.compose.foundation.clickable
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
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.Image
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.Checkbox
import androidx.compose.material3.DatePicker
import androidx.compose.material3.DatePickerDialog
import androidx.compose.material3.FilterChip
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.RadioButton
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBar
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.error
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.graphics.asImageBitmap
import android.graphics.BitmapFactory
import java.io.File
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneOffset
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.compose.BackHandler
import androidx.activity.result.contract.ActivityResultContracts
import android.content.Intent
import android.Manifest
import android.os.Build
import android.content.pm.PackageManager
import androidx.core.content.ContextCompat
import com.wangzexiang.quncang.telegram.api.ChatListKind
import com.wangzexiang.quncang.telegram.api.ChatSummary
import com.wangzexiang.quncang.telegram.api.MemberCoverage
import com.wangzexiang.quncang.telegram.api.MemberCoverageReason
import com.wangzexiang.quncang.telegram.api.SenderIdentityKind
import com.wangzexiang.quncang.telegram.api.SenderIdentitySnapshot
import com.wangzexiang.quncang.telegram.api.SenderIdentityState
import com.wangzexiang.quncang.telegram.api.SenderRef
import com.wangzexiang.quncang.telegram.api.MessageContentKind
import com.wangzexiang.quncang.storage.OutputMode
import com.wangzexiang.quncang.storage.SpaceReadinessStatus

@Composable
internal fun ArchiveSetupRoute(
    viewModel: ArchiveSetupViewModel,
    onBack: () -> Unit,
    onContinueRestoredTask: (String) -> Unit = {},
    onEditDownloadConditions: () -> Unit = {},
) {
    val state by viewModel.state.collectAsStateWithLifecycle()
    val context = LocalContext.current
    val notificationPermission = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) { granted ->
        viewModel.prepareExport(notificationPermissionGranted = granted)
    }
    val prepareWithNotification = {
        if (Build.VERSION.SDK_INT >= 33 &&
            ContextCompat.checkSelfPermission(context, Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED
        ) notificationPermission.launch(Manifest.permission.POST_NOTIFICATIONS)
        else viewModel.prepareExport()
    }
    val leaveSetup = {
        viewModel.leaveSetup()
        onBack()
    }
    BackHandler(enabled = state.scanningMessages || state.preparingExport) {
        viewModel.notifyBusyBackBlocked()
    }
    BackHandler(enabled = state.preparingIncrementalUpdate) { leaveSetup() }
    if (state.cryptoRecoveryRequired) {
        CryptoRecoveryScreen(
            state = state,
            onBack = leaveSetup,
            onRequestRecovery = viewModel::requestCryptoRecovery,
            onDismiss = viewModel::dismissCryptoRecovery,
            onConfirm = viewModel::confirmCryptoRecovery,
        )
        return
    }
    when (state.step) {
        ArchiveSetupStep.CHATS -> {
        ChatChooserScreen(
            state = state,
            onBack = leaveSetup,
            onList = viewModel::selectChatList,
            onQuery = viewModel::updateChatQuery,
            onLoadMore = viewModel::loadMoreChats,
            onChat = viewModel::requestChat,
            onDismiss = viewModel::dismissChatConfirmation,
            onConfirm = viewModel::confirmChat,
            onContinueRestoredTask = onContinueRestoredTask,
            onDiscardRestoredTask = viewModel::discardRestoredTask,
        )
        }
        ArchiveSetupStep.SENDERS -> {
        SenderChooserScreen(
            state = state,
            onSource = viewModel::selectSenderSource,
            onQuery = viewModel::updateMemberQuery,
            onStartScan = viewModel::startOrResumeHistoryScan,
            onStopScan = viewModel::stopHistoryScan,
            onRestartScan = viewModel::restartHistoryScan,
            onSender = viewModel::selectSender,
            onChangeChat = viewModel::clearSelectedChat,
            onRetryIdentity = viewModel::retryIdentity,
            onNext = viewModel::openRangeSetup,
        )
        }
        ArchiveSetupStep.RANGE -> RangeSetupScreen(
            state = state,
            onBack = if (state.preparingIncrementalUpdate) leaveSetup else viewModel::backFromRange,
            onDateRange = viewModel::selectDateRange,
            onStartDate = viewModel::updateCustomStartDate,
            onEndDate = viewModel::updateCustomEndDate,
            onKind = viewModel::toggleContentKind,
            onMode = viewModel::selectOutputMode,
            onKeepSavingNewContent = viewModel::setKeepSavingNewContent,
            onTree = viewModel::setTargetTreeUri,
            onScan = viewModel::startMessageScan,
            onStopScan = viewModel::stopMessageScan,
        )
        ArchiveSetupStep.SUMMARY -> ScanSummaryScreen(
            state = state,
            onBack = if (state.preparingIncrementalUpdate) leaveSetup else viewModel::backFromRange,
            onUnverifiedConfirmed = viewModel::setUnverifiedFolderConfirmation,
            onPrepareExport = prepareWithNotification,
            onEditDownloadConditions = onEditDownloadConditions,
        )
    }
}

@Composable
private fun CryptoRecoveryScreen(
    state: ArchiveSetupState,
    onBack: () -> Unit,
    onRequestRecovery: () -> Unit,
    onDismiss: () -> Unit,
    onConfirm: () -> Unit,
) {
    Column(
        Modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(24.dp),
        verticalArrangement = Arrangement.Center,
    ) {
        Text("上次查找记录无法打开", style = MaterialTheme.typography.headlineSmall, fontWeight = FontWeight.Bold)
        Spacer(Modifier.height(12.dp))
        Text("群藏不会自行删除记录。若要继续查找历史发送者，需要你确认清除旧的查找进度。Telegram 消息和已经保存的文件不会受影响。")
        SetupMessage(state.message, state.messageIsError)
        Spacer(Modifier.height(16.dp))
        Button(
            onClick = onRequestRecovery,
            enabled = !state.recoveringCrypto,
            modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp),
        ) { Text(if (state.recoveringCrypto) "正在清理…" else "清除旧记录并重新开始") }
        TextButton(onClick = onBack, modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp)) { Text("暂不处理") }
    }
    if (state.confirmCryptoRecovery) {
        AlertDialog(
            onDismissRequest = onDismiss,
            title = { Text("确认清除旧的查找记录？") },
            text = { Text("这会清除这部手机上未完成的历史发送者查找进度。Telegram 消息和已经保存的文件不会被删除，此操作无法撤销。") },
            confirmButton = { TextButton(onClick = onConfirm, modifier = Modifier.heightIn(min = 48.dp)) { Text("确认清除") } },
            dismissButton = { TextButton(onClick = onDismiss, modifier = Modifier.heightIn(min = 48.dp)) { Text("取消") } },
        )
    }
}

@Composable
private fun ChatChooserScreen(
    state: ArchiveSetupState,
    onBack: () -> Unit,
    onList: (ChatListKind) -> Unit,
    onQuery: (String) -> Unit,
    onLoadMore: () -> Unit,
    onChat: (ChatSummary) -> Unit,
    onDismiss: () -> Unit,
    onConfirm: () -> Unit,
    onContinueRestoredTask: (String) -> Unit,
    onDiscardRestoredTask: () -> Unit,
) {
    var confirmDiscard by remember { mutableStateOf(false) }
    Scaffold(
        topBar = {
            TopAppBar(
                title = { Text("选择群聊") },
                navigationIcon = {
                    TextButton(
                        onClick = onBack,
                        modifier = Modifier.heightIn(min = 48.dp),
                    ) { Text("返回") }
                },
            )
        },
    ) { paddingValues ->
    Column(Modifier.fillMaxSize().padding(paddingValues).padding(horizontal = 16.dp)) {
        Text("这里只搜索手机当前已加载的聊天；找不到时可点“加载更多”。")
        state.restoredTask?.let { task ->
            Card(Modifier.fillMaxWidth().padding(vertical = 8.dp)) {
                Column(Modifier.padding(16.dp)) {
                    Text("上次保存任务已保留", fontWeight = FontWeight.SemiBold)
                    Text(
                        when (task.resumeFromState ?: task.state) {
                            com.wangzexiang.quncang.jobs.model.JobState.SCANNING -> "上次停在：读取消息"
                            com.wangzexiang.quncang.jobs.model.JobState.PROBING -> "上次停在：检查保存空间"
                            com.wangzexiang.quncang.jobs.model.JobState.READY -> "上次停在：已准备保存"
                            else -> "上次任务可恢复"
                        },
                    )
                    Text("已读取 ${task.visitedItems} 条消息，其中 ${task.scannedItems} 条符合条件。")
                    Button(
                        onClick = { onContinueRestoredTask(task.jobId) },
                        modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp),
                    ) { Text("继续上次任务") }
                    TextButton(onClick = { confirmDiscard = true }, modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp)) {
                        Text("清除后重新选择")
                    }
                }
            }
        }
        Spacer(Modifier.height(12.dp))
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            FilterChip(
                selected = state.chatList == ChatListKind.MAIN,
                onClick = { onList(ChatListKind.MAIN) },
                label = { Text("主列表") },
                modifier = Modifier.heightIn(min = 48.dp),
            )
            FilterChip(
                selected = state.chatList == ChatListKind.ARCHIVE,
                onClick = { onList(ChatListKind.ARCHIVE) },
                label = { Text("已收起") },
                modifier = Modifier.heightIn(min = 48.dp),
            )
        }
        OutlinedTextField(
            value = state.chatQuery,
            onValueChange = onQuery,
            label = { Text("搜索已加载聊天") },
            singleLine = true,
            modifier = Modifier.fillMaxWidth().heightIn(min = 56.dp),
        )
        SetupMessage(state.message, state.messageIsError)
        LazyColumn(Modifier.weight(1f).fillMaxWidth()) {
            if (state.visibleChats.isEmpty() && state.chatList !in state.loadingChatLists) {
                item { Text("还没有找到群聊。可以换关键词，或加载更多聊天。", Modifier.padding(vertical = 24.dp)) }
            }
            items(state.visibleChats, key = { it.chatId }) { chat ->
                Card(
                    Modifier
                        .fillMaxWidth()
                        .padding(vertical = 4.dp)
                        .heightIn(min = 64.dp)
                        .semantics { contentDescription = "选择群聊 ${chat.title}" }
                        .clickable(role = Role.Button) { onChat(chat) },
                ) {
                    Row(Modifier.fillMaxWidth().padding(16.dp), verticalAlignment = Alignment.CenterVertically) {
                        Text(chat.title, modifier = Modifier.weight(1f), maxLines = 2, overflow = TextOverflow.Ellipsis)
                        if (chat.hasProtectedContent) {
                            Text(
                                "需检查",
                                color = MaterialTheme.colorScheme.error,
                                fontWeight = FontWeight.SemiBold,
                                modifier = Modifier.semantics {
                                    contentDescription = "保存时会自动逐项检查完整性"
                                },
                            )
                        }
                    }
                }
            }
            item {
                OutlinedButton(
                    onClick = onLoadMore,
                    enabled = state.canLoadMoreChats && state.chatList !in state.loadingChatLists,
                    modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp),
                ) { Text(if (state.chatList in state.loadingChatLists) "正在加载…" else if (state.canLoadMoreChats) "加载更多" else "已加载全部") }
            }
        }
    }
    }
    state.pendingChat?.let { chat ->
        AlertDialog(
            onDismissRequest = onDismiss,
            title = {
                Text("确认选择")
            },
            text = {
                Column {
                    if (chat.hasProtectedContent) {
                        Text("将从“${chat.title}”读取你有权查看的消息。")
                        Spacer(Modifier.height(8.dp))
                        Text("群藏会在保存时自动逐项检查，损坏或不完整的内容不会写入保存结果。")
                    } else {
                        Text("将从“${chat.title}”读取你有权查看的消息。")
                    }
                }
            },
            confirmButton = {
                TextButton(onClick = onConfirm, modifier = Modifier.heightIn(min = 48.dp)) {
                    Text("继续选择发送者")
                }
            },
            dismissButton = {
                TextButton(onClick = onDismiss, modifier = Modifier.heightIn(min = 48.dp)) {
                    Text("取消")
                }
            },
        )
    }
    if (confirmDiscard) {
        AlertDialog(
            onDismissRequest = { confirmDiscard = false },
            title = { Text("清除上次任务？") },
            text = { Text("已保存到手机的成果不会删除，但这份未完成任务的进度无法恢复。") },
            confirmButton = {
                TextButton(
                    onClick = { confirmDiscard = false; onDiscardRestoredTask() },
                    modifier = Modifier.heightIn(min = 48.dp),
                ) { Text("确认清除") }
            },
            dismissButton = {
                TextButton(onClick = { confirmDiscard = false }, modifier = Modifier.heightIn(min = 48.dp)) {
                    Text("保留任务")
                }
            },
        )
    }
}

@Composable
private fun SenderChooserScreen(
    state: ArchiveSetupState,
    onSource: (SenderSource) -> Unit,
    onQuery: (String) -> Unit,
    onStartScan: () -> Unit,
    onStopScan: () -> Unit,
    onRestartScan: () -> Unit,
    onSender: (SenderRef) -> Unit,
    onChangeChat: () -> Unit,
    onRetryIdentity: (SenderRef) -> Unit,
    onNext: () -> Unit,
) {
    val compactAccessibilityLayout = LocalDensity.current.fontScale >= 1.5f ||
        LocalConfiguration.current.screenHeightDp < 560
    Scaffold(
        topBar = {
            TopAppBar(
                title = { Text("选择发送者") },
                navigationIcon = {
                    TextButton(onClick = onChangeChat, modifier = Modifier.heightIn(min = 48.dp)) { Text("返回") }
                },
                actions = {
                    TextButton(onClick = onChangeChat, modifier = Modifier.heightIn(min = 48.dp)) { Text("更换群聊") }
                },
            )
        },
        bottomBar = {
            if (state.selectedSender != null) {
                Button(
                    onClick = onNext,
                    modifier = Modifier.fillMaxWidth().padding(16.dp).heightIn(min = 48.dp),
                ) { Text("下一步：设置范围") }
            }
        },
    ) { paddingValues ->
    Column(
        Modifier.fillMaxSize().padding(paddingValues).let {
            if (compactAccessibilityLayout) it.verticalScroll(rememberScrollState()) else it
        }.padding(horizontal = 16.dp),
    ) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Text(state.selectedChat?.title.orEmpty(), maxLines = 2, overflow = TextOverflow.Ellipsis)
        }
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            FilterChip(
                selected = state.senderSource == SenderSource.CURRENT,
                onClick = { onSource(SenderSource.CURRENT) },
                label = { Text("当前成员") },
                modifier = Modifier.heightIn(min = 48.dp),
            )
            FilterChip(
                selected = state.senderSource == SenderSource.HISTORY,
                onClick = { onSource(SenderSource.HISTORY) },
                label = { Text("历史发送者") },
                modifier = Modifier.heightIn(min = 48.dp),
            )
        }
        state.selectedSender?.let { sender ->
            val identity = state.identities[sender]
            Card(Modifier.fillMaxWidth().padding(vertical = 8.dp)) {
                Column(Modifier.padding(14.dp)) {
                    Text("已选发送者", style = MaterialTheme.typography.labelLarge)
                    Text(
                        identity?.displayName?.takeIf { it.isNotBlank() } ?: "身份名称暂不可用",
                        style = MaterialTheme.typography.titleMedium,
                        fontWeight = FontWeight.SemiBold,
                    )
                    senderDisambiguation(state, sender)?.let { Text(it) }
                }
            }
        }
        SetupMessage(state.message, state.messageIsError)
        if (state.senderSource == SenderSource.CURRENT) {
            OutlinedTextField(
                value = state.memberQuery,
                onValueChange = onQuery,
                label = { Text("搜索当前成员") },
                supportingText = { Text("输入姓名或用户名") },
                singleLine = true,
                modifier = Modifier.fillMaxWidth().heightIn(min = 56.dp),
            )
            CoverageText(state)
            val currentSenders = state.currentDirectory?.members?.map { it.sender }.orEmpty()
            when {
                state.loadingMembers -> {
                    LinearProgressIndicator(Modifier.fillMaxWidth())
                    Text("正在读取成员…", color = MaterialTheme.colorScheme.onSurfaceVariant)
                    if (!compactAccessibilityLayout) Spacer(Modifier.weight(1f))
                }
                state.memberLoadFailed -> {
                    Text("暂时无法读取成员。可以修改搜索词再试，或使用历史发送者查找。")
                    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                        OutlinedButton(onClick = { onQuery(state.memberQuery) }, modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp)) {
                            Text("重试")
                        }
                        Button(onClick = { onSource(SenderSource.HISTORY) }, modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp)) {
                            Text("查找历史发送者")
                        }
                    }
                    if (!compactAccessibilityLayout) Spacer(Modifier.weight(1f))
                }
                currentSenders.isEmpty() -> {
                    Text(if (state.memberQuery.isBlank()) "当前没有可选择的成员。" else "没有找到“${state.memberQuery}”。")
                    if (state.memberQuery.isNotBlank()) {
                        OutlinedButton(onClick = { onQuery("") }, modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp)) {
                            Text("清除搜索")
                        }
                    }
                    Button(
                        onClick = { onSource(SenderSource.HISTORY) },
                        modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp),
                    ) { Text("查找历史发送者") }
                    Spacer(Modifier.weight(1f))
                }
                else -> SenderList(
                    senders = currentSenders,
                    state = state,
                    onSender = onSender,
                    onRetryIdentity = onRetryIdentity,
                    modifier = if (compactAccessibilityLayout) Modifier else Modifier.weight(1f),
                    stacked = compactAccessibilityLayout,
                )
            }
        } else {
            Text("这里会从群聊消息中查找曾经发过言的人。可以随时停止，之后继续。")
            if (state.scanningHistory) LinearProgressIndicator(Modifier.fillMaxWidth())
            Text("已查看 ${state.scannedRawMessages} 条消息 · 找到 ${state.historySenders.size} 位发送者")
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Button(
                    onClick = if (state.scanningHistory) onStopScan else onStartScan,
                    enabled = !state.historyCompleted || state.scanningHistory,
                    modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp),
                ) { Text(if (state.scanningHistory) "停止查找" else if (state.scannedRawMessages > 0) "继续查找" else "开始查找") }
                if (state.historyCompleted) {
                    OutlinedButton(onClick = onRestartScan, modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp)) { Text("重新查找") }
                }
            }
            if (state.historyCompleted) Text("历史发送者已查找完成")
            if (state.historySenders.isEmpty() && !state.scanningHistory) {
                Text(if (state.historyCompleted) "没有找到历史发送者。" else "点“开始查找”后，这里会显示找到的发送者。")
                if (!compactAccessibilityLayout) Spacer(Modifier.weight(1f))
            } else {
                SenderList(
                    senders = state.historySenders.toList(),
                    state = state,
                    onSender = onSender,
                    onRetryIdentity = onRetryIdentity,
                    modifier = if (compactAccessibilityLayout) Modifier else Modifier.weight(1f),
                    stacked = compactAccessibilityLayout,
                )
            }
        }
    }
    }
}

@Composable
private fun RangeSetupScreen(
    state: ArchiveSetupState,
    onBack: () -> Unit,
    onDateRange: (ArchiveDateRange) -> Unit,
    onStartDate: (String) -> Unit,
    onEndDate: (String) -> Unit,
    onKind: (MessageContentKind, Boolean) -> Unit,
    onMode: (OutputMode) -> Unit,
    onKeepSavingNewContent: (Boolean) -> Unit,
    onTree: (android.net.Uri) -> Unit,
    onScan: () -> Unit,
    onStopScan: () -> Unit,
) {
    val context = LocalContext.current
    var dateBeingPicked by remember { mutableStateOf<DateField?>(null) }
    val treeLauncher = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocumentTree()) { uri ->
        uri?.let { selectedUri ->
            runCatching {
                context.contentResolver.takePersistableUriPermission(
                    selectedUri,
                    Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_GRANT_WRITE_URI_PERMISSION,
                )
            }.onSuccess {
                // Never persist a target that will disappear after process/OEM background death.
                onTree(selectedUri)
            }.onFailure {
                android.widget.Toast.makeText(
                    context, "无法长期访问这个文件夹，请换一个位置后重试。",
                    android.widget.Toast.LENGTH_LONG,
                ).show()
            }
        }
    }
    Scaffold(
        topBar = {
            TopAppBar(
                title = { Text("选择要保存的内容") },
                navigationIcon = {
                    TextButton(onClick = onBack, enabled = !state.scanningMessages, modifier = Modifier.heightIn(min = 48.dp)) { Text("返回") }
                },
            )
        },
        bottomBar = {
            Column(Modifier.fillMaxWidth().padding(16.dp)) {
                when {
                    state.includedKinds.isEmpty() -> Text("请先选择至少一种要保存的内容")
                    state.targetTreeUri == null -> Text("还差一步：选择保存文件夹")
                }
                Button(
                    onClick = when {
                        state.scanningMessages -> onStopScan
                        state.targetTreeUri == null -> ({ treeLauncher.launch(null) })
                        else -> onScan
                    },
                    enabled = state.scanningMessages || state.includedKinds.isNotEmpty(),
                    modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp),
                ) {
                    Text(
                        when {
                            state.scanningMessages -> "停止并保留进度"
                            state.includedKinds.isEmpty() -> "请先选择内容类型"
                            state.targetTreeUri == null -> "选择保存文件夹"
                            else -> "读取内容并准备保存"
                        },
                    )
                }
            }
        },
    ) { paddingValues ->
        Column(
            Modifier.fillMaxSize().padding(paddingValues).verticalScroll(rememberScrollState()).padding(16.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            if (state.incrementalUpdate) {
                Card(Modifier.fillMaxWidth()) {
                    Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                        Text("正在保存新增内容", style = MaterialTheme.typography.titleLarge)
                        Text("已沿用原群聊、发送者、内容类型和保存方式，只查找上次成功后的新内容。")
                        Text("如需更改这些设置，请返回并选择“重新选择并保存”。", style = MaterialTheme.typography.bodySmall)
                    }
                }
            } else {
            Text("日期", style = MaterialTheme.typography.titleLarge)
            listOf(
                ArchiveDateRange.ALL to "全部时间",
                ArchiveDateRange.LAST_7_DAYS to "最近 7 天",
                ArchiveDateRange.LAST_30_DAYS to "最近 30 天",
                ArchiveDateRange.THIS_MONTH to "本月",
                ArchiveDateRange.LAST_YEAR to "最近一年",
                ArchiveDateRange.CUSTOM to "自定义日期",
            ).forEach { (value, label) ->
                SelectionRow(label, state.dateRange == value) { onDateRange(value) }
            }
            if (state.dateRange == ArchiveDateRange.CUSTOM) {
                OutlinedButton(
                    onClick = { dateBeingPicked = DateField.START },
                    modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp),
                ) { Text("开始日期：${state.customStartDate.ifBlank { "请选择" }}") }
                OutlinedButton(
                    onClick = { dateBeingPicked = DateField.END },
                    modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp),
                ) { Text("结束日期：${state.customEndDate.ifBlank { "请选择" }}（包含当天）") }
            }
            Text("消息类型", style = MaterialTheme.typography.titleLarge)
            MessageContentKind.entries.forEach { kind ->
                val label = when (kind) {
                    MessageContentKind.TEXT -> "文字"
                    MessageContentKind.PHOTO -> "图片"
                    MessageContentKind.VIDEO -> "视频"
                    MessageContentKind.DOCUMENT -> "文件"
                    MessageContentKind.OTHER -> "其他消息"
                }
                ToggleRow(label, kind in state.includedKinds) { onKind(kind, it) }
            }
            if (state.includedKinds.isEmpty()) {
                OutlinedButton(
                    onClick = { MessageContentKind.entries.forEach { onKind(it, true) } },
                    modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp),
                ) { Text("选择全部内容类型") }
            }
            Text("输出方式", style = MaterialTheme.typography.titleLarge)
            SelectionRow("保存为文件夹（推荐）", state.outputMode == OutputMode.FOLDER_ONLY) {
                onMode(OutputMode.FOLDER_ONLY)
            }
            SelectionRow("同时生成 ZIP（需要更多空间）", state.outputMode == OutputMode.FOLDER_AND_ZIP) {
                onMode(OutputMode.FOLDER_AND_ZIP)
            }
            Text("下次更省事", style = MaterialTheme.typography.titleLarge)
            ToggleRow("以后只保存新内容", state.keepSavingNewContent, onKeepSavingNewContent)
            Text(
                if (state.keepSavingNewContent) {
                    "首次仍按上面的日期范围保存。以后会自动从上次成功的位置继续。"
                } else "本次是单独保存。",
                style = MaterialTheme.typography.bodySmall,
            )
            }
            Text("保存位置", style = MaterialTheme.typography.titleLarge)
            if (state.targetTreeUri == null) {
                Text("尚未选择。点下方“选择保存文件夹”即可继续。")
            } else {
                Text("已选择保存文件夹")
                OutlinedButton(
                    onClick = { treeLauncher.launch(state.targetTreeUri) },
                    modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp),
                ) { Text("更换保存文件夹") }
            }
            if (state.scanningMessages) {
                LinearProgressIndicator(
                    Modifier.fillMaxWidth().semantics {
                        liveRegion = LiveRegionMode.Polite
                        stateDescription = "正在读取消息，无法预估总进度"
                    },
                )
                Text("正在逐页读取消息并计算所需空间，请保持网络连接。")
            }
            SetupMessage(state.message, state.messageIsError)
            Spacer(Modifier.height(96.dp))
        }
    }
    dateBeingPicked?.let { field ->
        CalendarDateDialog(
            initialDate = when (field) {
                DateField.START -> state.customStartDate
                DateField.END -> state.customEndDate
            },
            onDismiss = { dateBeingPicked = null },
            onSelected = { value ->
                if (field == DateField.START) onStartDate(value) else onEndDate(value)
                dateBeingPicked = null
            },
        )
    }
}

private enum class DateField { START, END }

@Composable
private fun CalendarDateDialog(
    initialDate: String,
    onDismiss: () -> Unit,
    onSelected: (String) -> Unit,
) {
    val initialMillis = runCatching {
        LocalDate.parse(initialDate).atStartOfDay(ZoneOffset.UTC).toInstant().toEpochMilli()
    }.getOrNull()
    val pickerState = androidx.compose.material3.rememberDatePickerState(
        initialSelectedDateMillis = initialMillis,
    )
    DatePickerDialog(
        onDismissRequest = onDismiss,
        confirmButton = {
            TextButton(
                enabled = pickerState.selectedDateMillis != null,
                onClick = {
                    pickerState.selectedDateMillis?.let { millis ->
                        onSelected(Instant.ofEpochMilli(millis).atZone(ZoneOffset.UTC).toLocalDate().toString())
                    }
                },
            ) { Text("确定") }
        },
        dismissButton = { TextButton(onClick = onDismiss) { Text("取消") } },
    ) { DatePicker(state = pickerState) }
}

@Composable
internal fun ScanSummaryScreen(
    state: ArchiveSetupState,
    onBack: () -> Unit,
    onUnverifiedConfirmed: (Boolean) -> Unit,
    onPrepareExport: () -> Unit,
    onEditDownloadConditions: () -> Unit = {},
) {
    val result = state.scanResult ?: return
    val summary = result.summary
    val readiness = result.readiness
    val hasMatches = summary.matchedItems > 0
    var detailsExpanded by remember { mutableStateOf(false) }
    val canPrepare = hasMatches && (readiness.status == SpaceReadinessStatus.READY ||
        (readiness.status == SpaceReadinessStatus.BLOCKED_UNVERIFIED &&
            state.outputMode == OutputMode.FOLDER_ONLY && state.confirmUnverifiedFolderOnly))
    Scaffold(
        topBar = {
            TopAppBar(
                title = { Text("确认保存") },
                navigationIcon = {
                    TextButton(
                        onClick = onBack,
                        enabled = !state.preparingExport,
                        modifier = Modifier.heightIn(min = 48.dp),
                    ) { Text("返回") }
                },
            )
        },
        bottomBar = {
            Button(
                onClick = onPrepareExport,
                enabled = canPrepare && !state.readyForExport && !state.preparingExport,
                modifier = Modifier.fillMaxWidth().padding(16.dp).heightIn(min = 48.dp),
            ) {
                Text(
                    when {
                        result.noNewContent -> "无需保存"
                        state.readyForExport -> "已准备好"
                        state.preparingExport -> "正在准备…"
                        else -> "开始保存"
                    },
                )
            }
        },
    ) { paddingValues ->
        Column(
            Modifier.fillMaxSize().padding(paddingValues).verticalScroll(rememberScrollState()).padding(16.dp),
            verticalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            val estimate = summary.spaceEstimate
            val peakBytes = if (state.outputMode == OutputMode.FOLDER_AND_ZIP) {
                estimate.folderAndZipPeakBytes.value
            } else {
                estimate.folderOnlyPeakBytes.value
            }
            val verdictTitle = when {
                result.noNewContent -> "已是最新"
                !hasMatches -> "没有找到符合条件的消息"
                readiness.status == SpaceReadinessStatus.READY -> "可以开始保存"
                readiness.status == SpaceReadinessStatus.BLOCKED_INSUFFICIENT -> "手机空间不足"
                else -> "还需要确认保存空间"
            }
            val verdictBody = when {
                result.noNewContent -> "上次成功后没有新内容，本次不会生成空文件夹或空压缩包。"
                !hasMatches -> "请返回放宽日期或内容类型，也可以重新选择发送者。"
                readiness.status == SpaceReadinessStatus.READY ->
                    "找到 ${summary.matchedItems} 条消息，预计${conservativeDurationSummary(summary.matchedItems, summary.mediaBytes.knownBytes.value, summary.mediaBytes.unknownItemCount)}。"
                readiness.status == SpaceReadinessStatus.BLOCKED_INSUFFICIENT ->
                    "请选择空间更大的文件夹，或减少要保存的日期和内容类型。"
                else -> "手机没有告诉群藏这个文件夹还剩多少空间。"
            }
            Card(
                Modifier.fillMaxWidth().semantics {
                    liveRegion = if (!hasMatches || readiness.status == SpaceReadinessStatus.BLOCKED_INSUFFICIENT) {
                        LiveRegionMode.Assertive
                    } else LiveRegionMode.Polite
                    if (!hasMatches || readiness.status == SpaceReadinessStatus.BLOCKED_INSUFFICIENT) error(verdictTitle)
                },
            ) {
                Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                    Text(verdictTitle, style = MaterialTheme.typography.titleLarge)
                    Text(verdictBody)
                    result.lastSuccessEpochMillis?.let { timestamp ->
                        Text(
                            "上次成功：" + java.text.SimpleDateFormat(
                                "yyyy-MM-dd HH:mm", java.util.Locale.getDefault(),
                            ).format(java.util.Date(timestamp)),
                            style = MaterialTheme.typography.bodySmall,
                        )
                    }
                }
            }
            Card(Modifier.fillMaxWidth()) {
                Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                    Text("什么时候开始下载", style = MaterialTheme.typography.titleMedium)
                    Text(
                        listOfNotNull(
                            if (state.networkPolicy == com.wangzexiang.quncang.jobs.model.NetworkPolicy.UNMETERED) "连接 Wi-Fi 后" else "有网络时",
                            if (state.requiresCharging) "并且手机正在充电" else null,
                        ).joinToString("，") + "开始。",
                    )
                    TextButton(
                        onClick = onEditDownloadConditions,
                        modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp),
                    ) { Text("修改下载条件") }
                }
            }
            TextButton(
                onClick = { detailsExpanded = !detailsExpanded },
                modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp),
            ) { Text(if (detailsExpanded) "收起保存明细" else "查看保存明细") }
            if (detailsExpanded) {
                Text("本次保存内容", style = MaterialTheme.typography.titleLarge)
                SummaryLine("群聊", state.selectedChat?.title ?: "已选群聊")
                SummaryLine("发送者", selectedSenderSummary(state))
                SummaryLine("日期", if (state.restoredSummary) "沿用上次的选择" else dateRangeSummary(state))
                SummaryLine("内容", contentKindsSummary(state.includedKinds))
                SummaryLine("保存到", if (state.targetTreeUri == null) "未选择文件夹" else "你选择的文件夹")
                SummaryLine("保存方式", if (state.outputMode == OutputMode.FOLDER_AND_ZIP) "文件夹 + ZIP" else "文件夹")
                SummaryLine("以后继续", if (state.keepSavingNewContent) "只保存上次成功后的新内容" else "不自动继续")
                Text("内容数量", style = MaterialTheme.typography.titleLarge)
                Text("文字 ${summary.textItems} · 图片 ${summary.photoItems} · 视频 ${summary.videoItems} · 文件 ${summary.documentItems} · 其他 ${summary.otherItems}")
                Text("群藏共查看了 ${summary.visitedItems} 条消息。")
                Text("预计所需空间", style = MaterialTheme.typography.titleLarge)
                SummaryLine("要保存的媒体", mediaSizeSummary(summary.mediaBytes.knownBytes.value, summary.mediaBytes.unknownItemCount))
                SummaryLine("保存时临时占用", formatBytes(estimate.temporaryBytes.value))
                SummaryLine("保存后的文件夹", formatBytes(estimate.folderBytes.value))
                SummaryLine("ZIP 压缩包", if (state.outputMode == OutputMode.FOLDER_AND_ZIP) formatBytes(estimate.zipBytes.value) else "本次不生成")
                SummaryLine("最多需要", formatBytes(peakBytes))
                SummaryLine("手机空间", targetCapacitySummary(readiness))
                Text("Telegram 速度、网络和手机性能会影响实际用时。", style = MaterialTheme.typography.bodySmall)
            }
            if (readiness.status == SpaceReadinessStatus.BLOCKED_UNVERIFIED) {
                if (state.outputMode == OutputMode.FOLDER_ONLY) {
                    ToggleRow("我已确认这个文件夹空间足够，继续保存", state.confirmUnverifiedFolderOnly, onUnverifiedConfirmed)
                } else {
                    Text("请返回选择“保存为文件夹”，确认空间后再继续。", color = MaterialTheme.colorScheme.error)
                }
            }
            SetupMessage(state.message, state.messageIsError)
            if (state.readyForExport) {
                Text("任务已准备好。下载、检查和写入完成后，应用会明确显示“保存已完成”。")
            }
            Spacer(Modifier.height(96.dp))
        }
    }
}

@Composable
private fun SummaryLine(label: String, value: String) {
    if (LocalDensity.current.fontScale >= 1.5f) {
        Column(Modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(2.dp)) {
            Text("$label：", fontWeight = FontWeight.SemiBold)
            Text(value)
        }
    } else {
        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            Text("$label：", fontWeight = FontWeight.SemiBold)
            Text(value, modifier = Modifier.weight(1f))
        }
    }
}

private fun selectedSenderSummary(state: ArchiveSetupState): String {
    val sender = state.selectedSender ?: return "已选发送者"
    val name = state.identities[sender]?.displayName?.takeIf(String::isNotBlank) ?: "名称暂不可用"
    return senderDisambiguation(state, sender)?.let { "$name · $it" } ?: name
}

private fun dateRangeSummary(state: ArchiveSetupState): String = when (state.dateRange) {
    ArchiveDateRange.ALL -> "全部时间"
    ArchiveDateRange.LAST_7_DAYS -> "最近 7 天（包含今天）"
    ArchiveDateRange.LAST_30_DAYS -> "最近 30 天（包含今天）"
    ArchiveDateRange.THIS_MONTH -> "本月至今"
    ArchiveDateRange.LAST_YEAR -> "最近一年（包含今天）"
    ArchiveDateRange.CUSTOM -> "${state.customStartDate} 至 ${state.customEndDate}（包含首尾两天）"
}

private fun contentKindsSummary(kinds: Set<MessageContentKind>): String = MessageContentKind.entries
    .filter(kinds::contains)
    .joinToString("、") { kind ->
        when (kind) {
            MessageContentKind.TEXT -> "文字"
            MessageContentKind.PHOTO -> "图片"
            MessageContentKind.VIDEO -> "视频"
            MessageContentKind.DOCUMENT -> "文件"
            MessageContentKind.OTHER -> "其他消息"
        }
    }.ifBlank { "未选择" }

private fun mediaSizeSummary(knownBytes: Long, unknownItems: Long): String = buildString {
    append(formatBytes(knownBytes))
    if (unknownItems > 0) append("，另有 $unknownItems 项无法提前确认大小")
}

private fun targetCapacitySummary(readiness: com.wangzexiang.quncang.storage.SpaceReadiness): String =
    when (readiness.status) {
        SpaceReadinessStatus.READY -> {
            val provenMinimum = readiness.combinedSameVolumePeakBytes?.value
                ?: readiness.targetOutputBytes.value
            "已验证可满足本次至少 ${formatBytes(provenMinimum)}"
        }
        SpaceReadinessStatus.BLOCKED_INSUFFICIENT ->
            "本次整体空间不足（系统未提供可展示的精确数值）"
        SpaceReadinessStatus.BLOCKED_UNVERIFIED ->
            "手机无法可靠读取，未显示虚假数字"
    }

private fun conservativeDurationSummary(itemCount: Long, knownBytes: Long, unknownItems: Long): String {
    if (itemCount <= 0) return "无需导出"
    fun ceilDiv(value: Long, divisor: Long): Long = if (value <= 0) 0 else 1 + (value - 1) / divisor
    val fastSeconds = ceilDiv(knownBytes, 8L * 1024 * 1024) + ceilDiv(itemCount, 10)
    val slowTransferSeconds = ceilDiv(knownBytes, 512L * 1024)
    val slowItemSeconds = if (itemCount > Long.MAX_VALUE / 3) Long.MAX_VALUE else itemCount * 3
    val slowSeconds = if (Long.MAX_VALUE - slowTransferSeconds < slowItemSeconds) Long.MAX_VALUE
        else slowTransferSeconds + slowItemSeconds
    val lowerMinutes = maxOf(1, ceilDiv(fastSeconds, 60))
    val upperMinutes = maxOf(lowerMinutes, ceilDiv(slowSeconds, 60))
    val interval = if (lowerMinutes == upperMinutes) "约 $lowerMinutes 分钟"
        else "约 $lowerMinutes–$upperMinutes 分钟"
    return if (unknownItems > 0) "$interval，另有 $unknownItems 项大小未知，可能更久" else interval
}

@Composable
private fun SelectionRow(label: String, isSelected: Boolean, onClick: () -> Unit) {
    Row(
        Modifier.fillMaxWidth().heightIn(min = 48.dp).clickable(role = Role.RadioButton, onClick = onClick)
            .semantics { selected = isSelected; stateDescription = if (isSelected) "已选择" else "未选择" },
        verticalAlignment = Alignment.CenterVertically,
    ) {
        RadioButton(selected = isSelected, onClick = null)
        Text(label, modifier = Modifier.weight(1f))
    }
}

@Composable
private fun ToggleRow(label: String, checked: Boolean, onCheckedChange: (Boolean) -> Unit) {
    Row(
        Modifier.fillMaxWidth().heightIn(min = 48.dp)
            .toggleable(value = checked, role = Role.Checkbox) { onCheckedChange(it) }
            .semantics { stateDescription = if (checked) "已勾选" else "未勾选" },
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Checkbox(checked = checked, onCheckedChange = null)
        Text(label, modifier = Modifier.weight(1f))
    }
}

private fun formatBytes(bytes: Long): String = when {
    bytes >= 1024L * 1024 * 1024 -> "%.1f GB".format(bytes / (1024.0 * 1024 * 1024))
    bytes >= 1024L * 1024 -> "%.1f MB".format(bytes / (1024.0 * 1024))
    bytes >= 1024L -> "%.1f KB".format(bytes / 1024.0)
    else -> "$bytes B"
}

@Composable
private fun CoverageText(state: ArchiveSetupState) {
    val directory = state.currentDirectory
    if (directory == null) return
    val text = when (directory?.coverage) {
        null -> return
        MemberCoverage.COMPLETE -> "当前成员列表完整"
        MemberCoverage.VISIBLE_SUBSET -> when (directory.reason) {
            MemberCoverageReason.HIDDEN_MEMBERS -> "只能看到部分成员：群组启用了隐藏成员"
            else -> "只能看到 Telegram 允许访问的部分成员"
        }
        MemberCoverage.UNAVAILABLE -> when (directory.reason) {
            MemberCoverageReason.CHANNEL_PERMISSION_REQUIRED -> "当前账号无权读取频道成员，可从历史消息中查找"
            MemberCoverageReason.UNSUPPORTED_CHAT_TYPE -> "此聊天类型不提供成员列表，可从历史消息中查找"
            else -> "成员列表不可用，可从历史消息中查找"
        }
    }
    Text(text, color = MaterialTheme.colorScheme.onSurfaceVariant)
}

@Composable
private fun SenderList(
    senders: List<SenderRef>,
    state: ArchiveSetupState,
    onSender: (SenderRef) -> Unit,
    onRetryIdentity: (SenderRef) -> Unit,
    modifier: Modifier,
    stacked: Boolean = false,
) {
    val row: @Composable (SenderRef) -> Unit = { sender ->
            val identity = state.identities[sender]
            val selected = state.selectedSender == sender
            val disambiguation = senderDisambiguation(state, sender)
            Card(
                Modifier
                    .fillMaxWidth()
                    .padding(vertical = 4.dp)
                    .heightIn(min = 72.dp)
                    .clickable(role = Role.RadioButton) { onSender(sender) }
                    .semantics(mergeDescendants = true) {
                        this.selected = selected
                        stateDescription = if (selected) "已选择" else "未选择"
                        contentDescription = senderAccessibilityLabel(
                            identity = identity,
                            disambiguation = disambiguation,
                            selected = selected,
                            loadingFailed = sender in state.failedIdentities,
                        )
                    },
            ) {
                Column(Modifier.padding(12.dp)) {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        SafeLocalAvatar(identity)
                        Spacer(Modifier.width(12.dp))
                        Text(
                            identity?.displayName?.ifBlank { "名称不可用" }
                                ?: if (sender in state.failedIdentities) "身份解析失败" else "正在解析身份…",
                            fontWeight = FontWeight.SemiBold,
                            modifier = Modifier.weight(1f),
                        )
                    }
                    disambiguation?.let { Text(it) }
                    if (sender in state.failedIdentities) {
                        TextButton(onClick = { onRetryIdentity(sender) }, modifier = Modifier.heightIn(min = 48.dp)) {
                            Text("重试解析")
                        }
                    }
                    if (selected) Text("已选择", color = MaterialTheme.colorScheme.primary, fontWeight = FontWeight.Bold)
                }
            }
    }
    if (stacked) {
        Column(modifier.fillMaxWidth()) { senders.forEach { sender -> row(sender) } }
    } else {
        LazyColumn(modifier.fillMaxWidth()) {
            items(senders, key = { "${it::class.simpleName}:${it.stableId}" }) { sender -> row(sender) }
        }
    }
}

@Composable
private fun SafeLocalAvatar(identity: SenderIdentitySnapshot?) {
    val context = LocalContext.current
    val safeRoots = listOf(context.filesDir, context.cacheDir).mapNotNull {
        runCatching { it.canonicalFile }.getOrNull()
    }
    val avatar = identity?.avatar
    val path = avatar?.localPath?.takeIf { avatar.isDownloadingCompleted }
    val bitmap by produceState<android.graphics.Bitmap?>(initialValue = null, key1 = path) {
        value = withContext(Dispatchers.IO) {
            path?.let(::File)?.takeIf { file ->
                val canonical = runCatching { file.canonicalFile }.getOrNull()
                canonical != null && safeRoots.any { root ->
                    canonical.path.startsWith(root.path + File.separator)
                } && canonical.isFile && canonical.length() in 1..5_000_000
            }?.let { file ->
                runCatching {
                    val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
                    BitmapFactory.decodeFile(file.canonicalPath, bounds)
                    var sample = 1
                    while (bounds.outWidth / sample > 512 || bounds.outHeight / sample > 512) sample *= 2
                    BitmapFactory.decodeFile(
                        file.canonicalPath,
                        BitmapFactory.Options().apply { inSampleSize = sample },
                    )
                }.getOrNull()
            }
        }
    }
    if (bitmap != null) {
        Image(
            bitmap = bitmap!!.asImageBitmap(),
            contentDescription = null,
            modifier = Modifier.width(48.dp).height(48.dp),
        )
    } else {
        Card(Modifier.width(48.dp).height(48.dp)) {}
    }
}

private fun senderDisambiguation(state: ArchiveSetupState, sender: SenderRef): String? {
    val identity = state.identities[sender] ?: return null
    val visible = when (state.senderSource) {
        SenderSource.CURRENT -> state.currentDirectory?.members?.map { it.sender }.orEmpty()
        SenderSource.HISTORY -> state.historySenders.toList()
    }
    val name = identity.displayName.trim()
    val sameNameCount = visible.count { other ->
        state.identities[other]?.displayName?.trim()?.equals(name, ignoreCase = true) == true
    }
    if (name.isBlank() || sameNameCount < 2) return when (identity.state) {
        SenderIdentityState.ACTIVE -> null
        SenderIdentityState.DELETED -> "这个发送者已删除"
        SenderIdentityState.INACCESSIBLE -> "这个发送者目前不可访问"
    }
    val tail = sender.stableId.toString().takeLast(4)
    val kind = when (identity.kind) {
        SenderIdentityKind.USER -> "个人账号"
        SenderIdentityKind.CHAT_IDENTITY -> "匿名或群身份"
    }
    val username = identity.username?.takeIf { it.isNotBlank() }?.let { "@$it · " }.orEmpty()
    return "同名区分：$username$kind · 尾号 $tail"
}

internal fun senderAccessibilityLabel(
    identity: SenderIdentitySnapshot?,
    disambiguation: String?,
    selected: Boolean,
    loadingFailed: Boolean,
): String = listOfNotNull(
    "发送者",
    identity?.displayName?.takeIf { it.isNotBlank() }
        ?: if (loadingFailed) "名称读取失败" else "正在读取名称",
    disambiguation,
    when {
        loadingFailed -> "可重试"
        identity?.state == SenderIdentityState.DELETED -> "账号已删除"
        identity?.state == SenderIdentityState.INACCESSIBLE -> "目前不可访问"
        else -> null
    },
    if (selected) "已选择" else null,
).joinToString("，")

@Composable
private fun SetupMessage(message: String?, isError: Boolean) {
    message ?: return
    val recoverableNotice = isRecoverableNotice(message)
    Text(
        message,
        color = if (isError && !recoverableNotice) MaterialTheme.colorScheme.error
        else MaterialTheme.colorScheme.onSurfaceVariant,
        modifier = Modifier.semantics {
            liveRegion = if (isError && !recoverableNotice) LiveRegionMode.Assertive else LiveRegionMode.Polite
            if (isError && !recoverableNotice) error(message)
        },
    )
}

private fun isRecoverableNotice(message: String): Boolean =
    message.contains("已保留") && (message.contains("可以继续") || message.contains("可继续"))
