package com.wangzexiang.quncang.ui.archive

import android.content.Intent
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.foundation.clickable
import androidx.compose.material3.Button
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Card
import androidx.compose.material3.TextButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.remember
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.setValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.key
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import androidx.lifecycle.viewmodel.compose.viewModel
import androidx.navigation.compose.NavHost
import androidx.navigation.compose.composable
import androidx.navigation.compose.rememberNavController
import androidx.navigation.NavType
import androidx.navigation.navArgument
import com.wangzexiang.quncang.background.AppJobDatabaseRuntime
import com.wangzexiang.quncang.probe.ProtectedMediaProbeGateway
import com.wangzexiang.quncang.telegram.tdlib.TdlibArchiveServices
import com.wangzexiang.quncang.telegram.api.TelegramQuickSaveService
import com.wangzexiang.quncang.telegram.api.TelegramMediaBrowserService
import com.wangzexiang.quncang.telegram.api.TelegramFileService
import com.wangzexiang.quncang.telegram.api.ChatSummary
import com.wangzexiang.quncang.ui.media.MediaBrowserRoute
import com.wangzexiang.quncang.ui.probe.ProbeRoute
import com.wangzexiang.quncang.ui.probe.ProbeDisplayMode
import com.wangzexiang.quncang.ui.quicksave.QuickSaveRoute
import com.wangzexiang.quncang.ui.quicksave.RecentSavedRoute
import com.wangzexiang.quncang.ui.quicksave.TelegramShareInbox
import com.wangzexiang.quncang.ui.result.ArtifactOpenResult
import com.wangzexiang.quncang.ui.result.ArtifactShareResult
import com.wangzexiang.quncang.ui.result.VerifiedArtifactOpener
import com.wangzexiang.quncang.ui.result.VerifiedArtifactSharer
import com.wangzexiang.quncang.ui.tasks.ArchiveHistoryScreen
import com.wangzexiang.quncang.ui.tasks.ArchiveTaskResultScreen
import com.wangzexiang.quncang.ui.tasks.ArchiveTaskViewModel
import com.wangzexiang.quncang.ui.tasks.RecentArchiveTasks
import kotlinx.coroutines.launch
import com.wangzexiang.quncang.background.TempCleanupWorker
import com.wangzexiang.quncang.telegram.tdlib.TdlibProxyController
import com.wangzexiang.quncang.ui.proxy.ProxySettingsRoute
import com.wangzexiang.quncang.ui.WelcomeScreen
import com.wangzexiang.quncang.settings.ArchiveDownloadConditionsSettings
import com.wangzexiang.quncang.settings.ArchiveDownloadPreferenceStore
import com.wangzexiang.quncang.BuildConfig
import java.security.MessageDigest

private object ReadyRoute {
    const val HOME = "home"
    const val ARCHIVE = "archive_setup"
    const val QUICK_SAVE = "quick_save"
    const val MEDIA_BROWSER = "media_browser"
    const val RECENT_SAVED = "recent_saved"
    const val ADVANCED_DIAGNOSTICS = "advanced_diagnostics"
    const val HISTORY = "archive_history"
    const val ACCOUNT = "account"
    const val NETWORK_PROXY = "network_proxy"
    const val WELCOME_GUIDE = "welcome_guide"
    const val RESULT = "archive_result/{jobId}"

    fun result(jobId: String): String = "archive_result/${android.net.Uri.encode(jobId)}"
}

