package com.wangzexiang.quncang.jobs

import com.wangzexiang.quncang.jobs.db.entity.DownloadItemEntity
import com.wangzexiang.quncang.jobs.db.entity.ExportJobEntity
import com.wangzexiang.quncang.jobs.db.entity.MessageItemEntity
import com.wangzexiang.quncang.jobs.model.ArchiveMessageType
import com.wangzexiang.quncang.jobs.model.JobState
import com.wangzexiang.quncang.jobs.model.SenderKind
import com.wangzexiang.quncang.jobs.security.EncryptedValue
import com.wangzexiang.quncang.storage.SizeKnowledge
import com.wangzexiang.quncang.telegram.api.ArchiveMessage
import com.wangzexiang.quncang.telegram.api.ArchiveMessageContent
import com.wangzexiang.quncang.telegram.api.FormattedMessageText
import com.wangzexiang.quncang.telegram.api.MessageContentKind
import com.wangzexiang.quncang.telegram.api.MessagePage
import com.wangzexiang.quncang.telegram.api.MessageSearchRequest
import com.wangzexiang.quncang.telegram.api.SenderRef
import com.wangzexiang.quncang.telegram.api.TelegramFileSnapshot
import com.wangzexiang.quncang.telegram.api.TelegramMessageService
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.emptyFlow
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

class MessageScannerTest {
    @Test fun rawPagesAdvanceThroughShortAndEmptyPagesAndFilterLocally() = runTest {
        val wanted = SenderRef.User(7)
        val service = FakeMessageService(
            mutableListOf(
                MessagePage(
                    listOf(
                        message(1, SenderRef.User(8), 10, ArchiveMessageContent.Text(FormattedMessageText("other"))),
                        message(2, wanted, 20, photo(size = 10)),
                    ),
                    nextFromMessageId = 90,
                    approximateTotalCount = 4,
                    scannedMessageCount = 2,
                ),
                MessagePage(emptyList(), 80, 4, scannedMessageCount = 0),
                MessagePage(
                    listOf(message(3, wanted, 30, photo(size = 0))),
                    nextFromMessageId = 0,
                    approximateTotalCount = 4,
                    scannedMessageCount = 1,
                ),
            ),
        )
        val store = FakeScanStore(job())
        val scanner = MessageScanner(service, store, mapper(), clock = { 50 })

        val summary = scanner.scan(
            "job",
            MessageScanFilter(
                chatId = 100,
                sender = wanted,
                minDateInclusive = 15,
                contentKinds = setOf(MessageContentKind.PHOTO),
            ),
            "owner",
        )

        assertEquals(listOf(0L, 90L, 80L), service.requests.map { it.fromMessageId })
        service.requests.forEach {
            assertNull(it.sender)
            assertNull(it.minDateInclusive)
            assertEquals(MessageContentKind.entries.toSet(), it.contentKinds)
        }
        assertEquals(3L, summary.visitedItems)
        assertEquals(2L, summary.matchedItems)
        assertEquals(2L, summary.photoItems)
        assertEquals(10L, summary.mediaBytes.knownBytes.value)
        assertEquals(1L, summary.mediaBytes.unknownItemCount)
        assertEquals(SizeKnowledge.UNVERIFIED, summary.mediaBytes.knowledge)
        assertEquals(listOf(1L, 2L), store.pages.flatMap { it.messages }.map { it.ordinal })
        assertEquals(listOf(90L, 80L, 0L), store.pages.map { it.nextFromMessageId })
    }

    @Test fun nonTerminalCursorCycleIsRejectedBeforeThirdCheckpoint() {
        val wanted = SenderRef.User(7)
        val service = FakeMessageService(
            mutableListOf(
                MessagePage(emptyList(), 10, 0, 0),
                MessagePage(emptyList(), 20, 0, 0),
                MessagePage(emptyList(), 10, 0, 0),
            ),
        )
        val store = FakeScanStore(job())

        assertThrows(RepeatedScanCursorException::class.java) {
            kotlinx.coroutines.test.runTest {
                MessageScanner(service, store, mapper()).scan(
                    "job",
                    MessageScanFilter(chatId = 100),
                    "owner",
                )
            }
        }

        assertEquals(2, store.pages.size)
        assertEquals(listOf(10L, 20L), store.pages.map { it.nextFromMessageId })
    }

    @Test fun incrementalScanStopsAtCommittedAnchorAndOnlyKeepsNewerMessages() = runTest {
        val sender = SenderRef.User(7)
        val service = FakeMessageService(mutableListOf(
            MessagePage(
                listOf(
                    message(130, sender, 30, photo(1)),
                    message(120, sender, 20, photo(1)),
                    message(100, sender, 10, photo(1)),
                    message(90, sender, 5, photo(1)),
                ),
                nextFromMessageId = 80,
                approximateTotalCount = 10,
                scannedMessageCount = 4,
            ),
        ))
        val store = FakeScanStore(job())

        val summary = MessageScanner(service, store, mapper()).scan(
            "job",
            MessageScanFilter(
                chatId = 100,
                minimumMessageIdExclusive = 100,
                committedMessageAnchors = listOf(100, 99),
                contentKinds = setOf(MessageContentKind.PHOTO),
            ),
            "owner",
        )

        assertEquals(1, service.requests.size)
        assertEquals(listOf(130L, 120L), store.pages.single().messages.map { it.messageId })
        assertEquals(0L, store.pages.single().nextFromMessageId)
        assertEquals(2L, summary.matchedItems)
    }

