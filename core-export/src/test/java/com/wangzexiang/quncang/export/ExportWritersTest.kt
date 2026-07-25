package com.wangzexiang.quncang.export

import java.io.ByteArrayOutputStream
import java.io.File
import java.io.StringWriter
import kotlin.io.path.createTempDirectory
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assert.assertThrows
import org.junit.Test

class ExportWritersTest {
    @Test
    fun jsonUsesStringIdsFixedUtcOrderAndSafeUnicodeEscaping() {
        val output = ByteArrayOutputStream()
        val message = fixtureMessage(
            id = Long.MAX_VALUE.toString(),
            text = "</script><script>alert(1)</script>\u0000\u2028",
            caption = "caption 😀",
            reply = ReplyReference("42", ReplyAvailability.NOT_EXPORTED),
        )
        val receipt = JsonWriter().write(sequenceOf(message), output)
        val json = output.toString(Charsets.UTF_8)

        assertTrue(json.contains("\"message_id\":\"${Long.MAX_VALUE}\""))
        assertFalse(json.contains("\"message_id\":${Long.MAX_VALUE}"))
        assertTrue(json.contains("1970-01-01T00:00:01Z"))
        assertTrue(json.contains("\\u0000"))
        assertTrue(json.contains("\\u2028"))
        assertTrue(json.contains("\"caption\":{\"text\":\"caption 😀\",\"entities\":[]}"))
        assertTrue(json.contains("\"availability\":\"not_exported\""))
        assertEquals(output.size().toLong(), receipt.byteLength)
        assertEquals(sha256Hex(output.toByteArray()), receipt.sha256)
    }

    @Test
    fun formattedTextEntitiesRoundTripWithStrictStableSchema() {
        val formatted = ExportFormattedText(
            "bold link code emoji 😀 time date",
            listOf(
                ExportTextEntity(0, 4, ExportTextEntityType.BOLD),
                ExportTextEntity(5, 4, ExportTextEntityType.TEXT_URL, TextEntityParameters.TextUrl("https://example.com/a")),
                ExportTextEntity(10, 4, ExportTextEntityType.PRE_CODE, TextEntityParameters.PreCode("kotlin")),
                ExportTextEntity(15, 8, ExportTextEntityType.CUSTOM_EMOJI, TextEntityParameters.CustomEmoji(Long.MAX_VALUE.toString())),
                ExportTextEntity(24, 4, ExportTextEntityType.MEDIA_TIMESTAMP, TextEntityParameters.MediaTimestamp(42)),
                ExportTextEntity(
                    29, 4, ExportTextEntityType.DATE_TIME,
                    TextEntityParameters.DateTime(
                        1_700_000_000,
                        DateTimeFormat(
                            DateTimeFormatKind.ABSOLUTE,
                            DateTimePartPrecision.SHORT,
                            DateTimePartPrecision.LONG,
                            true,
                        ),
                    ),
                ),
            ),
        )
        val original = fixtureMessage("1", text = formatted)
        val output = ByteArrayOutputStream()
        JsonWriter().write(sequenceOf(original), output)

        assertEquals(listOf(original), ExportJsonReader().read(output.toByteArray()))
        val json = output.toString(Charsets.UTF_8)
        assertTrue(json.contains("\"type\":\"text_url\",\"parameters\":{\"url\":\"https://example.com/a\"}"))
        assertTrue(json.contains("\"custom_emoji_id\":\"${Long.MAX_VALUE}\""))
    }

    @Test
    fun strictJsonReadersShareAnExplicitDepthLimitAndRejectHostileNestingWithoutStackOverflow() {
        val exactlyAtLimit = "[".repeat(MAX_EXPORT_JSON_DEPTH) + "null" + "]".repeat(MAX_EXPORT_JSON_DEPTH)
        requireNoDuplicateJsonKeys(exactlyAtLimit, MAX_EXPORT_JSON_DEPTH)

        val oneLevelTooDeep = "[".repeat(MAX_EXPORT_JSON_DEPTH + 1) + "null" +
            "]".repeat(MAX_EXPORT_JSON_DEPTH + 1)
        assertThrows(IllegalArgumentException::class.java) {
            requireNoDuplicateJsonKeys(oneLevelTooDeep, MAX_EXPORT_JSON_DEPTH)
        }

        // This is intentionally far beyond a safe recursive-parser depth. Both public readers
        // must reject it in the bounded strict scanner, before kotlinx.serialization sees it.
        val hostile = "[".repeat(10_000) + "null" + "]".repeat(10_000)
        assertThrows(IllegalArgumentException::class.java) {
            ExportJsonReader(maximumDepth = MAX_EXPORT_JSON_DEPTH).read(hostile.toByteArray())
        }
        assertThrows(IllegalArgumentException::class.java) {
            ManifestReader(maximumDepth = MAX_EXPORT_JSON_DEPTH).read(hostile.toByteArray())
        }
    }

