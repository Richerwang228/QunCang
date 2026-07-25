package com.wangzexiang.quncang.jobs.db

import androidx.room.TypeConverter
import com.wangzexiang.quncang.jobs.model.ArchiveMessageType
import com.wangzexiang.quncang.jobs.model.DownloadItemState
import com.wangzexiang.quncang.jobs.model.FailureCode
import com.wangzexiang.quncang.jobs.model.JobEventType
import com.wangzexiang.quncang.jobs.model.JobState
import com.wangzexiang.quncang.jobs.model.JobPurpose
import com.wangzexiang.quncang.jobs.model.MessageItemState
import com.wangzexiang.quncang.jobs.model.OutputArtifactFailure
import com.wangzexiang.quncang.jobs.model.OutputArtifactKind
import com.wangzexiang.quncang.jobs.model.OutputArtifactPhase
import com.wangzexiang.quncang.jobs.model.SenderKind
import com.wangzexiang.quncang.jobs.model.ExecutionBackend
import com.wangzexiang.quncang.jobs.model.RequestedAction
import com.wangzexiang.quncang.jobs.model.NetworkPolicy
import com.wangzexiang.quncang.jobs.model.ZipPackagingPolicy
import com.wangzexiang.quncang.jobs.model.ArchiveVolumeState
import com.wangzexiang.quncang.jobs.model.ResourcePauseReason
import com.wangzexiang.quncang.jobs.model.ExecutionStopReason
import com.wangzexiang.quncang.jobs.model.ProtectedGateStatus
import com.wangzexiang.quncang.jobs.security.EncryptedValue
import com.wangzexiang.quncang.storage.SizeKnowledge
import com.wangzexiang.quncang.storage.CapabilitySupport
import com.wangzexiang.quncang.storage.OutputMode

class JobTypeConverters {
    @TypeConverter fun jobPurpose(value: JobPurpose): String = value.wireCode
    @TypeConverter fun jobPurpose(value: String): JobPurpose = JobPurpose.fromWire(value)
    @TypeConverter fun outputMode(value: OutputMode): String = value.name
    @TypeConverter fun outputMode(value: String): OutputMode =
        OutputMode.entries.firstOrNull { it.name == value } ?: OutputMode.FOLDER_AND_ZIP
    @TypeConverter fun jobState(value: JobState?): String? = value?.wireCode
    @TypeConverter fun jobState(value: String?): JobState? = value?.let(JobState::fromWire)
    @TypeConverter fun downloadState(value: DownloadItemState?): String? = value?.wireCode
    @TypeConverter fun downloadState(value: String?): DownloadItemState? = value?.let(DownloadItemState::fromWire)
    @TypeConverter fun messageState(value: MessageItemState?): String? = value?.wireCode
    @TypeConverter fun messageState(value: String?): MessageItemState? = value?.let(MessageItemState::fromWire)
    @TypeConverter fun senderKind(value: SenderKind?): String? = value?.wireCode
    @TypeConverter fun senderKind(value: String?): SenderKind? = value?.let(SenderKind::fromWire)
    @TypeConverter fun messageType(value: ArchiveMessageType?): String? = value?.wireCode
    @TypeConverter fun messageType(value: String?): ArchiveMessageType? = value?.let(ArchiveMessageType::fromWire)
    @TypeConverter fun failureCode(value: FailureCode?): String? = value?.wireCode
    @TypeConverter fun failureCode(value: String?): FailureCode? = value?.let(FailureCode::fromWire)
    @TypeConverter fun eventType(value: JobEventType?): String? = value?.wireCode
    @TypeConverter fun eventType(value: String?): JobEventType? = value?.let(JobEventType::fromWire)
    @TypeConverter fun executionBackend(value: ExecutionBackend?): String? = value?.wireCode
    @TypeConverter fun executionBackend(value: String?): ExecutionBackend? = value?.let(ExecutionBackend::fromWire)
    @TypeConverter fun requestedAction(value: RequestedAction?): String? = value?.wireCode
    @TypeConverter fun requestedAction(value: String?): RequestedAction? = value?.let(RequestedAction::fromWire)
    @TypeConverter fun networkPolicy(value: NetworkPolicy?): String? = value?.wireCode
    @TypeConverter fun networkPolicy(value: String?): NetworkPolicy? = value?.let(NetworkPolicy::fromWire)
    @TypeConverter fun zipPackagingPolicy(value: ZipPackagingPolicy?): String? = value?.wireCode
    @TypeConverter fun zipPackagingPolicy(value: String?): ZipPackagingPolicy? = value?.let(ZipPackagingPolicy::fromWire)
    @TypeConverter fun archiveVolumeState(value: ArchiveVolumeState?): String? = value?.wireCode
    @TypeConverter fun archiveVolumeState(value: String?): ArchiveVolumeState? = value?.let(ArchiveVolumeState::fromWire)
    @TypeConverter fun resourcePauseReason(value: ResourcePauseReason?): String? = value?.wireCode
    @TypeConverter fun resourcePauseReason(value: String?): ResourcePauseReason? = value?.let(ResourcePauseReason::fromWire)
    @TypeConverter fun executionStopReason(value: ExecutionStopReason?): String? = value?.wireCode
    @TypeConverter fun executionStopReason(value: String?): ExecutionStopReason? = value?.let(ExecutionStopReason::fromWire)
    @TypeConverter fun protectedGateStatus(value: ProtectedGateStatus?): String? = value?.wireCode
    @TypeConverter fun protectedGateStatus(value: String?): ProtectedGateStatus? = value?.let(ProtectedGateStatus::fromWire)
    @TypeConverter fun artifactKind(value: OutputArtifactKind?): String? = value?.wireCode
    @TypeConverter fun artifactKind(value: String?): OutputArtifactKind? = value?.let(OutputArtifactKind::fromWire)
    @TypeConverter fun artifactPhase(value: OutputArtifactPhase?): String? = value?.wireCode
    @TypeConverter fun artifactPhase(value: String?): OutputArtifactPhase? = value?.let(OutputArtifactPhase::fromWire)
    @TypeConverter fun artifactFailure(value: OutputArtifactFailure?): String? = value?.wireCode
    @TypeConverter fun artifactFailure(value: String?): OutputArtifactFailure? = value?.let(OutputArtifactFailure::fromWire)
    @TypeConverter fun capability(value: CapabilitySupport?): String? = value?.name
    @TypeConverter fun capability(value: String?): CapabilitySupport? = value?.let { wire ->
        CapabilitySupport.entries.firstOrNull { it.name == wire } ?: CapabilitySupport.UNKNOWN
    }
    @TypeConverter fun sizeKnowledge(value: SizeKnowledge?): String? = value?.name
    @TypeConverter fun sizeKnowledge(value: String?): SizeKnowledge? = value?.let { wire ->
        SizeKnowledge.entries.firstOrNull { it.name == wire } ?: SizeKnowledge.UNKNOWN
    }
    @TypeConverter fun encryptedValue(value: EncryptedValue?): ByteArray? = value?.copyBytes()
    @TypeConverter fun encryptedValue(value: ByteArray?): EncryptedValue? = value?.let(EncryptedValue::fromCiphertext)
}
