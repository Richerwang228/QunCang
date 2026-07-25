package com.wangzexiang.quncang.jobs

import androidx.room.withTransaction
import com.wangzexiang.quncang.jobs.db.JobDatabase
import com.wangzexiang.quncang.jobs.db.entity.DownloadItemEntity
import com.wangzexiang.quncang.jobs.db.entity.ExportJobEntity
import com.wangzexiang.quncang.jobs.db.entity.JobSenderSelectionEntity
import com.wangzexiang.quncang.jobs.db.entity.MessageItemEntity
import com.wangzexiang.quncang.jobs.model.ArchiveMessageType
import com.wangzexiang.quncang.jobs.model.DownloadItemState
import com.wangzexiang.quncang.jobs.model.JobState
import com.wangzexiang.quncang.jobs.model.MessageItemState
import com.wangzexiang.quncang.jobs.model.ProtectedGateStatus
import com.wangzexiang.quncang.jobs.security.EncryptedValue
import com.wangzexiang.quncang.jobs.security.SensitiveFieldAad
import com.wangzexiang.quncang.jobs.security.SensitiveValueCodec
import com.wangzexiang.quncang.storage.SizeKnowledge
import java.util.UUID

class NoRetryableFailedItemsException : IllegalStateException("No retryable failed media items")
class RetryAlreadyRunningException : IllegalStateException("A retry child is already active")
class RetryParentUnavailableException : IllegalStateException("The retry parent is unavailable")
class RetryGateEvidenceUnavailableException : IllegalStateException("Protected-content approval must be renewed")
class RetrySourceDataUnavailableException(val unavailableItems: Int) :
    IllegalStateException("$unavailableItems failed media items lack durable local source metadata") {
    init { require(unavailableItems > 0) }
}

