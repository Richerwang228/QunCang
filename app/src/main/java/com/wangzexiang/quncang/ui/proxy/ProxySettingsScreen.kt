@file:OptIn(androidx.compose.material3.ExperimentalMaterial3Api::class)

package com.wangzexiang.quncang.ui.proxy

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.FilterChip
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBar
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.error
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.unit.dp
import androidx.lifecycle.ViewModel
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.viewModelScope
import androidx.lifecycle.viewmodel.compose.viewModel
import com.wangzexiang.quncang.telegram.api.TelegramProxy
import com.wangzexiang.quncang.telegram.api.TelegramProxyCredentials
import com.wangzexiang.quncang.telegram.api.TelegramProxyKind
import com.wangzexiang.quncang.telegram.api.TelegramProxySummary
import com.wangzexiang.quncang.telegram.tdlib.TdlibProxyController
import com.wangzexiang.quncang.telegram.api.TelegramRequestException
import java.io.IOException
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch

internal data class ProxySettingsUiState(
    val proxies: List<TelegramProxySummary> = emptyList(),
    val loading: Boolean = true,
    val busy: Boolean = false,
    val message: String? = null,
    val messageIsError: Boolean = false,
)

internal class ProxySettingsViewModel(
    private val controller: TdlibProxyController,
) : ViewModel() {
    private val mutableState = MutableStateFlow(ProxySettingsUiState())
    val state = mutableState.asStateFlow()

    init { refresh() }

    fun refresh() = launchAction(ProxyOperation.LOAD, successMessage = null) { controller.list() }

    fun activate(proxy: TelegramProxy) = launchAction(ProxyOperation.TEST_AND_ENABLE, "代理连接测试通过并已启用。") {
        controller.testAndAdd(proxy)
        controller.list()
    }

    fun useDirect() = launchAction(ProxyOperation.USE_DIRECT, "直连测试通过，代理已关闭。") {
        controller.useDirectConnection()
        controller.list()
    }

    fun enable(proxyId: Int) = launchAction(ProxyOperation.ENABLE, "代理已启用。") {
        controller.enable(proxyId)
        controller.list()
    }

    fun disable() = launchAction(ProxyOperation.DISABLE, "代理已关闭，现在使用直连。") {
        controller.disable()
        controller.list()
    }

    fun remove(proxyId: Int) = launchAction(ProxyOperation.REMOVE, "代理配置已删除。") {
        controller.remove(proxyId)
        controller.list()
    }

    fun validationError(message: String) {
        mutableState.value = mutableState.value.copy(message = message, messageIsError = true)
    }

    private fun launchAction(
        operation: ProxyOperation,
        successMessage: String?,
        block: suspend () -> List<TelegramProxySummary>,
    ) {
        if (mutableState.value.busy) return
        mutableState.value = mutableState.value.copy(busy = true, message = null, messageIsError = false)
        viewModelScope.launch {
            try {
                val rows = block()
                mutableState.value = ProxySettingsUiState(
                    proxies = rows,
                    loading = false,
                    busy = false,
                    message = successMessage,
                )
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (error: Throwable) {
                mutableState.value = mutableState.value.copy(
                    loading = false,
                    busy = false,
                    message = proxyErrorMessage(operation, error),
                    messageIsError = true,
                )
            }
        }
    }

    private fun proxyErrorMessage(operation: ProxyOperation, error: Throwable): String = when {
        error is IOException -> "当前网络不可用，请检查网络连接后重试。"
        error is TelegramRequestException && error.code == 429 -> "操作太频繁，请稍后再试。"
        error is TelegramRequestException && error.code >= 500 -> "网络或 Telegram 服务暂时不可用，请稍后重试。"
        operation == ProxyOperation.USE_DIRECT -> "直连测试失败，原代理仍保持启用。请检查当前网络后重试。"
        operation == ProxyOperation.TEST_AND_ENABLE -> "代理测试失败，请检查服务器、端口和认证信息。"
        operation == ProxyOperation.LOAD -> "无法读取代理列表，请稍后重试。"
        operation == ProxyOperation.ENABLE -> "无法启用这个代理，请先测试代理是否可用。"
        operation == ProxyOperation.DISABLE -> "无法关闭代理，当前连接设置没有改变。"
        operation == ProxyOperation.REMOVE -> "无法删除代理配置，请稍后重试。"
        else -> "代理操作没有完成，请稍后重试。"
    }

    class Factory(private val controller: TdlibProxyController) : ViewModelProvider.Factory {
        @Suppress("UNCHECKED_CAST")
        override fun <T : ViewModel> create(modelClass: Class<T>): T =
            ProxySettingsViewModel(controller) as T
    }
}

private enum class ProxyOperation { LOAD, TEST_AND_ENABLE, USE_DIRECT, ENABLE, DISABLE, REMOVE }

@Composable
internal fun ProxySettingsRoute(
    controller: TdlibProxyController,
    onBack: () -> Unit,
) {
    val proxyViewModel: ProxySettingsViewModel = viewModel(factory = ProxySettingsViewModel.Factory(controller))
    val state by proxyViewModel.state.collectAsStateWithLifecycle()
    ProxySettingsScreen(state, proxyViewModel, onBack)
}

private enum class ProxyFormType { SOCKS5, MTPROTO }

@Composable
internal fun ProxySettingsScreen(
    state: ProxySettingsUiState,
    actions: ProxySettingsViewModel,
    onBack: () -> Unit,
    onBusyBack: () -> Unit = {
        actions.validationError("代理操作正在安全完成，请稍候；当前连接设置不会被中途丢弃。")
    },
) {
    var typeName by rememberSaveable { mutableStateOf(ProxyFormType.SOCKS5.name) }
    var host by rememberSaveable { mutableStateOf("") }
    var port by rememberSaveable { mutableStateOf("") }
    var username by rememberSaveable { mutableStateOf("") }
    // Passwords and MTProxy secrets deliberately don't survive Activity recreation.
    var password by remember { mutableStateOf("") }
    var secret by remember { mutableStateOf("") }
    val type = ProxyFormType.valueOf(typeName)
    BackHandler(enabled = state.busy, onBack = onBusyBack)
    BackHandler(enabled = !state.busy, onBack = onBack)
    Scaffold(
        topBar = {
            TopAppBar(
                title = { Text("网络与代理") },
                navigationIcon = {
                    TextButton(onClick = onBack, enabled = !state.busy, modifier = Modifier.heightIn(min = 48.dp)) {
                        Text("返回")
                    }
                },
            )
        },
    ) { padding ->
        Column(
            Modifier.fillMaxSize().padding(padding).verticalScroll(rememberScrollState()).padding(20.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            Text("Telegram 连不上时再设置", style = MaterialTheme.typography.headlineSmall)
            Text("如果 Telegram 能正常连接，保持直连即可。输入框和日志不会回显代理密码或密钥。")
            Button(
                onClick = actions::useDirect,
                enabled = !state.busy,
                modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp),
            ) { Text("测试并使用直连") }

            Text("添加代理", style = MaterialTheme.typography.titleLarge)
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                FilterChip(
                    selected = type == ProxyFormType.SOCKS5,
                    onClick = { typeName = ProxyFormType.SOCKS5.name },
                    label = { Text("SOCKS5") },
                    enabled = !state.busy,
                    modifier = Modifier.heightIn(min = 48.dp),
                )
                FilterChip(
                    selected = type == ProxyFormType.MTPROTO,
                    onClick = { typeName = ProxyFormType.MTPROTO.name },
                    label = { Text("MTProxy") },
                    enabled = !state.busy,
                    modifier = Modifier.heightIn(min = 48.dp),
                )
            }
            OutlinedTextField(
                value = host,
                onValueChange = { host = it.take(253) },
                label = { Text("服务器地址") },
                placeholder = { Text("proxy.example.com") },
                singleLine = true,
                enabled = !state.busy,
                modifier = Modifier.fillMaxWidth(),
            )
            OutlinedTextField(
                value = port,
                onValueChange = { port = it.filter(Char::isDigit).take(5) },
                label = { Text("端口") },
                keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number),
                singleLine = true,
                enabled = !state.busy,
                modifier = Modifier.fillMaxWidth(),
            )
            if (type == ProxyFormType.SOCKS5) {
                OutlinedTextField(
                    value = username,
                    onValueChange = { username = it.take(255) },
                    label = { Text("用户名（可不填）") },
                    singleLine = true,
                    enabled = !state.busy,
                    modifier = Modifier.fillMaxWidth(),
                )
                OutlinedTextField(
                    value = password,
                    onValueChange = { password = it.take(255) },
                    label = { Text("密码（可不填）") },
                    singleLine = true,
                    enabled = !state.busy,
                    visualTransformation = PasswordVisualTransformation(),
                    keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Password),
                    modifier = Modifier.fillMaxWidth(),
                )
            } else {
                OutlinedTextField(
                    value = secret,
                    onValueChange = { secret = it.filterNot(Char::isWhitespace).take(512) },
                    label = { Text("MTProxy 密钥（32位，或 dd/ee 扩展十六进制）") },
                    singleLine = true,
                    enabled = !state.busy,
                    visualTransformation = PasswordVisualTransformation(),
                    keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Password),
                    modifier = Modifier.fillMaxWidth(),
                )
            }
            Text(
                "密码和 MTProxy 密钥会在旋转屏幕或离开此页后清空；服务器、端口和用户名会保留以便继续填写。添加成功的代理由 Telegram 连接组件保存在本机。",
                style = MaterialTheme.typography.bodySmall,
            )
            Button(
                onClick = {
                    val endpoint = runCatching {
                        TelegramProxy(
                            host,
                            port.toIntOrNull() ?: 0,
                            if (type == ProxyFormType.SOCKS5) {
                                TelegramProxyCredentials.Socks5(username, password)
                            } else {
                                TelegramProxyCredentials.MtProto(secret)
                            },
                        )
                    }.getOrElse {
                        actions.validationError(
                            if (type == ProxyFormType.MTPROTO) {
                                "请填写有效地址、1–65535 端口，以及 32 位或合法 dd/ee 扩展格式的 MTProxy 十六进制密钥。"
                            } else {
                                "请填写有效服务器地址和 1–65535 端口。"
                            },
                        )
                        return@Button
                    }
                    actions.activate(endpoint)
                    password = ""
                    secret = ""
                },
                enabled = !state.busy,
                modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp),
            ) { Text("测试并启用代理") }

            if (state.loading || state.busy) LinearProgressIndicator(Modifier.fillMaxWidth())
            state.message?.let { message ->
                Text(
                    message,
                    color = if (state.messageIsError) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.primary,
                    modifier = Modifier.semantics {
                        liveRegion = if (state.messageIsError) LiveRegionMode.Assertive else LiveRegionMode.Polite
                        if (state.messageIsError) error(message)
                    },
                )
            }

            Text("已保存的代理", style = MaterialTheme.typography.titleLarge)
            if (!state.loading && state.proxies.isEmpty()) Text("还没有保存代理。")
            state.proxies.forEach { proxy ->
                ProxyCard(proxy, state.busy, actions)
            }
            Spacer(Modifier.height(20.dp))
        }
    }
}

@Composable
private fun ProxyCard(
    proxy: TelegramProxySummary,
    busy: Boolean,
    actions: ProxySettingsViewModel,
) {
    Card(Modifier.fillMaxWidth()) {
        Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
            Text("${proxy.kind.userLabel} · ${proxy.server}:${proxy.port}", style = MaterialTheme.typography.titleMedium)
            Text(if (proxy.enabled) "正在使用" else "未启用")
            if (proxy.enabled) {
                OutlinedButton(
                    onClick = actions::disable,
                    enabled = !busy,
                    modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp),
                ) { Text("关闭代理") }
            } else {
                OutlinedButton(
                    onClick = { actions.enable(proxy.id) },
                    enabled = !busy,
                    modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp),
                ) { Text("启用这个代理") }
            }
            TextButton(
                onClick = { actions.remove(proxy.id) },
                enabled = !busy,
                modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp),
            ) { Text("删除这个代理") }
        }
    }
}

private val TelegramProxyKind.userLabel: String
    get() = when (this) {
        TelegramProxyKind.SOCKS5 -> "SOCKS5"
        TelegramProxyKind.MTPROTO -> "MTProxy"
    }
