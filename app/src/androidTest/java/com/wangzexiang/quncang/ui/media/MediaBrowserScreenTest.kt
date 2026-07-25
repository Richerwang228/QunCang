package com.wangzexiang.quncang.ui.media

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.width
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.getUnclippedBoundsInRoot
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onAllNodesWithContentDescription
import androidx.compose.ui.test.onAllNodesWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.assert
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.dp
import com.wangzexiang.quncang.telegram.api.ChatKind
import com.wangzexiang.quncang.telegram.api.ChatSummary
import com.wangzexiang.quncang.telegram.api.MediaBrowserItem
import com.wangzexiang.quncang.telegram.api.MediaBrowserKey
import com.wangzexiang.quncang.telegram.api.QuickSaveMediaKind
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test

class MediaBrowserScreenTest {
    @get:Rule val compose = createComposeRule()

    @Test fun pickerUsesPlainLanguageAndOpensChosenGroup() {
        var chosen: ChatSummary? = null
        val chat = chat()
        compose.setContent { MaterialTheme { MediaBrowserScreen(listOf(chat), MediaBrowserUiState(), onChat = { chosen = it }) } }

        compose.onNodeWithText("选择要浏览的群聊。只读取最近媒体，不会扫描手机相册。").assertIsDisplayed()
        compose.onNodeWithText("家人群").performClick()
        assertEquals(chat, chosen)
    }

    @Test fun emptyPickerOffersRealRefreshAndReturnActions() {
        var refreshes = 0
        var backs = 0
        compose.setContent { MaterialTheme { MediaBrowserScreen(
            emptyList(), MediaBrowserUiState(),
            onRefreshChats = { refreshes++ }, onBack = { backs++ },
        ) } }

        compose.onNodeWithText("重新读取群聊").performClick()
        compose.onNodeWithText("返回首页").performClick()
        assertEquals(1, refreshes)
        assertEquals(1, backs)
    }

    @Test fun mediaErrorIsAssertiveForTalkBack() {
        val message = "网络暂时中断"
        compose.setContent { MaterialTheme { MediaBrowserScreen(
            emptyList(), MediaBrowserUiState(selectedChat = chat(), error = message),
        ) } }
        compose.onNodeWithText(message)
            .assert(SemanticsMatcher.expectValue(SemanticsProperties.Error, message))
            .assert(SemanticsMatcher.expectValue(
                SemanticsProperties.LiveRegion,
                androidx.compose.ui.semantics.LiveRegionMode.Assertive,
            ))
    }

    @Test fun mediaUsesThreeColumnsAndSelectionIsNotColorOnly() {
        val items = listOf(item(1), item(2), item(3))
        compose.setContent {
            MaterialTheme {
                MediaBrowserScreen(emptyList(), MediaBrowserUiState(selectedChat = chat(), items = items, selected = setOf(items[0].key)))
            }
        }

        compose.onNodeWithText("✓ 已选").assertIsDisplayed()
        val nodes = compose.onAllNodesWithTag("media-cell")
        assertEquals(3, nodes.fetchSemanticsNodes().size)
        val tops = (0..2).map { nodes[it].getUnclippedBoundsInRoot().top }
        assertEquals(1, tops.distinct().size)
        compose.onNodeWithText("已选择 1 / 100 项").assertIsDisplayed()
    }

    @Test fun paginationErrorKeepsGridAndOffersInPlaceRetry() {
        var retries = 0
        compose.setContent {
            MaterialTheme {
                MediaBrowserScreen(
                    emptyList(),
                    MediaBrowserUiState(selectedChat = chat(), items = listOf(item(1)), error = "下一页暂时读取失败，已选内容仍保留。"),
                    onRetry = { retries++ },
                )
            }
        }
        compose.onAllNodesWithTag("media-cell")[0].assertIsDisplayed()
        compose.onNodeWithText("重试").performClick()
        assertEquals(1, retries)
    }

    @Test fun controlsRemainAvailableAtTwoHundredPercentText() {
        compose.setContent {
            CompositionLocalProvider(LocalDensity provides Density(1f, 2f)) {
                Box(Modifier.width(360.dp)) {
                    MaterialTheme {
                        MediaBrowserScreen(
                            emptyList(),
                            MediaBrowserUiState(selectedChat = chat(), items = listOf(item(1, album = 8), item(2), item(3))),
                        )
                    }
                }
            }
        }
        compose.onNodeWithText("全部").assertIsDisplayed()
        compose.onAllNodesWithContentDescription("相册 1 项", substring = true)[0].assertIsDisplayed()
        compose.onNodeWithText("查看相册 1项").assertIsDisplayed()
        compose.onNodeWithText("保存 0 项").assertIsDisplayed()
        val nodes = compose.onAllNodesWithTag("media-cell")
        val tops = (0..2).map { nodes[it].getUnclippedBoundsInRoot().top }
        assertEquals(tops[0], tops[1])
        assertTrue(tops[2] > tops[1])
    }

    @Test fun itemPreviewAndAlbumDetailsExplainThatOriginalIsNotDownloaded() {
        val albumItem = item(1, album = 8).copy(albumComplete = false)
        var views = 0
        var selections = 0
        compose.setContent { MaterialTheme { MediaBrowserScreen(
            emptyList(), MediaBrowserUiState(selectedChat = chat(), items = listOf(albumItem)),
            onViewAlbum = { views++ }, onToggleAlbum = { selections++ },
        ) } }
        compose.onAllNodesWithTag("media-cell")[0].performClick()
        compose.onNodeWithText("图片预览").assertIsDisplayed()
        compose.onNodeWithText("仅加载适配预览，不会自动下载原文件。").assertIsDisplayed()
        compose.onNodeWithText("关闭").performClick()
        compose.onNodeWithText("查看相册", substring = true).performClick()
        compose.onNodeWithText("相册详情").assertIsDisplayed()
        compose.onNodeWithText("暂不提供整组选项", substring = true).assertIsDisplayed()
        assertEquals(1, views)
        assertEquals(0, selections)
    }

    @Test fun childActionsExposeCompleteTalkBackDescriptionsAndAlbumSelectionIsExplicit() {
        val albumItem = item(1, album = 8)
        var groupSelections = 0
        compose.setContent { MaterialTheme { MediaBrowserScreen(
            emptyList(), MediaBrowserUiState(selectedChat = chat(), items = listOf(albumItem)),
            onToggleAlbum = { groupSelections++ },
        ) } }
        compose.onAllNodesWithContentDescription(
            "选择，图片，2025-07-18，发送者 小王", substring = false,
        )[0].assertIsDisplayed()
        compose.onAllNodesWithContentDescription("查看相册，共 1 项", substring = false)[0].performClick()
        assertEquals(0, groupSelections)
        compose.onAllNodesWithContentDescription("选择整组相册，共 1 项", substring = false)[0].performClick()
        assertEquals(1, groupSelections)
    }

    private fun chat() = ChatSummary(-1001, "家人群", ChatKind.SUPERGROUP, false, null, null, emptyList())
    private fun item(id: Long, album: Long = 0) = MediaBrowserItem(
        MediaBrowserKey(-1001, id), QuickSaveMediaKind.PHOTO, 1_752_787_200, "小王", album, 1,
        albumComplete = album != 0L, thumbnail = null,
    )
}
