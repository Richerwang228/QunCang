package com.wangzexiang.quncang.telegram.tdlib

import com.wangzexiang.quncang.telegram.api.AuthState
import com.wangzexiang.quncang.telegram.api.ArchiveChatResult
import com.wangzexiang.quncang.telegram.api.ArchiveBasicGroupMembersResult
import com.wangzexiang.quncang.telegram.api.ArchiveFileResult
import com.wangzexiang.quncang.telegram.api.ArchiveMembersResult
import com.wangzexiang.quncang.telegram.api.ArchiveMessage
import com.wangzexiang.quncang.telegram.api.ArchiveMessageResult
import com.wangzexiang.quncang.telegram.api.ArchiveMessageContent
import com.wangzexiang.quncang.telegram.api.ArchiveMessagesResult
import com.wangzexiang.quncang.telegram.api.ArchiveRequest
import com.wangzexiang.quncang.telegram.api.ArchiveSupergroupCapabilitiesResult
import com.wangzexiang.quncang.telegram.api.ArchiveSupergroupIdentityResult
import com.wangzexiang.quncang.telegram.api.ArchiveUserIdentityResult
import com.wangzexiang.quncang.telegram.api.ChatKind
import com.wangzexiang.quncang.telegram.api.ChatListKind
import com.wangzexiang.quncang.telegram.api.ChatPosition
import com.wangzexiang.quncang.telegram.api.ChatSummary
import com.wangzexiang.quncang.telegram.api.CurrentMember
import com.wangzexiang.quncang.telegram.api.FormattedMessageText
import com.wangzexiang.quncang.telegram.api.DateTimeFormatting
import com.wangzexiang.quncang.telegram.api.DateTimePartPrecision
import com.wangzexiang.quncang.telegram.api.MemberStatus
import com.wangzexiang.quncang.telegram.api.MessagePage
import com.wangzexiang.quncang.telegram.api.MessageContentKind
import com.wangzexiang.quncang.telegram.api.MessageTextEntity
import com.wangzexiang.quncang.telegram.api.TextEntityParameters
import com.wangzexiang.quncang.telegram.api.SenderRef
import com.wangzexiang.quncang.telegram.api.SenderIdentityState
import com.wangzexiang.quncang.telegram.api.TextEntityKind
import com.wangzexiang.quncang.telegram.api.AuthenticationCodeDelivery
import com.wangzexiang.quncang.telegram.api.AuthenticationCodeInput
import com.wangzexiang.quncang.telegram.api.ProbeChat
import com.wangzexiang.quncang.telegram.api.ProbeChatResult
import com.wangzexiang.quncang.telegram.api.ProbeFileChanged
import com.wangzexiang.quncang.telegram.api.ProbeFileResult
import com.wangzexiang.quncang.telegram.api.ProbeMedia
import com.wangzexiang.quncang.telegram.api.ProbeMediaKind
import com.wangzexiang.quncang.telegram.api.ProbeMessage
import com.wangzexiang.quncang.telegram.api.ProbeHistoryMessage
import com.wangzexiang.quncang.telegram.api.ProbeMessageProperties
import com.wangzexiang.quncang.telegram.api.ProbeMessagePropertiesResult
import com.wangzexiang.quncang.telegram.api.ProbeMessageResult
import com.wangzexiang.quncang.telegram.api.ProbeMessagesResult
import com.wangzexiang.quncang.telegram.api.ProbeRequest
import com.wangzexiang.quncang.telegram.api.ProbeTarget
import com.wangzexiang.quncang.telegram.api.ResolvedProbeLink
import com.wangzexiang.quncang.telegram.api.ResolvedProbeLinkResult
import com.wangzexiang.quncang.telegram.api.TelegramRequest
import com.wangzexiang.quncang.telegram.api.TelegramRequestException
import com.wangzexiang.quncang.telegram.api.TelegramResult
import com.wangzexiang.quncang.telegram.api.TelegramProxy
import com.wangzexiang.quncang.telegram.api.TelegramProxyCredentials
import com.wangzexiang.quncang.telegram.api.TelegramProxyKind
import com.wangzexiang.quncang.telegram.api.TelegramProxySummary
import com.wangzexiang.quncang.telegram.api.TelegramUpdate
import com.wangzexiang.quncang.telegram.api.TelegramValue
import com.wangzexiang.quncang.telegram.api.TelegramFileSnapshot
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference
import org.drinkless.tdlib.Client
import org.drinkless.tdlib.TdApi

/** The only boundary in this module that owns an org.drinkless TDLib client reference. */
internal object OrgDrinklessTdlibClientAdapter {
    private val runtimeInitializer = TdlibRuntimeInitializer {
        Client.execute(TdApi.SetLogVerbosityLevel(0))
    }

    fun create(): TdlibTransport = ClientTransport()

    private class ClientTransport : TdlibTransport {
        private val started = AtomicBoolean(false)
        private val client = AtomicReference<Client?>()
        private val updates = AtomicReference<((TelegramUpdate) -> Unit)?>(null)

        override fun start(updateHandler: (TelegramUpdate) -> Unit) {
            check(started.compareAndSet(false, true)) { "TDLib transport was already started" }
            updates.set(updateHandler)
            try {
                client.set(
                    createAfterTdlibInitialization(runtimeInitializer) {
                        Client.create(
                            { value -> TdlibMapper.toUpdate(value)?.let { updates.get()?.invoke(it) } },
                            { /* Never log callback exceptions; the engine owns error presentation. */ },
                            { /* Never log callback exceptions; request callbacks report safe failures. */ },
                        )
                    },
                )
            } catch (error: Throwable) {
                updates.set(null)
                throw error
            }
        }

