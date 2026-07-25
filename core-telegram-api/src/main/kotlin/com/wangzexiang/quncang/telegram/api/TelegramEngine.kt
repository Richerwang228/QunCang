package com.wangzexiang.quncang.telegram.api

import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.StateFlow

/** Public boundary for Telegram implementations. No TDLib/JNI type crosses this API. */
interface TelegramEngine {
    val engineName: String
    val lifecycleState: StateFlow<EngineLifecycleState>

    /** Latest authorization state is replayed immediately to every new subscriber. */
    val authorizationState: StateFlow<AuthState>

    /** Ephemeral non-authorization events. These events are intentionally not replayed. */
    val updates: SharedFlow<TelegramUpdate>

    suspend fun start()
    suspend fun execute(request: TelegramRequest): TelegramResult
    suspend fun close()
}

sealed interface EngineLifecycleState {
    data object New : EngineLifecycleState
    data object Starting : EngineLifecycleState
    data object Running : EngineLifecycleState
    data object Closing : EngineLifecycleState
    /** Close was requested but TDLib has not emitted its authoritative Closed update yet. */
    data object CloseTimedOut : EngineLifecycleState
    data object Closed : EngineLifecycleState
    data class Failed(val reason: String) : EngineLifecycleState
}

sealed interface AuthState {
    /** Local pre-TDLib state; no authoritative authorization update has arrived yet. */
    data object Starting : AuthState
    data object Initializing : AuthState
    data object AwaitingPhoneNumber : AuthState
    data class PremiumPurchaseRequired(val premiumDayCount: Int) : AuthState
    data class AwaitingEmailAddress(
        val allowAppleId: Boolean,
        val allowGoogleId: Boolean,
    ) : AuthState
    data class AwaitingEmailCode(val addressPattern: String, val length: Int) : AuthState
    data class AwaitingCode(
        val phoneNumberPattern: String,
        val length: Int,
        val resendAfterSeconds: Int,
        val input: AuthenticationCodeInput = AuthenticationCodeInput.Numeric(
            length = length,
            delivery = AuthenticationCodeDelivery.OTHER,
        ),
    ) : AuthState
    class AwaitingOtherDeviceConfirmation(val link: String) : AuthState {
        override fun toString(): String = "AwaitingOtherDeviceConfirmation(link=***)"
    }
    data class AwaitingRegistration(
        val termsOfServiceText: String?,
        val minimumUserAge: Int?,
        val showPopup: Boolean,
    ) : AuthState
    data class AwaitingPassword(
        val hint: String,
        val hasRecoveryEmailAddress: Boolean,
        val recoveryEmailAddressPattern: String = "",
    ) : AuthState
    data object Ready : AuthState
    data object LoggingOut : AuthState
    data object Closing : AuthState
    data object Closed : AuthState
    data class Unsupported(val constructor: String) : AuthState
}

enum class AuthenticationCodeDelivery {
    TELEGRAM_MESSAGE,
    SMS,
    CALL,
    MISSED_CALL,
    FRAGMENT,
    FIREBASE_ANDROID,
    FIREBASE_IOS,
    OTHER,
}

sealed interface AuthenticationCodeInput {
    data class Numeric(
        val length: Int,
        val delivery: AuthenticationCodeDelivery,
        val deliveryHint: String? = null,
    ) : AuthenticationCodeInput

    data class Word(val firstLetter: String) : AuthenticationCodeInput
    data class Phrase(val firstWord: String) : AuthenticationCodeInput
    data class FlashCall(val pattern: String) : AuthenticationCodeInput
    data class Other(val delivery: AuthenticationCodeDelivery) : AuthenticationCodeInput
}

sealed interface TelegramRequest {
    data class GetOption(val name: String) : TelegramRequest {
        init {
            require(name.isNotBlank()) { "option name must not be blank" }
        }
    }

    data object Close : TelegramRequest
    data object LogOut : TelegramRequest

    /** Proxy operations are supported by TDLib before authorization. Sensitive fields stay redacted. */
    data object GetProxies : TelegramRequest
    data object DisableProxy : TelegramRequest

    class PingProxy(val proxy: TelegramProxy?) : TelegramRequest {
        override fun toString(): String = "PingProxy(proxy=***)"
    }

    class AddProxy(
        val proxy: TelegramProxy,
        val enable: Boolean = true,
    ) : TelegramRequest {
        override fun toString(): String = "AddProxy(proxy=***, enable=$enable)"
    }

    data class EnableProxy(val proxyId: Int) : TelegramRequest {
        init { require(proxyId > 0) { "proxyId must be positive" } }
    }

    data class RemoveProxy(val proxyId: Int) : TelegramRequest {
        init { require(proxyId > 0) { "proxyId must be positive" } }
    }

