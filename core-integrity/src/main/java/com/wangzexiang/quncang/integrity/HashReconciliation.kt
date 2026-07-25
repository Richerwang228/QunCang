package com.wangzexiang.quncang.integrity

import java.io.InputStream

enum class HashEvidenceOrigin { SOURCE_VERIFIED, TARGET_REOPENED }

data class HashEvidence(
    val origin: HashEvidenceOrigin,
    val byteLength: Long,
    val sha256: String,
) {
    init {
        require(byteLength >= 0)
        require(sha256.matches(LOWER_SHA256))
    }

    override fun toString(): String =
        "HashEvidence(origin=$origin, byteLength=$byteLength, sha256=<redacted>)"

    private companion object {
        val LOWER_SHA256 = Regex("[0-9a-f]{64}")
    }
}

class HashVerifier(
    private val mediaVerifier: MediaVerifier = MediaVerifier(),
) {
    fun source(openStream: () -> InputStream, expectedSize: Long? = null): SourceEvidence {
        val verified = mediaVerifier.verify(openStream, expectedSize)
        return SourceEvidence(
            hash = HashEvidence(HashEvidenceOrigin.SOURCE_VERIFIED, verified.byteLength, verified.sha256),
            declaredByteLength = expectedSize,
            declaredLengthMatches = verified.lengthMatches,
        )
    }

    fun reopenedTarget(openStream: () -> InputStream): CopyEvidence {
        val verified = mediaVerifier.verify(openStream)
        return CopyEvidence(
            hash = HashEvidence(HashEvidenceOrigin.TARGET_REOPENED, verified.byteLength, verified.sha256),
        )
    }
}

data class SourceEvidence(
    val hash: HashEvidence,
    val declaredByteLength: Long?,
    val declaredLengthMatches: Boolean?,
) {
    init {
        require(hash.origin == HashEvidenceOrigin.SOURCE_VERIFIED)
        require(declaredByteLength == null || declaredByteLength >= 0)
        require(declaredLengthMatches == declaredByteLength?.let { it == hash.byteLength })
    }
}

data class CopyEvidence(val hash: HashEvidence) {
    init { require(hash.origin == HashEvidenceOrigin.TARGET_REOPENED) }
}

enum class CopyReconciliationFailure {
    SOURCE_LENGTH_UNCONFIRMED,
    SOURCE_LENGTH_MISMATCH,
    COPY_LENGTH_MISMATCH,
    COPY_HASH_MISMATCH,
}

data class CopyReconciliation(
    val isVerifiedCopy: Boolean,
    val failure: CopyReconciliationFailure? = null,
) {
    init { require(isVerifiedCopy == (failure == null)) }
}

object CopyReconciler {
    /** A copy is publishable only when source length is authoritative and reopened bytes agree. */
    fun reconcile(source: SourceEvidence, copy: CopyEvidence): CopyReconciliation {
        if (source.declaredLengthMatches == null) {
            return CopyReconciliation(false, CopyReconciliationFailure.SOURCE_LENGTH_UNCONFIRMED)
        }
        if (!source.declaredLengthMatches) {
            return CopyReconciliation(false, CopyReconciliationFailure.SOURCE_LENGTH_MISMATCH)
        }
        if (source.hash.byteLength != copy.hash.byteLength) {
            return CopyReconciliation(false, CopyReconciliationFailure.COPY_LENGTH_MISMATCH)
        }
        if (source.hash.sha256 != copy.hash.sha256) {
            return CopyReconciliation(false, CopyReconciliationFailure.COPY_HASH_MISMATCH)
        }
        return CopyReconciliation(true)
    }
}
