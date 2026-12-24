package io.github.lionelsy.zoteroreader.data.zotero

import io.github.lionelsy.zoteroreader.util.SafeCrashRecorder
import kotlinx.coroutines.CancellationException
import kotlinx.serialization.SerializationException
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.StringReader

/**
 * Baseline-red tests for P1-7: fatal `OutOfMemoryError` / cancellation thrown from the inline
 * base64 stripper must propagate out of `ZoteroJsonParser.parseItemsBatch` instead of being
 * swallowed as a per-record parse failure.
 *
 * At baseline `bccf882`, the per-record parse (including `parseNote`) sits inside `runCatching`,
 * which catches `Throwable`: both errors below are swallowed, the batch is returned with the note
 * in `failedParseKeys`, and `assertThrows` fails. Green phase: `runCatchingRecord` rethrows them.
 *
 * Only baseline symbols are used here: the existing two-argument internal
 * `parseItemsBatch(jsonString, stripInlineBase64)` overload.
 */
class ZoteroJsonParserOomPropagationTest {

    /**
     * One valid note record. `parseNote` calls the strip lambda unconditionally on the note HTML
     * (even when the HTML contains no inline base64), so the injected throw always fires.
     */
    private val noteJson =
        """[{"key":"NOTE0001","version":3,"data":{"key":"NOTE0001","version":3,"itemType":"note","parentItem":"ITEM0001","note":"<p>hello</p>"}}]"""

    @Test
    fun parseItemsBatch_propagatesOutOfMemoryErrorFromStrip() {
        try {
            val failure = assertThrows(OutOfMemoryError::class.java) {
                ZoteroJsonParser.parseItemsBatch(noteJson) {
                    throw OutOfMemoryError("simulated strip OOM")
                }
            }
            assertEquals("simulated strip OOM", failure.message)
        } finally {
            SafeCrashRecorder.clearRecentNonFatalsForTest()
        }
    }

    @Test
    fun parseItemsBatch_propagatesCancellationFromStrip() {
        try {
            val failure = assertThrows(CancellationException::class.java) {
                ZoteroJsonParser.parseItemsBatch(noteJson) {
                    throw CancellationException("simulated cancel")
                }
            }
            assertEquals("simulated cancel", failure.message)
        } finally {
            SafeCrashRecorder.clearRecentNonFatalsForTest()
        }
    }

    private val envelopeRecordJson =
        """[{"key":"ENV00001","version":5,"data":{"key":"ENV00001","version":5,"itemType":"journalArticle","title":"Envelope"}}]"""

    private val metaRecordJson =
        """[{"key":"META0001","version":6,"meta":{"creatorSummary":"MetaSummary","parsedDate":"2020-01-01","numChildren":2},"data":{"key":"META0001","version":6,"itemType":"journalArticle","title":"With Meta"}}]"""

    private val attachmentRecordJson =
        """[{"key":"ATT00001","version":7,"data":{"key":"ATT00001","version":7,"itemType":"attachment","title":"PDF","linkMode":"imported_url","filename":"a.pdf","contentType":"application/pdf","tags":[]}}]"""

    private val annotationRecordJson =
        """[{"key":"ANN00001","version":8,"data":{"key":"ANN00001","version":8,"itemType":"annotation","parentItem":"ATT00001","annotationType":"highlight","annotationText":"hi","annotationComment":"c"}}]"""

    private val libraryRecordJson =
        """[{"key":"LIB00001","version":9,"data":{"key":"LIB00001","version":9,"itemType":"journalArticle","title":"Lib Paper"}}]"""

    private val productionStrip: (String) -> String = { ZoteroJsonParser.stripInlineBase64DataUris(it) }

    private fun parseWithSeams(json: String, seams: ZoteroItemRecordSeams): ParsedItemsBatch =
        ZoteroJsonParser.parseItemsBatch(json, productionStrip, seams)

    private fun withCrashRecorderCleanup(block: () -> Unit) {
        try {
            block()
        } finally {
            SafeCrashRecorder.clearRecentNonFatalsForTest()
        }
    }

