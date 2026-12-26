package io.github.lionelsy.zoteroreader.data.zotero

import io.github.lionelsy.zoteroreader.util.SafeCrashRecorder
import java.io.Reader
import java.io.StringReader
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.builtins.serializer
import kotlinx.serialization.json.JsonElement
import okhttp3.Interceptor
import okhttp3.MediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response as OkHttpResponse
import okhttp3.ResponseBody
import okhttp3.mockwebserver.Dispatcher
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.RecordedRequest
import okio.Buffer
import okio.BufferedSource
import okio.ForwardingSource
import okio.buffer
import org.junit.Assert.*
import org.junit.Test

private fun jsonEscape(s: String): String =
    ZoteroJsonParser.json.encodeToString(String.serializer(), s).removeSurrounding("\"")

private fun noteItemJson(key: String, version: Int, html: String): String =
    "{\"key\":\"$key\",\"version\":$version,\"data\":{\"key\":\"$key\",\"version\":$version,\"itemType\":\"note\",\"note\":\"${jsonEscape(html)}\"}}"

private fun twoNoteBatchJson(
    html1: String = "<p>alpha</p>",
    html2: String = "<p>beta</p>"
): String = "[" + noteItemJson("K1", 1, html1) + "," + noteItemJson("K2", 2, html2) + "]"

private fun syncDispatcher(
    headerVersion: Int,
    versionOf: Map<String, Long>,
    noteHtml: Map<String, String> = emptyMap(),
    topKeys: List<String>? = null
): Dispatcher = object : Dispatcher() {
    override fun dispatch(request: RecordedRequest): MockResponse {
        val url = request.requestUrl ?: return MockResponse().setResponseCode(400)
        return when {
            url.encodedPath.endsWith("/collections") -> jsonResponse(headerVersion, "[]")
            url.encodedPath.endsWith("/deleted") -> emptyDeletedResponse(headerVersion)
            url.encodedPath.endsWith("/items") && url.queryParameter("format") == "versions" -> {
                val since = url.queryParameter("since")?.toLongOrNull() ?: 0L
                jsonResponse(headerVersion, versionsBody(versionOf.filterValues { it > since }))
            }
            url.encodedPath.endsWith("/items/top") && topKeys != null -> {
                val items = topKeys.joinToString(",") { key ->
                    noteItemJson(
                        key,
                        versionOf.getValue(key).toInt(),
                        noteHtml[key] ?: "<p>x</p>"
                    )
                }
                jsonResponse(headerVersion, "[$items]").addHeader("Total-Results", topKeys.size.toString())
            }
            url.encodedPath.endsWith("/items") -> {
                val keys = url.queryParameter("itemKey").orEmpty()
                    .split(",")
                    .filter { it.isNotBlank() }
                val items = keys.joinToString(",") { key ->
                    val version = versionOf.getValue(key).toInt()
                    if (noteHtml.isEmpty()) {
                        minimalItemJson(key, version)
                    } else {
                        noteItemJson(key, version, noteHtml[key] ?: "<p>x</p>")
                    }
                }
                jsonResponse(headerVersion, "[$items]")
            }
            else -> MockResponse().setResponseCode(400).setBody("unexpected request")
        }
    }
}

private class PathLogInterceptor : Interceptor {
    private val recorded = CopyOnWriteArrayList<String>()

    val paths: List<String> get() = recorded.toList()

    override fun intercept(chain: Interceptor.Chain): OkHttpResponse {
        recorded.add(chain.request().url.encodedPath)
        return chain.proceed(chain.request())
    }
}

private fun isItemDataRequest(request: Request): Boolean {
    val url = request.url
    val path = url.encodedPath
    if (path.endsWith("/items/top")) return true
    return path.endsWith("/items") && url.queryParameter("format") == null
}

private class BodyCloseInterceptor(private val shouldTrack: (Request) -> Boolean) : Interceptor {
    val bodyClosed = AtomicBoolean(false)
    val tracked = AtomicInteger(0)

