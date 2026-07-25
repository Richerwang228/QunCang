package com.wangzexiang.quncang.storage

import com.wangzexiang.quncang.integrity.CopyEvidence
import com.wangzexiang.quncang.integrity.CopyReconciler
import com.wangzexiang.quncang.integrity.HashVerifier
import com.wangzexiang.quncang.integrity.SourceEvidence
import java.io.InputStream
import java.security.MessageDigest

enum class PublishPhase {
    STAGE_CREATED, STAGE_WRITING, STAGE_CLOSED, STAGE_REOPEN_VERIFIED,
    RENAMED, FINAL_CREATED, FINAL_WRITING, FINAL_CLOSED, FINAL_REOPEN_VERIFIED,
}

enum class PublishMode { VERIFIED_RENAME, VERIFIED_FALLBACK_COPY }
enum class ExternalPublishAction { CREATE_STAGE, RENAME_STAGE, CREATE_FINAL, WRITE_FINAL }

enum class PublishFailureCode {
    CAPABILITY_PROBE_FAILED, CREATE_FAILED, OPEN_WRITE_FAILED, COPY_FAILED, REOPEN_FAILED,
    SOURCE_EVIDENCE_INVALID, TARGET_LENGTH_MISMATCH, TARGET_HASH_MISMATCH,
    METADATA_FAILED, RENAME_FAILED, CLEANUP_FAILED, OWNER_REJECTED,
    PERMISSION_DENIED, PROVIDER_UNAVAILABLE,
}

data class PublishCheckpoint(
    val phase: PublishPhase,
    val attemptGeneration: Long,
    val document: SafeDocumentHandle,
    val copyEvidence: CopyEvidence? = null,
    val actualDisplayName: String? = null,
) {
    override fun toString(): String =
        "PublishCheckpoint(phase=$phase, attemptGeneration=$attemptGeneration, document=<redacted>)"
}

sealed interface SafPublishResult {
    data class Published(
        val handle: SafeDocumentHandle,
        val stagingHandle: SafeDocumentHandle?,
        val actualDisplayName: String,
        val copyEvidence: CopyEvidence,
        val mode: PublishMode,
        val renameCapability: CapabilitySupport,
        val attemptGeneration: Long,
    ) : SafPublishResult {
        override fun toString(): String =
            "Published(handles=<redacted>, actualDisplayName=<redacted>, evidence=<redacted>, mode=$mode, renameCapability=$renameCapability, attemptGeneration=$attemptGeneration)"
    }

    data class Failed(
        val code: PublishFailureCode,
        val lastDurablePhase: PublishPhase?,
        val attemptGeneration: Long,
        val recoverableHandles: List<SafeDocumentHandle> = emptyList(),
    ) : SafPublishResult {
        override fun toString(): String =
            "Failed(code=$code, lastDurablePhase=$lastDurablePhase, attemptGeneration=$attemptGeneration, handles=<redacted>)"
    }
}

data class CrashCandidateDiscovery(
    val adopted: SafPublishResult.Published?,
    val cleanup: List<SafeDocumentHandle>,
    val quarantined: List<SafeDocumentHandle> = emptyList(),
)