        override fun send(
            request: TelegramRequest,
            resultHandler: (Result<TelegramResult>) -> Unit,
        ) {
            val activeClient = client.get()
            if (activeClient == null) {
                resultHandler(Result.failure(TelegramRequestException(500)))
                return
            }

            val function = TdlibMapper.toFunction(request)
            try {
                activeClient.send(
                    function,
                    { value -> resultHandler(TdlibMapper.toResult(request, value)) },
                    { /* A callback consumer failure must not trigger the callback a second time. */ },
                )
            } catch (_: Throwable) {
                resultHandler(Result.failure(TelegramRequestException(500)))
            } finally {
                // nativeClientSend serializes the function before returning. Don't retain the key in Java.
                if (function is TdApi.SetTdlibParameters) {
                    function.databaseEncryptionKey?.fill(0)
                }
            }
        }

        /** Close is an explicit TDLib request; disposal only releases this adapter's references. */
        override fun dispose() {
            updates.set(null)
            client.set(null)
        }
    }
}

/** Process-scoped fail-closed initialization. A failed native call remains retryable. */
internal class TdlibRuntimeInitializer(
    private val disableNativeLogging: () -> Unit,
) {
    @Volatile
    private var initialized = false

    fun initialize() {
        if (initialized) return
        synchronized(this) {
            if (initialized) return
            disableNativeLogging()
            initialized = true
        }
    }
}

internal inline fun <T> createAfterTdlibInitialization(
    initializer: TdlibRuntimeInitializer,
    createClient: () -> T,
): T {
    initializer.initialize()
    return createClient()
}

/** Pure mappings kept independent of [Client] construction so JVM tests never load JNI. */
internal object TdlibMapper {
    private fun Set<MessageContentKind>.toTdlibSearchFilter(): TdApi.SearchMessagesFilter? = when (this) {
        setOf(MessageContentKind.PHOTO) -> TdApi.SearchMessagesFilterPhoto()
        setOf(MessageContentKind.VIDEO) -> TdApi.SearchMessagesFilterVideo()
        setOf(MessageContentKind.PHOTO, MessageContentKind.VIDEO) ->
            TdApi.SearchMessagesFilterPhotoAndVideo()
        else -> null
    }
    fun toFunction(request: TelegramRequest): TdApi.Function<out TdApi.Object> = when (request) {
        is TelegramRequest.GetOption -> TdApi.GetOption(request.name)
        TelegramRequest.Close -> TdApi.Close()
        TelegramRequest.LogOut -> TdApi.LogOut()
        TelegramRequest.GetProxies -> TdApi.GetProxies()
        TelegramRequest.DisableProxy -> TdApi.DisableProxy()
        is TelegramRequest.PingProxy -> TdApi.PingProxy(request.proxy?.toTdlib())
        is TelegramRequest.AddProxy -> TdApi.AddProxy(request.proxy.toTdlib(), request.enable, "群藏")
        is TelegramRequest.EnableProxy -> TdApi.EnableProxy(request.proxyId)
        is TelegramRequest.RemoveProxy -> TdApi.RemoveProxy(request.proxyId)
        is TelegramRequest.SetTdlibParameters -> request.parameters.run {
            TdApi.SetTdlibParameters(
                useTestDc,
                databaseDirectory,
                filesDirectory,
                databaseEncryptionKeyCopy(),
                useFileDatabase,
                useChatInfoDatabase,
                useMessageDatabase,
                useSecretChats,
                credentials.apiId,
                credentials.apiHash,
                systemLanguageCode,
                deviceModel,
                systemVersion,
                applicationVersion,
            )
        }
        is TelegramRequest.Authentication.SetPhoneNumber ->
            TdApi.SetAuthenticationPhoneNumber(request.phoneNumber, null)
        is TelegramRequest.Authentication.CheckCode -> TdApi.CheckAuthenticationCode(request.code)
        is TelegramRequest.Authentication.CheckPassword ->
            TdApi.CheckAuthenticationPassword(request.password)
        is TelegramRequest.Authentication.SetEmailAddress ->
            TdApi.SetAuthenticationEmailAddress(request.emailAddress)
        is TelegramRequest.Authentication.CheckEmailCode ->
            TdApi.CheckAuthenticationEmailCode(TdApi.EmailAddressAuthenticationCode(request.code))
        TelegramRequest.Authentication.ResendCode -> TdApi.ResendAuthenticationCode(null)
        is TelegramRequest.Authentication.RegisterUser -> TdApi.RegisterUser(
            request.firstName,
            request.lastName,
            request.disableNotification,
        )
        is TelegramRequest.Authentication.RequestQrCodeAuthentication ->
            TdApi.RequestQrCodeAuthentication(request.otherUserIds.toLongArray())
        is ProbeRequest.GetChat -> TdApi.GetChat(request.chatId)
        is ProbeRequest.ResolveMessageLink -> TdApi.GetMessageLinkInfo(request.url)
        is ProbeRequest.GetMessage -> TdApi.GetMessage(
            request.target.chatId,
            request.target.messageId,
        )
        is ProbeRequest.GetMessageProperties -> TdApi.GetMessageProperties(
            request.target.chatId,
            request.target.messageId,
        )
        is ProbeRequest.GetAlbumHistory -> TdApi.GetChatHistory(
            request.target.chatId,
            request.target.messageId,
            -50,
            100,
            false,
        )
        is ProbeRequest.DownloadFile -> TdApi.DownloadFile(
            request.fileId,
            request.priority,
            0,
            0,
            false,
        )
        is ProbeRequest.CancelDownloadFile -> TdApi.CancelDownloadFile(request.fileId, false)
        is ArchiveRequest.LoadChats -> TdApi.LoadChats(request.list.toTdlib(), request.limit)
        is ArchiveRequest.GetChat -> TdApi.GetChat(request.chatId)
        is ArchiveRequest.GetUser -> TdApi.GetUser(request.userId)
        is ArchiveRequest.GetSupergroupIdentity -> TdApi.GetSupergroup(request.supergroupId)
        is ArchiveRequest.SearchMembers -> TdApi.SearchChatMembers(
            request.chatId,
            request.query,
            request.limit,
            null,
        )
        is ArchiveRequest.GetBasicGroupMembers -> TdApi.GetBasicGroupFullInfo(request.basicGroupId)
        is ArchiveRequest.GetSupergroupCapabilities -> TdApi.GetSupergroupFullInfo(request.supergroupId)
        is ArchiveRequest.GetSupergroupMembers -> TdApi.GetSupergroupMembers(
            request.supergroupId,
            request.query.takeIf { it.isNotEmpty() }?.let(TdApi::SupergroupMembersFilterSearch),
            request.offset,
            request.limit,
        )
        is ArchiveRequest.SearchMessages -> TdApi.SearchChatMessages(
            request.chatId,
            null,
            "",
            request.sender?.toTdlib(),
            request.fromMessageId,
            0,
            request.limit,
            request.contentKinds.toTdlibSearchFilter(),
        )
        is ArchiveRequest.GetMessage -> TdApi.GetMessage(request.chatId, request.messageId)
        is ArchiveRequest.GetMessageByDate -> TdApi.GetChatMessageByDate(request.chatId, request.date)
        is ArchiveRequest.DownloadFile -> TdApi.DownloadFile(
            request.fileId,
            request.priority,
            0,
            0,
            false,
        )
        is ArchiveRequest.CancelDownloadFile -> TdApi.CancelDownloadFile(request.fileId, false)
    }

