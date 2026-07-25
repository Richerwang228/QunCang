package com.wangzexiang.quncang.jobs.db.entity

import androidx.room.ColumnInfo
import androidx.room.Entity
import androidx.room.ForeignKey
import androidx.room.Index
import androidx.room.PrimaryKey
import com.wangzexiang.quncang.jobs.model.NetworkPolicy
import com.wangzexiang.quncang.jobs.model.SenderKind
import com.wangzexiang.quncang.jobs.model.ZipPackagingPolicy
import com.wangzexiang.quncang.jobs.security.EncryptedValue
import com.wangzexiang.quncang.storage.OutputMode

/** Immutable archive configuration plus the only committed cross-batch high-water. */
@Entity(
    tableName = "archive_series",
    foreignKeys = [
        ForeignKey(
            entity = AccountEntity::class,
            parentColumns = ["accountLocalId"],
            childColumns = ["accountLocalId"],
            onDelete = ForeignKey.CASCADE,
        ),
    ],
    indices = [
        Index("accountLocalId"),
        Index(value = ["accountLocalId", "chatId"]),
        Index(value = ["pendingJobId"], unique = true),
    ],
)
data class ArchiveSeriesEntity(
    @PrimaryKey val seriesId: String,
    val accountLocalId: String,
    val chatId: Long,
    val encryptedChatTitle: EncryptedValue? = null,
    val senderId: Long? = null,
    val senderKind: SenderKind? = null,
    val includedTypeFlags: Long,
    val baselineRangeStartEpochSeconds: Long? = null,
    val baselineRangeEndEpochSeconds: Long? = null,
    val encryptedTargetTreeUri: EncryptedValue,
    val outputMode: OutputMode = OutputMode.FOLDER_AND_ZIP,
    val zipPackagingPolicy: ZipPackagingPolicy = ZipPackagingPolicy.SINGLE_ZIP,
    val zipVolumeLimitBytes: Long? = null,
    val networkPolicy: NetworkPolicy = NetworkPolicy.UNMETERED,
    val requiresCharging: Boolean = true,
    val committedHighWaterMessageId: Long? = null,
    val pendingJobId: String? = null,
    @ColumnInfo(defaultValue = "0") val version: Long = 0,
    val createdAtEpochMillis: Long,
    val updatedAtEpochMillis: Long,
) {
    init {
        require(seriesId.isNotBlank() && accountLocalId.isNotBlank() && chatId != 0L)
        require((senderId == null) == (senderKind == null))
        require(senderKind != SenderKind.UNKNOWN)
        require(baselineRangeStartEpochSeconds == null || baselineRangeStartEpochSeconds >= 0)
        require(baselineRangeEndEpochSeconds == null || baselineRangeEndEpochSeconds >= 0)
        require(
            baselineRangeStartEpochSeconds == null || baselineRangeEndEpochSeconds == null ||
                baselineRangeStartEpochSeconds <= baselineRangeEndEpochSeconds,
        )
        require(committedHighWaterMessageId == null || committedHighWaterMessageId > 0)
        require(version >= 0 && createdAtEpochMillis >= 0 && updatedAtEpochMillis >= createdAtEpochMillis)
        when (zipPackagingPolicy) {
            ZipPackagingPolicy.SINGLE_ZIP -> require(zipVolumeLimitBytes == null)
            ZipPackagingPolicy.INDEPENDENT_VOLUMES -> require((zipVolumeLimitBytes ?: 0L) > 0)
            ZipPackagingPolicy.UNKNOWN -> Unit
        }
    }

    override fun toString(): String =
        "ArchiveSeriesEntity(identity=<redacted>, policy=$zipPackagingPolicy, " +
            "hasHighWater=${committedHighWaterMessageId != null}, pending=${pendingJobId != null}, version=$version)"
}

