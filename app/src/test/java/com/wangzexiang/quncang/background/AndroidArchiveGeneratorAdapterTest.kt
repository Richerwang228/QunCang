package com.wangzexiang.quncang.background

import com.wangzexiang.quncang.export.DateTimeFormatKind
import com.wangzexiang.quncang.export.DateTimePartPrecision as ExportPrecision
import com.wangzexiang.quncang.export.ExportTextEntityType
import com.wangzexiang.quncang.export.TextEntityParameters as ExportParameters
import com.wangzexiang.quncang.jobs.ScannedMessageContentPayloadCodec
import com.wangzexiang.quncang.jobs.OutputCommitFailure
import com.wangzexiang.quncang.jobs.OutputCommitResult
import com.wangzexiang.quncang.jobs.model.ArchiveMessageType
import com.wangzexiang.quncang.telegram.api.ArchiveMessageContent
import com.wangzexiang.quncang.telegram.api.DateTimeFormatting
import com.wangzexiang.quncang.telegram.api.DateTimePartPrecision
import com.wangzexiang.quncang.telegram.api.FormattedMessageText
import com.wangzexiang.quncang.telegram.api.MessageTextEntity
import com.wangzexiang.quncang.telegram.api.TextEntityKind
import com.wangzexiang.quncang.telegram.api.TextEntityParameters
import com.wangzexiang.quncang.storage.PublishFailureCode
import java.io.ByteArrayOutputStream
import java.io.DataOutputStream
import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Test

class AndroidArchiveGeneratorAdapterTest {
    @Test
    fun typedScannerPayloadMapsEveryCurrentEntityParameterWithoutLoss() {
        val cases = listOf(
            entity(TextEntityKind.MENTION) to ExportTextEntityType.MENTION,
            entity(TextEntityKind.HASHTAG) to ExportTextEntityType.HASHTAG,
            entity(TextEntityKind.CASHTAG) to ExportTextEntityType.CASHTAG,
            entity(TextEntityKind.BOT_COMMAND) to ExportTextEntityType.BOT_COMMAND,
            entity(TextEntityKind.URL) to ExportTextEntityType.URL,
            entity(TextEntityKind.EMAIL) to ExportTextEntityType.EMAIL_ADDRESS,
            entity(TextEntityKind.PHONE) to ExportTextEntityType.PHONE_NUMBER,
            entity(TextEntityKind.BANK_CARD) to ExportTextEntityType.BANK_CARD_NUMBER,
            entity(TextEntityKind.BOLD) to ExportTextEntityType.BOLD,
            entity(TextEntityKind.ITALIC) to ExportTextEntityType.ITALIC,
            entity(TextEntityKind.UNDERLINE) to ExportTextEntityType.UNDERLINE,
            entity(TextEntityKind.STRIKETHROUGH) to ExportTextEntityType.STRIKETHROUGH,
            entity(TextEntityKind.SPOILER) to ExportTextEntityType.SPOILER,
            entity(TextEntityKind.CODE) to ExportTextEntityType.CODE,
            entity(TextEntityKind.PRE) to ExportTextEntityType.PRE,
            entity(TextEntityKind.BLOCK_QUOTE) to ExportTextEntityType.BLOCK_QUOTE,
            entity(TextEntityKind.EXPANDABLE_BLOCK_QUOTE) to ExportTextEntityType.EXPANDABLE_BLOCK_QUOTE,
            entity(TextEntityKind.PRE_CODE, TextEntityParameters.PreCode("kotlin")) to ExportTextEntityType.PRE_CODE,
            entity(TextEntityKind.TEXT_URL, TextEntityParameters.TextUrl("https://example.com/x")) to ExportTextEntityType.TEXT_URL,
            entity(TextEntityKind.MENTION_NAME, TextEntityParameters.MentionName(42)) to ExportTextEntityType.MENTION_NAME,
            entity(TextEntityKind.CUSTOM_EMOJI, TextEntityParameters.CustomEmoji(99)) to ExportTextEntityType.CUSTOM_EMOJI,
            entity(TextEntityKind.MEDIA_TIMESTAMP, TextEntityParameters.MediaTimestamp(17)) to ExportTextEntityType.MEDIA_TIMESTAMP,
            entity(
                TextEntityKind.DATE_TIME,
                TextEntityParameters.DateTime(
                    1_800_000_000,
                    DateTimeFormatting.Absolute(DateTimePartPrecision.Short, DateTimePartPrecision.Long, true),
                ),
            ) to ExportTextEntityType.DATE_TIME,
        )

        cases.forEach { (sourceEntity, expectedType) ->
            val source = ArchiveMessageContent.Text(FormattedMessageText("hello", listOf(sourceEntity)))
            val decoded = ArchiveContentPayloadDecoder.decode(
                ScannedMessageContentPayloadCodec.encode(source), ArchiveMessageType.TEXT,
            )
            val actual = decoded.text!!.entities.single()
            assertEquals(expectedType, actual.type)
            when (val parameters = sourceEntity.parameters) {
                TextEntityParameters.None -> assertEquals(ExportParameters.None, actual.parameters)
                is TextEntityParameters.PreCode ->
                    assertEquals(ExportParameters.PreCode(parameters.language), actual.parameters)
                is TextEntityParameters.TextUrl ->
                    assertEquals(ExportParameters.TextUrl(parameters.url), actual.parameters)
                is TextEntityParameters.MentionName ->
                    assertEquals(ExportParameters.MentionName(parameters.userId.toString()), actual.parameters)
                is TextEntityParameters.CustomEmoji ->
                    assertEquals(ExportParameters.CustomEmoji(parameters.customEmojiId.toString()), actual.parameters)
                is TextEntityParameters.MediaTimestamp ->
                    assertEquals(ExportParameters.MediaTimestamp(parameters.seconds), actual.parameters)
                is TextEntityParameters.DateTime -> {
                    val mapped = actual.parameters as ExportParameters.DateTime
                    assertEquals(parameters.unixTime, mapped.unixTime)
                    assertEquals(DateTimeFormatKind.ABSOLUTE, mapped.format.kind)
                    assertEquals(ExportPrecision.SHORT, mapped.format.timePrecision)
                    assertEquals(ExportPrecision.LONG, mapped.format.datePrecision)
                    assertEquals(true, mapped.format.showDayOfWeek)
                }
                is TextEntityParameters.RawUnknown -> error("Not part of current TDLib mapping")
            }
        }
    }

