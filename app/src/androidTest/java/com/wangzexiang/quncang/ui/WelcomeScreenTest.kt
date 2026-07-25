package com.wangzexiang.quncang.ui

import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.wangzexiang.quncang.telegram.api.AuthState
import com.wangzexiang.quncang.telegram.tdlib.AuthUiState
import org.junit.Rule
import org.junit.Assert.assertEquals
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class WelcomeScreenTest {
    @get:Rule
    val composeRule = createComposeRule()

    @Test
    fun missingBuildCredentialsShowsConfigurationHelpInsteadOfCrashing() {
        composeRule.setContent { ArchiverApp(credentialsConfigured = false) }

        composeRule.onNodeWithText("需要完成一次开发者配置").assertIsDisplayed()
        composeRule.onNodeWithText("telegram.api_id=你的数字 ID", substring = true).assertIsDisplayed()
        composeRule.onNodeWithText("TELEGRAM_API_ID", substring = true).assertIsDisplayed()
    }

    @Test
    fun configuredEntryShowsTheSimpleThreeStepGuide() {
        composeRule.setContent {
            ArchiverApp(credentialsConfigured = true) {
                AuthWizardScreen(AuthUiState(AuthState.AwaitingPhoneNumber), AuthCallbacks())
            }
        }

        composeRule.onNodeWithText("登录 Telegram").assertIsDisplayed()
        composeRule.onNodeWithText("输入手机号").assertIsDisplayed()
    }

    @Test
    fun welcomePrioritizesTheEasiestSavePathPrivacyAndProxyRecovery() {
        var continued = 0
        var proxy = 0
        composeRule.setContent {
            WelcomeScreen(onContinue = { continued++ }, onProxy = { proxy++ })
        }

        composeRule.onNodeWithText("把群聊，留在自己手里。", substring = true).assertIsDisplayed()
        composeRule.onNodeWithText("可以保存一条消息", substring = true).assertIsDisplayed()
        composeRule.onNodeWithText("保存整个群聊", substring = true).assertIsDisplayed()
        composeRule.onNodeWithText("最省事的方法").assertIsDisplayed()
        composeRule.onNodeWithText("选择“群藏”", substring = true).assertIsDisplayed()
        composeRule.onNodeWithText("只保存在这部手机", substring = true).assertIsDisplayed()
        composeRule.onNodeWithText("开始保存").performClick()
        composeRule.onNodeWithText("Telegram 连不上？").performClick()
        assertEquals(1, continued)
        assertEquals(1, proxy)
    }

    @Test
    fun pendingShareIsExplainedAsRecoverableOnWelcome() {
        composeRule.setContent { WelcomeScreen(sharedLinkPending = true) }

        composeRule.onNodeWithText("已收到 Telegram 分享").assertIsDisplayed()
        composeRule.onNodeWithText("已在本机加密保留", substring = true).assertIsDisplayed()
        composeRule.onNodeWithText("无需重新分享", substring = true).assertIsDisplayed()
    }
}
