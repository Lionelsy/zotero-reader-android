package io.github.lionelsy.zoteroreader.data.zotero

import io.github.lionelsy.zoteroreader.data.db.SyncStateEntity
import io.github.lionelsy.zoteroreader.util.SafeCrashRecorder
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import okhttp3.mockwebserver.Dispatcher
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.RecordedRequest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicBoolean

/**
 * H1-01 red-existing tests: a detail response that does not cover every requested key must not
 * let the library watermark advance past the lowest uncovered version.
 *
 * Baseline-compilable on purpose: only symbols that exist at the baseline commit are used.
 */
class ZoteroSyncMissingItemTest {

    @Test
    fun healthMissingItemProbe() {
        val h = SyncTestHarness()
        h.setUpCredentials()
        try {
            runBlocking {
                val repo = h.newRepository()
                h.server.enqueue(jsonResponse(12, "[]"))
                h.server.enqueue(emptyDeletedResponse(12))
                h.server.enqueue(jsonResponse(12, versionsBody(mapOf("A" to 11L, "B" to 12L))))
                h.server.enqueue(jsonResponse(12, batchBody(listOf("A" to 11))))

                val result = withTimeout(5_000L) { repo.syncLibraryWithResult(forceFullSync = false) }
                assertTrue("expected first-run success: ${result.exceptionOrNull()}", result.isSuccess)
                val outcome = result.getOrThrow()
                assertEquals(1, outcome.papersChanged)
                assertEquals(2, outcome.processedCount)
                assertEquals(11L, outcome.toVersion)
                assertEquals(11L, h.dao.getSyncState()?.libraryVersion)
                assertEquals(setOf("A"), h.dao.items.keys)
                assertFalse(h.dao.items.containsKey("B"))
                assertEquals(4, h.server.requestCount)

                val collectionsRequest = h.server.takeRequest()
                val deletedRequest = h.server.takeRequest()
                val versionsRequest = h.server.takeRequest()
                val detailRequest = h.server.takeRequest()
                assertEquals("/users/123456/collections", collectionsRequest.requestUrl?.encodedPath)
                assertEquals("/users/123456/deleted", deletedRequest.requestUrl?.encodedPath)
                assertEquals("/users/123456/items", versionsRequest.requestUrl?.encodedPath)
                assertEquals("versions", versionsRequest.requestUrl?.queryParameter("format"))
                assertEquals("/users/123456/items", detailRequest.requestUrl?.encodedPath)
                assertNull(detailRequest.requestUrl?.queryParameter("format"))
                assertEquals("A,B", detailRequest.requestUrl?.queryParameter("itemKey"))

                h.server.enqueue(jsonResponse(12, "[]"))
                h.server.enqueue(emptyDeletedResponse(12))
                h.server.enqueue(jsonResponse(12, versionsBody(mapOf("B" to 12L))))
                h.server.enqueue(jsonResponse(12, batchBody(listOf("B" to 12))))

                val result2 = withTimeout(5_000L) { repo.syncLibraryWithResult(forceFullSync = false) }
                assertTrue("expected second-run success: ${result2.exceptionOrNull()}", result2.isSuccess)
                val outcome2 = result2.getOrThrow()
                assertEquals(12L, outcome2.toVersion)
                assertEquals(12L, h.dao.getSyncState()?.libraryVersion)
                assertEquals(setOf("A", "B"), h.dao.items.keys)
                assertEquals(8, h.server.requestCount)
                assertEquals(11L, h.dao.items.getValue("A").version)
                assertEquals(12L, h.dao.items.getValue("B").version)
            }
        } finally {
            h.close()
            SafeCrashRecorder.clearRecentNonFatalsForTest()
        }
    }

