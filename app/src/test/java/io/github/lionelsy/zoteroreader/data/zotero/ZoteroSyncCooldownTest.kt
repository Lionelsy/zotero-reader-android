package io.github.lionelsy.zoteroreader.data.zotero

import io.github.lionelsy.zoteroreader.R
import io.github.lionelsy.zoteroreader.domain.SyncProgress
import io.github.lionelsy.zoteroreader.domain.SyncStage
import io.github.lionelsy.zoteroreader.util.SafeCrashRecorder
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.collect
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.withTimeoutOrNull
import okhttp3.Interceptor
import okhttp3.MediaType
import okhttp3.OkHttpClient
import okhttp3.Response
import okhttp3.ResponseBody
import okhttp3.mockwebserver.Dispatcher
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.RecordedRequest
import okio.Buffer
import okio.BufferedSource
import okio.ForwardingSource
import okio.buffer
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger

/**
 * H1-03 cooldown tests (DESIGN-A §5.5.1), staging tier `red-existing`.
 *
 * Baseline-compilable: only symbols from 061136c are referenced. 21 methods = 17 baseline-red
 * tests (T1–T11, T15, T18–T20, T22, T23) + 4 [GREEN_GUARD] methods (T13, T14, T21, T24),
 * per DESIGN-A §5.5.1 and W1-FREEZE §3.
 */

private const val KEY_JSON = """{"key":"RO_KEY","userID":123456,"username":"tester","access":{"user":{"library":true,"write":false}}}"""

private fun keys(n: Int, prefix: String = "K"): List<String> =
    (0 until n).map { prefix + it.toString().padStart(4, '0') }

private fun versionMap(n: Int): Map<String, Long> =
    (0 until n).associate { "K" + it.toString().padStart(4, '0') to (it + 1).toLong() }

private fun topResponse(version: Int, total: Int, items: List<Pair<String, Int>>): MockResponse =
    MockResponse().setResponseCode(200)
        .addHeader("Last-Modified-Version", version.toString())
        .addHeader("Total-Results", total.toString())
        .setBody(batchBody(items))

private fun itemBatchResponse(request: RecordedRequest, versionOf: Map<String, Long>): MockResponse {
    val requested = request.requestUrl?.queryParameter("itemKey").orEmpty().split(",").filter { it.isNotBlank() }
    return jsonResponse(
        versionOf.values.maxOrNull()?.toInt() ?: 1,
        batchBody(requested.map { it to versionOf.getValue(it).toInt() })
    )
}

private fun failedRateLimit(h: SyncTestHarness): String = h.strings.format(
    R.string.data_zotero_sync_failed,
    h.strings[R.string.data_zotero_sync_http_rate_limited]
)

private class CooldownRecordingDispatcher(
    private val handler: (RecordedRequest) -> MockResponse
) : Dispatcher() {
    val requests = CopyOnWriteArrayList<RecordedRequest>()

    override fun dispatch(request: RecordedRequest): MockResponse {
        requests.add(request)
        return handler(request)
    }
}

private fun RecordedRequest.path(): String = requestUrl?.encodedPath.orEmpty()

private val CooldownRecordingDispatcher.keysRequests: Int
    get() = requests.count { it.requestUrl?.encodedPath?.endsWith("/keys/current") == true }

private fun detailRequests(requests: List<RecordedRequest>): List<RecordedRequest> =
    requests.filter { it.requestUrl?.queryParameter("itemKey") != null }

private fun topRequests(requests: List<RecordedRequest>): List<RecordedRequest> =
    requests.filter { it.path().endsWith("/items/top") }

private fun clientWith(interceptor: Interceptor): OkHttpClient =
    OkHttpClient.Builder().retryOnConnectionFailure(false).addInterceptor(interceptor).build()

private class OomOnSecondTopPageInterceptor : Interceptor {
    override fun intercept(chain: Interceptor.Chain): Response {
        val request = chain.request()
        val response = chain.proceed(request)
        val url = request.url
        if (url.encodedPath.endsWith("/items/top") && url.queryParameter("start") == "100") {
            val original = response.body ?: return response
            return response.newBuilder().body(OomOnFirstReadBody(original)).build()
        }
        return response
    }
}

private class OomOnFirstReadBody(
    private val original: ResponseBody
) : ResponseBody() {
    override fun contentType(): MediaType? = original.contentType()

    override fun contentLength(): Long = original.contentLength()

    override fun source(): BufferedSource {
        val failing = object : ForwardingSource(original.source()) {
            private var oomThrown = false

            override fun read(sink: Buffer, byteCount: Long): Long {
                if (!oomThrown) {
                    oomThrown = true
                    throw OutOfMemoryError("simulated OOM")
                }
                return super.read(sink, byteCount)
            }
        }
        return failing.buffer()
    }

    override fun close() {
        original.close()
    }
}

private class AssertionOnFirstTopPageInterceptor : Interceptor {
    override fun intercept(chain: Interceptor.Chain): Response {
        val request = chain.request()
        val response = chain.proceed(request)
        val url = request.url
        if (url.encodedPath.endsWith("/items/top") && url.queryParameter("start") == "0") {
            val original = response.body ?: return response
            return response.newBuilder().body(AssertionOnFirstReadBody(original)).build()
        }
        return response
    }
}

private class AssertionOnFirstReadBody(
    private val original: ResponseBody
) : ResponseBody() {
    override fun contentType(): MediaType? = original.contentType()

    override fun contentLength(): Long = original.contentLength()

    override fun source(): BufferedSource {
        val failing = object : ForwardingSource(original.source()) {
            private var assertionThrown = false

            override fun read(sink: Buffer, byteCount: Long): Long {
                if (!assertionThrown) {
                    assertionThrown = true
                    throw AssertionError("simulated assertion")
                }
                return super.read(sink, byteCount)
            }
        }
        return failing.buffer()
    }

    override fun close() {
        original.close()
    }
}

class ZoteroSyncCooldownTest {

    @Test
    fun healthCooldownProbe() {
        val h = SyncTestHarness()
        try {
            h.setUpCredentials()
            SafeCrashRecorder.clearRecentNonFatalsForTest()
            runBlocking {
                val versionOf = versionMap(500)
                val repo = h.newRepository(
                    topFirstEnabled = true,
                    retryPolicy = SyncRetryPolicy(
                        maxRetries = 0,
                        minDelayMs = 1L,
                        baseDelayMs = 1L,
                        maxDelayMs = 5L,
                        minRequestIntervalMs = 0L
                    )
                )
                var fakeNanos = 0L
                repo.nanoTime = { fakeNanos }
                val recovering = AtomicBoolean(false)
                val dispatcher = CooldownRecordingDispatcher { request ->
                    val url = request.requestUrl
                    val path = url?.encodedPath.orEmpty()
                    when {
                        path.endsWith("/collections") -> jsonResponse(500, "[]")
                        path.endsWith("/deleted") -> emptyDeletedResponse(500)
                        path.endsWith("/items") && url?.queryParameter("format") == "versions" ->
                            jsonResponse(500, versionsBody(versionOf))
                        path.endsWith("/items/top") -> if (!recovering.get()) {
                            MockResponse().setResponseCode(429)
                                .addHeader("Retry-After", "120")
                                .setBody("too long")
                        } else {
                            topResponse(500, 0, emptyList())
                        }
                        path.endsWith("/items") -> itemBatchResponse(request, versionOf)
                        else -> MockResponse().setResponseCode(400).setBody("unexpected request: ${request.path}")
                    }
                }
                h.server.dispatcher = dispatcher

                val first = repo.syncLibraryWithResult(false)
                assertTrue("probe first run must fail on the 429: $first", first.isFailure)
                assertEquals(4, dispatcher.requests.size)
                assertEquals("/users/123456/collections", dispatcher.requests[0].path())
                assertEquals("/users/123456/deleted", dispatcher.requests[1].path())
                assertEquals("/users/123456/items", dispatcher.requests[2].path())
                assertEquals("versions", dispatcher.requests[2].requestUrl?.queryParameter("format"))
                assertTrue(dispatcher.requests[3].path().endsWith("/items/top"))
                assertEquals("0", dispatcher.requests[3].requestUrl?.queryParameter("start"))
                assertTrue(detailRequests(dispatcher.requests).isEmpty())
                val firstProgress = repo.syncProgress.value
                assertEquals(SyncStage.ERROR, firstProgress.stage)
                assertFalse(firstProgress.isRunning)
                assertEquals(failedRateLimit(h), firstProgress.message)
                assertEquals(failedRateLimit(h), firstProgress.errorMessage)
                assertEquals(
                    h.strings[R.string.data_zotero_sync_http_rate_limited],
                    h.dao.getSyncState()?.lastError
                )
                assertTrue(h.dao.items.isEmpty())
                assertEquals(0L, h.dao.getSyncState()?.libraryVersion)
                assertTrue(
                    "top 429 must propagate with no zotero_top_first diagnostic",
                    SafeCrashRecorder.getRecentNonFatals().none { it.contains("zotero_top_first") }
                )

                fakeNanos += 30_000_000_000L
                val second = repo.syncLibraryWithResult(false)
                assertTrue("cooldown run must fail: $second", second.isFailure)
                assertEquals(4, dispatcher.requests.size)
                val remaining90 = h.strings.format(
                    R.string.data_zotero_sync_failed,
                    h.strings.plural(R.plurals.data_zotero_sync_cooldown_remaining, 90, 90)
                )
                assertEquals(remaining90, second.exceptionOrNull()?.message)
                assertEquals(remaining90, repo.syncProgress.value.message)
                assertEquals(
                    h.strings[R.string.data_zotero_sync_http_rate_limited],
                    h.dao.getSyncState()?.lastError
                )

                fakeNanos += 100_000_000_000L
                recovering.set(true)
                val third = repo.syncLibraryWithResult(false)
                assertTrue("recovery run must succeed: ${third.exceptionOrNull()}", third.isSuccess)
                val outcome = third.getOrThrow()
                assertEquals(14, dispatcher.requests.size - 4)
                assertEquals(18, dispatcher.requests.size)
                assertEquals(500, h.dao.items.size)
                assertEquals(500L, outcome.toVersion)
                assertEquals(500L, h.dao.getSyncState()?.libraryVersion)
                assertEquals(2, topRequests(dispatcher.requests).size)
                assertEquals(10, detailRequests(dispatcher.requests).size)
                val recoveryRequests = dispatcher.requests.drop(4)
                assertEquals(1, recoveryRequests.count { it.path().endsWith("/collections") })
                assertEquals(1, recoveryRequests.count { it.path().endsWith("/deleted") })
                assertEquals(1, recoveryRequests.count {
                    it.path().endsWith("/items") && it.requestUrl?.queryParameter("format") == "versions"
                })
                assertEquals(1, topRequests(recoveryRequests).size)
                assertEquals(10, detailRequests(recoveryRequests).size)
                assertTrue(detailRequests(recoveryRequests).all {
                    it.requestUrl?.queryParameter("itemKey").orEmpty().split(",").size == 50
                })
            }
        } finally {
            h.close()
            SafeCrashRecorder.clearRecentNonFatalsForTest()
        }
    }

