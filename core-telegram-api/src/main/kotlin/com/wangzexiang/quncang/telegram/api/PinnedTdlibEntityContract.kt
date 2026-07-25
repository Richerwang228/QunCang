package com.wangzexiang.quncang.telegram.api

import java.net.URI

/** Engine-neutral pieces of the text-entity contract pinned to TDLib 1.8.66. */
object PinnedTdlibEntityContract {
    /** The td_api constructor for a known textEntityType, or null for a future/unknown type. */
    @JvmStatic
    fun constructorFor(kind: TextEntityKind): Int? = TEXT_ENTITY_CONSTRUCTORS[kind]

    /** The known kind for a pinned constructor, or null for a future constructor. */
    @JvmStatic
    fun kindForConstructor(constructor: Int): TextEntityKind? = TEXT_ENTITY_KINDS_BY_CONSTRUCTOR[constructor]

    /**
     * Requires the exact output form of LinkManager::check_link at the pinned TDLib revision.
     * TextEntityTypeTextUrl values returned by TDLib have already passed this normalization.
     */
    @JvmStatic
    fun requireCanonicalLink(value: String) {
        require(canonicalizeLink(value) == value) {
            "Text URL must be the canonical output of pinned TDLib LinkManager::check_link"
        }
    }

    internal fun canonicalizeLink(value: String): String? {
        val separator = value.indexOf(':')
        if (separator <= 0) return null
        val scheme = value.substring(0, separator).asciiLowercase()
        if (scheme !in LINK_SCHEMES) return null
        return if (scheme == "http" || scheme == "https") {
            canonicalizeHttpLink(value, scheme, separator)
        } else {
            canonicalizeSpecialLink(value, scheme, separator)
        }
    }

    private fun canonicalizeHttpLink(value: String, scheme: String, separator: Int): String? {
        if (!value.regionMatches(separator + 1, "//", 0, 2)) return null
        if (runCatching { URI(value) }.getOrNull()?.isOpaque != false) return null
        val afterSlashes = separator + 3
        val authorityEnd = value.indexOfFirstFrom(afterSlashes) { it == '/' || it == '?' || it == '#' }
        val end = if (authorityEnd < 0) value.length else authorityEnd
        val authority = value.substring(afterSlashes, end)
        val parsed = parseHttpAuthority(authority) ?: return null
        if ('.' !in parsed.host && !parsed.ipv6) return null
        val suffix = value.substring(end)
        val query = when {
            suffix.isEmpty() -> "/"
            suffix[0] == '?' || suffix[0] == '#' -> "/$suffix"
            else -> suffix
        }
        val canonicalAuthority = buildString {
            if (parsed.userInfo.isNotEmpty()) append(parsed.userInfo).append('@')
            append(parsed.host.asciiLowercase())
            parsed.port?.let { append(':').append(it) }
        }
        return "$scheme://$canonicalAuthority$query"
    }

    private fun canonicalizeSpecialLink(value: String, scheme: String, separator: Int): String? {
        if (!value.regionMatches(separator + 1, "//", 0, 2)) return null
        if (runCatching { URI(value) }.getOrNull()?.isOpaque != false) return null
        val hostStart = separator + 3
        val hostEndCandidate = value.indexOfFirstFrom(hostStart) { it == '/' || it == '?' || it == '#' }
        val hostEnd = if (hostEndCandidate < 0) value.length else hostEndCandidate
        val host = value.substring(hostStart, hostEnd)
        if (host.isEmpty() || host == ".") return null
        val allowDot = scheme == "tonsite"
        if (!host.all { it.isAsciiLetterOrDigit() || it == '-' || it == '_' || (allowDot && it == '.') }) {
            return null
        }
        val suffix = value.substring(hostEnd)
        val query = if (suffix.isEmpty()) "/" else suffix
        return "$scheme://${host.asciiLowercase()}$query"
    }

    private data class HttpAuthority(
        val userInfo: String,
        val host: String,
        val ipv6: Boolean,
        val port: Int?,
    )

