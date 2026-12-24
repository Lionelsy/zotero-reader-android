package io.github.lionelsy.zoteroreader.data.zotero

import kotlinx.serialization.SerializationException
import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.Reader
import java.io.StringReader
import io.github.lionelsy.zoteroreader.R
import io.github.lionelsy.zoteroreader.data.db.ItemEntity
import io.github.lionelsy.zoteroreader.data.updates.CountingBodyInterceptor
import io.github.lionelsy.zoteroreader.util.SafeCrashRecorder
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import okhttp3.OkHttpClient
import okhttp3.mockwebserver.Dispatcher
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.RecordedRequest
import java.util.Random
import java.util.concurrent.atomic.AtomicInteger

class ZoteroItemVersionsDeletedStreamingTest {

    private fun versionsStreaming(json: String, threshold: Int = 0): Map<String, Long> =
        parseItemVersionsStreaming(StringReader(json), threshold)

    private fun deletedStreaming(json: String, threshold: Int = 0): ZoteroDeletedResponseDto =
        parseDeletedStreaming(StringReader(json), threshold)

    private fun assertVersionsMatchLegacy(json: String, threshold: Int = 0) {
        val legacy = ZoteroJsonParser.parseItemVersions(json)
        val streamed = versionsStreaming(json, threshold)
        assertEquals("keys order must match legacy", legacy.keys.toList(), streamed.keys.toList())
        assertEquals("entries must match legacy", legacy.entries.toList(), streamed.entries.toList())
        assertEquals(legacy, streamed)
    }

    private fun assertDeletedMatchLegacy(json: String, threshold: Int = 0) {
        assertEquals(ZoteroJsonParser.parseDeleted(json), deletedStreaming(json, threshold))
    }

    private fun untouchedReader(): Reader = object : Reader() {
        override fun read(cbuf: CharArray, off: Int, len: Int): Int =
            throw AssertionError("reader must not be touched when threshold is invalid")

        override fun close() = Unit
    }

    @Test
    fun parseItemVersionsStreamingRejectsNegativeThreshold() {
        for (threshold in listOf(-1, -100, Int.MIN_VALUE)) {
            val error = assertThrows(IllegalArgumentException::class.java) {
                parseItemVersionsStreaming(StringReader("{}"), threshold)
            }
            assertEquals("threshold must be >= 0", error.message)
        }
        assertThrows(IllegalArgumentException::class.java) {
            parseItemVersionsStreaming(untouchedReader(), -5)
        }
    }

    @Test
    fun parseDeletedStreamingRejectsNegativeThreshold() {
        for (threshold in listOf(-1, -42, Int.MIN_VALUE)) {
            val error = assertThrows(IllegalArgumentException::class.java) {
                parseDeletedStreaming(StringReader("{}"), threshold)
            }
            assertEquals("threshold must be >= 0", error.message)
        }
        assertThrows(IllegalArgumentException::class.java) {
            parseDeletedStreaming(untouchedReader(), -5)
        }
    }

    @Test
    fun parseItemVersionsStreaming_thresholdZeroForcesStreaming() {
        val json = """{"A":1,"B":"2"}"""
        assertEquals(ZoteroJsonParser.parseItemVersions(json), parseItemVersionsStreaming(StringReader(json), 0))
        val malformed = """{"A":1,}"""
        val streamedError = assertThrows(SerializationException::class.java) {
            parseItemVersionsStreaming(StringReader(malformed), 0)
        }
        assertEquals("trailing comma", streamedError.message)
        val legacyResult = runCatching { ZoteroJsonParser.parseItemVersions(malformed) }
        val fastResult = runCatching { parseItemVersionsStreaming(StringReader(malformed), 64) }
        assertEquals(legacyResult.isFailure, fastResult.isFailure)
        if (!legacyResult.isFailure) {
            assertEquals(legacyResult.getOrThrow(), fastResult.getOrThrow())
        }
    }

    @Test
    fun parseDeletedStreaming_thresholdZeroForcesStreaming() {
        val json = """{"items":["A","B"],"collections":["C"]}"""
        assertEquals(ZoteroJsonParser.parseDeleted(json), parseDeletedStreaming(StringReader(json), 0))
        val malformed = """{"items":["A",]}"""
        val streamedError = assertThrows(SerializationException::class.java) {
            parseDeletedStreaming(StringReader(malformed), 0)
        }
        assertEquals("trailing comma", streamedError.message)
        val legacyResult = runCatching { ZoteroJsonParser.parseDeleted(malformed) }
        val fastResult = runCatching { parseDeletedStreaming(StringReader(malformed), 64) }
        assertEquals(legacyResult.isFailure, fastResult.isFailure)
        if (!legacyResult.isFailure) {
            assertEquals(legacyResult.getOrThrow(), fastResult.getOrThrow())
        }
    }

    @Test
    fun parseItemVersionsStreaming_staticMapType() {
        val result: Map<String, Long> = parseItemVersionsStreaming(StringReader("""{"K1":1,"K2":2}"""), 0)
        assertTrue(result is LinkedHashMap<*, *>)
        assertEquals(listOf("K1", "K2"), result.keys.toList())
        assertEquals(1L, result["K1"])
        assertEquals(2L, result["K2"])
        assertEquals(2, result.size)
    }

    @Test
    fun itemVersionsWorstCaseKeyCountMatchesByteBudget() {
        val perEntry = "\"ABCD1234\":1,"
        assertEquals(13, perEntry.toByteArray(Charsets.UTF_8).size)
        assertEquals(33_554_432L, ITEM_VERSIONS_MAX_RESPONSE_BYTES)
        val worstCaseCount = ITEM_VERSIONS_MAX_RESPONSE_BYTES / 13L
        assertEquals(2_581_110L, worstCaseCount)
        assertTrue(worstCaseCount in 2_580_000L..2_590_000L)
        assertEquals(12, "\"ABCD1234\":1".toByteArray(Charsets.UTF_8).size)
    }

    @Test
    fun parseItemVersionsStreaming_matchesLegacyOn20kCorpus() {
        val random = Random(20261224L)
        val json = buildString(400_000) {
            append('{')
            for (i in 0 until 21_000) {
                if (i > 0) append(',')
                val rawKey = "K%07d".format(i)
                val keyJson = when {
                    i % 41 == 0 -> ""
                    i % 11 == 0 -> " $rawKey "
                    i % 13 == 0 -> "\\u004b" + rawKey.substring(1)
                    i % 17 == 0 -> rawKey.substring(0, 4) + "\\u003" + rawKey[4] + rawKey.substring(5)
                    else -> rawKey
                }
                val value = when (random.nextInt(6)) {
                    0 -> (i.toLong() * 7L % 100_000L).toString()
                    1 -> "\"${i % 1000}\""
                    2 -> "\" ${i % 1000} \""
                    3 -> if (i % 2 == 0) "true" else "null"
                    4 -> "-${i % 97}"
                    else -> "\"12.0\""
                }
                append('"').append(keyJson).append("\":").append(value)
            }
            append('}')
        }
        val legacy = ZoteroJsonParser.parseItemVersions(json)
        val streamed = parseItemVersionsStreaming(StringReader(json), 0)
        assertEquals(legacy.keys.toList(), streamed.keys.toList())
        assertEquals(legacy.entries.toList(), streamed.entries.toList())
        assertEquals(legacy, streamed)
        assertTrue("unique keys ${legacy.size}", legacy.size >= 20_000)
        assertTrue(json.length > 100_000)
        val smallThreshold = parseItemVersionsStreaming(StringReader(json), 64)
        assertEquals(legacy.keys.toList(), smallThreshold.keys.toList())
        assertEquals(legacy.entries.toList(), smallThreshold.entries.toList())
    }

