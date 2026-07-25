package com.wangzexiang.quncang.ui.media

import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.grid.GridCells
import androidx.compose.foundation.lazy.grid.LazyVerticalGrid
import androidx.compose.foundation.lazy.grid.items
import androidx.compose.foundation.lazy.grid.rememberLazyGridState
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.clickable
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.FilterChip
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBar
import androidx.compose.material3.AlertDialog
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshotFlow
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.error
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import androidx.lifecycle.viewmodel.compose.viewModel
import com.wangzexiang.quncang.telegram.api.ChatSummary
import com.wangzexiang.quncang.telegram.api.MediaBrowserFilter
import com.wangzexiang.quncang.telegram.api.MediaBrowserItem
import com.wangzexiang.quncang.telegram.api.QuickSaveMediaKind
import com.wangzexiang.quncang.telegram.api.TelegramFileService
import com.wangzexiang.quncang.telegram.api.TelegramMediaBrowserService
import com.wangzexiang.quncang.ui.quicksave.QuickSaveJobCreator
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import kotlinx.coroutines.flow.distinctUntilChanged

@Composable
internal fun MediaBrowserRoute(
    chats: List<ChatSummary>,
    service: TelegramMediaBrowserService,
    files: TelegramFileService,
    accountLocalId: String,
    viewModelKey: String,
    onJobCreated: (String) -> Unit,
    onRefreshChats: () -> Unit = {},
    onBack: () -> Unit,
) {
    val context = androidx.compose.ui.platform.LocalContext.current
    val gateway = remember(service, accountLocalId, context) {
        AndroidMediaBrowserGateway(service, QuickSaveJobCreator(context.applicationContext), accountLocalId)
    }
    val thumbnailLoader = remember(files) { MediaThumbnailLoader(files) }
    val selectionStore = remember(context) { AndroidMediaSelectionStore(context.applicationContext) }
    val browser: MediaBrowserViewModel = viewModel(
        key = viewModelKey,
        factory = MediaBrowserViewModel.Factory(gateway, selectionStore, accountLocalId),
    )
    val state by browser.state.collectAsState()
    LaunchedEffect(state.createdJobId) {
        state.createdJobId?.let {
            onJobCreated(it)
            browser.consumeCreatedJob()
        }
    }
    MediaBrowserScreen(
        chats = chats,
        state = state,
        thumbnailLoader = thumbnailLoader,
        onChat = browser::chooseChat,
        onFilter = browser::changeFilter,
        onToggle = browser::toggle,
        onViewAlbum = browser::viewAlbum,
        onToggleAlbum = browser::toggleAlbum,
        onLoadMore = browser::loadMore,
        onJumpToDate = browser::jumpToDate,
        onRetry = browser::retry,
        onSave = browser::save,
        onChooseAnotherChat = browser::chooseAnotherChat,
        onRefreshChats = onRefreshChats,
        onBack = onBack,
    )
}

@Composable
@OptIn(ExperimentalMaterial3Api::class)
internal fun MediaBrowserScreen(
    chats: List<ChatSummary>,
    state: MediaBrowserUiState,
    thumbnailLoader: MediaThumbnailLoader? = null,
    onChat: (ChatSummary) -> Unit = {},
    onFilter: (MediaBrowserFilter) -> Unit = {},
    onToggle: (com.wangzexiang.quncang.telegram.api.MediaBrowserKey) -> Unit = {},
    onViewAlbum: (Long) -> Unit = {},
    onToggleAlbum: (Long) -> Unit = {},
    onLoadMore: () -> Unit = {},
    onJumpToDate: (String) -> Unit = {},
    onRetry: () -> Unit = {},
    onSave: () -> Unit = {},
    onChooseAnotherChat: () -> Unit = {},
    onRefreshChats: () -> Unit = {},
    onBack: () -> Unit = {},
) {
    Scaffold(
        topBar = {
            TopAppBar(
                title = { Text(if (state.selectedChat == null) "选择群聊" else "挑选图片和视频") },
                navigationIcon = { TextButton(onClick = onBack) { Text("返回") } },
                actions = {
                    if (state.selectedChat != null) TextButton(onClick = onChooseAnotherChat) { Text("换群") }
                },
            )
        },
        bottomBar = {
            if (state.selectedChat != null) {
                Column(Modifier.fillMaxWidth().padding(12.dp)) {
                    Text("已选择 ${state.selectedCount} / 100 项")
                    Button(
                        onClick = onSave,
                        enabled = state.selectedCount > 0 && !state.saving,
                        modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp),
                    ) { Text(if (state.saving) "正在核对…" else "保存 ${state.selectedCount} 项") }
                }
            }
        },
    ) { padding ->
        if (state.selectedChat == null) {
            ChatPicker(chats, onChat, onRefreshChats, onBack, Modifier.fillMaxSize().padding(padding))
        } else {
            MediaGrid(state, thumbnailLoader, onFilter, onToggle, onViewAlbum, onToggleAlbum,
                onLoadMore, onJumpToDate, onRetry,
                Modifier.fillMaxSize().padding(padding))
        }
    }
}

