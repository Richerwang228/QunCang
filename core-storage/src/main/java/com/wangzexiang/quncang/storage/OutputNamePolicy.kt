package com.wangzexiang.quncang.storage

import java.security.MessageDigest
import java.text.Normalizer
import java.util.Locale

data class SafeOutputName(
    val displayName: String,
    val collisionKey: String,
    val stableSuffixApplied: Boolean,
) {
    override fun toString(): String = "SafeOutputName(name=<redacted>, collisionKey=<redacted>, stableSuffixApplied=$stableSuffixApplied)"
}

class OutputNamePolicy(private val maxUtf8Bytes: Int = DEFAULT_MAX_UTF8_BYTES) {
    init { require(maxUtf8Bytes >= 24) }

    fun choose(
        requestedName: String,
        stableIdentity: String,
        occupiedCollisionKeys: Set<String> = emptySet(),
    ): SafeOutputName {
        require(stableIdentity.isNotBlank())
        require(hasOnlyPairedSurrogates(requestedName))
        require(hasOnlyPairedSurrogates(stableIdentity))
        require(requestedName.codePointCount(0, requestedName.length) <= MAX_INPUT_CODE_POINTS)
        require(requestedName.toByteArray(Charsets.UTF_8).size <= MAX_INPUT_UTF8_BYTES)
        require(stableIdentity.toByteArray(Charsets.UTF_8).size <= MAX_IDENTITY_UTF8_BYTES)
        val normalized = sanitize(Normalizer.normalize(requestedName, Normalizer.Form.NFC))
            .trim(' ', '.')
            .ifBlank { "file" }
        val first = fit(normalized, suffix = "")
        val firstKey = collisionKey(first)
        if (firstKey !in occupiedCollisionKeys) return SafeOutputName(first, firstKey, false)

        val hash = stableHash(stableIdentity)
        for (length in 8..hash.length step 4) {
            val collisionSafe = fit(normalized, "-${hash.take(length)}")
            val key = collisionKey(collisionSafe)
            if (key !in occupiedCollisionKeys) return SafeOutputName(collisionSafe, key, true)
        }
        throw IllegalArgumentException("Unable to allocate a collision-safe output name")
    }

    fun collisionKey(displayName: String): String =
        Normalizer.normalize(displayName, Normalizer.Form.NFKC).lowercase(Locale.ROOT)

    private fun sanitize(value: String): String = buildString {
        value.codePoints().forEach { codePoint ->
            when {
                isBidiControl(codePoint) || Character.isISOControl(codePoint) -> append('_')
                codePoint == '/'.code || codePoint == '\\'.code || codePoint == ':'.code -> append('_')
                else -> appendCodePoint(codePoint)
            }
        }
    }

    private fun fit(name: String, suffix: String): String {
        val candidateDot = name.lastIndexOf('.').takeIf { it in 1 until name.lastIndex } ?: -1
        val candidateExtension = if (candidateDot >= 0) name.substring(candidateDot) else ""
        val dot = candidateDot.takeIf {
            candidateExtension.codePointCount(0, candidateExtension.length) <= MAX_EXTENSION_CODE_POINTS &&
                candidateExtension.toByteArray(Charsets.UTF_8).size <= MAX_EXTENSION_UTF8_BYTES
        } ?: -1
        val extension = if (dot >= 0) name.substring(dot) else ""
        val stem = if (dot >= 0) name.substring(0, dot) else name
        val reservedBytes = (suffix + extension).toByteArray(Charsets.UTF_8).size
        require(reservedBytes < maxUtf8Bytes) { "Output suffix exceeds the provider-safe limit" }
        val allowedStemBytes = maxUtf8Bytes - reservedBytes
        val fittedStem = truncateUtf8(stem, allowedStemBytes).trimEnd(' ', '.').ifBlank { "f" }
        return (fittedStem + suffix + extension).also {
            require(it.toByteArray(Charsets.UTF_8).size <= maxUtf8Bytes)
        }
    }

    private fun truncateUtf8(value: String, byteLimit: Int): String = buildString {
        var used = 0
        value.codePoints().forEach { codePoint ->
            val text = String(Character.toChars(codePoint))
            val bytes = text.toByteArray(Charsets.UTF_8).size
            if (used + bytes <= byteLimit) {
                append(text)
                used += bytes
            }
        }
    }

    private fun stableHash(value: String): String = MessageDigest.getInstance("SHA-256")
        .digest(value.toByteArray(Charsets.UTF_8))
        .joinToString("") { "%02x".format(it) }

    private fun isBidiControl(codePoint: Int): Boolean = codePoint in BIDI_CONTROLS

    private fun hasOnlyPairedSurrogates(value: String): Boolean {
        var index = 0
        while (index < value.length) {
            val char = value[index]
            when {
                char.isHighSurrogate() -> {
                    if (index + 1 >= value.length || !value[index + 1].isLowSurrogate()) return false
                    index += 2
                }
                char.isLowSurrogate() -> return false
                else -> index++
            }
        }
        return true
    }

    private companion object {
        const val DEFAULT_MAX_UTF8_BYTES = 180
        const val MAX_INPUT_CODE_POINTS = 1_024
        const val MAX_INPUT_UTF8_BYTES = 4_096
        const val MAX_IDENTITY_UTF8_BYTES = 4_096
        const val MAX_EXTENSION_CODE_POINTS = 16
        const val MAX_EXTENSION_UTF8_BYTES = 32
        val BIDI_CONTROLS = setOf(0x061c, 0x200e, 0x200f, 0x202a, 0x202b, 0x202c, 0x202d, 0x202e, 0x2066, 0x2067, 0x2068, 0x2069)
    }
}
