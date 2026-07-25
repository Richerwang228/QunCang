package com.wangzexiang.quncang.jobs.db.dao

import androidx.room.Dao
import androidx.room.Insert
import androidx.room.OnConflictStrategy
import androidx.room.Query
import com.wangzexiang.quncang.jobs.db.entity.QuickSaveRequestEntity

@Dao
interface QuickSaveRequestDao {
    @Query(
        """SELECT * FROM quick_save_requests
           WHERE accountLocalId=:accountLocalId AND requestFingerprint=:requestFingerprint""",
    )
    suspend fun get(accountLocalId: String, requestFingerprint: String): QuickSaveRequestEntity?

    @Insert(onConflict = OnConflictStrategy.ABORT)
    suspend fun insert(request: QuickSaveRequestEntity)

    /** Compare-and-set prevents a stale verifier from replacing a newer equivalent request. */
    @Query(
        """UPDATE quick_save_requests SET jobId=:newJobId, updatedAtEpochMillis=:now
           WHERE accountLocalId=:accountLocalId AND requestFingerprint=:requestFingerprint
             AND jobId=:expectedJobId""",
    )
    suspend fun replace(
        accountLocalId: String,
        requestFingerprint: String,
        expectedJobId: String,
        newJobId: String,
        now: Long,
    ): Int
}
