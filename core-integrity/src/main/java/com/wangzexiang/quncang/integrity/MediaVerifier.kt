package com.wangzexiang.quncang.integrity

import java.io.InputStream
import java.security.MessageDigest

class MediaVerifier(
    private val bufferSize: Int = DEFAULT_BUFFER_SIZE,
) {
    init {
        require(bufferSize > 0) { "bufferSize must be positive" }
    }

    /** Reads incrementally and never loads the media payload into memory. */
    fun verify(
        input: InputStream,
        expectedSize: Long? = null,
        cancellationProbe: () -> Unit = {},
    ): MediaVerification {
        require(expectedSize == null || expectedSize >= 0) { "expectedSize must not be negative" }
        val digest = MessageDigest.getInstance(IntegrityModule.HASH_ALGORITHM)
        val buffer = ByteArray(bufferSize)
        var byteLength = 0L
        while (true) {
            cancellationProbe()
            val count = input.read(buffer)
            if (count < 0) break
            if (count == 0) continue
            digest.update(buffer, 0, count)
            byteLength += count
        }
        return MediaVerification(
            byteLength = byteLength,
            sha256 = digest.digest().joinToString("") { "%02x".format(it) },
            expectedSize = expectedSize,
        )
    }

    fun verify(
        openStream: () -> InputStream,
        expectedSize: Long? = null,
        cancellationProbe: () -> Unit = {},
    ): MediaVerification = openStream().use { verify(it, expectedSize, cancellationProbe) }

    private companion object {
        const val DEFAULT_BUFFER_SIZE = 64 * 1024
    }
}

data class MediaVerification(
    val byteLength: Long,
    val sha256: String,
    val expectedSize: Long?,
    /** Android callers attach decoder/container evidence here; JVM-only hashing leaves it null. */
    val structural: StructuralMediaVerification? = null,
) {
    init {
        require(byteLength >= 0) { "byteLength must not be negative" }
        require(sha256.matches(Regex("[0-9a-f]{64}"))) { "sha256 must be lowercase hexadecimal" }
        require(expectedSize == null || expectedSize >= 0) { "expectedSize must not be negative" }
    }

    val lengthMatches: Boolean? get() = expectedSize?.let { it == byteLength }

    /** A downloaded media file is complete only when both byte and structural checks pass. */
    val isCompleteMedia: Boolean
        get() = lengthMatches == true && structural?.isValid == true
}

enum class ProbeStage { S0_ENVIRONMENT, S1_ORIGINAL_SELECTION, S2_PROTECTED_DOWNLOAD }

enum class ProbeSampleKind {
    VIEWED_ORIGINAL_PHOTO,
    COLD_ORIGINAL_PHOTO,
    PLAYED_SHORT_VIDEO,
    COLD_SHORT_VIDEO,
    LARGE_VIDEO,
    ALBUM,
    CONTINUOUS_MEDIA,
}

enum class ProbeOutcomeStatus { PASSED, FAILED, INCONCLUSIVE }

enum class ProbeFailureReason {
    NONE,
    NETWORK_UNSTABLE,
    INSUFFICIENT_SPACE,
    TIMEOUT,
    UNSUPPORTED_MEDIA,
    NOT_PROTECTED,
    COLD_STATE_UNCONFIRMED,
    PERMISSION_REJECTED,
    THUMBNAIL_ONLY,
    FRAGMENT_ONLY,
    DOWNLOAD_INCOMPLETE,
    LENGTH_MISMATCH,
    MEDIA_PARSE_FAILED,
    OFFLINE_OPEN_FAILED,
    RESTART_UNSTABLE,
    OTHER,
}

/** Contains only capability evidence; Telegram links, paths, IDs and server text are forbidden. */
data class ProbeOutcome(
    val sampleKind: ProbeSampleKind,
    val stage: ProbeStage,
    val status: ProbeOutcomeStatus,
    val failureReason: ProbeFailureReason = ProbeFailureReason.NONE,
    val hasProtectedContent: Boolean? = null,
    val canBeSaved: Boolean? = null,
    val coldStateConfirmed: Boolean? = null,
    val requestAccepted: Boolean? = null,
    val downloadCompleted: Boolean? = null,
    val originalFileSelected: Boolean? = null,
    val mediaParsed: Boolean? = null,
    val offlineOpened: Boolean? = null,
    val restartStable: Boolean? = null,
    val retriesExhausted: Boolean = false,
    val verification: MediaVerification? = null,
)

enum class GateDecision { A_GO, A_PENDING_EXTENSION, B_RETEST, C_NO_GO }

enum class GateReason {
    ALL_REQUIRED_AND_EXTENSION_PASSED,
    REQUIRED_PASSED_EXTENSION_PENDING,
    MISSING_REQUIRED_EVIDENCE,
    S0_BASELINE_FAILED,
    EVIDENCE_INSUFFICIENT,
    CONFIRMED_PROTECTED_HARD_FAILURE,
}

data class GateReport(
    val decision: GateDecision,
    val reason: GateReason,
    val requiredSampleCount: Int,
    val stableExtensionCount: Int,
    val outcomes: List<ProbeOutcome>,
)

