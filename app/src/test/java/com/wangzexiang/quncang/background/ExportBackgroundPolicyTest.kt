package com.wangzexiang.quncang.background

import com.wangzexiang.quncang.jobs.db.entity.ExportJobEntity
import com.wangzexiang.quncang.jobs.model.NetworkPolicy
import com.wangzexiang.quncang.jobs.model.JobState
import com.wangzexiang.quncang.jobs.model.JobPurpose
import com.wangzexiang.quncang.jobs.model.ResourcePauseReason
import com.wangzexiang.quncang.jobs.model.RequestedAction
import com.wangzexiang.quncang.jobs.security.EncryptedValue
import kotlinx.coroutines.async
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.ExperimentalCoroutinesApi
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.assertFalse
import java.util.concurrent.atomic.AtomicInteger
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class ExportBackgroundPolicyTest {
    @Test fun automaticRecoverySchedulesOnlyKnownExportPurposes() {
        assertTrue(AutomaticExportRecoveryPolicy.canSchedule(JobPurpose.ARCHIVE))
        assertTrue(AutomaticExportRecoveryPolicy.canSchedule(JobPurpose.QUICK_SAVE))
        assertFalse(AutomaticExportRecoveryPolicy.canSchedule(JobPurpose.UNKNOWN))
    }

    @Test fun automaticRecoveryOnlyResumesInterruptedRuntimeExportStates() {
        val runtimeStates = setOf(
            JobState.DOWNLOADING, JobState.VERIFYING, JobState.WRITING_OUTPUT,
            JobState.ZIPPING, JobState.VERIFYING_ZIP,
        )
        JobState.entries.forEach { resumeFrom ->
            assertEquals(
                resumeFrom in runtimeStates,
                AutomaticExportRecoveryPolicy.canResumeInterrupted(JobState.INTERRUPTED, resumeFrom),
            )
        }
        assertFalse(AutomaticExportRecoveryPolicy.canResumeInterrupted(JobState.READY, JobState.DOWNLOADING))
        assertFalse(AutomaticExportRecoveryPolicy.canResumeInterrupted(JobState.INTERRUPTED, null))
    }

    @Test fun retryBackoffIsExactlyFiveThirtyAndOneHundredTwentySeconds() {
        val policy = ExportRetryPolicy()
        assertEquals(listOf(5_000L, 30_000L, 120_000L), (1..3).map(policy::delayMillis))
        assertEquals(3, ExportRetryPolicy.MAX_RETRIES)
        assertEquals(listOf(true, true, true, false), (1..4).map(policy::permits))
        assertTrue(runCatching { policy.delayMillis(0) }.isFailure)
        assertTrue(runCatching { policy.delayMillis(4) }.isFailure)
    }

    @Test fun forceStopLeaseWakeIsFirstStrictlyRecoverableMillisecond() {
        assertEquals(21L, LeaseRecoveryTiming.delayUntilRecoverable(now = 80, leaseUntilEpochMillis = 100))
        assertEquals(1L, LeaseRecoveryTiming.delayUntilRecoverable(now = 100, leaseUntilEpochMillis = 100))
        assertEquals(0L, LeaseRecoveryTiming.delayUntilRecoverable(now = 101, leaseUntilEpochMillis = 100))
    }

    @Test fun uidtExecutionRegistryAndCompletionAreIsolatedPerJobKey() {
        val registry = IsolatedExecutionRegistry<String, String>()
        assertTrue(registry.register("job-a", "execution-a"))
        assertTrue(registry.register("job-b", "execution-b"))
        assertFalse(registry.register("job-a", "replacement"))
        assertTrue(registry.remove("job-a", "execution-a"))
        assertEquals("execution-b", registry.get("job-b"))

        val completions = AtomicInteger(0)
        val first = JobCompletionGate()
        assertTrue(first.reportCompletionOnce { completions.incrementAndGet() })
        assertFalse(first.reportCompletionOnce { completions.incrementAndGet() })
        val stopped = JobCompletionGate().apply { markStoppedByPlatform() }
        assertFalse(stopped.reportCompletionOnce { completions.incrementAndGet() })
        assertEquals(1, completions.get())
    }

    @Test fun notificationFailureCannotSkipRecoveryOrUidtCompletion() {
        val stages = mutableListOf<String>()

        runNonSkippingCompletionStages(
            notification = {
                stages += "notification"
                throw IllegalStateException("OEM rejected notification")
            },
            enqueueRecovery = { stages += "recovery" },
            alwaysComplete = { stages += "jobFinished" },
        )

        assertEquals(listOf("notification", "recovery", "jobFinished"), stages)
    }

    @Test fun recoverySchedulingFailureStillCannotSkipUidtCompletion() {
        val stages = mutableListOf<String>()

        runNonSkippingCompletionStages(
            notification = { stages += "notification" },
            enqueueRecovery = {
                stages += "recovery"
                throw IllegalStateException("scheduler unavailable")
            },
            alwaysComplete = { stages += "jobFinished" },
        )

        assertEquals(listOf("notification", "recovery", "jobFinished"), stages)
    }

    @Test fun notificationActionsUseFullStableIdentityNotLowHashBits() {
        // These two identifiers have the same complete String.hashCode(), not only the low 16 bits.
        assertEquals("Aa".hashCode(), "BB".hashCode())
        assertTrue(ExportNotification.notificationId("Aa") != ExportNotification.notificationId("BB"))
        val first = ExportNotification.actionIdentity("account", "Aa", 7, ExportNotification.ACTION_CANCEL)
        val second = ExportNotification.actionIdentity("account", "BB", 7, ExportNotification.ACTION_CANCEL)
        assertTrue(first != second)
        assertEquals(first, ExportNotification.actionIdentity("account", "Aa", 7, ExportNotification.ACTION_CANCEL))
    }

    @Test fun resourcePolicyHonorsStorageThermalNetworkAndChargingOrder() {
        val job = job()
        assertEquals(ResourcePauseReason.STORAGE, ExportResourcePolicy.blockingReason(job, healthy().copy(storageReady = false)))
        assertEquals(ResourcePauseReason.THERMAL, ExportResourcePolicy.blockingReason(job, healthy().copy(thermalSevere = true)))
        assertEquals(ResourcePauseReason.NETWORK_POLICY, ExportResourcePolicy.blockingReason(job, healthy().copy(unmetered = false)))
        assertEquals(ResourcePauseReason.CHARGING_REQUIRED, ExportResourcePolicy.blockingReason(job, healthy().copy(charging = false)))
        assertNull(ExportResourcePolicy.blockingReason(job, healthy()))
    }

    @Test fun conditionRecoveryRequiresExactAccountGenerationAndRecoverablePause() {
        val paused = job().copy(
            state = JobState.PAUSED_RESOURCE,
            resumeFromState = JobState.DOWNLOADING,
            resourcePauseReason = ResourcePauseReason.CHARGING_REQUIRED,
            executionGeneration = 4,
        )
        assertEquals(
            ConditionRecoveryDecision.RESUME,
            ConditionRecoveryPolicy.decide(paused, "account", "job", 4),
        )
        assertEquals(
            ConditionRecoveryDecision.NO_OP,
            ConditionRecoveryPolicy.decide(paused, "other", "job", 4),
        )
        assertEquals(
            ConditionRecoveryDecision.NO_OP,
            ConditionRecoveryPolicy.decide(paused, "account", "job", 3),
        )
        assertEquals(
            ConditionRecoveryDecision.NO_OP,
            ConditionRecoveryPolicy.decide(
                paused.copy(state = JobState.CANCELLED), "account", "job", 4,
            ),
        )
        assertEquals(
            ConditionRecoveryDecision.NO_OP,
            ConditionRecoveryPolicy.decide(
                paused.copy(state = JobState.READY, requestedAction = RequestedAction.CANCEL),
                "account", "job", 4,
            ),
        )
        assertEquals(
            ConditionRecoveryDecision.NO_OP,
            ConditionRecoveryPolicy.decide(
                paused.copy(resourcePauseReason = ResourcePauseReason.THERMAL), "account", "job", 4,
            ),
        )
        assertEquals(
            ConditionRecoveryDecision.SCHEDULE,
            ConditionRecoveryPolicy.decide(paused.copy(state = JobState.READY), "account", "job", 4),
        )
    }

    @Test fun conditionRecoveryRequirementsMirrorPersistedJobPolicy() {
        assertEquals(
            ConditionRecoveryRequirements(NetworkPolicy.UNMETERED, requiresCharging = true),
            ConditionRecoveryPolicy.requirements(job()),
        )
        assertEquals(
            ConditionRecoveryRequirements(NetworkPolicy.ANY, requiresCharging = false),
            ConditionRecoveryPolicy.requirements(
                job().copy(networkPolicy = NetworkPolicy.ANY, requiresCharging = false),
            ),
        )
    }

    @Test fun floodWaitExtendsAccountDeadlineWithoutBlockingOtherAccount() = runTest {
        val registry = AccountFloodWaitRegistry()
        registry.extend("a", 100)
        registry.extend("a", 50)
        assertEquals(100L, registry.retryAt("a"))
        assertNull(registry.retryAt("b"))
        var now = 0L
        val waiting = async { registry.awaitPermit("a") { now } }
        advanceTimeBy(99)
        assertTrue(waiting.isActive)
        now = 100
        advanceTimeBy(100)
        waiting.await()
    }

    private fun healthy() = ResourceSnapshot(true, true, true, false, true)
    private fun job() = ExportJobEntity(
        jobId = "job", accountLocalId = "account", chatId = 1, includedTypeFlags = 1,
        encryptedTargetTreeUri = EncryptedValue.fromCiphertext(byteArrayOf(1)),
        networkPolicy = NetworkPolicy.UNMETERED, requiresCharging = true,
        createdAtEpochMillis = 1, updatedAtEpochMillis = 1,
    )
}
