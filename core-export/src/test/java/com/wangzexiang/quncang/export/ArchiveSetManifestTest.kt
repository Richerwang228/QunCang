package com.wangzexiang.quncang.export

import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Test

class ArchiveSetManifestTest {
    @Test fun deterministicRoundTripAndStrictUnknownKeyRejection() {
        val value = ArchiveSetManifest("a".repeat(64), listOf(
            ArchiveSetVolume(1, 2, "part-001-of-002.zip", 10, "b".repeat(64), "c".repeat(64)),
            ArchiveSetVolume(2, 2, "part-002-of-002.zip", 20, "d".repeat(64), "e".repeat(64)),
        ))
        val output = ByteArrayOutputStream()
        ArchiveSetManifestCodec.write(value, output)
        assertEquals(value, ArchiveSetManifestCodec.read(ByteArrayInputStream(output.toByteArray()), output.size().toLong()))
        val changed = output.toString(Charsets.UTF_8).replaceFirst("{", "{\"extra\":1,")
        assertThrows(IllegalArgumentException::class.java) {
            ArchiveSetManifestCodec.read(ByteArrayInputStream(changed.toByteArray()), changed.toByteArray().size.toLong())
        }
    }

    @Test fun emptySetIsLegalAndNeverInventsAnEmptyZip() {
        val value = ArchiveSetManifest("f".repeat(64), emptyList())
        val output = ByteArrayOutputStream()
        ArchiveSetManifestCodec.write(value, output)
        assertEquals(value, ArchiveSetManifestCodec.read(ByteArrayInputStream(output.toByteArray()), output.size().toLong()))
    }
}
