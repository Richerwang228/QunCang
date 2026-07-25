package com.wangzexiang.quncang.jobs

import com.wangzexiang.quncang.integrity.HashEvidence
import com.wangzexiang.quncang.integrity.HashEvidenceOrigin
import com.wangzexiang.quncang.integrity.CopyEvidence
import com.wangzexiang.quncang.integrity.HashVerifier
import com.wangzexiang.quncang.integrity.SourceEvidence
import com.wangzexiang.quncang.jobs.model.OutputArtifactFailure
import com.wangzexiang.quncang.jobs.model.OutputArtifactKind
import com.wangzexiang.quncang.jobs.model.OutputArtifactPhase
import com.wangzexiang.quncang.storage.CapabilitySupport
import com.wangzexiang.quncang.storage.DocumentsContractGateway
import com.wangzexiang.quncang.storage.OutputNamePolicy
import com.wangzexiang.quncang.storage.PublishFailureCode
import com.wangzexiang.quncang.storage.PublishPhase
import com.wangzexiang.quncang.storage.PublishMode
import com.wangzexiang.quncang.storage.SafeDocumentHandle
import com.wangzexiang.quncang.storage.SafOutputStore
import com.wangzexiang.quncang.storage.SafPublishResult
import java.io.InputStream
import java.security.MessageDigest

data class OutputCommitRequest(
    val jobId: String,
    val artifactKey: String,
    val generation: Long,
    val kind: OutputArtifactKind,
    val parent: SafeDocumentHandle,
    val mimeType: String,
    val requestedDisplayName: String,
    val stableNameIdentity: String,
    val expectedBytes: Long,
    val openSource: () -> InputStream,
    val ownerRunToken: String,
    val now: () -> Long,
) {
    override fun toString(): String =
        "OutputCommitRequest(identity=<redacted>, parent=<redacted>, names=<redacted>, expectedBytes=$expectedBytes, generation=$generation)"
}

enum class OutputCommitFailure { SOURCE_INVALID, STALE_OWNER, STORAGE, JOURNAL, CLEANUP_PENDING }

sealed interface OutputCommitResult {
    data class Committed(val artifactKey: String, val generation: Long, val cleanupComplete: Boolean) : OutputCommitResult {
        override fun toString(): String =
            "Committed(artifactKey=<redacted>, generation=$generation, cleanupComplete=$cleanupComplete)"
    }
    data class Failed(val failure: OutputCommitFailure, val storageCode: PublishFailureCode? = null) : OutputCommitResult
}

data class PendingCleanupDrainResult(
    val complete: Boolean,
    val completedCount: Int,
    val pendingCount: Int,
    val quarantinedCount: Int,
)

