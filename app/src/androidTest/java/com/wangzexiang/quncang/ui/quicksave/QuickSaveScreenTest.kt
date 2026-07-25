package com.wangzexiang.quncang.ui.quicksave

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.material3.MaterialTheme
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.width
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.dp
import androidx.compose.ui.Modifier
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsOff
import androidx.compose.ui.test.assertIsOn
import androidx.compose.ui.test.assert
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.onRoot
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performTextInput
import com.wangzexiang.quncang.telegram.api.FormattedMessageText
import com.wangzexiang.quncang.telegram.api.QuickSaveMediaItem
import com.wangzexiang.quncang.telegram.api.QuickSaveMediaKind
import com.wangzexiang.quncang.telegram.api.QuickSaveMessageIdentity
import com.wangzexiang.quncang.telegram.api.TelegramFileSnapshot
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test

class QuickSaveScreenTest {
    @get:Rule val compose = createComposeRule()

    @Test fun shortestTelegramShareJourneyIsVisibleBeforeManualPaste() {
        compose.setContent { QuickSaveScreen(QuickSaveUiState(), QuickSaveCallbacks()) }

        compose.onNodeWithText("最快用法：", substring = true).assertIsDisplayed()
        compose.onNodeWithText("选择“群藏”", substring = true).assertIsDisplayed()
        compose.onNodeWithText("也可以在下方手动粘贴", substring = true).assertIsDisplayed()
    }

    @Test fun manualPasteHelpExplainsHowToCopyALinkWithoutTechnicalPaths() {
        compose.setContent { QuickSaveScreen(QuickSaveUiState(), QuickSaveCallbacks()) }

        compose.onNodeWithText("如何复制消息链接").performClick()
        compose.onNodeWithText("在 Telegram 中长按要保存的消息", substring = true).assertIsDisplayed()
        compose.onNodeWithText("直接点“分享”并选择“群藏”", substring = true).assertIsDisplayed()
    }

    @Test fun pastePreviewSelectAndSaveJourneyUsesPlainLanguage() {
        var previewCalls = 0
        var saveCalls = 0
        compose.setContent {
            var state by remember { mutableStateOf(QuickSaveUiState()) }
            QuickSaveScreen(
                state = state,
                callbacks = QuickSaveCallbacks(
                    onLinkChange = { state = state.copy(link = it) },
                    onPreview = {
                        previewCalls++
                        val items = listOf(item(1), item(2, QuickSaveMediaKind.VIDEO))
                        state = state.copy(
                            items = items,
                            selected = setOf(items.first().key),
                            requestedItem = items.first().key,
                            isAlbum = true,
                        )
                    },
                    onToggle = { key ->
                        state = state.copy(selected = state.selected.toMutableSet().apply {
                            if (!add(key)) remove(key)
                        })
                    },
                    onSave = { saveCalls++ },
                ),
            )
        }

        compose.onNodeWithText("Telegram 消息链接").performTextInput("https://t.me/c/123/456")
        compose.onNodeWithText("查看可保存内容").performClick()
        compose.onNodeWithText("找到 2 项内容").assertIsDisplayed()
        compose.onNodeWithText("保存整个相册").assertIsDisplayed()
        compose.onNodeWithText("图片 1", substring = true).performClick()
        compose.onNodeWithText("视频 2").performClick()
        compose.onNodeWithText("保存选中的 1 项").performClick()
        assertEquals(1, previewCalls)
        assertEquals(1, saveCalls)
    }

    @Test fun protectedContentExplainsAutomaticCheckAndStillOffersSave() {
        var saves = 0
        val protected = item(1, protected = true)
        compose.setContent {
            QuickSaveScreen(
                QuickSaveUiState(
                    items = listOf(protected),
                    selected = setOf(protected.key),
                    compatibilityRequired = true,
                ),
                QuickSaveCallbacks(onSave = { saves++ }),
            )
        }

        compose.onNodeWithText("将自动检查内容完整性").assertIsDisplayed()
        compose.onNodeWithText("自动检查并保存 1 项").performClick()
        assertEquals(1, saves)
    }

    @Test fun albumActionHasExplicitWholeAlbumAndSingleItemSemantics() {
        val items = listOf(item(1), item(2))
        compose.setContent {
            var state by remember {
                mutableStateOf(
                    QuickSaveUiState(
                        items = items,
                        selected = setOf(items[1].key),
                        requestedItem = items[1].key,
                        isAlbum = true,
                    ),
                )
            }
            QuickSaveScreen(
                state,
                QuickSaveCallbacks(onAlbumSelectionAction = {
                    state = if (state.selectedCount == state.items.size) {
                        state.copy(selected = setOf(requireNotNull(state.requestedItem)))
                    } else {
                        state.copy(selected = state.items.mapTo(linkedSetOf()) { it.key })
                    }
                }),
            )
        }

        compose.onNodeWithText("保存整个相册").performClick()
        compose.onNodeWithText("只保存这一项").performClick()
        compose.onNodeWithText("保存整个相册").assertIsDisplayed()
    }

