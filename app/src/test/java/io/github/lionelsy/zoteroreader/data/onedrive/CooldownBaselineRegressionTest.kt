package io.github.lionelsy.zoteroreader.data.onedrive

import io.github.lionelsy.zoteroreader.R
import io.github.lionelsy.zoteroreader.ResourceFileAppStrings
import io.github.lionelsy.zoteroreader.data.prefs.AppPreferences
import io.github.lionelsy.zoteroreader.domain.DownloadState
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.runTest
import okhttp3.mockwebserver.Dispatcher
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.RecordedRequest
import okio.Buffer
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

/**
 * Behaviour of the shared Graph cooldown around the real OneDrive download path, using only
 * symbols that exist at the baseline commit: an entry arriving inside a long Retry-After window
 * must fail fast without sending any request or waiting, while the cooldown state stays scoped to
 * a single file manager instance.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class CooldownBaselineRegressionTest {

    private val strings = ResourceFileAppStrings()

    @get:Rule
    val tempFolder = TemporaryFolder()

    private lateinit var server: MockWebServer

    @Before
    fun setUp() {
        server = MockWebServer().apply { start() }
    }

    @After
    fun tearDown() {
        server.shutdown()
    }

    private fun newPrefs(): AppPreferences =
        AppPreferences.createForTesting(strings = strings).apply {
            oneDriveBasePath = "Zotero/storage"
        }

    private fun newManager(
        cacheDir: File,
        metadata: FakeAttachmentCacheMetadataStore,
        prefs: AppPreferences
    ): OneDriveFileManager = newGraphFileManager(
        cacheDir = cacheDir,
        metadata = metadata,
        prefs = prefs,
        authService = FakeOneDriveAuthService(),
        server = server,
        strings = strings
    )

    private fun metadataResponse(key: String): MockResponse = MockResponse()
        .setResponseCode(200)
        .setBody(
            """{"id":"item-$key","name":"Paper.pdf","size":$PREFETCH_TEST_PDF_BYTES,"eTag":"\"etag-$key\"","@microsoft.graph.downloadUrl":"${server.url("/download/$key")}"}"""
        )

    private fun throttleResponse(retryAfterSeconds: Int): MockResponse = MockResponse()
        .setResponseCode(429)
        .addHeader("Retry-After", retryAfterSeconds.toString())
        .setBody("""{"error":{"code":"tooManyRequests"}}""")

    private fun bodyResponse(): MockResponse =
        MockResponse().setResponseCode(200).setBody(Buffer().write(ByteArray(PREFETCH_TEST_PDF_BYTES)))

    /**
     * Metadata lookups for [throttledKey] answer 429 with a 300 second Retry-After; metadata
     * lookups and the body download for [healthyKey] answer 200.
     */
    private fun servePerKey(throttledKey: String, healthyKey: String) {
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                val path = request.path.orEmpty()
                return when {
                    path.startsWith("/download/") ->
                        if (path.substringBefore('?') == "/download/$healthyKey") {
                            bodyResponse()
                        } else {
                            MockResponse().setResponseCode(404)
                        }
                    path.contains(throttledKey) -> throttleResponse(300)
                    path.contains(healthyKey) -> metadataResponse(healthyKey)
                    else -> MockResponse().setResponseCode(404)
                }
            }
        }
    }

    @Test
    fun secondEntryInsideRetryAfter300WindowFailsFastWithoutAnyRequest() = runTest {
        val throttledKey = "T3A00001"
        val healthyKey = "T3A00002"
        val cacheDir = tempFolder.newFolder("pdf_cache")
        val metadata = FakeAttachmentCacheMetadataStore()
        val manager = newManager(cacheDir, metadata, newPrefs())
        manager.ioDispatcher = StandardTestDispatcher(testScheduler)
        val throttledRow = pdfAttachment(throttledKey)
        val healthyRow = pdfAttachment(healthyKey)
        metadata.putAttachment(throttledRow)
        metadata.putAttachment(healthyRow)
        servePerKey(throttledKey, healthyKey)
        val budget = PrefetchDownloadBudget(10_000L)

        val firstResult = manager.ensureCachedForPrefetch(throttledRow, emptySet(), budget)

        assertTrue("the throttled entry must fail", firstResult.isFailure)
        val firstFailed = manager.downloadStates.value[throttledKey] as? DownloadState.Failed
        assertNotNull("the throttled entry must publish a failed state", firstFailed)
        assertEquals(
            strings[R.string.data_onedrive_file_resolve_throttled],
            firstFailed!!.message
        )
        assertEquals("only the throttled metadata lookup may be sent", 1, server.requestCount)
        assertEquals("the throttled entry must not wait", 0L, testScheduler.currentTime)

        val secondResult = manager.ensureCachedForPrefetch(healthyRow, emptySet(), budget)

        assertTrue("the second entry must fail fast inside the 300 s cooldown", secondResult.isFailure)
        assertTrue(
            "expected SafeDownloadException, got ${secondResult.exceptionOrNull()}",
            secondResult.exceptionOrNull() is SafeDownloadException
        )
        val secondFailed = manager.downloadStates.value[healthyKey] as? DownloadState.Failed
        assertNotNull("the second entry must publish a failed state", secondFailed)
        assertEquals(
            strings[R.string.data_onedrive_file_resolve_throttled],
            secondFailed!!.message
        )
        assertEquals("no request may be sent inside the shared cooldown", 1, server.requestCount)
        assertEquals("the fast-failed entry must not wait", 0L, testScheduler.currentTime)
        assertFalse(
            "the fast-failed entry must not create a cache directory",
            File(cacheDir, healthyKey).exists()
        )
    }

    @Test
    fun cooldownGateIsScopedToTheManagerInstance() = runTest {
        val throttledKey = "T8A00001"
        val healthyKey = "T8B00001"
        val firstCacheDir = tempFolder.newFolder("pdf_cache_first")
        val firstMetadata = FakeAttachmentCacheMetadataStore()
        val firstManager = newManager(firstCacheDir, firstMetadata, newPrefs())
        val secondCacheDir = tempFolder.newFolder("pdf_cache_second")
        val secondMetadata = FakeAttachmentCacheMetadataStore()
        val secondManager = newManager(secondCacheDir, secondMetadata, newPrefs())
        firstManager.ioDispatcher = StandardTestDispatcher(testScheduler)
        secondManager.ioDispatcher = StandardTestDispatcher(testScheduler)
        val throttledRow = pdfAttachment(throttledKey)
        val healthyRow = pdfAttachment(healthyKey)
        firstMetadata.putAttachment(throttledRow)
        secondMetadata.putAttachment(healthyRow)
        servePerKey(throttledKey, healthyKey)

        val firstResult = firstManager.ensureCachedForPrefetch(
            throttledRow,
            emptySet(),
            PrefetchDownloadBudget(10_000L)
        )

        assertTrue("the throttled entry must fail on the first manager", firstResult.isFailure)
        assertEquals("only the throttled metadata lookup may be sent", 1, server.requestCount)

        val secondResult = secondManager.ensureCachedForPrefetch(
            healthyRow,
            emptySet(),
            PrefetchDownloadBudget(10_000L)
        )

        assertTrue(
            "an independent manager must not inherit another manager's cooldown: ${secondResult.exceptionOrNull()}",
            secondResult.isSuccess
        )
        assertEquals(
            "the throttled lookup plus the second manager's metadata and body",
            3,
            server.requestCount
        )
        assertTrue(
            "the independent manager must commit its downloaded file",
            File(File(secondCacheDir, healthyKey), "Paper.pdf").isFile
        )
    }
}
