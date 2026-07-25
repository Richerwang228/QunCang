package com.wangzexiang.quncang.ui.archive

import androidx.lifecycle.ViewModel
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.viewModelScope
import android.net.Uri
import com.wangzexiang.quncang.storage.OutputMode
import com.wangzexiang.quncang.storage.SpaceReadinessStatus
import com.wangzexiang.quncang.telegram.api.ChatListKind
import com.wangzexiang.quncang.telegram.api.ChatSummary
import com.wangzexiang.quncang.telegram.api.CurrentMemberDirectory
import com.wangzexiang.quncang.telegram.api.HistoricalSenderScanRequest
import com.wangzexiang.quncang.telegram.api.SenderIdentitySnapshot
import com.wangzexiang.quncang.telegram.api.SenderRef
import com.wangzexiang.quncang.telegram.api.TelegramChatService
import com.wangzexiang.quncang.telegram.api.MessageContentKind
import com.wangzexiang.quncang.settings.ArchiveDownloadPreferences
import com.wangzexiang.quncang.jobs.ArchiveSeriesBusyException
import java.time.LocalDate
import java.time.Instant
import java.time.Clock
import java.time.ZoneId
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

internal enum class SenderSource { CURRENT, HISTORY }
internal enum class ArchiveSetupStep { CHATS, SENDERS, RANGE, SUMMARY }
internal enum class ArchiveDateRange { ALL, LAST_7_DAYS, LAST_30_DAYS, THIS_MONTH, LAST_YEAR, CUSTOM }

internal data class ArchiveSetupState(
    val step: ArchiveSetupStep = ArchiveSetupStep.CHATS,
    val chatList: ChatListKind = ChatListKind.MAIN,
    val chatQuery: String = "",
    val visibleChats: List<ChatSummary> = emptyList(),
    val canLoadMoreChats: Boolean = true,
    val loadingChatLists: Set<ChatListKind> = emptySet(),
    val pendingChat: ChatSummary? = null,
    val selectedChat: ChatSummary? = null,
    val senderSource: SenderSource = SenderSource.CURRENT,
    val memberQuery: String = "",
    val loadingMembers: Boolean = false,
    val memberLoadFailed: Boolean = false,
    val currentDirectory: CurrentMemberDirectory? = null,
    val identities: Map<SenderRef, SenderIdentitySnapshot> = emptyMap(),
    val resolvingSenders: Set<SenderRef> = emptySet(),
    val failedIdentities: Set<SenderRef> = emptySet(),
    val historySenders: Set<SenderRef> = emptySet(),
    val scannedRawMessages: Long = 0,
    val scanningHistory: Boolean = false,
    val historyCompleted: Boolean = false,
    val selectedSender: SenderRef? = null,
    val dateRange: ArchiveDateRange = ArchiveDateRange.LAST_30_DAYS,
    val customStartDate: String = "",
    val customEndDate: String = "",
    val includedKinds: Set<MessageContentKind> = MessageContentKind.entries.toSet(),
    val outputMode: OutputMode = OutputMode.FOLDER_ONLY,
    val keepSavingNewContent: Boolean = false,
    val networkPolicy: com.wangzexiang.quncang.jobs.model.NetworkPolicy =
        com.wangzexiang.quncang.jobs.model.NetworkPolicy.UNMETERED,
    val requiresCharging: Boolean = true,
    val targetTreeUri: Uri? = null,
    val scanningMessages: Boolean = false,
    val scanResult: ArchiveScanResult? = null,
    val restoredSummary: Boolean = false,
    val confirmUnverifiedFolderOnly: Boolean = false,
    val readyForExport: Boolean = false,
    val preparingExport: Boolean = false,
    val startedJobId: String? = null,
    val notificationProgressLimited: Boolean = false,
    val restoredTask: RestoredArchiveTask? = null,
    val cryptoRecoveryRequired: Boolean = false,
    val confirmCryptoRecovery: Boolean = false,
    val recoveringCrypto: Boolean = false,
    val message: String? = null,
    val messageIsError: Boolean = false,
    val preparingIncrementalUpdate: Boolean = false,
    val incrementalUpdate: Boolean = false,
) {
    override fun toString(): String =
        "ArchiveSetupState(chatList=$chatList, query=***, chats=***, canLoadMore=$canLoadMoreChats, " +
            "loading=***, selectedChat=***, senderSource=$senderSource, members=***, " +
            "identities=***, history=***, scannedRawMessages=$scannedRawMessages, " +
            "scanningHistory=$scanningHistory, historyCompleted=$historyCompleted, selectedSender=***)"
}

/** Narrow seam used by the setup flow so its task ownership rules can be tested. */
internal interface ArchiveSetupCoordinator {
    suspend fun scan(
        request: ArchiveScanRequest,
        onTaskCreated: (RestoredArchiveTask) -> Unit = {},
    ): ArchiveScanResult
    suspend fun markReady(result: ArchiveScanResult)
    suspend fun scheduleReady(jobId: String, accountLocalId: String): Boolean
    suspend fun cancelTask(task: RestoredArchiveTask?): Boolean
    suspend fun restoreLatest(accountLocalId: String): RestoredArchiveTask?
    suspend fun restoreLatestSetup(accountLocalId: String): RestoredArchiveSetup? = null
    suspend fun resumeSetup(
        task: RestoredArchiveTask,
        onTaskChanged: (RestoredArchiveTask) -> Unit = {},
    ): RestoredArchiveSetup? = null
    suspend fun incrementalPreset(accountLocalId: String, jobId: String): IncrementalArchivePreset? = null
}

private class ProductionArchiveSetupCoordinator(
    private val delegate: ArchiveScanCoordinator,
) : ArchiveSetupCoordinator {
    override suspend fun scan(
        request: ArchiveScanRequest,
        onTaskCreated: (RestoredArchiveTask) -> Unit,
    ) = delegate.scan(request, onTaskCreated)

    override suspend fun markReady(result: ArchiveScanResult) = delegate.markReady(result)
    override suspend fun scheduleReady(jobId: String, accountLocalId: String) =
        delegate.scheduleReady(jobId, accountLocalId)
    override suspend fun cancelTask(task: RestoredArchiveTask?) = delegate.cancelTask(task)
    override suspend fun restoreLatest(accountLocalId: String) = delegate.restoreLatest(accountLocalId)
    override suspend fun restoreLatestSetup(accountLocalId: String) = delegate.restoreLatestSetup(accountLocalId)
    override suspend fun resumeSetup(
        task: RestoredArchiveTask,
        onTaskChanged: (RestoredArchiveTask) -> Unit,
    ) = delegate.resumeSetup(task, onTaskChanged)
    override suspend fun incrementalPreset(accountLocalId: String, jobId: String) =
        delegate.incrementalPreset(accountLocalId, jobId)
}

