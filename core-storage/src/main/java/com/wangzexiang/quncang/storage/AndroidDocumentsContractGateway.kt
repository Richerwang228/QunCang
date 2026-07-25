package com.wangzexiang.quncang.storage

import android.content.ContentResolver
import android.database.Cursor
import android.net.Uri
import android.provider.DocumentsContract
import android.provider.OpenableColumns
import android.os.DeadObjectException
import android.os.RemoteException
import java.io.FileNotFoundException
import java.io.FilterInputStream
import java.io.FilterOutputStream
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream

class AndroidDocumentsContractGateway(
    private val resolver: ContentResolver,
) : DocumentsContractGateway {
    override fun capabilities(document: SafeDocumentHandle): DocumentCapabilities =
        protect(DocumentFailureCode.METADATA_UNAVAILABLE) {
            resolver.query(
                document.uri(),
                arrayOf(DocumentsContract.Document.COLUMN_FLAGS),
                null,
                null,
                null,
            )?.use { cursor ->
                if (!cursor.moveToFirst()) throw DocumentOperationException(DocumentFailureCode.NOT_FOUND)
                val index = cursor.getColumnIndex(DocumentsContract.Document.COLUMN_FLAGS)
                if (index < 0 || cursor.isNull(index)) {
                    DocumentCapabilities(CapabilitySupport.SUPPORTED, CapabilitySupport.UNKNOWN, CapabilitySupport.UNKNOWN)
                } else {
                    val flags = cursor.getInt(index)
                    DocumentCapabilities(
                        reopenRead = CapabilitySupport.SUPPORTED,
                        rename = flags.supports(DocumentsContract.Document.FLAG_SUPPORTS_RENAME),
                        delete = flags.supports(DocumentsContract.Document.FLAG_SUPPORTS_DELETE),
                    )
                }
            } ?: throw DocumentOperationException(DocumentFailureCode.PROVIDER_UNAVAILABLE)
        }

    override fun createDocument(
        parent: SafeDocumentHandle,
        mimeType: String,
        displayName: String,
    ): SafeDocumentHandle = protect(DocumentFailureCode.CREATE_REJECTED) {
        DocumentsContract.createDocument(resolver, parent.uri().asDocumentUri(), mimeType, displayName)
            ?.safe() ?: throw DocumentOperationException(DocumentFailureCode.CREATE_REJECTED)
    }

    override fun openForWrite(document: SafeDocumentHandle): OutputStream =
        protect(DocumentFailureCode.OPEN_WRITE_REJECTED) {
            ProviderOutputStream(
                resolver.openOutputStream(document.uri(), "w")
                    ?: throw DocumentOperationException(DocumentFailureCode.OPEN_WRITE_REJECTED),
            )
        }

    override fun openForRead(document: SafeDocumentHandle): InputStream =
        protect(DocumentFailureCode.OPEN_READ_REJECTED) {
            ProviderInputStream(
                resolver.openInputStream(document.uri())
                    ?: throw DocumentOperationException(DocumentFailureCode.OPEN_READ_REJECTED),
            )
        }

    override fun metadata(document: SafeDocumentHandle): DocumentMetadata =
        protect(DocumentFailureCode.METADATA_UNAVAILABLE) {
            resolver.query(
                document.uri(),
                arrayOf(OpenableColumns.DISPLAY_NAME, OpenableColumns.SIZE),
                null,
                null,
                null,
            )?.use(::readMetadata) ?: throw DocumentOperationException(DocumentFailureCode.PROVIDER_UNAVAILABLE)
        }

    override fun rename(document: SafeDocumentHandle, displayName: String): SafeDocumentHandle =
        protect(DocumentFailureCode.RENAME_FAILED) {
            DocumentsContract.renameDocument(resolver, document.uri(), displayName)
                ?.safe() ?: throw DocumentOperationException(DocumentFailureCode.RENAME_UNSUPPORTED)
        }

    override fun delete(document: SafeDocumentHandle): Boolean =
        protect(DocumentFailureCode.DELETE_FAILED) { DocumentsContract.deleteDocument(resolver, document.uri()) }

    override fun listChildren(parent: SafeDocumentHandle): List<DocumentChild> =
        protect(DocumentFailureCode.METADATA_UNAVAILABLE) {
            val parentUri = parent.uri()
            val documentId = if (DocumentsContract.isTreeUri(parentUri)) {
                DocumentsContract.getTreeDocumentId(parentUri)
            } else DocumentsContract.getDocumentId(parentUri)
            val children = DocumentsContract.buildChildDocumentsUriUsingTree(parentUri, documentId)
            resolver.query(
                children,
                arrayOf(
                    DocumentsContract.Document.COLUMN_DOCUMENT_ID,
                    DocumentsContract.Document.COLUMN_DISPLAY_NAME,
                    DocumentsContract.Document.COLUMN_SIZE,
                ), null, null, null,
            )?.use { cursor ->
                val id = cursor.getColumnIndexOrThrow(DocumentsContract.Document.COLUMN_DOCUMENT_ID)
                val name = cursor.getColumnIndexOrThrow(DocumentsContract.Document.COLUMN_DISPLAY_NAME)
                val size = cursor.getColumnIndex(DocumentsContract.Document.COLUMN_SIZE)
                buildList {
                    while (cursor.moveToNext()) {
                        val childUri = DocumentsContract.buildDocumentUriUsingTree(parentUri, cursor.getString(id))
                        val bytes = if (size >= 0 && !cursor.isNull(size)) cursor.getLong(size) else null
                        add(DocumentChild(childUri.safe(), DocumentMetadata(cursor.getString(name), bytes)))
                    }
                }
            } ?: throw DocumentOperationException(DocumentFailureCode.PROVIDER_UNAVAILABLE)
        }

    private fun readMetadata(cursor: Cursor): DocumentMetadata {
        if (!cursor.moveToFirst()) throw DocumentOperationException(DocumentFailureCode.NOT_FOUND)
        val nameIndex = cursor.getColumnIndex(OpenableColumns.DISPLAY_NAME)
        val sizeIndex = cursor.getColumnIndex(OpenableColumns.SIZE)
        val name = if (nameIndex >= 0) cursor.getString(nameIndex) else null
        if (name.isNullOrBlank()) throw DocumentOperationException(DocumentFailureCode.METADATA_UNAVAILABLE)
        val size = if (sizeIndex >= 0 && !cursor.isNull(sizeIndex)) cursor.getLong(sizeIndex) else null
        return DocumentMetadata(name, size)
    }

    private fun SafeDocumentHandle.uri(): Uri = Uri.parse(opaqueValue)
    private fun Uri.safe() = SafeDocumentHandle.transient(toString())
    private fun Uri.asDocumentUri(): Uri = if (DocumentsContract.isTreeUri(this)) {
        DocumentsContract.buildDocumentUriUsingTree(this, DocumentsContract.getTreeDocumentId(this))
    } else this
    private fun Int.supports(flag: Int): CapabilitySupport =
        if (this and flag != 0) CapabilitySupport.SUPPORTED else CapabilitySupport.UNSUPPORTED

    private inline fun <T> protect(fallback: DocumentFailureCode, block: () -> T): T = try {
        block()
    } catch (error: DocumentOperationException) {
        throw error
    } catch (error: SecurityException) {
        throw DocumentOperationException(DocumentFailureCode.PERMISSION_DENIED, error)
    } catch (error: FileNotFoundException) {
        throw DocumentOperationException(DocumentFailureCode.NOT_FOUND, error)
    } catch (error: DeadObjectException) {
        throw DocumentOperationException(DocumentFailureCode.PROVIDER_UNAVAILABLE, error)
    } catch (error: RemoteException) {
        throw DocumentOperationException(DocumentFailureCode.PROVIDER_UNAVAILABLE, error)
    } catch (error: RuntimeException) {
        throw DocumentOperationException(
            classifyAndroidDocumentFailure(error, fallback),
            error,
        )
    }
}

