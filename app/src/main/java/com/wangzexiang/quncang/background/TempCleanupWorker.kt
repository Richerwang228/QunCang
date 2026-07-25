package com.wangzexiang.quncang.background

import android.content.Context
import androidx.work.BackoffPolicy
import androidx.work.Constraints
import androidx.work.CoroutineWorker
import androidx.work.ExistingPeriodicWorkPolicy
import androidx.work.ExistingWorkPolicy
import androidx.work.OneTimeWorkRequestBuilder
import androidx.work.PeriodicWorkRequestBuilder
import androidx.work.WorkManager
import androidx.work.WorkerParameters
import androidx.work.workDataOf
import com.wangzexiang.quncang.jobs.TempCleanupStore
import com.wangzexiang.quncang.jobs.db.dao.TempCleanupCandidate
import com.wangzexiang.quncang.jobs.model.JobTransitionPolicy
import java.util.UUID
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import com.wangzexiang.quncang.session.AccountLocalIdProvider
import java.util.concurrent.atomic.AtomicBoolean
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.runBlocking

/** Serializes cleanup-worker Room access with destructive account cleanup in this process. */
internal val accountAndTempCleanupMutex = Mutex()

/** Reconciles only app-private files/archive-temp; it never receives or opens a SAF URI. */
class TempCleanupWorker(context: Context, params: WorkerParameters) : CoroutineWorker(context, params) {
    override suspend fun doWork(): Result = accountAndTempCleanupMutex.withLock { try {
        // After logout there is no account namespace to reconcile. In particular, do not reopen
        // a newly deleted Room database merely because periodic WorkManager work fired late.
        if (AccountLocalIdProvider(applicationContext).currentOrNull() == null) return@withLock Result.success()
        val database = AppJobDatabaseRuntime.get(applicationContext)
        val dao = database.tempCleanupDao()
        val store = TempCleanupStore(database)
        val files = PrivateArchiveTempStore(applicationContext)
        val now = System.currentTimeMillis()
        val requestedJob = inputData.getString(KEY_JOB_ID)
        if (requestedJob != null) {
            dao.cleanupCandidate(requestedJob)?.let { reconcile(it, store, files, now) }
        } else {
            var afterUpdatedAt = Long.MIN_VALUE
            var afterJobId = ""
            while (true) {
                val page = dao.cleanupCandidatesAfter(afterUpdatedAt, afterJobId, PAGE_SIZE)
                if (page.isEmpty()) break
                page.forEach { reconcile(it, store, files, now) }
                val last = page.last()
                afterUpdatedAt = last.updatedAtEpochMillis
                afterJobId = last.jobId
                if (page.size < PAGE_SIZE) break
            }
        }

        // Directories without a Room row are deleted only after the same conservative orphan
        // interval. A newly-created directory can therefore survive a crash before job insert.
        if (requestedJob == null) for (directory in files.listJobDirectories()) {
            if (dao.jobExists(directory.name) == 0 && directory.lastModified() <= now - ORPHAN_AGE_MILLIS) {
                PrivateArchiveJobLocks.withJob(directory.name) { files.deleteJob(directory.name) }
            }
        }
        Result.success()
    } catch (cancelled: CancellationException) {
        throw cancelled
    } catch (_: Throwable) {
        Result.retry()
    } }

