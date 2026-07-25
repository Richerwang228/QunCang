package com.wangzexiang.quncang.probe

import android.content.ContentResolver
import android.content.ContentValues
import android.net.Uri
import android.os.Environment
import android.provider.MediaStore
import com.wangzexiang.quncang.integrity.GateReport
import java.io.FilterOutputStream
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

interface MediaStoreResolver {
    fun insert(uri: Uri, values: ContentValues): Uri?
    fun openOutputStream(uri: Uri, mode: String): OutputStream?
    fun update(uri: Uri, values: ContentValues): Int
    fun delete(uri: Uri): Int
    fun openInputStream(uri: Uri): InputStream?
}

private class AndroidMediaStoreResolver(private val resolver: ContentResolver) : MediaStoreResolver {
    override fun insert(uri: Uri, values: ContentValues) = resolver.insert(uri, values)
    override fun openOutputStream(uri: Uri, mode: String) = resolver.openOutputStream(uri, mode)
    override fun update(uri: Uri, values: ContentValues) = resolver.update(uri, values, null, null)
    override fun delete(uri: Uri) = resolver.delete(uri, null, null)
    override fun openInputStream(uri: Uri) = resolver.openInputStream(uri)
}

class MediaStoreProbeTargetStore private constructor(
    private val resolver: MediaStoreResolver,
) : ProbeTargetStore {
    constructor(contentResolver: ContentResolver) : this(AndroidMediaStoreResolver(contentResolver))
    constructor(testResolver: MediaStoreResolver, @Suppress("UNUSED_PARAMETER") testOnly: Unit = Unit) :
        this(testResolver)
    override suspend fun write(
        displayName: String,
        mimeType: String,
        block: suspend (OutputStream) -> Unit,
    ): StoredProbeFile = withContext(Dispatchers.IO) {
        val safeName = displayName.replace(Regex("[^A-Za-z0-9._-]"), "_").take(120)
            .ifBlank { "gate-c-file" }
        val collection = MediaStore.Downloads.getContentUri(MediaStore.VOLUME_EXTERNAL_PRIMARY)
        val values = ContentValues().apply {
            put(MediaStore.MediaColumns.DISPLAY_NAME, safeName)
            put(MediaStore.MediaColumns.MIME_TYPE, mimeType)
            put(
                MediaStore.MediaColumns.RELATIVE_PATH,
                Environment.DIRECTORY_DOWNLOADS + "/QunCang/GateC",
            )
            put(MediaStore.MediaColumns.IS_PENDING, 1)
        }
        val uri = checkNotNull(resolver.insert(collection, values)) {
            "Unable to create MediaStore destination"
        }
        try {
            var count = 0L
            resolver.openOutputStream(uri, "w").use { raw ->
                checkNotNull(raw) { "Unable to open MediaStore destination" }
                val counting = object : FilterOutputStream(raw) {
                    override fun write(value: Int) {
                        out.write(value)
                        count++
                    }

                    override fun write(buffer: ByteArray, offset: Int, length: Int) {
                        out.write(buffer, offset, length)
                        count += length
                    }
                }
                block(counting)
                counting.flush()
            }
            val published = resolver.update(
                uri,
                ContentValues().apply { put(MediaStore.MediaColumns.IS_PENDING, 0) },
            )
            if (published != 1) throw IOException("Unable to publish MediaStore destination")
            StoredProbeFile(uri.toString(), safeName, mimeType, count)
        } catch (error: Throwable) {
            resolver.delete(uri)
            throw error
        }
    }

    override suspend fun open(file: StoredProbeFile): InputStream = withContext(Dispatchers.IO) {
        resolver.openInputStream(android.net.Uri.parse(file.uri))
            ?: throw IOException("Unable to reopen MediaStore destination")
    }

    override suspend fun delete(file: StoredProbeFile) = withContext(Dispatchers.IO) {
        resolver.delete(android.net.Uri.parse(file.uri))
        Unit
    }
}

fun interface ProbeReportExporter {
    suspend fun export(report: GateReport, attempts: List<ProbeRecord>): String
}

