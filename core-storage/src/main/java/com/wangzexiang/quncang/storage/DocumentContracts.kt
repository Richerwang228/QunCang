package com.wangzexiang.quncang.storage

import java.io.InputStream
import java.io.OutputStream

class SafeDocumentHandle private constructor(internal val opaqueValue: String) {
    /** The returned value must only be passed directly into authenticated local encryption. */
    fun encodeForEncryptedPersistence(): String = opaqueValue
    /** Immediate platform interop without persisting, logging, or returning the opaque value. */
    fun <T> withTransientPlatformValue(block: (String) -> T): T = block(opaqueValue)
    override fun equals(other: Any?): Boolean = other is SafeDocumentHandle && opaqueValue == other.opaqueValue
    override fun hashCode(): Int = opaqueValue.hashCode()
    override fun toString(): String = "SafeDocumentHandle(<redacted>)"

    companion object {
        fun transient(opaqueValue: String): SafeDocumentHandle {
            require(opaqueValue.isNotBlank())
            return SafeDocumentHandle(opaqueValue)
        }
    }
}

enum class CapabilitySupport { SUPPORTED, UNSUPPORTED, UNKNOWN }

data class DocumentCapabilities(
    val reopenRead: CapabilitySupport,
    val rename: CapabilitySupport,
    val delete: CapabilitySupport,
)

data class DocumentMetadata(val actualDisplayName: String, val byteLength: Long?) {
    init { require(actualDisplayName.isNotBlank()); require(byteLength == null || byteLength >= 0) }
    override fun toString(): String = "DocumentMetadata(name=<redacted>, byteLength=$byteLength)"
}

data class DocumentChild(val handle: SafeDocumentHandle, val metadata: DocumentMetadata) {
    override fun toString(): String = "DocumentChild(handle=<redacted>, metadata=$metadata)"
}

enum class DocumentFailureCode {
    PERMISSION_DENIED,
    NOT_FOUND,
    CREATE_REJECTED,
    OPEN_READ_REJECTED,
    OPEN_WRITE_REJECTED,
    WRITE_FAILED,
    METADATA_UNAVAILABLE,
    RENAME_UNSUPPORTED,
    RENAME_FAILED,
    DELETE_UNSUPPORTED,
    DELETE_FAILED,
    PROVIDER_UNAVAILABLE,
}

class DocumentOperationException(val code: DocumentFailureCode, cause: Throwable? = null) :
    java.io.IOException("Document operation failed: ${code.name}", cause)

interface DocumentsContractGateway {
    fun capabilities(document: SafeDocumentHandle): DocumentCapabilities
    fun createDocument(parent: SafeDocumentHandle, mimeType: String, displayName: String): SafeDocumentHandle
    fun openForWrite(document: SafeDocumentHandle): OutputStream
    fun openForRead(document: SafeDocumentHandle): InputStream
    fun metadata(document: SafeDocumentHandle): DocumentMetadata
    fun rename(document: SafeDocumentHandle, displayName: String): SafeDocumentHandle
    fun delete(document: SafeDocumentHandle): Boolean
    /** Provider-backed enumeration used only to reconcile deterministic, hash-verified crash candidates. */
    fun listChildren(parent: SafeDocumentHandle): List<DocumentChild> = emptyList()
}
