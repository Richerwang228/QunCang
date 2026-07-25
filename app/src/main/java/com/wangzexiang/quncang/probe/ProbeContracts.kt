package com.wangzexiang.quncang.probe

import com.wangzexiang.quncang.integrity.MediaVerification
import com.wangzexiang.quncang.integrity.ProbeFailureReason
import com.wangzexiang.quncang.integrity.ProbeOutcome
import com.wangzexiang.quncang.integrity.ProbeSampleKind
import com.wangzexiang.quncang.integrity.ProbeStage
import java.io.InputStream
import java.io.OutputStream

val ProbeSampleKind.displayName: String
    get() = when (this) {
        ProbeSampleKind.VIEWED_ORIGINAL_PHOTO -> "已查看原图"
        ProbeSampleKind.COLD_ORIGINAL_PHOTO -> "从未打开原图"
        ProbeSampleKind.PLAYED_SHORT_VIDEO -> "已播放短视频"
        ProbeSampleKind.COLD_SHORT_VIDEO -> "从未播放短视频"
        ProbeSampleKind.LARGE_VIDEO -> "大视频"
        ProbeSampleKind.ALBUM -> "相册"
        ProbeSampleKind.CONTINUOUS_MEDIA -> "30 条扩展样本"
    }

val ProbeStage.displayName: String
    get() = when (this) {
        ProbeStage.S0_ENVIRONMENT -> "S0 同媒体环境基线"
        ProbeStage.S1_ORIGINAL_SELECTION -> "S1 原文件选择"
        ProbeStage.S2_PROTECTED_DOWNLOAD -> "S2 受保护群下载"
    }

val ProbeFailureReason.userMessage: String
    get() = when (this) {
        ProbeFailureReason.NONE -> "无失败"
        ProbeFailureReason.NETWORK_UNSTABLE -> "网络不稳定，请恢复后重试。"
        ProbeFailureReason.INSUFFICIENT_SPACE -> "存储空间或写入失败，请检查手机空间。"
        ProbeFailureReason.TIMEOUT -> "下载超时，本次只能重测。"
        ProbeFailureReason.UNSUPPORTED_MEDIA -> "这条消息不是可验证的原图或视频。"
        ProbeFailureReason.NOT_PROTECTED -> "S2 样本未确认来自受保护群。"
        ProbeFailureReason.COLD_STATE_UNCONFIRMED -> "冷初态未确认，请换用从未打开的媒体。"
        ProbeFailureReason.PERMISSION_REJECTED -> "Telegram 拒绝了受保护媒体请求。"
        ProbeFailureReason.THUMBNAIL_ONLY -> "只得到缩略图，不是原文件。"
        ProbeFailureReason.FRAGMENT_ONLY -> "只得到媒体片段。"
        ProbeFailureReason.DOWNLOAD_INCOMPLETE -> "下载未完成。"
        ProbeFailureReason.LENGTH_MISMATCH -> "复制后文件长度不一致。"
        ProbeFailureReason.MEDIA_PARSE_FAILED -> "文件无法按图片或视频解析。"
        ProbeFailureReason.OFFLINE_OPEN_FAILED -> "断网后无法打开已导出副本。"
        ProbeFailureReason.RESTART_UNSTABLE -> "重启后副本不稳定。"
        ProbeFailureReason.OTHER -> "证据不足，请检查链接、权限和样本后重试。"
    }

class TelegramMessageReference(
    val originalLink: String,
    val chatReference: String,
    val messageId: Long,
    val topicId: Long? = null,
) {
    override fun toString(): String = "TelegramMessageReference(link=***, chat=***, message=***)"
}

class ProbeRequest(
    val message: TelegramMessageReference,
    val sampleKind: ProbeSampleKind,
    val stage: ProbeStage,
    val coldStateConfirmed: Boolean,
) {
    override fun toString(): String =
        "ProbeRequest(message=$message, sampleKind=$sampleKind, stage=$stage, cold=$coldStateConfirmed)"
}

class StoredProbeFile(
    val uri: String,
    val displayName: String,
    val mimeType: String,
    val byteCount: Long,
) {
    override fun toString(): String =
        "StoredProbeFile(uri=***, displayName=***, mimeType=$mimeType, byteCount=$byteCount)"
}

interface ProbeTargetStore {
    suspend fun write(
        displayName: String,
        mimeType: String,
        block: suspend (OutputStream) -> Unit,
    ): StoredProbeFile

    suspend fun open(file: StoredProbeFile): InputStream

    suspend fun delete(file: StoredProbeFile)
}

data class DownloadTracePoint(
    val downloadedSize: Long,
    val expectedSize: Long?,
    val active: Boolean,
    val completed: Boolean,
)

class ProbeEvidence(
    val protectedContent: Boolean?,
    val canBeSaved: Boolean?,
    val declaredSize: Long?,
    val downloadedSize: Long,
    val mediaSummary: String?,
    val storedFile: StoredProbeFile,
    /** Verification of the original TDLib cache file before copying. */
    val sourceVerification: MediaVerification,
    /** Verification obtained by reopening the finished MediaStore destination. */
    val verification: MediaVerification,
    val sourceMatchesTarget: Boolean,
    val originalFileSelected: Boolean,
    val mediaParsed: Boolean,
    val telegramFileCount: Int,
    val isDownloadingCompleted: Boolean,
    val downloadTrace: List<DownloadTracePoint>,
) {
    override fun toString(): String =
        "ProbeEvidence(protected=$protectedContent, canBeSaved=$canBeSaved, " +
            "declaredSize=$declaredSize, downloadedSize=$downloadedSize, storedFile=$storedFile, " +
            "sourceVerification=$sourceVerification, verification=$verification, " +
            "sourceMatchesTarget=$sourceMatchesTarget, originalFileSelected=$originalFileSelected, " +
            "mediaParsed=$mediaParsed, telegramFileCount=$telegramFileCount, " +
            "completed=$isDownloadingCompleted, tracePoints=${downloadTrace.size})"
}