    class SetTdlibParameters(val parameters: TdlibParameters) : TelegramRequest {
        override fun toString(): String = "SetTdlibParameters(parameters=$parameters)"
    }

    sealed interface Authentication : TelegramRequest {
        class SetPhoneNumber(val phoneNumber: String) : Authentication {
            override fun toString(): String = "SetPhoneNumber(phoneNumber=***)"
        }

        class CheckCode(val code: String) : Authentication {
            override fun toString(): String = "CheckCode(code=***)"
        }

        class CheckPassword(val password: String) : Authentication {
            override fun toString(): String = "CheckPassword(password=***)"
        }

        class SetEmailAddress(val emailAddress: String) : Authentication {
            override fun toString(): String = "SetEmailAddress(emailAddress=***)"
        }

        class CheckEmailCode(val code: String) : Authentication {
            override fun toString(): String = "CheckEmailCode(code=***)"
        }

        data object ResendCode : Authentication

        data class RegisterUser(
            val firstName: String,
            val lastName: String,
            val disableNotification: Boolean = true,
        ) : Authentication

        data class RequestQrCodeAuthentication(
            val otherUserIds: List<Long> = emptyList(),
        ) : Authentication
    }
}

enum class TelegramProxyKind { SOCKS5, MTPROTO }

sealed interface TelegramProxyCredentials {
    class Socks5(val username: String, val password: String) : TelegramProxyCredentials {
        init {
            require(username.length <= 255 && password.length <= 255) { "proxy credentials are too long" }
            require(username.none(Char::isISOControl) && password.none(Char::isISOControl)) {
                "proxy credentials contain control characters"
            }
        }

        override fun toString(): String = "Socks5(username=***, password=***)"
    }

    class MtProto(val secret: String) : TelegramProxyCredentials {
        init {
            require(isSupportedMtProxySecret(secret)) {
                "MTProxy secret must use a supported hexadecimal format"
            }
        }

        override fun toString(): String = "MtProto(secret=***)"

        private companion object {
            fun isSupportedMtProxySecret(value: String): Boolean {
                if (value.length !in 32..512 || value.length % 2 != 0 || !value.all(Char::isHexDigit)) {
                    return false
                }
                val normalized = value.lowercase()
                return when {
                    normalized.length == 32 -> true
                    normalized.startsWith("dd") -> normalized.length == 34
                    // Fake-TLS secrets contain the 16-byte key plus a non-empty encoded domain.
                    normalized.startsWith("ee") -> normalized.length >= 36
                    else -> false
                }
            }
        }
    }
}

/** A validated proxy endpoint. String conversion never includes credentials or secrets. */
class TelegramProxy(
    server: String,
    val port: Int,
    val credentials: TelegramProxyCredentials,
) {
    val server: String = server.trim()

    init {
        require(this.server.isNotBlank() && this.server.length <= 253) { "proxy server is invalid" }
        require(this.server.none(Char::isWhitespace) && this.server.none(Char::isISOControl)) {
            "proxy server contains whitespace or control characters"
        }
        require("://" !in this.server && '/' !in this.server && '?' !in this.server && '#' !in this.server) {
            "proxy server must be a host or IP address"
        }
        require(port in 1..65_535) { "proxy port must be between 1 and 65535" }
    }

    val kind: TelegramProxyKind
        get() = when (credentials) {
            is TelegramProxyCredentials.Socks5 -> TelegramProxyKind.SOCKS5
            is TelegramProxyCredentials.MtProto -> TelegramProxyKind.MTPROTO
        }

    override fun toString(): String = "TelegramProxy(server=***, port=$port, kind=$kind, credentials=***)"
}

data class TelegramProxySummary(
    val id: Int,
    val server: String,
    val port: Int,
    val kind: TelegramProxyKind,
    val enabled: Boolean,
) {
    init {
        require(id > 0)
        require(server.isNotBlank())
        require(port in 1..65_535)
    }

    override fun toString(): String =
        "TelegramProxySummary(id=$id, server=***, port=$port, kind=$kind, enabled=$enabled)"
}

/** Telegram application credentials. String conversion is deliberately redacted. */
class TelegramApiCredentials(
    val apiId: Int,
    val apiHash: String,
) {
    init {
        require(apiId > 0) { "apiId must be positive" }
        require(apiHash.isNotBlank()) { "apiHash must not be blank" }
    }

    override fun toString(): String = "TelegramApiCredentials(apiId=***, apiHash=***)"
}

/**
 * Platform-neutral TDLib configuration. The encryption key and API credentials must never be
 * persisted in saved UI state or included in logs.
 */
