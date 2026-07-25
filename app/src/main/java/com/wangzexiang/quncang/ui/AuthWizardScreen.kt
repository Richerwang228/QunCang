package com.wangzexiang.quncang.ui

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
import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Card
import androidx.compose.material3.Checkbox
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.error
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.input.VisualTransformation
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.viewmodel.compose.viewModel
import com.wangzexiang.quncang.session.SessionAccountProfile
import com.wangzexiang.quncang.telegram.api.AuthState
import com.wangzexiang.quncang.telegram.api.AuthenticationCodeDelivery
import com.wangzexiang.quncang.telegram.api.AuthenticationCodeInput
import com.wangzexiang.quncang.telegram.tdlib.AuthUiState
import com.wangzexiang.quncang.ui.auth.AuthSensitiveInputState
import com.wangzexiang.quncang.ui.auth.AuthSensitiveInputViewModel
import com.wangzexiang.quncang.ui.auth.AuthSensitiveStep

data class AuthCallbacks(
    val onPhone: (String) -> Unit = {},
    val onCode: (String) -> Unit = {},
    val onPassword: (String) -> Unit = {},
    val onEmail: (String) -> Unit = {},
    val onEmailCode: (String) -> Unit = {},
    val onRegister: (String, String) -> Unit = { _, _ -> },
    val onResendCode: () -> Unit = {},
    val onOpenOfficialTelegram: () -> Unit = {},
    val onOpenProxy: () -> Unit = {},
    val onRestartLogin: () -> Unit = {},
    val onAllowRetryAfterTimeout: () -> Unit = {},
)