object GateDecisionPolicy {
    private val requiredSamples = setOf(
        ProbeSampleKind.VIEWED_ORIGINAL_PHOTO,
        ProbeSampleKind.COLD_ORIGINAL_PHOTO,
        ProbeSampleKind.PLAYED_SHORT_VIDEO,
        ProbeSampleKind.COLD_SHORT_VIDEO,
        ProbeSampleKind.LARGE_VIDEO,
        ProbeSampleKind.ALBUM,
    )
    private val requiredStages = ProbeStage.entries.toSet()
    private val coldSamples = setOf(
        ProbeSampleKind.COLD_ORIGINAL_PHOTO,
        ProbeSampleKind.COLD_SHORT_VIDEO,
    )
    private val environmentalReasons = setOf(
        ProbeFailureReason.NETWORK_UNSTABLE,
        ProbeFailureReason.INSUFFICIENT_SPACE,
        ProbeFailureReason.TIMEOUT,
        ProbeFailureReason.UNSUPPORTED_MEDIA,
        ProbeFailureReason.NOT_PROTECTED,
        ProbeFailureReason.COLD_STATE_UNCONFIRMED,
        ProbeFailureReason.OTHER,
    )
    private val hardFailureReasons = setOf(
        ProbeFailureReason.PERMISSION_REJECTED,
        ProbeFailureReason.THUMBNAIL_ONLY,
        ProbeFailureReason.FRAGMENT_ONLY,
        ProbeFailureReason.DOWNLOAD_INCOMPLETE,
        ProbeFailureReason.LENGTH_MISMATCH,
        ProbeFailureReason.MEDIA_PARSE_FAILED,
        ProbeFailureReason.OFFLINE_OPEN_FAILED,
        ProbeFailureReason.RESTART_UNSTABLE,
    )

    fun evaluate(
        requiredOutcomes: List<ProbeOutcome>,
        extensionOutcomes: List<ProbeOutcome> = emptyList(),
    ): GateReport {
        val allOutcomes = requiredOutcomes + extensionOutcomes
        val indexed = requiredOutcomes.associateBy { it.sampleKind to it.stage }
        if (requiredSamples.any { sample -> requiredStages.any { (sample to it) !in indexed } }) {
            return report(GateDecision.B_RETEST, GateReason.MISSING_REQUIRED_EVIDENCE, allOutcomes)
        }

        val required = requiredSamples.flatMap { sample ->
            requiredStages.map { indexed.getValue(sample to it) }
        }
        if (required.filter { it.stage == ProbeStage.S0_ENVIRONMENT }
                .any { it.status != ProbeOutcomeStatus.PASSED }
        ) {
            return report(GateDecision.B_RETEST, GateReason.S0_BASELINE_FAILED, allOutcomes)
        }

        val s2Required = required.filter { it.stage == ProbeStage.S2_PROTECTED_DOWNLOAD }
        val allS2 = s2Required + extensionOutcomes
        if (allS2.any(::hasInsufficientEvidence) ||
            required.filter { it.stage == ProbeStage.S1_ORIGINAL_SELECTION }
                .any { it.status != ProbeOutcomeStatus.PASSED || it.originalFileSelected != true }
        ) {
            return report(GateDecision.B_RETEST, GateReason.EVIDENCE_INSUFFICIENT, allOutcomes)
        }

        if (allS2.any { hasHardFailure(it) && it.retriesExhausted }) {
            return report(
                GateDecision.C_NO_GO,
                GateReason.CONFIRMED_PROTECTED_HARD_FAILURE,
                allOutcomes,
            )
        }
        if (allS2.any { !isCompletePass(it) }) {
            return report(GateDecision.B_RETEST, GateReason.EVIDENCE_INSUFFICIENT, allOutcomes)
        }

        if (extensionOutcomes.size < REQUIRED_EXTENSION_MEDIA_COUNT) {
            return report(
                GateDecision.A_PENDING_EXTENSION,
                GateReason.REQUIRED_PASSED_EXTENSION_PENDING,
                allOutcomes,
            )
        }
        return report(
            GateDecision.A_GO,
            GateReason.ALL_REQUIRED_AND_EXTENSION_PASSED,
            allOutcomes,
        )
    }

    private fun hasInsufficientEvidence(outcome: ProbeOutcome): Boolean =
        outcome.stage != ProbeStage.S2_PROTECTED_DOWNLOAD ||
            outcome.sampleKind !in requiredSamples + ProbeSampleKind.CONTINUOUS_MEDIA ||
            outcome.hasProtectedContent != true ||
            outcome.verification?.structural == null ||
            outcome.failureReason in environmentalReasons ||
            (outcome.sampleKind in coldSamples && outcome.coldStateConfirmed != true)

    private fun hasHardFailure(outcome: ProbeOutcome): Boolean =
        outcome.failureReason in hardFailureReasons ||
            outcome.requestAccepted == false ||
            outcome.downloadCompleted == false ||
            outcome.originalFileSelected == false ||
            outcome.verification?.lengthMatches == false ||
            outcome.verification?.structural?.isValid == false ||
            outcome.mediaParsed == false ||
            outcome.offlineOpened == false ||
            outcome.restartStable == false

    private fun isCompletePass(outcome: ProbeOutcome): Boolean =
        outcome.status == ProbeOutcomeStatus.PASSED &&
            outcome.requestAccepted == true &&
            outcome.downloadCompleted == true &&
            outcome.originalFileSelected == true &&
            outcome.verification?.isCompleteMedia == true &&
            outcome.mediaParsed == true &&
            outcome.offlineOpened == true &&
            outcome.restartStable == true &&
            !hasHardFailure(outcome)

    private fun report(
        decision: GateDecision,
        reason: GateReason,
        outcomes: List<ProbeOutcome>,
    ): GateReport = GateReport(
        decision = decision,
        reason = reason,
        requiredSampleCount = outcomes.map { it.sampleKind }.filter { it in requiredSamples }.distinct().size,
        stableExtensionCount = outcomes.count {
            it.sampleKind == ProbeSampleKind.CONTINUOUS_MEDIA && isCompletePass(it)
        },
        outcomes = outcomes.toList(),
    )

    const val REQUIRED_EXTENSION_MEDIA_COUNT = 30
}