    @Test
    fun longCooldownRemembersBeyondCeilingAndBlocksSyncAndVerify() {
        val h = SyncTestHarness()
        try {
            h.setUpCredentials()
            runBlocking {
                val repo = h.newRepository(
                    retryPolicy = SyncRetryPolicy(
                        maxRetries = 0,
                        minDelayMs = 1L,
                        baseDelayMs = 1L,
                        maxDelayMs = 5L,
                        minRequestIntervalMs = 0L,
                        maxServerHintSeconds = 5L
                    )
                )
                var fakeNanos = 0L
                repo.nanoTime = { fakeNanos }
                val dispatcher = CooldownRecordingDispatcher { request ->
                    val path = request.requestUrl?.encodedPath.orEmpty()
                    when {
                        path.endsWith("/collections") ->
                            MockResponse().setResponseCode(200).addHeader("Backoff", "120").setBody("[]")
                        path.endsWith("/keys/current") ->
                            MockResponse().setResponseCode(200).setBody(KEY_JSON)
                        else -> MockResponse().setResponseCode(400).setBody("unexpected request: ${request.path}")
                    }
                }
                h.server.dispatcher = dispatcher

                val first = repo.syncLibraryWithResult(false)
                assertTrue("first sync must fail fast on the long Backoff: $first", first.isFailure)
                assertEquals(1, dispatcher.requests.size)
                val tooLong = h.strings[R.string.data_zotero_sync_cooldown_too_long]
                val failedTooLong = h.strings.format(R.string.data_zotero_sync_failed, tooLong)
                assertEquals(failedTooLong, first.exceptionOrNull()?.message)
                assertEquals(failedTooLong, repo.syncProgress.value.message)
                assertEquals(tooLong, h.dao.getSyncState()?.lastError)

                fakeNanos += 30_000_000_000L
                val second = repo.syncLibraryWithResult(false)
                assertTrue("second sync must stay blocked during the cooldown: $second", second.isFailure)
                assertEquals(1, dispatcher.requests.size)
                val remaining90 = h.strings.format(
                    R.string.data_zotero_sync_failed,
                    h.strings.plural(R.plurals.data_zotero_sync_cooldown_remaining, 90, 90)
                )
                assertEquals(remaining90, second.exceptionOrNull()?.message)
                assertEquals(remaining90, repo.syncProgress.value.message)
                assertEquals(tooLong, h.dao.getSyncState()?.lastError)

                val verify = repo.verifyApiKey("RO_KEY")
                assertTrue("verify must be blocked by the remembered cooldown: $verify", verify.isFailure)
                assertEquals(1, dispatcher.requests.size)
                assertEquals(0, dispatcher.keysRequests)
                val bare90 = h.strings.plural(R.plurals.data_zotero_sync_cooldown_remaining, 90, 90)
                assertEquals(bare90, verify.exceptionOrNull()?.message)
                val progress = repo.syncProgress.value
                assertEquals(SyncStage.ERROR, progress.stage)
                assertFalse(progress.isRunning)
                assertEquals(bare90, progress.message)
                assertEquals(bare90, progress.errorMessage)
                assertFalse("verify message must not leak the API key", progress.message.contains("RO_KEY"))
                assertEquals(tooLong, h.dao.getSyncState()?.lastError)
            }
        } finally {
            h.close()
            SafeCrashRecorder.clearRecentNonFatalsForTest()
        }
    }

    @Test
    fun longCooldownSubSecondRemainderStillBlocksVerify() {
        val h = SyncTestHarness()
        try {
            h.setUpCredentials()
            runBlocking {
                val repo = h.newRepository(
                    retryPolicy = SyncRetryPolicy(
                        maxRetries = 0,
                        minDelayMs = 1L,
                        baseDelayMs = 1L,
                        maxDelayMs = 5L,
                        minRequestIntervalMs = 0L,
                        maxServerHintSeconds = 5L
                    )
                )
                var fakeNanos = 0L
                repo.nanoTime = { fakeNanos }
                val dispatcher = CooldownRecordingDispatcher { request ->
                    val path = request.requestUrl?.encodedPath.orEmpty()
                    when {
                        path.endsWith("/collections") ->
                            MockResponse().setResponseCode(200).addHeader("Backoff", "120").setBody("[]")
                        path.endsWith("/keys/current") ->
                            MockResponse().setResponseCode(200).setBody(KEY_JSON)
                        else -> MockResponse().setResponseCode(400).setBody("unexpected request: ${request.path}")
                    }
                }
                h.server.dispatcher = dispatcher

                val first = repo.syncLibraryWithResult(false)
                assertTrue("first sync must fail fast on the long Backoff: $first", first.isFailure)
                assertEquals(1, dispatcher.requests.size)
                val tooLong = h.strings[R.string.data_zotero_sync_cooldown_too_long]
                assertEquals(tooLong, h.dao.getSyncState()?.lastError)

                fakeNanos = 119_500_000_000L
                val verify = repo.verifyApiKey("SUB_KEY")
                assertTrue("verify must still be blocked with 0.5s left: $verify", verify.isFailure)
                assertEquals(1, dispatcher.requests.size)
                assertEquals(0, dispatcher.keysRequests)
                val bareOne = h.strings.plural(R.plurals.data_zotero_sync_cooldown_remaining, 1, 1)
                assertEquals(bareOne, verify.exceptionOrNull()?.message)
                val progress = repo.syncProgress.value
                assertEquals(SyncStage.ERROR, progress.stage)
                assertEquals(bareOne, progress.message)
                assertEquals(bareOne, progress.errorMessage)
                assertFalse("verify message must not leak SUB_KEY", progress.message.contains("SUB_KEY"))
                assertEquals(tooLong, h.dao.getSyncState()?.lastError)
            }
        } finally {
            h.close()
            SafeCrashRecorder.clearRecentNonFatalsForTest()
        }
    }

    @Test
    fun topRateLimitedRetriesExhaustedPropagatesWithoutFallback() {
        val h = SyncTestHarness()
        try {
            h.setUpCredentials()
            SafeCrashRecorder.clearRecentNonFatalsForTest()
            runBlocking {
                val versionOf = versionMap(500)
                val repo = h.failFastRepository(topFirstEnabled = true)
                val dispatcher = CooldownRecordingDispatcher { request ->
                    val url = request.requestUrl
                    val path = url?.encodedPath.orEmpty()
                    when {
                        path.endsWith("/collections") -> jsonResponse(500, "[]")
                        path.endsWith("/deleted") -> emptyDeletedResponse(500)
                        path.endsWith("/items") && url?.queryParameter("format") == "versions" ->
                            jsonResponse(500, versionsBody(versionOf))
                        path.endsWith("/items/top") ->
                            MockResponse().setResponseCode(429).addHeader("Retry-After", "1").setBody("slow")
                        path.endsWith("/items") -> itemBatchResponse(request, versionOf)
                        else -> MockResponse().setResponseCode(400).setBody("unexpected request: ${request.path}")
                    }
                }
                h.server.dispatcher = dispatcher

                val result = repo.syncLibraryWithResult(false)
                assertTrue("terminal 429 on /items/top must fail the run: $result", result.isFailure)
                assertEquals(4, dispatcher.requests.size)
                assertTrue(detailRequests(dispatcher.requests).isEmpty())
                assertTrue(dispatcher.requests[3].path().endsWith("/items/top"))
                val progress = repo.syncProgress.value
                assertEquals(SyncStage.ERROR, progress.stage)
                assertEquals(failedRateLimit(h), progress.message)
                assertEquals(failedRateLimit(h), progress.errorMessage)
                assertEquals(
                    h.strings[R.string.data_zotero_sync_http_rate_limited],
                    h.dao.getSyncState()?.lastError
                )
                assertTrue(h.dao.items.isEmpty())
                assertEquals(0L, h.dao.getSyncState()?.libraryVersion)
                assertTrue(
                    "propagating 429 must not record zotero_top_first",
                    SafeCrashRecorder.getRecentNonFatals().none { it.contains("zotero_top_first") }
                )
            }
        } finally {
            h.close()
            SafeCrashRecorder.clearRecentNonFatalsForTest()
        }
    }

