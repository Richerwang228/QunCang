package com.wangzexiang.quncang.settings

import android.content.Context
import com.wangzexiang.quncang.jobs.model.NetworkPolicy

/** Defaults copied into each newly-created batch archive; existing jobs remain immutable. */
internal data class ArchiveDownloadPreferences(
    val networkPolicy: NetworkPolicy = NetworkPolicy.UNMETERED,
    val requiresCharging: Boolean = true,
)

internal class ArchiveDownloadPreferenceStore(context: Context) {
    private val preferences = context.applicationContext.getSharedPreferences(FILE, Context.MODE_PRIVATE)

    fun read(): ArchiveDownloadPreferences = ArchiveDownloadPreferences(
        networkPolicy = if (preferences.getBoolean(KEY_WIFI_ONLY, true)) {
            NetworkPolicy.UNMETERED
        } else {
            NetworkPolicy.ANY
        },
        requiresCharging = preferences.getBoolean(KEY_CHARGING_ONLY, true),
    )

    fun write(value: ArchiveDownloadPreferences): Boolean = preferences.edit()
        .putBoolean(KEY_WIFI_ONLY, value.networkPolicy == NetworkPolicy.UNMETERED)
        .putBoolean(KEY_CHARGING_ONLY, value.requiresCharging)
        .commit()

    internal fun clearForTest(): Boolean = preferences.edit().clear().commit()

    private companion object {
        const val FILE = "archive_download_preferences_v1"
        const val KEY_WIFI_ONLY = "wifi_only"
        const val KEY_CHARGING_ONLY = "charging_only"
    }
}
