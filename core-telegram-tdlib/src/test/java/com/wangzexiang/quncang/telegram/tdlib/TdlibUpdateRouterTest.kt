package com.wangzexiang.quncang.telegram.tdlib

import com.wangzexiang.quncang.telegram.api.AuthState
import com.wangzexiang.quncang.telegram.api.ProbeFileChanged
import com.wangzexiang.quncang.telegram.api.TelegramFileSnapshot
import com.wangzexiang.quncang.telegram.api.TelegramUpdate
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.collect
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class TdlibUpdateRouterTest {
    @Test
    fun authorizationUpdateBeforeSubscribeIsReplayed() = runTest {
        val router = TdlibUpdateRouter()
        router.route(TelegramUpdate.AuthorizationStateChanged(AuthState.Ready))

        assertEquals(AuthState.Ready, router.authorizationState.value)
    }

    @Test
    fun authorizationUpdatesAreNotMixedWithOrdinaryEvents() = runTest {
        val router = TdlibUpdateRouter()
        val received = mutableListOf<TelegramUpdate>()
        val subscription = backgroundScope.launch(UnconfinedTestDispatcher(testScheduler)) {
            router.updates.collect(received::add)
        }

        router.route(TelegramUpdate.AuthorizationStateChanged(AuthState.Ready))
        router.route(TelegramUpdate.DiagnosticEvent("connected"))
        subscription.cancel()

        assertEquals(listOf("connected"), received.map { (it as TelegramUpdate.DiagnosticEvent).name })
    }

    @Test
    fun cancellingOrdinaryEventSubscriberStopsDelivery() = runTest {
        val router = TdlibUpdateRouter()
        val received = mutableListOf<TelegramUpdate>()
        val subscription = backgroundScope.launch(UnconfinedTestDispatcher(testScheduler)) {
            router.updates.collect(received::add)
        }

        router.route(TelegramUpdate.DiagnosticEvent("first"))
        subscription.cancel()
        router.route(TelegramUpdate.DiagnosticEvent("second"))

        assertEquals(listOf("first"), received.map { (it as TelegramUpdate.DiagnosticEvent).name })
    }

    @Test
    fun fileUpdatesAreDeliveredToRegisteredWaiters() = runTest {
        val router = TdlibUpdateRouter()
        val received = mutableListOf<TelegramUpdate>()
        val subscription = backgroundScope.launch(UnconfinedTestDispatcher(testScheduler)) {
            router.updates.collect(received::add)
        }
        val file = TelegramFileSnapshot(
            fileId = 7,
            declaredSize = 100,
            expectedSize = 100,
            localPath = "/private/file",
            canBeDownloaded = false,
            isDownloadingActive = false,
            isDownloadingCompleted = true,
            downloadedSize = 100,
        )

        router.route(ProbeFileChanged(file))
        subscription.cancel()

        assertEquals(1, received.size)
        assertEquals(true, (received.single() as ProbeFileChanged).file.isDownloadingCompleted)
    }
}