    @Test
    fun parseItemVersionsStreaming_trimsAndLastWinsDuplicates() {
        val json = """{"K1":1," K1 ":2,"K2":3,"K2 ":4,"  ":5,"":6," K3 ":7,"K3":8}"""
        val streamed = versionsStreaming(json)
        val legacy = ZoteroJsonParser.parseItemVersions(json)
        assertEquals(listOf("K1", "K2", "K3"), streamed.keys.toList())
        assertEquals(listOf("K1", "K2", "K3"), legacy.keys.toList())
        assertEquals(mapOf("K1" to 2L, "K2" to 4L, "K3" to 8L), streamed)
        assertEquals(legacy.entries.toList(), streamed.entries.toList())

        val reversed = """{" K3 ":7,"K3":8,"K1":1," K1 ":2}"""
        val reversedStreamed = versionsStreaming(reversed)
        assertEquals(ZoteroJsonParser.parseItemVersions(reversed).entries.toList(), reversedStreamed.entries.toList())
        assertEquals(listOf("K3", "K1"), reversedStreamed.keys.toList())
        assertEquals(8L, reversedStreamed["K3"])
        assertEquals(2L, reversedStreamed["K1"])
    }

    @Test
    fun parseItemVersionsStreaming_repeatedRawKeysWithTrimCollisionsMatchLegacy() {
        val cases = listOf(
            """{"K1":1," K1 ":2,"K1":3}""",
            """{" K1 ":1,"K1":2," K1 ":3}""",
            """{"K1":1," K1 ":2,"\u004b1":3}""",
            """{"K1":1," K1 ":2,"K1":3," K1 ":4}""",
            """{"K1":1,"K1":2," K1 ":3}""",
            """{" K1 ":1,"K1":2,"K1":3}""",
            """{" K1 ":1,"K1 ":2,"K1":3," K1 ":4}""",
            """{" K1 ":1,"K1 ":2,"K1":3," K1 ":4,"K1 ":5}""",
            """{" K1 ":1,"K2":2,"K1":3," K2 ":4,"K1 ":5}""",
            """{"K1":1," K1 ":2,"\u004b1":3,"k1":4," K1":5}"""
        )
        for (json in cases) {
            val legacy = ZoteroJsonParser.parseItemVersions(json)
            for (threshold in listOf(0, json.length - 1)) {
                val streamed = parseItemVersionsStreaming(StringReader(json), threshold)
                assertEquals("keys $json threshold=$threshold", legacy.keys.toList(), streamed.keys.toList())
                assertEquals("entries $json threshold=$threshold", legacy.entries.toList(), streamed.entries.toList())
            }
        }
        // The earliest raw key K1 reappears last with 3; the legacy JsonObject folds K1 last-wins
        // to 3 but iterates raw keys in first-occurrence order K1, " K1 ", so " K1 " (2) wins.
        assertEquals(2L, parseItemVersionsStreaming(StringReader("""{"K1":1," K1 ":2,"K1":3}"""), 0)["K1"])
        assertEquals(2L, parseItemVersionsStreaming(StringReader("""{" K1 ":1,"K1":2," K1 ":3}"""), 0)["K1"])
        // Escaped raw keys decode to the same raw key; the lowercase "k1" is a distinct trimmed key.
        val mixedCase = parseItemVersionsStreaming(
            StringReader("""{"K1":1," K1 ":2,"\u004b1":3,"k1":4," K1 ":5}"""),
            0
        )
        assertEquals(5L, mixedCase["K1"])
        assertEquals(4L, mixedCase["k1"])
        assertEquals(4L, parseItemVersionsStreaming(StringReader("""{"K1":1," K1 ":2,"K1":3," K1 ":4}"""), 0)["K1"])
        assertEquals(3L, parseItemVersionsStreaming(StringReader("""{" K1 ":1,"K1 ":2,"K1":3," K1 ":4}"""), 0)["K1"])
        val ordered = parseItemVersionsStreaming(
            StringReader("""{" K1 ":1,"K2":2,"K1":3," K2 ":4,"K1 ":5}"""),
            0
        )
        assertEquals(listOf("K1", "K2"), ordered.keys.toList())
        assertEquals(listOf(5L, 4L), ordered.values.toList())
    }

    @Test
    fun parseItemVersionsStreaming_valueTypesMapToStringNumberBoolNullNested() {
        val json = """
            {
              "strTrim": " 12 ",
              "strDecimal": "12.0",
              "strEmpty": "",
              "strHuge": "99999999999999999999",
              "strNegative": "-5",
              "strPlus": "+7",
              "strEscaped": "1\u0032",
              "numInt": 12,
              "numNeg": -5,
              "numZero": 0,
              "numDecimal": 12.0,
              "numExp": 1e3,
              "numHuge": 99999999999999999999,
              "boolTrue": true,
              "boolFalse": false,
              "nullValue": null,
              "objValue": {"a": 1, "b": [2, 3]},
              "arrValue": [1, "x", null],
              "strSpaces": "  42\t"
            }
        """.trimIndent()
        val streamed = versionsStreaming(json)
        val legacy = ZoteroJsonParser.parseItemVersions(json)
        assertEquals(legacy.keys.toList(), streamed.keys.toList())
        assertEquals(legacy.entries.toList(), streamed.entries.toList())
        assertEquals(12L, streamed["strTrim"])
        assertEquals(0L, streamed["strDecimal"])
        assertEquals(0L, streamed["strEmpty"])
        assertEquals(0L, streamed["strHuge"])
        assertEquals(-5L, streamed["strNegative"])
        assertEquals(7L, streamed["strPlus"])
        assertEquals(12L, streamed["strEscaped"])
        assertEquals(12L, streamed["numInt"])
        assertEquals(-5L, streamed["numNeg"])
        assertEquals(0L, streamed["numZero"])
        assertEquals(0L, streamed["numDecimal"])
        assertEquals("kotlinx longOrNull parses exponent integer literals like 1e3", 1000L, streamed["numExp"])
        assertEquals(0L, streamed["numHuge"])
        assertEquals(0L, streamed["boolTrue"])
        assertEquals(0L, streamed["boolFalse"])
        assertEquals(0L, streamed["nullValue"])
        assertEquals(0L, streamed["objValue"])
        assertEquals(0L, streamed["arrValue"])
        assertEquals(42L, streamed["strSpaces"])
    }

