package com.wangzexiang.quncang.export

import java.io.BufferedWriter
import java.io.BufferedReader
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.io.InputStream
import java.io.InputStreamReader
import java.io.OutputStream
import java.io.OutputStreamWriter
import java.nio.ByteBuffer
import java.nio.charset.CodingErrorAction
import java.time.Instant
import java.time.ZoneOffset
import java.time.format.DateTimeFormatter
import java.util.Locale
import java.util.PriorityQueue
import com.google.gson.Strictness
import com.google.gson.stream.JsonReader as GsonJsonReader
import com.google.gson.stream.JsonToken
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.longOrNull

const val MANIFEST_ENTRY_NAME = "manifest.json"

enum class AcquisitionEngine { TDLIB, GOTD }
enum class ManifestItemStatus { EXPORTED, PARTIAL, MISSING, FAILED }
enum class ArchiveResultStatus { COMPLETE, PARTIAL }

data class ManifestRecord(
    val chatId: String,
    val chatTitle: String,
    val messageId: String,
    val sentAtEpochSeconds: Long,
    val senderId: String,
    val senderDisplayName: String,
    val senderKind: String,
    val text: String?,
    val caption: String?,
    val mediaType: String?,
    val originalFileName: String?,
    val mimeType: String?,
    val declaredBytes: Long?,
    val actualBytes: Long?,
    val sha256: String?,
    val artifactEntryName: String?,
    val acquisitionEngine: AcquisitionEngine,
    val status: ManifestItemStatus,
    val failureReason: String?,
) {
    init {
        requireCanonicalLong(messageId, "Manifest message ID")
        listOf(chatId, chatTitle, senderId, senderDisplayName, senderKind).forEach {
            requireWellFormedUtf16(it, "Manifest string")
        }
        listOf(text, caption, mediaType, originalFileName, mimeType, artifactEntryName, failureReason).forEach {
            it?.let { value -> requireWellFormedUtf16(value, "Manifest string") }
        }
        require(chatId.isNotBlank() && senderId.isNotBlank() && senderKind.isNotBlank())
        require(sentAtEpochSeconds in 0..253_402_300_799L)
        require(declaredBytes == null || declaredBytes >= 0)
        require(actualBytes == null || actualBytes >= 0)
        require(sha256 == null || sha256.matches(SHA256))
        artifactEntryName?.let(ZipEntryName::validate)
        if (mediaType == null) {
            require(originalFileName == null && mimeType == null && declaredBytes == null && actualBytes == null && sha256 == null && artifactEntryName == null)
            require(text != null || caption != null) { "A text-only record must preserve text or caption" }
        } else {
            require(mediaType.isNotBlank() && !mimeType.isNullOrBlank())
            val hasAnyReceipt = actualBytes != null || sha256 != null || artifactEntryName != null
            val hasCompleteReceipt = actualBytes != null && sha256 != null && artifactEntryName != null
            require(!hasAnyReceipt || hasCompleteReceipt) { "Media receipt fields must be all present or all absent" }
        }
        if (status == ManifestItemStatus.EXPORTED) {
            require(failureReason == null)
            if (mediaType != null) require(actualBytes != null && sha256 != null && artifactEntryName != null)
        } else {
            require(!failureReason.isNullOrBlank())
        }
        if (status == ManifestItemStatus.MISSING || status == ManifestItemStatus.FAILED) {
            require(actualBytes == null && sha256 == null && artifactEntryName == null)
        }
    }

    override fun toString(): String =
        "ManifestRecord(identity=<redacted>, content=<redacted>, engine=$acquisitionEngine, status=$status, failure=<redacted>)"

    internal val numericMessageId: Long get() = messageId.toLong()
}

