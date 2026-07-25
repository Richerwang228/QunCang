package com.wangzexiang.quncang.ui.quicksave

import com.wangzexiang.quncang.jobs.db.JobDatabase
import com.wangzexiang.quncang.jobs.model.DownloadItemState
import com.wangzexiang.quncang.jobs.model.FailureCode
import com.wangzexiang.quncang.jobs.model.JobPurpose
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.flowOf

internal data class QuickSaveResultItem(
    val jobId: String,
    val chatId: Long,
    val messageId: Long,
    val displayName: String,
    val mediaKind: String,
    val mimeType: String?,
    val status: DownloadItemState,
    val failureCode: FailureCode?,
    val byteLength: Long?,
)

internal fun interface QuickSaveResultRepository {
    fun observe(jobId: String): Flow<List<QuickSaveResultItem>>

    companion object {
        val Empty = QuickSaveResultRepository { flowOf(emptyList()) }
    }
}

internal class RoomQuickSaveResultRepository(
    private val database: JobDatabase,
    private val accountLocalId: String,
) : QuickSaveResultRepository {
    init { require(accountLocalId.isNotBlank()) }

    override fun observe(jobId: String): Flow<List<QuickSaveResultItem>> {
        require(jobId.isNotBlank())
        return combine(
            database.exportJobDao().observeJob(jobId),
            database.downloadItemDao().observeForJob(jobId),
        ) { job, rows ->
            if (job?.accountLocalId != accountLocalId || job.jobPurpose != JobPurpose.QUICK_SAVE) {
                emptyList()
            } else {
                rows.sortedWith(compareBy({ it.createdAtEpochMillis }, { it.messageId })).map {
                    QuickSaveResultItem(
                        it.jobId, it.chatId, it.messageId, it.targetRelativeName,
                        it.mediaKind, it.mimeType, it.status, it.failureCode, it.actualBytes,
                    )
                }
            }
        }
    }
}
