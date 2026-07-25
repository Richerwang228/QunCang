package com.wangzexiang.quncang.background

import java.nio.file.Files
import org.junit.Assert.assertFalse
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlinx.coroutines.async
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.test.runTest

class PrivateArchiveTempStoreTest {
    @Test
    fun deletesOnlyRequestedPrivateJobTree() {
        val files = Files.createTempDirectory("archive-files").toFile()
        val outside = Files.createTempFile("archive-result", ".zip").toFile()
        val store = PrivateArchiveTempStore(files)
        val requested = store.jobDirectory("job-1", create = true)
        requested.resolve("nested").mkdirs()
        requested.resolve("nested/media.part").writeText("private")
        val other = store.jobDirectory("job-2", create = true)
        other.resolve("keep.part").writeText("keep")

        assertTrue(store.deleteJob("job-1"))

        assertFalse(requested.exists())
        assertTrue(other.resolve("keep.part").isFile)
        assertTrue(outside.isFile)
    }

    @Test
    fun rejectsTraversalAndSymlinkWithoutTouchingTarget() {
        val files = Files.createTempDirectory("archive-files").toFile()
        val outside = Files.createTempDirectory("archive-output").toFile()
        val result = outside.resolve("result.zip").apply { writeText("published") }
        val store = PrivateArchiveTempStore(files)

        assertThrows(IllegalArgumentException::class.java) { store.deleteJob("../archive-output") }
        val job = store.jobDirectory("job-safe", create = true)
        Files.createSymbolicLink(job.resolve("result-link").toPath(), result.toPath())

        assertThrows(IllegalStateException::class.java) { store.deleteJob("job-safe") }
        assertTrue(result.isFile)
        assertTrue(job.exists())
    }

    @Test
    fun rootSymlinkFailsClosed() {
        val files = Files.createTempDirectory("archive-files").toFile()
        val outside = Files.createTempDirectory("archive-other").toFile()
        Files.createSymbolicLink(files.resolve(PrivateArchiveTempStore.DIRECTORY_NAME).toPath(), outside.toPath())

        assertThrows(IllegalStateException::class.java) {
            PrivateArchiveTempStore(files).deleteJob("job-1")
        }
        assertTrue(outside.exists())
    }

    @Test
    fun leaseLossStopsBeforeContinuingTreeDeletion() {
        val files = Files.createTempDirectory("archive-files").toFile()
        val store = PrivateArchiveTempStore(files)
        val job = store.jobDirectory("job-lease", create = true)
        repeat(5) { job.resolve("$it.part").writeText("private") }
        var checks = 0

        assertThrows(IllegalStateException::class.java) {
            store.deleteJob("job-lease") { ++checks <= 2 }
        }

        assertTrue(job.exists())
        assertTrue(job.listFiles().orEmpty().isNotEmpty())
    }

    @Test
    fun exportAndCleanupForSameJobCannotInterleaveInProcess() = runTest {
        val entered = CompletableDeferred<Unit>()
        val release = CompletableDeferred<Unit>()
        val order = mutableListOf<String>()
        val export = async {
            PrivateArchiveJobLocks.withJob("job-lock") {
                order += "export-start"
                entered.complete(Unit)
                release.await()
                order += "export-end"
            }
        }
        entered.await()
        val cleanup = async {
            PrivateArchiveJobLocks.withJob("job-lock") { order += "cleanup" }
        }
        testScheduler.runCurrent()
        assertTrue("cleanup" !in order)
        release.complete(Unit)
        export.await()
        cleanup.await()
        assertTrue(order == listOf("export-start", "export-end", "cleanup"))
    }
}
