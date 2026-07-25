package com.wangzexiang.quncang.export

import java.io.ByteArrayOutputStream
import java.io.InputStream
import java.nio.ByteBuffer
import java.nio.channels.SeekableByteChannel
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

class ArchiveReconciliationTest {
    @Test
    fun verifierUsesEmbeddedManifestAndWholeArchiveReceipt() {
        val payloads = listOf(
            InMemoryVerifiedArtifact("messages.json", "application/json", "{}".toByteArray()),
            InMemoryVerifiedArtifact("media/照片 😀.jpg", "image/jpeg", byteArrayOf(1, 2, 3)),
        )
        val records = listOf(
            textRecord("1"),
            mediaRecord("2", payloads[1]),
        )
        val packed = packWithManifest(payloads, records)

        val verified = ZipCentralDirectoryVerifier().verify(
            ByteArrayChannel(packed.bytes),
            packed.receipt.archive,
        )
        assertEquals(ArchiveResultStatus.COMPLETE, verified.manifest.resultStatus)
        assertEquals(payloads.size + 1, verified.entries.size)
        assertEquals(sha256Hex(packed.bytes), verified.archive.sha256)

        assertThrows(IllegalArgumentException::class.java) {
            ZipCentralDirectoryVerifier().verify(
                ByteArrayChannel(packed.bytes),
                packed.receipt.archive.copy(sha256 = "0".repeat(64)),
            )
        }

        val trailing = packed.bytes + byteArrayOf(1, 2, 3)
        val updatedSidecar = ArtifactReceipt("telegram-archive.zip", trailing.size.toLong(), sha256Hex(trailing))
        assertThrows(IllegalArgumentException::class.java) {
            ZipCentralDirectoryVerifier().verify(ByteArrayChannel(trailing), updatedSidecar)
        }

        val truncated = packed.bytes.copyOf(packed.bytes.size - 12)
        val truncatedSidecar = ArtifactReceipt("telegram-archive.zip", truncated.size.toLong(), sha256Hex(truncated))
        assertThrows(Exception::class.java) {
            ZipCentralDirectoryVerifier().verify(ByteArrayChannel(truncated), truncatedSidecar)
        }
    }

    @Test
    fun verifierRejectsForgedCentralDirectoryAndEndRecordsEvenWithRecomputedSidecar() {
        val payload = InMemoryVerifiedArtifact("media/blob.bin", "application/octet-stream", ByteArray(256) { it.toByte() })
        val packed = packWithManifest(listOf(payload), listOf(mediaRecord("1", payload)))
        val central = packed.bytes.findSignature(0x02014b50L)
        val zip64End = packed.bytes.findSignature(0x06064b50L)
        val eocd = packed.bytes.findSignature(0x06054b50L, fromEnd = true)

        assertRejectedAfterSidecarRecalculation(packed) { bytes ->
            bytes[central + 46] = (bytes[central + 46].toInt() xor 1).toByte() // CEN name only
        }
        assertRejectedAfterSidecarRecalculation(packed) { bytes ->
            bytes.putU32(central + 42, 1) // first local-header offset must be zero
        }
        assertRejectedAfterSidecarRecalculation(packed) { bytes ->
            bytes.putU32(central + 16, bytes.u32(central + 16) xor 1) // CRC
        }
        assertRejectedAfterSidecarRecalculation(packed) { bytes ->
            bytes.putU32(central + 20, 1) // compressed size
        }
        assertRejectedAfterSidecarRecalculation(packed) { bytes ->
            bytes.putU32(central + 24, 1) // uncompressed size
        }
        assertRejectedAfterSidecarRecalculation(packed) { bytes ->
            bytes.putI64(zip64End + 40, bytes.i64(zip64End + 40) - 1) // central size
        }
        assertRejectedAfterSidecarRecalculation(packed) { bytes ->
            bytes.putI64(zip64End + 48, bytes.i64(zip64End + 48) + 1) // central offset
        }
        assertRejectedAfterSidecarRecalculation(packed) { bytes ->
            bytes.putU16(eocd + 4, 1) // multi-disk forgery
        }
    }

