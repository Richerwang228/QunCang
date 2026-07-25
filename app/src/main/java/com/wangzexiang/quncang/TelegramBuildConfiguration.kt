package com.wangzexiang.quncang

import com.wangzexiang.quncang.telegram.api.TelegramApiCredentials

object TelegramBuildConfiguration {
    val isConfigured: Boolean
        get() = BuildConfig.TELEGRAM_API_ID > 0 && BuildConfig.TELEGRAM_API_HASH.isNotBlank()

    fun credentialsOrNull(): TelegramApiCredentials? =
        if (isConfigured) {
            TelegramApiCredentials(BuildConfig.TELEGRAM_API_ID, BuildConfig.TELEGRAM_API_HASH)
        } else {
            null
        }
}
