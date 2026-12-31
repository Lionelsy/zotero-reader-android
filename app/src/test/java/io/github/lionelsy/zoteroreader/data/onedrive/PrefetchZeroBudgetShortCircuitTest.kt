package io.github.lionelsy.zoteroreader.data.onedrive

import io.github.lionelsy.zoteroreader.ResourceFileAppStrings
import io.github.lionelsy.zoteroreader.data.prefs.AppPreferences
import io.github.lionelsy.zoteroreader.sync.transfer.PdfTransferCoordinator
import io.github.lionelsy.zoteroreader.sync.transfer.TransferItemState
import io.github.lionelsy.zoteroreader.domain.translation.TranslationEvidence
import io.github.lionelsy.zoteroreader.domain.translation.TranslationFormat
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.async
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.runCurrent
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
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.util.concurrent.atomic.AtomicInteger

/**
 * Prefetch budget exhaustion short circuit: once the shared batch budget has no bytes left, no
 * remaining unknown-size remote candidate may send a Graph metadata request. Cache hits and the
 * positive-balance size checks must keep their existing ordering.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class PrefetchZeroBudgetShortCircuitTest {

    private val strings = ResourceFileAppStrings()

    @get:Rule
    val tempFolder = TemporaryFolder()

    private lateinit var server: MockWebServer
    private lateinit var dispatcher: GraphScript
    private lateinit var cacheDir: File
    private lateinit var prefs: AppPreferences
    private lateinit var metadata: FakeAttachmentCacheMetadataStore
    private lateinit var fileManager: OneDriveFileManager

    /** Answers every metadata lookup with a 100-byte PDF and every body download with 100 bytes. */
    private class GraphScript(private val server: MockWebServer) : Dispatcher() {
        val bodyRequests = AtomicInteger(0)

        override fun dispatch(request: RecordedRequest): MockResponse {
            val path = request.path.orEmpty()
            if (path.startsWith("/download/")) {
                bodyRequests.incrementAndGet()
                return MockResponse()
                    .setResponseCode(200)
                    .setBody(Buffer().write(ByteArray(PREFETCH_TEST_PDF_BYTES)))
            }
            val parts = path.substringBefore('?').split('/').filter { it.isNotEmpty() }
            val key = if (parts.size >= 2) parts[parts.size - 2] else ""
            return MockResponse().setResponseCode(200).setBody(
                """{"id":"item-$key","name":"Paper.pdf","size":$PREFETCH_TEST_PDF_BYTES,"eTag":"\"etag-$key\"","@microsoft.graph.downloadUrl":"${server.url("/download/$key")}"}"""
            )
        }
    }

    @Before
    fun setUp() {
        server = MockWebServer().apply { start() }
        dispatcher = GraphScript(server)
        server.dispatcher = dispatcher
        cacheDir = tempFolder.newFolder("pdf_cache")
        prefs = AppPreferences.createForTesting(strings = strings).apply {
            oneDriveBasePath = "Zotero/storage"
        }
        metadata = FakeAttachmentCacheMetadataStore()
        fileManager = newGraphFileManager(cacheDir, metadata, prefs, FakeOneDriveAuthService(), server, strings)
        fileManager.cacheLimitProvider = { CACHE_LIMIT_BYTES }
    }

    @After
    fun tearDown() {
        server.shutdown()
    }

    private fun newCacheManager(coordinator: PdfTransferCoordinator? = null): PdfCacheManager =
        PdfCacheManager(
            cacheRootDir = cacheDir,
            metadataStore = metadata,
            prefs = prefs,
            fileService = fileManager,
            strings = strings,
            transferCoordinator = coordinator
        ).apply {
            cacheLimitProvider = { CACHE_LIMIT_BYTES }
        }

    private fun partFiles(): List<File> =
        cacheDir.walkTopDown().filter { it.isFile && it.name.endsWith(".part") }.toList()

    private fun filesUnderCache(): Set<String> =
        cacheDir.walkTopDown().filter { it.isFile }.map { it.relativeTo(cacheDir).path }.toSet()

    private fun translationTarget(index: Int): TranslationAttachmentTarget {
        val attachment = pdfAttachment("TRAN000$index")
        metadata.putAttachment(attachment)
        return TranslationAttachmentTarget(
            itemKey = "ITEM000$index",
            itemTitle = "Paper",
            attachment = attachment,
            evidence = TranslationEvidence.FILENAME_MARKER,
            format = TranslationFormat.MONO
        )
    }

    @Test
    fun zeroBalanceSkipsUnknownSizeRemoteCandidateWithoutMetadataRequest() = runBlocking {
        val key = "ZERO0001"
        val row = pdfAttachment(key)
        metadata.putAttachment(row)
        val budget = PrefetchDownloadBudget(0L)

        val result = fileManager.ensureCachedForPrefetch(row, emptySet(), budget)

        assertTrue("zero-balance unknown-size prefetch must fail", result.isFailure)
        assertTrue(
            "expected PrefetchBudgetExceededException, got ${result.exceptionOrNull()}",
            result.exceptionOrNull() is PrefetchBudgetExceededException
        )
        assertEquals("no metadata request may be sent at zero balance", 0, server.requestCount)
        assertNull("no state may linger for the key", fileManager.downloadStates.value[key])
        assertFalse("no key directory may be created", File(cacheDir, key).exists())
        assertTrue("no .part may remain", partFiles().isEmpty())
        assertTrue("no cache file may be created", filesUnderCache().isEmpty())
        assertNull("pointer must stay empty", metadata.getAttachmentByKey(key)?.localCachePath)
        assertEquals("zero balance must stay zero", 0L, budget.remainingBytes)
    }

    @Test
    fun exhaustedBudgetAfterFirstDownloadSendsNoMetadataForRemainingUnknownSizeTargets() = runBlocking {
        val keys = (1..3).map { index -> "ZERO000$index" }
        val rows = keys.map { key -> pdfAttachment(key) }
        metadata.collectionPdfMap["COL1"] = rows
        rows.forEach(metadata::putAttachment)
        val cacheManager = newCacheManager()

        val result = cacheManager.prefetchCollectionWithReport(
            collectionKey = "COL1",
            includeSubcollections = false,
            protectedAttachmentKey = null,
            localOnly = false,
            maxNewCacheBytes = 100L,
            onProgress = { _, _ -> }
        )

        val report = result.getOrElse { throw AssertionError("a budget-skipped batch must not fail: $it") }
        assertEquals(3, report.total)
        assertEquals(1, report.retainedCache)
        assertEquals(2, report.skippedOverLimit)
        assertEquals(0, report.failed)
        assertEquals(1, report.available)
        assertEquals("only the first target's metadata and body may be requested", 2, server.requestCount)
        keys.drop(1).forEach { key ->
            assertFalse("$key must not get a cache directory", File(cacheDir, key).exists())
        }
        assertTrue("no .part may remain", partFiles().isEmpty())
        keys.drop(1).forEach { key ->
            assertNull("$key must not get a cache pointer", metadata.getAttachmentByKey(key)?.localCachePath)
        }
    }

    @Test
    fun zeroBudgetStillServesCacheHitWithoutAnyGraphRequest() = runBlocking {
        val key = "HIT00001"
        val row = pdfAttachment(key)
        metadata.putAttachment(row)

        val first = fileManager.ensureCachedAttachment(row)

        assertTrue("the initial download must succeed: ${first.exceptionOrNull()}", first.isSuccess)
        val cachedFile = first.getOrThrow()
        assertTrue("the cached copy must exist on disk", cachedFile.isFile)
        assertEquals("metadata plus body", 2, server.requestCount)
        val filesAfterFirst = filesUnderCache()
        assertTrue(
            "the cached copy must be one of the cached files",
            cachedFile.relativeTo(cacheDir).path in filesAfterFirst
        )
        val pointer = metadata.getAttachmentByKey(key)?.localCachePath
        assertNotNull("the cache pointer must be written", pointer)
        assertEquals(cachedFile.absolutePath, pointer)
        val budget = PrefetchDownloadBudget(0L)

        val second = fileManager.ensureCachedForPrefetch(row, emptySet(), budget)

        assertTrue("a cache hit must still succeed at zero balance: ${second.exceptionOrNull()}", second.isSuccess)
        assertEquals(
            "the cache hit must return the cached file",
            cachedFile.canonicalFile,
            second.getOrThrow().canonicalFile
        )
        assertEquals("no Graph request may be sent for a cache hit", 2, server.requestCount)
        assertEquals("a cache hit must not consume the budget", 0L, budget.remainingBytes)
        assertTrue("no .part may remain", partFiles().isEmpty())
        assertEquals("no new file may be created by the cache hit", filesAfterFirst, filesUnderCache())
    }

    @Test
    fun positiveRemainingButSmallerThanKnownSizeSkipsBeforeMetadata() = runBlocking {
        val key = "KNOWN001"
        val row = pdfAttachment(key).copy(cachedSizeBytes = 100L)
        metadata.putAttachment(row)
        val budget = PrefetchDownloadBudget(50L)

        val result = fileManager.ensureCachedForPrefetch(row, emptySet(), budget)

        assertTrue("a known size over the remaining budget must fail", result.isFailure)
        assertTrue(
            "expected PrefetchBudgetExceededException, got ${result.exceptionOrNull()}",
            result.exceptionOrNull() is PrefetchBudgetExceededException
        )
        assertEquals("no metadata request may be sent for a known oversized candidate", 0, server.requestCount)
        assertNull("no state may linger for the key", fileManager.downloadStates.value[key])
        assertFalse("no key directory may be created", File(cacheDir, key).exists())
    }

    @Test
    fun positiveRemainingUnknownSizeFetchesMetadataThenSkipsWhenDeclaredSizeDoesNotFit() = runBlocking {
        val key = "UNKNOWN01"
        val row = pdfAttachment(key)
        metadata.putAttachment(row)
        val budget = PrefetchDownloadBudget(50L)

        val result = fileManager.ensureCachedForPrefetch(row, emptySet(), budget)

        assertTrue("a declared size over the remaining budget must fail", result.isFailure)
        assertTrue(
            "expected PrefetchBudgetExceededException, got ${result.exceptionOrNull()}",
            result.exceptionOrNull() is PrefetchBudgetExceededException
        )
        assertEquals("only the metadata lookup may be sent", 1, server.requestCount)
        assertEquals("no body request may be sent", 0, dispatcher.bodyRequests.get())
        assertEquals("the budget must stay untouched", 50L, budget.remainingBytes)
        assertFalse("no key directory may be created", File(cacheDir, key).exists())
        assertTrue("no .part may remain", partFiles().isEmpty())
        assertNull("pointer must stay empty", metadata.getAttachmentByKey(key)?.localCachePath)
        assertNull("no state may linger for the key", fileManager.downloadStates.value[key])
    }

    @Test
    fun zeroBudgetDirectTranslationBatchSkipsUnknownSizeTargetsWithNoMetadataRequests() = runTest {
        val targets = (1..3).map(::translationTarget)
        fileManager.ioDispatcher = StandardTestDispatcher(testScheduler)
        val cacheManager = newCacheManager(coordinator = null)
        cacheManager.ioDispatcher = StandardTestDispatcher(testScheduler)
        val states = mutableListOf<TranslationItemProgress>()

        val report = cacheManager.prefetchTranslationBatch(
            request = TranslationBatchExecutionRequest(
                targets = targets,
                maxNewCacheBytes = 0L
            ),
            onProgress = { _, _, _ -> },
            onItemState = { states += it }
        ).getOrThrow()

        assertEquals(3, report.plannedFileCount)
        assertEquals(3, report.skippedOverLimit)
        assertEquals(0, report.failed)
        assertEquals(0, report.retainedCache)
        assertEquals(3, states.count { it.state == TranslationItemState.SKIPPED_OVER_LIMIT })
        assertEquals("no metadata request may be sent at zero balance", 0, server.requestCount)
    }

    @Test
    fun exhaustedBudgetCoordinatorBatchSkipsRemainingUnknownSizeTargetsWithoutMetadata() = runTest {
        val targets = (1..3).map(::translationTarget)
        fileManager.ioDispatcher = StandardTestDispatcher(testScheduler)
        val coordinator = PdfTransferCoordinator(
            scope = backgroundScope,
            fileServiceProvider = { fileManager }
        )
        val cacheManager = newCacheManager(coordinator)
        cacheManager.ioDispatcher = StandardTestDispatcher(testScheduler)
        val request = TranslationBatchExecutionRequest(
            targets = targets,
            maxNewCacheBytes = 100L,
            batchId = "batch-zero-budget"
        )

        val deferred = async { cacheManager.prefetchTranslationBatch(request, { _, _, _ -> }, {}) }
        runCurrent()
        val report = deferred.await().getOrThrow()

        assertEquals(1, report.retainedCache)
        assertEquals(2, report.skippedOverLimit)
        assertEquals(0, report.failed)
        assertEquals("only the first target's metadata and body may be requested", 2, server.requestCount)
        val items = coordinator.queue.value.items
        assertEquals(1, items.count { it.state == TransferItemState.SUCCEEDED })
        assertEquals(2, items.count { it.state == TransferItemState.SKIPPED })
        assertTrue(
            "budget-skipped queue items must not be retryable",
            items.filter { it.state == TransferItemState.SKIPPED }.all { !it.retryable }
        )
    }

    private companion object {
        const val CACHE_LIMIT_BYTES = 10_000L
    }
}