    fun toResult(request: TelegramRequest, value: TdApi.Object): Result<TelegramResult> = when (value) {
        is TdApi.Ok -> Result.success(TelegramResult.Ok)
        is TdApi.OptionValue -> {
            val optionName = (request as? TelegramRequest.GetOption)?.name
                ?: return Result.failure(TelegramRequestException(500))
            Result.success(TelegramResult.Option(optionName, value.toTelegramValue()))
        }
        is TdApi.AddedProxies -> Result.success(
            TelegramResult.ProxyList(value.proxies.orEmpty().filterNotNull().mapNotNull { it.toSummary() }),
        )
        is TdApi.AddedProxy -> value.toSummary()?.let { TelegramResult.ProxyAdded(it) }
            ?.let(Result.Companion::success)
            ?: Result.failure(TdlibProtocolInvariantException("TDLib returned an invalid proxy"))
        is TdApi.Seconds -> if (value.seconds.isFinite() && value.seconds >= 0.0) {
            Result.success(TelegramResult.ProxyPing(value.seconds))
        } else {
            Result.failure(TdlibProtocolInvariantException("TDLib returned an invalid proxy latency"))
        }
        is TdApi.Error -> if (value.code == 406) {
            // TDLib documents 406 callback messages as internal diagnostics. Don't read or retain it.
            Result.failure(TelegramRequestException(406))
        } else {
            Result.failure(TelegramRequestException(value.code, value.message))
        }
        is TdApi.Chat -> when {
            request is ArchiveRequest.GetChat && value.id == request.chatId ->
                Result.success(ArchiveChatResult(value.toChatSummary()))
            request is ProbeRequest.GetChat && value.id == request.chatId ->
                Result.success(ProbeChatResult(ProbeChat(value.hasProtectedContent)))
            request is ArchiveRequest.GetChat || request is ProbeRequest.GetChat ->
                Result.failure(TdlibProtocolInvariantException("TDLib returned a different chat"))
            else -> Result.failure(TdlibProtocolInvariantException("Unexpected chat response"))
        }
        is TdApi.User -> if (request is ArchiveRequest.GetUser && value.id == request.userId) {
            Result.success(
                ArchiveUserIdentityResult(
                    sender = SenderRef.User(value.id),
                    state = when {
                        value.type is TdApi.UserTypeDeleted -> SenderIdentityState.DELETED
                        !value.haveAccess -> SenderIdentityState.INACCESSIBLE
                        else -> SenderIdentityState.ACTIVE
                    },
                    displayName = listOf(value.firstName, value.lastName)
                        .map { it.orEmpty() }
                        .filter(String::isNotBlank)
                        .joinToString(" "),
                    username = value.usernames?.activeUsernames.orEmpty()
                        .firstOrNull { !it.isNullOrBlank() },
                    avatar = value.profilePhoto?.small?.toFileSnapshot(),
                    maskedPhoneNumber = value.phoneNumber?.takeIf(String::isNotBlank)?.let(::maskPhoneNumber),
                ),
            )
        } else {
            Result.failure(TdlibProtocolInvariantException("Unexpected or mismatched user response"))
        }
        is TdApi.Supergroup -> if (
            request is ArchiveRequest.GetSupergroupIdentity && value.id == request.supergroupId
        ) {
            Result.success(
                ArchiveSupergroupIdentityResult(
                    supergroupId = value.id,
                    username = value.usernames?.activeUsernames.orEmpty()
                        .firstOrNull { !it.isNullOrBlank() },
                    isChannel = value.isChannel,
                ),
            )
        } else {
            Result.failure(
                TdlibProtocolInvariantException("Unexpected or mismatched supergroup response"),
            )
        }
        is TdApi.Message -> when (request) {
            is ArchiveRequest.GetMessage -> if (
                value.chatId == request.chatId && value.id == request.messageId
            ) {
                value.toArchiveMessage()?.let { Result.success(ArchiveMessageResult(it)) }
                    ?: Result.failure(TdlibProtocolInvariantException("Unsupported message content"))
            } else Result.failure(TdlibProtocolInvariantException("TDLib returned a different message"))
            is ArchiveRequest.GetMessageByDate -> if (
                value.chatId == request.chatId && value.date <= request.date
            ) {
                value.toArchiveMessage()?.let { Result.success(ArchiveMessageResult(it)) }
                    ?: Result.failure(TdlibProtocolInvariantException("Unsupported date anchor content"))
            } else Result.failure(TdlibProtocolInvariantException("TDLib returned an invalid date anchor"))
            else -> Result.success(ProbeMessageResult(value.toProbeMessage()))
        }
        is TdApi.File -> when (request) {
            is ArchiveRequest.DownloadFile -> Result.success(ArchiveFileResult(value.toFileSnapshot()))
            else -> Result.success(ProbeFileResult(value.toFileSnapshot()))
        }
        is TdApi.ChatMembers -> Result.success(
            ArchiveMembersResult(
                members = value.members.orEmpty().filterNotNull().mapNotNull { it.toCurrentMember() },
                approximateTotalCount = value.totalCount,
            ),
        )
        is TdApi.BasicGroupFullInfo -> Result.success(
            ArchiveBasicGroupMembersResult(
                value.members.orEmpty().filterNotNull().mapNotNull { it.toCurrentMember() },
            ),
        )
        is TdApi.SupergroupFullInfo -> Result.success(
            ArchiveSupergroupCapabilitiesResult(
                canGetMembers = value.canGetMembers,
                hasHiddenMembers = value.hasHiddenMembers,
                memberCount = value.memberCount.takeIf { it > 0 },
            ),
        )
        is TdApi.FoundChatMessages -> Result.success(
            ArchiveMessagesResult(
                MessagePage(
                    messages = value.messages.orEmpty().filterNotNull().mapNotNull { it.toArchiveMessage() },
                    nextFromMessageId = value.nextFromMessageId,
                    approximateTotalCount = value.totalCount,
                    scannedMessageCount = value.messages.orEmpty().count { it != null },
                ),
            ),
        )
        is TdApi.MessageLinkInfo -> {
            val message = value.message
            if (value.chatId == 0L || message == null || message.id == 0L) {
                Result.failure(TelegramRequestException(404))
            } else {
                Result.success(
                    ResolvedProbeLinkResult(
                        ResolvedProbeLink(
                            target = ProbeTarget(value.chatId, message.id),
                            isPublic = value.isPublic,
                            forAlbum = value.forAlbum,
                        ),
                    ),
                )
            }
        }
        is TdApi.MessageProperties -> Result.success(
            ProbeMessagePropertiesResult(
                ProbeMessageProperties(
                    canBeSaved = value.canBeSaved,
                    hasProtectedContentByCurrentUser = value.hasProtectedContentByCurrentUser,
                    hasProtectedContentByOtherUser = value.hasProtectedContentByOtherUser,
                ),
            ),
        )
        is TdApi.Messages -> Result.success(
            ProbeMessagesResult(
                value.messages.orEmpty().filterNotNull().mapNotNull { message ->
                    if (message.chatId == 0L || message.id == 0L) null else ProbeHistoryMessage(
                        ProbeTarget(message.chatId, message.id),
                        message.toProbeMessage(),
                    )
                },
            ),
        )
        else -> Result.failure(TelegramRequestException(500))
    }

