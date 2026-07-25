package com.wangzexiang.quncang.telegram.api

import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.StateFlow

enum class ChatListKind { MAIN, ARCHIVE }
enum class ChatKind { PRIVATE, BASIC_GROUP, SUPERGROUP, CHANNEL, SECRET, UNKNOWN }

data class ChatPosition(val list: ChatListKind, val order: Long)

data class ChatSummary(
    val chatId: Long,
    val title: String,
    val kind: ChatKind,
    val hasProtectedContent: Boolean,
    val photo: TelegramFileSnapshot?,
    val lastMessageDate: Int?,
    val positions: List<ChatPosition>,
    /** Basic-group/supergroup identifier used only for TDLib follow-up calls; not the chat ID. */
    val telegramTypeId: Long? = null,
) {
    init { require(chatId != 0L) { "chatId must not be zero" } }
    override fun toString(): String =
        "ChatSummary(chatId=***, title=***, kind=$kind, hasProtectedContent=$hasProtectedContent, " +
            "photo=***, lastMessageDate=***, positions=***, telegramTypeId=***)"
}

sealed interface SenderRef {
    val stableId: Long

    data class User(override val stableId: Long) : SenderRef {
        init { require(stableId != 0L) { "userId must not be zero" } }
        override fun toString(): String = "SenderRef.User(stableId=***)"
    }

    data class Chat(override val stableId: Long) : SenderRef {
        init { require(stableId != 0L) { "sender chatId must not be zero" } }
        override fun toString(): String = "SenderRef.Chat(stableId=***)"
    }
}

enum class SenderIdentityKind { USER, CHAT_IDENTITY }
enum class SenderIdentityState { ACTIVE, DELETED, INACCESSIBLE }

/** Point-in-time presentation data; a CHAT_IDENTITY is never inferred to be a natural person. */
class SenderIdentitySnapshot(
    val sender: SenderRef,
    val kind: SenderIdentityKind,
    val state: SenderIdentityState,
    val displayName: String,
    val username: String?,
    val avatar: TelegramFileSnapshot?,
    /** null when an inaccessible chat's concrete type couldn't be resolved. */
    val isChannel: Boolean?,
) {
    override fun toString(): String =
        "SenderIdentitySnapshot(sender=***, kind=$kind, state=$state, displayName=***, " +
            "username=***, avatar=***, isChannel=$isChannel)"
}

data class CurrentMember(
    val sender: SenderRef,
    val tag: String,
    val joinedChatDate: Int,
    val status: MemberStatus,
) {
    override fun toString(): String =
        "CurrentMember(sender=***, tag=***, joinedChatDate=***, status=$status)"
}

enum class MemberStatus { CREATOR, ADMINISTRATOR, MEMBER, RESTRICTED, LEFT, BANNED, UNKNOWN }

enum class MemberCoverage { COMPLETE, VISIBLE_SUBSET, UNAVAILABLE }

enum class MemberCoverageReason {
    NONE,
    HIDDEN_MEMBERS,
    CHANNEL_PERMISSION_REQUIRED,
    MEMBERS_NOT_ACCESSIBLE,
    UNSUPPORTED_CHAT_TYPE,
}

data class CurrentMemberDirectory(
    val members: List<CurrentMember>,
    val coverage: MemberCoverage,
    val reason: MemberCoverageReason,
    val approximateTotalCount: Int?,
) {
    override fun toString(): String =
        "CurrentMemberDirectory(members=***, coverage=$coverage, reason=$reason, " +
            "approximateTotalCount=$approximateTotalCount)"
}

class FormattedMessageText(
    val text: String,
    entities: Collection<MessageTextEntity> = emptyList(),
) {
    val entities: List<MessageTextEntity> = immutableEntitySnapshot(entities)

    init {
        validateFormattedMessageText(text, this.entities)
    }

    override fun equals(other: Any?): Boolean =
        other is FormattedMessageText && text == other.text && entities == other.entities

    override fun hashCode(): Int = 31 * text.hashCode() + entities.hashCode()

    override fun toString(): String = "FormattedMessageText(text=***, entities=***)"
}