    override fun intercept(chain: Interceptor.Chain): OkHttpResponse {
        val request = chain.request()
        val response = chain.proceed(request)
        if (!shouldTrack(request)) return response
        val original = response.body ?: return response
        tracked.incrementAndGet()
        val wrapped = object : ResponseBody() {
            override fun contentType(): MediaType? = original.contentType()
            override fun contentLength(): Long = original.contentLength()
            override fun source(): BufferedSource {
                val tracking = object : ForwardingSource(original.source()) {
                    override fun close() {
                        bodyClosed.set(true)
                        super.close()
                    }
                }
                return tracking.buffer()
            }

            override fun close() {
                bodyClosed.set(true)
                original.close()
            }
        }
        return response.newBuilder().body(wrapped).build()
    }
}

private class CancelOnFirstReadInterceptor(
    private val shouldWrap: (Request) -> Boolean,
    private val onFirstRead: () -> Unit
) : Interceptor {
    val wrappedRequests = AtomicInteger(0)

    override fun intercept(chain: Interceptor.Chain): OkHttpResponse {
        val request = chain.request()
        val response = chain.proceed(request)
        if (!shouldWrap(request)) return response
        val original = response.body ?: return response
        wrappedRequests.incrementAndGet()
        val fired = AtomicBoolean(false)
        val wrapped = object : ResponseBody() {
            override fun contentType(): MediaType? = original.contentType()
            override fun contentLength(): Long = original.contentLength()
            override fun source(): BufferedSource {
                val delegate = original.source()
                val cancelling = object : ForwardingSource(delegate) {
                    override fun read(sink: Buffer, byteCount: Long): Long {
                        if (fired.compareAndSet(false, true)) onFirstRead()
                        return super.read(sink, byteCount)
                    }
                }
                return cancelling.buffer()
            }

            override fun close() {
                original.close()
            }
        }
        return response.newBuilder().body(wrapped).build()
    }
}

private class CancelOnEofInterceptor(
    private val shouldWrap: (Request) -> Boolean,
    private val onEof: () -> Unit
) : Interceptor {
    val wrappedRequests = AtomicInteger(0)
    private val fired = AtomicBoolean(false)

    override fun intercept(chain: Interceptor.Chain): OkHttpResponse {
        val request = chain.request()
        val response = chain.proceed(request)
        if (!shouldWrap(request)) return response
        val original = response.body ?: return response
        wrappedRequests.incrementAndGet()
        val wrapped = object : ResponseBody() {
            override fun contentType(): MediaType? = original.contentType()
            override fun contentLength(): Long = original.contentLength()
            override fun source(): BufferedSource {
                val delegate = original.source()
                val eofCancelling = object : ForwardingSource(delegate) {
                    override fun read(sink: Buffer, byteCount: Long): Long {
                        val n = super.read(sink, byteCount)
                        if (n < 0L && fired.compareAndSet(false, true)) onEof()
                        return n
                    }
                }
                return eofCancelling.buffer()
            }

            override fun close() {
                original.close()
            }
        }
        return response.newBuilder().body(wrapped).build()
    }
}

private fun trackedClient(vararg interceptors: Interceptor): OkHttpClient =
    OkHttpClient.Builder()
        .retryOnConnectionFailure(false)
        .apply { interceptors.forEach { addInterceptor(it) } }
        .build()

private fun installThreeArgParser(
    repo: ZoteroSyncRepository,
    block: (Reader, StreamParseLimits, () -> Unit) -> ParsedItemsBatch
) {
    repo.itemsBatchParser = block
}

private fun resetThreeArgParser(repo: ZoteroSyncRepository) {
    repo.itemsBatchParser = { r, l, check ->
        ZoteroJsonParser.parseItemsBatchStreaming(r, l, checkCancelled = check)
    }
}

/**
 * Asserts that [thrown] is the cancellation injected as [expected] (P2-28/P2-12).
 *
 * The repository runs the sync body inside `withContext(ioDispatcher)`. kotlinx.coroutines JVM
 * stack-trace recovery copies a cancellation crossing that coroutine boundary, keeping the
 * message and chaining the injected instance as `cause`. Direct parser calls (n3) still surface
 * the exact instance and keep `assertSame`; across the dispatch boundary the origin is the same
 * when [thrown] is [expected] itself or its recovery copy.
 */
