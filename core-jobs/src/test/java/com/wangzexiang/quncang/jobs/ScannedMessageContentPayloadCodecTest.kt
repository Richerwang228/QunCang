package com.wangzexiang.quncang.jobs

import com.wangzexiang.quncang.telegram.api.ArchiveMessageContent
import com.wangzexiang.quncang.telegram.api.DateTimeFormatting
import com.wangzexiang.quncang.telegram.api.DateTimePartPrecision
import com.wangzexiang.quncang.telegram.api.FormattedMessageText
import com.wangzexiang.quncang.telegram.api.MessageTextEntity
import com.wangzexiang.quncang.telegram.api.TextEntityKind
import com.wangzexiang.quncang.telegram.api.TextEntityParameters
import java.io.ByteArrayOutputStream
import java.io.DataOutputStream
import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

class ScannedMessageContentPayloadCodecTest {
    @Test fun typedEntityArgumentsRoundTripWithoutLoss() {
        val entities = listOf(
            MessageTextEntity(0, 1, TextEntityKind.BOLD),
            MessageTextEntity(1, 1, TextEntityKind.PRE_CODE, TextEntityParameters.PreCode("kotlin")),
            MessageTextEntity(2, 1, TextEntityKind.TEXT_URL, TextEntityParameters.TextUrl("https://secret.test/")),
            MessageTextEntity(3, 1, TextEntityKind.MENTION_NAME, TextEntityParameters.MentionName((1L shl 40) - 1)),
            MessageTextEntity(4, 1, TextEntityKind.CUSTOM_EMOJI, TextEntityParameters.CustomEmoji(8_888_888_888L)),
            MessageTextEntity(5, 1, TextEntityKind.MEDIA_TIMESTAMP, TextEntityParameters.MediaTimestamp(Int.MAX_VALUE)),
            MessageTextEntity(
                6, 1, TextEntityKind.DATE_TIME,
                TextEntityParameters.DateTime(Int.MAX_VALUE, DateTimeFormatting.Original),
            ),
            MessageTextEntity(
                7, 1, TextEntityKind.DATE_TIME,
                TextEntityParameters.DateTime(1, DateTimeFormatting.Relative),
            ),
            MessageTextEntity(
                8, 1, TextEntityKind.DATE_TIME,
                TextEntityParameters.DateTime(
                    1_800_000_000,
                    DateTimeFormatting.Absolute(
                        DateTimePartPrecision.Long,
                        DateTimePartPrecision.Short,
                        true,
                    ),
                ),
            ),
            MessageTextEntity(
                9, 1, TextEntityKind.DATE_TIME,
                TextEntityParameters.DateTime(7, DateTimeFormatting.RawUnknown(-12345)),
            ),
            MessageTextEntity(
                10, 1, TextEntityKind.DATE_TIME,
                TextEntityParameters.DateTime(
                    8,
                    DateTimeFormatting.Absolute(
                        DateTimePartPrecision.RawUnknown(null),
                        DateTimePartPrecision.RawUnknown(24680),
                        false,
                    ),
                ),
            ),
            MessageTextEntity(11, 1, TextEntityKind.OTHER, TextEntityParameters.RawUnknown(null)),
            MessageTextEntity(12, 1, TextEntityKind.OTHER, TextEntityParameters.RawUnknown(-87654)),
        )
        val source = ArchiveMessageContent.Text(FormattedMessageText("abcdefghijklm", entities))

        val decoded = ScannedMessageContentPayloadCodec.decode(
            ScannedMessageContentPayloadCodec.encode(source),
        )

        assertEquals(
            ScannedMessageContentPayload.Text(FormattedMessageText("abcdefghijklm", entities)),
            decoded,
        )
    }

    @Test fun everyContentVariantRoundTrips() {
        val caption = FormattedMessageText("caption")
        val values = listOf<ScannedMessageContentPayload>(
            ScannedMessageContentPayload.Text(caption),
            ScannedMessageContentPayload.Photo(10, 20, caption),
            ScannedMessageContentPayload.Video(30, 40, 50, "secret.mp4", "video/mp4", caption),
            ScannedMessageContentPayload.Document("secret.bin", "application/octet-stream", caption),
            ScannedMessageContentPayload.Other("constructor:123"),
        )
        values.forEach { value ->
            assertEquals(value, ScannedMessageContentPayloadCodec.decode(ScannedMessageContentPayloadCodec.encode(value)))
            assertTrue(value.toString(), "secret" !in value.toString())
        }
    }

