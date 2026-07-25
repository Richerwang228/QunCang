package com.wangzexiang.quncang.ui.quicksave

import com.wangzexiang.quncang.telegram.api.QuickSaveMediaItem
import com.wangzexiang.quncang.telegram.api.QuickSavePreview
import com.wangzexiang.quncang.telegram.api.TelegramQuickSaveService

internal interface QuickSaveGateway {
    suspend fun preview(link: String): QuickSavePreview
    suspend fun enqueue(items: List<QuickSaveMediaItem>): QuickSaveJobCreationResult
}

/** Preview remains download-free; confirmed media is handed to the durable task state machine. */
internal class AndroidQuickSaveGateway(
    private val quickSave: TelegramQuickSaveService,
    private val jobCreator: QuickSaveJobCreator,
    private val accountLocalId: String,
) : QuickSaveGateway {
    override suspend fun preview(link: String): QuickSavePreview = quickSave.preview(link)

    override suspend fun enqueue(items: List<QuickSaveMediaItem>): QuickSaveJobCreationResult =
        jobCreator.create(accountLocalId, items)
}
