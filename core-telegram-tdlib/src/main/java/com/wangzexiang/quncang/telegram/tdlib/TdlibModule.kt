package com.wangzexiang.quncang.telegram.tdlib

import com.wangzexiang.quncang.telegram.api.TelegramEngine
import com.wangzexiang.quncang.telegram.api.TelegramQuickSaveService
import kotlinx.coroutines.CoroutineScope

object TdlibModule {
    const val NATIVE_LIBRARY_ATTACHED = true

    fun createEngine(): TelegramEngine = TdlibEngine(OrgDrinklessTdlibClientAdapter.create())

    /** Create before loading chats so the repository observes the complete update sequence. */
    fun createArchiveServices(
        engine: TelegramEngine,
        scope: CoroutineScope,
    ): TdlibArchiveServices = TdlibArchiveServices(engine, scope)
}

class TdlibArchiveServices internal constructor(
    engine: TelegramEngine,
    scope: CoroutineScope,
) {
    val messages = TdlibMessageSearch(engine)
    val chats = TdlibChatRepository(engine, scope, messages)
    val mediaBrowser = TdlibMediaBrowserService(engine, messages, chats)
    val files = TdlibFileDownloader(engine, scope)
    val quickSave: TelegramQuickSaveService = TdlibQuickSaveService(engine)
}