    private fun parseHttpAuthority(authority: String): HttpAuthority? {
        if (authority.isEmpty()) return null
        val at = authority.lastIndexOf('@')
        val userInfo = if (at < 0) "" else authority.substring(0, at)
        val hostAndPort = authority.substring(at + 1)
        if (!validUrlPart(userInfo, allowColon = true)) return null

        val ipv6 = hostAndPort.startsWith('[')
        val host: String
        val portText: String?
        if (ipv6) {
            val close = hostAndPort.indexOf(']')
            if (close <= 1) return null
            host = hostAndPort.substring(0, close + 1)
            val remainder = hostAndPort.substring(close + 1)
            portText = when {
                remainder.isEmpty() -> null
                remainder.startsWith(':') -> remainder.substring(1)
                else -> return null
            }
            if (!host.substring(1, host.lastIndex).all {
                    it in '0'..'9' || it in 'a'..'f' || it in 'A'..'F' || it == ':' || it == '.'
                }
            ) return null
            // java.net.URI performs the full IPv6 syntax check.
            if (runCatching { URI("http://$host/") }.getOrNull()?.host == null) return null
        } else {
            val colon = hostAndPort.lastIndexOf(':')
            if (colon >= 0) {
                host = hostAndPort.substring(0, colon)
                portText = hostAndPort.substring(colon + 1)
            } else {
                host = hostAndPort
                portText = null
            }
            if (host.isEmpty() || host == "." || !validUrlPart(host, allowColon = false)) return null
        }
        val port = if (portText == null) null else {
            if (portText.isEmpty() || portText.any { it !in '0'..'9' }) return null
            portText.toIntOrNull()?.takeIf { it in 1..65535 } ?: return null
        }
        return HttpAuthority(userInfo, host, ipv6, port)
    }

    private fun validUrlPart(value: String, allowColon: Boolean): Boolean {
        var index = 0
        while (index < value.length) {
            val character = value[index]
            if (character.isAsciiLetterOrDigit() || character in ".-_!$,~*'();&+=" ||
                (allowColon && character == ':') || character.code >= 128
            ) {
                index++
                continue
            }
            if (character == '%' && index + 2 < value.length &&
                value[index + 1].isAsciiHexDigit() && value[index + 2].isAsciiHexDigit()
            ) {
                index += 3
                continue
            }
            return false
        }
        return true
    }
}

private fun String.indexOfFirstFrom(start: Int, predicate: (Char) -> Boolean): Int {
    for (index in start until length) if (predicate(this[index])) return index
    return -1
}

private fun String.asciiLowercase(): String = buildString(length) {
    this@asciiLowercase.forEach { append(if (it in 'A'..'Z') it + ('a' - 'A') else it) }
}

private fun Char.isAsciiLetterOrDigit(): Boolean = this in 'a'..'z' || this in 'A'..'Z' || this in '0'..'9'
private fun Char.isAsciiHexDigit(): Boolean = isAsciiLetterOrDigit() && (this !in 'g'..'z') && (this !in 'G'..'Z')

private val LINK_SCHEMES = setOf("http", "https", "tg", "ton", "tonsite")

private val TEXT_ENTITY_CONSTRUCTORS = mapOf(
    TextEntityKind.MENTION to 934535013,
    TextEntityKind.HASHTAG to -1023958307,
    TextEntityKind.CASHTAG to 1222915915,
    TextEntityKind.BOT_COMMAND to -1150997581,
    TextEntityKind.URL to -1312762756,
    TextEntityKind.EMAIL to 1425545249,
    TextEntityKind.PHONE to -1160140246,
    TextEntityKind.BANK_CARD to 105986320,
    TextEntityKind.BOLD to -1128210000,
    TextEntityKind.ITALIC to -118253987,
    TextEntityKind.UNDERLINE to 792317842,
    TextEntityKind.STRIKETHROUGH to 961529082,
    TextEntityKind.SPOILER to 544019899,
    TextEntityKind.CODE to -974534326,
    TextEntityKind.PRE to 1648958606,
    TextEntityKind.PRE_CODE to -945325397,
    TextEntityKind.BLOCK_QUOTE to -1003999032,
    TextEntityKind.EXPANDABLE_BLOCK_QUOTE to 36572261,
    TextEntityKind.TEXT_URL to 445719651,
    TextEntityKind.MENTION_NAME to -1570974289,
    TextEntityKind.CUSTOM_EMOJI to 1724820677,
    TextEntityKind.MEDIA_TIMESTAMP to -1841898992,
    TextEntityKind.DATE_TIME to -1544268588,
).also { check(it.size == TextEntityKind.entries.size - 1 && TextEntityKind.OTHER !in it) }

private val TEXT_ENTITY_KINDS_BY_CONSTRUCTOR = TEXT_ENTITY_CONSTRUCTORS.entries
    .associate { (kind, constructor) -> constructor to kind }
    .also { check(it.size == TEXT_ENTITY_CONSTRUCTORS.size) }
