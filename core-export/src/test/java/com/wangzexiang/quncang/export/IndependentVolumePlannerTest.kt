package com.wangzexiang.quncang.export

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class IndependentVolumePlannerTest {
    @Test
    fun zipAwarePlanIncludesReserveAndDeflateAndStructureUpperBounds() {
        val budget = ZipVolumeBudget(
            maximumArchiveBytes = 4_000,
            manifestReserveBytes = 200,
            safetyMarginBytes = 100,
            maximumEntries = 10,
        )
        val artifact = VolumeArtifact("images/a.jpg", 1_000)

        val volume = VolumePlanner.forIndependentZipVolumes(budget).plan(listOf(artifact)).single()

        assertEquals(1_000L, volume.payloadBytes)
        assertEquals(
            Math.addExact(budget.baseReserveBytes, budget.estimatedEntryBytes(artifact)),
            volume.estimatedArchiveBytes,
        )
        assertTrue(volume.estimatedArchiveBytes > volume.payloadBytes)
        assertTrue(volume.estimatedArchiveBytes <= budget.maximumArchiveBytes)
    }

    @Test
    fun zipAwarePlanUsesArchiveCostRatherThanRawPayloadAtBoundary() {
        val budget = ZipVolumeBudget(
            maximumArchiveBytes = 2_000,
            manifestReserveBytes = 100,
            safetyMarginBytes = 100,
            maximumEntries = 10,
        )
        val artifacts = listOf(
            VolumeArtifact("files/a.bin", 700),
            VolumeArtifact("files/b.bin", 700),
        )

        val volumes = VolumePlanner.forIndependentZipVolumes(budget).plan(artifacts)

        assertEquals(2, volumes.size)
        assertEquals(listOf("files/a.bin"), volumes[0].artifacts.map(VolumeArtifact::key))
        assertEquals(listOf("files/b.bin"), volumes[1].artifacts.map(VolumeArtifact::key))
        assertTrue(volumes.all { it.estimatedArchiveBytes <= budget.maximumArchiveBytes })
    }

    @Test
    fun oversizedSingleItemAndAlbumFailWithTypedNonLeakingResult() {
        val budget = ZipVolumeBudget(
            maximumArchiveBytes = 2_000,
            manifestReserveBytes = 100,
            safetyMarginBytes = 100,
        )
        val planner = VolumePlanner.forIndependentZipVolumes(budget)

        val single = runCatching { planner.plan(listOf(VolumeArtifact("secret/name.bin", 2_000))) }
            .exceptionOrNull() as OversizedVolumeGroupException
        assertEquals(1, single.artifactCount)
        assertTrue(!single.toString().contains("secret"))

        val album = runCatching {
            planner.plan(
                listOf(
                    VolumeArtifact("images/one.jpg", 600, "private-album"),
                    VolumeArtifact("images/two.jpg", 600, "private-album"),
                ),
            )
        }.exceptionOrNull() as OversizedVolumeGroupException
        assertEquals(2, album.artifactCount)
        assertTrue(!album.toString().contains("private-album"))
    }

    @Test
    fun entryLimitKeepsAlbumIndivisibleAndPlanIsDeterministic() {
        val budget = ZipVolumeBudget(
            maximumArchiveBytes = 20_000,
            manifestReserveBytes = 100,
            safetyMarginBytes = 100,
            maximumEntries = 2,
        )
        val input = listOf(
            VolumeArtifact("a", 1),
            VolumeArtifact("b", 1, "album"),
            VolumeArtifact("c", 1, "album"),
        )
        val planner = VolumePlanner.forIndependentZipVolumes(budget)

        val first = planner.plan(input)
        val second = planner.plan(input)

        assertEquals(first, second)
        assertEquals(listOf("a"), first[0].artifacts.map(VolumeArtifact::key))
        assertEquals(listOf("b", "c"), first[1].artifacts.map(VolumeArtifact::key))
    }

    @Test(expected = ArithmeticException::class)
    fun zipCostOverflowFailsClosed() {
        val budget = ZipVolumeBudget(
            maximumArchiveBytes = Long.MAX_VALUE,
            manifestReserveBytes = 0,
            safetyMarginBytes = 0,
        )
        budget.estimatedEntryBytes(VolumeArtifact("large", Long.MAX_VALUE))
    }
}
