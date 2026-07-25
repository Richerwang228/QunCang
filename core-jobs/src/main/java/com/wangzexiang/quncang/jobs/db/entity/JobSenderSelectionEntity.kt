package com.wangzexiang.quncang.jobs.db.entity

import androidx.room.Entity
import androidx.room.ForeignKey
import androidx.room.Index
import com.wangzexiang.quncang.jobs.model.SenderKind
import com.wangzexiang.quncang.jobs.security.EncryptedValue

@Entity(
    tableName = "job_sender_selections",
    primaryKeys = ["jobId", "senderId", "senderKind"],
    foreignKeys = [
        ForeignKey(
            entity = ExportJobEntity::class,
            parentColumns = ["jobId"],
            childColumns = ["jobId"],
            onDelete = ForeignKey.CASCADE,
        ),
    ],
    indices = [Index("jobId")],
)
data class JobSenderSelectionEntity(
    val jobId: String,
    val senderId: Long,
    val senderKind: SenderKind,
    val encryptedDisplayName: EncryptedValue? = null,
)
