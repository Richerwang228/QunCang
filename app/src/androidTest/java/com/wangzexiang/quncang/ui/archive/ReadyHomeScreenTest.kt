package com.wangzexiang.quncang.ui.archive

import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.assertCountEquals
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test

class ReadyHomeScreenTest {
    @get:Rule val compose = createComposeRule()

    @Test
    fun homePrioritizesConsumerActionsAndHidesCapabilityProbe() {
        var archiveStarts = 0
        var quickSaves = 0
        compose.setContent {
            ReadyHomeScreen(
                onStartArchive = { archiveStarts++ },
                onQuickSave = { quickSaves++ },
                onLogOut = {},
            )
        }

        compose.onNodeWithText("快速保存").assertIsDisplayed().performClick()
        compose.onNodeWithText("保存一条消息里的照片、视频或文件", substring = true).assertIsDisplayed()
        compose.onNodeWithText("保存一个群聊").assertIsDisplayed().performClick()
        compose.onNodeWithText("查看保存记录").performScrollTo().assertIsDisplayed()
        compose.onNodeWithText("能力检测").assertDoesNotExist()
        compose.onAllNodesWithText("归档", substring = true).assertCountEquals(0)
        assertEquals(1, archiveStarts)
        assertEquals(1, quickSaves)
    }

    @Test fun diagnosticsStayHiddenUntilVersionIsTappedSevenTimes() {
        compose.setContent { AccountStorageScreen(
            onBack = {}, onLogOut = {}, onClearLocal = {}, onClearTemp = {},
        ) }

        compose.onNodeWithText("打开问题诊断").assertDoesNotExist()
        compose.onNodeWithText("群藏 ", substring = true).performScrollTo()
        repeat(7) { compose.onNodeWithText("群藏 ", substring = true).performClick() }
        compose.onNodeWithText("打开问题诊断").performScrollTo().assertIsDisplayed()
    }
}