private fun assertSameCancellationOrigin(
    message: String,
    expected: CancellationException,
    thrown: Throwable?
) {
    assertTrue("$message: expected CancellationException, was $thrown", thrown is CancellationException)
    val actual = thrown as CancellationException
    assertEquals(message, expected.message, actual.message)
    assertTrue(
        "$message: must be the injected instance or its stack-trace-recovery copy caused by it",
        actual === expected || actual.cause === expected
    )
}

private suspend fun assertCancellationStateClean(harness: SyncTestHarness, repo: ZoteroSyncRepository) {
    val state = harness.dao.getSyncState()
    assertTrue(
        "libraryVersion must remain unset or 0, was ${state?.libraryVersion}",
        state == null || state.libraryVersion == 0L
    )
    assertEquals(0, repo.syncProgress.value.skippedParseCount)
    assertEquals(0, repo.syncProgress.value.pendingParseCount)
    assertTrue(
        "parseFailureCounts must stay empty, was ${harness.prefs.parseFailureCounts}",
        harness.prefs.parseFailureCounts.isEmpty()
    )
    assertEquals(0L, harness.prefs.parseFailureAppliedThroughVersion)
    val diagnostics = SafeCrashRecorder.getRecentNonFatals()
    assertTrue(
        "cancellation must not record zotero_item_skipped_, got: $diagnostics",
        diagnostics.none { it.contains("zotero_item_skipped_") }
    )
}

/**
 * Wave 2a red-newapi tests for cooperative cancellation wiring (P2-12 + P2-28, DESIGN-A §6.2.5
 * N3/N4/N5): frozen callback tables, CE instance propagation at the k-th callback, streaming
 * oversized-note checkpoint formula, repository hook wiring at both fetch sites, read-layer
 * cancellation, default-parser prefix checkpoint, and legacy scanner/capture source compatibility.
 *
 * Red on baseline by compile-unresolved: 3-arg `itemsBatchParser`, `checkCancelled` parameters,
 * new streaming signatures and `NoteStreamCapture.finish(checkCancelled = ...)`.
 */
class ZoteroSyncCancellationWiringTest {

    @Test
    fun n3CallCountsMatchFrozenTable() {
        val json = twoNoteBatchJson()

        var calls = 0
        val wholeCheck: () -> Unit = { calls++ }
        val whole = ZoteroJsonParser.parseItemsBatch(json, ZoteroJsonParser::stripInlineBase64DataUris, ZoteroItemRecordSeams(), wholeCheck)
        assertEquals(11, calls)
        assertEquals(2, whole.notes.size)
        assertTrue(whole.failedParseKeys.isEmpty())

        var fallbackCalls = 0
        val fallbackCheck: () -> Unit = { fallbackCalls++ }
        val fallback = ZoteroJsonParser.parseItemsBatchStreaming(
            StringReader(json),
            StreamParseLimits(),
            ZoteroItemRecordSeams(),
            fallbackCheck
        )
        assertEquals(14, fallbackCalls)
        assertEquals(2, fallback.notes.size)
        assertTrue(fallback.failedParseKeys.isEmpty())

        var fallbackStatsCalls = 0
        val fallbackStatsCheck: () -> Unit = { fallbackStatsCalls++ }
        val fallbackWithStats = ZoteroJsonParser.parseItemsBatchStreamingWithStats(
            StringReader(json),
            StreamParseLimits(),
            ZoteroItemRecordSeams(),
            fallbackStatsCheck
        )
        assertEquals(14, fallbackStatsCalls)
        assertEquals(2, fallbackWithStats.batch.notes.size)
        assertTrue(fallbackWithStats.batch.failedParseKeys.isEmpty())
        assertEquals(StreamParseStats(), fallbackWithStats.stats)

        val streamingLimits = StreamParseLimits(fullBufferThresholdChars = 0)
        var streamingCalls = 0
        val streamingCheck: () -> Unit = { streamingCalls++ }
        val streaming = ZoteroJsonParser.parseItemsBatchStreaming(
            StringReader(json),
            streamingLimits,
            ZoteroItemRecordSeams(),
            streamingCheck
        )
        assertEquals(16, streamingCalls)
        assertEquals(2, streaming.notes.size)
        assertTrue(streaming.failedParseKeys.isEmpty())

        var streamingStatsCalls = 0
        val streamingStatsCheck: () -> Unit = { streamingStatsCalls++ }
        val streamingWithStats = ZoteroJsonParser.parseItemsBatchStreamingWithStats(
            StringReader(json),
            streamingLimits,
            ZoteroItemRecordSeams(),
            streamingStatsCheck
        )
        assertEquals(16, streamingStatsCalls)
        assertEquals(2, streamingWithStats.batch.notes.size)
        assertTrue(streamingWithStats.batch.failedParseKeys.isEmpty())
        assertNotEquals(StreamParseStats(), streamingWithStats.stats)
    }

