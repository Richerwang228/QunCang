package com.wangzexiang.quncang.telegram.api

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Test

class TelegramFailureCategoryTest {
    @Test
    fun `flood wait is parsed only from allowlisted shape and never exposed`() {
        val error = TelegramRequestException(429, "FLOOD_WAIT_37 secret detail")
        assertEquals(TelegramFailureCategory.FloodWait(null), error.safeCategory())
        assertFalse(error.message.orEmpty().contains("secret"))
        assertFalse(error.toString().contains("secret"))

        assertEquals(
            TelegramFailureCategory.FloodWait(null),
            TelegramRequestException(429, "FLOOD_WAIT_37").safeCategory(),
        )
        assertEquals(
            TelegramFailureCategory.Unknown,
            TelegramRequestException(400, "Too Many Requests: retry after 91").safeCategory(),
        )
        assertEquals(
            TelegramFailureCategory.FloodWait(null),
            TelegramRequestException(429, "too many requests: retry after 91").safeCategory(),
        )
        assertEquals(
            TelegramFailureCategory.FloodWait(91),
            TelegramRequestException(429, "Too Many Requests: retry after 91").safeCategory(),
        )
    }

    @Test
    fun `stable codes classify without server text`() {
        assertEquals(TelegramFailureCategory.NotFound, TelegramRequestException(404).safeCategory())
        assertEquals(TelegramFailureCategory.PermissionDenied, TelegramRequestException(403).safeCategory())
        assertEquals(TelegramFailureCategory.Unauthorized, TelegramRequestException(401).safeCategory())
        assertEquals(TelegramFailureCategory.Transient, TelegramRequestException(500).safeCategory())
        assertEquals(TelegramFailureCategory.Transient, TelegramRequestException(599).safeCategory())
        assertEquals(TelegramFailureCategory.Unknown, TelegramRequestException(600).safeCategory())
        assertEquals(
            TelegramFailureCategory.PermissionDenied,
            TelegramRequestException(400, "CHAT_ADMIN_REQUIRED").safeCategory(),
        )
        assertEquals(
            TelegramFailureCategory.Unknown,
            TelegramRequestException(400, "CHAT_ADMIN_REQUIRED extra").safeCategory(),
        )
    }
}