    @Test
    fun parseItemVersionsStreaming_nonObjectRootEmptyAndMalformedThrows() {
        val validNonObjects = listOf("[]", "[1,2]", "\"text\"", "42", "null", "true", "  ", "\n\t ", "{}")
        for (json in validNonObjects) {
            val streamed = versionsStreaming(json)
            assertEquals(ZoteroJsonParser.parseItemVersions(json), streamed)
            assertTrue(streamed.isEmpty())
        }
        val malformed = listOf(
            "[1,",
            "[1,]",
            "{\"K\":1,}",
            "{\"K\":1} trailing",
            "{\"K\":}",
            "{\"K\":1",
            "[".repeat(129) + "]".repeat(129),
            "{\"K\":\"bad\\x\"}",
            "{\"K\\uZZZZ\":1}",
            "{\"K\":1},",
            "tru"
        )
        for (json in malformed) {
            val error = assertThrows("expected rejection: $json", SerializationException::class.java) {
                parseItemVersionsStreaming(StringReader(json), 0)
            }
            assertTrue(error.message.orEmpty().isNotEmpty())
            assertTrue(!error.message.orEmpty().contains("ZZZZ"))
        }
        val depthError = assertThrows(SerializationException::class.java) {
            parseItemVersionsStreaming(StringReader("[".repeat(129) + "]".repeat(129)), 0)
        }
        assertEquals("nesting too deep", depthError.message)
        val trailingError = assertThrows(SerializationException::class.java) {
            parseItemVersionsStreaming(StringReader("{\"K\":1} trailing"), 0)
        }
        assertEquals("trailing characters after root value", trailingError.message)
    }

    @Test
    fun parseItemVersionsStreaming_rootObjectCountsTowardNestingDepth() {
        fun nestedObjects(count: Int): String =
            "{\"K\":" + "{\"a\":".repeat(count) + "0" + "}".repeat(count) + "}"
        fun nestedArrays(count: Int): String =
            "{\"K\":" + "[".repeat(count) + "0" + "]".repeat(count) + "}"
        // The root object is depth 1, so 127 nested containers reach 128 and are accepted.
        for (json in listOf(nestedObjects(127), nestedArrays(127))) {
            assertEquals(0L, parseItemVersionsStreaming(StringReader(json), 0)["K"])
        }
        for (json in listOf(nestedObjects(128), nestedArrays(128))) {
            val error = assertThrows(SerializationException::class.java) {
                parseItemVersionsStreaming(StringReader(json), 0)
            }
            assertEquals("nesting too deep", error.message)
        }
    }

    @Test
    fun parseItemVersionsStreaming_escapedKeysAndUnicode() {
        val json = """
            {
              "\u004b1": 1,
              "K\u0032": 2,
              "\uD83D\uDE00": 3,
              "😀": 4,
              "\u3000K3\u3000": 5,
              "K\u002f4": 6,
              "slash\/key": 7,
              "quote\"key": 8,
              "back\\slash": 9,
              "newline\nkey": 10,
              "valueEscaped": "\u0031\u0032",
              "  \u004b5  ": 11
            }
        """.trimIndent()
        val streamed = versionsStreaming(json)
        val legacy = ZoteroJsonParser.parseItemVersions(json)
        assertEquals(legacy.keys.toList(), streamed.keys.toList())
        assertEquals(legacy.entries.toList(), streamed.entries.toList())
        assertEquals(1L, streamed["K1"])
        assertEquals(2L, streamed["K2"])
        assertEquals(4L, streamed["😀"])
        assertEquals(5L, streamed["K3"])
        assertEquals(6L, streamed["K/4"])
        assertEquals(7L, streamed["slash/key"])
        assertEquals(8L, streamed["quote\"key"])
        assertEquals(9L, streamed["back\\slash"])
        assertEquals(10L, streamed["newline\nkey"])
        assertEquals(12L, streamed["valueEscaped"])
        assertEquals(11L, streamed["K5"])
    }

    @Test
    fun parseItemVersionsStreaming_largeSmokeUnderTimeBound() {
        val count = 100_000
        val json = buildString(count * 24) {
            append('{')
            for (i in 0 until count) {
                if (i > 0) append(',')
                append("\"K")
                append(i.toString().padStart(7, '0'))
                append("\":")
                append(i % 1000)
            }
            append('}')
        }
        val startMs = System.currentTimeMillis()
        val result = parseItemVersionsStreaming(StringReader(json), 0)
        val elapsedMs = System.currentTimeMillis() - startMs
        assertEquals(count, result.size)
        assertEquals(0L, result["K0000000"])
        assertEquals(999L, result["K0000999"])
        assertEquals(999L, result["K0099999"])
        assertEquals((count - 1) % 1000L, result["K0099999"])
        assertTrue("Expected linear-time versions parse (<5000ms), took ${elapsedMs}ms", elapsedMs < 5_000L)
    }

    @Test
    fun parseDeletedStreaming_matchesLegacyOn20kCorpus() {
        val random = Random(20261225L)
        val fields = listOf("collections", "items", "searches", "tags")
        val json = buildString(400_000) {
            append('{')
            for ((fieldIndex, field) in fields.withIndex()) {
                if (fieldIndex > 0) append(',')
                append('"').append(field).append("\":[")
                for (i in 0 until 5_500) {
                    if (i > 0) append(',')
                    when (random.nextInt(6)) {
                        0 -> append("\"ITEM%06d\"".format(i))
                        1 -> append("\" ITEM%06d \"".format(i))
                        2 -> append("\"KEY%06d\"".format(i % 4000))
                        3 -> append("\"键%05d\"".format(i))
                        4 -> append(i % 1000)
                        else -> append("\" shared \"")
                    }
                }
                append(']')
            }
            append('}')
        }
        val legacy = ZoteroJsonParser.parseDeleted(json)
        val streamed = deletedStreaming(json)
        assertEquals(legacy, streamed)
        assertEquals(legacy.collections.toList(), streamed.collections.toList())
        assertEquals(legacy.items.toList(), streamed.items.toList())
        assertEquals(legacy.searches.toList(), streamed.searches.toList())
        assertEquals(legacy.tags.toList(), streamed.tags.toList())
        assertTrue(streamed.items.size > 3_000)
        assertTrue(json.length > 100_000)
        assertEquals(legacy, parseDeletedStreaming(StringReader(json), 64))
    }

    @Test
    fun parseDeletedStreaming_trimsDedupesAndPreservesOrder() {
        val json = """{"items":[" K2 ","K2","","  ","K1","K1","K3"," K2"],"collections":[" C2 ","C2","C1"],"tags":[" T1 ","T1"],"searches":[]}"""
        val streamed = deletedStreaming(json)
        assertEquals(ZoteroJsonParser.parseDeleted(json), streamed)
        assertEquals(listOf("K2", "K1", "K3"), streamed.items)
        assertEquals(listOf("C2", "C1"), streamed.collections)
        assertEquals(listOf("T1"), streamed.tags)
        assertTrue(streamed.searches.isEmpty())
    }

