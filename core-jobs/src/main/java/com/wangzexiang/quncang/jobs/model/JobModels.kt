package com.wangzexiang.quncang.jobs.model

interface StableWireCode { val wireCode: String }

private fun <T : StableWireCode> decodeWire(
    wireCode: String,
    values: Array<T>,
    unknown: T,
): T = values.firstOrNull { it.wireCode == wireCode } ?: unknown

enum class JobState(override val wireCode: String) : StableWireCode {
    CREATED("CREATED"),
    SCANNING("SCANNING"),
    PROBING("PROBING"),
    READY("READY"),
    DOWNLOADING("DOWNLOADING"),
    VERIFYING("VERIFYING"),
    WRITING_OUTPUT("WRITING_OUTPUT"),
    ZIPPING("ZIPPING"),
    VERIFYING_ZIP("VERIFYING_ZIP"),
    PAUSED_USER("PAUSED_USER"),
    PAUSED_AUTH("PAUSED_AUTH"),
    PAUSED_PERMISSION("PAUSED_PERMISSION"),
    PAUSED_RESOURCE("PAUSED_RESOURCE"),
    INTERRUPTED("INTERRUPTED"),
    COMPLETED("COMPLETED"),
    PARTIAL("PARTIAL"),
    FAILED("FAILED"),
    CANCELLED("CANCELLED"),
    UNKNOWN("UNKNOWN");

    companion object { fun fromWire(value: String) = decodeWire(value, entries.toTypedArray(), UNKNOWN) }
}

enum class DownloadItemState(override val wireCode: String) : StableWireCode {
    PENDING("PENDING"),
    DOWNLOADING("DOWNLOADING"),
    DOWNLOADED("DOWNLOADED"),
    VERIFIED("VERIFIED"),
    COPIED("COPIED"),
    PACKED("PACKED"),
    RETRY_WAIT("RETRY_WAIT"),
    PARTIAL("PARTIAL"),
    MISSING("MISSING"),
    FAILED("FAILED"),
    UNKNOWN("UNKNOWN");

    companion object { fun fromWire(value: String) = decodeWire(value, entries.toTypedArray(), UNKNOWN) }
}

enum class MessageItemState(override val wireCode: String) : StableWireCode {
    INDEXED("INDEXED"), OUTPUT_PENDING("OUTPUT_PENDING"), EXPORTED("EXPORTED"),
    SKIPPED("SKIPPED"), FAILED("FAILED"), UNKNOWN("UNKNOWN");
    companion object { fun fromWire(value: String) = decodeWire(value, entries.toTypedArray(), UNKNOWN) }
}

enum class SenderKind(override val wireCode: String) : StableWireCode {
    USER("USER"), CHAT("CHAT"), CHANNEL("CHANNEL"), ANONYMOUS("ANONYMOUS"),
    DELETED("DELETED"), UNKNOWN("UNKNOWN");
    companion object { fun fromWire(value: String) = decodeWire(value, entries.toTypedArray(), UNKNOWN) }
}

enum class ArchiveMessageType(override val wireCode: String) : StableWireCode {
    TEXT("TEXT"), PHOTO("PHOTO"), VIDEO("VIDEO"), DOCUMENT("DOCUMENT"),
    OTHER("OTHER"), UNKNOWN("UNKNOWN");
    companion object { fun fromWire(value: String) = decodeWire(value, entries.toTypedArray(), UNKNOWN) }
}

enum class FailureCode(override val wireCode: String) : StableWireCode {
    NETWORK("NETWORK"), RATE_LIMITED("RATE_LIMITED"), STORAGE_FULL("STORAGE_FULL"),
    STORAGE_PERMISSION("STORAGE_PERMISSION"), SOURCE_MISSING("SOURCE_MISSING"),
    DOWNLOAD_INCOMPLETE("DOWNLOAD_INCOMPLETE"), INTEGRITY_FAILED("INTEGRITY_FAILED"),
    OUTPUT_FAILED("OUTPUT_FAILED"), INTERNAL("INTERNAL"), UNKNOWN("UNKNOWN");
    companion object { fun fromWire(value: String) = decodeWire(value, entries.toTypedArray(), UNKNOWN) }
}

enum class JobEventType(override val wireCode: String) : StableWireCode {
    CREATED("CREATED"), STATE_CHANGED("STATE_CHANGED"), PAGE_CHECKPOINTED("PAGE_CHECKPOINTED"),
    ITEM_CHECKPOINTED("ITEM_CHECKPOINTED"),
    RECOVERED_AFTER_INTERRUPTION("RECOVERED_AFTER_INTERRUPTION"),
    PERMISSION_REQUIRED("PERMISSION_REQUIRED"), RETRY_SCHEDULED("RETRY_SCHEDULED"),
    UNKNOWN("UNKNOWN");
    companion object { fun fromWire(value: String) = decodeWire(value, entries.toTypedArray(), UNKNOWN) }
}

/** Stable persisted execution codes used by every Android backend. */
enum class ExecutionBackend(override val wireCode: String) : StableWireCode {
    NONE("NONE"), USER_INITIATED_JOB("USER_INITIATED_JOB"),
    DATA_SYNC_FOREGROUND_SERVICE("DATA_SYNC_FOREGROUND_SERVICE"),
    RECOVERY_WORK("RECOVERY_WORK"), UNKNOWN("UNKNOWN");
    companion object { fun fromWire(value: String) = decodeWire(value, entries.toTypedArray(), UNKNOWN) }
}

