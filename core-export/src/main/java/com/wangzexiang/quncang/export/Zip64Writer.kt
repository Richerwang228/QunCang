package com.wangzexiang.quncang.export

import java.io.BufferedInputStream
import java.io.File
import java.io.OutputStream
import java.io.FilterOutputStream
import java.io.BufferedWriter
import java.io.BufferedReader
import java.io.FileOutputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.channels.Channels
import java.nio.channels.SeekableByteChannel
import java.security.MessageDigest
import java.text.Normalizer
import java.util.Locale
import java.util.Base64
import java.util.zip.CRC32
import org.apache.commons.compress.archivers.zip.Zip64Mode
import org.apache.commons.compress.archivers.zip.ZipArchiveEntry
import org.apache.commons.compress.archivers.zip.ZipArchiveOutputStream
import org.apache.commons.compress.archivers.zip.ZipArchiveInputStream

object ZipEntryName {
    private val DRIVE = Regex("^[A-Za-z]:")
    private val WINDOWS_RESERVED = Regex("(?i)^(CON|PRN|AUX|NUL|CONIN\\$|CONOUT\\$|COM[1-9]|LPT[1-9])(\\..*)?$")
    private val BIDI = setOf(0x061c, 0x200e, 0x200f, 0x202a, 0x202b, 0x202c, 0x202d, 0x202e, 0x2066, 0x2067, 0x2068, 0x2069)

    fun validate(value: String): String {
        require(value.isNotBlank() && value.length <= 1_024)
        require(value.toByteArray(Charsets.UTF_8).size <= 4_096)
        require(!value.startsWith('/') && !value.startsWith('\\') && !DRIVE.containsMatchIn(value))
        require('\\' !in value)
        val segments = value.split('/')
        require(segments.none { it.isBlank() || it == "." || it == ".." })
        require(segments.none { it.endsWith(' ') || it.endsWith('.') })
        require(segments.none { segment ->
            val normalized = Normalizer.normalize(segment, Normalizer.Form.NFKC)
            WINDOWS_RESERVED.matches(normalized) || normalized.any { it in ":*?\"<>|/\\" }
        })
        require(isWellFormedUtf16(value))
        require(value.codePoints().noneMatch { Character.isISOControl(it) || it in BIDI })
        return value
    }

    fun collisionKey(value: String): String =
        Normalizer.normalize(validate(value), Normalizer.Form.NFKC).lowercase(Locale.ROOT)

    private fun isWellFormedUtf16(value: String): Boolean {
        var index = 0
        while (index < value.length) {
            val char = value[index]
            if (Character.isHighSurrogate(char)) {
                if (index + 1 >= value.length || !Character.isLowSurrogate(value[index + 1])) return false
                index += 2
            } else {
                if (Character.isLowSurrogate(char)) return false
                index++
            }
        }
        return true
    }
}

class ZipWriteReceipt(
    val archive: ArtifactReceipt,
    entries: List<ArtifactReceipt>,
) {
    val entries: List<ArtifactReceipt> = immutableSnapshot(entries)
    override fun equals(other: Any?): Boolean = other is ZipWriteReceipt && archive == other.archive && entries == other.entries
    override fun hashCode(): Int = 31 * archive.hashCode() + entries.hashCode()
    override fun toString(): String = "ZipWriteReceipt(archive=<redacted>, entries=${entries.size})"
}

data class ZipResourceLimits(
    val maximumArchiveBytes: Long = 64L * 1024 * 1024 * 1024,
    val maximumEntryBytes: Long = 8L * 1024 * 1024 * 1024,
    val maximumTotalUncompressedBytes: Long = 64L * 1024 * 1024 * 1024,
    val maximumManifestBytes: Long = 2L * 1024 * 1024 * 1024,
    val maximumEntries: Int = 1_000_000,
) {
    init {
        require(maximumArchiveBytes > 0 && maximumEntryBytes > 0 && maximumTotalUncompressedBytes > 0)
        require(maximumManifestBytes > 0 && maximumEntries > 0)
        require(maximumManifestBytes.toLong() <= maximumEntryBytes)
    }
}

