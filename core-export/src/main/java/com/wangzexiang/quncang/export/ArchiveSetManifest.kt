package com.wangzexiang.quncang.export

import java.io.InputStream
import java.io.OutputStream
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.long
import kotlinx.serialization.json.put

data class ArchiveSetVolume(
    val index: Int,
    val total: Int,
    val fileName: String,
    val byteLength: Long,
    val sha256: String,
    val embeddedManifestSha256: String,
) {
    init {
        require(index in 1..total && total > 0)
        ZipEntryName.validate(fileName)
        require('/' !in fileName && byteLength > 0)
        require(sha256.matches(ARCHIVE_SET_SHA256) && embeddedManifestSha256.matches(ARCHIVE_SET_SHA256))
    }
}

data class ArchiveSetManifest(
    val planSha256: String,
    val volumes: List<ArchiveSetVolume>,
) {
    init {
        require(planSha256.matches(ARCHIVE_SET_SHA256))
        require(volumes.map { it.index } == (1..volumes.size).toList())
        require(volumes.all { it.total == volumes.size })
        require(volumes.map { ZipEntryName.collisionKey(it.fileName) }.distinct().size == volumes.size)
    }
}

object ArchiveSetManifestCodec {
    private val json = Json { ignoreUnknownKeys = false; isLenient = false }

    fun write(value: ArchiveSetManifest, output: OutputStream): ArtifactReceipt {
        val root = buildJsonObject {
            put("schema_version", "quncang-archive-set-v1")
            put("plan_sha256", value.planSha256)
            put("volume_count", value.volumes.size)
            put("volumes", buildJsonArray {
                value.volumes.forEach { volume ->
                    add(buildJsonObject {
                        put("index", volume.index)
                        put("total", volume.total)
                        put("file_name", volume.fileName)
                        put("byte_length", volume.byteLength)
                        put("sha256", volume.sha256)
                        put("embedded_manifest_sha256", volume.embeddedManifestSha256)
                    })
                }
            })
        }
        val bytes = json.encodeToString(JsonObject.serializer(), root).toByteArray(Charsets.UTF_8)
        output.write(bytes)
        return ArtifactReceipt("archive-set.json", bytes.size.toLong(), sha256(bytes))
    }

    fun read(input: InputStream, declaredBytes: Long): ArchiveSetManifest {
        require(declaredBytes in 1..MAX_BYTES)
        val expected = Math.toIntExact(declaredBytes)
        val bytes = ByteArray(expected)
        var offset = 0
        while (offset < expected) {
            val read = input.read(bytes, offset, expected - offset)
            require(read > 0) { "Archive set ended before its declared length" }
            offset += read
        }
        require(input.read() == -1) { "Archive set exceeded its declared length" }
        val root = json.parseToJsonElement(bytes.toString(Charsets.UTF_8)).jsonObject
        require(root.keys == ROOT_KEYS)
        require(root.getValue("schema_version").jsonPrimitive.content == "quncang-archive-set-v1")
        val rows = root.getValue("volumes").jsonArray.map { element ->
            val row = element.jsonObject
            require(row.keys == VOLUME_KEYS)
            ArchiveSetVolume(
                row.getValue("index").jsonPrimitive.long.toIntExact(),
                row.getValue("total").jsonPrimitive.long.toIntExact(),
                row.getValue("file_name").jsonPrimitive.content,
                row.getValue("byte_length").jsonPrimitive.long,
                row.getValue("sha256").jsonPrimitive.content,
                row.getValue("embedded_manifest_sha256").jsonPrimitive.content,
            )
        }
        require(root.getValue("volume_count").jsonPrimitive.long == rows.size.toLong())
        return ArchiveSetManifest(root.getValue("plan_sha256").jsonPrimitive.content, rows)
    }

    private fun Long.toIntExact(): Int = Math.toIntExact(this)
    private fun sha256(bytes: ByteArray): String = java.security.MessageDigest.getInstance("SHA-256")
        .digest(bytes).joinToString("") { "%02x".format(it) }
    private const val MAX_BYTES = 64L * 1024 * 1024
    private val ROOT_KEYS = setOf("schema_version", "plan_sha256", "volume_count", "volumes")
    private val VOLUME_KEYS = setOf("index", "total", "file_name", "byte_length", "sha256", "embedded_manifest_sha256")
}

private val ARCHIVE_SET_SHA256 = Regex("[0-9a-f]{64}")
