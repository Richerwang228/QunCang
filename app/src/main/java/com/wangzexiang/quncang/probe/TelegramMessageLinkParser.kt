package com.wangzexiang.quncang.probe

import java.net.URI

object TelegramMessageLinkParser {
    const val MAX_INPUT_CHARACTERS = 2_048
    const val MAX_INPUT_UTF8_BYTES = 8 * 1_024

    fun isAcceptableInput(value: String): Boolean =
        // A Unicode code point needs at most two UTF-16 code units. This O(1) guard prevents
        // scanning or encoding an already enormous clipboard value.
        value.length <= MAX_INPUT_CHARACTERS * 2 &&
            value.codePointCount(0, value.length) <= MAX_INPUT_CHARACTERS &&
            value.toByteArray(Charsets.UTF_8).size <= MAX_INPUT_UTF8_BYTES &&
            value.codePoints().noneMatch(Character::isISOControl)

    fun parse(value: String): Result<TelegramMessageReference> = runCatching {
        require(isAcceptableInput(value))
        val normalized = value.trim().let {
            if (it.startsWith("t.me/") || it.startsWith("telegram.me/")) "https://$it" else it
        }
        val uri = URI(normalized)
        require(uri.scheme == "https")
        require(uri.host.equals("t.me", true) || uri.host.equals("telegram.me", true))
        require(uri.rawUserInfo == null && uri.port == -1)
        val segments = uri.path.orEmpty().split('/').filter(String::isNotBlank)
        require(segments.size in 2..4)

        if (segments.first() == "c") {
            require(segments.size in 3..4)
            val privateId = segments[1].toLong().also { require(it > 0) }
            val ids = segments.drop(2).map(String::toLong)
            val messageId = ids.last().also { require(it > 0) }
            val topicId = ids.firstOrNull()?.takeIf { ids.size == 2 && it > 0 }
            TelegramMessageReference(
                originalLink = buildString {
                    append("https://t.me/c/").append(privateId)
                    topicId?.let { append('/').append(it) }
                    append('/').append(messageId)
                },
                chatReference = "-100$privateId",
                messageId = messageId,
                topicId = topicId,
            )
        } else {
            require(segments.size in 2..3)
            val username = segments.first()
            require(username.matches(Regex("[A-Za-z0-9_]{5,}")))
            val ids = segments.drop(1).map(String::toLong)
            val messageId = ids.last().also { require(it > 0) }
            val topicId = ids.firstOrNull()?.takeIf { ids.size == 2 && it > 0 }
            TelegramMessageReference(
                originalLink = buildString {
                    append("https://t.me/").append(username)
                    topicId?.let { append('/').append(it) }
                    append('/').append(messageId)
                },
                chatReference = "@$username",
                messageId = messageId,
                topicId = topicId,
            )
        }
    }
}

const val TELEGRAM_LINK_INPUT_REJECTED_MESSAGE =
    "链接过长或包含不支持的控制字符，请重新复制 Telegram 消息链接。"
