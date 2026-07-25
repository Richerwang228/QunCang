package com.wangzexiang.quncang.ui.archive

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.wangzexiang.quncang.telegram.api.SenderRef
import com.wangzexiang.quncang.session.ConsumerOnboardingStore
import java.security.KeyStore
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import javax.crypto.KeyGenerator
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class EncryptedCheckpointStoreTest {
    @Test
    fun archiveAccountNamespaceIsStableAndBoundToTelegramIdentity() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val provider = com.wangzexiang.quncang.session.AccountLocalIdProvider(context)
        try {
            val first = provider.bindTelegramUser(123456789L)
            val same = provider.bindTelegramUser(123456789L)
            val other = provider.bindTelegramUser(987654321L)

            assertEquals(first, same)
            assertTrue(first != other)
            assertFalse(first.contains("123456789"))
            assertEquals(other, provider.currentOrNull())
        } finally {
            provider.clear()
        }
    }

    @Test
    fun keyOnlyAndCanaryOnlyStatesRequireExplicitRecovery() = runBlocking {
        val context = ApplicationProvider.getApplicationContext<Context>()
        suspend fun exercise(removeKey: Boolean) {
            val suffix = "${System.nanoTime()}_$removeKey"
            val prefsName = "checkpoint_incomplete_$suffix"
            val recoveryName = "checkpoint_recovery_$suffix"
            val alias = "checkpoint_incomplete_key_$suffix"
            val store = AndroidHistoricalSenderCheckpointStore(context, alias, prefsName, recoveryName)
            val checkpoint = HistoricalSenderCheckpoint(61, 62, 1, setOf(SenderRef.User(63)))
            try {
                assertTrue(store.write("account", checkpoint) is CheckpointResult.Success)
                if (removeKey) {
                    KeyStore.getInstance("AndroidKeyStore").apply { load(null) }.deleteEntry(alias)
                } else {
                    val prefs = context.getSharedPreferences(prefsName, Context.MODE_PRIVATE)
                    val canaryKey = prefs.all.keys.single { it.startsWith("__") }
                    prefs.edit().remove(canaryKey).commit()
                }
                assertEquals(
                    CheckpointCryptoState.NEEDS_USER_RECOVERY,
                    (store.cryptoState() as CheckpointResult.Success).value,
                )
                assertTrue(store.write("account", checkpoint) is CheckpointResult.Failure)
                assertTrue(store.recoverFromCryptoFailure() is CheckpointResult.Success)
                assertEquals(CheckpointCryptoState.READY, (store.cryptoState() as CheckpointResult.Success).value)
            } finally {
                store.clearAll()
                KeyStore.getInstance("AndroidKeyStore").apply { load(null) }.deleteEntry(alias)
            }
        }
        exercise(removeKey = false)
        exercise(removeKey = true)
    }

    @Test
    fun everyRecoveryCrashWindowLeavesDurableMarkerAndIsIdempotentlyRecoverable() = runBlocking {
        val context = ApplicationProvider.getApplicationContext<Context>()
        RecoveryStage.entries.forEach { crashStage ->
            val suffix = "${System.nanoTime()}_${crashStage.name}"
            val prefsName = "checkpoint_window_$suffix"
            val recoveryName = "checkpoint_window_recovery_$suffix"
            val alias = "checkpoint_window_key_$suffix"
            val initial = AndroidHistoricalSenderCheckpointStore(context, alias, prefsName, recoveryName)
            val checkpoint = HistoricalSenderCheckpoint(51, 52, 1, setOf(SenderRef.User(53)))
            try {
                assertTrue(initial.write("account", checkpoint) is CheckpointResult.Success)
                val crashing = AndroidHistoricalSenderCheckpointStore(
                    context, alias, prefsName, recoveryName,
                ) { stage -> if (stage == crashStage) error("simulated process death") }
                assertTrue(crashing.recoverFromCryptoFailure() is CheckpointResult.Failure)

                val recreated = AndroidHistoricalSenderCheckpointStore(context, alias, prefsName, recoveryName)
                assertEquals(
                    CheckpointCryptoState.NEEDS_USER_RECOVERY,
                    (recreated.cryptoState() as CheckpointResult.Success).value,
                )
                assertTrue(recreated.recoverFromCryptoFailure() is CheckpointResult.Success)
                assertEquals(CheckpointCryptoState.READY, (recreated.cryptoState() as CheckpointResult.Success).value)
                assertNull((recreated.read("account", checkpoint.chatId) as CheckpointResult.Success).value)
            } finally {
                initial.clearAll()
                KeyStore.getInstance("AndroidKeyStore").apply { load(null) }.deleteEntry(alias)
            }
        }
    }

    @Test
    fun preferencesContainOnlyAuthenticatedCiphertextAndAreAccountNamespaced() = runBlocking {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val suffix = System.nanoTime().toString()
        val prefsName = "checkpoint_test_$suffix"
        val alias = "checkpoint_test_key_$suffix"
        val store = AndroidHistoricalSenderCheckpointStore(context, alias, prefsName)
        val checkpoint = HistoricalSenderCheckpoint(
            chatId = -100123456789,
            cursor = 998877665544,
            rawMessageCount = 42,
            senders = setOf(SenderRef.User(123456789), SenderRef.Chat(-100987654321)),
        )
        try {
            assertTrue(store.write("account-alpha-secret", checkpoint) is CheckpointResult.Success)
            val raw = context.getSharedPreferences(prefsName, Context.MODE_PRIVATE).all.toString()
            listOf("account-alpha-secret", "100123456789", "998877665544", "123456789", "100987654321")
                .forEach { assertFalse(raw.contains(it)) }

            val restored = store.read("account-alpha-secret", checkpoint.chatId)
            assertTrue(restored is CheckpointResult.Success)
            assertEquals(checkpoint.cursor, (restored as CheckpointResult.Success).value?.cursor)
            val otherAccount = store.read("account-beta", checkpoint.chatId)
            assertTrue(otherAccount is CheckpointResult.Success)
            assertNull((otherAccount as CheckpointResult.Success).value)

            val preferences = context.getSharedPreferences(prefsName, Context.MODE_PRIVATE)
            val entry = preferences.all.entries.single { !it.key.startsWith("__") }
            preferences.edit().putString(entry.key, (entry.value as String).dropLast(2) + "AA").commit()
            assertTrue(store.read("account-alpha-secret", checkpoint.chatId) is CheckpointResult.Failure)

            assertTrue(store.write("account-beta", checkpoint) is CheckpointResult.Success)
            assertTrue(store.clearAccount("account-alpha-secret") is CheckpointResult.Success)
            assertNull((store.read("account-alpha-secret", checkpoint.chatId) as CheckpointResult.Success).value)
            assertEquals(
                checkpoint.cursor,
                (store.read("account-beta", checkpoint.chatId) as CheckpointResult.Success).value?.cursor,
            )
        } finally {
            store.clearAll()
            context.getSharedPreferences(prefsName, Context.MODE_PRIVATE).edit().clear().commit()
            KeyStore.getInstance("AndroidKeyStore").apply { load(null) }.deleteEntry(alias)
        }
    }

    @Test
    fun crossInstanceFirstUseAndKeyLossFailClosed() = runBlocking {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val suffix = System.nanoTime().toString()
        val prefs = "checkpoint_cross_$suffix"
        val alias = "checkpoint_cross_key_$suffix"
        val first = AndroidHistoricalSenderCheckpointStore(context, alias, prefs)
        val second = AndroidHistoricalSenderCheckpointStore(context, alias, prefs)
        val checkpoint = HistoricalSenderCheckpoint(91, 81, 1, setOf(SenderRef.User(71)))
        try {
            assertTrue(first.write("account", checkpoint) is CheckpointResult.Success)
            assertEquals(
                checkpoint.cursor,
                ((second.read("account", 91) as CheckpointResult.Success).value)?.cursor,
            )
            KeyStore.getInstance("AndroidKeyStore").apply { load(null) }.deleteEntry(alias)
            assertTrue(first.read("account", 91) is CheckpointResult.Failure)
            assertTrue(second.write("account", checkpoint.copy(cursor = 82)) is CheckpointResult.Failure)
            assertFalse(KeyStore.getInstance("AndroidKeyStore").apply { load(null) }.containsAlias(alias))
            KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, "AndroidKeyStore").run {
                init(
                    KeyGenParameterSpec.Builder(
                        alias,
                        KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT,
                    ).setBlockModes(KeyProperties.BLOCK_MODE_GCM)
                        .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
                        .setKeySize(256)
                        .build(),
                )
                generateKey()
            }
            assertTrue(first.read("account", 91) is CheckpointResult.Failure)
        } finally {
            first.clearAll()
            context.getSharedPreferences(prefs, Context.MODE_PRIVATE).edit().clear().commit()
            KeyStore.getInstance("AndroidKeyStore").apply { load(null) }.deleteEntry(alias)
        }
    }

    @Test
    fun crossInstanceClearAndWriteAreSerializedWithKeyDeletion() = runBlocking {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val suffix = System.nanoTime().toString()
        val prefs = "checkpoint_race_$suffix"
        val alias = "checkpoint_race_key_$suffix"
        val first = AndroidHistoricalSenderCheckpointStore(context, alias, prefs)
        val second = AndroidHistoricalSenderCheckpointStore(context, alias, prefs)
        val checkpoint = HistoricalSenderCheckpoint(19, 18, 1, setOf(SenderRef.User(17)))
        try {
            assertTrue(first.write("account", checkpoint) is CheckpointResult.Success)
            coroutineScope {
                listOf(
                    async { first.clearAll() },
                    async { second.write("account", checkpoint) },
                ).awaitAll().forEach { assertTrue(it is CheckpointResult.Success) }
            }
            assertTrue(first.read("account", 19) is CheckpointResult.Success)
        } finally {
            first.clearAll()
            context.getSharedPreferences(prefs, Context.MODE_PRIVATE).edit().clear().commit()
            KeyStore.getInstance("AndroidKeyStore").apply { load(null) }.deleteEntry(alias)
        }
    }

    @Test
    fun pendingCleanupIsRecoveredFromDurableMarkerBeforeNextSession() = runBlocking {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val coordinator = ArchiveAccountCoordinator.get(context)
        val account = coordinator.accountIdProvider.bindTelegramUser(123456789L)
        val checkpoint = HistoricalSenderCheckpoint(29, 28, 1, setOf(SenderRef.User(27)))
        val pending = context.getSharedPreferences(ArchiveAccountCoordinator.PENDING_PREFERENCES, Context.MODE_PRIVATE)
        val legacy = context.getSharedPreferences(ArchiveAccountCoordinator.LEGACY_PREFERENCES, Context.MODE_PRIVATE)
        try {
            assertTrue(coordinator.checkpointStore.write(account, checkpoint) is CheckpointResult.Success)
            legacy.edit().putString("legacy", "sensitive").commit()
            pending.edit().putString(ArchiveAccountCoordinator.KEY_PENDING_ACCOUNT, account).commit()

            assertEquals(PendingAccountRecovery.COMPLETED, coordinator.recoverPendingCleanup())
            assertFalse(coordinator.hasPendingCleanup())
            assertTrue(legacy.all.isEmpty())
            val restored = coordinator.checkpointStore.read(account, checkpoint.chatId)
            assertNull((restored as CheckpointResult.Success).value)
        } finally {
            pending.edit().clear().commit()
            legacy.edit().clear().commit()
            coordinator.checkpointStore.clearAccount(account)
            coordinator.accountIdProvider.clear()
        }
    }

    @Test
    fun logoutCrashPhasesRequireRemoteAuthorityThenFinishLocalCleanup() = runBlocking {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val coordinator = ArchiveAccountCoordinator.get(context)
        val account = coordinator.accountIdProvider.bindTelegramUser(987654321L)
        val pending = context.getSharedPreferences(
            ArchiveAccountCoordinator.PENDING_PREFERENCES, Context.MODE_PRIVATE,
        )
        val onboarding = ConsumerOnboardingStore(context)
        try {
            assertTrue(onboarding.confirmAccount(account))
            for (phase in listOf(AccountOperationPhase.PREPARING, AccountOperationPhase.JOBS_STOPPED)) {
                pending.edit()
                    .putString(ArchiveAccountCoordinator.KEY_PENDING_ACCOUNT, account)
                    .putString(ArchiveAccountCoordinator.KEY_OPERATION, AccountOperationType.LOGOUT.name)
                    .putString(ArchiveAccountCoordinator.KEY_PHASE, phase.name)
                    .commit()
                assertEquals(PendingAccountRecovery.REMOTE_REQUIRED, coordinator.recoverPendingCleanup())
                assertTrue(coordinator.hasPendingCleanup())
            }

            pending.edit().putString(
                ArchiveAccountCoordinator.KEY_PHASE, AccountOperationPhase.REMOTE_CLOSED.name,
            ).commit()
            assertEquals(PendingAccountRecovery.COMPLETED, coordinator.recoverPendingCleanup())
            assertFalse(coordinator.hasPendingCleanup())
            assertFalse(onboarding.accountConfirmed(account))
        } finally {
            pending.edit().clear().commit()
            coordinator.accountIdProvider.clear()
        }
    }
}