@Composable
fun AuthWizardScreen(
    uiState: AuthUiState,
    callbacks: AuthCallbacks,
    sharedLinkPending: Boolean = false,
    sensitiveInputs: AuthSensitiveInputViewModel = viewModel(),
) {
    var confirmRestart by rememberSaveable { mutableStateOf(false) }
    val sensitiveState by sensitiveInputs.state.collectAsStateWithLifecycle()
    val sensitiveStep = uiState.authorizationState.sensitiveStepOrNull()
    LaunchedEffect(sensitiveStep) { sensitiveInputs.enter(sensitiveStep) }
    Column(
        modifier = Modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(24.dp),
        verticalArrangement = Arrangement.Center,
    ) {
        Text("登录 Telegram", style = MaterialTheme.typography.headlineMedium)
        Spacer(Modifier.height(8.dp))
        OutlinedButton(
            onClick = {
                sensitiveInputs.clear()
                callbacks.onOpenProxy()
            },
            enabled = !uiState.isSubmitting,
            modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp),
        ) { Text("网络与代理") }
        Spacer(Modifier.height(8.dp))
        if (sharedLinkPending) {
            Card(Modifier.fillMaxWidth()) {
                Column(Modifier.padding(14.dp)) {
                    Text("消息链接已收到", style = MaterialTheme.typography.titleMedium)
                    Text("这条分享已在本机加密保留。登录后会自动恢复并打开预览，无需重新分享。")
                }
            }
            Spacer(Modifier.height(12.dp))
        }
        uiState.problem?.let {
            Text(
                it.userMessage,
                color = MaterialTheme.colorScheme.error,
                modifier = Modifier.semantics {
                    liveRegion = LiveRegionMode.Assertive
                    error(it.userMessage)
                },
            )
            if (it == com.wangzexiang.quncang.telegram.tdlib.AuthProblem.RESPONSE_TIMEOUT) {
                TextButton(
                    onClick = callbacks.onAllowRetryAfterTimeout,
                    modifier = Modifier.fillMaxWidth(),
                ) { Text("再试一次") }
            }
            Spacer(Modifier.height(12.dp))
        }
        when (val state = uiState.authorizationState) {
            AuthState.Starting -> WaitingPage("正在连接 Telegram…")
            AuthState.Initializing -> WaitingPage("正在安全初始化…")
            AuthState.AwaitingPhoneNumber -> PhonePage(uiState.isSubmitting, callbacks)
            is AuthState.AwaitingCode -> CodePage(
                state,
                uiState.isSubmitting,
                uiState.resendAvailableInSeconds,
                sensitiveState.valueFor(AuthSensitiveStep.TELEGRAM_CODE),
                onValueChange = { sensitiveInputs.update(AuthSensitiveStep.TELEGRAM_CODE, it) },
                onSubmit = {
                    callbacks.onCode(sensitiveInputs.consume(AuthSensitiveStep.TELEGRAM_CODE))
                },
                onResend = {
                    sensitiveInputs.clear()
                    callbacks.onResendCode()
                },
                onRestart = { confirmRestart = true },
            )
            is AuthState.AwaitingPassword -> PasswordPage(
                state,
                uiState.isSubmitting,
                sensitiveState.valueFor(AuthSensitiveStep.TWO_FACTOR_PASSWORD),
                onValueChange = { sensitiveInputs.update(AuthSensitiveStep.TWO_FACTOR_PASSWORD, it) },
                onSubmit = {
                    callbacks.onPassword(sensitiveInputs.consume(AuthSensitiveStep.TWO_FACTOR_PASSWORD))
                },
                onLeaveForRecovery = {
                    sensitiveInputs.clear()
                    callbacks.onOpenOfficialTelegram()
                },
            )
            is AuthState.AwaitingEmailAddress -> EmailPage(state, uiState.isSubmitting, callbacks)
            is AuthState.AwaitingEmailCode -> EmailCodePage(
                state,
                uiState.isSubmitting,
                sensitiveState.valueFor(AuthSensitiveStep.EMAIL_CODE),
                onValueChange = { sensitiveInputs.update(AuthSensitiveStep.EMAIL_CODE, it) },
                onSubmit = {
                    callbacks.onEmailCode(sensitiveInputs.consume(AuthSensitiveStep.EMAIL_CODE))
                },
            )
            is AuthState.AwaitingRegistration -> RegistrationPage(state, uiState.isSubmitting, callbacks)
            is AuthState.PremiumPurchaseRequired -> {
                Text("这个号码需要先在 Telegram 官方应用中开通 ${state.premiumDayCount} 天 Premium，然后再回来登录。")
                RestartLoginButton(uiState.isSubmitting) { confirmRestart = true }
            }
            is AuthState.AwaitingOtherDeviceConfirmation -> {
                Text("请在另一台已登录 Telegram 的设备上完成登录确认。")
                Spacer(Modifier.height(8.dp))
                Text("为防止登录凭据泄露，本版不显示原始确认链接。如无法确认，请重新使用手机号登录。")
                RestartLoginButton(uiState.isSubmitting) { confirmRestart = true }
            }
            AuthState.Ready -> {
                Text("账号已连接", style = MaterialTheme.typography.titleLarge)
                Spacer(Modifier.height(8.dp))
                Text("请确认这是你要用于保存内容的 Telegram 账号。")
                Text("账号资料与群聊选择将在下一步连接。")
            }
            AuthState.LoggingOut -> WaitingPage("正在退出…")
            AuthState.Closing -> WaitingPage("正在安全关闭…")
            AuthState.Closed -> Text("Telegram 连接已关闭。")
            is AuthState.Unsupported -> {
                Text("当前 Telegram 登录步骤暂不受支持，请更新应用后重试。")
                RestartLoginButton(uiState.isSubmitting) { confirmRestart = true }
            }
        }
    }
    if (confirmRestart) {
        AlertDialog(
            onDismissRequest = { confirmRestart = false },
            title = { Text("重新开始登录？") },
            text = { Text("这只会清除尚未完成的 Telegram 登录数据，然后重新输入手机号；保存任务和已导出的文件都会保留。") },
            confirmButton = {
                TextButton(onClick = {
                    confirmRestart = false
                    sensitiveInputs.clear()
                    callbacks.onRestartLogin()
                }) { Text("确认重新登录") }
            },
            dismissButton = { TextButton(onClick = { confirmRestart = false }) { Text("取消") } },
        )
    }
}

@Composable
private fun PhonePage(busy: Boolean, callbacks: AuthCallbacks) {
    // Phone number is non-secret account input and intentionally survives recreation.
    var value by rememberSaveable { mutableStateOf("") }
    Text("输入手机号", style = MaterialTheme.typography.titleLarge)
    Text("群藏当前使用手机号登录，不提供二维码登录入口。")
    Text("请包含国家或地区代码，例如中国大陆号码以 +86 开头。")
    Input(value, { value = it }, "手机号", KeyboardType.Phone)
    SubmitButton("继续", busy, value.isNotBlank()) {
        val submitted = value.trim()
        callbacks.onPhone(submitted)
    }
}