    @Test
    fun parseDeletedStreaming_nonArrayFieldBecomesEmpty() {
        val cases = listOf(
            """{"items":"x","collections":{},"searches":5,"tags":null}""",
            """{"items":["A"],"collections":["C"],"searches":["S"],"tags":["T"]}""",
            """{"items":["A"],"items":"x"}""",
            """{"items":"x","items":["A"]}""",
            """{"collections":false}""",
            """{"tags":[1,2,3]}"""
        )
        for (json in cases) {
            assertDeletedMatchLegacy(json)
        }
        val mixed = deletedStreaming(cases[0])
        assertTrue(mixed.collections.isEmpty())
        assertTrue(mixed.items.isEmpty())
        assertTrue(mixed.searches.isEmpty())
        assertTrue(mixed.tags.isEmpty())
        assertTrue(deletedStreaming(cases[2]).items.isEmpty())
        assertEquals(listOf("A"), deletedStreaming(cases[3]).items)
        assertEquals(listOf("1", "2", "3"), deletedStreaming(cases[5]).tags)
    }

    @Test
    fun parseDeletedStreaming_primitiveElementsRule() {
        val json = """{"items":["A",123,1.5,true,false,-2,null,{"x":1},["y"],"  B  ","",{}]}"""
        val streamed = deletedStreaming(json)
        val legacy = ZoteroJsonParser.parseDeleted(json)
        assertEquals(legacy, streamed)
        assertEquals(listOf("A", "123", "1.5", "true", "false", "-2", "B"), streamed.items)

        val dedupeJson = """{"items":[1,"1",1.0,"1.0",true,"true"]}"""
        val deduped = deletedStreaming(dedupeJson)
        assertEquals(ZoteroJsonParser.parseDeleted(dedupeJson), deduped)
        assertEquals(listOf("1", "1.0", "true"), deduped.items)
    }

    @Test
    fun parseDeletedStreaming_duplicateFieldsLastWins() {
        val cases = listOf(
            """{"items":["A"],"items":["B","C"]}""",
            """{"items":["A"],"items":"x"}""",
            """{"items":"x","items":["A"]}""",
            """{"collections":["C1"],"collections":["C2"],"items":["I1"]}""",
            """{"tags":["T1"],"tags":[],"tags":["T2"]}""",
            """{"items":["A"],"collections":["C"],"items":["B"],"collections":["D"]}"""
        )
        for (json in cases) {
            assertDeletedMatchLegacy(json)
        }
        assertEquals(listOf("B", "C"), deletedStreaming(cases[0]).items)
        assertTrue(deletedStreaming(cases[1]).items.isEmpty())
        assertEquals(listOf("A"), deletedStreaming(cases[2]).items)
        assertEquals(listOf("C2"), deletedStreaming(cases[3]).collections)
        assertEquals(listOf("T2"), deletedStreaming(cases[4]).tags)
        val last = deletedStreaming(cases[5])
        assertEquals(listOf("B"), last.items)
        assertEquals(listOf("D"), last.collections)
    }

    @Test
    fun parseDeletedStreaming_unknownFieldsIgnoredAndEscapedKnownKeysMatched() {
        val cases = listOf(
            """{"unknown":{"nested":[1,2,{"x":"y"}]},"items":["A"],"extra":"x","Items":["NOPE"]," items ":["NOPE2"]}""",
            """{"\u0069tems":["A"],"collec\u0074ions":["C"],"search\u0065s":["S"],"t\u0061gs":["T"]}""",
            """{"ITEMS":["NOPE"],"COLLECTIONS":["NOPE"],"item":["NOPE"],"tag":["NOPE"]}"""
        )
        for (json in cases) {
            assertDeletedMatchLegacy(json)
        }
        val escaped = deletedStreaming(cases[1])
        assertEquals(listOf("A"), escaped.items)
        assertEquals(listOf("C"), escaped.collections)
        assertEquals(listOf("S"), escaped.searches)
        assertEquals(listOf("T"), escaped.tags)
        val unknown = deletedStreaming(cases[0])
        assertEquals(listOf("A"), unknown.items)
        assertTrue(unknown.collections.isEmpty())
        assertTrue(unknown.searches.isEmpty())
        assertTrue(unknown.tags.isEmpty())
        val uppercase = deletedStreaming(cases[2])
        assertTrue(uppercase.items.isEmpty())
        assertTrue(uppercase.collections.isEmpty())
        assertTrue(uppercase.searches.isEmpty())
        assertTrue(uppercase.tags.isEmpty())
    }

    @Test
    fun parseDeletedStreaming_nonObjectRootReturnsDefaultAndMalformedThrows() {
        val validNonObjects = listOf(
            "[]",
            "[1,2]",
            "\"x\"",
            "1",
            "null",
            "true",
            "  ",
            "\n\t",
            "{}",
            "{\"unknown\":1}",
            "{\"items\":[],\"tags\":[]}"
        )
        for (json in validNonObjects) {
            assertEquals(ZoteroJsonParser.parseDeleted(json), deletedStreaming(json))
        }
        for (json in listOf("[]", "[1,2]", "\"x\"", "1", "null", "true", "  ")) {
            val streamed = deletedStreaming(json)
            assertTrue(streamed.collections.isEmpty())
            assertTrue(streamed.items.isEmpty())
            assertTrue(streamed.searches.isEmpty())
            assertTrue(streamed.tags.isEmpty())
        }
        val malformed = listOf(
            "[1,",
            "{\"items\":[\"A\",]}",
            "{\"items\":[\"A\"]} x",
            "{\"items\":}",
            "{\"items\":[\"A\"]",
            "[".repeat(129) + "]".repeat(129),
            "{\"items\":\"bad\\x\"}",
            "{\"items\\uZZZZ\":[]}",
            "{\"items\":[1,]}",
            "tru"
        )
        for (json in malformed) {
            val error = assertThrows("expected rejection: $json", SerializationException::class.java) {
                parseDeletedStreaming(StringReader(json), 0)
            }
            assertTrue(error.message.orEmpty().isNotEmpty())
            assertTrue(!error.message.orEmpty().contains("ZZZZ"))
        }
        val depthError = assertThrows(SerializationException::class.java) {
            parseDeletedStreaming(StringReader("[".repeat(129) + "]".repeat(129)), 0)
        }
        assertEquals("nesting too deep", depthError.message)
        val nonObjectTrailing = assertThrows(SerializationException::class.java) {
            parseDeletedStreaming(StringReader("[] trailing"), 0)
        }
        assertEquals("trailing characters after root value", nonObjectTrailing.message)
    }

