package com.wangzexiang.quncang.probe

import android.content.Context
import androidx.lifecycle.ViewModel
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.viewModelScope
import com.wangzexiang.quncang.integrity.GateDecision
import com.wangzexiang.quncang.integrity.GateDecisionPolicy
import com.wangzexiang.quncang.integrity.GateReport
import com.wangzexiang.quncang.integrity.GateReason
import com.wangzexiang.quncang.integrity.ProbeFailureReason
import com.wangzexiang.quncang.integrity.ProbeOutcome
import com.wangzexiang.quncang.integrity.ProbeOutcomeStatus
import com.wangzexiang.quncang.integrity.ProbeSampleKind
import com.wangzexiang.quncang.integrity.ProbeStage
import java.io.File
import java.util.concurrent.atomic.AtomicLong
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch

class ProbeUiState(
    val messageLink: String = "",
    val selectedKind: ProbeSampleKind = ProbeSampleKind.VIEWED_ORIGINAL_PHOTO,
    val selectedStage: ProbeStage = ProbeStage.S0_ENVIRONMENT,
    val coldStateConfirmed: Boolean = false,
    val isRunning: Boolean = false,
    val records: List<ProbeRecord> = emptyList(),
    val pendingOfflineRecordId: Long? = null,
    val pendingRestartRecordId: Long? = null,
    val isOnline: Boolean = true,
    val reportUri: String? = null,
    val report: GateReport = emptyGateReport(),
    val userMessage: String? = null,
) {
    fun copy(
        messageLink: String = this.messageLink,
        selectedKind: ProbeSampleKind = this.selectedKind,
        selectedStage: ProbeStage = this.selectedStage,
        coldStateConfirmed: Boolean = this.coldStateConfirmed,
        isRunning: Boolean = this.isRunning,
        records: List<ProbeRecord> = this.records,
        pendingOfflineRecordId: Long? = this.pendingOfflineRecordId,
        pendingRestartRecordId: Long? = this.pendingRestartRecordId,
        isOnline: Boolean = this.isOnline,
        reportUri: String? = this.reportUri,
        report: GateReport = this.report,
        userMessage: String? = this.userMessage,
    ) = ProbeUiState(
        messageLink,
        selectedKind,
        selectedStage,
        coldStateConfirmed,
        isRunning,
        records,
        pendingOfflineRecordId,
        pendingRestartRecordId,
        isOnline,
        reportUri,
        report,
        userMessage,
    )

    override fun toString(): String =
        "ProbeUiState(messageLink=***, selectedKind=$selectedKind, selectedStage=$selectedStage, " +
            "cold=$coldStateConfirmed, running=$isRunning, records=$records, " +
            "pendingOffline=$pendingOfflineRecordId, pendingRestart=$pendingRestartRecordId, " +
            "online=$isOnline, reportUri=***, decision=${report.decision}, userMessage=***)"
}

