package com.wangzexiang.quncang.jobs.model

/** Stable persisted discriminator for routing a durable job to its output pipeline. */
enum class JobPurpose(override val wireCode: String) : StableWireCode {
    ARCHIVE("ARCHIVE"),
    QUICK_SAVE("QUICK_SAVE"),
    UNKNOWN("UNKNOWN");

    companion object {
        fun fromWire(value: String): JobPurpose =
            entries.firstOrNull { it.wireCode == value } ?: UNKNOWN
    }
}