    @Test
    fun formattedTextRejectsInvalidTdlibBoundariesOrderNestingAndParameters() {
        ExportFormattedText(
            "link",
            listOf(
                ExportTextEntity(
                    0, 4, ExportTextEntityType.TEXT_URL,
                    TextEntityParameters.TextUrl("https://example.com/"),
                ),
                ExportTextEntity(0, 4, ExportTextEntityType.BOLD),
            ),
        )
        assertThrows(IllegalArgumentException::class.java) {
            ExportFormattedText(
                "link",
                listOf(
                    ExportTextEntity(0, 4, ExportTextEntityType.BOLD),
                    ExportTextEntity(
                        0, 4, ExportTextEntityType.TEXT_URL,
                        TextEntityParameters.TextUrl("https://example.com/"),
                    ),
                ),
            )
        }
        assertThrows(IllegalArgumentException::class.java) {
            ExportFormattedText("😀", listOf(ExportTextEntity(1, 1, ExportTextEntityType.BOLD)))
        }
        assertThrows(IllegalArgumentException::class.java) {
            ExportFormattedText(
                "abcdef",
                listOf(
                    ExportTextEntity(0, 4, ExportTextEntityType.BOLD),
                    ExportTextEntity(2, 4, ExportTextEntityType.ITALIC),
                ),
            )
        }
        assertThrows(IllegalArgumentException::class.java) {
            ExportFormattedText(
                "abcdef",
                listOf(
                    ExportTextEntity(2, 2, ExportTextEntityType.BOLD),
                    ExportTextEntity(0, 6, ExportTextEntityType.ITALIC),
                ),
            )
        }
        assertThrows(IllegalArgumentException::class.java) {
            ExportTextEntity(0, 1, ExportTextEntityType.BOLD, TextEntityParameters.PreCode("kotlin"))
        }
        assertThrows(IllegalArgumentException::class.java) {
            ExportFormattedText(
                "abcdef",
                listOf(
                    ExportTextEntity(0, 6, ExportTextEntityType.CODE),
                    ExportTextEntity(1, 2, ExportTextEntityType.BOLD),
                ),
            )
        }
    }