    private fun TelegramProxy.toTdlib(): TdApi.Proxy = TdApi.Proxy(
        server,
        port,
        when (val value = credentials) {
            is TelegramProxyCredentials.Socks5 -> TdApi.ProxyTypeSocks5(value.username, value.password)
            is TelegramProxyCredentials.MtProto -> TdApi.ProxyTypeMtproto(value.secret)
        },
    )

    private fun TdApi.AddedProxy.toSummary(): TelegramProxySummary? {
        val endpoint = proxy ?: return null
        val kind = when (endpoint.type) {
            is TdApi.ProxyTypeSocks5 -> TelegramProxyKind.SOCKS5
            is TdApi.ProxyTypeMtproto -> TelegramProxyKind.MTPROTO
            else -> return null
        }
        if (id <= 0 || endpoint.server.isNullOrBlank() || endpoint.port !in 1..65_535) return null
        return TelegramProxySummary(id, endpoint.server, endpoint.port, kind, isEnabled)
    }

    fun toUpdate(value: TdApi.Object): TelegramUpdate? = when (value) {
        is TdApi.UpdateAuthorizationState ->
            TelegramUpdate.AuthorizationStateChanged(toAuthState(value.authorizationState))
        is TdApi.UpdateFile -> value.file?.let { ProbeFileChanged(it.toFileSnapshot()) }
        is TdApi.UpdateNewChat -> value.chat?.let {
            TelegramUpdate.ChatSnapshotChanged(it.toChatSummary())
        }
        is TdApi.UpdateChatTitle -> TelegramUpdate.ChatTitleChanged(value.chatId, value.title.orEmpty())
        is TdApi.UpdateChatPhoto -> TelegramUpdate.ChatPhotoChanged(
            value.chatId,
            value.photo?.small?.toFileSnapshot(),
        )
        is TdApi.UpdateChatHasProtectedContent -> TelegramUpdate.ChatProtectedContentChanged(
            value.chatId,
            value.hasProtectedContent,
        )
        is TdApi.UpdateChatPosition -> TelegramUpdate.ChatPositionsChanged(
            value.chatId,
            listOfNotNull(value.position?.toPosition()),
            replaceAll = false,
        )
        is TdApi.UpdateChatLastMessage -> TelegramUpdate.ChatPositionsChanged(
            value.chatId,
            value.positions.orEmpty().filterNotNull().mapNotNull { it.toPosition() },
            value.lastMessage?.date,
            lastMessageDateChanged = true,
        )
        is TdApi.UpdateChatDraftMessage -> TelegramUpdate.ChatPositionsChanged(
            value.chatId,
            value.positions.orEmpty().filterNotNull().mapNotNull { it.toPosition() },
        )
        else -> null
    }

