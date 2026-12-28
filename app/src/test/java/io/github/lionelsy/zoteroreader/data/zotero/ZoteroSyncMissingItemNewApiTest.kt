package io.github.lionelsy.zoteroreader.data.zotero

import io.github.lionelsy.zoteroreader.R
import io.github.lionelsy.zoteroreader.data.db.SyncStateEntity
import io.github.lionelsy.zoteroreader.domain.SyncStage
import io.github.lionelsy.zoteroreader.util.SafeCrashRecorder
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import okhttp3.Interceptor
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import okhttp3.mockwebserver.Dispatcher
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.RecordedRequest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.concurrent.CopyOnWriteArrayList

/**
 * H1-01 detail-coverage integration tests (red-newapi).
 *
 * Asserts the new observable `pendingUncoveredCount` on `SyncOutcome` and `SyncProgress` and the
 * new completion copy; it does not compile against `061136c`.
 */
class ZoteroSyncMissingItemNewApiTest {

    @Test
    fun staleItemReportsPendingUncoveredAndHeldWatermark() {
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
                assertTrue("round 1 must succeed: ${first.exceptionOrNull()}", first.isSuccess)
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
                assertTrue("round 2 must succeed: ${second.exceptionOrNull()}", second.isSuccess)
                val outcome2 = second.getOrThrow()
                val progress = repo.syncProgress.value
                assertEquals(1, outcome2.pendingUncoveredCount)
                assertEquals(1, progress.pendingUncoveredCount)
                assertEquals(SyncStage.COMPLETED, progress.stage)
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
    fun staleDeletedReportsPendingUncoveredWithoutTrashing() {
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
                assertTrue("round 1 must succeed: ${first.exceptionOrNull()}", first.isSuccess)
                assertEquals(12L, h.dao.items.getValue("A").version)
                assertFalse(h.dao.items.getValue("A").isTrashed)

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
                assertTrue("round 2 must succeed: ${second.exceptionOrNull()}", second.isSuccess)
                val outcome2 = second.getOrThrow()
                assertEquals(1, outcome2.pendingUncoveredCount)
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
    fun deletedTombstoneMissingFromDetailIsCoveredNotUncovered() {
        val h = SyncTestHarness()
        h.setUpCredentials()
        try {
            runBlocking {
                val repo = h.newRepository()
                h.server.enqueue(jsonResponse(13, "[]"))
                h.server.enqueue(jsonResponse(13, """{"collections":[],"items":["B"]}"""))
                h.server.enqueue(jsonResponse(13, versionsBody(mapOf("A" to 12L, "B" to 13L))))
                h.server.enqueue(jsonResponse(13, batchBody(listOf("A" to 12))))

                val result = withTimeout(5_000L) { repo.syncLibraryWithResult(forceFullSync = false) }
                assertTrue("sync must succeed: ${result.exceptionOrNull()}", result.isSuccess)
                val outcome = result.getOrThrow()
                val progress = repo.syncProgress.value
                assertEquals(0, outcome.pendingUncoveredCount)
                assertEquals(0, progress.pendingUncoveredCount)
                assertEquals(13L, outcome.toVersion)
                assertEquals(13L, h.dao.getSyncState()?.libraryVersion)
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
    fun localPersistedVersionAtExpectedCoversMissingDetailWithoutExtraRequest() {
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
                assertTrue("round 1 must succeed: ${first.exceptionOrNull()}", first.isSuccess)
                assertEquals(12L, h.dao.items.getValue("A").version)
                assertEquals(4, h.server.requestCount)

                h.dao.upsertSyncState(
                    SyncStateEntity(
                        id = SyncStateEntity.SINGLETON_ID,
                        libraryVersion = 10L,
                        lastCollectionVersion = 10L,
                        lastSyncTimestamp = 1_741_000_000_000L,
                        totalItemsSynced = 1
                    )
                )
                h.server.enqueue(jsonResponse(12, "[]"))
                h.server.enqueue(emptyDeletedResponse(12))
                h.server.enqueue(jsonResponse(12, versionsBody(mapOf("A" to 12L))))
                h.server.enqueue(jsonResponse(12, "[]"))

                val second = withTimeout(5_000L) { repo.syncLibraryWithResult(forceFullSync = false) }
                assertTrue("round 2 must succeed: ${second.exceptionOrNull()}", second.isSuccess)
                val outcome2 = second.getOrThrow()
                assertEquals(10L, outcome2.fromVersion)
                assertEquals(0, outcome2.pendingUncoveredCount)
                assertEquals(12L, outcome2.toVersion)
                assertEquals(12L, h.dao.getSyncState()?.libraryVersion)
                assertEquals(12L, h.dao.items.getValue("A").version)
                assertEquals("Paper A", h.dao.items.getValue("A").title)
                assertEquals(1, h.dao.persistedItemKeyBatches.size)
                assertEquals(8, h.server.requestCount)
            }
        } finally {
            h.close()
            SafeCrashRecorder.clearRecentNonFatalsForTest()
        }
    }

    @Test
    fun legacy204NoContentIsCoveredAndKeepsOldWatermarkAdvance() {
        val h = SyncTestHarness()
        h.setUpCredentials()
        try {
            runBlocking {
                val repo = h.newRepository()
                h.server.enqueue(jsonResponse(12, "[]"))
                h.server.enqueue(emptyDeletedResponse(12))
                h.server.enqueue(jsonResponse(12, versionsBody(mapOf("A" to 12L))))
                h.server.enqueue(
                    MockResponse()
                        .setResponseCode(204)
                        .addHeader("Last-Modified-Version", "12")
                )

                val result = withTimeout(5_000L) { repo.syncLibraryWithResult(forceFullSync = false) }
                assertTrue("sync must succeed: ${result.exceptionOrNull()}", result.isSuccess)
                val outcome = result.getOrThrow()
                val progress = repo.syncProgress.value
                assertEquals(0, outcome.pendingUncoveredCount)
                assertEquals(0, progress.pendingUncoveredCount)
                assertEquals(12L, outcome.toVersion)
                assertEquals(12L, h.dao.getSyncState()?.libraryVersion)
                assertTrue(h.dao.items.isEmpty())
                assertEquals(4, h.server.requestCount)
            }
        } finally {
            h.close()
            SafeCrashRecorder.clearRecentNonFatalsForTest()
        }
    }

    @Test
    fun duplicateAndMixedRecordsRemainUncoveredAndAreNotPersisted() {
        val h = SyncTestHarness()
        h.setUpCredentials()
        try {
            runBlocking {
                val repo = h.newRepository()
                val detailBody = "[" +
                    minimalItemJson("A", 12) + "," +
                    """{"key":"A","version":11,"data":{"key":"A","version":11,"itemType":"journalArticle","title":"old"}}""" + "," +
                    minimalItemJson("B", 12) + "," +
                    """{"key":"B","version":12,"data":{"key":"B","version":12,"itemType":"note","parentItem":"P","note":"<p>x</p>"}}""" + "," +
                    minimalItemJson("C", 12) +
                    "]"
                h.server.enqueue(jsonResponse(12, "[]"))
                h.server.enqueue(emptyDeletedResponse(12))
                h.server.enqueue(jsonResponse(12, versionsBody(mapOf("A" to 12L, "B" to 12L, "C" to 12L))))
                h.server.enqueue(jsonResponse(12, detailBody))

                val result = withTimeout(5_000L) { repo.syncLibraryWithResult(forceFullSync = false) }
                assertTrue("sync must succeed: ${result.exceptionOrNull()}", result.isSuccess)
                val outcome = result.getOrThrow()
                assertEquals(2, outcome.pendingUncoveredCount)
                assertEquals(11L, outcome.toVersion)
                assertEquals(11L, h.dao.getSyncState()?.libraryVersion)
                assertEquals(setOf("C"), h.dao.items.keys)
                assertTrue(h.dao.notes.isEmpty())
                assertFalse(h.dao.items.containsKey("A"))
                assertFalse(h.dao.items.containsKey("B"))
                assertFalse(h.dao.notes.containsKey("A"))
                assertFalse(h.dao.notes.containsKey("B"))
                assertEquals(12L, h.dao.items.getValue("C").version)
                assertEquals(1, outcome.papersChanged)
                assertEquals(3, outcome.processedCount)
                assertEquals(4, h.server.requestCount)
            }
        } finally {
            h.close()
            SafeCrashRecorder.clearRecentNonFatalsForTest()
        }
    }

    @Test
    fun explicitDeletedDetailItemUsesIsTrashedNotDeletedAndCountsCovered() {
        val h = SyncTestHarness()
        h.setUpCredentials()
        try {
            runBlocking {
                val repo = h.newRepository()
                h.server.enqueue(jsonResponse(12, "[]"))
                h.server.enqueue(emptyDeletedResponse(12))
                h.server.enqueue(jsonResponse(12, versionsBody(mapOf("A" to 12L))))
                h.server.enqueue(
                    jsonResponse(
                        12,
                        """{"key":"A","version":12,"data":{"key":"A","version":12,"itemType":"journalArticle","title":"Deleted paper","deleted":true}}"""
                    )
                )

                val result = withTimeout(5_000L) { repo.syncLibraryWithResult(forceFullSync = false) }
                assertTrue("sync must succeed: ${result.exceptionOrNull()}", result.isSuccess)
                val outcome = result.getOrThrow()
                assertEquals(0, outcome.pendingUncoveredCount)
                assertEquals(12L, outcome.toVersion)
                assertEquals(12L, h.dao.getSyncState()?.libraryVersion)
                val item = h.dao.items.getValue("A")
                assertTrue(item.isTrashed)
                assertFalse(item.deleted)
                assertEquals(12L, item.version)
                assertEquals(4, h.server.requestCount)
            }
        } finally {
            h.close()
            SafeCrashRecorder.clearRecentNonFatalsForTest()
        }
    }

    @Test
    fun unidentifiedRecordNeverMasksRealMissingGapAcrossThreeRounds() {
        val h = SyncTestHarness()
        h.setUpCredentials()
        try {
            runBlocking {
                val detailKeys = ArrayList<String?>()
                var round = 0
                val versionMap = mapOf("A" to 12L, "B" to 13L, "C" to 14L)
                h.server.dispatcher = object : Dispatcher() {
                    override fun dispatch(request: RecordedRequest): MockResponse {
                        val url = request.requestUrl ?: return MockResponse().setResponseCode(400)
                        val path = url.encodedPath
                        return when {
                            path.endsWith("/collections") -> {
                                round += 1
                                jsonResponse(14, "[]")
                            }
                            path.endsWith("/deleted") -> emptyDeletedResponse(14)
                            path.endsWith("/items") && url.queryParameter("format") == "versions" -> {
                                val since = url.queryParameter("since")?.toLongOrNull() ?: 0L
                                jsonResponse(14, versionsBody(versionMap.filterValues { it > since }))
                            }
                            path.endsWith("/items") -> {
                                detailKeys.add(url.queryParameter("itemKey"))
                                val body = when (round) {
                                    1 -> "[" + minimalItemJson("A", 12) + ",{}]"
                                    2, 3 -> "[{}]"
                                    else -> batchBody(listOf("B" to 13, "C" to 14))
                                }
                                jsonResponse(14, body)
                            }
                            else -> MockResponse().setResponseCode(400).setBody("unexpected request: ${request.path}")
                        }
                    }
                }
                val repo = h.newRepository()

                val first = withTimeout(5_000L) { repo.syncLibraryWithResult(forceFullSync = false) }
                assertTrue("round 1 must succeed: ${first.exceptionOrNull()}", first.isSuccess)
                val outcome1 = first.getOrThrow()
                assertEquals(2, outcome1.pendingUncoveredCount)
                assertEquals(1, outcome1.pendingParseCount)
                assertEquals(12L, outcome1.toVersion)
                assertEquals(12L, h.dao.getSyncState()?.libraryVersion)
                assertEquals(setOf("A"), h.dao.items.keys)
                assertEquals("A,B,C", detailKeys.last())
                assertEquals(4, h.server.requestCount)

                val second = withTimeout(5_000L) { repo.syncLibraryWithResult(forceFullSync = false) }
                assertTrue("round 2 must succeed: ${second.exceptionOrNull()}", second.isSuccess)
                val outcome2 = second.getOrThrow()
                assertEquals(2, outcome2.pendingUncoveredCount)
                assertEquals(1, outcome2.pendingParseCount)
                assertEquals(12L, outcome2.toVersion)
                assertEquals(12L, h.dao.getSyncState()?.libraryVersion)
                assertEquals(setOf("A"), h.dao.items.keys)
                assertEquals("B,C", detailKeys.last())
                assertEquals(8, h.server.requestCount)

                val third = withTimeout(5_000L) { repo.syncLibraryWithResult(forceFullSync = false) }
                assertTrue("round 3 must succeed: ${third.exceptionOrNull()}", third.isSuccess)
                val outcome3 = third.getOrThrow()
                assertEquals(2, outcome3.pendingUncoveredCount)
                assertEquals(1, outcome3.pendingParseCount)
                assertEquals(12L, outcome3.toVersion)
                assertEquals(12L, h.dao.getSyncState()?.libraryVersion)
                assertEquals(setOf("A"), h.dao.items.keys)
                assertEquals("B,C", detailKeys.last())
                assertEquals(12, h.server.requestCount)

                val fourth = withTimeout(5_000L) { repo.syncLibraryWithResult(forceFullSync = false) }
                assertTrue("round 4 must succeed: ${fourth.exceptionOrNull()}", fourth.isSuccess)
                val outcome4 = fourth.getOrThrow()
                assertEquals(0, outcome4.pendingUncoveredCount)
                assertEquals(0, outcome4.pendingParseCount)
                assertEquals(14L, outcome4.toVersion)
                assertEquals(14L, h.dao.getSyncState()?.libraryVersion)
                assertEquals(setOf("A", "B", "C"), h.dao.items.keys)
                assertEquals(16, h.server.requestCount)
            }
        } finally {
            h.close()
            SafeCrashRecorder.clearRecentNonFatalsForTest()
        }
    }

    @Test
    fun unidentifiedCoveringAllUnresolvedKeepsSyntheticQuarantineWithoutUncoveredPending() {
        val h = SyncTestHarness()
        h.setUpCredentials()
        try {
            runBlocking {
                val repo = h.newRepository()
                h.server.enqueue(jsonResponse(13, "[]"))
                h.server.enqueue(emptyDeletedResponse(13))
                h.server.enqueue(jsonResponse(13, versionsBody(mapOf("A" to 12L, "B" to 13L))))
                h.server.enqueue(jsonResponse(13, "[" + minimalItemJson("A", 12) + ",{}]"))

                val result = withTimeout(5_000L) { repo.syncLibraryWithResult(forceFullSync = false) }
                assertTrue("sync must succeed: ${result.exceptionOrNull()}", result.isSuccess)
                val outcome = result.getOrThrow()
                assertEquals(0, outcome.pendingUncoveredCount)
                assertEquals(1, outcome.pendingParseCount)
                assertEquals(0, outcome.skippedParseCount)
                assertEquals(11L, outcome.toVersion)
                assertEquals(11L, h.dao.getSyncState()?.libraryVersion)
                assertEquals(setOf("A"), h.dao.items.keys)
                assertFalse(h.dao.items.containsKey("B"))
                assertEquals(mapOf("__unidentified_A_B" to 1), h.prefs.parseFailureCounts)
            }
        } finally {
            h.close()
            SafeCrashRecorder.clearRecentNonFatalsForTest()
        }
    }

    @Test
    fun duplicateFailedRecordWithUnidentifiedKeepsLowerMissingKeyUncoveredAcrossRounds() {
        val h = SyncTestHarness()
        h.setUpCredentials()
        try {
            runBlocking {
                val detailKeys = ArrayList<String?>()
                val detailBody = "[" + "{}" + "," + minimalItemJson("A", 12) + "," +
                    """{"key":"A","version":12}""" + "]"
                h.server.dispatcher = object : Dispatcher() {
                    override fun dispatch(request: RecordedRequest): MockResponse {
                        val url = request.requestUrl ?: return MockResponse().setResponseCode(400)
                        val path = url.encodedPath
                        return when {
                            path.endsWith("/collections") -> jsonResponse(12, "[]")
                            path.endsWith("/deleted") -> emptyDeletedResponse(12)
                            path.endsWith("/items") && url.queryParameter("format") == "versions" ->
                                jsonResponse(12, versionsBody(mapOf("B" to 10L, "A" to 12L)))
                            path.endsWith("/items") -> {
                                detailKeys.add(url.queryParameter("itemKey"))
                                jsonResponse(12, detailBody)
                            }
                            else -> MockResponse().setResponseCode(400).setBody("unexpected request: ${request.path}")
                        }
                    }
                }
                val repo = h.newRepository()

                val first = withTimeout(5_000L) { repo.syncLibraryWithResult(forceFullSync = false) }
                assertTrue("round 1 must succeed: ${first.exceptionOrNull()}", first.isSuccess)
                val outcome1 = first.getOrThrow()
                assertEquals(4, h.server.requestCount)
                assertEquals("B,A", detailKeys.last())
                assertEquals(2, outcome1.pendingUncoveredCount)
                assertEquals(2, outcome1.pendingParseCount)
                assertEquals(9L, outcome1.toVersion)
                assertEquals(9L, h.dao.getSyncState()?.libraryVersion)
                assertTrue(h.dao.items.isEmpty())

                val second = withTimeout(5_000L) { repo.syncLibraryWithResult(forceFullSync = false) }
                assertTrue("round 2 must succeed: ${second.exceptionOrNull()}", second.isSuccess)
                val outcome2 = second.getOrThrow()
                assertEquals(8, h.server.requestCount)
                assertEquals("B,A", detailKeys.last())
                assertEquals(2, outcome2.pendingUncoveredCount)
                assertEquals(2, outcome2.pendingParseCount)
                assertEquals(9L, outcome2.toVersion)
                assertEquals(9L, h.dao.getSyncState()?.libraryVersion)
                assertTrue(h.dao.items.isEmpty())

                val third = withTimeout(5_000L) { repo.syncLibraryWithResult(forceFullSync = false) }
                assertTrue("round 3 must succeed: ${third.exceptionOrNull()}", third.isSuccess)
                val outcome3 = third.getOrThrow()
                assertEquals(12, h.server.requestCount)
                assertEquals("B,A", detailKeys.last())
                assertEquals(2, outcome3.pendingUncoveredCount)
                assertEquals(0, outcome3.pendingParseCount)
                assertEquals(2, outcome3.skippedParseCount)
                assertEquals(9L, outcome3.toVersion)
                assertEquals(9L, h.dao.getSyncState()?.libraryVersion)
                assertTrue(h.dao.items.isEmpty())
            }
        } finally {
            h.close()
            SafeCrashRecorder.clearRecentNonFatalsForTest()
        }
    }

    @Test
    fun partialMissingFirstSyncReportsPendingUncoveredAndNonUpToDateCompletion() {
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
                assertTrue("sync must succeed: ${result.exceptionOrNull()}", result.isSuccess)
                val outcome = result.getOrThrow()
                val progress = repo.syncProgress.value
                assertEquals(1, outcome.pendingUncoveredCount)
                assertEquals(1, progress.pendingUncoveredCount)
                assertEquals(SyncStage.COMPLETED, progress.stage)
                val expectedMessage = h.strings.plural(R.plurals.data_zotero_sync_first_sync_completed, 1, 1) +
                    h.strings.format(
                        R.string.data_zotero_sync_breakdown_wrapper,
                        h.strings.format(R.string.data_zotero_sync_breakdown_papers, 1)
                    )
                assertEquals(expectedMessage, progress.message)
                assertNotEquals(h.strings[R.string.data_zotero_sync_library_up_to_date], progress.message)
                assertEquals(11L, outcome.toVersion)
                assertEquals(11L, h.dao.getSyncState()?.libraryVersion)
            }
        } finally {
            h.close()
            SafeCrashRecorder.clearRecentNonFatalsForTest()
        }
    }

    @Test
    fun allMissingIncrementalReportsZeroUpdatedAndNoUpToDateCompletion() {
        val h = SyncTestHarness()
        h.setUpCredentials()
        try {
            runBlocking {
                h.dao.upsertSyncState(
                    SyncStateEntity(
                        id = SyncStateEntity.SINGLETON_ID,
                        libraryVersion = 10L,
                        lastCollectionVersion = 10L,
                        lastSyncTimestamp = 1_741_000_000_000L
                    )
                )
                val repo = h.newRepository()
                h.server.enqueue(jsonResponse(12, "[]"))
                h.server.enqueue(emptyDeletedResponse(12))
                h.server.enqueue(jsonResponse(12, versionsBody(mapOf("A" to 11L, "B" to 12L))))
                h.server.enqueue(jsonResponse(12, "[]"))

                val result = withTimeout(5_000L) { repo.syncLibraryWithResult(forceFullSync = false) }
                assertTrue("sync must succeed: ${result.exceptionOrNull()}", result.isSuccess)
                val outcome = result.getOrThrow()
                val progress = repo.syncProgress.value
                assertEquals(2, outcome.pendingUncoveredCount)
                assertEquals(2, progress.pendingUncoveredCount)
                assertEquals(SyncStage.COMPLETED, progress.stage)
                assertEquals(
                    h.strings.plural(R.plurals.data_zotero_sync_completed_changes, 0, 0),
                    progress.message
                )
                assertNotEquals(h.strings[R.string.data_zotero_sync_library_up_to_date], progress.message)
                assertNotEquals(
                    h.strings.plural(R.plurals.data_zotero_sync_completed_with_pending, 0, 0),
                    progress.message
                )
                assertNotEquals(
                    h.strings.plural(R.plurals.data_zotero_sync_completed_with_pending, 2, 2),
                    progress.message
                )
                assertEquals(10L, outcome.toVersion)
                assertEquals(10L, h.dao.getSyncState()?.libraryVersion)
            }
        } finally {
            h.close()
            SafeCrashRecorder.clearRecentNonFatalsForTest()
        }
    }

    @Test
    fun allMissingFirstSyncReportsZeroChangesFirstSyncCompletion() {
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
                assertTrue("sync must succeed: ${result.exceptionOrNull()}", result.isSuccess)
                val outcome = result.getOrThrow()
                val progress = repo.syncProgress.value
                assertEquals(1, outcome.pendingUncoveredCount)
                assertEquals(1, progress.pendingUncoveredCount)
                assertEquals(
                    h.strings.plural(R.plurals.data_zotero_sync_first_sync_completed, 0, 0),
                    progress.message
                )
                assertNotEquals(h.strings[R.string.data_zotero_sync_library_up_to_date], progress.message)
                assertNotEquals(
                    h.strings.plural(R.plurals.data_zotero_sync_completed_with_pending, 0, 0),
                    progress.message
                )
                assertNotEquals(
                    h.strings.plural(R.plurals.data_zotero_sync_completed_with_pending, 1, 1),
                    progress.message
                )
                assertEquals(11L, outcome.toVersion)
                assertEquals(11L, h.dao.getSyncState()?.libraryVersion)
                assertEquals(0, outcome.papersChanged)
                assertEquals(1, outcome.processedCount)
            }
        } finally {
            h.close()
            SafeCrashRecorder.clearRecentNonFatalsForTest()
        }
    }

    @Test
    fun normalFullRunReportsZeroPendingUncoveredAndUnchangedCompletionCopy() {
        val h = SyncTestHarness()
        h.setUpCredentials()
        try {
            runBlocking {
                val repo = h.newRepository()
                h.server.enqueue(jsonResponse(12, "[]"))
                h.server.enqueue(emptyDeletedResponse(12))
                h.server.enqueue(jsonResponse(12, versionsBody(mapOf("A" to 12L))))
                h.server.enqueue(jsonResponse(12, batchBody(listOf("A" to 12))))

                val result = withTimeout(5_000L) { repo.syncLibraryWithResult(forceFullSync = false) }
                assertTrue("sync must succeed: ${result.exceptionOrNull()}", result.isSuccess)
                val outcome = result.getOrThrow()
                val progress = repo.syncProgress.value
                assertEquals(0, outcome.pendingUncoveredCount)
                assertEquals(0, progress.pendingUncoveredCount)
                val expectedMessage = h.strings.plural(R.plurals.data_zotero_sync_first_sync_completed, 1, 1) +
                    h.strings.format(
                        R.string.data_zotero_sync_breakdown_wrapper,
                        h.strings.format(R.string.data_zotero_sync_breakdown_papers, 1)
                    )
                assertEquals(expectedMessage, progress.message)
                assertEquals(12L, outcome.toVersion)
                assertEquals(12L, h.dao.getSyncState()?.libraryVersion)
            }
        } finally {
            h.close()
            SafeCrashRecorder.clearRecentNonFatalsForTest()
        }
    }

    @Test
    fun splitDeferredLeftAndMissingRightKeepsSyntheticCapBelowDeferredKey() {
        val h1 = SyncTestHarness()
        h1.setUpCredentials()
        val h2 = SyncTestHarness()
        h2.setUpCredentials()
        try {
            runBlocking {
                // Scenario 1: 4 keys, split into a deferred left half and a missing right half.
                var versionOf1 = mapOf("K0" to 10L, "K1" to 11L, "K2" to 12L, "K3" to 13L)
                h1.server.dispatcher = object : Dispatcher() {
                    override fun dispatch(request: RecordedRequest): MockResponse {
                        nonItemResponse(request, 13, versionOf1)?.let { return it }
                        val path = request.requestUrl?.encodedPath.orEmpty()
                        if (path.endsWith("/items")) {
                            val requestedKeys = itemBatchKeys(request)
                            val body = when (requestedKeys) {
                                listOf("K0", "K1") -> "[" + minimalItemJson("K0", 10) + ",{}]"
                                listOf("K2", "K3") -> "[]"
                                else -> batchBody(requestedKeys.map { it to versionOf1.getValue(it).toInt() })
                            }
                            return jsonResponse(13, body)
                        }
                        return MockResponse().setResponseCode(400).setBody("unexpected request: ${request.path}")
                    }
                }

                val log1 = RecordingRequestsInterceptor()
                val repo1 = h1.newRepository(client = clientWith(log1))
                installParser(repo1) { text ->
                    if (text.contains("\"key\":\"K0\"") && text.contains("\"key\":\"K3\"")) {
                        ResponseTooLargeException(1L, 2L, "items_batch")
                    } else {
                        null
                    }
                }
                val first1 = withTimeout(5_000L) { repo1.syncLibraryWithResult(forceFullSync = false) }
                resetParser(repo1)
                assertTrue("scenario 1 round 1 must succeed: ${first1.exceptionOrNull()}", first1.isSuccess)
                val outcome1 = first1.getOrThrow()
                assertEquals(9L, outcome1.toVersion)
                assertEquals(9L, h1.dao.getSyncState()?.libraryVersion)
                assertEquals(2, outcome1.pendingUncoveredCount)
                assertEquals(1, outcome1.pendingParseCount)
                assertEquals(0, outcome1.skippedParseCount)
                assertEquals(1, outcome1.papersChanged)
                assertEquals(4, outcome1.processedCount)
                assertEquals(setOf("K0"), h1.dao.items.keys)
                assertEquals(mapOf("__unidentified_K0_K3" to 1), h1.prefs.parseFailureCounts)
                assertEquals(10L, h1.prefs.parseFailureAppliedThroughVersion)
                assertEquals(
                    listOf(
                        listOf("K0", "K1", "K2", "K3"),
                        listOf("K0", "K1"),
                        listOf("K2", "K3")
                    ),
                    log1.itemKeyRequests
                )

                versionOf1 = mapOf("K1" to 11L, "K2" to 12L, "K3" to 13L)
                val log2 = RecordingRequestsInterceptor()
                val repo2 = h1.newRepository(client = clientWith(log2))
                val second1 = withTimeout(5_000L) { repo2.syncLibraryWithResult(forceFullSync = false) }
                assertTrue("scenario 1 round 2 must succeed: ${second1.exceptionOrNull()}", second1.isSuccess)
                val outcome2 = second1.getOrThrow()
                assertEquals(9L, outcome2.fromVersion)
                assertEquals(13L, outcome2.toVersion)
                assertEquals(13L, h1.dao.getSyncState()?.libraryVersion)
                assertEquals(0, outcome2.pendingUncoveredCount)
                assertEquals(0, outcome2.pendingParseCount)
                assertEquals(setOf("K0", "K1", "K2", "K3"), h1.dao.items.keys)
                assertEquals(11L, h1.dao.items.getValue("K1").version)
                assertEquals(emptyMap<String, Int>(), h1.prefs.parseFailureCounts)
                assertEquals(0L, h1.prefs.parseFailureAppliedThroughVersion)
                assertEquals(listOf(listOf("K1", "K2", "K3")), log2.itemKeyRequests)

                // Scenario 2: 2 keys, split into one deferred key and one missing key.
                val versionOf2 = mapOf("K0" to 10L, "K1" to 11L)
                h2.server.dispatcher = object : Dispatcher() {
                    override fun dispatch(request: RecordedRequest): MockResponse {
                        nonItemResponse(request, 11, versionOf2)?.let { return it }
                        val path = request.requestUrl?.encodedPath.orEmpty()
                        if (path.endsWith("/items")) {
                            val requestedKeys = itemBatchKeys(request)
                            val body = when (requestedKeys) {
                                listOf("K0") -> "[{}]"
                                listOf("K1") -> "[]"
                                else -> batchBody(requestedKeys.map { it to versionOf2.getValue(it).toInt() })
                            }
                            return jsonResponse(11, body)
                        }
                        return MockResponse().setResponseCode(400).setBody("unexpected request: ${request.path}")
                    }
                }

                val log3 = RecordingRequestsInterceptor()
                val repo3 = h2.newRepository(client = clientWith(log3))
                installParser(repo3) { text ->
                    if (text.contains("\"key\":\"K0\"") && text.contains("\"key\":\"K1\"")) {
                        ResponseTooLargeException(1L, 2L, "items_batch")
                    } else {
                        null
                    }
                }
                val first2 = withTimeout(5_000L) { repo3.syncLibraryWithResult(forceFullSync = false) }
                resetParser(repo3)
                assertTrue("scenario 2 round 1 must succeed: ${first2.exceptionOrNull()}", first2.isSuccess)
                val outcome3 = first2.getOrThrow()
                assertEquals(9L, outcome3.toVersion)
                assertEquals(9L, h2.dao.getSyncState()?.libraryVersion)
                assertEquals(1, outcome3.pendingUncoveredCount)
                assertEquals(1, outcome3.pendingParseCount)
                assertEquals(0, outcome3.skippedParseCount)
                assertEquals(0, outcome3.papersChanged)
                assertEquals(2, outcome3.processedCount)
                assertTrue(h2.dao.items.isEmpty())
                assertEquals(mapOf("__unidentified_K0_K1" to 1), h2.prefs.parseFailureCounts)
                assertEquals(0L, h2.prefs.parseFailureAppliedThroughVersion)
                assertEquals(
                    listOf(listOf("K0", "K1"), listOf("K0"), listOf("K1")),
                    log3.itemKeyRequests
                )

                val log4 = RecordingRequestsInterceptor()
                val repo4 = h2.newRepository(client = clientWith(log4))
                val second2 = withTimeout(5_000L) { repo4.syncLibraryWithResult(forceFullSync = false) }
                assertTrue("scenario 2 round 2 must succeed: ${second2.exceptionOrNull()}", second2.isSuccess)
                val outcome4 = second2.getOrThrow()
                assertEquals(9L, outcome4.fromVersion)
                assertEquals(11L, outcome4.toVersion)
                assertEquals(11L, h2.dao.getSyncState()?.libraryVersion)
                assertEquals(0, outcome4.pendingUncoveredCount)
                assertEquals(0, outcome4.pendingParseCount)
                assertEquals(setOf("K0", "K1"), h2.dao.items.keys)
                assertEquals(emptyMap<String, Int>(), h2.prefs.parseFailureCounts)
                assertEquals(0L, h2.prefs.parseFailureAppliedThroughVersion)
                assertEquals(listOf(listOf("K0", "K1")), log4.itemKeyRequests)
            }
        } finally {
            h1.close()
            h2.close()
            SafeCrashRecorder.clearRecentNonFatalsForTest()
        }
    }

    @Test
    fun floorCrossingForceFullSyncDefersKeyAboveFloorAndDoesNotAdvancePastIt() {
        val h = SyncTestHarness()
        h.setUpCredentials()
        try {
            runBlocking {
                h.dao.upsertSyncState(
                    SyncStateEntity(
                        id = SyncStateEntity.SINGLETON_ID,
                        libraryVersion = 10L,
                        lastCollectionVersion = 10L,
                        lastSyncTimestamp = 1_741_000_000_000L
                    )
                )
                val versionOf = mapOf("K0" to 9L, "K1" to 15L)
                h.server.dispatcher = object : Dispatcher() {
                    override fun dispatch(request: RecordedRequest): MockResponse {
                        nonItemResponse(request, 15, versionOf)?.let { return it }
                        val url = request.requestUrl
                        if (url?.encodedPath?.endsWith("/items") == true) {
                            val requested = itemBatchKeys(request)
                            return if (requested == listOf("K0", "K1")) {
                                jsonResponse(15, "[" + minimalItemJson("K0", 9) + ",{}]")
                            } else {
                                jsonResponse(
                                    15,
                                    batchBody(requested.map { it to versionOf.getValue(it).toInt() })
                                )
                            }
                        }
                        return MockResponse().setResponseCode(400).setBody("unexpected request")
                    }
                }
                val repo = h.newRepository()
                val result = withTimeout(5_000L) { repo.syncLibraryWithResult(forceFullSync = true) }
                assertTrue("floor-crossing deferred run must succeed: ${result.exceptionOrNull()}", result.isSuccess)
                val outcome = result.getOrThrow()
                assertEquals("watermark must stay below the deferred key", 14L, outcome.toVersion)
                assertEquals(14L, h.dao.getSyncState()?.libraryVersion)
                assertEquals(1, outcome.papersChanged)
                assertEquals(1, outcome.pendingParseCount)
                assertEquals(0, outcome.skippedParseCount)
                assertEquals(0, outcome.pendingUncoveredCount)
                assertEquals(setOf("K0"), h.dao.items.keys)
                assertEquals(mapOf("__unidentified_K0_K1" to 1), h.prefs.parseFailureCounts)

                val second = withTimeout(5_000L) { repo.syncLibraryWithResult(forceFullSync = false) }
                assertTrue("next run must heal the deferred key: ${second.exceptionOrNull()}", second.isSuccess)
                val outcome2 = second.getOrThrow()
                assertEquals(14L, outcome2.fromVersion)
                assertEquals(15L, outcome2.toVersion)
                assertEquals(15L, h.dao.getSyncState()?.libraryVersion)
                assertEquals(setOf("K0", "K1"), h.dao.items.keys)
                assertEquals(0, outcome2.pendingParseCount)
                assertEquals(0, outcome2.skippedParseCount)
                assertEquals(emptyMap<String, Int>(), h.prefs.parseFailureCounts)
            }
        } finally {
            h.close()
            SafeCrashRecorder.clearRecentNonFatalsForTest()
        }
    }

    @Test
    fun floorCrossingSplitPrefixDefersKeyAboveFloorBeforeCompletion() {
        val h = SyncTestHarness()
        h.setUpCredentials()
        try {
            runBlocking {
                h.dao.upsertSyncState(
                    SyncStateEntity(
                        id = SyncStateEntity.SINGLETON_ID,
                        libraryVersion = 10L,
                        lastCollectionVersion = 10L,
                        lastSyncTimestamp = 1_741_000_000_000L
                    )
                )
                val versionOf = mapOf("K0" to 9L, "K1" to 15L, "K2" to 20L, "K3" to 25L)
                val log = RecordingRequestsInterceptor()
                h.server.dispatcher = object : Dispatcher() {
                    override fun dispatch(request: RecordedRequest): MockResponse {
                        nonItemResponse(request, 25, versionOf)?.let { return it }
                        val url = request.requestUrl
                        if (url?.encodedPath?.endsWith("/items") == true) {
                            val requested = itemBatchKeys(request)
                            val body = if (requested == listOf("K0", "K1")) {
                                "[" + minimalItemJson("K0", 9) + ",{}]"
                            } else {
                                batchBody(requested.map { it to versionOf.getValue(it).toInt() })
                            }
                            return jsonResponse(25, body)
                        }
                        return MockResponse().setResponseCode(400).setBody("unexpected request")
                    }
                }
                val repo = h.newRepository(client = clientWith(log))
                installParser(repo) { text ->
                    if (text.contains("\"key\":\"K0\"") && text.contains("\"key\":\"K3\"")) {
                        ResponseTooLargeException(1L, 2L, "items_batch")
                    } else {
                        null
                    }
                }
                val result = withTimeout(5_000L) { repo.syncLibraryWithResult(forceFullSync = true) }
                assertTrue("floor-crossing split run must succeed: ${result.exceptionOrNull()}", result.isSuccess)
                val outcome = result.getOrThrow()
                assertEquals("committed prefix watermark must stay below K1@15", 14L, outcome.toVersion)
                assertEquals(14L, h.dao.getSyncState()?.libraryVersion)
                assertEquals(1, outcome.pendingParseCount)
                assertEquals(0, outcome.skippedParseCount)
                assertEquals(setOf("K0", "K2", "K3"), h.dao.items.keys)
                assertEquals(mapOf("__unidentified_K0_K3" to 1), h.prefs.parseFailureCounts)
                assertEquals(
                    listOf(listOf("K0", "K1", "K2", "K3"), listOf("K0", "K1"), listOf("K2", "K3")),
                    log.itemKeyRequests
                )

                val second = withTimeout(5_000L) { repo.syncLibraryWithResult(forceFullSync = false) }
                assertTrue("next run must heal K1 and finish: ${second.exceptionOrNull()}", second.isSuccess)
                val outcome2 = second.getOrThrow()
                assertEquals(14L, outcome2.fromVersion)
                assertEquals(25L, outcome2.toVersion)
                assertEquals(25L, h.dao.getSyncState()?.libraryVersion)
                assertEquals(setOf("K0", "K1", "K2", "K3"), h.dao.items.keys)
                assertEquals(0, outcome2.pendingParseCount)
                assertEquals(emptyMap<String, Int>(), h.prefs.parseFailureCounts)
            }
        } finally {
            h.close()
            SafeCrashRecorder.clearRecentNonFatalsForTest()
        }
    }

    @Test
    fun staleMalformedRecordBelowFloorWithHigherListedVersionKeepsWatermark() {
        val h = SyncTestHarness()
        h.setUpCredentials()
        try {
            runBlocking {
                h.dao.upsertSyncState(
                    SyncStateEntity(
                        id = SyncStateEntity.SINGLETON_ID,
                        libraryVersion = 11L,
                        lastCollectionVersion = 11L,
                        lastSyncTimestamp = 1_741_000_000_000L
                    )
                )
                val repo = h.newRepository()
                h.server.enqueue(jsonResponse(12, "[]"))
                h.server.enqueue(emptyDeletedResponse(12))
                h.server.enqueue(jsonResponse(12, versionsBody(mapOf("A" to 12L))))
                h.server.enqueue(jsonResponse(12, """{"key":"A","version":11}"""))

                val result = withTimeout(5_000L) { repo.syncLibraryWithResult(forceFullSync = false) }
                assertTrue("stale malformed run must succeed: ${result.exceptionOrNull()}", result.isSuccess)
                val outcome = result.getOrThrow()
                assertEquals("watermark must not cross the listed version", 11L, outcome.toVersion)
                assertEquals(11L, h.dao.getSyncState()?.libraryVersion)
                assertEquals(1, outcome.pendingParseCount)
                assertEquals(0, outcome.skippedParseCount)
                assertEquals(0, outcome.pendingUncoveredCount)
                assertEquals(0, outcome.papersChanged)
                assertTrue(h.dao.items.isEmpty())
                assertEquals(mapOf("A" to 1), h.prefs.parseFailureCounts)

                h.server.enqueue(jsonResponse(12, "[]"))
                h.server.enqueue(emptyDeletedResponse(12))
                h.server.enqueue(jsonResponse(12, versionsBody(mapOf("A" to 12L))))
                h.server.enqueue(jsonResponse(12, batchBody(listOf("A" to 12))))

                val second = withTimeout(5_000L) { repo.syncLibraryWithResult(forceFullSync = false) }
                assertTrue("healed run must succeed: ${second.exceptionOrNull()}", second.isSuccess)
                val outcome2 = second.getOrThrow()
                assertEquals(11L, outcome2.fromVersion)
                assertEquals(12L, outcome2.toVersion)
                assertEquals(12L, h.dao.getSyncState()?.libraryVersion)
                assertEquals(setOf("A"), h.dao.items.keys)
                assertEquals(0, outcome2.pendingParseCount)
                assertEquals(emptyMap<String, Int>(), h.prefs.parseFailureCounts)
            }
        } finally {
            h.close()
            SafeCrashRecorder.clearRecentNonFatalsForTest()
        }
    }

    @Test
    fun floorCrossingMalformedRecordWithoutVersionKeepsListedVersionCap() {
        val h = SyncTestHarness()
        h.setUpCredentials()
        try {
            runBlocking {
                h.dao.upsertSyncState(
                    SyncStateEntity(
                        id = SyncStateEntity.SINGLETON_ID,
                        libraryVersion = 10L,
                        lastCollectionVersion = 10L,
                        lastSyncTimestamp = 1_741_000_000_000L
                    )
                )
                val repo = h.newRepository()
                h.server.enqueue(jsonResponse(13, "[]"))
                h.server.enqueue(emptyDeletedResponse(13))
                h.server.enqueue(jsonResponse(13, versionsBody(mapOf("K0" to 9L, "A" to 13L))))
                h.server.enqueue(
                    jsonResponse(13, "[" + minimalItemJson("K0", 9) + ",{\"key\":\"A\",\"data\":{}}]")
                )

                val result = withTimeout(5_000L) { repo.syncLibraryWithResult(forceFullSync = true) }
                assertTrue("floor-crossing malformed run must succeed: ${result.exceptionOrNull()}", result.isSuccess)
                val outcome = result.getOrThrow()
                assertEquals("listed A@13 must cap the watermark at 12", 12L, outcome.toVersion)
                assertEquals(12L, h.dao.getSyncState()?.libraryVersion)
                assertEquals(1, outcome.pendingParseCount)
                assertEquals(0, outcome.skippedParseCount)
                assertEquals(1, outcome.papersChanged)
                assertEquals(setOf("K0"), h.dao.items.keys)
                assertEquals(mapOf("A" to 1), h.prefs.parseFailureCounts)

                h.server.enqueue(jsonResponse(13, "[]"))
                h.server.enqueue(emptyDeletedResponse(13))
                h.server.enqueue(jsonResponse(13, versionsBody(mapOf("A" to 13L))))
                h.server.enqueue(jsonResponse(13, batchBody(listOf("A" to 13))))

                val second = withTimeout(5_000L) { repo.syncLibraryWithResult(forceFullSync = false) }
                assertTrue("healed run must succeed: ${second.exceptionOrNull()}", second.isSuccess)
                val outcome2 = second.getOrThrow()
                assertEquals(12L, outcome2.fromVersion)
                assertEquals(13L, outcome2.toVersion)
                assertEquals(13L, h.dao.getSyncState()?.libraryVersion)
                assertEquals(setOf("K0", "A"), h.dao.items.keys)
                assertEquals(0, outcome2.pendingParseCount)
                assertEquals(emptyMap<String, Int>(), h.prefs.parseFailureCounts)
            }
        } finally {
            h.close()
            SafeCrashRecorder.clearRecentNonFatalsForTest()
        }
    }

    @Test
    fun missingItemRecordsOneFixedUncoveredDiagnostic() {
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
                assertTrue("missing-item run must succeed: ${result.exceptionOrNull()}", result.isSuccess)
                val diagnostics = SafeCrashRecorder.getRecentNonFatals().filter {
                    it.contains("zotero_sync_uncovered_items")
                }
                assertEquals(1, diagnostics.size)
                assertTrue(
                    "fixed diagnostic message missing: $diagnostics",
                    diagnostics.single().contains(
                        "IllegalStateException: requested items were not covered by the response"
                    )
                )
            }
        } finally {
            h.close()
            SafeCrashRecorder.clearRecentNonFatalsForTest()
        }
    }

    // -------------------------------------------------------------------------
    // Split-scenario helpers (private to this file; baseline test helpers untouched)
    // -------------------------------------------------------------------------

    private fun clientWith(interceptor: Interceptor): OkHttpClient =
        OkHttpClient.Builder().retryOnConnectionFailure(false).addInterceptor(interceptor).build()

    private fun itemBatchKeys(request: RecordedRequest): List<String> =
        request.requestUrl?.queryParameter("itemKey").orEmpty().split(",").filter { it.isNotBlank() }

    private fun nonItemResponse(
        request: RecordedRequest,
        headerVersion: Int,
        versionOf: Map<String, Long>
    ): MockResponse? {
        val url = request.requestUrl ?: return null
        val path = url.encodedPath
        return when {
            path.endsWith("/collections") -> jsonResponse(headerVersion, "[]")
            path.endsWith("/deleted") -> emptyDeletedResponse(headerVersion)
            path.endsWith("/items") && url.queryParameter("format") == "versions" -> {
                val since = url.queryParameter("since")?.toLongOrNull() ?: 0L
                jsonResponse(headerVersion, versionsBody(versionOf.filterValues { it > since }))
            }
            else -> null
        }
    }

    private fun installParser(repo: ZoteroSyncRepository, failWhen: (String) -> Throwable?) {
        repo.itemsBatchParser = { reader, _, _ ->
            val text = reader.readText()
            failWhen(text)?.let { throw it }
            ZoteroJsonParser.parseItemsBatch(text)
        }
    }

    private fun resetParser(repo: ZoteroSyncRepository) {
        repo.itemsBatchParser = { reader, limits, _ ->
            ZoteroJsonParser.parseItemsBatchStreaming(reader, limits)
        }
    }

    private class RecordingRequestsInterceptor : Interceptor {
        val requests = CopyOnWriteArrayList<Request>()

        override fun intercept(chain: Interceptor.Chain): Response {
            val request = chain.request()
            requests.add(request)
            return chain.proceed(request)
        }

        val itemKeyRequests: List<List<String>>
            get() = requests.mapNotNull { request ->
                val url = request.url
                if (url.encodedPath.endsWith("/items") &&
                    url.queryParameter("format") == null &&
                    url.queryParameter("itemKey") != null
                ) {
                    url.queryParameter("itemKey").orEmpty().split(",").filter { it.isNotBlank() }
                } else {
                    null
                }
            }
    }
}