    @Test
    fun topServerHintTooLongPropagatesWithoutFallback() {
        val h = SyncTestHarness()
        try {
            h.setUpCredentials()
            SafeCrashRecorder.clearRecentNonFatalsForTest()
            runBlocking {
                val versionOf = versionMap(500)
                val repo = h.failFastRepository(topFirstEnabled = true)
                var fakeNanos = 0L
                repo.nanoTime = { fakeNanos }
                val dispatcher = CooldownRecordingDispatcher { request ->
                    val url = request.requestUrl
                    val path = url?.encodedPath.orEmpty()
                    when {
                        path.endsWith("/collections") -> jsonResponse(500, "[]")
                        path.endsWith("/deleted") -> emptyDeletedResponse(500)
                        path.endsWith("/items") && url?.queryParameter("format") == "versions" ->
                            jsonResponse(500, versionsBody(versionOf))
                        path.endsWith("/items/top") ->
                            MockResponse().setResponseCode(503).addHeader("Backoff", "120").setBody("too long")
                        path.endsWith("/items") -> itemBatchResponse(request, versionOf)
                        else -> MockResponse().setResponseCode(400).setBody("unexpected request: ${request.path}")
                    }
                }
                h.server.dispatcher = dispatcher

                val first = repo.syncLibraryWithResult(false)
                assertTrue("503 with a too-long Backoff on /items/top must fail: $first", first.isFailure)
                assertEquals(4, dispatcher.requests.size)
                assertTrue(detailRequests(dispatcher.requests).isEmpty())
                val serverUnavailable = h.strings[R.string.data_zotero_sync_http_server_unavailable]
                val failedUnavailable = h.strings.format(R.string.data_zotero_sync_failed, serverUnavailable)
                assertEquals(failedUnavailable, repo.syncProgress.value.message)
                assertEquals(failedUnavailable, first.exceptionOrNull()?.message)
                assertEquals(serverUnavailable, h.dao.getSyncState()?.lastError)
                assertTrue(h.dao.items.isEmpty())
                assertEquals(0L, h.dao.getSyncState()?.libraryVersion)
                assertTrue(
                    "propagating hint-too-long must not record zotero_top_first",
                    SafeCrashRecorder.getRecentNonFatals().none { it.contains("zotero_top_first") }
                )

                fakeNanos += 30_000_000_000L
                val second = repo.syncLibraryWithResult(false)
                assertTrue("next run inside the cooldown must fail: $second", second.isFailure)
                assertEquals(4, dispatcher.requests.size)
                val remaining90 = h.strings.format(
                    R.string.data_zotero_sync_failed,
                    h.strings.plural(R.plurals.data_zotero_sync_cooldown_remaining, 90, 90)
                )
                assertEquals(remaining90, second.exceptionOrNull()?.message)
                assertEquals(remaining90, repo.syncProgress.value.message)
                assertEquals(serverUnavailable, h.dao.getSyncState()?.lastError)
            }
        } finally {
            h.close()
            SafeCrashRecorder.clearRecentNonFatalsForTest()
        }
    }

    @Test
    fun notModified304LongBackoffFailsRunInsteadOfNotModified() {
        val h = SyncTestHarness()
        try {
            h.setUpCredentials()
            runBlocking {
                val repo = h.failFastRepository()
                var fakeNanos = 0L
                repo.nanoTime = { fakeNanos }
                val dispatcher = CooldownRecordingDispatcher { request ->
                    val url = request.requestUrl
                    val path = url?.encodedPath.orEmpty()
                    when {
                        path.endsWith("/collections") -> jsonResponse(10, "[]")
                        path.endsWith("/deleted") -> emptyDeletedResponse(10)
                        path.endsWith("/items") && url?.queryParameter("format") == "versions" ->
                            MockResponse()
                                .setResponseCode(304)
                                .addHeader("Last-Modified-Version", "10")
                                .addHeader("Backoff", "120")
                        else -> MockResponse().setResponseCode(400).setBody("unexpected request: ${request.path}")
                    }
                }
                h.server.dispatcher = dispatcher

                val first = repo.syncLibraryWithResult(false)
                assertTrue("304 with a too-long Backoff must fail, not look not-modified: $first", first.isFailure)
                assertEquals(3, dispatcher.requests.size)
                val tooLong = h.strings[R.string.data_zotero_sync_cooldown_too_long]
                val failedTooLong = h.strings.format(R.string.data_zotero_sync_failed, tooLong)
                assertEquals(failedTooLong, first.exceptionOrNull()?.message)
                assertEquals(failedTooLong, repo.syncProgress.value.message)
                assertEquals(tooLong, h.dao.getSyncState()?.lastError)
                assertTrue(h.dao.items.isEmpty())

                val second = repo.syncLibraryWithResult(false)
                assertTrue("next run at the same instant must fail during cooldown: $second", second.isFailure)
                assertEquals(3, dispatcher.requests.size)
                val remaining120 = h.strings.format(
                    R.string.data_zotero_sync_failed,
                    h.strings.plural(R.plurals.data_zotero_sync_cooldown_remaining, 120, 120)
                )
                assertEquals(remaining120, second.exceptionOrNull()?.message)
                assertEquals(remaining120, repo.syncProgress.value.message)
            }
        } finally {
            h.close()
            SafeCrashRecorder.clearRecentNonFatalsForTest()
        }
    }

    @Test
    fun notModified304ShortBackoffIsHonoredBeforeNextRequest() {
        val h = SyncTestHarness()
        try {
            h.setUpCredentials()
            runBlocking {
                val repo = h.failFastRepository()
                val dispatcher = CooldownRecordingDispatcher { request ->
                    val url = request.requestUrl
                    val path = url?.encodedPath.orEmpty()
                    when {
                        path.endsWith("/collections") -> MockResponse()
                            .setResponseCode(304)
                            .addHeader("Last-Modified-Version", "33")
                            .addHeader("Backoff", "1")
                        path.endsWith("/deleted") -> emptyDeletedResponse(33)
                        path.endsWith("/items") && url?.queryParameter("format") == "versions" ->
                            jsonResponse(33, "{}")
                        else -> MockResponse().setResponseCode(400).setBody("unexpected request: ${request.path}")
                    }
                }
                h.server.dispatcher = dispatcher

                val startedAtNanos = System.nanoTime()
                val result = repo.syncLibraryWithResult(false)
                val elapsedMs = (System.nanoTime() - startedAtNanos) / 1_000_000L
                assertTrue("304 with a short Backoff must still finish the sync: ${result.exceptionOrNull()}", result.isSuccess)
                assertEquals(3, dispatcher.requests.size)
                assertEquals(33L, h.dao.getSyncState()?.lastCollectionVersion)
                assertEquals(33L, result.getOrThrow().toVersion)
                assertTrue(
                    "304 short Backoff must delay the next request once (elapsed ${elapsedMs}ms)",
                    elapsedMs >= 900L && elapsedMs < 1800L
                )
            }
        } finally {
            h.close()
            SafeCrashRecorder.clearRecentNonFatalsForTest()
        }
    }

    @Test
    fun verifyAfterTop429LongCooldownMakesZeroRequestsAndErrorProgress() {
        val h = SyncTestHarness()
        try {
            h.setUpCredentials()
            runBlocking {
                val versionOf = versionMap(500)
                val repo = h.failFastRepository(topFirstEnabled = true)
                var fakeNanos = 0L
                repo.nanoTime = { fakeNanos }
                val dispatcher = CooldownRecordingDispatcher { request ->
                    val url = request.requestUrl
                    val path = url?.encodedPath.orEmpty()
                    when {
                        path.endsWith("/collections") -> jsonResponse(500, "[]")
                        path.endsWith("/deleted") -> emptyDeletedResponse(500)
                        path.endsWith("/items") && url?.queryParameter("format") == "versions" ->
                            jsonResponse(500, versionsBody(versionOf))
                        path.endsWith("/items/top") ->
                            MockResponse().setResponseCode(429).addHeader("Retry-After", "120").setBody("too long")
                        path.endsWith("/keys/current") ->
                            MockResponse().setResponseCode(200).setBody(KEY_JSON)
                        path.endsWith("/items") -> itemBatchResponse(request, versionOf)
                        else -> MockResponse().setResponseCode(400).setBody("unexpected request: ${request.path}")
                    }
                }
                h.server.dispatcher = dispatcher

                val first = repo.syncLibraryWithResult(false)
                assertTrue("first run must fail on the 429: $first", first.isFailure)
                assertEquals(4, dispatcher.requests.size)

                val verify = repo.verifyApiKey("RO_KEY")
                assertTrue("verify must make zero requests during the cooldown: $verify", verify.isFailure)
                assertEquals(4, h.server.requestCount)
                assertEquals(0, dispatcher.keysRequests)
                val bare120 = h.strings.plural(R.plurals.data_zotero_sync_cooldown_remaining, 120, 120)
                assertEquals(bare120, verify.exceptionOrNull()?.message)
                val progress = repo.syncProgress.value
                assertEquals(SyncStage.ERROR, progress.stage)
                assertFalse(progress.isRunning)
                assertEquals(bare120, progress.message)
                assertEquals(bare120, progress.errorMessage)
                assertFalse("verify message must not leak RO_KEY", progress.message.contains("RO_KEY"))
                assertEquals(
                    h.strings[R.string.data_zotero_sync_http_rate_limited],
                    h.dao.getSyncState()?.lastError
                )
            }
        } finally {
            h.close()
            SafeCrashRecorder.clearRecentNonFatalsForTest()
        }
    }