    @Test
    fun n3WholeTreeThrowsSameCeAtK() {
        val json = twoNoteBatchJson()
        for (k in listOf(1, 2, 3, 4, 7, 11)) {
            val ce = CancellationException("STOP_$k")
            var calls = 0
            val check: () -> Unit = {
                calls++
                if (calls == k) throw ce
            }
            val thrown = runCatching {
                ZoteroJsonParser.parseItemsBatch(json, ZoteroJsonParser::stripInlineBase64DataUris, ZoteroItemRecordSeams(), check)
            }.exceptionOrNull()
            assertSame("k=$k", ce, thrown)
            assertEquals("k=$k", k, calls)
        }

        val ceNotReached = CancellationException("never-reached")
        var lateCalls = 0
        val lateCheck: () -> Unit = {
            lateCalls++
            if (lateCalls == 12) throw ceNotReached
        }
        val batch = ZoteroJsonParser.parseItemsBatch(json, ZoteroJsonParser::stripInlineBase64DataUris, ZoteroItemRecordSeams(), lateCheck)
        assertEquals(11, lateCalls)
        assertEquals(2, batch.notes.size)
        assertTrue(batch.failedParseKeys.isEmpty())
    }

    @Test
    fun n3StreamingFallbackThrowsSameCeAtK() {
        val json = twoNoteBatchJson()
        for (k in listOf(1, 2, 3, 4, 7, 10, 14)) {
            val ce = CancellationException("STOP_$k")
            var calls = 0
            val check: () -> Unit = {
                calls++
                if (calls == k) throw ce
            }
            val thrown = runCatching {
                ZoteroJsonParser.parseItemsBatchStreaming(
                    StringReader(json),
                    StreamParseLimits(),
                    ZoteroItemRecordSeams(),
                    check
                )
            }.exceptionOrNull()
            assertSame("k=$k", ce, thrown)
            assertEquals("k=$k", k, calls)
        }

        var completeCalls = 0
        val completeBatch = ZoteroJsonParser.parseItemsBatchStreaming(
            StringReader(json),
            StreamParseLimits(),
            ZoteroItemRecordSeams(),
            { completeCalls++ }
        )
        assertEquals(14, completeCalls)
        assertEquals(2, completeBatch.notes.size)
        assertTrue(completeBatch.failedParseKeys.isEmpty())
    }

    @Test
    fun n3StreamingModeThrowsSameCeAtK() {
        val json = twoNoteBatchJson()
        val limits = StreamParseLimits(fullBufferThresholdChars = 0)
        for (k in listOf(1, 2, 3, 4, 5, 8, 9, 14, 16)) {
            val ce = CancellationException("STOP_$k")
            var calls = 0
            val check: () -> Unit = {
                calls++
                if (calls == k) throw ce
            }
            val thrown = runCatching {
                ZoteroJsonParser.parseItemsBatchStreaming(
                    StringReader(json),
                    limits,
                    ZoteroItemRecordSeams(),
                    check
                )
            }.exceptionOrNull()
            assertSame("k=$k", ce, thrown)
            assertEquals("k=$k", k, calls)
        }

        var completeCalls = 0
        val completeBatch = ZoteroJsonParser.parseItemsBatchStreaming(
            StringReader(json),
            limits,
            ZoteroItemRecordSeams(),
            { completeCalls++ }
        )
        assertEquals(16, completeCalls)
        assertEquals(2, completeBatch.notes.size)
        assertTrue(completeBatch.failedParseKeys.isEmpty())
    }