class ArchiveManifest(
    artifacts: List<ArtifactReceipt>,
    records: List<ManifestRecord>,
    val resultStatus: ArchiveResultStatus,
) {
    val artifacts: List<ArtifactReceipt> = immutableSnapshot(artifacts)
    val records: List<ManifestRecord> = immutableSnapshot(records)
    val expectedZipEntryCount: Int get() = Math.addExact(artifacts.size, 1)

    init {
        require(records.isNotEmpty()) { "A manifest must contain at least one message/media record" }
        require(this.artifacts == this.artifacts.sortedWith(MANIFEST_ARTIFACT_COMPARATOR)) {
            "Manifest artifacts are not in canonical entry-name order"
        }
        require(this.records == this.records.sortedWith(MANIFEST_RECORD_COMPARATOR)) {
            "Manifest records are not in canonical chronological/numeric message order"
        }
        require(artifacts.none { it.entryName == MANIFEST_ENTRY_NAME }) { "Manifest must exclude itself" }
        require(artifacts.map { ZipEntryName.collisionKey(it.entryName) }.distinct().size == artifacts.size)
        val artifactNames = artifacts.mapTo(mutableSetOf(), ArtifactReceipt::entryName)
        val artifactsByName = artifacts.associateBy(ArtifactReceipt::entryName)
        val recordIdentities = mutableSetOf<String>()
        val referencedArtifacts = mutableSetOf<String>()
        records.forEach { record ->
            val recordIdentity = listOf(
                record.chatId,
                record.messageId,
                record.artifactEntryName ?: if (record.mediaType == null) {
                    "<text>"
                } else {
                    "<media>:${record.mediaType}:${record.originalFileName}:${record.mimeType}"
                },
            ).joinToString("\u0000")
            require(recordIdentities.add(recordIdentity)) { "Duplicate manifest message/media record" }
            record.artifactEntryName?.let { entryName ->
                val artifact = requireNotNull(artifactsByName[entryName]) {
                    "Manifest record references an unlisted artifact"
                }
                require(referencedArtifacts.add(entryName)) { "An artifact receipt must belong to exactly one media record" }
                require(record.actualBytes == artifact.byteLength && record.sha256 == artifact.sha256) {
                    "Manifest record does not match its artifact receipt"
                }
            }
        }
        val containsIncomplete = records.any { it.status != ManifestItemStatus.EXPORTED }
        require((resultStatus == ArchiveResultStatus.PARTIAL) == containsIncomplete) {
            "Archive result status does not match item statuses"
        }
    }

    override fun toString(): String =
        "ArchiveManifest(artifacts=${artifacts.size}, records=${records.size}, resultStatus=$resultStatus)"

    override fun equals(other: Any?): Boolean = other is ArchiveManifest &&
        artifacts == other.artifacts && records == other.records && resultStatus == other.resultStatus

    override fun hashCode(): Int = 31 * (31 * artifacts.hashCode() + records.hashCode()) + resultStatus.hashCode()
}

internal val MANIFEST_RECORD_COMPARATOR: Comparator<ManifestRecord> =
    compareBy<ManifestRecord> { it.sentAtEpochSeconds }
        .thenBy { it.numericMessageId }
        .thenBy { it.artifactEntryName ?: "" }

internal val MANIFEST_ARTIFACT_COMPARATOR: Comparator<ArtifactReceipt> =
    compareBy<ArtifactReceipt> { ZipEntryName.collisionKey(it.entryName) }.thenBy { it.entryName }

class ManifestWriter {
    fun create(
        artifacts: Collection<ArtifactReceipt>,
        records: Collection<ManifestRecord>,
    ): ArchiveManifest {
        val sortedArtifacts = artifacts.sortedWith(MANIFEST_ARTIFACT_COMPARATOR)
        val stableRecords = records.sortedWith(MANIFEST_RECORD_COMPARATOR)
        val status = if (stableRecords.any { it.status != ManifestItemStatus.EXPORTED }) {
            ArchiveResultStatus.PARTIAL
        } else ArchiveResultStatus.COMPLETE
        return ArchiveManifest(sortedArtifacts, stableRecords, status)
    }

    fun write(
        manifest: ArchiveManifest,
        output: OutputStream,
        entryName: String = MANIFEST_ENTRY_NAME,
    ): ArtifactReceipt {
        require(entryName == MANIFEST_ENTRY_NAME)
        val sink = DigestSink(entryName, output)
        val writer = BufferedWriter(OutputStreamWriter(sink, Charsets.UTF_8))
        writer.write("{\"schema_version\":"); writer.jsonString(EXPORT_SCHEMA_V1)
        writer.write(",\"result_status\":"); writer.jsonString(manifest.resultStatus.wireName())
        writer.write(",\"manifest_self_excluded\":true")
        writer.write(",\"entry_count_excluding_manifest\":${manifest.artifacts.size}")
        writer.write(",\"expected_zip_entry_count\":${manifest.expectedZipEntryCount}")
        writer.write(",\"artifacts\":[")
        manifest.artifacts.forEachIndexed { index, receipt ->
            if (index > 0) writer.write(','.code)
            writer.write("{\"entry_name\":"); writer.jsonString(receipt.entryName)
            writer.write(",\"byte_length\":${receipt.byteLength},\"sha256\":")
            writer.jsonString(receipt.sha256); writer.write('}'.code)
        }
        writer.write("],\"records\":[")
        manifest.records.forEachIndexed { index, record ->
            if (index > 0) writer.write(','.code)
            writer.record(record)
        }
        writer.write("]}"); writer.flush()
        return sink.finish()
    }

