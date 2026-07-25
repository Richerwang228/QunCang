package com.wangzexiang.quncang.jobs

import com.wangzexiang.quncang.jobs.db.entity.DownloadItemEntity
import com.wangzexiang.quncang.jobs.db.entity.ExportJobEntity
import com.wangzexiang.quncang.jobs.model.DownloadItemState
import com.wangzexiang.quncang.jobs.model.DownloadTransitionPolicy
import com.wangzexiang.quncang.jobs.model.JobState
import com.wangzexiang.quncang.jobs.model.JobPurpose
import com.wangzexiang.quncang.jobs.model.JobTransitionPolicy
import com.wangzexiang.quncang.jobs.security.EncryptedValue
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class JobTransitionPolicyTest {
    @Test
    fun purposeSpecificOutputCompletionHasOneAuthoritativePath() {
        assertTrue(JobTransitionPolicy.canTransition(
            JobPurpose.QUICK_SAVE, JobState.WRITING_OUTPUT, JobState.COMPLETED,
        ))
        assertTrue(JobTransitionPolicy.canTransition(
            JobPurpose.QUICK_SAVE, JobState.WRITING_OUTPUT, JobState.PARTIAL,
        ))
        assertFalse(JobTransitionPolicy.canTransition(
            JobPurpose.QUICK_SAVE, JobState.WRITING_OUTPUT, JobState.ZIPPING,
        ))
        assertTrue(JobTransitionPolicy.canTransition(
            JobPurpose.ARCHIVE, JobState.WRITING_OUTPUT, JobState.ZIPPING,
        ))
        assertFalse(JobTransitionPolicy.canTransition(
            JobPurpose.ARCHIVE, JobState.WRITING_OUTPUT, JobState.COMPLETED,
        ))
        assertFalse(JobTransitionPolicy.canTransition(
            JobPurpose.UNKNOWN, JobState.DOWNLOADING, JobState.VERIFYING,
        ))
    }

    @Test
    fun mainJobPathIsForwardOnlyAndTerminalStatesCannotRestart() {
        val path = listOf(
            JobState.CREATED,
            JobState.SCANNING,
            JobState.PROBING,
            JobState.READY,
            JobState.DOWNLOADING,
            JobState.VERIFYING,
            JobState.WRITING_OUTPUT,
            JobState.ZIPPING,
            JobState.VERIFYING_ZIP,
            JobState.COMPLETED,
        )
        path.zipWithNext().forEach { (from, to) ->
            assertTrue("$from -> $to", JobTransitionPolicy.canTransition(from, to))
        }
        assertFalse(JobTransitionPolicy.canTransition(JobState.DOWNLOADING, JobState.READY))
        assertFalse(JobTransitionPolicy.canTransition(JobState.COMPLETED, JobState.DOWNLOADING))
        assertFalse(JobTransitionPolicy.canTransition(JobState.CANCELLED, JobState.CREATED))
    }

    @Test
    fun pausedJobCanOnlyResumeItsRecordedPhase() {
        assertTrue(JobTransitionPolicy.canTransition(JobState.READY, JobState.PAUSED_PERMISSION))
        assertTrue(JobTransitionPolicy.canTransition(JobState.READY, JobState.PAUSED_AUTH))
        assertTrue(JobTransitionPolicy.canTransition(
            JobState.PAUSED_AUTH,
            JobState.READY,
            resumeFrom = JobState.READY,
        ))
        assertTrue(JobTransitionPolicy.canTransition(
            JobState.PAUSED_PERMISSION,
            JobState.READY,
            resumeFrom = JobState.READY,
        ))
        assertTrue(JobTransitionPolicy.canTransition(
            JobState.PAUSED_RESOURCE,
            JobState.DOWNLOADING,
            resumeFrom = JobState.DOWNLOADING,
        ))
        assertFalse(JobTransitionPolicy.canTransition(
            JobState.PAUSED_RESOURCE,
            JobState.VERIFYING,
            resumeFrom = JobState.DOWNLOADING,
        ))
    }

    @Test
    fun mediaCannotSkipVerificationOrLeaveTerminalState() {
        assertTrue(DownloadTransitionPolicy.canTransition(
            DownloadItemState.DOWNLOADED,
            DownloadItemState.VERIFIED,
        ))
        assertFalse(DownloadTransitionPolicy.canTransition(
            DownloadItemState.DOWNLOADED,
            DownloadItemState.COPIED,
        ))
        assertFalse(DownloadTransitionPolicy.canTransition(
            DownloadItemState.FAILED,
            DownloadItemState.PENDING,
        ))
    }
}

class JobRecoveryPlannerTest {
    @Test
    fun onlyAnActiveJobOwnedByAnotherProcessIsRecovered() {
        val job = job(JobState.DOWNLOADING, owner = "old-process")
        val downloads = listOf(
            download(1, DownloadItemState.DOWNLOADING),
            download(2, DownloadItemState.DOWNLOADED),
            download(3, DownloadItemState.VERIFIED),
            download(4, DownloadItemState.COPIED),
        )

        val plan = JobRecoveryPlanner.plan(job, downloads, currentRunToken = "new-process", now = 3)

        assertTrue(plan.shouldRecover)
        assertEquals(JobState.DOWNLOADING, plan.interruptedFrom)
        assertEquals(listOf(DownloadRecoveryKey(9, 1)), plan.resetDownloads)
        assertFalse(JobRecoveryPlanner.plan(job, downloads, "old-process", 3).shouldRecover)
        assertFalse(JobRecoveryPlanner.plan(job(JobState.COMPLETED, "old-process"), downloads, "new", 3).shouldRecover)
    }

    private fun job(state: JobState, owner: String?) = ExportJobEntity(
        jobId = "job",
        accountLocalId = "account",
        chatId = 9,
        includedTypeFlags = 1,
        encryptedTargetTreeUri = EncryptedValue.fromCiphertext(byteArrayOf(1)),
        state = state,
        ownerRunToken = owner,
        ownerLeaseUntilEpochMillis = 2,
        createdAtEpochMillis = 1,
        updatedAtEpochMillis = 1,
    )

    private fun download(messageId: Long, state: DownloadItemState) = DownloadItemEntity(
        jobId = "job",
        chatId = 9,
        messageId = messageId,
        mediaKind = "photo",
        targetRelativeName = "$messageId.jpg",
        status = state,
        createdAtEpochMillis = 1,
        updatedAtEpochMillis = 1,
    )
}

class StableWireCodeTest {
    @Test
    fun unknownDatabaseValuesFallbackWithoutRenamingExistingCodes() {
        assertEquals("DOWNLOADING", JobState.DOWNLOADING.wireCode)
        assertEquals(JobState.UNKNOWN, JobState.fromWire("FUTURE_STATE"))
        assertEquals(DownloadItemState.UNKNOWN, DownloadItemState.fromWire("FUTURE_ITEM_STATE"))
    }
}