@Composable
private fun CodePage(
    state: AuthState.AwaitingCode,
    busy: Boolean,
    resendAvailableInSeconds: Int,
    value: String,
    onValueChange: (String) -> Unit,
    onSubmit: () -> Unit,
    onResend: () -> Unit,
    onRestart: () -> Unit,
) {
    Text("输入验证码", style = MaterialTheme.typography.titleLarge)
    Text("验证码已发送到 ${state.phoneNumberPattern}")
    val guidance = codeInputGuidance(state.input)
    Text(guidance.message)
    Input(value, onValueChange, guidance.label, guidance.keyboardType)
    SubmitButton("验证", busy, value.isNotBlank(), onSubmit)
    TextButton(
        onClick = onResend,
        enabled = !busy && resendAvailableInSeconds <= 0,
        modifier = Modifier.fillMaxWidth(),
    ) {
        Text(if (resendAvailableInSeconds > 0) "$resendAvailableInSeconds 秒后可重新发送" else "重新发送验证码")
    }
    RestartLoginButton(busy, onRestart)
}

private data class CodeInputGuidance(
    val label: String,
    val message: String,
    val keyboardType: KeyboardType,
)

private fun codeInputGuidance(input: AuthenticationCodeInput): CodeInputGuidance = when (input) {
    is AuthenticationCodeInput.Word -> CodeInputGuidance(
        label = "验证单词",
        message = "请输入短信中的完整单词" +
            input.firstLetter.takeIf { it.isNotBlank() }?.let { "（以 $it 开头）" }.orEmpty() + "。",
        keyboardType = KeyboardType.Text,
    )
    is AuthenticationCodeInput.Phrase -> CodeInputGuidance(
        label = "验证短语",
        message = "请输入短信中的完整短语" +
            input.firstWord.takeIf { it.isNotBlank() }?.let { "（第一个词是 $it）" }.orEmpty() + "。",
        keyboardType = KeyboardType.Text,
    )
    is AuthenticationCodeInput.FlashCall -> CodeInputGuidance(
        label = "来电验证码",
        message = "请按来电号码模式 ${input.pattern} 输入。",
        keyboardType = KeyboardType.Phone,
    )
    is AuthenticationCodeInput.Numeric -> CodeInputGuidance(
        label = "验证码",
        message = when (input.delivery) {
            AuthenticationCodeDelivery.TELEGRAM_MESSAGE -> "请查看官方 Telegram 消息中的 ${input.length} 位验证码。"
            AuthenticationCodeDelivery.SMS -> "请查看短信中的 ${input.length} 位验证码。"
            AuthenticationCodeDelivery.CALL -> "请输入电话语音告知的 ${input.length} 位验证码。"
            AuthenticationCodeDelivery.MISSED_CALL -> "请根据未接来电 ${input.deliveryHint.orEmpty()} 输入验证码。"
            AuthenticationCodeDelivery.FRAGMENT -> "请从 Fragment 验证页获取 ${input.length} 位验证码。"
            AuthenticationCodeDelivery.FIREBASE_ANDROID,
            AuthenticationCodeDelivery.FIREBASE_IOS,
            -> "请完成设备验证后输入 ${input.length} 位验证码。"
            AuthenticationCodeDelivery.OTHER -> "请输入 ${input.length} 位验证码。"
        },
        keyboardType = KeyboardType.NumberPassword,
    )
    is AuthenticationCodeInput.Other -> CodeInputGuidance(
        label = "验证内容",
        message = "请输入 Telegram 提供的验证内容。",
        keyboardType = KeyboardType.Text,
    )
}

@Composable
private fun PasswordPage(
    state: AuthState.AwaitingPassword,
    busy: Boolean,
    value: String,
    onValueChange: (String) -> Unit,
    onSubmit: () -> Unit,
    onLeaveForRecovery: () -> Unit,
) {
    Text("输入两步验证密码", style = MaterialTheme.typography.titleLarge)
    if (state.hint.isNotBlank()) Text("提示：${state.hint}")
    SecretInput(value, onValueChange, "两步验证密码")
    Text("密码只在当前登录步骤的内存中保留；提交或离开此步骤后会清除。", style = MaterialTheme.typography.bodySmall)
    SubmitButton("继续", busy, value.isNotBlank(), onSubmit)
    if (state.hasRecoveryEmailAddress) {
        TextButton(
            onClick = onLeaveForRecovery,
            enabled = !busy,
            modifier = Modifier.fillMaxWidth(),
        ) {
            Text("忘记密码？前往官方 Telegram 恢复")
        }
        val pattern = state.recoveryEmailAddressPattern
        Text(
            if (pattern.isBlank()) {
                "为保护账号，本工具不处理密码恢复，请在官方 Telegram 完成。"
            } else {
                "可通过恢复邮箱 $pattern 在官方 Telegram 恢复密码。"
            },
            style = MaterialTheme.typography.bodySmall,
        )
    }
}

