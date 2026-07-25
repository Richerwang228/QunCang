package com.wangzexiang.quncang.ui.quicksave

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
import androidx.compose.material3.Card
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import androidx.lifecycle.viewmodel.compose.viewModel
import com.wangzexiang.quncang.jobs.db.JobDatabase
import com.wangzexiang.quncang.ui.result.ArtifactOpenResult
import com.wangzexiang.quncang.ui.result.ArtifactShareResult
import com.wangzexiang.quncang.ui.result.VerifiedArtifactOpener
import com.wangzexiang.quncang.ui.result.VerifiedArtifactSharer
import java.text.DateFormat
import java.util.Date

@Composable
internal fun RecentSavedRoute(
    database: JobDatabase,
    accountLocalId: String,
    opener: VerifiedArtifactOpener,
    sharer: VerifiedArtifactSharer,
    viewModelKey: String,
    onBack: () -> Unit,
) {
    val factory = RecentSavedViewModel.Factory(
        RoomRecentSavedRepository(database, accountLocalId),
        RecentSavedActionGateway { action, item ->
            when (action) {
                RecentSavedAction.OPEN -> opener.openQuickSaveItem(
                    accountLocalId, item.jobId, item.chatId, item.messageId,
                ).toRecentActionResult()
                RecentSavedAction.SHARE -> sharer.shareQuickSave(
                    accountLocalId, item.jobId, item.chatId, item.messageId,
                ).toRecentActionResult()
            }
        },
    )
    val model: RecentSavedViewModel = viewModel(key = viewModelKey, factory = factory)
    val state by model.state.collectAsState()
    RecentSavedScreen(
        state = state,
        onBack = onBack,
        onRetryInitial = model::retryInitial,
        onLoadMore = model::loadMore,
        onRetryLoadMore = model::retryLoadMore,
        onOpen = model::open,
        onShare = model::share,
    )
}

@Composable
internal fun RecentSavedScreen(
    state: RecentSavedUiState,
    onBack: () -> Unit,
    onRetryInitial: () -> Unit,
    onLoadMore: () -> Unit,
    onRetryLoadMore: () -> Unit,
    onOpen: (RecentSavedItem) -> Unit,
    onShare: (RecentSavedItem) -> Unit,
) {
    BackHandler(onBack = onBack)
    Column(Modifier.fillMaxSize().padding(horizontal = 20.dp, vertical = 16.dp)) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.SpaceBetween,
        ) {
            Text("最近保存", style = MaterialTheme.typography.headlineSmall)
            TextButton(
                onClick = onBack,
                modifier = Modifier.heightIn(min = 48.dp).semantics {
                    contentDescription = "返回首页"
                },
            ) { Text("返回") }
        }
        Spacer(Modifier.height(4.dp))
        Text("只显示这个账号最近成功保存到手机的文件。")
        state.announcement?.let { announcement ->
            Spacer(Modifier.height(8.dp))
            Text(
                announcement,
                modifier = Modifier.semantics { liveRegion = LiveRegionMode.Polite }
                    .testTag("recent_saved_announcement"),
                style = MaterialTheme.typography.bodyMedium,
            )
        }
        Spacer(Modifier.height(12.dp))
        when {
            state.initialLoading -> LoadingState("正在读取最近保存的文件…")
            state.initialError -> RetryState(
                "暂时无法读取最近保存。你的文件没有被删除。",
                "重新加载",
                onRetryInitial,
            )
            state.items.isEmpty() -> EmptyState(onBack)
            else -> LazyColumn(
                modifier = Modifier.fillMaxSize(),
                verticalArrangement = Arrangement.spacedBy(12.dp),
            ) {
                items(
                    items = state.items,
                    key = { "${it.jobId}:${it.chatId}:${it.messageId}" },
                ) { item ->
                    RecentSavedCard(
                        item,
                        busy = state.busyItem == item,
                        onOpen = { onOpen(item) },
                        onShare = { onShare(item) },
                    )
                }
                item {
                    when {
                        state.loadingMore -> LoadingState("正在加载更多…")
                        state.loadMoreError -> RetryState(
                            "更多记录暂时没有加载出来。",
                            "重试加载更多",
                            onRetryLoadMore,
                        )
                        state.canLoadMore -> LaunchedEffect(state.items.size) { onLoadMore() }
                        else -> Text(
                            "已经到底了",
                            modifier = Modifier.fillMaxWidth().padding(16.dp),
                            style = MaterialTheme.typography.bodySmall,
                        )
                    }
                }
            }
        }
    }
}