class MediaStoreProbeReportExporter(
    private val targetStore: ProbeTargetStore,
) : ProbeReportExporter {
    override suspend fun export(report: GateReport, attempts: List<ProbeRecord>): String {
        val reportJson = buildJson(report, attempts)
        return targetStore.write(
            displayName = "gate-c-report-${System.currentTimeMillis()}.json",
            mimeType = "application/json",
        ) { output -> output.write(reportJson.encodeToByteArray()) }.uri
    }

    /** Capability evidence only: never serialize Telegram links, IDs, local paths or content URIs. */
    private fun buildJson(report: GateReport, attempts: List<ProbeRecord>): String = buildString {
        append("{\n  \"schema_version\": 2,\n")
        append("  \"gate\": \"C\",\n")
        append("  \"decision\": \"").append(report.decision.name).append("\",\n")
        append("  \"reason\": \"").append(report.reason.name).append("\",\n")
        append("  \"required_sample_count\": ").append(report.requiredSampleCount).append(",\n")
        append("  \"stable_extension_count\": ").append(report.stableExtensionCount).append(",\n")
        append("  \"outcomes\": [")
        attempts.forEachIndexed { index, record ->
            val outcome = record.outcome
            val evidence = record.evidence
            val attemptEvidence = evidence?.asPartialEvidence() ?: record.partialEvidence
            if (index > 0) append(',')
            append("\n    {")
            append("\"sample_ref\":\"S").append(record.id.toString().padStart(3, '0')).append("\",")
            append("\"attempt_index\":").append(index + 1).append(',')
            if (attemptEvidence?.storedFile != null) {
                append("\"file_ref\":\"F").append(record.id.toString().padStart(3, '0')).append("\",")
            }
            append("\"sample\":\"").append(outcome.sampleKind.name).append("\",")
            append("\"stage\":\"").append(outcome.stage.name).append("\",")
            append("\"status\":\"").append(outcome.status.name).append("\",")
            append("\"failure_reason\":\"").append(outcome.failureReason.name).append("\",")
            append("\"has_protected_content\":").append(outcome.hasProtectedContent ?: "null").append(',')
            append("\"can_be_saved\":").append(outcome.canBeSaved ?: "null").append(',')
            append("\"cold_state_confirmed\":").append(outcome.coldStateConfirmed ?: "null").append(',')
            append("\"request_accepted\":").append(outcome.requestAccepted ?: "null").append(',')
            append("\"original_file_selected\":").append(outcome.originalFileSelected ?: "null").append(',')
            append("\"media_parsed\":").append(outcome.mediaParsed ?: "null").append(',')
            append("\"offline_opened\":").append(outcome.offlineOpened ?: "null").append(',')
            append("\"restart_stable\":").append(outcome.restartStable ?: "null").append(',')
            append("\"retries_exhausted\":").append(outcome.retriesExhausted).append(',')
            append("\"telegram_declared_size\":").append(attemptEvidence?.declaredSize ?: "null").append(',')
            append("\"media_summary\":")
                .append(attemptEvidence?.mediaSummary?.let { "\"${it.json()}\"" } ?: "null").append(',')
            append("\"telegram_file_count\":").append(attemptEvidence?.telegramFileCount ?: "null").append(',')
            append("\"download_completed\":")
                .append(attemptEvidence?.isDownloadingCompleted ?: outcome.downloadCompleted ?: "null").append(',')
            append("\"source_byte_length\":").append(attemptEvidence?.sourceVerification?.byteLength ?: "null").append(',')
            append("\"source_expected_size\":").append(attemptEvidence?.sourceVerification?.expectedSize ?: "null").append(',')
            append("\"source_sha256\":")
                .append(attemptEvidence?.sourceVerification?.sha256?.let { "\"${it.json()}\"" } ?: "null").append(',')
            append("\"source_structure_valid\":")
                .append(attemptEvidence?.sourceVerification?.structural?.isValid ?: "null").append(',')
            val targetVerification = attemptEvidence?.verification ?: outcome.verification
            append("\"target_byte_length\":").append(targetVerification?.byteLength ?: "null").append(',')
            append("\"target_expected_size\":").append(targetVerification?.expectedSize ?: "null").append(',')
            append("\"target_length_matches\":").append(targetVerification?.lengthMatches ?: "null").append(',')
            append("\"target_sha256\":")
                .append(targetVerification?.sha256?.let { "\"${it.json()}\"" } ?: "null").append(',')
            append("\"target_structure_kind\":")
                .append(targetVerification?.structural?.kind?.name?.let { "\"$it\"" } ?: "null")
                .append(',')
            append("\"target_structure_valid\":")
                .append(targetVerification?.structural?.isValid ?: "null").append(',')
            append("\"verification_scope\":")
                .append(
                    when {
                        attemptEvidence?.verification != null -> "\"attempt_source_and_target\""
                        outcome.verification != null -> "\"prior_s1_original_evidence\""
                        else -> "null"
                    },
                ).append(',')
            append("\"source_target_matched\":")
                .append(attemptEvidence?.sourceMatchesTarget ?: "null").append(',')
            append("\"download_trace\":[")
            attemptEvidence?.downloadTrace.orEmpty().forEachIndexed { traceIndex, point ->
                if (traceIndex > 0) append(',')
                append('{')
                append("\"downloaded_size\":").append(point.downloadedSize).append(',')
                append("\"expected_size\":").append(point.expectedSize ?: "null").append(',')
                append("\"active\":").append(point.active).append(',')
                append("\"completed\":").append(point.completed)
                append('}')
            }
            append(']')
            append('}')
        }
        append("\n  ]\n}\n")
    }

    private fun String.json(): String = buildString {
        this@json.forEach { char ->
            when (char) {
                '\\' -> append("\\\\")
                '"' -> append("\\\"")
                '\n' -> append("\\n")
                '\r' -> append("\\r")
                '\t' -> append("\\t")
                else -> if (char.code < 0x20) append("\\u%04x".format(char.code)) else append(char)
            }
        }
    }
}
