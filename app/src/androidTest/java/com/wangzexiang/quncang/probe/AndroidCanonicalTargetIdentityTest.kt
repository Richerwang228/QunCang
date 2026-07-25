package com.wangzexiang.quncang.probe

import android.content.Context
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class AndroidCanonicalTargetIdentityTest {
    @Test
    fun concurrentInstancesAndProcessStyleRecreationShareOneCommittedSecret() {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        context.getSharedPreferences("gate_c_identity_v1", Context.MODE_PRIVATE).edit().clear().commit()
        val start = CountDownLatch(1)
        val pool = Executors.newFixedThreadPool(8)
        try {
            val futures = List(32) {
                pool.submit<String> {
                    start.await()
                    AndroidCanonicalTargetIdentity(context).fromServerTarget(-100123, 456)
                }
            }
            start.countDown()
            val digests = futures.map { it.get() }
            assertEquals(1, digests.distinct().size)
            val digest = digests.first()

            // New instances model Activity/process recreation; target variants must remain
            // deterministic without allowing different server targets to collide.
            val recreated = AndroidCanonicalTargetIdentity(context)
            assertEquals(digest, recreated.fromServerTarget(-100123, 456))
            assertNotEquals(digest, recreated.fromServerTarget(-100123, 457))
            assertNotEquals(digest, recreated.fromServerTarget(-100124, 456))
        } finally {
            pool.shutdownNow()
        }
    }
}
