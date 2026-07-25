package com.wangzexiang.quncang.telegram.api

import java.util.Collections

internal const val TDLIB_MAX_ENTITY_USER_ID = (1L shl 40) - 1
private const val TDLIB_CLEAN_INPUT_MAX_UTF8_BYTES = 34_996
private const val MAX_FORMATTED_TEXT_ENTITIES = 100_000

internal fun immutableEntitySnapshot(values: Collection<MessageTextEntity>): List<MessageTextEntity> =
    Collections.unmodifiableList(ArrayList(values))

internal fun validateFormattedMessageText(text: String, entities: List<MessageTextEntity>) {
    require(isWellFormedEntityUtf16(text)) { "Formatted text contains malformed UTF-16" }
    require(entities.size <= MAX_FORMATTED_TEXT_ENTITIES) { "Formatted text has too many entities" }
    val ordered = entities.sortedWith(TEXT_ENTITY_COMPARATOR)
    require(entities == ordered) { "Text entities must use canonical TDLib order" }
    require(entities.distinct().size == entities.size) { "Duplicate text entity" }
    entities.forEach { entity ->
        val end = Math.addExact(entity.offset, entity.length)
        require(end <= text.length) { "Text entity is outside formatted text" }
        require(isEntityUtf16Boundary(text, entity.offset) && isEntityUtf16Boundary(text, end)) {
            "Text entity splits a UTF-16 surrogate pair"
        }
    }

    val active = java.util.ArrayDeque<MessageTextEntity>()
    val activeTypes = IntArray(TextEntityKind.entries.size)
    val splittableEnd = IntArray(SPLITTABLE_ENTITY_TYPES.size) { -1 }
    var activePre = 0
    var activeContinuous = 0
    var activeQuote = 0
    var activeSplittable = 0
    entities.forEach { entity ->
        while (true) {
            val previous = active.peekLast() ?: break
            if (entity.offset < previous.offset + previous.length) break
            val removed = active.removeLast()
            activeTypes[removed.kind.ordinal]--
            if (removed.kind in PRE_ENTITY_TYPES) activePre--
            if (removed.kind in CONTINUOUS_ENTITY_TYPES) activeContinuous--
            if (removed.kind in BLOCK_QUOTE_ENTITY_TYPES) activeQuote--
            if (removed.kind in SPLITTABLE_ENTITY_TYPES) activeSplittable--
        }
        active.peekLast()?.let { parent ->
            require(entity.offset + entity.length <= parent.offset + parent.length) {
                "Text entities cross instead of nesting"
            }
            require(activeTypes[entity.kind.ordinal] == 0) {
                "Text entities of the same type can't be nested"
            }
            require(activePre == 0) { "Pre/Code/DateTime entities can't contain entities" }
            require(entity.kind !in PRE_ENTITY_TYPES || active.size == activeQuote) {
                "Pre/Code/DateTime entities can only be nested in block quotes"
            }
            require(
                !((entity.kind in CONTINUOUS_ENTITY_TYPES || entity.kind in BLOCK_QUOTE_ENTITY_TYPES) &&
                    activeContinuous > 0),
            ) { "Continuous/block-quote entities can't be nested in a continuous entity" }
            require(entity.kind !in BLOCK_QUOTE_ENTITY_TYPES || activeQuote == 0) {
                "Block quotes can't be nested"
            }
            require(activeSplittable == 0) {
                "Splittable style entities must be split or merged before nesting"
            }
        }
        if (entity.kind in SPLITTABLE_ENTITY_TYPES) {
            val index = SPLITTABLE_ENTITY_TYPES.indexOf(entity.kind)
            require(splittableEnd[index] < entity.offset) {
                "Adjacent or overlapping style entities of the same type must be merged"
            }
            splittableEnd[index] = entity.offset + entity.length
        }
        active.addLast(entity)
        activeTypes[entity.kind.ordinal]++
        if (entity.kind in PRE_ENTITY_TYPES) activePre++
        if (entity.kind in CONTINUOUS_ENTITY_TYPES) activeContinuous++
        if (entity.kind in BLOCK_QUOTE_ENTITY_TYPES) activeQuote++
        if (entity.kind in SPLITTABLE_ENTITY_TYPES) activeSplittable++
    }
}

