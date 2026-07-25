package com.wangzexiang.quncang.ui.archive

import android.content.Context
import com.wangzexiang.quncang.jobs.security.AndroidKeystoreSensitiveValueCodec
import com.wangzexiang.quncang.session.AccountLocalIdProvider
import com.wangzexiang.quncang.background.AppJobDatabaseRuntime
import com.wangzexiang.quncang.jobs.BackgroundJobStore
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import com.wangzexiang.quncang.background.PrivateArchiveTempStore
import com.wangzexiang.quncang.background.accountAndTempCleanupMutex
import com.wangzexiang.quncang.background.PrivateArchiveJobLocks
import com.wangzexiang.quncang.session.AndroidKeystoreDatabaseKeyProvider
import com.wangzexiang.quncang.session.PrivateTdlibDataStore
import com.wangzexiang.quncang.session.ConsumerOnboardingStore
import com.wangzexiang.quncang.ui.result.VerifiedArtifactSnapshotStore

internal class ArchiveAccountCoordinator private constructor(context: Context) {
    private val applicationContext = context.applicationContext
    val checkpointStore = AndroidHistoricalSenderCheckpointStore(applicationContext)
    val accountIdProvider = AccountLocalIdProvider(applicationContext)
    private val pending = applicationContext.getSharedPreferences(PENDING_PREFERENCES, Context.MODE_PRIVATE)
    private val mutex = Mutex()
    @Volatile private var active: Pair<String, ArchiveSetupViewModel>? = null
    @Volatile private var scanCoordinator: ArchiveScanCoordinator? = null

    fun register(accountLocalId: String, viewModel: ArchiveSetupViewModel) {
        active = accountLocalId to viewModel
    }

    fun unregister(viewModel: ArchiveSetupViewModel) {
        if (active?.second === viewModel) active = null
    }

    fun register(scanCoordinator: ArchiveScanCoordinator) {
        this.scanCoordinator = scanCoordinator
    }

    suspend fun prepareAccountOperation(accountLocalId: String, type: AccountOperationType): Boolean = mutex.withLock {
        if (!markPending(accountLocalId, type, AccountOperationPhase.PREPARING)) return false
        val shutdown = active?.takeIf { it.first == accountLocalId }?.second?.shutdownAccount(accountLocalId)
            ?: CheckpointResult.Success(Unit)
        if (shutdown !is CheckpointResult.Success) return false
        if (active?.first == accountLocalId && active?.second?.isAccountShutdown() != true) return false
        if (!BackgroundJobStore(AppJobDatabaseRuntime.get(applicationContext)).cancelAllForAccount(accountLocalId)) return false
        updatePhase(AccountOperationPhase.JOBS_STOPPED)
    }

    suspend fun markRemoteClosed(accountLocalId: String): Boolean = mutex.withLock {
        if (pending.getString(KEY_PENDING_ACCOUNT, null) != accountLocalId ||
            pending.getString(KEY_OPERATION, null) != AccountOperationType.LOGOUT.name
        ) return false
        updatePhase(AccountOperationPhase.REMOTE_CLOSED)
    }

    suspend fun finishLocalAccountOperation(accountLocalId: String): Boolean = mutex.withLock {
        if (pending.getString(KEY_PENDING_ACCOUNT, null) != accountLocalId) return false
        finishLocalTail(accountLocalId)
    }

    private suspend fun finishLocalTail(accountLocalId: String): Boolean {
        val phase = pendingPhase()
        if (phase.ordinal < AccountOperationPhase.LOCAL_CLEARED.ordinal) {
            if (!updatePhase(AccountOperationPhase.LOCAL_CLEARING)) return false
            val preserveTelegramSession = pending.getString(KEY_OPERATION, null) ==
                AccountOperationType.SWITCH_ACCOUNT.name
            if (!accountAndTempCleanupMutex.withLock {
                    clearLocalData(accountLocalId, preserveTelegramSession)
                }
            ) return false
            if (!updatePhase(AccountOperationPhase.LOCAL_CLEARED)) return false
        }
        if (pendingPhase().ordinal < AccountOperationPhase.CONFIRMATION_CLEARED.ordinal) {
            if (!ConsumerOnboardingStore(applicationContext).clearAccountConfirmation()) return false
            if (!updatePhase(AccountOperationPhase.CONFIRMATION_CLEARED)) return false
        }
        active = null
        return pending.edit().clear().commit()
    }

    private suspend fun clearLocalData(
        accountLocalId: String,
        preserveTelegramSession: Boolean,
    ): Boolean {
        if (checkpointStore.clearAccount(accountLocalId) !is CheckpointResult.Success) return false
        if (!clearArchiveTemps(accountLocalId)) return false
        if (!withContext(Dispatchers.IO) {
                VerifiedArtifactSnapshotStore.clearAll(applicationContext)
            }
        ) return false
        if (!clearJobs()) return false
        if (!clearLegacy()) return false
        if (!accountIdProvider.clear()) return false
        if (!preserveTelegramSession) {
            runCatching {
                check(PrivateTdlibDataStore(applicationContext).deleteAll())
                AndroidKeystoreDatabaseKeyProvider(applicationContext).clear()
            }.getOrElse { return false }
        }
        return true
    }

    /** Compatibility path for account namespace replacement: local clear, no remote logout. */
    suspend fun cleanupForLogout(accountLocalId: String): Boolean {
        if (!prepareAccountOperation(accountLocalId, AccountOperationType.CLEAR_LOCAL)) return false
        return finishLocalAccountOperation(accountLocalId)
    }

    /** Clears the old archive namespace after explicit candidate confirmation, preserving TDLib. */
    suspend fun cleanupForAccountSwitch(accountLocalId: String): Boolean {
        if (!prepareAccountOperation(accountLocalId, AccountOperationType.SWITCH_ACCOUNT)) return false
        return finishLocalAccountOperation(accountLocalId)
    }

