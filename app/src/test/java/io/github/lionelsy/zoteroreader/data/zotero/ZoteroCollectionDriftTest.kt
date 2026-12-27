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
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger

private val keys100 = (1..100).map { "C$it" }
private val keysC2ToC101 = (2..101).map { "C$it" }

private fun collectionJson(key: String, version: Int) =
    """{"key":"$key","version":$version,"data":{"key":"$key","name":"Collection $key"}}"""

private fun collectionPage(version: Int, total: Int?, keys: List<String>, keyVersion: Int = 1): MockResponse =
    MockResponse().setResponseCode(200)
        .addHeader("Last-Modified-Version", version.toString())
        .apply { if (total != null) addHeader("Total-Results", total.toString()) }
        .setBody(keys.joinToString(prefix = "[", postfix = "]") { collectionJson(it, keyVersion) })

private class DriftRecordingDispatcher(
    private val handler: (RecordedRequest) -> MockResponse
) : Dispatcher() {
    val requests = CopyOnWriteArrayList<RecordedRequest>()
    override fun dispatch(request: RecordedRequest): MockResponse {
        requests.add(request)
        return handler(request)
    }
}

private fun RecordedRequest.path(): String = requestUrl?.encodedPath.orEmpty()

private fun RecordedRequest.query(name: String): String? = requestUrl?.queryParameter(name)

private fun nonCollectionResponse(
    request: RecordedRequest,
    lmv: Int,
    deletedBody: String = """{"collections":[],"items":[]}"""
): MockResponse? = when {
    request.path().endsWith("/deleted") -> jsonResponse(lmv, deletedBody)
    request.path().endsWith("/items") && request.query("format") == "versions" -> jsonResponse(lmv, "{}")
    else -> null
}

/**
 * H1-02 red-existing tests: collection pagination drift keeps the old collection watermark,
 * records one fixed diagnostic, retries a bounded number of times, and heals on the next run.
 *
 * Baseline-compilable on purpose: only symbols that exist at the baseline commit are used.
 */
class ZoteroCollectionDriftTest {

    @Test
    fun healthCollectionDriftProbe() {
        val h = SyncTestHarness()
        h.setUpCredentials()
        try {
            runBlocking {
                val dispatcher = DriftRecordingDispatcher { request ->
                    when {
                        request.path().endsWith("/collections") -> when (request.query("start")) {
                            "0" -> collectionPage(11, 101, keys100)
                            "100" -> MockResponse()
                                .setResponseCode(200)
                                .addHeader("Last-Modified-Version", "12")
                                .addHeader("Total-Results", "100")
                                .setBody("[]")
                            else -> MockResponse().setResponseCode(400).setBody("unexpected collections start")
                        }
                        else -> nonCollectionResponse(
                            request,
                            12,
                            """{"collections":["C1"],"items":[]}"""
                        ) ?: MockResponse().setResponseCode(400).setBody("unexpected request")
                    }
                }
                h.server.dispatcher = dispatcher
                val repo = h.failFastRepository()

                val result = withTimeout(5_000L) { repo.syncLibraryWithResult(forceFullSync = false) }
                assertTrue("expected success: ${result.exceptionOrNull()}", result.isSuccess)
                val outcome = result.getOrThrow()
                val collectionRequests = dispatcher.requests.filter { it.path().endsWith("/collections") }
                // C101 is not fetched in this incomplete round: the watermark stays at the floor
                // (0), so the next run replays since=0 and picks C101 up. The old assertion that
                // treated lastCollectionVersion >= 11 as sufficient is intentionally gone.
                assertEquals(4, dispatcher.requests.size)
                assertEquals(2, collectionRequests.size)
                assertEquals(listOf("0", "100"), collectionRequests.map { it.query("start") })
                assertEquals(1, dispatcher.requests.count { it.path().endsWith("/deleted") })
                assertEquals(
                    1,
                    dispatcher.requests.count {
                        it.path().endsWith("/items") && it.query("format") == "versions"
                    }
                )
                assertEquals(0L, h.dao.getSyncState()?.lastCollectionVersion)
                assertEquals(100, h.dao.collections.size)
                assertFalse(h.dao.collections.containsKey("C101"))
                assertTrue(h.dao.collections.getValue("C1").isDeleted)
                assertFalse(h.dao.collections.getValue("C2").isDeleted)
                assertEquals(12L, outcome.toVersion)
            }
        } finally {
            h.close()
            SafeCrashRecorder.clearRecentNonFatalsForTest()
        }
    }

    @Test
    fun singlePageMatchingTotalCompletesWithOneRequest() { // [GREEN_GUARD]
        val h = SyncTestHarness()
        h.setUpCredentials()
        try {
            runBlocking {
                val dispatcher = DriftRecordingDispatcher { request ->
                    when {
                        request.path().endsWith("/collections") -> collectionPage(10, 2, listOf("C1", "C2"))
                        else -> nonCollectionResponse(request, 10)
                            ?: MockResponse().setResponseCode(400).setBody("unexpected request")
                    }
                }
                h.server.dispatcher = dispatcher
                val repo = h.newRepository()

                val result = withTimeout(5_000L) { repo.syncLibraryWithResult(forceFullSync = false) }
                assertTrue("expected success: ${result.exceptionOrNull()}", result.isSuccess)
                val outcome = result.getOrThrow()
                assertEquals(3, dispatcher.requests.size)
                assertEquals(1, dispatcher.requests.count { it.path().endsWith("/collections") })
                assertEquals(setOf("C1", "C2"), h.dao.collections.keys)
                assertEquals(10L, h.dao.getSyncState()?.lastCollectionVersion)
                assertEquals(10L, outcome.toVersion)
            }
        } finally {
            h.close()
            SafeCrashRecorder.clearRecentNonFatalsForTest()
        }
    }