    private fun assertSeamPropagates(
        json: String,
        seamsFor: (Throwable, () -> Unit) -> ZoteroItemRecordSeams
    ) {
        val failures: List<Throwable> = listOf(
            OutOfMemoryError("SENTINEL_SEAM_OOM"),
            CancellationException("SENTINEL_SEAM_CE"),
            ResponseTooLargeException(1L, 2L, "items_batch"),
            RecordTooLargeException(1, 2)
        )
        for (failure in failures) {
            var calls = 0
            val seams = seamsFor(failure) { calls++ }
            val thrown = runCatching { parseWithSeams(json, seams) }.exceptionOrNull()
            assertSame(
                "${failure.javaClass.simpleName} must propagate unchanged",
                failure,
                thrown
            )
            assertEquals(
                "seam must be invoked once for ${failure.javaClass.simpleName}",
                1,
                calls
            )
        }
    }

    @Test
    fun runCatchingRecord_propagatesOomCeAndBothBounds_swallowsOrdinary() {
        withCrashRecorderCleanup {
            val oom = OutOfMemoryError("SENTINEL_OOM")
            assertSame(oom, assertThrows(OutOfMemoryError::class.java) {
                runCatchingRecord<Unit> { throw oom }
            })
            val ce = CancellationException("SENTINEL_CE")
            assertSame(ce, assertThrows(CancellationException::class.java) {
                runCatchingRecord<Unit> { throw ce }
            })
            val responseTooLarge = ResponseTooLargeException(10L, 11L, "items_batch")
            assertSame(responseTooLarge, assertThrows(ResponseTooLargeException::class.java) {
                runCatchingRecord<Unit> { throw responseTooLarge }
            })
            val recordTooLarge = RecordTooLargeException(10, 11)
            assertSame(recordTooLarge, assertThrows(RecordTooLargeException::class.java) {
                runCatchingRecord<Unit> { throw recordTooLarge }
            })
            val nodeLimit = ElementNodeLimitException(64, 65)
            assertSame(nodeLimit, assertThrows(ElementNodeLimitException::class.java) {
                runCatchingRecord<Unit> { throw nodeLimit }
            })
            assertNull(runCatchingRecord<Unit> { throw SerializationException("ordinary decode failure") })
            assertNull(runCatchingRecord<Unit> { throw IllegalArgumentException("ordinary bad value") })
            assertNull(runCatchingRecord<Unit> { throw IllegalStateException("ordinary state") })
            assertEquals(42, runCatchingRecord { 42 })
            assertEquals("ok", runCatchingRecord { "ok" })
        }
    }

    @Test
    fun parseCreators_propagatesOomAndCeFromInjectedDecoder() {
        withCrashRecorderCleanup {
            val input = JsonArray(listOf(JsonPrimitive("creator-1"), JsonPrimitive("creator-2")))
            val oom = OutOfMemoryError("SENTINEL_CREATOR_OOM")
            var calls = 0
            assertSame(oom, assertThrows(OutOfMemoryError::class.java) {
                ZoteroJsonParser.parseCreators(input) {
                    calls++
                    throw oom
                }
            })
            assertEquals(1, calls)

            val ce = CancellationException("SENTINEL_CREATOR_CE")
            calls = 0
            assertSame(ce, assertThrows(CancellationException::class.java) {
                ZoteroJsonParser.parseCreators(input) {
                    calls++
                    throw ce
                }
            })
            assertEquals(1, calls)
        }
    }

    @Test
    fun parseTagDtos_propagatesOomAndCeFromInjectedDecoder() {
        withCrashRecorderCleanup {
            val input = JsonArray(
                listOf(
                    JsonObject(mapOf("tag" to JsonPrimitive("tag-1"))),
                    JsonPrimitive("plain-tag")
                )
            )
            val oom = OutOfMemoryError("SENTINEL_TAG_OOM")
            var calls = 0
            assertSame(oom, assertThrows(OutOfMemoryError::class.java) {
                ZoteroJsonParser.parseTagDtos(input) {
                    calls++
                    throw oom
                }
            })
            assertEquals(1, calls)

            val ce = CancellationException("SENTINEL_TAG_CE")
            calls = 0
            assertSame(ce, assertThrows(CancellationException::class.java) {
                ZoteroJsonParser.parseTagDtos(input) {
                    calls++
                    throw ce
                }
            })
            assertEquals(1, calls)
        }
    }

