package com.wangzexiang.quncang.export

data class VolumeArtifact(
    val key: String,
    val byteLength: Long,
    val albumId: String? = null,
) {
    init {
        requireWellFormedUtf16(key, "Volume artifact key")
        albumId?.let { requireWellFormedUtf16(it, "Volume album ID") }
        require(key.isNotBlank() && byteLength >= 0)
    }

    override fun toString(): String = "VolumeArtifact(key=<redacted>, bytes=$byteLength, album=<redacted>)"
}

class PlannedVolume(
    val index: Int,
    artifacts: List<VolumeArtifact>,
    val payloadBytes: Long,
    /** Conservative upper bound used by ZIP-aware plans, including the per-volume reserve. */
    val estimatedArchiveBytes: Long = payloadBytes,
) {
    val artifacts: List<VolumeArtifact> = immutableSnapshot(artifacts)

    override fun equals(other: Any?): Boolean = other is PlannedVolume &&
        index == other.index && artifacts == other.artifacts && payloadBytes == other.payloadBytes &&
        estimatedArchiveBytes == other.estimatedArchiveBytes
    override fun hashCode(): Int =
        31 * (31 * (31 * index + artifacts.hashCode()) + payloadBytes.hashCode()) +
            estimatedArchiveBytes.hashCode()
    override fun toString(): String =
        "PlannedVolume(index=$index, artifacts=${artifacts.size}, payloadBytes=$payloadBytes, " +
            "estimatedArchiveBytes=$estimatedArchiveBytes)"
}

/**
 * Fail-closed upper bound for one independently extractable Zip64 volume.
 *
 * Commons Compress writes one raw DEFLATE stream and Zip64/data-descriptor structures per entry.
 * The zlib compressBound formula is used for content, then deliberately generous structural and
 * manifest reserves are added. [ZipResourceLimits.maximumArchiveBytes] remains the hard runtime
 * guard; this model prevents ordinary plans from reaching that guard in the first place.
 */
data class ZipVolumeBudget(
    val maximumArchiveBytes: Long,
    val manifestReserveBytes: Long = 2L * 1024 * 1024,
    val safetyMarginBytes: Long = 8L * 1024 * 1024,
    val maximumEntries: Int = 100_000,
) {
    init {
        require(maximumArchiveBytes > 0 && manifestReserveBytes >= 0 && safetyMarginBytes >= 0)
        require(maximumEntries > 0)
        require(manifestReserveBytes <= maximumArchiveBytes)
        require(safetyMarginBytes <= maximumArchiveBytes - manifestReserveBytes)
        require(baseReserveBytes < maximumArchiveBytes) { "ZIP volume has no payload capacity" }
    }

    val baseReserveBytes: Long
        get() = Math.addExact(Math.addExact(manifestReserveBytes, safetyMarginBytes), END_STRUCTURES_BYTES)

    fun estimatedEntryBytes(artifact: VolumeArtifact): Long {
        val nameBytes = artifact.key.toByteArray(Charsets.UTF_8).size.toLong()
        val content = compressBound(artifact.byteLength)
        val structures = Math.addExact(
            Math.addExact(PER_ENTRY_FIXED_BYTES, PER_ENTRY_MANIFEST_BYTES),
            Math.multiplyExact(nameBytes, 2L),
        )
        return Math.addExact(content, structures)
    }

    private fun compressBound(bytes: Long): Long {
        require(bytes >= 0)
        var result = bytes
        result = Math.addExact(result, bytes ushr 12)
        result = Math.addExact(result, bytes ushr 14)
        result = Math.addExact(result, bytes ushr 25)
        return Math.addExact(result, 13L)
    }

    private companion object {
        // Local header + Zip64 extra + data descriptor + central header + Zip64 extra.
        const val PER_ENTRY_FIXED_BYTES = 30L + 20L + 24L + 46L + 28L
        // Conservative JSON manifest record allowance in addition to the fixed manifest reserve.
        const val PER_ENTRY_MANIFEST_BYTES = 512L
        // Zip64 EOCD + locator + classic EOCD, with room for a bounded archive comment marker.
        const val END_STRUCTURES_BYTES = 56L + 20L + 22L + 256L
    }
}

class OversizedVolumeGroupException(
    val artifactCount: Int,
    val payloadBytes: Long,
    val estimatedArchiveBytes: Long,
    val maximumArchiveBytes: Long,
) : IllegalArgumentException("An indivisible artifact group exceeds one ZIP volume") {
    override fun toString(): String =
        "OversizedVolumeGroupException(artifacts=$artifactCount, payloadBytes=$payloadBytes, " +
            "estimatedArchiveBytes=$estimatedArchiveBytes, maximumArchiveBytes=$maximumArchiveBytes)"
}

class VolumePlanner(
    private val maximumPayloadBytes: Long,
    private val maximumEntries: Int = Int.MAX_VALUE,
    private val archiveBaseBytes: Long = 0L,
    private val artifactCost: (VolumeArtifact) -> Long = VolumeArtifact::byteLength,
) {
    init { require(maximumPayloadBytes > 0 && maximumEntries > 0 && archiveBaseBytes >= 0) }

    fun plan(input: List<VolumeArtifact>): List<PlannedVolume> {
        require(input.map(VolumeArtifact::key).toSet().size == input.size) { "Duplicate artifact identity" }
        val groups = mutableListOf<List<VolumeArtifact>>()
        val closedAlbums = mutableSetOf<String>()
        var index = 0
        while (index < input.size) {
            val first = input[index]
            if (first.albumId == null) {
                groups += listOf(first)
                index++
            } else {
                require(first.albumId !in closedAlbums) { "Album artifacts must be contiguous" }
                val group = mutableListOf<VolumeArtifact>()
                while (index < input.size && input[index].albumId == first.albumId) group += input[index++]
                groups += group
                closedAlbums += first.albumId
            }
        }

        val volumes = mutableListOf<PlannedVolume>()
        val current = mutableListOf<VolumeArtifact>()
        var currentBytes = 0L
        var currentCost = 0L
        fun flush() {
            if (current.isNotEmpty()) {
                volumes += PlannedVolume(
                    volumes.size + 1,
                    current.toList(),
                    currentBytes,
                    Math.addExact(archiveBaseBytes, currentCost),
                )
                current.clear(); currentBytes = 0; currentCost = 0
            }
        }
        groups.forEach { group ->
            val groupBytes = group.fold(0L) { total, artifact -> Math.addExact(total, artifact.byteLength) }
            val groupCost = group.fold(0L) { total, artifact ->
                Math.addExact(total, artifactCost(artifact).also { require(it >= 0) })
            }
            val groupArchiveBytes = Math.addExact(archiveBaseBytes, groupCost)
            if (groupArchiveBytes > maximumPayloadBytes || group.size > maximumEntries) {
                throw OversizedVolumeGroupException(
                    group.size, groupBytes, groupArchiveBytes, maximumPayloadBytes,
                )
            }
            if (current.isNotEmpty() &&
                (currentCost > maximumPayloadBytes - archiveBaseBytes - groupCost ||
                    current.size > maximumEntries - group.size)
            ) flush()
            current += group
            currentBytes += groupBytes
            currentCost += groupCost
        }
        flush()
        return volumes
    }

    companion object {
        fun forIndependentZipVolumes(budget: ZipVolumeBudget): VolumePlanner = VolumePlanner(
            maximumPayloadBytes = budget.maximumArchiveBytes,
            maximumEntries = budget.maximumEntries,
            archiveBaseBytes = budget.baseReserveBytes,
            artifactCost = budget::estimatedEntryBytes,
        )
    }
}
