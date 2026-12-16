package io.github.lionelsy.zoteroreader.data.onedrive

import io.github.lionelsy.zoteroreader.ResourceFileAppStrings
import io.github.lionelsy.zoteroreader.data.prefs.AppPreferences
import kotlinx.coroutines.runBlocking
import okhttp3.mockwebserver.MockWebServer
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

/**
 * A collection prefetch must respect the cache budget before downloading: files beyond the
 * budget are skipped and reported as `skippedOverLimit`, never downloaded and then immediately
 * evicted. The preflight estimate exposes the same budget to the UI.
 */
class PrefetchCapacityBudgetTest {

    private val strings = ResourceFileAppStrings()

    @get:Rule
    val tempFolder = TemporaryFolder()

    private lateinit var server: MockWebServer
    private lateinit var cacheDir: File
    private lateinit var prefs: AppPreferences
    private lateinit var metadata: FakeAttachmentCacheMetadataStore
    private lateinit var fileManager: OneDriveFileManager
    private lateinit var cacheManager: PdfCacheManager

    @Before
    fun setUp() {
        server = MockWebServer().apply { start() }
        cacheDir = tempFolder.newFolder("pdf_cache")
        prefs = AppPreferences.createForTesting(strings = strings).apply {
            oneDriveBasePath = "Zotero/storage"
        }
        metadata = FakeAttachmentCacheMetadataStore()
        fileManager = newGraphFileManager(cacheDir, metadata, prefs, FakeOneDriveAuthService(), server, strings)
        cacheManager = PdfCacheManager(
            cacheRootDir = cacheDir,
            metadataStore = metadata,
            prefs = prefs,
            fileService = fileManager,
            strings = strings
        )
    }

    @After
    fun tearDown() {
        server.shutdown()
    }

    @Test
    fun overLimitBatchPrefetchSkipsExcessInsteadOfDownloadingAndEvicting() = runBlocking {
        val attachments = (1..5).map { index ->
            pdfAttachment("NEW00000$index").copy(
                cachedSizeBytes = PREFETCH_TEST_PDF_BYTES.toLong()
            )
        }
        metadata.collectionPdfMap["COL1"] = attachments
        attachments.forEach { metadata.putAttachment(it) }
        repeat(5) { index -> server.enqueuePdfDownload(index) }
        // Each PDF is 100 bytes and the budget/limit is 200 bytes: exactly two fit.
        fileManager.cacheLimitProvider = { 200L }
        cacheManager.cacheLimitProvider = { 200L }

        val result = cacheManager.prefetchCollectionWithReport(
            collectionKey = "COL1",
            includeSubcollections = false,
            protectedAttachmentKey = null,
            maxNewCacheBytes = 200L,
            onProgress = { _, _ -> }
        )

        val report = result.getOrElse { throw AssertionError("prefetch failed: $it") }
        assertEquals(5, report.total)
        assertEquals("only the two PDFs that fit the budget are retained", 2, report.retainedCache)
        assertEquals(0, report.mirrored)
        assertEquals("nothing may be downloaded and then evicted", 0, report.evicted)
        assertEquals(0, report.failed)
        assertEquals("the three PDFs beyond the budget are skipped", 3, report.skippedOverLimit)
        assertEquals(
            "available + evicted + failed + skippedOverLimit must equal total",
            report.total,
            report.available + report.evicted + report.failed + report.skippedOverLimit
        )
        assertEquals(
            "only two PDFs may be requested (metadata + body each)",
            4,
            server.requestCount
        )
        (1..2).forEach { index ->
            assertTrue(
                "NEW00000$index must be cached",
                File(cacheDir, "NEW00000$index/Paper.pdf").exists()
            )
        }
        (3..5).forEach { index ->
            assertFalse(
                "NEW00000$index must not be downloaded",
                File(cacheDir, "NEW00000$index/Paper.pdf").exists()
            )
            assertNull(
                "NEW00000$index must not get a cache pointer",
                metadata.getAttachmentByKey("NEW00000$index")?.localCachePath
            )
        }
    }

    @Test
    fun planPrefetchEstimatesUncachedBytesAndTheRemainingBudget() = runBlocking {
        metadata.seedCachedCopy(cacheDir, "CACHED01", openedAt = 0L, bytes = PREFETCH_TEST_PDF_BYTES)
        val cachedRow = metadata.getAttachmentByKey("CACHED01")
            ?: throw AssertionError("seeded cached row missing")
        val uncached = (1..2).map { index ->
            pdfAttachment("NEWP000$index").copy(cachedSizeBytes = PREFETCH_TEST_PDF_BYTES.toLong())
        }
        metadata.collectionPdfMap["COL1"] = listOf(cachedRow) + uncached
        cacheManager.cacheLimitProvider = { 250L }

        val plan = cacheManager.planPrefetch(
            collectionKey = "COL1",
            includeSubcollections = false
        ).getOrElse { throw AssertionError("preflight failed: $it") }

        assertEquals(3, plan.totalCount)
        assertEquals(1, plan.alreadyCachedCount)
        assertEquals(2, plan.toCacheCount)
        assertEquals(200L, plan.estimatedDownloadBytes)
        assertEquals(100L, plan.currentCacheBytes)
        assertEquals(250L, plan.cacheLimitBytes)
        assertEquals(150L, plan.availableCacheBytes)
        assertTrue(
            "200 new bytes exceed the 150 bytes left under the cache limit",
            plan.exceedsCacheLimit
        )
        assertEquals(150L, plan.downloadBudgetBytes)
    }
}