    /**
     * Writes the production manifest without materialising either array. Both sources are
     * single-use and must already be in canonical order. The explicit counts are checked while
     * writing so a truncated Room cursor can never produce a self-consistent looking header.
     */
    fun writeStreaming(
        source: StreamingManifestSource,
        output: OutputStream,
        entryName: String = MANIFEST_ENTRY_NAME,
        checkpoint: () -> Unit = {},
    ): ArtifactReceipt {
        require(entryName == MANIFEST_ENTRY_NAME)
        require(source.artifactCount >= 0 && source.recordCount > 0)
        val sink = DigestSink(entryName, output)
        val writer = BufferedWriter(OutputStreamWriter(sink, Charsets.UTF_8))
        writer.write("{\"schema_version\":"); writer.jsonString(EXPORT_SCHEMA_V1)
        writer.write(",\"result_status\":"); writer.jsonString(source.resultStatus.wireName())
        writer.write(",\"manifest_self_excluded\":true")
        writer.write(",\"entry_count_excluding_manifest\":${source.artifactCount}")
        writer.write(",\"expected_zip_entry_count\":${Math.addExact(source.artifactCount, 1)}")
        writer.write(",\"artifacts\":[")
        var artifactsWritten = 0L
        var previousArtifact: ArtifactReceipt? = null
        source.artifacts().forEach { receipt ->
            checkpoint()
            previousArtifact?.let { previous ->
                require(MANIFEST_ARTIFACT_COMPARATOR.compare(previous, receipt) < 0) {
                    "Manifest artifacts are not in unique canonical order"
                }
            }
            require(receipt.entryName != MANIFEST_ENTRY_NAME)
            if (artifactsWritten > 0) writer.write(','.code)
            writer.write("{\"entry_name\":"); writer.jsonString(receipt.entryName)
            writer.write(",\"byte_length\":${receipt.byteLength},\"sha256\":")
            writer.jsonString(receipt.sha256); writer.write('}'.code)
            artifactsWritten = Math.addExact(artifactsWritten, 1)
            require(artifactsWritten <= source.artifactCount) { "Manifest artifact source exceeded its declared count" }
            previousArtifact = receipt
        }
        require(artifactsWritten == source.artifactCount) { "Manifest artifact source ended before its declared count" }
        writer.write("],\"records\":[")
        var recordsWritten = 0L
        var previousRecord: ManifestRecord? = null
        var containsIncomplete = false
        source.records().forEach { record ->
            checkpoint()
            previousRecord?.let { previous ->
                require(MANIFEST_RECORD_COMPARATOR.compare(previous, record) <= 0) {
                    "Manifest records are not in canonical order"
                }
            }
            if (recordsWritten > 0) writer.write(','.code)
            writer.record(record)
            recordsWritten = Math.addExact(recordsWritten, 1)
            require(recordsWritten <= source.recordCount) { "Manifest record source exceeded its declared count" }
            containsIncomplete = containsIncomplete || record.status != ManifestItemStatus.EXPORTED
            previousRecord = record
        }
        require(recordsWritten == source.recordCount) { "Manifest record source ended before its declared count" }
        require((source.resultStatus == ArchiveResultStatus.PARTIAL) == containsIncomplete) {
            "Archive result status does not match item statuses"
        }
        writer.write("]}"); writer.flush()
        return sink.finish()
    }

    private fun BufferedWriter.record(value: ManifestRecord) {
        write("{\"chat_id\":"); jsonString(value.chatId)
        write(",\"chat_title\":"); jsonString(value.chatTitle)
        write(",\"message_id\":"); jsonString(value.messageId)
        write(",\"sent_at\":"); jsonString(TIMESTAMP.format(Instant.ofEpochSecond(value.sentAtEpochSeconds)))
        write(",\"sender_id\":"); jsonString(value.senderId)
        write(",\"sender_display_name\":"); jsonString(value.senderDisplayName)
        write(",\"sender_kind\":"); jsonString(value.senderKind)
        write(",\"text\":"); jsonString(value.text)
        write(",\"caption\":"); jsonString(value.caption)
        write(",\"media_type\":"); jsonString(value.mediaType)
        write(",\"original_file_name\":"); jsonString(value.originalFileName)
        write(",\"mime_type\":"); jsonString(value.mimeType)
        write(",\"declared_bytes\":"); write(value.declaredBytes?.toString() ?: "null")
        write(",\"actual_bytes\":"); write(value.actualBytes?.toString() ?: "null")
        write(",\"sha256\":"); jsonString(value.sha256)
        write(",\"artifact_entry_name\":"); jsonString(value.artifactEntryName)
        write(",\"acquisition_engine\":"); jsonString(value.acquisitionEngine.wireName())
        write(",\"status\":"); jsonString(value.status.wireName())
        write(",\"failure_reason\":"); jsonString(value.failureReason)
        write('}'.code)
    }