@Composable
internal fun ReadyArchiveApp(
    services: TdlibArchiveServices,
    probeGateway: ProtectedMediaProbeGateway,
    onLogOut: () -> Unit,
    onClearLocal: () -> Unit = {},
    cleanupPending: Boolean = false,
    onRetryPendingOperation: () -> Unit = onLogOut,
    accountLocalId: String,
    onAccountLocalIdReady: (String) -> Unit = {},
    shareInbox: TelegramShareInbox? = null,
    proxyController: TdlibProxyController,
    onShowWelcome: () -> Unit = {},
) {
    val context = LocalContext.current
    val coordinator = remember { ArchiveAccountCoordinator.get(context.applicationContext) }
    val downloadPreferenceStore = remember(context) { ArchiveDownloadPreferenceStore(context) }
    val scanCoordinator = remember(services.messages, accountLocalId) {
        ArchiveScanCoordinator.create(
            context.applicationContext,
            services.messages,
            currentChatProtected = { chatId ->
                (services.chats.mainChats.value + services.chats.archivedChats.value)
                    .firstOrNull { it.chatId == chatId }?.hasProtectedContent
            },
        )
    }
    val setupFactory = ArchiveSetupViewModel.Factory(
        chats = services.chats,
        checkpoints = coordinator.checkpointStore,
        accountLocalId = accountLocalId,
        scanCoordinator = scanCoordinator,
        downloadPreferences = downloadPreferenceStore::read,
    )
    val accountScopeKey = remember(accountLocalId) { accountScopedViewModelKey(accountLocalId) }
    val setupViewModel: ArchiveSetupViewModel = viewModel(
        key = "archive_setup_$accountScopeKey",
        factory = setupFactory,
    )
    val taskViewModel: ArchiveTaskViewModel = viewModel(
        key = "archive_tasks_$accountScopeKey",
        factory = ArchiveTaskViewModel.Factory.android(context, accountLocalId),
    )
    val mainChats by services.chats.mainChats.collectAsState()
    val archivedChats by services.chats.archivedChats.collectAsState()
    val jobDatabase = remember(context) { AppJobDatabaseRuntime.get(context.applicationContext) }
    val artifactOpener = remember(context, jobDatabase) {
        VerifiedArtifactOpener(context.applicationContext, jobDatabase)
    }
    val artifactSharer = remember(context, jobDatabase) {
        VerifiedArtifactSharer(context.applicationContext, jobDatabase)
    }
    DisposableEffect(setupViewModel, accountLocalId) {
        onAccountLocalIdReady(accountLocalId)
        coordinator.register(accountLocalId, setupViewModel)
        coordinator.register(scanCoordinator)
        onDispose { coordinator.unregister(setupViewModel) }
    }
    if (cleanupPending) {
        CleanupPendingScreen(onRetryPendingOperation)
    } else {
        key(accountScopeKey) {
            ReadyArchiveNavigation(
                setupViewModel, probeGateway, onLogOut,
                onClearLocal = onClearLocal,
                taskViewModel = taskViewModel,
                artifactOpener = artifactOpener,
                artifactSharer = artifactSharer,
                accountLocalId = accountLocalId,
                accountScopeKey = accountScopeKey,
                quickSave = services.quickSave,
                mediaBrowser = services.mediaBrowser,
                telegramFiles = services.files,
                refreshMediaChats = {
                    services.chats.loadMore(com.wangzexiang.quncang.telegram.api.ChatListKind.MAIN)
                    services.chats.loadMore(com.wangzexiang.quncang.telegram.api.ChatListKind.ARCHIVE)
                },
                mediaChats = (mainChats + archivedChats)
                    .filter { it.kind == com.wangzexiang.quncang.telegram.api.ChatKind.BASIC_GROUP ||
                        it.kind == com.wangzexiang.quncang.telegram.api.ChatKind.SUPERGROUP }
                    .distinctBy { it.chatId },
                shareInbox = shareInbox,
                proxyController = proxyController,
                onShowWelcome = onShowWelcome,
            )
        }
    }
}

@Composable
private fun CleanupPendingScreen(onRetry: () -> Unit) {
    Column(Modifier.fillMaxSize().padding(24.dp), verticalArrangement = Arrangement.Center) {
        Text("账号本地数据尚未清理完成", style = MaterialTheme.typography.headlineSmall)
        Spacer(Modifier.height(12.dp))
        Text("应用已暂停保存任务和账号切换，避免不同账号的数据混在一起。请重试安全清理。")
        Spacer(Modifier.height(16.dp))
        Button(onClick = onRetry, modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp)) {
            Text("重试未完成的账号操作")
        }
    }
}