    @Test
    fun parseDeletedStreaming_rootObjectAndKnownArrayCountTowardNestingDepth() {
        fun nestedObjectsValue(field: String, count: Int): String =
            "{\"$field\":" + "{\"a\":".repeat(count) + "0" + "}".repeat(count) + "}"
        fun nestedArrayElement(open: String, close: String, count: Int): String =
            "{\"items\":[" + open.repeat(count) + "0" + close.repeat(count) + "]}"
        // Unknown and known non-array fields: root object depth 1 + 127 nested = 128 accepted.
        for (field in listOf("unknown", "items")) {
            val accepted = parseDeletedStreaming(StringReader(nestedObjectsValue(field, 127)), 0)
            assertTrue(accepted.items.isEmpty())
            val rejected = assertThrows(SerializationException::class.java) {
                parseDeletedStreaming(StringReader(nestedObjectsValue(field, 128)), 0)
            }
            assertEquals("nesting too deep", rejected.message)
        }
        // Known array field: root object 1 + array 2 + 126 nested elements = 128 accepted.
        for ((open, close) in listOf("{\"a\":" to "}", "[" to "]")) {
            val accepted = parseDeletedStreaming(StringReader(nestedArrayElement(open, close, 126)), 0)
            assertTrue(accepted.items.isEmpty())
            val rejected = assertThrows(SerializationException::class.java) {
                parseDeletedStreaming(StringReader(nestedArrayElement(open, close, 127)), 0)
            }
            assertEquals("nesting too deep", rejected.message)
        }
    }

    @Test
    fun parseItemVersionsStreaming_thresholdDelegatesToLegacyFastPath() {
        val smallBody = """{"A":1,"B":" 2 ","C":null}"""
        assertTrue(smallBody.length <= 64)
        val legacy = ZoteroJsonParser.parseItemVersions(smallBody)
        val fast = parseItemVersionsStreaming(StringReader(smallBody), 64)
        assertEquals(legacy, fast)
        assertEquals(legacy.entries.toList(), fast.entries.toList())
        assertEquals(
            legacy.keys.toList(),
            parseItemVersionsStreaming(StringReader(smallBody), 1_000).keys.toList()
        )

        val malformed = """{"A":1,}"""
        val legacyResult = runCatching { ZoteroJsonParser.parseItemVersions(malformed) }
        val fastResult = runCatching {
            parseItemVersionsStreaming(StringReader(malformed), malformed.length)
        }
        assertEquals(legacyResult.isFailure, fastResult.isFailure)
        if (legacyResult.isFailure) {
            assertEquals(
                legacyResult.exceptionOrNull()!!.message,
                fastResult.exceptionOrNull()!!.message
            )
            assertTrue(legacyResult.exceptionOrNull() is SerializationException)
            assertTrue(fastResult.exceptionOrNull() is SerializationException)
        } else {
            assertEquals(legacyResult.getOrThrow(), fastResult.getOrThrow())
            assertEquals(legacyResult.getOrThrow().entries.toList(), fastResult.getOrThrow().entries.toList())
        }
    }

    @Test
    fun parseDeletedStreaming_thresholdDelegatesToLegacyFastPath() {
        val smallBody = """{"items":["A", 123, null],"collections":["C"],"tags":["T"]}"""
        assertTrue(smallBody.length <= 128)
        val legacy = ZoteroJsonParser.parseDeleted(smallBody)
        val fast = parseDeletedStreaming(StringReader(smallBody), 128)
        assertEquals(legacy, fast)
        assertEquals(legacy.items, fast.items)
        assertEquals(
            ZoteroJsonParser.parseDeleted(smallBody),
            parseDeletedStreaming(StringReader(smallBody), 1_000)
        )

        val malformed = """{"items":["A",]}"""
        val legacyResult = runCatching { ZoteroJsonParser.parseDeleted(malformed) }
        val fastResult = runCatching {
            parseDeletedStreaming(StringReader(malformed), malformed.length)
        }
        assertEquals(legacyResult.isFailure, fastResult.isFailure)
        if (legacyResult.isFailure) {
            assertEquals(
                legacyResult.exceptionOrNull()!!.message,
                fastResult.exceptionOrNull()!!.message
            )
            assertTrue(legacyResult.exceptionOrNull() is SerializationException)
            assertTrue(fastResult.exceptionOrNull() is SerializationException)
        } else {
            assertEquals(legacyResult.getOrThrow(), fastResult.getOrThrow())
        }
    }

    @Test
    fun streamingParsers_strictLenientResidualLocked() {
        val lenientVersions = listOf(
            "{'K':1}",
            "{K:1}",
            "{\"K\":1,}",
            "{\"K\":1/*comment*/}",
            "{\"K\":'1'}",
            "{\"K\":+1}",
            "{\"K\":.5}",
            "{\"K\":01}",
            "{\"K\u0001\":1}"
        )
        for (body in lenientVersions) {
            assertThrows(
                "versions must reject lenient form at threshold=0: ${body.replace("\u0001", "\\u0001")}",
                SerializationException::class.java
            ) { parseItemVersionsStreaming(StringReader(body), 0) }
        }
        val lenientDeleted = listOf(
            "{'items':['A']}",
            "{items:['A']}",
            "{\"items\":[\"A\"],}",
            "{\"items\":[\"A\"]/*comment*/}",
            "{\"items\":[\"A\u0001B\"]}"
        )
        for (body in lenientDeleted) {
            assertThrows(
                "deleted must reject lenient form at threshold=0: ${body.replace("\u0001", "\\u0001")}",
                SerializationException::class.java
            ) { parseDeletedStreaming(StringReader(body), 0) }
        }
    }

    // -------------------------------------------------------------------------
    // C3D repository-level streaming tests (P17 §6.2)
    // -------------------------------------------------------------------------

    private fun nonItemResponseFor(
        request: RecordedRequest,
        headerVersion: Int,
        versionOf: Map<String, Long>
    ): MockResponse? {
        val url = request.requestUrl ?: return null
        return when {
            url.encodedPath.endsWith("/collections") -> jsonResponse(headerVersion, "[]")
            url.encodedPath.endsWith("/deleted") -> emptyDeletedResponse(headerVersion)
            url.encodedPath.endsWith("/items") && url.queryParameter("format") == "versions" -> {
                val since = url.queryParameter("since")?.toLongOrNull() ?: 0L
                jsonResponse(headerVersion, versionsBody(versionOf.filterValues { it > since }))
            }
            else -> null
        }
    }

    private fun itemKeysOf(request: RecordedRequest): List<String> =
        request.requestUrl?.queryParameter("itemKey").orEmpty().split(",").filter { it.isNotBlank() }