class Zip64Writer(
    private val copyBufferBytes: Int = 64 * 1024,
    private val limits: ZipResourceLimits = ZipResourceLimits(),
) {
    init { require(copyBufferBytes > 0) }

    /**
     * Owns and closes each [VerifiedArtifact] stream and the internal ZIP stream on every path.
     * The caller retains ownership of [output], which is flushed but never closed.
     */
    fun write(
        artifacts: Sequence<VerifiedArtifact>,
        output: OutputStream,
        archiveEntryName: String = "telegram-archive.zip",
        retainEntryReceipts: Boolean = true,
        canonicalInput: Boolean = false,
    ): ZipWriteReceipt {
        // A size guard makes writer/verifier limits symmetric.
        val archiveSink = DigestSink(
            archiveEntryName,
            LimitEnforcingOutputStream(NonClosingOutputStream(output), limits.maximumArchiveBytes),
        )
        val receipts = mutableListOf<ArtifactReceipt>()
        val collisionKeys = if (canonicalInput) null else mutableSetOf<String>()
        val zip = ZipArchiveOutputStream(archiveSink)
        var primaryFailure: Throwable? = null
        var previousCanonical: String? = null
        try {
            zip.setUseZip64(Zip64Mode.Always)
            zip.setEncoding("UTF-8")
            var entryCount = 0
            var declaredTotal = 0L
            artifacts.forEach { artifact ->
                val name = ZipEntryName.validate(artifact.entryName)
                val collisionKey = ZipEntryName.collisionKey(name)
                if (canonicalInput) {
                    if (name == MANIFEST_ENTRY_NAME) {
                        require(previousCanonical != collisionKey) { "Duplicate manifest ZIP entry" }
                    } else {
                        previousCanonical?.let { require(it < collisionKey) { "ZIP input is not in unique canonical order" } }
                        previousCanonical = collisionKey
                    }
                } else {
                    require(requireNotNull(collisionKeys).add(collisionKey)) { "Duplicate or Unicode/case-colliding ZIP entry" }
                }
                require(artifact.byteLength >= 0 && artifact.sha256.matches(SHA256))
                entryCount = Math.addExact(entryCount, 1)
                require(entryCount <= limits.maximumEntries) { "ZIP exceeds the configured entry count limit" }
                require(artifact.byteLength <= limits.maximumEntryBytes) { "ZIP entry exceeds the configured size limit" }
                if (name == MANIFEST_ENTRY_NAME) {
                    require(artifact.byteLength <= limits.maximumManifestBytes.toLong()) {
                        "Manifest exceeds the configured size limit"
                    }
                }
                declaredTotal = Math.addExact(declaredTotal, artifact.byteLength)
                require(declaredTotal <= limits.maximumTotalUncompressedBytes) {
                    "ZIP exceeds the configured total uncompressed size limit"
                }
                zip.putArchiveEntry(ZipArchiveEntry(name))
                val digest = MessageDigest.getInstance("SHA-256")
                var count = 0L
                artifact.openStream().use { input ->
                    val buffered = BufferedInputStream(input, copyBufferBytes)
                    val bytes = ByteArray(copyBufferBytes)
                    while (true) {
                        val read = buffered.read(bytes)
                        if (read < 0) break
                        count = Math.addExact(count, read.toLong())
                        require(count <= artifact.byteLength && count <= limits.maximumEntryBytes) {
                            "Artifact expanded beyond its declared or configured limit"
                        }
                        zip.write(bytes, 0, read)
                        digest.update(bytes, 0, read)
                    }
                }
                zip.closeArchiveEntry()
                val hash = digest.digest().joinToString("") { "%02x".format(it) }
                require(count == artifact.byteLength && hash == artifact.sha256) { "Artifact verification changed while packing" }
                if (retainEntryReceipts) receipts += ArtifactReceipt(name, count, hash)
            }
            zip.finish()
            zip.flush()
            return ZipWriteReceipt(archiveSink.finish(), receipts)
        } catch (failure: Throwable) {
            primaryFailure = failure
            throw failure
        } finally {
            try {
                zip.close()
            } catch (closeFailure: Throwable) {
                primaryFailure?.addSuppressed(closeFailure) ?: throw closeFailure
            }
        }
    }
}

