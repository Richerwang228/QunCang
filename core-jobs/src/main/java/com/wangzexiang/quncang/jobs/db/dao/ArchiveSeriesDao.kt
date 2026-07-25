package com.wangzexiang.quncang.jobs.db.dao

import androidx.room.Dao
import androidx.room.Insert
import androidx.room.OnConflictStrategy
import androidx.room.Query
import com.wangzexiang.quncang.jobs.db.entity.ArchiveSeriesEntity
import com.wangzexiang.quncang.jobs.db.entity.SeriesAnchorEntity

@Dao
interface ArchiveSeriesDao {
    @Insert(onConflict = OnConflictStrategy.ABORT)
    suspend fun insert(series: ArchiveSeriesEntity)

    @Query("SELECT * FROM archive_series WHERE accountLocalId=:accountLocalId AND seriesId=:seriesId")
    suspend fun get(accountLocalId: String, seriesId: String): ArchiveSeriesEntity?

    @Query("SELECT * FROM archive_series WHERE accountLocalId=:accountLocalId AND chatId=:chatId ORDER BY updatedAtEpochMillis DESC")
    suspend fun forChat(accountLocalId: String, chatId: Long): List<ArchiveSeriesEntity>

    @Query("SELECT * FROM series_anchors WHERE seriesId=:seriesId ORDER BY position")
    suspend fun anchors(seriesId: String): List<SeriesAnchorEntity>

    @Insert(onConflict = OnConflictStrategy.ABORT)
    suspend fun insertAnchors(anchors: List<SeriesAnchorEntity>)

    @Query("DELETE FROM series_anchors WHERE seriesId=:seriesId")
    suspend fun deleteAnchors(seriesId: String): Int

    @Query(
        """
        UPDATE archive_series SET pendingJobId=:pendingJobId, version=version+1,
          updatedAtEpochMillis=:now
        WHERE accountLocalId=:accountLocalId AND seriesId=:seriesId
          AND version=:expectedVersion AND pendingJobId IS NULL
        """,
    )
    suspend fun claimPending(
        accountLocalId: String,
        seriesId: String,
        expectedVersion: Long,
        pendingJobId: String,
        now: Long,
    ): Int

    @Query(
        """
        UPDATE archive_series SET pendingJobId=NULL, version=version+1,
          updatedAtEpochMillis=:now
        WHERE accountLocalId=:accountLocalId AND seriesId=:seriesId
          AND version=:expectedVersion AND pendingJobId=:pendingJobId
        """,
    )
    suspend fun releasePending(
        accountLocalId: String,
        seriesId: String,
        expectedVersion: Long,
        pendingJobId: String,
        now: Long,
    ): Int

    @Query(
        """
        UPDATE archive_series SET committedHighWaterMessageId=:newHighWater,
          pendingJobId=NULL, version=version+1, updatedAtEpochMillis=:now
        WHERE accountLocalId=:accountLocalId AND seriesId=:seriesId
          AND version=:expectedVersion AND pendingJobId=:pendingJobId
          AND (committedHighWaterMessageId IS NULL OR committedHighWaterMessageId<:newHighWater)
        """,
    )
    suspend fun advanceHighWater(
        accountLocalId: String,
        seriesId: String,
        expectedVersion: Long,
        pendingJobId: String,
        newHighWater: Long,
        now: Long,
    ): Int
}
