package io.github.lionelsy.zoteroreader.data.zotero

import io.github.lionelsy.zoteroreader.data.db.NoteStoredNotice
import kotlinx.serialization.SerializationException
import kotlinx.serialization.builtins.serializer
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.Reader
import java.io.StringReader
import java.util.Random

class ZoteroStreamingParserTest {

    private fun streamingLimits(
        maxElementTextChars: Int = MAX_STREAM_ELEMENT_TEXT_CHARS,
        maxElementNodes: Int = MAX_STREAM_ELEMENT_NODES
    ): StreamParseLimits = StreamParseLimits(
        maxElementTextChars = maxElementTextChars,
        fullBufferThresholdChars = 0,
        maxElementNodes = maxElementNodes
    )

    private fun parseStreaming(
        json: String,
        limits: StreamParseLimits = streamingLimits()
    ): ParsedItemsBatch = ZoteroJsonParser.parseItemsBatchStreaming(StringReader(json), limits)

    private fun parseStreamingWithStats(
        json: String,
        limits: StreamParseLimits = streamingLimits()
    ): StreamingParseOutcome =
        ZoteroJsonParser.parseItemsBatchStreamingWithStats(StringReader(json), limits)

    private fun assertMatchesLegacy(json: String, limits: StreamParseLimits = streamingLimits()) {
        val legacy = ZoteroJsonParser.parseItemsBatch(json)
        val outcome = parseStreamingWithStats(json, limits)
        assertEquals("streamed batch must equal legacy", legacy, outcome.batch)
    }

    private fun noteRecordJson(
        key: String,
        rawHtml: String,
        version: Long = 1L,
        parentItem: String = "ITEM0001"
    ): String {
        val encoded = ZoteroJsonParser.json.encodeToString(String.serializer(), rawHtml)
        return """[{"key":"$key","version":$version,"meta":[],"data":{"key":"$key","version":$version,"itemType":"note","parentItem":"$parentItem","note":$encoded}}]"""
    }

    private class ChunkedStringReader(
        private val text: String,
        private val maxChunk: Int
    ) : Reader() {
        private var index = 0

        override fun read(cbuf: CharArray, off: Int, len: Int): Int {
            if (index >= text.length) return -1
            if (len == 0) return 0
            val n = minOf(maxChunk, len, text.length - index)
            for (i in 0 until n) cbuf[off + i] = text[index + i]
            index += n
            return n
        }

        override fun close() = Unit
    }

    private class CountingCharReader(private val text: String, private val maxChunk: Int) : Reader() {
        var delivered = 0
        var readCalls = 0
        private var index = 0

        override fun read(cbuf: CharArray, off: Int, len: Int): Int {
            readCalls++
            if (index >= text.length) return -1
            if (len == 0) return 0
            val n = minOf(maxChunk, len, text.length - index)
            for (i in 0 until n) cbuf[off + i] = text[index + i]
            index += n
            delivered += n
            return n
        }

        override fun close() = Unit
    }

    private class RecordingSink : StrippedCharSink {
        val out = StringBuilder()
        var strippedCalls = 0

        override fun onEmit(ch: Char) {
            out.append(ch)
        }

        override fun onDataUriStripped() {
            strippedCalls++
        }
    }

    private data class StripResult(
        val output: String,
        val sink: RecordingSink,
        val maxPendingChars: Int
    )

    private fun stripStreaming(input: String, chunk: Int = 7): StripResult {
        val sink = RecordingSink()
        val stripper = StreamingBase64Stripper(sink)
        var i = 0
        while (i < input.length) {
            val end = minOf(input.length, i + chunk)
            stripper.feedAll(input.substring(i, end))
            i = end
        }
        stripper.finish()
        return StripResult(sink.out.toString(), sink, stripper.maxPendingChars)
    }

    @Test
    fun streamingParser_matchesLegacyOracleForSyntaxAndRecordCorpus() {
        val corpus = listOf(
            "[]",
            "{}",
            "null",
            "123",
            "-1.5e3",
            "true",
            "\"plain string root\"",
            """{"key":"SINGLE01","version":2,"data":{"key":"SINGLE01","version":2,"itemType":"journalArticle","title":"Single Root"}}""",
            """
            [
              {"key":"JRNL0001","version":5,"meta":{"creatorSummary":"Smith and Lee","parsedDate":"2020-01-02","numChildren":1},
               "data":{"key":"JRNL0001","version":5,"itemType":"journalArticle","title":"世界模型 \u4e16\u754c","creators":[{"creatorType":"author","lastName":"Smith","firstName":"A."},{"creatorType":"author","lastName":"Lee","firstName":"B."}],
                 "date":"2020","publicationTitle":"Journal","DOI":"10.1000/x","tags":[{"tag":"ml","type":1},{"tag":"阅读"}],"collections":["COL00001"],"extra":"Citation Key: smith2020"}},
              {"key":"ATT00001","version":6,"data":{"key":"ATT00001","version":6,"itemType":"attachment","parentItem":"JRNL0001","title":"PDF","linkMode":"imported_url","filename":"a.pdf","contentType":"application/pdf","md5":"abc","mtime":12,"tags":[{"tag":"pdf"}]}},
              {"key":"NOTE0001","version":7,"data":{"key":"NOTE0001","version":7,"itemType":"note","parentItem":"JRNL0001","note":"<p>Hello <b>world</b></p>","dateAdded":"2020-01-01","dateModified":"2020-01-02"}},
              {"key":"ANN00001","version":8,"data":{"key":"ANN00001","version":8,"itemType":"annotation","parentItem":"ATT00001","annotationType":"highlight","annotationText":" hi ","annotationComment":" note ","annotationColor":"#ffd400"}},
              {"key":"METAFAIL","version":-3,"meta":false,"data":{"key":"METAFAIL","version":-3,"itemType":"NOTE","note":"<p>Case-insensitive note</p>"}},
              {"broken":true},
              {"key":"MISSING01","version":11},
              {"key":"NOITEMTYPE","version":12,"data":{"key":"NOITEMTYPE","version":12}},
              {"key":"NOANNKEY","version":13,"data":{"key":"NOANNKEY","version":13,"itemType":"annotation","annotationType":"underline"}},
              {"key":"PREPRINT1","version":14,"data":{"key":"PREPRINT1","version":14,"itemType":"preprint","title":"Preprint","creators":[{"name":"Org Author"}]}},
              {"key":"UNKNOWNF","version":15,"unknown":{"a":[1,2,3]},"data":{"key":"UNKNOWNF","version":15,"itemType":"book","title":"Book","extra":"DOI: 10.1/xyz","deleted":true}},
              {"key":"DUPKEY01","version":16,"data":{"key":"DUPKEY01","version":16,"itemType":"journalArticle","title":"First","title":"Second"}}
            ]
            """.trimIndent()
        )
        for (json in corpus) {
            assertMatchesLegacy(json)
        }
        val rich = parseStreamingWithStats(corpus.last())
        assertTrue(rich.stats.maxElementBufferPeakChars > 0)
        assertTrue(rich.stats.maxReducedElementChars > 0)
        assertEquals(0, rich.stats.oversizedNoteCount)
    }