    @Test
    fun verifierRejectsForgedLocalZip64AndDescriptorEvenWithRecomputedSidecar() {
        val payload = InMemoryVerifiedArtifact("media/blob.bin", "application/octet-stream", ByteArray(256) { it.toByte() })
        val packed = packWithManifest(listOf(payload), listOf(mediaRecord("1", payload)))
        val offsets = packed.bytes.firstEntryOffsets()

        assertRejectedAfterSidecarRecalculation(packed) { bytes ->
            val unsupported = bytes.u16(offsets.local + 6) or 0x0010
            bytes.putU16(offsets.local + 6, unsupported)
            bytes.putU16(offsets.central + 8, unsupported)
        }
        assertRejectedAfterSidecarRecalculation(packed) { bytes ->
            bytes[offsets.localZip64Value] = 1
        }
        assertRejectedAfterSidecarRecalculation(packed) { bytes ->
            bytes.putU32(offsets.descriptor, 0)
        }
        assertRejectedAfterSidecarRecalculation(packed) { bytes ->
            bytes.putU32(offsets.descriptor + 4, bytes.u32(offsets.descriptor + 4) xor 1)
        }
        assertRejectedAfterSidecarRecalculation(packed) { bytes ->
            bytes.putI64(offsets.descriptor + 8, bytes.i64(offsets.descriptor + 8) + 1)
        }
        assertRejectedAfterSidecarRecalculation(packed) { bytes ->
            bytes.putI64(offsets.descriptor + 16, bytes.i64(offsets.descriptor + 16) + 1)
        }
        assertRejectedAfterSidecarRecalculation(
            packed.removeBeforeCentral(offsets.descriptor + 23),
        )
        assertRejectedAfterSidecarRecalculation(packed.bytes.insertGapBeforeCentral())
    }

    @Test
    fun malformedZipParsingAlwaysRemovesVerifierTemporaryFiles() {
        val scratch = kotlin.io.path.createTempDirectory("zip-parse-cleanup-").toFile()
        try {
            val malformed = ByteArray(22)
            val receipt = ArtifactReceipt("telegram-archive.zip", malformed.size.toLong(), sha256Hex(malformed))
            repeat(3) {
                assertThrows(Exception::class.java) {
                    ZipCentralDirectoryVerifier().verify(ByteArrayChannel(malformed), receipt, scratch, false)
                }
                assertTrue(scratch.listFiles().isNullOrEmpty())
            }
        } finally {
            scratch.deleteRecursively()
        }
    }

    @Test
    fun verifierEnforcesPerEntryTotalArchiveAndManifestLimits() {
        val payload = InMemoryVerifiedArtifact("media/blob.bin", "application/octet-stream", ByteArray(256))
        val packed = packWithManifest(listOf(payload), listOf(mediaRecord("1", payload)))

        assertThrows(IllegalArgumentException::class.java) {
            ZipCentralDirectoryVerifier(ZipResourceLimits(maximumArchiveBytes = packed.bytes.size.toLong() - 1))
                .verify(ByteArrayChannel(packed.bytes), packed.receipt.archive)
        }
        assertThrows(IllegalArgumentException::class.java) {
            ZipCentralDirectoryVerifier(ZipResourceLimits(maximumEntryBytes = 128, maximumManifestBytes = 128))
                .verify(ByteArrayChannel(packed.bytes), packed.receipt.archive)
        }
        assertThrows(IllegalArgumentException::class.java) {
            ZipCentralDirectoryVerifier(ZipResourceLimits(maximumTotalUncompressedBytes = 300))
                .verify(ByteArrayChannel(packed.bytes), packed.receipt.archive)
        }
        assertThrows(IllegalArgumentException::class.java) {
            ZipCentralDirectoryVerifier(ZipResourceLimits(maximumManifestBytes = 32))
                .verify(ByteArrayChannel(packed.bytes), packed.receipt.archive)
        }
    }

