package com.wangzexiang.quncang.ui

import android.content.Intent
import android.net.Uri
import android.app.Activity
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Card
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.setValue
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.remember
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import com.wangzexiang.quncang.TelegramBuildConfiguration
import com.wangzexiang.quncang.MainActivity
import com.wangzexiang.quncang.telegram.api.AuthState
import com.wangzexiang.quncang.session.TelegramSessionViewModel
import com.wangzexiang.quncang.telegram.tdlib.AuthUiState
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.viewmodel.compose.viewModel
import com.wangzexiang.quncang.ui.probe.ProbeRoute
import com.wangzexiang.quncang.ui.archive.ReadyArchiveApp
import com.wangzexiang.quncang.ui.quicksave.TelegramShareInbox
import com.wangzexiang.quncang.BuildConfig
import com.wangzexiang.quncang.ui.theme.ArchiverTheme
import com.wangzexiang.quncang.session.ConsumerOnboardingStore
import com.wangzexiang.quncang.ui.proxy.ProxySettingsRoute

@Composable
internal fun ArchiverApp(
    credentialsConfigured: Boolean = TelegramBuildConfiguration.isConfigured,
    shareInbox: TelegramShareInbox? = null,
    sessionContent: @Composable () -> Unit = { TelegramSessionRoute(shareInbox) },
) {
    ArchiverTheme {
        Surface(modifier = Modifier.fillMaxSize()) {
            when {
                credentialsConfigured -> sessionContent()
                BuildConfig.DEBUG -> DeveloperConfigurationScreen()
                else -> ReleaseConfigurationUnavailableScreen()
            }
        }
    }
}

@Composable
private fun ReleaseConfigurationUnavailableScreen() {
    Column(
        modifier = Modifier.fillMaxSize().padding(24.dp),
        verticalArrangement = Arrangement.Center,
    ) {
        Text("此安装包无法启动", style = MaterialTheme.typography.headlineSmall)
        Spacer(Modifier.height(12.dp))
        Text("安装包缺少必要配置，请联系提供安装包的人获取可用版本。")
    }
}

@Composable
fun AppContent(
    credentialsConfigured: Boolean,
    authUiState: AuthUiState?,
    authCallbacks: AuthCallbacks = AuthCallbacks(),
) {
    when {
        !credentialsConfigured -> DeveloperConfigurationScreen()
        authUiState != null -> AuthWizardScreen(authUiState, authCallbacks)
        else -> SessionWaitingScreen()
    }
}