    @Test
    fun missingItemHoldsWatermarkBelowLowestUncoveredVersion() {
        val h = SyncTestHarness()
        h.setUpCredentials()
        try {
            runBlocking {
                val repo = h.newRepository()
                h.server.enqueue(jsonResponse(13, "[]"))
                h.server.enqueue(emptyDeletedResponse(13))
                h.server.enqueue(jsonResponse(13, versionsBody(mapOf("A" to 11L, "B" to 12L, "C" to 13L))))
                h.server.enqueue(jsonResponse(13, batchBody(listOf("A" to 11, "C" to 13))))

                val result = withTimeout(5_000L) { repo.syncLibraryWithResult(forceFullSync = false) }
                assertTrue("expected success: ${result.exceptionOrNull()}", result.isSuccess)
                val outcome = result.getOrThrow()
                assertEquals(11L, outcome.toVersion)
                assertEquals(11L, h.dao.getSyncState()?.libraryVersion)
                assertEquals(setOf("A", "C"), h.dao.items.keys)
                assertEquals(2, outcome.papersChanged)
                assertEquals(3, outcome.processedCount)
                assertFalse(h.dao.items.containsKey("B"))
                assertEquals(4, h.server.requestCount)
            }
        } finally {
            h.close()
            SafeCrashRecorder.clearRecentNonFatalsForTest()
        }
    }

    @Test
    fun missingKeyAtSameVersionAsCoveredKeyCapsAtVersionMinusOne() {
        val h = SyncTestHarness()
        h.setUpCredentials()
        try {
            runBlocking {
                val repo = h.newRepository()
                h.server.enqueue(jsonResponse(12, "[]"))
                h.server.enqueue(emptyDeletedResponse(12))
                h.server.enqueue(jsonResponse(12, versionsBody(mapOf("A" to 12L, "B" to 12L))))
                h.server.enqueue(jsonResponse(12, batchBody(listOf("A" to 12))))

                val result = withTimeout(5_000L) { repo.syncLibraryWithResult(forceFullSync = false) }
                assertTrue("expected success: ${result.exceptionOrNull()}", result.isSuccess)
                val outcome = result.getOrThrow()
                assertEquals(11L, outcome.toVersion)
                assertEquals(11L, h.dao.getSyncState()?.libraryVersion)
                assertEquals(setOf("A"), h.dao.items.keys)
                assertFalse(h.dao.items.containsKey("B"))
                assertEquals(4, h.server.requestCount)
            }
        } finally {
            h.close()
            SafeCrashRecorder.clearRecentNonFatalsForTest()
        }
    }

    @Test
    fun empty200ResponseBodyIsTreatedAsUncovered() {
        val h = SyncTestHarness()
        h.setUpCredentials()
        try {
            runBlocking {
                val repo = h.newRepository()
                h.server.enqueue(jsonResponse(12, "[]"))
                h.server.enqueue(emptyDeletedResponse(12))
                h.server.enqueue(jsonResponse(12, versionsBody(mapOf("A" to 12L))))
                h.server.enqueue(jsonResponse(12, ""))

                val result = withTimeout(5_000L) { repo.syncLibraryWithResult(forceFullSync = false) }
                assertTrue("expected success: ${result.exceptionOrNull()}", result.isSuccess)
                val outcome = result.getOrThrow()
                assertEquals(11L, outcome.toVersion)
                assertEquals(11L, h.dao.getSyncState()?.libraryVersion)
                assertTrue(h.dao.items.isEmpty())
                assertEquals(4, h.server.requestCount)
            }
        } finally {
            h.close()
            SafeCrashRecorder.clearRecentNonFatalsForTest()
        }
    }

    @Test
    fun staleDetailResponseDoesNotOverwriteNewerLocalItem() {
        val h = SyncTestHarness()
        h.setUpCredentials()
        try {
            runBlocking {
                val repo = h.newRepository()
                h.server.enqueue(jsonResponse(12, "[]"))
                h.server.enqueue(emptyDeletedResponse(12))
                h.server.enqueue(jsonResponse(12, versionsBody(mapOf("A" to 12L))))
                h.server.enqueue(jsonResponse(12, batchBody(listOf("A" to 12))))

                val first = withTimeout(5_000L) { repo.syncLibraryWithResult(forceFullSync = false) }
                assertTrue("expected first-run success: ${first.exceptionOrNull()}", first.isSuccess)
                assertEquals(12L, h.dao.items.getValue("A").version)
                assertEquals("Paper A", h.dao.items.getValue("A").title)

                h.dao.upsertSyncState(
                    SyncStateEntity(
                        id = SyncStateEntity.SINGLETON_ID,
                        libraryVersion = 11L,
                        lastCollectionVersion = 11L,
                        lastSyncTimestamp = 1_741_000_000_000L
                    )
                )
                h.server.enqueue(jsonResponse(12, "[]"))
                h.server.enqueue(emptyDeletedResponse(12))
                h.server.enqueue(jsonResponse(12, versionsBody(mapOf("A" to 12L))))
                h.server.enqueue(
                    jsonResponse(
                        12,
                        """{"key":"A","version":11,"data":{"key":"A","version":11,"itemType":"journalArticle","title":"old"}}"""
                    )
                )

                val second = withTimeout(5_000L) { repo.syncLibraryWithResult(forceFullSync = false) }
                assertTrue("expected second-run success: ${second.exceptionOrNull()}", second.isSuccess)
                val outcome2 = second.getOrThrow()
                assertEquals(0, outcome2.papersChanged)
                assertEquals(12L, h.dao.items.getValue("A").version)
                assertEquals("Paper A", h.dao.items.getValue("A").title)
                assertEquals(11L, outcome2.toVersion)
                assertEquals(11L, h.dao.getSyncState()?.libraryVersion)
                assertEquals(8, h.server.requestCount)
            }
        } finally {
            h.close()
            SafeCrashRecorder.clearRecentNonFatalsForTest()
        }
    }