/** Production bridge: source verification, owner-scoped journal, SAF publish and crash recovery. */
class OutputCommitCoordinator(
    private val journal: OutputArtifactJournal,
    private val storage: SafOutputStore,
    private val gateway: DocumentsContractGateway,
    private val hashVerifier: HashVerifier = HashVerifier(),
    private val namePolicy: OutputNamePolicy = OutputNamePolicy(),
) {
    /**
     * Predicts the exact deterministic provider request used by commit(). Callers must still
     * compare provider-returned metadata and fail closed if the provider mutates this name.
     */
    fun expectedFinalDisplayName(
        jobId: String,
        artifactKey: String,
        generation: Long,
        requestedDisplayName: String,
        stableNameIdentity: String,
    ): String {
        val safeName = namePolicy.choose(requestedDisplayName, stableNameIdentity)
        val token = candidateToken(jobId, artifactKey, generation)
        return storage.expectedFinalDisplayName(safeName.displayName, token, generation)
    }
    suspend fun commit(request: OutputCommitRequest): OutputCommitResult {
        val source = try { hashVerifier.source(request.openSource, request.expectedBytes) } catch (_: Exception) {
            return OutputCommitResult.Failed(OutputCommitFailure.SOURCE_INVALID)
        }
        if (source.declaredLengthMatches != true) return OutputCommitResult.Failed(OutputCommitFailure.SOURCE_INVALID)
        val safeName = try { namePolicy.choose(request.requestedDisplayName, request.stableNameIdentity) } catch (_: IllegalArgumentException) {
            return OutputCommitResult.Failed(OutputCommitFailure.SOURCE_INVALID)
        }
        val candidateToken = candidateToken(request)
        try {
            val drain = drainPendingCleanup(request.jobId, request.ownerRunToken, request.now)
            if (!drain.complete) return OutputCommitResult.Failed(OutputCommitFailure.CLEANUP_PENDING)
        } catch (_: ConcurrentJobMutationException) {
            return OutputCommitResult.Failed(OutputCommitFailure.STALE_OWNER)
        }
        val precreate = try {
            journal.recordPrecreateIntent(
                request.jobId, request.artifactKey, request.generation, candidateToken,
                request.parent.encodeForEncryptedPersistence(), source, request.ownerRunToken, request.now(),
            )
        } catch (_: ConcurrentJobMutationException) {
            return OutputCommitResult.Failed(OutputCommitFailure.STALE_OWNER)
        }
        var journalCreated = false
        var finalRenameCapability = CapabilitySupport.UNKNOWN
        val published = try {
            storage.publish(
                request.parent, request.mimeType, safeName, source, request.openSource, request.generation,
                candidateToken = candidateToken,
                authorize = { action ->
                    if (action == com.wangzexiang.quncang.storage.ExternalPublishAction.CREATE_STAGE) {
                        journal.assertJobOwned(request.jobId, request.ownerRunToken, request.now())
                    } else journal.assertOwned(request.jobId, request.artifactKey, request.generation, request.ownerRunToken, request.now())
                },
            ) { checkpoint ->
                when (checkpoint.phase) {
                    PublishPhase.STAGE_CREATED -> {
                        journal.attachPrecreate(
                            precreate, checkpoint.document.encodeForEncryptedPersistence(),
                            request.ownerRunToken, request.now(),
                        )
                        journal.recordCreated(
                            request.jobId, request.artifactKey, request.generation, request.kind,
                            safeName.displayName, checkpoint.document.encodeForEncryptedPersistence(),
                            source, request.ownerRunToken, request.now(),
                        )
                        journalCreated = true
                        journal.completeCleanup(precreate.intentId, request.ownerRunToken, request.now())
                    }
                    PublishPhase.STAGE_WRITING -> journal.transition(
                        request.jobId, request.artifactKey, request.generation,
                        OutputArtifactPhase.CREATED, OutputArtifactPhase.WRITING,
                        request.ownerRunToken, request.now(),
                    )
                    PublishPhase.STAGE_CLOSED -> journal.transition(
                        request.jobId, request.artifactKey, request.generation,
                        OutputArtifactPhase.WRITING, OutputArtifactPhase.CLOSED,
                        request.ownerRunToken, request.now(),
                    )
                    PublishPhase.RENAMED -> {
                        finalRenameCapability = CapabilitySupport.SUPPORTED
                        journal.recordFinalCandidate(
                            request.jobId, request.artifactKey, request.generation,
                            checkpoint.document.encodeForEncryptedPersistence(), OutputArtifactPhase.RENAMED,
                            request.ownerRunToken, request.now(),
                        )
                    }
                    PublishPhase.FINAL_CREATED -> {
                        finalRenameCapability = CapabilitySupport.UNSUPPORTED
                        journal.recordFinalCandidate(
                            request.jobId, request.artifactKey, request.generation,
                            checkpoint.document.encodeForEncryptedPersistence(), OutputArtifactPhase.FINAL_CREATED,
                            request.ownerRunToken, request.now(),
                        )
                    }
                    PublishPhase.FINAL_CLOSED -> journal.transition(
                        request.jobId, request.artifactKey, request.generation,
                        OutputArtifactPhase.FINAL_CREATED, OutputArtifactPhase.FINAL_CLOSED,
                        request.ownerRunToken, request.now(),
                    )
                    PublishPhase.FINAL_REOPEN_VERIFIED -> journal.recordReopenedEvidence(
                        request.jobId, request.artifactKey, request.generation,
                        requireNotNull(checkpoint.copyEvidence), checkpoint.document.encodeForEncryptedPersistence(),
                        requireNotNull(checkpoint.actualDisplayName), finalRenameCapability,
                        request.ownerRunToken, request.now(),
                    )
                    else -> Unit
                }
            }
        } catch (_: ConcurrentJobMutationException) {
            // The stale worker must never delete. The deterministic token lets the next owner
            // discover and durably journal this candidate before cleanup.
            return OutputCommitResult.Failed(OutputCommitFailure.STALE_OWNER)
        } catch (_: Exception) {
            return OutputCommitResult.Failed(OutputCommitFailure.JOURNAL)
        }
        if (published is SafPublishResult.Failed) {
            if (published.code == PublishFailureCode.OWNER_REJECTED) {
                return OutputCommitResult.Failed(OutputCommitFailure.STALE_OWNER)
            }
            if (journalCreated) runCatching {
                journal.fail(
                    request.jobId, request.artifactKey, request.generation,
                    published.code.toArtifactFailure(), request.ownerRunToken, request.now(),
                )
            }
            for (handle in published.recoverableHandles) {
                val cleaned = try { cleanupWithIntent(request, handle, candidateToken, "FAILED_PUBLISH") }
                catch (_: ConcurrentJobMutationException) {
                    return OutputCommitResult.Failed(OutputCommitFailure.STALE_OWNER)
                }
                if (!cleaned) return OutputCommitResult.Failed(OutputCommitFailure.CLEANUP_PENDING, published.code)
            }
            return OutputCommitResult.Failed(OutputCommitFailure.STORAGE, published.code)
        }
        published as SafPublishResult.Published
        return finalizePublished(request, published)
    }

    suspend fun recoverClosed(request: OutputCommitRequest): OutputCommitResult {
        val drain = try { drainPendingCleanup(request.jobId, request.ownerRunToken, request.now) }
        catch (_: ConcurrentJobMutationException) { return OutputCommitResult.Failed(OutputCommitFailure.STALE_OWNER) }
        if (!drain.complete) return OutputCommitResult.Failed(OutputCommitFailure.CLEANUP_PENDING)
        val artifact = journal.latest(request.jobId, request.artifactKey)
            ?: return OutputCommitResult.Failed(OutputCommitFailure.JOURNAL)
        if (artifact.attemptGeneration != request.generation || !journal.assertOwned(
                request.jobId, request.artifactKey, request.generation, request.ownerRunToken, request.now(),
            )
        ) {
            return OutputCommitResult.Failed(OutputCommitFailure.STALE_OWNER)
        }
        val source = SourceEvidence(
            HashEvidence(HashEvidenceOrigin.SOURCE_VERIFIED, artifact.sourceBytes, artifact.sourceSha256),
            artifact.sourceBytes, true,
        )
        val stage = SafeDocumentHandle.transient(journal.decryptStagingDocumentUri(artifact))
        val safeName = namePolicy.choose(journal.decryptRequestedDisplayName(artifact), request.stableNameIdentity)
        val candidateToken = candidateToken(request)
        when (artifact.phase) {
            OutputArtifactPhase.CREATED, OutputArtifactPhase.WRITING -> {
                val cleaned = cleanupWithIntent(request, stage, candidateToken, "INCOMPLETE_STAGE")
                if (cleaned) journal.fail(
                    request.jobId, request.artifactKey, request.generation,
                    OutputArtifactFailure.UNKNOWN, request.ownerRunToken, request.now(),
                )
                return OutputCommitResult.Failed(
                    if (cleaned) OutputCommitFailure.STORAGE else OutputCommitFailure.CLEANUP_PENDING,
                )
            }
            OutputArtifactPhase.REOPEN_VERIFIED -> return finalizePublished(
                request, artifact.toPublished(stage),
            )
            OutputArtifactPhase.PUBLISHED_CLEANUP_PENDING -> {
                val published = artifact.toPublished(stage)
                val cleaned = published.stagingHandle?.let {
                    cleanupWithIntent(request, it, candidateToken, "PUBLISHED_STAGE")
                } ?: true
                if (cleaned) journal.transition(
                    request.jobId, request.artifactKey, request.generation,
                    OutputArtifactPhase.PUBLISHED_CLEANUP_PENDING, OutputArtifactPhase.PUBLISHED,
                    request.ownerRunToken, request.now(),
                )
                return if (cleaned) OutputCommitResult.Committed(request.artifactKey, request.generation, true)
                else OutputCommitResult.Failed(OutputCommitFailure.CLEANUP_PENDING)
            }
            OutputArtifactPhase.RENAMED -> {
                val finalHandle = SafeDocumentHandle.transient(journal.decryptDocumentUri(artifact)!!)
                val result = storage.recoverRenamedCandidate(finalHandle, source, request.generation)
                if (result !is SafPublishResult.Published) return OutputCommitResult.Failed(
                    OutputCommitFailure.STORAGE, (result as SafPublishResult.Failed).code,
                )
                journal.recordReopenedEvidence(
                    request.jobId, request.artifactKey, request.generation, result.copyEvidence,
                    result.handle.encodeForEncryptedPersistence(), result.actualDisplayName,
                    CapabilitySupport.SUPPORTED, request.ownerRunToken, request.now(),
                )
                return finalizePublished(request, result)
            }
            OutputArtifactPhase.FINAL_CREATED, OutputArtifactPhase.FINAL_CLOSED -> {
                val finalUri = journal.decryptDocumentUri(artifact)
                    ?: return OutputCommitResult.Failed(OutputCommitFailure.JOURNAL)
                if (!cleanupWithIntent(
                        request, SafeDocumentHandle.transient(finalUri), candidateToken, "RESET_UNVERIFIED_FINAL",
                    )
                ) return OutputCommitResult.Failed(OutputCommitFailure.CLEANUP_PENDING)
                journal.resetFinalCandidate(
                    request.jobId, request.artifactKey, request.generation,
                    request.ownerRunToken, request.now(),
                )
            }
            OutputArtifactPhase.CLOSED -> Unit
            else -> return OutputCommitResult.Failed(OutputCommitFailure.JOURNAL)
        }

        val discovery = try {
            storage.inspectCrashCandidates(request.parent, candidateToken, source, request.generation)
        } catch (_: Exception) {
            return OutputCommitResult.Failed(OutputCommitFailure.STORAGE)
        }
        for (handle in discovery.cleanup) {
            if (!cleanupWithIntent(request, handle, candidateToken, "TOKEN_CANDIDATE_HASH_VERIFIED")) {
                return OutputCommitResult.Failed(OutputCommitFailure.CLEANUP_PENDING)
            }
        }
        if (discovery.quarantined.isNotEmpty()) {
            discovery.quarantined.forEach { recordQuarantine(request, it, candidateToken) }
            return OutputCommitResult.Failed(OutputCommitFailure.CLEANUP_PENDING)
        }
        val discovered = discovery.adopted
        if (discovered != null) {
            journal.recordFinalCandidate(
                request.jobId, request.artifactKey, request.generation,
                discovered.handle.encodeForEncryptedPersistence(), OutputArtifactPhase.RENAMED,
                request.ownerRunToken, request.now(),
            )
            journal.recordReopenedEvidence(
                request.jobId, request.artifactKey, request.generation, discovered.copyEvidence,
                discovered.handle.encodeForEncryptedPersistence(), discovered.actualDisplayName,
                CapabilitySupport.SUPPORTED, request.ownerRunToken, request.now(),
            )
            val stageStillExists = runCatching { gateway.metadata(stage); true }.getOrDefault(false)
            return finalizePublished(request, discovered.copy(stagingHandle = stage.takeIf { stageStillExists }))
        }

        var renameCapability = CapabilitySupport.UNKNOWN
        val result = try {
            storage.recoverVerifiedStage(
                request.parent, request.mimeType, safeName, source, stage, request.generation,
                candidateToken = candidateToken,
                authorize = { journal.assertOwned(request.jobId, request.artifactKey, request.generation, request.ownerRunToken, request.now()) },
            ) { checkpoint ->
                when (checkpoint.phase) {
                    PublishPhase.RENAMED -> {
                        renameCapability = CapabilitySupport.SUPPORTED
                        journal.recordFinalCandidate(
                            request.jobId, request.artifactKey, request.generation,
                            checkpoint.document.encodeForEncryptedPersistence(), OutputArtifactPhase.RENAMED,
                            request.ownerRunToken, request.now(),
                        )
                    }
                    PublishPhase.FINAL_CREATED -> {
                        renameCapability = CapabilitySupport.UNSUPPORTED
                        journal.recordFinalCandidate(
                            request.jobId, request.artifactKey, request.generation,
                            checkpoint.document.encodeForEncryptedPersistence(), OutputArtifactPhase.FINAL_CREATED,
                            request.ownerRunToken, request.now(),
                        )
                    }
                    PublishPhase.FINAL_CLOSED -> journal.transition(
                        request.jobId, request.artifactKey, request.generation,
                        OutputArtifactPhase.FINAL_CREATED, OutputArtifactPhase.FINAL_CLOSED,
                        request.ownerRunToken, request.now(),
                    )
                    PublishPhase.FINAL_REOPEN_VERIFIED -> journal.recordReopenedEvidence(
                        request.jobId, request.artifactKey, request.generation,
                        requireNotNull(checkpoint.copyEvidence), checkpoint.document.encodeForEncryptedPersistence(),
                        requireNotNull(checkpoint.actualDisplayName), renameCapability,
                        request.ownerRunToken, request.now(),
                    )
                    else -> Unit
                }
            }
        } catch (_: ConcurrentJobMutationException) {
            return OutputCommitResult.Failed(OutputCommitFailure.STALE_OWNER)
        }
        if (result !is SafPublishResult.Published) return OutputCommitResult.Failed(
            OutputCommitFailure.STORAGE, (result as SafPublishResult.Failed).code,
        )
        return finalizePublished(request, result)
    }

    private fun com.wangzexiang.quncang.jobs.db.entity.OutputArtifactEntity.toPublished(
        stage: SafeDocumentHandle,
    ): SafPublishResult.Published {
        val final = SafeDocumentHandle.transient(requireNotNull(journal.decryptDocumentUri(this)))
        val evidence = CopyEvidence(HashEvidence(HashEvidenceOrigin.TARGET_REOPENED, requireNotNull(targetBytes), requireNotNull(targetSha256)))
        val renamed = renameCapability == CapabilitySupport.SUPPORTED
        return SafPublishResult.Published(
            final, if (renamed) null else stage, requireNotNull(journal.decryptActualDisplayName(this)), evidence,
            if (renamed) PublishMode.VERIFIED_RENAME else PublishMode.VERIFIED_FALLBACK_COPY,
            renameCapability, attemptGeneration,
        )
    }

    private suspend fun finalizePublished(
        request: OutputCommitRequest,
        published: SafPublishResult.Published,
    ): OutputCommitResult = try {
        journal.transition(
            request.jobId, request.artifactKey, request.generation,
            OutputArtifactPhase.REOPEN_VERIFIED, OutputArtifactPhase.PUBLISHED_CLEANUP_PENDING,
            request.ownerRunToken, request.now(),
        )
        val cleaned = published.stagingHandle?.let {
            cleanupWithIntent(request, it, candidateToken(request), "PUBLISHED_STAGE")
        } ?: true
        if (cleaned) journal.transition(
            request.jobId, request.artifactKey, request.generation,
            OutputArtifactPhase.PUBLISHED_CLEANUP_PENDING, OutputArtifactPhase.PUBLISHED,
            request.ownerRunToken, request.now(),
        )
        if (cleaned) OutputCommitResult.Committed(request.artifactKey, request.generation, true)
        else OutputCommitResult.Failed(OutputCommitFailure.CLEANUP_PENDING)
    } catch (_: ConcurrentJobMutationException) {
        OutputCommitResult.Failed(OutputCommitFailure.STALE_OWNER)
    } catch (_: Exception) {
        OutputCommitResult.Failed(OutputCommitFailure.JOURNAL)
    }

    private suspend fun cleanupWithIntent(
        request: OutputCommitRequest,
        handle: SafeDocumentHandle,
        token: String,
        reason: String,
    ): Boolean {
        val intent = journal.recordCleanupIntent(
            request.jobId, request.artifactKey, request.generation, token,
            request.parent.encodeForEncryptedPersistence(), handle.encodeForEncryptedPersistence(),
            reason, request.ownerRunToken, request.now(),
        )
        if (intent.state == "DONE") return true
        if (!journal.assertJobOwned(request.jobId, request.ownerRunToken, request.now())) {
            throw ConcurrentJobMutationException()
        }
        val deleted = try { gateway.delete(handle) } catch (_: Exception) { false }
        if (!deleted) return false
        journal.completeCleanup(intent.intentId, request.ownerRunToken, request.now())
        return true
    }

    /**
     * Account-scoped (the journal is account-bound), job-wide cleanup sweeper. A current
     * owner lease is the recovery authority; artifact generation is deliberately not used
     * as authority because intents from an older generation must also be drained.
     */
    suspend fun drainPendingCleanup(
        jobId: String,
        ownerRunToken: String,
        now: () -> Long,
    ): PendingCleanupDrainResult {
        var completed = 0
        var pending = 0
        var quarantined = 0
        for (intent in journal.pendingCleanup(jobId)) {
            if (!journal.assertJobOwned(jobId, ownerRunToken, now())) throw ConcurrentJobMutationException()
            if (intent.reason == "UNVERIFIED_ENUMERATED") {
                pending++
                quarantined++
                continue
            }
            val attached = intent.encryptedDocumentUri?.let {
                SafeDocumentHandle.transient(journal.decryptCleanupUri(intent))
            }
            if (attached != null) {
                if (!journal.assertJobOwned(jobId, ownerRunToken, now())) throw ConcurrentJobMutationException()
                val deleted = try { gateway.delete(attached) } catch (_: Exception) { false }
                if (!deleted) {
                    pending++
                    continue
                }
                journal.completeCleanup(intent.intentId, ownerRunToken, now())
                completed++
                continue
            }
            if (intent.reason != "PRECREATE") {
                pending++
                continue
            }

            // v5 markers lack evidence. They are intentionally non-automatable and block
            // publishing until an explicit/manual recovery path resolves them.
            val source = journal.cleanupSourceEvidence(intent)
            if (source == null) {
                pending++
                continue
            }
            val parent = SafeDocumentHandle.transient(journal.decryptCleanupParentUri(intent))
            val candidates = try {
                storage.verifiedTokenCandidateHandles(
                    parent, intent.candidateToken, intent.attemptGeneration, source,
                )
            } catch (_: Exception) {
                pending++
                continue
            }
            val verified = candidates.first
            val unverified = candidates.second
            if (verified.isEmpty() && unverified.isEmpty()) {
                journal.completeCleanup(intent.intentId, ownerRunToken, now())
                completed++
                continue
            }
            if (verified.size == 1 && unverified.isEmpty()) {
                val only = verified.single()
                journal.attachPrecreate(intent, only.encodeForEncryptedPersistence(), ownerRunToken, now())
                if (!journal.assertJobOwned(jobId, ownerRunToken, now())) throw ConcurrentJobMutationException()
                val deleted = try { gateway.delete(only) } catch (_: Exception) { false }
                if (!deleted) {
                    pending++
                    continue
                }
                journal.completeCleanup(intent.intentId, ownerRunToken, now())
                completed++
                continue
            }

            // Zero guessing: a mismatching or ambiguous set is quarantined, never deleted.
            for (candidate in verified + unverified) {
                journal.recordCleanupIntent(
                    intent.jobId, intent.artifactKey, intent.attemptGeneration, intent.candidateToken,
                    journal.decryptCleanupParentUri(intent), candidate.encodeForEncryptedPersistence(),
                    "UNVERIFIED_ENUMERATED", ownerRunToken, now(),
                )
                quarantined++
            }
            pending++
        }
        return PendingCleanupDrainResult(pending == 0, completed, pending, quarantined)
    }

    private suspend fun recordQuarantine(request: OutputCommitRequest, handle: SafeDocumentHandle, token: String) {
        runCatching {
            journal.recordCleanupIntent(
                request.jobId, request.artifactKey, request.generation, token,
                request.parent.encodeForEncryptedPersistence(), handle.encodeForEncryptedPersistence(),
                "UNVERIFIED_ENUMERATED", request.ownerRunToken, request.now(),
            )
        }
    }

    private fun PublishFailureCode.toArtifactFailure(): OutputArtifactFailure = when (this) {
        PublishFailureCode.CREATE_FAILED -> OutputArtifactFailure.CREATE_FAILED
        PublishFailureCode.OPEN_WRITE_FAILED, PublishFailureCode.COPY_FAILED -> OutputArtifactFailure.WRITE_FAILED
        PublishFailureCode.REOPEN_FAILED -> OutputArtifactFailure.REOPEN_FAILED
        PublishFailureCode.SOURCE_EVIDENCE_INVALID -> OutputArtifactFailure.SOURCE_EVIDENCE_INVALID
        PublishFailureCode.TARGET_LENGTH_MISMATCH -> OutputArtifactFailure.TARGET_LENGTH_MISMATCH
        PublishFailureCode.TARGET_HASH_MISMATCH -> OutputArtifactFailure.TARGET_HASH_MISMATCH
        PublishFailureCode.METADATA_FAILED -> OutputArtifactFailure.METADATA_FAILED
        else -> OutputArtifactFailure.UNKNOWN
    }

    private fun candidateToken(request: OutputCommitRequest): String =
        candidateToken(request.jobId, request.artifactKey, request.generation)

    private fun candidateToken(jobId: String, artifactKey: String, generation: Long): String = MessageDigest.getInstance("SHA-256")
        .digest("$jobId:$artifactKey:$generation".toByteArray())
        .take(12).joinToString("") { "%02x".format(it) }
}
