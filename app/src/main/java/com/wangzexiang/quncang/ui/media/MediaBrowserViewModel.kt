package com.wangzexiang.quncang.ui.media

import androidx.lifecycle.ViewModel
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.viewModelScope
import com.wangzexiang.quncang.telegram.api.ChatSummary
import com.wangzexiang.quncang.telegram.api.MediaBrowserCursor
import com.wangzexiang.quncang.telegram.api.MediaBrowserFilter
import com.wangzexiang.quncang.telegram.api.MediaBrowserItem
import com.wangzexiang.quncang.telegram.api.MediaBrowserKey
import com.wangzexiang.quncang.telegram.api.TelegramMediaBrowserService
import com.wangzexiang.quncang.ui.quicksave.QuickSaveJobCreator
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch

internal data class MediaBrowserUiState(
    val selectedChat: ChatSummary? = null,
    val items: List<MediaBrowserItem> = emptyList(),
    val selected: Set<MediaBrowserKey> = emptySet(),
    val selectedWholeAlbums: Set<Long> = emptySet(),
    val wholeAlbumSeeds: Map<Long, MediaBrowserKey> = emptyMap(),
    val filter: MediaBrowserFilter = MediaBrowserFilter.PHOTO_AND_VIDEO,
    val cursor: MediaBrowserCursor? = null,
    val initialLoading: Boolean = false,
    val loadingMore: Boolean = false,
    val endReached: Boolean = false,
    val saving: Boolean = false,
    val error: String? = null,
    val notice: String? = null,
    val createdJobId: String? = null,
    val scanContinuationRequired: Boolean = false,
) {
    val selectedCount: Int get() = selected.size
}

internal interface MediaBrowserGateway {
    suspend fun load(chatId: Long, cursor: MediaBrowserCursor?, filter: MediaBrowserFilter):
        com.wangzexiang.quncang.telegram.api.MediaBrowserPage
    suspend fun loadAroundDate(chatId: Long, epochSeconds: Int, filter: MediaBrowserFilter):
        com.wangzexiang.quncang.telegram.api.MediaBrowserPage
    suspend fun resolveAlbum(key: MediaBrowserKey): com.wangzexiang.quncang.telegram.api.MediaBrowserAlbum
    suspend fun save(keys: List<MediaBrowserKey>, wholeAlbumSeeds: Map<Long, MediaBrowserKey>): MediaSaveResult
}

internal data class MediaSaveResult(
    val jobId: String?,
    val unavailable: List<MediaBrowserKey> = emptyList(),
    val tooManyItems: Boolean = false,
) {
    val unavailableCount: Int get() = unavailable.size
}

internal class AndroidMediaBrowserGateway(
    private val service: TelegramMediaBrowserService,
    private val creator: QuickSaveJobCreator,
    private val accountLocalId: String,
) : MediaBrowserGateway {
    override suspend fun load(chatId: Long, cursor: MediaBrowserCursor?, filter: MediaBrowserFilter) =
        service.loadPage(chatId, cursor, filter, 60)
    override suspend fun loadAroundDate(chatId: Long, epochSeconds: Int, filter: MediaBrowserFilter) =
        service.loadAroundDate(chatId, epochSeconds, filter, 60)

    override suspend fun resolveAlbum(key: MediaBrowserKey) = service.resolveAlbum(key)

    override suspend fun save(keys: List<MediaBrowserKey>, wholeAlbumSeeds: Map<Long, MediaBrowserKey>): MediaSaveResult {
        val albums = linkedMapOf<Long, List<MediaBrowserKey>>()
        for ((albumId, seed) in wholeAlbumSeeds) {
            val album = service.resolveAlbum(seed)
            if (!album.complete) return MediaSaveResult(null, keys)
            albums[albumId] = album.items.map { it.key }
        }
        val finalKeys = (keys + albums.values.flatten()).distinct()
        if (finalKeys.size > 100) return MediaSaveResult(null, tooManyItems = true)
        val raw = service.resolveForSave(finalKeys)
        val badAlbums = albums.filterValues { members -> members.any { it in raw.unavailable } }.keys
        val unavailable = (raw.unavailable + badAlbums.flatMap { albums.getValue(it) }).distinct()
        val available = raw.available.filter { it.mediaAlbumId !in badAlbums }
        val job = available.takeIf { it.isNotEmpty() }?.let { creator.create(accountLocalId, it).jobId }
        return MediaSaveResult(job, unavailable)
    }
}

