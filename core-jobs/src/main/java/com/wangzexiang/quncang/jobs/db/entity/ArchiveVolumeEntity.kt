package com.wangzexiang.quncang.jobs.db.entity

import androidx.room.Entity
import androidx.room.ForeignKey
import androidx.room.Index
import com.wangzexiang.quncang.jobs.model.ArchiveVolumeState
import com.wangzexiang.quncang.jobs.security.EncryptedValue

/** Durable plan and structural verification receipt for one independent ZIP. */
@Entity(
    tableName = "archive_volumes",
    primaryKeys = ["jobId", "volumeIndex"],
    foreignKeys = [
        ForeignKey(
            entity = ExportJobEntity::class,
            parentColumns = ["jobId"],
            childColumns = ["jobId"],
            onDelete = ForeignKey.CASCADE,
        ),
    ],
    indices = [Index("jobId"), Index(value = ["jobId", "state"])],
)
data class ArchiveVolumeEntity(
    val jobId: String,
    val volumeIndex: Int,
    val expectedVolumeCount: Int,
    val archiveArtifactKey: String,
    val planSha256: String,
    val payloadBytes: Long,
    val estimatedArchiveBytes: Long,
    val entryCount: Int,
    val state: ArchiveVolumeState = ArchiveVolumeState.PLANNED,
    val encryptedDocumentUri: EncryptedValue? = null,
    val verifiedArchiveBytes: Long? = null,
    val verifiedArchiveSha256: String? = null,
    val createdAtEpochMillis: Long,
    val updatedAtEpochMillis: Long,
) {
    init {
        require(jobId.isNotBlank() && volumeIndex in 1..expectedVolumeCount)
        require(archiveArtifactKey.matches(ARTIFACT_KEY))
        require(planSha256.matches(SHA256))
        require(payloadBytes >= 0 && estimatedArchiveBytes > 0 && entryCount > 0)
        require(verifiedArchiveBytes == null || verifiedArchiveBytes > 0)
        require(verifiedArchiveSha256 == null || verifiedArchiveSha256.matches(SHA256))
        require((verifiedArchiveBytes == null) == (verifiedArchiveSha256 == null))
        if (state == ArchiveVolumeState.VERIFIED) {
            require(encryptedDocumentUri != null && verifiedArchiveBytes != null)
        }
        require(createdAtEpochMillis >= 0 && updatedAtEpochMillis >= createdAtEpochMillis)
    }

    override fun toString(): String =
        "ArchiveVolumeEntity(identity=<redacted>, volume=$volumeIndex/$expectedVolumeCount, " +
            "state=$state, payloadBytes=$payloadBytes, verifiedBytes=$verifiedArchiveBytes)"

    private companion object {
        val SHA256 = Regex("[0-9a-f]{64}")
        val ARTIFACT_KEY = Regex("archive:zip64:[0-9]{6}")
    }
}

