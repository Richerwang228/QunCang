package com.wangzexiang.quncang.ui.quicksave

import com.wangzexiang.quncang.telegram.api.FormattedMessageText
import com.wangzexiang.quncang.telegram.api.QuickSaveMediaItem
import com.wangzexiang.quncang.telegram.api.QuickSaveMediaKind
import com.wangzexiang.quncang.telegram.api.QuickSaveMessageIdentity
import com.wangzexiang.quncang.telegram.api.QuickSavePreview
import com.wangzexiang.quncang.telegram.api.TelegramFileSnapshot
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assert.assertNull
import org.junit.Before
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class QuickSaveViewModelTest {
    private val dispatcher = StandardTestDispatcher()

    @Before fun setUp() = Dispatchers.setMain(dispatcher)
    @After fun tearDown() = Dispatchers.resetMain()

    @Test fun albumPreviewDefaultsOnlyTheRequestedMessageToSelected() = runTest(dispatcher) {
        val first = item(1)
        val requested = item(2, QuickSaveMediaKind.VIDEO)
        val gateway = FakeQuickSaveGateway(preview = preview(first, requested, requested = requested))
        val viewModel = QuickSaveViewModel(gateway)

        viewModel.updateLink("https://t.me/c/123/456")
        viewModel.preview()
        advanceUntilIdle()

        assertEquals(2, viewModel.state.value.items.size)
        assertEquals(setOf(requested.key), viewModel.state.value.selected)
        assertEquals(requested.key, viewModel.state.value.requestedItem)
        assertTrue(viewModel.state.value.isAlbum)
        assertFalse(viewModel.state.value.compatibilityRequired)
    }

    @Test fun protectedSelectionUsesItsOwnAutomaticCheckAndCanSaveImmediately() = runTest(dispatcher) {
        val gateway = FakeQuickSaveGateway(preview = preview(item(1, protected = true)))
        val viewModel = QuickSaveViewModel(gateway)

        viewModel.updateLink("https://t.me/c/123/456")
        viewModel.preview()
        advanceUntilIdle()
        viewModel.saveSelected()
        advanceUntilIdle()

        assertTrue(viewModel.state.value.compatibilityRequired)
        assertEquals(1, gateway.enqueueCalls)
    }

    @Test fun automaticCheckOnlyFollowsCurrentlySelectedProtectedItems() = runTest(dispatcher) {
        val plain = item(1)
        val protected = item(2, protected = true)
        val gateway = FakeQuickSaveGateway(preview = preview(plain, protected, requested = plain))
        val viewModel = QuickSaveViewModel(gateway)
        viewModel.updateLink("https://t.me/c/123/456")
        viewModel.preview()
        advanceUntilIdle()

        assertFalse(viewModel.state.value.compatibilityRequired)
        viewModel.toggle(protected.key)
        assertTrue(viewModel.state.value.compatibilityRequired)
        viewModel.toggle(protected.key)
        assertFalse(viewModel.state.value.compatibilityRequired)
    }

    @Test fun albumActionSelectsWholeAlbumThenReturnsToRequestedItem() = runTest(dispatcher) {
        val first = item(1)
        val requested = item(2)
        val gateway = FakeQuickSaveGateway(preview = preview(first, requested, requested = requested))
        val viewModel = QuickSaveViewModel(gateway)
        viewModel.updateLink("https://t.me/c/123/456")
        viewModel.preview()
        advanceUntilIdle()

        viewModel.toggleAlbumSelection()
        assertEquals(setOf(first.key, requested.key), viewModel.state.value.selected)
        viewModel.toggleAlbumSelection()
        assertEquals(setOf(requested.key), viewModel.state.value.selected)
    }

    @Test fun saveCreatesOneDurableAlbumTaskAndIgnoresDoubleTap() = runTest(dispatcher) {
        val holdFirst = CompletableDeferred<Unit>()
        val gateway = FakeQuickSaveGateway(
            preview = preview(item(1), item(2)),
            beforeEnqueue = holdFirst,
        )
        val viewModel = QuickSaveViewModel(gateway)
        viewModel.updateLink("https://t.me/c/123/456")
        viewModel.preview()
        advanceUntilIdle()

        viewModel.saveSelected()
        viewModel.saveSelected()
        dispatcher.scheduler.runCurrent()
        assertEquals(1, gateway.enqueueCalls)
        holdFirst.complete(Unit)
        advanceUntilIdle()

        assertEquals(1, gateway.enqueueCalls)
        assertEquals("durable-job", viewModel.state.value.createdJobId)
        assertTrue(viewModel.state.value.message!!.contains("后台保存任务"))
    }

    @Test fun deferredSchedulerTellsUserToStartFromDetails() = runTest(dispatcher) {
        val gateway = FakeQuickSaveGateway(
            preview = preview(item(1)),
            scheduledImmediately = false,
        )
        val viewModel = QuickSaveViewModel(gateway)
        viewModel.updateLink("https://t.me/c/123/456")
        viewModel.preview()
        advanceUntilIdle()

        viewModel.saveSelected()
        advanceUntilIdle()

        assertEquals("durable-job", viewModel.state.value.createdJobId)
        assertTrue(viewModel.state.value.message!!.contains("立即开始保存"))
    }

    @Test fun sharedRequestIsAcceptedOnceAndOnlyStartsPreview() = runTest(dispatcher) {
        val gateway = FakeQuickSaveGateway(preview = preview(item(1)))
        val viewModel = QuickSaveViewModel(gateway)

        assertTrue(viewModel.acceptSharedLink(7, "https://t.me/c/123/456"))
        assertTrue(viewModel.acceptSharedLink(7, "https://t.me/c/123/456"))
        advanceUntilIdle()

        assertEquals(1, gateway.previewCalls)
        assertEquals(0, gateway.enqueueCalls)
        assertEquals("https://t.me/c/123/456", viewModel.state.value.link)

        assertTrue(viewModel.acceptSharedLink(8, "https://t.me/c/123/456"))
        advanceUntilIdle()
        assertEquals(2, gateway.previewCalls)
    }

    @Test fun sharedRequestIsAcknowledgedOnlyAfterDurableTaskAndCanBeRebuiltBeforeThat() = runTest(dispatcher) {
        val link = "https://t.me/c/123/456"
        val firstProcess = QuickSaveViewModel(FakeQuickSaveGateway(preview = preview(item(1))))
        assertTrue(firstProcess.acceptSharedLink(17, link))
        advanceUntilIdle()
        assertNull(firstProcess.state.value.acknowledgedShareEventId)

        // Simulate process death: the encrypted inbox delivers the still-pending event again.
        val rebuilt = QuickSaveViewModel(FakeQuickSaveGateway(preview = preview(item(1))))
        assertTrue(rebuilt.acceptSharedLink(17, link))
        advanceUntilIdle()
        assertEquals(link, rebuilt.state.value.link)
        assertNull(rebuilt.state.value.acknowledgedShareEventId)

        rebuilt.saveSelected()
        advanceUntilIdle()
        assertEquals(17L, rebuilt.state.value.acknowledgedShareEventId)
        rebuilt.consumeAcknowledgedShare(17)
        assertNull(rebuilt.state.value.acknowledgedShareEventId)
        assertNull(rebuilt.state.value.acceptedShareEventId)
    }

    @Test fun savingAnEditedLinkDoesNotAcknowledgeTheOriginalSharedEvent() = runTest(dispatcher) {
        val gateway = FakeQuickSaveGateway(preview = preview(item(1)))
        val viewModel = QuickSaveViewModel(gateway)
        assertTrue(viewModel.acceptSharedLink(18, "telegram.me/example_channel/42"))
        advanceUntilIdle()

        viewModel.updateLink("https://t.me/other_channel/99")
        viewModel.preview()
        advanceUntilIdle()
        viewModel.saveSelected()
        advanceUntilIdle()

        assertNull(viewModel.state.value.acknowledgedShareEventId)
        assertEquals(18L, viewModel.state.value.acceptedShareEventId)
        assertEquals("https://t.me/example_channel/42", viewModel.state.value.acceptedShareCanonicalLink)
    }

    @Test fun previewAndSaveFailuresCarryErrorSeverity() = runTest(dispatcher) {
        val previewFailure = QuickSaveViewModel(
            FakeQuickSaveGateway(preview = preview(item(1)), previewError = IllegalStateException("secret")),
        )
        previewFailure.updateLink("https://t.me/c/123/456")
        previewFailure.preview()
        advanceUntilIdle()
        assertEquals(QuickSaveMessageSeverity.ERROR, previewFailure.state.value.messageSeverity)
        assertFalse(previewFailure.state.value.message.orEmpty().contains("secret"))

        val empty = QuickSaveViewModel(FakeQuickSaveGateway(preview = preview(item(1))))
        empty.saveSelected()
        assertEquals(QuickSaveMessageSeverity.ERROR, empty.state.value.messageSeverity)
    }

    @Test fun sharedRequestWaitsInsteadOfOverwritingAnActiveSave() = runTest(dispatcher) {
        val holdFirst = CompletableDeferred<Unit>()
        val gateway = FakeQuickSaveGateway(preview = preview(item(1)), beforeEnqueue = holdFirst)
        val viewModel = QuickSaveViewModel(gateway)
        viewModel.updateLink("https://t.me/c/123/456")
        viewModel.preview()
        advanceUntilIdle()
        viewModel.saveSelected()
        dispatcher.scheduler.runCurrent()

        assertFalse(viewModel.acceptSharedLink(8, "https://t.me/example_channel/99"))
        assertEquals("https://t.me/c/123/456", viewModel.state.value.link)
        holdFirst.complete(Unit)
        advanceUntilIdle()
        assertTrue(viewModel.acceptSharedLink(8, "https://t.me/example_channel/99"))
    }

    private class FakeQuickSaveGateway(
        private val preview: QuickSavePreview,
        private val beforeEnqueue: CompletableDeferred<Unit>? = null,
        private val scheduledImmediately: Boolean = true,
        private val previewError: Throwable? = null,
    ) : QuickSaveGateway {
        var enqueueCalls = 0
        var previewCalls = 0
        override suspend fun preview(link: String): QuickSavePreview {
            previewCalls++
            previewError?.let { throw it }
            return preview
        }
        override suspend fun enqueue(items: List<QuickSaveMediaItem>): QuickSaveJobCreationResult {
            enqueueCalls++
            beforeEnqueue?.await()
            return QuickSaveJobCreationResult("durable-job", scheduledImmediately)
        }
    }

    private fun preview(
        vararg items: QuickSaveMediaItem,
        requested: QuickSaveMediaItem = items.first(),
    ) = QuickSavePreview(
        items.toList(),
        requested.messageIdentity,
        isAlbum = items.size > 1,
    )

    private fun item(
        messageId: Long,
        kind: QuickSaveMediaKind = QuickSaveMediaKind.PHOTO,
        protected: Boolean = false,
    ) = QuickSaveMediaItem(
        messageIdentity = QuickSaveMessageIdentity(-100123, messageId),
        mediaAlbumId = if (messageId > 1) 99 else 0,
        kind = kind,
        file = TelegramFileSnapshot(10 + messageId.toInt(), 100, 100, "", true, false, false, 0),
        mimeType = if (kind == QuickSaveMediaKind.VIDEO) "video/mp4" else "image/jpeg",
        fileName = null,
        width = 100,
        height = 100,
        durationSeconds = if (kind == QuickSaveMediaKind.VIDEO) 3 else null,
        caption = FormattedMessageText(""),
        hasProtectedContent = protected,
        canBeSaved = !protected,
    )
}
