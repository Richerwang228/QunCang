package com.wangzexiang.quncang.ui.quicksave

import com.wangzexiang.quncang.jobs.db.JobDatabase
import com.wangzexiang.quncang.jobs.db.dao.RecentSavedCursor
import com.wangzexiang.quncang.jobs.db.dao.RecentSavedRow

/** Internal identity is needed for verified actions but is deliberately redacted from logs. */
internal data class RecentSavedItem(
    val jobId: String,
    val chatId: Long,
    val messageId: Long,
    val displayName: String,
    val mediaKind: String,
    val mimeType: String?,
    val byteLength: Long?,
    val savedAtEpochMillis: Long,
) {
    override fun toString(): String =
        "RecentSavedItem(identity=<redacted>, displayName=<redacted>, mediaKind=$mediaKind, " +
            "mimeType=$mimeType, byteLength=$byteLength, savedAt=<redacted>)"
}

internal data class RecentSavedPage(
    val items: List<RecentSavedItem>,
    val nextCursor: RecentSavedCursor?,
    val canLoadMore: Boolean,
)

internal fun interface RecentSavedRepository {
    suspend fun loadPage(before: RecentSavedCursor?, limit: Int): RecentSavedPage
}

internal class RoomRecentSavedRepository(
    private val database: JobDatabase,
    private val accountLocalId: String,
) : RecentSavedRepository {
    init { require(accountLocalId.isNotBlank()) }

    override suspend fun loadPage(before: RecentSavedCursor?, limit: Int): RecentSavedPage {
        require(limit in 1..100)
        val rows = database.downloadItemDao().recentSaved(accountLocalId, before, limit + 1)
        val pageRows = rows.take(limit)
        return RecentSavedPage(
            items = pageRows.map(RecentSavedRow::toUiItem),
            nextCursor = pageRows.lastOrNull()?.let(RecentSavedCursor::from),
            canLoadMore = rows.size > limit,
        )
    }
}

private fun RecentSavedRow.toUiItem() = RecentSavedItem(
    jobId = jobId,
    chatId = chatId,
    messageId = messageId,
    displayName = targetRelativeName.substringAfterLast('/').ifBlank { "已保存文件" },
    mediaKind = mediaKind,
    mimeType = mimeType,
    byteLength = actualBytes,
    savedAtEpochMillis = savedAtEpochMillis,
)
