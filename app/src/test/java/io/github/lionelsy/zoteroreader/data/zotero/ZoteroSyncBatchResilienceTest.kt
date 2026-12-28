package io.github.lionelsy.zoteroreader.data.zotero

import io.github.lionelsy.zoteroreader.R
import io.github.lionelsy.zoteroreader.data.db.AttachmentEntity
import io.github.lionelsy.zoteroreader.data.db.ItemEntity
import io.github.lionelsy.zoteroreader.data.db.SyncStateEntity
import io.github.lionelsy.zoteroreader.domain.SyncStage
import io.github.lionelsy.zoteroreader.util.SafeCrashRecorder
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.withTimeout
import okhttp3.Request
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.atomic.AtomicReference
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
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
import java.util.concurrent.atomic.AtomicInteger

/**
 * P1-7 items-batch streaming, response-bound and split-resilience tests (P17).
 *
 * The leading baseline-red subset (first four tests) simulates reads that throw [OutOfMemoryError]
 * during the response body read: they require the batch to split, isolate a toxic leaf key, keep
 * an already persisted left-half checkpoint across a later right-half failure or cancellation,
 * and retry only the unpersisted half on the next sync. At baseline (`bccf882`) `ZoteroApi` has no
 * `@Streaming`, so Retrofit buffers each successful `Response<ResponseBody>` inside `call()` on
 * the OkHttp dispatcher thread; the simulated OOM thrown there escapes the coroutine, so those
 * baseline tests are wrapped in `withTimeoutOrNull(5_000L)` and fail cleanly at baseline.
 *
 * The remaining green-phase tests cover the P17 streaming parser/limits, split/leaf-skip,
 * watermark, synthetic-key cleanup, diagnostics and cancellation behavior against the committed
 * production symbols (`ZoteroJsonParser.parseItemsBatchStreaming`, `SyncResponseLimits`, etc.).
 */
class ZoteroSyncBatchResilienceTest {

    @Test
    fun syncLibrary_oomDuringResponseReadSplitsBatch() = runBlocking {
        SafeCrashRecorder.clearRecentNonFatalsForTest()
        val keys = (1..50).map { "OOM" + it.toString().padStart(4, '0') }
        val versionOf = keys.mapIndexed { index, key -> key to (index + 1).toLong() }.toMap()
        val headerVersion = 50
        val interceptor = OomOnReadInterceptor { it.size > 25 }
        val harness = SyncTestHarness()
        try {
            harness.setUpCredentials()
            harness.server.dispatcher = object : Dispatcher() {
                override fun dispatch(request: RecordedRequest): MockResponse {
                    nonItemResponse(request, headerVersion, versionOf)?.let { return it }
                    val path = request.requestUrl?.encodedPath.orEmpty()
                    if (path.endsWith("/items")) {
                        val requestedKeys = itemBatchKeys(request)
                        return jsonResponse(
                            headerVersion,
                            batchBody(requestedKeys.map { it to versionOf.getValue(it).toInt() })
                        )
                    }
                    return MockResponse().setResponseCode(400).setBody("unexpected request: ${request.path}")
                }
            }
            val repo = harness.failFastRepository(client = clientWith(interceptor))

            val outcome = withTimeoutOrNull(5_000L) { repo.syncLibraryWithResult(forceFullSync = false) }

            assertNotNull("baseline OOM read must not complete within 5s", outcome)
            val result = outcome!!
            assertTrue("expected success: ${result.exceptionOrNull()}", result.isSuccess)
            val sync = result.getOrThrow()
            assertEquals(50, sync.papersChanged)
            assertEquals(0, sync.skippedParseCount)
            assertEquals(listOf(keys, keys.take(25), keys.drop(25)), interceptor.itemKeyRequests)
            assertEquals(50, harness.dao.items.size)
            assertEquals(50L, harness.dao.getSyncState()?.libraryVersion)
        } finally {
            harness.close()
            SafeCrashRecorder.clearRecentNonFatalsForTest()
        }
    }

    @Test
    fun syncLibrary_50KeysWithOneOomPoisonPersistsOther49() = runBlocking {
        SafeCrashRecorder.clearRecentNonFatalsForTest()
        val keys = listOf("TOXIC1") + (1..49).map { "OK" + it.toString().padStart(5, '0') }
        val versionOf = keys.mapIndexed { index, key -> key to (index + 1).toLong() }.toMap()
        val headerVersion = 50
        val interceptor = OomOnReadInterceptor { it.contains("TOXIC1") }
        val harness = SyncTestHarness()
        try {
            harness.setUpCredentials()
            harness.server.dispatcher = object : Dispatcher() {
                override fun dispatch(request: RecordedRequest): MockResponse {
                    nonItemResponse(request, headerVersion, versionOf)?.let { return it }
                    val path = request.requestUrl?.encodedPath.orEmpty()
                    if (path.endsWith("/items")) {
                        val requestedKeys = itemBatchKeys(request)
                        return jsonResponse(
                            headerVersion,
                            batchBody(requestedKeys.map { it to versionOf.getValue(it).toInt() })
                        )
                    }
                    return MockResponse().setResponseCode(400).setBody("unexpected request: ${request.path}")
                }
            }
            val repo = harness.failFastRepository(client = clientWith(interceptor))

            val outcome = withTimeoutOrNull(5_000L) { repo.syncLibraryWithResult(forceFullSync = false) }

            assertNotNull("baseline OOM read must not complete within 5s", outcome)
            val result = outcome!!
            assertTrue("expected success: ${result.exceptionOrNull()}", result.isSuccess)
            val sync = result.getOrThrow()
            assertEquals(1, sync.skippedParseCount)
            assertEquals(0, sync.pendingParseCount)
            assertEquals(49, harness.dao.items.size)
            assertFalse(harness.dao.items.containsKey("TOXIC1"))
            assertEquals(50L, harness.dao.getSyncState()?.libraryVersion)

            val diags = SafeCrashRecorder.getRecentNonFatals()
            assertTrue(
                "expected the fixed OOM skip diagnostic, got: $diags",
                diags.any {
                    it.contains("zotero_item_skipped_oom") &&
                        it.contains("java.lang.IllegalStateException: item skipped: memory limit")
                }
            )
            assertTrue(
                "diagnostics must not leak the key or the raw OOM message, got: $diags",
                diags.all {
                    !it.contains("TOXIC1") &&
                        !it.contains("simulated OOM") &&
                        !it.contains("SENTINEL")
                }
            )

            val requests = interceptor.itemKeyRequests
            assertTrue("expected at most 99 item requests, got ${requests.size}", requests.size <= 99)
            for (req in requests) {
                val start = keys.indexOf(req.first())
                assertTrue("request keys must come from the original order: $req", start >= 0)
                assertEquals(keys.subList(start, start + req.size), req)
            }
            assertEquals(keys, requests.first())
        } finally {
            harness.close()
            SafeCrashRecorder.clearRecentNonFatalsForTest()
        }
    }

    @Test
    fun syncLibrary_splitSecondHalfNetworkFailureKeepsLeftCheckpointAndRetryFetchesRightHalf() = runBlocking {
        SafeCrashRecorder.clearRecentNonFatalsForTest()
        val keys = (1..50).map { "SPL" + it.toString().padStart(4, '0') }
        val versionOf = keys.mapIndexed { index, key -> key to (index + 1).toLong() }.toMap()
        val headerVersion = 50
        val left = keys.take(25)
        val right = keys.drop(25)
        val leftSet = left.toSet()
        val rightSet = right.toSet()
        val harness = SyncTestHarness()
        try {
            harness.setUpCredentials()
            // Run 1 hits the right half with HTTP 500 ("network down"); run 2 requests only the
            // right half again and must receive HTTP 200 (P17 §6.1: a new repo gets 200 for the
            // right 25 keys).
            val rightRequests = AtomicInteger(0)
            harness.server.dispatcher = object : Dispatcher() {
                override fun dispatch(request: RecordedRequest): MockResponse {
                    nonItemResponse(request, headerVersion, versionOf)?.let { return it }
                    val path = request.requestUrl?.encodedPath.orEmpty()
                    if (path.endsWith("/items")) {
                        val requestedKeys = itemBatchKeys(request)
                        val requestedSet = requestedKeys.toSet()
                        return when {
                            requestedSet == leftSet -> jsonResponse(
                                headerVersion,
                                batchBody(left.map { it to versionOf.getValue(it).toInt() })
                            )
                            requestedSet == rightSet -> {
                                if (rightRequests.getAndIncrement() == 0) {
                                    MockResponse().setResponseCode(500).setBody("network down")
                                } else {
                                    jsonResponse(
                                        headerVersion,
                                        batchBody(right.map { it to versionOf.getValue(it).toInt() })
                                    )
                                }
                            }
                            else -> jsonResponse(
                                headerVersion,
                                batchBody(requestedKeys.map { it to versionOf.getValue(it).toInt() })
                            )
                        }
                    }
                    return MockResponse().setResponseCode(400).setBody("unexpected request: ${request.path}")
                }
            }

            // Run 1: the root 50-key read OOMs (size > 25); the left 25 commit and persist; the
            // right 25 fails with HTTP 500 under the fail-fast retry policy.
            val interceptor1 = OomOnReadInterceptor { it.size > 25 }
            val repo1 = harness.failFastRepository(client = clientWith(interceptor1))
            val first = withTimeoutOrNull(5_000L) { repo1.syncLibraryWithResult(forceFullSync = false) }
            assertNotNull("baseline OOM read must not complete within 5s", first)
            val firstResult = first!!
            assertTrue("first run must fail: ${firstResult.exceptionOrNull()}", firstResult.isFailure)
            assertEquals(25, harness.dao.items.size)
            assertEquals(left.toSet(), harness.dao.items.keys)
            assertEquals(25L, harness.dao.getSyncState()?.libraryVersion)
            assertEquals(25, repo1.syncProgress.value.currentCount)

            // Run 2: a new repository stands for a new process; only the unpersisted right half is
            // requested and it completes the sync.
            val interceptor2 = OomOnReadInterceptor { false }
            val repo2 = harness.failFastRepository(client = clientWith(interceptor2))
            val second = withTimeoutOrNull(5_000L) { repo2.syncLibraryWithResult(forceFullSync = false) }
            assertNotNull("second run must complete within 5s", second)
            val secondResult = second!!
            assertTrue("second run must succeed: ${secondResult.exceptionOrNull()}", secondResult.isSuccess)
            assertEquals(listOf(right), interceptor2.itemKeyRequests)
            assertEquals(50, harness.dao.items.size)
            assertEquals(50L, harness.dao.getSyncState()?.libraryVersion)
        } finally {
            harness.close()
            SafeCrashRecorder.clearRecentNonFatalsForTest()
        }
    }

    @Test
    fun syncLibrary_cancellationDuringSplitSecondHalfKeepsLeftCheckpointNoSkip() = runBlocking {
        SafeCrashRecorder.clearRecentNonFatalsForTest()
        val keys = (1..50).map { "CAN" + it.toString().padStart(4, '0') }
        val versionOf = keys.mapIndexed { index, key -> key to (index + 1).toLong() }.toMap()
        val headerVersion = 50
        val left = keys.take(25)
        val right = keys.drop(25)
        val leftSet = left.toSet()
        val rightSet = right.toSet()
        val interceptor = OomOnReadInterceptor { it.size > 25 }
        val harness = SyncTestHarness()
        var job: Job? = null
        try {
            harness.setUpCredentials()
            harness.server.dispatcher = object : Dispatcher() {
                override fun dispatch(request: RecordedRequest): MockResponse {
                    nonItemResponse(request, headerVersion, versionOf)?.let { return it }
                    val path = request.requestUrl?.encodedPath.orEmpty()
                    if (path.endsWith("/items")) {
                        val requestedKeys = itemBatchKeys(request)
                        val requestedSet = requestedKeys.toSet()
                        return when {
                            requestedSet == leftSet -> jsonResponse(
                                headerVersion,
                                batchBody(left.map { it to versionOf.getValue(it).toInt() })
                            )
                            requestedSet == rightSet -> MockResponse()
                                .setResponseCode(503)
                                .addHeader("Retry-After", "30")
                                .setBody("busy")
                            else -> jsonResponse(
                                headerVersion,
                                batchBody(requestedKeys.map { it to versionOf.getValue(it).toInt() })
                            )
                        }
                    }
                    return MockResponse().setResponseCode(400).setBody("unexpected request: ${request.path}")
                }
            }
            // Default fixture retry policy: maxRetries=6, minDelayMs=1, baseDelayMs=1,
            // maxDelayMs=5, minRequestIntervalMs=0. A 503 with `Retry-After: 30` therefore parks
            // in the 30 s retry wait and publishes the retry overlay.
            val repo = harness.newRepository(client = clientWith(interceptor))

            var thrown: Throwable? = null
            var returned: Result<SyncOutcome>? = null
            val launched = launch(Dispatchers.IO) {
                try {
                    returned = repo.syncLibraryWithResult(forceFullSync = false)
                } catch (e: Throwable) {
                    thrown = e
                    throw e
                }
            }
            job = launched

            val observed = withTimeoutOrNull(5_000L) {
                while (repo.syncProgress.value.retryAttempt < 1) delay(10L)
            }
            assertNotNull("baseline never reached right-half retry overlay", observed)
            withTimeoutOrNull(5_000L) { launched.cancelAndJoin() }

            assertTrue("job must be cancelled", launched.isCancelled)
            assertTrue("Cancellation must propagate, got: $thrown", thrown is CancellationException)
            assertNull("cancelled run must not return a Result", returned)
            assertEquals(25, harness.dao.items.size)
            assertEquals(left.toSet(), harness.dao.items.keys)
            assertFalse("right half must not be persisted", harness.dao.items.keys.any { it in rightSet })
            assertEquals(25L, harness.dao.getSyncState()?.libraryVersion)
            assertEquals(0, repo.syncProgress.value.skippedParseCount)
            assertTrue(
                "cancel must not record an item skip diagnostic",
                SafeCrashRecorder.getRecentNonFatals().none { it.contains("zotero_item_skipped_") }
            )
            assertFalse(repo.syncProgress.value.isRunning)
            assertEquals(0, repo.syncProgress.value.retryAttempt)
        } finally {
            val running = job
            if (running != null && !running.isCompleted) {
                withTimeoutOrNull(2_000L) { running.cancelAndJoin() }
            }
            harness.close()
            SafeCrashRecorder.clearRecentNonFatalsForTest()
        }
    }

    // -------------------------------------------------------------------------
    // Shared helpers
    // -------------------------------------------------------------------------

    /**
     * Wraps every `/items?itemKey=...` batch response whose requested keys satisfy [failWhen] in
     * a body whose first read throws [OutOfMemoryError]. Every batch request is recorded in
     * [itemKeyRequests] in request order, even when its body will throw on the first read.
     */
    private class OomOnReadInterceptor(
        private val failWhen: (List<String>) -> Boolean
    ) : Interceptor {
        val itemKeyRequests = CopyOnWriteArrayList<List<String>>()

        override fun intercept(chain: Interceptor.Chain): Response {
            val request = chain.request()
            val response = chain.proceed(request)
            val url = request.url
            val isItemBatchRequest = url.encodedPath.endsWith("/items") &&
                url.queryParameter("format") != "versions" &&
                url.queryParameter("itemKey") != null
            if (!isItemBatchRequest) return response
            val keys = url.queryParameter("itemKey").orEmpty().split(",").filter { it.isNotBlank() }
            itemKeyRequests.add(keys)
            if (!failWhen(keys)) return response
            val original = response.body ?: return response
            return response.newBuilder().body(OomOnFirstReadBody(original)).build()
        }
    }

    /** Delegates type/length/close to [original]; its source throws OOM on the first read. */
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

    private fun clientWith(interceptor: Interceptor): OkHttpClient =
        OkHttpClient.Builder().retryOnConnectionFailure(false).addInterceptor(interceptor).build()

    private fun itemBatchKeys(request: RecordedRequest): List<String> =
        request.requestUrl?.queryParameter("itemKey").orEmpty().split(",").filter { it.isNotBlank() }

    /**
     * Shared answers for the non-item endpoints: empty `/collections`, empty `/deleted`, and
     * `/items?format=versions` filtered by the real Zotero `since` semantics (`version > since`),
     * so a resumed run only receives the keys it still has to fetch. Returns `null` for
     * `/items?itemKey=...` and any other path, which the test's dispatcher handles.
     */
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

    // -------------------------------------------------------------------------
    // C3D shared helpers for the 48 green-phase tests (P17 v4 §6.2)
    // -------------------------------------------------------------------------