    @Test
    fun matchesLegacyAcrossReaderChunkBoundaries() {
        val json = """
            [
              {"key":"JRNL0002","version":3,"data":{"key":"JRNL0002","version":3,"itemType":"journalArticle","title":"Chunked","creators":[{"creatorType":"author","lastName":"王"}],"tags":["a","b"]}},
              {"key":"NOTE0002","version":4,"data":{"key":"NOTE0002","version":4,"itemType":"note","parentItem":"JRNL0002","note":"<p>分块读取</p>"}},
              {"key":"ATT00002","version":5,"data":{"key":"ATT00002","version":5,"itemType":"attachment","parentItem":"JRNL0002","title":"A","linkMode":"linked_file","path":"attachments:storage:sub/dir/file.pdf"}}
            ]
        """.trimIndent()
        val legacy = ZoteroJsonParser.parseItemsBatch(json)
        for (chunk in listOf(1, 2, 3, 7, 64, 8192)) {
            val streamed = ZoteroJsonParser.parseItemsBatchStreaming(
                ChunkedStringReader(json, chunk),
                streamingLimits()
            )
            assertEquals("chunk=$chunk", legacy, streamed)
            val prefixLimits = StreamParseLimits(
                maxElementTextChars = MAX_STREAM_ELEMENT_TEXT_CHARS,
                fullBufferThresholdChars = 8,
                maxElementNodes = MAX_STREAM_ELEMENT_NODES
            )
            val prefixStreamed = ZoteroJsonParser.parseItemsBatchStreaming(
                ChunkedStringReader(json, chunk),
                prefixLimits
            )
            assertEquals("prefix threshold chunk=$chunk", legacy, prefixStreamed)
        }
    }

    @Test
    fun matchesLegacyForSmallNoteThresholdBoundary() {
        val exact1m = "<p>" + "A".repeat(999_993) + "</p>"
        assertEquals(1_000_000, ZoteroJsonParser.utf8ByteLength(exact1m))
        val overByOne = exact1m + "z"
        assertEquals(1_000_001, ZoteroJsonParser.utf8ByteLength(overByOne))
        val boundary = listOf(exact1m, overByOne)
        for ((index, html) in boundary.withIndex()) {
            val json = noteRecordJson("BOUND01", html)
            val outcome = parseStreamingWithStats(json)
            assertEquals(ZoteroJsonParser.parseItemsBatch(json), outcome.batch)
            val note = outcome.batch.notes.single()
            if (index == 0) {
                assertEquals(exact1m, note.htmlContent)
                assertEquals(0, outcome.stats.oversizedNoteCount)
            } else {
                assertTrue(note.htmlContent.endsWith(NoteStoredNotice.TRUNCATED_END_MARKER))
                assertEquals(1, outcome.stats.oversizedNoteCount)
            }
        }

        // Inline base64 note just above 1 MB: stripping keeps the notice and the short stripped body.
        val strippedHtml = "<p>头部</p><img src=\"data:image/png;base64," + "B".repeat(1_050_000) +
            "\" alt=\"x\" /><p>尾部</p>"
        val stripJson = noteRecordJson("BOUND02", strippedHtml)
        val stripOutcome = parseStreamingWithStats(stripJson)
        assertEquals(ZoteroJsonParser.parseItemsBatch(stripJson), stripOutcome.batch)
        val stripNote = stripOutcome.batch.notes.single()
        assertTrue(stripNote.htmlContent.startsWith(ZoteroJsonParser.OVERSIZED_BASE64_NOTICE_HTML))
        assertTrue(stripNote.htmlContent.contains("头部"))
        assertTrue(stripNote.htmlContent.contains("尾部"))
        assertTrue(stripNote.htmlContent.contains(NoteStoredNotice.OVERSIZED_INLINE_IMAGES_MARKER))
        assertEquals(1, stripOutcome.stats.oversizedNoteCount)

        // CJK 3-byte boundary: exactly 1,000,000 bytes stays verbatim; one more 'a' truncates.
        val cjkExact = "世".repeat(333_332) + "abcd"
        assertEquals(1_000_000, ZoteroJsonParser.utf8ByteLength(cjkExact))
        val cjkOver = cjkExact + "a"
        assertEquals(1_000_001, ZoteroJsonParser.utf8ByteLength(cjkOver))
        assertMatchesLegacy(noteRecordJson("BOUND03", cjkExact))
        assertMatchesLegacy(noteRecordJson("BOUND04", cjkOver))

        // Surrogate pair crossing the threshold: the trigger happens on the high surrogate.
        val surrogateCross = "<p>" + "a".repeat(999_995) + "😀" + "</p>"
        val surrogateJson = noteRecordJson("BOUND05", surrogateCross)
        val surrogateOutcome = parseStreamingWithStats(surrogateJson)
        assertEquals(ZoteroJsonParser.parseItemsBatch(surrogateJson), surrogateOutcome.batch)
        assertEquals(1, surrogateOutcome.stats.oversizedNoteCount)
    }