class VerifiedZipArchive(
    val archive: ArtifactReceipt,
    val manifest: StreamingManifestSummary,
    entries: List<ArtifactReceipt>,
) {
    val entries: List<ArtifactReceipt> = immutableSnapshot(entries)
    override fun equals(other: Any?): Boolean = other is VerifiedZipArchive &&
        archive == other.archive && manifest == other.manifest && entries == other.entries
    override fun hashCode(): Int = 31 * (31 * archive.hashCode() + manifest.hashCode()) + entries.hashCode()
    override fun toString(): String =
        "VerifiedZipArchive(archive=<redacted>, entries=${entries.size}, result=${manifest.resultStatus})"
}

class ZipCentralDirectoryVerifier(private val limits: ZipResourceLimits = ZipResourceLimits()) {

    /**
     * Verifies the immutable whole-archive sidecar receipt, then treats only the
     * manifest embedded in that archive as the authority for entry receipts.
     */
    /**
     * Borrows [channel] for the duration of verification. The caller retains ownership and the
     * channel remains open on success and failure; its final position is intentionally unspecified.
     */
    fun verify(channel: SeekableByteChannel, expectedArchive: ArtifactReceipt): VerifiedZipArchive {
        return verify(channel, expectedArchive, null, true)
    }

    fun verify(
        channel: SeekableByteChannel,
        expectedArchive: ArtifactReceipt,
        scratchDirectory: File?,
        retainEntryReceipts: Boolean,
    ): VerifiedZipArchive {
        val archiveSize = channel.size()
        require(archiveSize in 1..limits.maximumArchiveBytes) { "ZIP exceeds the configured archive size limit" }
        require(expectedArchive.byteLength == archiveSize) { "Whole-archive byte length mismatch" }
        val archiveHash = hashChannel(channel, archiveSize)
        require(archiveHash == expectedArchive.sha256) { "Whole-archive SHA-256 mismatch" }

        val ownedScratch = scratchDirectory == null
        var scratch: File? = null
        var actualIndex: File? = null
        var sortedActualIndex: File? = null
        var manifestFile: File? = null
        var layout: BoundedZipLayout? = null
        try {
            val workingScratch = scratchDirectory
                ?: java.nio.file.Files.createTempDirectory("telegram-zip-verify-").toFile()
            scratch = workingScratch
            require(workingScratch.mkdirs() || workingScratch.isDirectory)
            require(!java.nio.file.Files.isSymbolicLink(workingScratch.toPath()))
            val workingActualIndex = secureZipTemp(workingScratch, "zip-entries-", ".idx")
                .also { actualIndex = it }
            val workingSortedActualIndex = secureZipTemp(workingScratch, "zip-entries-sorted-", ".idx")
                .also { sortedActualIndex = it }
            val workingManifestFile = secureZipTemp(workingScratch, "zip-manifest-", ".json")
                .also { manifestFile = it }
            val parsedLayout = BoundedZipCentralDirectory(limits)
                .parse(channel, archiveSize, workingScratch).also { layout = it }
            val actual = mutableListOf<ArtifactReceipt>()
            channel.position(0)
            val zip = ZipArchiveInputStream(
                BufferedInputStream(Channels.newInputStream(NonClosingSeekableByteChannel(channel)), 64 * 1024),
                "UTF-8",
                false,
                true,
            )
            var entryCount = 0L
            var totalUncompressed = 0L
            var manifestReceipt: ArtifactReceipt? = null
            var manifestSummary: StreamingManifestSummary? = null
            BufferedReader(parsedLayout.centralIndex.reader()).use { central ->
              BufferedWriter(workingActualIndex.writer()).use { index ->
                zip.use {
                    while (true) {
                        val entry = zip.nextEntry as? ZipArchiveEntry ?: break
                        require(zip.canReadEntryData(entry) && !entry.isDirectory)
                        val name = ZipEntryName.validate(entry.name)
                        entryCount = Math.addExact(entryCount, 1)
                        require(entryCount <= limits.maximumEntries.toLong()) { "ZIP exceeds the configured entry count limit" }
                        if (name == MANIFEST_ENTRY_NAME) {
                            require(manifestReceipt == null) { "ZIP contains duplicate manifest.json" }
                            val hashed = copyAndHashCurrentEntry(zip, entry, workingManifestFile, limits.maximumManifestBytes)
                            val receipt = hashed.receipt
                            manifestReceipt = receipt
                            requireCentralEntry(central, entry, hashed)
                            totalUncompressed = Math.addExact(totalUncompressed, receipt.byteLength)
                            require(totalUncompressed <= limits.maximumTotalUncompressedBytes)
                            require(zip.nextEntry == null) { "manifest.json must be the final ZIP entry" }
                            break
                        }
                        val hashed = hashCurrentEntry(zip, entry, limits.maximumEntryBytes)
                        val receipt = hashed.receipt
                        requireCentralEntry(central, entry, hashed)
                        totalUncompressed = Math.addExact(totalUncompressed, receipt.byteLength)
                        require(totalUncompressed <= limits.maximumTotalUncompressedBytes) {
                            "ZIP exceeds the configured total uncompressed size limit"
                        }
                        index.write(receipt.zipIndexLine()); index.newLine()
                        if (retainEntryReceipts) actual += receipt
                    }
                }
                require(central.readLine() == null) { "Central directory contains a hidden entry" }
              }
            }
            val manifest = requireNotNull(manifestReceipt) { "ZIP is missing manifest.json" }
            LineExternalSorter(1_024).sort(workingActualIndex, workingSortedActualIndex, workingScratch)
            var verifiedArtifacts = 0L
            BufferedReader(workingSortedActualIndex.reader()).use { indexed ->
                manifestSummary = workingManifestFile.inputStream().buffered().use { input ->
                    StreamingManifestReader(limits.maximumManifestBytes).read(
                        input,
                        manifest.byteLength,
                        workingScratch,
                        onArtifact = { expected ->
                            require(indexed.readLine() == expected.zipIndexLine()) {
                                "ZIP entry content does not match embedded manifest"
                            }
                            verifiedArtifacts = Math.addExact(verifiedArtifacts, 1)
                        },
                    )
                }
                require(indexed.readLine() == null) { "ZIP contains an entry omitted from manifest" }
            }
            val summary = requireNotNull(manifestSummary)
            require(verifiedArtifacts == summary.artifactCount)
            require(entryCount == parsedLayout.entryCount) { "ZIP local and central entry counts differ" }
            require(entryCount == summary.expectedZipEntryCount) { "ZIP entry count does not match manifest" }
            if (retainEntryReceipts) actual += manifest
            return VerifiedZipArchive(
                expectedArchive,
                summary,
                if (retainEntryReceipts) actual.sortedWith(compareBy { ZipEntryName.collisionKey(it.entryName) }) else emptyList(),
            )
        } finally {
            actualIndex?.delete(); sortedActualIndex?.delete(); manifestFile?.delete(); layout?.centralIndex?.delete()
            if (ownedScratch) scratch?.deleteRecursively()
        }
    }