internal class ArchiveSetupViewModel(
    private val chats: TelegramChatService,
    private val checkpoints: HistoricalSenderCheckpointStore,
    private val accountLocalId: String,
    private val scanCoordinator: ArchiveSetupCoordinator? = null,
    private val downloadPreferences: () -> ArchiveDownloadPreferences = { ArchiveDownloadPreferences() },
    private val zoneId: ZoneId = ZoneId.systemDefault(),
    private val clock: Clock = Clock.system(zoneId),
) : ViewModel() {
    private val mutableState = MutableStateFlow(ArchiveSetupState())
    val state: StateFlow<ArchiveSetupState> = mutableState.asStateFlow()
    private var memberJob: Job? = null
    private var historyJob: Job? = null
    private var scanJob: Job? = null
    private var prepareJob: Job? = null
    private var incrementalPresetJob: Job? = null
    private var activeScanTask: RestoredArchiveTask? = null
    private var memberGeneration = 0L
    private var historyGeneration = 0L
    private val historyMutex = Mutex()
    private val scanMutex = Mutex()
    private var configurationGeneration = 0L
    private var incrementalPresetGeneration = 0L
    private var pendingIncrementalDownloadPreferences: ArchiveDownloadPreferences? = null
    private var pendingIncrementalTargetUri: Uri? = null
    @Volatile private var accountShutdown = false

    init {
        viewModelScope.launch {
            combine(chats.mainChats, chats.archivedChats) { _, _ -> Unit }.collectLatest {
                if (!accountShutdown) refreshVisibleChats()
            }
        }
        inspectCryptoState()
        restorePersistedTask()
        loadMoreChats()
    }

    fun selectChatList(list: ChatListKind) {
        if (accountShutdown) return
        mutableState.value = mutableState.value.copy(chatList = list)
        refreshVisibleChats()
    }

    fun updateChatQuery(query: String) {
        if (accountShutdown) return
        mutableState.value = mutableState.value.copy(chatQuery = query)
        refreshVisibleChats()
    }

    fun loadMoreChats() {
        if (accountShutdown) return
        val list = mutableState.value.chatList
        if (list in mutableState.value.loadingChatLists) return
        mutableState.value = mutableState.value.copy(
            loadingChatLists = mutableState.value.loadingChatLists + list,
            message = null,
            messageIsError = false,
        )
        viewModelScope.launch {
            try {
                chats.loadMore(list)
            } catch (error: Throwable) {
                if (error is CancellationException) throw error
                if (!accountShutdown) {
                    mutableState.value = mutableState.value.copy(
                        message = "聊天加载失败，请检查网络后重试",
                        messageIsError = true,
                    )
                }
            } finally {
                if (!accountShutdown) {
                    mutableState.value = mutableState.value.copy(
                        loadingChatLists = mutableState.value.loadingChatLists - list,
                    )
                    refreshVisibleChats()
                }
            }
        }
    }

    fun requestChat(chat: ChatSummary) {
        if (accountShutdown) return
        mutableState.value = mutableState.value.copy(
            pendingChat = chat,
        )
    }

    fun dismissChatConfirmation() {
        if (accountShutdown) return
        mutableState.value = mutableState.value.copy(pendingChat = null)
    }

    fun confirmChat() {
        if (accountShutdown) return
        val chat = mutableState.value.pendingChat ?: return
        memberJob?.cancel()
        viewModelScope.launch {
            historyMutex.withLock {
                historyJob?.cancelAndJoin()
                if (accountShutdown) return@withLock
                val generation = ++historyGeneration
                memberGeneration++
                mutableState.value = mutableState.value.copy(
                    step = ArchiveSetupStep.SENDERS, pendingChat = null, selectedChat = chat, memberQuery = "",
                    loadingMembers = true, memberLoadFailed = false, currentDirectory = null,
                    identities = emptyMap(), resolvingSenders = emptySet(), failedIdentities = emptySet(),
                    historySenders = emptySet(), scannedRawMessages = 0, scanningHistory = false,
                    historyCompleted = false, selectedSender = null, message = null, messageIsError = false,
                    scanResult = null, readyForExport = false, restoredTask = null,
                )
                invalidateGenerationAndCancelTask()
                searchMembers(immediate = true)
                historyJob = viewModelScope.launch { restoreHistory(chat.chatId, generation) }
            }
        }
    }

    fun clearSelectedChat() {
        if (accountShutdown) return
        memberJob?.cancel()
        memberGeneration++
        viewModelScope.launch {
            historyMutex.withLock {
                historyJob?.cancelAndJoin()
                if (accountShutdown) return@withLock
                ++historyGeneration
                mutableState.value = mutableState.value.copy(
                    step = ArchiveSetupStep.CHATS, selectedChat = null, pendingChat = null, memberQuery = "",
                    loadingMembers = false, memberLoadFailed = false, currentDirectory = null,
                    identities = emptyMap(), resolvingSenders = emptySet(), failedIdentities = emptySet(),
                    historySenders = emptySet(), scannedRawMessages = 0, scanningHistory = false,
                    historyCompleted = false, selectedSender = null, message = null, messageIsError = false,
                    scanResult = null, readyForExport = false, restoredTask = null,
                )
                invalidateGenerationAndCancelTask()
                refreshVisibleChats()
            }
        }
    }

    fun selectSenderSource(source: SenderSource) {
        if (accountShutdown) return
        if (mutableState.value.senderSource == source) return
        // A sender selected from one directory may not be present in the other. Keeping that
        // invisible selection is especially confusing for novice users, so source changes always
        // require one fresh, visible choice.
        updateConfiguration { it.copy(senderSource = source, selectedSender = null) }
    }

    fun updateMemberQuery(query: String) {
        if (accountShutdown) return
        updateConfiguration { it.copy(
            memberQuery = query,
            loadingMembers = true,
            memberLoadFailed = false,
            currentDirectory = null,
            selectedSender = null,
        ) }
        searchMembers(immediate = false)
    }

    private fun searchMembers(immediate: Boolean) {
        memberJob?.cancel()
        val chatId = mutableState.value.selectedChat?.chatId ?: return
        val query = mutableState.value.memberQuery
        val generation = ++memberGeneration
        mutableState.value = mutableState.value.copy(
            loadingMembers = true,
            memberLoadFailed = false,
            message = null,
            messageIsError = false,
        )
        memberJob = viewModelScope.launch {
            if (!immediate) delay(300)
            try {
                val result = chats.searchCurrentMembers(chatId, query)
                if (accountShutdown || generation != memberGeneration ||
                    mutableState.value.selectedChat?.chatId != chatId
                ) return@launch
                mutableState.value = mutableState.value.copy(
                    currentDirectory = result,
                    loadingMembers = false,
                    memberLoadFailed = false,
                    message = null,
                    messageIsError = false,
                )
                resolveAll(result.members.map { it.sender }, generation, chatId)
            } catch (error: Throwable) {
                if (error is CancellationException) throw error
                if (!accountShutdown && generation == memberGeneration) {
                    mutableState.value = mutableState.value.copy(
                        loadingMembers = false,
                        memberLoadFailed = true,
                        message = "成员读取失败，请重试，或改用历史发送者查找",
                        messageIsError = true,
                    )
                }
            }
        }
    }

    private suspend fun resolveAll(senders: Iterable<SenderRef>, generation: Long? = null, chatId: Long) {
        senders.forEach { sender ->
            if (accountShutdown) return
            if (generation != null && generation != memberGeneration) return
            if (mutableState.value.selectedChat?.chatId != chatId) return
            if (sender in mutableState.value.identities || sender in mutableState.value.resolvingSenders) return@forEach
            mutableState.value = mutableState.value.copy(
                resolvingSenders = mutableState.value.resolvingSenders + sender,
            )
            val identity = try {
                chats.resolveSender(sender)
            } catch (error: Throwable) {
                if (error is CancellationException) throw error
                null
            }
            if ((generation == null || generation == memberGeneration) &&
                mutableState.value.selectedChat?.chatId == chatId
            ) {
                mutableState.value = mutableState.value.copy(
                    identities = identity?.let { mutableState.value.identities + (sender to it) }
                        ?: mutableState.value.identities,
                    resolvingSenders = mutableState.value.resolvingSenders - sender,
                    failedIdentities = if (identity == null) {
                        mutableState.value.failedIdentities + sender
                    } else {
                        mutableState.value.failedIdentities - sender
                    },
                )
            }
        }
    }

    fun retryIdentity(sender: SenderRef) {
        if (accountShutdown) return
        val chatId = mutableState.value.selectedChat?.chatId ?: return
        mutableState.value = mutableState.value.copy(failedIdentities = mutableState.value.failedIdentities - sender)
        viewModelScope.launch { resolveAll(listOf(sender), chatId = chatId) }
    }

    private suspend fun restoreHistory(chatId: Long, generation: Long) {
        if (!isCurrentHistory(chatId, generation)) return
        when (val result = checkpoints.read(accountLocalId, chatId)) {
            is CheckpointResult.Failure -> if (isCurrentHistory(chatId, generation)) checkpointFailure(result.reason)
            is CheckpointResult.Success -> {
                if (!isCurrentHistory(chatId, generation)) return
                val checkpoint = result.value ?: return
                mutableState.value = mutableState.value.copy(
                    historySenders = checkpoint.senders,
                    scannedRawMessages = maxOf(mutableState.value.scannedRawMessages, checkpoint.rawMessageCount),
                    historyCompleted = checkpoint.completed,
                )
                resolveAll(checkpoint.senders, chatId = chatId)
            }
        }
    }

    fun startOrResumeHistoryScan() {
        if (accountShutdown || mutableState.value.cryptoRecoveryRequired) return
        val chatId = mutableState.value.selectedChat?.chatId ?: return
        viewModelScope.launch {
            historyMutex.withLock {
                historyJob?.cancelAndJoin()
                if (accountShutdown || mutableState.value.selectedChat?.chatId != chatId) return@withLock
                val generation = ++historyGeneration
                historyJob = viewModelScope.launch { scanHistory(chatId, generation) }
            }
        }
    }

    fun stopHistoryScan() {
        if (accountShutdown) return
        viewModelScope.launch {
            historyMutex.withLock {
                historyJob?.cancelAndJoin()
                if (accountShutdown) return@withLock
                ++historyGeneration
                historyJob = null
                mutableState.value = mutableState.value.copy(
                    scanningHistory = false, message = "查找已停止，进度已保留", messageIsError = false,
                )
            }
        }
    }

    fun restartHistoryScan() {
        if (accountShutdown || mutableState.value.cryptoRecoveryRequired) return
        val chatId = mutableState.value.selectedChat?.chatId ?: return
        viewModelScope.launch {
            historyMutex.withLock {
                historyJob?.cancelAndJoin()
                if (accountShutdown || mutableState.value.selectedChat?.chatId != chatId) return@withLock
                val generation = ++historyGeneration
                when (val result = checkpoints.clear(accountLocalId, chatId)) {
                    is CheckpointResult.Failure -> checkpointFailure(result.reason)
                    is CheckpointResult.Success -> if (isCurrentHistory(chatId, generation)) {
                        mutableState.value = mutableState.value.copy(
                            historySenders = emptySet(), scannedRawMessages = 0, historyCompleted = false,
                        )
                        historyJob = viewModelScope.launch { scanHistory(chatId, generation) }
                    }
                }
            }
        }
    }

    private suspend fun scanHistory(chatId: Long, generation: Long) {
        if (!isCurrentHistory(chatId, generation)) return
        val read = checkpoints.read(accountLocalId, chatId)
        if (!isCurrentHistory(chatId, generation)) return
        val checkpoint = when (read) {
            is CheckpointResult.Failure -> { checkpointFailure(read.reason); return }
            is CheckpointResult.Success -> read.value ?: HistoricalSenderCheckpoint(chatId, 0, 0, emptySet())
        }
        if (checkpoint.completed) {
            mutableState.value = mutableState.value.copy(historyCompleted = true)
            return
        }
        mutableState.value = mutableState.value.copy(
            historySenders = checkpoint.senders,
            scannedRawMessages = maxOf(mutableState.value.scannedRawMessages, checkpoint.rawMessageCount),
            scanningHistory = true,
            message = null,
            messageIsError = false,
        )
        try {
            chats.scanHistoricalSenders(
                HistoricalSenderScanRequest(chatId, checkpoint.cursor, existingSenders = checkpoint.senders),
            ).collect { page ->
                historyMutex.withLock {
                    if (!isCurrentHistory(chatId, generation)) return@withLock
                    val allSenders = mutableState.value.historySenders + page.senders
                    val previousRawCount = mutableState.value.scannedRawMessages
                    val delta = page.scannedMessageCount.coerceAtLeast(0).toLong()
                    val rawCount = if (Long.MAX_VALUE - previousRawCount < delta) {
                        Long.MAX_VALUE
                    } else {
                        previousRawCount + delta
                    }
                    val next = HistoricalSenderCheckpoint(
                        chatId, page.nextFromMessageId, rawCount, allSenders, page.nextFromMessageId == 0L,
                    )
                    when (val write = checkpoints.write(accountLocalId, next)) {
                        is CheckpointResult.Failure -> {
                            checkpointFailure(write.reason)
                            throw CheckpointWriteAbort()
                        }
                        is CheckpointResult.Success -> if (isCurrentHistory(chatId, generation)) {
                            mutableState.value = mutableState.value.copy(
                                historySenders = allSenders,
                                scannedRawMessages = maxOf(mutableState.value.scannedRawMessages, rawCount),
                                historyCompleted = next.completed,
                            )
                        }
                    }
                }
                if (isCurrentHistory(chatId, generation)) resolveAll(page.senders, chatId = chatId)
            }
        } catch (error: Throwable) {
            if (error is CancellationException) throw error
            if (isCurrentHistory(chatId, generation)) {
                mutableState.value = mutableState.value.copy(
                    message = "历史查找暂时中断，已保留进度，可以继续",
                    messageIsError = true,
                )
            }
        } finally {
            if (isCurrentHistory(chatId, generation)) mutableState.value = mutableState.value.copy(scanningHistory = false)
        }
    }

    private fun isCurrentHistory(chatId: Long, generation: Long): Boolean =
        !accountShutdown && generation == historyGeneration && mutableState.value.selectedChat?.chatId == chatId

    suspend fun shutdownAccount(requestedAccountLocalId: String): CheckpointResult<Unit> = historyMutex.withLock shutdown@{
        if (requestedAccountLocalId != accountLocalId) return@shutdown CheckpointResult.Failure(CheckpointFailure.CLEAR)
        accountShutdown = true
        moveToShutdownState()
        ++historyGeneration
        ++memberGeneration
        ++configurationGeneration
        ++incrementalPresetGeneration
        incrementalPresetJob?.cancelAndJoin()
        incrementalPresetJob = null
        memberJob?.cancelAndJoin()
        historyJob?.cancelAndJoin()
        val scanCancelled = scanMutex.withLock {
            prepareJob?.cancelAndJoin()
            prepareJob = null
            scanJob?.cancelAndJoin()
            scanJob = null
            (scanCoordinator?.cancelTask(activeScanTask) != false).also { cancelled ->
                if (cancelled) activeScanTask = null
            }
        }
        moveToShutdownState()
        if (!scanCancelled) return@shutdown CheckpointResult.Failure(CheckpointFailure.CLEAR)
        memberJob = null
        historyJob = null
        CheckpointResult.Success(Unit)
    }

    private fun moveToShutdownState() {
        mutableState.value = ArchiveSetupState(
            message = "正在安全清理此账号的本地查找记录",
        )
    }

    fun isAccountShutdown(): Boolean = accountShutdown

    private fun checkpointFailure(reason: CheckpointFailure) {
        if (accountShutdown) return
        mutableState.value = mutableState.value.copy(
            scanningHistory = false,
            message = when (reason) {
                CheckpointFailure.CORRUPT, CheckpointFailure.CRYPTO -> "上次查找记录无法打开。确认后可以清除这份记录并重新开始"
                else -> "保存查找进度失败，请重试"
            },
            cryptoRecoveryRequired = reason == CheckpointFailure.CORRUPT || reason == CheckpointFailure.CRYPTO,
            messageIsError = true,
        )
    }

    private fun inspectCryptoState() {
        viewModelScope.launch {
            when (val result = checkpoints.cryptoState()) {
                is CheckpointResult.Failure -> checkpointFailure(result.reason)
                is CheckpointResult.Success -> if (result.value == CheckpointCryptoState.NEEDS_USER_RECOVERY) {
                    if (accountShutdown) return@launch
                    mutableState.value = mutableState.value.copy(
                        cryptoRecoveryRequired = true,
                        message = "上次查找记录没有完整保存。群藏不会自行删除，需由你确认是否清除并重新开始。",
                        messageIsError = true,
                    )
                }
            }
        }
    }

    fun requestCryptoRecovery() {
        if (accountShutdown) return
        if (mutableState.value.cryptoRecoveryRequired) {
            mutableState.value = mutableState.value.copy(confirmCryptoRecovery = true)
        }
    }

    fun dismissCryptoRecovery() {
        if (accountShutdown) return
        mutableState.value = mutableState.value.copy(confirmCryptoRecovery = false)
    }

    fun confirmCryptoRecovery() {
        if (accountShutdown || !mutableState.value.cryptoRecoveryRequired || mutableState.value.recoveringCrypto) return
        viewModelScope.launch {
            historyMutex.withLock {
                historyJob?.cancelAndJoin()
                if (accountShutdown) return@withLock
                ++historyGeneration
                mutableState.value = mutableState.value.copy(
                    confirmCryptoRecovery = false,
                    recoveringCrypto = true,
                    scanningHistory = false,
                )
                when (checkpoints.recoverFromCryptoFailure()) {
                    is CheckpointResult.Failure -> mutableState.value = mutableState.value.copy(
                        recoveringCrypto = false,
                        cryptoRecoveryRequired = true,
                        message = "清理没有完成，请稍后重试",
                        messageIsError = true,
                    )
                    is CheckpointResult.Success -> mutableState.value = mutableState.value.copy(
                        recoveringCrypto = false,
                        cryptoRecoveryRequired = false,
                        historySenders = emptySet(),
                        scannedRawMessages = 0,
                        historyCompleted = false,
                        message = "旧的查找进度已清除，可以重新开始",
                        messageIsError = false,
                    )
                }
            }
        }
    }

    fun selectSender(sender: SenderRef) {
        if (accountShutdown) return
        updateConfiguration { it.copy(selectedSender = sender) }
    }

    fun openRangeSetup() {
        if (accountShutdown) return
        if (mutableState.value.selectedSender != null) {
            mutableState.value = mutableState.value.copy(
                step = ArchiveSetupStep.RANGE,
                message = null,
                messageIsError = false,
            )
        }
    }

    fun backFromRange() {
        if (accountShutdown) return
        if (!mutableState.value.scanningMessages && !mutableState.value.preparingExport) {
            val target = if (mutableState.value.restoredSummary) {
                ArchiveSetupStep.CHATS
            } else if (mutableState.value.step == ArchiveSetupStep.SUMMARY) {
                ArchiveSetupStep.RANGE
            } else {
                ArchiveSetupStep.SENDERS
            }
            mutableState.value = mutableState.value.copy(step = target, message = null, messageIsError = false)
        }
    }

    fun notifyBusyBackBlocked() {
        if (accountShutdown) return
        if (mutableState.value.scanningMessages || mutableState.value.preparingExport) {
            mutableState.value = mutableState.value.copy(
                message = "正在安全保存读取进度，暂时不能返回；完成后可继续操作",
                messageIsError = false,
            )
        }
    }

    fun stopMessageScan() {
        if (accountShutdown || !mutableState.value.scanningMessages) return
        viewModelScope.launch {
            scanMutex.withLock {
                scanJob?.cancelAndJoin()
                if (accountShutdown) return@withLock
                scanJob = null
                activeScanTask = scanCoordinator?.restoreLatest(accountLocalId) ?: activeScanTask
                mutableState.value = mutableState.value.copy(
                    scanningMessages = false,
                    restoredTask = activeScanTask,
                    message = "读取已停止，进度已保留。下次可以从这里继续",
                    messageIsError = false,
                )
            }
        }
    }

    fun selectDateRange(range: ArchiveDateRange) {
        if (mutableState.value.incrementalUpdate) return
        updateConfiguration { it.copy(dateRange = range) }
    }

    fun updateCustomStartDate(value: String) {
        if (mutableState.value.incrementalUpdate) return
        updateConfiguration { it.copy(customStartDate = value.filter { char -> char.isDigit() || char == '-' }.take(10)) }
    }

    fun updateCustomEndDate(value: String) {
        if (mutableState.value.incrementalUpdate) return
        updateConfiguration { it.copy(customEndDate = value.filter { char -> char.isDigit() || char == '-' }.take(10)) }
    }

    fun toggleContentKind(kind: MessageContentKind, included: Boolean) {
        if (mutableState.value.incrementalUpdate) return
        val next = if (included) mutableState.value.includedKinds + kind else mutableState.value.includedKinds - kind
        updateConfiguration { it.copy(includedKinds = next) }
    }

    fun selectOutputMode(mode: OutputMode) {
        if (mutableState.value.incrementalUpdate) return
        updateConfiguration { it.copy(
            outputMode = mode,
            confirmUnverifiedFolderOnly = false,
        ) }
    }

    fun setKeepSavingNewContent(enabled: Boolean) {
        if (mutableState.value.incrementalUpdate) return
        updateConfiguration { it.copy(keepSavingNewContent = enabled) }
    }

    fun setTargetTreeUri(uri: Uri) {
        val expected = pendingIncrementalTargetUri
        if (mutableState.value.incrementalUpdate && expected != null && uri.toString() != expected.toString()) {
            mutableState.value = mutableState.value.copy(
                message = "请重新选择上次使用的文件夹。如需换位置，请返回选择“重新选择并保存”。",
                messageIsError = true,
            )
            return
        }
        updateConfiguration { it.copy(targetTreeUri = uri) }
    }

    fun setUnverifiedFolderConfirmation(confirmed: Boolean) {
        if (accountShutdown) return
        mutableState.value = mutableState.value.copy(confirmUnverifiedFolderOnly = confirmed)
    }

    fun startMessageScan() {
        if (accountShutdown || mutableState.value.scanningMessages) return
        val current = mutableState.value
        val coordinator = scanCoordinator
        val chat = current.selectedChat
        val sender = current.selectedSender
        val target = current.targetTreeUri
        if (current.includedKinds.isEmpty()) {
            mutableState.value = current.copy(message = "请至少选择一种要保存的内容", messageIsError = true)
            return
        }
        if (coordinator == null || chat == null || sender == null || target == null) {
            mutableState.value = current.copy(message = "请先选好发送者和保存文件夹", messageIsError = true)
            return
        }
        val currentChatProtected = (chats.mainChats.value + chats.archivedChats.value)
            .firstOrNull { it.chatId == chat.chatId }?.hasProtectedContent
        val protectedContent = chat.hasProtectedContent || currentChatProtected == true
        val bounds = runCatching { ArchiveDateBounds.compute(current, zoneId, clock) }.getOrElse {
            mutableState.value = current.copy(
                message = "日期填写有误，请重新选择开始和结束日期",
                messageIsError = true,
            )
            return
        }
        // Snapshot synchronously with the user's Start action. A later settings change applies
        // only to the next batch, even if this coroutine waits briefly for the scan mutex.
        val taskDownloadPreferences = pendingIncrementalDownloadPreferences ?: downloadPreferences()
        pendingIncrementalDownloadPreferences = null
        val generation = ++configurationGeneration
        mutableState.value = current.copy(
            scanningMessages = true, scanResult = null, readyForExport = false,
            networkPolicy = taskDownloadPreferences.networkPolicy,
            requiresCharging = taskDownloadPreferences.requiresCharging,
            restoredSummary = false, restoredTask = null, message = null, messageIsError = false,
        )
        viewModelScope.launch {
            scanMutex.withLock {
                if (accountShutdown || generation != configurationGeneration) return@withLock
                scanJob?.cancelAndJoin()
                if (accountShutdown || generation != configurationGeneration) return@withLock
                if (!coordinator.cancelTask(activeScanTask)) {
                    if (!accountShutdown && generation == configurationGeneration) {
                        mutableState.value = mutableState.value.copy(
                            scanningMessages = false,
                            restoredTask = activeScanTask,
                            message = "上次任务仍在另一个运行中处理，请稍后重试",
                            messageIsError = true,
                        )
                    }
                    return@withLock
                }
                if (accountShutdown || generation != configurationGeneration) return@withLock
                activeScanTask = null
                scanJob = viewModelScope.launch {
                  try {
                    val identity = current.identities[sender]
                    val result = coordinator.scan(
                    ArchiveScanRequest(
                        accountLocalId = accountLocalId,
                        chatId = chat.chatId,
                        chatTitle = chat.title,
                        sender = sender,
                        senderDisplayName = identity?.displayName,
                        minDateInclusive = bounds.first,
                        maxDateInclusive = bounds.second,
                        contentKinds = current.includedKinds,
                        outputMode = current.outputMode,
                        targetTreeUri = target,
                        protectedContent = protectedContent,
                        networkPolicy = taskDownloadPreferences.networkPolicy,
                        requiresCharging = taskDownloadPreferences.requiresCharging,
                        keepSavingNewContent = current.keepSavingNewContent,
                    ),
                    ) { task ->
                        if (accountShutdown || generation != configurationGeneration) return@scan
                        activeScanTask = task
                        if (!accountShutdown && generation == configurationGeneration) {
                            mutableState.value = mutableState.value.copy(restoredTask = task)
                        }
                    }
                    if (accountShutdown || generation != configurationGeneration || !selectionStillMatches(current)) {
                        coordinator.cancelTask(activeScanTask)
                        return@launch
                    }
                    mutableState.value = mutableState.value.copy(
                        step = ArchiveSetupStep.SUMMARY,
                        scanningMessages = false,
                        scanResult = result,
                        confirmUnverifiedFolderOnly = false,
                        restoredTask = activeScanTask,
                        message = null,
                        messageIsError = false,
                    )
                  } catch (error: Throwable) {
                    if (error is CancellationException) throw error
                    if (!accountShutdown && generation == configurationGeneration) {
                        mutableState.value = mutableState.value.copy(
                            scanningMessages = false,
                            restoredTask = activeScanTask,
                            message = if (error is ScanLeaseLostException) {
                                "任务已安全暂停，请打开任务详情继续"
                            } else {
                                "读取暂时中断，进度和原选择已保留。请检查网络和文件夹权限后重试"
                            },
                            messageIsError = true,
                        )
                    }
                  }
                }
            }
        }
    }

    fun prepareIncrementalUpdate(jobId: String) {
        if (accountShutdown || jobId.isBlank()) return
        val coordinator = scanCoordinator ?: run {
            mutableState.value = mutableState.value.copy(
                message = "暂时无法读取这份群聊资料的更新设置。",
                messageIsError = true,
            )
            return
        }
        incrementalPresetJob?.cancel()
        val presetGeneration = ++incrementalPresetGeneration
        val configurationAtStart = ++configurationGeneration
        val requestedAccount = accountLocalId
        mutableState.value = mutableState.value.copy(
            preparingIncrementalUpdate = true,
            message = "正在读取上次的保存设置…",
            messageIsError = false,
        )
        incrementalPresetJob = viewModelScope.launch {
          try {
            val preset = try {
                coordinator.incrementalPreset(requestedAccount, jobId)
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (_: Throwable) {
                null
            }
            if (!isCurrentIncrementalPreset(presetGeneration, configurationAtStart, requestedAccount)) return@launch
            if (preset == null) {
                mutableState.value = mutableState.value.copy(
                    preparingIncrementalUpdate = false,
                    step = ArchiveSetupStep.CHATS,
                    message = "这份任务没有可继续的增量保存设置，请重新选择并保存。",
                    messageIsError = true,
                )
                return@launch
            }
            var chat = (chats.mainChats.value + chats.archivedChats.value)
                .firstOrNull { it.chatId == preset.chatId }
            if (chat == null) {
                runCatching { chats.loadMore(ChatListKind.MAIN) }
                if (!isCurrentIncrementalPreset(presetGeneration, configurationAtStart, requestedAccount)) return@launch
                runCatching { chats.loadMore(ChatListKind.ARCHIVE) }
                if (!isCurrentIncrementalPreset(presetGeneration, configurationAtStart, requestedAccount)) return@launch
                chat = (chats.mainChats.value + chats.archivedChats.value)
                    .firstOrNull { it.chatId == preset.chatId }
            }
            if (chat == null) {
                mutableState.value = mutableState.value.copy(
                    preparingIncrementalUpdate = false,
                    step = ArchiveSetupStep.CHATS,
                    message = "原群聊已不在当前 Telegram 账号的可读列表中，无法更新这份群聊资料。",
                    messageIsError = true,
                )
                return@launch
            }
            fun date(value: Long?): String = value?.let {
                Instant.ofEpochSecond(it).atZone(zoneId).toLocalDate().toString()
            }.orEmpty()
            val needsFolder = !preset.targetPermissionValid || preset.targetTreeUri == null
            mutableState.value = ArchiveSetupState(
                step = ArchiveSetupStep.RANGE,
                visibleChats = mutableState.value.visibleChats,
                selectedChat = chat,
                selectedSender = preset.sender,
                dateRange = if (preset.minDateInclusive == null && preset.maxDateInclusive == null) {
                    ArchiveDateRange.ALL
                } else ArchiveDateRange.CUSTOM,
                customStartDate = date(preset.minDateInclusive),
                customEndDate = date(preset.maxDateInclusive),
                includedKinds = preset.contentKinds,
                outputMode = preset.outputMode,
                keepSavingNewContent = true,
                targetTreeUri = preset.targetTreeUri.takeIf { preset.targetPermissionValid },
                networkPolicy = preset.networkPolicy,
                requiresCharging = preset.requiresCharging,
                preparingIncrementalUpdate = false,
                incrementalUpdate = true,
                message = if (needsFolder) {
                    "上次的保存文件夹权限已失效，只需重新选择文件夹就能继续。"
                } else "已沿用上次设置，正在查找新内容…",
                messageIsError = needsFolder,
            )
            pendingIncrementalDownloadPreferences = ArchiveDownloadPreferences(
                preset.networkPolicy,
                preset.requiresCharging,
            )
            pendingIncrementalTargetUri = preset.targetTreeUri
            if (!needsFolder) startMessageScan()
          } finally {
            if (presetGeneration == incrementalPresetGeneration) incrementalPresetJob = null
          }
        }
    }

    fun startNewArchive() {
        if (accountShutdown || mutableState.value.scanningMessages || mutableState.value.preparingExport) return
        cancelIncrementalPresetLoad(resetLoadingState = false)
        ++configurationGeneration
        val current = mutableState.value
        activeScanTask = null
        pendingIncrementalDownloadPreferences = null
        pendingIncrementalTargetUri = null
        mutableState.value = ArchiveSetupState(
            visibleChats = current.visibleChats,
            canLoadMoreChats = current.canLoadMoreChats,
            loadingChatLists = current.loadingChatLists,
        )
    }

    /** Leaves setup without allowing an in-flight old preset to rewrite the next screen. */
    fun leaveSetup() {
        if (accountShutdown) return
        cancelIncrementalPresetLoad(resetLoadingState = true)
    }

    private fun cancelIncrementalPresetLoad(resetLoadingState: Boolean) {
        ++incrementalPresetGeneration
        incrementalPresetJob?.cancel()
        incrementalPresetJob = null
        pendingIncrementalDownloadPreferences = null
        pendingIncrementalTargetUri = null
        if (resetLoadingState && mutableState.value.preparingIncrementalUpdate) {
            mutableState.value = mutableState.value.copy(
                preparingIncrementalUpdate = false,
                message = null,
                messageIsError = false,
            )
        }
    }

    private fun isCurrentIncrementalPreset(
        presetGeneration: Long,
        configurationAtStart: Long,
        requestedAccount: String,
    ): Boolean = !accountShutdown && requestedAccount == accountLocalId &&
        presetGeneration == incrementalPresetGeneration &&
        configurationAtStart == configurationGeneration

    fun prepareExport(notificationPermissionGranted: Boolean = true) {
        if (accountShutdown) return
        val current = mutableState.value
        val result = current.scanResult ?: return
        if (result.summary.matchedItems == 0L) {
            mutableState.value = current.copy(
                message = "当前条件没有找到消息，请返回调整后重试",
                messageIsError = true,
            )
            return
        }
        val allowed = result.readiness.status == SpaceReadinessStatus.READY ||
            (result.readiness.status == SpaceReadinessStatus.BLOCKED_UNVERIFIED &&
                current.outputMode == OutputMode.FOLDER_ONLY && current.confirmUnverifiedFolderOnly)
        if (!allowed || current.readyForExport || current.preparingExport) return
        val generation = configurationGeneration
        mutableState.value = current.copy(
            preparingExport = true,
            notificationProgressLimited = !notificationPermissionGranted,
            messageIsError = false,
            message = if (notificationPermissionGranted) null else
                "未开启通知权限；任务仍会开始，但通知栏可能不显示进度。",
        )
        prepareJob = viewModelScope.launch {
            try {
                requireNotNull(scanCoordinator).markReady(result)
                val scheduled = withContext(NonCancellable) {
                    // READY publication releases the setup lease. Publish that ownership change and
                    // hand the durable row to a scheduler/recovery path as one cancellation-safe step.
                    if (activeScanTask?.jobId == result.jobId) activeScanTask = null
                    scanCoordinator.scheduleReady(result.jobId, accountLocalId)
                }
                if (generation != configurationGeneration || mutableState.value.scanResult?.jobId != result.jobId) {
                    return@launch
                }
                mutableState.value = mutableState.value.copy(
                    readyForExport = true,
                    preparingExport = false,
                    restoredTask = null,
                    startedJobId = result.jobId,
                    messageIsError = false,
                    message = if (!scheduled) {
                        "任务已保存，系统暂未启动。已安排自动恢复，也可在详情页点“立即开始保存”。"
                    } else if (notificationPermissionGranted) {
                        "保存任务已经开始；锁屏或切换应用后也会继续"
                    } else {
                        "保存任务已经开始。未开启通知权限，通知栏可能不显示进度；可在首页的最近进度中查看。"
                    },
                )
            } catch (error: Throwable) {
                if (error is CancellationException) throw error
                if (!accountShutdown) mutableState.value = mutableState.value.copy(
                    preparingExport = false,
                    message = "任务准备失败，请重试",
                    messageIsError = true,
                )
            }
        }
    }

    fun consumeStartedJob() {
        if (accountShutdown) return
        if (mutableState.value.startedJobId != null) {
            mutableState.value = mutableState.value.copy(startedJobId = null)
        }
    }

    private fun refreshVisibleChats() {
        if (accountShutdown) return
        val current = mutableState.value
        val result = chats.searchLoadedChats(current.chatQuery, current.chatList)
        mutableState.value = current.copy(
            visibleChats = result.chats.filter { chat ->
                chat.kind == com.wangzexiang.quncang.telegram.api.ChatKind.BASIC_GROUP ||
                    chat.kind == com.wangzexiang.quncang.telegram.api.ChatKind.SUPERGROUP ||
                    chat.kind == com.wangzexiang.quncang.telegram.api.ChatKind.CHANNEL
            },
            canLoadMoreChats = result.canLoadMore,
        )
    }

    private fun updateConfiguration(transform: (ArchiveSetupState) -> ArchiveSetupState) {
        if (accountShutdown) return
        val previousTask = activeScanTask
        val mustCancel = previousTask != null || scanJob?.isActive == true || prepareJob?.isActive == true
        // Record the user's intent synchronously. Several taps can arrive while the old scan is
        // being cancelled; applying each transform now makes them compose instead of allowing the
        // first cleanup coroutine to discard every later change as a stale generation.
        val generation = ++configurationGeneration
        val intended = transform(mutableState.value).resetPreparedConfiguration()
        if (!mustCancel) {
            mutableState.value = intended
            return
        }
        mutableState.value = intended.copy(message = "正在保存更改…", messageIsError = false)
        viewModelScope.launch {
            scanMutex.withLock {
                if (accountShutdown || generation != configurationGeneration) return@withLock
                prepareJob?.cancelAndJoin()
                prepareJob = null
                scanJob?.cancelAndJoin()
                scanJob = null
                if (accountShutdown || generation != configurationGeneration) return@withLock
                val cancelled = scanCoordinator?.cancelTask(previousTask) != false
                if (accountShutdown || generation != configurationGeneration) return@withLock
                if (cancelled) {
                    if (activeScanTask?.jobId == previousTask?.jobId) activeScanTask = null
                    mutableState.value = mutableState.value.copy(message = null, messageIsError = false)
                } else mutableState.value = mutableState.value.copy(
                    restoredTask = previousTask,
                    message = "任务正在运行，暂时不能改变保存条件",
                    messageIsError = true,
                )
            }
        }
    }

    private fun ArchiveSetupState.resetPreparedConfiguration(): ArchiveSetupState = copy(
        scanningMessages = false,
        scanResult = null,
        restoredSummary = false,
        readyForExport = false,
        preparingExport = false,
        confirmUnverifiedFolderOnly = false,
        restoredTask = null,
        message = null,
        messageIsError = false,
    )

    private fun invalidateGenerationAndCancelTask() {
        val task = activeScanTask
        ++configurationGeneration
        scanJob?.cancel()
        if (task != null) viewModelScope.launch {
            scanMutex.withLock {
                if (accountShutdown) return@withLock
                scanJob?.cancelAndJoin()
                if (accountShutdown) return@withLock
                val cancelled = scanCoordinator?.cancelTask(task) != false
                if (cancelled && activeScanTask?.jobId == task.jobId) activeScanTask = null
            }
        }
    }

    private fun selectionStillMatches(snapshot: ArchiveSetupState): Boolean {
        val now = mutableState.value
        return now.selectedChat?.chatId == snapshot.selectedChat?.chatId &&
            now.selectedSender == snapshot.selectedSender && now.dateRange == snapshot.dateRange &&
            now.customStartDate == snapshot.customStartDate && now.customEndDate == snapshot.customEndDate &&
            now.includedKinds == snapshot.includedKinds && now.outputMode == snapshot.outputMode &&
            now.targetTreeUri == snapshot.targetTreeUri
    }

    private fun restorePersistedTask() {
        val coordinator = scanCoordinator ?: return
        val generation = configurationGeneration
        viewModelScope.launch {
            val restoredSetup = runCatching { coordinator.restoreLatestSetup(accountLocalId) }.getOrNull()
            val restored = restoredSetup?.task
                ?: runCatching { coordinator.restoreLatest(accountLocalId) }.getOrNull()
                ?: return@launch
            if (accountShutdown || generation != configurationGeneration || activeScanTask != null) return@launch
            activeScanTask = restored
            mutableState.value = if (restoredSetup != null) {
                mutableState.value.copy(
                    step = ArchiveSetupStep.SUMMARY,
                    outputMode = restoredSetup.outputMode,
                    includedKinds = restoredSetup.contentKinds,
                    targetTreeUri = restoredSetup.targetTreeUri,
                    scanResult = restoredSetup.result,
                    restoredSummary = true,
                    restoredTask = restored,
                    message = "已恢复上次任务，并重新检查了保存空间。",
                    messageIsError = false,
                )
            } else {
                mutableState.value.copy(
                    restoredTask = restored,
                    message = "上次任务已保留，可以继续，也可以清除后重新选择。",
                    messageIsError = false,
                )
            }
        }
    }

    fun continueRestoredTask() {
        if (accountShutdown || mutableState.value.scanningMessages) return
        val coordinator = scanCoordinator ?: return
        val task = activeScanTask ?: return
        val resumeFrom = task.resumeFromState ?: task.state
        if (resumeFrom !in setOf(com.wangzexiang.quncang.jobs.model.JobState.SCANNING,
                com.wangzexiang.quncang.jobs.model.JobState.PROBING)
        ) return
        val generation = ++configurationGeneration
        mutableState.value = mutableState.value.copy(
            scanningMessages = resumeFrom == com.wangzexiang.quncang.jobs.model.JobState.SCANNING,
            message = if (resumeFrom == com.wangzexiang.quncang.jobs.model.JobState.SCANNING) {
                "正在从上次进度继续…"
            } else {
                "正在恢复上次结果…"
            },
            messageIsError = false,
        )
        scanJob = viewModelScope.launch {
            scanMutex.withLock {
                if (accountShutdown || generation != configurationGeneration) return@withLock
                try {
                    val restored = coordinator.resumeSetup(task) { changed ->
                        if (!accountShutdown && generation == configurationGeneration) {
                            activeScanTask = changed
                            mutableState.value = mutableState.value.copy(restoredTask = changed)
                        }
                    } ?: error("Saved setup task is no longer available")
                    if (accountShutdown || generation != configurationGeneration) return@withLock
                    activeScanTask = restored.task
                    mutableState.value = mutableState.value.copy(
                        step = ArchiveSetupStep.SUMMARY,
                        outputMode = restored.outputMode,
                        includedKinds = restored.contentKinds,
                        targetTreeUri = restored.targetTreeUri,
                        scanResult = restored.result,
                        restoredSummary = true,
                        restoredTask = restored.task,
                        scanningMessages = false,
                        message = "已继续上次任务，请确认后开始保存。",
                        messageIsError = false,
                    )
                } catch (cancelled: CancellationException) {
                    throw cancelled
                } catch (error: Throwable) {
                    if (!accountShutdown && generation == configurationGeneration) {
                        mutableState.value = mutableState.value.copy(
                            scanningMessages = false,
                            restoredTask = activeScanTask,
                            message = if (error is ArchiveSeriesBusyException) {
                                "这份群聊资料正在处理另一批更新，当前进度已保留，请稍后再继续"
                            } else "继续失败，进度仍已保留，请检查网络后重试",
                            messageIsError = true,
                        )
                    }
                }
            }
        }
    }

    fun discardRestoredTask() {
        if (accountShutdown) return
        val task = activeScanTask ?: return
        ++configurationGeneration
        viewModelScope.launch {
            scanMutex.withLock {
                scanJob?.cancelAndJoin()
                if (accountShutdown) return@withLock
                val cancelled = scanCoordinator?.cancelTask(task) != false
                if (cancelled) {
                    if (activeScanTask?.jobId == task.jobId) activeScanTask = null
                    mutableState.value = mutableState.value.copy(restoredTask = null, scanResult = null, readyForExport = false)
                } else {
                    mutableState.value = mutableState.value.copy(
                        message = "任务正在运行，请稍后重试",
                        messageIsError = true,
                    )
                }
            }
        }
    }

    class Factory(
        private val chats: TelegramChatService,
        private val checkpoints: HistoricalSenderCheckpointStore,
        private val accountLocalId: String,
        private val scanCoordinator: ArchiveScanCoordinator? = null,
        private val downloadPreferences: () -> ArchiveDownloadPreferences = { ArchiveDownloadPreferences() },
        private val zoneId: ZoneId = ZoneId.systemDefault(),
        private val clock: Clock = Clock.system(zoneId),
    ) : ViewModelProvider.Factory {
        @Suppress("UNCHECKED_CAST")
        override fun <T : ViewModel> create(modelClass: Class<T>): T {
            require(modelClass.isAssignableFrom(ArchiveSetupViewModel::class.java))
            return ArchiveSetupViewModel(
                chats,
                checkpoints,
                accountLocalId,
                scanCoordinator?.let(::ProductionArchiveSetupCoordinator),
                downloadPreferences,
                zoneId,
                clock,
            ) as T
        }
    }
}

internal object ArchiveDateBounds {
    fun compute(state: ArchiveSetupState, zoneId: ZoneId, clock: Clock): Pair<Int?, Int?> {
        val today = LocalDate.now(clock.withZone(zoneId))
        val (start, end) = when (state.dateRange) {
            ArchiveDateRange.ALL -> null to null
            ArchiveDateRange.LAST_7_DAYS -> today.minusDays(6) to today
            ArchiveDateRange.LAST_30_DAYS -> today.minusDays(29) to today
            ArchiveDateRange.THIS_MONTH -> today.withDayOfMonth(1) to today
            ArchiveDateRange.LAST_YEAR -> today.minusYears(1).plusDays(1) to today
            ArchiveDateRange.CUSTOM -> LocalDate.parse(state.customStartDate) to LocalDate.parse(state.customEndDate)
        }
        require(start == null || end == null || !start.isAfter(end))
        return start?.atStartOfDay(zoneId)?.toEpochSecond()?.let(Math::toIntExact) to
            end?.plusDays(1)?.atStartOfDay(zoneId)?.toEpochSecond()?.minus(1)?.let(Math::toIntExact)
    }
}

private class CheckpointWriteAbort : CancellationException("checkpoint write failed")
