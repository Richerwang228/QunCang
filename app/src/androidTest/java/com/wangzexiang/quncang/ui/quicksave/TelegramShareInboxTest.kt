package com.wangzexiang.quncang.ui.quicksave

import android.content.Intent
import androidx.lifecycle.SavedStateHandle
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.wangzexiang.quncang.jobs.security.AndroidKeystoreSensitiveValueCodec
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class TelegramShareInboxTest {
    @Test fun acceptsOnlyTextSendAndConsumesMatchingEventExactlyOnce() {
        val inbox = TelegramShareInbox(androidx.lifecycle.SavedStateHandle())
        assertEquals(ShareIntentResult.IGNORED, inbox.accept(Intent(Intent.ACTION_SEND).setType("image/jpeg")))
        assertEquals(
            ShareIntentResult.IGNORED,
            inbox.accept(Intent(Intent.ACTION_SEND_MULTIPLE).setType("text/plain")),
        )
        assertEquals(
            ShareIntentResult.ACCEPTED,
            inbox.accept(
                Intent(Intent.ACTION_SEND).setType("text/plain")
                    .putExtra(Intent.EXTRA_TEXT, "来自 Telegram\nhttps://t.me/example_channel/42"),
            ),
        )

        val event = requireNotNull(inbox.pending.value)
        assertEquals("https://t.me/example_channel/42", inbox.consume(event.eventId))
        assertNull(inbox.pending.value)
        assertNull(inbox.consume(event.eventId))
    }

    @Test fun invalidTextPreservesAnOlderPendingShare() {
        val inbox = TelegramShareInbox(androidx.lifecycle.SavedStateHandle())
        inbox.accept(
            Intent(Intent.ACTION_SEND).setType("text/plain")
                .putExtra(Intent.EXTRA_TEXT, "https://t.me/example_channel/42"),
        )

        assertEquals(
            ShareIntentResult.INVALID_TEXT,
            inbox.accept(
                Intent(Intent.ACTION_SEND).setType("text/plain")
                    .putExtra(Intent.EXTRA_TEXT, "这不是消息链接"),
            ),
        )
        assertEquals("https://t.me/example_channel/42", inbox.pending.value?.canonicalLink)
    }

    @Test fun encryptedSavedStateSurvivesViewModelRecreationAndClearsAfterConsume() {
        val state = SavedStateHandle()
        val first = TelegramShareInbox(state)
        assertEquals(
            ShareIntentResult.ACCEPTED,
            first.accept(
                Intent(Intent.ACTION_SEND).setType("text/plain")
                    .putExtra(Intent.EXTRA_TEXT, "https://t.me/example_channel/42"),
            ),
        )

        assertFalse(state.keys().any { key -> state.get<Any>(key) == "https://t.me/example_channel/42" })
        val restored = TelegramShareInbox(state)
        val event = requireNotNull(restored.pending.value)
        assertEquals("https://t.me/example_channel/42", restored.consume(event.eventId))
        assertNull(TelegramShareInbox(state).pending.value)
    }

    @Test fun failedSingleKeyCommitPreservesTheOlderPendingEventAndCiphertext() {
        val state = SavedStateHandle()
        var writes = 0
        val inbox = TelegramShareInbox(state) { handle, encrypted ->
            writes++
            if (writes == 2) error("injected persistence failure")
            handle["share_queue_ciphertext_v3"] = encrypted
        }
        assertEquals(
            ShareIntentResult.ACCEPTED,
            inbox.accept(
                Intent(Intent.ACTION_SEND).setType("text/plain")
                    .putExtra(Intent.EXTRA_TEXT, "https://t.me/example_channel/42"),
            ),
        )
        val older = requireNotNull(inbox.pending.value)

        assertEquals(
            ShareIntentResult.PERSISTENCE_ERROR,
            inbox.accept(
                Intent(Intent.ACTION_SEND).setType("text/plain")
                    .putExtra(Intent.EXTRA_TEXT, "https://t.me/example_channel/99"),
            ),
        )
        assertEquals(older, inbox.pending.value)
        assertEquals(setOf("share_queue_ciphertext_v3"), state.keys())

        val rebuilt = TelegramShareInbox(state)
        assertEquals(older, rebuilt.pending.value)
    }

    @Test fun legacyTwoKeyEventMigratesToOneAuthenticatedEnvelopeWithoutChangingItsId() {
        val state = SavedStateHandle()
        val link = "https://t.me/example_channel/42"
        val legacyCiphertext = AndroidKeystoreSensitiveValueCodec().encrypt(
            link.toByteArray(Charsets.UTF_8),
            "quncang:share-inbox:v1".toByteArray(Charsets.UTF_8),
        ).copyBytes()
        state["share_event_id"] = 41L
        state["share_link_ciphertext"] = legacyCiphertext

        val migrated = TelegramShareInbox(state)
        assertEquals(SharedTelegramLink(41L, link), migrated.pending.value)
        assertEquals(setOf("share_queue_ciphertext_v3"), state.keys())
        assertEquals(SharedTelegramLink(41L, link), TelegramShareInbox(state).pending.value)
    }

    @Test fun malformedCurrentEnvelopeNeverFallsBackToAStaleLegacyEvent() {
        val state = SavedStateHandle()
        val staleLink = "https://t.me/example_channel/42"
        state["share_event_ciphertext_v2"] = byteArrayOf(1, 2, 3, 4)
        state["share_event_id"] = 73L
        state["share_link_ciphertext"] = AndroidKeystoreSensitiveValueCodec().encrypt(
            staleLink.toByteArray(Charsets.UTF_8),
            "quncang:share-inbox:v1".toByteArray(Charsets.UTF_8),
        ).copyBytes()

        assertNull(TelegramShareInbox(state).pending.value)
        assertTrue(state.keys().isEmpty())
    }

    @Test fun threeSharesSurviveProcessRecreationAndAreAcknowledgedInFifoOrder() {
        val state = SavedStateHandle()
        val first = TelegramShareInbox(state)
        listOf(42, 43, 44).forEach { id ->
            assertEquals(ShareIntentResult.ACCEPTED, first.accept(share(id)))
        }
        val rebuilt = TelegramShareInbox(state)
        assertEquals(3, rebuilt.pendingCount.value)
        val a = requireNotNull(rebuilt.pending.value)
        assertNull(rebuilt.consume(a.eventId + 1))
        assertEquals("https://t.me/example_channel/42", rebuilt.consume(a.eventId))
        val b = requireNotNull(rebuilt.pending.value)
        assertEquals("https://t.me/example_channel/43", rebuilt.consume(b.eventId))

        val rebuiltAgain = TelegramShareInbox(state)
        val c = requireNotNull(rebuiltAgain.pending.value)
        assertEquals("https://t.me/example_channel/44", rebuiltAgain.consume(c.eventId))
        assertEquals(0, TelegramShareInbox(state).pendingCount.value)
    }

    @Test fun duplicateDoesNotGrowQueueAndFullQueueRejectsWithoutDeletingOldest() {
        val state = SavedStateHandle()
        val inbox = TelegramShareInbox(state)
        assertEquals(ShareIntentResult.ACCEPTED, inbox.accept(share(42)))
        assertEquals(ShareIntentResult.DUPLICATE, inbox.accept(share(42)))
        (43..49).forEach { assertEquals(ShareIntentResult.ACCEPTED, inbox.accept(share(it))) }
        val oldest = requireNotNull(inbox.pending.value)
        assertEquals(8, inbox.pendingCount.value)
        assertEquals(ShareIntentResult.QUEUE_FULL, inbox.accept(share(50)))
        assertEquals(oldest, inbox.pending.value)
        assertEquals(oldest, TelegramShareInbox(state).pending.value)
    }

    private fun share(messageId: Int) = Intent(Intent.ACTION_SEND).setType("text/plain")
        .putExtra(Intent.EXTRA_TEXT, "https://t.me/example_channel/$messageId")
}
