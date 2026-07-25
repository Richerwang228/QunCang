package com.wangzexiang.quncang.probe

import com.wangzexiang.quncang.integrity.MediaStructureFailure
import com.wangzexiang.quncang.integrity.MediaStructureKind
import com.wangzexiang.quncang.integrity.MediaVerification
import com.wangzexiang.quncang.integrity.ProbeFailureReason
import com.wangzexiang.quncang.integrity.ProbeOutcome
import com.wangzexiang.quncang.integrity.ProbeOutcomeStatus
import com.wangzexiang.quncang.integrity.ProbeSampleKind
import com.wangzexiang.quncang.integrity.ProbeStage
import com.wangzexiang.quncang.integrity.StructuralMediaVerification
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.DataInputStream
import java.io.DataOutputStream
import java.io.File
import java.io.FileOutputStream
import java.nio.file.AtomicMoveNotSupportedException
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.nio.file.StandardOpenOption
import java.security.MessageDigest
import java.util.Base64

data class ProbeSessionSnapshot(
    val records: List<ProbeRecord> = emptyList(),
    val nextId: Long = 1,
    val pendingOfflineRecordId: Long? = null,
    val pendingRestartRecordId: Long? = null,
)

interface ProbeSessionStore {
    fun load(): ProbeSessionSnapshot
    fun save(snapshot: ProbeSessionSnapshot)
}

object EmptyProbeSessionStore : ProbeSessionStore {
    override fun load() = ProbeSessionSnapshot()
    override fun save(snapshot: ProbeSessionSnapshot) = Unit
}

/**
 * App-private, fsync + atomic-rename JSON envelope. The binary payload avoids a permissive JSON
 * parser and the envelope remains versioned for fail-closed recovery.
 */
interface ProbeSessionFileOps {
    fun writeAndSync(file: File, bytes: ByteArray)
    fun move(temp: File, target: File)
    fun syncDirectory(directory: File)
}

private object DurableProbeSessionFileOps : ProbeSessionFileOps {
    override fun writeAndSync(file: File, bytes: ByteArray) {
        FileOutputStream(file).use { stream ->
            stream.write(bytes)
            stream.flush()
            stream.fd.sync()
        }
    }

    override fun move(temp: File, target: File) {
        try {
            Files.move(
                temp.toPath(),
                target.toPath(),
                StandardCopyOption.REPLACE_EXISTING,
                StandardCopyOption.ATOMIC_MOVE,
            )
        } catch (_: AtomicMoveNotSupportedException) {
            Files.move(temp.toPath(), target.toPath(), StandardCopyOption.REPLACE_EXISTING)
        }
    }

    override fun syncDirectory(directory: File) {
        // Android/Linux support directory fsync. Some JVM/filesystem combinations do not; the
        // already fsynced file + atomic rename remain valid there.
        runCatching {
            java.nio.channels.FileChannel.open(directory.toPath(), StandardOpenOption.READ).use {
                it.force(true)
            }
        }
    }
}