    @Test
    fun matchesLegacyForLargeInlineBase64StrippingMatrix() {
        val filler = "<p>" + "Z".repeat(1_000_000) + "</p>"
        val cases = listOf(
            "data:" + "x".repeat(90) + ";base64," + "A".repeat(100),
            "data:" + "x".repeat(91) + ";base64," + "A".repeat(100),
            "<img src=\"data:image/png;base64," + "Q".repeat(200) + "\">",
            "data:image/png" + "\"" + "x;base64," + "A".repeat(100),
            "data:image/p'ng;base64," + "A".repeat(100),
            "data:image/png;base64," + "A".repeat(63) + "tail",
            "data:image/png;base64," + "A".repeat(64) + "tail",
            "data:;base64," + "A".repeat(30) + "\n" + "B".repeat(33),
            "DaTa:image/png;BaSe64," + "aB09+/=_-".repeat(20),
            "data:data:image/png;base64," + "C".repeat(120),
            "data:data:" + "x".repeat(86) + ";base64," + "D".repeat(120) + "end",
            "data:bad\"header;base64," + "E".repeat(100),
            "\\u0064ata:;base64," + "F".repeat(100)
        )
        for ((index, caseText) in cases.withIndex()) {
            val html = "<p>case$index</p>" + caseText + filler
            val json = noteRecordJson("MATRIX%02d".format(index), html)
            val outcome = parseStreamingWithStats(json)
            val legacy = ZoteroJsonParser.parseItemsBatch(json)
            assertEquals("case $index: $caseText", legacy, outcome.batch)
            assertEquals("case $index must capture", 1, outcome.stats.oversizedNoteCount)
            assertTrue(outcome.stats.maxElementBufferPeakChars <= 1_000_512)
        }

        // JSON-level \u0064ata: / \u002F / \/ / \n escapes decode before stripping.
        val escapedNoteText = "<p>x</p>\\u0064ata:image\\u002Fpng;base64," + "H".repeat(40) + "\\n" + "I".repeat(40) +
            "<p>mid</p>data:image\\/png;base64," + "J".repeat(80) + "<p>tail</p>" + filler
        val escapedJson =
            """[{"key":"ESCAPED1","version":1,"data":{"key":"ESCAPED1","version":1,"itemType":"note","note":"$escapedNoteText"}}]"""
        val escapedOutcome = parseStreamingWithStats(escapedJson)
        assertEquals(ZoteroJsonParser.parseItemsBatch(escapedJson), escapedOutcome.batch)
        assertEquals(1, escapedOutcome.stats.oversizedNoteCount)
        val escapedNote = escapedOutcome.batch.notes.single()
        assertTrue(escapedNote.htmlContent.contains(NoteStoredNotice.OVERSIZED_INLINE_IMAGES_MARKER))
        assertTrue(escapedNote.plainText.contains("x"))
        assertTrue(escapedNote.plainText.contains("tail"))
    }

    @Test
    fun matchesLegacyForDuplicateDataAndNoteKeys() {
        val quotedBig = ZoteroJsonParser.json.encodeToString(String.serializer(), "<p>big</p>" + "A".repeat(1_000_001))
        val quotedOtherBig = ZoteroJsonParser.json.encodeToString(
            String.serializer(),
            "<p>second</p>" + "B".repeat(1_000_001)
        )
        val quotedSmall = ZoteroJsonParser.json.encodeToString(String.serializer(), "<p>small</p>")
        val cases = listOf(
            """[{"key":"DUP00001","data":{"itemType":"note","note":$quotedBig},"data":{"key":"DUP00001","itemType":"note","note":$quotedSmall}}]""",
            """[{"key":"DUP00002","data":{"itemType":"note","note":$quotedSmall},"data":{"key":"DUP00002","itemType":"note","note":$quotedBig}}]""",
            """[{"key":"DUP00003","data":{"itemType":"note","note":$quotedBig,"note":null}}]""",
            """[{"key":"DUP00004","data":{"itemType":"note","note":$quotedSmall,"note":$quotedBig}}]""",
            """[{"key":"DUP00005","data":{"itemType":"note","note":$quotedBig,"note":$quotedSmall}}]""",
            """[{"key":"DUP00006","data":{"itemType":"note","note":$quotedBig},"data":"not-an-object"}]""",
            """[{"key":"DUP00007","data":{"itemType":"note","note":$quotedBig,"note":$quotedOtherBig}}]"""
        )
        for ((index, json) in cases.withIndex()) {
            val outcome = parseStreamingWithStats(json)
            val legacy = ZoteroJsonParser.parseItemsBatch(json)
            assertEquals("duplicate case $index", legacy, outcome.batch)
        }
        val last = parseStreamingWithStats(cases.last())
        // Both oversized `note` values are intercepted while scanning; the last one wins for the record.
        assertEquals(2, last.stats.oversizedNoteCount)
        assertTrue(last.batch.notes.single().plainText.startsWith("second"))
    }

    @Test
    fun handlesEscapedKeysForOversizedNote() {
        val big = ZoteroJsonParser.json.encodeToString(
            String.serializer(),
            "<p>escaped</p>" + "A".repeat(1_000_001)
        )
        // Kotlin raw strings keep \u0064/\u0066 literal; JSON decodes the keys to data/note.
        val json = """[{"key":"ESC00001","version":7,"\u0064ata":{"itemType":"note","n\u006fte":$big}}]"""
        val legacy = ZoteroJsonParser.parseItemsBatch(json)
        val outcome = parseStreamingWithStats(json)
        assertEquals(legacy, outcome.batch)
        assertEquals(1, outcome.stats.oversizedNoteCount)
        assertEquals(1, outcome.batch.notes.size)
        assertEquals("ESC00001", outcome.batch.notes.single().key)
        assertEquals(7L, outcome.batch.notes.single().version)
    }

    @Test
    fun oversizedNoteReducedElementIsValidJson() {
        val json = noteRecordJson("REDUCED1", "<p>reduce</p>" + "A".repeat(1_000_001))
        var capturedElement: JsonElement? = null
        var capturedNote: StreamedNoteContent? = null
        val scanner = ZoteroItemsBatchScanner(
            ReplayCharSource("", StringReader(json)),
            streamingLimits()
        ) { element, streamedNote ->
            capturedElement = element
            capturedNote = streamedNote
        }
        val stats = scanner.scan()
        val element = capturedElement
        assertNotNull(element)
        val obj = element as JsonObject
        val data = obj["data"] as JsonObject
        assertEquals(JsonPrimitive(""), data["note"])
        assertNotNull(capturedNote)
        assertEquals(1, stats.oversizedNoteCount)
        assertEquals(element, ZoteroJsonParser.json.parseToJsonElement(element.toString()))
        assertEquals(ZoteroJsonParser.parseItemsBatch(json), parseStreaming(json))
    }

