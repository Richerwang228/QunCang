package com.wangzexiang.quncang.ui.probe

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performTextInput
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.wangzexiang.quncang.integrity.MediaStructureKind
import com.wangzexiang.quncang.integrity.MediaVerification
import com.wangzexiang.quncang.integrity.ProbeOutcome
import com.wangzexiang.quncang.integrity.ProbeOutcomeStatus
import com.wangzexiang.quncang.integrity.ProbeSampleKind
import com.wangzexiang.quncang.integrity.ProbeStage
import com.wangzexiang.quncang.integrity.StructuralMediaVerification
import com.wangzexiang.quncang.probe.ProbeEvidence
import com.wangzexiang.quncang.probe.ProbeRecord
import com.wangzexiang.quncang.probe.ProbeRequest
import com.wangzexiang.quncang.probe.ProbeUiState
import com.wangzexiang.quncang.probe.StoredProbeFile
import com.wangzexiang.quncang.probe.TELEGRAM_LINK_INPUT_REJECTED_MESSAGE
import com.wangzexiang.quncang.probe.TelegramMessageReference
import com.wangzexiang.quncang.probe.TelegramMessageLinkParser
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class ProbeScreenTest {
    @get:Rule
    val composeRule = createComposeRule()

    @Test
    fun advancedUserCanPasteLinkChooseSampleAndStart() {
        val started = AtomicBoolean(false)
        composeRule.setContent {
            var state by remember { mutableStateOf(ProbeUiState()) }
            ProbeScreen(
                state,
                ProbeCallbacks(
                    onLinkChange = { state = state.copy(messageLink = it) },
                    onKindSelected = { state = state.copy(selectedKind = it) },
                    onRun = { started.set(true) },
                ),
                displayMode = ProbeDisplayMode.ADVANCED,
            )
        }

        composeRule.onNodeWithText("Telegram 消息链接").performTextInput("https://t.me/c/123/456")
        composeRule.onNodeWithText("支持人员：查看技术详情").performScrollTo().performClick()
        composeRule.onNodeWithText("大视频").performScrollTo().performClick()
        composeRule.onNodeWithText("下载并检查这个样本").performScrollTo().performClick()
        assertTrue(started.get())
    }

    @Test
    fun ordinaryModeExplainsOneCheckAndHidesDeveloperControls() {
        val selectedStage = AtomicReference<ProbeStage?>(null)
        composeRule.setContent {
            ProbeScreen(
                ProbeUiState(),
                ProbeCallbacks(onStageSelected = selectedStage::set),
            )
        }

        composeRule.onNodeWithText("保存兼容性检查").assertIsDisplayed()
        composeRule.onNodeWithText("先确认这类内容能完整保存").assertIsDisplayed()
        composeRule.onNodeWithText("粘贴消息链接并检查").assertIsDisplayed()
        composeRule.onNodeWithText("如何复制消息链接？").assertIsDisplayed()
        composeRule.onNodeWithText("选择检查步骤", substring = true).assertDoesNotExist()
        composeRule.onNodeWithText("选择样本类型", substring = true).assertDoesNotExist()
        composeRule.onNodeWithText("基础环境检查").assertDoesNotExist()
        composeRule.onNodeWithText("大视频").assertDoesNotExist()
        composeRule.waitUntil(2_000) { selectedStage.get() == ProbeStage.S2_PROTECTED_DOWNLOAD }
    }

    @Test
    fun advancedModeKeepsFullDiagnosticPath() {
        composeRule.setContent {
            ProbeScreen(
                ProbeUiState(),
                ProbeCallbacks(),
                displayMode = ProbeDisplayMode.ADVANCED,
            )
        }

        composeRule.onNodeWithText("完整兼容性诊断").assertIsDisplayed()
        composeRule.onNodeWithText("1. 选择检查步骤").assertDoesNotExist()
        composeRule.onNodeWithText("支持人员：查看技术详情").performScrollTo().performClick()
        composeRule.onNodeWithText("1. 选择检查步骤").performScrollTo().assertIsDisplayed()
        composeRule.onNodeWithText("2. 选择样本类型").performScrollTo().assertIsDisplayed()
        composeRule.onNodeWithText("基础环境检查").performScrollTo().assertIsDisplayed()
    }

    @Test
    fun oversizedPasteIsClearedAndExplainedWithoutForwardingTheText() {
        val received = AtomicReference<String?>(null)
        composeRule.setContent {
            ProbeScreen(
                ProbeUiState(),
                ProbeCallbacks(onLinkChange = received::set),
            )
        }

        composeRule.onNodeWithText("Telegram 消息链接").performTextInput(
            "x".repeat(TelegramMessageLinkParser.MAX_INPUT_CHARACTERS + 1),
        )

        composeRule.onNodeWithText(TELEGRAM_LINK_INPUT_REJECTED_MESSAGE).assertIsDisplayed()
        assertEquals("", received.get())
    }

    @Test
    fun offlineConfirmationExplainsManualStepsAndEnablesDecisionOnlyOffline() {
        val stored = StoredProbeFile("content://downloads/1", "sample.mp4", "video/mp4", 10)
        val verification = MediaVerification(
            10,
            "a".repeat(64),
            10,
            StructuralMediaVerification(MediaStructureKind.VIDEO, true),
        )
        val record = ProbeRecord(
            id = 1,
            sampleKind = ProbeSampleKind.LARGE_VIDEO,
            stage = ProbeStage.S2_PROTECTED_DOWNLOAD,
            coldStateConfirmed = false,
            canonicalIdentity = "canonical",
            outcome = ProbeOutcome(
                sampleKind = ProbeSampleKind.LARGE_VIDEO,
                stage = ProbeStage.S2_PROTECTED_DOWNLOAD,
                status = ProbeOutcomeStatus.INCONCLUSIVE,
                hasProtectedContent = true,
                requestAccepted = true,
                downloadCompleted = true,
                originalFileSelected = true,
                mediaParsed = true,
                verification = verification,
            ),
            evidence = ProbeEvidence(
                protectedContent = true,
                canBeSaved = false,
                declaredSize = 10,
                downloadedSize = 10,
                mediaSummary = "video",
                storedFile = stored,
                sourceVerification = verification,
                verification = verification,
                sourceMatchesTarget = true,
                originalFileSelected = true,
                mediaParsed = true,
                telegramFileCount = 1,
                isDownloadingCompleted = true,
                downloadTrace = emptyList(),
            ),
            viewerOpenState = com.wangzexiang.quncang.probe.ViewerOpenState.FIRST_LAUNCHED,
        )
        composeRule.setContent {
            ProbeScreen(
                ProbeUiState(
                    records = listOf(record),
                    pendingOfflineRecordId = 1,
                    isOnline = false,
                ),
                ProbeCallbacks(),
                displayMode = ProbeDisplayMode.ADVANCED,
            )
        }

        composeRule.onNodeWithText("断网人工确认", substring = true)
            .performScrollTo()
            .assertIsDisplayed()
        composeRule.onNodeWithText("已断网，可开始验证", substring = true)
            .performScrollTo()
            .assertIsDisplayed()
        composeRule.onNodeWithText("可正常打开").performScrollTo().assertIsEnabled()
        composeRule.onNodeWithText("无法打开").performScrollTo().assertIsEnabled()
    }
}
