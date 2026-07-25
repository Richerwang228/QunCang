package com.wangzexiang.quncang.ui

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.assertIsOff
import androidx.compose.ui.test.assertIsOn
import androidx.compose.ui.test.junit4.StateRestorationTester
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performTextInput
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.assert
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.wangzexiang.quncang.session.SessionAccountProfile
import com.wangzexiang.quncang.telegram.api.AuthState
import com.wangzexiang.quncang.telegram.tdlib.AuthUiState
import com.wangzexiang.quncang.telegram.tdlib.AuthProblem
import com.wangzexiang.quncang.ui.auth.AuthSensitiveInputViewModel
import com.wangzexiang.quncang.ui.auth.AuthSensitiveStep
import java.util.concurrent.atomic.AtomicReference
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class AuthWizardScreenTest {
    @get:Rule
    val composeRule = createComposeRule()

    @Test
    fun phoneSubmissionMovesOnlyAfterAuthoritativeStateUpdate() {
        val submitted = AtomicReference<String>()
        composeRule.setContent {
            var state by remember { mutableStateOf(AuthUiState(AuthState.AwaitingPhoneNumber)) }
            AuthWizardScreen(
                uiState = state,
                callbacks = AuthCallbacks(
                    onPhone = {
                        submitted.set(it)
                        state = AuthUiState(AuthState.AwaitingCode("+86******0000", 5, 30))
                    },
                ),
            )
        }

        composeRule.onNodeWithText("手机号").performTextInput("+8613800000000")
        composeRule.onNodeWithText("继续").performClick()

        assertEquals("+8613800000000", submitted.get())
        composeRule.onNodeWithText("输入验证码").assertIsDisplayed()
        composeRule.onNodeWithText("验证码").assertIsDisplayed()
    }

    @Test
    fun phoneInputIsRetainedWhenRequestDoesNotAdvanceState() {
        composeRule.setContent {
            AuthWizardScreen(
                AuthUiState(AuthState.AwaitingPhoneNumber),
                AuthCallbacks(onPhone = { /* Simulate a rejected request: no authoritative update. */ }),
            )
        }

        composeRule.onNodeWithText("手机号").performTextInput("+8613800000000")
        composeRule.onNodeWithText("继续").performClick()
        composeRule.onNodeWithText("+8613800000000").assertIsDisplayed()
    }

    @Test
    fun phoneInputSurvivesStateRestoration() {
        val restorationTester = StateRestorationTester(composeRule)
        restorationTester.setContent {
            AuthWizardScreen(AuthUiState(AuthState.AwaitingPhoneNumber), AuthCallbacks())
        }

        composeRule.onNodeWithText("手机号").performTextInput("+8613800000000")
        restorationTester.emulateSavedInstanceStateRestore()

        composeRule.onNodeWithText("+8613800000000").assertIsDisplayed()
    }

    @Test
    fun emailAddressSurvivesStateRestorationBecauseItIsAccountInputNotASecretCode() {
        val restorationTester = StateRestorationTester(composeRule)
        restorationTester.setContent {
            AuthWizardScreen(
                AuthUiState(AuthState.AwaitingEmailAddress(false, false)),
                AuthCallbacks(),
            )
        }

        composeRule.onNodeWithText("邮箱地址").performTextInput("user@example.com")
        restorationTester.emulateSavedInstanceStateRestore()

        composeRule.onNodeWithText("user@example.com").assertIsDisplayed()
    }

    @Test
    fun passwordSurvivesConfigurationRestorationOnlyInViewModelMemory() {
        val sensitiveInputs = AuthSensitiveInputViewModel()
        val restorationTester = StateRestorationTester(composeRule)
        restorationTester.setContent {
            AuthWizardScreen(
                AuthUiState(AuthState.AwaitingPassword("pet", hasRecoveryEmailAddress = false)),
                AuthCallbacks(),
                sensitiveInputs = sensitiveInputs,
            )
        }

        composeRule.onNodeWithText("两步验证密码").performTextInput("top-secret")
        composeRule.onNodeWithText("只在当前登录步骤的内存中保留", substring = true).assertIsDisplayed()
        restorationTester.emulateSavedInstanceStateRestore()

        composeRule.onNodeWithText("继续").performClick()
        assertEquals("", sensitiveInputs.valueFor(AuthSensitiveStep.TWO_FACTOR_PASSWORD))
    }

    @Test
    fun twoFactorPasswordCanBeShownAndHiddenWithAccessibleState() {
        composeRule.setContent {
            AuthWizardScreen(
                AuthUiState(AuthState.AwaitingPassword("pet", hasRecoveryEmailAddress = false)),
                AuthCallbacks(),
            )
        }

        composeRule.onNodeWithText("显示密码")
            .assert(SemanticsMatcher.expectValue(SemanticsProperties.StateDescription, "密码当前隐藏"))
            .performClick()
        composeRule.onNodeWithText("隐藏密码")
            .assert(SemanticsMatcher.expectValue(SemanticsProperties.StateDescription, "密码当前显示"))
            .performClick()
        composeRule.onNodeWithText("显示密码").assertIsDisplayed()
    }

    @Test
    fun passwordVisibilityReturnsToHiddenAfterSavedStateRestoration() {
        val restorationTester = StateRestorationTester(composeRule)
        restorationTester.setContent {
            AuthWizardScreen(
                AuthUiState(AuthState.AwaitingPassword("pet", hasRecoveryEmailAddress = false)),
                AuthCallbacks(),
            )
        }

        composeRule.onNodeWithText("显示密码").performClick()
        composeRule.onNodeWithText("隐藏密码").assertIsDisplayed()
        restorationTester.emulateSavedInstanceStateRestore()

        composeRule.onNodeWithText("显示密码")
            .assert(SemanticsMatcher.expectValue(SemanticsProperties.StateDescription, "密码当前隐藏"))
    }

    @Test
    fun codePageRequiresConfirmationBeforeRestartingLogin() {
        var restarted = 0
        composeRule.setContent {
            AuthWizardScreen(
                AuthUiState(AuthState.AwaitingCode("+86******0000", 5, 0)),
                AuthCallbacks(onRestartLogin = { restarted++ }),
            )
        }

        composeRule.onNodeWithText("更换手机号 / 重新开始登录").performClick()
        composeRule.onNodeWithText("重新开始登录？").assertIsDisplayed()
        assertEquals(0, restarted)
        composeRule.onNodeWithText("确认重新登录").performClick()
        assertEquals(1, restarted)
    }

    @Test
    fun accountConfirmationShowsSafeIdentityAndRecoveryActions() {
        var confirmed = 0
        var changed = 0
        var proxy = 0
        composeRule.setContent {
            AccountConfirmationScreen(
                profile = SessionAccountProfile("Alice", "alice", "+86******7766", "1234"),
                isAccountSwitch = true,
                onConfirm = { confirmed++ },
                onChangeAccount = { changed++ },
                onOpenProxy = { proxy++ },
            )
        }

        composeRule.onNodeWithText("Alice").assertIsDisplayed()
        composeRule.onNodeWithText("@alice").assertIsDisplayed()
        composeRule.onNodeWithText("+86******7766").assertIsDisplayed()
        composeRule.onNodeWithText("确认使用此账号").performClick()
        composeRule.onNodeWithText("再次确认切换账号").assertIsDisplayed()
        assertEquals(0, confirmed)
        composeRule.onNodeWithText("确认切换并清理旧任务").performClick()
        composeRule.onNodeWithText("换一个账号").performClick()
        composeRule.onNodeWithText("网络与代理").performClick()
        assertEquals(1, confirmed)
        assertEquals(1, changed)
        assertEquals(1, proxy)
    }

    @Test
    fun firstAccountConfirmationDoesNotShowDestructiveSwitchDialog() {
        var confirmed = 0
        composeRule.setContent {
            AccountConfirmationScreen(
                profile = SessionAccountProfile("Alice", "alice", "+86******7766", "1234"),
                isAccountSwitch = false,
                onConfirm = { confirmed++ },
                onChangeAccount = {},
                onOpenProxy = {},
            )
        }

        composeRule.onNodeWithText("确认使用此账号").performClick()
        assertEquals(1, confirmed)
    }

    @Test
    fun telegramVerificationCodeSurvivesConfigurationRestorationInMemory() {
        val sensitiveInputs = AuthSensitiveInputViewModel()
        val restorationTester = StateRestorationTester(composeRule)
        restorationTester.setContent {
            AuthWizardScreen(
                AuthUiState(AuthState.AwaitingCode("+86******0000", 5, 0)),
                AuthCallbacks(),
                sensitiveInputs = sensitiveInputs,
            )
        }
        composeRule.onNodeWithText("验证码").performTextInput("12345")
        restorationTester.emulateSavedInstanceStateRestore()
        composeRule.onNodeWithText("验证").performClick()
        assertEquals("", sensitiveInputs.valueFor(AuthSensitiveStep.TELEGRAM_CODE))
    }

    @Test
    fun emailVerificationCodeSurvivesConfigurationRestorationInMemory() {
        val sensitiveInputs = AuthSensitiveInputViewModel()
        val restorationTester = StateRestorationTester(composeRule)
        restorationTester.setContent {
            AuthWizardScreen(
                AuthUiState(AuthState.AwaitingEmailCode("a***@example.com", 6)),
                AuthCallbacks(),
                sensitiveInputs = sensitiveInputs,
            )
        }
        composeRule.onNodeWithText("邮箱验证码").performTextInput("654321")
        restorationTester.emulateSavedInstanceStateRestore()
        composeRule.onNodeWithText("验证邮箱").performClick()
        assertEquals("", sensitiveInputs.valueFor(AuthSensitiveStep.EMAIL_CODE))
    }

    @Test
    fun responseTimeoutOffersReachableExplicitRetryUnlock() {
        var retries = 0
        composeRule.setContent {
            AuthWizardScreen(
                AuthUiState(AuthState.AwaitingPhoneNumber, problem = AuthProblem.RESPONSE_TIMEOUT),
                AuthCallbacks(onAllowRetryAfterTimeout = { retries++ }),
            )
        }

        composeRule.onNodeWithText("再试一次").performClick()
        assertEquals(1, retries)
    }

    @Test
    fun registrationRequiresExplicitTermsAcceptanceAndPreservesServerTerms() {
        composeRule.setContent {
            AuthWizardScreen(
                AuthUiState(
                    AuthState.AwaitingRegistration(
                        termsOfServiceText = "Telegram 测试服务条款",
                        minimumUserAge = 16,
                        showPopup = true,
                    ),
                ),
                AuthCallbacks(),
            )
        }

        composeRule.onNodeWithText("Telegram 测试服务条款").assertIsDisplayed()
        composeRule.onNodeWithText("注册者必须年满 16 岁。").assertIsDisplayed()
        composeRule.onNodeWithText("我已年满 16 岁，并接受 Telegram 服务条款")
            .assertIsDisplayed().assertIsOff().performClick().assertIsOn()
        composeRule.onNodeWithText("名字").performTextInput("小王")
        composeRule.onNodeWithText("创建账号").assertIsDisplayed()
    }

    @Test
    fun loginProblemIsAnnouncedAsAnAssertiveAccessibilityError() {
        val message = AuthProblem.RESPONSE_TIMEOUT.userMessage
        composeRule.setContent {
            AuthWizardScreen(
                AuthUiState(AuthState.AwaitingPhoneNumber, problem = AuthProblem.RESPONSE_TIMEOUT),
                AuthCallbacks(),
            )
        }

        composeRule.onNodeWithText(message)
            .assert(SemanticsMatcher.expectValue(SemanticsProperties.Error, message))
            .assert(SemanticsMatcher.expectValue(
                SemanticsProperties.LiveRegion,
                androidx.compose.ui.semantics.LiveRegionMode.Assertive,
            ))
    }

    @Test
    fun recoveryAndExternalEmailOptionsGiveClearFirstVersionGuidance() {
        lateinit var show: (AuthState) -> Unit
        composeRule.setContent {
            var uiState by remember {
                mutableStateOf(
                    AuthUiState(
                        AuthState.AwaitingPassword(
                            hint = "pet",
                            hasRecoveryEmailAddress = true,
                            recoveryEmailAddressPattern = "a***@example.com",
                        ),
                    ),
                )
            }
            show = { uiState = AuthUiState(it) }
            AuthWizardScreen(
                uiState,
                AuthCallbacks(),
            )
        }
        composeRule.onNodeWithText("忘记密码？前往官方 Telegram 恢复").assertIsDisplayed()
        composeRule.onNodeWithText("a***@example.com", substring = true).assertIsDisplayed()

        composeRule.runOnIdle {
            show(AuthState.AwaitingEmailAddress(allowAppleId = true, allowGoogleId = true))
        }
        composeRule.onNodeWithText("Apple ID、Google", substring = true).assertIsDisplayed()
        composeRule.onNodeWithText("首版暂不支持", substring = true).assertIsDisplayed()
    }

    @Test
    fun authorizationStatesExposeActionableSemantics() {
        lateinit var show: (AuthState) -> Unit
        composeRule.setContent {
            var uiState by remember { mutableStateOf(AuthUiState(AuthState.Initializing)) }
            show = { uiState = AuthUiState(it) }
            AuthWizardScreen(uiState, AuthCallbacks())
        }
        val states = listOf(
            AuthState.Starting to "正在连接 Telegram…",
            AuthState.Initializing to "正在安全初始化…",
            AuthState.AwaitingPhoneNumber to "输入手机号",
            AuthState.PremiumPurchaseRequired(7) to "7 天 Premium",
            AuthState.AwaitingEmailAddress(true, false) to "Apple ID",
            AuthState.AwaitingEmailCode("a***@b.com", 6) to "输入邮箱验证码",
            AuthState.AwaitingCode("+86***", 5, 30) to "输入验证码",
            AuthState.AwaitingOtherDeviceConfirmation("tg://login?token=redacted") to "不显示原始确认链接",
            AuthState.AwaitingRegistration("条款", 16, true) to "创建 Telegram 账号",
            AuthState.AwaitingPassword("hint", false) to "输入两步验证密码",
            AuthState.Ready to "账号已连接",
            AuthState.LoggingOut to "正在退出…",
            AuthState.Closing to "正在安全关闭…",
            AuthState.Closed to "Telegram 连接已关闭。",
            AuthState.Unsupported("future") to "暂不受支持",
        )
        states.forEach { (state, expectedText) ->
            composeRule.runOnIdle { show(state) }
            composeRule.onNodeWithText(expectedText, substring = true).assertIsDisplayed()
        }
    }

    @Test
    fun pendingSharedLinkExplainsThatLoginWillContinueThePreview() {
        composeRule.setContent {
            AuthWizardScreen(
                AuthUiState(AuthState.AwaitingPhoneNumber),
                AuthCallbacks(),
                sharedLinkPending = true,
            )
        }

        composeRule.onNodeWithText("消息链接已收到").assertIsDisplayed()
        composeRule.onNodeWithText("已在本机加密保留", substring = true).assertIsDisplayed()
        composeRule.onNodeWithText("无需重新分享", substring = true).assertIsDisplayed()
    }

    @Test
    fun resendProxyAndRestartClearSensitiveInputBeforeLeaving() {
        val sensitiveInputs = AuthSensitiveInputViewModel()
        var proxyOpened = 0
        var resent = 0
        var restarted = 0
        composeRule.setContent {
            AuthWizardScreen(
                AuthUiState(AuthState.AwaitingCode("+86***", 5, 0)),
                AuthCallbacks(
                    onResendCode = { resent++ },
                    onOpenProxy = { proxyOpened++ },
                    onRestartLogin = { restarted++ },
                ),
                sensitiveInputs = sensitiveInputs,
            )
        }

        composeRule.onNodeWithText("验证码").performTextInput("11111")
        composeRule.onNodeWithText("重新发送验证码").performClick()
        assertEquals(1, resent)
        assertEquals("", sensitiveInputs.valueFor(AuthSensitiveStep.TELEGRAM_CODE))

        composeRule.onNodeWithText("验证码").performTextInput("22222")
        composeRule.onNodeWithText("网络与代理").performClick()
        assertEquals(1, proxyOpened)
        assertEquals("", sensitiveInputs.valueFor(AuthSensitiveStep.TELEGRAM_CODE))

        composeRule.onNodeWithText("验证码").performTextInput("33333")
        composeRule.onNodeWithText("更换手机号 / 重新开始登录").performClick()
        composeRule.onNodeWithText("确认重新登录").performClick()
        assertEquals(1, restarted)
        assertEquals("", sensitiveInputs.valueFor(AuthSensitiveStep.TELEGRAM_CODE))
    }
}
