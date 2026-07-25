package com.wangzexiang.quncang.ui.result

import android.content.Intent
import android.net.Uri
import android.os.Looper
import androidx.test.ext.junit.runners.AndroidJUnit4
import java.util.concurrent.Executors
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.asCoroutineDispatcher
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import org.junit.runner.RunWith
import com.wangzexiang.quncang.jobs.model.OutputArtifactKind

@RunWith(AndroidJUnit4::class)
class VerifiedArtifactSharerInstrumentedTest {
    @Test fun verifiedContentUsesExactMimeStreamClipAndReadGrantWithoutSensitiveMetadata() = runTest {
        val uri = Uri.parse("content://media/external/file/21")
        val starter = RecordingStarter()
        val resolver = FakeResolver(
            VerifiedArtifactResolution.Verified(
                VerifiedArtifactTarget(uri, "application/pdf", "账单.pdf"),
            ),
        )
        val sharer = VerifiedArtifactSharer(resolver, starter)

        assertEquals(ArtifactShareResult.Shared, sharer.shareQuickSave("account-secret", "job-secret", 88, 99))
        val chooser = starter.intent!!
        val send = chooser.getParcelableExtra<Intent>(Intent.EXTRA_INTENT)!!
        assertEquals(Intent.ACTION_SEND, send.action)
        assertEquals("application/pdf", send.type)
        assertEquals(uri, send.getParcelableExtra(Intent.EXTRA_STREAM))
        assertEquals(uri, send.clipData!!.getItemAt(0).uri)
        assertTrue(send.flags and Intent.FLAG_GRANT_READ_URI_PERMISSION != 0)
        assertTrue(chooser.flags and Intent.FLAG_GRANT_READ_URI_PERMISSION != 0)
        assertNull(send.data)
        assertFalse(send.hasExtra(Intent.EXTRA_TEXT))
        assertFalse(send.hasExtra(Intent.EXTRA_SUBJECT))
        val serialized = chooser.toString() + chooser.extras.toString() + send.toString() + send.extras.toString()
        listOf("account-secret", "job-secret", "88", "99", "sha256", "file://", "/Users/").forEach {
            assertFalse("share intent leaked $it", serialized.contains(it))
        }
    }

    @Test fun everyUnverifiedResolutionFailsWithoutStartingAnIntent() = runTest {
        val failures = listOf(
            VerifiedArtifactResolution.WrongAccountOrMissing,
            VerifiedArtifactResolution.NotReady,
            VerifiedArtifactResolution.PermissionRequired,
            VerifiedArtifactResolution.SnapshotSpaceInsufficient,
            VerifiedArtifactResolution.IntegrityFailed,
            VerifiedArtifactResolution.ChangedDuringVerification,
        )
        failures.forEach { resolution ->
            val starter = RecordingStarter()
            val sharer = VerifiedArtifactSharer(
                FakeResolver(resolution), starter,
            )
            assertTrue(sharer.shareQuickSave("a", "j", 1, 2) !is ArtifactShareResult.Shared)
            assertNull(starter.intent)
        }
    }

    @Test fun fileUriOrInexactMimeIsRejectedEvenIfGatewayClaimsVerified() = runTest {
        val invalid = listOf(
            VerifiedArtifactTarget(Uri.parse("file:///private/item.pdf"), "application/pdf", "item.pdf"),
            VerifiedArtifactTarget(Uri.parse("content://safe/item"), "Application/PDF", "item.pdf"),
            VerifiedArtifactTarget(Uri.parse("content://safe/item"), "application/octet stream", "item.pdf"),
        )
        invalid.forEach { target ->
            val starter = RecordingStarter()
            val sharer = VerifiedArtifactSharer(
                FakeResolver(VerifiedArtifactResolution.Verified(target)), starter,
            )
            assertEquals(ArtifactShareResult.IntegrityFailed, sharer.shareZip("a", "j"))
            assertNull(starter.intent)
        }
    }

    @Test fun launcherFailureIsReportedWithoutTryingAnyFallbackFile() = runTest {
        val starter = RecordingStarter(IntentLaunchResult.NO_HANDLER)
        val sharer = VerifiedArtifactSharer(
            FakeResolver(
                VerifiedArtifactResolution.Verified(
                    VerifiedArtifactTarget(Uri.parse("content://safe/item"), "application/zip", "archive.zip"),
                ),
            ),
            starter,
        )
        assertEquals(ArtifactShareResult.NoHandler, sharer.shareZip("a", "j"))
        assertEquals(1, starter.calls)
    }