    @Test
    fun terminal429ShortRetryAfterPausesNextRun() {
        val h = SyncTestHarness()
        try {
            h.setUpCredentials()
            runBlocking {
                val versionOf = mapOf("K0000" to 12L)
                val detailCalls = AtomicInteger(0)
                val repo = h.failFastRepository()
                val dispatcher = CooldownRecordingDispatcher { request ->
                    val url = request.requestUrl
                    val path = url?.encodedPath.orEmpty()
                    when {
                        path.endsWith("/collections") -> jsonResponse(12, "[]")
                        path.endsWith("/deleted") -> emptyDeletedResponse(12)
                        path.endsWith("/items") && url?.queryParameter("format") == "versions" ->
                            jsonResponse(12, versionsBody(versionOf))
                        path.endsWith("/items") -> if (detailCalls.incrementAndGet() == 1) {
                            MockResponse().setResponseCode(429).addHeader("Retry-After", "1").setBody("slow")
                        } else {
                            itemBatchResponse(request, versionOf)
                        }
                        else -> MockResponse().setResponseCode(400).setBody("unexpected request: ${request.path}")
                    }
                }
                h.server.dispatcher = dispatcher

                val first = repo.syncLibraryWithResult(false)
                assertTrue("first run must fail on the terminal 429: $first", first.isFailure)
                assertEquals(4, dispatcher.requests.size)
                assertEquals(
                    h.strings[R.string.data_zotero_sync_http_rate_limited],
                    h.dao.getSyncState()?.lastError
                )
                assertTrue(h.dao.items.isEmpty())
                assertEquals(failedRateLimit(h), repo.syncProgress.value.message)
                assertEquals(failedRateLimit(h), first.exceptionOrNull()?.message)

                val startedAtNanos = System.nanoTime()
                val second = repo.syncLibraryWithResult(false)
                val elapsed2Ms = (System.nanoTime() - startedAtNanos) / 1_000_000L
                assertTrue("next run must succeed: ${second.exceptionOrNull()}", second.isSuccess)
                assertTrue(
                    "terminal 429 short Retry-After must pause the next run (elapsed ${elapsed2Ms}ms)",
                    elapsed2Ms >= 900L && elapsed2Ms < 2000L
                )
                assertEquals(8, h.server.requestCount)
                assertEquals(setOf("K0000"), h.dao.items.keys)
                assertEquals(12L, h.dao.getSyncState()?.libraryVersion)
            }
        } finally {
            h.close()
            SafeCrashRecorder.clearRecentNonFatalsForTest()
        }
    }

    @Test
    fun terminal503ShortBackoffPausesNextRun() {
        val h = SyncTestHarness()
        try {
            h.setUpCredentials()
            runBlocking {
                val versionOf = mapOf("K0000" to 12L)
                val detailCalls = AtomicInteger(0)
                val repo = h.failFastRepository()
                val dispatcher = CooldownRecordingDispatcher { request ->
                    val url = request.requestUrl
                    val path = url?.encodedPath.orEmpty()
                    when {
                        path.endsWith("/collections") -> jsonResponse(12, "[]")
                        path.endsWith("/deleted") -> emptyDeletedResponse(12)
                        path.endsWith("/items") && url?.queryParameter("format") == "versions" ->
                            jsonResponse(12, versionsBody(versionOf))
                        path.endsWith("/items") -> if (detailCalls.incrementAndGet() == 1) {
                            MockResponse().setResponseCode(503).addHeader("Backoff", "1").setBody("busy")
                        } else {
                            itemBatchResponse(request, versionOf)
                        }
                        else -> MockResponse().setResponseCode(400).setBody("unexpected request: ${request.path}")
                    }
                }
                h.server.dispatcher = dispatcher

                val first = repo.syncLibraryWithResult(false)
                assertTrue("first run must fail on the terminal 503: $first", first.isFailure)
                assertEquals(4, dispatcher.requests.size)
                val serverUnavailable = h.strings[R.string.data_zotero_sync_http_server_unavailable]
                assertEquals(serverUnavailable, h.dao.getSyncState()?.lastError)
                assertEquals(
                    h.strings.format(R.string.data_zotero_sync_failed, serverUnavailable),
                    repo.syncProgress.value.message
                )

                val startedAtNanos = System.nanoTime()
                val second = repo.syncLibraryWithResult(false)
                val elapsed2Ms = (System.nanoTime() - startedAtNanos) / 1_000_000L
                assertTrue("next run must succeed: ${second.exceptionOrNull()}", second.isSuccess)
                assertTrue(
                    "terminal 503 short Backoff must pause the next run (elapsed ${elapsed2Ms}ms)",
                    elapsed2Ms >= 900L && elapsed2Ms < 2000L
                )
                assertEquals(8, h.server.requestCount)
                assertEquals(setOf("K0000"), h.dao.items.keys)
                assertEquals(12L, h.dao.getSyncState()?.libraryVersion)
            }
        } finally {
            h.close()
            SafeCrashRecorder.clearRecentNonFatalsForTest()
        }
    }

    @Test
    fun terminalShortHintPausesNextVerifyEntry() {
        val h = SyncTestHarness()
        try {
            h.setUpCredentials()
            runBlocking {
                val versionOf = mapOf("K0000" to 12L)
                val detailCalls = AtomicInteger(0)
                val repo = h.failFastRepository()
                val dispatcher = CooldownRecordingDispatcher { request ->
                    val url = request.requestUrl
                    val path = url?.encodedPath.orEmpty()
                    when {
                        path.endsWith("/collections") -> jsonResponse(12, "[]")
                        path.endsWith("/deleted") -> emptyDeletedResponse(12)
                        path.endsWith("/items") && url?.queryParameter("format") == "versions" ->
                            jsonResponse(12, versionsBody(versionOf))
                        path.endsWith("/items") -> if (detailCalls.incrementAndGet() == 1) {
                            MockResponse().setResponseCode(429).addHeader("Retry-After", "1").setBody("slow")
                        } else {
                            itemBatchResponse(request, versionOf)
                        }
                        path.endsWith("/keys/current") ->
                            MockResponse().setResponseCode(200).setBody(KEY_JSON)
                        else -> MockResponse().setResponseCode(400).setBody("unexpected request: ${request.path}")
                    }
                }
                h.server.dispatcher = dispatcher

                val first = repo.syncLibraryWithResult(false)
                assertTrue("first run must fail on the terminal 429: $first", first.isFailure)
                assertEquals(4, dispatcher.requests.size)

                val startedVerifyNanos = System.nanoTime()
                val verify = repo.verifyApiKey("RO_KEY")
                val elapsedVerifyMs = (System.nanoTime() - startedVerifyNanos) / 1_000_000L
                assertTrue("verify must succeed after waiting out the short hint: ${verify.exceptionOrNull()}", verify.isSuccess)
                assertEquals(1, dispatcher.keysRequests)
                assertTrue(
                    "terminal short hint must pause the next verify entry (elapsed ${elapsedVerifyMs}ms)",
                    elapsedVerifyMs >= 900L && elapsedVerifyMs < 2000L
                )
                assertEquals(5, h.server.requestCount)
            }
        } finally {
            h.close()
            SafeCrashRecorder.clearRecentNonFatalsForTest()
        }
    }

    // [GREEN_GUARD] T13: retry overlay uses retryAttempt/retryDelaySeconds (cooldownSeconds stays 0).
    @Test
    fun shortRetryAfterRetryOverlayUsesRetryFieldsAndSucceeds() {
        val h = SyncTestHarness()
        try {
            h.setUpCredentials()
            runBlocking {
                val versionOf = mapOf("K0000" to 12L)
                val detailCalls = AtomicInteger(0)
                val repo = h.newRepository(
                    retryPolicy = SyncRetryPolicy(
                        maxRetries = 2,
                        minDelayMs = 1L,
                        baseDelayMs = 1L,
                        maxDelayMs = 5L,
                        minRequestIntervalMs = 0L
                    )
                )
                val dispatcher = CooldownRecordingDispatcher { request ->
                    val url = request.requestUrl
                    val path = url?.encodedPath.orEmpty()
                    when {
                        path.endsWith("/collections") -> jsonResponse(12, "[]")
                        path.endsWith("/deleted") -> emptyDeletedResponse(12)
                        path.endsWith("/items") && url?.queryParameter("format") == "versions" ->
                            jsonResponse(12, versionsBody(versionOf))
                        path.endsWith("/items") -> if (detailCalls.incrementAndGet() == 1) {
                            MockResponse().setResponseCode(429).addHeader("Retry-After", "1").setBody("slow")
                        } else {
                            itemBatchResponse(request, versionOf)
                        }
                        else -> MockResponse().setResponseCode(400).setBody("unexpected request: ${request.path}")
                    }
                }
                h.server.dispatcher = dispatcher
                val seen = CopyOnWriteArrayList<SyncProgress>()
                val collector = launch(Dispatchers.Unconfined) {
                    repo.syncProgress.collect { seen.add(it) }
                }
                try {
                    val startedAtNanos = System.nanoTime()
                    val result = repo.syncLibraryWithResult(false)
                    val elapsedMs = (System.nanoTime() - startedAtNanos) / 1_000_000L
                    assertTrue("expected success: ${result.exceptionOrNull()}", result.isSuccess)
                    assertEquals(5, dispatcher.requests.size)
                    assertTrue(
                        "expected exactly one 1s retry wait (elapsed ${elapsedMs}ms)",
                        elapsedMs >= 900L && elapsedMs < 1800L
                    )
                    val expectedOverlay = h.strings.plural(
                        R.plurals.data_zotero_sync_retry_rate_limited,
                        1,
                        1,
                        1,
                        2
                    )
                    assertTrue(
                        "expected retry overlay with retry fields, got: ${seen.map { it.message }.distinct()}",
                        seen.any {
                            it.retryAttempt == 1 &&
                                it.retryDelaySeconds == 1 &&
                                it.cooldownSeconds == 0 &&
                                it.message == expectedOverlay
                        }
                    )
                    val finalProgress = repo.syncProgress.value
                    assertEquals(SyncStage.COMPLETED, finalProgress.stage)
                    assertEquals(0, finalProgress.retryAttempt)
                    assertEquals(0, finalProgress.cooldownSeconds)
                    assertEquals(setOf("K0000"), h.dao.items.keys)
                    assertEquals(12L, h.dao.getSyncState()?.libraryVersion)
                } finally {
                    collector.cancelAndJoin()
                }
            }
        } finally {
            h.close()
            SafeCrashRecorder.clearRecentNonFatalsForTest()
        }
    }

