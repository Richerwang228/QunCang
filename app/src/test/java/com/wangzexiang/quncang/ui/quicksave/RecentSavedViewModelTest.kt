package com.wangzexiang.quncang.ui.quicksave

import com.wangzexiang.quncang.jobs.db.dao.RecentSavedCursor
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class RecentSavedViewModelTest {
    private val dispatcher = StandardTestDispatcher()

    @Before fun setUp() = Dispatchers.setMain(dispatcher)
    @After fun tearDown() = Dispatchers.resetMain()

    @Test fun initialFailureIsDifferentFromEmptyAndCanRetry() = runTest(dispatcher) {
        val repository = QueueRepository(listOf(
            Result.failure(IllegalStateException("db")),
            Result.success(RecentSavedPage(emptyList(), null, false)),
        ))
        val viewModel = RecentSavedViewModel(repository, successActions())
        advanceUntilIdle()
        assertTrue(viewModel.state.value.initialError)
        assertFalse(viewModel.state.value.initialLoading)

        viewModel.retryInitial()
        advanceUntilIdle()
        assertFalse(viewModel.state.value.initialError)
        assertTrue(viewModel.state.value.items.isEmpty())
        assertEquals(2, repository.calls)
    }

    @Test fun paginationMergesWithoutDuplicateIdentityAndRetriesTailFailure() = runTest(dispatcher) {
        val a = item("a", 1)
        val b = item("b", 2)
        val repository = QueueRepository(listOf(
            Result.success(RecentSavedPage(listOf(a), cursor("a"), true)),
            Result.failure(IllegalStateException("db")),
            Result.success(RecentSavedPage(listOf(a, b), cursor("b"), false)),
        ))
        val viewModel = RecentSavedViewModel(repository, successActions())
        advanceUntilIdle()
        viewModel.loadMore()
        advanceUntilIdle()
        assertTrue(viewModel.state.value.loadMoreError)
        assertEquals(listOf(a), viewModel.state.value.items)

        viewModel.retryLoadMore()
        advanceUntilIdle()
        assertEquals(listOf(a, b), viewModel.state.value.items)
        assertFalse(viewModel.state.value.canLoadMore)
    }

    @Test fun sharingAnnouncesSecurityCheckAndRejectsDoubleTap() = runTest(dispatcher) {
        val outcome = CompletableDeferred<RecentSavedActionResult>()
        var calls = 0
        val target = item("a", 1)
        val actions = RecentSavedActionGateway { _, _ -> calls++; outcome.await() }
        val viewModel = RecentSavedViewModel(
            QueueRepository(listOf(Result.success(RecentSavedPage(listOf(target), null, false)))),
            actions,
        )
        advanceUntilIdle()

        viewModel.share(target)
        runCurrent()
        viewModel.share(target)
        assertEquals("正在安全检查文件…", viewModel.state.value.announcement)
        assertEquals(target, viewModel.state.value.busyItem)
        assertEquals(1, calls)

        outcome.complete(RecentSavedActionResult.Success("已打开系统分享面板。"))
        advanceUntilIdle()
        assertNull(viewModel.state.value.busyItem)
        assertEquals("已打开系统分享面板。", viewModel.state.value.announcement)
    }

    private class QueueRepository(results: List<Result<RecentSavedPage>>) : RecentSavedRepository {
        private val queue = ArrayDeque(results)
        var calls = 0
        override suspend fun loadPage(before: RecentSavedCursor?, limit: Int): RecentSavedPage {
            calls++
            return queue.removeFirst().getOrThrow()
        }
    }

    private fun successActions() = RecentSavedActionGateway { _, _ ->
        RecentSavedActionResult.Success("完成")
    }

    private fun item(job: String, message: Long) = RecentSavedItem(
        job, 9, message, "文件$message", "document", "application/pdf", 12, message,
    )

    private fun cursor(job: String) = RecentSavedCursor(1, 1, job, 9, 1)
}