    @Test
    fun tdlib186NestingStateMachineMatchesPreContinuousQuoteAndSplittableRules() {
        val dateTime = TextEntityParameters.DateTime(
            1_700_000_000,
            DateTimeFormat(DateTimeFormatKind.ORIGINAL),
        )
        // TDLib explicitly allows every pre, continuous, and splittable type inside a quote.
        val quoteChildren = listOf(
            ExportTextEntity(1, 2, ExportTextEntityType.MENTION),
            ExportTextEntity(1, 2, ExportTextEntityType.HASHTAG),
            ExportTextEntity(1, 2, ExportTextEntityType.CASHTAG),
            ExportTextEntity(1, 2, ExportTextEntityType.BOT_COMMAND),
            ExportTextEntity(1, 2, ExportTextEntityType.URL),
            ExportTextEntity(1, 2, ExportTextEntityType.EMAIL_ADDRESS),
            ExportTextEntity(1, 2, ExportTextEntityType.PHONE_NUMBER),
            ExportTextEntity(1, 2, ExportTextEntityType.BANK_CARD_NUMBER),
            ExportTextEntity(1, 2, ExportTextEntityType.CODE),
            ExportTextEntity(1, 2, ExportTextEntityType.PRE),
            ExportTextEntity(1, 2, ExportTextEntityType.PRE_CODE, TextEntityParameters.PreCode("kotlin")),
            ExportTextEntity(1, 2, ExportTextEntityType.DATE_TIME, dateTime),
            ExportTextEntity(1, 2, ExportTextEntityType.BOLD),
            ExportTextEntity(1, 2, ExportTextEntityType.ITALIC),
            ExportTextEntity(1, 2, ExportTextEntityType.UNDERLINE),
            ExportTextEntity(1, 2, ExportTextEntityType.STRIKETHROUGH),
            ExportTextEntity(1, 2, ExportTextEntityType.SPOILER),
            ExportTextEntity(1, 2, ExportTextEntityType.TEXT_URL, TextEntityParameters.TextUrl("https://example.com/")),
            ExportTextEntity(1, 2, ExportTextEntityType.MENTION_NAME, TextEntityParameters.MentionName("1")),
            ExportTextEntity(1, 2, ExportTextEntityType.CUSTOM_EMOJI, TextEntityParameters.CustomEmoji("-1")),
            ExportTextEntity(1, 2, ExportTextEntityType.MEDIA_TIMESTAMP, TextEntityParameters.MediaTimestamp(0)),
        )
        quoteChildren.forEach { child ->
            assertEquals(
                2,
                ExportFormattedText(
                    "abcdef",
                    listOf(ExportTextEntity(0, 6, ExportTextEntityType.BLOCK_QUOTE), child),
                ).entities.size,
            )
        }

        // Continuous entities may contain a style, but not another continuous entity or quote.
        ExportFormattedText(
            "abcdef",
            listOf(
                ExportTextEntity(0, 6, ExportTextEntityType.URL),
                ExportTextEntity(1, 2, ExportTextEntityType.BOLD),
            ),
        )
        listOf(ExportTextEntityType.MENTION, ExportTextEntityType.BLOCK_QUOTE).forEach { child ->
            assertThrows(IllegalArgumentException::class.java) {
                ExportFormattedText(
                    "abcdef",
                    listOf(
                        ExportTextEntity(0, 6, ExportTextEntityType.URL),
                        ExportTextEntity(1, 2, child),
                    ),
                )
            }
        }

        // Every pre category is a leaf and cannot be nested under continuous/style ancestors.
        val preEntities = listOf(
            ExportTextEntity(0, 6, ExportTextEntityType.CODE),
            ExportTextEntity(0, 6, ExportTextEntityType.PRE),
            ExportTextEntity(0, 6, ExportTextEntityType.PRE_CODE, TextEntityParameters.PreCode("kotlin")),
            ExportTextEntity(0, 6, ExportTextEntityType.DATE_TIME, dateTime),
        )
        preEntities.forEach { pre ->
            assertThrows(IllegalArgumentException::class.java) {
                ExportFormattedText(
                    "abcdef",
                    listOf(pre, ExportTextEntity(1, 2, ExportTextEntityType.BOLD)),
                )
            }
            listOf(ExportTextEntityType.URL, ExportTextEntityType.BOLD).forEach { outer ->
                assertThrows(IllegalArgumentException::class.java) {
                    ExportFormattedText(
                        "abcdefgh",
                        listOf(
                            ExportTextEntity(0, 8, outer),
                            pre.copy(offset = 1, length = 2),
                        ),
                    )
                }
            }
        }

        // Pre entities contain nothing and can only themselves be nested under quotes.
        listOf(ExportTextEntityType.BOLD, ExportTextEntityType.URL, ExportTextEntityType.BLOCK_QUOTE).forEach { nestedType ->
            assertThrows(IllegalArgumentException::class.java) {
                ExportFormattedText(
                    "abcdef",
                    listOf(
                        ExportTextEntity(0, 6, ExportTextEntityType.DATE_TIME, dateTime),
                        ExportTextEntity(1, 2, nestedType),
                    ),
                )
            }
        }
        listOf(
            ExportTextEntityType.BLOCK_QUOTE to ExportTextEntityType.BLOCK_QUOTE,
            ExportTextEntityType.BLOCK_QUOTE to ExportTextEntityType.EXPANDABLE_BLOCK_QUOTE,
            ExportTextEntityType.EXPANDABLE_BLOCK_QUOTE to ExportTextEntityType.BLOCK_QUOTE,
            ExportTextEntityType.EXPANDABLE_BLOCK_QUOTE to ExportTextEntityType.EXPANDABLE_BLOCK_QUOTE,
        ).forEach { (outer, inner) ->
            assertThrows(IllegalArgumentException::class.java) {
                ExportFormattedText(
                    "abcdef",
                    listOf(ExportTextEntity(0, 6, outer), ExportTextEntity(1, 2, inner)),
                )
            }
        }
        // A style layer does not hide two otherwise non-nestable semantic entities.
        assertThrows(IllegalArgumentException::class.java) {
            ExportFormattedText(
                "abcdef",
                listOf(
                    ExportTextEntity(0, 6, ExportTextEntityType.URL),
                    ExportTextEntity(1, 4, ExportTextEntityType.BOLD),
                    ExportTextEntity(2, 2, ExportTextEntityType.MENTION),
                ),
            )
        }

        // Same-type nesting and mergeable adjacent splittable entities are non-canonical.
        assertThrows(IllegalArgumentException::class.java) {
            ExportFormattedText(
                "abcdef",
                listOf(
                    ExportTextEntity(0, 6, ExportTextEntityType.URL),
                    ExportTextEntity(1, 2, ExportTextEntityType.URL),
                ),
            )
        }
        assertThrows(IllegalArgumentException::class.java) {
            ExportFormattedText(
                "abcdef",
                listOf(
                    ExportTextEntity(0, 3, ExportTextEntityType.BOLD),
                    ExportTextEntity(3, 3, ExportTextEntityType.BOLD),
                ),
            )
        }
    }

    @Test
    fun manyNonAdjacentStylesValidateWithoutQuadraticAncestorWalk() {
        val count = 25_000
        val entities = (0 until count).map { index ->
            ExportTextEntity(
                offset = index * 2,
                length = 1,
                type = ExportTextEntityType.BOLD,
            )
        }
        assertEquals(count, ExportFormattedText("x".repeat(count * 2), entities).entities.size)
    }

    @Test
    fun textUrlAcceptsCanonicalTdlibLinkDomains() {
        listOf(
            "https://example.com/a",
            "http://example.com/",
            "tg://resolve?domain=telegram",
            "ton://transfer/address",
            "tonsite://example.ton/path",
        ).forEach {
            TextEntityParameters.TextUrl(it)
        }
        listOf(
            "https:/missing-authority",
            "https:opaque",
            "https://EXAMPLE.com/",
            "https://example.com",
            "https://example.com:00443/",
            "https://example.com?query=1",
            "tg:resolve",
            "tg://Resolve?domain=telegram",
            "tg://resolve:443/",
            "ton://bad.host/path",
            "tonsite://Example.ton/path",
            "ftp://example.com/a",
        ).forEach {
            assertThrows(IllegalArgumentException::class.java) { TextEntityParameters.TextUrl(it) }
        }
        TextEntityParameters.TextUrl("tg://resolve/")
    }