@Composable
private fun RecentSavedCard(
    item: RecentSavedItem,
    busy: Boolean,
    onOpen: () -> Unit,
    onShare: () -> Unit,
) {
    Card(
        modifier = Modifier.fillMaxWidth().semantics(mergeDescendants = true) {
            contentDescription = "${item.mediaKind.toChineseKind()}，${item.displayName}，" +
                "${item.byteLength.toReadableSize()}，${item.savedAtEpochMillis.toReadableTime()}"
        },
    ) {
        Column(Modifier.fillMaxWidth().padding(16.dp)) {
            Text(item.mediaKind.toChineseKind(), style = MaterialTheme.typography.labelLarge)
            Spacer(Modifier.height(4.dp))
            Text(item.displayName, style = MaterialTheme.typography.titleMedium)
            Spacer(Modifier.height(6.dp))
            Text(
                "${item.byteLength.toReadableSize()} · ${item.savedAtEpochMillis.toReadableTime()}",
                style = MaterialTheme.typography.bodySmall,
            )
            Spacer(Modifier.height(12.dp))
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                OutlinedButton(
                    onClick = onOpen,
                    enabled = !busy,
                    modifier = Modifier.weight(1f).heightIn(min = 48.dp).semantics {
                        contentDescription = "打开 ${item.displayName}"
                    },
                ) { Text(if (busy) "检查中…" else "打开") }
                Button(
                    onClick = onShare,
                    enabled = !busy,
                    modifier = Modifier.weight(1f).heightIn(min = 48.dp).semantics {
                        contentDescription = "分享 ${item.displayName}"
                    },
                ) { Text(if (busy) "检查中…" else "分享") }
            }
        }
    }
}

@Composable
private fun LoadingState(label: String) {
    Row(
        Modifier.fillMaxWidth().padding(24.dp).semantics { liveRegion = LiveRegionMode.Polite },
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        CircularProgressIndicator()
        Text(label)
    }
}

@Composable
private fun RetryState(message: String, label: String, retry: () -> Unit) {
    Column(Modifier.fillMaxWidth().padding(vertical = 24.dp)) {
        Text(message)
        Spacer(Modifier.height(12.dp))
        Button(onClick = retry, modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp)) { Text(label) }
    }
}

@Composable
private fun EmptyState(onBack: () -> Unit) {
    Column(Modifier.fillMaxWidth().padding(vertical = 24.dp)) {
        Text("还没有最近保存")
        Spacer(Modifier.height(6.dp))
        Text("从首页点“快速保存”，保存成功后会出现在这里。")
        Spacer(Modifier.height(12.dp))
        TextButton(onClick = onBack, modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp)) {
            Text("返回首页")
        }
    }
}

private fun String.toChineseKind(): String = when (lowercase()) {
    "photo", "image" -> "图片"
    "video" -> "视频"
    "audio", "voice" -> "音频"
    else -> "文件"
}

private fun Long?.toReadableSize(): String = when {
    this == null || this < 0 -> "大小未知"
    this < 1024 -> "$this B"
    this < 1024 * 1024 -> "%.1f KB".format(this / 1024.0)
    this < 1024L * 1024 * 1024 -> "%.1f MB".format(this / (1024.0 * 1024))
    else -> "%.1f GB".format(this / (1024.0 * 1024 * 1024))
}

private fun Long.toReadableTime(): String = DateFormat.getDateTimeInstance(
    DateFormat.SHORT, DateFormat.SHORT,
).format(Date(this))

private fun ArtifactOpenResult.toRecentActionResult(): RecentSavedActionResult = when (this) {
    ArtifactOpenResult.OpenedSavedContent -> RecentSavedActionResult.Success("已打开文件。")
    ArtifactOpenResult.PermissionRequired -> RecentSavedActionResult.Failure("文件访问权限已失效，请重新保存后再试。")
    ArtifactOpenResult.WrongAccountOrMissing -> RecentSavedActionResult.Failure("这条保存记录已不存在。")
    is ArtifactOpenResult.FriendlyHint -> RecentSavedActionResult.Failure(message)
    else -> RecentSavedActionResult.Failure("无法安全打开这个文件。")
}

private fun ArtifactShareResult.toRecentActionResult(): RecentSavedActionResult = when (this) {
    ArtifactShareResult.Shared -> RecentSavedActionResult.Success("已打开系统分享面板。")
    ArtifactShareResult.PermissionRequired -> RecentSavedActionResult.Failure("文件访问权限已失效，请重新保存后再试。")
    ArtifactShareResult.SnapshotSpaceInsufficient -> RecentSavedActionResult.Failure(
        "手机可用空间不足，无法创建安全分享副本；本次没有分享原文件。",
    )
    ArtifactShareResult.WrongAccountOrMissing -> RecentSavedActionResult.Failure("这条保存记录已不存在。")
    ArtifactShareResult.NotReady -> RecentSavedActionResult.Failure("这个文件还没有保存完成。")
    ArtifactShareResult.IntegrityFailed -> RecentSavedActionResult.Failure("文件可能已被移动、删除或修改，本次没有分享。")
    ArtifactShareResult.ChangedDuringVerification -> RecentSavedActionResult.Failure("检查期间保存记录已更新，请再点一次分享。")
    ArtifactShareResult.NoHandler -> RecentSavedActionResult.Failure("手机上没有可用的分享应用。")
}