    @Test fun ordinalOverflowPausesBeforeMappingOrCheckpoint() {
        val service = FakeMessageService(
            mutableListOf(
                MessagePage(
                    listOf(message(99, SenderRef.User(7), 10, photo(1))),
                    nextFromMessageId = 0,
                    approximateTotalCount = 1,
                    scannedMessageCount = 1,
                ),
            ),
        )
        val store = FakeScanStore(job().copy(scanVisitedItems = Long.MAX_VALUE))

        assertThrows(ScanProtocolInvariantException::class.java) {
            kotlinx.coroutines.test.runTest {
                MessageScanner(service, store, mapper()).scan(
                    "job",
                    MessageScanFilter(chatId = 100),
                    "owner",
                )
            }
        }
        assertTrue(store.pages.isEmpty())
    }

    @Test fun scanObjectsAndExceptionsDoNotRenderIdentifiers() {
        val secretJob = "secret-job-8142"
        val secretChat = 9_876_543_210L
        val secretMessage = 8_765_432_109L
        val source = message(1, SenderRef.User(7), 10, photo(1)).copy(
            chatId = secretChat,
            messageId = secretMessage,
        )
        val mapped = mapper().map(secretJob, 44, source, 50)
        val values = listOf(
            MessageScanFilter(chatId = secretChat, sender = SenderRef.User(7)).toString(),
            mapped.toString(),
            mapped.message.toString(),
            mapped.download.toString(),
            ScannedMessagePage(listOf(mapped.message), listOfNotNull(mapped.download), 12345).toString(),
            job().copy(jobId = secretJob, chatId = secretChat).toString(),
            RepeatedScanCursorException().toString(),
        )
        values.forEach { rendered ->
            assertTrue(rendered, secretJob !in rendered)
            assertTrue(rendered, secretChat.toString() !in rendered)
            assertTrue(rendered, secretMessage.toString() !in rendered)
            assertTrue(rendered, "12345" !in rendered)
        }
    }

    private fun mapper() = ScannedMessageMapper { jobId, ordinal, source, now ->
        val file = (source.content as ArchiveMessageContent.Photo).original
        val entity = MessageItemEntity(
            jobId, source.chatId, source.messageId, ordinal, source.sender!!.stableId,
            SenderKind.USER, source.date.toLong(), messageType = ArchiveMessageType.PHOTO,
            encryptedContentPayload = EncryptedValue.fromCiphertext(byteArrayOf(1)),
            createdAtEpochMillis = now, updatedAtEpochMillis = now,
        )
        MappedScannedMessage(
            entity,
            DownloadItemEntity(
                jobId, source.chatId, source.messageId, file.fileId, "photo", "image/jpeg",
                file.bestKnownSize.takeIf { it > 0 }, targetRelativeName = "$ordinal.jpg",
                createdAtEpochMillis = now, updatedAtEpochMillis = now,
            ),
        )
    }

    private fun job() = ExportJobEntity(
        jobId = "job", accountLocalId = "account", chatId = 100, includedTypeFlags = 1,
        encryptedTargetTreeUri = EncryptedValue.fromCiphertext(byteArrayOf(1)),
        state = JobState.SCANNING, ownerRunToken = "owner", ownerLeaseUntilEpochMillis = 1_000,
        createdAtEpochMillis = 1, updatedAtEpochMillis = 1,
    )

    private fun message(id: Long, sender: SenderRef, date: Int, content: ArchiveMessageContent) = ArchiveMessage(
        chatId = 100, messageId = id, sender = sender, date = date, editDate = 0,
        canBeSaved = true, mediaAlbumId = if (id == 3L) 55 else 0, replyToMessageId = null,
        content = content,
    )

    private fun photo(size: Long) = ArchiveMessageContent.Photo(
        TelegramFileSnapshot(10 + size.toInt(), size, 0, "", true, false, false, 0),
        10, 10, FormattedMessageText("caption"),
    )

    private class FakeMessageService(private val pages: MutableList<MessagePage>) : TelegramMessageService {
        val requests = mutableListOf<MessageSearchRequest>()
        override suspend fun searchPage(request: MessageSearchRequest): MessagePage {
            requests += request
            return pages.removeAt(0)
        }
        override fun scan(request: MessageSearchRequest): Flow<MessagePage> = emptyFlow()
    }

    private class FakeScanStore(initial: ExportJobEntity) : MessageScanCheckpointStore {
        var job = initial
        val pages = mutableListOf<ScannedMessagePage>()
        override suspend fun getJob(jobId: String) = job
        override suspend fun insertScannedPage(
            jobId: String,
            page: ScannedMessagePage,
            expectedCursor: Long?,
            expectedCheckpointVersion: Long,
            ownerRunToken: String,
            now: Long,
        ): Int {
            assertEquals(job.scanNextFromMessageId, expectedCursor)
            assertEquals(job.checkpointVersion, expectedCheckpointVersion)
            pages += page
            val unknown = page.downloads.count { it.expectedBytes == null }.toLong()
            job = job.copy(
                scanNextFromMessageId = page.nextFromMessageId,
                checkpointVersion = job.checkpointVersion + 1,
                scanVisitedItems = job.scanVisitedItems + page.visitedItems,
                scannedItems = job.scannedItems + page.messages.size,
                expectedItems = job.expectedItems + page.messages.size,
                photoItems = job.photoItems + page.messages.count { it.messageType == ArchiveMessageType.PHOTO },
                expectedBytes = job.expectedBytes + page.downloads.sumOf { it.expectedBytes ?: 0 },
                unknownSizeItems = job.unknownSizeItems + unknown,
                sizeKnowledge = if (job.unknownSizeItems + unknown > 0) {
                    SizeKnowledge.UNVERIFIED
                } else SizeKnowledge.VERIFIED,
            )
            return page.messages.size
        }
    }
}
