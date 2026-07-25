package com.wangzexiang.quncang.probe

import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.wangzexiang.quncang.integrity.ProbeOutcome
import com.wangzexiang.quncang.integrity.ProbeOutcomeStatus
import com.wangzexiang.quncang.integrity.ProbeSampleKind
import com.wangzexiang.quncang.integrity.ProbeStage
import java.io.File
import org.junit.Assert.assertEquals
import org.junit.Test
import org.junit.runner.RunWith

/** Creates a non-sensitive snapshot used by scripts/verify-gate-c-force-stop.sh. */
@RunWith(AndroidJUnit4::class)
class GateForceStopSeedTest {
    @Test
    fun seedSyntheticSnapshotForForceStopVerification() {
        if (InstrumentationRegistry.getArguments().getString("forceStopSeed") != "true") return
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val record = ProbeRecord(
            1,
            ProbeSampleKind.VIEWED_ORIGINAL_PHOTO,
            ProbeStage.S0_ENVIRONMENT,
            false,
            "synthetic-force-stop-identity",
            ProbeOutcome(
                ProbeSampleKind.VIEWED_ORIGINAL_PHOTO,
                ProbeStage.S0_ENVIRONMENT,
                ProbeOutcomeStatus.INCONCLUSIVE,
            ),
            null,
            ViewerOpenState.NOT_REQUIRED,
        )
        val store = AtomicJsonProbeSessionStore(File(context.filesDir, "gate-c"))
        store.save(ProbeSessionSnapshot(listOf(record), nextId = 2))
        assertEquals(1, AtomicJsonProbeSessionStore(File(context.filesDir, "gate-c")).load().records.size)
    }
}