    @Test
    fun blankAndScalarRootSemanticsMatchLegacy() {
        val unicodeWhitespace = "\u3000".repeat(150_000) + "\u000B".repeat(150_000)
        val blankOutcome = parseStreamingWithStats(unicodeWhitespace)
        assertEquals(ParsedItemsBatch(), blankOutcome.batch)
        assertEquals(ParsedItemsBatch(), ZoteroJsonParser.parseItemsBatch(unicodeWhitespace))
        assertEquals(StreamParseStats(), blankOutcome.stats)
        assertEquals(StreamParseStats(), parseStreamingWithStats("   \n\t ").stats)

        val stringRoot = "\"" + "a".repeat(100_000) + "\""
        for (root in listOf(stringRoot, "null", "123", "-1.5e3", "true", "[]", "{}")) {
            assertMatchesLegacy(root)
        }
        val stringOutcome = parseStreamingWithStats(stringRoot)
        assertEquals(stringRoot.length, stringOutcome.stats.maxScalarRootChars)

        val legacyTru = runCatching { ZoteroJsonParser.parseItemsBatch("tru") }
        val streamedTru = runCatching { parseStreaming("tru") }
        assertEquals("tru outcome must mirror legacy", legacyTru.isFailure, streamedTru.isFailure)
        if (legacyTru.isFailure) {
            assertTrue(legacyTru.exceptionOrNull() is SerializationException)
            assertTrue(streamedTru.exceptionOrNull() is SerializationException)
        } else {
            assertEquals(legacyTru.getOrThrow(), streamedTru.getOrThrow())
        }
    }

    @Test
    fun boundsRetainedCaptureForMultiMegabyteNote() {
        val rawHtml = "<p>前置标题</p><img src=\"data:image/png;base64," + "A".repeat(20_000_000) +
            "\" alt=\"diagram\" /><p>尾部总结</p>"
        val json = noteRecordJson("BIGNOTE1", rawHtml, version = 99L)
        val outcome = parseStreamingWithStats(json)
        val stats = outcome.stats
        assertEquals(1, stats.oversizedNoteCount)
        assertTrue("capture=${stats.maxNoteCaptureChars}", stats.maxNoteCaptureChars <= 1_000_070)
        assertTrue("pending=${stats.maxStripperPendingChars}", stats.maxStripperPendingChars <= 256)
        assertTrue("peak=${stats.maxElementBufferPeakChars}", stats.maxElementBufferPeakChars <= 1_000_512)
        assertTrue("reduced=${stats.maxReducedElementChars}", stats.maxReducedElementChars <= 10_000)
        val legacy = ZoteroJsonParser.parseItemsBatch(json)
        assertEquals(legacy, outcome.batch)
        val note = outcome.batch.notes.single()
        assertTrue(note.htmlContent.startsWith(NoteStoredNotice.OVERSIZED_INLINE_IMAGES_MARKER))
        assertTrue(note.htmlContent.contains("前置标题"))
        assertTrue(note.htmlContent.contains("尾部总结"))
        assertTrue(note.plainText.contains("前置标题"))
        assertTrue(note.plainText.contains("尾部总结"))
        assertTrue(note.plainText.length <= ZoteroJsonParser.MAX_NOTE_PLAIN_TEXT_CHARS)
        assertTrue(note.htmlContent.toByteArray(Charsets.UTF_8).size <= ZoteroJsonParser.MAX_STORED_NOTE_HTML_UTF8_BYTES)
    }

    @Test
    fun boundsCaptureOnLoneHighSurrogateRun() {
        val repeated = "\\uD800".repeat(1_100_000)
        val json = """[{"key":"LONEHI01","version":2,"data":{"key":"LONEHI01","version":2,"itemType":"note","note":"$repeated"}}]"""
        val outcome = parseStreamingWithStats(json)
        val stats = outcome.stats
        assertEquals(1, stats.oversizedNoteCount)
        assertTrue("capture=${stats.maxNoteCaptureChars}", stats.maxNoteCaptureChars <= 1_000_070)
        assertTrue("pending=${stats.maxStripperPendingChars}", stats.maxStripperPendingChars <= 256)
        assertTrue(
            "peak=${stats.maxElementBufferPeakChars}",
            stats.maxElementBufferPeakChars <= MAX_STREAM_ELEMENT_TEXT_CHARS
        )
        val legacy = ZoteroJsonParser.parseItemsBatch(json)
        assertEquals(legacy, outcome.batch)
        val note = outcome.batch.notes.single()
        assertTrue(note.htmlContent.endsWith(NoteStoredNotice.TRUNCATED_END_MARKER))
        assertTrue(note.plainText.length <= 66_667)
    }

    @Test
    fun boundsElementBufferForEscapedSmallNote() {
        val escaped = "\\u0041".repeat(1_000_000)
        val json = """[{"key":"ESCSMALL","version":3,"data":{"key":"ESCSMALL","version":3,"itemType":"note","note":"$escaped"}}]"""
        val outcome = parseStreamingWithStats(json)
        val stats = outcome.stats
        assertEquals(0, stats.oversizedNoteCount)
        assertTrue("peak=${stats.maxElementBufferPeakChars}", stats.maxElementBufferPeakChars <= 6_500_000)
        assertTrue("peak=${stats.maxElementBufferPeakChars}", stats.maxElementBufferPeakChars >= 6_000_000)
        val legacy = ZoteroJsonParser.parseItemsBatch(json)
        assertEquals(legacy, outcome.batch)
        val note = outcome.batch.notes.single()
        assertEquals("A".repeat(1_000_000), note.htmlContent)
        assertEquals(1_000_000, ZoteroJsonParser.utf8ByteLength(note.htmlContent))
    }

    @Test
    fun rejectsTrailingCommaAtTopLevelArrayAndObject() {
        val cases = listOf(
            "[1,]",
            """[{"key":"K","version":1,"data":{"key":"K","version":1,"itemType":"journalArticle"}},]""",
            "[{\"a\":1,}]",
            "[[1,2,],]",
            """{"key":"K","version":1,}""",
            """{"data":{"itemType":"note","note":"x",}}""",
            """{"a":[1,],}"""
        )
        for (json in cases) {
            val error = assertThrows(SerializationException::class.java) { parseStreaming(json) }
            assertEquals("trailing comma for $json", "trailing comma", error.message)
        }
        assertMatchesLegacy("[]")
        assertMatchesLegacy("{}")
    }

