package com.wangzexiang.quncang.ui.quicksave

import androidx.lifecycle.ViewModel
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.viewModelScope
import com.wangzexiang.quncang.telegram.api.QuickSaveInvalidLinkException
import com.wangzexiang.quncang.telegram.api.QuickSaveMediaItem
import com.wangzexiang.quncang.telegram.api.QuickSaveProtocolException
import com.wangzexiang.quncang.telegram.api.QuickSaveUnsupportedMediaException
import com.wangzexiang.quncang.probe.TelegramMessageLinkParser
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch

internal class QuickSaveItemKey private constructor(
    private val chatId: Long,
    private val messageId: Long,
) {
    override fun equals(other: Any?): Boolean =
        other is QuickSaveItemKey && chatId == other.chatId && messageId == other.messageId
    override fun hashCode(): Int = 31 * chatId.hashCode() + messageId.hashCode()
    override fun toString(): String = "QuickSaveItemKey(<redacted>)"

    companion object {
        fun from(item: QuickSaveMediaItem) = QuickSaveItemKey(
            item.messageIdentity.chatId,
            item.messageIdentity.messageId,
        )
    }
}

internal val QuickSaveMediaItem.key: QuickSaveItemKey get() = QuickSaveItemKey.from(this)

internal enum class QuickSaveMessageSeverity { INFO, ERROR }

internal data class QuickSaveUiState(
    val link: String = "",
    val items: List<QuickSaveMediaItem> = emptyList(),
    val selected: Set<QuickSaveItemKey> = emptySet(),
    val requestedItem: QuickSaveItemKey? = null,
    val isAlbum: Boolean = false,
    val isPreviewing: Boolean = false,
    val isSaving: Boolean = false,
    val currentItemNumber: Int = 0,
    val savedCount: Int = 0,
    val failedCount: Int = 0,
    val createdJobId: String? = null,
    val compatibilityRequired: Boolean = false,
    val message: String? = null,
    val messageSeverity: QuickSaveMessageSeverity = QuickSaveMessageSeverity.INFO,
    val acceptedShareEventId: Long? = null,
    val acceptedShareCanonicalLink: String? = null,
    val acknowledgedShareEventId: Long? = null,
) {
    val isBusy: Boolean get() = isPreviewing || isSaving
    val selectedCount: Int get() = selected.size
    val protectedContent: Boolean get() = selectedItemsContainProtectedContent(items, selected)

    override fun toString(): String =
        "QuickSaveUiState(link=***, items=***, selected=$selectedCount, previewing=$isPreviewing, " +
            "saving=$isSaving, current=$currentItemNumber, saved=$savedCount, failed=$failedCount, " +
            "compatibilityRequired=$compatibilityRequired, createdJobId=<redacted>, " +
            "shareEvent=<redacted>, messageSeverity=$messageSeverity, message=***)"
}