    private companion object {
        val TIMESTAMP: DateTimeFormatter = DateTimeFormatter.ISO_INSTANT.withZone(ZoneOffset.UTC)
    }
}

/** Factories deliberately make a second iteration impossible to do accidentally. */
class StreamingManifestSource(
    val artifactCount: Long,
    val recordCount: Long,
    val resultStatus: ArchiveResultStatus,
    val artifacts: () -> Sequence<ArtifactReceipt>,
    val records: () -> Sequence<ManifestRecord>,
)

data class StreamingManifestSummary(
    val artifactCount: Long,
    val recordCount: Long,
    val resultStatus: ArchiveResultStatus,
) {
    val expectedZipEntryCount: Long get() = Math.addExact(artifactCount, 1)
}

class ManifestReader(
    private val maximumBytes: Int = 32 * 1024 * 1024,
    private val maximumDepth: Int = MAX_EXPORT_JSON_DEPTH,
) {
    init { require(maximumBytes > 0 && maximumDepth > 0) }

    fun read(bytes: ByteArray): ArchiveManifest {
        require(bytes.size <= maximumBytes) { "Manifest exceeds the configured size limit" }
        val text = Charsets.UTF_8.newDecoder()
            .onMalformedInput(CodingErrorAction.REPORT)
            .onUnmappableCharacter(CodingErrorAction.REPORT)
            .decode(ByteBuffer.wrap(bytes)).toString()
        requireNoDuplicateJsonKeys(text, maximumDepth)
        val root = Json.parseToJsonElement(text).jsonObject
        root.requireExactKeys(ROOT_KEYS)
        require(root.requiredString("schema_version") == EXPORT_SCHEMA_V1)
        require(root.requiredBoolean("manifest_self_excluded"))
        val artifacts = root.requiredArray("artifacts").map { element ->
            val item = element.jsonObject.also { it.requireExactKeys(ARTIFACT_KEYS) }
            ArtifactReceipt(item.requiredString("entry_name"), item.requiredLong("byte_length"), item.requiredString("sha256"))
        }
        val records = root.requiredArray("records").map { element -> parseRecord(element.jsonObject) }
        val status = root.requiredString("result_status").enumWire<ArchiveResultStatus>()
        val manifest = ArchiveManifest(artifacts, records, status)
        require(root.requiredLong("entry_count_excluding_manifest") == artifacts.size.toLong())
        require(root.requiredLong("expected_zip_entry_count") == manifest.expectedZipEntryCount.toLong())
        return manifest
    }

    private fun parseRecord(item: JsonObject): ManifestRecord {
        item.requireExactKeys(RECORD_KEYS)
        val sentAtText = item.requiredString("sent_at")
        val instant = Instant.parse(sentAtText)
        require(TIMESTAMP.format(Instant.ofEpochSecond(instant.epochSecond)) == sentAtText) {
            "Manifest timestamp must be canonical UTC whole-second ISO-8601"
        }
        val sentAt = instant.epochSecond
        return ManifestRecord(
            chatId = item.requiredString("chat_id"), chatTitle = item.requiredString("chat_title"),
            messageId = item.requiredString("message_id"), sentAtEpochSeconds = sentAt,
            senderId = item.requiredString("sender_id"), senderDisplayName = item.requiredString("sender_display_name"),
            senderKind = item.requiredString("sender_kind"), text = item.nullableString("text"),
            caption = item.nullableString("caption"), mediaType = item.nullableString("media_type"),
            originalFileName = item.nullableString("original_file_name"), mimeType = item.nullableString("mime_type"),
            declaredBytes = item.nullableLong("declared_bytes"), actualBytes = item.nullableLong("actual_bytes"),
            sha256 = item.nullableString("sha256"), artifactEntryName = item.nullableString("artifact_entry_name"),
            acquisitionEngine = item.requiredString("acquisition_engine").enumWire(),
            status = item.requiredString("status").enumWire(), failureReason = item.nullableString("failure_reason"),
        )
    }

    private companion object {
        val TIMESTAMP: DateTimeFormatter = DateTimeFormatter.ISO_INSTANT.withZone(ZoneOffset.UTC)
        val ROOT_KEYS = setOf("schema_version", "result_status", "manifest_self_excluded", "entry_count_excluding_manifest", "expected_zip_entry_count", "artifacts", "records")
        val ARTIFACT_KEYS = setOf("entry_name", "byte_length", "sha256")
        val RECORD_KEYS = setOf(
            "chat_id", "chat_title", "message_id", "sent_at", "sender_id", "sender_display_name", "sender_kind",
            "text", "caption", "media_type", "original_file_name", "mime_type", "declared_bytes", "actual_bytes",
            "sha256", "artifact_entry_name", "acquisition_engine", "status", "failure_reason",
        )
    }
}