@Composable
private fun TelegramSessionRoute(shareInbox: TelegramShareInbox?) {
    val context = LocalContext.current
    val sessionViewModel: TelegramSessionViewModel = viewModel(
        factory = TelegramSessionViewModel.Factory.android(context.applicationContext),
    )
    val authUiState by sessionViewModel.authUiState.collectAsStateWithLifecycle()
    val startupProblem by sessionViewModel.startupProblem.collectAsStateWithLifecycle()
    val restartRequested by sessionViewModel.restartRequested.collectAsStateWithLifecycle()
    val cleanupPending by sessionViewModel.cleanupPending.collectAsStateWithLifecycle()
    val accountLocalId by sessionViewModel.accountLocalId.collectAsStateWithLifecycle()
    val accountProfile by sessionViewModel.accountProfile.collectAsStateWithLifecycle()
    val accountConfirmed by sessionViewModel.accountConfirmed.collectAsStateWithLifecycle()
    val onboarding = remember { ConsumerOnboardingStore(context.applicationContext) }
    var welcomeComplete by androidx.compose.runtime.saveable.rememberSaveable {
        mutableStateOf(onboarding.welcomeCompleted())
    }
    var showingProxy by androidx.compose.runtime.saveable.rememberSaveable { mutableStateOf(false) }
    val pendingSharedLink by shareInbox?.pending?.collectAsStateWithLifecycle() ?: remember {
        mutableStateOf<com.wangzexiang.quncang.ui.quicksave.SharedTelegramLink?>(null)
    }
    LaunchedEffect(restartRequested) {
        if (restartRequested) {
            context.startActivity(Intent(context, MainActivity::class.java))
            (context as? Activity)?.finish()
        }
    }
    if (startupProblem != null) {
        SessionFailureScreen(
            startupProblem!!.userMessage,
            onClearAndRestart = sessionViewModel::clearDamagedSessionAndRestart,
        )
        return
    }
    if (cleanupPending) {
        AccountOperationPendingScreen(sessionViewModel::retryPendingAccountOperation)
        return
    }
    if (showingProxy) {
        ProxySettingsRoute(sessionViewModel.proxyController, onBack = { showingProxy = false })
        return
    }
    if (!welcomeComplete) {
        WelcomeScreen(
            onContinue = {
                if (onboarding.completeWelcome()) welcomeComplete = true
            },
            onProxy = { showingProxy = true },
            sharedLinkPending = pendingSharedLink != null,
        )
        return
    }
    if (authUiState.authorizationState == AuthState.Closed) {
        ClosedSessionScreen(sessionViewModel::requestReconnect)
        return
    }
    if (authUiState.authorizationState == AuthState.Ready) {
        val boundAccount = accountLocalId
        if (boundAccount == null) {
            SessionWaitingScreen()
            return
        }
        if (!accountConfirmed) {
            AccountConfirmationScreen(
                profile = accountProfile,
                isAccountSwitch = onboarding.confirmedAccountOrNull()?.let { it != boundAccount } == true,
                onConfirm = sessionViewModel::confirmSelectedAccount,
                onChangeAccount = sessionViewModel::logOut,
                onOpenProxy = { showingProxy = true },
            )
            return
        }
        ReadyArchiveApp(
            services = sessionViewModel.archiveServices,
            probeGateway = sessionViewModel.probeGateway,
            onLogOut = sessionViewModel::logOut,
            onClearLocal = sessionViewModel::clearLocalDataOnly,
            cleanupPending = cleanupPending,
            onRetryPendingOperation = sessionViewModel::retryPendingAccountOperation,
            accountLocalId = boundAccount,
            onAccountLocalIdReady = sessionViewModel::bindArchiveAccount,
            shareInbox = shareInbox,
            proxyController = sessionViewModel.proxyController,
            onShowWelcome = { welcomeComplete = false },
        )
        return
    }
    AuthWizardScreen(
        uiState = authUiState,
        sharedLinkPending = pendingSharedLink != null,
        callbacks = AuthCallbacks(
            onPhone = sessionViewModel::submitPhoneNumber,
            onCode = sessionViewModel::submitCode,
            onPassword = sessionViewModel::submitPassword,
            onEmail = sessionViewModel::submitEmail,
            onEmailCode = sessionViewModel::submitEmailCode,
            onRegister = sessionViewModel::register,
            onResendCode = sessionViewModel::resendCode,
            onOpenOfficialTelegram = {
                runCatching {
                    context.startActivity(
                        Intent(Intent.ACTION_VIEW, Uri.parse("https://telegram.org/apps")),
                    )
                }
            },
            onOpenProxy = { showingProxy = true },
            onRestartLogin = sessionViewModel::restartIncompleteLogin,
            onAllowRetryAfterTimeout = sessionViewModel::allowRetryAfterTimeout,
        ),
    )
}

@Composable
private fun AccountOperationPendingScreen(onRetry: () -> Unit) {
    Column(
        modifier = Modifier.fillMaxSize().padding(24.dp),
        verticalArrangement = Arrangement.Center,
    ) {
        Text("账号操作尚未完成", style = MaterialTheme.typography.headlineSmall)
        Spacer(Modifier.height(12.dp))
        Text("保存任务已停止。应用会从上次安全阶段继续，不会删除你已保存的文件。")
        Spacer(Modifier.height(16.dp))
        Button(onClick = onRetry, modifier = Modifier.fillMaxWidth()) {
            Text("重试未完成的账号操作")
        }
    }
}

@Composable
private fun SessionWaitingScreen() {
    Column(
        modifier = Modifier.fillMaxSize().padding(24.dp),
        verticalArrangement = Arrangement.Center,
    ) {
        Text("正在启动 Telegram 安全会话…", style = MaterialTheme.typography.titleLarge)
    }
}

@Composable
private fun SessionFailureScreen(message: String, onClearAndRestart: () -> Unit) {
    Column(
        modifier = Modifier.fillMaxSize().padding(24.dp),
        verticalArrangement = Arrangement.Center,
    ) {
        Text("无法启动 Telegram", style = MaterialTheme.typography.headlineSmall)
        Spacer(Modifier.height(12.dp))
        Text(message)
        Spacer(Modifier.height(16.dp))
        Button(onClick = onClearAndRestart, modifier = Modifier.fillMaxWidth()) {
            Text("清除损坏的本地会话并重新登录")
        }
        Text("这只会清除本机 Telegram 登录会话，不会删除已导出到下载目录的文件。")
    }
}

