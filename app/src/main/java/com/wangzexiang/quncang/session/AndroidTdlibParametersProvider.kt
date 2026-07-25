package com.wangzexiang.quncang.session

import android.content.Context
import android.os.Build
import com.wangzexiang.quncang.BuildConfig
import com.wangzexiang.quncang.telegram.api.TdlibParameters
import com.wangzexiang.quncang.telegram.api.TelegramApiCredentials
import java.io.File
import java.util.Locale
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

fun interface TdlibParametersProvider {
    suspend fun create(credentials: TelegramApiCredentials): TdlibParameters
}

class AndroidTdlibParametersProvider(
    context: Context,
    private val keyProvider: DatabaseEncryptionKeyProvider =
        AndroidKeystoreDatabaseKeyProvider(context),
) : TdlibParametersProvider {
    private val applicationContext = context.applicationContext

    override suspend fun create(credentials: TelegramApiCredentials): TdlibParameters =
        withContext(Dispatchers.IO) {
            val root = File(applicationContext.filesDir, "tdlib")
            val database = File(root, "database").ensurePrivateDirectory()
            val files = File(root, "files").ensurePrivateDirectory()
            val rawKey = keyProvider.loadOrCreate()
            try {
                TdlibParameters(
                    credentials = credentials,
                    databaseDirectory = database.absolutePath,
                    filesDirectory = files.absolutePath,
                    databaseEncryptionKey = rawKey,
                    systemLanguageCode = Locale.getDefault().toLanguageTag().ifBlank { "en" },
                    deviceModel = Build.MODEL.orEmpty().ifBlank { "Android device" },
                    systemVersion = Build.VERSION.RELEASE.orEmpty().ifBlank { Build.VERSION.SDK_INT.toString() },
                    applicationVersion = BuildConfig.VERSION_NAME,
                )
            } finally {
                rawKey.fill(0)
            }
        }

    private fun File.ensurePrivateDirectory(): File = apply {
        check((isDirectory || mkdirs()) && isDirectory) { "Unable to prepare private TDLib directory" }
    }
}