data class MessageTextEntity(
    val offset: Int,
    val length: Int,
    val kind: TextEntityKind,
    val parameters: TextEntityParameters = TextEntityParameters.None,
) {
    init {
        require(offset >= 0) { "entity offset must not be negative" }
        require(length > 0) { "entity length must be positive" }
        require(offset.toLong() + length.toLong() <= Int.MAX_VALUE) {
            "entity range must be representable"
        }
        require(parameters.isValidFor(kind)) { "entity parameters don't match entity kind" }
    }
    override fun toString(): String =
        "MessageTextEntity(offset=$offset, length=$length, kind=$kind, parameters=***)"
}

/** Typed, stable arguments for Telegram text entities. Sensitive values are never rendered. */
sealed interface TextEntityParameters {
    data object None : TextEntityParameters

    data class PreCode(val language: String) : TextEntityParameters {
        init { requireTdlibCleanEntityString(language, "PreCode language") }
        override fun toString(): String = "PreCode(language=***)"
    }

    data class TextUrl(val url: String) : TextEntityParameters {
        init {
            requireTdlibCleanEntityString(url, "Text URL")
            requireTdlibCanonicalEntityLink(url)
        }
        override fun toString(): String = "TextUrl(url=***)"
    }

    data class MentionName(val userId: Long) : TextEntityParameters {
        init { require(userId in 1..TDLIB_MAX_ENTITY_USER_ID) }
        override fun toString(): String = "MentionName(userId=<redacted>)"
    }

    data class CustomEmoji(val customEmojiId: Long) : TextEntityParameters {
        init { require(customEmojiId != 0L) }
        override fun toString(): String = "CustomEmoji(customEmojiId=<redacted>)"
    }

    data class MediaTimestamp(val seconds: Int) : TextEntityParameters {
        init { require(seconds >= 0) }
    }

    data class DateTime(
        val unixTime: Int,
        val formatting: DateTimeFormatting,
    ) : TextEntityParameters {
        init { require(unixTime > 0) }
        override fun toString(): String = "DateTime(unixTime=<redacted>, formatting=$formatting)"
    }

    /** A future TDLib entity type. The constructor is nullable only for legacy corrupt/partial data. */
    data class RawUnknown(val constructor: Int?) : TextEntityParameters
}

sealed interface DateTimeFormatting {
    data object Original : DateTimeFormatting
    data object Relative : DateTimeFormatting
    data class Absolute(
        val timePrecision: DateTimePartPrecision,
        val datePrecision: DateTimePartPrecision,
        val showDayOfWeek: Boolean,
    ) : DateTimeFormatting

    /** Preserves a future TDLib formatting constructor without treating it as a known format. */
    data class RawUnknown(val constructor: Int) : DateTimeFormatting
}

sealed interface DateTimePartPrecision {
    data object None : DateTimePartPrecision
    data object Short : DateTimePartPrecision
    data object Long : DateTimePartPrecision
    data class RawUnknown(val constructor: Int?) : DateTimePartPrecision
}

private fun TextEntityParameters.isValidFor(kind: TextEntityKind): Boolean = when (kind) {
    TextEntityKind.PRE_CODE -> this is TextEntityParameters.PreCode
    TextEntityKind.TEXT_URL -> this is TextEntityParameters.TextUrl
    TextEntityKind.MENTION_NAME -> this is TextEntityParameters.MentionName
    TextEntityKind.CUSTOM_EMOJI -> this is TextEntityParameters.CustomEmoji
    TextEntityKind.MEDIA_TIMESTAMP -> this is TextEntityParameters.MediaTimestamp
    TextEntityKind.DATE_TIME -> this is TextEntityParameters.DateTime
    TextEntityKind.OTHER -> this is TextEntityParameters.RawUnknown
    else -> this === TextEntityParameters.None
}

