package com.wangzexiang.quncang.session

import android.content.Context

internal class ConsumerOnboardingStore(context: Context) {
    private val preferences = context.applicationContext.getSharedPreferences(FILE, Context.MODE_PRIVATE)

    fun welcomeCompleted(): Boolean = preferences.getBoolean(KEY_WELCOME_COMPLETED, false)

    fun completeWelcome(): Boolean = preferences.edit().putBoolean(KEY_WELCOME_COMPLETED, true).commit()

    fun accountConfirmed(accountLocalId: String): Boolean =
        accountLocalId.isNotBlank() && preferences.getString(KEY_CONFIRMED_ACCOUNT, null) == accountLocalId

    fun confirmedAccountOrNull(): String? =
        preferences.getString(KEY_CONFIRMED_ACCOUNT, null)?.takeIf(String::isNotBlank)

    fun confirmAccount(accountLocalId: String): Boolean {
        require(accountLocalId.isNotBlank())
        return preferences.edit().putString(KEY_CONFIRMED_ACCOUNT, accountLocalId).commit()
    }

    fun clearAccountConfirmation(): Boolean = preferences.edit().remove(KEY_CONFIRMED_ACCOUNT).commit()

    fun pendingAccountConfirmation(): String? =
        preferences.getString(KEY_PENDING_ACCOUNT_CONFIRMATION, null)?.takeIf(String::isNotBlank)

    fun writePendingAccountConfirmation(accountLocalId: String): Boolean {
        require(accountLocalId.isNotBlank())
        return preferences.edit().putString(KEY_PENDING_ACCOUNT_CONFIRMATION, accountLocalId).commit()
    }

    fun clearPendingAccountConfirmation(): Boolean =
        preferences.edit().remove(KEY_PENDING_ACCOUNT_CONFIRMATION).commit()

    private companion object {
        const val FILE = "consumer_onboarding_v1"
        const val KEY_WELCOME_COMPLETED = "welcome_completed"
        const val KEY_CONFIRMED_ACCOUNT = "confirmed_account"
        const val KEY_PENDING_ACCOUNT_CONFIRMATION = "pending_account_confirmation"
    }
}