    @Test
    fun rejectsTruncatedMalformedAndTooDeepWithSerializationException() {
        val sentinel = "SENTINEL_TOKEN"
        val malformedCases = listOf(
            "[",
            "[{",
            "[{\"key\":\"$sentinel\" \"version\":1}]",
            "[$sentinel]",
            "[\"$sentinel\"",
            "[{\"a\" 1}]",
            "[{:\"$sentinel\"}]",
            "[1 2]",
            "[1,,2]",
            "[\"\\x\"]",
            "[\"\\u00ZZ\"]",
            "[\"a\u0001b\"]",
            "[{\"a\":\"\\u12\"}]",
            "[tru]",
            "[nul]",
            "[+1]",
            "[01]",
            "[1.]"
        )
        for (json in malformedCases) {
            val error = assertThrows(
                "expected rejection for ${json.replace("\u0001", "\\u0001")}",
                SerializationException::class.java
            ) { parseStreaming(json) }
            val message = error.message.orEmpty()
            assertTrue("message must not echo payload: $message", !message.contains(sentinel))
            assertTrue(message.isNotEmpty())
        }
        val trailingGarbageCases = listOf(
            "[] x",
            "{} trailing",
            "{\"key\":\"K\"}$sentinel"
        )
        for (json in trailingGarbageCases) {
            val error = assertThrows(SerializationException::class.java) { parseStreaming(json) }
            assertEquals("trailing characters after root value", error.message)
            assertTrue(!error.message.orEmpty().contains(sentinel))
        }
        val nestedArrays = "[".repeat(129) + "]".repeat(129)
        val arrayDepthError = assertThrows(SerializationException::class.java) { parseStreaming(nestedArrays) }
        assertEquals("nesting too deep", arrayDepthError.message)
        val nestedObjects = "{\"a\":".repeat(129) + "0" + "}".repeat(129)
        val objectDepthError = assertThrows(SerializationException::class.java) { parseStreaming(nestedObjects) }
        assertEquals("nesting too deep", objectDepthError.message)
    }

    @Test
    fun propagatesRecordTooLargeWhenElementExceedsLimit() {
        val json = """[[0],{"key":"TOOLARGE","version":1,"data":{"key":"TOOLARGE","version":1,"itemType":"journalArticle","title":"${"x".repeat(200)}"}}]"""
        val limits = streamingLimits(maxElementTextChars = 64)
        val error = assertThrows(RecordTooLargeException::class.java) { parseStreaming(json, limits) }
        assertEquals(64, error.limitChars)
        assertEquals(65, error.observedChars)
        assertEquals("Zotero record too large (limitChars=64, observedChars=65)", error.message)
        assertTrue(error is RecordTooLargeException)
        val small = """[[0],{"a":1}]"""
        val batch = parseStreaming(small, limits)
        assertEquals(ZoteroJsonParser.parseItemsBatch(small), batch)
    }

    @Test
    fun recordTooLargeObservedCharsIsLimitPlusOne() {
        assertEquals(8, """{"a":""}""".length)
        val exact8 = """[{"a":""}]"""
        val accepted = parseStreaming(exact8, streamingLimits(maxElementTextChars = 8))
        assertEquals(ZoteroJsonParser.parseItemsBatch(exact8), accepted)
        for (limit in listOf(8, 16, 32, 100)) {
            val element = """{"a":"${"x".repeat(limit)}"}"""
            val json = "[$element]"
            val error = assertThrows(RecordTooLargeException::class.java) {
                parseStreaming(json, streamingLimits(maxElementTextChars = limit))
            }
            assertEquals(limit, error.limitChars)
            assertEquals(limit + 1, error.observedChars)
            assertEquals(
                "Zotero record too large (limitChars=$limit, observedChars=${limit + 1})",
                error.message
            )
        }
    }

    @Test
    fun recordTooLargeRangeAppendCrossingLimitKeepsObservedCharsLimitPlusOne() {
        val chunk = CharArray(64 * 1024) { 'a' }
        val limits = streamingLimits(maxElementTextChars = 1_024)

        val scanner = ZoteroItemsBatchScanner(ReplayCharSource("", StringReader("")), limits)
        val error = assertThrows(RecordTooLargeException::class.java) {
            scanner.appendRawRange(chunk, 0, chunk.size)
        }
        assertEquals(1_024, error.limitChars)
        assertEquals(1_025, error.observedChars)
        assertEquals("Zotero record too large (limitChars=1024, observedChars=1025)", error.message)

        val exact = ZoteroItemsBatchScanner(ReplayCharSource("", StringReader("")), limits)
        exact.appendRawRange(chunk, 0, 1_024)
        val singleError = assertThrows(RecordTooLargeException::class.java) { exact.appendRaw('b') }
        assertEquals(1_024, singleError.limitChars)
        assertEquals(1_025, singleError.observedChars)

        val twoRanges = ZoteroItemsBatchScanner(ReplayCharSource("", StringReader("")), limits)
        twoRanges.appendRawRange(chunk, 0, 900)
        val rangeError = assertThrows(RecordTooLargeException::class.java) {
            twoRanges.appendRawRange(chunk, 0, 200)
        }
        assertEquals(1_024, rangeError.limitChars)
        assertEquals(1_025, rangeError.observedChars)

        val offsetRange = ZoteroItemsBatchScanner(ReplayCharSource("", StringReader("")), limits)
        val source = CharArray(1_100) { i -> if (i in 100 until 1_000) 'z' else 'q' }
        offsetRange.appendRawRange(source, 100, 1_000)
        assertEquals("z".repeat(900), offsetRange.elementRaw.toString())
        val offsetError = assertThrows(RecordTooLargeException::class.java) {
            offsetRange.appendRawRange(source, 100, 300)
        }
        assertEquals(1_024, offsetError.limitChars)
        assertEquals(1_025, offsetError.observedChars)
    }