    private suspend fun reconcile(
        candidate: TempCleanupCandidate,
        store: TempCleanupStore,
        files: PrivateArchiveTempStore,
        now: Long,
    ) = PrivateArchiveJobLocks.withJob(candidate.jobId) {
        val owner = UUID.randomUUID().toString()
        val terminal = candidate.state in JobTransitionPolicy.terminalStates
        val claimed = if (terminal) {
            store.claimTerminal(
                candidate.accountLocalId, candidate.jobId, candidate.state,
                candidate.checkpointVersion, owner, now,
            )
        } else {
            store.claimStaleNonTerminal(
                candidate.accountLocalId, candidate.jobId, candidate.state,
                candidate.checkpointVersion, now - ORPHAN_AGE_MILLIS, owner, now,
            )
        }
        if (!claimed) return@withJob
        try {
            check(store.heartbeat(candidate.accountLocalId, candidate.jobId, owner, System.currentTimeMillis()))
            // Evidence referencing private temp bytes is invalidated transactionally before the
            // unlink. Published SAF artifact rows are intentionally not part of this operation.
            if (!terminal) store.resetStaleDownloadEvidenceBeforeDeletion(
                candidate.accountLocalId, candidate.jobId, owner, System.currentTimeMillis(),
            )
            check(store.heartbeat(candidate.accountLocalId, candidate.jobId, owner, System.currentTimeMillis()))
            val leaseValid = AtomicBoolean(true)
            coroutineScope {
                val heartbeat = launch {
                    while (true) {
                        delay(HEARTBEAT_MILLIS)
                        if (!store.heartbeat(
                                candidate.accountLocalId, candidate.jobId, owner,
                                System.currentTimeMillis(),
                            )
                        ) {
                            leaseValid.set(false)
                            break
                        }
                    }
                }
                try {
                    check(withContext(Dispatchers.IO) {
                        files.deleteJob(candidate.jobId) {
                            leaseValid.get() && runBlocking {
                                store.heartbeat(
                                    candidate.accountLocalId, candidate.jobId, owner,
                                    System.currentTimeMillis(),
                                ).also { if (!it) leaseValid.set(false) }
                            }
                        }
                    })
                    check(leaseValid.get())
                } finally {
                    heartbeat.cancelAndJoin()
                }
            }
        } finally {
            store.release(candidate.accountLocalId, candidate.jobId, owner, System.currentTimeMillis())
        }
    }

    companion object {
        private const val KEY_JOB_ID = "job_id"
        private const val UNIQUE_PERIODIC = "private-temp-cleanup-periodic-v1"
        private const val ONE_SHOT_PREFIX = "private-temp-cleanup-v1-"
        private const val PAGE_SIZE = 100
        private const val HEARTBEAT_MILLIS = 10_000L
        internal const val ORPHAN_AGE_MILLIS = 7L * 24 * 60 * 60 * 1_000

        fun enqueueForJob(context: Context, jobId: String) {
            require(PrivateArchiveTempStore.isSafeJobId(jobId))
            val request = OneTimeWorkRequestBuilder<TempCleanupWorker>()
                .setInputData(workDataOf(KEY_JOB_ID to jobId))
                .setBackoffCriteria(BackoffPolicy.EXPONENTIAL, 30, TimeUnit.SECONDS)
                .build()
            WorkManager.getInstance(context.applicationContext).enqueueUniqueWork(
                "$ONE_SHOT_PREFIX$jobId", ExistingWorkPolicy.REPLACE, request,
            )
        }

        fun enqueueNow(context: Context) {
            val request = OneTimeWorkRequestBuilder<TempCleanupWorker>()
                .setBackoffCriteria(BackoffPolicy.EXPONENTIAL, 30, TimeUnit.SECONDS)
                .build()
            WorkManager.getInstance(context.applicationContext).enqueueUniqueWork(
                "${ONE_SHOT_PREFIX}all", ExistingWorkPolicy.REPLACE, request,
            )
        }

        fun enqueuePeriodic(context: Context) {
            val request = PeriodicWorkRequestBuilder<TempCleanupWorker>(24, TimeUnit.HOURS)
                .setConstraints(Constraints.Builder().setRequiresStorageNotLow(true).build())
                .setBackoffCriteria(BackoffPolicy.EXPONENTIAL, 30, TimeUnit.SECONDS)
                .build()
            WorkManager.getInstance(context.applicationContext).enqueueUniquePeriodicWork(
                UNIQUE_PERIODIC, ExistingPeriodicWorkPolicy.KEEP, request,
            )
        }
    }
}