enum class TextEntityKind {
    MENTION, HASHTAG, CASHTAG, BOT_COMMAND, URL, EMAIL, PHONE, BANK_CARD, BOLD, ITALIC,
    UNDERLINE, STRIKETHROUGH, SPOILER, CODE, PRE, PRE_CODE, BLOCK_QUOTE,
    EXPANDABLE_BLOCK_QUOTE, TEXT_URL, MENTION_NAME, CUSTOM_EMOJI, MEDIA_TIMESTAMP, DATE_TIME, OTHER,
}

sealed interface ArchiveMessageContent {
    class MediaThumbnail(
        inlineJpeg: ByteArray?,
        val file: TelegramFileSnapshot?,
        val width: Int,
        val height: Int,
    ) {
        val inlineJpeg: ByteArray? = inlineJpeg?.copyOf()

        init {
            require(width >= 0 && height >= 0)
            require(this.inlineJpeg != null || file != null)
        }

        override fun toString(): String = "MediaThumbnail(inline=***, file=***, dimensions=***)"
    }

    data class Text(val text: FormattedMessageText) : ArchiveMessageContent {
        override fun toString(): String = "ArchiveMessageContent.Text(text=***)"
    }
    data class Photo(
        val original: TelegramFileSnapshot,
        val width: Int,
        val height: Int,
        val caption: FormattedMessageText,
        val thumbnail: MediaThumbnail? = null,
    ) : ArchiveMessageContent {
        override fun toString(): String =
            "ArchiveMessageContent.Photo(original=***, dimensions=***, caption=***)"
    }
    data class Video(
        val original: TelegramFileSnapshot,
        val width: Int,
        val height: Int,
        val durationSeconds: Int,
        val fileName: String,
        val mimeType: String,
        val caption: FormattedMessageText,
        val thumbnail: MediaThumbnail? = null,
    ) : ArchiveMessageContent {
        override fun toString(): String =
            "ArchiveMessageContent.Video(original=***, metadata=***, caption=***)"
    }
    data class Document(
        val original: TelegramFileSnapshot,
        val fileName: String,
        val mimeType: String,
        val caption: FormattedMessageText,
    ) : ArchiveMessageContent {
        override fun toString(): String =
            "ArchiveMessageContent.Document(original=***, metadata=***, caption=***)"
    }
    data class Other(val constructor: String) : ArchiveMessageContent {
        override fun toString(): String = "ArchiveMessageContent.Other(constructor=***)"
    }
}

data class ArchiveMessage(
    val chatId: Long,
    val messageId: Long,
    val sender: SenderRef?,
    val date: Int,
    val editDate: Int,
    val canBeSaved: Boolean,
    val mediaAlbumId: Long,
    val replyToMessageId: Long?,
    val content: ArchiveMessageContent,
) {
    override fun toString(): String =
        "ArchiveMessage(chatId=***, messageId=***, sender=***, dates=***, " +
            "canBeSaved=$canBeSaved, mediaAlbumId=***, replyToMessageId=***, content=***)"
}

enum class MessageContentKind { TEXT, PHOTO, VIDEO, DOCUMENT, OTHER }

data class MessageSearchRequest(
    val chatId: Long,
    val sender: SenderRef? = null,
    val fromMessageId: Long = 0,
    val limit: Int = 100,
    val minDateInclusive: Int? = null,
    val maxDateInclusive: Int? = null,
    val contentKinds: Set<MessageContentKind> = MessageContentKind.entries.toSet(),
) {
    init {
        require(chatId != 0L) { "chatId must not be zero" }
        require(limit in 1..100) { "limit must be between 1 and 100" }
        require(minDateInclusive == null || minDateInclusive >= 0) { "minDate must not be negative" }
        require(maxDateInclusive == null || maxDateInclusive >= 0) { "maxDate must not be negative" }
        require(minDateInclusive == null || maxDateInclusive == null || minDateInclusive <= maxDateInclusive) {
            "minDate must not be after maxDate"
        }
    }
    override fun toString(): String =
        "MessageSearchRequest(chatId=***, sender=***, fromMessageId=***, limit=$limit, " +
            "dates=***, contentKinds=$contentKinds)"
}

