package com.wangzexiang.quncang.export

import java.io.FilterOutputStream
import java.io.OutputStream
import java.security.MessageDigest

class DigestSink(
    private val entryName: String,
    output: OutputStream,
) : FilterOutputStream(output) {
    private val digest = MessageDigest.getInstance("SHA-256")
    private var byteCount = 0L
    private var finished = false

    init { ZipEntryName.validate(entryName) }

    override fun write(value: Int) {
        check(!finished)
        out.write(value)
        digest.update(value.toByte())
        byteCount++
    }

    override fun write(buffer: ByteArray, offset: Int, length: Int) {
        check(!finished)
        out.write(buffer, offset, length)
        digest.update(buffer, offset, length)
        byteCount += length
    }

    fun finish(): ArtifactReceipt {
        check(!finished)
        flush()
        finished = true
        return ArtifactReceipt(entryName, byteCount, digest.digest().joinToString("") { "%02x".format(it) })
    }
}
