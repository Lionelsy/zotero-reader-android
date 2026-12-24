package io.github.lionelsy.zoteroreader.data.zotero

import io.github.lionelsy.zoteroreader.ResourceFileAppStrings
import io.github.lionelsy.zoteroreader.data.prefs.AppPreferences
import io.github.lionelsy.zoteroreader.domain.AppStrings
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import okhttp3.OkHttpClient
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer

/**
 * Shared JVM fixtures for the C3 Zotero sync tests (P1-7).
 *
 * Baseline-compilable on purpose: every symbol referenced here already exists at `bccf882`
 * (plus the one-word `FakeLibraryDao` visibility prep, `private` -> `internal`). The green-phase
 * C3 tests extend this file rather than duplicating MockWebServer/response setup.
 */

/** A 200 JSON response carrying `Last-Modified-Version: [version]` and [body]. */
internal fun jsonResponse(version: Int, body: String): MockResponse =
    MockResponse()
        .setResponseCode(200)
        .addHeader("Last-Modified-Version", version.toString())
        .setBody(body)

/** An empty `/deleted` payload (no collections, no items) at [version]. */
internal fun emptyDeletedResponse(version: Int): MockResponse =
    jsonResponse(version, """{"collections":[],"items":[]}""")

/**
 * Minimal valid `journalArticle` record, byte-for-byte the same shape as
 * `ZoteroSyncRepositoryTest.minimalItemJson`.
 */
internal fun minimalItemJson(key: String, version: Int): String =
    """{"key":"$key","version":$version,"data":{"key":"$key","version":$version,"itemType":"journalArticle","title":"Paper $key"}}"""

/** JSON object for `/items?format=versions`, in [entries]' map iteration order. */
internal fun versionsBody(entries: Map<String, Long>): String =
    entries.entries.joinToString(prefix = "{", postfix = "}") { (key, value) -> "\"$key\": $value" }

/** JSON array of minimal items for `/items?itemKey=...`, in list order. */
internal fun batchBody(entries: List<Pair<String, Int>>): String =
    entries.joinToString(prefix = "[", postfix = "]") { (key, version) ->
        minimalItemJson(key, version)
    }

/**
 * A chunked 200 response: [body] is flushed as HTTP chunks of at most [maxChunkSize] bytes so
 * streaming / bounded readers observe it incrementally. [headers] are appended verbatim after
 * `Last-Modified-Version`.
 */
internal fun chunkedResponse(
    version: Int,
    body: String,
    maxChunkSize: Int = 1024,
    headers: Map<String, String> = emptyMap()
): MockResponse {
    val response = MockResponse()
        .setResponseCode(200)
        .addHeader("Last-Modified-Version", version.toString())
        .setChunkedBody(body, maxChunkSize)
    headers.forEach { (name, value) -> response.addHeader(name, value) }
    return response
}

/**
 * Per-test sync environment: its own [MockWebServer] (already started), an in-memory
 * `ZoteroSyncRepositoryTest.FakeLibraryDao` and [AppPreferences] backed by in-memory stores.
 *
 * Call [close] in `finally` and clear non-fatal diagnostics with
 * `SafeCrashRecorder.clearRecentNonFatalsForTest()`.
 */
internal class SyncTestHarness(
    val strings: AppStrings = ResourceFileAppStrings()
) {
    val server: MockWebServer = MockWebServer().also { it.start() }
    val dao: ZoteroSyncRepositoryTest.FakeLibraryDao = ZoteroSyncRepositoryTest.FakeLibraryDao()
    val prefs: AppPreferences = AppPreferences.createForTesting(strings = strings)
    var fakeNow: Long = 1_741_000_000_000L

    /** Writes credentials into [prefs] so a sync skips `/keys/current`. */
    fun setUpCredentials(apiKey: String = "RO_KEY", userId: String = "123456") {
        prefs.zoteroApiKey = apiKey
        prefs.zoteroUserId = userId
    }

    /**
     * Builds a [ZoteroSyncRepository] against this harness's [server] through its internal
     * constructor and installs [retryPolicy] before any run starts.
     */
    fun newRepository(
        client: OkHttpClient = OkHttpClient.Builder().retryOnConnectionFailure(false).build(),
        topFirstEnabled: Boolean = false,
        retryPolicy: SyncRetryPolicy = SyncRetryPolicy(
            minDelayMs = 1L,
            baseDelayMs = 1L,
            maxDelayMs = 5L,
            minRequestIntervalMs = 0L
        ),
        ioDispatcher: CoroutineDispatcher = Dispatchers.IO,
        onSyncCompleted: (suspend () -> Unit)? = null,
        onInvalidateCachedFiles: (suspend (List<String>) -> Unit)? = null
    ): ZoteroSyncRepository = ZoteroSyncRepository(
        libraryDao = dao,
        prefs = prefs,
        okHttpClient = client,
        baseUrl = server.url("/").toString(),
        ioDispatcher = ioDispatcher,
        clock = { fakeNow },
        onInvalidateCachedFiles = onInvalidateCachedFiles,
        onSyncCompleted = onSyncCompleted,
        topFirstEnabled = topFirstEnabled,
        strings = strings
    ).also { repo ->
        repo.retryPolicy = retryPolicy
    }

    /** A repository that never retries HTTP failures (`maxRetries = 0`). */
    fun failFastRepository(
        client: OkHttpClient = OkHttpClient.Builder().retryOnConnectionFailure(false).build(),
        topFirstEnabled: Boolean = false
    ): ZoteroSyncRepository = newRepository(
        client = client,
        topFirstEnabled = topFirstEnabled,
        retryPolicy = SyncRetryPolicy(
            maxRetries = 0,
            minDelayMs = 1L,
            baseDelayMs = 1L,
            maxDelayMs = 5L,
            minRequestIntervalMs = 0L
        )
    )

    /** Shuts down the mock server; call once in `finally`. */
    fun close() {
        server.shutdown()
    }
}