    // [GREEN_GUARD] T14: 503 Backoff retry overlay uses retry fields and succeeds.
    @Test
    fun shortBackoffServerBusyOverlayUsesRetryFieldsAndSucceeds() {
        val h = SyncTestHarness()
        try {
            h.setUpCredentials()
            runBlocking {
                val versionOf = mapOf("K0000" to 12L)
                val detailCalls = AtomicInteger(0)
                val repo = h.newRepository(
                    retryPolicy = SyncRetryPolicy(
                        maxRetries = 2,
                        minDelayMs = 1L,
                        baseDelayMs = 1L,
                        maxDelayMs = 5L,
                        minRequestIntervalMs = 0L
                    )
                )
                val dispatcher = CooldownRecordingDispatcher { request ->
                    val url = request.requestUrl
                    val path = url?.encodedPath.orEmpty()
                    when {
                        path.endsWith("/collections") -> jsonResponse(12, "[]")
                        path.endsWith("/deleted") -> emptyDeletedResponse(12)
                        path.endsWith("/items") && url?.queryParameter("format") == "versions" ->
                            jsonResponse(12, versionsBody(versionOf))
                        path.endsWith("/items") -> if (detailCalls.incrementAndGet() == 1) {
                            MockResponse().setResponseCode(503).addHeader("Backoff", "1").setBody("busy")
                        } else {
                            itemBatchResponse(request, versionOf)
                        }
                        else -> MockResponse().setResponseCode(400).setBody("unexpected request: ${request.path}")
                    }
                }
                h.server.dispatcher = dispatcher
                val seen = CopyOnWriteArrayList<SyncProgress>()
                val collector = launch(Dispatchers.Unconfined) {
                    repo.syncProgress.collect { seen.add(it) }
                }
                try {
                    val startedAtNanos = System.nanoTime()
                    val result = repo.syncLibraryWithResult(false)
                    val elapsedMs = (System.nanoTime() - startedAtNanos) / 1_000_000L
                    assertTrue("expected success: ${result.exceptionOrNull()}", result.isSuccess)
                    assertEquals(5, dispatcher.requests.size)
                    assertTrue(
                        "expected exactly one 1s retry wait (elapsed ${elapsedMs}ms)",
                        elapsedMs >= 900L && elapsedMs < 1800L
                    )
                    val expectedOverlay = h.strings.plural(
                        R.plurals.data_zotero_sync_retry_server_busy,
                        1,
                        1,
                        1,
                        2
                    )
                    assertTrue(
                        "expected server-busy retry overlay with retry fields, got: ${seen.map { it.message }.distinct()}",
                        seen.any {
                            it.retryAttempt == 1 &&
                                it.retryDelaySeconds == 1 &&
                                it.cooldownSeconds == 0 &&
                                it.message == expectedOverlay
                        }
                    )
                    val finalProgress = repo.syncProgress.value
                    assertEquals(SyncStage.COMPLETED, finalProgress.stage)
                    assertEquals(0, finalProgress.retryAttempt)
                    assertEquals(0, finalProgress.cooldownSeconds)
                    assertEquals(setOf("K0000"), h.dao.items.keys)
                    assertEquals(12L, h.dao.getSyncState()?.libraryVersion)
                } finally {
                    collector.cancelAndJoin()
                }
            }
        } finally {
            h.close()
            SafeCrashRecorder.clearRecentNonFatalsForTest()
        }
    }

    @Test
    fun shortHintIsNotWaitedTwiceAndReentryHonorsRemainingPause() {
        val h1 = SyncTestHarness()
        val h2 = SyncTestHarness()
        val h3 = SyncTestHarness()
        try {
            h1.setUpCredentials()
            h2.setUpCredentials()
            h3.setUpCredentials()
            runBlocking {
                // Phase A: the short Retry-After consumed by the in-request retry is not waited again.
                val versionOfA = mapOf("K0000" to 10L)
                val detailCallsA = AtomicInteger(0)
                val repoA = h1.newRepository(
                    retryPolicy = SyncRetryPolicy(
                        maxRetries = 1,
                        minDelayMs = 1L,
                        baseDelayMs = 1L,
                        maxDelayMs = 5L,
                        minRequestIntervalMs = 0L
                    )
                )
                repoA.nanoTime = { 0L }
                val dispatcherA = CooldownRecordingDispatcher { request ->
                    val url = request.requestUrl
                    val path = url?.encodedPath.orEmpty()
                    when {
                        path.endsWith("/collections") -> jsonResponse(10, "[]")
                        path.endsWith("/deleted") -> emptyDeletedResponse(10)
                        path.endsWith("/items") && url?.queryParameter("format") == "versions" ->
                            jsonResponse(10, versionsBody(versionOfA))
                        path.endsWith("/items") -> if (detailCallsA.incrementAndGet() == 1) {
                            MockResponse().setResponseCode(429).addHeader("Retry-After", "1").setBody("slow")
                        } else {
                            itemBatchResponse(request, versionOfA)
                        }
                        else -> MockResponse().setResponseCode(400).setBody("unexpected request: ${request.path}")
                    }
                }
                h1.server.dispatcher = dispatcherA

                val startedA = System.nanoTime()
                val resultA = repoA.syncLibraryWithResult(false)
                val elapsedA = (System.nanoTime() - startedA) / 1_000_000L
                assertTrue("phase A must succeed: ${resultA.exceptionOrNull()}", resultA.isSuccess)
                assertEquals(5, dispatcherA.requests.size)
                assertTrue(
                    "phase A must wait the short hint exactly once (elapsed ${elapsedA}ms)",
                    elapsedA >= 900L && elapsedA < 1800L
                )

                // Phase B: cancellation during the retry wait keeps the remaining pause for re-entry.
                val versionOfB = mapOf("K0000" to 12L)
                val detailCallsB = AtomicInteger(0)
                val repoB = h2.newRepository(
                    retryPolicy = SyncRetryPolicy(
                        maxRetries = 2,
                        minDelayMs = 1L,
                        baseDelayMs = 1L,
                        maxDelayMs = 5L,
                        minRequestIntervalMs = 0L
                    )
                )
                var fakeNanosB = 0L
                repoB.nanoTime = { fakeNanosB }
                val dispatcherB = CooldownRecordingDispatcher { request ->
                    val url = request.requestUrl
                    val path = url?.encodedPath.orEmpty()
                    when {
                        path.endsWith("/collections") -> jsonResponse(12, "[]")
                        path.endsWith("/deleted") -> emptyDeletedResponse(12)
                        path.endsWith("/items") && url?.queryParameter("format") == "versions" ->
                            jsonResponse(12, versionsBody(versionOfB))
                        path.endsWith("/items") -> if (detailCallsB.incrementAndGet() == 1) {
                            MockResponse().setResponseCode(429).addHeader("Retry-After", "2").setBody("slow")
                        } else {
                            itemBatchResponse(request, versionOfB)
                        }
                        else -> MockResponse().setResponseCode(400).setBody("unexpected request: ${request.path}")
                    }
                }
                h2.server.dispatcher = dispatcherB

                var firstBReturned: Result<SyncOutcome>? = null
                var firstBThrown: Throwable? = null
                val firstBJob = launch(Dispatchers.IO) {
                    try {
                        firstBReturned = repoB.syncLibraryWithResult(false)
                    } catch (e: Throwable) {
                        firstBThrown = e
                        throw e
                    }
                }
                try {
                    withTimeout(5_000L) {
                        while (repoB.syncProgress.value.retryAttempt < 1) delay(10L)
                    }
                } finally {
                    withTimeout(5_000L) { firstBJob.cancelAndJoin() }
                }
                assertTrue("phase B first job must be cancelled", firstBJob.isCancelled)
                assertTrue(
                    "phase B first job must throw CancellationException, got: $firstBThrown",
                    firstBThrown is CancellationException
                )
                assertNull("a cancelled run must not return a result", firstBReturned)
                assertEquals(4, dispatcherB.requests.size)
                assertEquals(1, detailRequests(dispatcherB.requests).size)

                fakeNanosB = 1_200_000_000L
                val startedB = System.nanoTime()
                val secondB = repoB.syncLibraryWithResult(false)
                val elapsedB = (System.nanoTime() - startedB) / 1_000_000L
                assertTrue("phase B second run must succeed: ${secondB.exceptionOrNull()}", secondB.isSuccess)
                assertTrue(
                    "phase B must honor the remaining ~0.8s pause (elapsed ${elapsedB}ms)",
                    elapsedB >= 600L && elapsedB < 1400L
                )
                assertEquals(8, dispatcherB.requests.size)
                assertEquals(setOf("K0000"), h2.dao.items.keys)
                assertEquals(12L, h2.dao.getSyncState()?.libraryVersion)

                // Phase C: a second cancellation still keeps the pause until its remaining time elapses.
                val versionOfC = mapOf("K0000" to 12L)
                val detailCallsC = AtomicInteger(0)
                val repoC = h3.newRepository(
                    retryPolicy = SyncRetryPolicy(
                        maxRetries = 2,
                        minDelayMs = 1L,
                        baseDelayMs = 1L,
                        maxDelayMs = 5L,
                        minRequestIntervalMs = 0L
                    )
                )
                var fakeNanosC = 0L
                repoC.nanoTime = { fakeNanosC }
                val dispatcherC = CooldownRecordingDispatcher { request ->
                    val url = request.requestUrl
                    val path = url?.encodedPath.orEmpty()
                    when {
                        path.endsWith("/collections") -> jsonResponse(12, "[]")
                        path.endsWith("/deleted") -> emptyDeletedResponse(12)
                        path.endsWith("/items") && url?.queryParameter("format") == "versions" ->
                            jsonResponse(12, versionsBody(versionOfC))
                        path.endsWith("/items") -> if (detailCallsC.incrementAndGet() == 1) {
                            MockResponse().setResponseCode(429).addHeader("Retry-After", "1").setBody("slow")
                        } else {
                            itemBatchResponse(request, versionOfC)
                        }
                        else -> MockResponse().setResponseCode(400).setBody("unexpected request: ${request.path}")
                    }
                }
                h3.server.dispatcher = dispatcherC

                var firstCReturned: Result<SyncOutcome>? = null
                var firstCThrown: Throwable? = null
                val firstCJob = launch(Dispatchers.IO) {
                    try {
                        firstCReturned = repoC.syncLibraryWithResult(false)
                    } catch (e: Throwable) {
                        firstCThrown = e
                        throw e
                    }
                }
                try {
                    withTimeout(5_000L) {
                        while (repoC.syncProgress.value.retryAttempt < 1) delay(10L)
                    }
                } finally {
                    withTimeout(5_000L) { firstCJob.cancelAndJoin() }
                }
                assertTrue("phase C first job must be cancelled", firstCJob.isCancelled)
                assertTrue(
                    "phase C first job must throw CancellationException, got: $firstCThrown",
                    firstCThrown is CancellationException
                )
                assertNull("phase C cancelled run must not return a result", firstCReturned)
                assertEquals(4, dispatcherC.requests.size)

                fakeNanosC = 700_000_000L
                var secondCReturned: Result<SyncOutcome>? = null
                var secondCThrown: Throwable? = null
                val secondCJob = launch(Dispatchers.IO) {
                    try {
                        secondCReturned = repoC.syncLibraryWithResult(false)
                    } catch (e: Throwable) {
                        secondCThrown = e
                        throw e
                    }
                }
                val overlaySeen = withTimeoutOrNull(2_000L) {
                    while (repoC.syncProgress.value.cooldownSeconds < 1) delay(10L)
                }
                try {
                    assertNotNull("phase C second job must reach the cooldown overlay", overlaySeen)
                } finally {
                    withTimeout(5_000L) { secondCJob.cancelAndJoin() }
                }
                assertTrue("phase C second job must be cancelled", secondCJob.isCancelled)
                assertTrue(
                    "phase C second job must throw CancellationException, got: $secondCThrown",
                    secondCThrown is CancellationException
                )
                assertNull("phase C second cancelled run must not return a result", secondCReturned)
                assertEquals(
                    "phase C cancellation must not let another request escape",
                    4,
                    dispatcherC.requests.size
                )

                fakeNanosC = 850_000_000L
                val startedC = System.nanoTime()
                val thirdC = repoC.syncLibraryWithResult(false)
                val elapsedC = (System.nanoTime() - startedC) / 1_000_000L
                assertTrue("phase C third run must succeed: ${thirdC.exceptionOrNull()}", thirdC.isSuccess)
                assertTrue(
                    "phase C must wait only the remaining ~150ms (elapsed ${elapsedC}ms)",
                    elapsedC >= 100L && elapsedC < 700L
                )
                assertEquals(8, dispatcherC.requests.size)
                assertEquals(12L, h3.dao.getSyncState()?.libraryVersion)
            }
        } finally {
            h1.close()
            h2.close()
            h3.close()
            SafeCrashRecorder.clearRecentNonFatalsForTest()
        }
    }