    @Test
    fun tdlib186EntityParametersUseExactIdentifierAndCleanInputBounds() {
        TextEntityParameters.MentionName("1")
        TextEntityParameters.MentionName(((1L shl 40) - 1).toString())
        listOf("0", "-1", (1L shl 40).toString(), Long.MAX_VALUE.toString()).forEach { invalid ->
            assertThrows(IllegalArgumentException::class.java) { TextEntityParameters.MentionName(invalid) }
        }

        TextEntityParameters.CustomEmoji(Long.MIN_VALUE.toString())
        TextEntityParameters.CustomEmoji(Long.MAX_VALUE.toString())
        assertThrows(IllegalArgumentException::class.java) { TextEntityParameters.CustomEmoji("0") }
        assertThrows(IllegalArgumentException::class.java) {
            TextEntityParameters.DateTime(0, DateTimeFormat(DateTimeFormatKind.ORIGINAL))
        }

        val longLanguage = "language-" + "x".repeat(20_000)
        assertEquals(longLanguage, TextEntityParameters.PreCode(longLanguage).language)
        // Values returned by td_api are already the output of clean_input_string; altered input is rejected.
        listOf("tab\there", "carriage\rreturn", "removed\u202e", "vertical\u0333").forEach { unclean ->
            assertThrows(IllegalArgumentException::class.java) { TextEntityParameters.PreCode(unclean) }
        }
        assertThrows(IllegalArgumentException::class.java) {
            TextEntityParameters.PreCode("x".repeat(34_997))
        }
    }

    @Test
    fun tdlib186PriorityMakesQuoteAndContinuousOuterBeforeBold() {
        val bold = ExportTextEntity(0, 4, ExportTextEntityType.BOLD)
        val quote = ExportTextEntity(0, 4, ExportTextEntityType.BLOCK_QUOTE)
        val textUrl = ExportTextEntity(
            0, 4, ExportTextEntityType.TEXT_URL,
            TextEntityParameters.TextUrl("https://example.com/"),
        )
        ExportFormattedText("link", listOf(quote, bold))
        ExportFormattedText("link", listOf(textUrl, bold))
        listOf(listOf(bold, quote), listOf(bold, textUrl)).forEach { reverse ->
            assertThrows(IllegalArgumentException::class.java) { ExportFormattedText("link", reverse) }
        }
    }

    @Test
    fun strictJsonReaderRejectsDuplicateUnknownWrongAndMaliciousEntityFields() {
        val output = ByteArrayOutputStream()
        JsonWriter().write(
            sequenceOf(
                fixtureMessage(
                    "1",
                    text = ExportFormattedText(
                        "link",
                        listOf(
                            ExportTextEntity(
                                0, 4, ExportTextEntityType.TEXT_URL,
                                TextEntityParameters.TextUrl("https://example.com/"),
                            ),
                        ),
                    ),
                ),
            ),
            output,
        )
        val valid = output.toString(Charsets.UTF_8)
        listOf(
            valid.replaceFirst("{", "{\"schema_version\":\"$EXPORT_SCHEMA_V1\","),
            valid.replace("\"parameters\":{\"url\":", "\"parameters\":{\"evil\":1,\"url\":"),
            valid.replace("\"offset\":0", "\"offset\":\"0\""),
            valid.replace("https://example.com", "javascript:alert(1)"),
            valid.replace("\"length\":4", "\"length\":99"),
        ).forEach { attack ->
            assertThrows(Exception::class.java) { ExportJsonReader().read(attack.toByteArray()) }
        }
        assertThrows(Exception::class.java) {
            ExportJsonReader().read(valid.toByteArray() + byteArrayOf(0xc3.toByte()))
        }
    }

    @Test
    fun stableOrderUsesNumericLongInsteadOfLexicographicKeys() {
        val orderedIds = listOf(Long.MIN_VALUE, 9, 10, 99, 100, Long.MAX_VALUE)
        val output = ByteArrayOutputStream()
        JsonWriter().write(orderedIds.asSequence().map { fixtureMessage(it.toString(), sentAt = 1) }, output)
        assertEquals(orderedIds.map(Long::toString), ExportJsonReader().read(output.toByteArray()).map { it.messageId })

        assertThrows(IllegalArgumentException::class.java) {
            JsonWriter().write(sequenceOf(fixtureMessage("10", 1), fixtureMessage("9", 1)), ByteArrayOutputStream())
        }
        listOf("01", "+1", "-0", "9223372036854775808").forEach { invalid ->
            assertThrows(IllegalArgumentException::class.java) { fixtureMessage(invalid) }
        }
    }

    @Test
    fun jsonStreamsOneHundredThousandMessagesWithoutMaterializingInput() {
        var produced = 0
        val messages = sequence {
            repeat(100_000) { index ->
                produced++
                yield(fixtureMessage(index.toString(), sentAt = index.toLong()))
            }
        }
        val output = CountingOutputStream()
        val receipt = JsonWriter().write(messages, output)

        assertEquals(100_000, produced)
        assertTrue(receipt.byteLength > 20_000_000)
        assertEquals(receipt.byteLength, output.count)
    }