enum class RequestedAction(override val wireCode: String) : StableWireCode {
    NONE("NONE"), PAUSE("PAUSE"), RESUME("RESUME"), CANCEL("CANCEL"), UNKNOWN("UNKNOWN");
    companion object { fun fromWire(value: String) = decodeWire(value, entries.toTypedArray(), UNKNOWN) }
}

enum class NetworkPolicy(override val wireCode: String) : StableWireCode {
    ANY("ANY"), UNMETERED("UNMETERED"), UNKNOWN("UNKNOWN");
    companion object { fun fromWire(value: String) = decodeWire(value, entries.toTypedArray(), UNKNOWN) }
}

/** Immutable packaging choice captured by an archive job at creation time. */
enum class ZipPackagingPolicy(override val wireCode: String) : StableWireCode {
    SINGLE_ZIP("SINGLE_ZIP"),
    INDEPENDENT_VOLUMES("INDEPENDENT_VOLUMES"),
    UNKNOWN("UNKNOWN");

    companion object { fun fromWire(value: String) = decodeWire(value, entries.toTypedArray(), UNKNOWN) }
}

/** Durable lifecycle of one independently extractable ZIP volume. */
enum class ArchiveVolumeState(override val wireCode: String) : StableWireCode {
    PLANNED("PLANNED"), WRITING("WRITING"), PUBLISHED("PUBLISHED"),
    VERIFIED("VERIFIED"), FAILED("FAILED"), UNKNOWN("UNKNOWN");

    companion object { fun fromWire(value: String) = decodeWire(value, entries.toTypedArray(), UNKNOWN) }
}

enum class ResourcePauseReason(override val wireCode: String) : StableWireCode {
    NETWORK_POLICY("NETWORK_POLICY"), CHARGING_REQUIRED("CHARGING_REQUIRED"),
    THERMAL("THERMAL"), STORAGE("STORAGE"), GATE_EVIDENCE_EXPIRED("GATE_EVIDENCE_EXPIRED"),
    BACKEND_STOPPED("BACKEND_STOPPED"), AUTH_REQUIRED("AUTH_REQUIRED"),
    PERMISSION_REQUIRED("PERMISSION_REQUIRED"), EXECUTION_DEADLINE("EXECUTION_DEADLINE"),
    UNKNOWN("UNKNOWN");
    companion object { fun fromWire(value: String) = decodeWire(value, entries.toTypedArray(), UNKNOWN) }
}

enum class ExecutionStopReason(override val wireCode: String) : StableWireCode {
    USER_PAUSED("USER_PAUSED"), USER_CANCELLED("USER_CANCELLED"),
    CONSTRAINTS("CONSTRAINTS"), PREEMPTED("PREEMPTED"), PROCESS_STOPPED("PROCESS_STOPPED"),
    LEASE_LOST("LEASE_LOST"), COMPLETED("COMPLETED"), FAILED("FAILED"), UNKNOWN("UNKNOWN");
    companion object { fun fromWire(value: String) = decodeWire(value, entries.toTypedArray(), UNKNOWN) }
}

enum class ProtectedGateStatus(override val wireCode: String) : StableWireCode {
    NOT_REQUIRED("NOT_REQUIRED"), REQUIRED("REQUIRED"), APPROVED("APPROVED"),
    REVOKED("REVOKED"), UNKNOWN("UNKNOWN");
    companion object { fun fromWire(value: String) = decodeWire(value, entries.toTypedArray(), UNKNOWN) }
}

enum class OutputArtifactKind(override val wireCode: String) : StableWireCode {
    MEDIA("MEDIA"), MESSAGES_HTML("MESSAGES_HTML"), MESSAGES_JSON("MESSAGES_JSON"),
    MANIFEST("MANIFEST"), REPORT("REPORT"), ZIP("ZIP"), OTHER("OTHER"), UNKNOWN("UNKNOWN");
    companion object { fun fromWire(value: String) = decodeWire(value, entries.toTypedArray(), UNKNOWN) }
}

enum class OutputArtifactPhase(override val wireCode: String) : StableWireCode {
    CREATED("CREATED"), WRITING("WRITING"), CLOSED("CLOSED"),
    RENAMED("RENAMED"), FINAL_CREATED("FINAL_CREATED"), FINAL_CLOSED("FINAL_CLOSED"),
    REOPEN_VERIFIED("REOPEN_VERIFIED"), PUBLISHED_CLEANUP_PENDING("PUBLISHED_CLEANUP_PENDING"),
    PUBLISHED("PUBLISHED"), FAILED("FAILED"), UNKNOWN("UNKNOWN");
    companion object { fun fromWire(value: String) = decodeWire(value, entries.toTypedArray(), UNKNOWN) }
}

enum class OutputArtifactFailure(override val wireCode: String) : StableWireCode {
    CREATE_FAILED("CREATE_FAILED"), WRITE_FAILED("WRITE_FAILED"), REOPEN_FAILED("REOPEN_FAILED"),
    SOURCE_EVIDENCE_INVALID("SOURCE_EVIDENCE_INVALID"), TARGET_LENGTH_MISMATCH("TARGET_LENGTH_MISMATCH"),
    TARGET_HASH_MISMATCH("TARGET_HASH_MISMATCH"), METADATA_FAILED("METADATA_FAILED"),
    PERMISSION_REVOKED("PERMISSION_REVOKED"), UNKNOWN("UNKNOWN");
    companion object { fun fromWire(value: String) = decodeWire(value, entries.toTypedArray(), UNKNOWN) }
}

data class JobCheckpoint(
    val jobId: String,
    val version: Long,
    val state: JobState,
    val scannedItems: Long,
    val downloadedItems: Long,
    val verifiedItems: Long,
    val copiedItems: Long,
    val failedItems: Long,
)