@OptIn(androidx.compose.material3.ExperimentalMaterial3Api::class)
@Composable
internal fun ReadyArchiveNavigation(
    setupViewModel: ArchiveSetupViewModel,
    probeGateway: ProtectedMediaProbeGateway,
    onLogOut: () -> Unit,
    onClearLocal: () -> Unit = {},
    taskViewModel: ArchiveTaskViewModel? = null,
    artifactOpener: VerifiedArtifactOpener? = null,
    artifactSharer: VerifiedArtifactSharer? = null,
    accountLocalId: String = "",
    accountScopeKey: String = accountScopedViewModelKey(accountLocalId),
    quickSave: TelegramQuickSaveService? = null,
    mediaBrowser: TelegramMediaBrowserService? = null,
    telegramFiles: TelegramFileService? = null,
    refreshMediaChats: suspend () -> Unit = {},
    mediaChats: List<ChatSummary> = emptyList(),
    shareInbox: TelegramShareInbox? = null,
    proxyController: TdlibProxyController? = null,
    onShowWelcome: () -> Unit = {},
) {
    val localContext = LocalContext.current
    val navController = rememberNavController()
    val taskState by taskViewModel?.state?.collectAsState() ?: remember {
        androidx.compose.runtime.mutableStateOf(com.wangzexiang.quncang.ui.tasks.ArchiveTasksUiState())
    }
    val setupState by setupViewModel.state.collectAsState()
    val scope = rememberCoroutineScope()
    val pendingSharedLink by shareInbox?.pending?.collectAsState() ?: remember {
        mutableStateOf<com.wangzexiang.quncang.ui.quicksave.SharedTelegramLink?>(null)
    }
    val pendingSharedCount by shareInbox?.pendingCount?.collectAsState() ?: remember { mutableStateOf(0) }
    var storageReauthorizationJobId by rememberSaveable { mutableStateOf<String?>(null) }
    val storageReauthorization = rememberLauncherForActivityResult(
        ActivityResultContracts.OpenDocumentTree(),
    ) { target ->
        val jobId = storageReauthorizationJobId
        storageReauthorizationJobId = null
        if (target == null || jobId == null) {
            if (jobId != null) taskViewModel?.announce("未更改保存文件夹，任务进度已保留。")
        } else {
            val persisted = runCatching {
                localContext.contentResolver.takePersistableUriPermission(
                    target,
                    Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_GRANT_WRITE_URI_PERMISSION,
                )
            }.isSuccess
            if (persisted) {
                taskViewModel?.reauthorizeStorage(jobId, target)
            } else {
                taskViewModel?.announce("系统没有授予这个文件夹的持久访问权限，请重新选择。")
            }
        }
    }
    LaunchedEffect(pendingSharedLink?.eventId, accountLocalId, quickSave) {
        val event = pendingSharedLink ?: return@LaunchedEffect
        if (accountLocalId.isBlank() || quickSave == null) return@LaunchedEffect
        if (!navController.popBackStack(ReadyRoute.QUICK_SAVE, inclusive = false)) {
            navController.navigate(ReadyRoute.QUICK_SAVE) { launchSingleTop = true }
        }
    }
    LaunchedEffect(taskState.navigateToJobId) {
        taskState.navigateToJobId?.let { childId ->
            navController.navigate(ReadyRoute.result(childId)) { launchSingleTop = true }
            taskViewModel?.consumeNavigation()
        }
    }
    LaunchedEffect(setupState.startedJobId) {
        setupState.startedJobId?.let { jobId ->
            navController.navigate(ReadyRoute.result(jobId)) { launchSingleTop = true }
            setupViewModel.consumeStartedJob()
        }
    }
    NavHost(navController = navController, startDestination = ReadyRoute.HOME) {
        composable(ReadyRoute.HOME) {
            ReadyHomeScreen(
                onStartArchive = { navController.navigate(ReadyRoute.ARCHIVE) },
                onQuickSave = { navController.navigate(ReadyRoute.QUICK_SAVE) },
                onRecentSaved = { navController.navigate(ReadyRoute.RECENT_SAVED) },
                taskState = taskState,
                onTask = { navController.navigate(ReadyRoute.result(it)) },
                onRetryRecent = { taskViewModel?.retryRecent() },
                onUpdateArchive = { jobId ->
                    setupViewModel.prepareIncrementalUpdate(jobId)
                    navController.navigate(ReadyRoute.ARCHIVE) { launchSingleTop = true }
                },
                onHistory = {
                    navController.navigate(ReadyRoute.HISTORY)
                },
                onAccount = { navController.navigate(ReadyRoute.ACCOUNT) },
                onLogOut = onLogOut,
            )
        }
        composable(ReadyRoute.QUICK_SAVE) {
            if (quickSave != null) {
                QuickSaveRoute(
                    quickSave = quickSave,
                    accountLocalId = accountLocalId,
                    viewModelKey = "quick_save_$accountScopeKey",
                    sharedLink = pendingSharedLink,
                    queuedShareCount = pendingSharedCount,
                    onSharedLinkConsumed = { eventId -> shareInbox?.consume(eventId) },
                    onJobCreated = { jobId ->
                        navController.navigate(ReadyRoute.result(jobId)) { launchSingleTop = true }
                    },
                    onBrowseMedia = { navController.navigate(ReadyRoute.MEDIA_BROWSER) },
                    onBack = { navController.popBackStack() },
                )
            } else {
                Column(Modifier.fillMaxSize().padding(24.dp), verticalArrangement = Arrangement.Center) {
                    Text("快速保存暂时无法使用，请重新打开应用。")
                    TextButton(onClick = { navController.popBackStack() }) { Text("返回") }
                }
            }
        }
        composable(ReadyRoute.MEDIA_BROWSER) {
            if (mediaBrowser != null && telegramFiles != null && accountLocalId.isNotBlank()) {
                MediaBrowserRoute(
                    chats = mediaChats,
                    service = mediaBrowser,
                    files = telegramFiles,
                    accountLocalId = accountLocalId,
                    viewModelKey = "media_browser_$accountScopeKey",
                    onJobCreated = { jobId ->
                        navController.navigate(ReadyRoute.result(jobId)) { launchSingleTop = true }
                    },
                    onRefreshChats = {
                        scope.launch { refreshMediaChats() }
                    },
                    onBack = { navController.popBackStack() },
                )
            } else {
                Column(Modifier.fillMaxSize().padding(24.dp), verticalArrangement = Arrangement.Center) {
                    Text("群媒体暂时无法读取，请重新打开应用。")
                    TextButton(onClick = { navController.popBackStack() }) { Text("返回") }
                }
            }
        }
        composable(ReadyRoute.RECENT_SAVED) {
            if (artifactOpener != null && artifactSharer != null && accountLocalId.isNotBlank()) {
                RecentSavedRoute(
                    database = AppJobDatabaseRuntime.get(localContext.applicationContext),
                    accountLocalId = accountLocalId,
                    opener = artifactOpener,
                    sharer = artifactSharer,
                    viewModelKey = "recent_saved_$accountScopeKey",
                    onBack = { navController.popBackStack() },
                )
            } else {
                Column(Modifier.fillMaxSize().padding(24.dp), verticalArrangement = Arrangement.Center) {
                    Text("最近保存暂时无法读取，请重新打开群藏。")
                    TextButton(onClick = { navController.popBackStack() }) { Text("返回") }
                }
            }
        }
        composable(ReadyRoute.ARCHIVE) {
            ArchiveSetupRoute(
                setupViewModel,
                onBack = { navController.popBackStack() },
                onContinueRestoredTask = { setupViewModel.continueRestoredTask() },
                onEditDownloadConditions = { navController.navigate(ReadyRoute.ACCOUNT) },
            )
        }
        composable(ReadyRoute.ADVANCED_DIAGNOSTICS) {
            ProbeRoute(
                probeGateway,
                onLogOut,
                onBack = { navController.popBackStack() },
                displayMode = ProbeDisplayMode.ADVANCED,
            )
        }
        composable(ReadyRoute.HISTORY) {
            LaunchedEffect(taskViewModel) { taskViewModel?.loadHistory(reset = true) }
            ArchiveHistoryScreen(
                state = taskState,
                onBack = { navController.popBackStack() },
                onTask = { navController.navigate(ReadyRoute.result(it)) },
                onLoadMore = { taskViewModel?.loadMoreHistory() },
                onRetry = { taskViewModel?.retryHistory() },
                onUpdateArchive = { jobId ->
                    setupViewModel.prepareIncrementalUpdate(jobId)
                    navController.navigate(ReadyRoute.ARCHIVE) { launchSingleTop = true }
                },
            )
        }
        composable(
            ReadyRoute.RESULT,
            arguments = listOf(navArgument("jobId") { type = NavType.StringType }),
        ) { entry ->
            val jobId = entry.arguments?.getString("jobId").orEmpty()
            LaunchedEffect(jobId, taskViewModel) { taskViewModel?.selectJob(jobId) }
            DisposableEffect(jobId, taskViewModel) {
                onDispose { taskViewModel?.clearSelectedJob(jobId) }
            }
            ArchiveTaskResultScreen(
                state = taskState,
                onBack = { navController.popBackStack() },
                onPause = { taskViewModel?.pause(it) },
                onResume = { taskViewModel?.resume(it) },
                onReschedule = { taskViewModel?.reschedule(it) },
                onCancel = { taskViewModel?.cancel(it) },
                onRetry = { taskViewModel?.retryFailed(it) },
                onRetryDetail = { taskViewModel?.retryDetail() },
                onRetryQuickSaveItems = { taskViewModel?.retryQuickSaveItems() },
                onContinueSetup = {
                    navController.navigate(ReadyRoute.ARCHIVE) { launchSingleTop = true }
                },
                onReauthorizeStorage = { jobId ->
                    if (taskViewModel != null) {
                        storageReauthorizationJobId = jobId
                        storageReauthorization.launch(null)
                    }
                },
                onOpen = { selectedJobId ->
                    if (artifactOpener == null || taskViewModel == null || accountLocalId.isBlank()) {
                        taskViewModel?.announce("无法安全确认本地结果。")
                    } else if (taskViewModel.beginOpen(selectedJobId)) scope.launch {
                        val message = try {
                            artifactOpener.openBestAvailable(accountLocalId, selectedJobId).toChineseMessage()
                        } catch (cancelled: kotlinx.coroutines.CancellationException) {
                            taskViewModel.finishOpen(selectedJobId, "打开操作已取消。")
                            throw cancelled
                        } catch (_: Throwable) {
                            "无法安全确认本地结果。"
                        }
                        taskViewModel.finishOpen(selectedJobId, message)
                    }
                },
                onOpenQuickSaveItem = { selectedJobId, chatId, messageId ->
                    if (artifactOpener == null || taskViewModel == null || accountLocalId.isBlank()) {
                        taskViewModel?.announce("无法安全确认这个文件。")
                    } else if (taskViewModel.beginOpenQuickSaveItem(selectedJobId, chatId, messageId)) {
                        scope.launch {
                            val message = try {
                                artifactOpener.openQuickSaveItem(
                                    accountLocalId, selectedJobId, chatId, messageId,
                                ).toChineseMessage()
                            } catch (cancelled: kotlinx.coroutines.CancellationException) {
                                taskViewModel.finishOpenQuickSaveItem(
                                    selectedJobId, chatId, messageId, "打开操作已取消。",
                                )
                                throw cancelled
                            } catch (_: Throwable) {
                                "无法安全确认这个文件。"
                            }
                            taskViewModel.finishOpenQuickSaveItem(
                                selectedJobId, chatId, messageId, message,
                            )
                        }
                    }
                },
                onOpenArchiveArtifact = { selectedJobId, artifactKey, kind ->
                    if (artifactOpener == null || taskViewModel == null || accountLocalId.isBlank()) {
                        taskViewModel?.announce("无法安全确认这个文件。")
                    } else if (taskViewModel.beginOpen(selectedJobId)) scope.launch {
                        val message = try {
                            artifactOpener.openArchiveArtifact(
                                accountLocalId, selectedJobId, artifactKey, kind,
                            ).toChineseMessage()
                        } catch (_: Throwable) { "无法安全打开这个文件。" }
                        taskViewModel.finishOpen(selectedJobId, message)
                    }
                },
                onShareArchiveArtifact = { selectedJobId, artifactKey, kind ->
                    if (artifactSharer == null || taskViewModel == null || accountLocalId.isBlank()) {
                        taskViewModel?.announce("无法安全分享这个文件。")
                    } else if (taskViewModel.beginOpen(selectedJobId)) scope.launch {
                        val message = try {
                            artifactSharer.shareArchiveArtifact(
                                accountLocalId, selectedJobId, artifactKey, kind,
                            ).toChineseMessage()
                        } catch (_: Throwable) { "无法安全分享这个文件。" }
                        taskViewModel.finishOpen(selectedJobId, message)
                    }
                },
                onShareArchiveVolumes = { selectedJobId, artifactKeys ->
                    if (artifactSharer == null || taskViewModel == null || accountLocalId.isBlank()) {
                        taskViewModel?.announce("无法安全分享这些分卷。")
                    } else if (taskViewModel.beginOpen(selectedJobId)) scope.launch {
                        val message = try {
                            artifactSharer.shareArchiveVolumes(
                                accountLocalId, selectedJobId, artifactKeys,
                            ).toChineseMessage()
                        } catch (_: Throwable) { "无法安全分享这些分卷。" }
                        taskViewModel.finishOpen(selectedJobId, message)
                    }
                },
                onDownloadSettings = { navController.navigate(ReadyRoute.ACCOUNT) },
                onUpdateArchive = { selectedJobId ->
                    setupViewModel.prepareIncrementalUpdate(selectedJobId)
                    navController.navigate(ReadyRoute.ARCHIVE) { launchSingleTop = true }
                },
                onNewArchive = {
                    setupViewModel.startNewArchive()
                    navController.navigate(ReadyRoute.ARCHIVE) { launchSingleTop = true }
                },
            )
        }
        composable(ReadyRoute.ACCOUNT) {
            AccountStorageScreen(
                onBack = { navController.popBackStack() },
                onLogOut = onLogOut,
                onClearLocal = onClearLocal,
                onClearTemp = { TempCleanupWorker.enqueueNow(localContext) },
                onAdvancedDiagnostics = { navController.navigate(ReadyRoute.ADVANCED_DIAGNOSTICS) },
                onNetworkProxy = { navController.navigate(ReadyRoute.NETWORK_PROXY) },
                onShowWelcome = { navController.navigate(ReadyRoute.WELCOME_GUIDE) },
            )
        }
        composable(ReadyRoute.NETWORK_PROXY) {
            if (proxyController != null) {
                ProxySettingsRoute(proxyController, onBack = { navController.popBackStack() })
            } else {
                Column(Modifier.fillMaxSize().padding(24.dp), verticalArrangement = Arrangement.Center) {
                    Text("网络设置暂时无法使用，请重新打开群藏。")
                    TextButton(onClick = { navController.popBackStack() }) { Text("返回") }
                }
            }
        }
        composable(ReadyRoute.WELCOME_GUIDE) {
            WelcomeScreen(
                onContinue = {
                    navController.popBackStack()
                },
                onProxy = { navController.navigate(ReadyRoute.NETWORK_PROXY) },
                returningUser = true,
            )
        }
    }
}