    @Test
    fun htmlEscapesContextsHasNoJavaScriptAndNeverSplitsAlbumAcrossPages() {
        val pages = linkedMapOf<String, ByteArrayOutputStream>()
        val media = ExportMedia(
            "media/photo & click=.jpg", "photo", "image/jpeg", "<img src=x onerror=1>",
            0, 0, sha256Hex(byteArrayOf()),
        )
        val messages = sequenceOf(
            fixtureMessage("1", text = "<script>alert('x')</script> 😀"),
            fixtureMessage("2", albumId = "album-a", media = listOf(media)),
            fixtureMessage("3", albumId = "album-a"),
            fixtureMessage("4", text = "tail"),
        )
        val receipts = HtmlWriter(messagesPerPage = 2).write(messages) { name ->
            ByteArrayOutputStream().also { pages[name] = it }
        }

        // One first-message page, one indivisible two-message album page, one tail page, and index.html.
        assertEquals(4, receipts.size)
        val html = pages.values.joinToString("\n") { it.toString(Charsets.UTF_8) }
        assertFalse(html.contains("<script"))
        assertFalse(html.contains("onclick=\"alert"))
        assertTrue(html.contains("&lt;script&gt;"))
        assertTrue(html.contains("😀"))
        assertTrue(html.contains("Content-Security-Policy"))
        assertTrue(html.contains("default-src 'none'"))
        assertTrue(html.contains("Alice &amp; Bob"))
        val pageContainingAlbum = pages.values.single {
            val value = it.toString(Charsets.UTF_8)
            value.contains("photo%20%26%20click%3D.jpg") && value.countOccurrences("class=\"message\"") == 2
        }.toString(Charsets.UTF_8)
        assertEquals(2, pageContainingAlbum.countOccurrences("class=\"message\""))
        assertTrue(pageContainingAlbum.contains("photo%20%26%20click%3D.jpg"))
        val firstPage = pages.getValue("messages-0001.html").toString(Charsets.UTF_8)
        val secondPage = pages.getValue("messages-0002.html").toString(Charsets.UTF_8)
        val thirdPage = pages.getValue("messages-0003.html").toString(Charsets.UTF_8)
        assertTrue(firstPage.contains("messages-0002.html\">下一页"))
        assertTrue(secondPage.contains("messages-0001.html\">上一页"))
        assertTrue(secondPage.contains("messages-0003.html\">下一页"))
        assertTrue(thirdPage.contains("messages-0002.html\">上一页"))
        assertFalse(firstPage.contains("上一页"))
        assertFalse(thirdPage.contains("下一页"))
    }

    @Test
    fun htmlProductionPathStreamsOneHundredThousandMessagesWithDiskIndexes() {
        val scratch = createTempDirectory("html-scale-").toFile()
        var produced = 0
        try {
            val receipts = HtmlWriter(messagesPerPage = 500).write(
                messages = sequence {
                    repeat(100_000) { index ->
                        produced++
                        yield(fixtureMessage(index.toString(), sentAt = index.toLong()))
                    }
                },
                scratchDirectory = scratch,
            ) { CountingOutputStream() }
            assertEquals(100_000, produced)
            assertEquals(201, receipts.size)
            assertTrue(scratch.listFiles().orEmpty().none(File::isDirectory))
        } finally {
            scratch.deleteRecursively()
        }
    }

    @Test
    fun htmlRejectsPathologicalSingleAlbumAtTheConfiguredBound() {
        assertThrows(IllegalArgumentException::class.java) {
            HtmlWriter(messagesPerPage = 2, maximumAlbumMessages = 2).write(
                sequenceOf(
                    fixtureMessage("1", albumId = "album"),
                    fixtureMessage("2", albumId = "album"),
                    fixtureMessage("3", albumId = "album"),
                ),
            ) { CountingOutputStream() }
        }
    }

    @Test
    fun htmlRepliesUseStableSafeAnchorsAcrossPages() {
        val pages = linkedMapOf<String, ByteArrayOutputStream>()
        HtmlWriter(messagesPerPage = 1).write(
            sequenceOf(
                fixtureMessage("9"),
                fixtureMessage("10", reply = ReplyReference("9", ReplyAvailability.EXPORTED)),
            ),
        ) { name -> ByteArrayOutputStream().also { pages[name] = it } }
        val anchor = "message-" + sha256Hex("9".toByteArray()).take(24)
        assertTrue(pages.getValue("messages-0001.html").toString(Charsets.UTF_8).contains("id=\"$anchor\""))
        assertTrue(
            pages.getValue("messages-0002.html").toString(Charsets.UTF_8)
                .contains("href=\"messages-0001.html#$anchor\""),
        )
    }