    @Test
    fun writerAndVerifierShareLimitsSoWriterCannotProduceAnUnverifiableArchive() {
        val payload = InMemoryVerifiedArtifact("media/blob.bin", "application/octet-stream", ByteArray(256))
        val limits = ZipResourceLimits(
            maximumArchiveBytes = 8 * 1024,
            maximumEntryBytes = 128,
            maximumTotalUncompressedBytes = 4 * 1024,
            maximumManifestBytes = 128,
            maximumEntries = 10,
        )
        assertThrows(IllegalArgumentException::class.java) {
            Zip64Writer(limits = limits).write(sequenceOf(payload), ByteArrayOutputStream())
        }

        val smallLimits = ZipResourceLimits(
            maximumArchiveBytes = 128,
            maximumEntryBytes = 4 * 1024,
            maximumTotalUncompressedBytes = 4 * 1024,
            maximumManifestBytes = 4 * 1024,
            maximumEntries = 10,
        )
        assertThrows(IllegalArgumentException::class.java) {
            Zip64Writer(limits = smallLimits).write(
                sequenceOf(InMemoryVerifiedArtifact("a", "application/octet-stream", byteArrayOf())),
                ByteArrayOutputStream(),
            )
        }
    }

    @Test
    fun zipOperationsNeverCloseCallerOwnedStreamsOrChannelsOnSuccessOrFailure() {
        val output = TrackingOutputStream()
        Zip64Writer().write(
            sequenceOf(InMemoryVerifiedArtifact("a", "application/octet-stream", byteArrayOf(1))),
            output,
        )
        assertTrue(!output.closed)
        output.write(0)

        val badOutput = TrackingOutputStream()
        val badInput = TrackingInputStream(byteArrayOf(1))
        val badArtifact = object : VerifiedArtifact {
            override val entryName = "bad"
            override val contentType = "application/octet-stream"
            override val byteLength = 1L
            override val sha256 = "0".repeat(64)
            override fun openStream() = badInput
        }
        assertThrows(IllegalArgumentException::class.java) {
            Zip64Writer().write(sequenceOf(badArtifact), badOutput)
        }
        assertTrue(!badOutput.closed)
        assertTrue(badInput.closed)
        val bytesAfterFailure = badOutput.toByteArray()
        assertTrue(bytesAfterFailure.size >= 22)
        assertEquals(
            listOf(0x50, 0x4b, 0x05, 0x06),
            bytesAfterFailure.takeLast(22).take(4).map { it.toInt() and 0xff },
        )
        badOutput.write(0)

        val payload = InMemoryVerifiedArtifact("a", "application/octet-stream", byteArrayOf(1))
        val packed = packWithManifest(listOf(payload), listOf(mediaRecord("1", payload)))
        val channel = ByteArrayChannel(packed.bytes)
        ZipCentralDirectoryVerifier().verify(channel, packed.receipt.archive)
        assertTrue(channel.isOpen)
        channel.position(0)

        val failureChannel = ByteArrayChannel(packed.bytes)
        assertThrows(IllegalArgumentException::class.java) {
            ZipCentralDirectoryVerifier().verify(
                failureChannel,
                packed.receipt.archive.copy(sha256 = "0".repeat(64)),
            )
        }
        assertTrue(failureChannel.isOpen)
        failureChannel.position(0)
    }

    @Test
    fun rejectsZipSlipDuplicateUnicodeCaseAndWindowsDeviceCollisions() {
        listOf(
            "../secret", "/absolute", "C:/drive", "safe/../bad", "safe\\bad", "safe/\u202eevil",
            "safe/NUL.txt", "safe/CONIN$", "safe/CONOUT$.txt", "safe/COM¹.log",
            "safe/trailing. ", "safe/bad?.txt", "safe/\uD800.txt",
        ).forEach { name ->
            assertThrows(IllegalArgumentException::class.java) { ZipEntryName.validate(name) }
        }

        val output = ByteArrayOutputStream()
        assertThrows(IllegalArgumentException::class.java) {
            Zip64Writer().write(
                sequenceOf(
                    InMemoryVerifiedArtifact("A.txt", "text/plain", byteArrayOf()),
                    InMemoryVerifiedArtifact("Ａ.TXT", "text/plain", byteArrayOf()),
                ),
                output,
            )
        }
    }

    @Test
    fun writesMoreThanClassicZipEntryLimitUsingZip64() {
        val entryCount = 65_536
        val artifacts = List(entryCount) { index ->
            InMemoryVerifiedArtifact("entries/e%05d".format(index), "application/octet-stream", byteArrayOf())
        }
        val packed = packWithManifest(artifacts, listOf(textRecord("1")))

        assertEquals(entryCount + 1, packed.receipt.entries.size)
        val actual = ZipCentralDirectoryVerifier().verify(ByteArrayChannel(packed.bytes), packed.receipt.archive)
        assertEquals(entryCount + 1, actual.entries.size)
        assertTrue(packed.bytes.isNotEmpty())
    }