@Composable
private fun EmailPage(
    state: AuthState.AwaitingEmailAddress,
    busy: Boolean,
    callbacks: AuthCallbacks,
) {
    var value by rememberSaveable { mutableStateOf("") }
    Text("验证邮箱", style = MaterialTheme.typography.titleLarge)
    Text("Telegram 要求先设置或确认邮箱。")
    if (state.allowAppleId || state.allowGoogleId) {
        val methods = buildList {
            if (state.allowAppleId) add("Apple ID")
            if (state.allowGoogleId) add("Google")
        }.joinToString("、")
        Text("此账号也支持 $methods，但本工具首版暂不支持，请使用邮箱验证码继续。")
    }
    Input(value, { value = it }, "邮箱地址", KeyboardType.Email)
    SubmitButton("发送邮箱验证码", busy, value.isNotBlank()) {
        val submitted = value.trim()
        callbacks.onEmail(submitted)
    }
}

@Composable
private fun EmailCodePage(
    state: AuthState.AwaitingEmailCode,
    busy: Boolean,
    value: String,
    onValueChange: (String) -> Unit,
    onSubmit: () -> Unit,
) {
    Text("输入邮箱验证码", style = MaterialTheme.typography.titleLarge)
    Text("验证码已发送到 ${state.addressPattern}")
    Input(value, onValueChange, "邮箱验证码", KeyboardType.NumberPassword)
    SubmitButton("验证邮箱", busy, value.isNotBlank(), onSubmit)
}

private fun AuthState.sensitiveStepOrNull(): AuthSensitiveStep? = when (this) {
    is AuthState.AwaitingCode -> AuthSensitiveStep.TELEGRAM_CODE
    is AuthState.AwaitingEmailCode -> AuthSensitiveStep.EMAIL_CODE
    is AuthState.AwaitingPassword -> AuthSensitiveStep.TWO_FACTOR_PASSWORD
    else -> null
}

private fun AuthSensitiveInputState.valueFor(step: AuthSensitiveStep): String =
    takeIf { activeStep == step }?.value.orEmpty()

@Composable
private fun RegistrationPage(
    state: AuthState.AwaitingRegistration,
    busy: Boolean,
    callbacks: AuthCallbacks,
) {
    var firstName by rememberSaveable { mutableStateOf("") }
    var lastName by rememberSaveable { mutableStateOf("") }
    var acceptedTerms by rememberSaveable { mutableStateOf(false) }
    Text("创建 Telegram 账号", style = MaterialTheme.typography.titleLarge)
    if (state.showPopup) Text("请仔细阅读并确认以下条款。", color = MaterialTheme.colorScheme.error)
    state.termsOfServiceText?.takeIf { it.isNotBlank() }?.let { Text(it) }
    state.minimumUserAge?.let { Text("注册者必须年满 $it 岁。") }
    Input(firstName, { firstName = it }, "名字")
    Input(lastName, { lastName = it }, "姓氏（可不填）")
    Row(
        modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp)
            .toggleable(
                value = acceptedTerms,
                enabled = !busy,
                role = Role.Checkbox,
                onValueChange = { acceptedTerms = it },
            ),
    ) {
        Checkbox(checked = acceptedTerms, onCheckedChange = null, enabled = !busy)
        Text(
            if (state.minimumUserAge == null) {
                "我已阅读并接受 Telegram 服务条款"
            } else {
                "我已年满 ${state.minimumUserAge} 岁，并接受 Telegram 服务条款"
            },
            modifier = Modifier.padding(top = 12.dp),
        )
    }
    SubmitButton("创建账号", busy, firstName.isNotBlank() && acceptedTerms) {
        val first = firstName.trim()
        val last = lastName.trim()
        firstName = ""
        lastName = ""
        acceptedTerms = false
        callbacks.onRegister(first, last)
    }
}

@Composable
private fun WaitingPage(text: String) {
    CircularProgressIndicator()
    Spacer(Modifier.height(12.dp))
    Text(text)
}

