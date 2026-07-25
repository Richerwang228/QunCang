package com.wangzexiang.quncang.telegram.api

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class TelegramEngineContractTest {
    @Test
    fun publicContractContainsNoTdlibRuntimeTypes() {
        val publicTypes = listOf(
            TelegramEngine::class,
            EngineLifecycleState::class,
            AuthState::class,
            TelegramRequest::class,
            TelegramResult::class,
            TelegramUpdate::class,
        )

        assertFalse(publicTypes.any { it.qualifiedName.orEmpty().contains("org.drinkless") })
    }

    @Test
    fun protocolBoundaryUsesTypedRequestsAndResults() {
        assertEquals("version", TelegramRequest.GetOption("version").name)
        assertEquals(TelegramResult.Ok, TelegramResult.Ok)
        assertEquals(AuthState.Ready, TelegramUpdate.AuthorizationStateChanged(AuthState.Ready).state)
    }

    @Test
    fun authenticationSecretsAreRedactedFromStringConversion() {
        val secret = "secret-value-9274"
        val requests = listOf(
            TelegramRequest.Authentication.SetPhoneNumber(secret),
            TelegramRequest.Authentication.CheckCode(secret),
            TelegramRequest.Authentication.CheckPassword(secret),
            TelegramRequest.Authentication.SetEmailAddress(secret),
            TelegramRequest.Authentication.CheckEmailCode(secret),
        )
        val parameters = TdlibParameters(
            credentials = TelegramApiCredentials(12345, secret),
            databaseDirectory = "/private/db/$secret",
            filesDirectory = "/private/files/$secret",
            databaseEncryptionKey = secret.encodeToByteArray(),
            systemLanguageCode = "zh-Hans",
            deviceModel = "Android",
            systemVersion = "15",
            applicationVersion = "0.1.0",
        )

        assertTrue(requests.none { it.toString().contains(secret) })
        assertFalse(parameters.toString().contains(secret))
        assertFalse(TelegramRequest.SetTdlibParameters(parameters).toString().contains(secret))
    }

    @Test
    fun tdlibParameterEncryptionKeyCanBeExplicitlyDestroyed() {
        val parameters = TdlibParameters(
            credentials = TelegramApiCredentials(12345, "test-hash"),
            databaseDirectory = "/private/db",
            filesDirectory = "/private/files",
            databaseEncryptionKey = ByteArray(32) { 7 },
            systemLanguageCode = "zh-Hans",
            deviceModel = "Android",
            systemVersion = "15",
            applicationVersion = "0.1.0",
        )

        parameters.destroy()
        assertTrue(runCatching { parameters.databaseEncryptionKeyCopy() }.isFailure)
        parameters.destroy()
    }

    @Test
    fun mtProxySecretValidationAcceptsTdlibFormatsAndRejectsAmbiguousValues() {
        val valid = listOf(
            "0123456789abcdef0123456789abcdef",
            "ee23456789abcdef0123456789abcdef",
            "dd0123456789abcdef0123456789abcdef",
            "ee0123456789abcdef0123456789abcdef6578616d706c652e636f6d",
        )
        valid.forEach { assertTrue(runCatching { TelegramProxyCredentials.MtProto(it) }.isSuccess) }

        listOf("abcd", "gg" + "0".repeat(32), "0".repeat(30), "ee" + "0".repeat(32))
            .forEach { assertTrue(runCatching { TelegramProxyCredentials.MtProto(it) }.isFailure) }
    }

    @Test
    fun probeBoundaryRedactsEveryTelegramIdentifierAndLocalPath() {
        val target = ProbeTarget(-100123456, 987654)
        val file = TelegramFileSnapshot(
            fileId = 77,
            declaredSize = 100,
            expectedSize = 100,
            localPath = "/private/path/secret.jpg",
            canBeDownloaded = true,
            isDownloadingActive = false,
            isDownloadingCompleted = false,
            downloadedSize = 0,
        )
        val values = listOf(
            target,
            ProbeRequest.ResolveMessageLink("https://t.me/c/private-secret/987654"),
            ProbeRequest.GetChat(target.chatId),
            ProbeRequest.GetMessage(target),
            ProbeRequest.DownloadFile(file.fileId),
            file,
            ProbeFileResult(file),
            ProbeFileChanged(file),
        )
        val rendered = values.joinToString("|")

        assertFalse(rendered.contains("-100123456"))
        assertFalse(rendered.contains("987654"))
        assertFalse(rendered.contains("fileId=77"))
        assertFalse(rendered.contains("/private/path"))
        assertFalse(rendered.contains("https://"))
        assertFalse(rendered.contains("private-secret"))
    }
}