    private class OomOnRequestInterceptor(
        private val shouldFail: (Request) -> Boolean
    ) : Interceptor {
        val requests = CopyOnWriteArrayList<Request>()

        override fun intercept(chain: Interceptor.Chain): Response {
            val request = chain.request()
            requests.add(request)
            val response = chain.proceed(request)
            if (!shouldFail(request)) return response
            val original = response.body ?: return response
            return response.newBuilder().body(OomOnFirstReadBody(original)).build()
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

    private fun elementCount(text: String): Int = text.split("\"itemType\"").size - 1

    private fun itemJson(key: String, version: Int, abstractNote: String = ""): String {
        val base = "{\"key\":\"$key\",\"version\":$version,\"data\":{\"key\":\"$key\",\"version\":$version," +
            "\"itemType\":\"journalArticle\",\"title\":\"Paper $key\""
        val abstract = if (abstractNote.isEmpty()) "" else ",\"abstractNote\":\"$abstractNote\""
        return base + abstract + "}}"
    }

    private fun itemBatchJson(
        keys: List<String>,
        versionOf: Map<String, Long>,
        abstracts: Map<String, String> = emptyMap()
    ): String = "[" + keys.joinToString(",") {
        itemJson(it, versionOf.getValue(it).toInt(), abstracts[it].orEmpty())
    } + "]"

    private fun standardDispatcher(
        headerVersion: Int,
        versionOf: Map<String, Long>
    ): Dispatcher = object : Dispatcher() {
        override fun dispatch(request: RecordedRequest): MockResponse {
            nonItemResponse(request, headerVersion, versionOf)?.let { return it }
            val url = request.requestUrl
            if (url?.encodedPath?.endsWith("/items") == true) {
                val keys = itemBatchKeys(request)
                return jsonResponse(
                    headerVersion,
                    batchBody(keys.map { it to versionOf.getValue(it).toInt() })
                )
            }
            return MockResponse().setResponseCode(400).setBody("unexpected request: ${request.path}")
        }
    }

    private fun itemBatchJsonResponse(
        headerVersion: Int,
        keys: List<String>,
        versionOf: Map<String, Long>,
        abstracts: Map<String, String> = emptyMap(),
        addBackoff: String? = null
    ): MockResponse {
        val response = jsonResponse(headerVersion, itemBatchJson(keys, versionOf, abstracts))
        if (addBackoff != null) response.addHeader("Backoff", addBackoff)
        return response
    }

    @Test
    fun oversizedBatchSplitsInHalfAndPersistsAllInVersionOrder() = runBlocking {
        SafeCrashRecorder.clearRecentNonFatalsForTest()
        val keys = (1..50).map { "SP" + it.toString().padStart(4, '0') }
        val versionOf: Map<String, Long> = keys.mapIndexed { index, key -> key to (index + 1).toLong() }.toMap()
        val left = keys.take(25)
        val right = keys.drop(25)
        // The right half has two-digit versions only, so its JSON is a few bytes larger than the
        // left half; the ceiling must admit both halves while still rejecting the 50-key parent.
        val limit = maxOf(
            batchBody(left.map { it to versionOf.getValue(it).toInt() }).toByteArray(Charsets.UTF_8).size.toLong(),
            batchBody(right.map { it to versionOf.getValue(it).toInt() }).toByteArray(Charsets.UTF_8).size.toLong()
        )
        val log = OomOnRequestInterceptor { false }
        val harness = SyncTestHarness()
        try {
            harness.setUpCredentials()
            harness.server.dispatcher = standardDispatcher(50, versionOf)
            val repo = harness.newRepository(client = clientWith(log))
            repo.responseLimits = repo.responseLimits.copy(itemsBatchBytes = limit)
            try {
                val result = withTimeout(5_000L) { repo.syncLibraryWithResult(false) }
                assertTrue("split run must succeed: ${result.exceptionOrNull()}", result.isSuccess)
                val outcome = result.getOrThrow()
                assertEquals(listOf(keys, left, right), log.itemKeyRequests)
                assertEquals(50, outcome.papersChanged)
                assertEquals(0, outcome.skippedParseCount)
                assertEquals(0, outcome.pendingParseCount)
                assertEquals(keys, harness.dao.persistedItemKeyBatches.flatten())
                assertEquals(50, harness.dao.items.size)
                assertEquals(50L, harness.dao.getSyncState()?.libraryVersion)
                assertEquals(3, log.itemKeyRequests.size)
                assertEquals(SyncStage.COMPLETED, repo.syncProgress.value.stage)
            } finally {
                repo.responseLimits = SyncResponseLimits()
            }
        } finally {
            harness.close()
            SafeCrashRecorder.clearRecentNonFatalsForTest()
        }
    }

    @Test
    fun oversizedBatchSplitsRecursivelyUntilEachSubBatchFits() = runBlocking {
        SafeCrashRecorder.clearRecentNonFatalsForTest()
        val keys = (1..50).map { "RE" + it.toString().padStart(4, '0') }
        val versionOf: Map<String, Long> = keys.mapIndexed { index, key -> key to (index + 1).toLong() }.toMap()
        val leafRanges = listOf(
            0 to 12,
            12 to 18,
            18 to 25,
            25 to 37,
            37 to 43,
            43 to 50
        )
        // Size ceiling admits every expected leaf (the largest one has two-digit versions on all
        // keys) while every parent of two or more leaves stays above it.
        val limit = leafRanges.maxOf { (start, end) ->
            batchBody(keys.subList(start, end).map { it to versionOf.getValue(it).toInt() })
                .toByteArray(Charsets.UTF_8).size.toLong()
        }
        val expected = listOf(
            0 to 50,
            0 to 25,
            0 to 12,
            12 to 25,
            12 to 18,
            18 to 25,
            25 to 50,
            25 to 37,
            37 to 50,
            37 to 43,
            43 to 50
        ).map { (start, end) -> keys.subList(start, end) }
        val log = OomOnRequestInterceptor { false }
        val harness = SyncTestHarness()
        try {
            harness.setUpCredentials()
            harness.server.dispatcher = standardDispatcher(50, versionOf)
            val repo = harness.newRepository(client = clientWith(log))
            repo.responseLimits = repo.responseLimits.copy(itemsBatchBytes = limit)
            try {
                val result = withTimeout(5_000L) { repo.syncLibraryWithResult(false) }
                assertTrue("recursive split must succeed: ${result.exceptionOrNull()}", result.isSuccess)
                val outcome = result.getOrThrow()
                assertEquals("exact recursive split sequence", expected, log.itemKeyRequests)
                assertEquals(50, outcome.papersChanged)
                assertEquals(0, outcome.skippedParseCount)
                assertEquals(keys, harness.dao.persistedItemKeyBatches.flatten())
                assertEquals(6, harness.dao.persistedItemKeyBatches.size)
                assertEquals(50, harness.dao.items.size)
                assertEquals(50L, harness.dao.getSyncState()?.libraryVersion)
            } finally {
                repo.responseLimits = SyncResponseLimits()
            }
        } finally {
            harness.close()
            SafeCrashRecorder.clearRecentNonFatalsForTest()
        }
    }

    @Test
    fun oversizedBatchSplitSecondSyncDoesNotRefetch() = runBlocking {
        SafeCrashRecorder.clearRecentNonFatalsForTest()
        val keys = (1..50).map { "NS" + it.toString().padStart(4, '0') }
        val versionOf: Map<String, Long> = keys.mapIndexed { index, key -> key to (index + 1).toLong() }.toMap()
        val leftHalf = keys.take(25)
        val rightHalf = keys.drop(25)
        val limit = maxOf(
            batchBody(leftHalf.map { it to versionOf.getValue(it).toInt() }).toByteArray(Charsets.UTF_8).size.toLong(),
            batchBody(rightHalf.map { it to versionOf.getValue(it).toInt() }).toByteArray(Charsets.UTF_8).size.toLong()
        )
        val firstLog = OomOnRequestInterceptor { false }
        val harness = SyncTestHarness()
        try {
            harness.setUpCredentials()
            harness.server.dispatcher = standardDispatcher(50, versionOf)
            val firstRepo = harness.newRepository(client = clientWith(firstLog))
            firstRepo.responseLimits = firstRepo.responseLimits.copy(itemsBatchBytes = limit)
            try {
                val first = withTimeout(5_000L) { firstRepo.syncLibraryWithResult(false) }
                assertTrue("first split run must succeed: ${first.exceptionOrNull()}", first.isSuccess)
                assertEquals(3, firstLog.itemKeyRequests.size)
                assertEquals(50L, harness.dao.getSyncState()?.libraryVersion)
            } finally {
                firstRepo.responseLimits = SyncResponseLimits()
            }

            val secondLog = OomOnRequestInterceptor { false }
            val secondRepo = harness.newRepository(client = clientWith(secondLog))
            val second = withTimeout(5_000L) { secondRepo.syncLibraryWithResult(false) }
            assertTrue("second run must succeed: ${second.exceptionOrNull()}", second.isSuccess)
            val outcome = second.getOrThrow()
            assertTrue("second run must not refetch items, got: ${secondLog.itemKeyRequests}", secondLog.itemKeyRequests.isEmpty())
            assertEquals(0, outcome.papersChanged)
            assertEquals(0, outcome.skippedParseCount)
            assertEquals(50, harness.dao.items.size)
            assertEquals(50L, harness.dao.getSyncState()?.libraryVersion)
        } finally {
            harness.close()
            SafeCrashRecorder.clearRecentNonFatalsForTest()
        }
    }

    @Test
    fun oddBatchSizesSplitTerminates() = runBlocking {
        for (n in listOf(3, 5, 13, 25)) {
            SafeCrashRecorder.clearRecentNonFatalsForTest()
            val keys = (1..n).map { "OD${n}X" + it.toString().padStart(3, '0') }
            val versionOf: Map<String, Long> = keys.mapIndexed { index, key -> key to (index + 1).toLong() }.toMap()
            val log = OomOnRequestInterceptor { false }
            val harness = SyncTestHarness()
            try {
                harness.setUpCredentials()
                harness.server.dispatcher = standardDispatcher(n, versionOf)
                val repo = harness.newRepository(client = clientWith(log))
                installParser(repo) { text ->
                    if (elementCount(text) > 2) ResponseTooLargeException(1L, 2L, "items_batch") else null
                }
                try {
                    val result = withTimeout(5_000L) { repo.syncLibraryWithResult(false) }
                    assertTrue("n=$n must succeed: ${result.exceptionOrNull()}", result.isSuccess)
                    val outcome = result.getOrThrow()
                    val requests = log.itemKeyRequests
                    assertTrue(
                        "n=$n requests=${requests.size} must be <= ${2 * n - 1}",
                        requests.size <= 2 * n - 1
                    )
                    assertEquals("n=$n first request must be all keys", keys, requests.first())
                    for (request in requests) {
                        val start = keys.indexOf(request.first())
                        assertTrue(
                            "n=$n request must be contiguous in original order: $request",
                            start >= 0 && start + request.size <= keys.size &&
                                keys.subList(start, start + request.size) == request
                        )
                    }
                    assertEquals(
                        "n=$n every key must reach exactly one terminal state",
                        keys,
                        harness.dao.persistedItemKeyBatches.flatten()
                    )
                    assertEquals(n, outcome.papersChanged)
                    assertEquals(0, outcome.skippedParseCount)
                    assertEquals(0, outcome.pendingParseCount)
                    assertEquals(n.toLong(), harness.dao.getSyncState()?.libraryVersion)
                    assertEquals(n, harness.dao.items.size)
                } finally {
                    resetParser(repo)
                }
            } finally {
                harness.close()
                SafeCrashRecorder.clearRecentNonFatalsForTest()
            }
        }
    }
    @Test
    fun recordTooLargeElementSplitsAndSingleKeySkipped() = runBlocking {
        SafeCrashRecorder.clearRecentNonFatalsForTest()
        val keys = listOf("K000", "K001", "K002")
        val versionOf = mapOf("K000" to 1L, "K001" to 2L, "K002" to 3L)
        val abstracts = mapOf("K001" to "x".repeat(400))
        val log = OomOnRequestInterceptor { false }
        val harness = SyncTestHarness()
        try {
            harness.setUpCredentials()
            harness.server.dispatcher = object : Dispatcher() {
                override fun dispatch(request: RecordedRequest): MockResponse {
                    nonItemResponse(request, 3, versionOf)?.let { return it }
                    val url = request.requestUrl
                    if (url?.encodedPath?.endsWith("/items") == true) {
                        return jsonResponse(3, itemBatchJson(itemBatchKeys(request), versionOf, abstracts))
                    }
                    return MockResponse().setResponseCode(400).setBody("unexpected request")
                }
            }
            val repo = harness.newRepository(client = clientWith(log))
            repo.responseLimits = repo.responseLimits.copy(
                streamElementChars = 250,
                smallBatchFullBufferChars = 1
            )
            try {
                val result = withTimeout(5_000L) { repo.syncLibraryWithResult(false) }
                assertTrue("RecordTooLarge split must succeed: ${result.exceptionOrNull()}", result.isSuccess)
                val outcome = result.getOrThrow()
                assertEquals(2, outcome.papersChanged)
                assertEquals(1, outcome.skippedParseCount)
                assertEquals(0, outcome.pendingParseCount)
                assertEquals(3L, harness.dao.getSyncState()?.libraryVersion)
                assertEquals(setOf("K000", "K002"), harness.dao.items.keys)
                assertEquals(
                    listOf(keys, listOf("K000"), listOf("K001", "K002"), listOf("K001"), listOf("K002")),
                    log.itemKeyRequests
                )
                val diags = SafeCrashRecorder.getRecentNonFatals()
                assertTrue(
                    "expected response-size split diagnostic, got: $diags",
                    diags.any {
                        it.contains("zotero_sync_batch_split") &&
                            it.contains("item batch split: response size limit")
                    }
                )
                assertTrue(
                    "expected oversized skip diagnostic, got: $diags",
                    diags.any {
                        it.contains("zotero_item_skipped_oversized") &&
                            it.contains("item skipped: response size limit")
                    }
                )
                assertTrue(
                    "diagnostics must not leak key/body/sentinel, got: $diags",
                    diags.none { it.contains("K001") || it.contains("xxxx") || it.contains("SENTINEL") }
                )
            } finally {
                repo.responseLimits = SyncResponseLimits()
            }
        } finally {
            harness.close()
            SafeCrashRecorder.clearRecentNonFatalsForTest()
        }
    }

    @Test
    fun oomDuringParseSplitsBatch() = runBlocking {
        SafeCrashRecorder.clearRecentNonFatalsForTest()
        val keys = (0..49).map { "K" + it.toString().padStart(3, '0') }
        val versionOf: Map<String, Long> = keys.mapIndexed { index, key -> key to (index + 1).toLong() }.toMap()
        val log = OomOnRequestInterceptor { false }
        val harness = SyncTestHarness()
        try {
            harness.setUpCredentials()
            harness.server.dispatcher = standardDispatcher(50, versionOf)
            val repo = harness.newRepository(client = clientWith(log))
            installParser(repo) { text ->
                if (text.contains("\"key\":\"K000\"") && text.contains("\"key\":\"K049\"")) {
                    OutOfMemoryError("SENTINEL_PARSE_OOM")
                } else {
                    null
                }
            }
            try {
                val result = withTimeout(5_000L) { repo.syncLibraryWithResult(false) }
                assertTrue("parse OOM split must succeed: ${result.exceptionOrNull()}", result.isSuccess)
                val outcome = result.getOrThrow()
                assertEquals(listOf(keys, keys.take(25), keys.drop(25)), log.itemKeyRequests)
                assertEquals(50, outcome.papersChanged)
                assertEquals(0, outcome.skippedParseCount)
                assertEquals(0, outcome.pendingParseCount)
                assertEquals(50, harness.dao.items.size)
                assertEquals(50L, harness.dao.getSyncState()?.libraryVersion)
                val diags = SafeCrashRecorder.getRecentNonFatals()
                assertTrue(
                    "expected memory-limit split diagnostic, got: $diags",
                    diags.any {
                        it.contains("zotero_sync_batch_split") &&
                            it.contains("item batch split: memory limit")
                    }
                )
                assertTrue(
                    "diagnostics must not leak keys or sentinel, got: $diags",
                    diags.none { it.contains("K000") || it.contains("K049") || it.contains("SENTINEL") }
                )
            } finally {
                resetParser(repo)
            }
        } finally {
            harness.close()
            SafeCrashRecorder.clearRecentNonFatalsForTest()
        }
    }

    @Test
    fun multipleOversizedItemsInOneBatchAreEachSkippedAndCounted() = runBlocking {
        SafeCrashRecorder.clearRecentNonFatalsForTest()
        val keys = listOf("K000", "K001", "K002", "K003", "K004")
        val versionOf = mapOf("K000" to 1L, "K001" to 2L, "K002" to 3L, "K003" to 4L, "K004" to 5L)
        val abstracts = mapOf("K001" to "x".repeat(400), "K003" to "y".repeat(400))
        val log = OomOnRequestInterceptor { false }
        val harness = SyncTestHarness()
        try {
            harness.setUpCredentials()
            harness.server.dispatcher = object : Dispatcher() {
                override fun dispatch(request: RecordedRequest): MockResponse {
                    nonItemResponse(request, 5, versionOf)?.let { return it }
                    val url = request.requestUrl
                    if (url?.encodedPath?.endsWith("/items") == true) {
                        return jsonResponse(5, itemBatchJson(itemBatchKeys(request), versionOf, abstracts))
                    }
                    return MockResponse().setResponseCode(400).setBody("unexpected request")
                }
            }
            val repo = harness.newRepository(client = clientWith(log))
            repo.responseLimits = repo.responseLimits.copy(
                streamElementChars = 250,
                smallBatchFullBufferChars = 1
            )
            try {
                val result = withTimeout(5_000L) { repo.syncLibraryWithResult(false) }
                assertTrue("multi-skip run must succeed: ${result.exceptionOrNull()}", result.isSuccess)
                val outcome = result.getOrThrow()
                assertEquals(3, outcome.papersChanged)
                assertEquals(2, outcome.skippedParseCount)
                assertEquals(0, outcome.pendingParseCount)
                assertEquals(5L, harness.dao.getSyncState()?.libraryVersion)
                assertEquals(setOf("K000", "K002", "K004"), harness.dao.items.keys)
                assertEquals(listOf("K000", "K002", "K004"), harness.dao.persistedItemKeyBatches.flatten())
                val expectedRequests = listOf(
                    keys,
                    listOf("K000", "K001"),
                    listOf("K000"),
                    listOf("K001"),
                    listOf("K002", "K003", "K004"),
                    listOf("K002"),
                    listOf("K003", "K004"),
                    listOf("K003"),
                    listOf("K004")
                )
                assertEquals(expectedRequests, log.itemKeyRequests)
                val diags = SafeCrashRecorder.getRecentNonFatals()
                assertEquals(
                    "each skipped oversized leaf must be counted once",
                    2,
                    diags.count { it.contains("zotero_item_skipped_oversized") }
                )
                assertEquals(
                    "one split diagnostic per top chunk/reason",
                    1,
                    diags.count { it.contains("zotero_sync_batch_split") }
                )
                assertTrue(diags.all { it.contains("item batch split: response size limit") || it.contains("item skipped: response size limit") })
                assertTrue(diags.none { it.contains("K001") || it.contains("K003") || it.contains("xxxx") || it.contains("yyyy") || it.contains("SENTINEL") })
            } finally {
                repo.responseLimits = SyncResponseLimits()
            }
        } finally {
            harness.close()
            SafeCrashRecorder.clearRecentNonFatalsForTest()
        }
    }

    @Test
    fun normalBatchDoesNotSplitAtDefaultLimits() = runBlocking {
        SafeCrashRecorder.clearRecentNonFatalsForTest()
        val keys = (1..50).map { "NR" + it.toString().padStart(4, '0') }
        val versionOf: Map<String, Long> = keys.mapIndexed { index, key -> key to (index + 1).toLong() }.toMap()
        val abstracts = keys.associateWith { "a".repeat(2000) }
        val log = OomOnRequestInterceptor { false }
        val harness = SyncTestHarness()
        try {
            harness.setUpCredentials()
            harness.server.dispatcher = object : Dispatcher() {
                override fun dispatch(request: RecordedRequest): MockResponse {
                    nonItemResponse(request, 50, versionOf)?.let { return it }
                    val url = request.requestUrl
                    if (url?.encodedPath?.endsWith("/items") == true) {
                        return jsonResponse(50, itemBatchJson(itemBatchKeys(request), versionOf, abstracts))
                    }
                    return MockResponse().setResponseCode(400).setBody("unexpected request")
                }
            }
            val repo = harness.newRepository(client = clientWith(log))
            val result = withTimeout(5_000L) { repo.syncLibraryWithResult(false) }
            assertTrue("normal batch must succeed: ${result.exceptionOrNull()}", result.isSuccess)
            val outcome = result.getOrThrow()
            assertEquals("normal 50-key batch must stay one request on default limits", listOf(keys), log.itemKeyRequests)
            assertEquals(50, outcome.papersChanged)
            assertEquals(0, outcome.skippedParseCount)
            assertEquals(0, outcome.pendingParseCount)
            assertEquals(50, harness.dao.items.size)
            assertEquals(50L, harness.dao.getSyncState()?.libraryVersion)
            assertTrue(SafeCrashRecorder.getRecentNonFatals().none { it.contains("zotero_sync_batch_split") })
        } finally {
            harness.close()
            SafeCrashRecorder.clearRecentNonFatalsForTest()
        }
    }

    @Test
    fun singleOversizedItemIsSkippedAndWatermarkAdvances() = runBlocking {
        SafeCrashRecorder.clearRecentNonFatalsForTest()
        val keys = listOf("K000", "K001", "K002")
        val versionOf = mapOf("K000" to 1L, "K001" to 2L, "K002" to 3L)
        val abstracts = mapOf("K001" to "x".repeat(400))
        val log = OomOnRequestInterceptor { false }
        val harness = SyncTestHarness()
        try {
            harness.setUpCredentials()
            harness.server.dispatcher = object : Dispatcher() {
                override fun dispatch(request: RecordedRequest): MockResponse {
                    nonItemResponse(request, 3, versionOf)?.let { return it }
                    val url = request.requestUrl
                    if (url?.encodedPath?.endsWith("/items") == true) {
                        return jsonResponse(3, itemBatchJson(itemBatchKeys(request), versionOf, abstracts))
                    }
                    return MockResponse().setResponseCode(400).setBody("unexpected request")
                }
            }
            val repo = harness.newRepository(client = clientWith(log))
            repo.responseLimits = repo.responseLimits.copy(
                streamElementChars = 250,
                smallBatchFullBufferChars = 1
            )
            try {
                val result = withTimeout(5_000L) { repo.syncLibraryWithResult(false) }
                assertTrue("single oversized run must succeed: ${result.exceptionOrNull()}", result.isSuccess)
                val outcome = result.getOrThrow()
                assertEquals(2, outcome.papersChanged)
                assertEquals(1, outcome.skippedParseCount)
                assertEquals(0, outcome.pendingParseCount)
                assertEquals(3L, outcome.toVersion)
                assertEquals(3L, harness.dao.getSyncState()?.libraryVersion)
                assertEquals(setOf("K000", "K002"), harness.dao.items.keys)
                assertEquals(
                    listOf(keys, listOf("K000"), listOf("K001", "K002"), listOf("K001"), listOf("K002")),
                    log.itemKeyRequests
                )
                val diags = SafeCrashRecorder.getRecentNonFatals()
                assertTrue(diags.any { it.contains("zotero_item_skipped_oversized") && it.contains("item skipped: response size limit") })
                assertTrue(diags.none { it.contains("K001") || it.contains("xxxx") || it.contains("SENTINEL") })
                val suffix = harness.strings.plural(R.plurals.data_zotero_sync_skipped_suffix, 1, "1")
                assertTrue(
                    "completed message must carry the skipped suffix, got: ${repo.syncProgress.value.message}",
                    repo.syncProgress.value.message.endsWith(suffix)
                )
            } finally {
                repo.responseLimits = SyncResponseLimits()
            }
        } finally {
            harness.close()
            SafeCrashRecorder.clearRecentNonFatalsForTest()
        }
    }
    @Test
    fun singleOversizedItemOnHeaderlessRunAdvancesWatermarkPastIt() = runBlocking {
        SafeCrashRecorder.clearRecentNonFatalsForTest()
        val versionOf = mapOf("K0" to 100L, "K1" to 200L)
        val log = OomOnRequestInterceptor { false }
        val harness = SyncTestHarness()
        try {
            harness.setUpCredentials()
            harness.server.dispatcher = headerlessDispatcher(versionOf)
            val repo = harness.newRepository(client = clientWith(log))
            installParser(repo) { text ->
                when {
                    text.contains("\"key\":\"K0\"") && text.contains("\"key\":\"K1\"") ->
                        ResponseTooLargeException(1L, 2L, "items_batch")
                    text.contains("\"key\":\"K0\"") -> ResponseTooLargeException(1L, 2L, "items_batch")
                    else -> null
                }
            }
            try {
                val result = withTimeout(5_000L) { repo.syncLibraryWithResult(false) }
                assertTrue("headerless skip run must succeed: ${result.exceptionOrNull()}", result.isSuccess)
                val outcome = result.getOrThrow()
                assertEquals(1, outcome.papersChanged)
                assertEquals(1, outcome.skippedParseCount)
                assertEquals(0, outcome.pendingParseCount)
                assertEquals(setOf("K1"), harness.dao.items.keys)
                assertEquals(200L, harness.dao.getSyncState()?.libraryVersion)
                assertEquals(200L, outcome.toVersion)
                assertEquals(
                    listOf(listOf("K0", "K1"), listOf("K0"), listOf("K1")),
                    log.itemKeyRequests
                )
                val diags = SafeCrashRecorder.getRecentNonFatals()
                assertTrue(diags.any { it.contains("zotero_item_skipped_oversized") })
                assertTrue(diags.any { it.contains("zotero_sync_batch_split") })
                assertTrue(diags.none { it.contains("K0") || it.contains("K1") || it.contains("SENTINEL") })
            } finally {
                resetParser(repo)
            }
        } finally {
            harness.close()
            SafeCrashRecorder.clearRecentNonFatalsForTest()
        }
    }

    @Test
    fun singleOomItemIsSkippedAndRunCompletes() = runBlocking {
        SafeCrashRecorder.clearRecentNonFatalsForTest()
        val keys = listOf("K000", "K001", "K002")
        val versionOf = mapOf("K000" to 1L, "K001" to 2L, "K002" to 3L)
        val log = OomOnRequestInterceptor { false }
        val harness = SyncTestHarness()
        try {
            harness.setUpCredentials()
            harness.server.dispatcher = standardDispatcher(3, versionOf)
            val repo = harness.newRepository(client = clientWith(log))
            installParser(repo) { text ->
                if (text.contains("\"key\":\"K001\"")) OutOfMemoryError("SENTINEL_LEAF_OOM") else null
            }
            try {
                val result = withTimeout(5_000L) { repo.syncLibraryWithResult(false) }
                assertTrue("leaf OOM run must succeed: ${result.exceptionOrNull()}", result.isSuccess)
                val outcome = result.getOrThrow()
                assertEquals(2, outcome.papersChanged)
                assertEquals(1, outcome.skippedParseCount)
                assertEquals(0, outcome.pendingParseCount)
                assertEquals(3L, harness.dao.getSyncState()?.libraryVersion)
                assertEquals(setOf("K000", "K002"), harness.dao.items.keys)
                assertEquals(
                    listOf(keys, listOf("K000"), listOf("K001", "K002"), listOf("K001"), listOf("K002")),
                    log.itemKeyRequests
                )
                val diags = SafeCrashRecorder.getRecentNonFatals()
                assertTrue(
                    "expected fixed OOM skip diagnostic, got: $diags",
                    diags.any {
                        it.contains("zotero_item_skipped_oom") &&
                            it.contains("item skipped: memory limit")
                    }
                )
                assertTrue(
                    "diagnostics must not leak key or raw OOM message, got: $diags",
                    diags.none { it.contains("K001") || it.contains("SENTINEL") || it.contains("Leaf OOM") }
                )
            } finally {
                resetParser(repo)
            }
        } finally {
            harness.close()
            SafeCrashRecorder.clearRecentNonFatalsForTest()
        }
    }

    @Test
    fun poisonWithTiedVersionDoesNotSkipUnprocessedSiblings() = runBlocking {
        SafeCrashRecorder.clearRecentNonFatalsForTest()
        val versionOf = mapOf("K0" to 200L, "K1" to 200L)
        val log = OomOnRequestInterceptor { false }
        val harness = SyncTestHarness()
        try {
            harness.setUpCredentials()
            harness.server.dispatcher = standardDispatcher(200, versionOf)
            val repo = harness.newRepository(client = clientWith(log))
            var observedBeforeSibling: Long? = null
            installParser(repo) { text ->
                when {
                    text.contains("\"key\":\"K0\"") && text.contains("\"key\":\"K1\"") ->
                        ResponseTooLargeException(1L, 2L, "items_batch")
                    text.contains("\"key\":\"K0\"") -> ResponseTooLargeException(1L, 2L, "items_batch")
                    text.contains("\"key\":\"K1\"") -> {
                        observedBeforeSibling = harness.dao.syncState?.libraryVersion
                        null
                    }
                    else -> null
                }
            }
            try {
                val result = withTimeout(5_000L) { repo.syncLibraryWithResult(false) }
                assertTrue("tied-version run must succeed: ${result.exceptionOrNull()}", result.isSuccess)
                val outcome = result.getOrThrow()
                assertEquals(1, outcome.papersChanged)
                assertEquals(1, outcome.skippedParseCount)
                assertEquals(0, outcome.pendingParseCount)
                assertEquals(200L, harness.dao.getSyncState()?.libraryVersion)
                assertEquals(setOf("K1"), harness.dao.items.keys)
                assertTrue(
                    "watermark before processing the sibling must stay <= 199, got $observedBeforeSibling",
                    observedBeforeSibling != null && observedBeforeSibling!! <= 199L
                )
                assertEquals(199L, observedBeforeSibling)
                assertEquals(
                    listOf(listOf("K0", "K1"), listOf("K0"), listOf("K1")),
                    log.itemKeyRequests
                )
            } finally {
                resetParser(repo)
            }
        } finally {
            harness.close()
            SafeCrashRecorder.clearRecentNonFatalsForTest()
        }
    }

    @Test
    fun persistOutOfMemoryPropagatesWithoutSplitting() = runBlocking {
        SafeCrashRecorder.clearRecentNonFatalsForTest()
        val keys = listOf("K0", "K1", "K2", "K3")
        val versionOf = mapOf("K0" to 10L, "K1" to 11L, "K2" to 12L, "K3" to 13L)
        val log = OomOnRequestInterceptor { false }
        val harness = SyncTestHarness()
        try {
            harness.setUpCredentials()
            harness.server.dispatcher = standardDispatcher(13, versionOf)
            harness.dao.failNextPersistWith = OutOfMemoryError("SENTINEL_PERSIST_OOM")
            val repo = harness.newRepository(client = clientWith(log))
            val result = withTimeout(5_000L) { repo.syncLibraryWithResult(false) }
            assertTrue("persist OOM must fail the run", result.isFailure)
            assertEquals("persist OOM must not split or retry", listOf(keys), log.itemKeyRequests)
            assertTrue("no batch may be recorded as persisted", harness.dao.persistedItemKeyBatches.isEmpty())
            assertTrue("no item may be written", harness.dao.items.isEmpty())
            assertEquals(0L, harness.dao.getSyncState()?.libraryVersion ?: 0L)
            val reason = harness.strings[R.string.data_zotero_sync_retry_later]
            assertTrue(repo.syncProgress.value.errorMessage.orEmpty().contains(reason))
            assertEquals(reason, harness.dao.getSyncState()?.lastError)
            assertEquals(SyncStage.ERROR, repo.syncProgress.value.stage)
            val diags = SafeCrashRecorder.getRecentNonFatals()
            assertTrue("expected fixed outer OOM tag, got: $diags", diags.any { it.contains("ZoteroSync:OutOfMemoryError") })
            assertTrue(diags.none { it.contains("zotero_sync_batch_split") || it.contains("zotero_item_skipped_") })
            assertTrue(diags.none { it.contains("SENTINEL") })
        } finally {
            harness.close()
            SafeCrashRecorder.clearRecentNonFatalsForTest()
        }
    }

    @Test
    fun headerlessPoisonLastKeyStillAdvancesWatermark() = runBlocking {
        SafeCrashRecorder.clearRecentNonFatalsForTest()
        val versionOf = mapOf("K0" to 100L, "K1" to 200L)
        val log = OomOnRequestInterceptor { false }
        val harness = SyncTestHarness()
        try {
            harness.setUpCredentials()
            harness.server.dispatcher = headerlessDispatcher(versionOf)
            val repo = harness.newRepository(client = clientWith(log))
            installParser(repo) { text ->
                when {
                    text.contains("\"key\":\"K0\"") && text.contains("\"key\":\"K1\"") ->
                        ResponseTooLargeException(1L, 2L, "items_batch")
                    text.contains("\"key\":\"K1\"") -> ResponseTooLargeException(1L, 2L, "items_batch")
                    else -> null
                }
            }
            try {
                val result = withTimeout(5_000L) { repo.syncLibraryWithResult(false) }
                assertTrue("headerless last-poison run must succeed: ${result.exceptionOrNull()}", result.isSuccess)
                val outcome = result.getOrThrow()
                assertEquals(1, outcome.papersChanged)
                assertEquals(1, outcome.skippedParseCount)
                assertEquals(0, outcome.pendingParseCount)
                assertEquals(setOf("K0"), harness.dao.items.keys)
                assertEquals(100L, harness.dao.items["K0"]?.version)
                assertEquals(200L, harness.dao.getSyncState()?.libraryVersion)
                assertEquals(200L, outcome.toVersion)
                assertEquals(
                    listOf(listOf("K0", "K1"), listOf("K0"), listOf("K1")),
                    log.itemKeyRequests
                )
                val diags = SafeCrashRecorder.getRecentNonFatals()
                assertTrue(diags.any { it.contains("zotero_item_skipped_oversized") })
                assertTrue(diags.any { it.contains("zotero_sync_batch_split") })
            } finally {
                resetParser(repo)
            }
        } finally {
            harness.close()
            SafeCrashRecorder.clearRecentNonFatalsForTest()
        }
    }

    @Test
    fun leafCancellationRacePropagatesWithoutSkipOrStateChanges() = runBlocking {
        SafeCrashRecorder.clearRecentNonFatalsForTest()
        val keys = listOf("K0", "K1", "K2")
        val versionOf = mapOf("K0" to 10L, "K1" to 11L, "K2" to 12L)
        val log = OomOnRequestInterceptor { false }
        val jobRef = AtomicReference<Job>()
        val harness = SyncTestHarness()
        try {
            harness.setUpCredentials()
            harness.server.dispatcher = standardDispatcher(12, versionOf)
            val repo = harness.newRepository(client = clientWith(log))
            installParser(repo) { text ->
                when {
                    text.contains("\"key\":\"K0\"") && text.contains("\"key\":\"K2\"") ->
                        ResponseTooLargeException(1L, 2L, "items_batch")
                    text.contains("\"key\":\"K1\"") && text.contains("\"key\":\"K2\"") ->
                        ResponseTooLargeException(1L, 2L, "items_batch")
                    text.contains("\"key\":\"K1\"") -> {
                        jobRef.get()?.cancel()
                        OutOfMemoryError("SENTINEL_RACE_OOM")
                    }
                    else -> null
                }
            }
            var thrown: Throwable? = null
            var returned: Result<SyncOutcome>? = null
            val job = launch(Dispatchers.IO, start = CoroutineStart.LAZY) {
                try {
                    returned = repo.syncLibraryWithResult(false)
                } catch (e: Throwable) {
                    thrown = e
                    throw e
                }
            }
            jobRef.set(job)
            try {
                job.start()
                withTimeout(5_000L) { job.join() }
                assertTrue("expected CancellationException, got: $thrown", thrown is CancellationException)
                assertNull("cancelled run must not return a Result", returned)
                assertTrue("job must be cancelled", job.isCancelled)
                assertEquals("already committed prefix must be preserved", setOf("K0"), harness.dao.items.keys)
                assertEquals(10L, harness.dao.getSyncState()?.libraryVersion)
                assertEquals(0, repo.syncProgress.value.skippedParseCount)
                assertEquals(0, repo.syncProgress.value.pendingParseCount)
                assertTrue(harness.prefs.parseFailureCounts.isEmpty())
                assertEquals(0L, harness.prefs.parseFailureAppliedThroughVersion)
                val diags = SafeCrashRecorder.getRecentNonFatals()
                assertTrue(
                    "cancel race must not record a skip diagnostic, got: $diags",
                    diags.none { it.contains("zotero_item_skipped_") }
                )
                assertTrue(diags.none { it.contains("SENTINEL") || it.contains("K1") })
                assertEquals(
                    listOf(keys, listOf("K0"), listOf("K1", "K2"), listOf("K1")),
                    log.itemKeyRequests
                )
            } finally {
                if (!job.isCompleted) {
                    withTimeoutOrNull(2_000L) { job.cancelAndJoin() }
                }
                resetParser(repo)
            }
        } finally {
            harness.close()
            SafeCrashRecorder.clearRecentNonFatalsForTest()
        }
    }
    private fun headerlessDispatcher(versionOf: Map<String, Long>): Dispatcher = object : Dispatcher() {
        override fun dispatch(request: RecordedRequest): MockResponse {
            val url = request.requestUrl ?: return MockResponse().setResponseCode(400)
            return when {
                url.encodedPath.endsWith("/collections") ->
                    MockResponse().setResponseCode(200).setBody("[]")
                url.encodedPath.endsWith("/deleted") ->
                    MockResponse().setResponseCode(200).setBody("{\"collections\":[],\"items\":[]}")
                url.encodedPath.endsWith("/items") && url.queryParameter("format") == "versions" ->
                    MockResponse().setResponseCode(200).setBody(versionsBody(versionOf))
                url.encodedPath.endsWith("/items") -> {
                    val keys = itemBatchKeys(request)
                    MockResponse().setResponseCode(200).setBody(
                        batchBody(keys.map { it to versionOf.getValue(it).toInt() })
                    )
                }
                else -> MockResponse().setResponseCode(400).setBody("unexpected request")
            }
        }
    }

    @Test
    fun splitSecondHalfOutOfMemorySplitsFurther() = runBlocking {
        SafeCrashRecorder.clearRecentNonFatalsForTest()
        val keys = (1..50).map { "SO" + it.toString().padStart(4, '0') }
        val versionOf: Map<String, Long> = keys.mapIndexed { index, key -> key to (index + 1).toLong() }.toMap()
        val left = keys.take(25)
        val right = keys.drop(25)
        val interceptor = OomOnReadInterceptor { requested -> requested.size == 50 || requested == right }
        val harness = SyncTestHarness()
        try {
            harness.setUpCredentials()
            harness.server.dispatcher = standardDispatcher(50, versionOf)
            val repo = harness.newRepository(client = clientWith(interceptor))
            val result = withTimeout(5_000L) { repo.syncLibraryWithResult(false) }
            assertTrue("nested OOM split must succeed: ${result.exceptionOrNull()}", result.isSuccess)
            val outcome = result.getOrThrow()
            assertEquals(
                listOf(keys, left, right, right.take(12), right.drop(12)),
                interceptor.itemKeyRequests
            )
            assertEquals(50, outcome.papersChanged)
            assertEquals(0, outcome.skippedParseCount)
            assertEquals(0, outcome.pendingParseCount)
            assertEquals(keys, harness.dao.persistedItemKeyBatches.flatten())
            assertEquals(50, harness.dao.items.size)
            assertEquals(50L, harness.dao.getSyncState()?.libraryVersion)
            val diags = SafeCrashRecorder.getRecentNonFatals()
            assertEquals(1, diags.count { it.contains("zotero_sync_batch_split") })
            assertTrue(diags.any { it.contains("item batch split: memory limit") })
            assertTrue(diags.none { it.contains("SENTINEL") })
        } finally {
            harness.close()
            SafeCrashRecorder.clearRecentNonFatalsForTest()
        }
    }

    @Test
    fun splitWithTopPersistedSiblings() = runBlocking {
        SafeCrashRecorder.clearRecentNonFatalsForTest()
        val keys = (0 until 500).map { "T" + it.toString().padStart(4, '0') }
        val versionOf: Map<String, Long> = keys.mapIndexed { index, key -> key to (index + 1).toLong() }.toMap()
        val topItems = keys.subList(0, 24) + keys.subList(26, 50) + keys.subList(50, 100)
        val log = OomOnRequestInterceptor { false }
        val harness = SyncTestHarness()
        try {
            harness.setUpCredentials()
            harness.server.dispatcher = object : Dispatcher() {
                override fun dispatch(request: RecordedRequest): MockResponse {
                    val url = request.requestUrl ?: return MockResponse().setResponseCode(400)
                    if (url.encodedPath.endsWith("/items/top")) {
                        return jsonResponse(
                            500,
                            batchBody(topItems.map { it to versionOf.getValue(it).toInt() })
                        ).addHeader("Total-Results", topItems.size.toString())
                    }
                    nonItemResponse(request, 500, versionOf)?.let { return it }
                    if (url.encodedPath.endsWith("/items")) {
                        val requested = itemBatchKeys(request)
                        return jsonResponse(
                            500,
                            batchBody(requested.map { it to versionOf.getValue(it).toInt() })
                        )
                    }
                    return MockResponse().setResponseCode(400).setBody("unexpected request")
                }
            }
            val repo = harness.newRepository(client = clientWith(log), topFirstEnabled = true)
            installParser(repo) { text ->
                if (text.contains("\"key\":\"T0024\"") && text.contains("\"key\":\"T0025\"")) {
                    ResponseTooLargeException(1L, 2L, "items_batch")
                } else {
                    null
                }
            }
            try {
                val result = withTimeout(10_000L) { repo.syncLibraryWithResult(false) }
                assertTrue("top+split run must succeed: ${result.exceptionOrNull()}", result.isSuccess)
                val outcome = result.getOrThrow()
                assertEquals(500, outcome.papersChanged)
                assertEquals(500, outcome.processedCount)
                assertEquals(0, outcome.skippedParseCount)
                assertEquals(0, outcome.pendingParseCount)
                assertEquals(500L, outcome.toVersion)
                assertEquals(500L, harness.dao.getSyncState()?.libraryVersion)
                assertEquals(500, harness.dao.items.size)
                assertEquals(keys.toSet(), harness.dao.items.keys.toSet())
                val expectedItemRequests = listOf(
                    listOf("T0024", "T0025"),
                    listOf("T0024"),
                    listOf("T0025")
                ) + keys.drop(100).chunked(50)
                assertEquals(expectedItemRequests, log.itemKeyRequests)
                assertEquals(98, harness.dao.persistedItemKeyBatches.first().size)
                assertTrue(
                    "top-persisted siblings must not be refetched",
                    log.itemKeyRequests.none { requested -> requested.any { it in topItems } }
                )
                assertTrue(log.requests.any { it.url.encodedPath.endsWith("/items/top") })
            } finally {
                resetParser(repo)
            }
        } finally {
            harness.close()
            SafeCrashRecorder.clearRecentNonFatalsForTest()
        }
    }

    @Test
    fun splitWithMalformedPendingCapsOtherSubBatch() = runBlocking {
        SafeCrashRecorder.clearRecentNonFatalsForTest()
        val keys = listOf("K000", "K001", "K002", "K003")
        val versionOf = mapOf("K000" to 1L, "K001" to 2L, "K002" to 3L, "K003" to 4L)
        val log = OomOnRequestInterceptor { false }
        val harness = SyncTestHarness()
        try {
            harness.setUpCredentials()
            harness.server.dispatcher = object : Dispatcher() {
                override fun dispatch(request: RecordedRequest): MockResponse {
                    nonItemResponse(request, 4, versionOf)?.let { return it }
                    val url = request.requestUrl
                    if (url?.encodedPath?.endsWith("/items") == true) {
                        val requested = itemBatchKeys(request)
                        if (requested == listOf("K000", "K001")) {
                            return jsonResponse(
                                4,
                                "[" + minimalItemJson("K000", 1) + "," + "{\"key\":\"K001\",\"version\":2}" + "]"
                            )
                        }
                        return jsonResponse(4, batchBody(requested.map { it to versionOf.getValue(it).toInt() }))
                    }
                    return MockResponse().setResponseCode(400).setBody("unexpected request")
                }
            }
            val repo = harness.newRepository(client = clientWith(log))
            installParser(repo) { text ->
                when {
                    text.contains("\"key\":\"K000\"") && text.contains("\"key\":\"K003\"") ->
                        ResponseTooLargeException(1L, 2L, "items_batch")
                    text.contains("\"key\":\"K002\"") && text.contains("\"key\":\"K003\"") ->
                        ResponseTooLargeException(1L, 2L, "items_batch")
                    text.contains("\"key\":\"K003\"") ->
                        ResponseTooLargeException(1L, 2L, "items_batch")
                    else -> null
                }
            }
            try {
                val result = withTimeout(5_000L) { repo.syncLibraryWithResult(false) }
                assertTrue("malformed pending + split must succeed: ${result.exceptionOrNull()}", result.isSuccess)
                val outcome = result.getOrThrow()
                assertEquals(2, outcome.papersChanged)
                assertEquals(1, outcome.pendingParseCount)
                assertEquals(1, outcome.skippedParseCount)
                assertEquals(1L, outcome.toVersion)
                assertEquals(1L, harness.dao.getSyncState()?.libraryVersion)
                assertEquals(mapOf("K001" to 1), harness.prefs.parseFailureCounts)
                assertEquals(setOf("K000", "K002"), harness.dao.items.keys)
                assertEquals(
                    listOf(keys, listOf("K000", "K001"), listOf("K002", "K003"), listOf("K002"), listOf("K003")),
                    log.itemKeyRequests
                )
                assertTrue(harness.dao.syncState?.libraryVersion == 1L)
            } finally {
                resetParser(repo)
            }
        } finally {
            harness.close()
            SafeCrashRecorder.clearRecentNonFatalsForTest()
        }
    }

    @Test
    fun incrementalSplitMaintainsFtsPerChild() = runBlocking {
        SafeCrashRecorder.clearRecentNonFatalsForTest()
        val keys = (0..49).map { "K" + it.toString().padStart(3, '0') }
        val versionOf: Map<String, Long> = keys.mapIndexed { index, key -> key to (index + 11).toLong() }.toMap()
        val left = keys.take(25)
        val right = keys.drop(25)
        val log = OomOnRequestInterceptor { false }
        val harness = SyncTestHarness()
        try {
            harness.setUpCredentials()
            harness.dao.syncState = SyncStateEntity(libraryVersion = 10L, lastCollectionVersion = 10L)
            harness.server.dispatcher = standardDispatcher(60, versionOf)
            val repo = harness.newRepository(client = clientWith(log))
            installParser(repo) { text ->
                if (text.contains("\"key\":\"K000\"") && text.contains("\"key\":\"K049\"")) {
                    ResponseTooLargeException(1L, 2L, "items_batch")
                } else {
                    null
                }
            }
            try {
                val result = withTimeout(5_000L) { repo.syncLibraryWithResult(false) }
                assertTrue("incremental split must succeed: ${result.exceptionOrNull()}", result.isSuccess)
                val outcome = result.getOrThrow()
                assertEquals(10L, outcome.fromVersion)
                assertEquals(60L, outcome.toVersion)
                assertEquals(50, outcome.papersChanged)
                assertEquals(listOf(left, right), harness.dao.persistedItemKeyBatches)
                assertEquals(2, harness.dao.callLog.count { it == "persist" })
                assertEquals("incremental split must not pay a whole rebuild", 0, harness.dao.rebuildFtsCalls)
                assertEquals(0, harness.dao.refreshAllCalls)
                assertTrue(harness.dao.getActiveItemsForFtsByKeysChunkCalls > 0)
                assertTrue("left child FTS refresh must be incremental", harness.dao.deleteChunkKeys.contains(left))
                assertTrue("right child FTS refresh must be incremental", harness.dao.deleteChunkKeys.contains(right))
                assertEquals(false, harness.dao.ftsRebuildPending)
                assertEquals(60L, harness.dao.getSyncState()?.libraryVersion)
                assertEquals(listOf(keys, left, right), log.itemKeyRequests)
            } finally {
                resetParser(repo)
            }
        } finally {
            harness.close()
            SafeCrashRecorder.clearRecentNonFatalsForTest()
        }
    }

    @Test
    fun fullSyncWithSplitDefersFtsAndRebuildsOnce() = runBlocking {
        SafeCrashRecorder.clearRecentNonFatalsForTest()
        val keys = (0..49).map { "F" + it.toString().padStart(3, '0') }
        val versionOf: Map<String, Long> = keys.mapIndexed { index, key -> key to (index + 1).toLong() }.toMap()
        val left = keys.take(25)
        val right = keys.drop(25)
        val log = OomOnRequestInterceptor { false }
        val harness = SyncTestHarness()
        try {
            harness.setUpCredentials()
            harness.server.dispatcher = standardDispatcher(50, versionOf)
            val repo = harness.newRepository(client = clientWith(log))
            installParser(repo) { text ->
                if (text.contains("\"key\":\"F000\"") && text.contains("\"key\":\"F049\"")) {
                    ResponseTooLargeException(1L, 2L, "items_batch")
                } else {
                    null
                }
            }
            try {
                val result = withTimeout(5_000L) { repo.syncLibraryWithResult(forceFullSync = true) }
                assertTrue("full split run must succeed: ${result.exceptionOrNull()}", result.isSuccess)
                val outcome = result.getOrThrow()
                assertEquals(50, outcome.papersChanged)
                assertEquals(listOf(left, right), harness.dao.persistedItemKeyBatches)
                assertEquals(2, harness.dao.callLog.count { it == "persist" })
                assertEquals(1, harness.dao.rebuildFtsCalls)
                assertEquals(1, harness.dao.refreshAllCalls)
                assertTrue("full split must defer per-child FTS deletes", harness.dao.deleteChunkKeys.isEmpty())
                assertEquals(false, harness.dao.ftsRebuildPending)
                assertTrue(
                    "whole rebuild must run after both persist calls",
                    harness.dao.callLog.indexOf("rebuildFts") > harness.dao.callLog.lastIndexOf("persist")
                )
                assertEquals(50L, harness.dao.getSyncState()?.libraryVersion)
                assertEquals(50, harness.dao.ftsEntries.size)
                assertEquals(listOf(keys, left, right), log.itemKeyRequests)
            } finally {
                resetParser(repo)
            }
        } finally {
            harness.close()
            SafeCrashRecorder.clearRecentNonFatalsForTest()
        }
    }
    @Test
    fun splitWithMalformedPendingThenTopSkips() = runBlocking {
        SafeCrashRecorder.clearRecentNonFatalsForTest()
        val keys = (0 until 500).map { "M" + it.toString().padStart(4, '0') }
        val versionOf: Map<String, Long> = keys.mapIndexed { index, key -> key to (index + 1).toLong() }.toMap()
        val topItems = keys.subList(0, 24) + keys.subList(26, 50) + keys.subList(50, 100)
        val log = OomOnRequestInterceptor { false }
        val harness = SyncTestHarness()
        try {
            harness.setUpCredentials()
            harness.server.dispatcher = object : Dispatcher() {
                override fun dispatch(request: RecordedRequest): MockResponse {
                    val url = request.requestUrl ?: return MockResponse().setResponseCode(400)
                    if (url.encodedPath.endsWith("/items/top")) {
                        return jsonResponse(
                            500,
                            batchBody(topItems.map { it to versionOf.getValue(it).toInt() })
                        ).addHeader("Total-Results", topItems.size.toString())
                    }
                    nonItemResponse(request, 500, versionOf)?.let { return it }
                    if (url.encodedPath.endsWith("/items")) {
                        val requested = itemBatchKeys(request)
                        if (requested == listOf("M0024")) {
                            return jsonResponse(500, "[{\"key\":\"M0024\",\"version\":25}]")
                        }
                        return jsonResponse(
                            500,
                            batchBody(requested.map { it to versionOf.getValue(it).toInt() })
                        )
                    }
                    return MockResponse().setResponseCode(400).setBody("unexpected request")
                }
            }
            val repo = harness.newRepository(client = clientWith(log), topFirstEnabled = true)
            installParser(repo) { text ->
                if (text.contains("\"key\":\"M0024\"") && text.contains("\"key\":\"M0025\"")) {
                    ResponseTooLargeException(1L, 2L, "items_batch")
                } else {
                    null
                }
            }
            try {
                val result = withTimeout(10_000L) { repo.syncLibraryWithResult(false) }
                assertTrue("top + malformed + split run must succeed: ${result.exceptionOrNull()}", result.isSuccess)
                val outcome = result.getOrThrow()
                assertEquals(499, outcome.papersChanged)
                assertEquals(500, outcome.processedCount)
                assertEquals(1, outcome.pendingParseCount)
                assertEquals(0, outcome.skippedParseCount)
                assertEquals(24L, outcome.toVersion)
                assertEquals(24L, harness.dao.getSyncState()?.libraryVersion)
                assertEquals(499, harness.dao.items.size)
                assertTrue(!harness.dao.items.containsKey("M0024"))
                assertTrue(harness.dao.items.containsKey("M0025"))
                assertEquals(mapOf("M0024" to 1), harness.prefs.parseFailureCounts)
                val expectedItemRequests = listOf(
                    listOf("M0024", "M0025"),
                    listOf("M0024"),
                    listOf("M0025")
                ) + keys.drop(100).chunked(50)
                assertEquals(expectedItemRequests, log.itemKeyRequests)
                assertTrue(log.itemKeyRequests.none { requested -> requested.any { it in topItems } })
            } finally {
                resetParser(repo)
            }
        } finally {
            harness.close()
            SafeCrashRecorder.clearRecentNonFatalsForTest()
        }
    }

    @Test
    fun topPrefetchOverLimitIsBestEffortAndMainLoopSplits() = runBlocking {
        SafeCrashRecorder.clearRecentNonFatalsForTest()
        val keys = (0 until 500).map { "P" + it.toString().padStart(4, '0') }
        val versionOf: Map<String, Long> = keys.mapIndexed { index, key -> key to (index + 1).toLong() }.toMap()
        val topRequests = AtomicInteger(0)
        val log = OomOnRequestInterceptor { false }
        val harness = SyncTestHarness()
        try {
            harness.setUpCredentials()
            harness.server.dispatcher = object : Dispatcher() {
                override fun dispatch(request: RecordedRequest): MockResponse {
                    val url = request.requestUrl ?: return MockResponse().setResponseCode(400)
                    if (url.encodedPath.endsWith("/items/top")) {
                        topRequests.incrementAndGet()
                        val topBody = batchBody(keys.take(100).map { it to versionOf.getValue(it).toInt() })
                        return chunkedResponse(500, topBody, maxChunkSize = 1024)
                    }
                    nonItemResponse(request, 500, versionOf)?.let { return it }
                    if (url.encodedPath.endsWith("/items")) {
                        val requested = itemBatchKeys(request)
                        return jsonResponse(
                            500,
                            batchBody(requested.map { it to versionOf.getValue(it).toInt() })
                        )
                    }
                    return MockResponse().setResponseCode(400).setBody("unexpected request")
                }
            }
            val repo = harness.newRepository(client = clientWith(log), topFirstEnabled = true)
            repo.responseLimits = repo.responseLimits.copy(topItemsPageBytes = 2048L)
            installParser(repo) { text ->
                if (text.contains("\"key\":\"P0000\"") && text.contains("\"key\":\"P0049\"")) {
                    ResponseTooLargeException(1L, 2L, "items_batch")
                } else {
                    null
                }
            }
            try {
                val result = withTimeout(10_000L) { repo.syncLibraryWithResult(false) }
                assertTrue("top over limit must stay best-effort: ${result.exceptionOrNull()}", result.isSuccess)
                val outcome = result.getOrThrow()
                assertEquals(500, outcome.papersChanged)
                assertEquals(0, outcome.skippedParseCount)
                assertEquals(0, outcome.pendingParseCount)
                assertEquals(500L, harness.dao.getSyncState()?.libraryVersion)
                assertEquals(500, harness.dao.items.size)
                assertEquals(1, topRequests.get())
                val expectedItemRequests = listOf(
                    keys.take(50),
                    keys.subList(0, 25),
                    keys.subList(25, 50)
                ) + keys.drop(50).chunked(50)
                assertEquals(expectedItemRequests, log.itemKeyRequests)
                val diags = SafeCrashRecorder.getRecentNonFatals()
                assertTrue("over-limit prefetch must be recorded best-effort, got: $diags", diags.any { it.contains("zotero_top_first") })
                assertTrue(diags.any { it.contains("zotero_sync_batch_split") })
                assertTrue(diags.none { it.contains("zotero_item_skipped_") })
                assertTrue(diags.none { it.contains("P0000") || it.contains("P0049") || it.contains("SENTINEL") })
            } finally {
                resetParser(repo)
                repo.responseLimits = SyncResponseLimits()
            }
        } finally {
            harness.close()
            SafeCrashRecorder.clearRecentNonFatalsForTest()
        }
    }

    @Test
    fun topPrefetchOomPropagatesWithoutBestEffortFallback() = runBlocking {
        SafeCrashRecorder.clearRecentNonFatalsForTest()
        val keys = (0 until 500).map { "P" + it.toString().padStart(4, '0') }
        val versionOf: Map<String, Long> = keys.mapIndexed { index, key -> key to (index + 1).toLong() }.toMap()
        val topRequests = AtomicInteger(0)
        val log = OomOnRequestInterceptor { request -> request.url.encodedPath.endsWith("/items/top") }
        val harness = SyncTestHarness()
        try {
            harness.setUpCredentials()
            harness.server.dispatcher = object : Dispatcher() {
                override fun dispatch(request: RecordedRequest): MockResponse {
                    val url = request.requestUrl ?: return MockResponse().setResponseCode(400)
                    if (url.encodedPath.endsWith("/items/top")) {
                        topRequests.incrementAndGet()
                        return jsonResponse(500, batchBody(keys.take(100).map { it to versionOf.getValue(it).toInt() }))
                    }
                    nonItemResponse(request, 500, versionOf)?.let { return it }
                    if (url.encodedPath.endsWith("/items")) {
                        val requested = itemBatchKeys(request)
                        return jsonResponse(
                            500,
                            batchBody(requested.map { it to versionOf.getValue(it).toInt() })
                        )
                    }
                    return MockResponse().setResponseCode(400).setBody("unexpected request")
                }
            }
            val repo = harness.newRepository(client = clientWith(log), topFirstEnabled = true)
            installParser(repo) { text ->
                if (text.contains("\"key\":\"P0000\"") && text.contains("\"key\":\"P0049\"")) {
                    ResponseTooLargeException(1L, 2L, "items_batch")
                } else {
                    null
                }
            }
            try {
                val result = withTimeout(5_000L) { repo.syncLibraryWithResult(false) }
                val userFacing = harness.strings.format(
                    R.string.data_zotero_sync_failed,
                    harness.strings[R.string.data_zotero_sync_retry_later]
                )
                assertTrue("top OOM must propagate: $result", result.isFailure)
                assertEquals(userFacing, result.exceptionOrNull()?.message)
                assertTrue(
                    "propagating top OOM must not fall back to main-loop detail requests: ${log.itemKeyRequests}",
                    log.itemKeyRequests.isEmpty()
                )
                assertEquals(1, topRequests.get())
                assertTrue(harness.dao.items.isEmpty())
                assertEquals(0L, harness.dao.getSyncState()?.libraryVersion)
                assertEquals(
                    harness.strings[R.string.data_zotero_sync_retry_later],
                    harness.dao.getSyncState()?.lastError
                )
                val progress = repo.syncProgress.value
                assertEquals(SyncStage.ERROR, progress.stage)
                assertEquals(userFacing, progress.message)
                assertEquals(userFacing, progress.errorMessage)
                val diags = SafeCrashRecorder.getRecentNonFatals()
                assertTrue(
                    "expected the outer OOM diagnostic tag, got: $diags",
                    diags.any { it.contains("ZoteroSync:OutOfMemoryError") }
                )
                assertTrue(
                    "propagating OOM must not record zotero_top_first, got: $diags",
                    diags.none { it.contains("zotero_top_first") }
                )
                assertTrue(diags.none { it.contains("zotero_sync_batch_split") })
                assertTrue(diags.none { it.contains("zotero_item_skipped_") })
                assertTrue(diags.none { it.contains("P0000") || it.contains("P0049") || it.contains("SENTINEL") })
                assertTrue(harness.prefs.parseFailureCounts.isEmpty())
            } finally {
                resetParser(repo)
            }
        } finally {
            harness.close()
            SafeCrashRecorder.clearRecentNonFatalsForTest()
        }
    }

    @Test
    fun top304StopsPrefetchWithoutFailure() = runBlocking {
        SafeCrashRecorder.clearRecentNonFatalsForTest()
        val keys = (0 until 500).map { "Q" + it.toString().padStart(4, '0') }
        val versionOf: Map<String, Long> = keys.mapIndexed { index, key -> key to (index + 1).toLong() }.toMap()
        val topRequests = AtomicInteger(0)
        val log = OomOnRequestInterceptor { false }
        val harness = SyncTestHarness()
        try {
            harness.setUpCredentials()
            harness.server.dispatcher = object : Dispatcher() {
                override fun dispatch(request: RecordedRequest): MockResponse {
                    val url = request.requestUrl ?: return MockResponse().setResponseCode(400)
                    if (url.encodedPath.endsWith("/items/top")) {
                        topRequests.incrementAndGet()
                        return MockResponse()
                            .setResponseCode(304)
                            .addHeader("Last-Modified-Version", "500")
                            .setBody("not-modified")
                    }
                    nonItemResponse(request, 500, versionOf)?.let { return it }
                    if (url.encodedPath.endsWith("/items")) {
                        val requested = itemBatchKeys(request)
                        return jsonResponse(
                            500,
                            batchBody(requested.map { it to versionOf.getValue(it).toInt() })
                        )
                    }
                    return MockResponse().setResponseCode(400).setBody("unexpected request")
                }
            }
            val repo = harness.newRepository(client = clientWith(log), topFirstEnabled = true)
            val result = withTimeout(10_000L) { repo.syncLibraryWithResult(false) }
            assertTrue("top 304 must not fail the run: ${result.exceptionOrNull()}", result.isSuccess)
            val outcome = result.getOrThrow()
            assertEquals(500, outcome.papersChanged)
            assertEquals(0, outcome.skippedParseCount)
            assertEquals(0, outcome.pendingParseCount)
            assertEquals(500L, harness.dao.getSyncState()?.libraryVersion)
            assertEquals(500, harness.dao.items.size)
            assertEquals(1, topRequests.get())
            assertEquals(keys.chunked(50), log.itemKeyRequests)
            assertTrue(SafeCrashRecorder.getRecentNonFatals().none { it.contains("zotero_top_first") })
            assertEquals(SyncStage.COMPLETED, repo.syncProgress.value.stage)
            assertEquals(0, repo.syncProgress.value.retryAttempt)
        } finally {
            harness.close()
            SafeCrashRecorder.clearRecentNonFatalsForTest()
        }
    }

    @Test
    fun deletedPayloadNormalizationComesFromParserWithoutRepositoryRedistinct() = runBlocking {
        SafeCrashRecorder.clearRecentNonFatalsForTest()
        val log = OomOnRequestInterceptor { false }
        val harness = SyncTestHarness()
        try {
            harness.setUpCredentials()
            harness.dao.syncState = SyncStateEntity(libraryVersion = 10L, lastCollectionVersion = 10L)
            harness.dao.items["K1"] = ItemEntity(key = "K1", itemType = "journalArticle", title = "Paper K1", version = 1L)
            harness.dao.items["K2"] = ItemEntity(key = "K2", itemType = "journalArticle", title = "Paper K2", version = 1L)
            harness.server.dispatcher = object : Dispatcher() {
                override fun dispatch(request: RecordedRequest): MockResponse {
                    val url = request.requestUrl ?: return MockResponse().setResponseCode(400)
                    return when {
                        url.encodedPath.endsWith("/collections") -> jsonResponse(20, "[]")
                        url.encodedPath.endsWith("/deleted") -> jsonResponse(
                            20,
                            "{\"collections\":[],\"items\":[\" K2 \",\"K2\",\"\",\"K1\",\"K1\"]}"
                        )
                        url.encodedPath.endsWith("/items") && url.queryParameter("format") == "versions" ->
                            jsonResponse(20, "{}")
                        url.encodedPath.endsWith("/items") -> {
                            MockResponse().setResponseCode(400).setBody("unexpected item request")
                        }
                        else -> MockResponse().setResponseCode(400).setBody("unexpected request")
                    }
                }
            }
            val repo = harness.newRepository(client = clientWith(log))
            val result = withTimeout(5_000L) { repo.syncLibraryWithResult(false) }
            assertTrue("deleted normalization run must succeed: ${result.exceptionOrNull()}", result.isSuccess)
            val outcome = result.getOrThrow()
            assertEquals(10L, outcome.fromVersion)
            assertEquals(20L, outcome.toVersion)
            assertEquals(2, outcome.deletedCount)
            assertEquals(0, outcome.papersChanged)
            assertEquals(20L, harness.dao.getSyncState()?.libraryVersion)
            assertTrue(harness.dao.items["K1"]?.deleted == true)
            assertTrue(harness.dao.items["K2"]?.deleted == true)
            assertEquals(listOf(listOf("K2", "K1")), harness.dao.deleteChunkKeys)
            assertEquals(listOf(2), harness.dao.deleteChunkSizes)
            assertTrue(log.itemKeyRequests.isEmpty())
        } finally {
            harness.close()
            SafeCrashRecorder.clearRecentNonFatalsForTest()
        }
    }
    private fun attachmentJson(
        key: String,
        version: Int,
        filename: String,
        md5: String
    ): String = "{\"key\":\"$key\",\"version\":$version,\"data\":{\"key\":\"$key\",\"version\":$version," +
        "\"itemType\":\"attachment\",\"parentItem\":\"P1\",\"title\":\"PDF\",\"filename\":\"$filename\"," +
        "\"contentType\":\"application/pdf\",\"linkMode\":\"imported_file\",\"md5\":\"$md5\"}}"

    private fun seedAttachment(harness: SyncTestHarness) {
        harness.dao.attachments["ATT1"] = AttachmentEntity(
            key = "ATT1",
            parentItemKey = "P1",
            title = "PDF",
            filename = "old.pdf",
            contentType = "application/pdf",
            linkMode = "imported_file",
            md5 = "oldmd5",
            localCachePath = "/cache/old.pdf",
            version = 10L
        )
    }

    private fun attachmentChangeDispatcher(
        headerVersion: Int,
        versionOf: Map<String, Long>,
        attachmentJson: String
    ): Dispatcher = object : Dispatcher() {
        override fun dispatch(request: RecordedRequest): MockResponse {
            nonItemResponse(request, headerVersion, versionOf)?.let { return it }
            val url = request.requestUrl
            if (url?.encodedPath?.endsWith("/items") == true) {
                return jsonResponse(headerVersion, "[" + attachmentJson + "]")
            }
            return MockResponse().setResponseCode(400).setBody("unexpected request")
        }
    }

    @Test
    fun invalidateCallbackCancellationOnCommitPropagatesWithoutWatermarkAdvance() = runBlocking {
        SafeCrashRecorder.clearRecentNonFatalsForTest()
        val versionOf = mapOf("ATT1" to 11L)
        val harness = SyncTestHarness()
        try {
            harness.setUpCredentials()
            seedAttachment(harness)
            harness.server.dispatcher = attachmentChangeDispatcher(
                11,
                versionOf,
                attachmentJson("ATT1", 11, "new.pdf", "newmd5")
            )
            val repo = harness.newRepository(
                onInvalidateCachedFiles = { throw CancellationException("SENTINEL_INVALIDATE_CE") }
            )
            val result = withTimeout(5_000L) {
                runCatching { repo.syncLibraryWithResult(false) }
            }
            val thrown = result.exceptionOrNull()
            assertTrue("callback cancellation must propagate, got: $thrown", thrown is CancellationException)
            assertTrue(thrown?.message.orEmpty().contains("SENTINEL_INVALIDATE_CE"))
            assertEquals("new.pdf", harness.dao.attachments["ATT1"]?.filename)
            assertNull("invalidated cache path must be dropped", harness.dao.attachments["ATT1"]?.localCachePath)
            assertEquals(0L, harness.dao.getSyncState()?.libraryVersion ?: 0L)
            assertEquals(0, repo.syncProgress.value.skippedParseCount)
            assertEquals(0, repo.syncProgress.value.pendingParseCount)
            assertFalse(repo.syncProgress.value.isRunning)
            assertNull(repo.syncProgress.value.errorMessage)
            assertTrue(repo.syncProgress.value.stage != SyncStage.ERROR)
            val diags = SafeCrashRecorder.getRecentNonFatals()
            assertTrue(diags.none { it.contains("zotero_sync_batch_split") || it.contains("zotero_item_skipped_") })
            assertTrue(diags.none { it.contains("SENTINEL_INVALIDATE_CE") })
        } finally {
            harness.close()
            SafeCrashRecorder.clearRecentNonFatalsForTest()
        }
    }

    @Test
    fun invalidateCallbackOomOnCommitFailsRunWithoutWatermarkAdvance() = runBlocking {
        SafeCrashRecorder.clearRecentNonFatalsForTest()
        val versionOf = mapOf("ATT1" to 11L)
        val harness = SyncTestHarness()
        try {
            harness.setUpCredentials()
            seedAttachment(harness)
            harness.server.dispatcher = attachmentChangeDispatcher(
                11,
                versionOf,
                attachmentJson("ATT1", 11, "new.pdf", "newmd5")
            )
            val repo = harness.newRepository(
                onInvalidateCachedFiles = { throw OutOfMemoryError("SENTINEL_INVALIDATE_OOM") }
            )
            val result = withTimeout(5_000L) { repo.syncLibraryWithResult(false) }
            assertTrue("callback OOM must fail the run", result.isFailure)
            assertEquals("new.pdf", harness.dao.attachments["ATT1"]?.filename)
            assertNull("invalidated cache path must be dropped", harness.dao.attachments["ATT1"]?.localCachePath)
            assertEquals(0L, harness.dao.getSyncState()?.libraryVersion ?: 0L)
            val reason = harness.strings[R.string.data_zotero_sync_retry_later]
            assertTrue(repo.syncProgress.value.errorMessage.orEmpty().contains(reason))
            assertEquals(reason, harness.dao.getSyncState()?.lastError)
            assertEquals(SyncStage.ERROR, repo.syncProgress.value.stage)
            val diags = SafeCrashRecorder.getRecentNonFatals()
            assertTrue("expected fixed outer OOM tag, got: $diags", diags.any { it.contains("ZoteroSync:OutOfMemoryError") })
            assertTrue(diags.none { it.contains("zotero_sync_batch_split") || it.contains("zotero_item_skipped_") })
            assertTrue(diags.none { it.contains("SENTINEL_INVALIDATE_OOM") })
            assertTrue(!repo.syncProgress.value.errorMessage.orEmpty().contains("SENTINEL_INVALIDATE_OOM"))
        } finally {
            harness.close()
            SafeCrashRecorder.clearRecentNonFatalsForTest()
        }
    }

    @Test
    fun invalidateCallbackCancellationOnTopPrefetchPropagatesWithoutTopFirstDiagnostic() = runBlocking {
        SafeCrashRecorder.clearRecentNonFatalsForTest()
        val extraKeys = (0 until 499).map { "K" + it.toString().padStart(4, '0') }
        val versionOf: Map<String, Long> = LinkedHashMap<String, Long>().apply {
            put("ATT1", 11L)
            extraKeys.forEachIndexed { index, key -> put(key, (index + 12).toLong()) }
        }
        val log = OomOnRequestInterceptor { false }
        val harness = SyncTestHarness()
        try {
            harness.setUpCredentials()
            seedAttachment(harness)
            harness.server.dispatcher = object : Dispatcher() {
                override fun dispatch(request: RecordedRequest): MockResponse {
                    val url = request.requestUrl ?: return MockResponse().setResponseCode(400)
                    if (url.encodedPath.endsWith("/items/top")) {
                        return jsonResponse(510, "[" + attachmentJson("ATT1", 11, "new.pdf", "newmd5") + "]")
                            .addHeader("Total-Results", "1")
                    }
                    nonItemResponse(request, 510, versionOf)?.let { return it }
                    if (url.encodedPath.endsWith("/items")) {
                        return MockResponse().setResponseCode(400).setBody("unexpected item request")
                    }
                    return MockResponse().setResponseCode(400).setBody("unexpected request")
                }
            }
            val repo = harness.newRepository(
                client = clientWith(log),
                topFirstEnabled = true,
                onInvalidateCachedFiles = { throw CancellationException("SENTINEL_INVALIDATE_CE") }
            )
            val result = withTimeout(5_000L) {
                runCatching { repo.syncLibraryWithResult(false) }
            }
            val thrown = result.exceptionOrNull()
            assertTrue("top invalidation cancellation must propagate, got: $thrown", thrown is CancellationException)
            assertTrue(thrown?.message.orEmpty().contains("SENTINEL_INVALIDATE_CE"))
            assertEquals("new.pdf", harness.dao.attachments["ATT1"]?.filename)
            assertNull("invalidated cache path must be dropped", harness.dao.attachments["ATT1"]?.localCachePath)
            assertEquals(0L, harness.dao.getSyncState()?.libraryVersion ?: 0L)
            assertTrue("no item batch may run after top cancel", log.itemKeyRequests.isEmpty())
            assertTrue("top prefetch must have issued /items/top", log.requests.any { it.url.encodedPath.endsWith("/items/top") })
            assertFalse(repo.syncProgress.value.isRunning)
            assertNull(repo.syncProgress.value.errorMessage)
            assertTrue(repo.syncProgress.value.stage != SyncStage.ERROR)
            val diags = SafeCrashRecorder.getRecentNonFatals()
            assertTrue("cancel must not record zotero_top_first, got: $diags", diags.none { it.contains("zotero_top_first") })
            assertTrue(diags.none { it.contains("zotero_sync_batch_split") || it.contains("zotero_item_skipped_") })
            assertTrue(diags.none { it.contains("SENTINEL_INVALIDATE_CE") })
        } finally {
            harness.close()
            SafeCrashRecorder.clearRecentNonFatalsForTest()
        }
    }

    @Test
    fun invalidateCallbackOrdinaryExceptionStillBestEffort() = runBlocking {
        SafeCrashRecorder.clearRecentNonFatalsForTest()
        val versionOf = mapOf("ATT1" to 11L)
        val harness = SyncTestHarness()
        try {
            harness.setUpCredentials()
            seedAttachment(harness)
            harness.server.dispatcher = attachmentChangeDispatcher(
                11,
                versionOf,
                attachmentJson("ATT1", 11, "new.pdf", "newmd5")
            )
            val repo = harness.newRepository(
                onInvalidateCachedFiles = { throw RuntimeException("SENTINEL_INVALIDATE_RT") }
            )
            val result = withTimeout(5_000L) { repo.syncLibraryWithResult(false) }
            assertTrue("ordinary callback failure must stay best-effort: ${result.exceptionOrNull()}", result.isSuccess)
            val outcome = result.getOrThrow()
            assertEquals(1, outcome.attachmentsChanged)
            assertEquals(11L, outcome.toVersion)
            assertEquals(11L, harness.dao.getSyncState()?.libraryVersion)
            assertEquals("new.pdf", harness.dao.attachments["ATT1"]?.filename)
            assertNull("invalidated cache path must be dropped", harness.dao.attachments["ATT1"]?.localCachePath)
            assertEquals(0, repo.syncProgress.value.skippedParseCount)
            assertEquals(SyncStage.COMPLETED, repo.syncProgress.value.stage)
            val diags = SafeCrashRecorder.getRecentNonFatals()
            assertTrue(diags.none { it.contains("zotero_sync_batch_split") || it.contains("zotero_item_skipped_") })
        } finally {
            harness.close()
            SafeCrashRecorder.clearRecentNonFatalsForTest()
        }
    }
    @Test
    fun chainRetryBudgetBoundsRetriesAcrossSplitNodes() = runBlocking {
        SafeCrashRecorder.clearRecentNonFatalsForTest()
        val keys = (1..50).map { "CB" + it.toString().padStart(4, '0') }
        val versionOf: Map<String, Long> = keys.mapIndexed { index, key -> key to (index + 1).toLong() }.toMap()
        val left = keys.take(25)
        val right = keys.drop(25)
        val log = OomOnRequestInterceptor { false }
        val harness = SyncTestHarness()
        try {
            harness.setUpCredentials()
            val seen = java.util.concurrent.ConcurrentHashMap.newKeySet<String>()
            harness.server.dispatcher = object : Dispatcher() {
                override fun dispatch(request: RecordedRequest): MockResponse {
                    nonItemResponse(request, 50, versionOf)?.let { return it }
                    val url = request.requestUrl
                    if (url?.encodedPath?.endsWith("/items") == true) {
                        val requested = itemBatchKeys(request)
                        val signature = requested.joinToString(",")
                        if (seen.add(signature)) {
                            return MockResponse().setResponseCode(503).setBody("busy")
                        }
                        return jsonResponse(50, batchBody(requested.map { it to versionOf.getValue(it).toInt() }))
                    }
                    return MockResponse().setResponseCode(400).setBody("unexpected request")
                }
            }
            val policy = SyncRetryPolicy(
                maxRetries = 2,
                minDelayMs = 1L,
                baseDelayMs = 1L,
                maxDelayMs = 5L,
                minRequestIntervalMs = 0L
            )
            val repo = harness.newRepository(client = clientWith(log), retryPolicy = policy)
            installParser(repo) { text ->
                if (text.contains("\"key\":\"CB0001\"") && text.contains("\"key\":\"CB0050\"")) {
                    ResponseTooLargeException(1L, 2L, "items_batch")
                } else {
                    null
                }
            }
            try {
                val result = withTimeout(5_000L) { repo.syncLibraryWithResult(false) }
                assertTrue("retry budget exhaustion must fail the run", result.isFailure)
                val requests = log.itemKeyRequests
                assertEquals("root + left retried, right rejected at budget", 5, requests.size)
                assertTrue("item requests must stay <= 99 + maxRetries", requests.size <= 99 + 2)
                val retryAttempts = requests.size - requests.distinct().size
                assertTrue("shared retries across nodes must not exceed maxRetries=2, got $retryAttempts", retryAttempts <= 2)
                assertEquals(setOf(keys.first(), left.first(), right.first()), requests.map { it.first() }.toSet())
                assertEquals(left.toSet(), harness.dao.items.keys)
                assertTrue("right half must not be persisted", harness.dao.items.keys.none { it in right })
                assertEquals(25L, harness.dao.getSyncState()?.libraryVersion)
                val reason = harness.strings[R.string.data_zotero_sync_http_server_unavailable]
                assertTrue(repo.syncProgress.value.errorMessage.orEmpty().contains(reason))
                assertEquals(reason, harness.dao.getSyncState()?.lastError)
                assertEquals(0, repo.syncProgress.value.retryAttempt)
                val diags = SafeCrashRecorder.getRecentNonFatals()
                assertTrue(diags.any { it.contains("zotero_sync_batch_split") && it.contains("response size limit") })
                assertTrue(diags.none { it.contains("SENTINEL") || it.contains("CB0001") })
            } finally {
                resetParser(repo)
            }
        } finally {
            harness.close()
            SafeCrashRecorder.clearRecentNonFatalsForTest()
        }
    }

    @Test
    fun chainRetryBudgetExhaustionByElapsedTimeStopsRetries() = runBlocking {
        SafeCrashRecorder.clearRecentNonFatalsForTest()
        val key = "K0000001"
        val versionOf = mapOf(key to 5L)
        val clock = AtomicLong(0L)
        val itemAttempts = AtomicInteger(0)
        val harness = SyncTestHarness()
        try {
            harness.setUpCredentials()
            harness.server.dispatcher = object : Dispatcher() {
                override fun dispatch(request: RecordedRequest): MockResponse {
                    nonItemResponse(request, 5, versionOf)?.let { return it }
                    val url = request.requestUrl
                    if (url?.encodedPath?.endsWith("/items") == true) {
                        val attempt = itemAttempts.incrementAndGet()
                        if (attempt >= 2) clock.set(181_000_000_000L)
                        return MockResponse().setResponseCode(503).setBody("busy")
                    }
                    return MockResponse().setResponseCode(400).setBody("unexpected request")
                }
            }
            val repo = harness.newRepository()
            repo.nanoTime = { clock.get() }
            val result = withTimeout(5_000L) { repo.syncLibraryWithResult(false) }
            assertTrue("budget exhaustion must fail", result.isFailure)
            assertEquals("wall-clock budget must stop the retry loop at the second 503", 2, itemAttempts.get())
            val reason = harness.strings[R.string.data_zotero_sync_http_server_unavailable]
            assertTrue(repo.syncProgress.value.errorMessage.orEmpty().contains(reason))
            assertEquals(reason, harness.dao.getSyncState()?.lastError)
            assertEquals(0, repo.syncProgress.value.retryAttempt)
            assertEquals(0L, harness.dao.getSyncState()?.libraryVersion ?: 0L)
            assertTrue(SafeCrashRecorder.getRecentNonFatals().none { it.contains("zotero_sync_batch_split") })
        } finally {
            harness.close()
            SafeCrashRecorder.clearRecentNonFatalsForTest()
        }
    }

    @Test
    fun chainRetryBudgetElapsedIncludesSuccessfulChildTime() = runBlocking {
        SafeCrashRecorder.clearRecentNonFatalsForTest()
        val keys = listOf("K0", "K1")
        val versionOf = mapOf("K0" to 1L, "K1" to 2L)
        val clock = AtomicLong(0L)
        val log = OomOnRequestInterceptor { false }
        val harness = SyncTestHarness()
        try {
            harness.setUpCredentials()
            harness.server.dispatcher = object : Dispatcher() {
                override fun dispatch(request: RecordedRequest): MockResponse {
                    nonItemResponse(request, 2, versionOf)?.let { return it }
                    val url = request.requestUrl
                    if (url?.encodedPath?.endsWith("/items") == true) {
                        return when (itemBatchKeys(request)) {
                            listOf("K0") -> {
                                clock.set(181_000_000_000L)
                                jsonResponse(2, batchBody(listOf("K0" to 1)))
                            }
                            listOf("K1") -> MockResponse().setResponseCode(503).setBody("busy")
                            else -> jsonResponse(
                                2,
                                batchBody(itemBatchKeys(request).map { it to versionOf.getValue(it).toInt() })
                            )
                        }
                    }
                    return MockResponse().setResponseCode(400).setBody("unexpected request")
                }
            }
            val repo = harness.newRepository(client = clientWith(log))
            repo.nanoTime = { clock.get() }
            installParser(repo) { text ->
                if (text.contains("\"key\":\"K0\"") && text.contains("\"key\":\"K1\"")) {
                    ResponseTooLargeException(1L, 2L, "items_batch")
                } else {
                    null
                }
            }
            try {
                val result = withTimeout(5_000L) { repo.syncLibraryWithResult(false) }
                assertTrue("budget exhaustion on right child must fail the run", result.isFailure)
                assertEquals(
                    listOf(keys, listOf("K0"), listOf("K1")),
                    log.itemKeyRequests
                )
                assertEquals(setOf("K0"), harness.dao.items.keys)
                assertEquals(1L, harness.dao.getSyncState()?.libraryVersion)
                assertEquals(0, repo.syncProgress.value.retryAttempt)
                val reason = harness.strings[R.string.data_zotero_sync_http_server_unavailable]
                assertTrue(repo.syncProgress.value.errorMessage.orEmpty().contains(reason))
                assertEquals(reason, harness.dao.getSyncState()?.lastError)
                val diags = SafeCrashRecorder.getRecentNonFatals()
                assertTrue(
                    "root RTL split must be recorded with fixed tag, got: $diags",
                    diags.any { it.contains("zotero_sync_batch_split") && it.contains("item batch split: response size limit") }
                )
                assertTrue("failure must carry fixed outer tag, got: $diags", diags.any { it.contains("ZoteroSync:ZoteroSyncException") })
                assertTrue(diags.none { it.contains("K0") || it.contains("K1") || it.contains("SENTINEL") })
            } finally {
                resetParser(repo)
            }
        } finally {
            harness.close()
            SafeCrashRecorder.clearRecentNonFatalsForTest()
        }
    }

    @Test
    fun chainRetryBudgetElapsedStartsAtRootOomSplit() = runBlocking {
        SafeCrashRecorder.clearRecentNonFatalsForTest()
        val keys = listOf("K0", "K1")
        val versionOf = mapOf("K0" to 1L, "K1" to 2L)
        val clock = AtomicLong(0L)
        val log = OomOnRequestInterceptor { false }
        val harness = SyncTestHarness()
        try {
            harness.setUpCredentials()
            harness.server.dispatcher = object : Dispatcher() {
                override fun dispatch(request: RecordedRequest): MockResponse {
                    nonItemResponse(request, 2, versionOf)?.let { return it }
                    val url = request.requestUrl
                    if (url?.encodedPath?.endsWith("/items") == true) {
                        return when (itemBatchKeys(request)) {
                            listOf("K0") -> {
                                clock.set(181_000_000_000L)
                                jsonResponse(2, batchBody(listOf("K0" to 1)))
                            }
                            listOf("K1") -> MockResponse().setResponseCode(503).setBody("busy")
                            else -> jsonResponse(
                                2,
                                batchBody(itemBatchKeys(request).map { it to versionOf.getValue(it).toInt() })
                            )
                        }
                    }
                    return MockResponse().setResponseCode(400).setBody("unexpected request")
                }
            }
            val repo = harness.newRepository(client = clientWith(log))
            repo.nanoTime = { clock.get() }
            installParser(repo) { text ->
                if (text.contains("\"key\":\"K0\"") && text.contains("\"key\":\"K1\"")) {
                    OutOfMemoryError("SENTINEL_ROOT_OOM")
                } else {
                    null
                }
            }
            try {
                val result = withTimeout(5_000L) { repo.syncLibraryWithResult(false) }
                assertTrue("root OOM + elapsed budget must fail", result.isFailure)
                assertEquals(
                    listOf(keys, listOf("K0"), listOf("K1")),
                    log.itemKeyRequests
                )
                assertEquals(setOf("K0"), harness.dao.items.keys)
                assertEquals(1L, harness.dao.getSyncState()?.libraryVersion)
                assertEquals(0, repo.syncProgress.value.retryAttempt)
                val reason = harness.strings[R.string.data_zotero_sync_http_server_unavailable]
                assertTrue(repo.syncProgress.value.errorMessage.orEmpty().contains(reason))
                assertEquals(reason, harness.dao.getSyncState()?.lastError)
                val diags = SafeCrashRecorder.getRecentNonFatals()
                assertTrue(
                    "root OOM split must be recorded with fixed tag, got: $diags",
                    diags.any { it.contains("zotero_sync_batch_split") && it.contains("item batch split: memory limit") }
                )
                assertTrue("failure must carry fixed outer tag, got: $diags", diags.any { it.contains("ZoteroSync:ZoteroSyncException") })
                assertTrue(diags.none { it.contains("SENTINEL") || it.contains("K0") || it.contains("K1") })
            } finally {
                resetParser(repo)
            }
        } finally {
            harness.close()
            SafeCrashRecorder.clearRecentNonFatalsForTest()
        }
    }

    @Test
    fun normalChunkRetriesExactlyMaxRetriesUnchanged() = runBlocking {
        SafeCrashRecorder.clearRecentNonFatalsForTest()
        val key = "K0000001"
        val versionOf = mapOf(key to 1L)
        val log = OomOnRequestInterceptor { false }
        val harness = SyncTestHarness()
        try {
            harness.setUpCredentials()
            harness.server.dispatcher = object : Dispatcher() {
                override fun dispatch(request: RecordedRequest): MockResponse {
                    nonItemResponse(request, 1, versionOf)?.let { return it }
                    val url = request.requestUrl
                    if (url?.encodedPath?.endsWith("/items") == true) {
                        return MockResponse().setResponseCode(503).setBody("busy")
                    }
                    return MockResponse().setResponseCode(400).setBody("unexpected request")
                }
            }
            val repo = harness.newRepository(client = clientWith(log))
            val result = withTimeout(5_000L) { repo.syncLibraryWithResult(false) }
            assertTrue("exhausted retries must fail", result.isFailure)
            assertEquals("unsplit 503 chunk must make exactly 1 + maxRetries requests", 7, log.itemKeyRequests.size)
            assertTrue(log.itemKeyRequests.all { it == listOf(key) })
            val reason = harness.strings[R.string.data_zotero_sync_http_server_unavailable]
            assertTrue(repo.syncProgress.value.errorMessage.orEmpty().contains(reason))
            assertEquals(reason, harness.dao.getSyncState()?.lastError)
            assertEquals(0, repo.syncProgress.value.retryAttempt)
            assertTrue(SafeCrashRecorder.getRecentNonFatals().none { it.contains("zotero_sync_batch_split") })
        } finally {
            harness.close()
            SafeCrashRecorder.clearRecentNonFatalsForTest()
        }
    }

    @Test
    fun successBackoffCooldownStillHonoredAfterSplit() = runBlocking {
        SafeCrashRecorder.clearRecentNonFatalsForTest()
        val keys = listOf("K0", "K1")
        val versionOf = mapOf("K0" to 1L, "K1" to 2L)
        val log = OomOnRequestInterceptor { false }
        val harness = SyncTestHarness()
        try {
            harness.setUpCredentials()
            harness.server.dispatcher = object : Dispatcher() {
                override fun dispatch(request: RecordedRequest): MockResponse {
                    nonItemResponse(request, 2, versionOf)?.let { return it }
                    val url = request.requestUrl
                    if (url?.encodedPath?.endsWith("/items") == true) {
                        val requested = itemBatchKeys(request)
                        val response = jsonResponse(
                            2,
                            batchBody(requested.map { it to versionOf.getValue(it).toInt() })
                        )
                        if (requested == listOf("K0")) response.addHeader("Backoff", "1")
                        return response
                    }
                    return MockResponse().setResponseCode(400).setBody("unexpected request")
                }
            }
            val repo = harness.newRepository(client = clientWith(log))
            installParser(repo) { text ->
                if (text.contains("\"key\":\"K0\"") && text.contains("\"key\":\"K1\"")) {
                    ResponseTooLargeException(1L, 2L, "items_batch")
                } else {
                    null
                }
            }
            try {
                val started = System.nanoTime()
                val result = withTimeout(5_000L) { repo.syncLibraryWithResult(false) }
                val elapsedMs = (System.nanoTime() - started) / 1_000_000L
                assertTrue("success Backoff split run must succeed: ${result.exceptionOrNull()}", result.isSuccess)
                val outcome = result.getOrThrow()
                assertEquals(2, outcome.papersChanged)
                assertEquals(2L, outcome.toVersion)
                assertEquals(2L, harness.dao.getSyncState()?.libraryVersion)
                assertEquals(listOf(keys, listOf("K0"), listOf("K1")), log.itemKeyRequests)
                assertTrue("child request must wait for the success Backoff (elapsed=${elapsedMs}ms)", elapsedMs >= 900L)
                assertEquals(0, repo.syncProgress.value.retryAttempt)
                assertEquals(SyncStage.COMPLETED, repo.syncProgress.value.stage)
            } finally {
                resetParser(repo)
            }
        } finally {
            harness.close()
            SafeCrashRecorder.clearRecentNonFatalsForTest()
        }
    }
    @Test
    fun unidentifiedUsesTopLevelKeyAcrossSplits() = runBlocking {
        SafeCrashRecorder.clearRecentNonFatalsForTest()
        val keys = listOf("K0", "K1", "K2", "K3")
        val versionOf = mapOf("K0" to 10L, "K1" to 11L, "K2" to 12L, "K3" to 13L)
        val log = OomOnRequestInterceptor { false }
        val harness = SyncTestHarness()
        try {
            harness.setUpCredentials()
            harness.server.dispatcher = object : Dispatcher() {
                override fun dispatch(request: RecordedRequest): MockResponse {
                    nonItemResponse(request, 13, versionOf)?.let { return it }
                    val url = request.requestUrl
                    if (url?.encodedPath?.endsWith("/items") == true) {
                        val requested = itemBatchKeys(request)
                        val body = if (requested == listOf("K2", "K3")) {
                            "[" + minimalItemJson("K2", 12) + "," + minimalItemJson("K3", 13) + ",{}]"
                        } else {
                            batchBody(requested.map { it to versionOf.getValue(it).toInt() })
                        }
                        return jsonResponse(13, body)
                    }
                    return MockResponse().setResponseCode(400).setBody("unexpected request")
                }
            }
            val repo = harness.newRepository(client = clientWith(log))
            installParser(repo) { text ->
                if (text.contains("\"key\":\"K0\"") && text.contains("\"key\":\"K3\"")) {
                    ResponseTooLargeException(1L, 2L, "items_batch")
                } else {
                    null
                }
            }
            try {
                val result = withTimeout(5_000L) { repo.syncLibraryWithResult(false) }
                assertTrue("split unidentified run must succeed: ${result.exceptionOrNull()}", result.isSuccess)
                val outcome = result.getOrThrow()
                assertEquals(1, outcome.pendingParseCount)
                assertEquals(0, outcome.skippedParseCount)
                assertEquals("completing right-half checkpoint is reported", 9L, outcome.toVersion)
                assertEquals("clean left checkpoint 11 must survive final commit", 11L, harness.dao.getSyncState()?.libraryVersion)
                assertEquals("baseline records the highest applied item version", 13L, harness.prefs.parseFailureAppliedThroughVersion)
                assertEquals(4, harness.dao.items.size)
                val counts = harness.prefs.parseFailureCounts
                assertEquals("only the top-level chunk key may be written", setOf("__unidentified_K0_K3"), counts.keys)
                assertEquals(1, counts["__unidentified_K0_K3"])
                assertTrue(counts.keys.none { it.contains("K0_K1") || it.contains("K2_K3") })
                assertEquals(
                    listOf(keys, listOf("K0", "K1"), listOf("K2", "K3")),
                    log.itemKeyRequests
                )
            } finally {
                resetParser(repo)
            }
        } finally {
            harness.close()
            SafeCrashRecorder.clearRecentNonFatalsForTest()
        }
    }

    @Test
    fun splitUnidentifiedThreeRunsQuarantineWithAlternatingSplitShapes() = runBlocking {
        SafeCrashRecorder.clearRecentNonFatalsForTest()
        val keys = listOf("K0", "K1", "K2", "K3")
        val versionOf = mapOf("K0" to 10L, "K1" to 11L, "K2" to 12L, "K3" to 13L)
        val topKey = "__unidentified_K0_K3"
        val failRoot = java.util.concurrent.atomic.AtomicBoolean(true)
        // F-5 makes a clean left half commit checkpoint 11 (sortedKeys[mid].value - 1), which
        // would advance the persisted watermark above the cap 9 and change the next run's
        // top-level chunk key to __unidentified_K2_K3. Round 1 therefore also carries one
        // unidentified record in the left half so its local cap keeps the chunk at 9 and the
        // same top-level key can accumulate attempts 1 -> 2 -> 3 across the three runs.
        val leftUnidentifiedPending = java.util.concurrent.atomic.AtomicBoolean(false)
        val harness = SyncTestHarness()
        try {
            harness.setUpCredentials()
            harness.server.dispatcher = object : Dispatcher() {
                override fun dispatch(request: RecordedRequest): MockResponse {
                    nonItemResponse(request, 13, versionOf)?.let { return it }
                    val url = request.requestUrl
                    if (url?.encodedPath?.endsWith("/items") == true) {
                        val requested = itemBatchKeys(request)
                        val body = when (requested) {
                            listOf("K0", "K1", "K2", "K3") ->
                                "[" + keys.joinToString(",") { minimalItemJson(it, versionOf.getValue(it).toInt()) } + ",{}]"
                            listOf("K0", "K1") -> if (leftUnidentifiedPending.get()) {
                                "[" + minimalItemJson("K0", 10) + "," + minimalItemJson("K1", 11) + ",{}]"
                            } else {
                                batchBody(listOf("K0" to 10, "K1" to 11))
                            }
                            listOf("K2", "K3") ->
                                "[" + minimalItemJson("K2", 12) + "," + minimalItemJson("K3", 13) + ",{}]"
                            else -> batchBody(requested.map { it to versionOf.getValue(it).toInt() })
                        }
                        return jsonResponse(13, body)
                    }
                    return MockResponse().setResponseCode(400).setBody("unexpected request")
                }
            }
            val expectations = listOf(
                Triple(1, 2, 0),
                Triple(2, 1, 0),
                Triple(3, 0, 1)
            )
            for ((round, expectedPending, expectedSkipped) in expectations) {
                failRoot.set(round != 2)
                leftUnidentifiedPending.set(round == 1)
                val log = OomOnRequestInterceptor { false }
                val repo = harness.newRepository(client = clientWith(log))
                installParser(repo) { text ->
                    if (failRoot.get() &&
                        text.contains("\"key\":\"K0\"") &&
                        text.contains("\"key\":\"K3\"")
                    ) {
                        ResponseTooLargeException(1L, 2L, "items_batch")
                    } else {
                        null
                    }
                }
                try {
                    val result = withTimeout(5_000L) { repo.syncLibraryWithResult(false) }
                    assertTrue("round $round must succeed: ${result.exceptionOrNull()}", result.isSuccess)
                    val outcome = result.getOrThrow()
                    assertEquals("round $round pending", expectedPending, outcome.pendingParseCount)
                    assertEquals("round $round skipped", expectedSkipped, outcome.skippedParseCount)
                    assertEquals("round $round attempts", round, harness.prefs.parseFailureCounts[topKey])
                    val expectedWatermark = if (round == 3) 13L else 9L
                    assertEquals("round $round watermark", expectedWatermark, harness.dao.getSyncState()?.libraryVersion)
                    assertEquals("round $round toVersion", expectedWatermark, outcome.toVersion)
                    if (round == 2) {
                        assertEquals("round 2 must not split", 1, log.itemKeyRequests.size)
                        assertEquals(listOf(keys), log.itemKeyRequests)
                    } else {
                        assertEquals("round $round split requests", 3, log.itemKeyRequests.size)
                    }
                    if (round == 3) {
                        assertEquals(0L, harness.prefs.parseFailureAppliedThroughVersion)
                    } else {
                        assertTrue(harness.prefs.parseFailureAppliedThroughVersion > 0L)
                    }
                } finally {
                    resetParser(repo)
                }
            }
        } finally {
            harness.close()
            SafeCrashRecorder.clearRecentNonFatalsForTest()
        }
    }

    @Test
    fun splitUnidentifiedLeftThenRightFailsKeepsTopKeyCountCappedWatermarkAndPendingBaseline() = runBlocking {
        SafeCrashRecorder.clearRecentNonFatalsForTest()
        val keys = listOf("K0", "K1")
        val versionOf = mapOf("K0" to 10L, "K1" to 11L)
        val topKey = "__unidentified_K0_K1"
        val failRoot = java.util.concurrent.atomic.AtomicBoolean(true)
        val harness = SyncTestHarness()
        try {
            harness.setUpCredentials()
            harness.prefs.parseFailureCounts = mapOf(topKey to 1)
            harness.server.dispatcher = object : Dispatcher() {
                override fun dispatch(request: RecordedRequest): MockResponse {
                    nonItemResponse(request, 11, versionOf)?.let { return it }
                    val url = request.requestUrl
                    if (url?.encodedPath?.endsWith("/items") == true) {
                        return when (itemBatchKeys(request)) {
                            listOf("K0") -> jsonResponse(11, "[" + minimalItemJson("K0", 10) + ",{}]")
                            listOf("K1") -> MockResponse().setResponseCode(500).setBody("boom")
                            else -> jsonResponse(
                                11,
                                batchBody(itemBatchKeys(request).map { it to versionOf.getValue(it).toInt() })
                            )
                        }
                    }
                    return MockResponse().setResponseCode(400).setBody("unexpected request")
                }
            }
            val log1 = OomOnRequestInterceptor { false }
            val repo1 = harness.newRepository(client = clientWith(log1), retryPolicy = SyncRetryPolicy(
                maxRetries = 0,
                minDelayMs = 1L,
                baseDelayMs = 1L,
                maxDelayMs = 5L,
                minRequestIntervalMs = 0L
            ))
            installParser(repo1) { text ->
                if (failRoot.get() && text.contains("\"key\":\"K0\"") && text.contains("\"key\":\"K1\"")) {
                    ResponseTooLargeException(1L, 2L, "items_batch")
                } else {
                    null
                }
            }
            try {
                val first = withTimeout(5_000L) { repo1.syncLibraryWithResult(false) }
                assertTrue("first run with right failure must fail", first.isFailure)
                assertEquals("left commit must leave preset top-key count unchanged", mapOf(topKey to 1), harness.prefs.parseFailureCounts)
                assertEquals("applied-through must be left maxAppliedVersion", 10L, harness.prefs.parseFailureAppliedThroughVersion)
                assertEquals("watermark must stay capped at topFirst-1", 9L, harness.dao.getSyncState()?.libraryVersion)
                assertEquals("left prefix must be persisted", setOf("K0"), harness.dao.items.keys)
                assertEquals(
                    listOf(keys, listOf("K0"), listOf("K1")),
                    log1.itemKeyRequests
                )
                val reason = harness.strings[R.string.data_zotero_sync_http_server_unavailable]
                assertTrue(repo1.syncProgress.value.errorMessage.orEmpty().contains(reason))
                assertEquals(reason, harness.dao.getSyncState()?.lastError)
            } finally {
                resetParser(repo1)
            }

            failRoot.set(false)
            val log2 = OomOnRequestInterceptor { false }
            val repo2 = harness.newRepository(client = clientWith(log2))
            val second = withTimeout(5_000L) { repo2.syncLibraryWithResult(false) }
            assertTrue("healing run must succeed: ${second.exceptionOrNull()}", second.isSuccess)
            val outcome = second.getOrThrow()
            assertEquals("next run must refetch from cap 9", listOf(keys), log2.itemKeyRequests)
            assertEquals(1, outcome.papersChanged)
            assertEquals("left half replayed must be deduped", 1, outcome.replayedDuplicateCount)
            assertEquals(0, outcome.pendingParseCount)
            assertEquals(0, outcome.skippedParseCount)
            assertEquals(11L, harness.dao.getSyncState()?.libraryVersion)
            assertTrue("healed run must clear the top key", harness.prefs.parseFailureCounts.isEmpty())
            assertEquals(0L, harness.prefs.parseFailureAppliedThroughVersion)
        } finally {
            harness.close()
            SafeCrashRecorder.clearRecentNonFatalsForTest()
        }
    }

    @Test
    fun splitUnidentifiedSuccessCleanupRemovesTopKeyAndResetsAppliedThrough() = runBlocking {
        SafeCrashRecorder.clearRecentNonFatalsForTest()
        val keys = listOf("K0", "K1")
        val versionOf = mapOf("K0" to 10L, "K1" to 11L)
        val topKey = "__unidentified_K0_K1"
        val harness = SyncTestHarness()
        try {
            harness.setUpCredentials()
            harness.dao.syncState = SyncStateEntity(libraryVersion = 9L, lastCollectionVersion = 9L)
            harness.dao.items["K0"] = ItemEntity(key = "K0", itemType = "journalArticle", title = "Paper K0", version = 10L)
            harness.prefs.parseFailureCounts = mapOf(topKey to 1)
            harness.prefs.parseFailureAppliedThroughVersion = 10L
            harness.server.dispatcher = object : Dispatcher() {
                override fun dispatch(request: RecordedRequest): MockResponse {
                    nonItemResponse(request, 11, versionOf)?.let { return it }
                    val url = request.requestUrl
                    if (url?.encodedPath?.endsWith("/items") == true) {
                        val requested = itemBatchKeys(request)
                        return jsonResponse(
                            11,
                            batchBody(requested.map { it to versionOf.getValue(it).toInt() })
                        )
                    }
                    return MockResponse().setResponseCode(400).setBody("unexpected request")
                }
            }
            val log = OomOnRequestInterceptor { false }
            val repo = harness.newRepository(client = clientWith(log))
            installParser(repo) { text ->
                if (text.contains("\"key\":\"K0\"") && text.contains("\"key\":\"K1\"")) {
                    ResponseTooLargeException(1L, 2L, "items_batch")
                } else {
                    null
                }
            }
            try {
                val result = withTimeout(5_000L) { repo.syncLibraryWithResult(false) }
                assertTrue("healing split run must succeed: ${result.exceptionOrNull()}", result.isSuccess)
                val outcome = result.getOrThrow()
                assertEquals(9L, outcome.fromVersion)
                assertEquals(11L, outcome.toVersion)
                assertEquals(11L, harness.dao.getSyncState()?.libraryVersion)
                assertEquals(1, outcome.papersChanged)
                assertEquals(1, outcome.replayedDuplicateCount)
                assertEquals(0, outcome.pendingParseCount)
                assertEquals(0, outcome.skippedParseCount)
                assertTrue("healed run must remove the top key", harness.prefs.parseFailureCounts.isEmpty())
                assertEquals(0L, harness.prefs.parseFailureAppliedThroughVersion)
                assertEquals(
                    listOf(keys, listOf("K0"), listOf("K1")),
                    log.itemKeyRequests
                )
            } finally {
                resetParser(repo)
            }
        } finally {
            harness.close()
            SafeCrashRecorder.clearRecentNonFatalsForTest()
        }
    }
    @Test
    fun unidentifiedWithFloorImmediateQuarantineOnSplit() = runBlocking {
        SafeCrashRecorder.clearRecentNonFatalsForTest()
        val keys = listOf("K0", "K1")
        val versionOf = mapOf("K0" to 9L, "K1" to 15L)
        val log = OomOnRequestInterceptor { false }
        val harness = SyncTestHarness()
        try {
            harness.setUpCredentials()
            harness.dao.syncState = SyncStateEntity(libraryVersion = 10L, lastCollectionVersion = 10L)
            harness.server.dispatcher = object : Dispatcher() {
                override fun dispatch(request: RecordedRequest): MockResponse {
                    nonItemResponse(request, 15, versionOf)?.let { return it }
                    val url = request.requestUrl
                    if (url?.encodedPath?.endsWith("/items") == true) {
                        val requested = itemBatchKeys(request)
                        return if (requested == listOf("K1")) {
                            jsonResponse(15, "[" + minimalItemJson("K1", 15) + ",{}]")
                        } else {
                            jsonResponse(15, batchBody(requested.map { it to versionOf.getValue(it).toInt() }))
                        }
                    }
                    return MockResponse().setResponseCode(400).setBody("unexpected request")
                }
            }
            val repo = harness.newRepository(client = clientWith(log))
            installParser(repo) { text ->
                if (text.contains("\"key\":\"K0\"") && text.contains("\"key\":\"K1\"")) {
                    ResponseTooLargeException(1L, 2L, "items_batch")
                } else {
                    null
                }
            }
            try {
                val result = withTimeout(5_000L) { repo.syncLibraryWithResult(forceFullSync = true) }
                assertTrue("forced full split run must succeed: ${result.exceptionOrNull()}", result.isSuccess)
                val outcome = result.getOrThrow()
                assertTrue(outcome.isFullSync)
                assertEquals("floor replay must quarantine unidentified immediately", 0, outcome.pendingParseCount)
                assertEquals(1, outcome.skippedParseCount)
                assertEquals(15L, outcome.toVersion)
                assertEquals(15L, harness.dao.getSyncState()?.libraryVersion)
                assertTrue("no pending parse key may be stored", harness.prefs.parseFailureCounts.isEmpty())
                assertEquals(0L, harness.prefs.parseFailureAppliedThroughVersion)
                assertEquals("both listed items must still persist", setOf("K0", "K1"), harness.dao.items.keys)
                assertEquals(
                    listOf(keys, listOf("K0"), listOf("K1")),
                    log.itemKeyRequests
                )
                val diags = SafeCrashRecorder.getRecentNonFatals()
                assertTrue(diags.any { it.contains("zotero_sync_batch_split") })
                assertTrue(
                    "quarantine below floor is not an item skip diagnostic",
                    diags.none { it.contains("zotero_item_skipped_") }
                )
            } finally {
                resetParser(repo)
            }
        } finally {
            harness.close()
            SafeCrashRecorder.clearRecentNonFatalsForTest()
        }
    }

    @Test
    fun splitUnidentifiedLeftCommitLeafSkipRightKeepsCap() = runBlocking {
        SafeCrashRecorder.clearRecentNonFatalsForTest()
        val keys = listOf("K0", "K1", "K2", "K3")
        val versionOf = mapOf("K0" to 10L, "K1" to 11L, "K2" to 12L, "K3" to 13L)
        val log = OomOnRequestInterceptor { false }
        val harness = SyncTestHarness()
        try {
            harness.setUpCredentials()
            harness.server.dispatcher = object : Dispatcher() {
                override fun dispatch(request: RecordedRequest): MockResponse {
                    nonItemResponse(request, 13, versionOf)?.let { return it }
                    val url = request.requestUrl
                    if (url?.encodedPath?.endsWith("/items") == true) {
                        val requested = itemBatchKeys(request)
                        val body = when (requested) {
                            listOf("K0", "K1") -> "[" + minimalItemJson("K0", 10) + "," + minimalItemJson("K1", 11) + ",{}]"
                            listOf("K2", "K3") -> "[" + minimalItemJson("K2", 12) + "," + minimalItemJson("K3", 13) + "]"
                            else -> batchBody(requested.map { it to versionOf.getValue(it).toInt() })
                        }
                        return jsonResponse(13, body)
                    }
                    return MockResponse().setResponseCode(400).setBody("unexpected request")
                }
            }
            val repo = harness.newRepository(client = clientWith(log))
            installParser(repo) { text ->
                when {
                    text.contains("\"key\":\"K0\"") && text.contains("\"key\":\"K3\"") ->
                        ResponseTooLargeException(1L, 2L, "items_batch")
                    text.contains("\"key\":\"K2\"") && text.contains("\"key\":\"K3\"") ->
                        ResponseTooLargeException(1L, 2L, "items_batch")
                    text.contains("\"key\":\"K3\"") ->
                        ResponseTooLargeException(1L, 2L, "items_batch")
                    else -> null
                }
            }
            try {
                val result = withTimeout(5_000L) { repo.syncLibraryWithResult(false) }
                assertTrue("split with leaf skip must succeed: ${result.exceptionOrNull()}", result.isSuccess)
                val outcome = result.getOrThrow()
                assertEquals(1, outcome.pendingParseCount)
                assertEquals(1, outcome.skippedParseCount)
                assertEquals(3, outcome.papersChanged)
                assertEquals(9L, outcome.toVersion)
                assertEquals("cap from right completing chunk must win", 9L, harness.dao.getSyncState()?.libraryVersion)
                assertEquals(setOf("K0", "K1", "K2"), harness.dao.items.keys)
                assertEquals(mapOf("__unidentified_K0_K3" to 1), harness.prefs.parseFailureCounts)
                assertEquals(
                    listOf(keys, listOf("K0", "K1"), listOf("K2", "K3"), listOf("K2"), listOf("K3")),
                    log.itemKeyRequests
                )
                val diags = SafeCrashRecorder.getRecentNonFatals()
                assertEquals("split diagnostic once", 1, diags.count { it.contains("zotero_sync_batch_split") })
                assertEquals("leaf skip diagnostic once", 1, diags.count { it.contains("zotero_item_skipped_oversized") })
                assertTrue(diags.none { it.contains("K0") || it.contains("K3") || it.contains("SENTINEL") })
            } finally {
                resetParser(repo)
            }
        } finally {
            harness.close()
            SafeCrashRecorder.clearRecentNonFatalsForTest()
        }
    }

    @Test
    fun splitUnidentifiedFirstRunInterruptedLeavesNoPendingKeyResidual() = runBlocking {
        SafeCrashRecorder.clearRecentNonFatalsForTest()
        val keys = listOf("K0", "K1")
        val versionOf = mapOf("K0" to 10L, "K1" to 11L)
        val topKey = "__unidentified_K0_K1"
        val failRoot = java.util.concurrent.atomic.AtomicBoolean(true)
        val harness = SyncTestHarness()
        try {
            harness.setUpCredentials()
            harness.server.dispatcher = object : Dispatcher() {
                override fun dispatch(request: RecordedRequest): MockResponse {
                    nonItemResponse(request, 11, versionOf)?.let { return it }
                    val url = request.requestUrl
                    if (url?.encodedPath?.endsWith("/items") == true) {
                        return when (itemBatchKeys(request)) {
                            listOf("K0") -> jsonResponse(11, "[" + minimalItemJson("K0", 10) + ",{}]")
                            listOf("K1") -> MockResponse().setResponseCode(503)
                                .addHeader("Retry-After", "30")
                                .setBody("busy")
                            else -> jsonResponse(
                                11,
                                "[" + minimalItemJson("K0", 10) + "," + minimalItemJson("K1", 11) + ",{}]"
                            )
                        }
                    }
                    return MockResponse().setResponseCode(400).setBody("unexpected request")
                }
            }
            val log = OomOnRequestInterceptor { false }
            val repo = harness.newRepository(client = clientWith(log))
            installParser(repo) { text ->
                if (failRoot.get() && text.contains("\"key\":\"K0\"") && text.contains("\"key\":\"K1\"")) {
                    ResponseTooLargeException(1L, 2L, "items_batch")
                } else {
                    null
                }
            }
            var returned: Result<SyncOutcome>? = null
            var thrown: Throwable? = null
            val job = launch(Dispatchers.IO) {
                try {
                    returned = repo.syncLibraryWithResult(false)
                } catch (e: Throwable) {
                    thrown = e
                    throw e
                }
            }
            try {
                val observed = withTimeoutOrNull(5_000L) {
                    while (repo.syncProgress.value.retryAttempt < 1) delay(20L)
                    true
                }
                assertTrue("expected right-half retry wait before cancel", observed == true)
                withTimeout(5_000L) { job.cancelAndJoin() }
            } finally {
                if (job.isActive) withTimeout(5_000L) { job.cancelAndJoin() }
                resetParser(repo)
            }
            assertTrue("first run must propagate cancellation", thrown is CancellationException)
            assertNull(returned)
            assertEquals("cancelled run must not publish pending key", emptyMap<String, Int>(), harness.prefs.parseFailureCounts)
            assertEquals(0L, harness.prefs.parseFailureAppliedThroughVersion)
            assertEquals("left checkpoint must remain", 9L, harness.dao.getSyncState()?.libraryVersion)
            assertEquals(setOf("K0"), harness.dao.items.keys)
            assertEquals(listOf(keys, listOf("K0"), listOf("K1")), log.itemKeyRequests)
            val diags = SafeCrashRecorder.getRecentNonFatals()
            assertTrue(diags.none { it.contains("zotero_item_skipped_") || it.contains(topKey) })

            failRoot.set(false)
            val log2 = OomOnRequestInterceptor { false }
            val repo2 = harness.newRepository(client = clientWith(log2))
            val second = withTimeout(5_000L) { repo2.syncLibraryWithResult(false) }
            assertTrue("second run must succeed: ${second.exceptionOrNull()}", second.isSuccess)
            val outcome = second.getOrThrow()
            assertEquals(1, outcome.pendingParseCount)
            assertEquals(0, outcome.skippedParseCount)
            assertEquals(9L, outcome.toVersion)
            assertEquals(9L, harness.dao.getSyncState()?.libraryVersion)
            assertEquals("count must restart from 1 with no residual pending key", 1, harness.prefs.parseFailureCounts[topKey])
            assertEquals(11L, harness.prefs.parseFailureAppliedThroughVersion)
            assertEquals(listOf(keys), log2.itemKeyRequests)
        } finally {
            harness.close()
            SafeCrashRecorder.clearRecentNonFatalsForTest()
        }
    }

    @Test
    fun splitCleanLeftUnidentifiedRightRefetchesRightKeys() = runBlocking {
        SafeCrashRecorder.clearRecentNonFatalsForTest()
        // F-5: clean left half commits checkpoint 25, right half completes with an unidentified
        // record (cap 24, reported toVersion 24). The final commit must preserve the highest
        // reached watermark 25 so the next run starts at since=25 and refetches only the right key.
        // Residual §7.1 #19: an extra non-requested malformed record at or below the left
        // checkpoint is not refetched after the split commits past it.
        val keys = listOf("K0", "K1")
        val versionOf = mapOf("K0" to 25L, "K1" to 26L)
        val topKey = "__unidentified_K0_K1"
        val failRoot = java.util.concurrent.atomic.AtomicBoolean(true)
        val unidentifiedPending = java.util.concurrent.atomic.AtomicBoolean(true)
        val harness = SyncTestHarness()
        try {
            harness.setUpCredentials()
            harness.server.dispatcher = object : Dispatcher() {
                override fun dispatch(request: RecordedRequest): MockResponse {
                    nonItemResponse(request, 26, versionOf)?.let { return it }
                    val url = request.requestUrl
                    if (url?.encodedPath?.endsWith("/items") == true) {
                        val requested = itemBatchKeys(request)
                        return when {
                            requested == listOf("K0") ->
                                jsonResponse(26, "[" + minimalItemJson("K0", 25) + "]")
                            requested == listOf("K1") && unidentifiedPending.get() ->
                                jsonResponse(26, "[" + minimalItemJson("K1", 26) + ",{}]")
                            else -> jsonResponse(
                                26,
                                batchBody(requested.map { it to versionOf.getValue(it).toInt() })
                            )
                        }
                    }
                    return MockResponse().setResponseCode(400).setBody("unexpected request")
                }
            }
            val log1 = OomOnRequestInterceptor { false }
            val repo1 = harness.newRepository(client = clientWith(log1))
            installParser(repo1) { text ->
                if (failRoot.get() && text.contains("\"key\":\"K0\"") && text.contains("\"key\":\"K1\"")) {
                    ResponseTooLargeException(1L, 2L, "items_batch")
                } else {
                    null
                }
            }
            try {
                val first = withTimeout(5_000L) { repo1.syncLibraryWithResult(false) }
                assertTrue("split clean/unidentified run must succeed: ${first.exceptionOrNull()}", first.isSuccess)
                val outcome = first.getOrThrow()
                assertEquals(1, outcome.pendingParseCount)
                assertEquals(0, outcome.skippedParseCount)
                assertEquals("completing right-half checkpoint is reported", 24L, outcome.toVersion)
                assertEquals("clean left checkpoint 25 must survive final commit", 25L, harness.dao.getSyncState()?.libraryVersion)
                assertEquals(mapOf(topKey to 1), harness.prefs.parseFailureCounts)
                assertEquals(26L, harness.prefs.parseFailureAppliedThroughVersion)
                assertEquals(setOf("K0", "K1"), harness.dao.items.keys)
                assertEquals(
                    listOf(keys, listOf("K0"), listOf("K1")),
                    log1.itemKeyRequests
                )
            } finally {
                resetParser(repo1)
            }

            failRoot.set(false)
            unidentifiedPending.set(false)
            val log2 = OomOnRequestInterceptor { false }
            val repo2 = harness.newRepository(client = clientWith(log2))
            val second = withTimeout(5_000L) { repo2.syncLibraryWithResult(false) }
            assertTrue("follow-up run must succeed: ${second.exceptionOrNull()}", second.isSuccess)
            val healed = second.getOrThrow()
            assertEquals("next run must refetch only the right key (since=25)", listOf(listOf("K1")), log2.itemKeyRequests)
            assertTrue(log2.itemKeyRequests.flatten().none { it == "K0" })
            assertEquals(0, healed.pendingParseCount)
            assertEquals(0, healed.skippedParseCount)
            assertEquals(26L, healed.toVersion)
            assertEquals(26L, harness.dao.getSyncState()?.libraryVersion)
            assertEquals(
                "a successful run must prune the synthetic key left behind by the drifted chunk boundary",
                emptyMap<String, Int>(),
                harness.prefs.parseFailureCounts
            )
            assertEquals(0L, harness.prefs.parseFailureAppliedThroughVersion)
        } finally {
            harness.close()
            SafeCrashRecorder.clearRecentNonFatalsForTest()
        }
    }

    @Test
    fun splitCleanLeftUnidentifiedRightDriftPrunesStaleKeyAndHealsOnFourthRun() = runBlocking {
        SafeCrashRecorder.clearRecentNonFatalsForTest()
        val keys = listOf("K0", "K1", "K2", "K3")
        val versionOf = mapOf("K0" to 10L, "K1" to 11L, "K2" to 12L, "K3" to 13L)
        val initialTopKey = "__unidentified_K0_K3"
        val driftedTopKey = "__unidentified_K2_K3"
        val failRoot = java.util.concurrent.atomic.AtomicBoolean(true)
        val unidentifiedRight = java.util.concurrent.atomic.AtomicBoolean(true)
        val harness = SyncTestHarness()
        try {
            harness.setUpCredentials()
            harness.server.dispatcher = object : Dispatcher() {
                override fun dispatch(request: RecordedRequest): MockResponse {
                    nonItemResponse(request, 13, versionOf)?.let { return it }
                    val url = request.requestUrl
                    if (url?.encodedPath?.endsWith("/items") == true) {
                        val requested = itemBatchKeys(request)
                        val body = when (requested) {
                            listOf("K0", "K1") -> batchBody(listOf("K0" to 10, "K1" to 11))
                            listOf("K2", "K3") -> if (unidentifiedRight.get()) {
                                "[{}, {}]"
                            } else {
                                batchBody(listOf("K2" to 12, "K3" to 13))
                            }
                            else -> batchBody(requested.map { it to versionOf.getValue(it).toInt() })
                        }
                        return jsonResponse(13, body)
                    }
                    return MockResponse().setResponseCode(400).setBody("unexpected request")
                }
            }
            suspend fun runRound(): Pair<Result<SyncOutcome>, OomOnRequestInterceptor> {
                val log = OomOnRequestInterceptor { false }
                val repo = harness.newRepository(client = clientWith(log))
                installParser(repo) { text ->
                    if (failRoot.get() && text.contains("\"key\":\"K0\"") && text.contains("\"key\":\"K3\"")) {
                        ResponseTooLargeException(1L, 2L, "items_batch")
                    } else {
                        null
                    }
                }
                val result = withTimeout(5_000L) { repo.syncLibraryWithResult(false) }
                resetParser(repo)
                return result to log
            }

            val (first, log1) = runRound()
            assertTrue("round 1 must succeed: ${first.exceptionOrNull()}", first.isSuccess)
            val outcome1 = first.getOrThrow()
            assertEquals(2, outcome1.pendingParseCount)
            assertEquals(0, outcome1.skippedParseCount)
            assertEquals(9L, outcome1.toVersion)
            assertEquals(11L, harness.dao.getSyncState()?.libraryVersion)
            assertEquals(mapOf(initialTopKey to 1), harness.prefs.parseFailureCounts)
            assertEquals(11L, harness.prefs.parseFailureAppliedThroughVersion)
            assertEquals(listOf(keys, listOf("K0", "K1"), listOf("K2", "K3")), log1.itemKeyRequests)

            val (second, log2) = runRound()
            assertTrue("round 2 must succeed: ${second.exceptionOrNull()}", second.isSuccess)
            val outcome2 = second.getOrThrow()
            assertEquals("round 2 refetches only the right half (since=11)", listOf(listOf("K2", "K3")), log2.itemKeyRequests)
            assertEquals(2, outcome2.pendingParseCount)
            assertEquals(0, outcome2.skippedParseCount)
            assertEquals(11L, outcome2.toVersion)
            assertEquals(11L, harness.dao.getSyncState()?.libraryVersion)
            assertEquals(
                "drifted chunk key starts at 1 and the old synthetic key is pruned",
                mapOf(driftedTopKey to 1),
                harness.prefs.parseFailureCounts
            )
            assertEquals(11L, harness.prefs.parseFailureAppliedThroughVersion)

            val (third, log3) = runRound()
            assertTrue("round 3 must succeed: ${third.exceptionOrNull()}", third.isSuccess)
            val outcome3 = third.getOrThrow()
            assertEquals(listOf(listOf("K2", "K3")), log3.itemKeyRequests)
            assertEquals(2, outcome3.pendingParseCount)
            assertEquals(11L, outcome3.toVersion)
            assertEquals("attempts accumulate on the drifted key", mapOf(driftedTopKey to 2), harness.prefs.parseFailureCounts)
            assertEquals(11L, harness.prefs.parseFailureAppliedThroughVersion)

            unidentifiedRight.set(false)
            failRoot.set(false)
            val (fourth, log4) = runRound()
            assertTrue("round 4 healing must succeed: ${fourth.exceptionOrNull()}", fourth.isSuccess)
            val outcome4 = fourth.getOrThrow()
            assertEquals(listOf(listOf("K2", "K3")), log4.itemKeyRequests)
            assertEquals(0, outcome4.pendingParseCount)
            assertEquals(0, outcome4.skippedParseCount)
            assertEquals(13L, outcome4.toVersion)
            assertEquals(13L, harness.dao.getSyncState()?.libraryVersion)
            assertEquals("healed run prunes the drifted key", emptyMap<String, Int>(), harness.prefs.parseFailureCounts)
            assertEquals(0L, harness.prefs.parseFailureAppliedThroughVersion)
            assertEquals(setOf("K0", "K1", "K2", "K3"), harness.dao.items.keys)
        } finally {
            harness.close()
            SafeCrashRecorder.clearRecentNonFatalsForTest()
        }
    }

    @Test
    fun splitCleanLeftUnidentifiedRightDriftQuarantinesOnFourthRunAndPrunesAfterwards() = runBlocking {
        SafeCrashRecorder.clearRecentNonFatalsForTest()
        val keys = listOf("K0", "K1", "K2", "K3")
        val versionOf = mapOf("K0" to 10L, "K1" to 11L, "K2" to 12L, "K3" to 13L)
        val initialTopKey = "__unidentified_K0_K3"
        val driftedTopKey = "__unidentified_K2_K3"
        val failRoot = java.util.concurrent.atomic.AtomicBoolean(true)
        val harness = SyncTestHarness()
        try {
            harness.setUpCredentials()
            harness.server.dispatcher = object : Dispatcher() {
                override fun dispatch(request: RecordedRequest): MockResponse {
                    nonItemResponse(request, 13, versionOf)?.let { return it }
                    val url = request.requestUrl
                    if (url?.encodedPath?.endsWith("/items") == true) {
                        val requested = itemBatchKeys(request)
                        val body = when (requested) {
                            listOf("K0", "K1") -> batchBody(listOf("K0" to 10, "K1" to 11))
                            listOf("K2", "K3") -> "[{}, {}]"
                            else -> batchBody(requested.map { it to versionOf.getValue(it).toInt() })
                        }
                        return jsonResponse(13, body)
                    }
                    return MockResponse().setResponseCode(400).setBody("unexpected request")
                }
            }
            suspend fun runRound(log: OomOnRequestInterceptor): SyncOutcome {
                val repo = harness.newRepository(client = clientWith(log))
                installParser(repo) { text ->
                    if (failRoot.get() && text.contains("\"key\":\"K0\"") && text.contains("\"key\":\"K3\"")) {
                        ResponseTooLargeException(1L, 2L, "items_batch")
                    } else {
                        null
                    }
                }
                try {
                    val result = withTimeout(5_000L) { repo.syncLibraryWithResult(false) }
                    assertTrue("round must succeed: ${result.exceptionOrNull()}", result.isSuccess)
                    return result.getOrThrow()
                } finally {
                    resetParser(repo)
                }
            }

            val log1 = OomOnRequestInterceptor { false }
            val outcome1 = runRound(log1)
            assertEquals(2, outcome1.pendingParseCount)
            assertEquals(mapOf(initialTopKey to 1), harness.prefs.parseFailureCounts)
            assertEquals(listOf(keys, listOf("K0", "K1"), listOf("K2", "K3")), log1.itemKeyRequests)

            val outcome2 = runRound(OomOnRequestInterceptor { false })
            assertEquals(2, outcome2.pendingParseCount)
            assertEquals(mapOf(driftedTopKey to 1), harness.prefs.parseFailureCounts)
            assertEquals(11L, harness.dao.getSyncState()?.libraryVersion)

            val outcome3 = runRound(OomOnRequestInterceptor { false })
            assertEquals(2, outcome3.pendingParseCount)
            assertEquals(mapOf(driftedTopKey to 2), harness.prefs.parseFailureCounts)

            val log4 = OomOnRequestInterceptor { false }
            val outcome4 = runRound(log4)
            assertEquals(listOf(listOf("K2", "K3")), log4.itemKeyRequests)
            assertEquals("third attempt on the drifted key quarantines it", 0, outcome4.pendingParseCount)
            assertEquals(2, outcome4.skippedParseCount)
            assertEquals(13L, outcome4.toVersion)
            assertEquals(13L, harness.dao.getSyncState()?.libraryVersion)
            assertEquals(mapOf(driftedTopKey to 3), harness.prefs.parseFailureCounts)
            assertEquals(0L, harness.prefs.parseFailureAppliedThroughVersion)

            // A later successful run has no changed keys (since=13) and prunes the quarantined
            // synthetic key left outside this run's completed chunk set.
            val log5 = OomOnRequestInterceptor { false }
            val outcome5 = runRound(log5)
            assertTrue(log5.itemKeyRequests.isEmpty())
            assertEquals(0, outcome5.pendingParseCount)
            assertEquals(0, outcome5.skippedParseCount)
            assertEquals(13L, outcome5.toVersion)
            assertEquals(13L, harness.dao.getSyncState()?.libraryVersion)
            assertEquals("quarantined stale synthetic key is pruned by a later successful run", emptyMap<String, Int>(), harness.prefs.parseFailureCounts)
            assertEquals(0L, harness.prefs.parseFailureAppliedThroughVersion)
        } finally {
            harness.close()
            SafeCrashRecorder.clearRecentNonFatalsForTest()
        }
    }

    @Test
    fun unidentifiedFloorQuarantineClosesPresetPendingKeyAndReplayBaseline() = runBlocking {
        SafeCrashRecorder.clearRecentNonFatalsForTest()
        val keys = listOf("K0", "K1")
        val versionOf = mapOf("K0" to 9L, "K1" to 15L)
        val topKey = "__unidentified_K0_K1"
        val log = OomOnRequestInterceptor { false }
        val harness = SyncTestHarness()
        try {
            harness.setUpCredentials()
            harness.dao.syncState = SyncStateEntity(libraryVersion = 10L, lastCollectionVersion = 10L)
            harness.prefs.parseFailureCounts = mapOf(topKey to 1)
            harness.prefs.parseFailureAppliedThroughVersion = 10L
            harness.server.dispatcher = object : Dispatcher() {
                override fun dispatch(request: RecordedRequest): MockResponse {
                    nonItemResponse(request, 15, versionOf)?.let { return it }
                    val url = request.requestUrl
                    if (url?.encodedPath?.endsWith("/items") == true) {
                        val requested = itemBatchKeys(request)
                        return if (requested == listOf("K1")) {
                            jsonResponse(15, "[" + minimalItemJson("K1", 15) + ",{}]")
                        } else {
                            jsonResponse(15, batchBody(requested.map { it to versionOf.getValue(it).toInt() }))
                        }
                    }
                    return MockResponse().setResponseCode(400).setBody("unexpected request")
                }
            }
            val repo = harness.newRepository(client = clientWith(log))
            installParser(repo) { text ->
                if (text.contains("\"key\":\"K0\"") && text.contains("\"key\":\"K1\"")) {
                    ResponseTooLargeException(1L, 2L, "items_batch")
                } else {
                    null
                }
            }
            try {
                val result = withTimeout(5_000L) { repo.syncLibraryWithResult(forceFullSync = true) }
                assertTrue("forced full split run must succeed: ${result.exceptionOrNull()}", result.isSuccess)
                val outcome = result.getOrThrow()
                assertEquals(0, outcome.pendingParseCount)
                assertEquals(1, outcome.skippedParseCount)
                assertEquals(15L, outcome.toVersion)
                assertEquals(15L, harness.dao.getSyncState()?.libraryVersion)
                assertTrue("floor quarantine must close the preset pending key", harness.prefs.parseFailureCounts.isEmpty())
                assertEquals("no pending keys means no stale replay baseline", 0L, harness.prefs.parseFailureAppliedThroughVersion)
                assertEquals(setOf("K0", "K1"), harness.dao.items.keys)
                assertEquals(listOf(keys, listOf("K0"), listOf("K1")), log.itemKeyRequests)
            } finally {
                resetParser(repo)
            }
        } finally {
            harness.close()
            SafeCrashRecorder.clearRecentNonFatalsForTest()
        }
    }

    @Test
    fun failedAndCancelledRunsDoNotPruneStaleUnidentifiedKey() = runBlocking {
        SafeCrashRecorder.clearRecentNonFatalsForTest()
        val keys = listOf("K0", "K1")
        val versionOf = mapOf("K0" to 25L, "K1" to 26L)
        val topKey = "__unidentified_K0_K1"
        val failFetch = java.util.concurrent.atomic.AtomicBoolean(false)
        val retryWait = java.util.concurrent.atomic.AtomicBoolean(false)
        val harness = SyncTestHarness()
        try {
            harness.setUpCredentials()
            harness.server.dispatcher = object : Dispatcher() {
                override fun dispatch(request: RecordedRequest): MockResponse {
                    nonItemResponse(request, 26, versionOf)?.let { return it }
                    val url = request.requestUrl
                    if (url?.encodedPath?.endsWith("/items") == true) {
                        val requested = itemBatchKeys(request)
                        if (requested == listOf("K1")) {
                            if (retryWait.get()) {
                                return MockResponse().setResponseCode(503)
                                    .addHeader("Retry-After", "30")
                                    .setBody("busy")
                            }
                            if (failFetch.get()) {
                                return MockResponse().setResponseCode(500).setBody("boom")
                            }
                            return jsonResponse(26, "[" + minimalItemJson("K1", 26) + ",{}]")
                        }
                        return if (requested == listOf("K0")) {
                            jsonResponse(26, "[" + minimalItemJson("K0", 25) + "]")
                        } else {
                            jsonResponse(26, batchBody(requested.map { it to versionOf.getValue(it).toInt() }))
                        }
                    }
                    return MockResponse().setResponseCode(400).setBody("unexpected request")
                }
            }
            val log1 = OomOnRequestInterceptor { false }
            val repo1 = harness.newRepository(client = clientWith(log1))
            installParser(repo1) { text ->
                if (text.contains("\"key\":\"K0\"") && text.contains("\"key\":\"K1\"")) {
                    ResponseTooLargeException(1L, 2L, "items_batch")
                } else {
                    null
                }
            }
            try {
                val first = withTimeout(5_000L) { repo1.syncLibraryWithResult(false) }
                assertTrue("round 1 must succeed: ${first.exceptionOrNull()}", first.isSuccess)
                val outcome1 = first.getOrThrow()
                assertEquals(1, outcome1.pendingParseCount)
                assertEquals(24L, outcome1.toVersion)
                assertEquals(25L, harness.dao.getSyncState()?.libraryVersion)
                assertEquals(mapOf(topKey to 1), harness.prefs.parseFailureCounts)
                assertEquals(26L, harness.prefs.parseFailureAppliedThroughVersion)
                assertEquals(listOf(keys, listOf("K0"), listOf("K1")), log1.itemKeyRequests)
            } finally {
                resetParser(repo1)
            }

            failFetch.set(true)
            val log2 = OomOnRequestInterceptor { false }
            val repo2 = harness.newRepository(
                client = clientWith(log2),
                retryPolicy = SyncRetryPolicy(
                    maxRetries = 0,
                    minDelayMs = 1L,
                    baseDelayMs = 1L,
                    maxDelayMs = 5L,
                    minRequestIntervalMs = 0L
                )
            )
            val failed = withTimeout(5_000L) { repo2.syncLibraryWithResult(false) }
            assertTrue("round 2 server error must fail the run", failed.isFailure)
            assertEquals(listOf(listOf("K1")), log2.itemKeyRequests)
            assertEquals("failed run must keep the stale synthetic key", mapOf(topKey to 1), harness.prefs.parseFailureCounts)
            assertEquals("failed run must keep the replay baseline", 26L, harness.prefs.parseFailureAppliedThroughVersion)
            assertEquals(25L, harness.dao.getSyncState()?.libraryVersion)

            failFetch.set(false)
            retryWait.set(true)
            val log3 = OomOnRequestInterceptor { false }
            val repo3 = harness.newRepository(client = clientWith(log3))
            var returned: Result<SyncOutcome>? = null
            var thrown: Throwable? = null
            val job = launch(Dispatchers.IO) {
                try {
                    returned = repo3.syncLibraryWithResult(false)
                } catch (e: Throwable) {
                    thrown = e
                    throw e
                }
            }
            try {
                val observed = withTimeoutOrNull(5_000L) {
                    while (repo3.syncProgress.value.retryAttempt < 1) delay(20L)
                    true
                }
                assertTrue("expected right-half retry wait before cancel", observed == true)
                withTimeout(5_000L) { job.cancelAndJoin() }
            } finally {
                if (job.isActive) withTimeout(5_000L) { job.cancelAndJoin() }
            }
            assertTrue("round 3 must propagate cancellation", thrown is CancellationException)
            assertNull(returned)
            assertEquals(listOf(listOf("K1")), log3.itemKeyRequests)
            assertEquals("cancelled run must keep the stale synthetic key", mapOf(topKey to 1), harness.prefs.parseFailureCounts)
            assertEquals("cancelled run must keep the replay baseline", 26L, harness.prefs.parseFailureAppliedThroughVersion)
            assertEquals(25L, harness.dao.getSyncState()?.libraryVersion)
        } finally {
            harness.close()
            SafeCrashRecorder.clearRecentNonFatalsForTest()
        }
    }

    @Test
    fun batchSplitDiagnosticAtMostOncePerReasonPerChunk() = runBlocking {
        SafeCrashRecorder.clearRecentNonFatalsForTest()
        val keys = (0..7).map { "K$it" }
        val versionOf = keys.mapIndexed { index, key -> key to (10L + index) }.toMap()
        val log = OomOnRequestInterceptor { false }
        val harness = SyncTestHarness()
        try {
            harness.setUpCredentials()
            harness.server.dispatcher = object : Dispatcher() {
                override fun dispatch(request: RecordedRequest): MockResponse {
                    nonItemResponse(request, 17, versionOf)?.let { return it }
                    val url = request.requestUrl
                    if (url?.encodedPath?.endsWith("/items") == true) {
                        val requested = itemBatchKeys(request)
                        return jsonResponse(17, batchBody(requested.map { it to versionOf.getValue(it).toInt() }))
                    }
                    return MockResponse().setResponseCode(400).setBody("unexpected request")
                }
            }
            val repo = harness.newRepository(client = clientWith(log))
            installParser(repo) { text ->
                when {
                    text.contains("\"key\":\"K0\"") && text.contains("\"key\":\"K7\"") ->
                        ResponseTooLargeException(1L, 2L, "items_batch")
                    text.contains("\"key\":\"K0\"") && text.contains("\"key\":\"K3\"") ->
                        OutOfMemoryError("SENTINEL_SPLIT_OOM")
                    text.contains("\"key\":\"K0\"") && text.contains("\"key\":\"K1\"") ->
                        OutOfMemoryError("SENTINEL_SPLIT_OOM")
                    text.contains("\"key\":\"K4\"") && text.contains("\"key\":\"K7\"") ->
                        ResponseTooLargeException(1L, 2L, "items_batch")
                    text.contains("\"key\":\"K4\"") && text.contains("\"key\":\"K5\"") ->
                        ResponseTooLargeException(1L, 2L, "items_batch")
                    else -> null
                }
            }
            try {
                val result = withTimeout(5_000L) { repo.syncLibraryWithResult(false) }
                assertTrue("split diagnostics run must succeed: ${result.exceptionOrNull()}", result.isSuccess)
                val outcome = result.getOrThrow()
                assertEquals(0, outcome.skippedParseCount)
                assertEquals(0, outcome.pendingParseCount)
                assertEquals(8, outcome.papersChanged)
                assertEquals(17L, outcome.toVersion)
                assertEquals(17L, harness.dao.getSyncState()?.libraryVersion)
                assertEquals(keys.toSet(), harness.dao.items.keys)
                assertEquals(
                    listOf(
                        keys,
                        keys.subList(0, 4),
                        listOf("K0", "K1"),
                        listOf("K0"),
                        listOf("K1"),
                        listOf("K2", "K3"),
                        keys.subList(4, 8),
                        listOf("K4", "K5"),
                        listOf("K4"),
                        listOf("K5"),
                        listOf("K6", "K7")
                    ),
                    log.itemKeyRequests
                )
                val diags = SafeCrashRecorder.getRecentNonFatals()
                assertEquals(
                    "size-limit split diagnostic must be recorded once per chunk",
                    1,
                    diags.count {
                        it.contains("zotero_sync_batch_split") &&
                            it.contains("item batch split: response size limit")
                    }
                )
                assertEquals(
                    "memory split diagnostic must be recorded once per chunk",
                    1,
                    diags.count {
                        it.contains("zotero_sync_batch_split") &&
                            it.contains("item batch split: memory limit")
                    }
                )
                assertTrue(diags.none { it.contains("zotero_item_skipped_") })
                assertTrue(diags.none { it.contains("SENTINEL_SPLIT_OOM") || it.contains("K0") })
            } finally {
                resetParser(repo)
            }
        } finally {
            harness.close()
            SafeCrashRecorder.clearRecentNonFatalsForTest()
        }
    }

    @Test
    fun leafSkipDiagnosticDistinguishesSizeAndOomWithoutFakeValues() = runBlocking {
        SafeCrashRecorder.clearRecentNonFatalsForTest()
        val keys = listOf("K0", "K1")
        val versionOf = mapOf("K0" to 10L, "K1" to 11L)
        val sentinel = "SENTINEL_LEAF_BODY_9f3"
        val log = OomOnRequestInterceptor { false }
        val harness = SyncTestHarness()
        try {
            harness.setUpCredentials()
            harness.server.dispatcher = object : Dispatcher() {
                override fun dispatch(request: RecordedRequest): MockResponse {
                    nonItemResponse(request, 11, versionOf)?.let { return it }
                    val url = request.requestUrl
                    if (url?.encodedPath?.endsWith("/items") == true) {
                        val requested = itemBatchKeys(request)
                        return jsonResponse(
                            11,
                            batchBody(requested.map { it to versionOf.getValue(it).toInt() }) + sentinel
                        )
                    }
                    return MockResponse().setResponseCode(400).setBody("unexpected request")
                }
            }
            val repo = harness.newRepository(client = clientWith(log))
            installParser(repo) { text ->
                when {
                    text.contains("\"key\":\"K0\"") && text.contains("\"key\":\"K1\"") ->
                        ResponseTooLargeException(1L, 2L, sentinel)
                    text.contains("\"key\":\"K0\"") ->
                        ResponseTooLargeException(1L, 2L, sentinel)
                    text.contains("\"key\":\"K1\"") ->
                        OutOfMemoryError(sentinel)
                    else -> null
                }
            }
            try {
                val result = withTimeout(5_000L) { repo.syncLibraryWithResult(false) }
                assertTrue("leaf skip diagnostics run must succeed: ${result.exceptionOrNull()}", result.isSuccess)
                val outcome = result.getOrThrow()
                assertEquals(2, outcome.skippedParseCount)
                assertEquals(0, outcome.pendingParseCount)
                assertEquals(0, outcome.papersChanged)
                assertEquals(11L, outcome.toVersion)
                assertEquals(11L, harness.dao.getSyncState()?.libraryVersion)
                assertTrue(harness.dao.items.isEmpty())
                assertEquals(
                    listOf(keys, listOf("K0"), listOf("K1")),
                    log.itemKeyRequests
                )
                val diags = SafeCrashRecorder.getRecentNonFatals()
                assertTrue(
                    "size-limit split diagnostic expected, got: $diags",
                    diags.any {
                        it.contains("zotero_sync_batch_split") &&
                            it.contains("item batch split: response size limit")
                    }
                )
                assertTrue(
                    "oversized leaf skip diagnostic expected, got: $diags",
                    diags.any {
                        it.contains("zotero_item_skipped_oversized") &&
                            it.contains("item skipped: response size limit")
                    }
                )
                assertTrue(
                    "OOM leaf skip diagnostic expected, got: $diags",
                    diags.any {
                        it.contains("zotero_item_skipped_oom") &&
                            it.contains("item skipped: memory limit")
                    }
                )
                assertEquals(1, diags.count { it.contains("zotero_item_skipped_oversized") })
                assertEquals(1, diags.count { it.contains("zotero_item_skipped_oom") })
                assertEquals(3, diags.size)
                assertTrue(
                    "diagnostics must use fixed messages only, got: $diags",
                    diags.none {
                        it.contains("K0") || it.contains("K1") || it.contains(sentinel) ||
                            it.contains("http") || it.contains("base64")
                    }
                )
            } finally {
                resetParser(repo)
            }
        } finally {
            harness.close()
            SafeCrashRecorder.clearRecentNonFatalsForTest()
        }
    }

    @Test
    fun outerCatchUsesFixedTagsForBoundaryExceptions() = runBlocking {
        SafeCrashRecorder.clearRecentNonFatalsForTest()
        val harness = SyncTestHarness()
        try {
            harness.setUpCredentials()
            val deletedSentinel = "SENTINEL_OUTER_DELETED_BODY"
            harness.server.dispatcher = object : Dispatcher() {
                override fun dispatch(request: RecordedRequest): MockResponse {
                    val url = request.requestUrl
                    return when {
                        url?.encodedPath?.endsWith("/collections") == true ->
                            jsonResponse(26, "[]")
                        url?.encodedPath?.endsWith("/deleted") == true ->
                            jsonResponse(
                                26,
                                "{\"collections\":[],\"items\":[\"K_SENTINEL\"],\"pad\":\"$deletedSentinel\"}"
                            )
                        url?.encodedPath?.endsWith("/items") == true &&
                            url.queryParameter("format") == "versions" ->
                            jsonResponse(26, "{}")
                        else -> MockResponse().setResponseCode(400).setBody("unexpected request")
                    }
                }
            }
            val repo = harness.newRepository()
            repo.responseLimits = repo.responseLimits.copy(deletedBytes = 8L)
            try {
                val result = withTimeout(5_000L) { repo.syncLibraryWithResult(false) }
                assertTrue("oversized /deleted must fail the run", result.isFailure)
                val reason = harness.strings[R.string.data_zotero_sync_retry_later]
                assertTrue(repo.syncProgress.value.errorMessage.orEmpty().contains(reason))
                assertEquals(reason, harness.dao.getSyncState()?.lastError)
                val diags = SafeCrashRecorder.getRecentNonFatals()
                assertTrue(
                    "outer catch must use the fixed ResponseTooLargeException tag, got: $diags",
                    diags.any {
                        it.contains("[ZoteroSync:ResponseTooLargeException]") &&
                            it.contains("ZoteroSyncException")
                    }
                )
                assertTrue(
                    "outer diagnostics must not leak body, key, URL or sentinel, got: $diags",
                    diags.none {
                        it.contains(deletedSentinel) || it.contains("K_SENTINEL") ||
                            it.contains("/deleted") || it.contains("http")
                    }
                )
            } finally {
                repo.responseLimits = SyncResponseLimits()
            }

            val elementTag = outerSyncDiagnosticTag(ElementNodeLimitException(10, 11))
            val recordTag = outerSyncDiagnosticTag(RecordTooLargeException(10, 11))
            val rtlTag = outerSyncDiagnosticTag(ResponseTooLargeException(123L, 456L, "deleted"))
            val ise = IllegalStateException("SENTINEL_ISE_KEY K0 http://example.invalid/items")
            val iseTag = outerSyncDiagnosticTag(ise)
            assertEquals("ZoteroSync:RecordTooLargeException", elementTag)
            assertEquals("ZoteroSync:RecordTooLargeException", recordTag)
            assertEquals("ZoteroSync:ResponseTooLargeException", rtlTag)
            assertEquals("ZoteroSync:IllegalStateException", iseTag)
            assertTrue(
                "fixed tags must never embed original messages or keys",
                listOf(elementTag, recordTag, rtlTag, iseTag).none {
                    it.contains("SENTINEL") || it.contains("K0") || it.contains("http")
                }
            )
        } finally {
            harness.close()
            SafeCrashRecorder.clearRecentNonFatalsForTest()
        }
    }

    @Test
    fun semanticMalformedRecordStillNeedsThreeRunsNotImmediateSkip() = runBlocking {
        SafeCrashRecorder.clearRecentNonFatalsForTest()
        val versionOf = mapOf("BROKEN1" to 10L, "GOOD1" to 11L)
        val harness = SyncTestHarness()
        try {
            harness.setUpCredentials()
            harness.server.dispatcher = object : Dispatcher() {
                override fun dispatch(request: RecordedRequest): MockResponse {
                    nonItemResponse(request, 11, versionOf)?.let { return it }
                    val url = request.requestUrl
                    if (url?.encodedPath?.endsWith("/items") == true) {
                        val requested = itemBatchKeys(request)
                        val body = "[" + requested.joinToString(",") { key ->
                            if (key == "BROKEN1") {
                                "{\"key\":\"BROKEN1\",\"version\":10,\"data\":{\"title\":\"Missing Type\"}}"
                            } else {
                                minimalItemJson(key, versionOf.getValue(key).toInt())
                            }
                        } + "]"
                        return jsonResponse(11, body)
                    }
                    return MockResponse().setResponseCode(400).setBody("unexpected request")
                }
            }
            val repo = harness.newRepository()
            val first = withTimeout(5_000L) { repo.syncLibraryWithResult(false) }
            assertTrue("first semantic-malformed run must succeed: ${first.exceptionOrNull()}", first.isSuccess)
            val firstOutcome = first.getOrThrow()
            assertEquals(1, firstOutcome.papersChanged)
            assertEquals(1, firstOutcome.pendingParseCount)
            assertEquals(0, firstOutcome.skippedParseCount)
            assertEquals(9L, firstOutcome.toVersion)
            assertEquals(9L, harness.dao.getSyncState()?.libraryVersion)
            assertEquals(mapOf("BROKEN1" to 1), harness.prefs.parseFailureCounts)
            assertEquals(11L, harness.prefs.parseFailureAppliedThroughVersion)
            assertEquals(setOf("GOOD1"), harness.dao.items.keys)
            assertNull(harness.dao.items["BROKEN1"])

            val second = withTimeout(5_000L) { repo.syncLibraryWithResult(false) }
            assertTrue("second semantic-malformed run must succeed: ${second.exceptionOrNull()}", second.isSuccess)
            val secondOutcome = second.getOrThrow()
            assertEquals(0, secondOutcome.papersChanged)
            assertEquals(1, secondOutcome.replayedDuplicateCount)
            assertEquals(1, secondOutcome.pendingParseCount)
            assertEquals(0, secondOutcome.skippedParseCount)
            assertEquals(9L, secondOutcome.toVersion)
            assertEquals(9L, harness.dao.getSyncState()?.libraryVersion)
            assertEquals(mapOf("BROKEN1" to 2), harness.prefs.parseFailureCounts)
            assertEquals(11L, harness.prefs.parseFailureAppliedThroughVersion)

            val third = withTimeout(5_000L) { repo.syncLibraryWithResult(false) }
            assertTrue("third semantic-malformed run must succeed: ${third.exceptionOrNull()}", third.isSuccess)
            val thirdOutcome = third.getOrThrow()
            assertEquals(0, thirdOutcome.papersChanged)
            assertEquals(1, thirdOutcome.replayedDuplicateCount)
            assertEquals(0, thirdOutcome.pendingParseCount)
            assertEquals(1, thirdOutcome.skippedParseCount)
            assertEquals(11L, thirdOutcome.toVersion)
            assertEquals(11L, harness.dao.getSyncState()?.libraryVersion)
            assertEquals(mapOf("BROKEN1" to 3), harness.prefs.parseFailureCounts)
            assertEquals(0L, harness.prefs.parseFailureAppliedThroughVersion)
            assertEquals(setOf("GOOD1"), harness.dao.items.keys)
            assertTrue(
                "semantic malformed quarantine must not emit resource leaf skip diagnostics",
                SafeCrashRecorder.getRecentNonFatals().none { it.contains("zotero_item_skipped_") }
            )
        } finally {
            harness.close()
            SafeCrashRecorder.clearRecentNonFatalsForTest()
        }
    }

    @Test
    fun splitAndFullSyncEndRebuildFailureTriesOnceAndKeepsMarker() = runBlocking {
        SafeCrashRecorder.clearRecentNonFatalsForTest()
        val keys = listOf("K0", "K1")
        val versionOf = mapOf("K0" to 10L, "K1" to 11L)
        val log = OomOnRequestInterceptor { false }
        val harness = SyncTestHarness()
        try {
            harness.setUpCredentials()
            harness.dao.rebuildFailures.addLast(IllegalStateException("SENTINEL_REBUILD_FAILURE"))
            harness.server.dispatcher = standardDispatcher(11, versionOf)
            val repo = harness.newRepository(client = clientWith(log))
            installParser(repo) { text ->
                if (text.contains("\"key\":\"K0\"") && text.contains("\"key\":\"K1\"")) {
                    ResponseTooLargeException(1L, 2L, "items_batch")
                } else {
                    null
                }
            }
            try {
                val result = withTimeout(5_000L) { repo.syncLibraryWithResult(false) }
                assertTrue("full-sync end rebuild failure must fail the run", result.isFailure)
                assertEquals("end rebuild must be attempted exactly once", 1, harness.dao.rebuildFtsCalls)
                assertEquals(1, harness.dao.callLog.count { it == "rebuildFts" })
                assertTrue("failed rebuild must keep the pending marker", harness.dao.ftsRebuildPending)
                assertTrue("failed rebuild must not leave a fresh index", harness.dao.ftsEntries.isEmpty())
                assertEquals(setOf("K0", "K1"), harness.dao.items.keys)
                assertEquals(
                    listOf(listOf("K0"), listOf("K1")),
                    harness.dao.persistedItemKeyBatches
                )
                assertEquals(0, harness.dao.refreshAllCalls)
                assertEquals(listOf(keys, listOf("K0"), listOf("K1")), log.itemKeyRequests)
                val reason = harness.strings[R.string.data_zotero_sync_retry_later]
                assertTrue(repo.syncProgress.value.errorMessage.orEmpty().contains(reason))
                assertEquals(reason, harness.dao.getSyncState()?.lastError)
                assertEquals(SyncStage.ERROR, repo.syncProgress.value.stage)
                val diags = SafeCrashRecorder.getRecentNonFatals()
                assertTrue(
                    "ordinary end-rebuild failure must keep its class tag, got: $diags",
                    diags.any {
                        it.contains("[ZoteroSync:IllegalStateException]") &&
                            it.contains("ZoteroSyncException")
                    }
                )
                assertTrue(
                    "diagnostics must not leak the rebuild failure sentinel or keys, got: $diags",
                    diags.none {
                        it.contains("SENTINEL_REBUILD_FAILURE") || it.contains("K0") || it.contains("http")
                    }
                )
            } finally {
                resetParser(repo)
            }
        } finally {
            harness.close()
            SafeCrashRecorder.clearRecentNonFatalsForTest()
        }
    }
}