    @Test
    fun allDateTimeFormattingModesArePreserved() {
        val formats = listOf(
            DateTimeFormatting.Original to DateTimeFormatKind.ORIGINAL,
            DateTimeFormatting.Relative to DateTimeFormatKind.RELATIVE,
            DateTimeFormatting.Absolute(DateTimePartPrecision.None, DateTimePartPrecision.Short, false) to
                DateTimeFormatKind.ABSOLUTE,
        )
        formats.forEach { (format, expected) ->
            val content = ArchiveMessageContent.Text(
                FormattedMessageText(
                    "x",
                    listOf(entity(TextEntityKind.DATE_TIME, TextEntityParameters.DateTime(100, format))),
                ),
            )
            val decoded = ArchiveContentPayloadDecoder.decode(
                ScannedMessageContentPayloadCodec.encode(content), ArchiveMessageType.TEXT,
            )
            val parameter = decoded.text!!.entities.single().parameters as ExportParameters.DateTime
            assertEquals(expected, parameter.format.kind)
        }
    }

    @Test
    fun mediaMetadataAndCaptionSurviveAuthenticatedPayloadBoundary() {
        val content = ArchiveMessageContent.Document(
            original = com.wangzexiang.quncang.telegram.api.TelegramFileSnapshot(
                fileId = 1,
                declaredSize = 7,
                expectedSize = 7,
                localPath = "",
                canBeDownloaded = true,
                isDownloadingActive = false,
                isDownloadingCompleted = false,
                downloadedSize = 0,
            ),
            fileName = "报告 😀.pdf",
            mimeType = "application/pdf",
            caption = FormattedMessageText("caption", listOf(entity(TextEntityKind.BOLD))),
        )
        val decoded = ArchiveContentPayloadDecoder.decode(
            ScannedMessageContentPayloadCodec.encode(content), ArchiveMessageType.DOCUMENT,
        )
        assertEquals("报告 😀.pdf", decoded.originalFileName)
        assertEquals("application/pdf", decoded.mimeType)
        assertEquals("caption", decoded.caption!!.text)
        assertEquals(ExportTextEntityType.BOLD, decoded.caption!!.entities.single().type)
    }

    @Test
    fun legacyPayloadRemainsReadableButTypeAndTrailingBytesAreStrict() {
        val legacy = ByteArrayOutputStream().also { bytes ->
            DataOutputStream(bytes).use { output ->
                output.writeUTF("TEXT")
                output.writeUTF("legacy")
                output.writeInt(0)
            }
        }.toByteArray()
        assertEquals(
            "legacy",
            ArchiveContentPayloadDecoder.decode(legacy, ArchiveMessageType.TEXT).text!!.text,
        )
        assertThrows(IllegalArgumentException::class.java) {
            ArchiveContentPayloadDecoder.decode(legacy, ArchiveMessageType.PHOTO)
        }
        assertThrows(Exception::class.java) {
            ArchiveContentPayloadDecoder.decode(legacy + 1, ArchiveMessageType.TEXT)
        }
    }

    @Test
    fun futureUnknownEntityNeverProducesAFalseCompleteExport() {
        val unknown = ArchiveMessageContent.Text(
            FormattedMessageText(
                "x",
                listOf(entity(TextEntityKind.OTHER, TextEntityParameters.RawUnknown(12345))),
            ),
        )
        val encoded = ScannedMessageContentPayloadCodec.encode(unknown)
        assertThrows(IllegalArgumentException::class.java) {
            ArchiveContentPayloadDecoder.decode(encoded, ArchiveMessageType.TEXT)
        }
    }

    @Test
    fun archiveCommitFailuresPreserveRetryPermissionAndHardFailureSemantics() {
        assertEquals(
            ArchiveOutputPermissionException::class,
            archiveCommitFailureException(
                OutputCommitResult.Failed(OutputCommitFailure.STORAGE, PublishFailureCode.PERMISSION_DENIED),
            )::class,
        )
        assertEquals(
            ArchiveOutputRetryException::class,
            archiveCommitFailureException(
                OutputCommitResult.Failed(OutputCommitFailure.STORAGE, PublishFailureCode.PROVIDER_UNAVAILABLE),
            )::class,
        )
        assertEquals(
            ArchiveOutputRetryException::class,
            archiveCommitFailureException(OutputCommitResult.Failed(OutputCommitFailure.CLEANUP_PENDING))::class,
        )
        assertEquals(
            java.io.IOException::class,
            archiveCommitFailureException(OutputCommitResult.Failed(OutputCommitFailure.JOURNAL))::class,
        )
    }

    private fun entity(
        kind: TextEntityKind,
        parameters: TextEntityParameters = TextEntityParameters.None,
    ) = MessageTextEntity(0, 1, kind, parameters)
}
