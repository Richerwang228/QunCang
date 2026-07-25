package com.wangzexiang.quncang.telegram.tdlib

import com.wangzexiang.quncang.telegram.api.ArchiveBasicGroupMembersResult
import com.wangzexiang.quncang.telegram.api.ArchiveChatResult
import com.wangzexiang.quncang.telegram.api.ArchiveMembersResult
import com.wangzexiang.quncang.telegram.api.ArchiveRequest
import com.wangzexiang.quncang.telegram.api.ArchiveSupergroupCapabilitiesResult
import com.wangzexiang.quncang.telegram.api.ArchiveSupergroupIdentityResult
import com.wangzexiang.quncang.telegram.api.ArchiveUserIdentityResult
import com.wangzexiang.quncang.telegram.api.ChatKind
import com.wangzexiang.quncang.telegram.api.ChatListKind
import com.wangzexiang.quncang.telegram.api.ChatPosition
import com.wangzexiang.quncang.telegram.api.ChatSummary
import com.wangzexiang.quncang.telegram.api.ChatSearchResult
import com.wangzexiang.quncang.telegram.api.CurrentMember
import com.wangzexiang.quncang.telegram.api.CurrentMemberDirectory
import com.wangzexiang.quncang.telegram.api.HistoricalSenderScanRequest
import com.wangzexiang.quncang.telegram.api.MemberCoverage
import com.wangzexiang.quncang.telegram.api.MemberCoverageReason
import com.wangzexiang.quncang.telegram.api.MessageContentKind
import com.wangzexiang.quncang.telegram.api.MessageSearchRequest
import com.wangzexiang.quncang.telegram.api.SenderRef
import com.wangzexiang.quncang.telegram.api.SenderIdentityKind
import com.wangzexiang.quncang.telegram.api.SenderIdentitySnapshot
import com.wangzexiang.quncang.telegram.api.SenderIdentityState
import com.wangzexiang.quncang.telegram.api.SenderScanPage
import com.wangzexiang.quncang.telegram.api.TelegramChatService
import com.wangzexiang.quncang.telegram.api.TelegramEngine
import com.wangzexiang.quncang.telegram.api.TelegramFailureCategory
import com.wangzexiang.quncang.telegram.api.TelegramRequestException
import com.wangzexiang.quncang.telegram.api.TelegramUpdate
import com.wangzexiang.quncang.telegram.api.safeCategory
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.collect
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