@Composable
private fun ClosedSessionScreen(onReconnect: () -> Unit) {
    Column(
        modifier = Modifier.fillMaxSize().padding(24.dp),
        verticalArrangement = Arrangement.Center,
    ) {
        Text("Telegram 会话已关闭", style = MaterialTheme.typography.headlineSmall)
        Spacer(Modifier.height(8.dp))
        Text("可以立即重建连接。如会话已在其他设备被撤销，应用会重新引导登录。")
        Spacer(Modifier.height(16.dp))
        Button(onClick = onReconnect, modifier = Modifier.fillMaxWidth()) {
            Text("重新连接 / 重新登录")
        }
    }
}

@Composable
internal fun DeveloperConfigurationScreen() {
    Column(
        modifier = Modifier
            .fillMaxSize()
            .verticalScroll(rememberScrollState())
            .padding(24.dp),
        verticalArrangement = Arrangement.Center,
    ) {
        Text("需要完成一次开发者配置", style = MaterialTheme.typography.headlineSmall)
        Spacer(Modifier.height(12.dp))
        Text("Telegram 登录需要应用 API ID 和 API Hash。缺少配置时应用不会启动登录，也不会崩溃。")
        Spacer(Modifier.height(16.dp))
        Card(Modifier.fillMaxWidth()) {
            Column(Modifier.padding(16.dp)) {
                Text("在项目根目录新建 telegram-secrets.properties：", fontWeight = FontWeight.SemiBold)
                Spacer(Modifier.height(8.dp))
                Text("telegram.api_id=你的数字 ID\ntelegram.api_hash=你的 API Hash")
            }
        }
        Spacer(Modifier.height(12.dp))
        Text(
            "也可以设置 TELEGRAM_API_ID 和 TELEGRAM_API_HASH 环境变量后重新构建。配置只在构建时注入。",
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
    }
}

@Composable
internal fun WelcomeScreen(
    onContinue: () -> Unit = {},
    onProxy: () -> Unit = {},
    returningUser: Boolean = false,
    sharedLinkPending: Boolean = false,
) {
    Column(
        modifier = Modifier
            .fillMaxSize()
            .verticalScroll(rememberScrollState())
            .padding(PaddingValues(horizontal = 24.dp, vertical = 24.dp)),
        verticalArrangement = Arrangement.Top,
    ) {
        Text("群藏", style = MaterialTheme.typography.headlineMedium, fontWeight = FontWeight.Bold)
        Spacer(Modifier.height(12.dp))
        Text(
            "把群聊，留在自己手里。可以保存一条消息，也可以保存整个群聊。",
            style = MaterialTheme.typography.bodyLarge,
        )
        if (sharedLinkPending) {
            Spacer(Modifier.height(12.dp))
            Card(Modifier.fillMaxWidth()) {
                Column(Modifier.padding(16.dp)) {
                    Text("已收到 Telegram 分享", style = MaterialTheme.typography.titleMedium)
                    Text("链接已在本机加密保留。完成登录后会自动恢复预览，无需重新分享。")
                }
            }
        }
        Spacer(Modifier.height(20.dp))
        Card(Modifier.fillMaxWidth()) {
            Column(Modifier.padding(16.dp)) {
                Text("最省事的方法", style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.SemiBold)
                Spacer(Modifier.height(4.dp))
                Text("在 Telegram 里打开消息 → 点“分享” → 选择“群藏”，链接会自动带入。")
            }
        }
        Spacer(Modifier.height(20.dp))
        Button(onClick = onContinue, modifier = Modifier.fillMaxWidth()) {
            Text(if (returningUser) "返回设置" else "开始保存")
        }
        Spacer(Modifier.height(12.dp))
        Text(
            "登录信息、读取记录和临时文件只保存在这部手机；不需要机器人或服务器。",
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
        Spacer(Modifier.height(8.dp))
        OutlinedButton(onClick = onProxy, modifier = Modifier.fillMaxWidth()) {
            Text("Telegram 连不上？")
        }
    }
}
