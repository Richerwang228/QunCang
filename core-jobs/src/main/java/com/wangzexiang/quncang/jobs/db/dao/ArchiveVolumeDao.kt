package com.wangzexiang.quncang.jobs.db.dao

import androidx.room.Dao
import androidx.room.Insert
import androidx.room.OnConflictStrategy
import androidx.room.Query
import com.wangzexiang.quncang.jobs.db.entity.ArchiveVolumeEntity
import com.wangzexiang.quncang.jobs.model.ArchiveVolumeState
import com.wangzexiang.quncang.jobs.security.EncryptedValue
import kotlinx.coroutines.flow.Flow

@Dao
interface ArchiveVolumeDao {
    @Insert(onConflict = OnConflictStrategy.ABORT)
    suspend fun insertAll(volumes: List<ArchiveVolumeEntity>)

    @Query("SELECT * FROM archive_volumes WHERE jobId=:jobId ORDER BY volumeIndex")
    suspend fun forJob(jobId: String): List<ArchiveVolumeEntity>

    @Query("SELECT v.* FROM archive_volumes v JOIN export_jobs j ON j.jobId=v.jobId WHERE j.accountLocalId=:accountLocalId AND v.jobId=:jobId ORDER BY v.volumeIndex")
    fun observeForJob(accountLocalId: String, jobId: String): Flow<List<ArchiveVolumeEntity>>

    @Query(
        """
        UPDATE archive_volumes SET state=:toState, updatedAtEpochMillis=:now
        WHERE jobId=:jobId AND volumeIndex=:volumeIndex AND state=:fromState
          AND EXISTS (SELECT 1 FROM export_jobs j WHERE j.jobId=:jobId
            AND j.accountLocalId=:accountLocalId AND j.ownerRunToken=:ownerRunToken
            AND j.ownerLeaseUntilEpochMillis>=:now)
        """,
    )
    suspend fun transitionOwned(
        accountLocalId: String,
        jobId: String,
        volumeIndex: Int,
        fromState: ArchiveVolumeState,
        toState: ArchiveVolumeState,
        ownerRunToken: String,
        now: Long,
    ): Int

    @Query(
        """
        UPDATE archive_volumes SET state='VERIFIED', encryptedDocumentUri=:encryptedDocumentUri,
          verifiedArchiveBytes=:verifiedBytes, verifiedArchiveSha256=:verifiedSha256,
          updatedAtEpochMillis=:now
        WHERE jobId=:jobId AND volumeIndex=:volumeIndex AND state IN ('WRITING','PUBLISHED')
          AND EXISTS (SELECT 1 FROM export_jobs j WHERE j.jobId=:jobId
            AND j.accountLocalId=:accountLocalId AND j.ownerRunToken=:ownerRunToken
            AND j.ownerLeaseUntilEpochMillis>=:now)
        """,
    )
    suspend fun recordVerifiedOwned(
        accountLocalId: String,
        jobId: String,
        volumeIndex: Int,
        encryptedDocumentUri: EncryptedValue,
        verifiedBytes: Long,
        verifiedSha256: String,
        ownerRunToken: String,
        now: Long,
    ): Int
}