    @Test
    fun topMultiPagePartialPersistencePropagatesAndRecoversAfterCooldown() {
        val h = SyncTestHarness()
        try {
            h.setUpCredentials()
            SafeCrashRecorder.clearRecentNonFatalsForTest()
            runBlocking {
                val keys500 = keys(500)
                val versionOf = versionMap(500)
                val repo = h.newRepository(
                    topFirstEnabled = true,
                    retryPolicy = SyncRetryPolicy(
                        maxRetries = 0,
                        minDelayMs = 1L,
                        baseDelayMs = 1L,
                        maxDelayMs = 5L,
                        minRequestIntervalMs = 0L,
                        maxServerHintSeconds = 5L
                    )
                )
                var fakeNanos = 0L
                repo.nanoTime = { fakeNanos }
                val recovering = AtomicBoolean(false)
                val dispatcher = CooldownRecordingDispatcher { request ->
                    val url = request.requestUrl
                    val path = url?.encodedPath.orEmpty()
                    when {
                        path.endsWith("/collections") -> jsonResponse(500, "[]")
                        path.endsWith("/deleted") -> emptyDeletedResponse(500)
                        path.endsWith("/items") && url?.queryParameter("format") == "versions" ->
                            jsonResponse(500, versionsBody(versionOf))
                        path.endsWith("/items/top") -> {
                            val start = url?.queryParameter("start")
                            when {
                                start == "0" ->
                                    topResponse(500, 500, (0 until 100).map { keys500[it] to (it + 1) })
                                start == "100" && !recovering.get() ->
                                    MockResponse().setResponseCode(429)
                                        .addHeader("Retry-After", "120")
                                        .setBody("slow")
                                else -> MockResponse().setResponseCode(500).setBody("unexpected top page")
                            }
                        }
                        path.endsWith("/items") -> itemBatchResponse(request, versionOf)
                        else -> MockResponse().setResponseCode(400).setBody("unexpected request: ${request.path}")
                    }
                }
                h.server.dispatcher = dispatcher

                val first = repo.syncLibraryWithResult(false)
                assertTrue("multi-page top failure must propagate: $first", first.isFailure)
                assertEquals(5, dispatcher.requests.size)
                assertEquals("/users/123456/collections", dispatcher.requests[0].path())
                assertEquals("/users/123456/deleted", dispatcher.requests[1].path())
                assertEquals("/users/123456/items", dispatcher.requests[2].path())
                assertEquals("versions", dispatcher.requests[2].requestUrl?.queryParameter("format"))
                assertTrue(dispatcher.requests[3].path().endsWith("/items/top"))
                assertEquals("0", dispatcher.requests[3].requestUrl?.queryParameter("start"))
                assertTrue(dispatcher.requests[4].path().endsWith("/items/top"))
                assertEquals("100", dispatcher.requests[4].requestUrl?.queryParameter("start"))
                assertTrue(detailRequests(dispatcher.requests).isEmpty())
                assertEquals(100, h.dao.items.size)
                assertEquals(keys(100).toSet(), h.dao.items.keys)
                assertEquals(100, h.dao.itemWriteCounts.size)
                assertEquals(setOf(1), h.dao.itemWriteCounts.values.toSet())
                assertEquals(1, h.dao.persistedItemKeyBatches.size)
                assertEquals(100, h.dao.persistedItemKeyBatches.single().size)
                assertEquals(keys(100).toSet(), h.dao.persistedItemKeyBatches.single().toSet())
                assertEquals(1, h.dao.rebuildFtsCalls)
                assertFalse(h.dao.ftsRebuildPending)
                assertEquals(0L, h.dao.getSyncState()?.libraryVersion)
                val firstProgress = repo.syncProgress.value
                assertEquals(0L, firstProgress.toVersion)
                assertEquals(SyncStage.ERROR, firstProgress.stage)
                assertEquals(failedRateLimit(h), firstProgress.message)
                assertEquals(failedRateLimit(h), firstProgress.errorMessage)
                assertEquals(
                    h.strings[R.string.data_zotero_sync_http_rate_limited],
                    h.dao.getSyncState()?.lastError
                )
                val diags = SafeCrashRecorder.getRecentNonFatals()
                assertTrue(
                    "propagating multi-page failure must not record zotero_top_first, got: $diags",
                    diags.none { it.contains("zotero_top_first") }
                )
                assertTrue(
                    "H1-03 must not emit the uncovered-items diagnostic, got: $diags",
                    diags.none { it.contains("zotero_sync_uncovered_items") }
                )

                fakeNanos += 30_000_000_000L
                val duringCooldown = repo.syncLibraryWithResult(false)
                assertTrue("cooldown run must fail: $duringCooldown", duringCooldown.isFailure)
                assertEquals(5, dispatcher.requests.size)
                val remaining90 = h.strings.format(
                    R.string.data_zotero_sync_failed,
                    h.strings.plural(R.plurals.data_zotero_sync_cooldown_remaining, 90, 90)
                )
                assertEquals(remaining90, duringCooldown.exceptionOrNull()?.message)
                assertEquals(remaining90, repo.syncProgress.value.message)
                assertEquals(
                    h.strings[R.string.data_zotero_sync_http_rate_limited],
                    h.dao.getSyncState()?.lastError
                )
                assertEquals(1, h.dao.rebuildFtsCalls)
                assertEquals(100, h.dao.items.size)
                assertEquals(setOf(1), h.dao.itemWriteCounts.values.toSet())

                fakeNanos += 100_000_000_000L
                recovering.set(true)
                val recovered = repo.syncLibraryWithResult(false)
                assertTrue("recovery run must succeed: ${recovered.exceptionOrNull()}", recovered.isSuccess)
                val outcome = recovered.getOrThrow()
                assertEquals(13, dispatcher.requests.size - 5)
                assertEquals(18, dispatcher.requests.size)
                val recoveryRequests = dispatcher.requests.drop(5)
                assertEquals(1, recoveryRequests.count { it.path().endsWith("/collections") })
                assertEquals(1, recoveryRequests.count { it.path().endsWith("/deleted") })
                assertEquals(1, recoveryRequests.count {
                    it.path().endsWith("/items") && it.requestUrl?.queryParameter("format") == "versions"
                })
                assertTrue("recovery must not call /items/top again", topRequests(recoveryRequests).isEmpty())
                assertEquals(10, detailRequests(recoveryRequests).size)
                assertTrue(detailRequests(recoveryRequests).all {
                    it.requestUrl?.queryParameter("itemKey").orEmpty().split(",").size == 50
                })
                assertEquals(2, topRequests(dispatcher.requests).size)
                assertEquals(10, detailRequests(dispatcher.requests).size)
                assertEquals(500, h.dao.items.size)
                val firstPageKeys = keys(100)
                for (key in firstPageKeys) {
                    assertEquals("recovery must rewrite first-page key $key once", 2, h.dao.itemWriteCounts[key])
                }
                for (key in keys(500).drop(100)) {
                    assertEquals("recovery must write key $key once", 1, h.dao.itemWriteCounts[key])
                }
                assertEquals(500, h.dao.itemWriteCounts.size)
                assertEquals(500, outcome.papersChanged)
                assertEquals(500, outcome.processedCount)
                assertEquals(500L, outcome.toVersion)
                assertEquals(500L, h.dao.getSyncState()?.libraryVersion)
                assertEquals(2, h.dao.rebuildFtsCalls)
                assertFalse(h.dao.ftsRebuildPending)
                assertEquals(500, h.dao.ftsEntries.size)
            }
        } finally {
            h.close()
            SafeCrashRecorder.clearRecentNonFatalsForTest()
        }
    }