    private fun ChatListKind.toTdlib(): TdApi.ChatList = when (this) {
        ChatListKind.MAIN -> TdApi.ChatListMain()
        ChatListKind.ARCHIVE -> TdApi.ChatListArchive()
    }

    private fun SenderRef.toTdlib(): TdApi.MessageSender = when (this) {
        is SenderRef.User -> TdApi.MessageSenderUser(stableId)
        is SenderRef.Chat -> TdApi.MessageSenderChat(stableId)
    }

    private fun TdApi.MessageSender?.toSenderRef(): SenderRef? = when (this) {
        is TdApi.MessageSenderUser -> userId.takeIf { it != 0L }?.let(SenderRef::User)
        is TdApi.MessageSenderChat -> chatId.takeIf { it != 0L }?.let(SenderRef::Chat)
        else -> null
    }

    private fun TdApi.ChatList?.toListKind(): ChatListKind? = when (this) {
        is TdApi.ChatListMain -> ChatListKind.MAIN
        is TdApi.ChatListArchive -> ChatListKind.ARCHIVE
        else -> null
    }

    private fun TdApi.ChatPosition.toPosition(): ChatPosition? {
        val kind = list.toListKind() ?: return null
        return ChatPosition(kind, order)
    }

    private fun TdApi.Chat.toChatSummary(): ChatSummary = ChatSummary(
        chatId = id,
        title = title.orEmpty(),
        kind = when (val chatType = type) {
            is TdApi.ChatTypePrivate -> ChatKind.PRIVATE
            is TdApi.ChatTypeBasicGroup -> ChatKind.BASIC_GROUP
            is TdApi.ChatTypeSupergroup -> if (chatType.isChannel) ChatKind.CHANNEL else ChatKind.SUPERGROUP
            is TdApi.ChatTypeSecret -> ChatKind.SECRET
            else -> ChatKind.UNKNOWN
        },
        hasProtectedContent = hasProtectedContent,
        photo = photo?.small?.toFileSnapshot(),
        lastMessageDate = lastMessage?.date,
        positions = positions.orEmpty().filterNotNull().mapNotNull { it.toPosition() },
        telegramTypeId = when (val chatType = type) {
            is TdApi.ChatTypeBasicGroup -> chatType.basicGroupId
            is TdApi.ChatTypeSupergroup -> chatType.supergroupId
            else -> null
        },
    )

    private fun TdApi.ChatMember.toCurrentMember(): CurrentMember? {
        val sender = memberId.toSenderRef() ?: return null
        return CurrentMember(
        sender = sender,
        tag = tag.orEmpty(),
        joinedChatDate = joinedChatDate.coerceAtLeast(0),
        status = when (status) {
            is TdApi.ChatMemberStatusCreator -> MemberStatus.CREATOR
            is TdApi.ChatMemberStatusAdministrator -> MemberStatus.ADMINISTRATOR
            is TdApi.ChatMemberStatusMember -> MemberStatus.MEMBER
            is TdApi.ChatMemberStatusRestricted -> MemberStatus.RESTRICTED
            is TdApi.ChatMemberStatusLeft -> MemberStatus.LEFT
            is TdApi.ChatMemberStatusBanned -> MemberStatus.BANNED
            else -> MemberStatus.UNKNOWN
        },
        )
    }

    private fun TdApi.Message.toArchiveMessage(): ArchiveMessage? {
        val validChatId = chatId.takeIf { it != 0L } ?: return null
        val validMessageId = id.takeIf { it != 0L } ?: return null
        return ArchiveMessage(
        chatId = validChatId,
        messageId = validMessageId,
        sender = senderId.toSenderRef(),
        date = date.coerceAtLeast(0),
        editDate = editDate.coerceAtLeast(0),
        canBeSaved = canBeSaved,
        mediaAlbumId = mediaAlbumId,
        replyToMessageId = (replyTo as? TdApi.MessageReplyToMessage)?.messageId?.takeIf { it != 0L },
        content = content.toArchiveContent(),
        )
    }

    private fun TdApi.MessageContent?.toArchiveContent(): ArchiveMessageContent = when (this) {
        is TdApi.MessageText -> ArchiveMessageContent.Text(text.toFormattedText())
        is TdApi.MessagePhoto -> {
            val original = photo?.sizes.orEmpty().filterNotNull().maxWithOrNull(
                compareBy<TdApi.PhotoSize>(
                    { it.width.toLong() * it.height.toLong() },
                    { it.photo?.size ?: 0L },
                    { it.photo?.expectedSize ?: 0L },
                ),
            )
            if (original?.photo == null) ArchiveMessageContent.Other("messagePhoto:noOriginal") else {
                ArchiveMessageContent.Photo(
                    original.photo.toFileSnapshot(),
                    original.width.coerceAtLeast(0),
                    original.height.coerceAtLeast(0),
                    caption.toFormattedText(),
                    photo.toMediaThumbnail(original.photo.id),
                )
            }
        }
        is TdApi.MessageVideo -> if (video?.video == null) {
            ArchiveMessageContent.Other("messageVideo:noOriginal")
        } else {
            ArchiveMessageContent.Video(
                video.video.toFileSnapshot(),
                video.width.coerceAtLeast(0),
                video.height.coerceAtLeast(0),
                video.duration.coerceAtLeast(0),
                video.fileName.orEmpty(),
                video.mimeType.orEmpty(),
                caption.toFormattedText(),
                video.minithumbnail.toMediaThumbnail(video.thumbnail, video.video.id),
            )
        }
        is TdApi.MessageDocument -> if (document?.document == null) {
            ArchiveMessageContent.Other("messageDocument:noOriginal")
        } else {
            ArchiveMessageContent.Document(
                document.document.toFileSnapshot(),
                document.fileName.orEmpty(),
                document.mimeType.orEmpty(),
                caption.toFormattedText(),
            )
        }
        else -> ArchiveMessageContent.Other("constructor:${this?.getConstructor() ?: 0}")
    }