@Composable
private fun ChatPicker(
    chats: List<ChatSummary>,
    onChat: (ChatSummary) -> Unit,
    onRefresh: () -> Unit,
    onBack: () -> Unit,
    modifier: Modifier,
) {
    if (chats.isEmpty()) {
        Column(modifier.padding(24.dp), verticalArrangement = Arrangement.Center) {
            Text("还没有可选择的群聊", style = MaterialTheme.typography.titleLarge)
            Text("群聊可能还在加载，也可能是网络暂时中断。")
            Button(onClick = onRefresh, modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp)) {
                Text("重新读取群聊")
            }
            TextButton(onClick = onBack, modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp)) {
                Text("返回首页")
            }
        }
        return
    }
    LazyColumn(modifier.padding(horizontal = 16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
        item { Text("选择要浏览的群聊。只读取最近媒体，不会扫描手机相册。", modifier = Modifier.padding(vertical = 12.dp)) }
        items(chats, key = { it.chatId }) { chat ->
            Card(onClick = { onChat(chat) }, modifier = Modifier.fillMaxWidth().heightIn(min = 64.dp)) {
                Text(chat.title, style = MaterialTheme.typography.titleMedium, modifier = Modifier.padding(16.dp))
            }
        }
    }
}

@Composable
private fun MediaGrid(
    state: MediaBrowserUiState,
    loader: MediaThumbnailLoader?,
    onFilter: (MediaBrowserFilter) -> Unit,
    onToggle: (com.wangzexiang.quncang.telegram.api.MediaBrowserKey) -> Unit,
    onViewAlbum: (Long) -> Unit,
    onToggleAlbum: (Long) -> Unit,
    onLoadMore: () -> Unit,
    onJumpToDate: (String) -> Unit,
    onRetry: () -> Unit,
    modifier: Modifier,
) {
    val gridState = rememberLazyGridState()
    val largeText = androidx.compose.ui.platform.LocalDensity.current.fontScale >= 1.8f
    val columnCount = if (largeText) 2 else 3
    var dateText by remember { mutableStateOf("") }
    var previewItem by remember { mutableStateOf<MediaBrowserItem?>(null) }
    var detailAlbumId by remember { mutableStateOf<Long?>(null) }
    LaunchedEffect(gridState, state.items.size, state.endReached) {
        snapshotFlow { gridState.layoutInfo.visibleItemsInfo.lastOrNull()?.index ?: -1 }
            .distinctUntilChanged().collect { last ->
                if (last >= state.items.lastIndex - 9) onLoadMore()
            }
    }
    Column(modifier) {
        Row(Modifier.fillMaxWidth().padding(horizontal = 8.dp), horizontalArrangement = Arrangement.spacedBy(6.dp)) {
            listOf(
                MediaBrowserFilter.PHOTO_AND_VIDEO to "全部",
                MediaBrowserFilter.PHOTO to "图片",
                MediaBrowserFilter.VIDEO to "视频",
            ).forEach { (filter, label) ->
                FilterChip(selected = state.filter == filter, onClick = { onFilter(filter) }, label = { Text(label) })
            }
        }
        val dateControls: @Composable () -> Unit = {
            androidx.compose.material3.OutlinedTextField(
                value = dateText, onValueChange = { dateText = it }, singleLine = true,
                label = { Text("跳到日期") }, placeholder = { Text("2026-07-19") },
                modifier = Modifier.fillMaxWidth(if (largeText) 1f else .75f),
            )
            TextButton(onClick = { onJumpToDate(dateText) }) { Text("查找") }
        }
        if (largeText) {
            Column(Modifier.fillMaxWidth().padding(horizontal = 8.dp)) { dateControls() }
        } else {
            Row(Modifier.fillMaxWidth().padding(horizontal = 8.dp), verticalAlignment = Alignment.CenterVertically) {
                dateControls()
            }
        }
        state.notice?.let { notice ->
            Text(
                notice,
                color = MaterialTheme.colorScheme.primary,
                modifier = Modifier.padding(8.dp).semantics { liveRegion = LiveRegionMode.Polite },
            )
        }
        state.error?.let {
            Row(
                Modifier.fillMaxWidth().padding(8.dp).semantics(mergeDescendants = true) {
                    liveRegion = LiveRegionMode.Assertive
                    error(it)
                },
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Text(it, color = MaterialTheme.colorScheme.error, modifier = Modifier.weight(1f))
                TextButton(onClick = onRetry) { Text("重试") }
            }
        }
        when {
            state.initialLoading -> Column(
                Modifier.fillMaxSize().semantics { liveRegion = LiveRegionMode.Polite },
                verticalArrangement = Arrangement.Center,
            ) {
                LinearProgressIndicator(Modifier.fillMaxWidth().padding(horizontal = 24.dp))
                Text("正在读取最近图片和视频…", modifier = Modifier.padding(24.dp))
            }
            state.items.isEmpty() && state.error == null -> Column(Modifier.fillMaxSize().padding(24.dp), verticalArrangement = Arrangement.Center) {
                Text("这个范围内没有图片或视频", style = MaterialTheme.typography.titleLarge)
                Text("可以切换上方筛选，或选择其他群聊。")
            }
            else -> LazyVerticalGrid(
                columns = GridCells.Fixed(columnCount),
                state = gridState,
                modifier = Modifier.weight(1f),
                horizontalArrangement = Arrangement.spacedBy(2.dp),
                verticalArrangement = Arrangement.spacedBy(2.dp),
            ) {
                items(state.items, key = { it.key.messageId }) { item ->
                    MediaCell(
                        item = item,
                        selected = item.key in state.selected,
                        loader = loader,
                        onToggle = { onToggle(item.key) },
                        onPreview = { previewItem = item },
                        onAlbum = {
                            detailAlbumId = item.mediaAlbumId
                            onViewAlbum(item.mediaAlbumId)
                        },
                    )
                }
                if (state.loadingMore) item(span = { androidx.compose.foundation.lazy.grid.GridItemSpan(columnCount) }) {
                    Text(
                        "正在加载更多…",
                        modifier = Modifier.padding(16.dp).semantics { liveRegion = LiveRegionMode.Polite },
                    )
                }
            }
        }
    }
    previewItem?.let { item ->
        MediaPreviewDialog(item, loader, onDismiss = { previewItem = null })
    }
    detailAlbumId?.let { albumId ->
        val albumItems = state.items.filter { it.mediaAlbumId == albumId }
        AlertDialog(
            onDismissRequest = { detailAlbumId = null },
            confirmButton = {
                if (albumItems.any { it.albumComplete }) {
                    val wholeSelected = albumId in state.selectedWholeAlbums
                    TextButton(
                        onClick = { onToggleAlbum(albumId) },
                        modifier = Modifier.semantics {
                            contentDescription = if (wholeSelected) {
                                "取消整组相册，共 ${albumItems.size} 项"
                            } else {
                                "选择整组相册，共 ${albumItems.size} 项"
                            }
                        },
                    ) { Text(if (wholeSelected) "取消整组" else "选择整组") }
                }
            },
            dismissButton = { TextButton(onClick = { detailAlbumId = null }) { Text("关闭") } },
            title = { Text("相册详情") },
            text = {
                Column {
                    Text(if (albumItems.any { it.albumComplete }) "共 ${albumItems.size} 项，已读取完整。" else "正在核对完整相册，暂不提供整组选项。")
                    albumItems.take(12).forEachIndexed { index, item ->
                        Text("${index + 1}. ${if (item.kind == QuickSaveMediaKind.PHOTO) "图片" else "视频"} · ${item.senderName} · ${item.readableDate()}")
                    }
                }
            },
        )
    }
}