    @Test
    fun staleDeletedDetailDoesNotTrashNewerLocalItem() {
        val h = SyncTestHarness()
        h.setUpCredentials()
        try {
            runBlocking {
                val repo = h.newRepository()
                h.server.enqueue(jsonResponse(12, "[]"))
                h.server.enqueue(emptyDeletedResponse(12))
                h.server.enqueue(jsonResponse(12, versionsBody(mapOf("A" to 12L))))
                h.server.enqueue(jsonResponse(12, batchBody(listOf("A" to 12))))

                val first = withTimeout(5_000L) { repo.syncLibraryWithResult(forceFullSync = false) }
                assertTrue("expected first-run success: ${first.exceptionOrNull()}", first.isSuccess)
                assertEquals(12L, h.dao.items.getValue("A").version)
                assertEquals("Paper A", h.dao.items.getValue("A").title)

                h.dao.upsertSyncState(
                    SyncStateEntity(
                        id = SyncStateEntity.SINGLETON_ID,
                        libraryVersion = 11L,
                        lastCollectionVersion = 11L,
                        lastSyncTimestamp = 1_741_000_000_000L
                    )
                )
                h.server.enqueue(jsonResponse(12, "[]"))
                h.server.enqueue(emptyDeletedResponse(12))
                h.server.enqueue(jsonResponse(12, versionsBody(mapOf("A" to 12L))))
                h.server.enqueue(
                    jsonResponse(
                        12,
                        """{"key":"A","version":11,"data":{"key":"A","version":11,"itemType":"journalArticle","title":"old","deleted":true}}"""
                    )
                )

                val second = withTimeout(5_000L) { repo.syncLibraryWithResult(forceFullSync = false) }
                assertTrue("expected second-run success: ${second.exceptionOrNull()}", second.isSuccess)
                val outcome2 = second.getOrThrow()
                assertEquals(0, outcome2.papersChanged)
                val item = h.dao.items.getValue("A")
                assertEquals(12L, item.version)
                assertEquals("Paper A", item.title)
                assertFalse(item.isTrashed)
                assertFalse(item.deleted)
                assertEquals(11L, outcome2.toVersion)
                assertEquals(11L, h.dao.getSyncState()?.libraryVersion)
                assertEquals(8, h.server.requestCount)
            }
        } finally {
            h.close()
            SafeCrashRecorder.clearRecentNonFatalsForTest()
        }
    }

    @Test
    fun emptyJsonArrayResponseIsUncoveredAndHoldsWatermark() {
        val h = SyncTestHarness()
        h.setUpCredentials()
        try {
            runBlocking {
                val repo = h.newRepository()
                h.server.enqueue(jsonResponse(12, "[]"))
                h.server.enqueue(emptyDeletedResponse(12))
                h.server.enqueue(jsonResponse(12, versionsBody(mapOf("A" to 12L))))
                h.server.enqueue(jsonResponse(12, "[]"))

                val result = withTimeout(5_000L) { repo.syncLibraryWithResult(forceFullSync = false) }
                assertTrue("expected success: ${result.exceptionOrNull()}", result.isSuccess)
                val outcome = result.getOrThrow()
                assertEquals(11L, outcome.toVersion)
                assertEquals(11L, h.dao.getSyncState()?.libraryVersion)
                assertTrue(h.dao.items.isEmpty())
                assertEquals(4, h.server.requestCount)
            }
        } finally {
            h.close()
            SafeCrashRecorder.clearRecentNonFatalsForTest()
        }
    }

