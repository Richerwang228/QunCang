package com.wangzexiang.quncang.probe

import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.wangzexiang.quncang.integrity.ProbeOutcome
import com.wangzexiang.quncang.integrity.ProbeOutcomeStatus
import com.wangzexiang.quncang.integrity.ProbeSampleKind
import com.wangzexiang.quncang.integrity.ProbeStage
import java.io.File
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class ProbeSessionStoreAndroidTest {
    @Test
    fun androidRuntimeAtomicallyRestoresAllFortyEightItems() {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val directory = File(context.cacheDir, "probe-state-test-${System.nanoTime()}")
        try {
            val records = List(48) { index ->
                val id = index + 1L
                val sample = if (index < 18) {
                    ProbeSampleKind.entries[index / 3]
                } else ProbeSampleKind.CONTINUOUS_MEDIA
                val stage = if (index < 18) ProbeStage.entries[index % 3]
                else ProbeStage.S2_PROTECTED_DOWNLOAD
                ProbeRecord(
                    id,
                    sample,
                    stage,
                    false,
                    "canonical-$id",
                    ProbeOutcome(sample, stage, ProbeOutcomeStatus.INCONCLUSIVE),
                    null,
                    when (id) {
                        47L -> ViewerOpenState.FIRST_LAUNCHED
                        48L -> ViewerOpenState.SECOND_LAUNCHED
                        else -> ViewerOpenState.NOT_REQUIRED
                    },
                )
            }
            AtomicJsonProbeSessionStore(directory).save(
                ProbeSessionSnapshot(records, 49, 47, 48),
            )
            val restored = AtomicJsonProbeSessionStore(directory).load()
            assertEquals(48, restored.records.size)
            assertEquals(49L, restored.nextId)
            assertEquals(47L, restored.pendingOfflineRecordId)
            assertEquals(48L, restored.pendingRestartRecordId)
            assertEquals(ViewerOpenState.SECOND_LAUNCHED, restored.records.last().viewerOpenState)
            assertFalse(File(directory, "gate-c-session.json.tmp").exists())
        } finally {
            directory.deleteRecursively()
        }
    }
}