    private fun requireCentralEntry(
        central: BufferedReader,
        local: ZipArchiveEntry,
        hashed: HashedZipEntry,
    ) {
        val receipt = hashed.receipt
        val expected = BoundedZipEntry.decode(requireNotNull(central.readLine()) { "Central directory omitted a local entry" })
        require(expected.name == receipt.entryName)
        // The bounded structural pass already compared CEN flags to the raw local-header flags.
        // Commons Compress intentionally doesn't expose those raw bits on streaming entries.
        require(expected.method == local.method) { "ZIP central/local method differs" }
        require(expected.crc32 == hashed.crc32) { "ZIP central/content CRC differs" }
        require(expected.compressedBytes == hashed.compressedBytes) { "ZIP central/stream compressed size differs" }
        require(expected.uncompressedBytes == receipt.byteLength) {
            "ZIP central/local uncompressed size differs"
        }
    }

    private fun hashCurrentEntry(
        zip: ZipArchiveInputStream,
        entry: ZipArchiveEntry,
        maximumBytes: Long,
    ): HashedZipEntry = hashCurrentEntry(zip, entry, maximumBytes, null)

    private fun copyAndHashCurrentEntry(
        zip: ZipArchiveInputStream,
        entry: ZipArchiveEntry,
        target: File,
        maximumBytes: Long,
    ): HashedZipEntry = FileOutputStream(target, false).use { output ->
        hashCurrentEntry(zip, entry, maximumBytes, output)
    }