    @Test
    fun persistentMissingKeepsWatermarkAtCapUntilHealed() {
        val h = SyncTestHarness()
        h.setUpCredentials()
        try {
            runBlocking {
                val repo = h.newRepository()

                h.server.enqueue(jsonResponse(12, "[]"))
                h.server.enqueue(emptyDeletedResponse(12))
                h.server.enqueue(jsonResponse(12, versionsBody(mapOf("A" to 11L, "B" to 12L))))
                h.server.enqueue(jsonResponse(12, batchBody(listOf("A" to 11))))

                val first = withTimeout(5_000L) { repo.syncLibraryWithResult(forceFullSync = false) }
                assertTrue("expected first-run success: ${first.exceptionOrNull()}", first.isSuccess)
                val outcome1 = first.getOrThrow()
                assertEquals(11L, outcome1.toVersion)
                assertEquals(11L, h.dao.getSyncState()?.libraryVersion)
                assertEquals(setOf("A"), h.dao.items.keys)
                assertEquals(4, h.server.requestCount)

                h.server.enqueue(jsonResponse(12, "[]"))
                h.server.enqueue(emptyDeletedResponse(12))
                h.server.enqueue(jsonResponse(12, versionsBody(mapOf("B" to 12L))))
                h.server.enqueue(jsonResponse(12, "[]"))

                val second = withTimeout(5_000L) { repo.syncLibraryWithResult(forceFullSync = false) }
                assertTrue("expected second-run success: ${second.exceptionOrNull()}", second.isSuccess)
                val outcome2 = second.getOrThrow()
                assertEquals(11L, outcome2.toVersion)
                assertEquals(11L, h.dao.getSyncState()?.libraryVersion)
                assertEquals(setOf("A"), h.dao.items.keys)
                assertEquals(8, h.server.requestCount)

                h.server.enqueue(jsonResponse(12, "[]"))
                h.server.enqueue(emptyDeletedResponse(12))
                h.server.enqueue(jsonResponse(12, versionsBody(mapOf("B" to 12L))))
                h.server.enqueue(jsonResponse(12, batchBody(listOf("B" to 12))))

                val third = withTimeout(5_000L) { repo.syncLibraryWithResult(forceFullSync = false) }
                assertTrue("expected third-run success: ${third.exceptionOrNull()}", third.isSuccess)
                val outcome3 = third.getOrThrow()
                assertEquals(12L, outcome3.toVersion)
                assertEquals(12L, h.dao.getSyncState()?.libraryVersion)
                assertEquals(setOf("A", "B"), h.dao.items.keys)
                assertEquals(12, h.server.requestCount)
            }
        } finally {
            h.close()
            SafeCrashRecorder.clearRecentNonFatalsForTest()
        }
    }

    @Test
    fun tiedVersionSiblingReListedAndRecounted() {
        val h = SyncTestHarness()
        h.setUpCredentials()
        try {
            runBlocking {
                val repo = h.newRepository()

                h.server.enqueue(jsonResponse(12, "[]"))
                h.server.enqueue(emptyDeletedResponse(12))
                h.server.enqueue(jsonResponse(12, versionsBody(mapOf("A" to 12L, "B" to 12L))))
                h.server.enqueue(jsonResponse(12, batchBody(listOf("B" to 12))))

                val first = withTimeout(5_000L) { repo.syncLibraryWithResult(forceFullSync = false) }
                assertTrue("expected first-run success: ${first.exceptionOrNull()}", first.isSuccess)
                val outcome = first.getOrThrow()
                assertEquals(11L, outcome.toVersion)
                assertEquals(11L, h.dao.getSyncState()?.libraryVersion)
                assertEquals(setOf("B"), h.dao.items.keys)
                assertEquals(1, outcome.papersChanged)
                assertEquals(2, outcome.processedCount)
                assertEquals(2, outcome.changedTotal)
                assertEquals(0, outcome.replayedDuplicateCount)

                h.server.enqueue(jsonResponse(12, "[]"))
                h.server.enqueue(emptyDeletedResponse(12))
                h.server.enqueue(jsonResponse(12, versionsBody(mapOf("A" to 12L, "B" to 12L))))
                h.server.enqueue(jsonResponse(12, batchBody(listOf("A" to 12, "B" to 12))))

                val second = withTimeout(5_000L) { repo.syncLibraryWithResult(forceFullSync = false) }
                assertTrue("expected second-run success: ${second.exceptionOrNull()}", second.isSuccess)
                val outcome2 = second.getOrThrow()
                assertEquals(12L, outcome2.toVersion)
                assertEquals(12L, h.dao.getSyncState()?.libraryVersion)
                assertEquals(setOf("A", "B"), h.dao.items.keys)
                assertEquals(2, outcome2.papersChanged)
                assertEquals(2, outcome2.processedCount)
                assertEquals(2, outcome2.changedTotal)
                assertEquals(0, outcome2.replayedDuplicateCount)
                assertEquals(2, h.dao.itemWriteCounts["B"])
                assertEquals(1, h.dao.itemWriteCounts["A"])
                assertEquals(8, h.server.requestCount)
            }
        } finally {
            h.close()
            SafeCrashRecorder.clearRecentNonFatalsForTest()
        }
    }