    @Test fun laterVolumeFailureDiscardsEarlierPrivateSnapshotsBeforeExposingAnyUri() = runTest {
        val discarded = mutableListOf<VerifiedArtifactTarget>()
        val activeSnapshots = mutableSetOf<VerifiedArtifactTarget>()
        val first = VerifiedArtifactTarget(
            Uri.parse("content://private.snapshot/one"), "application/zip", "one.zip",
        )
        val resolver = object : VerifiedArtifactResolutionGateway {
            override suspend fun resolveQuickSave(
                accountLocalId: String, jobId: String, chatId: Long, messageId: Long,
            ) = VerifiedArtifactResolution.NotReady
            override suspend fun resolveZip(accountLocalId: String, jobId: String) =
                VerifiedArtifactResolution.NotReady
            override suspend fun resolveArchiveArtifact(
                accountLocalId: String, jobId: String, artifactKey: String,
                expectedKind: OutputArtifactKind,
            ) = if (artifactKey == "one") {
                activeSnapshots += first
                VerifiedArtifactResolution.Verified(first)
            } else VerifiedArtifactResolution.IntegrityFailed
            override fun discardSnapshots(targets: List<VerifiedArtifactTarget>) {
                discarded += targets
                activeSnapshots -= targets.toSet()
            }
        }
        val starter = RecordingStarter()

        assertEquals(
            ArtifactShareResult.IntegrityFailed,
            VerifiedArtifactSharer(resolver, starter).shareArchiveVolumes("a", "j", listOf("one", "two")),
        )
        assertEquals(listOf(first), discarded)
        assertTrue(activeSnapshots.isEmpty())
        assertEquals(0, starter.calls)
    }

    @Test fun cancellationWhileResolvingThirdVolumeDiscardsEveryEarlierSnapshotAndPropagates() = runTest {
        val first = VerifiedArtifactTarget(
            Uri.parse("content://private.snapshot/one"), "application/zip", "one.zip",
        )
        val second = VerifiedArtifactTarget(
            Uri.parse("content://private.snapshot/two"), "application/zip", "two.zip",
        )
        val activeSnapshots = mutableSetOf<VerifiedArtifactTarget>()
        val discarded = mutableListOf<List<VerifiedArtifactTarget>>()
        val resolver = object : VerifiedArtifactResolutionGateway {
            override suspend fun resolveQuickSave(
                accountLocalId: String, jobId: String, chatId: Long, messageId: Long,
            ) = VerifiedArtifactResolution.NotReady
            override suspend fun resolveZip(accountLocalId: String, jobId: String) =
                VerifiedArtifactResolution.NotReady
            override suspend fun resolveArchiveArtifact(
                accountLocalId: String, jobId: String, artifactKey: String,
                expectedKind: OutputArtifactKind,
            ): VerifiedArtifactResolution = when (artifactKey) {
                "one" -> VerifiedArtifactResolution.Verified(first.also(activeSnapshots::add))
                "two" -> VerifiedArtifactResolution.Verified(second.also(activeSnapshots::add))
                else -> throw CancellationException("cancel third volume")
            }
            override fun discardSnapshots(targets: List<VerifiedArtifactTarget>) {
                discarded += targets
                activeSnapshots -= targets.toSet()
            }
        }

        try {
            VerifiedArtifactSharer(resolver, RecordingStarter())
                .shareArchiveVolumes("a", "j", listOf("one", "two", "three"))
            fail("CancellationException must propagate")
        } catch (expected: CancellationException) {
            assertEquals("cancel third volume", expected.message)
        }

        assertEquals(listOf(listOf(first), listOf(second)), discarded)
        assertTrue(activeSnapshots.isEmpty())
    }

    @Test fun chooserExceptionDiscardsEverySnapshotAndPropagates() = runTest {
        val targets = listOf(
            VerifiedArtifactTarget(
                Uri.parse("content://private.snapshot/one"), "application/zip", "one.zip",
            ),
            VerifiedArtifactTarget(
                Uri.parse("content://private.snapshot/two"), "application/zip", "two.zip",
            ),
        )
        val activeSnapshots = mutableSetOf<VerifiedArtifactTarget>()
        val discarded = mutableListOf<List<VerifiedArtifactTarget>>()
        val resolver = object : VerifiedArtifactResolutionGateway {
            override suspend fun resolveQuickSave(
                accountLocalId: String, jobId: String, chatId: Long, messageId: Long,
            ) = VerifiedArtifactResolution.NotReady
            override suspend fun resolveZip(accountLocalId: String, jobId: String) =
                VerifiedArtifactResolution.NotReady
            override suspend fun resolveArchiveArtifact(
                accountLocalId: String, jobId: String, artifactKey: String,
                expectedKind: OutputArtifactKind,
            ): VerifiedArtifactResolution {
                val target = targets[artifactKey.removePrefix("v").toInt() - 1]
                activeSnapshots += target
                return VerifiedArtifactResolution.Verified(target)
            }
            override fun discardSnapshots(targets: List<VerifiedArtifactTarget>) {
                discarded += targets
                activeSnapshots -= targets.toSet()
            }
        }
        val starter = PlatformIntentStarter { throw IllegalStateException("chooser crashed") }

        try {
            VerifiedArtifactSharer(resolver, starter)
                .shareArchiveVolumes("a", "j", listOf("v1", "v2"))
            fail("chooser exception must propagate")
        } catch (expected: IllegalStateException) {
            assertEquals("chooser crashed", expected.message)
        }

        assertEquals(targets.map(::listOf), discarded)
        assertTrue(activeSnapshots.isEmpty())
    }