    private fun hashCurrentEntry(
        zip: ZipArchiveInputStream,
        entry: ZipArchiveEntry,
        maximumBytes: Long,
        copy: OutputStream?,
    ): HashedZipEntry {
        val digest = MessageDigest.getInstance("SHA-256")
        val crc = CRC32()
        var count = 0L
        val buffer = ByteArray(64 * 1024)
        while (true) {
            val read = zip.read(buffer)
            if (read < 0) break
            count = Math.addExact(count, read.toLong())
            require(count <= maximumBytes) { "ZIP entry exceeds the configured size limit" }
            digest.update(buffer, 0, read); crc.update(buffer, 0, read); copy?.write(buffer, 0, read)
        }
        require(entry.size < 0 || entry.size == count) { "ZIP entry length mismatch" }
        require(entry.crc < 0 || entry.crc == crc.value) { "ZIP entry CRC mismatch" }
        return HashedZipEntry(
            ArtifactReceipt(entry.name, count, digest.digest().joinToString("") { "%02x".format(it) }),
            crc.value,
            zip.compressedCount,
        )
    }

    private data class HashedZipEntry(
        val receipt: ArtifactReceipt,
        val crc32: Long,
        val compressedBytes: Long,
    )

    private fun hashChannel(channel: SeekableByteChannel, expectedBytes: Long): String {
        channel.position(0)
        val digest = MessageDigest.getInstance("SHA-256")
        val buffer = ByteBuffer.allocate(64 * 1024)
        var count = 0L
        while (true) {
            buffer.clear()
            val read = channel.read(buffer)
            if (read < 0) break
            require(read > 0) { "ZIP channel made no progress" }
            count = Math.addExact(count, read.toLong())
            require(count <= expectedBytes)
            digest.update(buffer.array(), 0, read)
        }
        require(count == expectedBytes)
        channel.position(0)
        return digest.digest().joinToString("") { "%02x".format(it) }
    }

    private fun hasExactEndOfCentralDirectory(channel: SeekableByteChannel, archiveSize: Long): Boolean {
        if (archiveSize < EOCD_MIN_BYTES.toLong()) return false
        val tailSize = minOf(archiveSize, (EOCD_MIN_BYTES + MAX_ZIP_COMMENT_BYTES).toLong()).toInt()
        val tail = ByteBuffer.allocate(tailSize)
        channel.position(archiveSize - tailSize)
        while (tail.hasRemaining()) {
            val read = channel.read(tail)
            if (read < 0) return false
            if (read == 0) throw IllegalArgumentException("ZIP channel made no progress")
        }
        val bytes = tail.array()
        for (offset in bytes.size - EOCD_MIN_BYTES downTo 0) {
            if (bytes[offset] == 0x50.toByte() && bytes[offset + 1] == 0x4b.toByte() &&
                bytes[offset + 2] == 0x05.toByte() && bytes[offset + 3] == 0x06.toByte()
            ) {
                val commentLength = (bytes[offset + 20].toInt() and 0xff) or
                    ((bytes[offset + 21].toInt() and 0xff) shl 8)
                if (offset + EOCD_MIN_BYTES + commentLength == bytes.size) {
                    channel.position(0)
                    return true
                }
            }
        }
        channel.position(0)
        return false
    }

    /** Reads only the fixed EOCD/Zip64 EOCD records; no central-directory entries are retained. */
    private fun centralDirectoryEntryCount(channel: SeekableByteChannel, archiveSize: Long): Long {
        val tailSize = minOf(archiveSize, (EOCD_MIN_BYTES + MAX_ZIP_COMMENT_BYTES).toLong()).toInt()
        val tailStart = archiveSize - tailSize
        val tail = ByteBuffer.allocate(tailSize)
        channel.position(tailStart)
        readExact(channel, tail)
        val bytes = tail.array()
        val relative = (bytes.size - EOCD_MIN_BYTES downTo 0).firstOrNull { offset ->
            littleInt(bytes, offset) == 0x06054b50 &&
                offset + EOCD_MIN_BYTES + littleShort(bytes, offset + 20) == bytes.size
        } ?: throw IllegalArgumentException("ZIP has no exact EOCD")
        val classicCount = littleShort(bytes, relative + 10)
        if (classicCount != 0xffff) return classicCount.toLong()

        val eocdOffset = tailStart + relative
        require(eocdOffset >= ZIP64_LOCATOR_BYTES)
        val locator = readAt(channel, eocdOffset - ZIP64_LOCATOR_BYTES, ZIP64_LOCATOR_BYTES)
        require(locator.int == 0x07064b50) { "ZIP64 locator is missing" }
        locator.int // disk containing Zip64 EOCD
        val zip64Offset = locator.long
        locator.int // total disks
        val zip64 = readAt(channel, zip64Offset, ZIP64_EOCD_MIN_BYTES)
        require(zip64.int == 0x06064b50) { "ZIP64 EOCD is missing" }
        require(zip64.long >= 44L) { "ZIP64 EOCD is truncated" }
        zip64.short; zip64.short // versions
        zip64.int; zip64.int // disk numbers
        zip64.long // entries on this disk
        val total = zip64.long
        require(total >= 0)
        channel.position(0)
        return total
    }