/** Owns only preview and durable-task creation; long downloads run in the background task engine. */
internal class QuickSaveViewModel(
    private val gateway: QuickSaveGateway,
) : ViewModel() {
    private val mutableState = MutableStateFlow(QuickSaveUiState())
    val state: StateFlow<QuickSaveUiState> = mutableState.asStateFlow()
    private var operation: Job? = null
    fun updateLink(value: String) {
        if (mutableState.value.isBusy) return
        mutableState.value = QuickSaveUiState(
            link = value.take(MAX_LINK_CHARS),
            acceptedShareEventId = mutableState.value.acceptedShareEventId,
            acceptedShareCanonicalLink = mutableState.value.acceptedShareCanonicalLink,
        )
    }

    /** Prefills a validated share-sheet link and immediately opens its download-free preview. */
    fun acceptSharedLink(eventId: Long, canonicalLink: String): Boolean {
        val normalizedLink = canonicalLink.normalizedTelegramLink() ?: return false
        if (mutableState.value.acceptedShareEventId == eventId) {
            return mutableState.value.acceptedShareCanonicalLink == normalizedLink
        }
        if (mutableState.value.isBusy) {
            return false
        }
        mutableState.value = QuickSaveUiState(
            link = normalizedLink,
            acceptedShareEventId = eventId,
            acceptedShareCanonicalLink = normalizedLink,
        )
        preview()
        return true
    }

    fun preview() {
        val snapshot = mutableState.value
        if (snapshot.isBusy || snapshot.link.isBlank()) return
        mutableState.value = snapshot.copy(
            isPreviewing = true,
            message = null,
            messageSeverity = QuickSaveMessageSeverity.INFO,
        )
        operation = viewModelScope.launch {
            try {
                val preview = gateway.preview(snapshot.link.trim())
                val items = preview.items
                val requested = items.firstOrNull {
                    it.messageIdentity == preview.requestedMessageIdentity
                }?.key ?: items.first().key
                val selected = setOf(requested)
                mutableState.value = snapshot.copy(
                    items = items,
                    selected = selected,
                    requestedItem = requested,
                    isAlbum = preview.isAlbum,
                    isPreviewing = false,
                    compatibilityRequired = selectedItemsContainProtectedContent(items, selected),
                    message = if (preview.isAlbum) "已找到一个相册，默认只保存链接指向的这一项。" else null,
                    messageSeverity = QuickSaveMessageSeverity.INFO,
                )
            } catch (cancelled: CancellationException) {
                mutableState.value = snapshot.copy(
                    message = "已取消查看。",
                    messageSeverity = QuickSaveMessageSeverity.INFO,
                )
                throw cancelled
            } catch (error: Throwable) {
                mutableState.value = snapshot.copy(
                    message = error.previewMessage,
                    messageSeverity = QuickSaveMessageSeverity.ERROR,
                )
            }
        }
    }

    fun toggle(key: QuickSaveItemKey) {
        val snapshot = mutableState.value
        if (snapshot.isBusy || snapshot.items.none { it.key == key }) return
        val selected = snapshot.selected.toMutableSet().apply {
            if (!add(key)) remove(key)
        }
        mutableState.value = snapshot.copy(
            selected = selected,
            compatibilityRequired = selectedItemsContainProtectedContent(snapshot.items, selected),
        )
    }

    fun toggleAlbumSelection() {
        val snapshot = mutableState.value
        if (snapshot.isBusy || !snapshot.isAlbum) return
        val selected = if (snapshot.selected.size == snapshot.items.size) {
            snapshot.requestedItem?.let(::setOf).orEmpty()
        } else {
            snapshot.items.mapTo(linkedSetOf(), QuickSaveMediaItem::key)
        }
        mutableState.value = snapshot.copy(
            selected = selected,
            compatibilityRequired = selectedItemsContainProtectedContent(snapshot.items, selected),
        )
    }

    fun saveSelected() {
        val snapshot = mutableState.value
        if (snapshot.isBusy) return
        val selectedItems = snapshot.items.filter { it.key in snapshot.selected }
        if (selectedItems.isEmpty()) {
            mutableState.value = snapshot.copy(
                message = "请至少选择一项内容。",
                messageSeverity = QuickSaveMessageSeverity.ERROR,
            )
            return
        }
        mutableState.value = snapshot.copy(
            isSaving = true,
            message = "正在创建后台保存任务…",
            messageSeverity = QuickSaveMessageSeverity.INFO,
        )
        operation = viewModelScope.launch {
            try {
                val created = gateway.enqueue(selectedItems)
                mutableState.value = mutableState.value.copy(
                    isSaving = false,
                    createdJobId = created.jobId,
                    acknowledgedShareEventId = snapshot.acceptedShareEventId?.takeIf {
                        snapshot.link.normalizedTelegramLink() == snapshot.acceptedShareCanonicalLink
                    },
                    messageSeverity = QuickSaveMessageSeverity.INFO,
                    message = when (created.reuse) {
                        QuickSaveJobReuse.ACTIVE -> "这些内容已在保存，正在打开原任务。"
                        QuickSaveJobReuse.VERIFIED_COMPLETED ->
                            "这些内容之前已保存，文件完整性仍通过。"
                        QuickSaveJobReuse.NEW -> if (created.scheduledImmediately) {
                            "已加入后台保存任务。"
                        } else {
                            "任务已建立，但系统暂未启动。请在详情页点“立即开始保存”。"
                        }
                    },
                )
            } catch (cancelled: CancellationException) {
                mutableState.value = mutableState.value.copy(
                    isSaving = false,
                    message = "页面操作已结束；如果任务已建立，会继续显示在任务列表中。",
                    messageSeverity = QuickSaveMessageSeverity.INFO,
                )
                throw cancelled
            } catch (_: Throwable) {
                mutableState.value = mutableState.value.copy(
                    isSaving = false,
                    message = "暂时无法创建保存任务，请稍后重试。",
                    messageSeverity = QuickSaveMessageSeverity.ERROR,
                )
            }
        }
    }

    fun consumeCreatedJob() {
        if (mutableState.value.createdJobId != null) {
            mutableState.value = mutableState.value.copy(createdJobId = null)
        }
    }

    fun consumeAcknowledgedShare(eventId: Long) {
        if (mutableState.value.acknowledgedShareEventId == eventId) {
            mutableState.value = mutableState.value.copy(
                acceptedShareEventId = null,
                acceptedShareCanonicalLink = null,
                acknowledgedShareEventId = null,
            )
        }
    }

    fun cancel() {
        if (mutableState.value.isBusy) operation?.cancel()
    }

    class Factory(
        private val gateway: QuickSaveGateway,
    ) : ViewModelProvider.Factory {
        @Suppress("UNCHECKED_CAST")
        override fun <T : ViewModel> create(modelClass: Class<T>): T =
            QuickSaveViewModel(gateway) as T
    }

    private companion object { const val MAX_LINK_CHARS = 2_048 }
}

private fun selectedItemsContainProtectedContent(
    items: List<QuickSaveMediaItem>,
    selected: Set<QuickSaveItemKey>,
): Boolean = items.any { it.key in selected && it.hasProtectedContent }

private val Throwable.previewMessage: String
    get() = when (this) {
        is QuickSaveInvalidLinkException -> "无法识别这个链接。请复制一条 Telegram 消息链接。"
        is QuickSaveUnsupportedMediaException -> "这条消息里没有可保存的图片、视频或文件。"
        is QuickSaveProtocolException -> "Telegram 暂时没有返回完整信息，请稍后重试。"
        else -> "暂时无法查看这条消息，请检查网络后重试。"
    }

private fun String.normalizedTelegramLink(): String? =
    TelegramMessageLinkParser.parse(this).getOrNull()?.originalLink