    @Test
    fun parseCreators_ordinaryDecodeFailureStillSkipped() {
        withCrashRecorderCleanup {
            val input = JsonArray(listOf(JsonPrimitive("x"), JsonPrimitive("y")))
            var calls = 0
            val result = ZoteroJsonParser.parseCreators(input) {
                calls++
                throw SerializationException("ordinary creator decode failure")
            }
            assertTrue(result.isEmpty())
            assertEquals(2, calls)

            val mixed = JsonArray(
                listOf(
                    JsonObject(
                        mapOf(
                            "creatorType" to JsonPrimitive("author"),
                            "lastName" to JsonPrimitive("Smith")
                        )
                    ),
                    JsonObject(
                        mapOf(
                            "creatorType" to JsonPrimitive("author"),
                            "firstName" to JsonPrimitive("OnlyFirst")
                        )
                    )
                )
            )
            val decoded = ZoteroJsonParser.parseCreators(mixed)
            assertEquals(2, decoded.size)
            assertEquals("Smith", decoded[0].lastName)
            assertEquals("OnlyFirst", decoded[1].firstName)
        }
    }

    @Test
    fun parseTagDtos_ordinaryDecodeFailureStillSkipped() {
        withCrashRecorderCleanup {
            val input = JsonArray(
                listOf(
                    JsonObject(mapOf("tag" to JsonPrimitive("a"))),
                    JsonObject(mapOf("tag" to JsonPrimitive("b"))),
                    JsonPrimitive(" plain-tag ")
                )
            )
            var calls = 0
            val result = ZoteroJsonParser.parseTagDtos(input) {
                calls++
                throw SerializationException("ordinary tag decode failure")
            }
            assertEquals(1, result.size)
            assertEquals("plain-tag", result.single().tag)
            assertEquals(2, calls)

            val defaultDecoded = ZoteroJsonParser.parseTagDtos(
                JsonArray(
                    listOf(
                        JsonObject(
                            mapOf(
                                "tag" to JsonPrimitive("x"),
                                "type" to JsonPrimitive(1)
                            )
                        )
                    )
                )
            )
            assertEquals(1, defaultDecoded.size)
            assertEquals("x", defaultDecoded.single().tag)
            assertEquals(1, defaultDecoded.single().type)
        }
    }

    @Test
    fun parseCollectionsPage_propagatesOomAndCeFromEnvelopeDecoder() {
        withCrashRecorderCleanup {
            val json = """[{"key":"C1","version":1,"data":{"key":"C1","version":1,"name":"N"}}]"""
            val oom = OutOfMemoryError("SENTINEL_COLLECTION_OOM")
            var calls = 0
            assertSame(oom, assertThrows(OutOfMemoryError::class.java) {
                ZoteroJsonParser.parseCollectionsPage(json) {
                    calls++
                    throw oom
                }
            })
            assertEquals(1, calls)

            val ce = CancellationException("SENTINEL_COLLECTION_CE")
            calls = 0
            assertSame(ce, assertThrows(CancellationException::class.java) {
                ZoteroJsonParser.parseCollectionsPage(json) {
                    calls++
                    throw ce
                }
            })
            assertEquals(1, calls)
        }
    }

    @Test
    fun parseCollectionsPage_ordinaryEnvelopeFailureStillSkipped() {
        withCrashRecorderCleanup {
            val json = """[{"key":"C1","version":1,"data":{"key":"C1","version":1,"name":"Wrong"}},{"key":"C2","version":2,"data":{"key":"C2","version":2,"name":"Right"}}]"""
            var calls = 0
            val page = ZoteroJsonParser.parseCollectionsPage(json) { element ->
                calls++
                val key = ((element as JsonObject)["key"] as JsonPrimitive).content
                if (key == "C1") throw SerializationException("ordinary envelope decode failure")
                ZoteroCollectionEnvelopeDto(
                    key = key,
                    version = 2L,
                    data = ZoteroCollectionDataDto(key = key, version = 2L, name = "Right")
                )
            }
            assertEquals(2, calls)
            assertEquals(2, page.rawCount)
            assertEquals(1, page.collections.size)
            assertEquals("C2", page.collections.single().key)
            assertEquals("Right", page.collections.single().name)
            assertEquals(2L, page.maxVersion)
            assertEquals(2L, page.collections.single().version)
        }
    }