    @Test
    fun incompleteDriftKeepsSeededCollectionFloor() {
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
                val dispatcher = DriftRecordingDispatcher { request ->
                    when {
                        request.path().endsWith("/collections") -> when (request.query("start")) {
                            "0" -> collectionPage(11, 101, keys100)
                            "100" -> MockResponse()
                                .setResponseCode(200)
                                .addHeader("Last-Modified-Version", "12")
                                .addHeader("Total-Results", "100")
                                .setBody("[]")
                            else -> MockResponse().setResponseCode(400).setBody("unexpected collections start")
                        }
                        else -> nonCollectionResponse(request, 12)
                            ?: MockResponse().setResponseCode(400).setBody("unexpected request")
                    }
                }
                h.server.dispatcher = dispatcher
                val repo = h.failFastRepository()

                val result = withTimeout(5_000L) { repo.syncLibraryWithResult(forceFullSync = false) }
                assertTrue("expected success: ${result.exceptionOrNull()}", result.isSuccess)
                assertEquals(2, dispatcher.requests.count { it.path().endsWith("/collections") })
                assertEquals(4, dispatcher.requests.size)
                assertEquals(10L, h.dao.getSyncState()?.lastCollectionVersion)
                assertEquals(12L, h.dao.getSyncState()?.libraryVersion)
                assertEquals(100, h.dao.collections.size)
                assertFalse(h.dao.collections.containsKey("C101"))
            }
        } finally {
            h.close()
            SafeCrashRecorder.clearRecentNonFatalsForTest()
        }
    }

    @Test
    fun persistentDriftWithDefaultRetriesMakesExactlyThreeAttempts() {
        val h = SyncTestHarness()
        h.setUpCredentials()
        try {
            runBlocking {
                val dispatcher = DriftRecordingDispatcher { request ->
                    when {
                        request.path().endsWith("/collections") -> when (request.query("start")) {
                            "0" -> collectionPage(11, 101, keys100)
                            "100" -> MockResponse()
                                .setResponseCode(200)
                                .addHeader("Last-Modified-Version", "12")
                                .addHeader("Total-Results", "100")
                                .setBody("[]")
                            else -> MockResponse().setResponseCode(400).setBody("unexpected collections start")
                        }
                        else -> nonCollectionResponse(request, 12)
                            ?: MockResponse().setResponseCode(400).setBody("unexpected request")
                    }
                }
                h.server.dispatcher = dispatcher
                val repo = h.newRepository()

                val result = withTimeout(5_000L) { repo.syncLibraryWithResult(forceFullSync = false) }
                assertTrue("expected success: ${result.exceptionOrNull()}", result.isSuccess)
                val collectionRequests = dispatcher.requests.filter { it.path().endsWith("/collections") }
                assertEquals(6, collectionRequests.size)
                assertEquals(
                    listOf("0", "100", "0", "100", "0", "100"),
                    collectionRequests.map { it.query("start") }
                )
                assertEquals(8, dispatcher.requests.size)
                assertEquals(8, h.server.requestCount)
                assertTrue(dispatcher.requests[6].path().endsWith("/deleted"))
                assertTrue(dispatcher.requests[7].path().endsWith("/items"))
                assertEquals("versions", dispatcher.requests[7].query("format"))
                assertEquals(0L, h.dao.getSyncState()?.lastCollectionVersion)
                assertEquals(100, h.dao.collections.size)
            }
        } finally {
            h.close()
            SafeCrashRecorder.clearRecentNonFatalsForTest()
        }
    }

    @Test
    fun driftHealsOnSecondAttemptAndStoresC101() {
        val h = SyncTestHarness()
        h.setUpCredentials()
        try {
            runBlocking {
                SafeCrashRecorder.clearRecentNonFatalsForTest()
                val collectionCalls = AtomicInteger(0)
                val dispatcher = DriftRecordingDispatcher { request ->
                    when {
                        request.path().endsWith("/collections") -> when (collectionCalls.incrementAndGet()) {
                            1 -> collectionPage(11, 101, keys100)
                            2 -> MockResponse()
                                .setResponseCode(200)
                                .addHeader("Last-Modified-Version", "12")
                                .addHeader("Total-Results", "100")
                                .setBody("[]")
                            3 -> collectionPage(12, 100, keysC2ToC101)
                            else -> MockResponse().setResponseCode(400).setBody("unexpected collections request")
                        }
                        else -> nonCollectionResponse(request, 12)
                            ?: MockResponse().setResponseCode(400).setBody("unexpected request")
                    }
                }
                h.server.dispatcher = dispatcher
                val repo = h.newRepository()

                val result = withTimeout(5_000L) { repo.syncLibraryWithResult(forceFullSync = false) }
                assertTrue("expected success: ${result.exceptionOrNull()}", result.isSuccess)
                val outcome = result.getOrThrow()
                val collectionRequests = dispatcher.requests.filter { it.path().endsWith("/collections") }
                assertEquals(3, collectionRequests.size)
                assertEquals(listOf("0", "100", "0"), collectionRequests.map { it.query("start") })
                assertEquals(5, dispatcher.requests.size)
                assertEquals(12L, h.dao.getSyncState()?.lastCollectionVersion)
                assertEquals(keysC2ToC101.toSet(), h.dao.collections.keys)
                assertEquals(100, h.dao.collections.size)
                assertEquals(12L, outcome.toVersion)
                assertEquals(
                    0,
                    SafeCrashRecorder.getRecentNonFatals().count {
                        it.contains("zotero_collections_pagination_incomplete")
                    }
                )
            }
        } finally {
            h.close()
            SafeCrashRecorder.clearRecentNonFatalsForTest()
        }
    }

    @Test
    fun headerVersionChangesBetweenPagesKeepsWatermarkAtFloor() {
        val h = SyncTestHarness()
        h.setUpCredentials()
        try {
            runBlocking {
                val dispatcher = DriftRecordingDispatcher { request ->
                    when {
                        request.path().endsWith("/collections") -> when (request.query("start")) {
                            "0" -> collectionPage(11, 101, keys100)
                            "100" -> MockResponse()
                                .setResponseCode(200)
                                .addHeader("Last-Modified-Version", "12")
                                .addHeader("Total-Results", "101")
                                .setBody("[${collectionJson("C101", 12)}]")
                            else -> MockResponse().setResponseCode(400).setBody("unexpected collections start")
                        }
                        else -> nonCollectionResponse(request, 11)
                            ?: MockResponse().setResponseCode(400).setBody("unexpected request")
                    }
                }
                h.server.dispatcher = dispatcher
                val repo = h.failFastRepository()

                val result = withTimeout(5_000L) { repo.syncLibraryWithResult(forceFullSync = false) }
                assertTrue("expected success: ${result.exceptionOrNull()}", result.isSuccess)
                assertEquals(2, dispatcher.requests.count { it.path().endsWith("/collections") })
                assertEquals(4, dispatcher.requests.size)
                assertEquals(0L, h.dao.getSyncState()?.lastCollectionVersion)
                assertEquals(101, h.dao.collections.size)
                assertNotNull(h.dao.collections["C101"])
            }
        } finally {
            h.close()
            SafeCrashRecorder.clearRecentNonFatalsForTest()
        }
    }

    @Test
    fun persistentDriftRecordsOneFixedDiagnosticWithoutKeys() {
        val h = SyncTestHarness()
        h.setUpCredentials()
        try {
            runBlocking {
                SafeCrashRecorder.clearRecentNonFatalsForTest()
                val dispatcher = DriftRecordingDispatcher { request ->
                    when {
                        request.path().endsWith("/collections") -> when (request.query("start")) {
                            "0" -> collectionPage(11, 101, keys100)
                            "100" -> MockResponse()
                                .setResponseCode(200)
                                .addHeader("Last-Modified-Version", "12")
                                .addHeader("Total-Results", "100")
                                .setBody("[]")
                            else -> MockResponse().setResponseCode(400).setBody("unexpected collections start")
                        }
                        else -> nonCollectionResponse(request, 12)
                            ?: MockResponse().setResponseCode(400).setBody("unexpected request")
                    }
                }
                h.server.dispatcher = dispatcher
                val repo = h.newRepository()

                val result = withTimeout(5_000L) { repo.syncLibraryWithResult(forceFullSync = false) }
                assertTrue("expected success: ${result.exceptionOrNull()}", result.isSuccess)
                val diagnostics = SafeCrashRecorder.getRecentNonFatals()
                assertEquals(1, diagnostics.count { it.contains("zotero_collections_pagination_incomplete") })
                val incompleteDiagnostics = diagnostics.filter {
                    it.contains("collection pagination incomplete: HEADER_VERSION_DRIFT")
                }
                assertEquals(1, incompleteDiagnostics.size)
                val diagnostic = incompleteDiagnostics.single()
                assertFalse(diagnostic.contains("C101"))
                assertFalse(diagnostic.contains("C1"))
                assertFalse(diagnostic.contains("users/"))
            }
        } finally {
            h.close()
            SafeCrashRecorder.clearRecentNonFatalsForTest()
        }
    }

    @Test
    fun totalResultsDownwardDriftOnSecondPageIsIncompleteAndHoldsWatermark() {
        val h = SyncTestHarness()
        h.setUpCredentials()
        try {
            runBlocking {
                val dispatcher = DriftRecordingDispatcher { request ->
                    when {
                        request.path().endsWith("/collections") -> when (request.query("start")) {
                            "0" -> collectionPage(11, 101, keys100)
                            "100" -> MockResponse()
                                .setResponseCode(200)
                                .addHeader("Last-Modified-Version", "11")
                                .addHeader("Total-Results", "100")
                                .setBody("[${collectionJson("C101", 11)}]")
                            else -> MockResponse().setResponseCode(400).setBody("unexpected collections start")
                        }
                        else -> nonCollectionResponse(request, 11)
                            ?: MockResponse().setResponseCode(400).setBody("unexpected request")
                    }
                }
                h.server.dispatcher = dispatcher
                val repo = h.failFastRepository()

                val result = withTimeout(5_000L) { repo.syncLibraryWithResult(forceFullSync = false) }
                assertTrue("expected success: ${result.exceptionOrNull()}", result.isSuccess)
                val outcome = result.getOrThrow()
                assertEquals(2, dispatcher.requests.count { it.path().endsWith("/collections") })
                assertEquals(4, dispatcher.requests.size)
                assertEquals(0L, h.dao.getSyncState()?.lastCollectionVersion)
                assertEquals(101, h.dao.collections.size)
                assertEquals(11L, outcome.toVersion)
            }
        } finally {
            h.close()
            SafeCrashRecorder.clearRecentNonFatalsForTest()
        }
    }

    @Test
    fun firstShortPageContinuesToSecondPageAndCompletes() { // [GREEN_GUARD]
        val h = SyncTestHarness()
        h.setUpCredentials()
        try {
            runBlocking {
                val dispatcher = DriftRecordingDispatcher { request ->
                    when {
                        request.path().endsWith("/collections") -> when (request.query("start")) {
                            "0" -> collectionPage(20, 2, listOf("C1"))
                            "1" -> collectionPage(20, 2, listOf("C2"))
                            else -> MockResponse().setResponseCode(400).setBody("unexpected collections start")
                        }
                        else -> nonCollectionResponse(request, 20)
                            ?: MockResponse().setResponseCode(400).setBody("unexpected request")
                    }
                }
                h.server.dispatcher = dispatcher
                val repo = h.newRepository()

                val result = withTimeout(5_000L) { repo.syncLibraryWithResult(forceFullSync = false) }
                assertTrue("expected success: ${result.exceptionOrNull()}", result.isSuccess)
                val collectionRequests = dispatcher.requests.filter { it.path().endsWith("/collections") }
                assertEquals(2, collectionRequests.size)
                assertEquals(listOf("0", "1"), collectionRequests.map { it.query("start") })
                assertEquals(4, dispatcher.requests.size)
                assertEquals(setOf("C1", "C2"), h.dao.collections.keys)
                assertEquals(20L, h.dao.getSyncState()?.lastCollectionVersion)
            }
        } finally {
            h.close()
            SafeCrashRecorder.clearRecentNonFatalsForTest()
        }
    }

    @Test
    fun threeShortPagesReachTotalThreeAndComplete() { // [GREEN_GUARD]
        val h = SyncTestHarness()
        h.setUpCredentials()
        try {
            runBlocking {
                val dispatcher = DriftRecordingDispatcher { request ->
                    when {
                        request.path().endsWith("/collections") -> when (request.query("start")) {
                            "0" -> collectionPage(21, 3, listOf("C1"))
                            "1" -> collectionPage(21, 3, listOf("C2"))
                            "2" -> collectionPage(21, 3, listOf("C3"))
                            else -> MockResponse().setResponseCode(400).setBody("unexpected collections start")
                        }
                        else -> nonCollectionResponse(request, 21)
                            ?: MockResponse().setResponseCode(400).setBody("unexpected request")
                    }
                }
                h.server.dispatcher = dispatcher
                val repo = h.newRepository()

                val result = withTimeout(5_000L) { repo.syncLibraryWithResult(forceFullSync = false) }
                assertTrue("expected success: ${result.exceptionOrNull()}", result.isSuccess)
                val collectionRequests = dispatcher.requests.filter { it.path().endsWith("/collections") }
                assertEquals(3, collectionRequests.size)
                assertEquals(listOf("0", "1", "2"), collectionRequests.map { it.query("start") })
                assertEquals(5, dispatcher.requests.size)
                assertEquals(setOf("C1", "C2", "C3"), h.dao.collections.keys)
                assertEquals(21L, h.dao.getSyncState()?.lastCollectionVersion)
            }
        } finally {
            h.close()
            SafeCrashRecorder.clearRecentNonFatalsForTest()
        }
    }

    @Test
    fun duplicateCollectionKeyWithinPageIsIncompleteAndHoldsWatermark() {
        val h = SyncTestHarness()
        h.setUpCredentials()
        try {
            runBlocking {
                SafeCrashRecorder.clearRecentNonFatalsForTest()
                val dispatcher = DriftRecordingDispatcher { request ->
                    when {
                        request.path().endsWith("/collections") -> when (request.query("start")) {
                            "0" -> MockResponse()
                                .setResponseCode(200)
                                .addHeader("Last-Modified-Version", "30")
                                .addHeader("Total-Results", "2")
                                .setBody("[${collectionJson("C1", 1)},${collectionJson("C1", 1)}]")
                            else -> MockResponse().setResponseCode(400).setBody("unexpected collections start")
                        }
                        else -> nonCollectionResponse(request, 30)
                            ?: MockResponse().setResponseCode(400).setBody("unexpected request")
                    }
                }
                h.server.dispatcher = dispatcher
                val repo = h.failFastRepository()

                val result = withTimeout(5_000L) { repo.syncLibraryWithResult(forceFullSync = false) }
                assertTrue("expected success: ${result.exceptionOrNull()}", result.isSuccess)
                assertEquals(1, dispatcher.requests.count { it.path().endsWith("/collections") })
                assertEquals(3, dispatcher.requests.size)
                assertEquals(0L, h.dao.getSyncState()?.lastCollectionVersion)
                assertEquals(1, h.dao.collections.size)
                val diagnostics = SafeCrashRecorder.getRecentNonFatals()
                assertEquals(1, diagnostics.count { it.contains("zotero_collections_pagination_incomplete") })
                val incompleteDiagnostics = diagnostics.filter {
                    it.contains("collection pagination incomplete: DUPLICATE_KEYS")
                }
                assertEquals(1, incompleteDiagnostics.size)
                val diagnostic = incompleteDiagnostics.single()
                assertFalse(diagnostic.contains("C1"))
                assertFalse(diagnostic.contains("users/"))
            }
        } finally {
            h.close()
            SafeCrashRecorder.clearRecentNonFatalsForTest()
        }
    }

    @Test
    fun malformedCollectionRecordDecodeLossIsIncomplete() {
        val h = SyncTestHarness()
        h.setUpCredentials()
        try {
            runBlocking {
                SafeCrashRecorder.clearRecentNonFatalsForTest()
                val dispatcher = DriftRecordingDispatcher { request ->
                    when {
                        request.path().endsWith("/collections") -> when (request.query("start")) {
                            "0" -> MockResponse()
                                .setResponseCode(200)
                                .addHeader("Last-Modified-Version", "31")
                                .addHeader("Total-Results", "2")
                                .setBody(
                                    """[{"key":"C1","version":31,"data":{"key":"C1","name":"ok"}},{"broken":true}]"""
                                )
                            else -> MockResponse().setResponseCode(400).setBody("unexpected collections start")
                        }
                        else -> nonCollectionResponse(request, 31)
                            ?: MockResponse().setResponseCode(400).setBody("unexpected request")
                    }
                }
                h.server.dispatcher = dispatcher
                val repo = h.failFastRepository()

                val result = withTimeout(5_000L) { repo.syncLibraryWithResult(forceFullSync = false) }
                assertTrue("expected success: ${result.exceptionOrNull()}", result.isSuccess)
                assertEquals(1, dispatcher.requests.count { it.path().endsWith("/collections") })
                assertEquals(3, dispatcher.requests.size)
                assertEquals(0L, h.dao.getSyncState()?.lastCollectionVersion)
                assertEquals(setOf("C1"), h.dao.collections.keys)
                val diagnostics = SafeCrashRecorder.getRecentNonFatals()
                assertEquals(1, diagnostics.count { it.contains("zotero_collections_pagination_incomplete") })
                val incompleteDiagnostics = diagnostics.filter {
                    it.contains("collection pagination incomplete: DECODE_LOSS")
                }
                assertEquals(1, incompleteDiagnostics.size)
                val diagnostic = incompleteDiagnostics.single()
                assertFalse(diagnostic.contains("C1"))
                assertFalse(diagnostic.contains("users/"))
            }
        } finally {
            h.close()
            SafeCrashRecorder.clearRecentNonFatalsForTest()
        }
    }

    @Test
    fun singlePageCollectionSyncStillUsesOneRequestAndStoresCollections() { // [GREEN_GUARD]
        val h = SyncTestHarness()
        h.setUpCredentials()
        try {
            runBlocking {
                val dispatcher = DriftRecordingDispatcher { request ->
                    when {
                        request.path().endsWith("/collections") -> when (request.query("start")) {
                            "0" -> collectionPage(30, 30, (1..30).map { "C$it" })
                            else -> MockResponse().setResponseCode(400).setBody("unexpected collections start")
                        }
                        else -> nonCollectionResponse(request, 30)
                            ?: MockResponse().setResponseCode(400).setBody("unexpected request")
                    }
                }
                h.server.dispatcher = dispatcher
                val repo = h.newRepository()

                val result = withTimeout(5_000L) { repo.syncLibraryWithResult(forceFullSync = false) }
                assertTrue("expected success: ${result.exceptionOrNull()}", result.isSuccess)
                assertEquals(1, dispatcher.requests.count { it.path().endsWith("/collections") })
                assertEquals(3, dispatcher.requests.size)
                assertEquals(30, h.dao.collections.size)
                assertEquals(30L, h.dao.getSyncState()?.lastCollectionVersion)
            }
        } finally {
            h.close()
            SafeCrashRecorder.clearRecentNonFatalsForTest()
        }
    }

    @Test
    fun collectionsNotModified304SingleRequestUsesHeaderVersion() { // [GREEN_GUARD]
        val h = SyncTestHarness()
        h.setUpCredentials()
        try {
            runBlocking {
                val dispatcher = DriftRecordingDispatcher { request ->
                    when {
                        request.path().endsWith("/collections") -> MockResponse()
                            .setResponseCode(304)
                            .addHeader("Last-Modified-Version", "33")
                        else -> nonCollectionResponse(request, 33)
                            ?: MockResponse().setResponseCode(400).setBody("unexpected request")
                    }
                }
                h.server.dispatcher = dispatcher
                val repo = h.newRepository()

                val result = withTimeout(5_000L) { repo.syncLibraryWithResult(forceFullSync = false) }
                assertTrue("expected success: ${result.exceptionOrNull()}", result.isSuccess)
                val outcome = result.getOrThrow()
                assertEquals(1, dispatcher.requests.count { it.path().endsWith("/collections") })
                assertEquals(3, dispatcher.requests.size)
                assertTrue(h.dao.collections.isEmpty())
                assertEquals(33L, h.dao.getSyncState()?.lastCollectionVersion)
                assertEquals(33L, outcome.toVersion)
            }
        } finally {
            h.close()
            SafeCrashRecorder.clearRecentNonFatalsForTest()
        }
    }

    @Test
    fun twoShortPagesCompleteWithExactRequestAndCollectionCounts() { // [GREEN_GUARD]
        val h = SyncTestHarness()
        h.setUpCredentials()
        try {
            runBlocking {
                val dispatcher = DriftRecordingDispatcher { request ->
                    when {
                        request.path().endsWith("/collections") -> when (request.query("start")) {
                            "0" -> collectionPage(22, 2, listOf("C1"))
                            "1" -> collectionPage(22, 2, listOf("C2"))
                            else -> MockResponse().setResponseCode(400).setBody("unexpected collections start")
                        }
                        else -> nonCollectionResponse(request, 22)
                            ?: MockResponse().setResponseCode(400).setBody("unexpected request")
                    }
                }
                h.server.dispatcher = dispatcher
                val repo = h.newRepository()

                val result = withTimeout(5_000L) { repo.syncLibraryWithResult(forceFullSync = false) }
                assertTrue("expected success: ${result.exceptionOrNull()}", result.isSuccess)
                val collectionRequests = dispatcher.requests.filter { it.path().endsWith("/collections") }
                assertEquals(2, collectionRequests.size)
                assertEquals(listOf("0", "1"), collectionRequests.map { it.query("start") })
                assertEquals(4, dispatcher.requests.size)
                assertEquals(2, h.dao.collections.size)
                assertEquals(setOf("C1", "C2"), h.dao.collections.keys)
                assertEquals(22L, h.dao.getSyncState()?.lastCollectionVersion)
            }
        } finally {
            h.close()
            SafeCrashRecorder.clearRecentNonFatalsForTest()
        }
    }

    @Test
    fun persistentDriftExhaustsRetriesKeepsFloorAndNextRunSinceFloorHeals() {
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
                val healed = AtomicBoolean(false)
                val dispatcher = DriftRecordingDispatcher { request ->
                    when {
                        request.path().endsWith("/collections") -> if (healed.get()) {
                            collectionPage(12, 100, keysC2ToC101)
                        } else {
                            when (request.query("start")) {
                                "0" -> collectionPage(11, 101, keys100)
                                "100" -> MockResponse()
                                    .setResponseCode(200)
                                    .addHeader("Last-Modified-Version", "12")
                                    .addHeader("Total-Results", "100")
                                    .setBody("[]")
                                else -> MockResponse().setResponseCode(400).setBody("unexpected collections start")
                            }
                        }
                        else -> if (healed.get()) {
                            nonCollectionResponse(
                                request,
                                12,
                                """{"collections":["C1"],"items":[]}"""
                            ) ?: MockResponse().setResponseCode(400).setBody("unexpected request")
                        } else {
                            nonCollectionResponse(request, 12)
                                ?: MockResponse().setResponseCode(400).setBody("unexpected request")
                        }
                    }
                }
                h.server.dispatcher = dispatcher
                val repo = h.newRepository()

                val first = withTimeout(5_000L) { repo.syncLibraryWithResult(forceFullSync = false) }
                assertTrue("expected first-run success: ${first.exceptionOrNull()}", first.isSuccess)
                assertEquals(6, dispatcher.requests.count { it.path().endsWith("/collections") })
                assertEquals(8, dispatcher.requests.size)
                assertEquals(10L, h.dao.getSyncState()?.lastCollectionVersion)
                assertEquals(100, h.dao.collections.size)
                assertFalse(h.dao.collections.containsKey("C101"))

                healed.set(true)
                val phase2Start = dispatcher.requests.size
                val second = withTimeout(5_000L) { repo.syncLibraryWithResult(forceFullSync = false) }
                assertTrue("expected second-run success: ${second.exceptionOrNull()}", second.isSuccess)
                val outcome2 = second.getOrThrow()
                val phase2CollectionRequests = dispatcher.requests.drop(phase2Start)
                    .filter { it.path().endsWith("/collections") }
                assertEquals(1, phase2CollectionRequests.size)
                assertEquals("10", phase2CollectionRequests.single().query("since"))
                assertEquals(12L, h.dao.getSyncState()?.lastCollectionVersion)
                assertNotNull(h.dao.collections["C101"])
                assertEquals(12L, outcome2.toVersion)
                assertTrue(h.dao.collections["C1"]?.isDeleted == true)
            }
        } finally {
            h.close()
            SafeCrashRecorder.clearRecentNonFatalsForTest()
        }
    }

    @Test
    fun driftHealsOnThirdAttemptAfterTwoDriftRounds() {
        val h = SyncTestHarness()
        h.setUpCredentials()
        try {
            runBlocking {
                SafeCrashRecorder.clearRecentNonFatalsForTest()
                val collectionCalls = AtomicInteger(0)
                val dispatcher = DriftRecordingDispatcher { request ->
                    when {
                        request.path().endsWith("/collections") -> when (collectionCalls.incrementAndGet()) {
                            1 -> collectionPage(11, 101, keys100)
                            2 -> MockResponse()
                                .setResponseCode(200)
                                .addHeader("Last-Modified-Version", "12")
                                .addHeader("Total-Results", "100")
                                .setBody("[]")
                            3 -> collectionPage(11, 101, keys100)
                            4 -> MockResponse()
                                .setResponseCode(200)
                                .addHeader("Last-Modified-Version", "12")
                                .addHeader("Total-Results", "100")
                                .setBody("[]")
                            5 -> collectionPage(12, 100, keysC2ToC101)
                            else -> MockResponse().setResponseCode(400).setBody("unexpected collections request")
                        }
                        else -> nonCollectionResponse(request, 12)
                            ?: MockResponse().setResponseCode(400).setBody("unexpected request")
                    }
                }
                h.server.dispatcher = dispatcher
                val repo = h.newRepository()

                val result = withTimeout(5_000L) { repo.syncLibraryWithResult(forceFullSync = false) }
                assertTrue("expected success: ${result.exceptionOrNull()}", result.isSuccess)
                val collectionRequests = dispatcher.requests.filter { it.path().endsWith("/collections") }
                assertEquals(5, collectionRequests.size)
                assertEquals(
                    listOf("0", "100", "0", "100", "0"),
                    collectionRequests.map { it.query("start") }
                )
                assertEquals(7, dispatcher.requests.size)
                assertEquals(12L, h.dao.getSyncState()?.lastCollectionVersion)
                assertNotNull(h.dao.collections["C101"])
                assertTrue(h.dao.collections.keys.containsAll(keysC2ToC101.toSet()))
                assertEquals(
                    0,
                    SafeCrashRecorder.getRecentNonFatals().count {
                        it.contains("zotero_collections_pagination_incomplete")
                    }
                )
            }
        } finally {
            h.close()
            SafeCrashRecorder.clearRecentNonFatalsForTest()
        }
    }

    @Test
    fun laterPage304IsIncompleteRetriesFromZeroAndHoldsWatermark() {
        val h = SyncTestHarness()
        h.setUpCredentials()
        try {
            runBlocking {
                SafeCrashRecorder.clearRecentNonFatalsForTest()
                val dispatcher = DriftRecordingDispatcher { request ->
                    when {
                        request.path().endsWith("/collections") -> when (request.query("start")) {
                            "0" -> collectionPage(11, 101, keys100)
                            "100" -> MockResponse()
                                .setResponseCode(304)
                                .addHeader("Last-Modified-Version", "11")
                            else -> MockResponse().setResponseCode(400).setBody("unexpected collections start")
                        }
                        else -> nonCollectionResponse(request, 11)
                            ?: MockResponse().setResponseCode(400).setBody("unexpected request")
                    }
                }
                h.server.dispatcher = dispatcher
                val repo = h.newRepository(
                    retryPolicy = SyncRetryPolicy(
                        maxRetries = 2,
                        minDelayMs = 1L,
                        baseDelayMs = 1L,
                        maxDelayMs = 5L,
                        minRequestIntervalMs = 0L
                    )
                )

                val result = withTimeout(5_000L) { repo.syncLibraryWithResult(forceFullSync = false) }
                assertTrue("expected success: ${result.exceptionOrNull()}", result.isSuccess)
                val outcome = result.getOrThrow()
                val collectionRequests = dispatcher.requests.filter { it.path().endsWith("/collections") }
                assertEquals(8, dispatcher.requests.size)
                assertEquals(6, collectionRequests.size)
                assertEquals(
                    listOf("0", "100", "0", "100", "0", "100"),
                    collectionRequests.map { it.query("start") }
                )
                assertEquals(0L, h.dao.getSyncState()?.lastCollectionVersion)
                assertEquals(11L, h.dao.getSyncState()?.libraryVersion)
                assertEquals(11L, outcome.toVersion)
                assertEquals(100, h.dao.collections.size)
                assertTrue(h.dao.collections.containsKey("C1"))
                val incompleteDiagnostics = SafeCrashRecorder.getRecentNonFatals().filter {
                    it.contains("zotero_collections_pagination_incomplete")
                }
                assertEquals(1, incompleteDiagnostics.size)
                val diagnostic = incompleteDiagnostics.single()
                assertTrue(diagnostic.contains("collection pagination incomplete: LATER_PAGE_NOT_MODIFIED"))
                assertFalse(diagnostic.contains("C1"))
                assertFalse(diagnostic.contains("users/"))
            }
        } finally {
            h.close()
            SafeCrashRecorder.clearRecentNonFatalsForTest()
        }
    }

    @Test
    fun laterPage304WithFailFastTerminatesAfterSingleAttempt() {
        val h = SyncTestHarness()
        h.setUpCredentials()
        try {
            runBlocking {
                SafeCrashRecorder.clearRecentNonFatalsForTest()
                val dispatcher = DriftRecordingDispatcher { request ->
                    when {
                        request.path().endsWith("/collections") -> when (request.query("start")) {
                            "0" -> collectionPage(11, 101, keys100)
                            "100" -> MockResponse()
                                .setResponseCode(304)
                                .addHeader("Last-Modified-Version", "11")
                            else -> MockResponse().setResponseCode(400).setBody("unexpected collections start")
                        }
                        else -> nonCollectionResponse(request, 11)
                            ?: MockResponse().setResponseCode(400).setBody("unexpected request")
                    }
                }
                h.server.dispatcher = dispatcher
                val repo = h.failFastRepository()

                val result = withTimeout(5_000L) { repo.syncLibraryWithResult(forceFullSync = false) }
                assertTrue("expected success: ${result.exceptionOrNull()}", result.isSuccess)
                val outcome = result.getOrThrow()
                val collectionRequests = dispatcher.requests.filter { it.path().endsWith("/collections") }
                assertEquals(4, dispatcher.requests.size)
                assertEquals(2, collectionRequests.size)
                assertEquals(listOf("0", "100"), collectionRequests.map { it.query("start") })
                assertEquals(0L, h.dao.getSyncState()?.lastCollectionVersion)
                assertEquals(11L, h.dao.getSyncState()?.libraryVersion)
                assertEquals(11L, outcome.toVersion)
                assertEquals(100, h.dao.collections.size)
                val incompleteDiagnostics = SafeCrashRecorder.getRecentNonFatals().filter {
                    it.contains("zotero_collections_pagination_incomplete")
                }
                assertEquals(1, incompleteDiagnostics.size)
                assertTrue(
                    incompleteDiagnostics.single()
                        .contains("collection pagination incomplete: LATER_PAGE_NOT_MODIFIED")
                )
            }
        } finally {
            h.close()
            SafeCrashRecorder.clearRecentNonFatalsForTest()
        }
    }

    @Test
    fun laterPage304HealsOnRetryFromZeroAndStoresC101() {
        val h = SyncTestHarness()
        h.setUpCredentials()
        try {
            runBlocking {
                SafeCrashRecorder.clearRecentNonFatalsForTest()
                val collectionCalls = AtomicInteger(0)
                val dispatcher = DriftRecordingDispatcher { request ->
                    when {
                        request.path().endsWith("/collections") -> when (collectionCalls.incrementAndGet()) {
                            1 -> collectionPage(11, 101, keys100)
                            2 -> MockResponse()
                                .setResponseCode(304)
                                .addHeader("Last-Modified-Version", "11")
                            3 -> collectionPage(12, 100, keysC2ToC101)
                            else -> MockResponse().setResponseCode(400).setBody("unexpected collections request")
                        }
                        request.path().endsWith("/deleted") ->
                            if (collectionCalls.get() <= 2) {
                                emptyDeletedResponse(11)
                            } else {
                                jsonResponse(12, """{"collections":["C1"],"items":[]}""")
                            }
                        request.path().endsWith("/items") && request.query("format") == "versions" ->
                            if (collectionCalls.get() <= 2) {
                                jsonResponse(11, "{}")
                            } else {
                                jsonResponse(12, "{}")
                            }
                        else -> MockResponse().setResponseCode(400).setBody("unexpected request")
                    }
                }
                h.server.dispatcher = dispatcher
                val repo = h.failFastRepository()

                val first = withTimeout(5_000L) { repo.syncLibraryWithResult(forceFullSync = false) }
                assertTrue("expected first-run success: ${first.exceptionOrNull()}", first.isSuccess)
                val outcome1 = first.getOrThrow()
                assertEquals(2, dispatcher.requests.count { it.path().endsWith("/collections") })
                assertEquals(4, dispatcher.requests.size)
                assertEquals(0L, h.dao.getSyncState()?.lastCollectionVersion)
                assertEquals(11L, outcome1.toVersion)
                assertEquals(100, h.dao.collections.size)
                assertEquals(
                    1,
                    SafeCrashRecorder.getRecentNonFatals().count {
                        it.contains("zotero_collections_pagination_incomplete")
                    }
                )

                val round2Start = dispatcher.requests.size
                val second = withTimeout(5_000L) { repo.syncLibraryWithResult(forceFullSync = false) }
                assertTrue("expected second-run success: ${second.exceptionOrNull()}", second.isSuccess)
                val outcome2 = second.getOrThrow()
                val round2Requests = dispatcher.requests.drop(round2Start)
                val round2CollectionRequests = round2Requests.filter { it.path().endsWith("/collections") }
                assertEquals(3, round2Requests.size)
                assertEquals(1, round2CollectionRequests.size)
                assertEquals("0", round2CollectionRequests.single().query("start"))
                assertEquals(12L, h.dao.getSyncState()?.lastCollectionVersion)
                assertEquals(12L, h.dao.getSyncState()?.libraryVersion)
                assertEquals(12L, outcome2.toVersion)
                assertNotNull(h.dao.collections["C101"])
                assertTrue(h.dao.collections["C1"]?.isDeleted == true)
                assertTrue(keysC2ToC101.all { h.dao.collections[it] != null })
                assertEquals(101, h.dao.collections.size)
                val allCollectionRequests = dispatcher.requests.filter { it.path().endsWith("/collections") }
                assertEquals(listOf("0", "100", "0"), allCollectionRequests.map { it.query("start") })
                assertEquals(7, dispatcher.requests.size)
                assertEquals(
                    1,
                    SafeCrashRecorder.getRecentNonFatals().count {
                        it.contains("zotero_collections_pagination_incomplete")
                    }
                )
            }
        } finally {
            h.close()
            SafeCrashRecorder.clearRecentNonFatalsForTest()
        }
    }

    @Test
    fun emptyPageWithUnchangedTotalAndHeaderIsEmptyPageDrift() {
        val h = SyncTestHarness()
        h.setUpCredentials()
        try {
            runBlocking {
                SafeCrashRecorder.clearRecentNonFatalsForTest()
                val dispatcher = DriftRecordingDispatcher { request ->
                    when {
                        request.path().endsWith("/collections") -> when (request.query("start")) {
                            "0" -> collectionPage(11, 101, keys100)
                            "100" -> MockResponse()
                                .setResponseCode(200)
                                .addHeader("Last-Modified-Version", "11")
                                .addHeader("Total-Results", "101")
                                .setBody("[]")
                            else -> MockResponse().setResponseCode(400).setBody("unexpected collections start")
                        }
                        else -> nonCollectionResponse(request, 11)
                            ?: MockResponse().setResponseCode(400).setBody("unexpected request")
                    }
                }
                h.server.dispatcher = dispatcher
                val repo = h.failFastRepository()

                val result = withTimeout(5_000L) { repo.syncLibraryWithResult(forceFullSync = false) }
                assertTrue("expected success: ${result.exceptionOrNull()}", result.isSuccess)
                val outcome = result.getOrThrow()
                val collectionRequests = dispatcher.requests.filter { it.path().endsWith("/collections") }
                assertEquals(4, dispatcher.requests.size)
                assertEquals(listOf("0", "100"), collectionRequests.map { it.query("start") })
                assertEquals(0L, h.dao.getSyncState()?.lastCollectionVersion)
                assertEquals(11L, h.dao.getSyncState()?.libraryVersion)
                assertEquals(11L, outcome.toVersion)
                assertEquals(100, h.dao.collections.size)
                val incompleteDiagnostics = SafeCrashRecorder.getRecentNonFatals().filter {
                    it.contains("zotero_collections_pagination_incomplete")
                }
                assertEquals(1, incompleteDiagnostics.size)
                val diagnostic = incompleteDiagnostics.single()
                assertTrue(diagnostic.contains("collection pagination incomplete: EMPTY_PAGE_DRIFT"))
                assertFalse(diagnostic.contains("C1"))
                assertFalse(diagnostic.contains("users/"))
            }
        } finally {
            h.close()
            SafeCrashRecorder.clearRecentNonFatalsForTest()
        }
    }
}
