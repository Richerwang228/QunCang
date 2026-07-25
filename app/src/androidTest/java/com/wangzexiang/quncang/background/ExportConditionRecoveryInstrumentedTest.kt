package com.wangzexiang.quncang.background

import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.work.NetworkType
import com.wangzexiang.quncang.jobs.model.NetworkPolicy
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class ExportConditionRecoveryInstrumentedTest {
    @Test fun batchWakeRequiresWifiAndChargingOnEverySupportedApi() {
        val constraints = ExportRecoveryWorker.conditionConstraints(
            NetworkPolicy.UNMETERED, requiresCharging = true,
        )
        assertEquals(NetworkType.UNMETERED, constraints.requiredNetworkType)
        assertTrue(constraints.requiresCharging())
    }

    @Test fun quickSaveWakeUsesAnyConnectedNetworkWithoutCharging() {
        val constraints = ExportRecoveryWorker.conditionConstraints(
            NetworkPolicy.ANY, requiresCharging = false,
        )
        assertEquals(NetworkType.CONNECTED, constraints.requiredNetworkType)
        assertFalse(constraints.requiresCharging())
    }

    @Test fun conditionWakeIdentityIsStablePerJobGenerationAndChangesForStaleGeneration() {
        val current = ExportRecoveryWorker.conditionWorkName("job-a", 4)
        assertEquals(current, ExportRecoveryWorker.conditionWorkName("job-a", 4))
        assertTrue(current != ExportRecoveryWorker.conditionWorkName("job-a", 3))
        assertTrue(current != ExportRecoveryWorker.conditionWorkName("job-b", 4))
    }
}
