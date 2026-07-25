package com.wangzexiang.quncang.export

import java.io.BufferedWriter
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.channels.SeekableByteChannel
import java.util.Base64

internal data class BoundedZipLayout(
    val entryCount: Long,
    val centralOffset: Long,
    val centralSize: Long,
    val centralIndex: File,
)

internal data class BoundedZipEntry(
    val name: String,
    val flags: Int,
    val method: Int,
    val crc32: Long,
    val compressedBytes: Long,
    val uncompressedBytes: Long,
    val localHeaderOffset: Long,
) {
    fun indexLine(): String = listOf(
        Base64.getUrlEncoder().withoutPadding().encodeToString(name.toByteArray(Charsets.UTF_8)),
        flags, method, crc32, compressedBytes, uncompressedBytes, localHeaderOffset,
    ).joinToString("\t")

    companion object {
        fun decode(line: String): BoundedZipEntry {
            val fields = line.split('\t')
            require(fields.size == 7)
            return BoundedZipEntry(
                Base64.getUrlDecoder().decode(fields[0]).toString(Charsets.UTF_8),
                fields[1].toInt(), fields[2].toInt(), fields[3].toLong(), fields[4].toLong(),
                fields[5].toLong(), fields[6].toLong(),
            )
        }
    }
}

/** Strict, fixed-memory parser for the writer's single-disk ZIP/Zip64 structural contract. */
internal class BoundedZipCentralDirectory(
    private val limits: ZipResourceLimits,
) {
    fun parse(channel: SeekableByteChannel, archiveSize: Long, scratch: File): BoundedZipLayout {
        val end = parseEnd(channel, archiveSize)
        require(end.centralOffset >= 0 && end.centralSize >= 0)
        require(Math.addExact(end.centralOffset, end.centralSize) == end.centralEnd) {
            "Central directory size or offset is inconsistent: offset=${end.centralOffset}, " +
                "size=${end.centralSize}, end=${end.centralEnd}"
        }
        require(end.centralEnd <= archiveSize)
        val index = secureCentralTemp(scratch, "central-", ".idx")
        try {
            BufferedWriter(index.writer()).use { output ->
                channel.position(end.centralOffset)
                var count = 0L
                var consumed = 0L
                var previousOffset = -1L
                while (consumed < end.centralSize) {
                    val fixed = read(channel, CEN_FIXED_BYTES)
                    consumed = Math.addExact(consumed, CEN_FIXED_BYTES.toLong())
                    require(fixed.int == CEN_SIGNATURE) { "Invalid central-directory entry" }
                    fixed.short; fixed.short
                    val flags = fixed.ushort()
                    val method = fixed.ushort()
                    fixed.short; fixed.short
                    val crc = fixed.uint()
                    val compressed32 = fixed.uint()
                    val uncompressed32 = fixed.uint()
                    val nameLength = fixed.ushort()
                    val extraLength = fixed.ushort()
                    val commentLength = fixed.ushort()
                    val diskStart32 = fixed.ushort().toLong()
                    fixed.short; fixed.int
                    val localOffset32 = fixed.uint()
                    require(nameLength in 1..MAX_NAME_BYTES && extraLength <= MAX_EXTRA_BYTES && commentLength <= MAX_COMMENT_BYTES)
                    val nameBytes = readBytes(channel, nameLength)
                    val extra = readBytes(channel, extraLength)
                    skip(channel, commentLength)
                    consumed = Math.addExact(consumed, (nameLength + extraLength + commentLength).toLong())
                    require(consumed <= end.centralSize) { "Central directory entry exceeds its declared region" }
                    require(flags == WRITER_FLAGS) { "Unsupported ZIP general-purpose flags" }
                    require(method == DEFLATED_METHOD)
                    val zip64 = parseZip64Extra(extra, uncompressed32, compressed32, localOffset32, diskStart32)
                    require(zip64.diskStart == 0L) { "Multi-disk ZIP is unsupported" }
                    val name = Charsets.UTF_8.newDecoder().decode(ByteBuffer.wrap(nameBytes)).toString()
                    ZipEntryName.validate(name)
                    val entry = BoundedZipEntry(
                        name, flags, method, crc, zip64.compressed, zip64.uncompressed, zip64.localOffset,
                    )
                    require(entry.compressedBytes in 0..limits.maximumArchiveBytes)
                    require(entry.uncompressedBytes in 0..limits.maximumEntryBytes)
                    require(entry.localHeaderOffset > previousOffset && entry.localHeaderOffset < end.centralOffset) {
                        "Local-header offsets are duplicated, unordered or outside the data region"
                    }
                    if (count == 0L) require(entry.localHeaderOffset == 0L) { "ZIP has prepended or hidden data" }
                    previousOffset = entry.localHeaderOffset
                    output.write(entry.indexLine()); output.newLine()
                    count = Math.addExact(count, 1)
                    require(count <= limits.maximumEntries)
                }
                require(consumed == end.centralSize && count == end.entryCount)
            }
            validateLocalHeaders(channel, index, end.centralOffset)
            return BoundedZipLayout(end.entryCount, end.centralOffset, end.centralSize, index)
        } catch (error: Throwable) {
            index.delete()
            throw error
        }
    }

    private fun validateLocalHeaders(channel: SeekableByteChannel, index: File, centralOffset: Long) {
        index.bufferedReader().use { reader ->
            var current = reader.readLine()?.let(BoundedZipEntry::decode)
            while (current != null) {
                val next = reader.readLine()?.let(BoundedZipEntry::decode)
                val boundary = next?.localHeaderOffset ?: centralOffset
                validateLocalHeader(channel, current, boundary)
                current = next
            }
        }
    }

    private fun validateLocalHeader(channel: SeekableByteChannel, expected: BoundedZipEntry, nextBoundary: Long) {
        channel.position(expected.localHeaderOffset)
        val fixed = read(channel, LOCAL_FIXED_BYTES)
        require(fixed.int == LOCAL_SIGNATURE)
        fixed.short
        val flags = fixed.ushort()
        val method = fixed.ushort()
        fixed.short; fixed.short
        val localCrc = fixed.uint()
        val localCompressed = fixed.uint()
        val localUncompressed = fixed.uint()
        val nameLength = fixed.ushort()
        val extraLength = fixed.ushort()
        require(nameLength in 1..MAX_NAME_BYTES && extraLength <= MAX_EXTRA_BYTES)
        val name = Charsets.UTF_8.newDecoder().decode(ByteBuffer.wrap(readBytes(channel, nameLength))).toString()
        val extra = readBytes(channel, extraLength)
        require(name == expected.name && flags == expected.flags && method == expected.method)
        // Zip64Writer always writes unknown DEFLATED sizes to a non-seekable stream. Its local
        // header therefore contains exact Zip64 sentinels and a single 0/0 Zip64 placeholder;
        // the signed 64-bit descriptor below is the authoritative local size/CRC evidence.
        require(flags == WRITER_FLAGS)
        require(localCrc == 0L && localCompressed == UINT_MAX && localUncompressed == UINT_MAX)
        requireLocalZip64Placeholder(extra)
        val dataStart = Math.addExact(expected.localHeaderOffset, (LOCAL_FIXED_BYTES + nameLength + extraLength).toLong())
        val dataEnd = Math.addExact(dataStart, expected.compressedBytes)
        require(dataEnd >= dataStart && Math.addExact(dataEnd, ZIP64_DESCRIPTOR_BYTES.toLong()) == nextBoundary) {
            "ZIP entry descriptor is missing, overlaps another structure, or leaves hidden data"
        }
        channel.position(dataEnd)
        val descriptor = read(channel, ZIP64_DESCRIPTOR_BYTES)
        require(descriptor.int == DATA_DESCRIPTOR_SIGNATURE) { "ZIP data descriptor signature is missing" }
        require(descriptor.uint() == expected.crc32) { "ZIP data descriptor CRC differs from central directory" }
        require(descriptor.long == expected.compressedBytes) { "ZIP data descriptor compressed size differs" }
        require(descriptor.long == expected.uncompressedBytes) { "ZIP data descriptor uncompressed size differs" }
    }

    private fun requireLocalZip64Placeholder(bytes: ByteArray) {
        require(bytes.size == 20) { "Writer local header must contain only its Zip64 placeholder" }
        require(littleShort(bytes, 0) == ZIP64_EXTRA_ID && littleShort(bytes, 2) == 16)
        val value = ByteBuffer.wrap(bytes, 4, 16).slice().order(ByteOrder.LITTLE_ENDIAN)
        require(value.long == 0L && value.long == 0L) { "Writer local Zip64 placeholder was modified" }
    }

    private fun parseEnd(channel: SeekableByteChannel, archiveSize: Long): EndRecord {
        val tailSize = minOf(archiveSize, (EOCD_MIN_BYTES + MAX_COMMENT_BYTES).toLong()).toInt()
        require(tailSize >= EOCD_MIN_BYTES)
        val tailStart = archiveSize - tailSize
        val bytes = readAt(channel, tailStart, tailSize).array()
        val offset = (bytes.size - EOCD_MIN_BYTES downTo 0).firstOrNull {
            littleInt(bytes, it) == EOCD_SIGNATURE && it + EOCD_MIN_BYTES + littleShort(bytes, it + 20) == bytes.size
        } ?: throw IllegalArgumentException("ZIP has no exact terminal EOCD")
        val eocd = ByteBuffer.wrap(bytes, offset, EOCD_MIN_BYTES).slice().order(ByteOrder.LITTLE_ENDIAN)
        eocd.int
        val disk = eocd.ushort(); val centralDisk = eocd.ushort()
        val entriesDisk = eocd.ushort(); val entries = eocd.ushort()
        val centralSize32 = eocd.uint(); val centralOffset32 = eocd.uint(); eocd.ushort()
        require(disk == 0 && centralDisk == 0 && entriesDisk == entries) { "Multi-disk ZIP is unsupported" }
        val eocdOffset = tailStart + offset
        val requiresZip64 = entries == USHORT_MAX || centralSize32 == UINT_MAX || centralOffset32 == UINT_MAX
        val locatorOffset = eocdOffset - ZIP64_LOCATOR_BYTES
        val hasZip64Locator = locatorOffset >= 0 && readAt(channel, locatorOffset, 4).int == ZIP64_LOCATOR_SIGNATURE
        if (!requiresZip64 && !hasZip64Locator) {
            return EndRecord(entries.toLong(), centralOffset32, centralSize32, eocdOffset)
        }
        require(hasZip64Locator) { "ZIP64 locator is missing" }
        val locator = readAt(channel, locatorOffset, ZIP64_LOCATOR_BYTES)
        require(locator.int == ZIP64_LOCATOR_SIGNATURE)
        require(locator.int == 0)
        val zip64Offset = locator.long
        require(locator.int == 1)
        val header = readAt(channel, zip64Offset, ZIP64_EOCD_MIN_BYTES)
        require(header.int == ZIP64_EOCD_SIGNATURE)
        val recordPayload = header.long
        require(recordPayload >= 44 && Math.addExact(zip64Offset, Math.addExact(12, recordPayload)) == locatorOffset)
        header.short; header.short
        require(header.int == 0 && header.int == 0)
        val entriesOnDisk = header.long
        val totalEntries = header.long
        val centralSize = header.long
        val centralOffset = header.long
        require(entriesOnDisk == totalEntries && totalEntries >= 0 && centralSize >= 0 && centralOffset >= 0)
        require(entries == USHORT_MAX || entries.toLong() == totalEntries)
        require(entriesDisk == USHORT_MAX || entriesDisk.toLong() == entriesOnDisk)
        require(centralSize32 == UINT_MAX || centralSize32 == centralSize)
        require(centralOffset32 == UINT_MAX || centralOffset32 == centralOffset)
        return EndRecord(totalEntries, centralOffset, centralSize, zip64Offset)
    }

    private fun parseZip64Extra(
        bytes: ByteArray,
        uncompressed32: Long,
        compressed32: Long,
        offset32: Long,
        disk32: Long,
    ): Zip64Values {
        var cursor = 0
        var u: Long? = null; var c: Long? = null; var o: Long? = null; var d: Long? = null
        while (cursor < bytes.size) {
            require(cursor + 4 <= bytes.size)
            val id = littleShort(bytes, cursor); val length = littleShort(bytes, cursor + 2); cursor += 4
            require(cursor + length <= bytes.size)
            if (id == ZIP64_EXTRA_ID) {
                val value = ByteBuffer.wrap(bytes, cursor, length).slice().order(ByteOrder.LITTLE_ENDIAN)
                if (uncompressed32 == UINT_MAX) u = value.long
                if (compressed32 == UINT_MAX) c = value.long
                if (offset32 == UINT_MAX) o = value.long
                if (disk32 == USHORT_MAX.toLong()) d = value.uint()
            }
            cursor += length
        }
        if (uncompressed32 == UINT_MAX) requireNotNull(u) { "ZIP64 uncompressed size is missing" }
        if (compressed32 == UINT_MAX) requireNotNull(c) { "ZIP64 compressed size is missing" }
        if (offset32 == UINT_MAX) requireNotNull(o) { "ZIP64 local-header offset is missing" }
        if (disk32 == USHORT_MAX.toLong()) requireNotNull(d) { "ZIP64 disk number is missing" }
        return Zip64Values(
            u ?: uncompressed32, c ?: compressed32, o ?: offset32, d ?: disk32,
        ).also { require(it.uncompressed >= 0 && it.compressed >= 0 && it.localOffset >= 0) }
    }

    private fun readAt(channel: SeekableByteChannel, offset: Long, length: Int): ByteBuffer {
        require(offset >= 0 && length >= 0)
        channel.position(offset)
        return read(channel, length)
    }

    private fun read(channel: SeekableByteChannel, length: Int): ByteBuffer {
        val value = ByteBuffer.allocate(length).order(ByteOrder.LITTLE_ENDIAN)
        while (value.hasRemaining()) require(channel.read(value) > 0) { "ZIP structure is truncated" }
        value.flip()
        return value
    }

    private fun readBytes(channel: SeekableByteChannel, length: Int): ByteArray = read(channel, length).array()
    private fun skip(channel: SeekableByteChannel, length: Int) { channel.position(Math.addExact(channel.position(), length.toLong())) }
    private fun ByteBuffer.ushort(): Int = short.toInt() and 0xffff
    private fun ByteBuffer.uint(): Long = int.toLong() and UINT_MAX
    private fun littleShort(bytes: ByteArray, offset: Int): Int =
        (bytes[offset].toInt() and 0xff) or ((bytes[offset + 1].toInt() and 0xff) shl 8)
    private fun littleInt(bytes: ByteArray, offset: Int): Int = littleShort(bytes, offset) or (littleShort(bytes, offset + 2) shl 16)

    private data class EndRecord(val entryCount: Long, val centralOffset: Long, val centralSize: Long, val centralEnd: Long)
    private data class Zip64Values(val uncompressed: Long, val compressed: Long, val localOffset: Long, val diskStart: Long)

    private companion object {
        const val CEN_SIGNATURE = 0x02014b50
        const val LOCAL_SIGNATURE = 0x04034b50
        const val EOCD_SIGNATURE = 0x06054b50
        const val ZIP64_EOCD_SIGNATURE = 0x06064b50
        const val ZIP64_LOCATOR_SIGNATURE = 0x07064b50
        const val CEN_FIXED_BYTES = 46
        const val LOCAL_FIXED_BYTES = 30
        const val EOCD_MIN_BYTES = 22
        const val ZIP64_LOCATOR_BYTES = 20
        const val ZIP64_EOCD_MIN_BYTES = 56
        const val ZIP64_EXTRA_ID = 0x0001
        const val UTF8_FLAG = 0x0800
        const val DATA_DESCRIPTOR_FLAG = 0x0008
        const val DEFLATED_METHOD = 8
        const val WRITER_FLAGS = UTF8_FLAG or DATA_DESCRIPTOR_FLAG
        const val DATA_DESCRIPTOR_SIGNATURE = 0x08074b50
        const val ZIP64_DESCRIPTOR_BYTES = 24
        const val MAX_NAME_BYTES = 4_096
        const val MAX_EXTRA_BYTES = 65_535
        const val MAX_COMMENT_BYTES = 65_535
        const val USHORT_MAX = 0xffff
        const val UINT_MAX = 0xffff_ffffL
    }
}

private fun secureCentralTemp(root: File, prefix: String, suffix: String): File {
    val canonical = root.canonicalFile
    require(canonical.isDirectory && !java.nio.file.Files.isSymbolicLink(root.toPath()))
    val created = java.nio.file.Files.createTempFile(canonical.toPath(), prefix, suffix).toFile()
    try {
        require(created.canonicalFile.parentFile == canonical)
        return created
    } catch (failure: Throwable) {
        created.delete()
        throw failure
    }
}
