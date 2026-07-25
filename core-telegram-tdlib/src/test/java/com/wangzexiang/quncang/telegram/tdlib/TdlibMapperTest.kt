package com.wangzexiang.quncang.telegram.tdlib

import com.wangzexiang.quncang.telegram.api.AuthState
import com.wangzexiang.quncang.telegram.api.AuthenticationCodeDelivery
import com.wangzexiang.quncang.telegram.api.AuthenticationCodeInput
import com.wangzexiang.quncang.telegram.api.TelegramApiCredentials
import com.wangzexiang.quncang.telegram.api.TelegramRequest
import com.wangzexiang.quncang.telegram.api.TelegramRequestException
import com.wangzexiang.quncang.telegram.api.TelegramResult
import com.wangzexiang.quncang.telegram.api.TelegramValue
import com.wangzexiang.quncang.telegram.api.TelegramProxy
import com.wangzexiang.quncang.telegram.api.TelegramProxyCredentials
import com.wangzexiang.quncang.telegram.api.TelegramProxyKind
import com.wangzexiang.quncang.telegram.api.TdlibParameters
import org.drinkless.tdlib.TdApi
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class TdlibMapperTest {
    @Test
    fun mapsEverySupportedRequestWithoutStartingJni() {
        assertTrue(TdlibMapper.toFunction(TelegramRequest.GetOption("version")) is TdApi.GetOption)
        assertTrue(TdlibMapper.toFunction(TelegramRequest.Close) is TdApi.Close)
        assertTrue(TdlibMapper.toFunction(TelegramRequest.GetProxies) is TdApi.GetProxies)
        assertTrue(TdlibMapper.toFunction(TelegramRequest.DisableProxy) is TdApi.DisableProxy)

        val socks = TelegramProxy(
            "proxy.example.com", 1080,
            TelegramProxyCredentials.Socks5("user", "password-secret"),
        )
        val ping = TdlibMapper.toFunction(TelegramRequest.PingProxy(socks)) as TdApi.PingProxy
        assertEquals("proxy.example.com", ping.proxy.server)
        assertEquals(1080, ping.proxy.port)
        assertEquals("user", (ping.proxy.type as TdApi.ProxyTypeSocks5).username)
        assertEquals("password-secret", (ping.proxy.type as TdApi.ProxyTypeSocks5).password)
        val add = TdlibMapper.toFunction(TelegramRequest.AddProxy(socks)) as TdApi.AddProxy
        assertTrue(add.enable)
        assertFalse(TelegramRequest.AddProxy(socks).toString().contains("password-secret"))

        val mtproto = TelegramProxy(
            "1.2.3.4", 443,
            TelegramProxyCredentials.MtProto("dd0123456789abcdef0123456789abcdef"),
        )
        val mtFunction = TdlibMapper.toFunction(TelegramRequest.PingProxy(mtproto)) as TdApi.PingProxy
        assertEquals(
            "dd0123456789abcdef0123456789abcdef",
            (mtFunction.proxy.type as TdApi.ProxyTypeMtproto).secret,
        )

        val secretKey = byteArrayOf(1, 2, 3, 4)
        val parameters = TdlibParameters(
            credentials = TelegramApiCredentials(12345, "api-hash-secret"),
            databaseDirectory = "/db",
            filesDirectory = "/files",
            databaseEncryptionKey = secretKey,
            systemLanguageCode = "zh-Hans",
            deviceModel = "test-device",
            systemVersion = "test-os",
            applicationVersion = "1.0",
        )
        val nativeParameters = TdlibMapper.toFunction(
            TelegramRequest.SetTdlibParameters(parameters),
        ) as TdApi.SetTdlibParameters
        assertEquals(12345, nativeParameters.apiId)
        assertEquals("api-hash-secret", nativeParameters.apiHash)
        assertArrayEquals(secretKey, nativeParameters.databaseEncryptionKey)
        assertFalse(secretKey === nativeParameters.databaseEncryptionKey)

        val phone = TdlibMapper.toFunction(
            TelegramRequest.Authentication.SetPhoneNumber("+8613800138000"),
        ) as TdApi.SetAuthenticationPhoneNumber
        assertEquals("+8613800138000", phone.phoneNumber)
        assertEquals(null, phone.settings)
        assertEquals(
            "12345",
            (TdlibMapper.toFunction(TelegramRequest.Authentication.CheckCode("12345")) as
                TdApi.CheckAuthenticationCode).code,
        )
        assertEquals(
            "password",
            (TdlibMapper.toFunction(TelegramRequest.Authentication.CheckPassword("password")) as
                TdApi.CheckAuthenticationPassword).password,
        )
        assertEquals(
            "person@example.com",
            (TdlibMapper.toFunction(
                TelegramRequest.Authentication.SetEmailAddress("person@example.com"),
            ) as TdApi.SetAuthenticationEmailAddress).emailAddress,
        )
        val emailCode = TdlibMapper.toFunction(
            TelegramRequest.Authentication.CheckEmailCode("654321"),
        ) as TdApi.CheckAuthenticationEmailCode
        assertEquals("654321", (emailCode.code as TdApi.EmailAddressAuthenticationCode).code)
        assertTrue(
            TdlibMapper.toFunction(TelegramRequest.Authentication.ResendCode) is
                TdApi.ResendAuthenticationCode,
        )

        val register = TdlibMapper.toFunction(
            TelegramRequest.Authentication.RegisterUser("First", "Last", false),
        ) as TdApi.RegisterUser
        assertEquals("First", register.firstName)
        assertFalse(register.disableNotification)

        val qr = TdlibMapper.toFunction(
            TelegramRequest.Authentication.RequestQrCodeAuthentication(listOf(7, 9)),
        ) as TdApi.RequestQrCodeAuthentication
        assertArrayEquals(longArrayOf(7, 9), qr.otherUserIds)
    }

    @Test
    fun mapsResultsAndKeepsServerErrorsOutOfPublicMessages() {
        assertEquals(
            TelegramResult.Ok,
            TdlibMapper.toResult(TelegramRequest.Close, TdApi.Ok()).getOrThrow(),
        )
        assertEquals(
            TelegramResult.Option("version", TelegramValue.Text("1.8.66")),
            TdlibMapper.toResult(
                TelegramRequest.GetOption("version"),
                TdApi.OptionValueString("1.8.66"),
            ).getOrThrow(),
        )
        assertEquals(
            TelegramResult.Option("count", TelegramValue.Number(42)),
            TdlibMapper.toResult(
                TelegramRequest.GetOption("count"),
                TdApi.OptionValueInteger(42),
            ).getOrThrow(),
        )
        assertEquals(
            TelegramResult.Option("enabled", TelegramValue.Flag(true)),
            TdlibMapper.toResult(
                TelegramRequest.GetOption("enabled"),
                TdApi.OptionValueBoolean(true),
            ).getOrThrow(),
        )
        assertEquals(
            TelegramResult.Option("empty", TelegramValue.Empty),
            TdlibMapper.toResult(
                TelegramRequest.GetOption("empty"),
                TdApi.OptionValueEmpty(),
            ).getOrThrow(),
        )

        val rawSecret = "PHONE_CODE_INVALID secret=12345"
        val failure = TdlibMapper.toResult(
            TelegramRequest.Authentication.CheckCode("12345"),
            TdApi.Error(400, rawSecret),
        ).exceptionOrNull() as TelegramRequestException
        assertEquals(400, failure.code)
        assertEquals(rawSecret, failure.serverMessage)
        assertFalse(failure.message.orEmpty().contains(rawSecret))
        assertFalse(failure.toString().contains(rawSecret))

        val proxyResult = TdlibMapper.toResult(
            TelegramRequest.GetProxies,
            TdApi.AddedProxies(
                arrayOf(
                    TdApi.AddedProxy(
                        7, 0, true, "群藏",
                        TdApi.Proxy("proxy.example.com", 1080, TdApi.ProxyTypeSocks5("private", "secret")),
                    ),
                ),
            ),
        ).getOrThrow() as TelegramResult.ProxyList
        assertEquals(1, proxyResult.proxies.size)
        assertEquals(TelegramProxyKind.SOCKS5, proxyResult.proxies.single().kind)
        assertFalse(proxyResult.toString().contains("private"))
        assertFalse(proxyResult.toString().contains("secret"))
        assertEquals(
            TelegramResult.ProxyPing(0.125),
            TdlibMapper.toResult(TelegramRequest.PingProxy(null), TdApi.Seconds(0.125)).getOrThrow(),
        )
    }

    @Test
    fun mapsAllAuthorizationStatesAndFailsClosedForUnknownConstructor() {
        assertEquals(AuthState.Initializing, TdlibMapper.toAuthState(TdApi.AuthorizationStateWaitTdlibParameters()))
        assertEquals(AuthState.AwaitingPhoneNumber, TdlibMapper.toAuthState(TdApi.AuthorizationStateWaitPhoneNumber()))
        assertEquals(
            AuthState.PremiumPurchaseRequired(30),
            TdlibMapper.toAuthState(TdApi.AuthorizationStateWaitPremiumPurchase("product", 30, "support", "subject")),
        )
        assertEquals(
            AuthState.AwaitingEmailAddress(true, false),
            TdlibMapper.toAuthState(TdApi.AuthorizationStateWaitEmailAddress(true, false)),
        )
        assertEquals(
            AuthState.AwaitingEmailCode("p***@example.com", 6),
            TdlibMapper.toAuthState(
                TdApi.AuthorizationStateWaitEmailCode(
                    false,
                    false,
                    TdApi.EmailAddressAuthenticationCodeInfo("p***@example.com", 6),
                    null,
                ),
            ),
        )
        val codeInfo = TdApi.AuthenticationCodeInfo(
            "+8613800138000",
            TdApi.AuthenticationCodeTypeSms(5),
            null,
            42,
        )
        assertEquals(
            AuthState.AwaitingCode(
                "***8000",
                5,
                42,
                AuthenticationCodeInput.Numeric(5, AuthenticationCodeDelivery.SMS),
            ),
            TdlibMapper.toAuthState(TdApi.AuthorizationStateWaitCode(codeInfo)),
        )
        fun mapCode(type: TdApi.AuthenticationCodeType): AuthState.AwaitingCode {
            val mapped = TdlibMapper.toAuthState(
                TdApi.AuthorizationStateWaitCode(
                    TdApi.AuthenticationCodeInfo("+8613800138000", type, null, 0),
                ),
            )
            return mapped as AuthState.AwaitingCode
        }
        assertEquals(
            AuthenticationCodeInput.Word("A"),
            mapCode(TdApi.AuthenticationCodeTypeSmsWord("A")).input,
        )
        assertEquals(
            AuthenticationCodeInput.Phrase("blue"),
            mapCode(TdApi.AuthenticationCodeTypeSmsPhrase("blue")).input,
        )
        assertEquals(
            AuthenticationCodeInput.FlashCall("+123***"),
            mapCode(TdApi.AuthenticationCodeTypeFlashCall("+123***")).input,
        )

        val qrState = TdlibMapper.toAuthState(
            TdApi.AuthorizationStateWaitOtherDeviceConfirmation("tg://login?token=secret"),
        )
        assertTrue(qrState is AuthState.AwaitingOtherDeviceConfirmation)
        assertFalse(qrState.toString().contains("secret"))

        val terms = TdApi.TermsOfService(TdApi.FormattedText("Terms", emptyArray()), 18, true)
        assertEquals(
            AuthState.AwaitingRegistration("Terms", 18, true),
            TdlibMapper.toAuthState(TdApi.AuthorizationStateWaitRegistration(terms)),
        )
        assertEquals(
            AuthState.AwaitingPassword("hint", true, "p***@example.com"),
            TdlibMapper.toAuthState(
                TdApi.AuthorizationStateWaitPassword("hint", true, false, "p***@example.com"),
            ),
        )
        assertEquals(AuthState.Ready, TdlibMapper.toAuthState(TdApi.AuthorizationStateReady()))
        assertEquals(AuthState.LoggingOut, TdlibMapper.toAuthState(TdApi.AuthorizationStateLoggingOut()))
        assertEquals(AuthState.Closing, TdlibMapper.toAuthState(TdApi.AuthorizationStateClosing()))
        assertEquals(AuthState.Closed, TdlibMapper.toAuthState(TdApi.AuthorizationStateClosed()))

        val unknown = object : TdApi.AuthorizationState() {
            override fun getConstructor(): Int = 987654321
        }
        assertEquals(
            AuthState.Unsupported("constructor:987654321"),
            TdlibMapper.toAuthState(unknown),
        )
    }
}