    private fun TdApi.Photo.toMediaThumbnail(originalFileId: Int): ArchiveMessageContent.MediaThumbnail? {
        val small = sizes.orEmpty().filterNotNull()
            .filter { it.photo != null && it.photo.id != originalFileId }
            .minWithOrNull(compareBy<TdApi.PhotoSize> { it.width.toLong() * it.height }.thenBy { it.photo.id })
        return minithumbnail.toMediaThumbnail(
            small?.let { TdApi.Thumbnail(TdApi.ThumbnailFormatJpeg(), it.width, it.height, it.photo) },
            originalFileId,
        )
    }

    private fun TdApi.Minithumbnail?.toMediaThumbnail(
        thumbnail: TdApi.Thumbnail?,
        originalFileId: Int,
    ): ArchiveMessageContent.MediaThumbnail? {
        val safeFile = thumbnail?.file?.takeIf { it.id > 0 && it.id != originalFileId }
        val inline = this?.data?.takeIf { it.isNotEmpty() }
        if (inline == null && safeFile == null) return null
        return ArchiveMessageContent.MediaThumbnail(
            inlineJpeg = inline,
            file = safeFile?.toFileSnapshot(),
            width = (thumbnail?.width ?: this?.width ?: 0).coerceAtLeast(0),
            height = (thumbnail?.height ?: this?.height ?: 0).coerceAtLeast(0),
        )
    }

    private fun TdApi.FormattedText?.toFormattedText(): FormattedMessageText {
        if (this == null) return FormattedMessageText("")
        return FormattedMessageText(
            text = requireNotNull(text) { "TDLib returned formatted text without text" },
            entities = requireNotNull(entities) { "TDLib returned formatted text without entities" }
                .map { rawEntity ->
                    val entity = requireNotNull(rawEntity) { "TDLib returned a null text entity" }
                    val type = requireNotNull(entity.type) { "TDLib returned a text entity without a type" }
                    MessageTextEntity(
                        entity.offset,
                        entity.length,
                        when (type) {
                            is TdApi.TextEntityTypeMention -> TextEntityKind.MENTION
                            is TdApi.TextEntityTypeHashtag -> TextEntityKind.HASHTAG
                            is TdApi.TextEntityTypeCashtag -> TextEntityKind.CASHTAG
                            is TdApi.TextEntityTypeBotCommand -> TextEntityKind.BOT_COMMAND
                            is TdApi.TextEntityTypeUrl -> TextEntityKind.URL
                            is TdApi.TextEntityTypeEmailAddress -> TextEntityKind.EMAIL
                            is TdApi.TextEntityTypePhoneNumber -> TextEntityKind.PHONE
                            is TdApi.TextEntityTypeBankCardNumber -> TextEntityKind.BANK_CARD
                            is TdApi.TextEntityTypeBold -> TextEntityKind.BOLD
                            is TdApi.TextEntityTypeItalic -> TextEntityKind.ITALIC
                            is TdApi.TextEntityTypeUnderline -> TextEntityKind.UNDERLINE
                            is TdApi.TextEntityTypeStrikethrough -> TextEntityKind.STRIKETHROUGH
                            is TdApi.TextEntityTypeSpoiler -> TextEntityKind.SPOILER
                            is TdApi.TextEntityTypeCode -> TextEntityKind.CODE
                            is TdApi.TextEntityTypePre -> TextEntityKind.PRE
                            is TdApi.TextEntityTypePreCode -> TextEntityKind.PRE_CODE
                            is TdApi.TextEntityTypeBlockQuote -> TextEntityKind.BLOCK_QUOTE
                            is TdApi.TextEntityTypeExpandableBlockQuote -> TextEntityKind.EXPANDABLE_BLOCK_QUOTE
                            is TdApi.TextEntityTypeTextUrl -> TextEntityKind.TEXT_URL
                            is TdApi.TextEntityTypeMentionName -> TextEntityKind.MENTION_NAME
                            is TdApi.TextEntityTypeCustomEmoji -> TextEntityKind.CUSTOM_EMOJI
                            is TdApi.TextEntityTypeMediaTimestamp -> TextEntityKind.MEDIA_TIMESTAMP
                            is TdApi.TextEntityTypeDateTime -> TextEntityKind.DATE_TIME
                            else -> TextEntityKind.OTHER
                        },
                        parameters = type.toEntityParameters(),
                    )
                },
        )
    }