@Composable
private fun MediaCell(
    item: MediaBrowserItem,
    selected: Boolean,
    loader: MediaThumbnailLoader?,
    onToggle: () -> Unit,
    onPreview: () -> Unit,
    onAlbum: () -> Unit,
) {
    var bitmap by remember(item.key) { mutableStateOf<android.graphics.Bitmap?>(null) }
    LaunchedEffect(item.key, loader) { bitmap = runCatching { loader?.load(item.thumbnail, 384, 384) }.getOrNull() }
    val description = buildString {
        append(if (item.kind == QuickSaveMediaKind.PHOTO) "图片" else "视频")
        append("，").append(item.readableDate()).append("，发送者 ").append(item.senderName)
        if (item.mediaAlbumId != 0L) append("，相册 ${item.albumItemCountInPage} 项")
        append(if (selected) "，已选择" else "，未选择")
    }
    Box(
        Modifier.fillMaxWidth().aspectRatio(1f)
            .testTag("media-cell")
            .background(MaterialTheme.colorScheme.surfaceVariant)
            .clickable(onClick = onPreview)
            .semantics(mergeDescendants = false) { contentDescription = description },
    ) {
        bitmap?.let {
            Image(it.asImageBitmap(), contentDescription = null, modifier = Modifier.fillMaxSize(), contentScale = ContentScale.Crop)
        } ?: Text(
            if (item.kind == QuickSaveMediaKind.PHOTO) "图片" else "视频",
            modifier = Modifier.align(Alignment.Center).clearAndSetSemantics { },
        )
        if (item.kind == QuickSaveMediaKind.VIDEO) {
            Text("▶ 视频", color = MaterialTheme.colorScheme.onPrimary,
                modifier = Modifier.align(Alignment.BottomStart).background(MaterialTheme.colorScheme.primary)
                    .padding(4.dp).clearAndSetSemantics { })
        }
        if (item.mediaAlbumId != 0L) {
            Text("相册 ${item.albumItemCountInPage}", modifier = Modifier.align(Alignment.TopStart)
                .background(MaterialTheme.colorScheme.surface.copy(alpha = .85f)).padding(4.dp)
                .clearAndSetSemantics { })
            TextButton(
                onClick = onAlbum,
                modifier = Modifier.align(Alignment.BottomEnd).semantics {
                    contentDescription = "查看相册，共 ${item.albumItemCountInPage} 项"
                },
            ) {
                Text("查看相册 ${item.albumItemCountInPage}项")
            }
        }
        TextButton(
            onClick = onToggle,
            modifier = Modifier.align(Alignment.TopEnd).semantics {
                contentDescription = buildString {
                    append(if (selected) "取消选择" else "选择")
                    append("，").append(if (item.kind == QuickSaveMediaKind.PHOTO) "图片" else "视频")
                    append("，").append(item.readableDate())
                    append("，发送者 ").append(item.senderName)
                }
            },
        ) {
        Text(if (selected) "✓ 已选" else "○", color = if (selected) MaterialTheme.colorScheme.onPrimary else MaterialTheme.colorScheme.onSurface,
            modifier = Modifier.background(if (selected) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.surface.copy(alpha = .85f))
                .padding(4.dp))
        }
    }
}

