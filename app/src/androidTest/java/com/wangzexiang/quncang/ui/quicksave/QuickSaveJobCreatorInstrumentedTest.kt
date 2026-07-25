package com.wangzexiang.quncang.ui.quicksave

import android.content.Context
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.wangzexiang.quncang.jobs.db.JobDatabase
import com.wangzexiang.quncang.jobs.model.DownloadItemState
import com.wangzexiang.quncang.jobs.model.JobPurpose
import com.wangzexiang.quncang.jobs.model.JobState
import com.wangzexiang.quncang.jobs.model.NetworkPolicy
import com.wangzexiang.quncang.jobs.model.ProtectedGateStatus
import com.wangzexiang.quncang.jobs.security.EncryptedValue
import com.wangzexiang.quncang.jobs.security.SensitiveValueCodec
import com.wangzexiang.quncang.telegram.api.FormattedMessageText
import com.wangzexiang.quncang.telegram.api.QuickSaveMediaItem
import com.wangzexiang.quncang.telegram.api.QuickSaveMediaKind
import com.wangzexiang.quncang.telegram.api.QuickSaveMessageIdentity
import com.wangzexiang.quncang.telegram.api.TelegramFileSnapshot
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class QuickSaveJobCreatorInstrumentedTest {
    private val context = ApplicationProvider.getApplicationContext<Context>()
    private lateinit var database: JobDatabase

    @Before fun setUp() {
        database = Room.inMemoryDatabaseBuilder(context, JobDatabase::class.java).build()
    }

    @After fun tearDown() = database.close()

    @Test fun albumBecomesOneReadyDurableQuickSaveJob() = runBlocking {
        val scheduled = mutableListOf<String>()
        val before = System.currentTimeMillis()
        val creator = QuickSaveJobCreator(
            database = database,
            codec = PlainCodec,
            scheduleJob = { scheduled += it.jobId; true },
        )

        val result = creator.create(
            accountLocalId = "account-test",
            items = listOf(item(11, protected = true), item(12, protected = true)),
        )

        val job = requireNotNull(database.exportJobDao().getJob(result.jobId))
        val rows = database.downloadItemDao().getForJob(result.jobId)
        val messages = database.messageItemDao().page(result.jobId, 10, 0)
        assertEquals(JobPurpose.QUICK_SAVE, job.jobPurpose)
        assertEquals(JobState.READY, job.state)
        assertEquals(NetworkPolicy.ANY, job.networkPolicy)
        assertFalse(job.requiresCharging)
        assertEquals(ProtectedGateStatus.APPROVED, job.protectedGateStatus)
        val recordedEvidenceAt = requireNotNull(job.gateEvidenceEpochMillis)
        assertTrue(recordedEvidenceAt in before..System.currentTimeMillis())
        assertEquals(2, rows.size)
        assertEquals(2, messages.size)
        assertEquals(setOf(DownloadItemState.PENDING), rows.map { it.status }.toSet())
        assertEquals(setOf(1_700_000_011L, 1_700_000_012L), messages.map { it.sentAtEpochSeconds }.toSet())
        assertEquals(listOf(result.jobId), scheduled)
        assertEquals(true, result.scheduledImmediately)
    }

    @Test fun protectedItemWithoutGlobalEvidenceCreatesTaskLocalSafeTrial() = runBlocking {
        val before = System.currentTimeMillis()
        val creator = QuickSaveJobCreator(
            database = database,
            codec = PlainCodec,
            scheduleJob = { false },
        )

        val result = creator.create("account-test", listOf(item(11, protected = true)))
        val job = requireNotNull(database.exportJobDao().getJob(result.jobId))
        assertEquals(JobState.READY, job.state)
        assertEquals(ProtectedGateStatus.APPROVED, job.protectedGateStatus)
        val recordedEvidenceAt = requireNotNull(job.gateEvidenceEpochMillis)
        assertTrue(recordedEvidenceAt in before..System.currentTimeMillis())
        assertFalse(result.scheduledImmediately)
    }

    @Test fun targetNameIsStableAcrossDifferentSelectionOrderAndContainsMessageSuffix() = runBlocking {
        val creator = QuickSaveJobCreator(
            database = database,
            codec = PlainCodec,
            scheduleJob = { true },
        )
        val selected = item(11, protected = false)
        val other = item(12, protected = false)
        val first = creator.create("account-test", listOf(selected))
        val second = creator.create("account-test", listOf(other, selected))

        val firstName = database.downloadItemDao().getForJob(first.jobId).single().targetRelativeName
        val secondName = database.downloadItemDao().getForJob(second.jobId)
            .single { it.messageId == selected.messageIdentity.messageId }
            .targetRelativeName
        assertEquals(firstName, secondName)
        assertTrue(firstName.contains("-11."))
    }

    @Test fun equivalentActiveRequestReusesOneDurableJob() = runBlocking {
        var schedules = 0
        val creator = QuickSaveJobCreator(database, PlainCodec, scheduleJob = {
            schedules += 1
            true
        })

        val first = creator.create("account-test", listOf(item(12, false), item(11, false)))
        val second = creator.create("account-test", listOf(item(11, false), item(12, false)))

        assertEquals(first.jobId, second.jobId)
        assertEquals(QuickSaveJobReuse.NEW, first.reuse)
        assertEquals(QuickSaveJobReuse.ACTIVE, second.reuse)
        assertEquals(2, schedules) // READY rescheduling is idempotent and repairs a deferred start.
        assertEquals(1, database.exportJobDao().getJobsForAccount("account-test").size)
    }

    @Test fun concurrentEquivalentRequestsConvergeOnOneJob() = runBlocking {
        val creator = QuickSaveJobCreator(database, PlainCodec, scheduleJob = { true })
        val results = coroutineScope {
            (1..8).map {
                async { creator.create("account-test", listOf(item(11, false), item(12, false))) }
            }.awaitAll()
        }

        assertEquals(1, results.map { it.jobId }.distinct().size)
        assertEquals(1, database.exportJobDao().getJobsForAccount("account-test").size)
        assertEquals(1, results.count { it.reuse == QuickSaveJobReuse.NEW })
    }

    @Test fun completedRequestIsReusedOnlyWhenEveryOutputStillVerifies() = runBlocking {
        var outputsValid = true
        val creator = QuickSaveJobCreator(
            database, PlainCodec, scheduleJob = { true },
            validateCompletedOutputs = { outputsValid && it.size == 2 },
        )
        val first = creator.create("account-test", listOf(item(11, false), item(12, false)))
        database.openHelper.writableDatabase.execSQL(
            "UPDATE export_jobs SET state='COMPLETED', ownerRunToken=NULL, " +
                "ownerLeaseUntilEpochMillis=NULL WHERE jobId=?",
            arrayOf(first.jobId),
        )

        val reused = creator.create("account-test", listOf(item(12, false), item(11, false)))
        assertEquals(first.jobId, reused.jobId)
        assertEquals(QuickSaveJobReuse.VERIFIED_COMPLETED, reused.reuse)

        outputsValid = false
        val replacement = creator.create("account-test", listOf(item(11, false), item(12, false)))
        assertTrue(replacement.jobId != first.jobId)
        assertEquals(QuickSaveJobReuse.NEW, replacement.reuse)
        assertEquals(2, database.exportJobDao().getJobsForAccount("account-test").size)
        val boundJob = database.openHelper.readableDatabase.query(
            "SELECT jobId FROM quick_save_requests WHERE accountLocalId=?",
            arrayOf("account-test"),
        ).use { cursor -> if (cursor.moveToFirst()) cursor.getString(0) else null }
        assertEquals(replacement.jobId, boundJob)
    }

    private fun item(messageId: Long, protected: Boolean) = QuickSaveMediaItem(
        messageIdentity = QuickSaveMessageIdentity(-100123L, messageId),
        mediaAlbumId = 99L,
        kind = QuickSaveMediaKind.PHOTO,
        file = TelegramFileSnapshot(
            fileId = messageId.toInt(),
            declaredSize = 128,
            expectedSize = 128,
            downloadedSize = 0,
            localPath = "",
            isDownloadingCompleted = false,
            isDownloadingActive = false,
            canBeDownloaded = true,
        ),
        mimeType = "image/jpeg",
        fileName = null,
        width = 10,
        height = 20,
        durationSeconds = null,
        caption = FormattedMessageText(""),
        hasProtectedContent = protected,
        canBeSaved = !protected,
        sentAtEpochSeconds = 1_700_000_000L + messageId,
    )

    private object PlainCodec : SensitiveValueCodec {
        override fun encrypt(plaintext: ByteArray, associatedData: ByteArray): EncryptedValue =
            EncryptedValue.fromCiphertext(plaintext)

        override fun decrypt(ciphertext: EncryptedValue, associatedData: ByteArray): ByteArray =
            ciphertext.copyBytes()
    }
}