    @Test
    fun longSizeAccountingCrossesClassicFourGiBBoundaryWithoutOverflow() {
        val overFourGiB = 4L * 1024 * 1024 * 1024 + 17
        val plan = VolumePlanner(overFourGiB + 1).plan(
            listOf(VolumeArtifact("large", overFourGiB)),
        )
        assertEquals(overFourGiB, plan.single().payloadBytes)
    }

    @Test
    fun productionWriterEmitsAndWholeVerifierReadsStrictZip64ForUnknownDeflatedFourGiBEntry() {
        // This is the exact production writer path: the artifact has no pre-computed compressed
        // size, so Commons Compress uses DEFLATED + a data descriptor. The source synthesizes
        // zeros and the sink retains only the few MiB compressed archive; no 4 GiB allocation or
        // disk file is created. The known digest is SHA-256(4 GiB + 1 zero bytes).
        val logicalSize = 0x1_0000_0001L
        val hugeHash = "fbb82f7b353676bb562eb82157fcf0ea42c36492ca13ee56dbf82c08b6802c5c"
        val huge = ZeroVerifiedArtifact("media/huge.bin", logicalSize, hugeHash)
        val hugeReceipt = ArtifactReceipt(huge.entryName, huge.byteLength, huge.sha256)
        val manifest = ManifestWriter().create(
            listOf(hugeReceipt),
            listOf(hugeMediaRecord(hugeReceipt)),
        )
        val manifestBytes = ByteArrayOutputStream().also { ManifestWriter().write(manifest, it) }.toByteArray()
        val manifestArtifact = InMemoryVerifiedArtifact(
            MANIFEST_ENTRY_NAME,
            "application/json",
            manifestBytes,
        )
        val archive = ByteArrayOutputStream(8 * 1024 * 1024)

        val receipt = Zip64Writer(copyBufferBytes = 1024 * 1024).write(
            sequenceOf(huge, manifestArtifact),
            archive,
        )
        val bytes = archive.toByteArray()
        val layout = parseStrictZip64Layout(bytes)

        assertEquals(2L, layout.entryCount)
        assertEquals(bytes.size.toLong(), layout.archiveBytes)
        assertEquals(0L, layout.localHeaderOffset)
        assertEquals(logicalSize, layout.uncompressedBytes)
        assertTrue(layout.compressedBytes in 1 until logicalSize)
        assertEquals(0x41d912ffL, layout.crc32)
        assertEquals(45, layout.localVersionNeeded)
        assertEquals(45, layout.centralVersionNeeded)
        assertEquals(8, layout.method) // DEFLATED, not the old STORED test bypass.
        assertTrue(layout.flags and 0x0008 != 0) // unknown sizes use a data descriptor
        assertTrue(layout.flags and 0x0800 != 0) // UTF-8 language flag
        assertTrue(layout.localZip64ExtraPresent)
        assertTrue(layout.centralZip64ExtraPresent)
        assertTrue(layout.signedDataDescriptorPresent)
        assertTrue(layout.zip64EndPresent)
        assertTrue(layout.zip64LocatorPresent)
        assertTrue(layout.classicEndIsTerminal)

        val verified = ZipCentralDirectoryVerifier().verify(ByteArrayChannel(bytes), receipt.archive)
        assertEquals(
            StreamingManifestSummary(
                manifest.artifacts.size.toLong(),
                manifest.records.size.toLong(),
                manifest.resultStatus,
            ),
            verified.manifest,
        )
        assertEquals(hugeReceipt, verified.entries.single { it.entryName == huge.entryName })
    }

    private fun packWithManifest(
        payloads: List<InMemoryVerifiedArtifact>,
        records: List<ManifestRecord>,
    ): PackedArchive {
        val manifest = ManifestWriter().create(
            payloads.map { ArtifactReceipt(it.entryName, it.byteLength, it.sha256) },
            records,
        )
        val manifestOutput = ByteArrayOutputStream()
        ManifestWriter().write(manifest, manifestOutput)
        val all = payloads + InMemoryVerifiedArtifact(
            MANIFEST_ENTRY_NAME,
            "application/json",
            manifestOutput.toByteArray(),
        )
        val archive = ByteArrayOutputStream()
        val receipt = Zip64Writer().write(all.asSequence(), archive)
        return PackedArchive(archive.toByteArray(), receipt)
    }