    @Test
    fun parseKeyInfo_propagatesOomAndCeFromAccessDecoder() {
        withCrashRecorderCleanup {
            val json = """{"key":"KEY0001","userID":12345,"username":"tester","access":{"user":{"library":true,"write":false}}}"""
            val oom = OutOfMemoryError("SENTINEL_ACCESS_OOM")
            var calls = 0
            assertSame(oom, assertThrows(OutOfMemoryError::class.java) {
                ZoteroJsonParser.parseKeyInfo(json, decodeAccess = {
                    calls++
                    throw oom
                })
            })
            assertEquals(1, calls)

            val ce = CancellationException("SENTINEL_ACCESS_CE")
            calls = 0
            assertSame(ce, assertThrows(CancellationException::class.java) {
                ZoteroJsonParser.parseKeyInfo(json, decodeAccess = {
                    calls++
                    throw ce
                })
            })
            assertEquals(1, calls)
        }
    }

    @Test
    fun parseKeyInfo_ordinaryAccessDecodeFailureStillNull() {
        withCrashRecorderCleanup {
            val json = """{"key":"KEY0001","userID":12345,"username":"tester","access":{"user":{"library":true,"notes":true,"write":false}}}"""
            val info = ZoteroJsonParser.parseKeyInfo(json, decodeAccess = {
                throw SerializationException("ordinary access decode failure")
            })
            assertFalse(info.canReadLibrary)
            assertFalse(info.canReadNotes)
            assertFalse(info.hasWriteAccess)
            assertFalse(info.readOnlyVerified)
            assertEquals("12345", info.userId)
            assertEquals("KEY0001", info.key)
            assertEquals("tester", info.username)

            val defaultInfo = ZoteroJsonParser.parseKeyInfo(json)
            assertTrue(defaultInfo.canReadLibrary)
            assertTrue(defaultInfo.canReadNotes)
            assertFalse(defaultInfo.hasWriteAccess)
            assertTrue(defaultInfo.readOnlyVerified)
        }
    }

