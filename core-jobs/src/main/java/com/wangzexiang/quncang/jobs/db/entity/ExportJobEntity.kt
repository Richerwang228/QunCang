package com.wangzexiang.quncang.jobs.db.entity

import androidx.room.Entity
import androidx.room.ForeignKey
import androidx.room.Index
import androidx.room.PrimaryKey
import androidx.room.ColumnInfo
import com.wangzexiang.quncang.jobs.model.FailureCode
import com.wangzexiang.quncang.jobs.model.JobState
import com.wangzexiang.quncang.jobs.model.ExecutionBackend
import com.wangzexiang.quncang.jobs.model.RequestedAction
import com.wangzexiang.quncang.jobs.model.NetworkPolicy
import com.wangzexiang.quncang.jobs.model.ResourcePauseReason
import com.wangzexiang.quncang.jobs.model.ExecutionStopReason
import com.wangzexiang.quncang.jobs.model.ProtectedGateStatus
import com.wangzexiang.quncang.jobs.model.JobPurpose
import com.wangzexiang.quncang.jobs.model.ZipPackagingPolicy
import com.wangzexiang.quncang.jobs.security.EncryptedValue
import com.wangzexiang.quncang.storage.SizeKnowledge
import com.wangzexiang.quncang.storage.OutputMode

@Entity(
    tableName = "export_jobs",
    foreignKeys = [
        ForeignKey(
            entity = AccountEntity::class,
            parentColumns = ["accountLocalId"],
            childColumns = ["accountLocalId"],
            onDelete = ForeignKey.CASCADE,
        ),
    ],
    indices = [
        Index(value = ["state", "updatedAtEpochMillis"]),
        Index(value = ["accountLocalId"]),
        Index(value = ["parentJobId"]),
        Index(value = ["accountLocalId", "createdAtEpochMillis"]),
        Index(value = ["accountLocalId", "parentJobId"]),
        Index(value = ["seriesId"]),
    ],
)
data class ExportJobEntity(
    @PrimaryKey val jobId: String,
    val parentJobId: String? = null,
    /** Nullable for every legacy and one-off job. parentJobId remains retry-only. */
    val seriesId: String? = null,
    val accountLocalId: String,
    val chatId: Long,
    val encryptedChatTitle: EncryptedValue? = null,
    val rangeStartEpochSeconds: Long? = null,
    val rangeEndEpochSeconds: Long? = null,
    val includedTypeFlags: Long,
    val encryptedTargetTreeUri: EncryptedValue,
    @ColumnInfo(defaultValue = "'ARCHIVE'")
    val jobPurpose: JobPurpose = JobPurpose.ARCHIVE,
    @ColumnInfo(defaultValue = "'FOLDER_AND_ZIP'")
    val outputMode: OutputMode = OutputMode.FOLDER_AND_ZIP,
    @ColumnInfo(defaultValue = "'SINGLE_ZIP'")
    val zipPackagingPolicy: ZipPackagingPolicy = ZipPackagingPolicy.SINGLE_ZIP,
    val zipVolumeLimitBytes: Long? = null,
    /** Null until an independent-volume generator durably records its immutable plan; zero is valid. */
    val archiveVolumePlanCount: Int? = null,
    val state: JobState = JobState.CREATED,
    val resumeFromState: JobState? = null,
    val ownerRunToken: String? = null,
    val ownerLeaseUntilEpochMillis: Long? = null,
    val tempCleanupOwnerToken: String? = null,
    val tempCleanupLeaseUntilEpochMillis: Long? = null,
    val scanNextFromMessageId: Long? = null,
    val checkpointVersion: Long = 0,
    val expectedItems: Long = 0,
    val scannedItems: Long = 0,
    @ColumnInfo(defaultValue = "0") val scanVisitedItems: Long = 0,
    @ColumnInfo(defaultValue = "0") val textItems: Long = 0,
    @ColumnInfo(defaultValue = "0") val photoItems: Long = 0,
    @ColumnInfo(defaultValue = "0") val videoItems: Long = 0,
    @ColumnInfo(defaultValue = "0") val documentItems: Long = 0,
    @ColumnInfo(defaultValue = "0") val otherItems: Long = 0,
    @ColumnInfo(defaultValue = "0") val unknownSizeItems: Long = 0,
    @ColumnInfo(defaultValue = "'UNVERIFIED'")
    val sizeKnowledge: SizeKnowledge = SizeKnowledge.UNVERIFIED,
    val downloadedItems: Long = 0,
    val verifiedItems: Long = 0,
    val copiedItems: Long = 0,
    val failedItems: Long = 0,
    val expectedBytes: Long = 0,
    val copiedBytes: Long = 0,
    val retryAtEpochMillis: Long? = null,
    val lastFailureCode: FailureCode? = null,
    @ColumnInfo(defaultValue = "0") val executionGeneration: Long = 0,
    @ColumnInfo(defaultValue = "'NONE'") val executionBackend: ExecutionBackend = ExecutionBackend.NONE,
    @ColumnInfo(defaultValue = "'NONE'") val requestedAction: RequestedAction = RequestedAction.NONE,
    @ColumnInfo(defaultValue = "0") val requestedActionGeneration: Long = 0,
    @ColumnInfo(defaultValue = "'UNMETERED'") val networkPolicy: NetworkPolicy = NetworkPolicy.UNMETERED,
    @ColumnInfo(defaultValue = "1") val requiresCharging: Boolean = true,
    val resourcePauseReason: ResourcePauseReason? = null,
    val lastStopReason: ExecutionStopReason? = null,
    @ColumnInfo(defaultValue = "0") val protectedObserved: Boolean = false,
    @ColumnInfo(defaultValue = "'NOT_REQUIRED'")
    val protectedGateStatus: ProtectedGateStatus = ProtectedGateStatus.NOT_REQUIRED,
    val gateEvidenceEpochMillis: Long? = null,
    @ColumnInfo(defaultValue = "0") val gateEvidenceVersion: Long = 0,
    val createdAtEpochMillis: Long,
    val updatedAtEpochMillis: Long,
) {
    init {
        require(seriesId == null || seriesId.isNotBlank())
        require(archiveVolumePlanCount == null || archiveVolumePlanCount >= 0)
        when (zipPackagingPolicy) {
            ZipPackagingPolicy.SINGLE_ZIP -> require(zipVolumeLimitBytes == null)
            ZipPackagingPolicy.INDEPENDENT_VOLUMES -> require((zipVolumeLimitBytes ?: 0L) > 0)
            ZipPackagingPolicy.UNKNOWN -> Unit
        }
    }

    override fun toString(): String =
        "ExportJobEntity(ids=<redacted>, target=<redacted>, state=$state, " +
            "checkpointVersion=$checkpointVersion, scannedItems=$scannedItems, " +
            "downloadedItems=$downloadedItems, failedItems=$failedItems, sizeKnowledge=$sizeKnowledge)"
}