    private fun textRecord(id: String) = ManifestRecord(
        chatId = "chat", chatTitle = "Chat", messageId = id, sentAtEpochSeconds = id.toLong(),
        senderId = "sender", senderDisplayName = "Sender", senderKind = "user", text = "text", caption = null,
        mediaType = null, originalFileName = null, mimeType = null, declaredBytes = null, actualBytes = null,
        sha256 = null, artifactEntryName = null, acquisitionEngine = AcquisitionEngine.TDLIB,
        status = ManifestItemStatus.EXPORTED, failureReason = null,
    )

    private fun mediaRecord(id: String, artifact: InMemoryVerifiedArtifact) = ManifestRecord(
        chatId = "chat", chatTitle = "Chat", messageId = id, sentAtEpochSeconds = id.toLong(),
        senderId = "sender", senderDisplayName = "Sender", senderKind = "user", text = null, caption = null,
        mediaType = "document", originalFileName = "blob", mimeType = artifact.contentType,
        declaredBytes = artifact.byteLength, actualBytes = artifact.byteLength, sha256 = artifact.sha256,
        artifactEntryName = artifact.entryName, acquisitionEngine = AcquisitionEngine.TDLIB,
        status = ManifestItemStatus.EXPORTED, failureReason = null,
    )

    private fun hugeMediaRecord(artifact: ArtifactReceipt) = ManifestRecord(
        chatId = "opaque-chat-v1:huge", chatTitle = "Huge archive", messageId = "1", sentAtEpochSeconds = 1,
        senderId = "opaque-sender-v1:huge", senderDisplayName = "Sender", senderKind = "user", text = null,
        caption = null, mediaType = "document", originalFileName = "huge.bin",
        mimeType = "application/octet-stream", declaredBytes = artifact.byteLength,
        actualBytes = artifact.byteLength, sha256 = artifact.sha256, artifactEntryName = artifact.entryName,
        acquisitionEngine = AcquisitionEngine.TDLIB, status = ManifestItemStatus.EXPORTED, failureReason = null,
    )

    private data class PackedArchive(val bytes: ByteArray, val receipt: ZipWriteReceipt)

    private class TrackingOutputStream : ByteArrayOutputStream() {
        var closed = false
        override fun close() { closed = true; super.close() }
    }

    private class TrackingInputStream(bytes: ByteArray) : java.io.ByteArrayInputStream(bytes) {
        var closed = false
        override fun close() { closed = true; super.close() }
    }

    private class ZeroVerifiedArtifact(
        override val entryName: String,
        override val byteLength: Long,
        override val sha256: String,
    ) : VerifiedArtifact {
        override val contentType = "application/octet-stream"
        override fun openStream(): InputStream = ZeroInputStream(byteLength)
        override fun toString() = "ZeroVerifiedArtifact(identity=<redacted>, bytes=$byteLength)"
    }

    private class ZeroInputStream(private val size: Long) : InputStream() {
        private var position = 0L
        override fun read(): Int = if (position >= size) -1 else 0.also { position++ }
        override fun read(buffer: ByteArray, offset: Int, length: Int): Int {
            require(offset >= 0 && length >= 0 && offset <= buffer.size - length)
            if (length == 0) return 0
            if (position >= size) return -1
            val count = minOf(length.toLong(), size - position).toInt()
            buffer.fill(0, offset, offset + count)
            position += count
            return count
        }
    }

    private data class StrictZip64Layout(
        val archiveBytes: Long,
        val entryCount: Long,
        val localHeaderOffset: Long,
        val compressedBytes: Long,
        val uncompressedBytes: Long,
        val crc32: Long,
        val localVersionNeeded: Int,
        val centralVersionNeeded: Int,
        val flags: Int,
        val method: Int,
        val localZip64ExtraPresent: Boolean,
        val centralZip64ExtraPresent: Boolean,
        val signedDataDescriptorPresent: Boolean,
        val zip64EndPresent: Boolean,
        val zip64LocatorPresent: Boolean,
        val classicEndIsTerminal: Boolean,
    )