/**
 * Strict pull reader used by production verification. It never builds a JSON DOM or retains the
 * records array. Cross-record uniqueness and media-receipt reconciliation are performed by a
 * bounded external sort in an app-private scratch directory.
 */
class StreamingManifestReader(
    private val maximumBytes: Long = 2L * 1024 * 1024 * 1024,
    private val sortChunkRows: Int = 1_024,
) {
    init { require(maximumBytes > 0 && sortChunkRows > 0) }

    fun read(
        input: InputStream,
        expectedBytes: Long,
        scratchDirectory: File? = null,
        onArtifact: (ArtifactReceipt) -> Unit = {},
        onRecord: (ManifestRecord) -> Unit = {},
    ): StreamingManifestSummary {
        require(expectedBytes in 1..maximumBytes) { "Manifest exceeds the configured size limit" }
        val ownedScratch = scratchDirectory == null
        var scratch: File? = null
        val temporary = mutableListOf<File>()
        try {
            val workingScratch = scratchDirectory
                ?: java.nio.file.Files.createTempDirectory("telegram-manifest-").toFile()
            scratch = workingScratch
            require(workingScratch.mkdirs() || workingScratch.isDirectory)
            require(!java.nio.file.Files.isSymbolicLink(workingScratch.toPath())) {
                "Manifest scratch must not be a symbolic link"
            }
            val artifactIndex = workingScratch.secureTempFile("artifacts-", ".idx").also(temporary::add)
            val referenceIndex = workingScratch.secureTempFile("references-", ".idx").also(temporary::add)
            val identityIndex = workingScratch.secureTempFile("identities-", ".idx").also(temporary::add)
            val sortedReferences = workingScratch.secureTempFile("references-sorted-", ".idx").also(temporary::add)
            val sortedIdentities = workingScratch.secureTempFile("identities-sorted-", ".idx").also(temporary::add)
            val bounded = ExactLengthInputStream(input, expectedBytes, maximumBytes)
            val decoder = Charsets.UTF_8.newDecoder()
                .onMalformedInput(CodingErrorAction.REPORT)
                .onUnmappableCharacter(CodingErrorAction.REPORT)
            val reader = GsonJsonReader(InputStreamReader(bounded, decoder)).apply {
                strictness = Strictness.STRICT
            }
            var artifactCount = 0L
            var recordCount = 0L
            var previousArtifact: ArtifactReceipt? = null
            var previousRecord: ManifestRecord? = null
            var containsIncomplete = false
            BufferedWriter(OutputStreamWriter(FileOutputStream(artifactIndex), Charsets.UTF_8)).use { artifactsOut ->
                BufferedWriter(OutputStreamWriter(FileOutputStream(referenceIndex), Charsets.UTF_8)).use { referencesOut ->
                    BufferedWriter(OutputStreamWriter(FileOutputStream(identityIndex), Charsets.UTF_8)).use { identitiesOut ->
                        reader.beginObject()
                        reader.expectName("schema_version"); require(reader.strictString() == EXPORT_SCHEMA_V1)
                        reader.expectName("result_status")
                        val resultStatus = reader.strictString().enumWire<ArchiveResultStatus>()
                        reader.expectName("manifest_self_excluded"); require(reader.nextBoolean())
                        reader.expectName("entry_count_excluding_manifest")
                        val declaredArtifactCount = reader.strictNonNegativeLong()
                        reader.expectName("expected_zip_entry_count")
                        val declaredZipCount = reader.strictNonNegativeLong()
                        require(declaredZipCount == Math.addExact(declaredArtifactCount, 1))
                        reader.expectName("artifacts"); reader.beginArray()
                        while (reader.hasNext()) {
                            val receipt = reader.readArtifact()
                            previousArtifact?.let { previous ->
                                require(MANIFEST_ARTIFACT_COMPARATOR.compare(previous, receipt) < 0) {
                                    "Manifest artifacts are not in unique canonical order"
                                }
                            }
                            require(receipt.entryName != MANIFEST_ENTRY_NAME)
                            artifactsOut.write(receipt.indexLine()); artifactsOut.newLine()
                            invokeManifestCallback { onArtifact(receipt) }
                            artifactCount = Math.addExact(artifactCount, 1)
                            require(artifactCount <= declaredArtifactCount)
                            previousArtifact = receipt
                        }
                        reader.endArray()
                        require(artifactCount == declaredArtifactCount)
                        reader.expectName("records"); reader.beginArray()
                        while (reader.hasNext()) {
                            val record = reader.readRecord()
                            previousRecord?.let { previous ->
                                require(MANIFEST_RECORD_COMPARATOR.compare(previous, record) <= 0) {
                                    "Manifest records are not in canonical order"
                                }
                            }
                            identitiesOut.write(record.identityDigest()); identitiesOut.newLine()
                            record.artifactEntryName?.let { entryName ->
                                referencesOut.write(ArtifactReceipt(
                                    entryName,
                                    requireNotNull(record.actualBytes),
                                    requireNotNull(record.sha256),
                                ).indexLine())
                                referencesOut.newLine()
                            }
                            invokeManifestCallback { onRecord(record) }
                            containsIncomplete = containsIncomplete || record.status != ManifestItemStatus.EXPORTED
                            recordCount = Math.addExact(recordCount, 1)
                            previousRecord = record
                        }
                        reader.endArray(); reader.endObject()
                        require(reader.peek() == JsonToken.END_DOCUMENT) { "Trailing JSON content" }
                        require(recordCount > 0) { "A manifest must contain at least one record" }
                        require((resultStatus == ArchiveResultStatus.PARTIAL) == containsIncomplete)
                        bounded.requireExactEnd()
                        artifactsOut.flush(); referencesOut.flush(); identitiesOut.flush()
                        LineExternalSorter(sortChunkRows).sort(referenceIndex, sortedReferences, workingScratch)
                        LineExternalSorter(sortChunkRows).sort(identityIndex, sortedIdentities, workingScratch)
                        requireNoAdjacentDuplicate(sortedIdentities, "Duplicate manifest message/media record")
                        reconcileReferences(artifactIndex, sortedReferences)
                        return StreamingManifestSummary(artifactCount, recordCount, resultStatus)
                    }
                }
            }
        } catch (error: ManifestCallbackException) {
            throw error.callbackFailure
        } catch (error: IllegalArgumentException) {
            throw error
        } finally {
            temporary.forEach(File::delete)
            if (ownedScratch) scratch?.deleteRecursively()
        }
    }

    private inline fun invokeManifestCallback(block: () -> Unit) {
        try {
            block()
        } catch (error: Throwable) {
            throw ManifestCallbackException(error)
        }
    }

    /** Keeps consumer-side SAF failures distinct from malformed-manifest failures. */
    private class ManifestCallbackException(val callbackFailure: Throwable) : RuntimeException(callbackFailure)

    private fun reconcileReferences(artifactFile: File, referenceFile: File) {
        artifactFile.bufferedReader().use { artifacts ->
            referenceFile.bufferedReader().use { references ->
                var artifact = artifacts.readLine()
                var previousReference: String? = null
                while (true) {
                    val reference = references.readLine() ?: break
                    val key = reference.indexKey()
                    require(previousReference?.indexKey() != key) {
                        "An artifact receipt must belong to exactly one media record"
                    }
                    while (artifact != null && artifact.indexKey() < key) artifact = artifacts.readLine()
                    require(artifact == reference) { "Manifest record does not match its artifact receipt" }
                    previousReference = reference
                }
            }
        }
    }

    private fun requireNoAdjacentDuplicate(file: File, message: String) {
        file.bufferedReader().use { reader ->
            var previous: String? = null
            while (true) {
                val current = reader.readLine() ?: return
                require(current != previous) { message }
                previous = current
            }
        }
    }
}