    @Test
    fun htmlEntryNameTransformIsAppliedToFilesAndEveryInternalLink() {
        val pages = linkedMapOf<String, ByteArrayOutputStream>()
        val transform: (String) -> String = { name -> "published-$name" }
        val receipts = HtmlWriter(messagesPerPage = 1, entryNameTransform = transform).write(
            sequenceOf(
                fixtureMessage("9"),
                fixtureMessage("10", reply = ReplyReference("9", ReplyAvailability.EXPORTED)),
            ),
        ) { name -> ByteArrayOutputStream().also { pages[name] = it } }

        assertEquals(
            setOf("published-messages-0001.html", "published-messages-0002.html", "published-index.html"),
            receipts.mapTo(mutableSetOf(), ArtifactReceipt::entryName),
        )
        val first = pages.getValue("published-messages-0001.html").toString(Charsets.UTF_8)
        val second = pages.getValue("published-messages-0002.html").toString(Charsets.UTF_8)
        val index = pages.getValue("published-index.html").toString(Charsets.UTF_8)
        val anchor = "message-" + sha256Hex("9".toByteArray()).take(24)
        assertTrue(first.contains("href=\"published-index.html\""))
        assertTrue(first.contains("href=\"published-messages-0002.html\""))
        assertTrue(second.contains("href=\"published-index.html\""))
        assertTrue(second.contains("href=\"published-messages-0001.html#$anchor\""))
        assertTrue(index.contains("href=\"published-messages-0001.html\""))
        assertTrue(index.contains("href=\"published-messages-0002.html\""))
    }

    @Test
    fun manifestExcludesItselfAndIncludesExpectedZipCount() {
        val entry = ArtifactReceipt("messages.json", 2, sha256Hex("{}".toByteArray()))
        val manifest = ManifestWriter().create(listOf(entry), listOf(textManifestRecord("1")))
        val output = ByteArrayOutputStream()
        val manifestReceipt = ManifestWriter().write(manifest, output)
        val json = output.toString(Charsets.UTF_8)

        assertEquals(2, manifest.expectedZipEntryCount)
        assertTrue(json.contains("\"manifest_self_excluded\":true"))
        assertTrue(json.contains("\"expected_zip_entry_count\":2"))
        assertFalse(json.substringAfter("\"entries\":").contains("manifest.json"))
        assertEquals(MANIFEST_ENTRY_NAME, manifestReceipt.entryName)
        assertThrows(IllegalArgumentException::class.java) {
            ManifestWriter().create(listOf(manifestReceipt), listOf(textManifestRecord("1")))
        }
    }

    @Test
    fun manifestRequiresEvidenceAndStronglyBindsMediaReceipts() {
        val mediaBytes = "media".toByteArray()
        val mediaReceipt = ArtifactReceipt("media/a.bin", mediaBytes.size.toLong(), sha256Hex(mediaBytes))
        assertThrows(IllegalArgumentException::class.java) { ManifestWriter().create(listOf(mediaReceipt), emptyList()) }
        assertThrows(IllegalArgumentException::class.java) {
            ManifestWriter().create(
                listOf(mediaReceipt),
                listOf(mediaManifestRecord("1", mediaReceipt.copy(sha256 = "0".repeat(64)))),
            )
        }

        val partial = ManifestWriter().create(
            listOf(mediaReceipt),
            listOf(
                textManifestRecord("1"),
                mediaManifestRecord("2", null, ManifestItemStatus.MISSING, "not available"),
            ),
        )
        assertEquals(ArchiveResultStatus.PARTIAL, partial.resultStatus)
        assertThrows(IllegalArgumentException::class.java) {
            ManifestWriter().create(
                listOf(mediaReceipt),
                listOf(textManifestRecord("1"), textManifestRecord("1")),
            )
        }
    }

    @Test
    fun manifestReaderRejectsDuplicateKeysAndNonCanonicalTimestamp() {
        val manifest = ManifestWriter().create(emptyList(), listOf(textManifestRecord("1")))
        val output = ByteArrayOutputStream()
        ManifestWriter().write(manifest, output)
        val valid = output.toString(Charsets.UTF_8)
        assertEquals(manifest, ManifestReader().read(valid.toByteArray()))

        val duplicate = valid.replaceFirst("{", "{\"schema_version\":\"$EXPORT_SCHEMA_V1\",")
        assertThrows(IllegalArgumentException::class.java) { ManifestReader().read(duplicate.toByteArray()) }

        val nonCanonical = valid.replace("1970-01-01T00:00:01Z", "1970-01-01T01:00:01+01:00")
        assertThrows(IllegalArgumentException::class.java) { ManifestReader().read(nonCanonical.toByteArray()) }

        val first = ArtifactReceipt("a.bin", 0, "0".repeat(64))
        val second = ArtifactReceipt("b.bin", 0, "1".repeat(64))
        val ordered = ManifestWriter().create(listOf(first, second), listOf(textManifestRecord("1")))
        assertThrows(IllegalArgumentException::class.java) {
            ArchiveManifest(listOf(second, first), ordered.records, ordered.resultStatus)
        }
        val orderedOutput = ByteArrayOutputStream()
        ManifestWriter().write(ordered, orderedOutput)
        val orderedJson = orderedOutput.toString(Charsets.UTF_8)
        val firstJson = "{\"entry_name\":\"a.bin\",\"byte_length\":0,\"sha256\":\"${"0".repeat(64)}\"}"
        val secondJson = "{\"entry_name\":\"b.bin\",\"byte_length\":0,\"sha256\":\"${"1".repeat(64)}\"}"
        val reversedArtifacts = orderedJson.replace("$firstJson,$secondJson", "$secondJson,$firstJson")
        assertTrue(reversedArtifacts != orderedJson)
        assertThrows(IllegalArgumentException::class.java) {
            ManifestReader().read(reversedArtifacts.toByteArray())
        }
    }