    @Test
    fun rejectsDenseElementAboveNodeBudget() {
        val limits = streamingLimits(maxElementNodes = 64)
        val denseElement = "[" + (0 until 64).joinToString(",") { "0" } + "]"
        val json = "[$denseElement]"
        val error = assertThrows(ElementNodeLimitException::class.java) { parseStreaming(json, limits) }
        assertEquals(64, error.limitNodes)
        assertEquals(65, error.observedNodes)
        assertEquals("Zotero element too complex (limitNodes=64, observedNodes=65)", error.message)
        assertTrue(error is RecordTooLargeException)

        val objectElement = buildString {
            append('[')
            append('{')
            for (i in 0 until 32) {
                if (i > 0) append(',')
                append("\"a$i\":0")
            }
            append('}')
            append(']')
        }
        val objectError = assertThrows(ElementNodeLimitException::class.java) {
            parseStreaming(objectElement, limits)
        }
        assertEquals(64, objectError.limitNodes)
        assertEquals(65, objectError.observedNodes)
    }

    @Test
    fun nodeBudgetAtExactLimitAccepted() {
        val limits = streamingLimits(maxElementNodes = 64)
        val exact64Element = "[" + (0 until 63).joinToString(",") { "0" } + "]"
        val exactJson = "[$exact64Element]"
        val accepted = parseStreamingWithStats(exactJson, limits)
        assertEquals(ZoteroJsonParser.parseItemsBatch(exactJson), accepted.batch)
        assertEquals(1, accepted.batch.rawCount)
        assertEquals(1, accepted.batch.unidentifiedParseFailureCount)

        val over65Element = "[" + (0 until 64).joinToString(",") { "0" } + "]"
        val overJson = "[$over65Element]"
        val error = assertThrows(ElementNodeLimitException::class.java) { parseStreaming(overJson, limits) }
        assertEquals(64, error.limitNodes)
        assertEquals(65, error.observedNodes)
    }

    @Test
    fun nodeBudgetResetsPerElement() {
        val limits = streamingLimits(maxElementNodes = 64)
        val element50 = "[" + (0 until 49).joinToString(",") { "0" } + "]"
        val json = "[$element50,$element50,{\"k\":1}]"
        val outcome = parseStreamingWithStats(json, limits)
        assertEquals(ZoteroJsonParser.parseItemsBatch(json), outcome.batch)
        assertEquals(3, outcome.batch.rawCount)
        assertEquals(3, outcome.batch.unidentifiedParseFailureCount)
    }

    @Test
    fun rejectsDenseObjectElementAboveNodeBudget() {
        val limits = streamingLimits(maxElementNodes = 64)
        fun denseObject(members: Int): String = buildString {
            append('[')
            append('{')
            for (i in 0 until members) {
                if (i > 0) append(',')
                append("\"a$i\":0")
            }
            append('}')
            append(']')
        }
        val acceptedJson = denseObject(31)
        val accepted = parseStreamingWithStats(acceptedJson, limits)
        assertEquals(ZoteroJsonParser.parseItemsBatch(acceptedJson), accepted.batch)
        val rejectedJson = denseObject(32)
        val error = assertThrows(ElementNodeLimitException::class.java) { parseStreaming(rejectedJson, limits) }
        assertEquals(64, error.limitNodes)
        assertEquals(65, error.observedNodes)

        val dataDense = buildString {
            append('[')
            append("{\"data\":{")
            for (i in 0 until 31) {
                if (i > 0) append(',')
                append("\"k$i\":0")
            }
            append("}}")
            append(']')
        }
        val dataError = assertThrows(ElementNodeLimitException::class.java) { parseStreaming(dataDense, limits) }
        assertEquals(64, dataError.limitNodes)
        assertEquals(65, dataError.observedNodes)
    }

    @Test
    fun noteContentCountsAsOneNodeAfterReduction() {
        val bigNote = "<p>" + "A".repeat(1_000_001) + "</p>"
        val bigJson = """[{"key":"NOTENODE1","data":{"itemType":"note","note":${ZoteroJsonParser.json.encodeToString(String.serializer(), bigNote)}}}]"""
        // 9 nodes: root object (1) + key pair (2) + data key/object (2) + itemType pair (2) + note key/string (2).
        val accepted = parseStreamingWithStats(bigJson, streamingLimits(maxElementNodes = 9))
        assertEquals(1, accepted.stats.oversizedNoteCount)
        assertEquals(ZoteroJsonParser.parseItemsBatch(bigJson), accepted.batch)
        assertEquals(1, accepted.batch.notes.size)
        val error = assertThrows(ElementNodeLimitException::class.java) {
            parseStreaming(bigJson, streamingLimits(maxElementNodes = 8))
        }
        assertEquals(8, error.limitNodes)
        assertEquals(9, error.observedNodes)

        val smallJson = """[{"key":"NOTENODE2","data":{"itemType":"note","note":"<p>small</p>"}}]"""
        val smallAccepted = parseStreamingWithStats(smallJson, streamingLimits(maxElementNodes = 9))
        assertEquals(ZoteroJsonParser.parseItemsBatch(smallJson), smallAccepted.batch)
        val smallError = assertThrows(ElementNodeLimitException::class.java) {
            parseStreaming(smallJson, streamingLimits(maxElementNodes = 8))
        }
        assertEquals(8, smallError.limitNodes)
        assertEquals(9, smallError.observedNodes)
    }

    @Test
    fun boundsDenseElementWithinTextLimit() {
        val inner = "[" + (0 until 49_999).joinToString(",") { "0" } + "]"
        val json = "[$inner]"
        assertEquals(99_999, inner.length)
        val limits = streamingLimits(maxElementNodes = 200_000)
        val outcome = parseStreamingWithStats(json, limits)
        assertEquals(ZoteroJsonParser.parseItemsBatch(json), outcome.batch)
        assertEquals(1, outcome.batch.rawCount)
        assertEquals(1, outcome.batch.unidentifiedParseFailureCount)
        assertEquals(inner.length, outcome.stats.maxElementBufferPeakChars)
        assertEquals(inner.length, outcome.stats.maxReducedElementChars)
    }

