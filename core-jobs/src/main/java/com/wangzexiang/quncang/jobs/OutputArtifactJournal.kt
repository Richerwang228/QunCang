package com.wangzexiang.quncang.jobs

import com.wangzexiang.quncang.integrity.CopyEvidence
import com.wangzexiang.quncang.integrity.CopyReconciler
import com.wangzexiang.quncang.integrity.HashEvidence
import com.wangzexiang.quncang.integrity.HashEvidenceOrigin
import com.wangzexiang.quncang.integrity.SourceEvidence
import com.wangzexiang.quncang.jobs.db.dao.OutputArtifactDao
import com.wangzexiang.quncang.jobs.db.dao.ArtifactCleanupIntentDao
import com.wangzexiang.quncang.jobs.db.entity.ArtifactCleanupIntentEntity
import com.wangzexiang.quncang.jobs.db.entity.OutputArtifactEntity
import com.wangzexiang.quncang.jobs.model.OutputArtifactFailure
import com.wangzexiang.quncang.jobs.model.OutputArtifactKind
import com.wangzexiang.quncang.jobs.model.OutputArtifactPhase
import com.wangzexiang.quncang.jobs.security.SensitiveFieldAad
import com.wangzexiang.quncang.jobs.security.SensitiveValueCodec
import com.wangzexiang.quncang.storage.CapabilitySupport

