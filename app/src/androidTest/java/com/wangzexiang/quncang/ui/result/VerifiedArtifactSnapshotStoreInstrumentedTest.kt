package com.wangzexiang.quncang.ui.result

import android.content.Context
import android.provider.OpenableColumns
import androidx.core.content.FileProvider
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import java.io.File
import java.security.MessageDigest
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class VerifiedArtifactSnapshotStoreInstrumentedTest {
    private val context = ApplicationProvider.getApplicationContext<Context>()

    @Test fun snapshotUriIsPrivateProviderScopedAndContainsFrozenBytes() = runBlocking {
        val bytes = "immutable-result".toByteArray()
        val root = File(context.cacheDir, "verified-artifacts").apply { mkdirs() }
        val source = File(root, "source.bin").apply { writeBytes(bytes) }
        val sourceUri = FileProvider.getUriForFile(
            context, VerifiedArtifactSnapshotStore.authority(context), source,
        )

        val target = VerifiedArtifactSnapshotStore(context).freeze(VerifiedArtifactFreezeRequest(
            sourceUri = sourceUri,
            expectedBytes = bytes.size.toLong(),
            expectedSha256 = sha256(bytes),
            mimeType = "application/octet-stream",
            displayName = "../secret/result.bin",
            evidenceStillCurrent = { true },
        ))

        assertTrue(target.uri.authority == VerifiedArtifactSnapshotStore.authority(context))
        assertFalse(target.uri.toString().contains(context.cacheDir.absolutePath))
        assertArrayEquals(bytes, context.contentResolver.openInputStream(target.uri)!!.use { it.readBytes() })
        context.contentResolver.query(
            target.uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null,
        )!!.use { cursor ->
            assertTrue(cursor.moveToFirst())
            assertTrue(cursor.getString(0) == "result.bin")
        }
        val provider = context.packageManager.getProviderInfo(
            android.content.ComponentName(context, androidx.core.content.FileProvider::class.java), 0,
        )
        assertFalse(provider.exported)
        assertTrue(provider.grantUriPermissions)
        val outside = File(context.cacheDir, "not-exported.bin").apply { writeBytes(bytes) }
        try {
            FileProvider.getUriForFile(context, VerifiedArtifactSnapshotStore.authority(context), outside)
            throw AssertionError("outside cache path must not be exposed")
        } catch (_: IllegalArgumentException) {
            // Expected: verified_artifact_paths.xml exposes only verified-artifacts/.
        } finally {
            source.delete()
            outside.delete()
        }
    }

    private fun sha256(bytes: ByteArray) = MessageDigest.getInstance("SHA-256")
        .digest(bytes).joinToString("") { "%02x".format(it.toInt() and 0xff) }
}
