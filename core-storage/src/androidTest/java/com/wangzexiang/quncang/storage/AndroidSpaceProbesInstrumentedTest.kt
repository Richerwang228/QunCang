package com.wangzexiang.quncang.storage

import android.database.Cursor
import android.database.MatrixCursor
import android.net.Uri
import android.os.CancellationSignal
import android.os.ParcelFileDescriptor
import android.provider.DocumentsContract
import android.provider.DocumentsProvider
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import java.io.FileNotFoundException
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class AndroidSpaceProbesInstrumentedTest {
    @Test fun appProbeReportsTypedVerifiedCapacity() {
        val observation = AppSpaceProbe(ApplicationProvider.getApplicationContext()).probe()
        assertEquals(CapacityKnowledge.VERIFIED, observation.knowledge)
        assertEquals(StorageDomain.APP_PRIVATE, observation.domain)
        assertNotNull(observation.availableBytes)
        assertNotNull(observation.volumeIdentity)
    }

    @Test fun safRootStrategyUsesProviderCapacityAndUnknownIsNotZero() {
        val context = ApplicationProvider.getApplicationContext<android.content.Context>()
        val tree = Uri.parse("content://$AUTHORITY/tree/primary%3AArchive")
        val verified = SafCapacityProbe().probe(context.contentResolver, tree)
        assertEquals(CapacityKnowledge.VERIFIED, verified.knowledge)
        assertEquals(StorageDomain.SAF_TARGET, verified.domain)
        assertNotNull(verified.volumeIdentity)
        assertEquals(987_654L, verified.availableBytes!!.value)

        val unknown = SafCapacityProbe(listOf(SafCapacityStrategy { _, _ -> null }))
            .probe(context.contentResolver, tree)
        assertEquals(CapacityKnowledge.UNVERIFIED, unknown.knowledge)
        assertEquals(StorageDomain.SAF_TARGET, unknown.domain)
        assertEquals(null, unknown.availableBytes)
    }

    private companion object {
        const val AUTHORITY = "com.wangzexiang.quncang.storage.test.documents"
    }
}

class FakeCapacityDocumentsProvider : DocumentsProvider() {
    override fun onCreate(): Boolean = true

    override fun queryRoots(projection: Array<out String>?): Cursor = MatrixCursor(
        projection ?: DEFAULT_ROOT_PROJECTION,
    ).apply {
        val values = mutableMapOf<String, Any?>(
            DocumentsContract.Root.COLUMN_ROOT_ID to "primary",
            DocumentsContract.Root.COLUMN_DOCUMENT_ID to "primary:",
            DocumentsContract.Root.COLUMN_TITLE to "Fake primary",
            DocumentsContract.Root.COLUMN_FLAGS to DocumentsContract.Root.FLAG_SUPPORTS_CREATE,
            DocumentsContract.Root.COLUMN_AVAILABLE_BYTES to 987_654L,
        )
        addRow(columnNames.map(values::get).toTypedArray())
    }

    override fun queryDocument(documentId: String, projection: Array<out String>?): Cursor =
        MatrixCursor(projection ?: DEFAULT_DOCUMENT_PROJECTION).apply {
            val values = mapOf<String, Any?>(
                DocumentsContract.Document.COLUMN_DOCUMENT_ID to documentId,
                DocumentsContract.Document.COLUMN_DISPLAY_NAME to "Archive",
                DocumentsContract.Document.COLUMN_MIME_TYPE to DocumentsContract.Document.MIME_TYPE_DIR,
            )
            addRow(columnNames.map(values::get).toTypedArray())
        }

    override fun queryChildDocuments(
        parentDocumentId: String,
        projection: Array<out String>?,
        sortOrder: String?,
    ): Cursor = MatrixCursor(projection ?: DEFAULT_DOCUMENT_PROJECTION)

    override fun openDocument(
        documentId: String,
        mode: String,
        signal: CancellationSignal?,
    ): ParcelFileDescriptor = throw FileNotFoundException(documentId)

    private companion object {
        val DEFAULT_ROOT_PROJECTION = arrayOf(
            DocumentsContract.Root.COLUMN_ROOT_ID,
            DocumentsContract.Root.COLUMN_DOCUMENT_ID,
            DocumentsContract.Root.COLUMN_TITLE,
            DocumentsContract.Root.COLUMN_FLAGS,
            DocumentsContract.Root.COLUMN_AVAILABLE_BYTES,
        )
        val DEFAULT_DOCUMENT_PROJECTION = arrayOf(
            DocumentsContract.Document.COLUMN_DOCUMENT_ID,
            DocumentsContract.Document.COLUMN_DISPLAY_NAME,
            DocumentsContract.Document.COLUMN_MIME_TYPE,
        )
    }
}
