package com.wangzexiang.quncang.jobs

import android.content.Context
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.wangzexiang.quncang.jobs.db.JobDatabase
import com.wangzexiang.quncang.jobs.db.dao.RecentSavedCursor
import com.wangzexiang.quncang.jobs.model.DownloadItemState
import com.wangzexiang.quncang.jobs.model.JobPurpose
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class RecentSavedQueryInstrumentedTest {
    private lateinit var database: JobDatabase

    @Before fun setUp() {
        database = Room.inMemoryDatabaseBuilder(
            ApplicationProvider.getApplicationContext<Context>(),
            JobDatabase::class.java,
        ).build()
    }

    @After fun tearDown() = database.close()

    @Test fun queryIsAccountScopedFiltersUnsafeRowsAndKeepsLatestSuccessfulIdentity() = runBlocking {
        insert("old", "account-a", 10, 20, 100, JobPurpose.QUICK_SAVE, DownloadItemState.COPIED, true)
        insert("new", "account-a", 10, 20, 200, JobPurpose.QUICK_SAVE, DownloadItemState.COPIED, true)
        insert("other-account", "account-b", 11, 21, 300, JobPurpose.QUICK_SAVE, DownloadItemState.COPIED, true)
        insert("archive", "account-a", 12, 22, 400, JobPurpose.ARCHIVE, DownloadItemState.COPIED, true)
        insert("not-copied", "account-a", 13, 23, 500, JobPurpose.QUICK_SAVE, DownloadItemState.VERIFIED, true)
        insert("missing-uri", "account-a", 14, 24, 600, JobPurpose.QUICK_SAVE, DownloadItemState.COPIED, false)

        val rows = database.downloadItemDao().recentSaved("account-a", null, 20)

        assertEquals(listOf("new"), rows.map { it.jobId })
        assertEquals(200, rows.single().savedAtEpochMillis)
        assertTrue(rows.single().targetRelativeName.endsWith(".jpg"))
    }

    @Test fun keysetPaginationHasNoOverlapAndUsesDeterministicTieBreaks() = runBlocking {
        insert("job-a", "account-a", 1, 1, 300, JobPurpose.QUICK_SAVE, DownloadItemState.COPIED, true)
        insert("job-b", "account-a", 1, 2, 300, JobPurpose.QUICK_SAVE, DownloadItemState.COPIED, true)
        insert("job-c", "account-a", 1, 3, 200, JobPurpose.QUICK_SAVE, DownloadItemState.COPIED, true)
        insert("job-d", "account-a", 1, 4, 100, JobPurpose.QUICK_SAVE, DownloadItemState.COPIED, true)

        val first = database.downloadItemDao().recentSaved("account-a", null, 2)
        val cursor = RecentSavedCursor.from(first.last())
        val second = database.downloadItemDao().recentSaved("account-a", cursor, 2)

        assertEquals(2, first.size)
        assertEquals(2, second.size)
        assertTrue(first.map { it.jobId }.toSet().intersect(second.map { it.jobId }.toSet()).isEmpty())
        assertEquals(setOf("job-a", "job-b", "job-c", "job-d"), (first + second).map { it.jobId }.toSet())
    }

    private suspend fun insert(
        jobId: String,
        account: String,
        chatId: Long,
        messageId: Long,
        savedAt: Long,
        purpose: JobPurpose,
        status: DownloadItemState,
        withUri: Boolean,
    ) {
        database.exportJobDao().upsertAccount(testAccount(savedAt).copy(accountLocalId = account))
        database.exportJobDao().insertJob(
            testJob(jobId, now = savedAt).copy(
                accountLocalId = account,
                chatId = chatId,
                jobPurpose = purpose,
                createdAtEpochMillis = savedAt,
                updatedAtEpochMillis = savedAt,
            ),
        )
        database.messageItemDao().insertIgnoringDuplicates(
            listOf(testMessage(messageId, jobId = jobId, now = savedAt).copy(chatId = chatId)),
        )
        database.downloadItemDao().insertIgnoringDuplicates(
            listOf(
                testDownload(messageId, jobId, status, savedAt).copy(
                    chatId = chatId,
                    actualBytes = 5,
                    sha256 = "a".repeat(64),
                    encryptedTargetDocumentUri = encrypted(7, savedAt.toInt() and 0xff),
                    targetRelativeName = "$jobId.jpg",
                    updatedAtEpochMillis = savedAt,
                ).let { if (withUri) it else it.copy(encryptedTargetDocumentUri = null) },
            ),
        )
    }
}