private fun GsonJsonReader.expectName(expected: String) {
    require(peek() == JsonToken.NAME && nextName() == expected) { "Manifest contains missing, duplicate, reordered, or unknown fields" }
}

private fun GsonJsonReader.strictString(): String {
    require(peek() == JsonToken.STRING) { "Manifest field is not a string" }
    return requireWellFormedUtf16(nextString(), "Manifest string")
}

private fun GsonJsonReader.nullableString(): String? = when (peek()) {
    JsonToken.NULL -> { nextNull(); null }
    JsonToken.STRING -> strictString()
    else -> throw IllegalArgumentException("Manifest field is not a nullable string")
}

private fun GsonJsonReader.strictNonNegativeLong(): Long {
    require(peek() == JsonToken.NUMBER) { "Manifest field is not an integer" }
    val spelling = nextString()
    require(spelling == "0" || (spelling.firstOrNull() in '1'..'9' && spelling.all(Char::isDigit))) {
        "Manifest integer is not canonical"
    }
    return spelling.toLongOrNull() ?: throw IllegalArgumentException("Manifest integer is outside the supported range")
}

private fun GsonJsonReader.nullableLong(): Long? = when (peek()) {
    JsonToken.NULL -> { nextNull(); null }
    JsonToken.NUMBER -> strictNonNegativeLong()
    else -> throw IllegalArgumentException("Manifest field is not a nullable integer")
}

