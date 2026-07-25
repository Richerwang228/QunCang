package com.wangzexiang.quncang.telegram.tdlib

import com.wangzexiang.quncang.telegram.api.TelegramRequest
import com.wangzexiang.quncang.telegram.api.TelegramResult
import com.wangzexiang.quncang.telegram.api.TelegramUpdate
internal class FakeTdlibTransport : TdlibTransport {
    var startCalls = 0
    var disposeCalls = 0
    val callThreadNames = mutableListOf<String>()
    val requests = mutableListOf<TelegramRequest>()
    var deferResults = false
    var startFailure: Throwable? = null
    var emitClosedOnCloseRequest = true

    private var updateHandler: ((TelegramUpdate) -> Unit)? = null
    private val deferredResults = ArrayDeque<() -> Unit>()

    override fun start(updateHandler: (TelegramUpdate) -> Unit) {
        startCalls += 1
        callThreadNames += Thread.currentThread().name
        startFailure?.let { throw it }
        this.updateHandler = updateHandler
    }

    override fun send(
        request: TelegramRequest,
        resultHandler: (Result<TelegramResult>) -> Unit,
    ) {
        callThreadNames += Thread.currentThread().name
        requests += request
        val complete = { resultHandler(Result.success(resultFor(request))) }
        if (deferResults) deferredResults.addLast(complete) else complete()
        if (request == TelegramRequest.Close && emitClosedOnCloseRequest) {
            emitUpdate(TelegramUpdate.AuthorizationStateChanged(com.wangzexiang.quncang.telegram.api.AuthState.Closed))
        }
    }

    override fun dispose() {
        disposeCalls += 1
        callThreadNames += Thread.currentThread().name
    }

    fun emitUpdate(update: TelegramUpdate) {
        updateHandler?.invoke(update)
    }

    fun completeNextRequest() {
        deferredResults.removeFirst()()
    }

    private fun resultFor(request: TelegramRequest): TelegramResult = when (request) {
        is TelegramRequest.GetOption -> TelegramResult.Option(
            request.name,
            com.wangzexiang.quncang.telegram.api.TelegramValue.Text("fake"),
        )
        else -> TelegramResult.Ok
    }
}