/** Uses every byte of the local account id without placing the id itself in UI state or logs. */
internal fun accountScopedViewModelKey(accountLocalId: String): String =
    MessageDigest.getInstance("SHA-256")
        .digest(accountLocalId.toByteArray(Charsets.UTF_8))
        .joinToString(separator = "") { byte -> "%02x".format(byte.toInt() and 0xff) }

@Composable
internal fun ReadyHomeScreen(
    onStartArchive: () -> Unit,
    onQuickSave: () -> Unit = {},
    onRecentSaved: () -> Unit = {},
    taskState: com.wangzexiang.quncang.ui.tasks.ArchiveTasksUiState =
        com.wangzexiang.quncang.ui.tasks.ArchiveTasksUiState(),
    onTask: (String) -> Unit = {},
    onRetryRecent: () -> Unit = {},
    onUpdateArchive: (String) -> Unit = {},
    onHistory: () -> Unit = {},
    onAccount: () -> Unit = {},
    onLogOut: () -> Unit,
) {
    Column(
        Modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(24.dp),
        verticalArrangement = Arrangement.Top,
    ) {
        Text("群藏", style = MaterialTheme.typography.headlineMedium)
        Spacer(Modifier.height(8.dp))
        Text("把重要的群聊内容，留在自己手里。")
        Spacer(Modifier.height(24.dp))
        Text("你现在想保存什么？", style = MaterialTheme.typography.titleLarge)
        Spacer(Modifier.height(12.dp))
        Card(onClick = onQuickSave, modifier = Modifier.fillMaxWidth().heightIn(min = 112.dp)) {
            Column(Modifier.padding(18.dp)) {
                Text("快速保存", style = MaterialTheme.typography.titleLarge)
                Spacer(Modifier.height(4.dp))
                Text("保存一条消息里的照片、视频或文件到手机。")
                Spacer(Modifier.height(6.dp))
                Text(
                    "保持 Telegram 提供的文件，不压缩、不转码",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
        }
        Spacer(Modifier.height(12.dp))
        Card(onClick = onStartArchive, modifier = Modifier.fillMaxWidth().heightIn(min = 96.dp)) {
            Column(Modifier.padding(18.dp)) {
                Text("保存一个群聊", style = MaterialTheme.typography.titleLarge)
                Spacer(Modifier.height(4.dp))
                Text("按群聊、发送者和时间范围批量保存。")
            }
        }
        Spacer(Modifier.height(12.dp))
        OutlinedButton(
            onClick = onRecentSaved,
            modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp),
        ) {
            Text("查看保存记录")
        }
        Spacer(Modifier.height(24.dp))
        RecentArchiveTasks(taskState, onTask, onHistory, onRetryRecent, onUpdateArchive)
        Spacer(Modifier.height(16.dp))
        OutlinedButton(onClick = onAccount, modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp)) {
            Text("我的")
        }
    }
}

