package com.wangzexiang.quncang.jobs

import com.wangzexiang.quncang.jobs.db.entity.DownloadItemEntity
import com.wangzexiang.quncang.jobs.db.entity.AccountEntity
import com.wangzexiang.quncang.jobs.db.entity.ExportJobEntity
import com.wangzexiang.quncang.jobs.db.entity.MessageItemEntity
import com.wangzexiang.quncang.jobs.model.ArchiveMessageType
import com.wangzexiang.quncang.jobs.model.DownloadItemState
import com.wangzexiang.quncang.jobs.model.JobState
import com.wangzexiang.quncang.jobs.model.SenderKind
import com.wangzexiang.quncang.jobs.security.EncryptedValue

internal fun encrypted(vararg bytes: Int) =
    EncryptedValue.fromCiphertext(bytes.map(Int::toByte).toByteArray())

internal fun testAccount(now: Long = 1) = AccountEntity(
    accountLocalId = "local-account",
    createdAtEpochMillis = now,
    updatedAtEpochMillis = now,
)

internal fun testJob(
    id: String = "job-1",
    state: JobState = JobState.CREATED,
    owner: String? = null,
    now: Long = 1,
) = ExportJobEntity(
    jobId = id,
    accountLocalId = "local-account",
    chatId = 100,
    includedTypeFlags = 3,
    encryptedTargetTreeUri = encrypted(1, 2, 3),
    state = state,
    ownerRunToken = owner,
    createdAtEpochMillis = now,
    updatedAtEpochMillis = now,
)

internal fun testMessage(
    messageId: Long,
    ordinal: Long = messageId,
    jobId: String = "job-1",
    now: Long = 1,
) = MessageItemEntity(
    jobId = jobId,
    chatId = 100,
    messageId = messageId,
    ordinal = ordinal,
    senderId = 200,
    senderKind = SenderKind.USER,
    sentAtEpochSeconds = 1_700_000_000,
    messageType = ArchiveMessageType.PHOTO,
    encryptedContentPayload = encrypted(9),
    encryptedMediaReference = encrypted(8),
    createdAtEpochMillis = now,
    updatedAtEpochMillis = now,
)

internal fun testDownload(
    messageId: Long,
    jobId: String = "job-1",
    state: DownloadItemState = DownloadItemState.PENDING,
    now: Long = 1,
) = DownloadItemEntity(
    jobId = jobId,
    chatId = 100,
    messageId = messageId,
    tdlibFileId = messageId.toInt(),
    mediaKind = "photo",
    mimeType = "image/jpeg",
    expectedBytes = 10,
    targetRelativeName = "$messageId.jpg",
    status = state,
    createdAtEpochMillis = now,
    updatedAtEpochMillis = now,
)

internal fun pageOf(vararg ids: Long, startOrdinal: Long = 0, jobId: String = "job-1") =
    ScannedMessagePage(
        messages = ids.mapIndexed { index, id -> testMessage(id, startOrdinal + index, jobId) },
        downloads = ids.map { testDownload(it, jobId) },
        nextFromMessageId = ids.lastOrNull(),
    )