class OutputArtifactJournal(
    private val dao: OutputArtifactDao,
    private val codec: SensitiveValueCodec,
    private val accountLocalId: String,
    private val cleanupDao: ArtifactCleanupIntentDao? = null,
) {
    suspend fun latest(jobId: String, artifactKey: String): OutputArtifactEntity? =
        dao.latest(accountLocalId, jobId, artifactKey)

    suspend fun recoverable(jobId: String): List<OutputArtifactEntity> =
        dao.recoverable(accountLocalId, jobId)

    suspend fun recordCreated(
        jobId: String,
        artifactKey: String,
        generation: Long,
        kind: OutputArtifactKind,
        requestedDisplayName: String,
        documentUri: String,
        source: SourceEvidence,
        ownerRunToken: String,
        now: Long,
    ) {
        require(source.declaredLengthMatches == true) { "Verified source evidence is required" }
        val encryptedUri = codec.encrypt(
            documentUri.toByteArray(Charsets.UTF_8),
            artifactUriAad(accountLocalId, jobId, artifactKey, generation, "staging_document_uri"),
        )
        val encryptedRequestedName = codec.encrypt(
            requestedDisplayName.toByteArray(Charsets.UTF_8),
            artifactNameAad(accountLocalId, jobId, artifactKey, generation, "requested_name"),
        )
        if (!dao.insertOwned(
            OutputArtifactEntity(
                jobId = jobId,
                artifactKey = artifactKey,
                attemptGeneration = generation,
                kind = kind,
                encryptedRequestedDisplayName = encryptedRequestedName,
                encryptedStagingDocumentUri = encryptedUri,
                sourceBytes = source.hash.byteLength,
                sourceSha256 = source.hash.sha256,
                createdAtEpochMillis = now,
                updatedAtEpochMillis = now,
            ), accountLocalId, ownerRunToken, now,
        )) throw ConcurrentJobMutationException()
    }

    suspend fun transition(
        jobId: String,
        artifactKey: String,
        generation: Long,
        from: OutputArtifactPhase,
        to: OutputArtifactPhase,
        ownerRunToken: String,
        now: Long,
    ) {
        require(
            (from == OutputArtifactPhase.CREATED && to == OutputArtifactPhase.WRITING) ||
                (from == OutputArtifactPhase.WRITING && to == OutputArtifactPhase.CLOSED) ||
                (from == OutputArtifactPhase.FINAL_CREATED && to == OutputArtifactPhase.FINAL_CLOSED) ||
                (from == OutputArtifactPhase.REOPEN_VERIFIED && to == OutputArtifactPhase.PUBLISHED_CLEANUP_PENDING) ||
                (from == OutputArtifactPhase.PUBLISHED_CLEANUP_PENDING && to == OutputArtifactPhase.PUBLISHED),
        ) { "Invalid artifact phase transition" }
        if (to == OutputArtifactPhase.PUBLISHED_CLEANUP_PENDING) {
            val artifact = dao.get(accountLocalId, jobId, artifactKey, generation) ?: throw ConcurrentJobMutationException()
            if (!OutputArtifactReconciler.reconcile(artifact).matches) {
                throw IllegalStateException("Artifact evidence does not reconcile")
            }
        }
        if (dao.transition(jobId, artifactKey, generation, from, to, ownerRunToken, accountLocalId, now) != 1) {
            throw ConcurrentJobMutationException()
        }
    }

    suspend fun assertOwned(
        jobId: String,
        artifactKey: String,
        generation: Long,
        ownerRunToken: String,
        now: Long,
    ): Boolean = dao.ownedGenerationCount(
        accountLocalId, jobId, artifactKey, generation, ownerRunToken, now,
    ) == 1

    suspend fun assertJobOwned(jobId: String, ownerRunToken: String, now: Long): Boolean =
        dao.ownedLeaseCount(jobId, accountLocalId, ownerRunToken, now) == 1

    suspend fun recordFinalCandidate(
        jobId: String,
        artifactKey: String,
        generation: Long,
        documentUri: String,
        phase: OutputArtifactPhase,
        ownerRunToken: String,
        now: Long,
    ) {
        require(phase == OutputArtifactPhase.RENAMED || phase == OutputArtifactPhase.FINAL_CREATED)
        val encrypted = codec.encrypt(
            documentUri.toByteArray(Charsets.UTF_8),
            artifactUriAad(accountLocalId, jobId, artifactKey, generation, "final_document_uri"),
        )
        if (dao.recordFinalCandidate(
                jobId, artifactKey, generation, encrypted, phase,
                ownerRunToken, accountLocalId, now,
            ) != 1
        ) throw ConcurrentJobMutationException()
    }

    suspend fun resetFinalCandidate(
        jobId: String,
        artifactKey: String,
        generation: Long,
        ownerRunToken: String,
        now: Long,
    ) {
        if (dao.resetFinalCandidate(
                jobId, artifactKey, generation, ownerRunToken, accountLocalId, now,
            ) != 1
        ) throw ConcurrentJobMutationException()
    }

    suspend fun recordReopenedEvidence(
        jobId: String,
        artifactKey: String,
        generation: Long,
        copy: CopyEvidence,
        documentUri: String,
        actualDisplayName: String,
        renameCapability: CapabilitySupport,
        ownerRunToken: String,
        now: Long,
    ) {
        val encryptedActualName = codec.encrypt(
            actualDisplayName.toByteArray(Charsets.UTF_8),
            artifactNameAad(accountLocalId, jobId, artifactKey, generation, "actual_name"),
        )
        val encryptedFinalUri = codec.encrypt(
            documentUri.toByteArray(Charsets.UTF_8),
            artifactUriAad(accountLocalId, jobId, artifactKey, generation, "final_document_uri"),
        )
        if (
            dao.recordReopenedEvidence(
                jobId,
                artifactKey,
                generation,
                copy.hash.byteLength,
                copy.hash.sha256,
                encryptedActualName,
                encryptedFinalUri,
                renameCapability,
                ownerRunToken,
                accountLocalId,
                now,
            ) != 1
        ) throw ConcurrentJobMutationException()
    }

    suspend fun fail(
        jobId: String,
        artifactKey: String,
        generation: Long,
        code: OutputArtifactFailure,
        ownerRunToken: String,
        now: Long,
    ) {
        if (dao.fail(jobId, artifactKey, generation, code, ownerRunToken, accountLocalId, now) != 1) {
            throw ConcurrentJobMutationException()
        }
    }

    fun decryptStagingDocumentUri(artifact: OutputArtifactEntity): String = codec.decrypt(
        artifact.encryptedStagingDocumentUri,
        artifactUriAad(accountLocalId, artifact.jobId, artifact.artifactKey, artifact.attemptGeneration, "staging_document_uri"),
    ).toString(Charsets.UTF_8)

    fun decryptDocumentUri(artifact: OutputArtifactEntity): String? = artifact.encryptedDocumentUri?.let { encrypted ->
        codec.decrypt(
            encrypted,
            artifactUriAad(accountLocalId, artifact.jobId, artifact.artifactKey, artifact.attemptGeneration, "final_document_uri"),
        ).toString(Charsets.UTF_8)
    }

    fun decryptRequestedDisplayName(artifact: OutputArtifactEntity): String = codec.decrypt(
        artifact.encryptedRequestedDisplayName,
        artifactNameAad(accountLocalId, artifact.jobId, artifact.artifactKey, artifact.attemptGeneration, "requested_name"),
    ).toString(Charsets.UTF_8)

    fun decryptActualDisplayName(artifact: OutputArtifactEntity): String? =
        artifact.encryptedActualDisplayName?.let { encrypted ->
            codec.decrypt(
                encrypted,
                artifactNameAad(accountLocalId, artifact.jobId, artifact.artifactKey, artifact.attemptGeneration, "actual_name"),
            ).toString(Charsets.UTF_8)
        }

    suspend fun recordCleanupIntent(
        jobId: String, artifactKey: String, generation: Long, candidateToken: String,
        parentUri: String, documentUri: String, reason: String, owner: String, now: Long,
    ): ArtifactCleanupIntentEntity {
        val targetDao = requireNotNull(cleanupDao) { "Cleanup journal is required" }
        val intentId = java.security.MessageDigest.getInstance("SHA-256")
            .digest("$jobId:$artifactKey:$generation:$candidateToken:$documentUri".toByteArray())
            .joinToString("") { "%02x".format(it) }
        val value = ArtifactCleanupIntentEntity(
            intentId = intentId, jobId = jobId, artifactKey = artifactKey, attemptGeneration = generation,
            candidateToken = candidateToken,
            encryptedParentUri = codec.encrypt(parentUri.toByteArray(), SensitiveFieldAad.forRecord(accountLocalId, "artifact-v5:parent_uri", intentId)),
            encryptedDocumentUri = codec.encrypt(documentUri.toByteArray(), SensitiveFieldAad.forRecord(accountLocalId, "artifact-v5:cleanup_uri", intentId)),
            reason = reason, createdAtEpochMillis = now, updatedAtEpochMillis = now,
        )
        if (targetDao.insertOwned(value, accountLocalId, owner, now)) return value
        if (targetDao.owned(accountLocalId, jobId, owner, now) != 1) throw ConcurrentJobMutationException()
        val existing = targetDao.get(accountLocalId, intentId) ?: throw ConcurrentJobMutationException()
        if (existing.jobId != jobId || existing.artifactKey != artifactKey ||
            existing.attemptGeneration != generation || existing.candidateToken != candidateToken ||
            existing.reason != reason || decryptCleanupUri(existing) != documentUri ||
            decryptCleanupParentUri(existing) != parentUri
        ) throw ConcurrentJobMutationException()
        return existing
    }

    suspend fun recordPrecreateIntent(
        jobId: String, artifactKey: String, generation: Long, candidateToken: String,
        parentUri: String, source: SourceEvidence, owner: String, now: Long,
    ): ArtifactCleanupIntentEntity {
        require(source.declaredLengthMatches == true)
        val intentId = java.security.MessageDigest.getInstance("SHA-256")
            .digest("precreate:$jobId:$artifactKey:$generation:$candidateToken".toByteArray()).joinToString("") { "%02x".format(it) }
        val value = ArtifactCleanupIntentEntity(
            intentId = intentId, jobId = jobId, artifactKey = artifactKey, attemptGeneration = generation,
            candidateToken = candidateToken,
            encryptedParentUri = codec.encrypt(parentUri.toByteArray(), SensitiveFieldAad.forRecord(accountLocalId, "artifact-v5:parent_uri", intentId)),
            expectedSourceBytes = source.hash.byteLength,
            encryptedExpectedSourceSha256 = codec.encrypt(
                source.hash.sha256.toByteArray(Charsets.UTF_8),
                SensitiveFieldAad.forRecord(accountLocalId, "artifact-v6:source_sha256", intentId),
            ),
            reason = "PRECREATE", state = "PRECREATE", createdAtEpochMillis = now, updatedAtEpochMillis = now,
        )
        val targetDao = requireNotNull(cleanupDao)
        if (!targetDao.insertOwned(value, accountLocalId, owner, now) &&
            targetDao.reopenPrecreateOwned(
                intentId, value.encryptedParentUri, requireNotNull(value.expectedSourceBytes),
                requireNotNull(value.encryptedExpectedSourceSha256), accountLocalId, owner, now,
            ) != 1
        ) throw ConcurrentJobMutationException()
        return value
    }

    suspend fun attachPrecreate(intent: ArtifactCleanupIntentEntity, documentUri: String, owner: String, now: Long) {
        val encrypted = codec.encrypt(documentUri.toByteArray(), SensitiveFieldAad.forRecord(accountLocalId, "artifact-v5:cleanup_uri", intent.intentId))
        if (requireNotNull(cleanupDao).attachOwned(intent.intentId, encrypted, accountLocalId, owner, now) != 1) throw ConcurrentJobMutationException()
    }

    suspend fun pendingCleanup(jobId: String) = requireNotNull(cleanupDao).pending(accountLocalId, jobId)
    fun decryptCleanupUri(value: ArtifactCleanupIntentEntity): String = codec.decrypt(
        requireNotNull(value.encryptedDocumentUri),
        SensitiveFieldAad.forRecord(accountLocalId, "artifact-v5:cleanup_uri", value.intentId),
    ).toString(Charsets.UTF_8)
    fun decryptCleanupParentUri(value: ArtifactCleanupIntentEntity): String = codec.decrypt(
        value.encryptedParentUri,
        SensitiveFieldAad.forRecord(accountLocalId, "artifact-v5:parent_uri", value.intentId),
    ).toString(Charsets.UTF_8)
    fun cleanupSourceEvidence(value: ArtifactCleanupIntentEntity): SourceEvidence? {
        val bytes = value.expectedSourceBytes ?: return null
        val encryptedSha = value.encryptedExpectedSourceSha256 ?: return null
        val sha = codec.decrypt(
            encryptedSha,
            SensitiveFieldAad.forRecord(accountLocalId, "artifact-v6:source_sha256", value.intentId),
        ).toString(Charsets.UTF_8)
        if (bytes < 0 || !sha.matches(Regex("[a-f0-9]{64}"))) return null
        return SourceEvidence(HashEvidence(HashEvidenceOrigin.SOURCE_VERIFIED, bytes, sha), bytes, true)
    }
    suspend fun completeCleanup(intentId: String, owner: String, now: Long) {
        if (requireNotNull(cleanupDao).completeOwned(intentId, accountLocalId, owner, now) != 1) throw ConcurrentJobMutationException()
    }

    companion object {
        fun artifactUriAad(accountLocalId: String, jobId: String, artifactKey: String, generation: Long, field: String): ByteArray =
            SensitiveFieldAad.forRecord(accountLocalId, "artifact-v4:$field", "$jobId:$artifactKey:$generation")

        fun artifactNameAad(accountLocalId: String, jobId: String, artifactKey: String, generation: Long, field: String): ByteArray =
            SensitiveFieldAad.forRecord(accountLocalId, "artifact-v4:$field", "$jobId:$artifactKey:$generation")
    }
}

