package com.wangzexiang.quncang.jobs.db.entity

import androidx.room.Entity
import androidx.room.ForeignKey
import androidx.room.Index
import com.wangzexiang.quncang.jobs.model.OutputArtifactFailure
import com.wangzexiang.quncang.jobs.model.OutputArtifactKind
import com.wangzexiang.quncang.jobs.model.OutputArtifactPhase
import com.wangzexiang.quncang.jobs.security.EncryptedValue
import com.wangzexiang.quncang.storage.CapabilitySupport

@Entity(
    tableName = "output_artifacts",
    primaryKeys = ["jobId", "artifactKey", "attemptGeneration"],
    foreignKeys = [
        ForeignKey(
            entity = ExportJobEntity::class,
            parentColumns = ["jobId"],
            childColumns = ["jobId"],
            onDelete = ForeignKey.CASCADE,
        ),
    ],
    indices = [
        Index(value = ["jobId"]),
        Index(value = ["jobId", "phase"]),
    ],
)
data class OutputArtifactEntity(
    val jobId: String,
    val artifactKey: String,
    val attemptGeneration: Long,
    val kind: OutputArtifactKind,
    val encryptedRequestedDisplayName: EncryptedValue,
    val encryptedActualDisplayName: EncryptedValue? = null,
    val encryptedStagingDocumentUri: EncryptedValue,
    val encryptedDocumentUri: EncryptedValue? = null,
    val sourceBytes: Long,
    val sourceSha256: String,
    val targetBytes: Long? = null,
    val targetSha256: String? = null,
    val phase: OutputArtifactPhase = OutputArtifactPhase.CREATED,
    val renameCapability: CapabilitySupport = CapabilitySupport.UNKNOWN,
    val failureCode: OutputArtifactFailure? = null,
    val createdAtEpochMillis: Long,
    val updatedAtEpochMillis: Long,
) {
    init {
        require(jobId.isNotBlank() && artifactKey.isNotBlank())
        require(attemptGeneration >= 0 && sourceBytes >= 0)
        require(sourceSha256.matches(SHA256))
        require(targetBytes == null || targetBytes >= 0)
        require(targetSha256 == null || targetSha256.matches(SHA256))
    }

    override fun toString(): String =
        "OutputArtifactEntity(identity=<redacted>, names=<redacted>, uri=<redacted>, " +
            "phase=$phase, attemptGeneration=$attemptGeneration, sourceBytes=$sourceBytes, targetBytes=$targetBytes)"

    private companion object { val SHA256 = Regex("[0-9a-f]{64}") }
}