class ProbeViewModel(
    private val gateway: ProtectedMediaProbeGateway,
    private val targetStore: ProbeTargetStore,
    private val reportExporter: ProbeReportExporter,
    private val networkStatusSource: NetworkStatusSource,
    private val sessionStore: ProbeSessionStore = EmptyProbeSessionStore,
    private val clock: () -> Long = System::currentTimeMillis,
) : ViewModel() {
    private val restored = sessionStore.load()
    private val nextId = AtomicLong(
        maxOf(restored.nextId, (restored.records.maxOfOrNull(ProbeRecord::id) ?: 0L) + 1L),
    )
    private val restoredPendingOffline = restored.pendingOfflineRecordId.validPendingOffline(restored.records)
    private val mutableUiState = MutableStateFlow(
        ProbeUiState(
            isOnline = networkStatusSource.isOnline.value,
            records = restored.records,
            pendingOfflineRecordId = restoredPendingOffline,
            pendingRestartRecordId = restored.pendingRestartRecordId.validPendingRestart(
                restored.records,
                restoredPendingOffline,
            ),
            report = evaluateProbeRecords(restored.records),
        ),
    )
    val uiState: StateFlow<ProbeUiState> = mutableUiState.asStateFlow()

    init {
        viewModelScope.launch {
            networkStatusSource.isOnline.collect { online ->
                mutableUiState.value = mutableUiState.value.copy(isOnline = online)
            }
        }
    }

    fun updateLink(value: String) {
        if (!TelegramMessageLinkParser.isAcceptableInput(value)) {
            mutableUiState.value = mutableUiState.value.copy(
                messageLink = "",
                coldStateConfirmed = false,
                userMessage = TELEGRAM_LINK_INPUT_REJECTED_MESSAGE,
            )
            return
        }
        mutableUiState.value = mutableUiState.value.copy(
            messageLink = value,
            coldStateConfirmed = false,
            userMessage = null,
        )
    }

    fun selectKind(kind: ProbeSampleKind) {
        mutableUiState.value = mutableUiState.value.copy(
            selectedKind = kind,
            selectedStage = if (kind == ProbeSampleKind.CONTINUOUS_MEDIA) {
                ProbeStage.S2_PROTECTED_DOWNLOAD
            } else {
                mutableUiState.value.selectedStage
            },
            coldStateConfirmed = false,
            userMessage = null,
        )
    }

    fun selectStage(stage: ProbeStage) {
        if (mutableUiState.value.selectedKind == ProbeSampleKind.CONTINUOUS_MEDIA &&
            stage != ProbeStage.S2_PROTECTED_DOWNLOAD
        ) return
        mutableUiState.value = mutableUiState.value.copy(selectedStage = stage, userMessage = null)
    }

    fun setColdStateConfirmed(confirmed: Boolean) {
        mutableUiState.value = mutableUiState.value.copy(coldStateConfirmed = confirmed, userMessage = null)
    }

    fun runProbe() {
        val snapshot = mutableUiState.value
        if (snapshot.isRunning) return
        val message = TelegramMessageLinkParser.parse(snapshot.messageLink).getOrElse {
            mutableUiState.value = snapshot.copy(
                userMessage = "请粘贴完整的 Telegram 消息链接，例如 https://t.me/c/123/456。",
            )
            return
        }
        if (snapshot.selectedStage == ProbeStage.S2_PROTECTED_DOWNLOAD &&
            snapshot.selectedKind.requiresColdConfirmation &&
            !snapshot.coldStateConfirmed
        ) {
            mutableUiState.value = snapshot.copy(
                userMessage = "请先确认这条媒体在 Telegram 中从未打开，避免缓存污染冷初态证据。",
            )
            return
        }
        val request = ProbeRequest(
            message,
            snapshot.selectedKind,
            snapshot.selectedStage,
            snapshot.coldStateConfirmed,
        )
        mutableUiState.value = snapshot.copy(isRunning = true, userMessage = null, reportUri = null)
        viewModelScope.launch {
            val result = try {
                gateway.probe(request, targetStore)
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (_: Throwable) {
                ProbeGatewayResult.Failure(ProbeFailureReason.OTHER)
            }
            val current = mutableUiState.value
            val canonical = when (result) {
                is ProbeGatewayResult.Success -> result.canonicalIdentity
                is ProbeGatewayResult.Failure -> result.canonicalIdentity
            }
            val previousHardFailures = current.records.count {
                it.sameProbeIdentity(request.sampleKind, request.stage, canonical) &&
                    it.outcome.failureReason.isHardFailure
            }
            val id = nextId.getAndIncrement()
            val record = when (result) {
                is ProbeGatewayResult.Success -> successRecord(id, request, result.canonicalIdentity, result.evidence)
                is ProbeGatewayResult.Failure -> failureRecord(
                    id,
                    request,
                    result.reason,
                    previousHardFailures >= MAX_RETRIES_BEFORE_NO_GO - 1,
                    result.protectedContent,
                    result.canonicalIdentity,
                    result.evidence,
                    current.records.lastOrNull {
                        it.sampleKind == request.sampleKind &&
                            it.stage == ProbeStage.S1_ORIGINAL_SELECTION &&
                            it.canonicalIdentity == result.canonicalIdentity &&
                            it.outcome.status == ProbeOutcomeStatus.PASSED
                    }?.outcome,
                )
            }
            val records = current.records + record
            val bindingWarning = bindingWarning(record, records)
            commit(
                current.copy(
                    isRunning = false,
                    records = records,
                    pendingOfflineRecordId = record.id.takeIf {
                        record.viewerOpenState == ViewerOpenState.FIRST_LAUNCH_REQUIRED
                    },
                    pendingRestartRecordId = null,
                    report = evaluateProbeRecords(records),
                    userMessage = bindingWarning ?: record.resultMessage,
                ),
            )
        }
    }

    fun beginOfflineConfirmation(recordId: Long) {
        val state = mutableUiState.value
        val records = state.records.map { record ->
            if (record.id == recordId && record.canStartOfflineViewer) {
                record.copy(viewerOpenState = ViewerOpenState.FIRST_LAUNCH_REQUIRED)
            } else record
        }
        if (records == state.records) return
        commit(
            state.copy(
                records = records,
                pendingOfflineRecordId = recordId,
                pendingRestartRecordId = null,
                userMessage = null,
            ),
        )
    }

    fun recordViewerLaunchResult(recordId: Long, phase: ViewerLaunchPhase, launched: Boolean) {
        val state = mutableUiState.value
        val expected = when (phase) {
            ViewerLaunchPhase.FIRST_OFFLINE_OPEN -> setOf(
                ViewerOpenState.FIRST_LAUNCH_REQUIRED,
                ViewerOpenState.FIRST_LAUNCH_FAILED,
            )
            ViewerLaunchPhase.SECOND_STABILITY_OPEN -> setOf(
                ViewerOpenState.SECOND_LAUNCH_REQUIRED,
                ViewerOpenState.SECOND_LAUNCH_FAILED,
            )
        }
        var changed = false
        val records = state.records.map { record ->
            if (record.id != recordId || record.viewerOpenState !in expected) return@map record
            changed = true
            val next = when (phase) {
                ViewerLaunchPhase.FIRST_OFFLINE_OPEN -> if (launched) {
                    ViewerOpenState.FIRST_LAUNCHED
                } else ViewerOpenState.FIRST_LAUNCH_FAILED
                ViewerLaunchPhase.SECOND_STABILITY_OPEN -> if (launched) {
                    ViewerOpenState.SECOND_LAUNCHED
                } else ViewerOpenState.SECOND_LAUNCH_FAILED
            }
            record.copy(viewerOpenState = next)
        }
        if (!changed) return
        commit(
            state.copy(
                records = records,
                userMessage = if (launched) {
                    "已成功交给系统文件查看器，请查看后回到本应用确认。"
                } else {
                    "无法启动系统文件查看器，请安装支持该格式的查看器后重试。"
                },
            ),
        )
    }

    fun confirmOfflineOpened(opened: Boolean) {
        val state = mutableUiState.value
        val id = state.pendingOfflineRecordId ?: return
        val record = state.records.firstOrNull { it.id == id } ?: return
        if (state.isOnline) {
            mutableUiState.value = state.copy(userMessage = "系统仍检测到经过验证的网络，请完全断网后重试。")
            return
        }
        if (!record.isValidOfflinePendingRecord ||
            record.viewerOpenState != ViewerOpenState.FIRST_LAUNCHED
        ) {
            mutableUiState.value = state.copy(userMessage = "请先成功打开已导出副本，再确认结果。")
            return
        }
        val records = state.records.map { item ->
            if (item.id != id) return@map item
            if (opened) {
                item.copy(
                    outcome = item.outcome.copy(offlineOpened = true),
                    viewerOpenState = ViewerOpenState.SECOND_LAUNCH_REQUIRED,
                )
            } else {
                item.copy(
                    outcome = item.outcome.copy(
                        status = ProbeOutcomeStatus.FAILED,
                        failureReason = ProbeFailureReason.OFFLINE_OPEN_FAILED,
                        offlineOpened = false,
                        retriesExhausted = retryExhaustedAfter(state.records, item),
                    ),
                    viewerOpenState = ViewerOpenState.COMPLETE,
                )
            }
        }
        commit(
            state.copy(
                records = records,
                pendingOfflineRecordId = null,
                pendingRestartRecordId = id.takeIf { opened },
                report = evaluateProbeRecords(records),
                userMessage = if (opened) {
                    "断网打开已通过。请关闭查看器，再次打开同一副本。"
                } else ProbeFailureReason.OFFLINE_OPEN_FAILED.userMessage,
            ),
        )
    }

    fun confirmRestartStable(stable: Boolean) {
        val state = mutableUiState.value
        val id = state.pendingRestartRecordId ?: return
        val record = state.records.firstOrNull { it.id == id } ?: return
        if (state.isOnline) {
            mutableUiState.value = state.copy(userMessage = "请保持断网，重新打开副本后再确认。")
            return
        }
        if (!record.isValidRestartPendingRecord ||
            record.viewerOpenState != ViewerOpenState.SECOND_LAUNCHED
        ) {
            mutableUiState.value = state.copy(userMessage = "请先成功地第二次打开同一副本。")
            return
        }
        val records = state.records.map { item ->
            if (item.id != id) return@map item
            val outcome = if (stable) {
                item.outcome.copy(
                    status = ProbeOutcomeStatus.PASSED,
                    failureReason = ProbeFailureReason.NONE,
                    restartStable = true,
                )
            } else {
                item.outcome.copy(
                    status = ProbeOutcomeStatus.FAILED,
                    failureReason = ProbeFailureReason.RESTART_UNSTABLE,
                    restartStable = false,
                    retriesExhausted = retryExhaustedAfter(state.records, item),
                )
            }
            item.copy(outcome = outcome, viewerOpenState = ViewerOpenState.COMPLETE)
        }
        commit(
            state.copy(
                records = records,
                pendingRestartRecordId = null,
                report = evaluateProbeRecords(records),
                userMessage = if (stable) {
                    "已记录：副本在断网重新打开后仍稳定。"
                } else ProbeFailureReason.RESTART_UNSTABLE.userMessage,
            ),
        )
    }

    fun exportReport() {
        val state = mutableUiState.value
        if (state.records.isEmpty() || state.isRunning) return
        mutableUiState.value = state.copy(isRunning = true, userMessage = null)
        viewModelScope.launch {
            try {
                val uri = reportExporter.export(state.report, state.records)
                mutableUiState.value = mutableUiState.value.copy(
                    isRunning = false,
                    reportUri = uri,
                    userMessage = "文件检查报告已保存到下载目录。",
                )
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (_: Throwable) {
                mutableUiState.value = mutableUiState.value.copy(
                    isRunning = false,
                    userMessage = ProbeFailureReason.INSUFFICIENT_SPACE.userMessage,
                )
            }
        }
    }

    override fun onCleared() {
        networkStatusSource.close()
    }

    private fun commit(state: ProbeUiState) {
        sessionStore.save(
            ProbeSessionSnapshot(
                records = state.records,
                nextId = nextId.get(),
                pendingOfflineRecordId = state.pendingOfflineRecordId,
                pendingRestartRecordId = state.pendingRestartRecordId,
            ),
        )
        mutableUiState.value = state
    }

    private fun successRecord(
        id: Long,
        request: ProbeRequest,
        canonicalIdentity: String,
        evidence: ProbeEvidence,
    ): ProbeRecord {
        val commonPass = evidence.isDownloadingCompleted &&
            evidence.originalFileSelected && evidence.sourceMatchesTarget &&
            evidence.mediaParsed && evidence.verification.isCompleteMedia
        val outcome = when (request.stage) {
            ProbeStage.S0_ENVIRONMENT -> when {
                !commonPass -> hardEvidenceFailure(request, evidence)
                else -> passedOutcome(request, evidence)
            }
            ProbeStage.S1_ORIGINAL_SELECTION -> if (commonPass) {
                passedOutcome(request, evidence)
            } else hardEvidenceFailure(request, evidence)
            ProbeStage.S2_PROTECTED_DOWNLOAD -> when {
                evidence.protectedContent != true -> inconclusive(request, ProbeFailureReason.NOT_PROTECTED)
                !commonPass -> hardEvidenceFailure(request, evidence)
                else -> passedOutcome(request, evidence).copy(
                    status = ProbeOutcomeStatus.INCONCLUSIVE,
                    offlineOpened = null,
                    restartStable = null,
                )
            }
        }
        val needsViewer = request.stage == ProbeStage.S2_PROTECTED_DOWNLOAD &&
            outcome.failureReason == ProbeFailureReason.NONE && outcome.offlineOpened == null
        return ProbeRecord(
            id,
            request.sampleKind,
            request.stage,
            request.coldStateConfirmed,
            canonicalIdentity,
            outcome,
            evidence,
            if (needsViewer) ViewerOpenState.FIRST_LAUNCH_REQUIRED else ViewerOpenState.NOT_REQUIRED,
            completedAtEpochMillis = clock(),
        )
    }

    private fun failureRecord(
        id: Long,
        request: ProbeRequest,
        reason: ProbeFailureReason,
        retriesExhausted: Boolean,
        protectedContent: Boolean?,
        canonicalIdentity: String?,
        partialEvidence: ProbePartialEvidence?,
        previousOriginalEvidence: ProbeOutcome?,
    ) = ProbeRecord(
        id,
        request.sampleKind,
        request.stage,
        request.coldStateConfirmed,
        canonicalIdentity,
        ProbeOutcome(
            sampleKind = request.sampleKind,
            stage = request.stage,
            status = if (reason.isHardFailure) ProbeOutcomeStatus.FAILED else ProbeOutcomeStatus.INCONCLUSIVE,
            failureReason = reason,
            hasProtectedContent = partialEvidence?.protectedContent ?: protectedContent,
            canBeSaved = partialEvidence?.canBeSaved,
            coldStateConfirmed = request.coldStateConfirmed.takeIf { request.sampleKind.requiresColdConfirmation },
            requestAccepted = false.takeIf { reason == ProbeFailureReason.PERMISSION_REJECTED },
            downloadCompleted = partialEvidence?.isDownloadingCompleted
                ?: false.takeIf { reason.isHardFailure },
            originalFileSelected = partialEvidence?.originalFileSelected
                ?: previousOriginalEvidence?.originalFileSelected,
            mediaParsed = partialEvidence?.mediaParsed ?: previousOriginalEvidence?.mediaParsed,
            retriesExhausted = reason.isHardFailure && retriesExhausted,
            verification = partialEvidence?.verification ?: previousOriginalEvidence?.verification,
        ),
        null,
        ViewerOpenState.NOT_REQUIRED,
        partialEvidence,
        clock(),
    )

    private fun passedOutcome(request: ProbeRequest, evidence: ProbeEvidence) = ProbeOutcome(
        sampleKind = request.sampleKind,
        stage = request.stage,
        status = ProbeOutcomeStatus.PASSED,
        hasProtectedContent = evidence.protectedContent,
        canBeSaved = evidence.canBeSaved,
        coldStateConfirmed = request.coldStateConfirmed.takeIf { request.sampleKind.requiresColdConfirmation },
        requestAccepted = true,
        downloadCompleted = evidence.isDownloadingCompleted,
        originalFileSelected = evidence.originalFileSelected,
        mediaParsed = evidence.mediaParsed,
        verification = evidence.verification,
    )

    private fun hardEvidenceFailure(request: ProbeRequest, evidence: ProbeEvidence): ProbeOutcome {
        val reason = when {
            !evidence.isDownloadingCompleted -> ProbeFailureReason.DOWNLOAD_INCOMPLETE
            !evidence.originalFileSelected -> ProbeFailureReason.THUMBNAIL_ONLY
            !evidence.sourceMatchesTarget || evidence.verification.lengthMatches == false ->
                ProbeFailureReason.LENGTH_MISMATCH
            !evidence.mediaParsed -> ProbeFailureReason.MEDIA_PARSE_FAILED
            else -> ProbeFailureReason.OTHER
        }
        return passedOutcome(request, evidence).copy(
            status = if (reason.isHardFailure) ProbeOutcomeStatus.FAILED else ProbeOutcomeStatus.INCONCLUSIVE,
            failureReason = reason,
        )
    }

    private fun inconclusive(request: ProbeRequest, reason: ProbeFailureReason) = ProbeOutcome(
        sampleKind = request.sampleKind,
        stage = request.stage,
        status = ProbeOutcomeStatus.INCONCLUSIVE,
        failureReason = reason,
        coldStateConfirmed = request.coldStateConfirmed.takeIf { request.sampleKind.requiresColdConfirmation },
    )

    private fun retryExhaustedAfter(records: List<ProbeRecord>, record: ProbeRecord): Boolean =
        records.count {
            it.sameProbeIdentity(record.sampleKind, record.stage, record.canonicalIdentity) &&
                it.outcome.failureReason.isHardFailure
        } >= MAX_RETRIES_BEFORE_NO_GO - 1

    class Factory(
        private val gateway: ProtectedMediaProbeGateway,
        private val targetStore: ProbeTargetStore,
        private val reportExporter: ProbeReportExporter,
        private val networkStatusSource: NetworkStatusSource,
        private val sessionStore: ProbeSessionStore,
    ) : ViewModelProvider.Factory {
        @Suppress("UNCHECKED_CAST")
        override fun <T : ViewModel> create(modelClass: Class<T>): T {
            require(modelClass.isAssignableFrom(ProbeViewModel::class.java))
            return ProbeViewModel(
                gateway,
                targetStore,
                reportExporter,
                networkStatusSource,
                sessionStore,
            ) as T
        }

        companion object {
            fun android(context: Context, gateway: ProtectedMediaProbeGateway): Factory {
                val store = MediaStoreProbeTargetStore(context.contentResolver)
                return Factory(
                    gateway,
                    store,
                    MediaStoreProbeReportExporter(store),
                    AndroidNetworkStatusSource(context.applicationContext),
                    AtomicJsonProbeSessionStore(File(context.filesDir, "gate-c")),
                )
            }
        }
    }

    private companion object {
        const val MAX_RETRIES_BEFORE_NO_GO = 3
    }
}

internal fun evaluateProbeRecords(records: List<ProbeRecord>): GateReport {
    val required = ProbeSampleKind.entries.filter { it != ProbeSampleKind.CONTINUOUS_MEDIA }
        .flatMap { sample ->
            val completeIdentityGroups = records
                .filter { it.sampleKind == sample && it.canonicalIdentity != null }
                .groupBy { it.canonicalIdentity!! }
                .mapValues { (_, attempts) -> attempts.associateBy { it.stage } }
                .filterValues { latest -> ProbeStage.entries.all(latest::containsKey) }
            val selected = completeIdentityGroups.values.maxByOrNull { latest ->
                latest.values.maxOf(ProbeRecord::id)
            }
            ProbeStage.entries.mapNotNull { selected?.get(it)?.outcome }
        }
    val extension = records
        .filter { it.sampleKind == ProbeSampleKind.CONTINUOUS_MEDIA && it.canonicalIdentity != null }
        .associateBy { it.canonicalIdentity!! }
        .values
        .map(ProbeRecord::outcome)
    return GateDecisionPolicy.evaluate(required, extension)
}

/** Returns the oldest real completion time used by an A_GO decision, or null fail-closed. */
internal fun freshApprovedGateEvidenceEpochMillis(
    records: List<ProbeRecord>,
    now: Long = System.currentTimeMillis(),
    maximumAgeMillis: Long = 24 * 60 * 60 * 1_000L,
): Long? {
    require(maximumAgeMillis > 0)
    if (evaluateProbeRecords(records).decision != GateDecision.A_GO) return null
    val requiredSelected = ProbeSampleKind.entries.filter { it != ProbeSampleKind.CONTINUOUS_MEDIA }
        .flatMap { sample ->
            records.filter { it.sampleKind == sample && it.canonicalIdentity != null }
                .groupBy { it.canonicalIdentity!! }
                .mapValues { (_, attempts) -> attempts.associateBy { it.stage } }
                .filterValues { latest -> ProbeStage.entries.all(latest::containsKey) }
                .values.maxByOrNull { latest -> latest.values.maxOf(ProbeRecord::id) }
                ?.values.orEmpty()
        }
    val extensionSelected = records
        .filter { it.sampleKind == ProbeSampleKind.CONTINUOUS_MEDIA && it.canonicalIdentity != null }
        .associateBy { it.canonicalIdentity!! }.values
    val selected = requiredSelected + extensionSelected
    if (requiredSelected.isEmpty() || extensionSelected.size < GateDecisionPolicy.REQUIRED_EXTENSION_MEDIA_COUNT) return null
    val oldest = selected.minOf(ProbeRecord::completedAtEpochMillis)
    val minimum = if (now <= Long.MIN_VALUE + maximumAgeMillis) Long.MIN_VALUE else now - maximumAgeMillis
    return oldest.takeIf { it > 0L && it in minimum..now }
}

/**
 * Product-facing, one-sample compatibility evidence.
 *
 * The full Gate C remains the developer qualification gate and still requires its complete
 * sample matrix. A normal user only needs proof that this device has just downloaded one real
 * protected original, copied it to MediaStore, reopened it, and obtained byte-for-byte identical
 * complete media. This keeps the everyday flow honest without exposing the laboratory matrix.
 */
internal fun freshConsumerCompatibilityEvidenceEpochMillis(
    records: List<ProbeRecord>,
    now: Long = System.currentTimeMillis(),
    maximumAgeMillis: Long = 24 * 60 * 60 * 1_000L,
): Long? {
    require(maximumAgeMillis > 0)
    val minimum = if (now <= Long.MIN_VALUE + maximumAgeMillis) Long.MIN_VALUE else now - maximumAgeMillis
    return records.asSequence()
        .filter { record ->
            val evidence = record.evidence
            record.stage == ProbeStage.S2_PROTECTED_DOWNLOAD &&
                record.canonicalIdentity != null &&
                record.completedAtEpochMillis > 0L &&
                record.completedAtEpochMillis in minimum..now &&
                record.outcome.failureReason == ProbeFailureReason.NONE &&
                evidence != null && evidence.protectedContent == true &&
                evidence.isDownloadingCompleted && evidence.originalFileSelected &&
                evidence.sourceMatchesTarget && evidence.mediaParsed &&
                evidence.sourceVerification.isCompleteMedia &&
                evidence.verification.isCompleteMedia &&
                evidence.sourceVerification.byteLength == evidence.verification.byteLength &&
                evidence.sourceVerification.sha256 == evidence.verification.sha256 &&
                evidence.storedFile.byteCount == evidence.verification.byteLength
        }
        .maxOfOrNull(ProbeRecord::completedAtEpochMillis)
}

private fun bindingWarning(record: ProbeRecord, records: List<ProbeRecord>): String? {
    if (record.sampleKind == ProbeSampleKind.CONTINUOUS_MEDIA || record.canonicalIdentity == null) return null
    val identities = records.filter { it.sampleKind == record.sampleKind }
        .mapNotNull(ProbeRecord::canonicalIdentity)
        .distinct()
    return if (identities.size > 1) {
        "这一阶段与该类样本已有证据不是同一条服务器媒体，三阶段不会合并。请对同一条媒体重做 S0/S1/S2。"
    } else null
}

private val ProbeRecord.resultMessage: String
    get() = when {
        outcome.failureReason != ProbeFailureReason.NONE -> outcome.failureReason.userMessage
        viewerOpenState == ViewerOpenState.FIRST_LAUNCH_REQUIRED ->
            "已完成写入与完整性检查，请继续断网验证。"
        else -> "$stage.displayName 证据已记录。"
    }

private val ProbeRecord.canStartOfflineViewer: Boolean
    get() = stage == ProbeStage.S2_PROTECTED_DOWNLOAD && evidence != null &&
        outcome.failureReason == ProbeFailureReason.NONE && outcome.offlineOpened == null

private fun ProbeRecord.sameProbeIdentity(
    sample: ProbeSampleKind,
    probeStage: ProbeStage,
    canonical: String?,
): Boolean = sampleKind == sample && stage == probeStage &&
    canonical != null && canonicalIdentity == canonical

private val ProbeSampleKind.requiresColdConfirmation: Boolean
    get() = this == ProbeSampleKind.COLD_ORIGINAL_PHOTO || this == ProbeSampleKind.COLD_SHORT_VIDEO

private val ProbeFailureReason.isHardFailure: Boolean
    get() = this in setOf(
        ProbeFailureReason.PERMISSION_REJECTED,
        ProbeFailureReason.THUMBNAIL_ONLY,
        ProbeFailureReason.FRAGMENT_ONLY,
        ProbeFailureReason.DOWNLOAD_INCOMPLETE,
        ProbeFailureReason.LENGTH_MISMATCH,
        ProbeFailureReason.MEDIA_PARSE_FAILED,
        ProbeFailureReason.OFFLINE_OPEN_FAILED,
        ProbeFailureReason.RESTART_UNSTABLE,
    )

private fun Long?.validPendingOffline(records: List<ProbeRecord>): Long? = takeIf { id ->
    val record = records.singleOrNull { it.id == id }
    record?.isValidOfflinePendingRecord == true && record.viewerOpenState in setOf(
            ViewerOpenState.FIRST_LAUNCH_REQUIRED,
            ViewerOpenState.FIRST_LAUNCHED,
            ViewerOpenState.FIRST_LAUNCH_FAILED,
        )
}

private fun Long?.validPendingRestart(records: List<ProbeRecord>, offlineId: Long?): Long? = takeIf { id ->
    val record = records.singleOrNull { it.id == id }
    id != offlineId && record?.isValidRestartPendingRecord == true &&
        record.viewerOpenState in setOf(
            ViewerOpenState.SECOND_LAUNCH_REQUIRED,
            ViewerOpenState.SECOND_LAUNCHED,
            ViewerOpenState.SECOND_LAUNCH_FAILED,
        )
}

private val ProbeRecord.hasConsistentPendingOutcome: Boolean
    get() = stage == ProbeStage.S2_PROTECTED_DOWNLOAD &&
        outcome.sampleKind == sampleKind && outcome.stage == stage &&
        outcome.status == ProbeOutcomeStatus.INCONCLUSIVE &&
        outcome.failureReason == ProbeFailureReason.NONE &&
        evidence != null

private val ProbeRecord.isValidOfflinePendingRecord: Boolean
    get() = hasConsistentPendingOutcome && outcome.offlineOpened == null &&
        outcome.restartStable == null

private val ProbeRecord.isValidRestartPendingRecord: Boolean
    get() = hasConsistentPendingOutcome && outcome.offlineOpened == true &&
        outcome.restartStable == null

private fun emptyGateReport() = GateReport(
    GateDecision.B_RETEST,
    GateReason.MISSING_REQUIRED_EVIDENCE,
    0,
    0,
    emptyList(),
)
