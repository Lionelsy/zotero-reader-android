package io.github.lionelsy.zoteroreader.data.zotero

import io.github.lionelsy.zoteroreader.R
import io.github.lionelsy.zoteroreader.util.SafeCrashRecorder
import kotlinx.coroutines.runBlocking
import okhttp3.mockwebserver.Dispatcher
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.RecordedRequest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicInteger

/**
 * New-API cooldown tests (H1-03, DESIGN-A §5.5.2 N0/T12/T16/T17).
 *
 * All four methods are red-newapi: they reference the frozen internal exception types and/or the
 * `outerSyncDiagnosticTag` mapping assertions, so the file intentionally fails to compile at
 * baseline 061136c. All four methods are ordinary red tests (no guard methods). Helpers are
 * privately duplicated in this file and do not reuse another test class's private members.
 */
class ZoteroSyncCooldownNewApiTest {

    @Test
    fun cooldownExceptionTypesExposeFixedShapeAndDiagnosticTags() {
        val h = SyncTestHarness()
        h.setUpCredentials()
        try {
            runBlocking {
                val long = ZoteroLongCooldownException(120L, "cool")
                val rate = ZoteroRateLimitedException("limited")
                val hint = ZoteroServerHintTooLongException("hint")
                val base = ZoteroSyncException("base", java.io.IOException("cause"))

                assertTrue(long is ZoteroSyncException)
                assertTrue(long is java.io.IOException)
                assertEquals(120L, long.remainingSeconds)
                assertEquals("cool", long.message)
                assertTrue(rate is ZoteroSyncException)
                assertEquals("limited", rate.message)
                assertTrue(hint is ZoteroSyncException)
                assertEquals("hint", hint.message)
                assertEquals("base", base.message)
                assertEquals("cause", base.cause?.message)

                assertEquals("ZoteroSync:ZoteroSyncException", outerSyncDiagnosticTag(long))
                assertEquals("ZoteroSync:ZoteroSyncException", outerSyncDiagnosticTag(rate))
                assertEquals("ZoteroSync:ZoteroSyncException", outerSyncDiagnosticTag(hint))
                assertEquals(
                    "ZoteroSync:ZoteroSyncException",
                    outerSyncDiagnosticTag(ZoteroSyncException("x"))
                )
                assertEquals(
                    "ZoteroSync:ResponseTooLargeException",
                    outerSyncDiagnosticTag(ResponseTooLargeException(1L))
                )
                assertEquals(
                    "ZoteroSync:RecordTooLargeException",
                    outerSyncDiagnosticTag(RecordTooLargeException(1, 2))
                )
                assertEquals(
                    "ZoteroSync:RecordTooLargeException",
                    outerSyncDiagnosticTag(ElementNodeLimitException(1, 2))
                )
                assertEquals("ZoteroSync:AssertionError", outerSyncDiagnosticTag(AssertionError()))
            }
        } finally {
            h.close()
            SafeCrashRecorder.clearRecentNonFatalsForTest()
        }
    }