    /** Strictly follows the terminal records, then the first CEN entry, instead of signature searching. */
    private fun parseStrictZip64Layout(bytes: ByteArray): StrictZip64Layout {
        val eocd = bytes.size - 22
        require(eocd >= 0 && bytes.u32(eocd) == 0x06054b50L)
        require(bytes.u16(eocd + 4) == 0 && bytes.u16(eocd + 6) == 0)
        require(bytes.u16(eocd + 8) == bytes.u16(eocd + 10))
        require(bytes.u16(eocd + 20) == 0 && eocd + 22 == bytes.size)

        val locator = eocd - 20
        require(locator >= 0 && bytes.u32(locator) == 0x07064b50L)
        require(bytes.u32(locator + 4) == 0L && bytes.u32(locator + 16) == 1L)
        val zip64End = bytes.i64(locator + 8).checkedIndex(bytes.size)
        require(bytes.u32(zip64End) == 0x06064b50L)
        require(bytes.i64(zip64End + 4) == 44L)
        require(zip64End + 56 == locator)
        require(bytes.u16(zip64End + 14) >= 45)
        require(bytes.u32(zip64End + 16) == 0L && bytes.u32(zip64End + 20) == 0L)
        val entriesOnDisk = bytes.i64(zip64End + 24)
        val entryCount = bytes.i64(zip64End + 32)
        require(entriesOnDisk == entryCount && entryCount == 2L)
        val centralSize = bytes.i64(zip64End + 40)
        val centralOffset = bytes.i64(zip64End + 48).checkedIndex(bytes.size)
        require(centralOffset.toLong() + centralSize == zip64End.toLong())

        val central = centralOffset
        require(bytes.u32(central) == 0x02014b50L)
        val centralVersion = bytes.u16(central + 6)
        val flags = bytes.u16(central + 8)
        val method = bytes.u16(central + 10)
        val crc = bytes.u32(central + 16)
        val compressed32 = bytes.u32(central + 20)
        val uncompressed32 = bytes.u32(central + 24)
        val nameLength = bytes.u16(central + 28)
        val extraLength = bytes.u16(central + 30)
        val commentLength = bytes.u16(central + 32)
        val localOffset32 = bytes.u32(central + 42)
        require(bytes.decodeToString(central + 46, central + 46 + nameLength) == "media/huge.bin")
        val centralExtra = bytes.extraFields(central + 46 + nameLength, extraLength)
        val centralZip64 = requireNotNull(centralExtra[0x0001])
        var zip64Cursor = 0
        val uncompressed = if (uncompressed32 == 0xffff_ffffL) centralZip64.i64(zip64Cursor).also { zip64Cursor += 8 }
            else uncompressed32
        val compressed = if (compressed32 == 0xffff_ffffL) centralZip64.i64(zip64Cursor).also { zip64Cursor += 8 }
            else compressed32
        val localOffset = if (localOffset32 == 0xffff_ffffL) centralZip64.i64(zip64Cursor) else localOffset32
        require(uncompressed32 == 0xffff_ffffL && compressed32 == 0xffff_ffffL)
        require(localOffset == 0L)
        val nextCentral = central + 46 + nameLength + extraLength + commentLength
        require(bytes.u32(nextCentral) == 0x02014b50L)

        val local = localOffset.checkedIndex(bytes.size)
        require(bytes.u32(local) == 0x04034b50L)
        val localVersion = bytes.u16(local + 4)
        require(bytes.u16(local + 6) == flags && bytes.u16(local + 8) == method)
        require(bytes.u32(local + 14) == 0L)
        require(bytes.u32(local + 18) == 0xffff_ffffL && bytes.u32(local + 22) == 0xffff_ffffL)
        val localNameLength = bytes.u16(local + 26)
        val localExtraLength = bytes.u16(local + 28)
        require(bytes.decodeToString(local + 30, local + 30 + localNameLength) == "media/huge.bin")
        val localExtra = bytes.extraFields(local + 30 + localNameLength, localExtraLength)
        val localZip64 = requireNotNull(localExtra[0x0001])
        require(localZip64.size == 16 && localZip64.i64(0) == 0L && localZip64.i64(8) == 0L)

        val dataStart = local + 30 + localNameLength + localExtraLength
        val descriptor = Math.addExact(dataStart.toLong(), compressed).checkedIndex(bytes.size)
        require(bytes.u32(descriptor) == 0x08074b50L)
        require(bytes.u32(descriptor + 4) == crc)
        require(bytes.i64(descriptor + 8) == compressed)
        require(bytes.i64(descriptor + 16) == uncompressed)
        require(descriptor + 24 == nextCentral || bytes.u32(descriptor + 24) == 0x04034b50L)

        val classicEntries = bytes.u16(eocd + 10).toLong()
        val classicCentralSize = bytes.u32(eocd + 12)
        val classicCentralOffset = bytes.u32(eocd + 16)
        require(classicEntries == entryCount || classicEntries == 0xffffL)
        require(classicCentralSize == centralSize || classicCentralSize == 0xffff_ffffL)
        require(classicCentralOffset == centralOffset.toLong() || classicCentralOffset == 0xffff_ffffL)

        return StrictZip64Layout(
            bytes.size.toLong(), entryCount, localOffset, compressed, uncompressed, crc,
            localVersion, centralVersion, flags, method,
            localZip64ExtraPresent = true, centralZip64ExtraPresent = true,
            signedDataDescriptorPresent = true, zip64EndPresent = true,
            zip64LocatorPresent = true, classicEndIsTerminal = true,
        )
    }

