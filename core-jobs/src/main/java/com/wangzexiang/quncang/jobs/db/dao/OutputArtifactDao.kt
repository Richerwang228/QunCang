package com.wangzexiang.quncang.jobs.db.dao

import androidx.room.Dao
import androidx.room.Insert
import androidx.room.OnConflictStrategy
import androidx.room.Query
import androidx.room.Transaction
import com.wangzexiang.quncang.jobs.db.entity.OutputArtifactEntity
import com.wangzexiang.quncang.jobs.model.OutputArtifactFailure
import com.wangzexiang.quncang.jobs.model.OutputArtifactPhase
import com.wangzexiang.quncang.jobs.security.EncryptedValue
import com.wangzexiang.quncang.storage.CapabilitySupport

@Dao
interface OutputArtifactDao {
    @Insert(onConflict = OnConflictStrategy.ABORT)
    suspend fun insert(artifact: OutputArtifactEntity)

    @Query("SELECT COUNT(*) FROM export_jobs WHERE jobId=:jobId AND accountLocalId=:accountLocalId AND ownerRunToken=:ownerRunToken AND ownerLeaseUntilEpochMillis>=:now")
    suspend fun ownedLeaseCount(jobId: String, accountLocalId: String, ownerRunToken: String, now: Long): Int

    @Query("SELECT MAX(attemptGeneration) FROM output_artifacts WHERE jobId=:jobId AND artifactKey=:artifactKey")
    suspend fun maximumGeneration(jobId: String, artifactKey: String): Long?

    @Query("SELECT COUNT(*) FROM output_artifacts a JOIN export_jobs j ON j.jobId=a.jobId WHERE a.jobId=:jobId AND a.artifactKey=:artifactKey AND a.attemptGeneration=:attemptGeneration AND j.accountLocalId=:accountLocalId AND j.ownerRunToken=:ownerRunToken AND j.ownerLeaseUntilEpochMillis>=:now")
    suspend fun ownedGenerationCount(accountLocalId: String, jobId: String, artifactKey: String, attemptGeneration: Long, ownerRunToken: String, now: Long): Int

    @Transaction
    suspend fun insertOwned(
        artifact: OutputArtifactEntity,
        accountLocalId: String,
        ownerRunToken: String,
        now: Long,
    ): Boolean {
        if (ownedLeaseCount(artifact.jobId, accountLocalId, ownerRunToken, now) != 1) return false
        if ((maximumGeneration(artifact.jobId, artifact.artifactKey) ?: -1L) >= artifact.attemptGeneration) return false
        insert(artifact)
        return true
    }

    @Query("SELECT a.* FROM output_artifacts a JOIN export_jobs j ON j.jobId=a.jobId WHERE a.jobId=:jobId AND a.artifactKey=:artifactKey AND j.accountLocalId=:accountLocalId ORDER BY a.attemptGeneration DESC LIMIT 1")
    suspend fun latest(accountLocalId: String, jobId: String, artifactKey: String): OutputArtifactEntity?

    /** Absolute latest generation for every stable key, including invalid/failed rows. */
    @Query(
        """
        SELECT a.* FROM output_artifacts a JOIN export_jobs j ON j.jobId=a.jobId
        WHERE a.jobId=:jobId AND j.accountLocalId=:accountLocalId
          AND a.attemptGeneration=(SELECT MAX(latest.attemptGeneration)
            FROM output_artifacts latest WHERE latest.jobId=a.jobId
              AND latest.artifactKey=a.artifactKey)
        ORDER BY a.artifactKey
        """,
    )
    suspend fun latestForJob(accountLocalId: String, jobId: String): List<OutputArtifactEntity>

    @Query("SELECT a.* FROM output_artifacts a JOIN export_jobs j ON j.jobId=a.jobId WHERE a.jobId=:jobId AND a.artifactKey=:artifactKey AND a.attemptGeneration=:attemptGeneration AND j.accountLocalId=:accountLocalId")
    suspend fun get(accountLocalId: String, jobId: String, artifactKey: String, attemptGeneration: Long): OutputArtifactEntity?

    @Query("SELECT a.* FROM output_artifacts a JOIN export_jobs j ON j.jobId=a.jobId WHERE a.jobId=:jobId AND j.accountLocalId=:accountLocalId AND a.phase NOT IN ('PUBLISHED','FAILED','UNKNOWN') ORDER BY a.updatedAtEpochMillis")
    suspend fun recoverable(accountLocalId: String, jobId: String): List<OutputArtifactEntity>