private fun GsonJsonReader.readArtifact(): ArtifactReceipt {
    beginObject()
    expectName("entry_name"); val name = strictString()
    expectName("byte_length"); val bytes = strictNonNegativeLong()
    expectName("sha256"); val sha = strictString()
    endObject()
    return ArtifactReceipt(name, bytes, sha)
}

private fun GsonJsonReader.readRecord(): ManifestRecord {
    beginObject()
    expectName("chat_id"); val chatId = strictString()
    expectName("chat_title"); val chatTitle = strictString()
    expectName("message_id"); val messageId = strictString()
    expectName("sent_at"); val sentAtText = strictString()
    val instant = Instant.parse(sentAtText)
    require(STREAM_TIMESTAMP.format(Instant.ofEpochSecond(instant.epochSecond)) == sentAtText) {
        "Manifest timestamp must be canonical UTC whole-second ISO-8601"
    }
    expectName("sender_id"); val senderId = strictString()
    expectName("sender_display_name"); val senderDisplayName = strictString()
    expectName("sender_kind"); val senderKind = strictString()
    expectName("text"); val text = nullableString()
    expectName("caption"); val caption = nullableString()
    expectName("media_type"); val mediaType = nullableString()
    expectName("original_file_name"); val originalFileName = nullableString()
    expectName("mime_type"); val mimeType = nullableString()
    expectName("declared_bytes"); val declaredBytes = nullableLong()
    expectName("actual_bytes"); val actualBytes = nullableLong()
    expectName("sha256"); val sha = nullableString()
    expectName("artifact_entry_name"); val artifactEntryName = nullableString()
    expectName("acquisition_engine"); val engine = strictString().enumWire<AcquisitionEngine>()
    expectName("status"); val status = strictString().enumWire<ManifestItemStatus>()
    expectName("failure_reason"); val failureReason = nullableString()
    endObject()
    return ManifestRecord(
        chatId, chatTitle, messageId, instant.epochSecond, senderId, senderDisplayName, senderKind,
        text, caption, mediaType, originalFileName, mimeType, declaredBytes, actualBytes, sha,
        artifactEntryName, engine, status, failureReason,
    )
}

private val STREAM_TIMESTAMP: DateTimeFormatter = DateTimeFormatter.ISO_INSTANT.withZone(ZoneOffset.UTC)

private fun ArtifactReceipt.indexLine(): String =
    "${ZipEntryName.collisionKey(entryName)}\t${java.util.Base64.getUrlEncoder().withoutPadding().encodeToString(entryName.toByteArray(Charsets.UTF_8))}\t$byteLength\t$sha256"

private fun String.indexKey(): String {
    val first = indexOf('\t')
    val second = indexOf('\t', first + 1)
    require(first > 0 && second > first)
    return substring(0, second)
}

private fun ManifestRecord.identityDigest(): String {
    val digest = java.security.MessageDigest.getInstance("SHA-256")
    listOf(
        chatId,
        messageId,
        artifactEntryName ?: if (mediaType == null) "<text>" else "<media>:$mediaType:$originalFileName:$mimeType",
    ).forEach { part ->
        val bytes = part.toByteArray(Charsets.UTF_8)
        digest.update(ByteBuffer.allocate(4).putInt(bytes.size).array()); digest.update(bytes)
    }
    return digest.digest().joinToString("") { "%02x".format(it) }
}

private class ExactLengthInputStream(
    private val delegate: InputStream,
    private val expectedBytes: Long,
    private val maximumBytes: Long,
) : InputStream() {
    private var count = 0L
    override fun read(): Int {
        val value = delegate.read()
        if (value >= 0) advance(1)
        return value
    }
    override fun read(buffer: ByteArray, offset: Int, length: Int): Int {
        val read = delegate.read(buffer, offset, length)
        if (read > 0) advance(read.toLong())
        return read
    }
    private fun advance(delta: Long) {
        count = Math.addExact(count, delta)
        require(count <= expectedBytes && count <= maximumBytes) { "Manifest exceeds its declared or configured size" }
    }
    fun requireExactEnd() {
        require(count == expectedBytes) { "Manifest ended before its declared size" }
        require(delegate.read() < 0) { "Manifest contains bytes beyond its declared size" }
    }
}