@Composable
internal fun AccountStorageScreen(
    onBack: () -> Unit,
    onLogOut: () -> Unit,
    onClearLocal: () -> Unit,
    onClearTemp: () -> Unit,
    onAdvancedDiagnostics: () -> Unit = {},
    onNetworkProxy: () -> Unit = {},
    onShowWelcome: () -> Unit = {},
) {
    var confirmation by androidx.compose.runtime.remember {
        androidx.compose.runtime.mutableStateOf<AccountConfirmation?>(null)
    }
    var versionTaps by rememberSaveable { mutableStateOf(0) }
    var supportToolsUnlocked by rememberSaveable { mutableStateOf(false) }
    androidx.activity.compose.BackHandler(onBack = onBack)
    Column(
        Modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(24.dp),
        verticalArrangement = Arrangement.Top,
    ) {
        Text("我的", style = MaterialTheme.typography.headlineSmall)
        Spacer(Modifier.height(8.dp))
        Text("保存进度和账号资料只保存在这部手机；完成的文件保存在你选择的位置。")
        Spacer(Modifier.height(24.dp))
        ArchiveDownloadConditionsSettings()
        Spacer(Modifier.height(24.dp))
        Text("保存位置", style = MaterialTheme.typography.titleMedium)
        Spacer(Modifier.height(6.dp))
        Text("从首页开始保存群聊时，群藏会让你选择文件夹。应用不会在后台删除其中的文件。")
        Spacer(Modifier.height(24.dp))
        Text("本机空间", style = MaterialTheme.typography.titleMedium)
        Spacer(Modifier.height(6.dp))
        Text("清理已完成任务和过期任务留下的临时副本，不影响已导出的文件。运行中的任务不会被清理。")
        Spacer(Modifier.height(10.dp))
        OutlinedButton(onClick = onClearTemp, modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp)) {
            Text("安全清理临时文件")
        }
        Spacer(Modifier.height(24.dp))
        Text("帮助与网络", style = MaterialTheme.typography.titleMedium)
        Spacer(Modifier.height(6.dp))
        Text("Telegram 连不上时可以设置代理；也可以随时重新查看使用说明。")
        Spacer(Modifier.height(10.dp))
        OutlinedButton(
            onClick = onNetworkProxy,
            modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp),
        ) {
            Text("网络与代理")
        }
        Spacer(Modifier.height(10.dp))
        OutlinedButton(
            onClick = onShowWelcome,
            modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp),
        ) {
            Text("重新查看新手引导")
        }
        if (supportToolsUnlocked) {
            Spacer(Modifier.height(24.dp))
            Text("支持人员工具", style = MaterialTheme.typography.titleMedium)
            Spacer(Modifier.height(6.dp))
            Text("只在客服或开发者指导下使用，日常保存不需要。")
            Spacer(Modifier.height(10.dp))
            OutlinedButton(
                onClick = onAdvancedDiagnostics,
                modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp),
            ) { Text("打开问题诊断") }
        }
        Spacer(Modifier.height(24.dp))
        Text("账号操作", style = MaterialTheme.typography.titleMedium)
        Spacer(Modifier.height(10.dp))
        OutlinedButton(
            onClick = { confirmation = AccountConfirmation.CLEAR_LOCAL },
            modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp),
        ) {
            Text("仅清除本机账号数据")
        }
        Spacer(Modifier.height(6.dp))
        Text("不会向 Telegram 发送退出请求；其他设备和 Telegram 的设备列表不受影响。", style = MaterialTheme.typography.bodySmall)
        Spacer(Modifier.height(12.dp))
        OutlinedButton(
            onClick = { confirmation = AccountConfirmation.LOGOUT },
            modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp),
        ) {
            Text("退出 Telegram 登录")
        }
        Spacer(Modifier.height(6.dp))
        Text("会撤销本应用的 Telegram 登录，并清除本机任务、检查点和临时文件。已导出文件保留。", style = MaterialTheme.typography.bodySmall)
        Spacer(Modifier.height(24.dp))
        TextButton(onClick = onBack, modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp)) { Text("返回首页") }
        Text(
            "群藏 ${BuildConfig.VERSION_NAME}",
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            modifier = Modifier.fillMaxWidth().clickable {
                val next = versionTaps + 1
                versionTaps = next
                if (next >= 7) supportToolsUnlocked = true
            }.padding(vertical = 16.dp),
        )
    }
    confirmation?.let { action ->
        val logout = action == AccountConfirmation.LOGOUT
        AlertDialog(
            onDismissRequest = { confirmation = null },
            title = { Text(if (logout) "确认退出 Telegram？" else "确认清除本机数据？") },
            text = {
                Text(
                    if (logout) "运行中的保存任务会停止，本应用的 Telegram 登录和本机任务数据会被清除。已保存文件不会删除。"
                    else "运行中的保存任务会停止，本机登录、任务记录和临时文件会被清除，但 Telegram 服务器上的登录设备不会被撤销。已保存文件不会删除。",
                )
            },
            confirmButton = {
                Button(onClick = {
                    confirmation = null
                    if (logout) onLogOut() else onClearLocal()
                }) { Text(if (logout) "确认退出" else "确认仅清本机") }
            },
            dismissButton = { TextButton(onClick = { confirmation = null }) { Text("取消") } },
        )
    }
}

