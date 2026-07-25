package com.wangzexiang.quncang.storage

@JvmInline
value class ByteCount(val value: Long) : Comparable<ByteCount> {
    init { require(value >= 0) { "byte count must not be negative" } }
    override fun compareTo(other: ByteCount): Int = value.compareTo(other.value)
    operator fun plus(other: ByteCount): ByteCount = ByteCount(saturatingAdd(value, other.value))
    operator fun times(multiplier: Long): ByteCount = ByteCount(saturatingMultiply(value, multiplier))

    companion object {
        val ZERO = ByteCount(0)
        val MAX = ByteCount(Long.MAX_VALUE)
    }
}

fun saturatingAdd(left: Long, right: Long): Long {
    require(left >= 0 && right >= 0)
    return if (Long.MAX_VALUE - left < right) Long.MAX_VALUE else left + right
}

fun saturatingMultiply(value: Long, multiplier: Long): Long {
    require(value >= 0 && multiplier >= 0)
    if (value == 0L || multiplier == 0L) return 0
    return if (value > Long.MAX_VALUE / multiplier) Long.MAX_VALUE else value * multiplier
}

enum class SizeKnowledge { VERIFIED, UNVERIFIED, UNKNOWN }

data class SizedBytes(
    val knownBytes: ByteCount,
    val unknownItemCount: Long = 0,
) {
    init { require(unknownItemCount >= 0) }
    val knowledge: SizeKnowledge
        get() = if (unknownItemCount == 0L) SizeKnowledge.VERIFIED else SizeKnowledge.UNVERIFIED

    operator fun plus(other: SizedBytes): SizedBytes = SizedBytes(
        knownBytes + other.knownBytes,
        saturatingAdd(unknownItemCount, other.unknownItemCount),
    )
}

enum class CapacityKnowledge { VERIFIED, UNVERIFIED }

enum class StorageDomain { APP_PRIVATE, SAF_TARGET, UNKNOWN }

/** An opaque identity. Identities are comparable only inside the same provider-defined namespace. */
data class VolumeIdentity(
    val namespace: String,
    val stableValue: String,
) {
    init {
        require(namespace.isNotBlank())
        require(stableValue.isNotBlank())
    }

    override fun toString(): String = "VolumeIdentity(namespace=$namespace, value=<redacted>)"
}

enum class VolumeRelationship { SAME, DIFFERENT, UNVERIFIED }

fun volumeRelationship(left: VolumeIdentity?, right: VolumeIdentity?): VolumeRelationship = when {
    left == null || right == null -> VolumeRelationship.UNVERIFIED
    left.namespace != right.namespace -> VolumeRelationship.UNVERIFIED
    left.stableValue == right.stableValue -> VolumeRelationship.SAME
    else -> VolumeRelationship.DIFFERENT
}

data class CapacityObservation(
    val availableBytes: ByteCount?,
    val knowledge: CapacityKnowledge,
    val source: String,
    val domain: StorageDomain = StorageDomain.UNKNOWN,
    val volumeIdentity: VolumeIdentity? = null,
) {
    init {
        require(source.isNotBlank())
        require((knowledge == CapacityKnowledge.VERIFIED) == (availableBytes != null))
    }

    companion object {
        fun unverified(
            source: String,
            domain: StorageDomain = StorageDomain.UNKNOWN,
            volumeIdentity: VolumeIdentity? = null,
        ) = CapacityObservation(null, CapacityKnowledge.UNVERIFIED, source, domain, volumeIdentity)

        fun verified(
            bytes: Long,
            source: String,
            domain: StorageDomain = StorageDomain.UNKNOWN,
            volumeIdentity: VolumeIdentity? = null,
        ): CapacityObservation {
            require(bytes >= 0) { "verified capacity must not be negative" }
            return CapacityObservation(ByteCount(bytes), CapacityKnowledge.VERIFIED, source, domain, volumeIdentity)
        }
    }

    override fun toString(): String =
        "CapacityObservation(availableBytes=$availableBytes, knowledge=$knowledge, source=$source, " +
            "domain=$domain, volumeIdentity=$volumeIdentity)"
}

enum class OutputMode { FOLDER_ONLY, FOLDER_AND_ZIP }

data class SpaceEstimateInput(
    val media: SizedBytes,
    val messageCount: Long,
    val metadataBytesPerMessage: ByteCount = ByteCount(1_024),
) {
    init { require(messageCount >= 0) }
}

