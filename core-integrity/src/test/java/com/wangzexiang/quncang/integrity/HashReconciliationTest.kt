package com.wangzexiang.quncang.integrity

import java.io.ByteArrayInputStream
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class HashReconciliationTest {
    private val verifier = HashVerifier()

    @Test fun reopenedIdenticalCopyReconciles() {
        val payload = "verified-copy".toByteArray()
        val source = verifier.source({ ByteArrayInputStream(payload) }, payload.size.toLong())
        val copy = verifier.reopenedTarget { ByteArrayInputStream(payload) }

        assertTrue(CopyReconciler.reconcile(source, copy).isVerifiedCopy)
    }

    @Test fun aHashMismatchIsTypedAndContainsNoSourceDetails() {
        val source = verifier.source({ ByteArrayInputStream("source".toByteArray()) }, 6)
        val copy = verifier.reopenedTarget { ByteArrayInputStream("target".toByteArray()) }
        val result = CopyReconciler.reconcile(source, copy)

        assertFalse(result.isVerifiedCopy)
        assertEquals(CopyReconciliationFailure.COPY_HASH_MISMATCH, result.failure)
        assertFalse(result.toString().contains("source"))
        assertFalse(result.toString().contains("target"))
    }

    @Test fun unknownOrWrongDeclaredLengthCannotPublish() {
        val payload = byteArrayOf(1, 2, 3)
        val copy = verifier.reopenedTarget { ByteArrayInputStream(payload) }
        assertEquals(
            CopyReconciliationFailure.SOURCE_LENGTH_UNCONFIRMED,
            CopyReconciler.reconcile(verifier.source({ ByteArrayInputStream(payload) }), copy).failure,
        )
        assertEquals(
            CopyReconciliationFailure.SOURCE_LENGTH_MISMATCH,
            CopyReconciler.reconcile(verifier.source({ ByteArrayInputStream(payload) }, 4), copy).failure,
        )
    }
}