    @Test
    fun topPrefetchOutOfMemoryAfterFirstPagePropagatesAndRepairsFts() {
        val h = SyncTestHarness()
        try {
            h.setUpCredentials()
            SafeCrashRecorder.clearRecentNonFatalsForTest()
            runBlocking {
                val keys500 = keys(500)
                val versionOf = versionMap(500)
                val repo = h.newRepository(
                    client = clientWith(OomOnSecondTopPageInterceptor()),
                    topFirstEnabled = true
                )
                val dispatcher = CooldownRecordingDispatcher { request ->
                    val url = request.requestUrl
                    val path = url?.encodedPath.orEmpty()
                    when {
                        path.endsWith("/collections") -> jsonResponse(500, "[]")
                        path.endsWith("/deleted") -> emptyDeletedResponse(500)
                        path.endsWith("/items") && url?.queryParameter("format") == "versions" ->
                            jsonResponse(500, versionsBody(versionOf))
                        path.endsWith("/items/top") -> when (url?.queryParameter("start")) {
                            "0" -> topResponse(500, 500, (0 until 100).map { keys500[it] to (it + 1) })
                            "100" -> topResponse(500, 500, (100 until 200).map { keys500[it] to (it + 1) })
                            else -> MockResponse().setResponseCode(400).setBody("unexpected top page")
                        }
                        path.endsWith("/items") -> itemBatchResponse(request, versionOf)
                        else -> MockResponse().setResponseCode(400).setBody("unexpected request: ${request.path}")
                    }
                }
                h.server.dispatcher = dispatcher

                val result = repo.syncLibraryWithResult(false)
                assertTrue("OOM on the second top page must fail the run: $result", result.isFailure)
                assertEquals(5, dispatcher.requests.size)
                assertEquals(2, topRequests(dispatcher.requests).size)
                assertEquals(
                    listOf("0", "100"),
                    topRequests(dispatcher.requests).map { it.requestUrl?.queryParameter("start") }
                )
                assertTrue(detailRequests(dispatcher.requests).isEmpty())
                assertEquals(100, h.dao.items.size)
                assertEquals(1, h.dao.persistedItemKeyBatches.size)
                assertEquals(1, h.dao.rebuildFtsCalls)
                assertFalse(h.dao.ftsRebuildPending)
                assertEquals(0L, h.dao.getSyncState()?.libraryVersion)
                val retryLater = h.strings[R.string.data_zotero_sync_retry_later]
                val expectedMessage = h.strings.format(R.string.data_zotero_sync_failed, retryLater)
                assertEquals(expectedMessage, result.exceptionOrNull()?.message)
                val progress = repo.syncProgress.value
                assertEquals(SyncStage.ERROR, progress.stage)
                assertEquals(expectedMessage, progress.message)
                assertEquals(expectedMessage, progress.errorMessage)
                assertEquals(retryLater, h.dao.getSyncState()?.lastError)
                val diags = SafeCrashRecorder.getRecentNonFatals()
                assertTrue(
                    "expected the outer OOM diagnostic tag, got: $diags",
                    diags.any { it.contains("ZoteroSync:OutOfMemoryError") }
                )
                assertTrue(
                    "propagating OOM must not record zotero_top_first, got: $diags",
                    diags.none { it.contains("zotero_top_first") }
                )
            }
        } finally {
            h.close()
            SafeCrashRecorder.clearRecentNonFatalsForTest()
        }
    }

    @Test
    fun successShortBackoffClearedAfterServedWaitSoNextRequestsDoNotWaitAgain() {
        val h = SyncTestHarness()
        try {
            h.setUpCredentials()
            runBlocking {
                val repo = h.newRepository(
                    retryPolicy = SyncRetryPolicy(
                        maxRetries = 0,
                        minDelayMs = 1L,
                        baseDelayMs = 1L,
                        maxDelayMs = 5L,
                        minRequestIntervalMs = 0L
                    )
                )
                repo.nanoTime = { 0L }
                val dispatcher = CooldownRecordingDispatcher { request ->
                    val url = request.requestUrl
                    val path = url?.encodedPath.orEmpty()
                    when {
                        path.endsWith("/collections") -> jsonResponse(10, "[]").addHeader("Backoff", "1")
                        path.endsWith("/deleted") -> emptyDeletedResponse(10)
                        path.endsWith("/items") && url?.queryParameter("format") == "versions" ->
                            jsonResponse(10, "{}")
                        else -> MockResponse().setResponseCode(400).setBody("unexpected request: ${request.path}")
                    }
                }
                h.server.dispatcher = dispatcher

                val startedAtNanos = System.nanoTime()
                val result = repo.syncLibraryWithResult(false)
                val elapsedMs = (System.nanoTime() - startedAtNanos) / 1_000_000L
                assertTrue("expected success: ${result.exceptionOrNull()}", result.isSuccess)
                assertEquals(3, dispatcher.requests.size)
                assertEquals(10L, h.dao.getSyncState()?.libraryVersion)
                assertTrue(
                    "successful short Backoff must be waited once and cleared (elapsed ${elapsedMs}ms)",
                    elapsedMs >= 900L && elapsedMs < 1800L
                )
            }
        } finally {
            h.close()
            SafeCrashRecorder.clearRecentNonFatalsForTest()
        }
    }

    // [GREEN_GUARD] T21: exact long-cooldown boundary (1 ns before blocks, at deadline releases).
    @Test
    fun longCooldownExpiresExactlyAtDeadlineAndBlocksOneNanosecondBefore() {
        val h = SyncTestHarness()
        try {
            h.setUpCredentials()
            runBlocking {
                val repo = h.newRepository(
                    retryPolicy = SyncRetryPolicy(
                        maxRetries = 0,
                        minDelayMs = 1L,
                        baseDelayMs = 1L,
                        maxDelayMs = 5L,
                        minRequestIntervalMs = 0L,
                        maxServerHintSeconds = 5L
                    )
                )
                var fakeNanos = 0L
                repo.nanoTime = { fakeNanos }
                val recovered = AtomicBoolean(false)
                val dispatcher = CooldownRecordingDispatcher { request ->
                    val url = request.requestUrl
                    val path = url?.encodedPath.orEmpty()
                    when {
                        path.endsWith("/collections") -> if (!recovered.get()) {
                            MockResponse().setResponseCode(200).addHeader("Backoff", "120").setBody("[]")
                        } else {
                            jsonResponse(120, "[]")
                        }
                        path.endsWith("/deleted") -> emptyDeletedResponse(120)
                        path.endsWith("/items") && url?.queryParameter("format") == "versions" ->
                            jsonResponse(120, "{}")
                        else -> MockResponse().setResponseCode(400).setBody("unexpected request: ${request.path}")
                    }
                }
                h.server.dispatcher = dispatcher

                val first = repo.syncLibraryWithResult(false)
                assertTrue("initial 200 with a long Backoff must fail: $first", first.isFailure)
                assertEquals(1, dispatcher.requests.size)
                val tooLong = h.strings[R.string.data_zotero_sync_cooldown_too_long]
                val failedTooLong = h.strings.format(R.string.data_zotero_sync_failed, tooLong)
                assertEquals(failedTooLong, first.exceptionOrNull()?.message)
                assertEquals(failedTooLong, repo.syncProgress.value.message)
                assertEquals(failedTooLong, repo.syncProgress.value.errorMessage)
                assertEquals(tooLong, h.dao.getSyncState()?.lastError)

                fakeNanos = 119_999_999_999L
                val second = repo.syncLibraryWithResult(false)
                assertTrue("1 ns before the deadline must still block: $second", second.isFailure)
                assertEquals(1, dispatcher.requests.size)
                val remainingOne = h.strings.format(
                    R.string.data_zotero_sync_failed,
                    h.strings.plural(R.plurals.data_zotero_sync_cooldown_remaining, 1, 1)
                )
                assertEquals(remainingOne, second.exceptionOrNull()?.message)
                assertEquals(remainingOne, repo.syncProgress.value.message)
                assertEquals(tooLong, h.dao.getSyncState()?.lastError)

                fakeNanos = 120_000_000_000L
                recovered.set(true)
                val third = repo.syncLibraryWithResult(false)
                assertTrue("at the exact deadline the run must proceed: ${third.exceptionOrNull()}", third.isSuccess)
                assertEquals(4, dispatcher.requests.size)
                assertEquals(120L, h.dao.getSyncState()?.libraryVersion)
                assertEquals(120L, third.getOrThrow().toVersion)
                assertEquals(SyncStage.COMPLETED, repo.syncProgress.value.stage)
            }
        } finally {
            h.close()
            SafeCrashRecorder.clearRecentNonFatalsForTest()
        }
    }