    @Test
    fun manifestUsesCanonicalSignedLongIdsAndNumericStableOrdering() {
        val ids = listOf(Long.MIN_VALUE, 9L, 10L, Long.MAX_VALUE)
        val manifest = ManifestWriter().create(
            emptyList(),
            ids.reversed().map { textManifestRecord(it.toString(), sentAt = 1) },
        )
        assertEquals(ids.map(Long::toString), manifest.records.map(ManifestRecord::messageId))
        val output = ByteArrayOutputStream()
        ManifestWriter().write(manifest, output)
        assertEquals(ids.map(Long::toString), ManifestReader().read(output.toByteArray()).records.map { it.messageId })

        listOf("01", "+1", "-0", "9223372036854775808", "-9223372036854775809").forEach { invalid ->
            assertThrows(IllegalArgumentException::class.java) { textManifestRecord(invalid, sentAt = 1) }
        }
        val nonCanonicalJson = output.toString(Charsets.UTF_8).replaceFirst(
            "\"message_id\":\"${Long.MIN_VALUE}\"",
            "\"message_id\":\"-0\"",
        )
        assertThrows(IllegalArgumentException::class.java) { ManifestReader().read(nonCanonicalJson.toByteArray()) }
    }

    @Test
    fun strictJsonRequiresPairedUnicodeSurrogatesAndRoundTripsWithoutReplacement() {
        val output = ByteArrayOutputStream()
        JsonWriter().write(sequenceOf(fixtureMessage("1", text = "emoji 😀")), output)
        val raw = output.toString(Charsets.UTF_8)
        val escapedPair = raw.replace("😀", "\\uD83D\\uDE00")
        val decoded = ExportJsonReader().read(escapedPair.toByteArray()).single()
        assertEquals("emoji 😀", decoded.text?.text)
        val second = ByteArrayOutputStream()
        JsonWriter().write(sequenceOf(decoded), second)
        assertFalse(second.toString(Charsets.UTF_8).contains("�"))

        listOf("\\uD83D", "\\uDE00", "\\uD83D\\u0041", "\\uD83Dx").forEach { malformed ->
            val attack = raw.replace("emoji 😀", "emoji $malformed")
            assertThrows(IllegalArgumentException::class.java) { ExportJsonReader().read(attack.toByteArray()) }
        }
        val loneHigh = "\uD800"
        assertThrows(IllegalArgumentException::class.java) { ExportFormattedText(loneHigh) }
        assertThrows(IllegalArgumentException::class.java) { ExportMessage(
            "1", "chat", loneHigh, "sender", "name", "user", 1,
        ) }
        assertThrows(IllegalArgumentException::class.java) { StringWriter().also { it.jsonString(loneHigh) } }
    }

    @Test
    fun listModelsTakeImmutableDefensiveSnapshots() {
        val entitySource = mutableListOf(ExportTextEntity(0, 1, ExportTextEntityType.BOLD))
        val formatted = ExportFormattedText("a", entitySource)
        entitySource.clear()
        assertEquals(1, formatted.entities.size)
        assertThrows(UnsupportedOperationException::class.java) {
            (formatted.entities as MutableList).clear()
        }

        val mediaSource = mutableListOf<ExportMedia>()
        val message = fixtureMessage("1", media = mediaSource)
        mediaSource += ExportMedia("media/a", "document", "application/octet-stream", null, 0, 0, sha256Hex(byteArrayOf()))
        assertTrue(message.media.isEmpty())

        val recordSource = mutableListOf(textManifestRecord("1"))
        val manifest = ArchiveManifest(emptyList(), recordSource, ArchiveResultStatus.COMPLETE)
        recordSource.clear()
        assertEquals(1, manifest.records.size)
        assertThrows(UnsupportedOperationException::class.java) {
            (manifest.records as MutableList).clear()
        }

        val volumeSource = mutableListOf(VolumeArtifact("a", 1))
        val volume = PlannedVolume(1, volumeSource, 1)
        volumeSource.clear()
        assertEquals(1, volume.artifacts.size)
    }

    @Test
    fun volumePlannerKeepsAlbumsIndivisibleAndRejectsOversizedGroup() {
        val planned = VolumePlanner(10).plan(
            listOf(
                VolumeArtifact("a", 6),
                VolumeArtifact("b", 4, "album"),
                VolumeArtifact("c", 4, "album"),
            ),
        )
        assertEquals(2, planned.size)
        assertEquals(listOf("b", "c"), planned[1].artifacts.map { it.key })
        assertThrows(IllegalArgumentException::class.java) {
            VolumePlanner(7).plan(listOf(VolumeArtifact("b", 4, "album"), VolumeArtifact("c", 4, "album")))
        }
        assertThrows(IllegalArgumentException::class.java) {
            VolumePlanner(20).plan(
                listOf(VolumeArtifact("a", 1, "album"), VolumeArtifact("b", 1), VolumeArtifact("c", 1, "album")),
            )
        }
        assertThrows(IllegalArgumentException::class.java) {
            VolumePlanner(20).plan(listOf(VolumeArtifact("same", 1), VolumeArtifact("same", 1)))
        }
    }