    private fun ByteArray.extraFields(offset: Int, length: Int): Map<Int, ByteArray> {
        val end = Math.addExact(offset, length)
        require(offset >= 0 && end <= size)
        val result = linkedMapOf<Int, ByteArray>()
        var cursor = offset
        while (cursor < end) {
            require(cursor + 4 <= end)
            val id = u16(cursor)
            val fieldLength = u16(cursor + 2)
            cursor += 4
            require(cursor + fieldLength <= end && result.put(id, copyOfRange(cursor, cursor + fieldLength)) == null)
            cursor += fieldLength
        }
        require(cursor == end)
        return result
    }

    private fun ByteArray.u16(offset: Int): Int {
        require(offset >= 0 && offset + 2 <= size)
        return (this[offset].toInt() and 0xff) or ((this[offset + 1].toInt() and 0xff) shl 8)
    }

    private fun ByteArray.u32(offset: Int): Long {
        require(offset >= 0 && offset + 4 <= size)
        return (0 until 4).fold(0L) { value, index ->
            value or ((this[offset + index].toLong() and 0xffL) shl (8 * index))
        }
    }

    private fun ByteArray.i64(offset: Int): Long {
        require(offset >= 0 && offset + 8 <= size)
        return (0 until 8).fold(0L) { value, index ->
            value or ((this[offset + index].toLong() and 0xffL) shl (8 * index))
        }.also { require(it >= 0) }
    }

    private fun ByteArray.findSignature(signature: Long, fromEnd: Boolean = false): Int {
        val offsets = if (fromEnd) (size - 4 downTo 0) else (0..size - 4)
        return offsets.firstOrNull { u32(it) == signature }
            ?: throw IllegalArgumentException("ZIP signature is missing")
    }

    private fun ByteArray.putU16(offset: Int, value: Int) {
        require(value in 0..0xffff && offset in 0..size - 2)
        repeat(2) { index -> this[offset + index] = (value ushr (8 * index)).toByte() }
    }

    private fun ByteArray.putU32(offset: Int, value: Long) {
        require(value in 0..0xffff_ffffL && offset in 0..size - 4)
        repeat(4) { index -> this[offset + index] = (value ushr (8 * index)).toByte() }
    }

    private fun ByteArray.putI64(offset: Int, value: Long) {
        require(value >= 0 && offset in 0..size - 8)
        repeat(8) { index -> this[offset + index] = (value ushr (8 * index)).toByte() }
    }

    private fun assertRejectedAfterSidecarRecalculation(
        packed: PackedArchive,
        mutate: (ByteArray) -> Unit,
    ) {
        val forged = packed.bytes.copyOf().also(mutate)
        val recomputed = ArtifactReceipt("telegram-archive.zip", forged.size.toLong(), sha256Hex(forged))
        assertThrows(Exception::class.java) {
            ZipCentralDirectoryVerifier().verify(ByteArrayChannel(forged), recomputed)
        }
    }

