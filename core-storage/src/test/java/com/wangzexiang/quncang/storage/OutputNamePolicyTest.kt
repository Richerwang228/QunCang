package com.wangzexiang.quncang.storage

import java.text.Normalizer
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class OutputNamePolicyTest {
    @Test fun displayUsesNfcWhileCollisionUsesNfkcAndCaseFolding() {
        val policy = OutputNamePolicy()
        val decomposed = "Cafe\u0301.jpg"
        val first = policy.choose(decomposed, "message-1")

        assertEquals(Normalizer.normalize(decomposed, Normalizer.Form.NFC), first.displayName)
        assertEquals(policy.collisionKey("CAFÉ.JPG"), first.collisionKey)
        val compatibility = policy.choose("Ａ.txt", "message-2", setOf(policy.collisionKey("A.txt")))
        assertTrue(compatibility.stableSuffixApplied)
    }

    @Test fun controlsBidiSeparatorsAndOverlongUnicodeAreSafe() {
        val policy = OutputNamePolicy(maxUtf8Bytes = 48)
        val output = policy.choose("secret\u202egpj.exe/" + "图".repeat(40) + ".jpg", "stable")

        assertFalse(output.displayName.contains('\u202e'))
        assertFalse(output.displayName.contains('/'))
        assertTrue(output.displayName.toByteArray().size <= 48)
        assertTrue(output.displayName.endsWith(".jpg"))
    }

    @Test fun collisionSuffixIsStableAndKeepsExtension() {
        val policy = OutputNamePolicy()
        val occupied = setOf(policy.collisionKey("photo.jpg"))
        val a = policy.choose("photo.jpg", "chat:1/message:2", occupied)
        val b = policy.choose("photo.jpg", "chat:1/message:2", occupied)

        assertEquals(a, b)
        assertTrue(a.displayName.matches(Regex("photo-[0-9a-f]{8}\\.jpg")))
    }

    @Test fun oversizedExtensionCannotEscapeTheFinalUtf8Limit() {
        val policy = OutputNamePolicy(maxUtf8Bytes = 48)
        val output = policy.choose("safe." + "界".repeat(16), "stable")

        assertTrue(output.displayName.toByteArray(Charsets.UTF_8).size <= 48)
        assertFalse(output.displayName.endsWith("界".repeat(16)))
    }

    @Test fun pathologicalInputsAreRejectedBeforeNormalizationOrProviderUse() {
        val policy = OutputNamePolicy()
        val oversizedName = "x".repeat(4_097)
        val oversizedIdentity = "i".repeat(4_097)

        assertTrue(runCatching { policy.choose(oversizedName, "stable") }.exceptionOrNull() is IllegalArgumentException)
        assertTrue(runCatching { policy.choose("safe.txt", oversizedIdentity) }.exceptionOrNull() is IllegalArgumentException)
        assertTrue(runCatching { policy.choose("broken\uD800.txt", "stable") }.exceptionOrNull() is IllegalArgumentException)
        assertTrue(runCatching { policy.choose("safe.txt", "broken\uDC00") }.exceptionOrNull() is IllegalArgumentException)
    }
}