data class MessagePage(
    val messages: List<ArchiveMessage>,
    /** Opaque TDLib cursor. Callers must not derive this from message IDs. */
    val nextFromMessageId: Long,
    val approximateTotalCount: Int,
    /** Number of raw TDLib message rows visited, before local filtering and de-duplication. */
    val scannedMessageCount: Int = messages.size,
) {
    override fun toString(): String =
        "MessagePage(messages=***, nextFromMessageId=***, " +
            "approximateTotalCount=$approximateTotalCount, scannedMessageCount=$scannedMessageCount)"
}

data class SenderScanPage(
    val senders: List<SenderRef>,
    val scannedMessageCount: Int,
    val nextFromMessageId: Long,
) {
    override fun toString(): String =
        "SenderScanPage(senders=***, scannedMessageCount=$scannedMessageCount, " +
            "nextFromMessageId=***)"
}

/**
 * Resumable historical scan input. A caller resuming a new Flow must persist both the opaque
 * [fromMessageId] and every previously emitted [existingSenders]. Each emitted page's scanned
 * count describes only that page's raw TDLib rows, before filtering or sender de-duplication.
 */
data class HistoricalSenderScanRequest(
    val chatId: Long,
    /** Opaque TDLib cursor persisted by the calling task; 0 starts at the newest message. */
    val fromMessageId: Long = 0,
    val pageSize: Int = 100,
    /** Persist this set with the checkpoint to avoid re-emitting identities across Flow restarts. */
    val existingSenders: Set<SenderRef> = emptySet(),
) {
    init {
        require(chatId != 0L) { "chatId must not be zero" }
        require(pageSize in 1..100) { "pageSize must be between 1 and 100" }
    }
    override fun toString(): String =
        "HistoricalSenderScanRequest(chatId=***, fromMessageId=***, pageSize=$pageSize, " +
            "existingSenders=***)"
}

enum class ChatSearchScope { LOADED_ONLY }

data class ChatSearchResult(
    val chats: List<ChatSummary>,
    val scope: ChatSearchScope = ChatSearchScope.LOADED_ONLY,
    /** True means more Telegram chats may exist and the caller can offer "load more". */
    val canLoadMore: Boolean,
) {
    override fun toString(): String =
        "ChatSearchResult(chats=***, scope=$scope, canLoadMore=$canLoadMore)"
}

