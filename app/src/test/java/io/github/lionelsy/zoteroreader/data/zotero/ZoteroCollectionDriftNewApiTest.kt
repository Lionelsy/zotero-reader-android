package io.github.lionelsy.zoteroreader.data.zotero

import io.github.lionelsy.zoteroreader.data.db.SyncStateEntity
import io.github.lionelsy.zoteroreader.domain.SyncStage
import io.github.lionelsy.zoteroreader.util.SafeCrashRecorder
import kotlinx.coroutines.runBlocking
import okhttp3.mockwebserver.Dispatcher
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.RecordedRequest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.concurrent.CopyOnWriteArrayList

/**
 * New-API collection-drift tests (H1-02, DESIGN-A §5.4 D15/D19).
 *
 * Both methods are red-newapi: they reference `ZoteroSyncRepository.maxCollectionPages` and
 * `FakeLibraryDao.failNextGetSyncStateWith`, which do not exist at baseline 061136c, so the file
 * intentionally fails to compile there. Both methods are ordinary red tests (no guard methods).
 * Helpers are privately duplicated in this file and do not reuse another test class's private
 * members.
 */
class ZoteroCollectionDriftNewApiTest {

    @Test
    fun pageCapTruncationUsesInjectedMaxCollectionPages() {
        val h = SyncTestHarness()
        h.setUpCredentials()
        try {
            runBlocking {
                val repo = h.failFastRepository()
                assertEquals(1000, repo.maxCollectionPages)
                repo.maxCollectionPages = 2
                val dispatcher = DriftNewApiRecordingDispatcher { request ->
                    when {
                        request.path().endsWith("/collections") -> when (request.query("start")) {
                            "0" -> collectionPage(40, 300, (1..100).map { "C$it" })
                            "100" -> collectionPage(40, 300, (101..200).map { "C$it" })
                            else -> MockResponse().setResponseCode(400)
                                .setBody("unexpected collection start=${request.query("start")}")
                        }
                        else -> nonCollectionResponse(request, 40)
                            ?: MockResponse().setResponseCode(400)
                                .setBody("unexpected request: ${request.path()}")
                    }
                }
                h.server.dispatcher = dispatcher

                val result = repo.syncLibraryWithResult(false)
                assertTrue(result.isSuccess)

                val collectionStarts = dispatcher.requests
                    .filter { it.path().endsWith("/collections") }
                    .map { it.query("start") }
                assertEquals(listOf("0", "100"), collectionStarts)
                assertEquals(2, collectionStarts.size)
                assertTrue(collectionStarts.none { it == "200" })
                assertEquals(4, dispatcher.requests.size)
                assertEquals(0L, h.dao.getSyncState()?.lastCollectionVersion)
                assertEquals(200, h.dao.collections.size)
                assertFalse(h.dao.collections.containsKey("C201"))
                assertTrue((201..300).none { h.dao.collections.containsKey("C$it") })
            }
        } finally {
            h.close()
            SafeCrashRecorder.clearRecentNonFatalsForTest()
        }
    }

    @Test
    fun existingStateReadFailureUsesPersistedCollectionFloor() {
        val h = SyncTestHarness()
        h.setUpCredentials()
        try {
            runBlocking {
                h.dao.upsertSyncState(
                    SyncStateEntity(
                        id = SyncStateEntity.SINGLETON_ID,
                        libraryVersion = 25L,
                        lastCollectionVersion = 25L,
                        lastSyncTimestamp = 1_741_000_000_000L,
                        totalItemsSynced = 0
                    )
                )
                h.dao.failNextGetSyncStateWith = java.io.IOException("simulated read failure")
                val repo = h.failFastRepository()
                val keys100 = (1..100).map { "C$it" }
                val dispatcher = DriftNewApiRecordingDispatcher { request ->
                    when {
                        request.path().endsWith("/collections") -> when (request.query("start")) {
                            "0" -> collectionPage(11, 101, keys100)
                            "100" -> MockResponse().setResponseCode(200)
                                .addHeader("Last-Modified-Version", "12")
                                .addHeader("Total-Results", "100")
                                .setBody("[]")
                            else -> MockResponse().setResponseCode(400)
                                .setBody("unexpected collection start=${request.query("start")}")
                        }
                        else -> nonCollectionResponse(request, 12)
                            ?: MockResponse().setResponseCode(400)
                                .setBody("unexpected request: ${request.path()}")
                    }
                }
                h.server.dispatcher = dispatcher

                val result = repo.syncLibraryWithResult(false)
                assertTrue(result.isSuccess)
                val outcome = result.getOrThrow()

                val collectionStarts = dispatcher.requests
                    .filter { it.path().endsWith("/collections") }
                    .map { it.query("start") }
                assertEquals(listOf("0", "100"), collectionStarts)
                assertEquals(2, collectionStarts.size)
                assertEquals(4, dispatcher.requests.size)
                assertEquals(25L, h.dao.getSyncState()?.lastCollectionVersion)
                assertEquals(25L, h.dao.getSyncState()?.libraryVersion)
                assertEquals(100, h.dao.collections.size)
                assertEquals(12L, outcome.toVersion)
                assertEquals(SyncStage.COMPLETED, repo.syncProgress.value.stage)
                assertNull(h.dao.getSyncState()?.lastError)
            }
        } finally {
            h.close()
            SafeCrashRecorder.clearRecentNonFatalsForTest()
        }
    }
}

private fun collectionJson(key: String, version: Int) =
    """{"key":"$key","version":$version,"data":{"key":"$key","name":"Collection $key"}}"""

private fun collectionPage(version: Int, total: Int?, keys: List<String>, keyVersion: Int = 1): MockResponse =
    MockResponse().setResponseCode(200)
        .addHeader("Last-Modified-Version", version.toString())
        .apply { if (total != null) addHeader("Total-Results", total.toString()) }
        .setBody(keys.joinToString(prefix = "[", postfix = "]") { collectionJson(it, keyVersion) })

private class DriftNewApiRecordingDispatcher(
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
private fun nonCollectionResponse(request: RecordedRequest, lmv: Int, deletedBody: String = """{"collections":[],"items":[]}"""): MockResponse? = when {
    request.path().endsWith("/deleted") -> jsonResponse(lmv, deletedBody)
    request.path().endsWith("/items") && request.query("format") == "versions" -> jsonResponse(lmv, "{}")
    else -> null
}