    suspend fun recoverPendingCleanup(): PendingAccountRecovery = mutex.withLock {
        val accountLocalId = pending.getString(KEY_PENDING_ACCOUNT, null)
            ?: return PendingAccountRecovery.NONE
        val type = pending.getString(KEY_OPERATION, AccountOperationType.CLEAR_LOCAL.name)
        val phase = pending.getString(KEY_PHASE, AccountOperationPhase.LOCAL_CLEARING.name)
        // A remote logout that was not authoritatively closed must not be silently converted to
        // local-only deletion. Start the session and let the logout action resume that phase.
        if (type == AccountOperationType.LOGOUT.name &&
            phase !in setOf(
                AccountOperationPhase.REMOTE_CLOSED.name,
                AccountOperationPhase.LOCAL_CLEARING.name,
                AccountOperationPhase.LOCAL_CLEARED.name,
                AccountOperationPhase.CONFIRMATION_CLEARED.name,
            )
        ) return PendingAccountRecovery.REMOTE_REQUIRED
        if (!BackgroundJobStore(AppJobDatabaseRuntime.get(applicationContext)).cancelAllForAccount(accountLocalId)) {
            return PendingAccountRecovery.FAILED
        }
        if (finishLocalTail(accountLocalId)) {
            PendingAccountRecovery.COMPLETED
        } else {
            PendingAccountRecovery.FAILED
        }
    }

    fun hasPendingCleanup(): Boolean = pending.contains(KEY_PENDING_ACCOUNT)

    fun pendingOperationIsLogout(): Boolean? = when (pending.getString(KEY_OPERATION, null)) {
        AccountOperationType.LOGOUT.name -> true
        AccountOperationType.CLEAR_LOCAL.name, AccountOperationType.SWITCH_ACCOUNT.name -> false
        else -> null
    }

    fun pendingOperationIsAccountSwitch(): Boolean =
        pending.getString(KEY_OPERATION, null) == AccountOperationType.SWITCH_ACCOUNT.name

    fun pendingOperationAccount(): String? = pending.getString(KEY_PENDING_ACCOUNT, null)

    fun pendingNeedsOnlyLocalFinish(): Boolean {
        val phase = pending.getString(KEY_PHASE, null)
        return phase == AccountOperationPhase.LOCAL_CLEARING.name ||
            phase == AccountOperationPhase.LOCAL_CLEARED.name ||
            phase == AccountOperationPhase.CONFIRMATION_CLEARED.name ||
            (pendingOperationIsLogout() == true && phase == AccountOperationPhase.REMOTE_CLOSED.name)
    }

    private fun markPending(
        accountLocalId: String,
        type: AccountOperationType,
        phase: AccountOperationPhase,
    ): Boolean = pending.edit()
        .putString(KEY_PENDING_ACCOUNT, accountLocalId)
        .putString(KEY_OPERATION, type.name)
        .putString(KEY_PHASE, phase.name)
        .commit()

    private fun updatePhase(phase: AccountOperationPhase): Boolean =
        pending.edit().putString(KEY_PHASE, phase.name).commit()

    private fun pendingPhase(): AccountOperationPhase = runCatching {
        AccountOperationPhase.valueOf(
            pending.getString(KEY_PHASE, AccountOperationPhase.LOCAL_CLEARING.name)!!,
        )
    }.getOrDefault(AccountOperationPhase.LOCAL_CLEARING)

    private fun clearLegacy(): Boolean =
        applicationContext.getSharedPreferences(LEGACY_PREFERENCES, Context.MODE_PRIVATE)
            .edit().clear().commit()

    private fun clearJobs(): Boolean {
        val activeCoordinator = scanCoordinator
        val cleared = activeCoordinator?.clearAndClose() ?: runCatching {
            check(AppJobDatabaseRuntime.closeAndDelete(applicationContext))
            AndroidKeystoreSensitiveValueCodec().deleteKey()
        }.isSuccess
        if (cleared) scanCoordinator = null
        return cleared
    }

    private suspend fun clearArchiveTemps(accountLocalId: String): Boolean = runCatching {
        check(AppJobDatabaseRuntime.get(applicationContext).tempCleanupDao()
            .otherAccountJobCount(accountLocalId) == 0) {
            "Refusing global private-temp deletion while another account has jobs"
        }
        val store = PrivateArchiveTempStore(applicationContext)
        for (directory in store.listJobDirectories()) {
            PrivateArchiveJobLocks.withJob(directory.name) {
                check(store.deleteJob(directory.name))
            }
        }
        store.deleteAll()
    }.getOrDefault(false)

    companion object {
        internal const val PENDING_PREFERENCES = "archive_account_cleanup_pending_v1"
        internal const val KEY_PENDING_ACCOUNT = "account_local_id"
        internal const val KEY_OPERATION = "operation"
        internal const val KEY_PHASE = "phase"
        internal const val LEGACY_PREFERENCES = "historical_sender_scan_v1"
        @Volatile private var instance: ArchiveAccountCoordinator? = null

        fun get(context: Context): ArchiveAccountCoordinator = instance ?: synchronized(this) {
            instance ?: ArchiveAccountCoordinator(context).also { instance = it }
        }
    }
}

internal enum class AccountOperationType { LOGOUT, CLEAR_LOCAL, SWITCH_ACCOUNT }
internal enum class AccountOperationPhase {
    PREPARING, JOBS_STOPPED, REMOTE_CLOSED, LOCAL_CLEARING, LOCAL_CLEARED, CONFIRMATION_CLEARED,
}
enum class PendingAccountRecovery { NONE, COMPLETED, REMOTE_REQUIRED, FAILED }
