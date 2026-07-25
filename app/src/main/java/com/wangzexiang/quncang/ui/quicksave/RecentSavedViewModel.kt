package com.wangzexiang.quncang.ui.quicksave

import androidx.lifecycle.ViewModel
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.viewModelScope
import com.wangzexiang.quncang.jobs.db.dao.RecentSavedCursor
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch

internal enum class RecentSavedAction { OPEN, SHARE }

internal sealed interface RecentSavedActionResult {
    data class Success(val message: String) : RecentSavedActionResult
    data class Failure(val message: String) : RecentSavedActionResult
}

internal fun interface RecentSavedActionGateway {
    suspend fun perform(action: RecentSavedAction, item: RecentSavedItem): RecentSavedActionResult
}

internal data class RecentSavedUiState(
    val items: List<RecentSavedItem> = emptyList(),
    val initialLoading: Boolean = true,
    val initialError: Boolean = false,
    val loadingMore: Boolean = false,
    val loadMoreError: Boolean = false,
    val canLoadMore: Boolean = false,
    val busyItem: RecentSavedItem? = null,
    val busyAction: RecentSavedAction? = null,
    val announcement: String? = null,
    val announcementVersion: Long = 0,
)

internal class RecentSavedViewModel(
    private val repository: RecentSavedRepository,
    private val actions: RecentSavedActionGateway,
) : ViewModel() {
    private val mutableState = MutableStateFlow(RecentSavedUiState())
    val state: StateFlow<RecentSavedUiState> = mutableState.asStateFlow()
    private var cursor: RecentSavedCursor? = null
    private var loadJob: Job? = null
    private var actionJob: Job? = null

    init { load(reset = true) }

    fun retryInitial() = load(reset = true)

    fun loadMore() {
        val value = mutableState.value
        if (value.initialLoading || value.loadingMore || !value.canLoadMore) return
        load(reset = false)
    }

    fun retryLoadMore() {
        if (!mutableState.value.loadMoreError) return
        load(reset = false)
    }

    fun open(item: RecentSavedItem) = act(RecentSavedAction.OPEN, item)

    fun share(item: RecentSavedItem) = act(RecentSavedAction.SHARE, item)

    private fun load(reset: Boolean) {
        if (reset) cursor = null
        loadJob?.cancel()
        mutableState.value = mutableState.value.copy(
            items = if (reset) emptyList() else mutableState.value.items,
            initialLoading = reset,
            initialError = false,
            loadingMore = !reset,
            loadMoreError = false,
            canLoadMore = if (reset) false else mutableState.value.canLoadMore,
        )
        loadJob = viewModelScope.launch {
            try {
                val page = repository.loadPage(cursor, PAGE_SIZE)
                val existing = if (reset) emptyList() else mutableState.value.items
                cursor = page.nextCursor ?: cursor
                mutableState.value = mutableState.value.copy(
                    items = (existing + page.items).distinctBy { Triple(it.jobId, it.chatId, it.messageId) },
                    initialLoading = false,
                    initialError = false,
                    loadingMore = false,
                    loadMoreError = false,
                    canLoadMore = page.canLoadMore,
                )
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (_: Throwable) {
                mutableState.value = mutableState.value.copy(
                    initialLoading = false,
                    initialError = reset,
                    loadingMore = false,
                    loadMoreError = !reset,
                )
            }
        }
    }

    private fun act(action: RecentSavedAction, item: RecentSavedItem) {
        if (mutableState.value.busyItem != null) return
        actionJob?.cancel()
        mutableState.value = mutableState.value.copy(
            busyItem = item,
            busyAction = action,
            announcement = if (action == RecentSavedAction.SHARE) "正在安全检查文件…" else "正在安全检查文件…",
            announcementVersion = mutableState.value.announcementVersion + 1,
        )
        actionJob = viewModelScope.launch {
            val result = try {
                actions.perform(action, item)
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (_: Throwable) {
                RecentSavedActionResult.Failure("操作没有完成，请稍后重试。")
            }
            if (mutableState.value.busyItem !== item || mutableState.value.busyAction != action) return@launch
            val message = when (result) {
                is RecentSavedActionResult.Success -> result.message
                is RecentSavedActionResult.Failure -> result.message
            }
            mutableState.value = mutableState.value.copy(
                busyItem = null,
                busyAction = null,
                announcement = message,
                announcementVersion = mutableState.value.announcementVersion + 1,
            )
        }
    }

    private companion object { const val PAGE_SIZE = 30 }

    internal class Factory(
        private val repository: RecentSavedRepository,
        private val actions: RecentSavedActionGateway,
    ) : ViewModelProvider.Factory {
        @Suppress("UNCHECKED_CAST")
        override fun <T : ViewModel> create(modelClass: Class<T>): T {
            require(modelClass.isAssignableFrom(RecentSavedViewModel::class.java))
            return RecentSavedViewModel(repository, actions) as T
        }
    }
}