    @Test
    fun streamingBase64Stripper_matchesLegacyOnRandomizedInputs() {
        val random = Random(20261224L)
        val tokens = listOf(
            "data:", "DATA:", "DaTa:", ";base64,", ";BASE64,", ";BaSe64,",
            "AAAA", "aB09+/=_-", "{\"x\":", "\"", "'", "<", ">", " ", "\t", "\n", "\r",
            "x", "6", "4", ":", ";", "=", "_", "-", "/", "+", "d", "a", "t"
        )
        var strippedCount = 0
        repeat(300) { iteration ->
            val sb = StringBuilder()
            when {
                iteration % 10 == 0 -> {
                    sb.append("data:").append("x".repeat(random.nextInt(0, 91)))
                    sb.append(";base64,").append("A".repeat(random.nextInt(64, 90)))
                }
                iteration % 3 == 0 -> {
                    val headerLen = random.nextInt(0, 100)
                    sb.append(if (random.nextBoolean()) "data:" else "DaTa:")
                    repeat(headerLen) { sb.append(if (random.nextInt(20) == 0) "\"" else "x") }
                    if (random.nextBoolean()) sb.append(";base64,")
                    val payloadLen = random.nextInt(55, 72)
                    repeat(payloadLen) { sb.append(if (random.nextInt(15) == 0) "\n" else "A") }
                    if (random.nextBoolean()) sb.append("\" />tail")
                }
                else -> {
                    val size = random.nextInt(0, 40)
                    repeat(size) { sb.append(tokens[random.nextInt(tokens.size)]) }
                }
            }
            val input = sb.toString()
            val expected = ZoteroJsonParser.stripInlineBase64DataUris(input)
            val result = stripStreaming(input, chunk = 1 + random.nextInt(9))
            assertEquals("iteration $iteration input=$input", expected, result.output)
            assertTrue("pending peak=${result.maxPendingChars} for $input", result.maxPendingChars <= 167)
            if (expected.length < input.length) strippedCount++
            val expectedStripped = expected.length < input.length
            val actualStripped = result.sink.strippedCalls > 0
            assertEquals(
                "strip flag mismatch for iteration $iteration",
                expectedStripped,
                actualStripped
            )
        }
        assertTrue("randomized corpus must exercise stripping", strippedCount >= 20)
    }

    @Test
    fun streamingBase64Stripper_earlyExitAndFinishSemantics() {
        val shortInputs = listOf(
            "",
            "data:",
            "d",
            "dat",
            "xxdata:",
            "data:;base64," + "A".repeat(63)
        )
        for (input in shortInputs) {
            val result = stripStreaming(input)
            assertEquals(input, result.output)
            assertEquals(ZoteroJsonParser.stripInlineBase64DataUris(input), result.output)
            assertEquals(0, result.sink.strippedCalls)
            assertTrue(result.maxPendingChars <= 167)
        }
        val exact77 = "data:;base64," + "A".repeat(64)
        assertEquals(77, exact77.length)
        val stripped = stripStreaming(exact77)
        assertEquals("", stripped.output)
        assertEquals(ZoteroJsonParser.stripInlineBase64DataUris(exact77), stripped.output)
        assertEquals(1, stripped.sink.strippedCalls)

        val unconfirmed = "data:;base64," + "A".repeat(10)
        val unconfirmedResult = stripStreaming(unconfirmed)
        assertEquals(unconfirmed, unconfirmedResult.output)
        assertEquals(0, unconfirmedResult.sink.strippedCalls)

        val validHeader = "data:image/png;base64," + "A".repeat(64)
        val validResult = stripStreaming(validHeader)
        assertEquals("", validResult.output)
        assertEquals(1, validResult.sink.strippedCalls)

        val nestedDataHeader = "data:data:image/png;base64," + "B".repeat(64)
        val nestedResult = stripStreaming(nestedDataHeader)
        assertEquals("", nestedResult.output)
        assertEquals(1, nestedResult.sink.strippedCalls)

        val invalidHeaderAtEof = "data:image/png;base6"
        val invalidResult = stripStreaming(invalidHeaderAtEof)
        assertEquals(invalidHeaderAtEof, invalidResult.output)
        assertEquals(0, invalidResult.sink.strippedCalls)

        val worstCase = "data:" + "x".repeat(90) + ";base64," + "C".repeat(64)
        val worstResult = stripStreaming(worstCase, chunk = 1)
        assertEquals("", worstResult.output)
        assertEquals(1, worstResult.sink.strippedCalls)
        assertTrue("pending peak=${worstResult.maxPendingChars}", worstResult.maxPendingChars <= 167)
        assertTrue("pending peak=${worstResult.maxPendingChars}", worstResult.maxPendingChars >= 103)
    }

    @Test
    fun streamingParser_handlesManyLargeNotesWithoutWholeTree() {
        val noteCount = 12
        val records = StringBuilder()
        records.append('[')
        for (i in 0 until noteCount) {
            if (i > 0) records.append(',')
            val key = "MANY%04d".format(i)
            val rawHtml = "<p>$key</p><p>" + "N".repeat(1_050_000) + "</p>"
            records.append("{\"key\":\"").append(key)
                .append("\",\"version\":").append(i + 1)
                .append(",\"meta\":[],\"data\":{\"key\":\"").append(key)
                .append("\",\"version\":").append(i + 1)
                .append(",\"itemType\":\"note\",\"parentItem\":\"ITEM0001\",\"note\":")
                .append(ZoteroJsonParser.json.encodeToString(String.serializer(), rawHtml))
                .append("}}")
        }
        records.append(']')
        val json = records.toString()
        val outcome = parseStreamingWithStats(json)
        assertEquals(noteCount, outcome.stats.oversizedNoteCount)
        assertTrue(outcome.stats.maxNoteCaptureChars <= 1_000_070)
        assertTrue(outcome.stats.maxStripperPendingChars <= 256)
        assertTrue(outcome.stats.maxElementBufferPeakChars <= 1_000_512)
        assertTrue(outcome.stats.maxReducedElementChars <= 10_000)
        val legacy = ZoteroJsonParser.parseItemsBatch(json)
        assertEquals(legacy, outcome.batch)
        assertEquals(noteCount, outcome.batch.notes.size)
        assertTrue(outcome.batch.notes.all { it.htmlContent.endsWith(NoteStoredNotice.TRUNCATED_END_MARKER) })
        assertTrue(outcome.batch.notes.all { it.htmlContent.length <= ZoteroJsonParser.MAX_STORED_NOTE_HTML_CHARS })
    }

