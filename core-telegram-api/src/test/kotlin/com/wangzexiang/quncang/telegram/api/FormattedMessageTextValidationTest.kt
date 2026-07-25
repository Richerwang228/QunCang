package com.wangzexiang.quncang.telegram.api

import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

class FormattedMessageTextValidationTest {
    @Test fun entitiesAreDefensivelySnapshotted() {
        val source = mutableListOf(MessageTextEntity(0, 1, TextEntityKind.BOLD))
        val formatted = FormattedMessageText("ab", source)

        source += MessageTextEntity(1, 1, TextEntityKind.ITALIC)

        assertEquals(1, formatted.entities.size)
        assertThrows(UnsupportedOperationException::class.java) {
            @Suppress("UNCHECKED_CAST")
            (formatted.entities as MutableList<MessageTextEntity>).clear()
        }
    }

    @Test fun malformedUtf16AndSurrogateSplitsAreRejected() {
        assertThrows(IllegalArgumentException::class.java) { FormattedMessageText("\uD83D") }
        assertThrows(IllegalArgumentException::class.java) { FormattedMessageText("\uDE00") }
        assertThrows(IllegalArgumentException::class.java) {
            FormattedMessageText("😀", listOf(MessageTextEntity(1, 1, TextEntityKind.BOLD)))
        }
        assertEquals(
            1,
            FormattedMessageText("😀", listOf(MessageTextEntity(0, 2, TextEntityKind.BOLD))).entities.size,
        )
    }

    @Test fun zeroOverflowAndOutsideRangesAreRejected() {
        assertThrows(IllegalArgumentException::class.java) {
            MessageTextEntity(0, 0, TextEntityKind.BOLD)
        }
        assertThrows(IllegalArgumentException::class.java) {
            MessageTextEntity(Int.MAX_VALUE, 1, TextEntityKind.BOLD)
        }
        assertThrows(IllegalArgumentException::class.java) {
            FormattedMessageText("x", listOf(MessageTextEntity(1, 1, TextEntityKind.BOLD)))
        }
    }

    @Test fun canonicalTdlibPriorityAndStructureAreEnforced() {
        val quote = MessageTextEntity(0, 4, TextEntityKind.BLOCK_QUOTE)
        val pre = MessageTextEntity(
            0, 4, TextEntityKind.PRE_CODE, TextEntityParameters.PreCode("kotlin"),
        )
        assertEquals(2, FormattedMessageText("code", listOf(quote, pre)).entities.size)
        assertThrows(IllegalArgumentException::class.java) {
            FormattedMessageText("code", listOf(pre, quote))
        }
        assertThrows(IllegalArgumentException::class.java) {
            FormattedMessageText(
                "abcd",
                listOf(
                    MessageTextEntity(0, 4, TextEntityKind.BOLD),
                    MessageTextEntity(1, 2, TextEntityKind.ITALIC),
                ),
            )
        }
        assertThrows(IllegalArgumentException::class.java) {
            FormattedMessageText(
                "abcd",
                listOf(
                    MessageTextEntity(0, 4, TextEntityKind.BOLD),
                    MessageTextEntity(1, 2, TextEntityKind.BOLD),
                ),
            )
        }
        assertThrows(IllegalArgumentException::class.java) {
            FormattedMessageText(
                "ab",
                listOf(
                    MessageTextEntity(0, 1, TextEntityKind.BOLD),
                    MessageTextEntity(1, 1, TextEntityKind.BOLD),
                ),
            )
        }
    }

    @Test fun typedParameterBoundariesMatchPinnedTdlibContract() {
        assertEquals(1L, TextEntityParameters.MentionName(1).userId)
        assertEquals((1L shl 40) - 1, TextEntityParameters.MentionName((1L shl 40) - 1).userId)
        listOf(0L, 1L shl 40, -1L).forEach { invalid ->
            assertThrows(IllegalArgumentException::class.java) { TextEntityParameters.MentionName(invalid) }
        }
        assertEquals(-1L, TextEntityParameters.CustomEmoji(-1).customEmojiId)
        assertThrows(IllegalArgumentException::class.java) { TextEntityParameters.CustomEmoji(0) }
        assertEquals(0, TextEntityParameters.MediaTimestamp(0).seconds)
        assertThrows(IllegalArgumentException::class.java) { TextEntityParameters.MediaTimestamp(-1) }
        assertEquals(1, TextEntityParameters.DateTime(1, DateTimeFormatting.Original).unixTime)
        assertThrows(IllegalArgumentException::class.java) {
            TextEntityParameters.DateTime(0, DateTimeFormatting.Relative)
        }
    }