class TdlibParameters(
    val credentials: TelegramApiCredentials,
    val databaseDirectory: String,
    val filesDirectory: String,
    databaseEncryptionKey: ByteArray,
    val systemLanguageCode: String,
    val deviceModel: String,
    val systemVersion: String,
    val applicationVersion: String,
    val useTestDc: Boolean = false,
    val useFileDatabase: Boolean = true,
    val useChatInfoDatabase: Boolean = true,
    val useMessageDatabase: Boolean = true,
    val useSecretChats: Boolean = false,
) {
    private val encryptionKey = databaseEncryptionKey.copyOf()
    @Volatile
    private var destroyed = false

    init {
        require(databaseDirectory.isNotBlank()) { "databaseDirectory must not be blank" }
        require(filesDirectory.isNotBlank()) { "filesDirectory must not be blank" }
        require(systemLanguageCode.isNotBlank()) { "systemLanguageCode must not be blank" }
        require(applicationVersion.isNotBlank()) { "applicationVersion must not be blank" }
    }

    @Synchronized
    fun databaseEncryptionKeyCopy(): ByteArray {
        check(!destroyed) { "TDLib parameters were destroyed" }
        return encryptionKey.copyOf()
    }

    @Synchronized
    fun destroy() {
        encryptionKey.fill(0)
        destroyed = true
    }

    override fun toString(): String =
        "TdlibParameters(credentials=$credentials, databaseDirectory=***, filesDirectory=***, " +
            "databaseEncryptionKey=***, systemLanguageCode=$systemLanguageCode, " +
            "deviceModel=$deviceModel, systemVersion=$systemVersion, " +
            "applicationVersion=$applicationVersion, useTestDc=$useTestDc)"
}

sealed interface TelegramResult {
    data object Ok : TelegramResult
    data class Option(val name: String, val value: TelegramValue) : TelegramResult
    data class ProxyList(val proxies: List<TelegramProxySummary>) : TelegramResult
    data class ProxyAdded(val proxy: TelegramProxySummary) : TelegramResult
    data class ProxyPing(val seconds: Double) : TelegramResult {
        init { require(seconds.isFinite() && seconds >= 0.0) }
    }
}

sealed interface TelegramValue {
    data class Text(val value: String) : TelegramValue
    data class Number(val value: Long) : TelegramValue
    data class Flag(val value: Boolean) : TelegramValue
    data object Empty : TelegramValue
}

sealed interface TelegramUpdate {
    data class AuthorizationStateChanged(val state: AuthState) : TelegramUpdate
    data class DiagnosticEvent(val name: String, val detail: String? = null) : TelegramUpdate

    data class ChatSnapshotChanged(val chat: ChatSummary) : TelegramUpdate {
        override fun toString(): String = "ChatSnapshotChanged(chat=***)"
    }
    data class ChatTitleChanged(val chatId: Long, val title: String) : TelegramUpdate {
        override fun toString(): String = "ChatTitleChanged(chatId=***, title=***)"
    }
    data class ChatPhotoChanged(val chatId: Long, val photo: TelegramFileSnapshot?) : TelegramUpdate {
        override fun toString(): String = "ChatPhotoChanged(chatId=***, photo=***)"
    }
    data class ChatProtectedContentChanged(
        val chatId: Long,
        val hasProtectedContent: Boolean,
    ) : TelegramUpdate {
        override fun toString(): String =
            "ChatProtectedContentChanged(chatId=***, hasProtectedContent=$hasProtectedContent)"
    }
    data class ChatPositionsChanged(
        val chatId: Long,
        val positions: List<ChatPosition>,
        val lastMessageDate: Int? = null,
        val replaceAll: Boolean = true,
        /** True for updateChatLastMessage, including when TDLib explicitly cleared it. */
        val lastMessageDateChanged: Boolean = false,
    ) : TelegramUpdate {
        override fun toString(): String =
            "ChatPositionsChanged(chatId=***, positions=***, lastMessageDate=***, " +
                "replaceAll=$replaceAll, lastMessageDateChanged=$lastMessageDateChanged)"
    }
}

open class TelegramEngineException(message: String, cause: Throwable? = null) :
    IllegalStateException(message, cause)

class TelegramEngineClosedException : TelegramEngineException("Telegram engine is closed")

class TelegramEngineNotRunningException(state: EngineLifecycleState) :
    TelegramEngineException("Telegram engine is not running: $state")

class TelegramEngineCloseTimeoutException(timeoutMillis: Long) :
    TelegramEngineException("Telegram engine didn't close within $timeoutMillis ms")

/** Server text is retained for classification only and is never exposed through [message]. */
class TelegramRequestException(
    val code: Int,
    val serverMessage: String? = null,
    cause: Throwable? = null,
) : TelegramEngineException("Telegram request failed with code $code", cause) {
    override fun toString(): String = "TelegramRequestException(code=$code)"
}

private fun Char.isHexDigit(): Boolean = this in '0'..'9' || this in 'a'..'f' || this in 'A'..'F'