/** Evidence captured before an attempt failed. Every field is independently optional. */
class ProbePartialEvidence(
    val protectedContent: Boolean? = null,
    val canBeSaved: Boolean? = null,
    val declaredSize: Long? = null,
    val downloadedSize: Long? = null,
    val mediaSummary: String? = null,
    val storedFile: StoredProbeFile? = null,
    val sourceVerification: MediaVerification? = null,
    val verification: MediaVerification? = null,
    val sourceMatchesTarget: Boolean? = null,
    val originalFileSelected: Boolean? = null,
    val mediaParsed: Boolean? = null,
    val telegramFileCount: Int? = null,
    val isDownloadingCompleted: Boolean? = null,
    val downloadTrace: List<DownloadTracePoint> = emptyList(),
) {
    override fun toString(): String =
        "ProbePartialEvidence(protected=$protectedContent, canBeSaved=$canBeSaved, " +
            "declaredSize=$declaredSize, downloadedSize=$downloadedSize, storedFile=${storedFile?.let { "***" }}, " +
            "sourceVerification=$sourceVerification, verification=$verification, " +
            "sourceMatchesTarget=$sourceMatchesTarget, originalFileSelected=$originalFileSelected, " +
            "mediaParsed=$mediaParsed, telegramFileCount=$telegramFileCount, " +
            "completed=$isDownloadingCompleted, tracePoints=${downloadTrace.size})"
}

fun ProbeEvidence.asPartialEvidence() = ProbePartialEvidence(
    protectedContent,
    canBeSaved,
    declaredSize,
    downloadedSize,
    mediaSummary,
    storedFile,
    sourceVerification,
    verification,
    sourceMatchesTarget,
    originalFileSelected,
    mediaParsed,
    telegramFileCount,
    isDownloadingCompleted,
    downloadTrace,
)

sealed interface ProbeGatewayResult {
    class Success(
        val canonicalIdentity: String,
        val evidence: ProbeEvidence,
    ) : ProbeGatewayResult {
        override fun toString(): String = "ProbeGatewayResult.Success(identity=***, evidence=$evidence)"
    }
    class Failure(
        val reason: ProbeFailureReason,
        /** Set only when TDLib independently confirmed the target chat flag. */
        val protectedContent: Boolean? = null,
        val canonicalIdentity: String? = null,
        val evidence: ProbePartialEvidence? = null,
    ) : ProbeGatewayResult {
        override fun toString(): String =
            "ProbeGatewayResult.Failure(reason=$reason, protected=$protectedContent, identity=***, evidence=$evidence)"
    }
}

fun interface ProtectedMediaProbeGateway {
    suspend fun probe(request: ProbeRequest, targetStore: ProbeTargetStore): ProbeGatewayResult
}

object PendingProtectedMediaProbeGateway : ProtectedMediaProbeGateway {
    override suspend fun probe(
        request: ProbeRequest,
        targetStore: ProbeTargetStore,
    ): ProbeGatewayResult = ProbeGatewayResult.Failure(ProbeFailureReason.OTHER)
}

enum class ViewerOpenState {
    NOT_REQUIRED,
    FIRST_LAUNCH_REQUIRED,
    FIRST_LAUNCHED,
    SECOND_LAUNCH_REQUIRED,
    SECOND_LAUNCHED,
    COMPLETE,
    FIRST_LAUNCH_FAILED,
    SECOND_LAUNCH_FAILED,
}

enum class ViewerLaunchPhase { FIRST_OFFLINE_OPEN, SECOND_STABILITY_OPEN }

class ProbeRecord(
    val id: Long,
    val sampleKind: ProbeSampleKind,
    val stage: ProbeStage,
    val coldStateConfirmed: Boolean,
    val canonicalIdentity: String?,
    val outcome: ProbeOutcome,
    val evidence: ProbeEvidence?,
    val viewerOpenState: ViewerOpenState,
    val partialEvidence: ProbePartialEvidence? = null,
    /** Wall-clock completion time of the real probe; zero means legacy/untrusted evidence. */
    val completedAtEpochMillis: Long = 0L,
) {
    fun copy(
        outcome: ProbeOutcome = this.outcome,
        viewerOpenState: ViewerOpenState = this.viewerOpenState,
    ): ProbeRecord = ProbeRecord(
        id,
        sampleKind,
        stage,
        coldStateConfirmed,
        canonicalIdentity,
        outcome,
        evidence,
        viewerOpenState,
        partialEvidence,
        completedAtEpochMillis,
    )

    override fun toString(): String =
        "ProbeRecord(id=$id, sampleKind=$sampleKind, stage=$stage, cold=$coldStateConfirmed, " +
            "canonicalIdentity=***, outcome=$outcome, evidence=$evidence, partial=$partialEvidence, " +
            "viewer=$viewerOpenState, timestampPresent=${completedAtEpochMillis > 0})"
}

fun interface CanonicalTargetIdentity {
    fun fromServerTarget(chatId: Long, messageId: Long): String
}