    @Query(
        """
        UPDATE output_artifacts SET phase=:toPhase, updatedAtEpochMillis=:now
        WHERE jobId=:jobId AND artifactKey=:artifactKey AND attemptGeneration=:attemptGeneration
          AND phase=:fromPhase
          AND EXISTS (SELECT 1 FROM export_jobs j WHERE j.jobId=:jobId
            AND j.accountLocalId=:accountLocalId AND j.ownerRunToken=:ownerRunToken AND j.ownerLeaseUntilEpochMillis>=:now)
        """,
    )
    suspend fun transition(
        jobId: String,
        artifactKey: String,
        attemptGeneration: Long,
        fromPhase: OutputArtifactPhase,
        toPhase: OutputArtifactPhase,
        ownerRunToken: String,
        accountLocalId: String,
        now: Long,
    ): Int

    @Query(
        """
        UPDATE output_artifacts SET encryptedDocumentUri=:encryptedDocumentUri, phase=:toPhase, updatedAtEpochMillis=:now
        WHERE jobId=:jobId AND artifactKey=:artifactKey AND attemptGeneration=:attemptGeneration AND phase='CLOSED'
          AND EXISTS (SELECT 1 FROM export_jobs j WHERE j.jobId=:jobId AND j.accountLocalId=:accountLocalId
            AND j.ownerRunToken=:ownerRunToken AND j.ownerLeaseUntilEpochMillis>=:now)
        """,
    )
    suspend fun recordFinalCandidate(
        jobId: String,
        artifactKey: String,
        attemptGeneration: Long,
        encryptedDocumentUri: EncryptedValue,
        toPhase: OutputArtifactPhase,
        ownerRunToken: String,
        accountLocalId: String,
        now: Long,
    ): Int

    @Query(
        """
        UPDATE output_artifacts SET encryptedDocumentUri=NULL, targetBytes=NULL, targetSha256=NULL,
          encryptedActualDisplayName=NULL, phase='CLOSED', updatedAtEpochMillis=:now
        WHERE jobId=:jobId AND artifactKey=:artifactKey AND attemptGeneration=:attemptGeneration
          AND phase IN ('FINAL_CREATED','FINAL_CLOSED')
          AND EXISTS (SELECT 1 FROM export_jobs j WHERE j.jobId=:jobId AND j.accountLocalId=:accountLocalId
            AND j.ownerRunToken=:ownerRunToken AND j.ownerLeaseUntilEpochMillis>=:now)
        """,
    )
    suspend fun resetFinalCandidate(
        jobId: String,
        artifactKey: String,
        attemptGeneration: Long,
        ownerRunToken: String,
        accountLocalId: String,
        now: Long,
    ): Int

    @Query(
        """
        UPDATE output_artifacts SET targetBytes=:targetBytes, targetSha256=:targetSha256,
          encryptedActualDisplayName=:encryptedActualDisplayName, encryptedDocumentUri=:encryptedDocumentUri,
          renameCapability=:renameCapability,
          phase='REOPEN_VERIFIED', updatedAtEpochMillis=:now
        WHERE jobId=:jobId AND artifactKey=:artifactKey AND attemptGeneration=:attemptGeneration
          AND phase IN ('RENAMED','FINAL_CLOSED')
          AND EXISTS (SELECT 1 FROM export_jobs j WHERE j.jobId=:jobId
            AND j.accountLocalId=:accountLocalId AND j.ownerRunToken=:ownerRunToken AND j.ownerLeaseUntilEpochMillis>=:now)
        """,
    )
    suspend fun recordReopenedEvidence(
        jobId: String,
        artifactKey: String,
        attemptGeneration: Long,
        targetBytes: Long,
        targetSha256: String,
        encryptedActualDisplayName: EncryptedValue,
        encryptedDocumentUri: EncryptedValue,
        renameCapability: CapabilitySupport,
        ownerRunToken: String,
        accountLocalId: String,
        now: Long,
    ): Int

    @Query(
        """
        UPDATE output_artifacts SET phase='FAILED', failureCode=:failureCode, updatedAtEpochMillis=:now
        WHERE jobId=:jobId AND artifactKey=:artifactKey AND attemptGeneration=:attemptGeneration
          AND phase NOT IN ('PUBLISHED','FAILED','UNKNOWN')
          AND EXISTS (SELECT 1 FROM export_jobs j WHERE j.jobId=:jobId
            AND j.accountLocalId=:accountLocalId AND j.ownerRunToken=:ownerRunToken AND j.ownerLeaseUntilEpochMillis>=:now)
        """,
    )
    suspend fun fail(
        jobId: String,
        artifactKey: String,
        attemptGeneration: Long,
        failureCode: OutputArtifactFailure,
        ownerRunToken: String,
        accountLocalId: String,
        now: Long,
    ): Int
}
