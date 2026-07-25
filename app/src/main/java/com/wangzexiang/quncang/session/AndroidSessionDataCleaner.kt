package com.wangzexiang.quncang.session

import android.content.Context
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

fun interface SessionDataCleaner {
    suspend fun clear()
}

class AndroidSessionDataCleaner(context: Context) : SessionDataCleaner {
    private val applicationContext = context.applicationContext
    private val keyProvider = AndroidKeystoreDatabaseKeyProvider(applicationContext)

    /**
     * Narrow login reset only. Archive jobs, checkpoints, exports, account namespace and their
     * encryption key are intentionally owned by ArchiveAccountCoordinator's durable transaction.
     */
    override suspend fun clear() = withContext(Dispatchers.IO) {
        check(PrivateTdlibDataStore(applicationContext).deleteAll()) {
            "Unable to clear damaged TDLib session directory"
        }
        keyProvider.clear()
    }
}