/** Creates a minimal, independently recoverable child job containing only failed media. */
class FailedItemRetryCreator(
    private val database: JobDatabase,
    private val codec: SensitiveValueCodec,
    private val gateEvidenceMaxAgeMillis: Long = BackgroundJobStore.DEFAULT_GATE_EVIDENCE_MAX_AGE_MILLIS,
    private val newJobId: () -> String = { UUID.randomUUID().toString() },
) {
    init { require(gateEvidenceMaxAgeMillis > 0) }
    private val retries = database.failedItemRetryDao()

    suspend fun create(accountLocalId: String, parentJobId: String, now: Long): String =
        database.withTransaction {
            require(accountLocalId.isNotBlank() && parentJobId.isNotBlank())
            require(now >= 0) { "Retry creation time must be a non-negative Unix epoch" }
            val parent = retries.terminalParent(accountLocalId, parentJobId)
                ?: throw RetryParentUnavailableException()
            if (!hasFreshGateEvidence(parent, now)) throw RetryGateEvidenceUnavailableException()
            if (retries.nonTerminalChildCount(accountLocalId, parentJobId) != 0) {
                throw RetryAlreadyRunningException()
            }
            val failedMediaCount = retries.failedMediaCount(accountLocalId, parentJobId)
            val retryableSourceCount = retries.retryableSourceCount(accountLocalId, parentJobId)
            if (failedMediaCount != retryableSourceCount) {
                throw RetrySourceDataUnavailableException(failedMediaCount - retryableSourceCount)
            }
            if (retryableSourceCount == 0) throw NoRetryableFailedItemsException()
            val newId = newJobId().also {
                require(SAFE_JOB_ID.matches(it) && it != parentJobId) { "Retry job ID is not filesystem-safe" }
            }
            val aggregate = scanRetryable(accountLocalId, parentJobId)
            check(aggregate.totalItems == retryableSourceCount.toLong())
            val child = ExportJobEntity(
                jobId = newId,
                parentJobId = parentJobId,
                accountLocalId = accountLocalId,
                chatId = parent.chatId,
                encryptedChatTitle = reencrypt(
                    parent.encryptedChatTitle, parentJobId, newId, "chat-title", parentJobId,
                    newRecordKey = newId,
                ),
                rangeStartEpochSeconds = parent.rangeStartEpochSeconds,
                rangeEndEpochSeconds = parent.rangeEndEpochSeconds,
                includedTypeFlags = parent.includedTypeFlags,
                jobPurpose = parent.jobPurpose,
                encryptedTargetTreeUri = requireNotNull(reencrypt(
                    parent.encryptedTargetTreeUri, parentJobId, newId, "target-tree-uri", parentJobId,
                    newRecordKey = newId,
                )),
                outputMode = parent.outputMode,
                state = JobState.READY,
                expectedItems = aggregate.totalItems,
                scannedItems = aggregate.totalItems,
                scanVisitedItems = aggregate.totalItems,
                textItems = aggregate.textItems,
                photoItems = aggregate.photoItems,
                videoItems = aggregate.videoItems,
                documentItems = aggregate.documentItems,
                otherItems = aggregate.otherItems,
                unknownSizeItems = aggregate.unknownSizeItems,
                sizeKnowledge = if (aggregate.unknownSizeItems == 0L) SizeKnowledge.VERIFIED else SizeKnowledge.UNVERIFIED,
                expectedBytes = aggregate.expectedBytes,
                networkPolicy = parent.networkPolicy,
                requiresCharging = parent.requiresCharging,
                protectedObserved = parent.protectedObserved,
                protectedGateStatus = if (parent.protectedObserved) {
                    ProtectedGateStatus.APPROVED
                } else {
                    ProtectedGateStatus.NOT_REQUIRED
                },
                gateEvidenceEpochMillis = parent.gateEvidenceEpochMillis.takeIf { parent.protectedObserved },
                gateEvidenceVersion = if (parent.protectedObserved) 1 else 0,
                createdAtEpochMillis = now,
                updatedAtEpochMillis = now,
            )
            retries.insertJob(child)
            copySenderSelections(accountLocalId, parentJobId, newId)
            copyRetryableRows(accountLocalId, parentJobId, newId, now)
            newId
        }

    private suspend fun scanRetryable(accountLocalId: String, parentJobId: String): RetryAggregate {
        var aggregate = RetryAggregate()
        forEachRetryablePage(accountLocalId, parentJobId) { messages ->
            messages.forEach { message ->
                val download = requireNotNull(retries.retryableDownload(
                    accountLocalId, parentJobId, message.chatId, message.messageId,
                ))
                aggregate = aggregate.add(message.messageType, download.expectedBytes)
            }
        }
        return aggregate
    }

    private suspend fun copyRetryableRows(
        accountLocalId: String,
        parentJobId: String,
        newId: String,
        now: Long,
    ) {
        var ordinal = 0L
        forEachRetryablePage(accountLocalId, parentJobId) { sources ->
            val messages = ArrayList<MessageItemEntity>(sources.size)
            val downloads = ArrayList<DownloadItemEntity>(sources.size)
            sources.forEach { source ->
                val message = source.copy(
                    jobId = newId,
                    ordinal = ordinal++,
                    encryptedContentPayload = reencrypt(
                        source.encryptedContentPayload, parentJobId, newId, "message-content",
                        "${source.chatId}:${source.messageId}",
                    ),
                    encryptedMediaReference = reencrypt(
                        source.encryptedMediaReference, parentJobId, newId, "media-reference",
                        "${source.chatId}:${source.messageId}",
                    ),
                    status = MessageItemState.INDEXED,
                    createdAtEpochMillis = now,
                    updatedAtEpochMillis = now,
                )
                messages += message
                downloads += requireNotNull(retries.retryableDownload(
                    accountLocalId, parentJobId, source.chatId, source.messageId,
                )).freshRetry(newId, now)
            }
            retries.insertMessages(messages)
            retries.insertDownloads(downloads)
        }
    }

    private suspend fun copySenderSelections(accountLocalId: String, parentJobId: String, newId: String) {
        var afterKind = ""
        var afterSenderId = Long.MIN_VALUE
        while (true) {
            val page = retries.senderSelectionsAfter(
                accountLocalId, parentJobId, afterKind, afterSenderId, PAGE_SIZE,
            )
            if (page.isEmpty()) return
            retries.insertSenderSelections(page.map { source ->
                JobSenderSelectionEntity(
                    jobId = newId,
                    senderId = source.senderId,
                    senderKind = source.senderKind,
                    encryptedDisplayName = reencrypt(
                        source.encryptedDisplayName, parentJobId, newId,
                        "sender-display-name", parentJobId, newRecordKey = newId,
                    ),
                )
            })
            val last = page.last()
            afterKind = last.senderKind.wireCode
            afterSenderId = last.senderId
            if (page.size < PAGE_SIZE) return
        }
    }

    private suspend fun forEachRetryablePage(
        accountLocalId: String,
        parentJobId: String,
        block: suspend (List<MessageItemEntity>) -> Unit,
    ) {
        var afterSentAt = Long.MIN_VALUE
        var afterChatId = Long.MIN_VALUE
        var afterMessageId = Long.MIN_VALUE
        while (true) {
            val page = retries.retryableMessagesAfter(
                accountLocalId, parentJobId, afterSentAt, afterChatId, afterMessageId, PAGE_SIZE,
            )
            if (page.isEmpty()) return
            block(page)
            val last = page.last()
            afterSentAt = last.sentAtEpochSeconds
            afterChatId = last.chatId
            afterMessageId = last.messageId
            if (page.size < PAGE_SIZE) return
        }
    }

    private fun reencrypt(
        value: EncryptedValue?,
        oldJobId: String,
        newJobId: String,
        field: String,
        oldRecordKey: String,
        newRecordKey: String = oldRecordKey,
    ): EncryptedValue? = value?.let {
        val plaintext = codec.decrypt(it, SensitiveFieldAad.forRecord(oldJobId, field, oldRecordKey))
        try {
            codec.encrypt(plaintext, SensitiveFieldAad.forRecord(newJobId, field, newRecordKey))
        } finally {
            plaintext.fill(0)
        }
    }

    private fun DownloadItemEntity.freshRetry(jobId: String, now: Long) = copy(
        jobId = jobId,
        tdlibFileId = null,
        downloadedBytes = 0,
        actualBytes = null,
        sha256 = null,
        decodedWidth = null,
        decodedHeight = null,
        durationMillis = null,
        tailSampleTimeMillis = null,
        decodedTailFrame = null,
        tempRelativeName = null,
        encryptedTargetDocumentUri = null,
        status = DownloadItemState.PENDING,
        attemptCount = 0,
        attemptGeneration = 0,
        downloadedMilestone = false,
        verifiedMilestone = false,
        copiedMilestone = false,
        failedMilestone = false,
        retryAtEpochMillis = null,
        failureCode = null,
        createdAtEpochMillis = now,
        updatedAtEpochMillis = now,
    )

    private fun hasFreshGateEvidence(parent: ExportJobEntity, now: Long): Boolean {
        if (!parent.protectedObserved) return true
        if (now < 0) return false
        val evidenceAt = parent.gateEvidenceEpochMillis ?: return false
        val minimum = if (now <= Long.MIN_VALUE + gateEvidenceMaxAgeMillis) {
            Long.MIN_VALUE
        } else {
            now - gateEvidenceMaxAgeMillis
        }
        return parent.protectedGateStatus == ProtectedGateStatus.APPROVED && evidenceAt in minimum..now
    }

    private data class RetryAggregate(
        val totalItems: Long = 0,
        val textItems: Long = 0,
        val photoItems: Long = 0,
        val videoItems: Long = 0,
        val documentItems: Long = 0,
        val otherItems: Long = 0,
        val unknownSizeItems: Long = 0,
        val expectedBytes: Long = 0,
    ) {
        fun add(type: ArchiveMessageType, expected: Long?): RetryAggregate = copy(
            totalItems = Math.addExact(totalItems, 1),
            textItems = textItems + if (type == ArchiveMessageType.TEXT) 1 else 0,
            photoItems = photoItems + if (type == ArchiveMessageType.PHOTO) 1 else 0,
            videoItems = videoItems + if (type == ArchiveMessageType.VIDEO) 1 else 0,
            documentItems = documentItems + if (type == ArchiveMessageType.DOCUMENT) 1 else 0,
            otherItems = otherItems + if (type == ArchiveMessageType.OTHER) 1 else 0,
            unknownSizeItems = unknownSizeItems + if (expected == null) 1 else 0,
            expectedBytes = saturatingAdd(expectedBytes, expected ?: 0),
        )
    }

    private companion object {
        const val PAGE_SIZE = 128
        val SAFE_JOB_ID = Regex("[A-Za-z0-9._-]{1,128}")
        fun saturatingAdd(left: Long, right: Long): Long =
            if (right > 0 && left > Long.MAX_VALUE - right) Long.MAX_VALUE else left + right
    }
}
