package com.wangzexiang.quncang.jobs.db.entity

import androidx.room.Entity
import androidx.room.ForeignKey
import androidx.room.Index
import androidx.room.PrimaryKey
import com.wangzexiang.quncang.jobs.model.FailureCode
import com.wangzexiang.quncang.jobs.model.JobEventType

@Entity(
    tableName = "job_events",
    foreignKeys = [
        ForeignKey(
            entity = ExportJobEntity::class,
            parentColumns = ["jobId"],
            childColumns = ["jobId"],
            onDelete = ForeignKey.CASCADE,
        ),
    ],
    indices = [Index(value = ["jobId", "occurredAtEpochMillis"])],
)
data class JobEventEntity(
    @PrimaryKey(autoGenerate = true) val eventId: Long = 0,
    val jobId: String,
    val eventType: JobEventType,
    val failureCode: FailureCode? = null,
    val itemOrdinal: Long? = null,
    val occurredAtEpochMillis: Long,
)