class AtomicJsonProbeSessionStore(
    private val directory: File,
    private val fileOps: ProbeSessionFileOps = DurableProbeSessionFileOps,
) : ProbeSessionStore {
    private val target = File(directory, FILE_NAME)
    private val temp = File(directory, "$FILE_NAME.tmp")

    init {
        check(directory.exists() || directory.mkdirs()) { "Unable to create private Gate C state directory" }
    }

    override fun load(): ProbeSessionSnapshot = runCatching {
        if (!target.isFile) return ProbeSessionSnapshot()
        val envelope = target.readText(Charsets.UTF_8).trim()
        if (!envelope.startsWith(ENVELOPE_PREFIX) || !envelope.endsWith(ENVELOPE_SUFFIX)) {
            return ProbeSessionSnapshot()
        }
        val encoded = envelope.substring(ENVELOPE_PREFIX.length, envelope.length - ENVELOPE_SUFFIX.length)
        if (encoded.isEmpty() || encoded.any { !it.isLetterOrDigit() && it !in "+/=" }) {
            return ProbeSessionSnapshot()
        }
        decode(Base64.getDecoder().decode(encoded))
    }.getOrElse { ProbeSessionSnapshot() }

    /** App-private proof that startup parsed the exact durable snapshot. */
    fun writeStartupLoadProof(processId: Int) {
        val bytes = target.takeIf(File::isFile)?.readBytes() ?: return
        val snapshot = load()
        if (snapshot.records.isEmpty()) return
        val sha256 = MessageDigest.getInstance("SHA-256").digest(bytes)
            .joinToString("") { "%02x".format(it) }
        val proof = "{\"schema_version\":1,\"pid\":$processId," +
            "\"snapshot_sha256\":\"$sha256\",\"record_count\":${snapshot.records.size}}\n"
        val proofFile = File(directory, LOAD_PROOF_FILE_NAME)
        val proofTemp = File(directory, "$LOAD_PROOF_FILE_NAME.tmp")
        fileOps.writeAndSync(proofTemp, proof.encodeToByteArray())
        fileOps.move(proofTemp, proofFile)
        fileOps.syncDirectory(directory)
    }

    @Synchronized
    override fun save(snapshot: ProbeSessionSnapshot) {
        val payload = Base64.getEncoder().encodeToString(encode(snapshot))
        val envelope = "{\"version\":$FORMAT_VERSION,\"payload\":\"$payload\"}\n"
        fileOps.writeAndSync(temp, envelope.encodeToByteArray())
        fileOps.move(temp, target)
        fileOps.syncDirectory(directory)
    }

    private fun encode(snapshot: ProbeSessionSnapshot): ByteArray = ByteArrayOutputStream().use { bytes ->
        DataOutputStream(bytes).use { output ->
            output.writeLong(snapshot.nextId)
            output.writeNullableLong(snapshot.pendingOfflineRecordId)
            output.writeNullableLong(snapshot.pendingRestartRecordId)
            output.writeInt(snapshot.records.size)
            snapshot.records.forEach { output.writeRecord(it) }
        }
        bytes.toByteArray()
    }

    private fun decode(payload: ByteArray): ProbeSessionSnapshot = DataInputStream(
        ByteArrayInputStream(payload),
    ).use { input ->
        val nextId = input.readLong().also { require(it > 0) }
        val pendingOffline = input.readNullableLong()
        val pendingRestart = input.readNullableLong()
        val count = input.readInt().also { require(it in 0..MAX_RECORDS) }
        val records = List(count) { input.readRecord() }
        require(input.available() == 0)
        ProbeSessionSnapshot(records, nextId, pendingOffline, pendingRestart)
    }

    private fun DataOutputStream.writeRecord(record: ProbeRecord) {
        writeLong(record.id)
        writeUTF(record.sampleKind.name)
        writeUTF(record.stage.name)
        writeBoolean(record.coldStateConfirmed)
        writeNullableString(record.canonicalIdentity)
        writeOutcome(record.outcome)
        writeBoolean(record.evidence != null)
        record.evidence?.let { writeEvidence(it) }
        writeUTF(record.viewerOpenState.name)
        writeBoolean(record.partialEvidence != null)
        record.partialEvidence?.let { writePartialEvidence(it) }
        writeLong(record.completedAtEpochMillis)
    }

    private fun DataInputStream.readRecord(): ProbeRecord = ProbeRecord(
        id = readLong().also { require(it > 0) },
        sampleKind = ProbeSampleKind.valueOf(readUTF()),
        stage = ProbeStage.valueOf(readUTF()),
        coldStateConfirmed = readBoolean(),
        canonicalIdentity = readNullableString(),
        outcome = readOutcome(),
        evidence = if (readBoolean()) readEvidence() else null,
        viewerOpenState = ViewerOpenState.valueOf(readUTF()),
        partialEvidence = if (readBoolean()) readPartialEvidence() else null,
        completedAtEpochMillis = readLong().also { require(it >= 0) },
    )

    private fun DataOutputStream.writePartialEvidence(value: ProbePartialEvidence) {
        writeNullableBoolean(value.protectedContent)
        writeNullableBoolean(value.canBeSaved)
        writeNullableLong(value.declaredSize)
        writeNullableLong(value.downloadedSize)
        writeNullableString(value.mediaSummary)
        writeBoolean(value.storedFile != null)
        value.storedFile?.let {
            writeUTF(it.uri); writeUTF(it.displayName); writeUTF(it.mimeType); writeLong(it.byteCount)
        }
        writeBoolean(value.sourceVerification != null)
        value.sourceVerification?.let { writeVerification(it) }
        writeBoolean(value.verification != null)
        value.verification?.let { writeVerification(it) }
        writeNullableBoolean(value.sourceMatchesTarget)
        writeNullableBoolean(value.originalFileSelected)
        writeNullableBoolean(value.mediaParsed)
        writeNullableInt(value.telegramFileCount)
        writeNullableBoolean(value.isDownloadingCompleted)
        writeInt(value.downloadTrace.size)
        value.downloadTrace.forEach {
            writeLong(it.downloadedSize); writeNullableLong(it.expectedSize)
            writeBoolean(it.active); writeBoolean(it.completed)
        }
    }

    private fun DataInputStream.readPartialEvidence(): ProbePartialEvidence {
        val protected = readNullableBoolean()
        val canBeSaved = readNullableBoolean()
        val declared = readNullableLong()
        val downloaded = readNullableLong()
        val summary = readNullableString()
        val stored = if (readBoolean()) StoredProbeFile(readUTF(), readUTF(), readUTF(), readLong()) else null
        val source = if (readBoolean()) readVerification() else null
        val target = if (readBoolean()) readVerification() else null
        val matched = readNullableBoolean()
        val original = readNullableBoolean()
        val parsed = readNullableBoolean()
        val count = readNullableInt()?.also { require(it >= 0) }
        val completed = readNullableBoolean()
        val traceCount = readInt().also { require(it in 0..MAX_TRACE_POINTS) }
        val trace = List(traceCount) {
            DownloadTracePoint(readLong(), readNullableLong(), readBoolean(), readBoolean())
        }
        return ProbePartialEvidence(
            protected, canBeSaved, declared, downloaded, summary, stored, source, target,
            matched, original, parsed, count, completed, trace,
        )
    }

    private fun DataOutputStream.writeOutcome(value: ProbeOutcome) {
        writeUTF(value.sampleKind.name)
        writeUTF(value.stage.name)
        writeUTF(value.status.name)
        writeUTF(value.failureReason.name)
        writeNullableBoolean(value.hasProtectedContent)
        writeNullableBoolean(value.canBeSaved)
        writeNullableBoolean(value.coldStateConfirmed)
        writeNullableBoolean(value.requestAccepted)
        writeNullableBoolean(value.downloadCompleted)
        writeNullableBoolean(value.originalFileSelected)
        writeNullableBoolean(value.mediaParsed)
        writeNullableBoolean(value.offlineOpened)
        writeNullableBoolean(value.restartStable)
        writeBoolean(value.retriesExhausted)
        writeBoolean(value.verification != null)
        value.verification?.let { writeVerification(it) }
    }

    private fun DataInputStream.readOutcome() = ProbeOutcome(
        sampleKind = ProbeSampleKind.valueOf(readUTF()),
        stage = ProbeStage.valueOf(readUTF()),
        status = ProbeOutcomeStatus.valueOf(readUTF()),
        failureReason = ProbeFailureReason.valueOf(readUTF()),
        hasProtectedContent = readNullableBoolean(),
        canBeSaved = readNullableBoolean(),
        coldStateConfirmed = readNullableBoolean(),
        requestAccepted = readNullableBoolean(),
        downloadCompleted = readNullableBoolean(),
        originalFileSelected = readNullableBoolean(),
        mediaParsed = readNullableBoolean(),
        offlineOpened = readNullableBoolean(),
        restartStable = readNullableBoolean(),
        retriesExhausted = readBoolean(),
        verification = if (readBoolean()) readVerification() else null,
    )

    private fun DataOutputStream.writeEvidence(value: ProbeEvidence) {
        writeNullableBoolean(value.protectedContent)
        writeNullableBoolean(value.canBeSaved)
        writeNullableLong(value.declaredSize)
        writeLong(value.downloadedSize)
        writeNullableString(value.mediaSummary)
        writeUTF(value.storedFile.uri)
        writeUTF(value.storedFile.displayName)
        writeUTF(value.storedFile.mimeType)
        writeLong(value.storedFile.byteCount)
        writeVerification(value.sourceVerification)
        writeVerification(value.verification)
        writeBoolean(value.sourceMatchesTarget)
        writeBoolean(value.originalFileSelected)
        writeBoolean(value.mediaParsed)
        writeInt(value.telegramFileCount)
        writeBoolean(value.isDownloadingCompleted)
        writeInt(value.downloadTrace.size)
        value.downloadTrace.forEach {
            writeLong(it.downloadedSize)
            writeNullableLong(it.expectedSize)
            writeBoolean(it.active)
            writeBoolean(it.completed)
        }
    }

    private fun DataInputStream.readEvidence(): ProbeEvidence {
        val protected = readNullableBoolean()
        val canBeSaved = readNullableBoolean()
        val declared = readNullableLong()
        val downloaded = readLong()
        val summary = readNullableString()
        val file = StoredProbeFile(readUTF(), readUTF(), readUTF(), readLong())
        val source = readVerification()
        val target = readVerification()
        val sourceMatches = readBoolean()
        val original = readBoolean()
        val parsed = readBoolean()
        val fileCount = readInt().also { require(it >= 0) }
        val completed = readBoolean()
        val traceCount = readInt().also { require(it in 0..MAX_TRACE_POINTS) }
        val trace = List(traceCount) {
            DownloadTracePoint(readLong(), readNullableLong(), readBoolean(), readBoolean())
        }
        return ProbeEvidence(
            protected,
            canBeSaved,
            declared,
            downloaded,
            summary,
            file,
            source,
            target,
            sourceMatches,
            original,
            parsed,
            fileCount,
            completed,
            trace,
        )
    }

    private fun DataOutputStream.writeVerification(value: MediaVerification) {
        writeLong(value.byteLength)
        writeUTF(value.sha256)
        writeNullableLong(value.expectedSize)
        writeBoolean(value.structural != null)
        value.structural?.let {
            writeUTF(it.kind.name)
            writeBoolean(it.isValid)
            writeNullableInt(it.width)
            writeNullableInt(it.height)
            writeNullableLong(it.durationMillis)
            writeNullableLong(it.tailSampleTimeMillis)
            writeBoolean(it.decodedTailFrame)
            writeNullableString(it.failure?.name)
        }
    }

    private fun DataInputStream.readVerification(): MediaVerification {
        val length = readLong()
        val sha = readUTF()
        val expected = readNullableLong()
        val structural = if (readBoolean()) {
            StructuralMediaVerification(
                kind = MediaStructureKind.valueOf(readUTF()),
                isValid = readBoolean(),
                width = readNullableInt(),
                height = readNullableInt(),
                durationMillis = readNullableLong(),
                tailSampleTimeMillis = readNullableLong(),
                decodedTailFrame = readBoolean(),
                failure = readNullableString()?.let(MediaStructureFailure::valueOf),
            )
        } else {
            null
        }
        return MediaVerification(length, sha, expected, structural)
    }

    private fun DataOutputStream.writeNullableBoolean(value: Boolean?) {
        writeByte(when (value) { null -> 0; false -> 1; true -> 2 })
    }
    private fun DataInputStream.readNullableBoolean(): Boolean? = when (readByte().toInt()) {
        0 -> null; 1 -> false; 2 -> true; else -> error("invalid nullable boolean")
    }
    private fun DataOutputStream.writeNullableLong(value: Long?) {
        writeBoolean(value != null)
        value?.let(::writeLong)
    }
    private fun DataInputStream.readNullableLong(): Long? = if (readBoolean()) readLong() else null
    private fun DataOutputStream.writeNullableInt(value: Int?) {
        writeBoolean(value != null)
        value?.let(::writeInt)
    }
    private fun DataInputStream.readNullableInt(): Int? = if (readBoolean()) readInt() else null
    private fun DataOutputStream.writeNullableString(value: String?) {
        writeBoolean(value != null)
        value?.let(::writeUTF)
    }
    private fun DataInputStream.readNullableString(): String? = if (readBoolean()) readUTF() else null

    private companion object {
        const val FILE_NAME = "gate-c-session.json"
        const val LOAD_PROOF_FILE_NAME = "gate-c-session.load-proof.json"
        const val FORMAT_VERSION = 3
        const val MAX_RECORDS = 10_000
        const val MAX_TRACE_POINTS = 256
        const val ENVELOPE_PREFIX = "{\"version\":$FORMAT_VERSION,\"payload\":\""
        const val ENVELOPE_SUFFIX = "\"}"
    }
}
