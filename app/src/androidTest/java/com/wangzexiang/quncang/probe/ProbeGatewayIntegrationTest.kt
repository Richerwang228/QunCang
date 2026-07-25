package com.wangzexiang.quncang.probe

import android.graphics.Bitmap
import android.util.JsonReader
import android.util.JsonToken
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.wangzexiang.quncang.integrity.GateDecision
import com.wangzexiang.quncang.integrity.GateReason
import com.wangzexiang.quncang.integrity.GateReport
import com.wangzexiang.quncang.integrity.ProbeOutcome
import com.wangzexiang.quncang.integrity.ProbeOutcomeStatus
import com.wangzexiang.quncang.integrity.ProbeSampleKind
import com.wangzexiang.quncang.integrity.ProbeStage
import com.wangzexiang.quncang.telegram.api.AuthState
import com.wangzexiang.quncang.telegram.api.EngineLifecycleState
import com.wangzexiang.quncang.telegram.api.ProbeChat
import com.wangzexiang.quncang.telegram.api.ProbeChatResult
import com.wangzexiang.quncang.telegram.api.ProbeFileResult
import com.wangzexiang.quncang.telegram.api.ProbeFileChanged
import com.wangzexiang.quncang.telegram.api.ProbeMedia
import com.wangzexiang.quncang.telegram.api.ProbeMediaKind
import com.wangzexiang.quncang.telegram.api.ProbeMessage
import com.wangzexiang.quncang.telegram.api.ProbeHistoryMessage
import com.wangzexiang.quncang.telegram.api.ProbeMessageProperties
import com.wangzexiang.quncang.telegram.api.ProbeMessagePropertiesResult
import com.wangzexiang.quncang.telegram.api.ProbeMessageResult
import com.wangzexiang.quncang.telegram.api.ProbeMessagesResult
import com.wangzexiang.quncang.telegram.api.ProbeRequest as TelegramProbeRequest
import com.wangzexiang.quncang.telegram.api.ProbeTarget
import com.wangzexiang.quncang.telegram.api.ResolvedProbeLink
import com.wangzexiang.quncang.telegram.api.ResolvedProbeLinkResult
import com.wangzexiang.quncang.telegram.api.TelegramEngine
import com.wangzexiang.quncang.telegram.api.TelegramFileSnapshot
import com.wangzexiang.quncang.telegram.api.TelegramRequest
import com.wangzexiang.quncang.telegram.api.TelegramResult
import com.wangzexiang.quncang.telegram.api.TelegramUpdate
import java.io.File
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.InputStream
import java.io.OutputStream
import java.io.StringReader
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class ProbeGatewayIntegrationTest {
    @Test
    fun resolvedTargetCopiesToMediaStoreAndExportsOnlySafeEvidence() = runBlocking {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val (source, snapshot) = sourceFixture(context.cacheDir)
        val engine = FakeProbeEngine(snapshot)
        val gateway = TdlibProtectedMediaProbeGateway(
            engine,
            CanonicalTargetIdentity { chat, message -> "digest-${chat xor message}" },
        )
        val mediaStore = MediaStoreProbeTargetStore(context.contentResolver)
        var stored: StoredProbeFile? = null
        var reportFile: StoredProbeFile? = null
        try {
            val request = ProbeRequest(
                TelegramMessageReference(
                    "https://t.me/c/998877/665544",
                    "-100998877",
                    665544,
                ),
                ProbeSampleKind.VIEWED_ORIGINAL_PHOTO,
                ProbeStage.S2_PROTECTED_DOWNLOAD,
                false,
            )
            val success = gateway.probe(request, mediaStore) as ProbeGatewayResult.Success
            stored = success.evidence.storedFile
            assertEquals("digest-${FakeProbeEngine.CHAT_ID xor FakeProbeEngine.MESSAGE_ID}", success.canonicalIdentity)
            assertTrue(success.evidence.sourceMatchesTarget)
            assertTrue(success.evidence.sourceVerification.isCompleteMedia)
            assertTrue(success.evidence.verification.isCompleteMedia)
            assertEquals(success.evidence.sourceVerification.sha256, success.evidence.verification.sha256)
            assertTrue(success.evidence.downloadTrace.isNotEmpty())
            assertTrue(success.evidence.downloadTrace.none { it.downloadedSize == UNRELATED_DOWNLOAD_SIZE })

            val outcome = ProbeOutcome(
                sampleKind = request.sampleKind,
                stage = request.stage,
                status = ProbeOutcomeStatus.PASSED,
                hasProtectedContent = true,
                requestAccepted = true,
                downloadCompleted = true,
                originalFileSelected = true,
                mediaParsed = true,
                offlineOpened = true,
                restartStable = true,
                verification = success.evidence.verification,
            )
            val record = ProbeRecord(
                1,
                request.sampleKind,
                request.stage,
                false,
                success.canonicalIdentity,
                outcome,
                success.evidence,
                ViewerOpenState.COMPLETE,
            )
            val reportUri = MediaStoreProbeReportExporter(mediaStore).export(
                GateReport(GateDecision.B_RETEST, GateReason.MISSING_REQUIRED_EVIDENCE, 1, 0, listOf(outcome)),
                listOf(record),
            )
            reportFile = StoredProbeFile(reportUri, "report.json", "application/json", 0)
            val json = context.contentResolver.openInputStream(android.net.Uri.parse(reportUri))!!.use {
                it.reader().readText()
            }
            assertTrue(json.contains("\"source_sha256\""))
            assertTrue(json.contains("\"target_sha256\""))
            assertTrue(json.contains("\"download_trace\""))
            assertFalse(json.contains("998877"))
            assertFalse(json.contains("665544"))
            assertFalse(json.contains("content://"))
            assertFalse(json.contains(source.absolutePath))
            assertFalse(json.contains(success.canonicalIdentity))
            assertEquals(2L, validateUniqueJsonSchema(json))
        } finally {
            stored?.let { mediaStore.delete(it) }
            reportFile?.let { mediaStore.delete(it) }
            source.delete()
        }
    }

    @Test
    fun failedTargetReverificationDeletesCopyAndLocalSecurityIsNotTelegramPermission() = runBlocking {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val (source, snapshot) = sourceFixture(context.cacheDir)
        val request = ProbeRequest(
            TelegramMessageReference("https://t.me/c/1/2", "-1001", 2),
            ProbeSampleKind.VIEWED_ORIGINAL_PHOTO,
            ProbeStage.S2_PROTECTED_DOWNLOAD,
            false,
        )
        val identity = CanonicalTargetIdentity { _, _ -> "canonical-safe" }
        try {
            var deleted = false
            val corruptStore = object : ProbeTargetStore {
                private val bytes = ByteArrayOutputStream()
                override suspend fun write(
                    displayName: String,
                    mimeType: String,
                    block: suspend (OutputStream) -> Unit,
                ): StoredProbeFile {
                    block(bytes)
                    return StoredProbeFile("private://corrupt", "safe.jpg", mimeType, bytes.size().toLong())
                }
                override suspend fun open(file: StoredProbeFile): InputStream =
                    ByteArrayInputStream(bytes.toByteArray().also { it[it.lastIndex] = (it.last() + 1).toByte() })
                override suspend fun delete(file: StoredProbeFile) { deleted = true }
            }
            val corrupt = TdlibProtectedMediaProbeGateway(
                FakeProbeEngine(snapshot),
                identity,
            ).probe(request, corruptStore) as ProbeGatewayResult.Failure
            assertEquals(com.wangzexiang.quncang.integrity.ProbeFailureReason.LENGTH_MISMATCH, corrupt.reason)
            assertTrue(deleted)
            assertTrue(corrupt.evidence?.sourceVerification?.isCompleteMedia == true)
            assertTrue(corrupt.evidence?.verification != null)
            assertEquals(false, corrupt.evidence?.sourceMatchesTarget)

            val securityStore = object : ProbeTargetStore {
                override suspend fun write(
                    displayName: String,
                    mimeType: String,
                    block: suspend (OutputStream) -> Unit,
                ): StoredProbeFile = throw SecurityException("local MediaStore policy")
                override suspend fun open(file: StoredProbeFile): InputStream = error("not reached")
                override suspend fun delete(file: StoredProbeFile) = Unit
            }
            val localSecurity = TdlibProtectedMediaProbeGateway(
                FakeProbeEngine(snapshot),
                identity,
            ).probe(request, securityStore) as ProbeGatewayResult.Failure
            assertEquals(com.wangzexiang.quncang.integrity.ProbeFailureReason.OTHER, localSecurity.reason)
            assertEquals(true, localSecurity.protectedContent)
            assertEquals("canonical-safe", localSecurity.canonicalIdentity)
            assertTrue(localSecurity.evidence?.sourceVerification?.isCompleteMedia == true)
            assertEquals(1, localSecurity.evidence?.telegramFileCount)
        } finally {
            source.delete()
        }
    }

    @Test
    fun albumTraceIncludesEveryAttemptFileIdButRejectsConcurrentUnrelatedUpdates() = runBlocking {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val (firstSource, first) = sourceFixture(context.cacheDir)
        val secondSource = File(context.cacheDir, "probe-album-${System.nanoTime()}.jpg")
        firstSource.copyTo(secondSource)
        val second = TelegramFileSnapshot(
            78, secondSource.length(), secondSource.length(), secondSource.absolutePath,
            true, false, true, secondSource.length(),
        )
        val store = MediaStoreProbeTargetStore(context.contentResolver)
        var stored: StoredProbeFile? = null
        try {
            val result = TdlibProtectedMediaProbeGateway(
                AlbumProbeEngine(first, second),
                CanonicalTargetIdentity { _, _ -> "album-canonical" },
            ).probe(
                ProbeRequest(
                    TelegramMessageReference("https://t.me/c/1/2", "-1001", 2),
                    ProbeSampleKind.ALBUM,
                    ProbeStage.S2_PROTECTED_DOWNLOAD,
                    false,
                ),
                store,
            ) as ProbeGatewayResult.Success
            stored = result.evidence.storedFile
            val sizes = result.evidence.downloadTrace.map { it.downloadedSize }
            assertTrue(77L in sizes)
            assertTrue(78L in sizes)
            assertTrue(UNRELATED_DOWNLOAD_SIZE !in sizes)
            assertEquals(2, result.evidence.telegramFileCount)
        } finally {
            stored?.let { store.delete(it) }
            firstSource.delete()
            secondSource.delete()
        }
    }

    private fun sourceFixture(cacheDir: File): Pair<File, TelegramFileSnapshot> {
        val source = File(cacheDir, "probe-source-${System.nanoTime()}.jpg")
        Bitmap.createBitmap(16, 16, Bitmap.Config.ARGB_8888).also { bitmap ->
            source.outputStream().use { bitmap.compress(Bitmap.CompressFormat.JPEG, 95, it) }
            bitmap.recycle()
        }
        return source to TelegramFileSnapshot(
            fileId = 77,
            declaredSize = source.length(),
            expectedSize = source.length(),
            localPath = source.absolutePath,
            canBeDownloaded = true,
            isDownloadingActive = false,
            isDownloadingCompleted = true,
            downloadedSize = source.length(),
        )
    }

    private fun validateUniqueJsonSchema(json: String): Long? {
        var schema: Long? = null
        fun readValue(reader: JsonReader, rootKey: String? = null) {
            when (reader.peek()) {
                JsonToken.BEGIN_OBJECT -> {
                    reader.beginObject()
                    val keys = mutableSetOf<String>()
                    while (reader.hasNext()) {
                        val name = reader.nextName()
                        check(keys.add(name)) { "duplicate JSON key: $name" }
                        if (rootKey == null && name == "schema_version") {
                            schema = reader.nextLong()
                        } else {
                            readValue(reader, name)
                        }
                    }
                    reader.endObject()
                }
                JsonToken.BEGIN_ARRAY -> {
                    reader.beginArray()
                    while (reader.hasNext()) readValue(reader, rootKey)
                    reader.endArray()
                }
                JsonToken.STRING -> reader.nextString()
                JsonToken.NUMBER -> reader.nextString()
                JsonToken.BOOLEAN -> reader.nextBoolean()
                JsonToken.NULL -> reader.nextNull()
                else -> error("unexpected JSON token ${reader.peek()}")
            }
        }
        JsonReader(StringReader(json)).use { reader ->
            readValue(reader)
            assertEquals(JsonToken.END_DOCUMENT, reader.peek())
        }
        return schema
    }

    private class FakeProbeEngine(private val file: TelegramFileSnapshot) : TelegramEngine {
        override val engineName = "fake-probe"
        override val lifecycleState = MutableStateFlow<EngineLifecycleState>(EngineLifecycleState.Running)
        override val authorizationState = MutableStateFlow<AuthState>(AuthState.Ready)
        private val mutableUpdates = MutableSharedFlow<TelegramUpdate>()
        override val updates = mutableUpdates
        private val target = ProbeTarget(CHAT_ID, MESSAGE_ID)
        private val media = ProbeMedia(ProbeMediaKind.PHOTO, file, 16, 16, null, "image/jpeg")

        override suspend fun start() = Unit
        override suspend fun close() = Unit
        override suspend fun execute(request: TelegramRequest): TelegramResult = when (request) {
            is TelegramProbeRequest.ResolveMessageLink ->
                ResolvedProbeLinkResult(ResolvedProbeLink(target, false, false))
            is TelegramProbeRequest.GetChat -> ProbeChatResult(ProbeChat(true))
            is TelegramProbeRequest.GetMessage -> ProbeMessageResult(ProbeMessage(false, media))
            is TelegramProbeRequest.GetMessageProperties -> ProbeMessagePropertiesResult(
                ProbeMessageProperties(false, true, false),
            )
            is TelegramProbeRequest.DownloadFile -> {
                mutableUpdates.emit(
                    ProbeFileChanged(
                        TelegramFileSnapshot(
                            999,
                            UNRELATED_DOWNLOAD_SIZE,
                            UNRELATED_DOWNLOAD_SIZE,
                            "/private/unrelated",
                            true,
                            true,
                            false,
                            UNRELATED_DOWNLOAD_SIZE,
                        ),
                    ),
                )
                mutableUpdates.emit(
                    ProbeFileChanged(
                        TelegramFileSnapshot(
                            file.fileId,
                            file.declaredSize,
                            file.expectedSize,
                            file.localPath,
                            true,
                            true,
                            false,
                            file.downloadedSize / 2,
                        ),
                    ),
                )
                ProbeFileResult(file)
            }
            else -> error("Unexpected fake request: $request")
        }

        companion object {
            const val CHAT_ID = -100998877L
            const val MESSAGE_ID = 665544L
        }
    }

    private class AlbumProbeEngine(
        private val first: TelegramFileSnapshot,
        private val second: TelegramFileSnapshot,
    ) : TelegramEngine {
        override val engineName = "album-probe"
        override val lifecycleState = MutableStateFlow<EngineLifecycleState>(EngineLifecycleState.Running)
        override val authorizationState = MutableStateFlow<AuthState>(AuthState.Ready)
        private val mutableUpdates = MutableSharedFlow<TelegramUpdate>()
        override val updates = mutableUpdates
        private val base = ProbeTarget(-1001, 2)
        private val other = ProbeTarget(-1001, 3)
        private fun media(file: TelegramFileSnapshot) =
            ProbeMedia(ProbeMediaKind.PHOTO, file, 16, 16, null, "image/jpeg")

        override suspend fun start() = Unit
        override suspend fun close() = Unit
        override suspend fun execute(request: TelegramRequest): TelegramResult = when (request) {
            is TelegramProbeRequest.ResolveMessageLink ->
                ResolvedProbeLinkResult(ResolvedProbeLink(base, false, true))
            is TelegramProbeRequest.GetChat -> ProbeChatResult(ProbeChat(true))
            is TelegramProbeRequest.GetMessage -> ProbeMessageResult(ProbeMessage(false, media(first), 44))
            is TelegramProbeRequest.GetAlbumHistory -> ProbeMessagesResult(
                listOf(
                    ProbeHistoryMessage(base, ProbeMessage(false, media(first), 44)),
                    ProbeHistoryMessage(other, ProbeMessage(false, media(second), 44)),
                ),
            )
            is TelegramProbeRequest.GetMessageProperties -> ProbeMessagePropertiesResult(
                ProbeMessageProperties(false, true, false),
            )
            is TelegramProbeRequest.DownloadFile -> {
                val file = if (request.fileId == first.fileId) first else second
                mutableUpdates.emit(
                    ProbeFileChanged(
                        TelegramFileSnapshot(
                            999, UNRELATED_DOWNLOAD_SIZE, UNRELATED_DOWNLOAD_SIZE, "/private/unrelated",
                            true, true, false, UNRELATED_DOWNLOAD_SIZE,
                        ),
                    ),
                )
                mutableUpdates.emit(
                    ProbeFileChanged(
                        TelegramFileSnapshot(
                            file.fileId, file.declaredSize, file.expectedSize, file.localPath,
                            true, true, false, file.fileId.toLong(),
                        ),
                    ),
                )
                mutableUpdates.emit(ProbeFileChanged(file))
                ProbeFileResult(file)
            }
            else -> error("Unexpected album fake request: $request")
        }
    }

    private companion object {
        const val UNRELATED_DOWNLOAD_SIZE = 9_999_999L
    }
}