    @Test
    fun detail403WithTooLongBackoffRemembersCooldownAndBlocksVerify() {
        val h = SyncTestHarness()
        try {
            h.setUpCredentials()
            SafeCrashRecorder.clearRecentNonFatalsForTest()
            runBlocking {
                val versionOf = mapOf("K0000" to 12L)
                val repo = h.newRepository(
                    topFirstEnabled = false,
                    retryPolicy = SyncRetryPolicy(
                        maxRetries = 0,
                        minDelayMs = 1L,
                        baseDelayMs = 1L,
                        maxDelayMs = 5L,
                        minRequestIntervalMs = 0L,
                        maxServerHintSeconds = 5L
                    )
                )
                var fakeNanos = 0L
                repo.nanoTime = { fakeNanos }
                val dispatcher = CooldownRecordingDispatcher { request ->
                    val url = request.requestUrl
                    val path = url?.encodedPath.orEmpty()
                    when {
                        path.endsWith("/collections") -> jsonResponse(12, "[]")
                        path.endsWith("/deleted") -> emptyDeletedResponse(12)
                        path.endsWith("/items") && url?.queryParameter("format") == "versions" ->
                            jsonResponse(12, versionsBody(versionOf))
                        path.endsWith("/items") ->
                            MockResponse().setResponseCode(403).addHeader("Backoff", "120").setBody("forbidden")
                        path.endsWith("/keys/current") ->
                            MockResponse().setResponseCode(200).setBody(KEY_JSON)
                        else -> MockResponse().setResponseCode(400).setBody("unexpected request: ${request.path}")
                    }
                }
                h.server.dispatcher = dispatcher

                val first = repo.syncLibraryWithResult(false)
                assertTrue("detail 403 must fail the run: $first", first.isFailure)
                assertEquals(4, dispatcher.requests.size)
                assertEquals(1, detailRequests(dispatcher.requests).size)
                assertTrue(h.dao.items.isEmpty())
                assertEquals(0L, h.dao.getSyncState()?.libraryVersion)
                val unauthorized = h.strings[R.string.data_zotero_sync_http_unauthorized]
                val failedUnauthorized = h.strings.format(R.string.data_zotero_sync_failed, unauthorized)
                val firstProgress = repo.syncProgress.value
                assertEquals(SyncStage.ERROR, firstProgress.stage)
                assertFalse(firstProgress.isRunning)
                assertEquals(failedUnauthorized, firstProgress.message)
                assertEquals(failedUnauthorized, firstProgress.errorMessage)
                assertEquals(unauthorized, h.dao.getSyncState()?.lastError)
                val diags = SafeCrashRecorder.getRecentNonFatals()
                assertTrue(
                    "expected the existing outer sync tag, got: $diags",
                    diags.any { it.contains("ZoteroSync:ZoteroSyncException") }
                )
                assertTrue(
                    "detail 403 must not record zotero_top_first, got: $diags",
                    diags.none { it.contains("zotero_top_first") }
                )

                val verify = repo.verifyApiKey("RO_KEY")
                assertTrue("verify must be blocked by the remembered cooldown: $verify", verify.isFailure)
                assertEquals(4, dispatcher.requests.size)
                assertEquals(0, dispatcher.keysRequests)
                val bare120 = h.strings.plural(R.plurals.data_zotero_sync_cooldown_remaining, 120, 120)
                assertEquals(bare120, verify.exceptionOrNull()?.message)
                val verifyProgress = repo.syncProgress.value
                assertEquals(bare120, verifyProgress.message)
                assertEquals(bare120, verifyProgress.errorMessage)
                assertEquals(SyncStage.ERROR, verifyProgress.stage)
                assertFalse(verifyProgress.isRunning)
                assertFalse("verify message must not leak RO_KEY", verifyProgress.message.contains("RO_KEY"))
                assertEquals(unauthorized, h.dao.getSyncState()?.lastError)
            }
        } finally {
            h.close()
            SafeCrashRecorder.clearRecentNonFatalsForTest()
        }
    }

    @Test
    fun topAssertionErrorPropagatesWithoutBestEffortFallback() {
        val h = SyncTestHarness()
        try {
            h.setUpCredentials()
            SafeCrashRecorder.clearRecentNonFatalsForTest()
            runBlocking {
                val keys500 = keys(500)
                val versionOf = versionMap(500)
                val repo = h.newRepository(
                    client = clientWith(AssertionOnFirstTopPageInterceptor()),
                    topFirstEnabled = true
                )
                val dispatcher = CooldownRecordingDispatcher { request ->
                    val url = request.requestUrl
                    val path = url?.encodedPath.orEmpty()
                    when {
                        path.endsWith("/collections") -> jsonResponse(500, "[]")
                        path.endsWith("/deleted") -> emptyDeletedResponse(500)
                        path.endsWith("/items") && url?.queryParameter("format") == "versions" ->
                            jsonResponse(500, versionsBody(versionOf))
                        path.endsWith("/items/top") -> when (url?.queryParameter("start")) {
                            "0" -> topResponse(500, 500, (0 until 100).map { keys500[it] to (it + 1) })
                            else -> MockResponse().setResponseCode(400).setBody("unexpected top page")
                        }
                        path.endsWith("/items") -> itemBatchResponse(request, versionOf)
                        else -> MockResponse().setResponseCode(400).setBody("unexpected request: ${request.path}")
                    }
                }
                h.server.dispatcher = dispatcher

                val result = repo.syncLibraryWithResult(false)
                assertTrue("AssertionError on /items/top must fail the run: $result", result.isFailure)
                assertEquals(4, dispatcher.requests.size)
                assertEquals(1, topRequests(dispatcher.requests).size)
                assertEquals("0", topRequests(dispatcher.requests).single().requestUrl?.queryParameter("start"))
                assertTrue(detailRequests(dispatcher.requests).isEmpty())
                assertTrue(h.dao.items.isEmpty())
                assertEquals(0L, h.dao.getSyncState()?.libraryVersion)
                val retryLater = h.strings[R.string.data_zotero_sync_retry_later]
                val expectedMessage = h.strings.format(R.string.data_zotero_sync_failed, retryLater)
                assertEquals(expectedMessage, result.exceptionOrNull()?.message)
                val progress = repo.syncProgress.value
                assertEquals(SyncStage.ERROR, progress.stage)
                assertFalse(progress.isRunning)
                assertEquals(expectedMessage, progress.message)
                assertEquals(expectedMessage, progress.errorMessage)
                assertEquals(retryLater, h.dao.getSyncState()?.lastError)
                val diags = SafeCrashRecorder.getRecentNonFatals()
                assertTrue(
                    "expected the outer AssertionError tag, got: $diags",
                    diags.any { it.contains("ZoteroSync:AssertionError") }
                )
                assertTrue(
                    "propagating AssertionError must not record zotero_top_first, got: $diags",
                    diags.none { it.contains("zotero_top_first") }
                )
                assertTrue(
                    "AssertionError must not trigger a batch split, got: $diags",
                    diags.none { it.contains("zotero_sync_batch_split") }
                )
            }
        } finally {
            h.close()
            SafeCrashRecorder.clearRecentNonFatalsForTest()
        }
    }

    // [GREEN_GUARD] T24: verify remembers a huge success Backoff and blocks the next sync.
    @Test
    fun verifyApiKeyRemembersHugeBackoffAndBlocksNextSync() {
        val h = SyncTestHarness()
        try {
            h.setUpCredentials()
            runBlocking {
                val repo = h.newRepository(
                    retryPolicy = SyncRetryPolicy(
                        maxRetries = 0,
                        minDelayMs = 1L,
                        baseDelayMs = 1L,
                        maxDelayMs = 5L,
                        minRequestIntervalMs = 0L,
                        maxServerHintSeconds = 5L
                    )
                )
                var fakeNanos = 0L
                repo.nanoTime = { fakeNanos }
                val dispatcher = CooldownRecordingDispatcher { request ->
                    val path = request.requestUrl?.encodedPath.orEmpty()
                    when {
                        path.endsWith("/keys/current") ->
                            MockResponse().setResponseCode(200).addHeader("Backoff", "120").setBody(KEY_JSON)
                        else -> MockResponse().setResponseCode(400).setBody("unexpected request: ${request.path}")
                    }
                }
                h.server.dispatcher = dispatcher

                val verify = repo.verifyApiKey("RO_KEY")
                assertTrue("verify must fail on a huge success Backoff: $verify", verify.isFailure)
                assertEquals(1, dispatcher.requests.size)
                assertEquals(1, dispatcher.keysRequests)
                val tooLong = h.strings[R.string.data_zotero_sync_cooldown_too_long]
                assertEquals(tooLong, verify.exceptionOrNull()?.message)
                val verifyProgress = repo.syncProgress.value
                assertEquals(tooLong, verifyProgress.message)
                assertEquals(tooLong, verifyProgress.errorMessage)
                assertEquals(SyncStage.ERROR, verifyProgress.stage)
                assertFalse(verifyProgress.isRunning)
                assertFalse("verify message must not leak RO_KEY", verifyProgress.message.contains("RO_KEY"))

                fakeNanos += 30_000_000_000L
                val syncAfter = repo.syncLibraryWithResult(false)
                assertTrue("next sync inside the cooldown must fail: $syncAfter", syncAfter.isFailure)
                assertEquals(1, dispatcher.requests.size)
                assertEquals(1, dispatcher.keysRequests)
                val remaining90 = h.strings.format(
                    R.string.data_zotero_sync_failed,
                    h.strings.plural(R.plurals.data_zotero_sync_cooldown_remaining, 90, 90)
                )
                assertEquals(remaining90, syncAfter.exceptionOrNull()?.message)
                assertEquals(remaining90, repo.syncProgress.value.message)
                assertEquals(SyncStage.ERROR, repo.syncProgress.value.stage)
                assertNull("a cooldown early exit must not record a lastError", h.dao.getSyncState()?.lastError)
            }
        } finally {
            h.close()
            SafeCrashRecorder.clearRecentNonFatalsForTest()
        }
    }
}
