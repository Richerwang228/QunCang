package com.wangzexiang.quncang.ui.quicksave

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class TelegramSharedTextParserTest {
    @Test fun extractsAndCanonicalizesLinkFromTelegramShareText() {
        assertEquals(
            "https://t.me/c/123456/77/789",
            TelegramSharedTextParser.extract("看看这条消息：\nhttps://t.me/c/123456/77/789?single。"),
        )
    }

    @Test fun acceptsBarePublicLinkAndUsesFirstValidCandidate() {
        assertEquals(
            "https://t.me/example_channel/42",
            TelegramSharedTextParser.extract(
                "t.me/example_channel/42，另一个 https://t.me/another_channel/99",
            ),
        )
    }

    @Test fun rejectsForeignHostsControlsAndOversizedText() {
        assertNull(TelegramSharedTextParser.extract("https://evil.example/t.me/example_channel/42"))
        assertNull(TelegramSharedTextParser.extract("https://t.me/example_channel/42\u0000secret"))
        assertNull(TelegramSharedTextParser.extract("x".repeat(8_193)))
    }
}