    @Test
    fun parseItemsBatch_seamsPropagateOomCeAndBounds() {
        withCrashRecorderCleanup {
            assertSeamPropagates(envelopeRecordJson) { failure, onCall ->
                ZoteroItemRecordSeams(decodeEnvelope = { onCall(); throw failure })
            }
            assertSeamPropagates(metaRecordJson) { failure, onCall ->
                ZoteroItemRecordSeams(decodeMeta = { onCall(); throw failure })
            }
            assertSeamPropagates(attachmentRecordJson) { failure, onCall ->
                ZoteroItemRecordSeams(parseAttachment = { _, _, _ -> onCall(); throw failure })
            }
            assertSeamPropagates(annotationRecordJson) { failure, onCall ->
                ZoteroItemRecordSeams(parseAnnotation = { _, _, _ -> onCall(); throw failure })
            }
            assertSeamPropagates(libraryRecordJson) { failure, onCall ->
                ZoteroItemRecordSeams(parseLibraryItem = { _, _, _, _, _ -> onCall(); throw failure })
            }

            // Ordinary SerializationException stays isolated per seam (no batch escape).
            val envelopeFallback = parseWithSeams(
                envelopeRecordJson,
                ZoteroItemRecordSeams(decodeEnvelope = { throw SerializationException("ordinary envelope") })
            )
            assertEquals(1, envelopeFallback.items.size)
            assertEquals("Envelope", envelopeFallback.items.single().title)
            assertTrue(envelopeFallback.failedParseKeys.isEmpty())

            val metaOrdinary = parseWithSeams(
                metaRecordJson,
                ZoteroItemRecordSeams(decodeMeta = { throw SerializationException("ordinary meta") })
            )
            assertEquals(1, metaOrdinary.items.size)
            assertTrue(metaOrdinary.failedParseKeys.isEmpty())
            assertEquals("", metaOrdinary.items.single().date)
            assertEquals("", metaOrdinary.items.single().creatorsSummary)

            val attachmentOrdinary = parseWithSeams(
                attachmentRecordJson,
                ZoteroItemRecordSeams(
                    parseAttachment = { _, _, _ -> throw SerializationException("ordinary attachment") }
                )
            )
            assertTrue(attachmentOrdinary.attachments.isEmpty())
            assertEquals(listOf("ATT00001"), attachmentOrdinary.failedParseKeys)
            assertEquals(mapOf("ATT00001" to 7L), attachmentOrdinary.failedParseVersions)

            val annotationOrdinary = parseWithSeams(
                annotationRecordJson,
                ZoteroItemRecordSeams(
                    parseAnnotation = { _, _, _ -> throw SerializationException("ordinary annotation") }
                )
            )
            assertTrue(annotationOrdinary.annotations.isEmpty())
            assertEquals(listOf("ANN00001"), annotationOrdinary.failedParseKeys)
            assertEquals(mapOf("ANN00001" to 8L), annotationOrdinary.failedParseVersions)

            val libraryOrdinary = parseWithSeams(
                libraryRecordJson,
                ZoteroItemRecordSeams(
                    parseLibraryItem = { _, _, _, _, _ -> throw SerializationException("ordinary library") }
                )
            )
            assertTrue(libraryOrdinary.items.isEmpty())
            assertEquals(listOf("LIB00001"), libraryOrdinary.failedParseKeys)
            assertEquals(mapOf("LIB00001" to 9L), libraryOrdinary.failedParseVersions)

            // decodeMeta = { null } means "no meta", never a parse failure.
            val noMeta = parseWithSeams(metaRecordJson, ZoteroItemRecordSeams(decodeMeta = { null }))
            assertEquals(1, noMeta.items.size)
            assertTrue(noMeta.failedParseKeys.isEmpty())
            assertEquals("", noMeta.items.single().date)
            assertEquals("", noMeta.items.single().creatorsSummary)
            assertEquals(0, noMeta.failedParseMinVersion)

            // Default seams keep the production meta path intact.
            val withMeta = parseWithSeams(metaRecordJson, ZoteroItemRecordSeams())
            assertEquals("2020-01-01", withMeta.items.single().date)
            assertEquals("MetaSummary", withMeta.items.single().creatorsSummary)
        }
    }

