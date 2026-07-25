package com.wangzexiang.quncang.session

import android.content.Context
import java.security.MessageDigest

class AccountLocalIdProvider(context: Context) {
    private val preferences = context.applicationContext.getSharedPreferences(PREFERENCES, Context.MODE_PRIVATE)

    /** Binds local archive state to Telegram's authoritative current-user id, without storing it. */
    fun bindTelegramUser(userId: Long): String = synchronized(preferences) {
        require(userId > 0)
        val value = localIdForTelegramUser(userId)
        check(preferences.edit().putString(KEY, value).commit())
        value
    }

    fun currentOrNull(): String? = preferences.getString(KEY, null)

    fun clear(): Boolean = preferences.edit().clear().commit()

    companion object {
        private const val PREFERENCES = "telegram_account_local_id_v1"
        private const val KEY = "account_local_id"
        fun localIdForTelegramUser(userId: Long): String {
            require(userId > 0)
            return MessageDigest.getInstance("SHA-256")
                .digest("telegram-archiver-account-v1:$userId".encodeToByteArray())
                .joinToString("") { "%02x".format(it.toInt() and 0xff) }
        }
    }
}
