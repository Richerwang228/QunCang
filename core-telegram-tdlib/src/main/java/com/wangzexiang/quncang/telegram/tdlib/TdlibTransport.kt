package com.wangzexiang.quncang.telegram.tdlib

import com.wangzexiang.quncang.telegram.api.TelegramRequest
import com.wangzexiang.quncang.telegram.api.TelegramResult
import com.wangzexiang.quncang.telegram.api.TelegramUpdate

/** Asynchronous seam around TDLib. [dispose] only releases local transport resources. */
interface TdlibTransport {
    fun start(updateHandler: (TelegramUpdate) -> Unit)

    fun send(
        request: TelegramRequest,
        resultHandler: (Result<TelegramResult>) -> Unit,
    )

    fun dispose()
}

