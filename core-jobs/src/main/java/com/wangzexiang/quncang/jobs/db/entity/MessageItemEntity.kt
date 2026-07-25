package com.wangzexiang.quncang.jobs.db.entity

import androidx.room.Entity
import androidx.room.ForeignKey
import androidx.room.Index
import androidx.room.ColumnInfo
import com.wangzexiang.quncang.jobs.model.ArchiveMessageType
import com.wangzexiang.quncang.jobs.model.MessageItemState
import com.wangzexiang.quncang.jobs.model.SenderKind
import com.wangzexiang.quncang.jobs.security.EncryptedValue

@Entity(
    tableName = "message_items",
    primaryKeys = ["jobId", "chatId", "messageId"],
    foreignKeys = [
        ForeignKey(
            entity = ExportJobEntity::class,
            parentColumns = ["jobId"],
            childColumns = ["jobId"],
            onDelete = ForeignKey.CASCADE,
        ),
    ],
    indices = [
        Index("jobId"),
        Index(value = ["jobId", "ordinal"], unique = true),
        Index(value = ["jobId", "status"]),
        Index(value = ["jobId", "senderId"]),
    ],
)
data class MessageItemEntity(
    val jobId: String,
    val chatId: Long,
    val messageId: Long,
    val ordinal: Long,
    val senderId: Long,
    val senderKind: SenderKind,
    val sentAtEpochSeconds: Long,
    @ColumnInfo(defaultValue = "0") val editDateEpochSeconds: Long = 0,
    val replyToMessageId: Long? = null,
    val messageType: ArchiveMessageType,
    val albumId: Long? = null,
    val encryptedContentPayload: EncryptedValue? = null,
    val encryptedMediaReference: EncryptedValue? = null,
    val status: MessageItemState = MessageItemState.INDEXED,
    val createdAtEpochMillis: Long,
    val updatedAtEpochMillis: Long,
) {
    override fun toString(): String =
        "MessageItemEntity(ids=<redacted>, ordinal=<redacted>, sender=<redacted>, " +
            "messageType=$messageType, status=$status, payload=<redacted>)"
}
