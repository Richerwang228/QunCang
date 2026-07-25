package com.wangzexiang.quncang.jobs.db.entity

import androidx.room.Entity
import androidx.room.ForeignKey
import androidx.room.Index
import com.wangzexiang.quncang.jobs.security.EncryptedValue

@Entity(
    tableName = "artifact_cleanup_intents",
    foreignKeys = [ForeignKey(
        entity = ExportJobEntity::class,
        parentColumns = ["jobId"], childColumns = ["jobId"], onDelete = ForeignKey.CASCADE,
    )],
    indices = [Index("jobId"), Index(value = ["jobId", "state"])],
    primaryKeys = ["intentId"],
)
data class ArtifactCleanupIntentEntity(
    val intentId: String,
    val jobId: String,
    val artifactKey: String,
    val attemptGeneration: Long,
    val candidateToken: String,
    val encryptedParentUri: EncryptedValue,
    val encryptedDocumentUri: EncryptedValue? = null,
    /** Present for PRECREATE markers created by schema v6+. Legacy v5 rows remain null. */
    val expectedSourceBytes: Long? = null,
    val encryptedExpectedSourceSha256: EncryptedValue? = null,
    val reason: String,
    val state: String = "PENDING",
    val createdAtEpochMillis: Long,
    val updatedAtEpochMillis: Long,
) {
    override fun toString(): String =
        "ArtifactCleanupIntentEntity(intentId=<redacted>, jobId=<redacted>, artifactKey=<redacted>, " +
            "attemptGeneration=$attemptGeneration, candidateToken=<redacted>, handles=<redacted>, " +
            "sourceEvidence=<redacted>, reason=$reason, state=$state, createdAtEpochMillis=$createdAtEpochMillis, " +
            "updatedAtEpochMillis=$updatedAtEpochMillis)"
}
