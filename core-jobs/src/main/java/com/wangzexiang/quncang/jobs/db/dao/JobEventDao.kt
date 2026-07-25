package com.wangzexiang.quncang.jobs.db.dao

import androidx.room.Dao
import androidx.room.Insert
import androidx.room.Query
import com.wangzexiang.quncang.jobs.db.entity.JobEventEntity

@Dao
interface JobEventDao {
    @Insert
    suspend fun insert(event: JobEventEntity): Long

    @Query(
        """
        DELETE FROM job_events
        WHERE jobId = :jobId AND eventId NOT IN (
            SELECT eventId FROM job_events
            WHERE jobId = :jobId
            ORDER BY occurredAtEpochMillis DESC, eventId DESC
            LIMIT :keepNewest
        )
        """,
    )
    suspend fun trim(jobId: String, keepNewest: Int): Int

    @Query("SELECT * FROM job_events WHERE jobId = :jobId ORDER BY eventId")
    suspend fun getForJob(jobId: String): List<JobEventEntity>
}