    @Test
    fun n3StripCalledOncePerNoteInBatch() {
        val json = twoNoteBatchJson()
        var stripCalls = 0
        val countingStrip: (String) -> String = { html ->
            stripCalls++
            ZoteroJsonParser.stripInlineBase64DataUris(html)
        }
        val batch = ZoteroJsonParser.parseItemsBatch(
            json,
            countingStrip,
            ZoteroItemRecordSeams(),
            {}
        )
        assertEquals(2, stripCalls)
        assertEquals(2, batch.notes.size)
        assertTrue(batch.failedParseKeys.isEmpty())
        val plainByKey = batch.notes.associate { it.key to it.plainText }
        assertEquals("alpha", plainByKey.getValue("K1"))
        assertEquals("beta", plainByKey.getValue("K2"))

        val streaming = ZoteroJsonParser.parseItemsBatchStreaming(
            StringReader(json),
            StreamParseLimits(fullBufferThresholdChars = 0),
            ZoteroItemRecordSeams(),
            {}
        )
        assertEquals(2, streaming.notes.size)
        assertTrue(streaming.failedParseKeys.isEmpty())
        val streamPlainByKey = streaming.notes.associate { it.key to it.plainText }
        assertEquals("alpha", streamPlainByKey.getValue("K1"))
        assertEquals("beta", streamPlainByKey.getValue("K2"))
    }

    @Test
    fun n3StreamingOversizedNoteCheckpoints() = runBlocking {
        val html = "<p>" + "a".repeat(1_000_100) + "</p>"
        assertEquals(1_000_107, html.length)
        val json = "[" + noteItemJson("BIG", 1, html) + "]"
        val limits = StreamParseLimits(fullBufferThresholdChars = 0)

        var calls = 0
        val check: () -> Unit = { calls++ }
        val batch = ZoteroJsonParser.parseItemsBatchStreaming(
            StringReader(json),
            limits,
            ZoteroItemRecordSeams(),
            check
        )
        assertEquals(190, calls)
        assertTrue("calls=$calls", calls > 100 && calls <= 400)
        assertEquals(1, batch.notes.size)
        assertTrue(batch.failedParseKeys.isEmpty())
        val note = batch.notes.single()
        assertEquals("a".repeat(200_000), note.plainText)

        for (k in listOf(1, 50, calls / 2, calls - 1)) {
            val ce = CancellationException("STOP_$k")
            var kCalls = 0
            val kCheck: () -> Unit = {
                kCalls++
                if (kCalls == k) throw ce
            }
            val thrown = runCatching {
                ZoteroJsonParser.parseItemsBatchStreaming(
                    StringReader(json),
                    limits,
                    ZoteroItemRecordSeams(),
                    kCheck
                )
            }.exceptionOrNull()
            assertSame("k=$k", ce, thrown)
            assertEquals("k=$k", k, kCalls)
        }
    }

    @Test
    fun n3PlainTextAndStripHookErrorsPropagateInline() {
        val json = twoNoteBatchJson()
        val wholeBoom = AssertionError("E")
        val wholeThrown = runCatching {
            ZoteroJsonParser.parseItemsBatch(json, ZoteroJsonParser::stripInlineBase64DataUris, ZoteroItemRecordSeams(), { throw wholeBoom })
        }.exceptionOrNull()
        assertSame(wholeBoom, wholeThrown)

        val streamingBoom = AssertionError("E")
        val streamingThrown = runCatching {
            ZoteroJsonParser.parseItemsBatchStreamingWithStats(
                StringReader(json),
                StreamParseLimits(),
                ZoteroItemRecordSeams(),
                { throw streamingBoom }
            )
        }.exceptionOrNull()
        assertSame(streamingBoom, streamingThrown)
    }