internal fun requireTdlibCleanEntityString(value: String, label: String) {
    require(isWellFormedEntityUtf16(value)) { "$label must be valid UTF-8/UTF-16" }
    require(value.toByteArray(Charsets.UTF_8).size <= TDLIB_CLEAN_INPUT_MAX_UTF8_BYTES) {
        "$label exceeds TDLib's clean input limit"
    }
    val points = value.codePoints().toArray()
    points.forEach { codePoint ->
        require(codePoint == '\n'.code || codePoint == ' '.code || codePoint !in 0..31) {
            "$label isn't in TDLib-clean canonical form"
        }
        require(codePoint !in 0x2028..0x202e && codePoint !in TDLIB_REMOVED_CODE_POINTS) {
            "$label isn't in TDLib-clean canonical form"
        }
    }
    for (index in 0 until points.lastIndex) {
        require(!(points[index] in 0x200e..0x200f && points[index + 1] in 0x200e..0x200f)) {
            "$label isn't in TDLib-clean canonical form"
        }
    }
}

internal fun requireTdlibCanonicalEntityLink(value: String) {
    PinnedTdlibEntityContract.requireCanonicalLink(value)
}

private fun isWellFormedEntityUtf16(value: String): Boolean {
    var index = 0
    while (index < value.length) {
        when (value[index]) {
            in '\uD800'..'\uDBFF' -> {
                if (index + 1 >= value.length || value[index + 1] !in '\uDC00'..'\uDFFF') return false
                index += 2
            }
            in '\uDC00'..'\uDFFF' -> return false
            else -> index++
        }
    }
    return true
}

private fun isEntityUtf16Boundary(value: String, offset: Int): Boolean =
    offset == 0 || offset == value.length ||
        !(Character.isHighSurrogate(value[offset - 1]) && Character.isLowSurrogate(value[offset]))

private val TDLIB_REMOVED_CODE_POINTS = setOf(0x0333, 0x033f, 0x030a)

private val TEXT_ENTITY_COMPARATOR: Comparator<MessageTextEntity> =
    compareBy<MessageTextEntity> { it.offset }
        .thenByDescending { it.length }
        .thenBy { TDLIB_ENTITY_TYPE_PRIORITY.getValue(it.kind) }

private val PRE_ENTITY_TYPES = setOf(
    TextEntityKind.CODE, TextEntityKind.PRE, TextEntityKind.PRE_CODE, TextEntityKind.DATE_TIME,
)
private val SPLITTABLE_ENTITY_TYPES = listOf(
    TextEntityKind.BOLD, TextEntityKind.ITALIC, TextEntityKind.UNDERLINE,
    TextEntityKind.STRIKETHROUGH, TextEntityKind.SPOILER,
)
private val BLOCK_QUOTE_ENTITY_TYPES = setOf(
    TextEntityKind.BLOCK_QUOTE, TextEntityKind.EXPANDABLE_BLOCK_QUOTE,
)
private val CONTINUOUS_ENTITY_TYPES = setOf(
    TextEntityKind.MENTION, TextEntityKind.HASHTAG, TextEntityKind.BOT_COMMAND,
    TextEntityKind.URL, TextEntityKind.EMAIL, TextEntityKind.TEXT_URL,
    TextEntityKind.MENTION_NAME, TextEntityKind.CASHTAG, TextEntityKind.PHONE,
    TextEntityKind.BANK_CARD, TextEntityKind.MEDIA_TIMESTAMP, TextEntityKind.CUSTOM_EMOJI,
)

/** MessageEntity::get_type_priority from pinned TDLib 1.8.66. */
private val TDLIB_ENTITY_TYPE_PRIORITY = mapOf(
    TextEntityKind.MENTION to 50, TextEntityKind.HASHTAG to 50,
    TextEntityKind.BOT_COMMAND to 50, TextEntityKind.URL to 50,
    TextEntityKind.EMAIL to 50, TextEntityKind.BOLD to 90,
    TextEntityKind.ITALIC to 91, TextEntityKind.CODE to 20,
    TextEntityKind.PRE to 11, TextEntityKind.PRE_CODE to 10,
    TextEntityKind.TEXT_URL to 49, TextEntityKind.MENTION_NAME to 49,
    TextEntityKind.CASHTAG to 50, TextEntityKind.PHONE to 50,
    TextEntityKind.UNDERLINE to 92, TextEntityKind.STRIKETHROUGH to 93,
    TextEntityKind.BLOCK_QUOTE to 0, TextEntityKind.BANK_CARD to 50,
    TextEntityKind.MEDIA_TIMESTAMP to 50, TextEntityKind.SPOILER to 94,
    TextEntityKind.CUSTOM_EMOJI to 99, TextEntityKind.EXPANDABLE_BLOCK_QUOTE to 0,
    TextEntityKind.DATE_TIME to 30,
    // A future constructor is retained for fail-safe export, but has no pinned TDLib priority.
    TextEntityKind.OTHER to Int.MAX_VALUE,
).also { check(it.size == TextEntityKind.entries.size) }