internal class MediaBrowserViewModel(
    private val gateway: MediaBrowserGateway,
    private val selectionStore: MediaSelectionStore? = null,
    private val accountLocalId: String = "",
) : ViewModel() {
    private val mutableState = MutableStateFlow(MediaBrowserUiState())
    val state: StateFlow<MediaBrowserUiState> = mutableState.asStateFlow()
    private var operation: Job? = null
    private var saveOperation: Job? = null
    private var persistence: Job? = null
    private var operationGeneration = 0L
    private var saveGeneration = 0L

    fun chooseChat(chat: ChatSummary) {
        ++saveGeneration
        val generation = nextBrowseOperation()
        mutableState.value = MediaBrowserUiState(selectedChat = chat, initialLoading = true)
        if (selectionStore == null) {
            load(reset = true, cancelExisting = false, generation = generation)
        } else {
            operation = viewModelScope.launch {
                val restored = try {
                    selectionStore.read(accountLocalId, chat.chatId)
                } catch (cancelled: CancellationException) {
                    throw cancelled
                } catch (_: Throwable) {
                    null
                }
                if (!isBrowseCurrent(generation, chat.chatId)) return@launch
                mutableState.value = mutableState.value.copy(
                    filter = restored?.filter ?: MediaBrowserFilter.PHOTO_AND_VIDEO,
                    selected = restored?.keys.orEmpty(),
                    selectedWholeAlbums = restored?.wholeAlbumSeeds?.keys.orEmpty(),
                    wholeAlbumSeeds = restored?.wholeAlbumSeeds.orEmpty(),
                )
                load(reset = true, cancelExisting = false, generation = generation)
            }
        }
    }

    fun changeFilter(filter: MediaBrowserFilter) {
        val chat = mutableState.value.selectedChat ?: return
        ++saveGeneration
        val generation = nextBrowseOperation()
        mutableState.value = MediaBrowserUiState(selectedChat = chat, filter = filter, initialLoading = true)
        persistSelection()
        load(reset = true, cancelExisting = false, generation = generation)
    }

    fun retry() = load(reset = mutableState.value.items.isEmpty() && !mutableState.value.scanContinuationRequired)

    fun loadMore() {
        val state = mutableState.value
        if (state.initialLoading || state.loadingMore || state.endReached || state.error != null) return
        load(reset = false)
    }

    fun jumpToDate(value: String) {
        val snapshot = mutableState.value
        val chat = snapshot.selectedChat ?: return
        val epoch = runCatching {
            java.time.LocalDate.parse(value).atStartOfDay(java.time.ZoneId.systemDefault()).toEpochSecond().toInt()
        }.getOrNull()
        if (epoch == null) {
            mutableState.value = snapshot.copy(notice = "请输入正确日期，例如 2026-07-19。")
            return
        }
        val generation = nextBrowseOperation()
        mutableState.value = snapshot.copy(initialLoading = true, items = emptyList(), cursor = null, error = null,
            notice = "从所选日期向更早消息查找媒体…")
        operation = viewModelScope.launch {
            try {
                val page = gateway.loadAroundDate(chat.chatId, epoch, snapshot.filter)
                if (!isBrowseCurrent(generation, chat.chatId, snapshot.filter)) return@launch
                val merged = boundedMerge(emptyList(), page.items)
                mutableState.value = mutableState.value.copy(
                    items = merged, cursor = page.next, initialLoading = false,
                    endReached = page.next == null && !page.continuationRequired,
                    scanContinuationRequired = page.continuationRequired,
                    error = if (page.continuationRequired) "已检查 1000 条消息，尚未找到媒体。点重试从当前位置继续。" else null,
                    notice = if (page.continuationRequired) null else if (merged.isEmpty()) "所选日期及更早范围内没有找到媒体。" else "已定位到所选日期附近。",
                )
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (_: Throwable) {
                if (!isBrowseCurrent(generation, chat.chatId, snapshot.filter)) return@launch
                mutableState.value = mutableState.value.copy(initialLoading = false,
                    error = "暂时无法按日期查找，请稍后重试。")
            }
        }
    }

    private fun load(
        reset: Boolean,
        cancelExisting: Boolean = true,
        generation: Long = if (cancelExisting) nextBrowseOperation() else operationGeneration,
    ) {
        val snapshot = mutableState.value
        val chat = snapshot.selectedChat ?: return
        if (snapshot.initialLoading && !reset && snapshot.items.isEmpty()) return
        mutableState.value = snapshot.copy(
            initialLoading = reset,
            loadingMore = !reset,
            error = null,
        )
        operation = viewModelScope.launch {
            try {
                val page = gateway.load(chat.chatId, if (reset) null else snapshot.cursor, snapshot.filter)
                if (!isBrowseCurrent(generation, chat.chatId, snapshot.filter)) return@launch
                val current = mutableState.value
                val merged = boundedMerge(if (reset) emptyList() else current.items, page.items)
                mutableState.value = current.copy(
                    items = merged,
                    cursor = page.next,
                    initialLoading = false,
                    loadingMore = false,
                    endReached = (page.next == null && !page.continuationRequired) || merged.size >= MAX_CELLS,
                    scanContinuationRequired = page.continuationRequired,
                    error = if (page.continuationRequired) "已检查 1000 条消息，尚未找到媒体。点重试从当前位置继续。" else null,
                    notice = if (merged.size >= MAX_CELLS) "已显示最近 1000 项，可用筛选缩小范围。" else null,
                )
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (_: Throwable) {
                if (!isBrowseCurrent(generation, chat.chatId, snapshot.filter)) return@launch
                mutableState.value = mutableState.value.copy(
                    initialLoading = false,
                    loadingMore = false,
                    error = if (snapshot.items.isEmpty()) "暂时无法读取群媒体，请检查网络后重试。"
                    else "下一页暂时读取失败，已选内容仍保留。",
                )
            }
        }
    }

    fun toggle(key: MediaBrowserKey) {
        val snapshot = mutableState.value
        if (snapshot.saving || snapshot.items.none { it.key == key }) return
        val selected = snapshot.selected.toMutableSet()
        if (!selected.add(key)) selected.remove(key)
        if (selected.size > MAX_SELECTION) {
            mutableState.value = snapshot.copy(notice = "一次最多保存 100 项；更多内容请从首页选择“保存一个群聊”。")
            return
        }
        val albumId = snapshot.items.firstOrNull { it.key == key }?.mediaAlbumId ?: 0L
        mutableState.value = snapshot.copy(
            selected = selected,
            selectedWholeAlbums = snapshot.selectedWholeAlbums - albumId,
            wholeAlbumSeeds = snapshot.wholeAlbumSeeds - albumId,
            notice = null,
        )
        persistSelection()
    }

    fun viewAlbum(albumId: Long) {
        if (albumId == 0L) return
        val snapshot = mutableState.value
        val albumItems = snapshot.items.filter { it.mediaAlbumId == albumId }
        val keys = albumItems.map { it.key }
        if (albumItems.none { it.albumComplete }) {
            val seed = keys.firstOrNull() ?: return
            val chatId = snapshot.selectedChat?.chatId ?: return
            val generation = nextBrowseOperation()
            mutableState.value = snapshot.copy(notice = "正在读取完整相册…")
            operation = viewModelScope.launch {
                val album = try {
                    gateway.resolveAlbum(seed)
                } catch (cancelled: CancellationException) {
                    throw cancelled
                } catch (_: Throwable) {
                    null
                }
                if (!isBrowseCurrent(generation, chatId, snapshot.filter)) return@launch
                if (album == null || album.items.isEmpty()) {
                    mutableState.value = mutableState.value.copy(notice = "暂时无法读取完整相册，请稍后重试。")
                    return@launch
                }
                val current = mutableState.value
                val merged = boundedMerge(current.items, album.items)
                    .sortedWith(compareByDescending<MediaBrowserItem> { it.sentAtEpochSeconds }.thenByDescending { it.key.messageId })
                val resolvedKeys = album.items.mapTo(mutableSetOf()) { it.key }
                val retainedKeys = merged.asSequence()
                    .filter { it.mediaAlbumId == albumId }
                    .map { it.key }
                    .toSet()
                val completeWithinLimit = album.complete && retainedKeys.containsAll(resolvedKeys)
                val safeMerged = if (completeWithinLimit) merged else merged.map { item ->
                    if (item.mediaAlbumId == albumId) item.copy(albumComplete = false) else item
                }
                if (!completeWithinLimit) {
                    mutableState.value = current.copy(items = safeMerged, notice = "相册仍未读取完整，暂不能整组选择。")
                    return@launch
                }
                mutableState.value = current.copy(items = safeMerged, notice = "相册详情已更新，可在详情中选择整组。")
            }
        }
    }

    fun toggleAlbum(albumId: Long) {
        if (albumId == 0L) return
        val snapshot = mutableState.value
        val albumItems = snapshot.items.filter { it.mediaAlbumId == albumId }
        if (albumItems.none { it.albumComplete }) {
            mutableState.value = snapshot.copy(notice = "请先查看相册，确认读取完整后再选择整组。")
            return
        }
        applyWholeAlbum(snapshot, albumId)
    }

    private fun applyWholeAlbum(snapshot: MediaBrowserUiState, albumId: Long) {
        val keys = snapshot.items.filter { it.mediaAlbumId == albumId }.map { it.key }
        val allSelected = keys.all { it in snapshot.selected }
        val needed = keys.count { it !in snapshot.selected }
        if (!allSelected && snapshot.selected.size + needed > MAX_SELECTION) {
            mutableState.value = snapshot.copy(
                notice = "整组相册共有 ${keys.size} 项，剩余名额不足；请先取消其他选择。",
            )
            return
        }
        val selected = snapshot.selected.toMutableSet().apply {
            if (allSelected) removeAll(keys.toSet()) else addAll(keys)
        }
        val seed = keys.firstOrNull()
        mutableState.value = snapshot.copy(
            selected = selected,
            selectedWholeAlbums = if (allSelected) snapshot.selectedWholeAlbums - albumId
                else snapshot.selectedWholeAlbums + albumId,
            wholeAlbumSeeds = if (allSelected) snapshot.wholeAlbumSeeds - albumId
                else if (seed != null) snapshot.wholeAlbumSeeds + (albumId to seed) else snapshot.wholeAlbumSeeds,
            notice = null,
        )
        persistSelection()
    }

    fun save() {
        val snapshot = mutableState.value
        if (snapshot.saving || snapshot.selected.isEmpty()) return
        val chatId = snapshot.selectedChat?.chatId ?: return
        val generation = ++saveGeneration
        mutableState.value = snapshot.copy(saving = true, error = null, notice = "正在核对所选消息…")
        saveOperation?.cancel()
        saveOperation = viewModelScope.launch {
            try {
                val result = gateway.save(snapshot.selected.toList(), snapshot.wholeAlbumSeeds)
                if (!isSaveCurrent(generation, snapshot, chatId)) return@launch
                if (result.jobId != null) {
                    selectionStore?.let { store ->
                        snapshot.selectedChat?.let { store.clear(accountLocalId, it.chatId) }
                    }
                }
                mutableState.value = mutableState.value.copy(
                    saving = false,
                    createdJobId = result.jobId,
                    notice = when {
                        result.tooManyItems -> "相册更新后超过 100 项，没有创建不完整任务；请减少选择。"
                        result.jobId == null -> "所选消息已不可用，请重新选择。"
                        result.unavailableCount > 0 -> {
                            val positions = result.unavailable.mapNotNull { key ->
                                snapshot.items.indexOfFirst { it.key == key }.takeIf { it >= 0 }?.plus(1)
                            }.take(8)
                            val detail = positions.takeIf { it.isNotEmpty() }
                                ?.joinToString("、", prefix = "第 ", postfix = " 项")
                                ?: "${result.unavailableCount} 项"
                            "$detail 已删除或不可保存，其余内容已加入任务。"
                        }
                        else -> "已加入后台保存任务。"
                    },
                )
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (_: Throwable) {
                if (!isSaveCurrent(generation, snapshot, chatId)) return@launch
                mutableState.value = mutableState.value.copy(
                    saving = false,
                    error = "暂时无法创建保存任务，请稍后重试。",
                )
            }
        }
    }

    fun consumeCreatedJob() {
        if (mutableState.value.createdJobId != null) mutableState.value = mutableState.value.copy(createdJobId = null)
    }

    fun chooseAnotherChat() {
        ++saveGeneration
        nextBrowseOperation()
        mutableState.value = MediaBrowserUiState()
    }

    private fun nextBrowseOperation(): Long {
        operation?.cancel()
        return ++operationGeneration
    }

    private fun isBrowseCurrent(
        generation: Long,
        chatId: Long,
        filter: MediaBrowserFilter? = null,
    ): Boolean {
        val current = mutableState.value
        return generation == operationGeneration && current.selectedChat?.chatId == chatId &&
            (filter == null || current.filter == filter)
    }

    private fun isSaveCurrent(
        generation: Long,
        snapshot: MediaBrowserUiState,
        chatId: Long,
    ): Boolean {
        val current = mutableState.value
        return generation == saveGeneration && current.selectedChat?.chatId == chatId &&
            current.filter == snapshot.filter && current.selected == snapshot.selected &&
            current.wholeAlbumSeeds == snapshot.wholeAlbumSeeds
    }

    private fun persistSelection() {
        val store = selectionStore ?: return
        val snapshot = mutableState.value
        val chatId = snapshot.selectedChat?.chatId ?: return
        persistence?.cancel()
        persistence = viewModelScope.launch {
            runCatching {
                store.write(
                    accountLocalId,
                    RestoredMediaSelection(
                        chatId, snapshot.filter, snapshot.selected, snapshot.wholeAlbumSeeds,
                    ),
                )
            }
        }
    }

    class Factory(
        private val gateway: MediaBrowserGateway,
        private val selectionStore: MediaSelectionStore? = null,
        private val accountLocalId: String = "",
    ) : ViewModelProvider.Factory {
        @Suppress("UNCHECKED_CAST")
        override fun <T : ViewModel> create(modelClass: Class<T>): T =
            MediaBrowserViewModel(gateway, selectionStore, accountLocalId) as T
    }

    private companion object {
        const val MAX_SELECTION = 100
        const val MAX_CELLS = 1000
        const val MAX_INLINE_BYTES = 8 * 1024 * 1024
    }

    private fun boundedMerge(existing: List<MediaBrowserItem>, incoming: List<MediaBrowserItem>): List<MediaBrowserItem> {
        val raw = (existing + incoming).distinctBy { it.key }.take(MAX_CELLS)
        val capped = capInlineThumbnails(raw)
        val albumCounts = capped.filter { it.mediaAlbumId != 0L }.groupingBy { it.mediaAlbumId }.eachCount()
        return capped.map { it.copy(albumItemCountInPage = albumCounts[it.mediaAlbumId] ?: 1) }
    }

    private fun capInlineThumbnails(items: List<MediaBrowserItem>): List<MediaBrowserItem> {
        var used = 0
        return items.map { item ->
            val thumbnail = item.thumbnail ?: return@map item
            val inline = thumbnail.inlineJpeg ?: return@map item
            if (used + inline.size <= MAX_INLINE_BYTES) {
                used += inline.size
                item
            } else {
                item.copy(
                    thumbnail = thumbnail.file?.let {
                        com.wangzexiang.quncang.telegram.api.ArchiveMessageContent.MediaThumbnail(
                            null, it, thumbnail.width, thumbnail.height,
                        )
                    },
                )
            }
        }
    }
}