    @Test
    fun syncLibrary_versionsLargeBodyStreamsAndMatchesLegacy() = runBlocking {
        SafeCrashRecorder.clearRecentNonFatalsForTest()
        val keys = (1..100).map { "K" + it.toString().padStart(3, '0') }
        val versionOf: Map<String, Long> = keys.mapIndexed { index, key -> key to (index + 1).toLong() }.toMap()
        val headerVersion = 100
        val streaming = SyncTestHarness()
        val legacy = SyncTestHarness()
        try {
            for (harness in listOf(streaming, legacy)) {
                harness.setUpCredentials()
                harness.server.dispatcher = object : Dispatcher() {
                    override fun dispatch(request: RecordedRequest): MockResponse {
                        nonItemResponseFor(request, headerVersion, versionOf)?.let { return it }
                        val path = request.requestUrl?.encodedPath.orEmpty()
                        if (path.endsWith("/items")) {
                            val requested = itemKeysOf(request)
                            return jsonResponse(
                                headerVersion,
                                batchBody(requested.map { it to versionOf.getValue(it).toInt() })
                            )
                        }
                        return MockResponse().setResponseCode(400).setBody("unexpected request")
                    }
                }
            }
            val streamingRepo = streaming.newRepository().also { repo ->
                repo.responseLimits = repo.responseLimits.copy(smallBatchFullBufferChars = 32)
            }
            val legacyRepo = legacy.newRepository()

            val streamedResult = withTimeout(5_000L) { streamingRepo.syncLibraryWithResult(false) }
            val legacyResult = withTimeout(5_000L) { legacyRepo.syncLibraryWithResult(false) }

            assertTrue("streaming run must succeed: ${streamedResult.exceptionOrNull()}", streamedResult.isSuccess)
            assertTrue("legacy run must succeed: ${legacyResult.exceptionOrNull()}", legacyResult.isSuccess)
            val streamed = streamedResult.getOrThrow()
            val baseline = legacyResult.getOrThrow()

            assertEquals(100, streamed.papersChanged)
            assertEquals(baseline.papersChanged, streamed.papersChanged)
            assertEquals(baseline.skippedParseCount, streamed.skippedParseCount)
            assertEquals(baseline.pendingParseCount, streamed.pendingParseCount)
            assertEquals(baseline.fromVersion, streamed.fromVersion)
            assertEquals(baseline.toVersion, streamed.toVersion)
            assertEquals(100L, streamed.toVersion)
            assertEquals(0, streamed.skippedParseCount)
            assertEquals(0, streamed.pendingParseCount)
            assertEquals(100L, streaming.dao.getSyncState()?.libraryVersion)
            assertEquals(100L, legacy.dao.getSyncState()?.libraryVersion)
            assertEquals(legacy.dao.items.keys.toList(), streaming.dao.items.keys.toList())
            assertEquals(
                legacy.dao.items.mapValues { it.value.version },
                streaming.dao.items.mapValues { it.value.version }
            )
            assertEquals(listOf(keys.take(50), keys.drop(50)), streaming.dao.persistedItemKeyBatches)
            assertEquals(legacy.dao.persistedItemKeyBatches, streaming.dao.persistedItemKeyBatches)
            assertEquals(1, streaming.dao.rebuildFtsCalls)
            assertEquals(100, streaming.dao.ftsEntries.size)
            assertTrue(streaming.dao.ftsEntries.map { it.itemKey }.toSet().containsAll(keys))
        } finally {
            for (harness in listOf(streaming, legacy)) {
                runCatching { harness.close() }
            }
            SafeCrashRecorder.clearRecentNonFatalsForTest()
        }
    }
    @Test
    fun syncLibrary_deletedLargeBodyStreamsAndMatchesLegacy() = runBlocking {
        SafeCrashRecorder.clearRecentNonFatalsForTest()
        val keys = (1..100).map { "D" + it.toString().padStart(3, '0') }
        val deletedJson = """{"collections":[],"items":[""" +
            keys.joinToString(",") { "\"$it\"" } + "]}"
        val headerVersion = 100
        assertTrue("deleted fixture must exceed the 32-char streaming threshold", deletedJson.length > 32)
        val streaming = SyncTestHarness()
        val legacy = SyncTestHarness()
        try {
            for (harness in listOf(streaming, legacy)) {
                harness.setUpCredentials()
                keys.forEach { key ->
                    harness.dao.items[key] = ItemEntity(
                        key = key,
                        itemType = "journalArticle",
                        title = "Paper $key",
                        version = 1L
                    )
                }
                harness.server.dispatcher = object : Dispatcher() {
                    override fun dispatch(request: RecordedRequest): MockResponse {
                        val url = request.requestUrl ?: return MockResponse().setResponseCode(400)
                        return when {
                            url.encodedPath.endsWith("/collections") -> jsonResponse(headerVersion, "[]")
                            url.encodedPath.endsWith("/deleted") ->
                                chunkedResponse(headerVersion, deletedJson, maxChunkSize = 512)
                            url.encodedPath.endsWith("/items") &&
                                url.queryParameter("format") == "versions" -> jsonResponse(headerVersion, "{}")
                            else -> MockResponse().setResponseCode(400).setBody("unexpected request")
                        }
                    }
                }
            }
            val streamingRepo = streaming.newRepository().also { repo ->
                repo.responseLimits = repo.responseLimits.copy(smallBatchFullBufferChars = 32)
            }
            val legacyRepo = legacy.newRepository()

            assertEquals(
                ZoteroJsonParser.parseDeleted(deletedJson),
                parseDeletedStreaming(StringReader(deletedJson), 32)
            )
            val streamedResult = withTimeout(5_000L) { streamingRepo.syncLibraryWithResult(false) }
            val legacyResult = withTimeout(5_000L) { legacyRepo.syncLibraryWithResult(false) }
            assertTrue("streaming run must succeed: ${streamedResult.exceptionOrNull()}", streamedResult.isSuccess)
            assertTrue("legacy run must succeed: ${legacyResult.exceptionOrNull()}", legacyResult.isSuccess)
            val streamed = streamedResult.getOrThrow()
            val baseline = legacyResult.getOrThrow()

            assertEquals(100, streamed.deletedCount)
            assertEquals(baseline.deletedCount, streamed.deletedCount)
            assertEquals(0, streamed.papersChanged)
            assertEquals(baseline.toVersion, streamed.toVersion)
            assertEquals(100L, streamed.toVersion)
            assertEquals(100L, streaming.dao.getSyncState()?.libraryVersion)
            assertEquals(100L, legacy.dao.getSyncState()?.libraryVersion)
            assertEquals(100, streaming.dao.items.size)
            assertTrue("all deleted keys must be marked deleted", streaming.dao.items.values.all { it.deleted })
            assertEquals(
                100,
                legacy.dao.items.values.count { it.deleted }
            )
            assertEquals(1, streaming.dao.rebuildFtsCalls)
            assertTrue("deleted-only full sync leaves no FTS rows", streaming.dao.ftsEntries.isEmpty())
        } finally {
            for (harness in listOf(streaming, legacy)) {
                runCatching { harness.close() }
            }
            SafeCrashRecorder.clearRecentNonFatalsForTest()
        }
    }
    @Test
    fun syncLibrary_versionsDeletedExactLimitAcceptedOneByteMoreRejected() = runBlocking {
        val keys = (1..100).map { "K" + it.toString().padStart(3, '0') }
        val versionOf: Map<String, Long> = keys.mapIndexed { index, key -> key to (index + 1).toLong() }.toMap()
        val headerVersion = 100
        val versionsJson = versionsBody(versionOf)
        val versionsLimit = versionsJson.toByteArray(Charsets.UTF_8).size.toLong()
        val versionsRejected = versionsJson + " "
        assertEquals(versionsLimit + 1L, versionsRejected.toByteArray(Charsets.UTF_8).size.toLong())
        val deletedJson = """{"collections":[],"items":[""" +
            keys.joinToString(",") { "\"$it\"" } + "]}"
        val deletedLimit = deletedJson.toByteArray(Charsets.UTF_8).size.toLong()
        val deletedRejected = deletedJson + " "
        assertEquals(deletedLimit + 1L, deletedRejected.toByteArray(Charsets.UTF_8).size.toLong())

        // 1) /items?format=versions body exactly at the byte ceiling: accepted.
        val h1 = SyncTestHarness()
        val c1 = CountingBodyInterceptor()
        try {
            SafeCrashRecorder.clearRecentNonFatalsForTest()
            h1.setUpCredentials()
            h1.server.dispatcher = object : Dispatcher() {
                override fun dispatch(request: RecordedRequest): MockResponse {
                    val url = request.requestUrl ?: return MockResponse().setResponseCode(400)
                    return when {
                        url.encodedPath.endsWith("/collections") -> jsonResponse(headerVersion, "[]")
                        url.encodedPath.endsWith("/deleted") -> emptyDeletedResponse(headerVersion)
                        url.encodedPath.endsWith("/items") &&
                            url.queryParameter("format") == "versions" ->
                            chunkedResponse(headerVersion, versionsJson, maxChunkSize = 1024)
                        url.encodedPath.endsWith("/items") -> {
                            val requested = itemKeysOf(request)
                            jsonResponse(
                                headerVersion,
                                batchBody(requested.map { it to versionOf.getValue(it).toInt() })
                            )
                        }
                        else -> MockResponse().setResponseCode(400).setBody("unexpected request")
                    }
                }
            }
            val repo = h1.newRepository(
                client = OkHttpClient.Builder().retryOnConnectionFailure(false).addInterceptor(c1).build()
            )
            repo.responseLimits = repo.responseLimits.copy(itemVersionsBytes = versionsLimit)
            val result = withTimeout(5_000L) { repo.syncLibraryWithResult(false) }
            assertTrue("exact limit versions must be accepted: ${result.exceptionOrNull()}", result.isSuccess)
            assertEquals(100, result.getOrThrow().papersChanged)
            assertEquals(100L, h1.dao.getSyncState()?.libraryVersion)
            assertTrue("versions body must be closed", c1.bodyClosed)
            assertTrue(
                "versions body must have been read (limit=$versionsLimit, read=${c1.bytesRead})",
                c1.bytesRead >= versionsLimit
            )
        } finally {
            h1.close()
            SafeCrashRecorder.clearRecentNonFatalsForTest()
        }

        // 2) /items?format=versions body one byte over the ceiling: rejected, bounded read, no retry.
        val h2 = SyncTestHarness()
        val c2 = CountingBodyInterceptor()
        try {
            SafeCrashRecorder.clearRecentNonFatalsForTest()
            h2.setUpCredentials()
            val versionsRequests = AtomicInteger(0)
            val itemRequests = AtomicInteger(0)
            h2.server.dispatcher = object : Dispatcher() {
                override fun dispatch(request: RecordedRequest): MockResponse {
                    val url = request.requestUrl ?: return MockResponse().setResponseCode(400)
                    return when {
                        url.encodedPath.endsWith("/collections") -> jsonResponse(headerVersion, "[]")
                        url.encodedPath.endsWith("/deleted") -> emptyDeletedResponse(headerVersion)
                        url.encodedPath.endsWith("/items") &&
                            url.queryParameter("format") == "versions" -> {
                            versionsRequests.incrementAndGet()
                            chunkedResponse(headerVersion, versionsRejected, maxChunkSize = 1024)
                        }
                        url.encodedPath.endsWith("/items") -> {
                            itemRequests.incrementAndGet()
                            MockResponse().setResponseCode(400)
                        }
                        else -> MockResponse().setResponseCode(400).setBody("unexpected request")
                    }
                }
            }
            val repo = h2.newRepository(
                client = OkHttpClient.Builder().retryOnConnectionFailure(false).addInterceptor(c2).build()
            )
            repo.responseLimits = repo.responseLimits.copy(itemVersionsBytes = versionsLimit)
            val result = withTimeout(5_000L) { repo.syncLibraryWithResult(false) }
            assertTrue("one byte over versions limit must fail", result.isFailure)
            assertEquals(1, versionsRequests.get())
            assertEquals(0, itemRequests.get())
            val read = c2.bytesRead
            assertTrue(
                "versions bytesRead=$read must be in (${versionsLimit + 1})..(${versionsLimit + 8192})",
                read in (versionsLimit + 1)..(versionsLimit + 8192)
            )
            assertTrue("rejected versions body must be closed", c2.bodyClosed)
            val reason = h2.strings[R.string.data_zotero_sync_retry_later]
            assertTrue(repo.syncProgress.value.errorMessage.orEmpty().contains(reason))
            assertEquals(reason, h2.dao.getSyncState()?.lastError)
            assertEquals(0L, h2.dao.getSyncState()?.libraryVersion ?: 0L)
            val diags = SafeCrashRecorder.getRecentNonFatals()
            assertTrue(
                "expected fixed O1 tag, got: $diags",
                diags.any { it.contains("ZoteroSync:ResponseTooLargeException") }
            )
            assertTrue(
                "diagnostics must not leak keys or sentinels, got: $diags",
                diags.all { !it.contains("K001") && !it.contains("SENTINEL") }
            )
        } finally {
            h2.close()
            SafeCrashRecorder.clearRecentNonFatalsForTest()
        }

        // 3) /deleted body exactly at the byte ceiling: accepted.
        val h3 = SyncTestHarness()
        val c3 = CountingBodyInterceptor()
        try {
            SafeCrashRecorder.clearRecentNonFatalsForTest()
            h3.setUpCredentials()
            val deletedRequests = AtomicInteger(0)
            val versionsRequests = AtomicInteger(0)
            h3.server.dispatcher = object : Dispatcher() {
                override fun dispatch(request: RecordedRequest): MockResponse {
                    val url = request.requestUrl ?: return MockResponse().setResponseCode(400)
                    return when {
                        url.encodedPath.endsWith("/collections") -> jsonResponse(headerVersion, "[]")
                        url.encodedPath.endsWith("/deleted") -> {
                            deletedRequests.incrementAndGet()
                            chunkedResponse(headerVersion, deletedJson, maxChunkSize = 1024)
                        }
                        url.encodedPath.endsWith("/items") &&
                            url.queryParameter("format") == "versions" -> {
                            versionsRequests.incrementAndGet()
                            jsonResponse(headerVersion, "{}")
                        }
                        else -> MockResponse().setResponseCode(400).setBody("unexpected request")
                    }
                }
            }
            val repo = h3.newRepository(
                client = OkHttpClient.Builder().retryOnConnectionFailure(false).addInterceptor(c3).build()
            )
            repo.responseLimits = repo.responseLimits.copy(deletedBytes = deletedLimit)
            val result = withTimeout(5_000L) { repo.syncLibraryWithResult(false) }
            assertTrue("exact limit deleted must be accepted: ${result.exceptionOrNull()}", result.isSuccess)
            assertEquals(100, result.getOrThrow().deletedCount)
            assertEquals(100L, h3.dao.getSyncState()?.libraryVersion)
            assertEquals(1, deletedRequests.get())
            assertEquals(1, versionsRequests.get())
            assertTrue("deleted body must be closed", c3.bodyClosed)
            assertTrue(
                "deleted body must have been read (limit=$deletedLimit, read=${c3.bytesRead})",
                c3.bytesRead >= deletedLimit
            )
        } finally {
            h3.close()
            SafeCrashRecorder.clearRecentNonFatalsForTest()
        }

        // 4) /deleted body one byte over the ceiling: rejected, bounded read, no versions/items request.
        val h4 = SyncTestHarness()
        val c4 = CountingBodyInterceptor()
        try {
            SafeCrashRecorder.clearRecentNonFatalsForTest()
            h4.setUpCredentials()
            val deletedRequests = AtomicInteger(0)
            val versionsRequests = AtomicInteger(0)
            h4.server.dispatcher = object : Dispatcher() {
                override fun dispatch(request: RecordedRequest): MockResponse {
                    val url = request.requestUrl ?: return MockResponse().setResponseCode(400)
                    return when {
                        url.encodedPath.endsWith("/collections") -> jsonResponse(headerVersion, "[]")
                        url.encodedPath.endsWith("/deleted") -> {
                            deletedRequests.incrementAndGet()
                            chunkedResponse(headerVersion, deletedRejected, maxChunkSize = 1024)
                        }
                        url.encodedPath.endsWith("/items") &&
                            url.queryParameter("format") == "versions" -> {
                            versionsRequests.incrementAndGet()
                            MockResponse().setResponseCode(400)
                        }
                        else -> MockResponse().setResponseCode(400).setBody("unexpected request")
                    }
                }
            }
            val repo = h4.newRepository(
                client = OkHttpClient.Builder().retryOnConnectionFailure(false).addInterceptor(c4).build()
            )
            repo.responseLimits = repo.responseLimits.copy(deletedBytes = deletedLimit)
            val result = withTimeout(5_000L) { repo.syncLibraryWithResult(false) }
            assertTrue("one byte over deleted limit must fail", result.isFailure)
            assertEquals(1, deletedRequests.get())
            assertEquals(0, versionsRequests.get())
            val read = c4.bytesRead
            assertTrue(
                "deleted bytesRead=$read must be in (${deletedLimit + 1})..(${deletedLimit + 8192})",
                read in (deletedLimit + 1)..(deletedLimit + 8192)
            )
            assertTrue("rejected deleted body must be closed", c4.bodyClosed)
            val reason = h4.strings[R.string.data_zotero_sync_retry_later]
            assertTrue(repo.syncProgress.value.errorMessage.orEmpty().contains(reason))
            assertEquals(reason, h4.dao.getSyncState()?.lastError)
            assertEquals(0L, h4.dao.getSyncState()?.libraryVersion ?: 0L)
            val diags = SafeCrashRecorder.getRecentNonFatals()
            assertTrue(
                "expected fixed O1 tag, got: $diags",
                diags.any { it.contains("ZoteroSync:ResponseTooLargeException") }
            )
            assertTrue(
                "diagnostics must not leak keys or sentinels, got: $diags",
                diags.all { !it.contains("K001") && !it.contains("SENTINEL") }
            )
        } finally {
            h4.close()
            SafeCrashRecorder.clearRecentNonFatalsForTest()
        }
    }

