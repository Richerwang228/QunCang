package com.wangzexiang.quncang.telegram.tdlib

import java.util.Collections
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class TdlibRuntimeInitializerTest {
    @Test
    fun disablesLoggingBeforeClientCreation() {
        val events = mutableListOf<String>()
        val initializer = TdlibRuntimeInitializer { events += "verbosity=0" }

        createAfterTdlibInitialization(initializer) {
            events += "client.create"
        }

        assertEquals(listOf("verbosity=0", "client.create"), events)
    }

    @Test
    fun initializationIsProcessSafeAndIdempotent() {
        val calls = AtomicInteger()
        val initializer = TdlibRuntimeInitializer { calls.incrementAndGet() }
        val pool = Executors.newFixedThreadPool(8)
        val ready = CountDownLatch(8)
        val start = CountDownLatch(1)
        val results = Collections.synchronizedList(mutableListOf<Int>())
        repeat(8) { index ->
            pool.execute {
                ready.countDown()
                start.await()
                results += createAfterTdlibInitialization(initializer) { index }
            }
        }

        assertTrue(ready.await(5, TimeUnit.SECONDS))
        start.countDown()
        pool.shutdown()
        assertTrue(pool.awaitTermination(5, TimeUnit.SECONDS))
        assertEquals(1, calls.get())
        assertEquals(8, results.size)
    }

    @Test
    fun failedInitializationIsRetriedAndNeverCreatesClient() {
        var attempts = 0
        var clientCreations = 0
        val initializer = TdlibRuntimeInitializer {
            attempts += 1
            if (attempts == 1) error("native initialization failed")
        }

        runCatching {
            createAfterTdlibInitialization(initializer) { clientCreations += 1 }
        }
        createAfterTdlibInitialization(initializer) { clientCreations += 1 }

        assertEquals(2, attempts)
        assertEquals(1, clientCreations)
    }
}
