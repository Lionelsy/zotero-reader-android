package io.github.lionelsy.zoteroreader.data.zotero

import io.github.lionelsy.zoteroreader.util.SafeCrashRecorder
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.builtins.ListSerializer
import okhttp3.mockwebserver.Dispatcher
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.RecordedRequest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.concurrent.atomic.AtomicInteger

/**
 * End-to-end sync regression over the mock Zotero service.
 *
 * The first sync delivers one item whose abstract, extra (with the DOI line after 200,000
 * filler characters) and 600 long-name creators exceed the storage caps, plus one annotation
 * with a multi-megabyte text. After the first sync the persisted rows must hold the clipped
 * values with a library version of 1. Marking the item read and syncing again with a small
 * replacement for the same item key must update the text and version while preserving the
 * local read state and advancing the library version to 2.
 */
class OversizedItemSyncBudgetIntegrationTest {

    @Test
    fun syncLibrary_clipsOversizedItemAndAnnotationThenMergesUpdate() = runBlocking {
        SafeCrashRecorder.clearRecentNonFatalsForTest()
        val harness = SyncTestHarness()
        try {
            harness.setUpCredentials()
            val itemKey = "ITEM0001"
            val annotationKey = "ANN00001"
            val parentAttachmentKey = "ATT00001"
            val creators = longNameCreators(600)
            val firstVersionOf = mapOf(itemKey to 1L, annotationKey to 1L)
            val secondVersionOf = mapOf(itemKey to 2L, annotationKey to 1L)
            val firstBatch = firstBatchBody(itemKey, annotationKey, parentAttachmentKey, creators)
            val secondBatch = secondBatchBody(itemKey)
            var phase = 1
            val itemBatchRequests = AtomicInteger(0)
            harness.server.dispatcher = object : Dispatcher() {
                override fun dispatch(request: RecordedRequest): MockResponse {
                    val url = request.requestUrl ?: return MockResponse().setResponseCode(400)
                    val headerVersion = if (phase == 1) 1 else 2
                    val versionOf = if (phase == 1) firstVersionOf else secondVersionOf
                    return when {
                        url.encodedPath.endsWith("/collections") ->
                            jsonResponse(headerVersion, "[]")
                        url.encodedPath.endsWith("/deleted") ->
                            emptyDeletedResponse(headerVersion)
                        url.encodedPath.endsWith("/items") &&
                            url.queryParameter("format") == "versions" -> {
                            val since = url.queryParameter("since")?.toLongOrNull() ?: 0L
                            jsonResponse(headerVersion, versionsBody(versionOf.filterValues { it > since }))
                        }
                        url.encodedPath.endsWith("/items") -> {
                            itemBatchRequests.incrementAndGet()
                            jsonResponse(headerVersion, if (phase == 1) firstBatch else secondBatch)
                        }
                        else -> MockResponse().setResponseCode(400).setBody("unexpected request")
                    }
                }
            }
            val repo = harness.newRepository()

            val firstResult = withTimeout(15_000L) { repo.syncLibraryWithResult(false) }
            assertTrue(
                "first sync must succeed: ${firstResult.exceptionOrNull()}",
                firstResult.isSuccess
            )
            assertEquals(1L, harness.dao.getSyncState()?.libraryVersion)

            val storedItem = harness.dao.items[itemKey]
            assertTrue("the oversized item must be persisted", storedItem != null)
            val item = storedItem!!
            assertEquals("Legacy giant record", item.title)
            assertEquals("A".repeat(196_608), item.abstractNote)
            assertEquals("x".repeat(131_072), item.extra)
            assertEquals("10.1000/" + "d".repeat(1016), item.doi)
            assertEquals("k".repeat(1024), item.citationKey)
            assertEquals("L".repeat(180) + "000 et al.", item.creatorsSummary)
            val decoded = ZoteroJsonParser.json.decodeFromString(
                ListSerializer(ZoteroCreatorDto.serializer()),
                item.creatorsJson
            )
            assertTrue(
                "oversized creators must be clipped at whole objects, got ${decoded.size}",
                decoded.size in 1 until creators.size
            )
            assertEquals(creators.take(decoded.size), decoded)
            assertEquals(ZoteroJsonParser.formatCreatorsSummary(decoded, null), item.creatorsSummary)
            assertTrue(ZoteroJsonParser.utf8ByteLength(item.creatorsJson) <= 131_072)
            assertEquals(1L, item.version)

            val storedAnnotation = harness.dao.annotations[annotationKey]
            assertTrue("the oversized annotation must be persisted", storedAnnotation != null)
            val annotation = storedAnnotation!!
            assertEquals(parentAttachmentKey, annotation.parentAttachmentKey)
            assertEquals("highlight", annotation.type)
            assertEquals("X".repeat(196_608), annotation.text)
            assertEquals("review comment", annotation.comment)
            assertEquals("#ffd400", annotation.color)
            assertEquals("1", annotation.pageLabel)
            assertEquals("00001|000000|00000", annotation.sortIndex)
            assertEquals("rev1", annotation.dateModified)
            assertEquals(1L, annotation.version)

            harness.dao.markItemRead(itemKey, true, 1234L)
            phase = 2

            val secondResult = withTimeout(15_000L) { repo.syncLibraryWithResult(false) }
            assertTrue(
                "second sync must succeed: ${secondResult.exceptionOrNull()}",
                secondResult.isSuccess
            )
            assertEquals(2L, harness.dao.getSyncState()?.libraryVersion)

            val updated = harness.dao.items[itemKey]!!
            assertEquals("Updated title", updated.title)
            assertEquals("Short abstract", updated.abstractNote)
            assertEquals(2L, updated.version)
            assertTrue("local read state must survive the merge", updated.isRead)
            assertEquals(1234L, updated.lastReadAt)
            assertFalse(updated.deleted)
            assertFalse(updated.isTrashed)
            assertEquals(2, itemBatchRequests.get())
        } finally {
            harness.close()
            SafeCrashRecorder.clearRecentNonFatalsForTest()
        }
    }