    @Test fun preCodeAndTextUrlMustAlreadyBeTdlibCleanAndCanonical() {
        assertEquals("kotlin", TextEntityParameters.PreCode("kotlin").language)
        assertEquals(
            "https://example.test/path",
            TextEntityParameters.TextUrl("https://example.test/path").url,
        )
        listOf("bad\u0001language", "bad\u202Ename", "a".repeat(34_997)).forEach { invalid ->
            assertThrows(IllegalArgumentException::class.java) { TextEntityParameters.PreCode(invalid) }
        }
        listOf(
            "HTTPS://example.test/",
            "https://EXAMPLE.test/",
            "https://example.test",
            "https://example.test:00443/",
            "https://example.test?x=1",
            "https://localhost/path",
            "javascript://example.test/x",
            "tg://Resolve?domain=telegram",
            "tg://resolve",
            "tg://resolve:443/",
            "tonsite://Example.ton/path",
            "ton://bad.host/path",
        ).forEach { invalid ->
            assertThrows(IllegalArgumentException::class.java) { TextEntityParameters.TextUrl(invalid) }
        }
        assertTrue(TextEntityParameters.TextUrl("tg://resolve?domain=telegram").url.startsWith("tg://"))
        listOf(
            "https://example.test/",
            "https://user:pass@example.test:443/path?q=1#fragment",
            "http://[2001:db8::1]/",
            "tg://resolve?domain=telegram",
            "tg://resolve/",
            "ton://transfer/address",
            "tonsite://example.ton/path",
        ).forEach { canonical ->
            assertEquals(canonical, TextEntityParameters.TextUrl(canonical).url)
        }
    }

    @Test fun pinnedTdlib186ConstructorsCoverEveryKnownEntityKind() {
        val expected = mapOf(
            TextEntityKind.MENTION to 934535013,
            TextEntityKind.HASHTAG to -1023958307,
            TextEntityKind.CASHTAG to 1222915915,
            TextEntityKind.BOT_COMMAND to -1150997581,
            TextEntityKind.URL to -1312762756,
            TextEntityKind.EMAIL to 1425545249,
            TextEntityKind.PHONE to -1160140246,
            TextEntityKind.BANK_CARD to 105986320,
            TextEntityKind.BOLD to -1128210000,
            TextEntityKind.ITALIC to -118253987,
            TextEntityKind.UNDERLINE to 792317842,
            TextEntityKind.STRIKETHROUGH to 961529082,
            TextEntityKind.SPOILER to 544019899,
            TextEntityKind.CODE to -974534326,
            TextEntityKind.PRE to 1648958606,
            TextEntityKind.PRE_CODE to -945325397,
            TextEntityKind.BLOCK_QUOTE to -1003999032,
            TextEntityKind.EXPANDABLE_BLOCK_QUOTE to 36572261,
            TextEntityKind.TEXT_URL to 445719651,
            TextEntityKind.MENTION_NAME to -1570974289,
            TextEntityKind.CUSTOM_EMOJI to 1724820677,
            TextEntityKind.MEDIA_TIMESTAMP to -1841898992,
            TextEntityKind.DATE_TIME to -1544268588,
        )
        assertEquals(TextEntityKind.entries.size - 1, expected.size)
        expected.forEach { (kind, constructor) ->
            assertEquals(constructor, PinnedTdlibEntityContract.constructorFor(kind))
        }
        assertEquals(null, PinnedTdlibEntityContract.constructorFor(TextEntityKind.OTHER))
    }
}