class SafOutputStore(
    private val gateway: DocumentsContractGateway,
    private val hashVerifier: HashVerifier = HashVerifier(),
    private val copyBufferBytes: Int = DEFAULT_COPY_BUFFER_BYTES,
    private val capabilityProbe: DocumentCapabilityProbe = DocumentCapabilityProbe(gateway),
) {
    init { require(copyBufferBytes > 0) }

    /** Same deterministic name used by every publish/recovery branch; UI adapters may pre-link it. */
    fun expectedFinalDisplayName(displayName: String, candidateToken: String, generation: Long): String {
        require(CANDIDATE_TOKEN.matches(candidateToken) && generation >= 0)
        return finalCandidateName(displayName, candidateToken, generation)
    }

    /** Never writes source bytes under the final name until a staging document has reconciled. */
    suspend fun publish(
        parent: SafeDocumentHandle,
        mimeType: String,
        safeName: SafeOutputName,
        source: SourceEvidence,
        openSource: () -> InputStream,
        attemptGeneration: Long,
        probedCapabilities: DocumentCapabilityProbeResult? = null,
        candidateToken: String = defaultCandidateToken(safeName.displayName, attemptGeneration),
        authorize: suspend (ExternalPublishAction) -> Boolean = { true },
        checkpoint: suspend (PublishCheckpoint) -> Unit = {},
    ): SafPublishResult {
        require(attemptGeneration >= 0)
        val capabilities = probedCapabilities ?: capabilityProbe.probe(parent)
        if (!capabilities.basicOperationsVerified) {
            return SafPublishResult.Failed(PublishFailureCode.CAPABILITY_PROBE_FAILED, null, attemptGeneration)
        }
        require(CANDIDATE_TOKEN.matches(candidateToken))
        if (!authorize(ExternalPublishAction.CREATE_STAGE)) {
            return SafPublishResult.Failed(PublishFailureCode.OWNER_REJECTED, null, attemptGeneration)
        }
        val stageName = stagingName(candidateToken, attemptGeneration)
        val stage = try {
            gateway.createDocument(parent, mimeType, stageName)
        } catch (error: DocumentOperationException) {
            return SafPublishResult.Failed(error.publishCode(PublishFailureCode.CREATE_FAILED), null, attemptGeneration)
        }
        checkpoint(PublishCheckpoint(PublishPhase.STAGE_CREATED, attemptGeneration, stage))
        when (val staged = writeCloseReopen(
            stage, source, openSource, attemptGeneration,
            PublishPhase.STAGE_WRITING, PublishPhase.STAGE_CLOSED, PublishPhase.STAGE_REOPEN_VERIFIED,
            listOf(stage), checkpoint,
        )) {
            is CopyOutcome.Failed -> return staged.failure
            is CopyOutcome.Verified -> Unit
        }
        return finalizeVerifiedStage(
            parent, mimeType, safeName, source, stage, attemptGeneration, candidateToken, capabilities, authorize, checkpoint,
        )
    }

    suspend fun recoverVerifiedStage(
        parent: SafeDocumentHandle,
        mimeType: String,
        safeName: SafeOutputName,
        source: SourceEvidence,
        stage: SafeDocumentHandle,
        attemptGeneration: Long,
        probedCapabilities: DocumentCapabilityProbeResult? = null,
        candidateToken: String = defaultCandidateToken(safeName.displayName, attemptGeneration),
        authorize: suspend (ExternalPublishAction) -> Boolean = { true },
        checkpoint: suspend (PublishCheckpoint) -> Unit = {},
    ): SafPublishResult {
        val capabilities = probedCapabilities ?: capabilityProbe.probe(parent)
        if (!capabilities.basicOperationsVerified) {
            return SafPublishResult.Failed(PublishFailureCode.CAPABILITY_PROBE_FAILED, PublishPhase.STAGE_CLOSED, attemptGeneration, listOf(stage))
        }
        when (val verified = verifyReopened(stage, source, attemptGeneration, PublishPhase.STAGE_CLOSED, listOf(stage))) {
            is CopyOutcome.Failed -> return verified.failure
            is CopyOutcome.Verified -> Unit
        }
        return finalizeVerifiedStage(
            parent, mimeType, safeName, source, stage, attemptGeneration, candidateToken, capabilities, authorize, checkpoint,
        )
    }

    /** Finds only token-matched children and adopts exactly one whose reopened hash matches source evidence. */
    fun discoverVerifiedCrashCandidate(
        parent: SafeDocumentHandle,
        candidateToken: String,
        source: SourceEvidence,
        attemptGeneration: Long,
    ): SafPublishResult? = inspectCrashCandidates(parent, candidateToken, source, attemptGeneration).adopted

    fun inspectCrashCandidates(
        parent: SafeDocumentHandle,
        candidateToken: String,
        source: SourceEvidence,
        attemptGeneration: Long,
    ): CrashCandidateDiscovery {
        require(CANDIDATE_TOKEN.matches(candidateToken))
        val marker = candidateMarker(candidateToken, attemptGeneration)
        // Do not turn provider/enumeration failure into "no candidate": callers would then
        // be allowed to create another final document without reconciling the old one.
        val candidates = gateway.listChildren(parent)
            .asSequence()
            .filter { marker in it.metadata.actualDisplayName && !it.metadata.actualDisplayName.endsWith(".stage.part") }
            .toList()
        val outcomes = candidates.map { child -> child.handle to (recoverRenamedCandidate(child.handle, source, attemptGeneration) as? SafPublishResult.Published) }
        val verified = outcomes.mapNotNull { it.second }
        val adopted = verified.singleOrNull()
        val keep = adopted?.handle
        return CrashCandidateDiscovery(
            adopted,
            verified.map { it.handle }.filter { it != keep },
            outcomes.filter { it.second == null }.map { it.first },
        )
    }

    fun tokenCandidateHandles(parent: SafeDocumentHandle, candidateToken: String, generation: Long): List<SafeDocumentHandle> {
        require(CANDIDATE_TOKEN.matches(candidateToken))
        val marker = candidateMarker(candidateToken, generation)
        // Recovery callers must distinguish an empty directory from a provider/enumeration
        // failure. Swallowing the latter could falsely mark a PRECREATE intent complete.
        return gateway.listChildren(parent).filter { marker in it.metadata.actualDisplayName }.map { it.handle }
    }

    fun verifiedTokenCandidateHandles(
        parent: SafeDocumentHandle,
        candidateToken: String,
        generation: Long,
        source: SourceEvidence,
    ): Pair<List<SafeDocumentHandle>, List<SafeDocumentHandle>> {
        val all = tokenCandidateHandles(parent, candidateToken, generation)
        val verified = all.filter { recoverRenamedCandidate(it, source, generation) is SafPublishResult.Published }
        return verified to all.filterNot { it in verified }
    }

    fun recoverRenamedCandidate(
        document: SafeDocumentHandle,
        source: SourceEvidence,
        attemptGeneration: Long,
    ): SafPublishResult {
        val copy = when (val reopened = verifyReopened(document, source, attemptGeneration, PublishPhase.RENAMED, listOf(document))) {
            is CopyOutcome.Failed -> return reopened.failure
            is CopyOutcome.Verified -> reopened.evidence
        }
        val metadata = when (val queried = metadata(document, attemptGeneration, PublishPhase.RENAMED, listOf(document))) {
            is MetadataOutcome.Failed -> return queried.failure
            is MetadataOutcome.Read -> queried.metadata
        }
        return SafPublishResult.Published(
            document, null, metadata.actualDisplayName, copy,
            PublishMode.VERIFIED_RENAME, CapabilitySupport.SUPPORTED, attemptGeneration,
        )
    }

    private suspend fun finalizeVerifiedStage(
        parent: SafeDocumentHandle,
        mimeType: String,
        safeName: SafeOutputName,
        source: SourceEvidence,
        stage: SafeDocumentHandle,
        attemptGeneration: Long,
        candidateToken: String,
        capabilities: DocumentCapabilityProbeResult,
        authorize: suspend (ExternalPublishAction) -> Boolean,
        checkpoint: suspend (PublishCheckpoint) -> Unit,
    ): SafPublishResult {
        if (capabilities.rename == CapabilitySupport.SUPPORTED) {
            if (!authorize(ExternalPublishAction.RENAME_STAGE)) {
                return SafPublishResult.Failed(PublishFailureCode.OWNER_REJECTED, PublishPhase.STAGE_REOPEN_VERIFIED, attemptGeneration, listOf(stage))
            }
            val renamed = try {
                gateway.rename(stage, finalCandidateName(safeName.displayName, candidateToken, attemptGeneration))
            } catch (error: DocumentOperationException) {
                return SafPublishResult.Failed(error.publishCode(PublishFailureCode.RENAME_FAILED), PublishPhase.STAGE_REOPEN_VERIFIED, attemptGeneration, listOf(stage))
            }
            checkpoint(PublishCheckpoint(PublishPhase.RENAMED, attemptGeneration, renamed))
            val finalCopy = when (val reopened = verifyReopened(renamed, source, attemptGeneration, PublishPhase.RENAMED, listOf(renamed))) {
                is CopyOutcome.Failed -> return reopened.failure
                is CopyOutcome.Verified -> reopened.evidence
            }
            val metadata = when (val queried = metadata(renamed, attemptGeneration, PublishPhase.RENAMED, listOf(renamed))) {
                is MetadataOutcome.Failed -> return queried.failure
                is MetadataOutcome.Read -> queried.metadata
            }
            checkpoint(PublishCheckpoint(PublishPhase.FINAL_REOPEN_VERIFIED, attemptGeneration, renamed, finalCopy, metadata.actualDisplayName))
            return SafPublishResult.Published(
                renamed, null, metadata.actualDisplayName, finalCopy,
                PublishMode.VERIFIED_RENAME, CapabilitySupport.SUPPORTED, attemptGeneration,
            )
        }

        if (!authorize(ExternalPublishAction.CREATE_FINAL)) {
            return SafPublishResult.Failed(PublishFailureCode.OWNER_REJECTED, PublishPhase.STAGE_REOPEN_VERIFIED, attemptGeneration, listOf(stage))
        }
        val finalDocument = try {
            gateway.createDocument(parent, mimeType, finalCandidateName(safeName.displayName, candidateToken, attemptGeneration))
        } catch (error: DocumentOperationException) {
            return SafPublishResult.Failed(error.publishCode(PublishFailureCode.CREATE_FAILED), PublishPhase.STAGE_REOPEN_VERIFIED, attemptGeneration, listOf(stage))
        }
        checkpoint(PublishCheckpoint(PublishPhase.FINAL_CREATED, attemptGeneration, finalDocument))
        if (!authorize(ExternalPublishAction.WRITE_FINAL)) {
            return SafPublishResult.Failed(PublishFailureCode.OWNER_REJECTED, PublishPhase.FINAL_CREATED, attemptGeneration, listOf(stage, finalDocument))
        }
        val finalCopy = when (val copied = writeCloseReopen(
            finalDocument, source, { gateway.openForRead(stage) }, attemptGeneration,
            PublishPhase.FINAL_WRITING, PublishPhase.FINAL_CLOSED, null,
            listOf(stage, finalDocument), checkpoint,
        )) {
            is CopyOutcome.Failed -> return copied.failure
            is CopyOutcome.Verified -> copied.evidence
        }
        val metadata = when (val queried = metadata(finalDocument, attemptGeneration, PublishPhase.FINAL_REOPEN_VERIFIED, listOf(stage, finalDocument))) {
            is MetadataOutcome.Failed -> return queried.failure
            is MetadataOutcome.Read -> queried.metadata
        }
        checkpoint(PublishCheckpoint(PublishPhase.FINAL_REOPEN_VERIFIED, attemptGeneration, finalDocument, finalCopy, metadata.actualDisplayName))
        return SafPublishResult.Published(
            finalDocument, stage, metadata.actualDisplayName, finalCopy,
            PublishMode.VERIFIED_FALLBACK_COPY, capabilities.rename, attemptGeneration,
        )
    }

    private suspend fun writeCloseReopen(
        document: SafeDocumentHandle,
        source: SourceEvidence,
        openSource: () -> InputStream,
        generation: Long,
        writing: PublishPhase,
        closed: PublishPhase,
        verified: PublishPhase?,
        handles: List<SafeDocumentHandle>,
        checkpoint: suspend (PublishCheckpoint) -> Unit,
    ): CopyOutcome {
        try {
            gateway.openForWrite(document).use { output ->
                checkpoint(PublishCheckpoint(writing, generation, document))
                openSource().use { it.copyTo(output, copyBufferBytes) }
                output.flush()
            }
        } catch (error: DocumentOperationException) {
            return CopyOutcome.Failed(SafPublishResult.Failed(error.publishCode(PublishFailureCode.OPEN_WRITE_FAILED), writing, generation, handles))
        } catch (_: Exception) {
            return CopyOutcome.Failed(SafPublishResult.Failed(PublishFailureCode.COPY_FAILED, writing, generation, handles))
        }
        checkpoint(PublishCheckpoint(closed, generation, document))
        val evidence = when (val reopened = verifyReopened(document, source, generation, closed, handles)) {
            is CopyOutcome.Failed -> return reopened
            is CopyOutcome.Verified -> reopened.evidence
        }
        if (verified != null) checkpoint(PublishCheckpoint(verified, generation, document))
        return CopyOutcome.Verified(evidence)
    }

    private fun verifyReopened(
        document: SafeDocumentHandle,
        source: SourceEvidence,
        generation: Long,
        phase: PublishPhase,
        handles: List<SafeDocumentHandle>,
    ): CopyOutcome {
        val copy = try { hashVerifier.reopenedTarget { gateway.openForRead(document) } } catch (error: Exception) {
            val code = (error as? DocumentOperationException)?.publishCode(PublishFailureCode.REOPEN_FAILED)
                ?: PublishFailureCode.REOPEN_FAILED
            return CopyOutcome.Failed(SafPublishResult.Failed(code, phase, generation, handles))
        }
        val result = CopyReconciler.reconcile(source, copy)
        if (!result.isVerifiedCopy) {
            val code = when (result.failure) {
                com.wangzexiang.quncang.integrity.CopyReconciliationFailure.SOURCE_LENGTH_UNCONFIRMED,
                com.wangzexiang.quncang.integrity.CopyReconciliationFailure.SOURCE_LENGTH_MISMATCH -> PublishFailureCode.SOURCE_EVIDENCE_INVALID
                com.wangzexiang.quncang.integrity.CopyReconciliationFailure.COPY_LENGTH_MISMATCH -> PublishFailureCode.TARGET_LENGTH_MISMATCH
                com.wangzexiang.quncang.integrity.CopyReconciliationFailure.COPY_HASH_MISMATCH -> PublishFailureCode.TARGET_HASH_MISMATCH
                null -> error("unreachable")
            }
            return CopyOutcome.Failed(SafPublishResult.Failed(code, phase, generation, handles))
        }
        return CopyOutcome.Verified(copy)
    }

    private fun metadata(
        document: SafeDocumentHandle,
        generation: Long,
        phase: PublishPhase,
        handles: List<SafeDocumentHandle>,
    ): MetadataOutcome = try { MetadataOutcome.Read(gateway.metadata(document)) } catch (error: DocumentOperationException) {
        MetadataOutcome.Failed(SafPublishResult.Failed(error.publishCode(PublishFailureCode.METADATA_FAILED), phase, generation, handles))
    }

    private fun DocumentOperationException.publishCode(fallback: PublishFailureCode): PublishFailureCode = when (code) {
        DocumentFailureCode.PERMISSION_DENIED -> PublishFailureCode.PERMISSION_DENIED
        DocumentFailureCode.PROVIDER_UNAVAILABLE -> PublishFailureCode.PROVIDER_UNAVAILABLE
        else -> fallback
    }

    private fun stagingName(token: String, generation: Long) =
        ".telegram-archiver-${candidateMarker(token, generation)}.stage.part"

    private fun finalCandidateName(displayName: String, token: String, generation: Long): String {
        val marker = ".${candidateMarker(token, generation)}"
        val dot = displayName.lastIndexOf('.')
        return if (dot > 0) displayName.substring(0, dot) + marker + displayName.substring(dot)
        else displayName + marker
    }

    private fun candidateMarker(token: String, generation: Long) = "ta-$token-g$generation"

    private sealed interface CopyOutcome {
        data class Verified(val evidence: CopyEvidence) : CopyOutcome
        data class Failed(val failure: SafPublishResult.Failed) : CopyOutcome
    }

    private sealed interface MetadataOutcome {
        data class Read(val metadata: DocumentMetadata) : MetadataOutcome
        data class Failed(val failure: SafPublishResult.Failed) : MetadataOutcome
    }

    private companion object {
        const val DEFAULT_COPY_BUFFER_BYTES = 64 * 1024
        val CANDIDATE_TOKEN = Regex("[a-f0-9]{16,64}")
        fun defaultCandidateToken(name: String, generation: Long): String = MessageDigest.getInstance("SHA-256")
            .digest("$name:$generation".toByteArray()).take(12).joinToString("") { "%02x".format(it) }
    }
}
