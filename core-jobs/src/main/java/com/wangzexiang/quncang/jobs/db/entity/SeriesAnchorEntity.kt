package com.wangzexiang.quncang.jobs.db.entity

import androidx.room.Entity
import androidx.room.ForeignKey
import androidx.room.Index

@Entity(
    tableName = "series_anchors",
    primaryKeys = ["seriesId", "position"],
    foreignKeys = [
        ForeignKey(
            entity = ArchiveSeriesEntity::class,
            parentColumns = ["seriesId"],
            childColumns = ["seriesId"],
            onDelete = ForeignKey.CASCADE,
        ),
    ],
    indices = [
        Index("seriesId"),
        Index(value = ["seriesId", "messageId"], unique = true),
    ],
)
data class SeriesAnchorEntity(
    val seriesId: String,
    val position: Int,
    val messageId: Long,
) {
    init {
        require(seriesId.isNotBlank() && position in 0 until MAX_ANCHORS && messageId > 0)
    }

    override fun toString(): String = "SeriesAnchorEntity(identity=<redacted>, position=$position)"

    companion object { const val MAX_ANCHORS = 32 }
}