    @Test fun legacyPayloadIsDecodedAndDateTimeUsesHonestOriginalFormatting() {
        val legacy = ByteArrayOutputStream().use { bytes ->
            DataOutputStream(bytes).use { output ->
                output.writeUTF("TEXT")
                output.writeUTF("date")
                output.writeInt(2)
                output.writeLegacyEntity(0, 2, "DATE_TIME", null, 1_800_000_000L, -1544268588)
                output.writeLegacyEntity(2, 2, "OTHER", null, null, 0x13572468)
            }
            bytes.toByteArray()
        }

        val decoded = ScannedMessageContentPayloadCodec.decode(legacy) as ScannedMessageContentPayload.Text

        assertEquals(
            TextEntityParameters.DateTime(1_800_000_000, DateTimeFormatting.Original),
            decoded.text.entities[0].parameters,
        )
        assertEquals(TextEntityParameters.RawUnknown(0x13572468), decoded.text.entities[1].parameters)
    }

    @Test fun legacyKnownKindsRequireTheirExactPinnedTdlib186Constructor() {
        data class LegacyCase(
            val kind: TextEntityKind,
            val constructor: Int,
            val text: String? = null,
            val numeric: Long? = null,
        )
        val cases = listOf(
            LegacyCase(TextEntityKind.MENTION, 934535013),
            LegacyCase(TextEntityKind.HASHTAG, -1023958307),
            LegacyCase(TextEntityKind.CASHTAG, 1222915915),
            LegacyCase(TextEntityKind.BOT_COMMAND, -1150997581),
            LegacyCase(TextEntityKind.URL, -1312762756),
            LegacyCase(TextEntityKind.EMAIL, 1425545249),
            LegacyCase(TextEntityKind.PHONE, -1160140246),
            LegacyCase(TextEntityKind.BANK_CARD, 105986320),
            LegacyCase(TextEntityKind.BOLD, -1128210000),
            LegacyCase(TextEntityKind.ITALIC, -118253987),
            LegacyCase(TextEntityKind.UNDERLINE, 792317842),
            LegacyCase(TextEntityKind.STRIKETHROUGH, 961529082),
            LegacyCase(TextEntityKind.SPOILER, 544019899),
            LegacyCase(TextEntityKind.CODE, -974534326),
            LegacyCase(TextEntityKind.PRE, 1648958606),
            LegacyCase(TextEntityKind.PRE_CODE, -945325397, text = "kotlin"),
            LegacyCase(TextEntityKind.BLOCK_QUOTE, -1003999032),
            LegacyCase(TextEntityKind.EXPANDABLE_BLOCK_QUOTE, 36572261),
            LegacyCase(TextEntityKind.TEXT_URL, 445719651, text = "https://example.test/"),
            LegacyCase(TextEntityKind.MENTION_NAME, -1570974289, numeric = 1234),
            LegacyCase(TextEntityKind.CUSTOM_EMOJI, 1724820677, numeric = 5678),
            LegacyCase(TextEntityKind.MEDIA_TIMESTAMP, -1841898992, numeric = 0),
            LegacyCase(TextEntityKind.DATE_TIME, -1544268588, numeric = 1_800_000_000),
        )

        assertEquals(TextEntityKind.entries.size - 1, cases.size)
        cases.forEach { case ->
            val decoded = ScannedMessageContentPayloadCodec.decode(
                legacyTextPayload(case.kind.name, case.text, case.numeric, case.constructor),
            ) as ScannedMessageContentPayload.Text
            assertEquals(case.kind, decoded.text.entities.single().kind)
        }
    }

    @Test fun legacyConstructorContradictionsAndNullsFailClosedWhileFutureKindsArePreserved() {
        val contradictoryKnownKind = legacyTextPayload(
            TextEntityKind.BOLD.name, null, null, -118253987,
        )
        val missingKnownConstructor = legacyTextPayload(
            TextEntityKind.BOLD.name, null, null, null,
        )
        val missingUnknownConstructor = legacyTextPayload(
            "FUTURE_TDLIB_KIND", null, null, null,
        )
        val unknownNameWithPinnedKnownConstructor = legacyTextPayload(
            "FUTURE_TDLIB_KIND", null, null, -1128210000,
        )
        listOf(
            contradictoryKnownKind,
            missingKnownConstructor,
            missingUnknownConstructor,
            unknownNameWithPinnedKnownConstructor,
        ).forEach { payload ->
            assertThrows(InvalidScannedMessagePayloadException::class.java) {
                ScannedMessageContentPayloadCodec.decode(payload)
            }
        }

        val future = ScannedMessageContentPayloadCodec.decode(
            legacyTextPayload("FUTURE_TDLIB_KIND", null, null, 0x13572468),
        ) as ScannedMessageContentPayload.Text
        assertEquals(TextEntityKind.OTHER, future.text.entities.single().kind)
        assertEquals(TextEntityParameters.RawUnknown(0x13572468), future.text.entities.single().parameters)
    }