@Composable
private fun Input(
    value: String,
    onValueChange: (String) -> Unit,
    label: String,
    keyboardType: KeyboardType = KeyboardType.Text,
) {
    Spacer(Modifier.height(12.dp))
    OutlinedTextField(
        value = value,
        onValueChange = onValueChange,
        label = { Text(label) },
        singleLine = true,
        keyboardOptions = KeyboardOptions(keyboardType = keyboardType),
        modifier = Modifier.fillMaxWidth(),
    )
}

@Composable
private fun SecretInput(value: String, onValueChange: (String) -> Unit, label: String) {
    // Visibility is deliberately recreation/process-local: a rebuilt screen must default to hidden.
    var passwordVisible by remember { mutableStateOf(false) }
    Spacer(Modifier.height(12.dp))
    OutlinedTextField(
        value = value,
        onValueChange = onValueChange,
        label = { Text(label) },
        singleLine = true,
        keyboardOptions = TwoFactorPasswordKeyboardOptions,
        visualTransformation = if (passwordVisible) VisualTransformation.None else PasswordVisualTransformation(),
        trailingIcon = {
            TextButton(
                onClick = { passwordVisible = !passwordVisible },
                modifier = Modifier.heightIn(min = 48.dp).semantics {
                    stateDescription = if (passwordVisible) "密码当前显示" else "密码当前隐藏"
                },
            ) {
                Text(if (passwordVisible) "隐藏密码" else "显示密码")
            }
        },
        modifier = Modifier.fillMaxWidth(),
    )
}

internal val TwoFactorPasswordKeyboardOptions = KeyboardOptions(
    keyboardType = KeyboardType.Password,
)

@Composable
private fun SubmitButton(text: String, busy: Boolean, valid: Boolean, onClick: () -> Unit) {
    Spacer(Modifier.height(12.dp))
    Button(
        onClick = onClick,
        enabled = valid && !busy,
        modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp),
    ) {
        if (busy) Text("请稍候…") else Text(text)
    }
}

@Composable
private fun RestartLoginButton(busy: Boolean, onRestart: () -> Unit) {
    TextButton(
        onClick = onRestart,
        enabled = !busy,
        modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp),
    ) {
        Text("更换手机号 / 重新开始登录")
    }
}

@Composable
internal fun AccountConfirmationScreen(
    profile: SessionAccountProfile?,
    isAccountSwitch: Boolean,
    onConfirm: () -> Unit,
    onChangeAccount: () -> Unit,
    onOpenProxy: () -> Unit,
) {
    var showDestructiveConfirmation by remember { mutableStateOf(false) }
    Column(
        Modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(24.dp),
        verticalArrangement = Arrangement.Center,
    ) {
        Text("确认 Telegram 账号", style = MaterialTheme.typography.headlineMedium)
        Spacer(Modifier.height(8.dp))
        Text("请确认这是你要用于保存内容的账号。")
        Spacer(Modifier.height(18.dp))
        Card(Modifier.fillMaxWidth()) {
            Column(Modifier.padding(16.dp)) {
                Text(
                    profile?.displayName?.takeIf(String::isNotBlank) ?: "Telegram 账号",
                    style = MaterialTheme.typography.titleLarge,
                )
                profile?.username?.takeIf(String::isNotBlank)?.let { Text("@$it") }
                Text(
                    profile?.maskedPhoneNumber?.takeIf(String::isNotBlank)
                        ?: "账号尾号 ${profile?.stableAccountTail.orEmpty().ifBlank { "不可用" }}",
                )
            }
        }
        Spacer(Modifier.height(18.dp))
        Button(
            onClick = {
                if (isAccountSwitch) showDestructiveConfirmation = true else onConfirm()
            },
            modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp),
        ) { Text("确认使用此账号") }
        TextButton(
            onClick = onChangeAccount,
            modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp),
        ) { Text("换一个账号") }
        OutlinedButton(
            onClick = onOpenProxy,
            modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp),
        ) { Text("网络与代理") }
    }
    if (showDestructiveConfirmation && isAccountSwitch) {
        AlertDialog(
            onDismissRequest = { showDestructiveConfirmation = false },
            title = { Text("再次确认切换账号") },
            text = {
                Text("确认后才会停止并清理旧账号在群藏中的任务记录；已导出的文件不会删除。操作完成前旧账号数据会保留。")
            },
            confirmButton = {
                TextButton(onClick = {
                    showDestructiveConfirmation = false
                    onConfirm()
                }) { Text("确认切换并清理旧任务") }
            },
            dismissButton = {
                TextButton(onClick = { showDestructiveConfirmation = false }) { Text("取消") }
            },
        )
    }
}