    @Test
    fun scalarRootOverLimitRejectedWithFixedMessage_andAtLimitAccepted() {
        val atLimitRaw = "\"" + "a".repeat(6_499_998) + "\""
        assertEquals(6_500_000, atLimitRaw.length)
        assertEquals(emptyMap<String, Long>(), versionsStreaming(atLimitRaw))
        assertEquals(ZoteroDeletedResponseDto(), deletedStreaming(atLimitRaw))

        val overLimit = "\"" + "a".repeat(6_499_999) + "\""
        val versionsError = assertThrows(SerializationException::class.java) {
            versionsStreaming(overLimit)
        }
        assertEquals("scalar root exceeds limit", versionsError.message)
        assertTrue(
            "fixed message must not echo the payload",
            versionsError.message.orEmpty().length < 64 &&
                !versionsError.message.orEmpty().contains("aaaa")
        )
        val deletedError = assertThrows(SerializationException::class.java) {
            deletedStreaming(overLimit)
        }
        assertEquals("scalar root exceeds limit", deletedError.message)
    }

    @Test
    fun flatCursorSkipsLargeUnknownAndNestedValuesWithoutMaterializing() {
        val big = "x".repeat(1_000_000)
        val versions = versionsStreaming(
            "{\"K1\":1,\"NEST\":{\"a\":\"$big\",\"n\":[1e999,true,null]},\"ARR\":[\"$big\"]}"
        )
        assertEquals(mapOf("K1" to 1L, "NEST" to 0L, "ARR" to 0L), versions)

        val deleted = deletedStreaming(
            "{\"items\":[\"K1\"],\"pad\":\"$big\",\"meta\":{\"note\":\"$big\"},\"collections\":{\"pad\":\"$big\"}}"
        )
        assertEquals(ZoteroDeletedResponseDto(items = listOf("K1")), deleted)
    }

    @Test
    fun flatCursorMaterializedTokensOverLimitUseFixedMessage() {
        val tooLong = "1".repeat(FLAT_MAX_MATERIALIZED_TOKEN_CHARS + 1)
        val versionValueError = assertThrows(SerializationException::class.java) {
            versionsStreaming("{\"K\":\"$tooLong\"}")
        }
        assertEquals("token exceeds limit", versionValueError.message)
        val keyError = assertThrows(SerializationException::class.java) {
            versionsStreaming("{\"" + "k".repeat(FLAT_MAX_MATERIALIZED_TOKEN_CHARS + 1) + "\":1}")
        }
        assertEquals("token exceeds limit", keyError.message)
        val deletedItemError = assertThrows(SerializationException::class.java) {
            deletedStreaming("{\"items\":[\"$tooLong\"]}")
        }
        assertEquals("token exceeds limit", deletedItemError.message)
        // A literal/number token in a known deleted array is materialized and capped too.
        val numberError = assertThrows(SerializationException::class.java) {
            deletedStreaming("{\"items\":[$tooLong]}")
        }
        assertEquals("token exceeds limit", numberError.message)
    }
}
