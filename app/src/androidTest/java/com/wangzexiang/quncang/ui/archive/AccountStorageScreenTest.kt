package com.wangzexiang.quncang.ui.archive

import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import com.wangzexiang.quncang.ui.theme.ArchiverTheme
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import com.wangzexiang.quncang.jobs.model.NetworkPolicy
import com.wangzexiang.quncang.settings.ArchiveDownloadPreferences
import com.wangzexiang.quncang.settings.ArchiveDownloadConditionsSection

class AccountStorageScreenTest {
    @get:Rule val compose = createComposeRule()

    @Test
    fun dangerousOperationsExplainScopeAndRequireConfirmation() {
        var logout = 0
        var clearLocal = 0
        compose.setContent {
            ArchiverTheme {
                AccountStorageScreen({}, { logout++ }, { clearLocal++ }, {})
            }
        }

        compose.onNodeWithText("仅清除本机账号数据").performScrollTo().performClick()
        compose.onNodeWithText("确认清除本机数据？").assertIsDisplayed()
        compose.onNodeWithText("取消").performClick()
        assertEquals(0, clearLocal)

        compose.onNodeWithText("退出 Telegram 登录").performScrollTo().performClick()
        compose.onNodeWithText("确认退出 Telegram？").assertIsDisplayed()
        compose.onNodeWithText("确认退出").performClick()
        assertEquals(1, logout)
        assertEquals(0, clearLocal)

        compose.onNodeWithText("仅清除本机账号数据").performScrollTo().performClick()
        compose.onNodeWithText("确认仅清本机").performClick()
        assertEquals(1, clearLocal)
        assertEquals(1, logout)
    }

    @Test
    fun fullDiagnosticIsAvailableOnlyAsAnAdvancedTool() {
        var opened = 0
        compose.setContent {
            ArchiverTheme {
                AccountStorageScreen({}, {}, {}, {}, onAdvancedDiagnostics = { opened++ })
            }
        }

        compose.onNodeWithText("打开问题诊断").assertDoesNotExist()
        compose.onNodeWithText("群藏 ", substring = true).performScrollTo()
        repeat(7) {
            compose.onNodeWithText("群藏 ", substring = true).performClick()
        }
        compose.onNodeWithText("支持人员工具").performScrollTo().assertIsDisplayed()
        compose.onNodeWithText("打开问题诊断").performScrollTo().performClick()
        assertEquals(1, opened)
    }

    @Test
    fun savingStartsFromHomeInsteadOfSettings() {
        compose.setContent {
            ArchiverTheme {
                AccountStorageScreen({}, {}, {}, {})
            }
        }

        compose.onNodeWithText("从首页开始保存群聊", substring = true).assertIsDisplayed()
        compose.onNodeWithText("保存一个群聊").assertDoesNotExist()
    }

    @Test
    fun downloadConditionsUsePlainLanguageAndWholeRowsToggle() {
        var saved: ArchiveDownloadPreferences? = null
        compose.setContent {
            ArchiverTheme {
                ArchiveDownloadConditionsSection(
                    ArchiveDownloadPreferences(NetworkPolicy.UNMETERED, requiresCharging = true),
                    onValueChange = { saved = it },
                )
            }
        }

        compose.onNodeWithText("保存群聊时的下载条件").assertIsDisplayed()
        compose.onNodeWithText("只在 Wi-Fi 下下载（推荐）").performClick()
        assertEquals(
            ArchiveDownloadPreferences(NetworkPolicy.ANY, requiresCharging = true),
            saved,
        )
        compose.onNodeWithText(
            "快速保存会立即进行；正在运行和已暂停的任务不会改变。",
            substring = true,
        ).assertIsDisplayed()
        compose.onNodeWithText("UNMETERED").assertDoesNotExist()
        compose.onNodeWithText("能力检测").assertDoesNotExist()
    }
}