    @Test
    fun higherVersionCoveredKeyRelistedAboveGapAndRecounted() {
        val h = SyncTestHarness()
        h.setUpCredentials()
        try {
            runBlocking {
                val repo = h.newRepository()

                h.server.enqueue(jsonResponse(20, "[]"))
                h.server.enqueue(emptyDeletedResponse(20))
                h.server.enqueue(jsonResponse(20, versionsBody(mapOf("A" to 11L, "B" to 20L))))
                h.server.enqueue(jsonResponse(20, batchBody(listOf("B" to 20))))

                val first = withTimeout(5_000L) { repo.syncLibraryWithResult(forceFullSync = false) }
                assertTrue("expected first-run success: ${first.exceptionOrNull()}", first.isSuccess)
                val outcome = first.getOrThrow()
                assertEquals(10L, outcome.toVersion)
                assertEquals(10L, h.dao.getSyncState()?.libraryVersion)
                assertEquals(setOf("B"), h.dao.items.keys)
                assertEquals(1, outcome.papersChanged)
                assertEquals(2, outcome.processedCount)

                h.server.enqueue(jsonResponse(20, "[]"))
                h.server.enqueue(emptyDeletedResponse(20))
                h.server.enqueue(jsonResponse(20, versionsBody(mapOf("A" to 11L, "B" to 20L))))
                h.server.enqueue(jsonResponse(20, batchBody(listOf("A" to 11, "B" to 20))))

                val second = withTimeout(5_000L) { repo.syncLibraryWithResult(forceFullSync = false) }
                assertTrue("expected second-run success: ${second.exceptionOrNull()}", second.isSuccess)
                val outcome2 = second.getOrThrow()
                assertEquals(20L, outcome2.toVersion)
                assertEquals(20L, h.dao.getSyncState()?.libraryVersion)
                assertEquals(setOf("A", "B"), h.dao.items.keys)
                assertEquals(2, outcome2.papersChanged)
                assertEquals(2, outcome2.processedCount)
                assertEquals(2, outcome2.changedTotal)
                assertEquals(0, outcome2.replayedDuplicateCount)
                assertEquals(2, h.dao.itemWriteCounts["B"])
                assertEquals(8, h.server.requestCount)
            }
        } finally {
            h.close()
            SafeCrashRecorder.clearRecentNonFatalsForTest()
        }
    }

