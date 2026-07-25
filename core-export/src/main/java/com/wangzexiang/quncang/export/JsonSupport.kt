package com.wangzexiang.quncang.export

import java.io.Writer

/**
 * Maximum nesting accepted by every export JSON reader and by the strict pre-parser.
 *
 * Keeping one shared bound is important: the duplicate-key pass must not recurse more deeply
 * than the JSON DOM reader that follows it, and hostile input must fail with a controlled
 * validation exception instead of exhausting the thread stack.
 */
internal const val MAX_EXPORT_JSON_DEPTH = 128

/** Rejects duplicate object member names and excessive nesting before a DOM parser sees input. */
internal fun requireNoDuplicateJsonKeys(
    value: String,
    maximumDepth: Int = MAX_EXPORT_JSON_DEPTH,
) {
    require(maximumDepth > 0) { "Maximum JSON depth must be positive" }
    StrictJsonScanner(value, maximumDepth).parseDocument()
}

private class StrictJsonScanner(
    private val source: String,
    private val maximumDepth: Int,
) {
    private var position = 0

    fun parseDocument() {
        whitespace()
        value(containerDepth = 0)
        whitespace()
        require(position == source.length) { "Trailing JSON content" }
    }

    private fun value(containerDepth: Int) {
        whitespace()
        require(position < source.length) { "Unexpected end of JSON" }
        when (source[position]) {
            '{' -> {
                require(containerDepth < maximumDepth) { "JSON exceeds the configured nesting depth" }
                objectValue(Math.addExact(containerDepth, 1))
            }
            '[' -> {
                require(containerDepth < maximumDepth) { "JSON exceeds the configured nesting depth" }
                arrayValue(Math.addExact(containerDepth, 1))
            }
            '"' -> stringValue()
            't' -> literal("true")
            'f' -> literal("false")
            'n' -> literal("null")
            '-', in '0'..'9' -> numberValue()
            else -> throw IllegalArgumentException("Invalid JSON token")
        }
    }

    private fun objectValue(depth: Int) {
        expect('{'); whitespace()
        val keys = mutableSetOf<String>()
        if (consume('}')) return
        while (true) {
            whitespace()
            require(position < source.length && source[position] == '"') { "JSON object key must be a string" }
            val key = stringValue()
            require(keys.add(key)) { "Duplicate JSON object key" }
            whitespace(); expect(':'); value(depth); whitespace()
            if (consume('}')) return
            expect(',')
        }
    }

    private fun arrayValue(depth: Int) {
        expect('['); whitespace()
        if (consume(']')) return
        while (true) {
            value(depth); whitespace()
            if (consume(']')) return
            expect(',')
        }
    }

    private fun stringValue(): String {
        expect('"')
        val result = StringBuilder()
        while (position < source.length) {
            val char = source[position++]
            when {
                char == '"' -> return result.toString()
                char == '\\' -> {
                    require(position < source.length) { "Incomplete JSON escape" }
                    when (val escaped = source[position++]) {
                        '"', '\\', '/' -> result.append(escaped)
                        'b' -> result.append('\b')
                        'f' -> result.append('\u000c')
                        'n' -> result.append('\n')
                        'r' -> result.append('\r')
                        't' -> result.append('\t')
                        'u' -> {
                            val first = unicodeEscapeCodeUnit()
                            when {
                                Character.isHighSurrogate(first) -> {
                                    require(position + 2 <= source.length && source[position] == '\\' && source[position + 1] == 'u') {
                                        "JSON high surrogate must be followed by an escaped low surrogate"
                                    }
                                    position += 2
                                    val second = unicodeEscapeCodeUnit()
                                    require(Character.isLowSurrogate(second)) {
                                        "JSON high surrogate must be followed by an escaped low surrogate"
                                    }
                                    result.append(first).append(second)
                                }
                                Character.isLowSurrogate(first) ->
                                    throw IllegalArgumentException("JSON low surrogate has no preceding high surrogate")
                                else -> result.append(first)
                            }
                        }
                        else -> throw IllegalArgumentException("Invalid JSON escape")
                    }
                }
                char.code < 0x20 -> throw IllegalArgumentException("Unescaped JSON control character")
                Character.isHighSurrogate(char) -> {
                    require(position < source.length && Character.isLowSurrogate(source[position])) {
                        "JSON string contains malformed UTF-16"
                    }
                    result.append(char).append(source[position++])
                }
                Character.isLowSurrogate(char) ->
                    throw IllegalArgumentException("JSON string contains malformed UTF-16")
                else -> result.append(char)
            }
        }
        throw IllegalArgumentException("Unterminated JSON string")
    }

    private fun unicodeEscapeCodeUnit(): Char {
        require(position + 4 <= source.length) { "Incomplete JSON unicode escape" }
        val code = source.substring(position, position + 4).toIntOrNull(16)
            ?: throw IllegalArgumentException("Invalid JSON unicode escape")
        position += 4
        return code.toChar()
    }

    private fun literal(expected: String) {
        require(source.regionMatches(position, expected, 0, expected.length)) { "Invalid JSON literal" }
        position += expected.length
    }

    private fun numberValue() {
        if (consume('-')) require(position < source.length)
        if (consume('0')) {
            require(position >= source.length || source[position] !in '0'..'9') { "Leading zero in JSON number" }
        } else {
            require(position < source.length && source[position] in '1'..'9') { "Invalid JSON number" }
            while (position < source.length && source[position] in '0'..'9') position++
        }
        if (consume('.')) {
            require(position < source.length && source[position] in '0'..'9') { "Invalid JSON fraction" }
            while (position < source.length && source[position] in '0'..'9') position++
        }
        if (position < source.length && source[position].lowercaseChar() == 'e') {
            position++
            if (position < source.length && source[position] in "+-") position++
            require(position < source.length && source[position] in '0'..'9') { "Invalid JSON exponent" }
            while (position < source.length && source[position] in '0'..'9') position++
        }
    }

    private fun whitespace() {
        while (position < source.length && source[position] in " \t\r\n") position++
    }

    private fun consume(expected: Char): Boolean =
        if (position < source.length && source[position] == expected) { position++; true } else false

    private fun expect(expected: Char) {
        require(consume(expected)) { "Expected JSON delimiter" }
    }
}

