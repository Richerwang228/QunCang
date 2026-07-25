package com.wangzexiang.quncang.ui.result

import android.content.Intent
import com.wangzexiang.quncang.jobs.model.OutputArtifactKind
import java.util.concurrent.Executors
import kotlinx.coroutines.asCoroutineDispatcher
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Test

class VerifiedArtifactSharerDispatcherTest {
    @Test fun resolverWorkLeavesCallerThreadEvenWhenResolverDoesNotSuspend() = runTest {
        val callerThread = Thread.currentThread().name
        var resolverThread: String? = null
        val executor = Executors.newSingleThreadExecutor { runnable ->
            Thread(runnable, "verified-artifact-io")
        }
        val dispatcher = executor.asCoroutineDispatcher()
        try {
            val resolver = object : VerifiedArtifactResolutionGateway {
                override suspend fun resolveQuickSave(
                    accountLocalId: String,
                    jobId: String,
                    chatId: Long,
                    messageId: Long,
                ): VerifiedArtifactResolution {
                    // Intentionally CPU-synchronous: the sharer must move this whole call off Main.
                    resolverThread = Thread.currentThread().name
                    return VerifiedArtifactResolution.NotReady
                }

                override suspend fun resolveZip(
                    accountLocalId: String,
                    jobId: String,
                ): VerifiedArtifactResolution = VerifiedArtifactResolution.NotReady
            }
            val starter = object : PlatformIntentStarter {
                override fun start(intent: Intent): IntentLaunchResult = error("must not launch")
            }
            val sharer = VerifiedArtifactSharer(
                resolver = resolver,
                starter = starter,
                verificationDispatcher = dispatcher,
                launchDispatcher = dispatcher,
            )

            assertEquals(
                ArtifactShareResult.NotReady,
                sharer.shareQuickSave("account", "job", 1, 2),
            )
            assertEquals("verified-artifact-io", resolverThread)
            assertNotEquals(callerThread, resolverThread)
        } finally {
            dispatcher.close()
            executor.shutdownNow()
        }
    }

    @Test fun sharingAllVolumesRefusesTheWholeSetWhenAnyVolumeFailsVerification() = runTest {
        val checked = mutableListOf<String>()
        val resolver = object : VerifiedArtifactResolutionGateway {
            override suspend fun resolveQuickSave(
                accountLocalId: String, jobId: String, chatId: Long, messageId: Long,
            ) = VerifiedArtifactResolution.NotReady

            override suspend fun resolveZip(accountLocalId: String, jobId: String) =
                VerifiedArtifactResolution.NotReady

            override suspend fun resolveArchiveArtifact(
                accountLocalId: String,
                jobId: String,
                artifactKey: String,
                expectedKind: OutputArtifactKind,
            ): VerifiedArtifactResolution {
                checked += artifactKey
                return VerifiedArtifactResolution.IntegrityFailed
            }
        }
        val starter = PlatformIntentStarter { error("must not expose any URI") }
        val sharer = VerifiedArtifactSharer(
            resolver, starter,
            verificationDispatcher = kotlinx.coroutines.Dispatchers.Unconfined,
            launchDispatcher = kotlinx.coroutines.Dispatchers.Unconfined,
        )

        assertEquals(
            ArtifactShareResult.IntegrityFailed,
            sharer.shareArchiveVolumes("account", "job", listOf("volume-1", "volume-2")),
        )
        assertEquals(listOf("volume-1"), checked)
    }
}