    private fun TdApi.TextEntityType.toEntityParameters(): TextEntityParameters = when (this) {
        is TdApi.TextEntityTypePreCode -> TextEntityParameters.PreCode(
            requireNotNull(language) { "TDLib returned pre-code without a language" },
        )
        is TdApi.TextEntityTypeTextUrl -> TextEntityParameters.TextUrl(
            requireNotNull(url) { "TDLib returned text-url without a URL" },
        )
        is TdApi.TextEntityTypeMentionName -> TextEntityParameters.MentionName(userId)
        is TdApi.TextEntityTypeCustomEmoji -> TextEntityParameters.CustomEmoji(customEmojiId)
        is TdApi.TextEntityTypeMediaTimestamp -> TextEntityParameters.MediaTimestamp(mediaTimestamp)
        is TdApi.TextEntityTypeDateTime -> TextEntityParameters.DateTime(
            unixTime = unixTime,
            formatting = formattingType.toDateTimeFormatting(),
        )
        is TdApi.TextEntityTypeMention,
        is TdApi.TextEntityTypeHashtag,
        is TdApi.TextEntityTypeCashtag,
        is TdApi.TextEntityTypeBotCommand,
        is TdApi.TextEntityTypeUrl,
        is TdApi.TextEntityTypeEmailAddress,
        is TdApi.TextEntityTypePhoneNumber,
        is TdApi.TextEntityTypeBankCardNumber,
        is TdApi.TextEntityTypeBold,
        is TdApi.TextEntityTypeItalic,
        is TdApi.TextEntityTypeUnderline,
        is TdApi.TextEntityTypeStrikethrough,
        is TdApi.TextEntityTypeSpoiler,
        is TdApi.TextEntityTypeCode,
        is TdApi.TextEntityTypePre,
        is TdApi.TextEntityTypeBlockQuote,
        is TdApi.TextEntityTypeExpandableBlockQuote -> TextEntityParameters.None
        else -> TextEntityParameters.RawUnknown(getConstructor())
    }

    private fun TdApi.DateTimeFormattingType?.toDateTimeFormatting(): DateTimeFormatting = when (this) {
        null -> DateTimeFormatting.Original
        is TdApi.DateTimeFormattingTypeRelative -> DateTimeFormatting.Relative
        is TdApi.DateTimeFormattingTypeAbsolute -> DateTimeFormatting.Absolute(
            timePrecision = timePrecision.toPartPrecision(),
            datePrecision = datePrecision.toPartPrecision(),
            showDayOfWeek = showDayOfWeek,
        )
        else -> DateTimeFormatting.RawUnknown(getConstructor())
    }

    private fun TdApi.DateTimePartPrecision?.toPartPrecision(): DateTimePartPrecision = when (this) {
        is TdApi.DateTimePartPrecisionNone -> DateTimePartPrecision.None
        is TdApi.DateTimePartPrecisionShort -> DateTimePartPrecision.Short
        is TdApi.DateTimePartPrecisionLong -> DateTimePartPrecision.Long
        null -> DateTimePartPrecision.RawUnknown(null)
        else -> DateTimePartPrecision.RawUnknown(getConstructor())
    }

    private fun TdApi.Message.toProbeMessage(): ProbeMessage = ProbeMessage(
        canBeSaved = canBeSaved,
        media = when (val messageContent = content) {
            is TdApi.MessagePhoto -> messageContent.photo?.sizes
                ?.filterNotNull()
                ?.maxWithOrNull(
                    compareBy<TdApi.PhotoSize>(
                        { it.width.toLong() * it.height.toLong() },
                        { it.photo?.size ?: 0L },
                        { it.photo?.expectedSize ?: 0L },
                    ),
                )
                ?.takeIf { it.photo != null }
                ?.let { original ->
                    ProbeMedia(
                        kind = ProbeMediaKind.PHOTO,
                        file = original.photo.toFileSnapshot(),
                        width = original.width.coerceAtLeast(0),
                        height = original.height.coerceAtLeast(0),
                        durationSeconds = null,
                        mimeType = "image/jpeg",
                    )
                }
            is TdApi.MessageVideo -> messageContent.video?.video?.let { original ->
                ProbeMedia(
                    kind = ProbeMediaKind.VIDEO,
                    file = original.toFileSnapshot(),
                    width = messageContent.video.width.coerceAtLeast(0),
                    height = messageContent.video.height.coerceAtLeast(0),
                    durationSeconds = messageContent.video.duration.coerceAtLeast(0),
                    mimeType = messageContent.video.mimeType.orEmpty(),
                )
            }
            else -> null
        },
        mediaAlbumId = mediaAlbumId,
    )

    private fun TdApi.File.toFileSnapshot(): TelegramFileSnapshot {
        val localState = local
        return TelegramFileSnapshot(
            fileId = id,
            declaredSize = size.coerceAtLeast(0),
            expectedSize = expectedSize.coerceAtLeast(0),
            localPath = localState?.path.orEmpty(),
            canBeDownloaded = localState?.canBeDownloaded == true,
            isDownloadingActive = localState?.isDownloadingActive == true,
            isDownloadingCompleted = localState?.isDownloadingCompleted == true,
            downloadedSize = localState?.downloadedSize?.coerceAtLeast(0) ?: 0,
            downloadOffset = localState?.downloadOffset?.coerceAtLeast(0) ?: 0,
            downloadedPrefixSize = localState?.downloadedPrefixSize?.coerceAtLeast(0) ?: 0,
        )
    }

