package com.wangzexiang.quncang.telegram.api

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class TelegramQuickSaveTest {
    @Test
    fun stableIdentityHasValueSemanticsWithoutStringDisclosure() {
        val first = QuickSaveMessageIdentity(-100123, 456)
        val same = QuickSaveMessageIdentity(-100123, 456)
        val other = QuickSaveMessageIdentity(-100123, 457)

        assertEquals(first, same)
        assertEquals(first.hashCode(), same.hashCode())
        assertNotEquals(first, other)
        assertFalse(first.toString().contains("-100123"))
        assertFalse(first.toString().contains("456"))
    }

    @Test
    fun previewTakesImmutableSnapshotAndRedactsCaption() {
        val source = mutableListOf(item())
        val preview = QuickSavePreview(source, source.single().messageIdentity, isAlbum = false)
        source.clear()

        assertEquals(1, preview.items.size)
        assertTrue(preview.items.single().file === preview.items.single().file)
        assertFalse(preview.toString().contains("private caption"))
        assertFalse(preview.items.single().toString().contains("private caption"))
    }

    private fun item() = QuickSaveMediaItem(
        messageIdentity = QuickSaveMessageIdentity(-100123, 456),
        mediaAlbumId = 0,
        kind = QuickSaveMediaKind.PHOTO,
        file = TelegramFileSnapshot(1, 10, 10, "", true, false, false, 0),
        mimeType = "image/jpeg",
        fileName = null,
        width = 100,
        height = 100,
        durationSeconds = null,
        caption = FormattedMessageText("private caption"),
        hasProtectedContent = false,
        canBeSaved = true,
    )
}
