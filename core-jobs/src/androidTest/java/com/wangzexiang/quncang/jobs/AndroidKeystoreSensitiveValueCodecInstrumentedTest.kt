package com.wangzexiang.quncang.jobs

import androidx.test.ext.junit.runners.AndroidJUnit4
import com.wangzexiang.quncang.jobs.security.AndroidKeystoreSensitiveValueCodec
import com.wangzexiang.quncang.jobs.security.EncryptedValue
import com.wangzexiang.quncang.jobs.security.SensitiveFieldAad
import com.wangzexiang.quncang.jobs.security.SensitiveValueUnavailableException
import org.junit.After
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

@RunWith(AndroidJUnit4::class)
class AndroidKeystoreSensitiveValueCodecInstrumentedTest {
    private val codec = AndroidKeystoreSensitiveValueCodec(
        "telegram_archiver_test_${System.nanoTime()}",
    )
    @After fun removeKey() = codec.deleteKey()

    @Test fun randomizedRoundTripAndAuthenticationFailuresAreSafe() {
        val aad = SensitiveFieldAad.forRecord("job", "target-tree", "job")
        val plaintext = "content://secret".toByteArray()
        val first = codec.encrypt(plaintext, aad)
        val second = codec.encrypt(plaintext, aad)
        assertFalse(first == second)
        assertArrayEquals(plaintext, codec.decrypt(first, aad))

        val bytes = first.copyBytes().also { it[it.lastIndex] = (it.last().toInt() xor 1).toByte() }
        assertUnavailable { codec.decrypt(EncryptedValue.fromCiphertext(bytes), aad) }
        assertUnavailable {
            codec.decrypt(first, SensitiveFieldAad.forRecord("job", "target-tree", "other"))
        }
        codec.deleteKey()
        assertUnavailable { codec.decrypt(first, aad) }
    }

    @Test fun concurrentFirstUseDoesNotReplaceAnotherInstancesKey() {
        val alias = "telegram_archiver_concurrent_${System.nanoTime()}"
        val codecs = listOf(
            AndroidKeystoreSensitiveValueCodec(alias),
            AndroidKeystoreSensitiveValueCodec(alias),
        )
        val aad = SensitiveFieldAad.forRecord("job", "field", "record")
        val start = CountDownLatch(1)
        val pool = Executors.newFixedThreadPool(2)
        try {
            val futures = codecs.mapIndexed { index, candidate ->
                pool.submit<EncryptedValue> {
                    start.await()
                    candidate.encrypt(byteArrayOf(index.toByte()), aad)
                }
            }
            start.countDown()
            futures.forEachIndexed { index, future ->
                assertArrayEquals(
                    byteArrayOf(index.toByte()),
                    codecs.first().decrypt(future.get(10, TimeUnit.SECONDS), aad),
                )
            }
        } finally {
            pool.shutdownNow()
            codecs.first().deleteKey()
        }
    }

    @Test fun artifactFieldsAndGenerationsCannotSwapAuthenticatedCiphertext() {
        val requested = OutputArtifactJournal.artifactNameAad("account", "job", "artifact", 1, "requested_name")
        val actual = OutputArtifactJournal.artifactNameAad("account", "job", "artifact", 1, "actual_name")
        val nextGeneration = OutputArtifactJournal.artifactNameAad("account", "job", "artifact", 2, "requested_name")
        val otherAccount = OutputArtifactJournal.artifactNameAad("other-account", "job", "artifact", 1, "requested_name")
        val encrypted = codec.encrypt("private.jpg".toByteArray(), requested)

        assertUnavailable { codec.decrypt(encrypted, actual) }
        assertUnavailable { codec.decrypt(encrypted, nextGeneration) }
        assertUnavailable { codec.decrypt(encrypted, otherAccount) }
    }

    private fun assertUnavailable(block: () -> Unit) {
        assertTrue(runCatching(block).exceptionOrNull() is SensitiveValueUnavailableException)
    }
}