    @Test fun albumActionAndMediaRowsRemainUsableAtTwoHundredPercentText() {
        val items = listOf(item(1), item(2))
        compose.setContent {
            CompositionLocalProvider(LocalDensity provides Density(density = 1f, fontScale = 2f)) {
                Box(Modifier.width(240.dp)) {
                    MaterialTheme {
                        QuickSaveScreen(
                            QuickSaveUiState(
                                items = items,
                                selected = setOf(items.first().key),
                                requestedItem = items.first().key,
                                isAlbum = true,
                            ),
                            QuickSaveCallbacks(),
                        )
                    }
                }
            }
        }

        compose.onNodeWithText("保存整个相册").assertIsDisplayed()
        compose.onNodeWithText("图片 1", substring = true).assertIsDisplayed()
        compose.onNodeWithText("图片 2", substring = true).assertIsDisplayed()
    }

    @Test fun albumItemsShowLinkTargetDateAndCaptionSummary() {
        val target = item(
            id = 8,
            caption = "这是一段相册说明",
            sentAtEpochSeconds = 1_752_787_200L,
        )
        compose.setContent {
            QuickSaveScreen(
                QuickSaveUiState(
                    items = listOf(target, item(9)),
                    selected = setOf(target.key),
                    requestedItem = target.key,
                    isAlbum = true,
                ),
                QuickSaveCallbacks(),
            )
        }

        compose.onNodeWithText("图片 1 · 链接指向").assertIsDisplayed()
        compose.onNodeWithText("发送日期：", substring = true).assertIsDisplayed()
        compose.onNodeWithText("说明：这是一段相册说明").assertIsDisplayed()
    }

    @Test fun errorMessageIsAssertiveAndExposesAccessibilityError() {
        val message = "暂时无法创建保存任务，请稍后重试。"
        compose.setContent {
            QuickSaveScreen(
                QuickSaveUiState(
                    message = message,
                    messageSeverity = QuickSaveMessageSeverity.ERROR,
                ),
                QuickSaveCallbacks(),
            )
        }

        compose.onNodeWithText(message)
            .assert(SemanticsMatcher.expectValue(SemanticsProperties.Error, message))
            .assert(
                SemanticsMatcher.expectValue(
                    SemanticsProperties.LiveRegion,
                    androidx.compose.ui.semantics.LiveRegionMode.Assertive,
                ),
            )
    }

    @Test fun mediaRowsExposeTheirSelectedState() {
        val first = item(1)
        val second = item(2)
        compose.setContent {
            QuickSaveScreen(
                QuickSaveUiState(items = listOf(first, second), selected = setOf(first.key)),
                QuickSaveCallbacks(),
            )
        }

        compose.onNodeWithText("图片 1").assertIsOn()
        compose.onNodeWithText("图片 2").assertIsOff()
    }

    @Test fun emptySelectionExplainsWhatToDoInsteadOfOnlyDisablingSave() {
        val first = item(1)
        compose.setContent {
            QuickSaveScreen(
                QuickSaveUiState(items = listOf(first), selected = emptySet()),
                QuickSaveCallbacks(),
            )
        }

        compose.waitForIdle()
        val promptBounds = compose.onNodeWithText("查看内容后，请至少选择一项要保存的内容。")
            .fetchSemanticsNode().boundsInRoot
        val rootBounds = compose.onRoot().fetchSemanticsNode().boundsInRoot
        assertTrue(
            "Selection prompt must be inside the visible screen: prompt=$promptBounds root=$rootBounds",
            promptBounds.left >= rootBounds.left && promptBounds.top >= rootBounds.top &&
                promptBounds.right <= rootBounds.right && promptBounds.bottom <= rootBounds.bottom,
        )
    }

    @Test fun multipleQueuedSharesExplainEncryptedFifoProcessing() {
        compose.setContent {
            QuickSaveScreen(
                state = QuickSaveUiState(isPreviewing = true),
                callbacks = QuickSaveCallbacks(),
                queuedShare = true,
                queuedShareCount = 3,
            )
        }

        compose.onNodeWithText("还有 3 条分享已加密排队，将按收到顺序逐条打开。")
            .assertIsDisplayed()
    }

    @Test fun visibleCancelRequiresConfirmationBeforeStoppingBusyOperation() {
        var cancels = 0
        compose.setContent {
            QuickSaveScreen(
                QuickSaveUiState(isPreviewing = true),
                QuickSaveCallbacks(onCancel = { cancels++ }),
            )
        }

        compose.onNodeWithText("取消当前操作").performClick()
        compose.onNodeWithText("取消当前操作？").assertIsDisplayed()
        assertEquals(0, cancels)
        compose.onNodeWithText("确认取消").performClick()
        assertEquals(1, cancels)
    }

    private fun item(
        id: Long,
        kind: QuickSaveMediaKind = QuickSaveMediaKind.PHOTO,
        protected: Boolean = false,
        caption: String = "",
        sentAtEpochSeconds: Long? = null,
    ) = QuickSaveMediaItem(
        QuickSaveMessageIdentity(-100, id),
        0,
        kind,
        TelegramFileSnapshot(id.toInt() + 10, 100, 100, "", true, false, false, 0),
        if (kind == QuickSaveMediaKind.VIDEO) "video/mp4" else "image/jpeg",
        null,
        100,
        100,
        if (kind == QuickSaveMediaKind.VIDEO) 2 else null,
        FormattedMessageText(caption),
        protected,
        !protected,
        sentAtEpochSeconds,
    )
}