    @Test fun invalidLegacyEntityIsRejectedInsteadOfCorrected() {
        val missingMentionId = ByteArrayOutputStream().use { bytes ->
            DataOutputStream(bytes).use { output ->
                output.writeUTF("TEXT"); output.writeUTF("x"); output.writeInt(1)
                output.writeLegacyEntity(0, 1, "MENTION_NAME", null, null, -1570974289)
            }
            bytes.toByteArray()
        }
        val zeroLength = ByteArrayOutputStream().use { bytes ->
            DataOutputStream(bytes).use { output ->
                output.writeUTF("TEXT"); output.writeUTF("x"); output.writeInt(1)
                output.writeLegacyEntity(0, 0, "BOLD", null, null, -1128210000)
            }
            bytes.toByteArray()
        }
        listOf(missingMentionId, zeroLength).forEach { payload ->
            assertThrows(InvalidScannedMessagePayloadException::class.java) {
                ScannedMessageContentPayloadCodec.decode(payload)
            }
        }
    }

    @Test fun malformedOrAmbiguousPayloadsAreRejected() {
        val valid = ScannedMessageContentPayloadCodec.encode(
            ScannedMessageContentPayload.Text(FormattedMessageText("safe")),
        )
        val unsupportedVersion = valid.copyOf().also { it[7] = 99 }
        val trailing = valid + byteArrayOf(1)
        val truncated = valid.copyOf(valid.size - 1)
        val hugeDeclaredText = rawV2Text(textLength = 4 * 1024 * 1024 + 1)
        val unknownParameterTag = rawV2Entity(parameterTag = 255)

        listOf(unsupportedVersion, trailing, truncated, hugeDeclaredText, unknownParameterTag).forEach { payload ->
            assertThrows(InvalidScannedMessagePayloadException::class.java) {
                ScannedMessageContentPayloadCodec.decode(payload)
            }
        }
    }

    @Test fun modelRejectsMismatchedTypedArgumentsAndOverflowingRange() {
        assertThrows(IllegalArgumentException::class.java) {
            MessageTextEntity(
                0, 1, TextEntityKind.BOLD, TextEntityParameters.TextUrl("https://secret.example/path"),
            )
        }
        assertThrows(IllegalArgumentException::class.java) {
            MessageTextEntity(Int.MAX_VALUE, 1, TextEntityKind.BOLD)
        }
    }

    @Test fun sensitiveParameterToStringsAreRedacted() {
        val secret = "do-not-render-entity-secret"
        val secretUrl = "https://$secret.example/path"
        val values = listOf(
            TextEntityParameters.PreCode(secret),
            TextEntityParameters.TextUrl(secretUrl),
            TextEntityParameters.MentionName(7_654_321L),
            TextEntityParameters.CustomEmoji(7_654_321L),
            TextEntityParameters.DateTime(1_800_000_000, DateTimeFormatting.Relative),
            MessageTextEntity(0, 1, TextEntityKind.TEXT_URL, TextEntityParameters.TextUrl(secretUrl)),
        )
        values.forEach { rendered ->
            assertTrue(rendered.toString(), secret !in rendered.toString())
            assertTrue(rendered.toString(), "7654321" !in rendered.toString())
            assertTrue(rendered.toString(), "1800000000" !in rendered.toString())
        }
    }

    private fun DataOutputStream.writeLegacyEntity(
        offset: Int,
        length: Int,
        kind: String,
        text: String?,
        numeric: Long?,
        constructor: Int?,
    ) {
        writeInt(offset); writeInt(length); writeUTF(kind)
        writeBoolean(text != null); if (text != null) writeUTF(text)
        writeBoolean(numeric != null); if (numeric != null) writeLong(numeric)
        writeBoolean(constructor != null); if (constructor != null) writeInt(constructor)
    }

    private fun legacyTextPayload(
        kind: String,
        text: String?,
        numeric: Long?,
        constructor: Int?,
    ): ByteArray = ByteArrayOutputStream().use { bytes ->
        DataOutputStream(bytes).use { output ->
            output.writeUTF("TEXT"); output.writeUTF("x"); output.writeInt(1)
            output.writeLegacyEntity(0, 1, kind, text, numeric, constructor)
        }
        bytes.toByteArray()
    }

    private fun rawV2Text(textLength: Int): ByteArray = ByteArrayOutputStream().use { bytes ->
        DataOutputStream(bytes).use { output ->
            output.writeInt(0x54415043); output.writeInt(2)
            output.writeString("TEXT"); output.writeInt(textLength)
        }
        bytes.toByteArray()
    }

    private fun rawV2Entity(parameterTag: Int): ByteArray = ByteArrayOutputStream().use { bytes ->
        DataOutputStream(bytes).use { output ->
            output.writeInt(0x54415043); output.writeInt(2); output.writeString("TEXT")
            output.writeString("x"); output.writeInt(1)
            output.writeInt(0); output.writeInt(1); output.writeString("BOLD"); output.writeByte(parameterTag)
        }
        bytes.toByteArray()
    }

    private fun DataOutputStream.writeString(value: String) {
        val encoded = value.toByteArray(Charsets.UTF_8)
        writeInt(encoded.size); write(encoded)
    }
}