    private fun readAt(channel: SeekableByteChannel, offset: Long, bytes: Int): ByteBuffer {
        require(offset >= 0)
        val buffer = ByteBuffer.allocate(bytes).order(ByteOrder.LITTLE_ENDIAN)
        channel.position(offset)
        readExact(channel, buffer)
        buffer.flip()
        return buffer
    }

    private fun readExact(channel: SeekableByteChannel, buffer: ByteBuffer) {
        while (buffer.hasRemaining()) {
            val read = channel.read(buffer)
            require(read > 0) { "ZIP structure is truncated" }
        }
    }

    private fun littleShort(bytes: ByteArray, offset: Int): Int =
        (bytes[offset].toInt() and 0xff) or ((bytes[offset + 1].toInt() and 0xff) shl 8)

    private fun littleInt(bytes: ByteArray, offset: Int): Int = littleShort(bytes, offset) or
        (littleShort(bytes, offset + 2) shl 16)

    private companion object {
        const val EOCD_MIN_BYTES = 22
        const val MAX_ZIP_COMMENT_BYTES = 65_535
        const val ZIP64_LOCATOR_BYTES = 20
        const val ZIP64_EOCD_MIN_BYTES = 56
    }
}

private fun ArtifactReceipt.zipIndexLine(): String = buildString {
    append(ZipEntryName.collisionKey(entryName)); append('\t')
    append(Base64.getUrlEncoder().withoutPadding().encodeToString(entryName.toByteArray(Charsets.UTF_8))); append('\t')
    append(byteLength); append('\t'); append(sha256)
}

private fun secureZipTemp(root: File, prefix: String, suffix: String): File {
    val canonicalRoot = root.canonicalFile
    require(canonicalRoot.isDirectory && !java.nio.file.Files.isSymbolicLink(root.toPath()))
    val created = java.nio.file.Files.createTempFile(canonicalRoot.toPath(), prefix, suffix).toFile()
    try {
        require(created.canonicalFile.parentFile == canonicalRoot)
        return created
    } catch (failure: Throwable) {
        created.delete()
        throw failure
    }
}

private class NonClosingOutputStream(output: OutputStream) : FilterOutputStream(output) {
    override fun close() = flush()
}

private class LimitEnforcingOutputStream(output: OutputStream, private val maximumBytes: Long) :
    FilterOutputStream(output) {
    private var bytesWritten = 0L

    override fun write(value: Int) {
        require(bytesWritten < maximumBytes) { "ZIP exceeds the configured archive size limit" }
        out.write(value)
        bytesWritten++
    }

    override fun write(buffer: ByteArray, offset: Int, length: Int) {
        require(offset >= 0 && length >= 0 && offset <= buffer.size - length)
        val next = Math.addExact(bytesWritten, length.toLong())
        require(next <= maximumBytes) { "ZIP exceeds the configured archive size limit" }
        out.write(buffer, offset, length)
        bytesWritten = next
    }
}

private class NonClosingSeekableByteChannel(private val delegate: SeekableByteChannel) : SeekableByteChannel {
    private var open = true
    override fun isOpen(): Boolean = open && delegate.isOpen
    override fun close() { open = false }
    override fun read(dst: ByteBuffer): Int { check(open); return delegate.read(dst) }
    override fun write(src: ByteBuffer): Int { check(open); return delegate.write(src) }
    override fun position(): Long { check(open); return delegate.position() }
    override fun position(newPosition: Long): SeekableByteChannel {
        check(open); delegate.position(newPosition); return this
    }
    override fun size(): Long { check(open); return delegate.size() }
    override fun truncate(size: Long): SeekableByteChannel {
        check(open); delegate.truncate(size); return this
    }
}
