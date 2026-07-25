package com.wangzexiang.quncang.jobs.db.dao

import androidx.room.Dao
import androidx.room.Insert
import androidx.room.OnConflictStrategy
import androidx.room.Query
import com.wangzexiang.quncang.jobs.db.entity.MessageItemEntity

@Dao
interface MessageItemDao {
    @Query("SELECT MAX(messageId) FROM message_items WHERE jobId=:jobId")
    suspend fun maximumMessageId(jobId: String): Long?

    @Query("SELECT messageId FROM message_items WHERE jobId=:jobId ORDER BY messageId DESC LIMIT :limit")
    suspend fun recentMessageIds(jobId: String, limit: Int): List<Long>
    @Insert(onConflict = OnConflictStrategy.IGNORE)
    suspend fun insertIgnoringDuplicates(items: List<MessageItemEntity>): List<Long>

    @Query(
        """
        SELECT * FROM message_items
        WHERE jobId = :jobId
        ORDER BY ordinal
        LIMIT :limit OFFSET :offset
        """,
    )
    suspend fun page(jobId: String, limit: Int, offset: Int): List<MessageItemEntity>

    @Query("SELECT COUNT(*) FROM message_items WHERE jobId = :jobId")
    suspend fun count(jobId: String): Long
}
