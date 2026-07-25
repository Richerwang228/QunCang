package com.wangzexiang.quncang.ui.media

import com.wangzexiang.quncang.telegram.api.ChatKind
import com.wangzexiang.quncang.telegram.api.ChatSummary
import com.wangzexiang.quncang.telegram.api.MediaBrowserCursor
import com.wangzexiang.quncang.telegram.api.MediaBrowserFilter
import com.wangzexiang.quncang.telegram.api.MediaBrowserItem
import com.wangzexiang.quncang.telegram.api.MediaBrowserKey
import com.wangzexiang.quncang.telegram.api.MediaBrowserPage
import com.wangzexiang.quncang.telegram.api.QuickSaveMediaKind
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class MediaBrowserViewModelTest {
    private val dispatcher = StandardTestDispatcher()
    @Before fun setUp() = Dispatchers.setMain(dispatcher)
    @After fun tearDown() = Dispatchers.resetMain()

    @Test fun paginationFailurePreservesLoadedItemsAndSelectionThenRetriesInPlace() = runTest(dispatcher) {
        val gateway = FakeGateway(mutableListOf(page(1, 2, next = 9), IllegalStateException("offline"), page(3)))
        val model = MediaBrowserViewModel(gateway)
        model.chooseChat(chat())
        advanceUntilIdle()
        model.toggle(key(1))
        model.loadMore()
        advanceUntilIdle()

        assertEquals(listOf(1L, 2L), model.state.value.items.map { it.key.messageId })
        assertEquals(setOf(key(1)), model.state.value.selected)
        assertNotNull(model.state.value.error)

        model.retry()
        advanceUntilIdle()
        assertEquals(listOf(1L, 2L, 3L), model.state.value.items.map { it.key.messageId })
        assertEquals(setOf(key(1)), model.state.value.selected)
    }

    @Test fun selectionStopsAtOneHundredWithActionableNotice() = runTest(dispatcher) {
        val gateway = FakeGateway(mutableListOf(MediaBrowserPage((1L..101L).map(::item), null, 101)))
        val model = MediaBrowserViewModel(gateway)
        model.chooseChat(chat())
        advanceUntilIdle()
        (1L..101L).forEach { model.toggle(key(it)) }

        assertEquals(100, model.state.value.selectedCount)
        assertTrue(model.state.value.notice.orEmpty().contains("最多保存 100 项"))
    }

    @Test fun saveUsesSelectedStableKeysAndReportsUnavailableItems() = runTest(dispatcher) {
        val gateway = FakeGateway(mutableListOf(page(1, 2)), MediaSaveResult("job-7", listOf(key(2))))
        val model = MediaBrowserViewModel(gateway)
        model.chooseChat(chat())
        advanceUntilIdle()
        model.toggle(key(1))
        model.toggle(key(2))
        model.save()
        advanceUntilIdle()

        assertEquals(setOf(key(1), key(2)), gateway.saved.toSet())
        assertEquals("job-7", model.state.value.createdJobId)
        assertTrue(model.state.value.notice.orEmpty().contains("第 2 项 已删除或不可保存"))
    }

    @Test fun albumCountsAndWholeAlbumSelectionMergeAcrossPages() = runTest(dispatcher) {
        val first = item(1).copy(mediaAlbumId = 44, albumComplete = true)
        val second = item(2).copy(mediaAlbumId = 44, albumComplete = true)
        val gateway = FakeGateway(mutableListOf(MediaBrowserPage(listOf(first), MediaBrowserCursor(9), 2), MediaBrowserPage(listOf(second), null, 2)))
        val model = MediaBrowserViewModel(gateway)
        model.chooseChat(chat())
        advanceUntilIdle()
        model.loadMore()
        advanceUntilIdle()
        model.toggleAlbum(44)

        assertEquals(listOf(2, 2), model.state.value.items.map { it.albumItemCountInPage })
        assertEquals(setOf(key(1), key(2)), model.state.value.selected)
    }

    @Test fun completeAlbumOverOneHundredDoesNotPartiallySelectOrMarkWholeAlbum() = runTest(dispatcher) {
        val seed = item(1).copy(mediaAlbumId = 55)
        val albumItems = (1L..101L).map { item(it).copy(mediaAlbumId = 55, albumComplete = true) }
        val gateway = FakeGateway(
            mutableListOf(MediaBrowserPage(listOf(seed), null, 1)),
            album = com.wangzexiang.quncang.telegram.api.MediaBrowserAlbum(albumItems, true),
        )
        val model = MediaBrowserViewModel(gateway)
        model.chooseChat(chat()); advanceUntilIdle()
        model.viewAlbum(55); advanceUntilIdle()
        model.toggleAlbum(55); advanceUntilIdle()
        assertEquals(0, model.state.value.selectedCount)
        assertTrue(model.state.value.selectedWholeAlbums.isEmpty())
        assertTrue(model.state.value.notice.orEmpty().contains("剩余名额不足"))
    }

    @Test fun inlineReadModelNeverExceedsEightMiB() = runTest(dispatcher) {
        fun large(id: Long) = item(id).copy(thumbnail = com.wangzexiang.quncang.telegram.api.ArchiveMessageContent.MediaThumbnail(
            ByteArray(3 * 1024 * 1024), null, 1, 1,
        ))
        val model = MediaBrowserViewModel(FakeGateway(mutableListOf(MediaBrowserPage(listOf(large(1), large(2), large(3)), null, 3))))
        model.chooseChat(chat()); advanceUntilIdle()
        val bytes = model.state.value.items.sumOf { it.thumbnail?.inlineJpeg?.size ?: 0 }
        assertTrue(bytes <= 8 * 1024 * 1024)
        assertEquals(2, model.state.value.items.count { it.thumbnail?.inlineJpeg != null })
    }

    @Test fun scanLimitKeepsCheckpointAndRetryContinuesInsteadOfPretendingEndReached() = runTest(dispatcher) {
        val gateway = FakeGateway(mutableListOf(
            MediaBrowserPage(emptyList(), MediaBrowserCursor(77), 0, continuationRequired = true),
            page(9),
        ))
        val model = MediaBrowserViewModel(gateway)
        model.chooseChat(chat()); advanceUntilIdle()
        assertTrue(model.state.value.scanContinuationRequired)
        assertTrue(!model.state.value.endReached)
        assertEquals(MediaBrowserCursor(77), model.state.value.cursor)
        model.retry(); advanceUntilIdle()
        assertEquals(listOf(9L), model.state.value.items.map { it.key.messageId })
    }

    @Test fun viewingAlbumOnlyMergesBoundedDetailsAndNeverChangesSelection() = runTest(dispatcher) {
        val seed = item(1).copy(mediaAlbumId = 8)
        val album = (1L..1001L).map { item(it).copy(
            mediaAlbumId = 8, albumComplete = true,
            thumbnail = com.wangzexiang.quncang.telegram.api.ArchiveMessageContent.MediaThumbnail(
                ByteArray(9 * 1024), null, 1, 1,
            ),
        ) }
        val model = MediaBrowserViewModel(FakeGateway(
            mutableListOf(MediaBrowserPage(listOf(seed), null, 1)),
            album = com.wangzexiang.quncang.telegram.api.MediaBrowserAlbum(album, true),
        ))
        model.chooseChat(chat()); advanceUntilIdle()
        model.viewAlbum(8); advanceUntilIdle()
        assertTrue(model.state.value.selected.isEmpty())
        assertTrue(model.state.value.selectedWholeAlbums.isEmpty())
        assertEquals(1000, model.state.value.items.size)
        assertTrue(model.state.value.items.sumOf { it.thumbnail?.inlineJpeg?.size ?: 0 } <= 8 * 1024 * 1024)
        assertTrue(model.state.value.items.none { it.albumComplete })
    }

    @Test fun dateJumpUsesSameCellAndInlineMemoryCaps() = runTest(dispatcher) {
        val dated = (1L..1001L).map { item(it).copy(
            thumbnail = com.wangzexiang.quncang.telegram.api.ArchiveMessageContent.MediaThumbnail(
                ByteArray(9 * 1024), null, 1, 1,
            ),
        ) }
        val dateGateway = FakeGateway(
            mutableListOf(MediaBrowserPage(emptyList(), null, 0)),
            datePage = MediaBrowserPage(dated, null, dated.size),
        )
        val dateModel = MediaBrowserViewModel(dateGateway)
        dateModel.chooseChat(chat()); advanceUntilIdle()
        dateModel.jumpToDate("2026-07-19"); advanceUntilIdle()
        assertEquals(1000, dateModel.state.value.items.size)
        assertTrue(dateModel.state.value.items.sumOf { it.thumbnail?.inlineJpeg?.size ?: 0 } <= 8 * 1024 * 1024)
    }

    @Test fun processRestorePreservesWholeAlbumSeedAndSaveReResolvesIt() = runTest(dispatcher) {
        val albumItems = listOf(
            item(1).copy(mediaAlbumId = 66, albumComplete = true),
            item(2).copy(mediaAlbumId = 66, albumComplete = true),
        )
        val store = FakeSelectionStore()
        val firstGateway = FakeGateway(mutableListOf(MediaBrowserPage(albumItems, null, 2)))
        val first = MediaBrowserViewModel(firstGateway, store, "account")
        first.chooseChat(chat()); advanceUntilIdle()
        first.toggleAlbum(66); advanceUntilIdle()
        assertEquals(key(1), store.value?.wholeAlbumSeeds?.get(66))

        val restoredGateway = FakeGateway(mutableListOf(MediaBrowserPage(albumItems, null, 2)))
        val restored = MediaBrowserViewModel(restoredGateway, store, "account")
        restored.chooseChat(chat()); advanceUntilIdle()
        restored.save(); advanceUntilIdle()
        assertEquals(mapOf(66L to key(1)), restoredGateway.savedAlbumSeeds)
    }

    @Test fun saveRejectsWhenPreviouslySelectedWholeAlbumGrowsPastOneHundred() = runTest(dispatcher) {
        val albumItems = listOf(item(1), item(2)).map { it.copy(mediaAlbumId = 70, albumComplete = true) }
        val gateway = FakeGateway(
            mutableListOf(MediaBrowserPage(albumItems, null, 2)),
            saveResult = MediaSaveResult(null, tooManyItems = true),
        )
        val model = MediaBrowserViewModel(gateway)
        model.chooseChat(chat()); advanceUntilIdle()
        model.toggleAlbum(70)
        model.save(); advanceUntilIdle()
        assertEquals(null, model.state.value.createdJobId)
        assertTrue(model.state.value.notice.orEmpty().contains("超过 100 项"))
    }

    @Test fun oldDateResultCannotOverwriteNewChat() = runTest(dispatcher) {
        val oldDate = CompletableDeferred<MediaBrowserPage>()
        val gateway = object : MediaBrowserGateway {
            override suspend fun load(chatId: Long, cursor: MediaBrowserCursor?, filter: MediaBrowserFilter) =
                if (chatId == -1001L) page(1) else MediaBrowserPage(listOf(
                    item(20).copy(key = MediaBrowserKey(chatId, 20)),
                ), null, 1)
            override suspend fun loadAroundDate(chatId: Long, epochSeconds: Int, filter: MediaBrowserFilter) = oldDate.await()
            override suspend fun resolveAlbum(key: MediaBrowserKey) =
                com.wangzexiang.quncang.telegram.api.MediaBrowserAlbum(emptyList(), false)
            override suspend fun save(keys: List<MediaBrowserKey>, wholeAlbumSeeds: Map<Long, MediaBrowserKey>) = MediaSaveResult("job")
        }
        val model = MediaBrowserViewModel(gateway)
        model.chooseChat(chat()); advanceUntilIdle()
        model.jumpToDate("2026-07-19")
        val second = ChatSummary(-2002, "新群", ChatKind.SUPERGROUP, false, null, null, emptyList())
        model.chooseChat(second)
        oldDate.complete(page(99))
        advanceUntilIdle()

        assertEquals(-2002L, model.state.value.selectedChat?.chatId)
        assertEquals(listOf(20L), model.state.value.items.map { it.key.messageId })
        assertTrue(model.state.value.error == null)
    }

    @Test fun durableSaveCompletionAfterLeavingChatDoesNotWriteFalseFailureOrOldResult() = runTest(dispatcher) {
        val saved = CompletableDeferred<MediaSaveResult>()
        val gateway = object : MediaBrowserGateway {
            override suspend fun load(chatId: Long, cursor: MediaBrowserCursor?, filter: MediaBrowserFilter) = page(1)
            override suspend fun loadAroundDate(chatId: Long, epochSeconds: Int, filter: MediaBrowserFilter) = page(1)
            override suspend fun resolveAlbum(key: MediaBrowserKey) =
                com.wangzexiang.quncang.telegram.api.MediaBrowserAlbum(emptyList(), false)
            override suspend fun save(keys: List<MediaBrowserKey>, wholeAlbumSeeds: Map<Long, MediaBrowserKey>) = saved.await()
        }
        val model = MediaBrowserViewModel(gateway)
        model.chooseChat(chat()); advanceUntilIdle()
        model.toggle(key(1))
        model.save()
        model.chooseAnotherChat()
        saved.complete(MediaSaveResult("durable-job"))
        advanceUntilIdle()

        assertEquals(null, model.state.value.selectedChat)
        assertEquals(null, model.state.value.createdJobId)
        assertEquals(null, model.state.value.error)
    }

    private class FakeGateway(
        private val responses: MutableList<Any>,
        private val saveResult: MediaSaveResult = MediaSaveResult("job"),
        private val album: com.wangzexiang.quncang.telegram.api.MediaBrowserAlbum =
            com.wangzexiang.quncang.telegram.api.MediaBrowserAlbum(emptyList(), false),
        private val datePage: MediaBrowserPage? = null,
    ) : MediaBrowserGateway {
        var saved = emptyList<MediaBrowserKey>()
        var savedAlbumSeeds = emptyMap<Long, MediaBrowserKey>()
        override suspend fun load(chatId: Long, cursor: MediaBrowserCursor?, filter: MediaBrowserFilter): MediaBrowserPage {
            return when (val response = responses.removeAt(0)) {
                is Throwable -> throw response
                else -> response as MediaBrowserPage
            }
        }
        override suspend fun loadAroundDate(chatId: Long, epochSeconds: Int, filter: MediaBrowserFilter) =
            datePage ?: load(chatId, null, filter)
        override suspend fun resolveAlbum(key: MediaBrowserKey) = album
        override suspend fun save(keys: List<MediaBrowserKey>, wholeAlbumSeeds: Map<Long, MediaBrowserKey>): MediaSaveResult {
            saved = keys
            savedAlbumSeeds = wholeAlbumSeeds
            return saveResult
        }
    }

    private class FakeSelectionStore(var value: RestoredMediaSelection? = null) : MediaSelectionStore {
        override suspend fun read(accountLocalId: String, chatId: Long) = value?.takeIf { it.chatId == chatId }
        override suspend fun write(accountLocalId: String, value: RestoredMediaSelection) { this.value = value }
        override suspend fun clear(accountLocalId: String, chatId: Long) { value = null }
    }

    private fun chat() = ChatSummary(-1001, "测试群", ChatKind.SUPERGROUP, false, null, null, emptyList())
    private fun key(id: Long) = MediaBrowserKey(-1001, id)
    private fun item(id: Long) = MediaBrowserItem(
        key(id), QuickSaveMediaKind.PHOTO, id, "发送者", 0, 1, thumbnail = null,
    )
    private fun page(vararg ids: Long, next: Long? = null) = MediaBrowserPage(ids.map(::item), next?.let(::MediaBrowserCursor), ids.size)
}