enum class ArtifactRecoveryAction { DELETE_AND_RESTART, REOPEN_AND_RECONCILE, FINALIZE_PUBLISH, NONE }

data class ArtifactRecoveryPlan(
    val artifactKey: String,
    val attemptGeneration: Long,
    val action: ArtifactRecoveryAction,
) {
    override fun toString(): String =
        "ArtifactRecoveryPlan(artifactKey=<redacted>, attemptGeneration=$attemptGeneration, action=$action)"
}

object OutputArtifactRecoveryPlanner {
    fun plan(artifact: OutputArtifactEntity): ArtifactRecoveryPlan = ArtifactRecoveryPlan(
        artifactKey = artifact.artifactKey,
        attemptGeneration = artifact.attemptGeneration,
        action = when (artifact.phase) {
            OutputArtifactPhase.CREATED, OutputArtifactPhase.WRITING -> ArtifactRecoveryAction.DELETE_AND_RESTART
            OutputArtifactPhase.CLOSED, OutputArtifactPhase.RENAMED,
            OutputArtifactPhase.FINAL_CREATED, OutputArtifactPhase.FINAL_CLOSED -> ArtifactRecoveryAction.REOPEN_AND_RECONCILE
            OutputArtifactPhase.REOPEN_VERIFIED,
            OutputArtifactPhase.PUBLISHED_CLEANUP_PENDING -> ArtifactRecoveryAction.FINALIZE_PUBLISH
            OutputArtifactPhase.PUBLISHED, OutputArtifactPhase.FAILED, OutputArtifactPhase.UNKNOWN -> ArtifactRecoveryAction.NONE
        },
    )
}