    @Test
    fun n4InjectedParserReceivesHookWiredToCallerContext() = runBlocking {
        SafeCrashRecorder.clearRecentNonFatalsForTest()
        val harness = SyncTestHarness()
        try {
            harness.setUpCredentials()
            val pathLog = PathLogInterceptor()
            val bodyClose = BodyCloseInterceptor(::isItemDataRequest)
            harness.server.dispatcher = syncDispatcher(2, mapOf("K1" to 1L, "K2" to 2L))
            val repo = harness.newRepository(client = trackedClient(pathLog, bodyClose))
            val jobRef = AtomicReference<Job>()
            val ce = CancellationException("REPO_CE")
            val captured = AtomicReference<() -> Unit>()
            installThreeArgParser(repo) { reader, _, check ->
                captured.set(check)
                val text = reader.readText()
                jobRef.get()!!.cancel(ce)
                check()
                ZoteroJsonParser.parseItemsBatch(text)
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
                assertSameCancellationOrigin("hook must be ctx.ensureActive() bound to caller job", ce, thrown)
                assertNull("cancelled run must not return", returned)
                assertTrue(job.isCancelled)
                assertNotNull(captured.get())
                assertTrue("dao.items must be empty", harness.dao.items.isEmpty())
                assertTrue("no note may be committed", harness.dao.notes.isEmpty())
                assertTrue("body must be closed on cancellation", bodyClose.bodyClosed.get())
                assertCancellationStateClean(harness, repo)
                assertTrue("paths=${pathLog.paths}", pathLog.paths.any { it.endsWith("/items") })
                assertEquals(2, pathLog.paths.count { it.endsWith("/items") })
                assertEquals(1, bodyClose.tracked.get())
            } finally {
                resetThreeArgParser(repo)
                if (!job.isCompleted) {
                    withTimeout(5_000L) { job.cancelAndJoin() }
                }
            }
        } finally {
            harness.close()
            SafeCrashRecorder.clearRecentNonFatalsForTest()
        }
    }

    @Test
    fun n4InjectedParserThrowingCeAbortsCleanlyWithoutStateChanges() = runBlocking {
        SafeCrashRecorder.clearRecentNonFatalsForTest()
        val harness = SyncTestHarness()
        try {
            harness.setUpCredentials()
            val pathLog = PathLogInterceptor()
            val bodyClose = BodyCloseInterceptor(::isItemDataRequest)
            harness.server.dispatcher = syncDispatcher(2, mapOf("K1" to 1L, "K2" to 2L))
            val repo = harness.newRepository(client = trackedClient(pathLog, bodyClose))
            val ce = CancellationException("REPO_CE")
            installThreeArgParser(repo) { reader, _, _ ->
                reader.readText()
                throw ce
            }
            try {
                val thrown = withTimeout(5_000L) {
                    runCatching { repo.syncLibraryWithResult(false) }.exceptionOrNull()
                }
                assertSameCancellationOrigin("parser-thrown cancellation must propagate", ce, thrown)
                assertTrue(harness.dao.items.isEmpty())
                assertTrue(harness.dao.notes.isEmpty())
                assertTrue("body must be closed on cancellation", bodyClose.bodyClosed.get())
                assertCancellationStateClean(harness, repo)
                assertEquals(2, pathLog.paths.count { it.endsWith("/items") })
                assertEquals(1, bodyClose.tracked.get())
            } finally {
                resetThreeArgParser(repo)
            }
        } finally {
            harness.close()
            SafeCrashRecorder.clearRecentNonFatalsForTest()
        }
    }