internal fun Writer.jsonString(value: String?) {
    if (value == null) {
        write("null")
        return
    }
    requireWellFormedUtf16(value, "JSON string")
    write('"'.code)
    var index = 0
    while (index < value.length) {
        val char = value[index]
        when (char) {
            '"' -> write("\\\"")
            '\\' -> write("\\\\")
            '\b' -> write("\\b")
            '\u000c' -> write("\\f")
            '\n' -> write("\\n")
            '\r' -> write("\\r")
            '\t' -> write("\\t")
            else -> when {
                char.code < 0x20 || char == '\u2028' || char == '\u2029' ->
                    write("\\u%04x".format(char.code))
                Character.isHighSurrogate(char) -> {
                    write(char.code)
                    write(value[++index].code)
                }
                Character.isLowSurrogate(char) -> error("UTF-16 validation invariant violated")
                else -> write(char.code)
            }
        }
        index++
    }
    write('"'.code)
}

internal fun htmlText(value: String): String = buildString(value.length) {
    requireWellFormedUtf16(value, "HTML string")
    var index = 0
    while (index < value.length) {
        val char = value[index]
        when (char) {
            '&' -> append("&amp;")
            '<' -> append("&lt;")
            '>' -> append("&gt;")
            '"' -> append("&quot;")
            '\'' -> append("&#x27;")
            else -> when {
                char.code == 0 -> append('\ufffd')
                Character.isHighSurrogate(char) && index + 1 < value.length &&
                    Character.isLowSurrogate(value[index + 1]) -> {
                    append(char); append(value[++index])
                }
                Character.isSurrogate(char) -> error("UTF-16 validation invariant violated")
                else -> append(char)
            }
        }
        index++
    }
}

internal fun percentEncodedRelativePath(value: String): String {
    ZipEntryName.validate(value)
    val unreserved = "ABCDEFGHIJKLMNOPQRSTUVWXYZabcdefghijklmnopqrstuvwxyz0123456789-._~/"
    return buildString {
        value.toByteArray(Charsets.UTF_8).forEach { byte ->
            val unsigned = byte.toInt() and 0xff
            val char = unsigned.toChar()
            if (char in unreserved) append(char) else append('%').append("%02X".format(unsigned))
        }
    }
}
