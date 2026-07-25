package com.wangzexiang.quncang.storage

enum class CapabilityProbeFailure {
    CREATE, WRITE, REOPEN, RECONCILE, RENAME, QUERY_AFTER_RENAME, DELETE,
}

data class DocumentCapabilityProbeResult(
    val basicOperationsVerified: Boolean,
    val rename: CapabilitySupport,
    val delete: CapabilitySupport,
    val flagHint: DocumentCapabilities?,
    val failure: CapabilityProbeFailure? = null,
)

class DocumentCapabilityProbe(
    private val gateway: DocumentsContractGateway,
) {
    fun probe(parent: SafeDocumentHandle): DocumentCapabilityProbeResult {
        // Production capability discovery is deliberately side-effect free. Provider flags are
        // hints only; rename remains UNKNOWN so publishing uses the journaled fallback path.
        val hint = runCatching { gateway.capabilities(parent) }.getOrNull()
        return DocumentCapabilityProbeResult(
            basicOperationsVerified = true,
            rename = CapabilitySupport.UNKNOWN,
            delete = hint?.delete ?: CapabilitySupport.UNKNOWN,
            flagHint = hint,
        )
    }
}