    private fun assertRejectedAfterSidecarRecalculation(forged: ByteArray) {
        val recomputed = ArtifactReceipt("telegram-archive.zip", forged.size.toLong(), sha256Hex(forged))
        assertThrows(Exception::class.java) {
            ZipCentralDirectoryVerifier().verify(ByteArrayChannel(forged), recomputed)
        }
    }

    private data class FirstEntryOffsets(
        val local: Int,
        val central: Int,
        val localZip64Value: Int,
        val descriptor: Int,
    )

    private fun ByteArray.firstEntryOffsets(): FirstEntryOffsets {
        val central = findSignature(0x02014b50L)
        val centralNameLength = u16(central + 28)
        val centralExtraLength = u16(central + 30)
        val centralZip64 = requireNotNull(extraFields(central + 46 + centralNameLength, centralExtraLength)[0x0001])
        require(u32(central + 20) == 0xffff_ffffL && centralZip64.size >= 16)
        val compressed = centralZip64.i64(8)
        val local = 0
        require(u32(local) == 0x04034b50L)
        val localNameLength = u16(local + 26)
        val localExtraLength = u16(local + 28)
        val localExtra = local + 30 + localNameLength
        require(u16(localExtra) == 0x0001 && u16(localExtra + 2) == 16 && localExtraLength == 20)
        val dataStart = localExtra + localExtraLength
        return FirstEntryOffsets(local, central, localExtra + 4, (dataStart.toLong() + compressed).checkedIndex(size))
    }

    private fun ByteArray.insertGapBeforeCentral(): ByteArray {
        val oldCentral = i64(findSignature(0x06064b50L) + 48).checkedIndex(size)
        val shifted = ByteArray(size + 1)
        copyInto(shifted, 0, 0, oldCentral)
        shifted[oldCentral] = 0x7f
        copyInto(shifted, oldCentral + 1, oldCentral, size)
        return shifted.repairEndOffsets(oldCentral, 1)
    }

    private fun PackedArchive.removeBeforeCentral(index: Int): ByteArray {
        val oldCentral = bytes.i64(bytes.findSignature(0x06064b50L) + 48).checkedIndex(bytes.size)
        require(index in 0 until oldCentral)
        val shifted = ByteArray(bytes.size - 1)
        bytes.copyInto(shifted, 0, 0, index)
        bytes.copyInto(shifted, index, index + 1, bytes.size)
        return shifted.repairEndOffsets(oldCentral, -1)
    }

    private fun ByteArray.repairEndOffsets(oldCentral: Int, shift: Int): ByteArray {
        val zip64End = findSignature(0x06064b50L)
        val eocd = findSignature(0x06054b50L, fromEnd = true)
        val locator = eocd - 20
        putI64(zip64End + 48, oldCentral.toLong() + shift)
        putI64(locator + 8, zip64End.toLong())
        if (u32(eocd + 16) != 0xffff_ffffL) putU32(eocd + 16, oldCentral.toLong() + shift)
        return this
    }

    private fun Long.checkedIndex(limit: Int): Int {
        require(this in 0 until limit.toLong())
        return toInt()
    }

    private class ByteArrayChannel(bytes: ByteArray) : SeekableByteChannel {
        private val content = bytes.copyOf()
        private var position = 0
        private var open = true
        override fun isOpen() = open
        override fun close() { open = false }
        override fun read(dst: ByteBuffer): Int {
            check(open)
            if (position >= content.size) return -1
            val count = minOf(dst.remaining(), content.size - position)
            dst.put(content, position, count); position += count
            return count
        }
        override fun write(src: ByteBuffer): Int = throw java.nio.channels.NonWritableChannelException()
        override fun position(): Long = position.toLong()
        override fun position(newPosition: Long): SeekableByteChannel {
            require(newPosition in 0..content.size.toLong()); position = newPosition.toInt(); return this
        }
        override fun size(): Long = content.size.toLong()
        override fun truncate(size: Long): SeekableByteChannel = throw java.nio.channels.NonWritableChannelException()
    }
}