internal class LineExternalSorter(
    private val chunkRows: Int,
    private val mergeFanIn: Int = 16,
    private val openReader: (File) -> BufferedReader = { it.bufferedReader() },
) {
    init { require(chunkRows > 0 && mergeFanIn >= 2) }

    fun sort(input: File, output: File, scratch: File) {
        val temporary = mutableListOf<File>()
        try {
            var chunks = mutableListOf<File>()
            input.bufferedReader().use { reader ->
                while (true) {
                    val rows = ArrayList<String>(chunkRows)
                    repeat(chunkRows) { reader.readLine()?.let(rows::add) ?: return@repeat }
                    if (rows.isEmpty()) break
                    rows.sort()
                    val chunk = scratch.secureTempFile("sort-", ".chunk")
                    chunk.bufferedWriter().use { writer -> rows.forEach { writer.write(it); writer.newLine() } }
                    chunks += chunk
                    temporary += chunk
                    if (rows.size < chunkRows) break
                }
            }
            if (chunks.isEmpty()) {
                output.bufferedWriter().use { }
                return
            }
            while (chunks.size > mergeFanIn) {
                val next = mutableListOf<File>()
                chunks.chunked(mergeFanIn).forEach { group ->
                    val merged = scratch.secureTempFile("merge-", ".chunk")
                    temporary += merged
                    merge(group, merged)
                    next += merged
                }
                chunks = next
            }
            merge(chunks, output)
        } finally {
            temporary.forEach(File::delete)
        }
    }

    private fun merge(chunks: List<File>, output: File) = output.bufferedWriter().use { writer ->
        data class Head(val line: String, val index: Int)
        val readers = mutableListOf<BufferedReader>()
        var primaryFailure: Throwable? = null
        try {
            chunks.forEach { readers += openReader(it) }
            val queue = PriorityQueue<Head>(compareBy<Head> { it.line }.thenBy { it.index })
            readers.forEachIndexed { index, reader -> reader.readLine()?.let { queue += Head(it, index) } }
            while (queue.isNotEmpty()) {
                val head = queue.remove()
                writer.write(head.line); writer.newLine()
                readers[head.index].readLine()?.let { queue += Head(it, head.index) }
            }
        } catch (failure: Throwable) {
            primaryFailure = failure
            throw failure
        } finally {
            var closeFailure: Throwable? = null
            readers.forEach { reader ->
                try {
                    reader.close()
                } catch (failure: Throwable) {
                    primaryFailure?.addSuppressed(failure)
                        ?: closeFailure?.addSuppressed(failure)
                        ?: run { closeFailure = failure }
                }
            }
            closeFailure?.let { throw it }
        }
    }
}

private fun File.secureTempFile(prefix: String, suffix: String): File {
    val root = canonicalFile
    require(root.isDirectory && !java.nio.file.Files.isSymbolicLink(toPath()))
    val created = java.nio.file.Files.createTempFile(root.toPath(), prefix, suffix).toFile()
    return try {
        require(created.canonicalFile.parentFile == root)
        created
    } catch (failure: Throwable) {
        created.delete()
        throw failure
    }
}

private fun Enum<*>.wireName(): String = name.lowercase(Locale.ROOT)
private inline fun <reified T : Enum<T>> String.enumWire(): T =
    enumValues<T>().singleOrNull { it.wireName() == this }
        ?: throw IllegalArgumentException("Unsupported manifest enum value")

private fun JsonObject.requireExactKeys(expected: Set<String>) =
    require(keys == expected) { "Manifest contains missing or unknown fields" }

private fun JsonObject.requiredString(name: String): String {
    val value = (get(name) as? JsonPrimitive)?.takeIf(JsonPrimitive::isString)?.content
        ?: throw IllegalArgumentException("Manifest field is not a string")
    return requireWellFormedUtf16(value, "Manifest string")
}

private fun JsonObject.requiredLong(name: String): Long =
    (get(name) as? JsonPrimitive)?.takeUnless(JsonPrimitive::isString)?.longOrNull
        ?: throw IllegalArgumentException("Manifest field is not an integer")

private fun JsonObject.requiredBoolean(name: String): Boolean {
    val value = get(name) as? JsonPrimitive
    require(value != null && !value.isString && (value.content == "true" || value.content == "false"))
    return value.content == "true"
}

private fun JsonObject.requiredArray(name: String): JsonArray =
    get(name) as? JsonArray ?: throw IllegalArgumentException("Manifest field is not an array")

private fun JsonObject.nullableString(name: String): String? = when (val value = get(name)) {
    JsonNull -> null
    is JsonPrimitive -> value.takeIf(JsonPrimitive::isString)?.content?.let {
        requireWellFormedUtf16(it, "Manifest string")
    } ?: throw IllegalArgumentException("Manifest field is not a nullable string")
    else -> throw IllegalArgumentException("Manifest field is not a nullable string")
}

private fun JsonObject.nullableLong(name: String): Long? = when (val value = get(name)) {
    JsonNull -> null
    is JsonPrimitive -> value.takeUnless(JsonPrimitive::isString)?.longOrNull
        ?: throw IllegalArgumentException("Manifest field is not a nullable integer")
    else -> throw IllegalArgumentException("Manifest field is not a nullable integer")
}