    @Test
    fun topFirstPrefetchKeysRelistedAndRecountedAfterGap() {
        val h = SyncTestHarness()
        h.setUpCredentials()
        try {
            runBlocking {
                val keys = (0 until 500).map { "K" + it.toString().padStart(3, '0') }
                val versionOf = keys.withIndex().associate { (index, key) -> key to (index + 5).toLong() }
                val healed = AtomicBoolean(false)
                val requests = CopyOnWriteArrayList<RecordedRequest>()
                h.server.dispatcher = object : Dispatcher() {
                    override fun dispatch(request: RecordedRequest): MockResponse {
                        requests.add(request)
                        val url = request.requestUrl
                        val path = url?.encodedPath.orEmpty()
                        return when {
                            path.endsWith("/collections") -> jsonResponse(600, "[]")
                            path.endsWith("/deleted") -> emptyDeletedResponse(600)
                            path.endsWith("/items/top") -> MockResponse()
                                .setResponseCode(200)
                                .addHeader("Last-Modified-Version", "600")
                                .addHeader("Total-Results", "100")
                                .setBody(
                                    batchBody(
                                        (400..499).map { index ->
                                            keys[index] to versionOf.getValue(keys[index]).toInt()
                                        }
                                    )
                                )
                            path.endsWith("/items") && url?.queryParameter("format") == "versions" ->
                                jsonResponse(600, versionsBody(versionOf))
                            path.endsWith("/items") -> {
                                val requested = url?.queryParameter("itemKey").orEmpty()
                                    .split(",")
                                    .filter { it.isNotBlank() }
                                jsonResponse(
                                    600,
                                    batchBody(
                                        requested
                                            .filter { healed.get() || it != "K000" }
                                            .map { it to versionOf.getValue(it).toInt() }
                                    )
                                )
                            }
                            else -> MockResponse().setResponseCode(400).setBody("unexpected request")
                        }
                    }
                }
                val repo = h.newRepository(topFirstEnabled = true)

                val first = withTimeout(5_000L) { repo.syncLibraryWithResult(forceFullSync = false) }
                assertTrue("expected first-run success: ${first.exceptionOrNull()}", first.isSuccess)
                val outcome = first.getOrThrow()
                assertEquals(499, outcome.papersChanged)
                assertEquals(500, outcome.processedCount)
                assertEquals(500, outcome.changedTotal)
                assertEquals(0, outcome.replayedDuplicateCount)
                assertEquals(4L, outcome.toVersion)
                assertEquals(4L, h.dao.getSyncState()?.libraryVersion)
                assertEquals(499, h.dao.items.size)
                assertFalse(h.dao.items.containsKey("K000"))
                assertTrue(h.dao.items.containsKey("K400"))
                assertEquals(1, h.dao.itemWriteCounts["K400"])
                assertEquals(9, h.dao.persistedItemKeyBatches.size)
                assertEquals(
                    (400..499).map { "K" + it.toString().padStart(3, '0') },
                    h.dao.persistedItemKeyBatches.first()
                )
                assertEquals(12, requests.size)
                assertEquals(12, h.server.requestCount)
                assertEquals(1, requests.count { it.requestUrl?.encodedPath?.endsWith("/collections") == true })
                assertEquals(1, requests.count { it.requestUrl?.encodedPath?.endsWith("/deleted") == true })
                assertEquals(
                    1,
                    requests.count {
                        it.requestUrl?.encodedPath?.endsWith("/items") == true &&
                            it.requestUrl?.queryParameter("format") == "versions"
                    }
                )
                assertEquals(1, requests.count { it.requestUrl?.encodedPath?.endsWith("/items/top") == true })
                assertEquals(
                    8,
                    requests.count {
                        it.requestUrl?.encodedPath?.endsWith("/items") == true &&
                            it.requestUrl?.queryParameter("format") == null
                    }
                )

                healed.set(true)
                val second = withTimeout(5_000L) { repo.syncLibraryWithResult(forceFullSync = false) }
                assertTrue("expected second-run success: ${second.exceptionOrNull()}", second.isSuccess)
                val outcome2 = second.getOrThrow()
                val round2Requests = requests.drop(12)
                assertEquals(13, round2Requests.size)
                assertEquals(0, round2Requests.count { it.requestUrl?.encodedPath?.endsWith("/items/top") == true })
                assertEquals(
                    10,
                    round2Requests.count {
                        it.requestUrl?.encodedPath?.endsWith("/items") == true &&
                            it.requestUrl?.queryParameter("format") == null
                    }
                )
                assertEquals(500, outcome2.papersChanged)
                assertEquals(500, outcome2.processedCount)
                assertEquals(500, outcome2.changedTotal)
                assertEquals(0, outcome2.replayedDuplicateCount)
                assertEquals(600L, outcome2.toVersion)
                assertEquals(600L, h.dao.getSyncState()?.libraryVersion)
                assertEquals(500, h.dao.items.size)
                assertEquals(2, h.dao.itemWriteCounts["K400"])
                assertEquals(1, h.dao.itemWriteCounts["K000"])
                assertEquals(25, h.server.requestCount)
            }
        } finally {
            h.close()
            SafeCrashRecorder.clearRecentNonFatalsForTest()
        }
    }