    @Test
    fun n4InjectedParserCheckWhileActiveDoesNotThrow() = runBlocking {
        SafeCrashRecorder.clearRecentNonFatalsForTest()
        val harness = SyncTestHarness()
        try {
            harness.setUpCredentials()
            val headerVersion = 2
            harness.server.dispatcher = syncDispatcher(headerVersion, mapOf("K1" to 1L, "K2" to 2L))
            val repo = harness.newRepository()
            installThreeArgParser(repo) { reader, limits, check ->
                check()
                val text = reader.readText()
                check()
                val batch = ZoteroJsonParser.parseItemsBatchStreaming(
                    StringReader(text),
                    limits,
                    checkCancelled = check
                )
                check()
                batch
            }
            try {
                val result = withTimeout(5_000L) { repo.syncLibraryWithResult(false) }
                assertTrue("sync must succeed: ${result.exceptionOrNull()}", result.isSuccess)
                result.getOrThrow()
                assertEquals(2, harness.dao.items.size)
                assertEquals(headerVersion.toLong(), harness.dao.getSyncState()!!.libraryVersion)
                assertEquals(0, repo.syncProgress.value.skippedParseCount)
                assertEquals(0, repo.syncProgress.value.pendingParseCount)
            } finally {
                resetThreeArgParser(repo)
            }
        } finally {
            harness.close()
            SafeCrashRecorder.clearRecentNonFatalsForTest()
        }
    }