sealed interface ArchiveRequest : TelegramRequest {
    data class LoadChats(val list: ChatListKind, val limit: Int = 100) : ArchiveRequest {
        init { require(limit > 0) { "limit must be positive" } }
        override fun toString(): String = "LoadChats(list=$list, limit=$limit)"
    }
    data class GetChat(val chatId: Long) : ArchiveRequest {
        init { require(chatId != 0L) { "chatId must not be zero" } }
        override fun toString(): String = "GetChat(chatId=***)"
    }
    data class GetUser(val userId: Long) : ArchiveRequest {
        init { require(userId != 0L) { "userId must not be zero" } }
        override fun toString(): String = "GetUser(userId=***)"
    }
    data class GetSupergroupIdentity(val supergroupId: Long) : ArchiveRequest {
        init { require(supergroupId != 0L) { "supergroupId must not be zero" } }
        override fun toString(): String = "GetSupergroupIdentity(supergroupId=***)"
    }
    data class SearchMembers(val chatId: Long, val query: String, val limit: Int = 200) : ArchiveRequest {
        init {
            require(chatId != 0L) { "chatId must not be zero" }
            require(limit in 1..200) { "limit must be between 1 and 200" }
        }
        override fun toString(): String = "SearchMembers(chatId=***, query=***, limit=$limit)"
    }
    data class GetBasicGroupMembers(val basicGroupId: Long) : ArchiveRequest {
        init { require(basicGroupId != 0L) { "basicGroupId must not be zero" } }
        override fun toString(): String = "GetBasicGroupMembers(basicGroupId=***)"
    }
    data class GetSupergroupCapabilities(val supergroupId: Long) : ArchiveRequest {
        init { require(supergroupId != 0L) { "supergroupId must not be zero" } }
        override fun toString(): String = "GetSupergroupCapabilities(supergroupId=***)"
    }
    data class GetSupergroupMembers(
        val supergroupId: Long,
        val query: String,
        val offset: Int,
        val limit: Int,
    ) : ArchiveRequest {
        init {
            require(supergroupId != 0L) { "supergroupId must not be zero" }
            require(offset >= 0) { "offset must not be negative" }
            require(limit in 1..200) { "limit must be between 1 and 200" }
        }
        override fun toString(): String =
            "GetSupergroupMembers(supergroupId=***, query=***, offset=$offset, limit=$limit)"
    }
    data class SearchMessages(
        val chatId: Long,
        val sender: SenderRef?,
        val fromMessageId: Long,
        val limit: Int,
        val contentKinds: Set<MessageContentKind> = MessageContentKind.entries.toSet(),
    ) : ArchiveRequest {
        init {
            require(chatId != 0L) { "chatId must not be zero" }
            require(limit in 1..100) { "limit must be between 1 and 100" }
            require(contentKinds.isNotEmpty()) { "contentKinds must not be empty" }
        }
        override fun toString(): String =
            "SearchMessages(chatId=***, sender=***, fromMessageId=***, limit=$limit, contentKinds=$contentKinds)"
    }
    data class GetMessage(val chatId: Long, val messageId: Long) : ArchiveRequest {
        init { require(chatId != 0L && messageId != 0L) }
        override fun toString(): String = "GetArchiveMessage(ids=***)"
    }
    data class GetMessageByDate(val chatId: Long, val date: Int) : ArchiveRequest {
        init { require(chatId != 0L && date >= 0) }
        override fun toString(): String = "GetArchiveMessageByDate(ids=***, date=***)"
    }
    data class DownloadFile(val fileId: Int, val priority: Int = 16) : ArchiveRequest {
        init {
            require(fileId > 0) { "fileId must be positive" }
            require(priority in 1..32) { "priority must be between 1 and 32" }
        }
        override fun toString(): String = "DownloadFile(fileId=***, priority=$priority)"
    }
    data class CancelDownloadFile(val fileId: Int) : ArchiveRequest {
        init { require(fileId > 0) { "fileId must be positive" } }
        override fun toString(): String = "CancelDownloadFile(fileId=***)"
    }
}

data class ArchiveChatResult(val chat: ChatSummary) : TelegramResult {
    override fun toString(): String = "ArchiveChatResult(chat=***)"
}
data class ArchiveUserIdentityResult(
    val sender: SenderRef.User,
    val state: SenderIdentityState,
    val displayName: String,
    val username: String?,
    val avatar: TelegramFileSnapshot?,
    /** Already masked by the engine adapter; the raw phone number never crosses this boundary. */
    val maskedPhoneNumber: String? = null,
) : TelegramResult {
    override fun toString(): String =
        "ArchiveUserIdentityResult(sender=***, state=$state, displayName=***, " +
            "username=***, avatar=***, maskedPhoneNumber=***)"
}
data class ArchiveMembersResult(val members: List<CurrentMember>, val approximateTotalCount: Int) : TelegramResult {
    override fun toString(): String =
        "ArchiveMembersResult(members=***, approximateTotalCount=$approximateTotalCount)"
}
data class ArchiveBasicGroupMembersResult(val members: List<CurrentMember>) : TelegramResult {
    override fun toString(): String = "ArchiveBasicGroupMembersResult(members=***)"
}
data class ArchiveSupergroupCapabilitiesResult(
    val canGetMembers: Boolean,
    val hasHiddenMembers: Boolean,
    val memberCount: Int?,
) : TelegramResult {
    override fun toString(): String =
        "ArchiveSupergroupCapabilitiesResult(canGetMembers=$canGetMembers, " +
            "hasHiddenMembers=$hasHiddenMembers, memberCount=$memberCount)"
}
data class ArchiveSupergroupIdentityResult(
    val supergroupId: Long,
    val username: String?,
    val isChannel: Boolean,
) : TelegramResult {
    override fun toString(): String =
        "ArchiveSupergroupIdentityResult(supergroupId=***, username=***, isChannel=$isChannel)"
}
data class ArchiveMessagesResult(val page: MessagePage) : TelegramResult {
    override fun toString(): String = "ArchiveMessagesResult(page=***)"
}
data class ArchiveMessageResult(val message: ArchiveMessage) : TelegramResult {
    override fun toString(): String = "ArchiveMessageResult(message=***)"
}
data class ArchiveFileResult(val file: TelegramFileSnapshot) : TelegramResult {
    override fun toString(): String = "ArchiveFileResult(file=***)"
}

