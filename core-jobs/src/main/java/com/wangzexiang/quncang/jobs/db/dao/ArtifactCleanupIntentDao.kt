package com.wangzexiang.quncang.jobs.db.dao

import androidx.room.Dao
import androidx.room.Insert
import androidx.room.OnConflictStrategy
import androidx.room.Query
import androidx.room.Transaction
import com.wangzexiang.quncang.jobs.db.entity.ArtifactCleanupIntentEntity

@Dao
interface ArtifactCleanupIntentDao {
    @Insert(onConflict = OnConflictStrategy.IGNORE)
    suspend fun insert(value: ArtifactCleanupIntentEntity): Long

    @Query("SELECT COUNT(*) FROM export_jobs j WHERE j.jobId=:jobId AND j.accountLocalId=:account AND j.ownerRunToken=:owner AND j.ownerLeaseUntilEpochMillis>=:now")
    suspend fun owned(account: String, jobId: String, owner: String, now: Long): Int

    @Transaction suspend fun insertOwned(value: ArtifactCleanupIntentEntity, account: String, owner: String, now: Long): Boolean {
        if (owned(account, value.jobId, owner, now) != 1) return false
        return insert(value) != -1L
    }

    @Query("SELECT i.* FROM artifact_cleanup_intents i JOIN export_jobs j ON j.jobId=i.jobId WHERE j.accountLocalId=:account AND i.jobId=:jobId AND i.state!='DONE' ORDER BY i.createdAtEpochMillis")
    suspend fun pending(account: String, jobId: String): List<ArtifactCleanupIntentEntity>

    @Query("SELECT i.* FROM artifact_cleanup_intents i JOIN export_jobs j ON j.jobId=i.jobId WHERE i.intentId=:intentId AND j.accountLocalId=:account")
    suspend fun get(account: String, intentId: String): ArtifactCleanupIntentEntity?

    @Query("UPDATE artifact_cleanup_intents SET state='DONE', updatedAtEpochMillis=:now WHERE intentId=:intentId AND state!='DONE' AND EXISTS (SELECT 1 FROM export_jobs j WHERE j.jobId=artifact_cleanup_intents.jobId AND j.accountLocalId=:account AND j.ownerRunToken=:owner AND j.ownerLeaseUntilEpochMillis>=:now)")
    suspend fun completeOwned(intentId: String, account: String, owner: String, now: Long): Int

    @Query("UPDATE artifact_cleanup_intents SET encryptedDocumentUri=:uri, state='ATTACHED', updatedAtEpochMillis=:now WHERE intentId=:intentId AND state='PRECREATE' AND EXISTS (SELECT 1 FROM export_jobs j WHERE j.jobId=artifact_cleanup_intents.jobId AND j.accountLocalId=:account AND j.ownerRunToken=:owner AND j.ownerLeaseUntilEpochMillis>=:now)")
    suspend fun attachOwned(intentId: String, uri: com.wangzexiang.quncang.jobs.security.EncryptedValue, account: String, owner: String, now: Long): Int

    @Query("UPDATE artifact_cleanup_intents SET encryptedParentUri=:parentUri, encryptedDocumentUri=NULL, expectedSourceBytes=:sourceBytes, encryptedExpectedSourceSha256=:sourceSha, state='PRECREATE', updatedAtEpochMillis=:now WHERE intentId=:intentId AND state='DONE' AND EXISTS (SELECT 1 FROM export_jobs j WHERE j.jobId=artifact_cleanup_intents.jobId AND j.accountLocalId=:account AND j.ownerRunToken=:owner AND j.ownerLeaseUntilEpochMillis>=:now)")
    suspend fun reopenPrecreateOwned(
        intentId: String,
        parentUri: com.wangzexiang.quncang.jobs.security.EncryptedValue,
        sourceBytes: Long,
        sourceSha: com.wangzexiang.quncang.jobs.security.EncryptedValue,
        account: String,
        owner: String,
        now: Long,
    ): Int
}
