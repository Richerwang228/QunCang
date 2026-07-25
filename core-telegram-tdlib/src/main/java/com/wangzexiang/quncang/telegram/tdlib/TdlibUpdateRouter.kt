package com.wangzexiang.quncang.telegram.tdlib

import com.wangzexiang.quncang.telegram.api.AuthState
import com.wangzexiang.quncang.telegram.api.TelegramUpdate
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.asStateFlow

class TdlibUpdateRouter(
    initialAuthState: AuthState = AuthState.Starting,
    bufferCapacity: Int = DEFAULT_BUFFER_CAPACITY,
) {
    private val mutableAuthorizationState = MutableStateFlow(initialAuthState)
    val authorizationState: StateFlow<AuthState> = mutableAuthorizationState.asStateFlow()

    private val mutableUpdates = MutableSharedFlow<TelegramUpdate>(
        replay = 0,
        extraBufferCapacity = bufferCapacity,
    )
    val updates: SharedFlow<TelegramUpdate> = mutableUpdates.asSharedFlow()

    suspend fun route(update: TelegramUpdate) {
        when (update) {
            is TelegramUpdate.AuthorizationStateChanged -> mutableAuthorizationState.value = update.state
            else -> mutableUpdates.emit(update)
        }
    }

    private companion object {
        const val DEFAULT_BUFFER_CAPACITY = 64
    }
}
