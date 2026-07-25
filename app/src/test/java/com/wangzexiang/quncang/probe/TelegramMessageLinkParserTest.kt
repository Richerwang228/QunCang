package com.wangzexiang.quncang.probe

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class TelegramMessageLinkParserTest {
    @Test
    fun parsesPublicPrivateAndTopicMessageLinks() {
        val public = TelegramMessageLinkParser.parse("https://t.me/example_channel/42").getOrThrow()
        assertEquals("@example_channel", public.chatReference)
        assertEquals(42L, public.messageId)

        val private = TelegramMessageLinkParser.parse("t.me/c/123456/789").getOrThrow()
        assertEquals("-100123456", private.chatReference)
        assertEquals(789L, private.messageId)

        val topic = TelegramMessageLinkParser.parse("https://t.me/c/123456/77/789?single").getOrThrow()
        assertEquals(77L, topic.topicId)
        assertEquals(789L, topic.messageId)
        assertEquals("https://t.me/c/123456/77/789", topic.originalLink)
    }

    @Test
    fun rejectsChatHomeInviteAndNonTelegramLinks() {
        assertTrue(TelegramMessageLinkParser.parse("https://t.me/example_channel").isFailure)
        assertTrue(TelegramMessageLinkParser.parse("https://t.me/+invite").isFailure)
        assertTrue(TelegramMessageLinkParser.parse("https://example.com/chat/42").isFailure)
    }

    @Test
    fun enforcesCharacterUtf8AndControlCharacterLimitsBeforeParsing() {
        val maxAscii = "a".repeat(TelegramMessageLinkParser.MAX_INPUT_CHARACTERS)
        assertTrue(TelegramMessageLinkParser.isAcceptableInput(maxAscii))
        assertTrue(
            TelegramMessageLinkParser.parse(
                maxAscii + "a",
            ).isFailure,
        )
        assertTrue(!TelegramMessageLinkParser.isAcceptableInput("x".repeat(100_000)))

        val maxUtf8 = "\uD83D\uDE00".repeat(TelegramMessageLinkParser.MAX_INPUT_CHARACTERS)
        assertEquals(TelegramMessageLinkParser.MAX_INPUT_UTF8_BYTES, maxUtf8.toByteArray().size)
        assertTrue(TelegramMessageLinkParser.isAcceptableInput(maxUtf8))
        assertTrue(!TelegramMessageLinkParser.isAcceptableInput(maxUtf8 + "\uD83D\uDE00"))

        listOf('\u0000', '\n', '\u007f').forEach { control ->
            assertTrue(
                TelegramMessageLinkParser.parse("https://t.me/example_channel/42$control").isFailure,
            )
        }
    }

    @Test
    fun acceptsBoundedMultibyteQueryButDoesNotPersistQueryOrFragment() {
        val base = "https://t.me/example_channel/42?note="
        val input = base + "界".repeat(500) + "#preview"
        val parsed = TelegramMessageLinkParser.parse(input).getOrThrow()

        assertEquals("https://t.me/example_channel/42", parsed.originalLink)
        assertTrue(!parsed.originalLink.contains("界"))
        assertTrue(!parsed.originalLink.contains('#'))
        assertTrue(!parsed.originalLink.contains('?'))
    }
}
