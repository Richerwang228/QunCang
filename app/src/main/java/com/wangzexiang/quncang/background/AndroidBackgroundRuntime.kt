package com.wangzexiang.quncang.background

import android.annotation.SuppressLint
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import android.os.BatteryManager
import android.os.PowerManager
import android.os.StatFs
import com.wangzexiang.quncang.jobs.BackgroundJobStore
import com.wangzexiang.quncang.jobs.ArchiveSeriesStore
import com.wangzexiang.quncang.jobs.db.JobDatabase
import com.wangzexiang.quncang.jobs.model.ExecutionBackend
import com.wangzexiang.quncang.jobs.model.JobState
import com.wangzexiang.quncang.jobs.model.ResourcePauseReason
import com.wangzexiang.quncang.session.AccountLocalIdProvider
import com.wangzexiang.quncang.TelegramBuildConfiguration
import com.wangzexiang.quncang.session.TelegramSessionRuntime
import com.wangzexiang.quncang.telegram.api.AuthState
import com.wangzexiang.quncang.telegram.api.TelegramRequest
import com.wangzexiang.quncang.telegram.api.TelegramResult
import com.wangzexiang.quncang.telegram.api.TelegramValue
import java.util.concurrent.atomic.AtomicReference
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.CancellationException

object ExportPipelineRegistry {
    private val registered = AtomicReference<ExportPipeline?>(null)
    fun install(pipeline: ExportPipeline) { registered.set(pipeline) }
    fun currentOr(fallback: ExportPipeline): ExportPipeline = registered.get() ?: fallback
}

class AndroidResourceSnapshotProvider(private val context: Context) : ResourceSnapshotProvider {
    override fun snapshot(): ResourceSnapshot {
        val connectivity = context.getSystemService(ConnectivityManager::class.java)
        val network = connectivity.activeNetwork
        val capabilities = network?.let(connectivity::getNetworkCapabilities)
        val battery = context.registerReceiver(null, IntentFilter(Intent.ACTION_BATTERY_CHANGED))
        val status = battery?.getIntExtra(BatteryManager.EXTRA_STATUS, -1)
        val power = context.getSystemService(PowerManager::class.java)
        val thermalSevere = android.os.Build.VERSION.SDK_INT >= 29 &&
            power.currentThermalStatus >= PowerManager.THERMAL_STATUS_SEVERE
        val available = runCatching { StatFs(context.filesDir.absolutePath).availableBytes }.getOrDefault(0)
        return ResourceSnapshot(
            connected = capabilities?.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET) == true,
            unmetered = capabilities?.hasCapability(NetworkCapabilities.NET_CAPABILITY_NOT_METERED) == true,
            charging = status == BatteryManager.BATTERY_STATUS_CHARGING || status == BatteryManager.BATTERY_STATUS_FULL,
            thermalSevere = thermalSevere,
            storageReady = available >= MIN_PRIVATE_FREE_BYTES,
        )
    }

    private companion object { const val MIN_PRIVATE_FREE_BYTES = 256L * 1024 * 1024 }
}

class AndroidBackgroundRuntime private constructor(private val context: Context) {
    private fun database(): JobDatabase = AppJobDatabaseRuntime.get(context)
    val store: BackgroundJobStore get() = BackgroundJobStore(database())
    private val session by lazy { TelegramSessionRuntime.get(context) }

    suspend fun prepareVerifiedSession(accountLocalId: String): Boolean {
        val configured = TelegramBuildConfiguration.credentialsOrNull() ?: return false
        session.start(configured)
        val auth = withTimeout(30_000) {
            session.engine().authorizationState.first { it == AuthState.Ready || it.requiresUserInput || it == AuthState.Closed }
        }
        if (auth != AuthState.Ready) return false
        val option = session.engine().execute(TelegramRequest.GetOption("my_id")) as? TelegramResult.Option
            ?: return false
        val userId = (option.value as? TelegramValue.Number)?.value ?: return false
        val authoritative = AccountLocalIdProvider.localIdForTelegramUser(userId)
        if (authoritative != accountLocalId) return false
        session.bindAccount(authoritative)
        return true
    }

    fun coordinator(): ExportExecutionCoordinator = ExportExecutionCoordinator(
        appContext = context,
        store = store,
        sessionRuntime = session,
        pipeline = ExportPipelineRegistry.currentOr(
            ProductionMediaExportPipeline(
                context, database(), store,
                fileService = { session.archiveServices().files },
                messageService = { session.archiveServices().messages },
                archiveGenerator = AndroidArchiveGenerator(context, database(), store),
            ),
        ),
        resources = AndroidResourceSnapshotProvider(context),
        onSuccessfulCompletion = { owned -> commitIncrementalProgress(owned) },
    )

    /** Advances an incremental series only after the durable job terminal state is COMPLETED. */
    private suspend fun commitIncrementalProgress(
        owned: com.wangzexiang.quncang.jobs.OwnedExecution,
    ): Boolean {
        val database = database()
        val job = database.exportJobDao().getJob(owned.jobId) ?: return false
        val seriesId = job.seriesId ?: return true
        if (job.state != JobState.COMPLETED) return false
        val maximum = database.messageItemDao().maximumMessageId(job.jobId) ?: return false
        val anchors = database.messageItemDao().recentMessageIds(job.jobId, 32)
        val seriesStore = ArchiveSeriesStore(database)
        val series = seriesStore.get(job.accountLocalId, seriesId) ?: return false
        if (series.pendingJobId != job.jobId) return false
        return seriesStore.commitCompleteBatch(
            job.accountLocalId,
            seriesId,
            series.version,
            job.jobId,
            maximum,
            anchors,
            System.currentTimeMillis(),
        )
    }

    suspend fun execute(
        accountLocalId: String,
        jobId: String,
        expectedExecutionGeneration: Long,
        backend: ExecutionBackend,
    ): Boolean {
        val authenticated = try {
            prepareVerifiedSession(accountLocalId)
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: Throwable) {
            false
        }
        if (!authenticated) {
            store.pauseReady(
                accountLocalId, jobId, expectedExecutionGeneration, JobState.PAUSED_AUTH,
                ResourcePauseReason.AUTH_REQUIRED, System.currentTimeMillis(),
            )
            return false
        }
        return coordinator().run(accountLocalId, jobId, expectedExecutionGeneration, backend)
    }

    companion object {
        // The private constructor is reached only through get(), which normalizes every caller
        // to the process-wide application context before the singleton is retained.
        @SuppressLint("StaticFieldLeak")
        @Volatile private var instance: AndroidBackgroundRuntime? = null
        fun get(context: Context): AndroidBackgroundRuntime = instance ?: synchronized(this) {
            instance ?: AndroidBackgroundRuntime(context.applicationContext).also { instance = it }
        }
    }
}

private val AuthState.requiresUserInput: Boolean
    get() = this == AuthState.AwaitingPhoneNumber || this is AuthState.AwaitingCode ||
        this is AuthState.AwaitingPassword || this is AuthState.AwaitingEmailAddress ||
        this is AuthState.AwaitingEmailCode || this is AuthState.AwaitingRegistration ||
        this is AuthState.AwaitingOtherDeviceConfirmation || this is AuthState.PremiumPurchaseRequired