    @Test fun verifiedVolumesUseOneSendMultipleIntentWithEveryReadGrant() = runTest {
        val first = Uri.parse("content://safe/volume-1")
        val second = Uri.parse("content://safe/volume-2")
        val starter = RecordingStarter()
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
                expectedKind: com.wangzexiang.quncang.jobs.model.OutputArtifactKind,
            ) = VerifiedArtifactResolution.Verified(
                VerifiedArtifactTarget(
                    if (artifactKey == "v1") first else second,
                    "application/zip",
                    if (artifactKey == "v1") "第1卷.zip" else "第2卷.zip",
                ),
            )
        }
        val sharer = VerifiedArtifactSharer(resolver, starter)

        assertEquals(ArtifactShareResult.Shared, sharer.shareArchiveVolumes("a", "j", listOf("v1", "v2")))
        val chooser = requireNotNull(starter.intent)
        val send = requireNotNull(chooser.getParcelableExtra<Intent>(Intent.EXTRA_INTENT))
        assertEquals(Intent.ACTION_SEND_MULTIPLE, send.action)
        assertEquals("application/zip", send.type)
        assertEquals(listOf(first, second), send.getParcelableArrayListExtra<Uri>(Intent.EXTRA_STREAM))
        assertEquals(2, send.clipData?.itemCount)
        assertTrue(send.flags and Intent.FLAG_GRANT_READ_URI_PERMISSION != 0)
    }

    @Test fun verificationRunsOffMainAndIntentLaunchReturnsToAndroidMain() = runTest {
        var resolverWasOnMain: Boolean? = null
        var launchWasOnMain: Boolean? = null
        val executor = Executors.newSingleThreadExecutor { runnable ->
            Thread(runnable, "verified-artifact-io-test")
        }
        val verificationDispatcher = executor.asCoroutineDispatcher()
        try {
            val resolver = object : VerifiedArtifactResolutionGateway {
                override suspend fun resolveQuickSave(
                    accountLocalId: String, jobId: String, chatId: Long, messageId: Long,
                ): VerifiedArtifactResolution {
                    resolverWasOnMain = Looper.myLooper() == Looper.getMainLooper()
                    return VerifiedArtifactResolution.Verified(
                        VerifiedArtifactTarget(
                            Uri.parse("content://safe/item"), "application/pdf", "item.pdf",
                        ),
                    )
                }

                override suspend fun resolveZip(accountLocalId: String, jobId: String) =
                    VerifiedArtifactResolution.NotReady
            }
            val starter = PlatformIntentStarter {
                launchWasOnMain = Looper.myLooper() == Looper.getMainLooper()
                IntentLaunchResult.STARTED
            }
            val sharer = VerifiedArtifactSharer(
                resolver = resolver,
                starter = starter,
                verificationDispatcher = verificationDispatcher,
            )

            assertEquals(ArtifactShareResult.Shared, sharer.shareQuickSave("a", "j", 1, 2))
            assertEquals(false, resolverWasOnMain)
            assertEquals(true, launchWasOnMain)
        } finally {
            verificationDispatcher.close()
            executor.shutdownNow()
        }
    }

    private class FakeResolver(private val result: VerifiedArtifactResolution) :
        VerifiedArtifactResolutionGateway {
        override suspend fun resolveQuickSave(
            accountLocalId: String, jobId: String, chatId: Long, messageId: Long,
        ) = result
        override suspend fun resolveZip(accountLocalId: String, jobId: String) = result
    }

    private class RecordingStarter(
        private val result: IntentLaunchResult = IntentLaunchResult.STARTED,
    ) : PlatformIntentStarter {
        var intent: Intent? = null
        var calls = 0
        override fun start(intent: Intent): IntentLaunchResult {
            calls++
            this.intent = intent
            return result
        }
    }
}