@Composable
private fun MediaPreviewDialog(item: MediaBrowserItem, loader: MediaThumbnailLoader?, onDismiss: () -> Unit) {
    var bitmap by remember(item.key) { mutableStateOf<android.graphics.Bitmap?>(null) }
    LaunchedEffect(item.key, loader) { bitmap = runCatching { loader?.load(item.thumbnail, 1_024, 1_024) }.getOrNull() }
    AlertDialog(
        onDismissRequest = onDismiss,
        confirmButton = { TextButton(onClick = onDismiss) { Text("关闭") } },
        title = { Text(if (item.kind == QuickSaveMediaKind.PHOTO) "图片预览" else "视频预览") },
        text = {
            Column {
                bitmap?.let { Image(it.asImageBitmap(), null, Modifier.fillMaxWidth().aspectRatio(1f), contentScale = ContentScale.Fit) }
                    ?: Box(Modifier.fillMaxWidth().aspectRatio(1f).background(MaterialTheme.colorScheme.surfaceVariant)) {
                        Text("缩略预览暂不可用", Modifier.align(Alignment.Center))
                    }
                Text("仅加载适配预览，不会自动下载原文件。")
            }
        },
    )
}

private fun MediaBrowserItem.readableDate(): String = runCatching {
    Instant.ofEpochSecond(sentAtEpochSeconds).atZone(ZoneId.systemDefault())
        .format(DateTimeFormatter.ofPattern("yyyy-MM-dd"))
}.getOrDefault("日期不可用")
