package com.wangzexiang.quncang.storage

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class SpaceEstimatorTest {
    @Test fun arithmeticSaturatesInsteadOfWrapping() {
        assertEquals(Long.MAX_VALUE, saturatingAdd(Long.MAX_VALUE - 2, 9))
        assertEquals(Long.MAX_VALUE, saturatingMultiply(Long.MAX_VALUE / 2 + 1, 2))
    }

    @Test fun unknownMediaIsUnverifiedAndFolderOnlyIsTheDefault() {
        val estimate = SpaceEstimator().estimate(
            SpaceEstimateInput(SizedBytes(ByteCount(100), unknownItemCount = 1), messageCount = 2),
        )
        assertEquals(SizeKnowledge.UNVERIFIED, estimate.knowledge)
        assertEquals(OutputMode.FOLDER_ONLY, estimate.recommendedMode)
        assertEquals(2_148L, estimate.folderBytes.value)
        assertEquals(2_248L, estimate.folderOnlyPeakBytes.value)
    }

    @Test fun sameVolumeCombinesAppTemporaryAndSafTargetPeak() {
        val estimate = verifiedEstimate()
        val same = VolumeIdentity("test-volume", "same-secret-id")
        val result = SpaceReadinessEvaluator().evaluate(
            estimate,
            capacity(2_200, StorageDomain.APP_PRIVATE, same),
            capacity(2_200, StorageDomain.SAF_TARGET, same),
        )

        assertEquals(VolumeRelationship.SAME, result.volumeRelationship)
        assertEquals(2_248L, result.combinedSameVolumePeakBytes?.value)
        assertEquals(SpaceReadinessStatus.BLOCKED_INSUFFICIENT, result.status)
        assertFalse(result.canProceed)
    }

    @Test fun differentVolumesAreEvaluatedIndependently() {
        val estimate = verifiedEstimate()
        val result = SpaceReadinessEvaluator().evaluate(
            estimate,
            capacity(100, StorageDomain.APP_PRIVATE, VolumeIdentity("test-volume", "app")),
            capacity(2_148, StorageDomain.SAF_TARGET, VolumeIdentity("test-volume", "target")),
        )

        assertEquals(VolumeRelationship.DIFFERENT, result.volumeRelationship)
        assertEquals(SpaceReadinessStatus.READY, result.status)
        assertTrue(result.canProceed)
    }

    @Test fun unknownSizingOrUnprovableVolumeNeverBecomesReady() {
        val unverifiedEstimate = SpaceEstimator().estimate(
            SpaceEstimateInput(SizedBytes(ByteCount(100), unknownItemCount = 1), messageCount = 2),
        )
        val result = SpaceReadinessEvaluator().evaluate(
            unverifiedEstimate,
            capacity(10_000, StorageDomain.APP_PRIVATE, VolumeIdentity("app-device", "one")),
            capacity(10_000, StorageDomain.SAF_TARGET, VolumeIdentity("documents-root", "one")),
        )

        assertEquals(OutputMode.FOLDER_ONLY, result.outputMode)
        assertEquals(VolumeRelationship.UNVERIFIED, result.volumeRelationship)
        assertEquals(SpaceReadinessStatus.BLOCKED_UNVERIFIED, result.status)
        assertFalse(result.canProceed)
        assertFalse(VolumeIdentity("test", "secret-volume-123").toString().contains("secret-volume-123"))
    }

    private fun verifiedEstimate() = SpaceEstimator().estimate(
        SpaceEstimateInput(SizedBytes(ByteCount(100)), messageCount = 2),
    )

    private fun capacity(bytes: Long, domain: StorageDomain, volume: VolumeIdentity) =
        CapacityObservation.verified(bytes, "test", domain, volume)
}
