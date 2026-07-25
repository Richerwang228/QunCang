package com.wangzexiang.quncang.jobs

import com.wangzexiang.quncang.jobs.db.entity.OutputArtifactEntity
import com.wangzexiang.quncang.jobs.model.OutputArtifactFailure
import com.wangzexiang.quncang.jobs.model.OutputArtifactKind
import com.wangzexiang.quncang.jobs.model.OutputArtifactPhase
import com.wangzexiang.quncang.jobs.security.EncryptedValue
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class OutputArtifactReconcilerTest {
    @Test fun matchingSourceAndTargetCanFinalize() {
        val artifact = artifact().copy(targetBytes = 12, targetSha256 = "a".repeat(64), phase = OutputArtifactPhase.REOPEN_VERIFIED)
        assertTrue(OutputArtifactReconciler.reconcile(artifact).matches)
        assertEquals(ArtifactRecoveryAction.FINALIZE_PUBLISH, OutputArtifactRecoveryPlanner.plan(artifact).action)
    }

    @Test fun mismatchAndCrashPhasesAreTyped() {
        val mismatch = artifact().copy(targetBytes = 12, targetSha256 = "b".repeat(64))
        assertEquals(OutputArtifactFailure.TARGET_HASH_MISMATCH, OutputArtifactReconciler.reconcile(mismatch).failure)
        assertEquals(ArtifactRecoveryAction.DELETE_AND_RESTART, OutputArtifactRecoveryPlanner.plan(artifact()).action)
        assertEquals(
            ArtifactRecoveryAction.REOPEN_AND_RECONCILE,
            OutputArtifactRecoveryPlanner.plan(artifact().copy(phase = OutputArtifactPhase.CLOSED)).action,
        )
    }

    @Test fun persistedArtifactStringRedactsNamesUriAndHashes() {
        val artifact = artifact()
        val text = artifact.toString()
        assertFalse(text.contains("private-name"))
        assertFalse(text.contains("content://"))
        assertFalse(text.contains("a".repeat(64)))
    }

    private fun artifact() = OutputArtifactEntity(
        jobId = "job-private",
        artifactKey = "private-key",
        attemptGeneration = 2,
        kind = OutputArtifactKind.MEDIA,
        encryptedRequestedDisplayName = EncryptedValue.fromCiphertext("private-name.jpg".toByteArray()),
        encryptedStagingDocumentUri = EncryptedValue.fromCiphertext("content://private".toByteArray()),
        sourceBytes = 12,
        sourceSha256 = "a".repeat(64),
        createdAtEpochMillis = 1,
        updatedAtEpochMillis = 1,
    )
}