class TdlibChatRepository(
    private val engine: TelegramEngine,
    scope: CoroutineScope,
    private val messageSearch: TdlibMessageSearch = TdlibMessageSearch(engine),
) : TelegramChatService {
    private val chatsMutex = Mutex()
    private val chatsById = linkedMapOf<Long, ChatSummary>()
    private val exhausted = mutableSetOf<ChatListKind>()
    @Volatile private var exhaustedSnapshot = emptySet<ChatListKind>()
    private val mutableMainChats = MutableStateFlow<List<ChatSummary>>(emptyList())
    private val mutableArchivedChats = MutableStateFlow<List<ChatSummary>>(emptyList())
    override val mainChats: StateFlow<List<ChatSummary>> = mutableMainChats.asStateFlow()
    override val archivedChats: StateFlow<List<ChatSummary>> = mutableArchivedChats.asStateFlow()

    init {
        scope.launch {
            engine.updates.collect { update ->
                when (update) {
                    is TelegramUpdate.ChatSnapshotChanged -> mutate {
                        chatsById[update.chat.chatId] = update.chat
                    }
                    is TelegramUpdate.ChatTitleChanged -> mutate {
                        chatsById[update.chatId]?.let { chatsById[update.chatId] = it.copy(title = update.title) }
                    }
                    is TelegramUpdate.ChatPhotoChanged -> mutate {
                        chatsById[update.chatId]?.let { chatsById[update.chatId] = it.copy(photo = update.photo) }
                    }
                    is TelegramUpdate.ChatProtectedContentChanged -> mutate {
                        chatsById[update.chatId]?.let {
                            chatsById[update.chatId] = it.copy(
                                hasProtectedContent = update.hasProtectedContent,
                            )
                        }
                    }
                    is TelegramUpdate.ChatPositionsChanged -> mutate {
                        chatsById[update.chatId]?.let { existing ->
                            val positions = if (update.replaceAll) {
                                update.positions
                            } else {
                                mergePosition(existing.positions, update.positions.singleOrNull())
                            }
                            chatsById[update.chatId] = existing.copy(
                                positions = positions,
                                lastMessageDate = if (update.lastMessageDateChanged) {
                                    update.lastMessageDate
                                } else {
                                    existing.lastMessageDate
                                },
                            )
                        }
                    }
                    else -> Unit
                }
            }
        }
    }

    override suspend fun loadMore(list: ChatListKind, limit: Int): Boolean {
        require(limit > 0) { "limit must be positive" }
        chatsMutex.withLock { if (list in exhausted) return false }
        return try {
            engine.execute(ArchiveRequest.LoadChats(list, limit))
            true
        } catch (error: TelegramRequestException) {
            if (error.safeCategory() != TelegramFailureCategory.NotFound) throw error
            chatsMutex.withLock {
                exhausted += list
                exhaustedSnapshot = exhausted.toSet()
            }
            false
        }
    }

    override suspend fun resolveSender(sender: SenderRef): SenderIdentitySnapshot = when (sender) {
        is SenderRef.User -> resolveUserSender(sender)
        is SenderRef.Chat -> resolveChatSender(sender)
    }

    private suspend fun resolveUserSender(sender: SenderRef.User): SenderIdentitySnapshot {
        val result = try {
            engine.execute(ArchiveRequest.GetUser(sender.stableId)) as? ArchiveUserIdentityResult
                ?: throw TdlibProtocolException("Unexpected user response")
        } catch (error: TelegramRequestException) {
            if (!error.isIdentityUnavailable()) throw error
            return inaccessibleSender(sender, SenderIdentityKind.USER)
        }
        if (result.sender != sender) {
            throw TdlibProtocolInvariantException("GetUser returned a different user")
        }
        return SenderIdentitySnapshot(
            sender = sender,
            kind = SenderIdentityKind.USER,
            state = result.state,
            displayName = result.displayName,
            username = result.username,
            avatar = result.avatar,
            isChannel = false,
        )
    }

    private suspend fun resolveChatSender(sender: SenderRef.Chat): SenderIdentitySnapshot {
        val chat = try {
            resolveChat(sender.stableId)
        } catch (error: TelegramRequestException) {
            if (!error.isIdentityUnavailable()) throw error
            return inaccessibleSender(sender, SenderIdentityKind.CHAT_IDENTITY)
        }
        val supergroupIdentity = if (chat.kind == ChatKind.SUPERGROUP || chat.kind == ChatKind.CHANNEL) {
            val supergroupId = chat.telegramTypeId
                ?: throw TdlibProtocolException("Supergroup identifier is unavailable")
            try {
                val result = engine.execute(ArchiveRequest.GetSupergroupIdentity(supergroupId))
                    as? ArchiveSupergroupIdentityResult
                    ?: throw TdlibProtocolException("Unexpected supergroup response")
                if (result.supergroupId != supergroupId) {
                    throw TdlibProtocolInvariantException("GetSupergroup returned a different supergroup")
                }
                result
            } catch (error: TelegramRequestException) {
                if (!error.isIdentityUnavailable()) throw error
                return SenderIdentitySnapshot(
                    sender = sender,
                    kind = SenderIdentityKind.CHAT_IDENTITY,
                    state = SenderIdentityState.INACCESSIBLE,
                    displayName = chat.title,
                    username = null,
                    avatar = chat.photo,
                    isChannel = chat.kind == ChatKind.CHANNEL,
                )
            }
        } else {
            null
        }
        // A messageSenderChat remains its own chat identity. Never map it to an administrator user.
        return SenderIdentitySnapshot(
            sender = sender,
            kind = SenderIdentityKind.CHAT_IDENTITY,
            state = SenderIdentityState.ACTIVE,
            displayName = chat.title,
            username = supergroupIdentity?.username,
            avatar = chat.photo,
            isChannel = supergroupIdentity?.isChannel ?: when (chat.kind) {
                ChatKind.UNKNOWN -> null
                else -> false
            },
        )
    }

    private fun inaccessibleSender(
        sender: SenderRef,
        kind: SenderIdentityKind,
    ): SenderIdentitySnapshot = SenderIdentitySnapshot(
        sender = sender,
        kind = kind,
        state = SenderIdentityState.INACCESSIBLE,
        displayName = "",
        username = null,
        avatar = null,
        isChannel = if (kind == SenderIdentityKind.USER) false else null,
    )

    override fun searchLoadedChats(query: String, list: ChatListKind?): ChatSearchResult {
        val normalized = query.trim()
        val source = when (list) {
            ChatListKind.MAIN -> mainChats.value
            ChatListKind.ARCHIVE -> archivedChats.value
            null -> (mainChats.value + archivedChats.value).distinctBy { it.chatId }
        }
        val searchedLists = list?.let(::setOf) ?: ChatListKind.entries.toSet()
        return ChatSearchResult(
            chats = if (normalized.isEmpty()) source else source.filter {
                it.title.contains(normalized, ignoreCase = true)
            },
            canLoadMore = searchedLists.any { it !in exhaustedSnapshot },
        )
    }

    override suspend fun searchCurrentMembers(
        chatId: Long,
        query: String,
        pageSize: Int,
    ): CurrentMemberDirectory {
        require(chatId != 0L) { "chatId must not be zero" }
        require(pageSize in 1..200) { "pageSize must be between 1 and 200" }
        val normalizedQuery = query.trim()
        val chat = resolveChat(chatId)
        return when (chat.kind) {
            ChatKind.BASIC_GROUP -> basicGroupMembers(chat, normalizedQuery)
            ChatKind.SUPERGROUP, ChatKind.CHANNEL -> supergroupMembers(
                chat,
                normalizedQuery,
                pageSize,
            )
            else -> CurrentMemberDirectory(
                members = emptyList(),
                coverage = MemberCoverage.UNAVAILABLE,
                reason = MemberCoverageReason.UNSUPPORTED_CHAT_TYPE,
                approximateTotalCount = null,
            )
        }
    }

    private suspend fun resolveChat(chatId: Long): ChatSummary {
        chatsMutex.withLock { chatsById[chatId]?.let { return it } }
        val result = engine.execute(ArchiveRequest.GetChat(chatId)) as? ArchiveChatResult
            ?: throw TdlibProtocolException("Unexpected chat response")
        if (result.chat.chatId != chatId) {
            throw TdlibProtocolInvariantException("GetChat returned a different chat")
        }
        mutate { chatsById[result.chat.chatId] = result.chat }
        return result.chat
    }

    private suspend fun basicGroupMembers(
        chat: ChatSummary,
        query: String,
    ): CurrentMemberDirectory {
        val membersResult = try {
            if (query.isEmpty()) {
                val groupId = chat.telegramTypeId
                    ?: throw TdlibProtocolException("Basic group identifier is unavailable")
                val result = engine.execute(ArchiveRequest.GetBasicGroupMembers(groupId))
                    as? ArchiveBasicGroupMembersResult
                    ?: throw TdlibProtocolException("Unexpected basic group members response")
                ArchiveMembersResult(result.members, result.members.size)
            } else {
                engine.execute(ArchiveRequest.SearchMembers(chat.chatId, query, MAX_MEMBER_PAGE_SIZE))
                    as? ArchiveMembersResult
                    ?: throw TdlibProtocolException("Unexpected basic group search response")
            }
        } catch (error: TelegramRequestException) {
            if (!error.isMemberDirectoryUnavailable()) throw error
            return unavailableMembers(chat.kind, null)
        }
        val members = membersResult.members.distinctBy { it.sender }
        val complete = membersResult.approximateTotalCount <= membersResult.members.size
        return CurrentMemberDirectory(
            members = members,
            coverage = if (complete) MemberCoverage.COMPLETE else MemberCoverage.VISIBLE_SUBSET,
            reason = if (complete) MemberCoverageReason.NONE else MemberCoverageReason.MEMBERS_NOT_ACCESSIBLE,
            approximateTotalCount = membersResult.approximateTotalCount,
        )
    }

    private suspend fun supergroupMembers(
        chat: ChatSummary,
        query: String,
        pageSize: Int,
    ): CurrentMemberDirectory {
        val groupId = chat.telegramTypeId
            ?: throw TdlibProtocolException("Supergroup identifier is unavailable")
        val capabilities = try {
            engine.execute(ArchiveRequest.GetSupergroupCapabilities(groupId))
                as? ArchiveSupergroupCapabilitiesResult
                ?: throw TdlibProtocolException("Unexpected supergroup capabilities response")
        } catch (error: TelegramRequestException) {
            if (!error.isMemberDirectoryUnavailable()) throw error
            return unavailableMembers(chat.kind, null)
        }
        if (!capabilities.canGetMembers) {
            return unavailableMembers(chat.kind, capabilities.memberCount)
        }

        val members = linkedMapOf<SenderRef, CurrentMember>()
        var offset = 0
        var approximateTotal = if (query.isEmpty()) capabilities.memberCount else null
        var pages = 0
        try {
            while (true) {
                if (++pages > MAX_MEMBER_PAGES) {
                    throw TdlibProtocolException("Member pagination didn't terminate")
                }
                val result = engine.execute(
                    ArchiveRequest.GetSupergroupMembers(groupId, query, offset, pageSize),
                ) as? ArchiveMembersResult
                    ?: throw TdlibProtocolException("Unexpected supergroup members response")
                val rawCount = result.members.size
                result.members.forEach { members.putIfAbsent(it.sender, it) }
                if (query.isNotEmpty() || approximateTotal == null) {
                    result.approximateTotalCount.takeIf { it >= 0 }?.let {
                        approximateTotal = it
                    }
                }
                if (rawCount == 0) break
                offset += rawCount
                val expected = approximateTotal
                if (expected != null && offset >= expected) break
            }
        } catch (error: TelegramRequestException) {
            if (!error.isMemberDirectoryUnavailable()) throw error
            return unavailableMembers(chat.kind, capabilities.memberCount)
        }

        val expected = approximateTotal
        val incompleteVisibleSet = expected != null && members.size < expected
        return CurrentMemberDirectory(
            members = members.values.toList(),
            coverage = if (capabilities.hasHiddenMembers || incompleteVisibleSet) {
                MemberCoverage.VISIBLE_SUBSET
            } else {
                MemberCoverage.COMPLETE
            },
            reason = if (capabilities.hasHiddenMembers) {
                MemberCoverageReason.HIDDEN_MEMBERS
            } else if (incompleteVisibleSet) {
                MemberCoverageReason.MEMBERS_NOT_ACCESSIBLE
            } else {
                MemberCoverageReason.NONE
            },
            approximateTotalCount = approximateTotal,
        )
    }

    private fun unavailableMembers(kind: ChatKind, total: Int?): CurrentMemberDirectory =
        CurrentMemberDirectory(
            members = emptyList(),
            coverage = MemberCoverage.UNAVAILABLE,
            reason = if (kind == ChatKind.CHANNEL) {
                MemberCoverageReason.CHANNEL_PERMISSION_REQUIRED
            } else {
                MemberCoverageReason.MEMBERS_NOT_ACCESSIBLE
            },
            approximateTotalCount = total,
        )

    override fun scanHistoricalSenders(chatId: Long, pageSize: Int): Flow<SenderScanPage> = flow {
        scanHistoricalSenders(HistoricalSenderScanRequest(chatId, pageSize = pageSize)).collect {
            emit(it)
        }
    }

    override fun scanHistoricalSenders(
        request: HistoricalSenderScanRequest,
    ): Flow<SenderScanPage> = flow {
        val seen = request.existingSenders.toMutableSet()
        messageSearch.scan(
            MessageSearchRequest(
                chatId = request.chatId,
                fromMessageId = request.fromMessageId,
                limit = request.pageSize,
                contentKinds = MessageContentKind.entries.toSet(),
            ),
        ).collect { page ->
            val newSenders = page.messages.mapNotNull { it.sender }.filter(seen::add)
            emit(SenderScanPage(newSenders, page.scannedMessageCount, page.nextFromMessageId))
        }
    }

    private suspend fun mutate(block: () -> Unit) = chatsMutex.withLock {
        block()
        publishLocked()
    }

    private fun publishLocked() {
        mutableMainChats.value = sorted(ChatListKind.MAIN)
        mutableArchivedChats.value = sorted(ChatListKind.ARCHIVE)
    }

    private fun sorted(list: ChatListKind): List<ChatSummary> = chatsById.values.mapNotNull { chat ->
        val order = chat.positions.firstOrNull { it.list == list }?.order ?: return@mapNotNull null
        if (order == 0L) return@mapNotNull null
        chat to order
    }.sortedWith(compareByDescending<Pair<ChatSummary, Long>> { it.second }.thenByDescending { it.first.chatId })
        .map { it.first }

    private fun mergePosition(
        existing: List<ChatPosition>,
        changed: ChatPosition?,
    ): List<ChatPosition> {
        if (changed == null) return existing
        val without = existing.filterNot { it.list == changed.list }
        return if (changed.order == 0L) without else without + changed
    }

    private companion object {
        const val MAX_MEMBER_PAGE_SIZE = 200
        const val MAX_MEMBER_PAGES = 10_000
    }
}

private fun TelegramRequestException.isMemberDirectoryUnavailable(): Boolean =
    code == 400 || code == 403 || code == 404

private fun TelegramRequestException.isIdentityUnavailable(): Boolean =
    code == 404 || (code == 400 && serverMessage in IDENTITY_UNAVAILABLE_ERRORS)

private val IDENTITY_UNAVAILABLE_ERRORS = setOf(
    "USER_ID_INVALID",
    "USER_NOT_FOUND",
    "CHAT_ID_INVALID",
    "CHAT_NOT_FOUND",
    "User not found",
    "Chat not found",
)