    @Test
    fun n4ReadLayerCancelOnFirstBodyReadPropagatesAndClosesBody() = runBlocking {
        SafeCrashRecorder.clearRecentNonFatalsForTest()
        val harness = SyncTestHarness()
        try {
            harness.setUpCredentials()
            val pathLog = PathLogInterceptor()
            val bodyClose = BodyCloseInterceptor(::isItemDataRequest)
            val jobRef = AtomicReference<Job>()
            val ce = CancellationException("BODY_CE")
            val cancelOnFirstRead = CancelOnFirstReadInterceptor(::isItemDataRequest) {
                jobRef.get()?.cancel(ce)
            }
            val noteHtml = mapOf(
                "K1" to ("<p>" + "a".repeat(20_000) + "</p>"),
                "K2" to ("<p>" + "b".repeat(20_000) + "</p>")
            )
            harness.server.dispatcher = syncDispatcher(
                headerVersion = 2,
                versionOf = mapOf("K1" to 1L, "K2" to 2L),
                noteHtml = noteHtml
            )
            val repo = harness.newRepository(
                client = trackedClient(pathLog, bodyClose, cancelOnFirstRead)
            )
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
                assertSameCancellationOrigin("read-layer cancellation must propagate", ce, thrown)
                assertNull("cancelled run must not return", returned)
                assertTrue(job.isCancelled)
                assertTrue("body must be closed on cancellation", bodyClose.bodyClosed.get())
                assertTrue(harness.dao.items.isEmpty())
                assertTrue("no note may be committed on read-layer cancellation", harness.dao.notes.isEmpty())
                assertCancellationStateClean(harness, repo)
                assertEquals(2, pathLog.paths.count { it.endsWith("/items") })
                assertEquals(1, bodyClose.tracked.get())
            } finally {
                if (!job.isCompleted) {
                    withTimeout(5_000L) { job.cancelAndJoin() }
                }
            }
        } finally {
            harness.close()
            SafeCrashRecorder.clearRecentNonFatalsForTest()
        }
    }

    @Test
    fun n4DefaultParserCancelAfter16KiBOnPrefixPathThrowsFromParserCheckpoint() = runBlocking {
        SafeCrashRecorder.clearRecentNonFatalsForTest()
        val harness = SyncTestHarness()
        try {
            harness.setUpCredentials()
            val pathLog = PathLogInterceptor()
            val bodyClose = BodyCloseInterceptor(::isItemDataRequest)
            val jobRef = AtomicReference<Job>()
            val ce = CancellationException("PREFIX_CE")
            val cancelOnEof = CancelOnEofInterceptor(::isItemDataRequest) {
                jobRef.get()?.cancel(ce)
            }
            val html = "<p>" + "a".repeat(8_000) + "</p>"
            val noteHtml = mapOf("K1" to html, "K2" to html, "K3" to html)
            harness.server.dispatcher = syncDispatcher(
                headerVersion = 3,
                versionOf = mapOf("K1" to 1L, "K2" to 2L, "K3" to 3L),
                noteHtml = noteHtml
            )
            val repo = harness.newRepository(
                client = trackedClient(pathLog, bodyClose, cancelOnEof)
            )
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
                assertSameCancellationOrigin("prefix-path parser checkpoint cancellation must propagate", ce, thrown)
                assertNull("cancelled run must not return", returned)
                assertTrue(job.isCancelled)
                assertTrue("body must be closed on cancellation", bodyClose.bodyClosed.get())
                assertTrue(harness.dao.items.isEmpty())
                assertTrue("no note may be committed on parser-checkpoint cancellation", harness.dao.notes.isEmpty())
                assertCancellationStateClean(harness, repo)
                assertTrue("paths=${pathLog.paths}", pathLog.paths.any { it.endsWith("/items") })
                assertEquals(2, pathLog.paths.count { it.endsWith("/items") })
                assertEquals(1, bodyClose.tracked.get())
            } finally {
                if (!job.isCompleted) {
                    withTimeout(5_000L) { job.cancelAndJoin() }
                }
            }
        } finally {
            harness.close()
            SafeCrashRecorder.clearRecentNonFatalsForTest()
        }
    }

    @Test
    fun n4TopFirstParserHookWired() = runBlocking {
        SafeCrashRecorder.clearRecentNonFatalsForTest()
        val harness = SyncTestHarness()
        try {
            harness.setUpCredentials()
            val pathLog = PathLogInterceptor()
            val bodyClose = BodyCloseInterceptor(::isItemDataRequest)
            val versions = (1..500).associate { "K$it" to it.toLong() }
            harness.server.dispatcher = syncDispatcher(
                headerVersion = 500,
                versionOf = versions,
                topKeys = listOf("K1", "K2")
            )
            val repo = harness.newRepository(
                client = trackedClient(pathLog, bodyClose),
                topFirstEnabled = true
            )
            val jobRef = AtomicReference<Job>()
            val ce = CancellationException("TOP_CE")
            val captured = AtomicReference<() -> Unit>()
            installThreeArgParser(repo) { reader, _, check ->
                captured.set(check)
                val text = reader.readText()
                jobRef.get()!!.cancel(ce)
                check()
                ZoteroJsonParser.parseItemsBatch(text)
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
                assertSameCancellationOrigin("top-first hook cancellation must propagate", ce, thrown)
                assertNull("cancelled run must not return", returned)
                assertTrue(job.isCancelled)
                assertNotNull(captured.get())
                assertTrue("paths=${pathLog.paths}", pathLog.paths.any { it.endsWith("/items/top") })
                assertEquals(1, pathLog.paths.count { it.endsWith("/items/top") })
                assertEquals(
                    "only the initial /items versions request may remain after top cancellation",
                    1,
                    pathLog.paths.count { it.endsWith("/items") }
                )
                assertTrue("top body must be closed", bodyClose.bodyClosed.get())
                assertEquals(1, bodyClose.tracked.get())
                assertTrue(harness.dao.items.isEmpty())
                assertTrue("top notes must not be persisted", harness.dao.notes.isEmpty())
                assertCancellationStateClean(harness, repo)
            } finally {
                resetThreeArgParser(repo)
                if (!job.isCompleted) {
                    withTimeout(5_000L) { job.cancelAndJoin() }
                }
            }
        } finally {
            harness.close()
            SafeCrashRecorder.clearRecentNonFatalsForTest()
        }
    }

    @Test
    fun n5LegacyScannerCallersStillCompileAndRun() {
        val collected = mutableListOf<JsonElement>()
        val scanner = ZoteroItemsBatchScanner(
            ReplayCharSource("", StringReader(twoNoteBatchJson())),
            StreamParseLimits()
        ) { element, _ -> collected += element }
        scanner.scan()
        assertEquals(2, collected.size)

        val fresh: StreamedNoteContent = NoteStreamCapture().finish()
        assertEquals("", fresh.plainText)
        assertEquals("", fresh.htmlContent)
        assertEquals("", fresh.title)

        val named: StreamedNoteContent = NoteStreamCapture().finish(checkCancelled = {})
        assertEquals("", named.plainText)
        assertEquals("", named.htmlContent)
        assertEquals("", named.title)
    }
}