data class SpaceEstimate(
    val media: SizedBytes,
    val metadataBytes: ByteCount,
    val temporaryBytes: ByteCount,
    val folderBytes: ByteCount,
    val zipBytes: ByteCount,
    val folderOnlyPeakBytes: ByteCount,
    val folderAndZipPeakBytes: ByteCount,
    val knowledge: SizeKnowledge,
    /** Conservative pilot default. ZIP can be explicitly selected after verified capacity checks. */
    val recommendedMode: OutputMode = OutputMode.FOLDER_ONLY,
)

class SpaceEstimator(
    private val zipOverheadPerItem: ByteCount = ByteCount(512),
) {
    fun estimate(input: SpaceEstimateInput): SpaceEstimate {
        val metadata = input.metadataBytesPerMessage * input.messageCount
        val zipOverhead = zipOverheadPerItem * input.messageCount
        val folder = input.media.knownBytes + metadata
        val temporary = input.media.knownBytes
        val zip = input.media.knownBytes + metadata + zipOverhead
        return SpaceEstimate(
            media = input.media,
            metadataBytes = metadata,
            temporaryBytes = temporary,
            folderBytes = folder,
            zipBytes = zip,
            folderOnlyPeakBytes = temporary + folder,
            folderAndZipPeakBytes = temporary + folder + zip,
            knowledge = input.media.knowledge,
        )
    }
}

enum class SpaceReadinessStatus { READY, BLOCKED_INSUFFICIENT, BLOCKED_UNVERIFIED }

data class SpaceReadiness(
    val status: SpaceReadinessStatus,
    val outputMode: OutputMode,
    val volumeRelationship: VolumeRelationship,
    val appTemporaryBytes: ByteCount,
    val targetOutputBytes: ByteCount,
    val combinedSameVolumePeakBytes: ByteCount?,
) {
    val canProceed: Boolean get() = status == SpaceReadinessStatus.READY
}

/**
 * Production gate for export startup. It never turns unknown sizes, capacities, or volume
 * relationships into a successful readiness result.
 */
class SpaceReadinessEvaluator {
    fun evaluate(
        estimate: SpaceEstimate,
        appCapacity: CapacityObservation,
        targetCapacity: CapacityObservation,
        outputMode: OutputMode = OutputMode.FOLDER_ONLY,
    ): SpaceReadiness {
        require(appCapacity.domain == StorageDomain.APP_PRIVATE)
        require(targetCapacity.domain == StorageDomain.SAF_TARGET)
        val relationship = volumeRelationship(appCapacity.volumeIdentity, targetCapacity.volumeIdentity)
        val targetOutput = when (outputMode) {
            OutputMode.FOLDER_ONLY -> estimate.folderBytes
            OutputMode.FOLDER_AND_ZIP -> estimate.folderBytes + estimate.zipBytes
        }
        val combined = if (relationship == VolumeRelationship.SAME) {
            estimate.temporaryBytes + targetOutput
        } else null
        val base = SpaceReadiness(
            status = SpaceReadinessStatus.BLOCKED_UNVERIFIED,
            outputMode = outputMode,
            volumeRelationship = relationship,
            appTemporaryBytes = estimate.temporaryBytes,
            targetOutputBytes = targetOutput,
            combinedSameVolumePeakBytes = combined,
        )
        if (estimate.knowledge != SizeKnowledge.VERIFIED ||
            appCapacity.knowledge != CapacityKnowledge.VERIFIED ||
            targetCapacity.knowledge != CapacityKnowledge.VERIFIED ||
            relationship == VolumeRelationship.UNVERIFIED
        ) return base

        val appAvailable = requireNotNull(appCapacity.availableBytes)
        val targetAvailable = requireNotNull(targetCapacity.availableBytes)
        val enough = when (relationship) {
            VolumeRelationship.SAME -> requireNotNull(combined) <= minOf(appAvailable, targetAvailable)
            VolumeRelationship.DIFFERENT ->
                estimate.temporaryBytes <= appAvailable && targetOutput <= targetAvailable
            VolumeRelationship.UNVERIFIED -> false
        }
        return base.copy(
            status = if (enough) SpaceReadinessStatus.READY else SpaceReadinessStatus.BLOCKED_INSUFFICIENT,
        )
    }
}