    private fun longNameCreators(count: Int): List<ZoteroCreatorDto> =
        (0 until count).map { index ->
            val suffix = index.toString().padStart(3, '0')
            ZoteroCreatorDto(
                firstName = "F".repeat(180) + suffix,
                lastName = "L".repeat(180) + suffix
            )
        }

    private fun firstBatchBody(
        itemKey: String,
        annotationKey: String,
        parentAttachmentKey: String,
        creators: List<ZoteroCreatorDto>
    ): String {
        val creatorsJson = ZoteroJsonParser.json.encodeToString(
            ListSerializer(ZoteroCreatorDto.serializer()),
            creators
        )
        return buildString {
            append('[')
            append("{\"key\":\"")
            append(itemKey)
            append("\",\"version\":1,\"data\":{\"key\":\"")
            append(itemKey)
            append("\",\"version\":1,\"itemType\":\"journalArticle\",")
            append("\"title\":\"Legacy giant record\",\"creators\":")
            append(creatorsJson)
            append(",\"abstractNote\":\"")
            append("A".repeat(2_500_000))
            append("\",\"extra\":\"")
            append("x".repeat(200_000))
            append("\\nDOI: 10.1000/")
            append("d".repeat(2_500_000))
            append("\\nCitation Key: ")
            append("k".repeat(200_000))
            append("\",\"dateModified\":\"rev1\"}},")
            append("{\"key\":\"")
            append(annotationKey)
            append("\",\"version\":1,\"data\":{\"key\":\"")
            append(annotationKey)
            append("\",\"version\":1,\"itemType\":\"annotation\",\"parentItem\":\"")
            append(parentAttachmentKey)
            append("\",\"annotationType\":\"highlight\",\"annotationText\":\"")
            append("X".repeat(2_500_000))
            append("\",\"annotationComment\":\"review comment\",")
            append("\"annotationColor\":\"#ffd400\",\"annotationPageLabel\":\"1\",")
            append("\"annotationSortIndex\":\"00001|000000|00000\",")
            append("\"dateModified\":\"rev1\"}}")
            append(']')
        }
    }

    private fun secondBatchBody(itemKey: String): String =
        "[{\"key\":\"$itemKey\",\"version\":2,\"data\":{\"key\":\"$itemKey\",\"version\":2," +
            "\"itemType\":\"journalArticle\",\"title\":\"Updated title\"," +
            "\"abstractNote\":\"Short abstract\",\"extra\":\"\",\"dateModified\":\"rev2\"}}]"
}
