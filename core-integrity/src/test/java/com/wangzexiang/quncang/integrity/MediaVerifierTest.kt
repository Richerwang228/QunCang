package com.wangzexiang.quncang.integrity

import java.io.ByteArrayInputStream
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class MediaVerifierTest {
    @Test
    fun hashesIncrementallyAndChecksDeclaredLength() {
        val input = TrackingInputStream(ByteArray(2 * 1024 * 1024) { (it % 251).toByte() })
        val result = MediaVerifier(bufferSize = 1024).verify(input, expectedSize = 2L * 1024 * 1024)

        assertEquals(2L * 1024 * 1024, result.byteLength)
        assertEquals(true, result.lengthMatches)
        assertEquals(64, result.sha256.length)
        assertTrue(input.maximumRequestedBytes <= 1024)
    }

    @Test
    fun reportsLengthMismatchWithoutIncludingAnyPath() {
        val result = MediaVerifier().verify(ByteArrayInputStream("abc".toByteArray()), expectedSize = 4)

        assertEquals(false, result.lengthMatches)
        assertFalse(result.toString().contains("/"))
    }

    @Test
    fun byteEvidenceAloneCannotBeReportedAsCompleteMedia() {
        val result = MediaVerifier().verify(ByteArrayInputStream("abc".toByteArray()), expectedSize = 3)

        assertFalse(result.isCompleteMedia)
    }

    private class TrackingInputStream(bytes: ByteArray) : ByteArrayInputStream(bytes) {
        var maximumRequestedBytes: Int = 0
            private set

        override fun read(buffer: ByteArray, offset: Int, length: Int): Int {
            maximumRequestedBytes = maxOf(maximumRequestedBytes, length)
            return super.read(buffer, offset, length)
        }
    }
}

class GateDecisionPolicyTest {
    @Test
    fun completeSixSamplesRemainAPendingUntilThirtyMediaExtensionPasses() {
        val required = completeRequiredOutcomes()
        assertEquals(
            GateDecision.A_PENDING_EXTENSION,
            GateDecisionPolicy.evaluate(required).decision,
        )
        assertEquals(
            GateDecision.A_PENDING_EXTENSION,
            GateDecisionPolicy.evaluate(required, extensionPasses(29)).decision,
        )
        val report = GateDecisionPolicy.evaluate(required, extensionPasses(30))
        assertEquals(GateDecision.A_GO, report.decision)
        assertEquals(6, report.requiredSampleCount)
        assertEquals(30, report.stableExtensionCount)
    }

    @Test
    fun missingOrFailedBaselineAndInsufficientEvidenceAlwaysRequireRetest() {
        val complete = completeRequiredOutcomes()
        val cases = listOf(
            complete.dropLast(1),
            replace(
                complete,
                sample = ProbeSampleKind.ALBUM,
                stage = ProbeStage.S0_ENVIRONMENT,
                with = outcome(
                    ProbeSampleKind.ALBUM,
                    ProbeStage.S0_ENVIRONMENT,
                    ProbeOutcomeStatus.FAILED,
                    ProbeFailureReason.NETWORK_UNSTABLE,
                ),
            ),
            replace(
                complete,
                sample = ProbeSampleKind.LARGE_VIDEO,
                stage = ProbeStage.S2_PROTECTED_DOWNLOAD,
                with = passedS2(ProbeSampleKind.LARGE_VIDEO).copy(hasProtectedContent = false),
            ),
            replace(
                complete,
                sample = ProbeSampleKind.COLD_ORIGINAL_PHOTO,
                stage = ProbeStage.S2_PROTECTED_DOWNLOAD,
                with = passedS2(ProbeSampleKind.COLD_ORIGINAL_PHOTO).copy(
                    coldStateConfirmed = false,
                    failureReason = ProbeFailureReason.COLD_STATE_UNCONFIRMED,
                ),
            ),
            replace(
                complete,
                sample = ProbeSampleKind.PLAYED_SHORT_VIDEO,
                stage = ProbeStage.S2_PROTECTED_DOWNLOAD,
                with = passedS2(ProbeSampleKind.PLAYED_SHORT_VIDEO).copy(
                    status = ProbeOutcomeStatus.INCONCLUSIVE,
                    failureReason = ProbeFailureReason.TIMEOUT,
                ),
            ),
        )

        cases.forEach { assertEquals(GateDecision.B_RETEST, GateDecisionPolicy.evaluate(it).decision) }
    }