private class ProviderInputStream(delegate: InputStream) : FilterInputStream(delegate) {
    override fun read(): Int = providerStreamOperation { super.read() }
    override fun read(buffer: ByteArray, offset: Int, length: Int): Int =
        providerStreamOperation { super.read(buffer, offset, length) }
    override fun skip(count: Long): Long = providerStreamOperation { super.skip(count) }
    override fun available(): Int = providerStreamOperation { super.available() }
    override fun close() = providerStreamOperation { super.close() }
}

private class ProviderOutputStream(delegate: OutputStream) : FilterOutputStream(delegate) {
    override fun write(value: Int) = providerStreamOperation { super.write(value) }
    override fun write(buffer: ByteArray, offset: Int, length: Int) =
        providerStreamOperation { out.write(buffer, offset, length) }
    override fun flush() = providerStreamOperation { super.flush() }
    override fun close() = providerStreamOperation { super.close() }
}

private inline fun <T> providerStreamOperation(block: () -> T): T = try {
    block()
} catch (error: DocumentOperationException) {
    throw error
} catch (error: SecurityException) {
    throw DocumentOperationException(DocumentFailureCode.PERMISSION_DENIED, error)
} catch (error: IOException) {
    throw DocumentOperationException(DocumentFailureCode.PROVIDER_UNAVAILABLE, error)
}

internal fun classifyAndroidDocumentFailure(
    error: Throwable,
    fallback: DocumentFailureCode,
): DocumentFailureCode = when {
    error is SecurityException -> DocumentFailureCode.PERMISSION_DENIED
    error is FileNotFoundException -> DocumentFailureCode.NOT_FOUND
    generateSequence(error) { it.cause }.any { it is DeadObjectException || it is RemoteException } ->
        DocumentFailureCode.PROVIDER_UNAVAILABLE
    else -> fallback
}
