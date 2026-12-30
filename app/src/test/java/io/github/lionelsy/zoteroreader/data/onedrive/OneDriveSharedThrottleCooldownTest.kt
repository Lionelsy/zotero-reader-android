package io.github.lionelsy.zoteroreader.data.onedrive

import io.github.lionelsy.zoteroreader.R
import io.github.lionelsy.zoteroreader.ResourceFileAppStrings
import io.github.lionelsy.zoteroreader.data.prefs.AppPreferences
import io.github.lionelsy.zoteroreader.domain.DownloadState
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.async
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import okhttp3.mockwebserver.Dispatcher
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.RecordedRequest
import okhttp3.mockwebserver.SocketPolicy
import okio.Buffer
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.io.IOException

/**
 * Shared Graph 429/503 cooldown behaviour of one OneDrive file manager instance on virtual time:
 * concurrent metadata and content requests wait for one shared deadline, over-cap long cooldowns
 * fail fast with no request or wait, cancellations land within one 500 ms slice, and the cooldown
 * survives a clear cycle.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class OneDriveSharedThrottleCooldownTest {

    private val strings = ResourceFileAppStrings()

    @get:Rule
    val tempFolder = TemporaryFolder()

    private lateinit var server: MockWebServer
    private lateinit var cacheDir: File
    private lateinit var prefs: AppPreferences
    private lateinit var metadata: FakeAttachmentCacheMetadataStore
    private lateinit var fileManager: OneDriveFileManager

    /**
     * Routes each request by path: `/download/<key>` is a body request, anything else is a
     * metadata lookup for the key segment right before the file name. Both scripts receive the
     * 1-based attempt number for their key, so a test can throttle only the first answer.
     */
    private class ScriptedGraph(
        private val server: MockWebServer,
        private val metadataScript: (key: String, attempt: Int) -> MockResponse,
        private val bodyScript: (key: String, attempt: Int) -> MockResponse
    ) : Dispatcher() {
        private val metadataAttempts = HashMap<String, Int>()
        private val bodyAttempts = HashMap<String, Int>()

        @Synchronized
        override fun dispatch(request: RecordedRequest): MockResponse {
            val path = request.path.orEmpty()
            if (path.startsWith("/download/")) {
                val key = path.removePrefix("/download/").substringBefore('?')
                val attempt = (bodyAttempts[key] ?: 0) + 1
                bodyAttempts[key] = attempt
                return bodyScript(key, attempt)
            }
            val parts = path.substringBefore('?').split('/').filter { it.isNotEmpty() }
            val key = if (parts.size >= 2) parts[parts.size - 2] else ""
            val attempt = (metadataAttempts[key] ?: 0) + 1
            metadataAttempts[key] = attempt
            return metadataScript(key, attempt)
        }
    }

    @Before
    fun setUp() {
        server = MockWebServer().apply { start() }
        cacheDir = tempFolder.newFolder("pdf_cache")
        prefs = AppPreferences.createForTesting(strings = strings).apply {
            oneDriveBasePath = "Zotero/storage"
        }
        metadata = FakeAttachmentCacheMetadataStore()
        fileManager = newGraphFileManager(
            cacheDir = cacheDir,
            metadata = metadata,
            prefs = prefs,
            authService = FakeOneDriveAuthService(),
            server = server,
            strings = strings
        )
        fileManager.cacheLimitProvider = { CACHE_LIMIT_BYTES }
    }

    @After
    fun tearDown() {
        server.shutdown()
    }

    private fun okMetadata(key: String): MockResponse = MockResponse()
        .setResponseCode(200)
        .setBody(
            """{"id":"item-$key","name":"Paper.pdf","size":$PREFETCH_TEST_PDF_BYTES,"eTag":"\"etag-$key\"","@microsoft.graph.downloadUrl":"${server.url("/download/$key")}"}"""
        )

    private fun okBody(): MockResponse =
        MockResponse().setResponseCode(200).setBody(Buffer().write(ByteArray(PREFETCH_TEST_PDF_BYTES)))

    private fun throttled(code: Int, retryAfterSeconds: Int?): MockResponse {
        val response = MockResponse().setResponseCode(code)
        if (retryAfterSeconds != null) {
            response.addHeader("Retry-After", retryAfterSeconds.toString())
        }
        return response.setBody("""{"error":{"code":"tooManyRequests"}}""")
    }

    private fun scriptGraph(
        metadataScript: (key: String, attempt: Int) -> MockResponse,
        bodyScript: (key: String, attempt: Int) -> MockResponse = { _, _ -> okBody() }
    ) {
        server.dispatcher = ScriptedGraph(server, metadataScript, bodyScript)
    }

    private fun row(key: String) =
        pdfAttachment(key).copy(cachedSizeBytes = PREFETCH_TEST_PDF_BYTES.toLong())

    private fun cacheFile(key: String): File = File(File(cacheDir, key), "Paper.pdf")

    private fun filesUnderCache(): List<File> =
        cacheDir.walkTopDown().filter { it.isFile }.toList()

    @Test
    fun threeConcurrentPrefetchesShareFirst429CooldownAndSendNothingUntilExpiry() = runTest {
        val keyA = "RUSH0101"
        val keyB = "RUSH0102"
        val keyC = "RUSH0103"
        fileManager.ioDispatcher = StandardTestDispatcher(testScheduler)
        fileManager.throttleClock = { testScheduler.currentTime }
        val keys = listOf(keyA, keyB, keyC)
        keys.forEach { metadata.putAttachment(row(it)) }
        scriptGraph(metadataScript = { key, attempt ->
            if (key == keyA && attempt == 1) throttled(429, 10) else okMetadata(key)
        })
        val budget = PrefetchDownloadBudget(100_000L)

        val a = async { fileManager.ensureCachedForPrefetch(row(keyA), emptySet(), budget) }
        runCurrent()
        assertEquals(1, server.requestCount)
        assertEquals(DownloadWaitReason.THROTTLED, fileManager.downloadWaitNotices.value[keyA]?.reason)

        val b = async { fileManager.ensureCachedForPrefetch(row(keyB), emptySet(), budget) }
        val c = async { fileManager.ensureCachedForPrefetch(row(keyC), emptySet(), budget) }
        runCurrent()
        assertEquals(1, server.requestCount)
        for (key in listOf(keyB, keyC)) {
            val notice = fileManager.downloadWaitNotices.value[key]
            assertEquals(DownloadWaitReason.THROTTLED, notice?.reason)
            assertEquals(10_000L, notice?.totalMillis)
        }

        advanceTimeBy(9_999L)
        runCurrent()
        assertEquals(1, server.requestCount)

        advanceTimeBy(1L)
        runCurrent()
        advanceUntilIdle()

        val aResult = a.await()
        val bResult = b.await()
        val cResult = c.await()
        assertTrue("A must succeed at the shared deadline: ${aResult.exceptionOrNull()}", aResult.isSuccess)
        assertTrue("B must succeed at the shared deadline: ${bResult.exceptionOrNull()}", bResult.isSuccess)
        assertTrue("C must succeed at the shared deadline: ${cResult.exceptionOrNull()}", cResult.isSuccess)
        keys.forEach { key -> assertTrue("$key must have a cached file", cacheFile(key).isFile) }
        assertTrue("all wait notices must be cleared", fileManager.downloadWaitNotices.value.isEmpty())
        assertEquals(7, server.requestCount)
    }

    @Test
    fun downloadStage429OpensSharedCooldownForEntriesStartedLater() = runTest {
        val keyA = "RUSH0201"
        val keyB = "RUSH0202"
        fileManager.ioDispatcher = StandardTestDispatcher(testScheduler)
        fileManager.throttleClock = { testScheduler.currentTime }
        listOf(keyA, keyB).forEach { metadata.putAttachment(row(it)) }
        scriptGraph(
            metadataScript = { key, _ -> okMetadata(key) },
            bodyScript = { key, attempt ->
                if (key == keyA && attempt == 1) throttled(429, 10) else okBody()
            }
        )
        val budget = PrefetchDownloadBudget(100_000L)

        val a = async { fileManager.ensureCachedForPrefetch(row(keyA), emptySet(), budget) }
        runCurrent()
        assertEquals(2, server.requestCount)

        val b = async { fileManager.ensureCachedForPrefetch(row(keyB), emptySet(), budget) }
        runCurrent()
        assertEquals(2, server.requestCount)

        advanceTimeBy(9_999L)
        runCurrent()
        assertEquals(2, server.requestCount)

        advanceTimeBy(1L)
        runCurrent()
        advanceUntilIdle()

        val aResult = a.await()
        val bResult = b.await()
        assertTrue("A must succeed after the shared deadline: ${aResult.exceptionOrNull()}", aResult.isSuccess)
        assertTrue("B must succeed after the shared deadline: ${bResult.exceptionOrNull()}", bResult.isSuccess)
        assertTrue("A must have a cached file", cacheFile(keyA).isFile)
        assertTrue("B must have a cached file", cacheFile(keyB).isFile)
        assertEquals(5, server.requestCount)
    }

    @Test
    fun retryAfter300LongCooldownExpiresExactlyAtDeadlineWithoutFastFailExtension() = runTest {
        val keyA = "RUSH0301"
        val keyB = "RUSH0302"
        val keyC = "RUSH0303"
        val keyD = "RUSH0304"
        val keyE = "RUSH0305"
        fileManager.ioDispatcher = StandardTestDispatcher(testScheduler)
        fileManager.throttleClock = { testScheduler.currentTime }
        listOf(keyA, keyB, keyC, keyD, keyE).forEach { metadata.putAttachment(row(it)) }
        scriptGraph(metadataScript = { key, attempt ->
            if (key == keyA && attempt == 1) throttled(429, 300) else okMetadata(key)
        })
        val budget = PrefetchDownloadBudget(100_000L)
        val resolveThrottled = strings[R.string.data_onedrive_file_resolve_throttled]

        val aResult = fileManager.ensureCachedForPrefetch(row(keyA), emptySet(), budget)
        assertTrue("the over-cap entry must fail", aResult.isFailure)
        assertEquals(resolveThrottled, (fileManager.downloadStates.value[keyA] as? DownloadState.Failed)?.message)
        assertEquals(1, server.requestCount)
        assertEquals(0L, testScheduler.currentTime)

        val b = async { fileManager.ensureCachedForPrefetch(row(keyB), emptySet(), budget) }
        runCurrent()
        assertEquals(0L, testScheduler.currentTime)
        assertTrue("B must fail fast without waiting", fileManager.activeOperationKeys().isEmpty())
        assertEquals(resolveThrottled, (fileManager.downloadStates.value[keyB] as? DownloadState.Failed)?.message)
        assertNull("B must leave no wait notice", fileManager.downloadWaitNotices.value[keyB])
        assertEquals(1, server.requestCount)
        advanceUntilIdle()
        assertEquals(0L, testScheduler.currentTime)
        val bResult = b.await()
        assertTrue("B must fail inside the 300 s window", bResult.isFailure)
        assertEquals(resolveThrottled, bResult.exceptionOrNull()?.message)
        assertEquals(resolveThrottled, (fileManager.downloadStates.value[keyB] as? DownloadState.Failed)?.message)
        assertEquals(1, server.requestCount)
        assertEquals(0L, testScheduler.currentTime)

        advanceTimeBy(100_000L)
        runCurrent()
        assertEquals(100_000L, testScheduler.currentTime)
        val c = async { fileManager.ensureCachedForPrefetch(row(keyC), emptySet(), budget) }
        runCurrent()
        assertEquals(100_000L, testScheduler.currentTime)
        assertTrue("C must fail fast at 100 s", fileManager.activeOperationKeys().isEmpty())
        assertEquals(resolveThrottled, (fileManager.downloadStates.value[keyC] as? DownloadState.Failed)?.message)
        assertNull("C must leave no wait notice", fileManager.downloadWaitNotices.value[keyC])
        assertEquals(1, server.requestCount)
        val cResult = c.await()
        assertTrue("C must fail inside the 300 s window", cResult.isFailure)
        assertEquals(resolveThrottled, cResult.exceptionOrNull()?.message)
        assertEquals(1, server.requestCount)
        assertEquals(100_000L, testScheduler.currentTime)

        advanceTimeBy(199_999L)
        runCurrent()
        assertEquals(299_999L, testScheduler.currentTime)
        val d = async { fileManager.ensureCachedForPrefetch(row(keyD), emptySet(), budget) }
        runCurrent()
        assertEquals(299_999L, testScheduler.currentTime)
        assertTrue("D must fail fast one millisecond before the deadline", fileManager.activeOperationKeys().isEmpty())
        assertEquals(resolveThrottled, (fileManager.downloadStates.value[keyD] as? DownloadState.Failed)?.message)
        assertNull("D must leave no wait notice", fileManager.downloadWaitNotices.value[keyD])
        assertEquals(1, server.requestCount)
        val dResult = d.await()
        assertTrue("D must fail inside the 300 s window", dResult.isFailure)
        assertEquals(resolveThrottled, dResult.exceptionOrNull()?.message)
        assertEquals(1, server.requestCount)
        assertEquals(299_999L, testScheduler.currentTime)

        advanceTimeBy(1L)
        runCurrent()
        assertEquals(300_000L, testScheduler.currentTime)
        val e = async { fileManager.ensureCachedForPrefetch(row(keyE), emptySet(), budget) }
        runCurrent()
        advanceUntilIdle()
        val eResult = e.await()
        assertTrue("E must succeed exactly at the shared deadline: ${eResult.exceptionOrNull()}", eResult.isSuccess)
        assertTrue("E must have a cached file", cacheFile(keyE).isFile)
        assertEquals(3, server.requestCount)
    }

    @Test
    fun downloadStage503WithRetryAfter300FailsFastForLaterEntries() = runTest {
        val keyA = "RUSH0351"
        val keyB = "RUSH0352"
        val keyC = "RUSH0353"
        val keyD = "RUSH0354"
        fileManager.ioDispatcher = StandardTestDispatcher(testScheduler)
        fileManager.throttleClock = { testScheduler.currentTime }
        listOf(keyA, keyB, keyC, keyD).forEach { metadata.putAttachment(row(it)) }
        scriptGraph(
            metadataScript = { key, _ -> okMetadata(key) },
            bodyScript = { key, attempt ->
                if (key == keyA && attempt == 1) throttled(503, 300) else okBody()
            }
        )
        val budget = PrefetchDownloadBudget(100_000L)
        val resolveThrottled = strings[R.string.data_onedrive_file_resolve_throttled]
        val downloadThrottled = strings[R.string.data_onedrive_file_download_throttled]

        val aResult = fileManager.ensureCachedForPrefetch(row(keyA), emptySet(), budget)
        assertTrue("the throttled download must fail", aResult.isFailure)
        assertEquals(downloadThrottled, (fileManager.downloadStates.value[keyA] as? DownloadState.Failed)?.message)
        assertEquals(2, server.requestCount)
        assertEquals(0L, testScheduler.currentTime)

        val b = async { fileManager.ensureCachedForPrefetch(row(keyB), emptySet(), budget) }
        runCurrent()
        assertEquals(0L, testScheduler.currentTime)
        assertTrue("B must fail fast without waiting", fileManager.activeOperationKeys().isEmpty())
        assertEquals(resolveThrottled, (fileManager.downloadStates.value[keyB] as? DownloadState.Failed)?.message)
        assertNull("B must leave no wait notice", fileManager.downloadWaitNotices.value[keyB])
        assertEquals(2, server.requestCount)
        advanceUntilIdle()
        assertEquals(0L, testScheduler.currentTime)
        val bResult = b.await()
        assertTrue(bResult.isFailure)
        assertEquals(resolveThrottled, bResult.exceptionOrNull()?.message)
        assertEquals(resolveThrottled, (fileManager.downloadStates.value[keyB] as? DownloadState.Failed)?.message)
        assertEquals(2, server.requestCount)

        advanceTimeBy(299_999L)
        runCurrent()
        assertEquals(299_999L, testScheduler.currentTime)
        val c = async { fileManager.ensureCachedForPrefetch(row(keyC), emptySet(), budget) }
        runCurrent()
        assertEquals(299_999L, testScheduler.currentTime)
        assertTrue("C must fail fast one millisecond before the deadline", fileManager.activeOperationKeys().isEmpty())
        assertEquals(resolveThrottled, (fileManager.downloadStates.value[keyC] as? DownloadState.Failed)?.message)
        assertNull("C must leave no wait notice", fileManager.downloadWaitNotices.value[keyC])
        assertEquals(2, server.requestCount)
        val cResult = c.await()
        assertTrue(cResult.isFailure)
        assertEquals(resolveThrottled, cResult.exceptionOrNull()?.message)
        assertEquals(2, server.requestCount)
        assertEquals(299_999L, testScheduler.currentTime)

        advanceTimeBy(1L)
        runCurrent()
        assertEquals(300_000L, testScheduler.currentTime)
        val d = async { fileManager.ensureCachedForPrefetch(row(keyD), emptySet(), budget) }
        runCurrent()
        advanceUntilIdle()
        val dResult = d.await()
        assertTrue("D must succeed exactly at the shared deadline: ${dResult.exceptionOrNull()}", dResult.isSuccess)
        assertEquals(4, server.requestCount)
    }

    @Test
    fun cancelAllDownloadsInterruptsSharedCooldownWaitWithinOneSliceAndLeavesNoState() = runTest {
        val keyA = "RUSH0401"
        val keyB = "RUSH0402"
        fileManager.ioDispatcher = StandardTestDispatcher(testScheduler)
        fileManager.throttleClock = { testScheduler.currentTime }
        listOf(keyA, keyB).forEach { metadata.putAttachment(row(it)) }
        scriptGraph(metadataScript = { key, attempt ->
            if (key == keyA && attempt == 1) throttled(429, 60) else okMetadata(key)
        })
        val budget = PrefetchDownloadBudget(100_000L)

        val a = async { fileManager.ensureCachedForPrefetch(row(keyA), emptySet(), budget) }
        try {
            runCurrent()
            assertEquals(1, server.requestCount)
            assertEquals(DownloadWaitReason.THROTTLED, fileManager.downloadWaitNotices.value[keyA]?.reason)
            val b = async { fileManager.ensureCachedForPrefetch(row(keyB), emptySet(), budget) }
            try {
                runCurrent()
                assertEquals(1, server.requestCount)

                fileManager.cancelAllDownloads()
                advanceTimeBy(500L)
                runCurrent()

                assertEquals(500L, testScheduler.currentTime)
                assertNull("A must leave no download state", fileManager.downloadStates.value[keyA])
                assertNull("B must leave no download state", fileManager.downloadStates.value[keyB])
                assertTrue(
                    "A and B must unwind within one 500 ms slice",
                    fileManager.activeOperationKeys().isEmpty()
                )
                assertTrue("all wait notices must be cleared", fileManager.downloadWaitNotices.value.isEmpty())
                assertEquals(1, server.requestCount)
                val aResult = a.await()
                val bResult = b.await()
                assertTrue("A must fail after cancelAllDownloads", aResult.isFailure)
                assertTrue("B must fail after cancelAllDownloads", bResult.isFailure)
                assertTrue(
                    "expected DownloadCancelledException for A, got ${aResult.exceptionOrNull()}",
                    aResult.exceptionOrNull() is DownloadCancelledException
                )
                assertTrue(
                    "expected DownloadCancelledException for B, got ${bResult.exceptionOrNull()}",
                    bResult.exceptionOrNull() is DownloadCancelledException
                )
                assertEquals(500L, testScheduler.currentTime)
                assertTrue(
                    "cancellation must not wait out the 60 s cooldown (virtual now=${testScheduler.currentTime}ms)",
                    testScheduler.currentTime < 60_000L
                )
                assertEquals(1, server.requestCount)
                assertNull("A must leave no download state", fileManager.downloadStates.value[keyA])
                assertNull("B must leave no download state", fileManager.downloadStates.value[keyB])
                assertTrue("all wait notices must be cleared", fileManager.downloadWaitNotices.value.isEmpty())
                assertTrue("no operation may linger", fileManager.activeOperationKeys().isEmpty())
                assertTrue("no cache file may be written", filesUnderCache().isEmpty())
                assertTrue(
                    "cancelAllDownloadsAndAwait must report idle",
                    fileManager.cancelAllDownloadsAndAwait(1_000L)
                )
            } finally {
                b.cancel()
            }
        } finally {
            a.cancel()
        }
    }

    @Test
    fun cancelDownloadOnlyCancelsItsOwnWaiterWhileSharedCooldownStillBlocksOthers() = runTest {
        val keyA = "RUSH0451"
        val keyB = "RUSH0452"
        fileManager.ioDispatcher = StandardTestDispatcher(testScheduler)
        fileManager.throttleClock = { testScheduler.currentTime }
        listOf(keyA, keyB).forEach { metadata.putAttachment(row(it)) }
        scriptGraph(metadataScript = { key, attempt ->
            if (key == keyA && attempt == 1) throttled(429, 10) else okMetadata(key)
        })
        val budget = PrefetchDownloadBudget(100_000L)

        val a = async { fileManager.ensureCachedForPrefetch(row(keyA), emptySet(), budget) }
        try {
            runCurrent()
            assertEquals(1, server.requestCount)
            assertEquals(DownloadWaitReason.THROTTLED, fileManager.downloadWaitNotices.value[keyA]?.reason)
            val b = async { fileManager.ensureCachedForPrefetch(row(keyB), emptySet(), budget) }
            try {
                runCurrent()
                assertEquals(1, server.requestCount)
                assertEquals(DownloadWaitReason.THROTTLED, fileManager.downloadWaitNotices.value[keyB]?.reason)

                fileManager.cancelDownload(keyA)
                advanceTimeBy(500L)
                runCurrent()

                assertEquals(500L, testScheduler.currentTime)
                assertNull("A must leave no download state", fileManager.downloadStates.value[keyA])
                assertNull("A's wait notice must be cleared", fileManager.downloadWaitNotices.value[keyA])
                assertEquals(
                    "A must unwind within one 500 ms slice",
                    listOf(keyB),
                    fileManager.activeOperationKeys()
                )
                assertEquals(1, server.requestCount)
                assertFalse("B must keep waiting for the shared deadline", b.isCompleted)
                assertEquals(DownloadWaitReason.THROTTLED, fileManager.downloadWaitNotices.value[keyB]?.reason)

                advanceTimeBy(9_000L)
                runCurrent()
                assertEquals(9_500L, testScheduler.currentTime)
                assertEquals(1, server.requestCount)

                advanceTimeBy(500L)
                runCurrent()
                advanceUntilIdle()

                val bResult = b.await()
                assertTrue("B must succeed after the shared deadline: ${bResult.exceptionOrNull()}", bResult.isSuccess)
                assertTrue("B must have a cached file", cacheFile(keyB).isFile)
                assertTrue("all wait notices must be cleared", fileManager.downloadWaitNotices.value.isEmpty())
                assertEquals(3, server.requestCount)
                val aResult = a.await()
                assertTrue("A must fail after cancelDownload", aResult.isFailure)
                assertTrue(
                    "expected DownloadCancelledException for A, got ${aResult.exceptionOrNull()}",
                    aResult.exceptionOrNull() is DownloadCancelledException
                )
            } finally {
                b.cancel()
            }
        } finally {
            a.cancel()
        }
    }

    @Test
    fun laterLongerThrottleFromRetryingEntryExtendsSharedDeadlineForWaiters() = runTest {
        val keyA = "RUSH0501"
        val keyB = "RUSH0502"
        fileManager.ioDispatcher = StandardTestDispatcher(testScheduler)
        fileManager.throttleClock = { testScheduler.currentTime }
        listOf(keyA, keyB).forEach { metadata.putAttachment(row(it)) }
        scriptGraph(metadataScript = { key, attempt ->
            when {
                key == keyA && attempt == 1 -> throttled(429, 10)
                key == keyA && attempt == 2 -> throttled(429, 30)
                else -> okMetadata(key)
            }
        })
        val budget = PrefetchDownloadBudget(100_000L)
        val resolveThrottled = strings[R.string.data_onedrive_file_resolve_throttled]

        val a = async { fileManager.ensureCachedForPrefetch(row(keyA), emptySet(), budget) }
        try {
            runCurrent()
            assertEquals(1, server.requestCount)
            assertEquals(DownloadWaitReason.THROTTLED, fileManager.downloadWaitNotices.value[keyA]?.reason)

            advanceTimeBy(10_000L)
            runCurrent()
            assertEquals(10_000L, testScheduler.currentTime)
            assertEquals(10_000L, testScheduler.currentTime)
            assertTrue("A must stop retrying after its second 429", fileManager.activeOperationKeys().isEmpty())
            assertEquals(resolveThrottled, (fileManager.downloadStates.value[keyA] as? DownloadState.Failed)?.message)
            assertNull("A must leave no wait notice", fileManager.downloadWaitNotices.value[keyA])
            assertEquals(2, server.requestCount)
            val aResult = a.await()
            assertTrue("A must fail on the second throttle", aResult.isFailure)
            assertTrue(
                "expected SafeDownloadException for A, got ${aResult.exceptionOrNull()}",
                aResult.exceptionOrNull() is SafeDownloadException
            )
            assertEquals(resolveThrottled, aResult.exceptionOrNull()?.message)
            assertEquals(resolveThrottled, (fileManager.downloadStates.value[keyA] as? DownloadState.Failed)?.message)
            assertEquals(2, server.requestCount)

            val b = async { fileManager.ensureCachedForPrefetch(row(keyB), emptySet(), budget) }
            try {
                runCurrent()
                assertEquals(2, server.requestCount)
                val noticeB = fileManager.downloadWaitNotices.value[keyB]
                assertEquals(DownloadWaitReason.THROTTLED, noticeB?.reason)
                assertEquals(30_000L, noticeB?.totalMillis)

                advanceTimeBy(29_999L)
                runCurrent()
                assertEquals(39_999L, testScheduler.currentTime)
                assertEquals(2, server.requestCount)

                advanceTimeBy(1L)
                runCurrent()
                advanceUntilIdle()
                val bResult = b.await()
                assertTrue("B must succeed after the extended deadline: ${bResult.exceptionOrNull()}", bResult.isSuccess)
                assertTrue("B must have a cached file", cacheFile(keyB).isFile)
                assertTrue("all wait notices must be cleared", fileManager.downloadWaitNotices.value.isEmpty())
                assertEquals(4, server.requestCount)
            } finally {
                b.cancel()
            }
        } finally {
            a.cancel()
        }
    }

    @Test
    fun missingRetryAfterFallsBackToFiveSecondsSharedCooldown() = runTest {
        val keyA = "RUSH0601"
        val keyB = "RUSH0602"
        fileManager.ioDispatcher = StandardTestDispatcher(testScheduler)
        fileManager.throttleClock = { testScheduler.currentTime }
        listOf(keyA, keyB).forEach { metadata.putAttachment(row(it)) }
        scriptGraph(metadataScript = { key, attempt ->
            if (key == keyA && attempt == 1) throttled(429, null) else okMetadata(key)
        })
        val budget = PrefetchDownloadBudget(100_000L)

        val a = async { fileManager.ensureCachedForPrefetch(row(keyA), emptySet(), budget) }
        try {
            runCurrent()
            assertEquals(1, server.requestCount)
            val noticeA = fileManager.downloadWaitNotices.value[keyA]
            assertEquals(DownloadWaitReason.THROTTLED, noticeA?.reason)
            assertEquals(5_000L, noticeA?.totalMillis)

            val b = async { fileManager.ensureCachedForPrefetch(row(keyB), emptySet(), budget) }
            try {
                runCurrent()
                assertEquals(1, server.requestCount)
                val noticeB = fileManager.downloadWaitNotices.value[keyB]
                assertEquals(DownloadWaitReason.THROTTLED, noticeB?.reason)
                assertEquals(5_000L, noticeB?.totalMillis)

                advanceTimeBy(4_999L)
                runCurrent()
                assertEquals(4_999L, testScheduler.currentTime)
                assertEquals(1, server.requestCount)

                advanceTimeBy(1L)
                runCurrent()
                advanceUntilIdle()
                val aResult = a.await()
                val bResult = b.await()
                assertTrue("A must succeed after the 5 s fallback: ${aResult.exceptionOrNull()}", aResult.isSuccess)
                assertTrue("B must succeed after the 5 s fallback: ${bResult.exceptionOrNull()}", bResult.isSuccess)
                assertTrue("A must have a cached file", cacheFile(keyA).isFile)
                assertTrue("B must have a cached file", cacheFile(keyB).isFile)
                assertTrue("all wait notices must be cleared", fileManager.downloadWaitNotices.value.isEmpty())
                assertEquals(5, server.requestCount)
            } finally {
                b.cancel()
            }
        } finally {
            a.cancel()
        }
    }

    @Test
    fun transientDownloadReplayWaitsForActiveSharedCooldown() = runTest {
        val keyA = "RUSH0701"
        val keyB = "RUSH0702"
        fileManager.ioDispatcher = StandardTestDispatcher(testScheduler)
        fileManager.throttleClock = { testScheduler.currentTime }
        listOf(keyA, keyB).forEach { metadata.putAttachment(row(it)) }
        scriptGraph(
            metadataScript = { key, attempt ->
                if (key == keyA && attempt == 1) throttled(429, 5) else okMetadata(key)
            },
            bodyScript = { key, attempt ->
                if (key == keyB && attempt == 1) {
                    MockResponse()
                        .setResponseCode(200)
                        .setBody(Buffer().write(ByteArray(PREFETCH_TEST_PDF_BYTES)))
                        .setSocketPolicy(SocketPolicy.DISCONNECT_DURING_RESPONSE_BODY)
                } else {
                    okBody()
                }
            }
        )
        val budget = PrefetchDownloadBudget(100_000L)

        val b = async { fileManager.ensureCachedForPrefetch(row(keyB), emptySet(), budget) }
        try {
            runCurrent()
            assertEquals(2, server.requestCount)
            assertEquals(DownloadWaitReason.TRANSIENT, fileManager.downloadWaitNotices.value[keyB]?.reason)
            assertEquals(0L, testScheduler.currentTime)

            val a = async { fileManager.ensureCachedForPrefetch(row(keyA), emptySet(), budget) }
            try {
                runCurrent()
                assertEquals(3, server.requestCount)
                assertEquals(0L, testScheduler.currentTime)

                advanceTimeBy(1_000L)
                runCurrent()
                assertEquals(1_000L, testScheduler.currentTime)
                assertEquals(3, server.requestCount)
                val noticeB = fileManager.downloadWaitNotices.value[keyB]
                assertEquals(DownloadWaitReason.THROTTLED, noticeB?.reason)
                assertEquals(4_000L, noticeB?.totalMillis)

                advanceTimeBy(3_999L)
                runCurrent()
                assertEquals(4_999L, testScheduler.currentTime)
                assertEquals(3, server.requestCount)

                advanceTimeBy(1L)
                runCurrent()
                advanceUntilIdle()
                val aResult = a.await()
                val bResult = b.await()
                assertTrue("A must succeed after the shared cooldown: ${aResult.exceptionOrNull()}", aResult.isSuccess)
                assertTrue("B must succeed after the shared cooldown: ${bResult.exceptionOrNull()}", bResult.isSuccess)
                assertTrue("A must have a cached file", cacheFile(keyA).isFile)
                assertTrue("B must have a cached file", cacheFile(keyB).isFile)
                assertTrue("all wait notices must be cleared", fileManager.downloadWaitNotices.value.isEmpty())
                assertEquals(6, server.requestCount)
            } finally {
                a.cancel()
            }
        } finally {
            b.cancel()
        }
    }

    @Test
    fun dynamicCapLowersCeilingAndLongCooldownSurvivesLaterCapRaise() = runTest {
        val keyA = "RUSH0901"
        val keyB = "RUSH0902"
        val keyC = "RUSH0903"
        fileManager.ioDispatcher = StandardTestDispatcher(testScheduler)
        fileManager.throttleClock = { testScheduler.currentTime }
        listOf(keyA, keyB, keyC).forEach { metadata.putAttachment(row(it)) }
        scriptGraph(metadataScript = { key, attempt ->
            if (key == keyA && attempt == 1) throttled(429, 60) else okMetadata(key)
        })
        val budget = PrefetchDownloadBudget(100_000L)
        val resolveThrottled = strings[R.string.data_onedrive_file_resolve_throttled]

        fileManager.maxThrottleWaitSeconds = 30L
        val aResult = fileManager.ensureCachedForPrefetch(row(keyA), emptySet(), budget)
        assertTrue("the 60 s cooldown must fail under a 30 s cap", aResult.isFailure)
        assertEquals(resolveThrottled, aResult.exceptionOrNull()?.message)
        assertEquals(resolveThrottled, (fileManager.downloadStates.value[keyA] as? DownloadState.Failed)?.message)
        assertEquals(1, server.requestCount)
        assertEquals(0L, testScheduler.currentTime)

        fileManager.maxThrottleWaitSeconds = 120L
        val b = async { fileManager.ensureCachedForPrefetch(row(keyB), emptySet(), budget) }
        try {
            runCurrent()
            assertEquals(0L, testScheduler.currentTime)
            assertTrue("B must still fail fast after the cap is raised", fileManager.activeOperationKeys().isEmpty())
            assertEquals(resolveThrottled, (fileManager.downloadStates.value[keyB] as? DownloadState.Failed)?.message)
            assertNull("B must leave no wait notice", fileManager.downloadWaitNotices.value[keyB])
            assertEquals(1, server.requestCount)
            advanceUntilIdle()
            assertEquals(0L, testScheduler.currentTime)
            val bResult = b.await()
            assertTrue("B must fail inside the long cooldown", bResult.isFailure)
            assertTrue(
                "expected SafeDownloadException for B, got ${bResult.exceptionOrNull()}",
                bResult.exceptionOrNull() is SafeDownloadException
            )
            assertEquals(resolveThrottled, bResult.exceptionOrNull()?.message)
            assertEquals(resolveThrottled, (fileManager.downloadStates.value[keyB] as? DownloadState.Failed)?.message)
            assertEquals(0L, testScheduler.currentTime)
            assertEquals(1, server.requestCount)

            advanceTimeBy(59_999L)
            runCurrent()
            assertEquals(59_999L, testScheduler.currentTime)
            assertEquals(1, server.requestCount)

            advanceTimeBy(1L)
            runCurrent()
            assertEquals(60_000L, testScheduler.currentTime)

            val c = async { fileManager.ensureCachedForPrefetch(row(keyC), emptySet(), budget) }
            try {
                runCurrent()
                advanceUntilIdle()
                val cResult = c.await()
                assertTrue("C must succeed at the long deadline: ${cResult.exceptionOrNull()}", cResult.isSuccess)
                assertTrue("C must have a cached file", cacheFile(keyC).isFile)
                assertEquals(3, server.requestCount)
            } finally {
                c.cancel()
            }
        } finally {
            b.cancel()
        }
    }

    @Test
    fun clearCycleKeepsServerCooldownDeadline() = runTest {
        val keyA = "RUSH1001"
        val keyB = "RUSH1002"
        fileManager.ioDispatcher = StandardTestDispatcher(testScheduler)
        fileManager.throttleClock = { testScheduler.currentTime }
        listOf(keyA, keyB).forEach { metadata.putAttachment(row(it)) }
        scriptGraph(metadataScript = { key, attempt ->
            if (key == keyA && attempt == 1) throttled(429, 10) else okMetadata(key)
        })
        val budget = PrefetchDownloadBudget(100_000L)

        val a = async { fileManager.ensureCachedForPrefetch(row(keyA), emptySet(), budget) }
        try {
            runCurrent()
            assertEquals(1, server.requestCount)
            assertEquals(DownloadWaitReason.THROTTLED, fileManager.downloadWaitNotices.value[keyA]?.reason)

            fileManager.beginClear()
            advanceTimeBy(500L)
            runCurrent()
            assertEquals(500L, testScheduler.currentTime)
            assertNull("A must leave no download state", fileManager.downloadStates.value[keyA])
            assertNull("A's wait notice must be cleared", fileManager.downloadWaitNotices.value[keyA])
            assertTrue(
                "A must unwind within one 500 ms slice of beginClear",
                fileManager.activeOperationKeys().isEmpty()
            )
            assertEquals(1, server.requestCount)
            fileManager.endClear()

            val b = async { fileManager.ensureCachedForPrefetch(row(keyB), emptySet(), budget) }
            try {
                runCurrent()
                assertEquals(1, server.requestCount)
                val noticeB = fileManager.downloadWaitNotices.value[keyB]
                assertEquals(DownloadWaitReason.THROTTLED, noticeB?.reason)
                assertEquals(9_500L, noticeB?.totalMillis)

                advanceTimeBy(9_499L)
                runCurrent()
                assertEquals(9_999L, testScheduler.currentTime)
                assertEquals(1, server.requestCount)

                advanceTimeBy(1L)
                runCurrent()
                advanceUntilIdle()
                val bResult = b.await()
                assertTrue("B must succeed at the original deadline: ${bResult.exceptionOrNull()}", bResult.isSuccess)
                assertTrue("B must have a cached file", cacheFile(keyB).isFile)
                assertTrue("all wait notices must be cleared", fileManager.downloadWaitNotices.value.isEmpty())
                assertEquals(3, server.requestCount)
                val aResult = a.await()
                assertTrue("A must fail after beginClear", aResult.isFailure)
                assertTrue(
                    "expected DownloadCancelledException for A, got ${aResult.exceptionOrNull()}",
                    aResult.exceptionOrNull() is DownloadCancelledException
                )
            } finally {
                b.cancel()
            }
        } finally {
            a.cancel()
        }
    }

    @Test
    fun fastFailExceptionIsTerminalAndMapsToExistingDownloadThrottledString() {
        val ex: Throwable = GraphThrottleCooldownException(259_000L)
        assertTrue("the cooldown fast-fail must stay an IOException", ex is IOException)
        assertNull(
            "transientDownloadRetryDelayMs must treat a fast-fail as terminal",
            OneDriveFileManager.transientDownloadRetryDelayMs(ex)
        )
        assertFalse("isThrottleFailure must not classify a fast-fail as a throttle response", isThrottleFailure(ex))
        val message = safeDownloadFailureMessage(ex, strings)
        assertEquals(strings[R.string.data_onedrive_file_download_throttled], message)
        assertFalse("the message must not mention http: $message", message.contains("http", ignoreCase = true))
        assertFalse("the message must not leak a URL: $message", message.contains("://"))
    }

    private companion object {
        const val CACHE_LIMIT_BYTES = 10_000L
    }
}