    @Test
    fun streamingParser_neverReadsBeyondBound() {
        val records = (0 until 20).joinToString(",") { i ->
            """{"key":"READ%04d","version":${i + 1},"data":{"key":"READ%04d","version":${i + 1},"itemType":"journalArticle","title":"Item $i"}}""".format(i, i)
        }
        val json = "[$records]"
        val legacy = ZoteroJsonParser.parseItemsBatch(json)
        for (threshold in listOf(0, 16, 100_000)) {
            val reader = CountingCharReader(json, maxChunk = 4096)
            val limits = StreamParseLimits(
                maxElementTextChars = MAX_STREAM_ELEMENT_TEXT_CHARS,
                fullBufferThresholdChars = threshold,
                maxElementNodes = MAX_STREAM_ELEMENT_NODES
            )
            val batch = ZoteroJsonParser.parseItemsBatchStreaming(reader, limits)
            assertEquals("threshold=$threshold", legacy, batch)
            assertEquals("reader must deliver each char once (threshold=$threshold)", json.length, reader.delivered)
            assertTrue("expected blocking reads, got ${reader.readCalls}", reader.readCalls <= 8)
        }
    }

    @Test
    fun streamingParser_maxVersionAndRawCountMatchLegacy() {
        val json = """
            [
              {"key":"V0000001","version":5,"data":{"key":"V0000001","version":5,"itemType":"journalArticle","title":"A"}},
              {"key":"V0000002","version":100,"data":{"key":"V0000002","version":100,"itemType":"journalArticle","title":"B"}},
              {"key":"V0000003","version":7,"data":{"key":"V0000003","version":7,"itemType":"note","note":"<p>n</p>"}},
              {"key":"V0000004","version":-2,"data":{"key":"V0000004","version":-2,"itemType":"journalArticle","title":"C"}},
              {"key":"V0000005","version":33},
              {"broken":true},
              {"key":"V0000006","version":12,"data":{"key":"V0000006","version":12,"itemType":"annotation","annotationType":"highlight","parentItem":"ATT00001"}},
              {"key":"V0000007","version":100,"data":{"key":"V0000007","version":100,"itemType":"journalArticle","title":"D"}}
            ]
        """.trimIndent()
        val outcome = parseStreamingWithStats(json)
        val legacy = ZoteroJsonParser.parseItemsBatch(json)
        assertEquals(legacy, outcome.batch)
        assertEquals(legacy.maxVersion, outcome.batch.maxVersion)
        assertEquals(100L, outcome.batch.maxVersion)
        assertEquals(legacy.rawCount, outcome.batch.rawCount)
        assertEquals(8, outcome.batch.rawCount)
        assertEquals(legacy.failedParseKeys, outcome.batch.failedParseKeys)
        assertEquals(listOf("V0000005"), outcome.batch.failedParseKeys)
        assertEquals(mapOf("V0000005" to 33L), outcome.batch.failedParseVersions)
        assertEquals(33L, outcome.batch.failedParseMinVersion)
        assertEquals(legacy.unidentifiedParseFailureCount, outcome.batch.unidentifiedParseFailureCount)
        assertEquals(1, outcome.batch.unidentifiedParseFailureCount)

        val single = """{"key":"SINGLEV1","version":9,"data":{"key":"SINGLEV1","version":9,"itemType":"journalArticle","title":"S"}}"""
        val singleOutcome = parseStreamingWithStats(single)
        assertEquals(ZoteroJsonParser.parseItemsBatch(single), singleOutcome.batch)
        assertEquals(1, singleOutcome.batch.rawCount)
        assertEquals(9L, singleOutcome.batch.maxVersion)
    }

    @Test
    fun streamingParser_largeFixtureEquivalent() {
        val noteCount = 5
        val items = StringBuilder()
        items.append('[')
        for (i in 0 until 45) {
            if (i > 0) items.append(',')
            val key = "ART%05d".format(i)
            items.append("{\"key\":\"").append(key)
                .append("\",\"version\":").append(i + 1)
                .append(",\"data\":{\"key\":\"").append(key)
                .append("\",\"version\":").append(i + 1)
                .append(",\"itemType\":\"journalArticle\",\"title\":\"Article $i\",\"creators\":[{\"creatorType\":\"author\",\"lastName\":\"Auth$i\"}],\"tags\":[{\"tag\":\"t$i\"}]}}")
        }
        for (i in 0 until noteCount) {
            items.append(',')
            val key = "BIGN%05d".format(i)
            val rawHtml = "<div><h1>#大笔记 $i</h1><p>核心结论：流式解析大笔记。</p>" +
                "<img src=\"data:image/png;base64," + "A".repeat(2_800_000) +
                "\" alt=\"diagram\" /><p>尾部总结 $i。</p></div>"
            items.append("{\"key\":\"").append(key)
                .append("\",\"version\":").append(100 + i)
                .append(",\"meta\":[],\"data\":{\"key\":\"").append(key)
                .append("\",\"version\":").append(100 + i)
                .append(",\"itemType\":\"note\",\"parentItem\":\"ART00000\",\"note\":")
                .append(ZoteroJsonParser.json.encodeToString(String.serializer(), rawHtml))
                .append("}}")
        }
        items.append(']')
        val json = items.toString()
        val startMs = System.currentTimeMillis()
        val outcome = parseStreamingWithStats(json)
        val elapsedMs = System.currentTimeMillis() - startMs
        assertEquals(noteCount, outcome.stats.oversizedNoteCount)
        assertTrue(outcome.stats.maxElementBufferPeakChars <= 1_000_512)
        assertTrue(outcome.stats.maxNoteCaptureChars <= 1_000_070)
        assertTrue(outcome.stats.maxStripperPendingChars <= 256)
        val legacy = ZoteroJsonParser.parseItemsBatch(json)
        assertEquals(legacy, outcome.batch)
        assertEquals(45, outcome.batch.items.size)
        assertEquals(noteCount, outcome.batch.notes.size)
        assertTrue(outcome.batch.notes.all { it.htmlContent.contains(NoteStoredNotice.OVERSIZED_INLINE_IMAGES_MARKER) })
        assertTrue(outcome.batch.notes.all { !it.htmlContent.contains("AAAA".repeat(16)) })
        assertTrue("Expected linear-time streaming parse (<5000ms), took ${elapsedMs}ms", elapsedMs < 5_000L)
    }
}
