package com.wangzexiang.quncang.jobs.db.entity

import androidx.room.Entity
import androidx.room.ForeignKey
import androidx.room.Index
import com.wangzexiang.quncang.jobs.model.DownloadItemState
import com.wangzexiang.quncang.jobs.model.FailureCode
import com.wangzexiang.quncang.jobs.security.EncryptedValue

@Entity(
    tableName = "download_items",
    primaryKeys = ["jobId", "chatId", "messageId"],
    foreignKeys = [
        ForeignKey(
            entity = MessageItemEntity::class,
            parentColumns = ["jobId", "chatId", "messageId"],
            childColumns = ["jobId", "chatId", "messageId"],
            onDelete = ForeignKey.CASCADE,
        ),
    ],
    indices = [
        Index(value = ["jobId", "chatId", "messageId"]),
        Index(value = ["jobId", "status", "retryAtEpochMillis"]),
    ],
)
data class DownloadItemEntity(
    val jobId: String,
    val chatId: Long,
    val messageId: Long,
    val tdlibFileId: Int? = null,
    val mediaKind: String,
    val mimeType: String? = null,
    val expectedBytes: Long? = null,
    val downloadedBytes: Long = 0,
    val actualBytes: Long? = null,
    val sha256: String? = null,
    val decodedWidth: Int? = null,
    val decodedHeight: Int? = null,
    val durationMillis: Long? = null,
    val tailSampleTimeMillis: Long? = null,
    val decodedTailFrame: Boolean? = null,
    val tempRelativeName: String? = null,
    val targetRelativeName: String,
    val encryptedTargetDocumentUri: EncryptedValue? = null,
    val status: DownloadItemState = DownloadItemState.PENDING,
    val attemptCount: Int = 0,
    val attemptGeneration: Long = 0,
    val downloadedMilestone: Boolean = false,
    val verifiedMilestone: Boolean = false,
    val copiedMilestone: Boolean = false,
    val failedMilestone: Boolean = false,
    val retryAtEpochMillis: Long? = null,
    val failureCode: FailureCode? = null,
    val createdAtEpochMillis: Long,
    val updatedAtEpochMillis: Long,
) {
    override fun toString(): String =
        "DownloadItemEntity(ids=<redacted>, file=<redacted>, mediaKind=$mediaKind, " +
            "status=$status, paths=<redacted>, targetUri=<redacted>)"
}