    fun toAuthState(state: TdApi.AuthorizationState): AuthState = when (state) {
        is TdApi.AuthorizationStateWaitTdlibParameters -> AuthState.Initializing
        is TdApi.AuthorizationStateWaitPhoneNumber -> AuthState.AwaitingPhoneNumber
        is TdApi.AuthorizationStateWaitPremiumPurchase ->
            AuthState.PremiumPurchaseRequired(state.premiumDayCount)
        is TdApi.AuthorizationStateWaitEmailAddress -> AuthState.AwaitingEmailAddress(
            allowAppleId = state.allowAppleId,
            allowGoogleId = state.allowGoogleId,
        )
        is TdApi.AuthorizationStateWaitEmailCode -> {
            val info = state.codeInfo
            if (info == null) unsupported(state) else AuthState.AwaitingEmailCode(
                addressPattern = info.emailAddressPattern.orEmpty(),
                length = info.length,
            )
        }
        is TdApi.AuthorizationStateWaitCode -> {
            val info = state.codeInfo
            if (info == null) unsupported(state) else AuthState.AwaitingCode(
                phoneNumberPattern = maskPhoneNumber(info.phoneNumber),
                length = authenticationCodeLength(info.type),
                resendAfterSeconds = info.timeout.coerceAtLeast(0),
                input = authenticationCodeInput(info.type),
            )
        }
        is TdApi.AuthorizationStateWaitOtherDeviceConfirmation ->
            AuthState.AwaitingOtherDeviceConfirmation(state.link.orEmpty())
        is TdApi.AuthorizationStateWaitRegistration -> {
            val terms = state.termsOfService
            if (terms == null) unsupported(state) else AuthState.AwaitingRegistration(
                termsOfServiceText = terms.text?.text,
                minimumUserAge = terms.minUserAge.takeIf { it > 0 },
                showPopup = terms.showPopup,
            )
        }
        is TdApi.AuthorizationStateWaitPassword -> AuthState.AwaitingPassword(
            hint = state.passwordHint.orEmpty(),
            hasRecoveryEmailAddress = state.hasRecoveryEmailAddress,
            recoveryEmailAddressPattern = state.recoveryEmailAddressPattern.orEmpty(),
        )
        is TdApi.AuthorizationStateReady -> AuthState.Ready
        is TdApi.AuthorizationStateLoggingOut -> AuthState.LoggingOut
        is TdApi.AuthorizationStateClosing -> AuthState.Closing
        is TdApi.AuthorizationStateClosed -> AuthState.Closed
        else -> unsupported(state)
    }

    private fun TdApi.OptionValue.toTelegramValue(): TelegramValue = when (this) {
        is TdApi.OptionValueString -> TelegramValue.Text(value.orEmpty())
        is TdApi.OptionValueInteger -> TelegramValue.Number(value)
        is TdApi.OptionValueBoolean -> TelegramValue.Flag(value)
        is TdApi.OptionValueEmpty -> TelegramValue.Empty
        else -> TelegramValue.Empty
    }

    private fun authenticationCodeLength(type: TdApi.AuthenticationCodeType?): Int = when (type) {
        is TdApi.AuthenticationCodeTypeTelegramMessage -> type.length
        is TdApi.AuthenticationCodeTypeSms -> type.length
        is TdApi.AuthenticationCodeTypeCall -> type.length
        is TdApi.AuthenticationCodeTypeMissedCall -> type.length
        is TdApi.AuthenticationCodeTypeFragment -> type.length
        is TdApi.AuthenticationCodeTypeFirebaseAndroid -> type.length
        is TdApi.AuthenticationCodeTypeFirebaseIos -> type.length
        else -> 0
    }

    private fun authenticationCodeInput(type: TdApi.AuthenticationCodeType?): AuthenticationCodeInput =
        when (type) {
            is TdApi.AuthenticationCodeTypeTelegramMessage -> AuthenticationCodeInput.Numeric(
                type.length,
                AuthenticationCodeDelivery.TELEGRAM_MESSAGE,
            )
            is TdApi.AuthenticationCodeTypeSms -> AuthenticationCodeInput.Numeric(
                type.length,
                AuthenticationCodeDelivery.SMS,
            )
            is TdApi.AuthenticationCodeTypeSmsWord ->
                AuthenticationCodeInput.Word(type.firstLetter.orEmpty())
            is TdApi.AuthenticationCodeTypeSmsPhrase ->
                AuthenticationCodeInput.Phrase(type.firstWord.orEmpty())
            is TdApi.AuthenticationCodeTypeCall -> AuthenticationCodeInput.Numeric(
                type.length,
                AuthenticationCodeDelivery.CALL,
            )
            is TdApi.AuthenticationCodeTypeFlashCall ->
                AuthenticationCodeInput.FlashCall(type.pattern.orEmpty())
            is TdApi.AuthenticationCodeTypeMissedCall -> AuthenticationCodeInput.Numeric(
                type.length,
                AuthenticationCodeDelivery.MISSED_CALL,
                type.phoneNumberPrefix,
            )
            is TdApi.AuthenticationCodeTypeFragment -> AuthenticationCodeInput.Numeric(
                type.length,
                AuthenticationCodeDelivery.FRAGMENT,
                type.url,
            )
            is TdApi.AuthenticationCodeTypeFirebaseAndroid -> AuthenticationCodeInput.Numeric(
                type.length,
                AuthenticationCodeDelivery.FIREBASE_ANDROID,
            )
            is TdApi.AuthenticationCodeTypeFirebaseIos -> AuthenticationCodeInput.Numeric(
                type.length,
                AuthenticationCodeDelivery.FIREBASE_IOS,
            )
            else -> AuthenticationCodeInput.Other(AuthenticationCodeDelivery.OTHER)
        }

    private fun maskPhoneNumber(phoneNumber: String?): String {
        val value = phoneNumber.orEmpty()
        if (value.isEmpty()) return ""
        val suffix = value.takeLast(4)
        return "***$suffix"
    }

    private fun unsupported(state: TdApi.AuthorizationState): AuthState.Unsupported =
        AuthState.Unsupported("constructor:${state.getConstructor()}")
}

class TdlibProtocolInvariantException(message: String) : IllegalStateException(message)