    @Test
    fun parseItemsBatch_metaAndRecordParsersPropagateOom() {
        withCrashRecorderCleanup {
            val oom = OutOfMemoryError("SENTINEL_POINT_OOM")

            var calls = 0
            var thrown = runCatching {
                parseWithSeams(
                    envelopeRecordJson,
                    ZoteroItemRecordSeams(decodeEnvelope = {
                        calls++
                        throw oom
                    })
                )
            }.exceptionOrNull()
            assertSame(oom, thrown)
            assertEquals(1, calls)

            calls = 0
            thrown = runCatching {
                parseWithSeams(
                    metaRecordJson,
                    ZoteroItemRecordSeams(decodeMeta = {
                        calls++
                        throw oom
                    })
                )
            }.exceptionOrNull()
            assertSame(oom, thrown)
            assertEquals(1, calls)

            calls = 0
            thrown = runCatching {
                parseWithSeams(
                    attachmentRecordJson,
                    ZoteroItemRecordSeams(parseAttachment = { _, _, _ ->
                        calls++
                        throw oom
                    })
                )
            }.exceptionOrNull()
            assertSame(oom, thrown)
            assertEquals(1, calls)

            // parseNote is wired directly (not a seam): inject through its strip lambda.
            calls = 0
            thrown = runCatching {
                ZoteroJsonParser.parseItemsBatch(noteJson) {
                    calls++
                    throw oom
                }
            }.exceptionOrNull()
            assertSame(oom, thrown)
            assertEquals(1, calls)

            calls = 0
            thrown = runCatching {
                parseWithSeams(
                    annotationRecordJson,
                    ZoteroItemRecordSeams(parseAnnotation = { _, _, _ ->
                        calls++
                        throw oom
                    })
                )
            }.exceptionOrNull()
            assertSame(oom, thrown)
            assertEquals(1, calls)

            calls = 0
            thrown = runCatching {
                parseWithSeams(
                    libraryRecordJson,
                    ZoteroItemRecordSeams(parseLibraryItem = { _, _, _, _, _ ->
                        calls++
                        throw oom
                    })
                )
            }.exceptionOrNull()
            assertSame(oom, thrown)
            assertEquals(1, calls)

            // F-4 / A-04: decodeMeta = { null } is the no-meta scenario, not an error.
            val noMeta = parseWithSeams(metaRecordJson, ZoteroItemRecordSeams(decodeMeta = { null }))
            assertEquals(1, noMeta.items.size)
            assertTrue(noMeta.failedParseKeys.isEmpty())
            assertEquals("", noMeta.items.single().date)
            assertEquals("", noMeta.items.single().creatorsSummary)

            val withMeta = parseWithSeams(metaRecordJson, ZoteroItemRecordSeams())
            assertEquals("2020-01-01", withMeta.items.single().date)
            assertEquals("MetaSummary", withMeta.items.single().creatorsSummary)
        }
    }

    @Test
    fun parseItemsBatch_ordinaryMalformedStillFailedParseKeys() {
        withCrashRecorderCleanup {
            val json = """
                [
                  {"broken": true},
                  {"key": "FAIL0001", "version": 7},
                  {"key": "FAIL0002", "version": 3, "data": {"key": "FAIL0002", "version": 3}},
                  {"key": "OK000003", "version": 5, "data": {"key": "OK000003", "version": 5, "itemType": "journalArticle", "title": "OK"}}
                ]
            """.trimIndent()
            val batch = ZoteroJsonParser.parseItemsBatch(json)
            assertEquals(listOf("FAIL0001", "FAIL0002"), batch.failedParseKeys)
            assertEquals(mapOf("FAIL0001" to 7L, "FAIL0002" to 3L), batch.failedParseVersions)
            assertEquals(3L, batch.failedParseMinVersion)
            assertEquals(1, batch.unidentifiedParseFailureCount)
            assertEquals(1, batch.items.size)
            assertEquals("OK", batch.items.single().title)
            assertEquals(4, batch.rawCount)
            assertEquals(7L, batch.maxVersion)
            val streamed = ZoteroJsonParser.parseItemsBatchStreaming(
                StringReader(json),
                StreamParseLimits(fullBufferThresholdChars = 0)
            )
            assertEquals(batch, streamed)

            // An ordinary failure thrown by the strip lambda still isolates only that note.
            val twoNotes = """
                [
                  {"key":"BADNOTE1","version":2,"data":{"key":"BADNOTE1","version":2,"itemType":"note","note":"<p>BAD</p>"}},
                  {"key":"OKNOTE02","version":4,"data":{"key":"OKNOTE02","version":4,"itemType":"note","note":"<p>good</p>"}}
                ]
            """.trimIndent()
            val notesBatch = ZoteroJsonParser.parseItemsBatch(twoNotes) { html ->
                if (html.contains("BAD")) throw SerializationException("ordinary strip failure")
                ZoteroJsonParser.stripInlineBase64DataUris(html)
            }
            assertEquals(listOf("BADNOTE1"), notesBatch.failedParseKeys)
            assertEquals(mapOf("BADNOTE1" to 2L), notesBatch.failedParseVersions)
            assertEquals(2L, notesBatch.failedParseMinVersion)
            assertEquals(1, notesBatch.notes.size)
            assertEquals("OKNOTE02", notesBatch.notes.single().key)
            assertEquals(2, notesBatch.rawCount)
            assertEquals(0, notesBatch.unidentifiedParseFailureCount)
        }
    }
}
