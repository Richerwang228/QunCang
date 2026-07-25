package com.wangzexiang.quncang.probe

import android.content.pm.PackageManager
import android.content.ContentValues
import android.net.Uri
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class MediaStoreProbeTargetStoreTest {
    @Test
    fun streamsToDownloadsWithoutLegacyStoragePermission() = runBlocking {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val bytes = ByteArray(256 * 1024) { (it % 251).toByte() }
        val store = MediaStoreProbeTargetStore(context.contentResolver)
        val stored = store.write("gate-test-${System.nanoTime()}.bin", "application/octet-stream") {
            it.write(bytes)
        }
        try {
            assertEquals(bytes.size.toLong(), stored.byteCount)
            val uri = android.net.Uri.parse(stored.uri)
            val restored = context.contentResolver.openInputStream(uri)!!.use { it.readBytes() }
            assertArrayEquals(bytes, restored)

            val permissions = context.packageManager.getPackageInfo(
                context.packageName,
                PackageManager.GET_PERMISSIONS,
            ).requestedPermissions.orEmpty().toSet()
            assertFalse("android.permission.READ_EXTERNAL_STORAGE" in permissions)
            assertFalse("android.permission.WRITE_EXTERNAL_STORAGE" in permissions)
            assertFalse("android.permission.MANAGE_EXTERNAL_STORAGE" in permissions)
        } finally {
            context.contentResolver.delete(android.net.Uri.parse(stored.uri), null, null)
        }
    }

    @Test
    fun failedPendingPublishDeletesInvisibleCopyAndFailsAttempt() = runBlocking {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val backing = java.io.File(context.cacheDir, "pending-${System.nanoTime()}")
        var deleted = false
        val resolver = object : MediaStoreResolver {
            override fun insert(uri: Uri, values: ContentValues): Uri =
                Uri.parse("content://media/external_primary/downloads/1")
            override fun update(uri: Uri, values: ContentValues): Int = 0
            override fun delete(uri: Uri): Int {
                deleted = true
                backing.delete()
                return 1
            }
            override fun openOutputStream(uri: Uri, mode: String) = backing.outputStream()
            override fun openInputStream(uri: Uri) = backing.inputStream()
        }
        try {
            val failure = runCatching {
                MediaStoreProbeTargetStore(resolver).write("pending.bin", "application/octet-stream") {
                    it.write(byteArrayOf(1, 2, 3))
                }
            }.exceptionOrNull()
            assertTrue(failure is java.io.IOException)
            assertTrue(deleted)
            assertFalse(backing.exists())
        } finally {
            backing.delete()
        }
    }
}