    @Test
    fun topDisabledLongCooldownOnDetailBatchRecoversWithNineDetailBatches() {
        val h = SyncTestHarness()
        h.setUpCredentials()
        try {
            runBlocking {
                val keys401 = (0 until 401).map { "K" + it.toString().padStart(4, '0') }
                val versionOf = keys401.indices.associate { keys401[it] to (it + 1).toLong() }
                val repo = h.newRepository(
                    topFirstEnabled = false,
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
                val detailCalls = AtomicInteger(0)
                val detailSizes = CopyOnWriteArrayList<Int>()
                val dispatcher = CooldownNewApiRecordingDispatcher { request ->
                    when {
                        request.path().endsWith("/collections") -> jsonResponse(401, "[]")
                        request.path().endsWith("/deleted") -> emptyDeletedResponse(401)
                        request.path().endsWith("/items") && request.query("format") == "versions" ->
                            jsonResponse(401, versionsBody(versionOf))
                        request.path().endsWith("/items") -> {
                            val requested = request.query("itemKey").orEmpty()
                                .split(",")
                                .filter { it.isNotBlank() }
                            detailSizes.add(requested.size)
                            if (detailCalls.incrementAndGet() == 1) {
                                MockResponse().setResponseCode(429)
                                    .addHeader("Retry-After", "120")
                                    .setBody("slow")
                            } else {
                                itemBatchResponse(request, versionOf)
                            }
                        }
                        request.path().endsWith("/keys/current") ->
                            MockResponse().setResponseCode(200).setBody(KEY_JSON)
                        else -> MockResponse().setResponseCode(400)
                            .setBody("unexpected request: ${request.path()}")
                    }
                }
                h.server.dispatcher = dispatcher
                SafeCrashRecorder.clearRecentNonFatalsForTest()

                val first = repo.syncLibraryWithResult(false)
                assertTrue(first.isFailure)
                assertEquals(4, dispatcher.requests.size)
                assertEquals(listOf(50), detailSizes.toList())
                assertTrue(h.dao.items.isEmpty())
                assertEquals(0L, h.dao.getSyncState()?.libraryVersion)
                assertEquals(
                    h.strings[R.string.data_zotero_sync_http_rate_limited],
                    h.dao.getSyncState()?.lastError
                )
                assertEquals(failedRateLimit(h), repo.syncProgress.value.message)
                val firstDiags = SafeCrashRecorder.getRecentNonFatals()
                assertTrue(
                    firstDiags.any {
                        it.contains(outerSyncDiagnosticTag(ZoteroRateLimitedException("probe")))
                    }
                )
                assertTrue(firstDiags.none { it.contains("zotero_top_first") })

                fakeNanos += 30_000_000_000L
                val cooled = repo.syncLibraryWithResult(false)
                assertTrue(cooled.isFailure)
                assertEquals(4, dispatcher.requests.size)
                assertEquals(
                    h.strings.format(
                        R.string.data_zotero_sync_failed,
                        h.strings.plural(R.plurals.data_zotero_sync_cooldown_remaining, 90, 90)
                    ),
                    repo.syncProgress.value.message
                )
                val verified = repo.verifyApiKey("RO_KEY")
                assertTrue(verified.isFailure)
                assertEquals(4, dispatcher.requests.size)

                val requestsBeforeRecovery = dispatcher.requests.size
                fakeNanos += 100_000_000_000L
                val recovered = repo.syncLibraryWithResult(false)
                assertTrue(recovered.isSuccess)
                val outcome = recovered.getOrThrow()
                assertEquals(12, dispatcher.requests.size - requestsBeforeRecovery)
                assertEquals(16, dispatcher.requests.size)
                assertEquals(
                    listOf(50, 50, 50, 50, 50, 50, 50, 50, 50, 1),
                    detailSizes.toList()
                )
                assertEquals(401, h.dao.items.size)
                assertEquals(401, outcome.papersChanged)
                assertEquals(401, outcome.processedCount)
                assertEquals(401L, outcome.toVersion)
                assertEquals(401L, h.dao.getSyncState()?.libraryVersion)
                assertTrue(dispatcher.requests.none { it.path().endsWith("/items/top") })
            }
        } finally {
            h.close()
            SafeCrashRecorder.clearRecentNonFatalsForTest()
        }
    }

    @Test
    fun terminalShortRetryAfterThenRecoveryOverFiveHundredKeysUsesTenDetailBatches() {
        val h = SyncTestHarness()
        h.setUpCredentials()
        try {
            runBlocking {
                val repo = h.failFastRepository(topFirstEnabled = false)
                val keys500 = keys(500)
                val versionOf = keys500.indices.associate { keys500[it] to (it + 1).toLong() }
                val detailCalls = AtomicInteger(0)
                val detailSizes = CopyOnWriteArrayList<Int>()
                val dispatcher = CooldownNewApiRecordingDispatcher { request ->
                    when {
                        request.path().endsWith("/collections") -> jsonResponse(500, "[]")
                        request.path().endsWith("/deleted") -> emptyDeletedResponse(500)
                        request.path().endsWith("/items") && request.query("format") == "versions" ->
                            jsonResponse(500, versionsBody(versionOf))
                        request.path().endsWith("/items") -> {
                            val requested = request.query("itemKey").orEmpty()
                                .split(",")
                                .filter { it.isNotBlank() }
                            detailSizes.add(requested.size)
                            if (detailCalls.incrementAndGet() == 1) {
                                MockResponse().setResponseCode(429)
                                    .addHeader("Retry-After", "1")
                                    .setBody("slow")
                            } else {
                                itemBatchResponse(request, versionOf)
                            }
                        }
                        else -> MockResponse().setResponseCode(400)
                            .setBody("unexpected request: ${request.path()}")
                    }
                }
                h.server.dispatcher = dispatcher
                SafeCrashRecorder.clearRecentNonFatalsForTest()

                val first = repo.syncLibraryWithResult(false)
                assertTrue(first.isFailure)
                assertEquals(4, dispatcher.requests.size)
                assertEquals(listOf(50), detailSizes.toList())
                assertEquals(
                    h.strings[R.string.data_zotero_sync_http_rate_limited],
                    h.dao.getSyncState()?.lastError
                )
                val firstDiags = SafeCrashRecorder.getRecentNonFatals()
                assertTrue(
                    firstDiags.any {
                        it.contains(outerSyncDiagnosticTag(ZoteroRateLimitedException("probe")))
                    }
                )

                val startNanos = System.nanoTime()
                val second = repo.syncLibraryWithResult(false)
                val elapsedMs = (System.nanoTime() - startNanos) / 1_000_000L
                assertTrue(second.isSuccess)
                val outcome = second.getOrThrow()
                assertTrue(
                    "short Retry-After pause must be honoured once (elapsedMs=$elapsedMs)",
                    elapsedMs >= 900L && elapsedMs < 2000L
                )
                assertEquals(17, dispatcher.requests.size)
                assertEquals(List(11) { 50 }, detailSizes.toList())
                assertEquals(500, h.dao.items.size)
                assertEquals(500, outcome.papersChanged)
                assertEquals(500, outcome.processedCount)
                assertEquals(500L, outcome.toVersion)
                assertEquals(500L, h.dao.getSyncState()?.libraryVersion)
            }
        } finally {
            h.close()
            SafeCrashRecorder.clearRecentNonFatalsForTest()
        }
    }

    @Test
    fun serverBusyHintTooLongPropagatesWithExistingTagAndRecoversTenBatches() {
        val h = SyncTestHarness()
        h.setUpCredentials()
        try {
            runBlocking {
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
                val keys500 = keys(500)
                val versionOf = keys500.indices.associate { keys500[it] to (it + 1).toLong() }
                val detailCalls = AtomicInteger(0)
                val detailSizes = CopyOnWriteArrayList<Int>()
                val dispatcher = CooldownNewApiRecordingDispatcher { request ->
                    when {
                        request.path().endsWith("/collections") -> jsonResponse(500, "[]")
                        request.path().endsWith("/deleted") -> emptyDeletedResponse(500)
                        request.path().endsWith("/items") && request.query("format") == "versions" ->
                            jsonResponse(500, versionsBody(versionOf))
                        request.path().endsWith("/items") -> {
                            val requested = request.query("itemKey").orEmpty()
                                .split(",")
                                .filter { it.isNotBlank() }
                            detailSizes.add(requested.size)
                            if (detailCalls.incrementAndGet() == 1) {
                                MockResponse().setResponseCode(503)
                                    .addHeader("Backoff", "120")
                                    .setBody("busy")
                            } else {
                                itemBatchResponse(request, versionOf)
                            }
                        }
                        request.path().endsWith("/keys/current") ->
                            MockResponse().setResponseCode(200).setBody(KEY_JSON)
                        else -> MockResponse().setResponseCode(400)
                            .setBody("unexpected request: ${request.path()}")
                    }
                }
                h.server.dispatcher = dispatcher
                SafeCrashRecorder.clearRecentNonFatalsForTest()

                val serverUnavailable =
                    h.strings[R.string.data_zotero_sync_http_server_unavailable]
                val first = repo.syncLibraryWithResult(false)
                assertTrue(first.isFailure)
                assertEquals(4, dispatcher.requests.size)
                assertEquals(serverUnavailable, h.dao.getSyncState()?.lastError)
                assertEquals(
                    h.strings.format(R.string.data_zotero_sync_failed, serverUnavailable),
                    repo.syncProgress.value.message
                )
                val firstDiags = SafeCrashRecorder.getRecentNonFatals()
                assertTrue(
                    firstDiags.any {
                        it.contains(
                            outerSyncDiagnosticTag(ZoteroServerHintTooLongException("probe"))
                        )
                    }
                )

                fakeNanos += 30_000_000_000L
                val cooled = repo.syncLibraryWithResult(false)
                assertTrue(cooled.isFailure)
                assertEquals(4, dispatcher.requests.size)
                assertEquals(
                    h.strings.format(
                        R.string.data_zotero_sync_failed,
                        h.strings.plural(R.plurals.data_zotero_sync_cooldown_remaining, 90, 90)
                    ),
                    repo.syncProgress.value.message
                )
                val verified = repo.verifyApiKey("RO_KEY")
                assertTrue(verified.isFailure)
                assertEquals(4, dispatcher.requests.size)

                val requestsBeforeRecovery = dispatcher.requests.size
                fakeNanos += 100_000_000_000L
                val recovered = repo.syncLibraryWithResult(false)
                assertTrue(recovered.isSuccess)
                val outcome = recovered.getOrThrow()
                assertEquals(13, dispatcher.requests.size - requestsBeforeRecovery)
                assertEquals(17, dispatcher.requests.size)
                assertEquals(listOf(50) + List(10) { 50 }, detailSizes.toList())
                assertEquals(500, h.dao.items.size)
                assertEquals(500, outcome.papersChanged)
                assertEquals(500, outcome.processedCount)
                assertEquals(500L, outcome.toVersion)
                assertEquals(500L, h.dao.getSyncState()?.libraryVersion)
            }
        } finally {
            h.close()
            SafeCrashRecorder.clearRecentNonFatalsForTest()
        }
    }
}

private const val KEY_JSON = """{"key":"RO_KEY","userID":123456,"username":"tester","access":{"user":{"library":true,"write":false}}}"""

private fun keys(n: Int, prefix: String = "K"): List<String> =
    (0 until n).map { prefix + it.toString().padStart(4, '0') }

private fun itemBatchResponse(request: RecordedRequest, versionOf: Map<String, Long>): MockResponse {
    val requested = request.requestUrl?.queryParameter("itemKey").orEmpty().split(",").filter { it.isNotBlank() }
    return jsonResponse(versionOf.values.maxOrNull()?.toInt() ?: 1, batchBody(requested.map { it to versionOf.getValue(it).toInt() }))
}

private fun failedRateLimit(h: SyncTestHarness): String = h.strings.format(
    R.string.data_zotero_sync_failed,
    h.strings[R.string.data_zotero_sync_http_rate_limited]
)

private class CooldownNewApiRecordingDispatcher(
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