    @Test
    fun parseFailureCoexistsWithUncoveredMissingAndKeepsCombinedCap() {
        val h = SyncTestHarness()
        h.setUpCredentials()
        try {
            runBlocking {
                val repo = h.newRepository()
                h.server.enqueue(jsonResponse(15, "[]"))
                h.server.enqueue(emptyDeletedResponse(15))
                h.server.enqueue(jsonResponse(15, versionsBody(mapOf("A" to 9L, "C" to 10L, "B" to 13L))))
                h.server.enqueue(
                    jsonResponse(
                        15,
                        "[" + minimalItemJson("A", 9) + ",{\"key\":\"B\",\"version\":13}]"
                    )
                )
                SafeCrashRecorder.clearRecentNonFatalsForTest()

                val result = withTimeout(5_000L) { repo.syncLibraryWithResult(forceFullSync = false) }
                assertTrue("expected success: ${result.exceptionOrNull()}", result.isSuccess)
                val outcome = result.getOrThrow()
                assertEquals(1, outcome.papersChanged)
                assertEquals(1, outcome.pendingParseCount)
                assertEquals(0, outcome.skippedParseCount)
                assertEquals(9L, outcome.toVersion)
                assertEquals(9L, h.dao.getSyncState()?.libraryVersion)
                assertEquals(setOf("A"), h.dao.items.keys)
                assertEquals(mapOf("B" to 1), h.prefs.parseFailureCounts)
                assertEquals(4, h.server.requestCount)
                assertTrue(SafeCrashRecorder.getRecentNonFatals().none { it.contains("zotero_item_skipped_") })
            }
        } finally {
            h.close()
            SafeCrashRecorder.clearRecentNonFatalsForTest()
        }
    }

    @Test
    fun fiftyOneKeysUseTwoDetailChunksAndMissingSecondChunkHoldsWatermark() {
        val h = SyncTestHarness()
        h.setUpCredentials()
        try {
            runBlocking {
                val keys = (0 until 51).map { "K" + it.toString().padStart(3, '0') }
                val versionOf = keys.withIndex().associate { (index, key) -> key to (index + 1).toLong() }
                val detailRequests = CopyOnWriteArrayList<List<String>>()
                h.server.dispatcher = object : Dispatcher() {
                    override fun dispatch(request: RecordedRequest): MockResponse {
                        val url = request.requestUrl
                        val path = url?.encodedPath.orEmpty()
                        return when {
                            path.endsWith("/collections") -> jsonResponse(51, "[]")
                            path.endsWith("/deleted") -> emptyDeletedResponse(51)
                            path.endsWith("/items") && url?.queryParameter("format") == "versions" ->
                                jsonResponse(51, versionsBody(versionOf))
                            path.endsWith("/items") -> {
                                val requested = url?.queryParameter("itemKey").orEmpty()
                                    .split(",")
                                    .filter { it.isNotBlank() }
                                detailRequests.add(requested)
                                when (requested) {
                                    keys.take(50) -> jsonResponse(
                                        51,
                                        batchBody(
                                            keys.take(50).map { key ->
                                                key to versionOf.getValue(key).toInt()
                                            }
                                        )
                                    )
                                    listOf("K050") -> jsonResponse(51, "[]")
                                    else -> MockResponse().setResponseCode(400).setBody("unexpected detail keys")
                                }
                            }
                            else -> MockResponse().setResponseCode(400).setBody("unexpected request")
                        }
                    }
                }
                val repo = h.newRepository()

                val result = withTimeout(5_000L) { repo.syncLibraryWithResult(forceFullSync = false) }
                assertTrue("expected success: ${result.exceptionOrNull()}", result.isSuccess)
                val outcome = result.getOrThrow()
                assertEquals(2, detailRequests.size)
                assertEquals(keys.take(50), detailRequests[0])
                assertEquals(listOf("K050"), detailRequests[1])
                assertEquals(50, h.dao.items.size)
                assertFalse(h.dao.items.containsKey("K050"))
                assertEquals(50, outcome.papersChanged)
                assertEquals(51, outcome.processedCount)
                assertEquals(51, outcome.changedTotal)
                assertEquals(50L, outcome.toVersion)
                assertEquals(50L, h.dao.getSyncState()?.libraryVersion)
                assertEquals(5, h.server.requestCount)
                assertEquals(1, h.dao.persistedItemKeyBatches.size)
            }
        } finally {
            h.close()
            SafeCrashRecorder.clearRecentNonFatalsForTest()
        }
    }
}