interface TelegramChatService {
    val mainChats: StateFlow<List<ChatSummary>>
    val archivedChats: StateFlow<List<ChatSummary>>
    suspend fun loadMore(list: ChatListKind, limit: Int = 100): Boolean
    suspend fun searchCurrentMembers(
        chatId: Long,
        query: String = "",
        pageSize: Int = 200,
    ): CurrentMemberDirectory
    suspend fun resolveSender(sender: SenderRef): SenderIdentitySnapshot
    fun searchLoadedChats(query: String, list: ChatListKind? = null): ChatSearchResult
    fun scanHistoricalSenders(chatId: Long, pageSize: Int = 100): Flow<SenderScanPage>
    fun scanHistoricalSenders(request: HistoricalSenderScanRequest): Flow<SenderScanPage>
}

interface TelegramMessageService {
    suspend fun searchPage(request: MessageSearchRequest): MessagePage
    fun scan(request: MessageSearchRequest): Flow<MessagePage>
    /** Re-resolves a durable chat/message identity to current process-local TDLib file handles. */
    suspend fun getMessage(chatId: Long, messageId: Long): ArchiveMessage? =
        searchPage(MessageSearchRequest(chatId = chatId, fromMessageId = messageId, limit = 2))
            .messages.singleOrNull { it.chatId == chatId && it.messageId == messageId }
    suspend fun getMessageByDate(chatId: Long, date: Int): ArchiveMessage? = null
}

sealed interface DownloadProgress {
    val file: TelegramFileSnapshot
    data class Active(override val file: TelegramFileSnapshot) : DownloadProgress
    data class Completed(override val file: TelegramFileSnapshot) : DownloadProgress
}

interface TelegramFileService {
    /** Bounded, task-scoped observations; never persist this map as durable job state. */
    val files: StateFlow<Map<Int, TelegramFileSnapshot>>
    fun download(fileId: Int, priority: Int = 16): Flow<DownloadProgress>
    suspend fun cancel(fileId: Int)
}

sealed interface TelegramFailureCategory {
    data class FloodWait(val retryAfterSeconds: Int?) : TelegramFailureCategory
    data object Unauthorized : TelegramFailureCategory
    data object NotFound : TelegramFailureCategory
    data object PermissionDenied : TelegramFailureCategory
    data object Transient : TelegramFailureCategory
    data object Unknown : TelegramFailureCategory
}

fun TelegramRequestException.safeCategory(): TelegramFailureCategory {
    if (code == 401) return TelegramFailureCategory.Unauthorized
    if (code == 404) return TelegramFailureCategory.NotFound
    if (code == 403) return TelegramFailureCategory.PermissionDenied
    // Code 406 callback text is deliberately discarded at the native adapter boundary.
    if (code == 406) return TelegramFailureCategory.Unknown
    if (code == 400 && serverMessage in PERMISSION_ERROR_NAMES) {
        return TelegramFailureCategory.PermissionDenied
    }
    if (code == 429) {
        val wait = OFFICIAL_FLOOD_WAIT_PATTERN.matchEntire(serverMessage.orEmpty())
            ?.groupValues?.getOrNull(1)?.toIntOrNull()
        return TelegramFailureCategory.FloodWait(wait)
    }
    if (code in 500..599) return TelegramFailureCategory.Transient
    return TelegramFailureCategory.Unknown
}

private val OFFICIAL_FLOOD_WAIT_PATTERN = Regex("^Too Many Requests: retry after ([0-9]+)$")
private val PERMISSION_ERROR_NAMES = setOf("CHAT_ADMIN_REQUIRED", "USER_NOT_PARTICIPANT")