private enum class AccountConfirmation { LOGOUT, CLEAR_LOCAL }

private fun ArtifactOpenResult.toChineseMessage(): String = when (this) {
    ArtifactOpenResult.OpenedZip -> "已使用手机上的 ZIP 应用打开保存结果。"
    ArtifactOpenResult.OpenedSavedContent -> "已打开保存到手机的内容。"
    is ArtifactOpenResult.OpenedDirectory -> hint ?: "已打开保存文件夹。"
    is ArtifactOpenResult.OpenedDirectoryPicker -> hint
    is ArtifactOpenResult.FriendlyHint -> message
    ArtifactOpenResult.WrongAccountOrMissing -> "找不到该账号的任务，未打开任何文件。"
    ArtifactOpenResult.PermissionRequired -> "已保存内容的访问权限已失效，请重新授权后再试。"
}

private fun ArtifactShareResult.toChineseMessage(): String = when (this) {
    ArtifactShareResult.Shared -> "已打开系统分享面板。"
    ArtifactShareResult.WrongAccountOrMissing -> "找不到当前账号的这个文件。"
    ArtifactShareResult.NotReady -> "这个文件还没有完成校验。"
    ArtifactShareResult.PermissionRequired -> "文件访问权限已失效，请重新授权。"
    ArtifactShareResult.SnapshotSpaceInsufficient ->
        "手机可用空间不足，无法创建安全分享副本；本次没有分享原文件。"
    ArtifactShareResult.IntegrityFailed -> "文件可能已被移动或修改，本次未分享。"
    ArtifactShareResult.ChangedDuringVerification -> "校验期间结果已更新，请再试一次。"
    ArtifactShareResult.NoHandler -> "手机没有可用的分享应用。"
}