data class ArtifactReconciliationResult(
    val matches: Boolean,
    val failure: OutputArtifactFailure? = null,
)

object OutputArtifactReconciler {
    fun reconcile(artifact: OutputArtifactEntity): ArtifactReconciliationResult {
        val targetBytes = artifact.targetBytes
            ?: return ArtifactReconciliationResult(false, OutputArtifactFailure.REOPEN_FAILED)
        val targetSha = artifact.targetSha256
            ?: return ArtifactReconciliationResult(false, OutputArtifactFailure.REOPEN_FAILED)
        val source = SourceEvidence(
            HashEvidence(HashEvidenceOrigin.SOURCE_VERIFIED, artifact.sourceBytes, artifact.sourceSha256),
            artifact.sourceBytes,
            true,
        )
        val copy = CopyEvidence(HashEvidence(HashEvidenceOrigin.TARGET_REOPENED, targetBytes, targetSha))
        val result = CopyReconciler.reconcile(source, copy)
        val failure = when (result.failure) {
            com.wangzexiang.quncang.integrity.CopyReconciliationFailure.SOURCE_LENGTH_UNCONFIRMED,
            com.wangzexiang.quncang.integrity.CopyReconciliationFailure.SOURCE_LENGTH_MISMATCH -> OutputArtifactFailure.SOURCE_EVIDENCE_INVALID
            com.wangzexiang.quncang.integrity.CopyReconciliationFailure.COPY_LENGTH_MISMATCH -> OutputArtifactFailure.TARGET_LENGTH_MISMATCH
            com.wangzexiang.quncang.integrity.CopyReconciliationFailure.COPY_HASH_MISMATCH -> OutputArtifactFailure.TARGET_HASH_MISMATCH
            null -> null
        }
        return ArtifactReconciliationResult(result.isVerifiedCopy, failure)
    }
}
