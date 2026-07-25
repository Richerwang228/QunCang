package com.wangzexiang.quncang.ui.archive

import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.assertIsSelected
import androidx.compose.ui.test.assertCountEquals
import androidx.compose.ui.test.assert
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.hasContentDescription
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.unit.Density
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.wangzexiang.quncang.probe.PendingProtectedMediaProbeGateway
import com.wangzexiang.quncang.telegram.api.ChatKind
import com.wangzexiang.quncang.telegram.api.ChatListKind
import com.wangzexiang.quncang.telegram.api.ChatPosition
import com.wangzexiang.quncang.telegram.api.ChatSearchResult
import com.wangzexiang.quncang.telegram.api.ChatSummary
import com.wangzexiang.quncang.telegram.api.CurrentMember
import com.wangzexiang.quncang.telegram.api.CurrentMemberDirectory
import com.wangzexiang.quncang.telegram.api.HistoricalSenderScanRequest
import com.wangzexiang.quncang.telegram.api.MemberCoverage
import com.wangzexiang.quncang.telegram.api.MemberCoverageReason
import com.wangzexiang.quncang.telegram.api.MemberStatus
import com.wangzexiang.quncang.telegram.api.SenderIdentityKind
import com.wangzexiang.quncang.telegram.api.SenderIdentitySnapshot
import com.wangzexiang.quncang.telegram.api.SenderIdentityState
import com.wangzexiang.quncang.telegram.api.SenderRef
import com.wangzexiang.quncang.telegram.api.SenderScanPage
import com.wangzexiang.quncang.telegram.api.TelegramChatService
import com.wangzexiang.quncang.jobs.MessageScanSummary
import com.wangzexiang.quncang.jobs.model.JobState
import com.wangzexiang.quncang.storage.ByteCount
import com.wangzexiang.quncang.storage.OutputMode
import com.wangzexiang.quncang.storage.SizedBytes
import com.wangzexiang.quncang.storage.SpaceEstimateInput
import com.wangzexiang.quncang.storage.SpaceEstimator
import com.wangzexiang.quncang.storage.SpaceReadiness
import com.wangzexiang.quncang.storage.SpaceReadinessStatus
import com.wangzexiang.quncang.storage.VolumeRelationship
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.emptyFlow
import org.junit.Rule
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class ArchiveSetupJourneyTest {
    @get:Rule val composeRule = createComposeRule()

    @Test
    fun ordinaryUserStartsArchiveConfirmsChatAndSeesResolvedSender() {
        val service = JourneyChatService()
        val viewModel = ArchiveSetupViewModel(service, MemoryCheckpointStore(), "journey-account")
        composeRule.setContent {
            val density = LocalDensity.current
            CompositionLocalProvider(LocalDensity provides Density(density.density, fontScale = 2f)) {
                ReadyArchiveNavigation(viewModel, PendingProtectedMediaProbeGateway, onLogOut = {})
            }
        }

        composeRule.onNodeWithText("保存一个群聊").performClick()
        composeRule.onNodeWithText("家庭群").assertIsDisplayed().performClick()
        composeRule.onNodeWithText("继续选择发送者").performClick()
        composeRule.waitForIdle()
        composeRule.onNodeWithText("当前成员").assertIsDisplayed()
        composeRule.onNodeWithText("小王").assertIsDisplayed()
        composeRule.onNodeWithText("ID 尾号", substring = true).assertDoesNotExist()
        composeRule.onNodeWithText("个人账号", substring = true).assertDoesNotExist()
        composeRule.onNodeWithText("小王").performClick()
        composeRule.onNodeWithText("下一步：设置范围").assertIsDisplayed().performClick()
        composeRule.onNodeWithText("选择要保存的内容").assertIsDisplayed()
        composeRule.onNodeWithText("最近 30 天").assertIsSelected()
        // The primary action lives in Scaffold's fixed bottom bar, not in the scrollable form.
        composeRule.onNodeWithText("选择保存文件夹").assertIsDisplayed()
    }

    @Test
    fun emptyCurrentMembersOfferAnImmediateHistoryAction() {
        val service = JourneyChatService(emptyMembers = true)
        val viewModel = ArchiveSetupViewModel(service, MemoryCheckpointStore(), "empty-account")
        composeRule.setContent { ArchiveSetupRoute(viewModel, onBack = {}) }

        composeRule.onNodeWithText("家庭群").performClick()
        composeRule.onNodeWithText("继续选择发送者").performClick()
        composeRule.waitForIdle()
        composeRule.onNodeWithText("当前没有可选择的成员。").assertIsDisplayed()
        composeRule.onNodeWithText("查找历史发送者").assertIsDisplayed().performClick()
        composeRule.onNodeWithText("点“开始查找”后", substring = true).assertIsDisplayed()
    }

    @Test
    fun restoredTaskCanBeContinuedAndDiscardNeedsConfirmation() {
        val task = RestoredArchiveTask(
            jobId = "restored-job",
            state = JobState.SCANNING,
            resumeFromState = null,
            scannedItems = 4,
            visitedItems = 9,
        )
        val coordinator = RestoredSetupCoordinator(task)
        val viewModel = ArchiveSetupViewModel(
            JourneyChatService(), MemoryCheckpointStore(), "restore-account", coordinator,
        )
        var continuedJobId: String? = null
        composeRule.setContent {
            ArchiveSetupRoute(
                viewModel,
                onBack = {},
                onContinueRestoredTask = { continuedJobId = it },
            )
        }

        composeRule.waitUntil(5_000) {
            composeRule.onAllNodesWithText("继续上次任务").fetchSemanticsNodes().isNotEmpty()
        }
        composeRule.onNodeWithText("继续上次任务").performClick()
        assertTrue(continuedJobId == "restored-job")

        composeRule.onNodeWithText("清除后重新选择").performClick()
        composeRule.onNodeWithText("清除上次任务？").assertIsDisplayed()
        composeRule.onNodeWithText("保留任务").performClick()
        composeRule.onNodeWithText("继续上次任务").assertIsDisplayed()

        composeRule.onNodeWithText("清除后重新选择").performClick()
        composeRule.onNodeWithText("确认清除").performClick()
        composeRule.waitForIdle()
        composeRule.onNodeWithText("继续上次任务").assertDoesNotExist()
        assertTrue(coordinator.cancelled)
    }

    @Test
    fun protectedChatExplainsAutomaticIntegrityCheckAndContinuesWithoutGate() {
        val service = JourneyChatService(protected = true)
        val viewModel = ArchiveSetupViewModel(
            service,
            MemoryCheckpointStore(),
            "protected-account",
        )
        composeRule.setContent { ArchiveSetupRoute(viewModel, onBack = {}) }

        composeRule.onNodeWithText("家庭群").assertIsDisplayed().performClick()
        composeRule.onNodeWithText("自动逐项检查", substring = true).assertIsDisplayed()
        composeRule.onNodeWithText("能力检测", substring = true).assertDoesNotExist()
        composeRule.onNodeWithText("Gate", substring = true).assertDoesNotExist()
        composeRule.onNodeWithText("继续选择发送者").performClick()
        composeRule.waitForIdle()
        composeRule.onNodeWithText("当前成员").assertIsDisplayed()
    }

    @Test
    fun changingSenderSourceRemovesTheOldVisibleSelection() {
        val service = JourneyChatService()
        val viewModel = ArchiveSetupViewModel(service, MemoryCheckpointStore(), "source-account")
        composeRule.setContent { ArchiveSetupRoute(viewModel, onBack = {}) }

        composeRule.onNodeWithText("家庭群").performClick()
        composeRule.onNodeWithText("继续选择发送者").performClick()
        composeRule.waitForIdle()
        composeRule.onNodeWithText("小王").performClick()
        composeRule.onNodeWithText("已选发送者").assertIsDisplayed()
        composeRule.onNodeWithText("尾号 3456", substring = true).assertDoesNotExist()

        composeRule.onNodeWithText("历史发送者").performClick()
        composeRule.waitForIdle()
        composeRule.onNodeWithText("已选发送者").assertDoesNotExist()
        composeRule.onNodeWithText("下一步：设置范围").assertDoesNotExist()
    }

    @Test
    fun cryptoRecoveryRequiresExplicitDestructiveConfirmation() {
        val service = JourneyChatService()
        val store = RecoveryMemoryStore()
        val viewModel = ArchiveSetupViewModel(service, store, "journey-account")
        composeRule.setContent { ArchiveSetupRoute(viewModel, onBack = {}) }

        composeRule.waitUntil(5_000) {
            composeRule.onAllNodesWithText("上次查找记录无法打开").fetchSemanticsNodes().isNotEmpty()
        }
        composeRule.onNodeWithText("清除旧记录并重新开始").performClick()
        composeRule.onNodeWithText("确认清除旧的查找记录？").assertIsDisplayed()
        composeRule.onNodeWithText("确认清除").performClick()
        composeRule.waitForIdle()
        composeRule.onNodeWithText("选择群聊").assertIsDisplayed()
        assertTrue(store.recovered)
    }

    @Test
    fun zeroMatchSummaryExplainsHowToRecoverAndDisablesExport() {
        val estimate = SpaceEstimator().estimate(SpaceEstimateInput(SizedBytes(ByteCount.ZERO), 0))
        val summary = MessageScanSummary(42, 0, 0, 0, 0, 0, 0, SizedBytes(ByteCount.ZERO), estimate)
        val result = ArchiveScanResult(
            "job-zero", 1, "run-token", summary,
            SpaceReadiness(
                SpaceReadinessStatus.READY, OutputMode.FOLDER_ONLY, VolumeRelationship.DIFFERENT,
                ByteCount.ZERO, ByteCount.ZERO, null,
            ),
        )
        composeRule.setContent {
            ScanSummaryScreen(
                ArchiveSetupState(step = ArchiveSetupStep.SUMMARY, scanResult = result),
                onBack = {}, onUnverifiedConfirmed = {}, onPrepareExport = {},
            )
        }

        composeRule.onNodeWithText("没有找到符合条件的消息", substring = true).assertIsDisplayed()
        composeRule.onNodeWithText("开始保存").assertIsNotEnabled()
    }

    @Test fun summaryExplainsDownloadConditionsAndOffersDirectEdit() {
        val estimate = SpaceEstimator().estimate(SpaceEstimateInput(SizedBytes(ByteCount.ZERO), 1))
        val result = ArchiveScanResult(
            "job-condition", 1, "run-token",
            MessageScanSummary(1, 1, 1, 0, 0, 0, 0, SizedBytes(ByteCount.ZERO), estimate),
            SpaceReadiness(
                SpaceReadinessStatus.READY, OutputMode.FOLDER_ONLY, VolumeRelationship.DIFFERENT,
                ByteCount.ZERO, ByteCount.ZERO, null,
            ),
        )
        var edits = 0
        composeRule.setContent { ScanSummaryScreen(
            ArchiveSetupState(step = ArchiveSetupStep.SUMMARY, scanResult = result),
            onBack = {}, onUnverifiedConfirmed = {}, onPrepareExport = {},
            onEditDownloadConditions = { edits++ },
        ) }

        composeRule.onNodeWithText("连接 Wi-Fi 后，并且手机正在充电开始。").assertIsDisplayed()
        composeRule.onNodeWithText("修改下载条件").performClick()
        assertTrue(edits == 1)
    }

    @Test
    fun summaryShowsHumanReadableSelectionSpaceAndTimeWithoutUri() {
        val media = SizedBytes(ByteCount(10L * 1024 * 1024))
        val estimate = SpaceEstimator().estimate(SpaceEstimateInput(media, 3))
        val summary = MessageScanSummary(20, 3, 1, 1, 1, 0, 0, media, estimate)
        val sender = SenderRef.User(123456)
        val result = ArchiveScanResult(
            "job-summary", 1, "run-token", summary,
            SpaceReadiness(
                SpaceReadinessStatus.READY, OutputMode.FOLDER_AND_ZIP, VolumeRelationship.DIFFERENT,
                estimate.temporaryBytes, estimate.folderBytes + estimate.zipBytes, null,
            ),
        )
        composeRule.setContent {
            ScanSummaryScreen(
                ArchiveSetupState(
                    step = ArchiveSetupStep.SUMMARY,
                    selectedChat = ChatSummary(
                        1, "家庭群", ChatKind.SUPERGROUP, false, null, null,
                        listOf(ChatPosition(ChatListKind.MAIN, 1)), 1,
                    ),
                    selectedSender = sender,
                    identities = mapOf(sender to SenderIdentitySnapshot(
                        sender, SenderIdentityKind.USER, SenderIdentityState.ACTIVE,
                        "小王", "xiaowang", null, false,
                    )),
                    dateRange = ArchiveDateRange.LAST_7_DAYS,
                    includedKinds = setOf(
                        com.wangzexiang.quncang.telegram.api.MessageContentKind.PHOTO,
                        com.wangzexiang.quncang.telegram.api.MessageContentKind.VIDEO,
                    ),
                    outputMode = OutputMode.FOLDER_AND_ZIP,
                    targetTreeUri = android.net.Uri.parse(
                        "content://private.authority.example/tree/secret/account/path",
                    ),
                    scanResult = result,
                ),
                onBack = {}, onUnverifiedConfirmed = {}, onPrepareExport = {},
            )
        }

        composeRule.onNodeWithText("可以开始保存").assertIsDisplayed()
        composeRule.onNodeWithText("群聊：").assertDoesNotExist()
        composeRule.onNodeWithText("查看保存明细").performClick()
        composeRule.onNodeWithText("群聊：").performScrollTo().assertIsDisplayed()
        composeRule.onNodeWithText("家庭群").assertIsDisplayed()
        composeRule.onNodeWithText("小王").assertIsDisplayed()
        composeRule.onNodeWithText("尾号 3456", substring = true).assertDoesNotExist()
        composeRule.onNodeWithText("最近 7 天", substring = true).assertIsDisplayed()
        composeRule.onNodeWithText("图片、视频").assertIsDisplayed()
        composeRule.onNodeWithText("你选择的文件夹").assertIsDisplayed()
        composeRule.onNodeWithText("要保存的媒体：").performScrollTo().assertIsDisplayed()
        composeRule.onNodeWithText("保存时临时占用：").performScrollTo().assertIsDisplayed()
        composeRule.onNodeWithText("最多需要：").performScrollTo().assertIsDisplayed()
        composeRule.onNodeWithText("手机空间：").performScrollTo().assertIsDisplayed()
        composeRule.onNodeWithText("content://", substring = true).assertDoesNotExist()
        composeRule.onNodeWithText("private.authority.example", substring = true).assertDoesNotExist()
        composeRule.onNodeWithText("secret/account/path", substring = true).assertDoesNotExist()
        composeRule.onNodeWithText("已授权", substring = true).assertDoesNotExist()
    }

    @Test
    fun preparingExportDisablesSummaryTopBackButton() {
        val estimate = SpaceEstimator().estimate(SpaceEstimateInput(SizedBytes(ByteCount.ZERO), 1))
        val result = ArchiveScanResult(
            "job-busy", 1, "run-token",
            MessageScanSummary(1, 1, 0, 1, 0, 0, 0, SizedBytes(ByteCount.ZERO), estimate),
            SpaceReadiness(
                SpaceReadinessStatus.READY, OutputMode.FOLDER_ONLY, VolumeRelationship.DIFFERENT,
                ByteCount.ZERO, ByteCount.ZERO, null,
            ),
        )
        composeRule.setContent {
            ScanSummaryScreen(
                ArchiveSetupState(
                    step = ArchiveSetupStep.SUMMARY,
                    scanResult = result,
                    preparingExport = true,
                ),
                onBack = {}, onUnverifiedConfirmed = {}, onPrepareExport = {},
            )
        }

        composeRule.onNodeWithText("返回").assertIsNotEnabled()
    }

    @Test
    fun prepareFailureIsAssertiveAndExposesAccessibilityError() {
        val estimate = SpaceEstimator().estimate(SpaceEstimateInput(SizedBytes(ByteCount.ZERO), 1))
        val message = "任务准备失败，请重试"
        composeRule.setContent {
            ScanSummaryScreen(
                ArchiveSetupState(
                    step = ArchiveSetupStep.SUMMARY,
                    scanResult = ArchiveScanResult(
                        "job-error", 1, "run-token",
                        MessageScanSummary(1, 1, 0, 1, 0, 0, 0, SizedBytes(ByteCount.ZERO), estimate),
                        SpaceReadiness(
                            SpaceReadinessStatus.READY, OutputMode.FOLDER_ONLY, VolumeRelationship.DIFFERENT,
                            ByteCount.ZERO, ByteCount.ZERO, null,
                        ),
                    ),
                    message = message,
                    messageIsError = true,
                ),
                onBack = {}, onUnverifiedConfirmed = {}, onPrepareExport = {},
            )
        }

        composeRule.onNodeWithText(message)
            .assert(androidx.compose.ui.test.SemanticsMatcher.expectValue(
                androidx.compose.ui.semantics.SemanticsProperties.Error, message,
            ))
            .assert(androidx.compose.ui.test.SemanticsMatcher.expectValue(
                androidx.compose.ui.semantics.SemanticsProperties.LiveRegion,
                androidx.compose.ui.semantics.LiveRegionMode.Assertive,
            ))
    }

    @Test
    fun sameNameSendersExposeSafeDisambiguationAndSelectionStateToTalkBack() {
        val service = JourneyChatService(duplicateNames = true)
        val viewModel = ArchiveSetupViewModel(service, MemoryCheckpointStore(), "same-name-account")
        composeRule.setContent { ArchiveSetupRoute(viewModel, onBack = {}) }

        composeRule.onNodeWithText("家庭群").performClick()
        composeRule.onNodeWithText("继续选择发送者").performClick()
        composeRule.waitForIdle()

        composeRule.onNode(
            hasContentDescription("同名区分：@xiaowang1 · 个人账号 · 尾号 3456", substring = true),
        ).assert(SemanticsMatcher.expectValue(SemanticsProperties.StateDescription, "未选择"))
            .performClick()
            .assert(SemanticsMatcher.expectValue(SemanticsProperties.StateDescription, "已选择"))
        composeRule.onAllNodes(
            hasContentDescription("同名区分：@xiaowang1 · 个人账号 · 尾号 3456", substring = true),
        ).assertCountEquals(1)
        composeRule.onAllNodes(hasContentDescription("头像", substring = true)).assertCountEquals(0)
        composeRule.onNode(hasContentDescription("尾号 4321", substring = true)).assertIsDisplayed()
    }

    private class MemoryCheckpointStore : HistoricalSenderCheckpointStore {
        override suspend fun read(accountLocalId: String, chatId: Long) = CheckpointResult.Success(null)
        override suspend fun write(accountLocalId: String, checkpoint: HistoricalSenderCheckpoint) = CheckpointResult.Success(Unit)
        override suspend fun clear(accountLocalId: String, chatId: Long) = CheckpointResult.Success(Unit)
        override suspend fun clearAccount(accountLocalId: String) = CheckpointResult.Success(Unit)
        override suspend fun clearAll() = CheckpointResult.Success(Unit)
        override suspend fun cryptoState() = CheckpointResult.Success(CheckpointCryptoState.READY)
        override suspend fun recoverFromCryptoFailure() = CheckpointResult.Success(Unit)
    }

    private class RecoveryMemoryStore : HistoricalSenderCheckpointStore {
        var recovered = false
        override suspend fun read(accountLocalId: String, chatId: Long) = CheckpointResult.Failure(CheckpointFailure.CRYPTO)
        override suspend fun write(accountLocalId: String, checkpoint: HistoricalSenderCheckpoint) = CheckpointResult.Failure(CheckpointFailure.CRYPTO)
        override suspend fun clear(accountLocalId: String, chatId: Long) = CheckpointResult.Success(Unit)
        override suspend fun clearAccount(accountLocalId: String) = CheckpointResult.Success(Unit)
        override suspend fun clearAll() = CheckpointResult.Success(Unit)
        override suspend fun cryptoState() = CheckpointResult.Success(
            if (recovered) CheckpointCryptoState.READY else CheckpointCryptoState.NEEDS_USER_RECOVERY,
        )
        override suspend fun recoverFromCryptoFailure(): CheckpointResult<Unit> {
            recovered = true
            return CheckpointResult.Success(Unit)
        }
    }

    private class RestoredSetupCoordinator(
        private val task: RestoredArchiveTask,
    ) : ArchiveSetupCoordinator {
        var cancelled = false
        override suspend fun scan(
            request: ArchiveScanRequest,
            onTaskCreated: (RestoredArchiveTask) -> Unit,
        ): ArchiveScanResult = error("not used")
        override suspend fun markReady(result: ArchiveScanResult) = Unit
        override suspend fun scheduleReady(jobId: String, accountLocalId: String) = true
        override suspend fun cancelTask(task: RestoredArchiveTask?): Boolean {
            cancelled = true
            return true
        }
        override suspend fun restoreLatest(accountLocalId: String): RestoredArchiveTask = task
    }

    private class JourneyChatService(
        protected: Boolean = false,
        private val emptyMembers: Boolean = false,
        private val duplicateNames: Boolean = false,
    ) : TelegramChatService {
        private val chat = ChatSummary(
            77,
            "家庭群",
            ChatKind.SUPERGROUP,
            protected,
            null,
            null,
            listOf(ChatPosition(ChatListKind.MAIN, 1)),
            7,
        )
        private val sender = SenderRef.User(123456)
        private val secondSender = SenderRef.User(654321)
        override val mainChats = MutableStateFlow(listOf(chat))
        override val archivedChats = MutableStateFlow<List<ChatSummary>>(emptyList())
        override suspend fun loadMore(list: ChatListKind, limit: Int) = true
        override suspend fun searchCurrentMembers(chatId: Long, query: String, pageSize: Int) =
            CurrentMemberDirectory(
                if (emptyMembers) emptyList() else buildList {
                    add(CurrentMember(sender, "", 0, MemberStatus.MEMBER))
                    if (duplicateNames) add(CurrentMember(secondSender, "", 0, MemberStatus.MEMBER))
                },
                MemberCoverage.COMPLETE,
                MemberCoverageReason.NONE,
                1,
            )
        override suspend fun resolveSender(sender: SenderRef) = SenderIdentitySnapshot(
            sender,
            SenderIdentityKind.USER,
            SenderIdentityState.ACTIVE,
            "小王",
            if (sender == secondSender) "xiaowang2" else "xiaowang1",
            null,
            false,
        )
        override fun searchLoadedChats(query: String, list: ChatListKind?) = ChatSearchResult(
            chats = (if (list == ChatListKind.ARCHIVE) archivedChats.value else mainChats.value)
                .filter { it.title.contains(query) },
            canLoadMore = false,
        )
        override fun scanHistoricalSenders(chatId: Long, pageSize: Int): Flow<SenderScanPage> = emptyFlow()
        override fun scanHistoricalSenders(request: HistoricalSenderScanRequest): Flow<SenderScanPage> = emptyFlow()
    }
}