    @Test
    fun confirmedProtectedHardFailuresAreNoGoOnlyAfterRetriesAreExhausted() {
        val hardReasons = listOf(
            ProbeFailureReason.PERMISSION_REJECTED,
            ProbeFailureReason.THUMBNAIL_ONLY,
            ProbeFailureReason.FRAGMENT_ONLY,
            ProbeFailureReason.DOWNLOAD_INCOMPLETE,
            ProbeFailureReason.LENGTH_MISMATCH,
            ProbeFailureReason.MEDIA_PARSE_FAILED,
            ProbeFailureReason.OFFLINE_OPEN_FAILED,
            ProbeFailureReason.RESTART_UNSTABLE,
        )
        hardReasons.forEach { reason ->
            val baseFailure = passedS2(ProbeSampleKind.LARGE_VIDEO).copy(
                status = ProbeOutcomeStatus.FAILED,
                failureReason = reason,
                retriesExhausted = false,
            )
            val beforeRetry = replace(
                completeRequiredOutcomes(),
                ProbeSampleKind.LARGE_VIDEO,
                ProbeStage.S2_PROTECTED_DOWNLOAD,
                baseFailure,
            )
            assertEquals(GateDecision.B_RETEST, GateDecisionPolicy.evaluate(beforeRetry).decision)

            val afterRetry = replace(
                completeRequiredOutcomes(),
                ProbeSampleKind.LARGE_VIDEO,
                ProbeStage.S2_PROTECTED_DOWNLOAD,
                baseFailure.copy(retriesExhausted = true),
            )
            assertEquals(GateDecision.C_NO_GO, GateDecisionPolicy.evaluate(afterRetry).decision)
        }
    }

    @Test
    fun missingStructuralEvidenceRetestsAndConfirmedCorruptionCanNoGo() {
        val missing = passedS2(ProbeSampleKind.LARGE_VIDEO).copy(
            verification = MediaVerification(3, "0".repeat(64), 3),
        )
        assertEquals(
            GateDecision.B_RETEST,
            GateDecisionPolicy.evaluate(
                replace(
                    completeRequiredOutcomes(),
                    ProbeSampleKind.LARGE_VIDEO,
                    ProbeStage.S2_PROTECTED_DOWNLOAD,
                    missing,
                ),
            ).decision,
        )

        val corrupt = passedS2(ProbeSampleKind.LARGE_VIDEO).copy(
            status = ProbeOutcomeStatus.FAILED,
            failureReason = ProbeFailureReason.MEDIA_PARSE_FAILED,
            retriesExhausted = true,
            verification = verifiedBytes(
                StructuralMediaVerification(
                    kind = MediaStructureKind.VIDEO,
                    isValid = false,
                    failure = MediaStructureFailure.VIDEO_TAIL_SAMPLE_UNREADABLE,
                ),
            ),
        )
        assertEquals(
            GateDecision.C_NO_GO,
            GateDecisionPolicy.evaluate(
                replace(
                    completeRequiredOutcomes(),
                    ProbeSampleKind.LARGE_VIDEO,
                    ProbeStage.S2_PROTECTED_DOWNLOAD,
                    corrupt,
                ),
            ).decision,
        )
    }

    @Test
    fun reportStringCannotContainTelegramIdentifiersPathsOrServerText() {
        val text = GateDecisionPolicy.evaluate(completeRequiredOutcomes()).toString()
        assertFalse(text.contains("chatId"))
        assertFalse(text.contains("messageId"))
        assertFalse(text.contains("fileId"))
        assertFalse(text.contains("localPath"))
        assertFalse(text.contains("serverMessage"))
    }

    private fun completeRequiredOutcomes(): List<ProbeOutcome> =
        ProbeSampleKind.entries.filter { it != ProbeSampleKind.CONTINUOUS_MEDIA }.flatMap { sample ->
            listOf(
                outcome(sample, ProbeStage.S0_ENVIRONMENT, ProbeOutcomeStatus.PASSED),
                outcome(
                    sample,
                    ProbeStage.S1_ORIGINAL_SELECTION,
                    ProbeOutcomeStatus.PASSED,
                ).copy(originalFileSelected = true),
                passedS2(sample),
            )
        }

    private fun extensionPasses(count: Int): List<ProbeOutcome> =
        List(count) { passedS2(ProbeSampleKind.CONTINUOUS_MEDIA) }

    private fun passedS2(sample: ProbeSampleKind): ProbeOutcome = outcome(
        sample,
        ProbeStage.S2_PROTECTED_DOWNLOAD,
        ProbeOutcomeStatus.PASSED,
    ).copy(
        hasProtectedContent = true,
        canBeSaved = false,
        coldStateConfirmed = true,
        requestAccepted = true,
        downloadCompleted = true,
        originalFileSelected = true,
        mediaParsed = true,
        offlineOpened = true,
        restartStable = true,
        verification = verifiedBytes(
            StructuralMediaVerification(kind = MediaStructureKind.IMAGE, isValid = true),
        ),
    )

    private fun verifiedBytes(structural: StructuralMediaVerification) =
        MediaVerification(3, "0".repeat(64), 3, structural)

    private fun outcome(
        sample: ProbeSampleKind,
        stage: ProbeStage,
        status: ProbeOutcomeStatus,
        reason: ProbeFailureReason = ProbeFailureReason.NONE,
    ) = ProbeOutcome(sample, stage, status, failureReason = reason)

    private fun replace(
        outcomes: List<ProbeOutcome>,
        sample: ProbeSampleKind,
        stage: ProbeStage,
        with: ProbeOutcome,
    ): List<ProbeOutcome> = outcomes.map {
        if (it.sampleKind == sample && it.stage == stage) with else it
    }
}