    @Test
    fun domainToStringsDoNotLeakContentIdsNamesOrPaths() {
        val message = fixtureMessage("777", sentAt = 1, text = "private body")
        val artifact = InMemoryVerifiedArtifact("private/path.txt", "text/plain", "secret".toByteArray())
        assertFalse(message.toString().contains("777"))
        assertFalse(message.toString().contains("private body"))
        val formatted = ExportFormattedText(
            "secret content",
            listOf(
                ExportTextEntity(
                    0, 6, ExportTextEntityType.TEXT_URL,
                    TextEntityParameters.TextUrl("https://secret.example/private"),
                ),
            ),
        )
        assertFalse(formatted.toString().contains("secret content"))
        assertFalse(formatted.entities.single().toString().contains("secret.example"))
        assertFalse(formatted.entities.single().parameters.toString().contains("secret.example"))
        assertFalse(artifact.toString().contains("private/path"))
        assertFalse(VolumeArtifact("secret-key", 1, "secret-album").toString().contains("secret-key"))
        assertFalse(VolumeArtifact("secret-key", 1, "secret-album").toString().contains("secret-album"))
    }

    @Test
    fun decoderRegistrySelectsAndChecksVersionedPayloads() {
        val artifact = InMemoryVerifiedArtifact("payload.bin", "application/octet-stream", byteArrayOf())
        val decoder = object : ExportPayloadDecoder {
            override val schemaVersion = EXPORT_SCHEMA_V1
            override fun decode(artifact: VerifiedArtifact) = VersionedExportPayload(
                schemaVersion = EXPORT_SCHEMA_V1,
                messages = sequenceOf(fixtureMessage("1")),
            )
        }
        val registry = ExportPayloadDecoderRegistry(listOf(decoder))

        assertEquals("1", registry.decode(EXPORT_SCHEMA_V1, artifact).messages.single().messageId)
        assertThrows(IllegalArgumentException::class.java) { registry.decode("unknown/v9", artifact) }
        assertThrows(IllegalArgumentException::class.java) {
            ExportPayloadDecoderRegistry(listOf(decoder, decoder))
        }
    }

    private fun fixtureMessage(
        id: String,
        sentAt: Long = id.toLongOrNull()?.takeIf { it in 0..253_402_300_799L } ?: 1,
        text: String? = null,
        caption: String? = null,
        reply: ReplyReference? = null,
        albumId: String? = null,
        media: List<ExportMedia> = emptyList(),
    ) = ExportMessage(
        messageId = id,
        chatId = "-100123",
        chatTitle = "Private <group>",
        senderId = "456",
        senderDisplayName = "Alice & Bob",
        senderKind = "user",
        sentAtEpochSeconds = sentAt,
        text = text?.let(::ExportFormattedText),
        caption = caption?.let(::ExportFormattedText),
        albumId = albumId,
        reply = reply,
        media = media,
    )

    private fun fixtureMessage(
        id: String,
        sentAt: Long = id.toLongOrNull()?.takeIf { it in 0..253_402_300_799L } ?: 1,
        text: ExportFormattedText,
    ) = fixtureMessage(id, sentAt, text = null).copy(text = text)

    private fun textManifestRecord(id: String, sentAt: Long = id.toLong()) = ManifestRecord(
        chatId = "chat", chatTitle = "Chat", messageId = id, sentAtEpochSeconds = sentAt,
        senderId = "sender", senderDisplayName = "Sender", senderKind = "user", text = "text", caption = null,
        mediaType = null, originalFileName = null, mimeType = null, declaredBytes = null, actualBytes = null,
        sha256 = null, artifactEntryName = null, acquisitionEngine = AcquisitionEngine.TDLIB,
        status = ManifestItemStatus.EXPORTED, failureReason = null,
    )

    private fun mediaManifestRecord(
        id: String,
        receipt: ArtifactReceipt?,
        status: ManifestItemStatus = ManifestItemStatus.EXPORTED,
        reason: String? = null,
    ) = ManifestRecord(
        chatId = "chat", chatTitle = "Chat", messageId = id, sentAtEpochSeconds = id.toLong(),
        senderId = "sender", senderDisplayName = "Sender", senderKind = "user", text = null, caption = null,
        mediaType = "document", originalFileName = "a.bin", mimeType = "application/octet-stream",
        declaredBytes = receipt?.byteLength, actualBytes = receipt?.byteLength, sha256 = receipt?.sha256,
        artifactEntryName = receipt?.entryName, acquisitionEngine = AcquisitionEngine.TDLIB,
        status = status, failureReason = reason,
    )

    private class CountingOutputStream : java.io.OutputStream() {
        var count = 0L
        override fun write(value: Int) { count++ }
        override fun write(buffer: ByteArray, offset: Int, length: Int) { count += length }
    }

    private fun String.countOccurrences(needle: String): Int = windowed(needle.length).count { it == needle }
}
