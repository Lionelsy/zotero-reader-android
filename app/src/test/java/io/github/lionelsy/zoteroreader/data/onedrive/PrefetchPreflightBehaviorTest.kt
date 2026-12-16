package io.github.lionelsy.zoteroreader.data.onedrive

import io.github.lionelsy.zoteroreader.ResourceFileAppStrings
import io.github.lionelsy.zoteroreader.data.prefs.AppPreferences
import kotlinx.coroutines.runBlocking
import okhttp3.mockwebserver.MockWebServer
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

/**
 * Behaviour around the prefetch preflight outside the SAF staging path: a configured direct local
 * folder serves its files in place (no app-cache write, no budget), so those files must not be
 * counted as pending downloads; and a confirmation that happens after the cache grew must use the
 * space free at execution time rather than a stale preflight snapshot.
 */
class PrefetchPreflightBehaviorTest {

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

    private fun putMirrorPdf(mirrorDir: File, key: String, filename: String) {
        File(File(mirrorDir, key).apply { mkdirs() }, filename).apply {
            writeBytes(ByteArray(PREFETCH_TEST_PDF_BYTES) { 0x25 })
        }
    }

    @Test
    fun directMirrorLocalOnlyPlanDoesNotCountInPlaceFilesOrMissingAsDownloads() = runBlocking {
        val mirrorDir = tempFolder.newFolder("direct_mirror")
        prefs.localStorageMirrorPath = mirrorDir.absolutePath
        putMirrorPdf(mirrorDir, "MIRR0001", "Paper.pdf")
        // Case-only difference: the same unique R2 match the reader path accepts.
        putMirrorPdf(mirrorDir, "MIRR0002", "second.pdf")
        val batch = listOf(
            pdfAttachment("MIRR0001", "Paper.pdf").copy(cachedSizeBytes = PREFETCH_TEST_PDF_BYTES.toLong()),
            pdfAttachment("MIRR0002", "Second.pdf").copy(cachedSizeBytes = PREFETCH_TEST_PDF_BYTES.toLong()),
            // Not in the folder: a folder-only direct prefetch reports it as missing, never as a
            // pending download.
            pdfAttachment("MISS0001", "Missing.pdf").copy(cachedSizeBytes = PREFETCH_TEST_PDF_BYTES.toLong())
        )
        metadata.collectionPdfMap["COL1"] = batch
        // Three 100-byte estimates would exceed 150 bytes; zero pending bytes must not.
        cacheManager.cacheLimitProvider = { 150L }

        val plan = cacheManager.planPrefetch(
            collectionKey = "COL1",
            includeSubcollections = false,
            localOnly = true
        ).getOrElse { throw AssertionError("preflight failed: $it") }

        assertEquals(3, plan.totalCount)
        assertEquals(2, plan.alreadyCachedCount)
        assertEquals(0, plan.toCacheCount)
        assertEquals(0L, plan.estimatedDownloadBytes)
        assertEquals(0L, plan.currentCacheBytes)
        assertEquals(150L, plan.availableCacheBytes)
        assertFalse("in-place local-folder files must not trigger the over-limit prompt", plan.exceedsCacheLimit)
    }

    @Test
    fun directMirrorPlanExcludesMirrorHitsButEstimatesFallbackDownloads() = runBlocking {
        val mirrorDir = tempFolder.newFolder("direct_mirror_fallback")
        prefs.localStorageMirrorPath = mirrorDir.absolutePath
        putMirrorPdf(mirrorDir, "MIRR0001", "Paper.pdf")
        putMirrorPdf(mirrorDir, "MIRR0002", "Paper2.pdf")
        val batch = listOf(
            pdfAttachment("MIRR0001", "Paper.pdf").copy(cachedSizeBytes = PREFETCH_TEST_PDF_BYTES.toLong()),
            pdfAttachment("MIRR0002", "Paper2.pdf").copy(cachedSizeBytes = PREFETCH_TEST_PDF_BYTES.toLong()),
            pdfAttachment("FALL0001", "Fallback.pdf").copy(cachedSizeBytes = PREFETCH_TEST_PDF_BYTES.toLong())
        )
        metadata.collectionPdfMap["COL1"] = batch
        cacheManager.cacheLimitProvider = { 150L }

        val plan = cacheManager.planPrefetch(
            collectionKey = "COL1",
            includeSubcollections = false,
            localOnly = false
        ).getOrElse { throw AssertionError("preflight failed: $it") }

        assertEquals(3, plan.totalCount)
        assertEquals("two mirror hits need no download", 2, plan.alreadyCachedCount)
        assertEquals("only the file missing from the mirror falls back to a download", 1, plan.toCacheCount)
        assertEquals(PREFETCH_TEST_PDF_BYTES.toLong(), plan.estimatedDownloadBytes)
        assertFalse("the one fallback download fits the 150 bytes available", plan.exceedsCacheLimit)
    }

    @Test
    fun confirmedPrefetchClampsAStaleBudgetToTheSpaceFreeAtExecutionTime() = runBlocking {
        val batch = (1..3).map { index ->
            pdfAttachment("NEWB000$index").copy(cachedSizeBytes = PREFETCH_TEST_PDF_BYTES.toLong())
        }
        metadata.collectionPdfMap["COL1"] = batch
        batch.forEach(metadata::putAttachment)
        repeat(3) { index -> server.enqueuePdfDownload(index) }
        fileManager.cacheLimitProvider = { 300L }
        cacheManager.cacheLimitProvider = { 300L }

        // Snapshot when the prompt is prepared: all 300 bytes are free.
        val plan = cacheManager.planPrefetch(
            collectionKey = "COL1",
            includeSubcollections = false,
            localOnly = false
        ).getOrElse { throw AssertionError("preflight failed: $it") }
        assertEquals(300L, plan.downloadBudgetBytes)
        assertFalse(plan.exceedsCacheLimit)

        // The cache grows by 100 bytes while the user takes time to confirm.
        val seeded = metadata.seedCachedCopy(cacheDir, "WAITCACH", openedAt = 1_000L)
        assertEquals(PREFETCH_TEST_PDF_BYTES.toLong(), seeded.length())

        val result = cacheManager.prefetchCollectionWithReport(
            collectionKey = "COL1",
            includeSubcollections = false,
            protectedAttachmentKey = null,
            localOnly = false,
            maxNewCacheBytes = plan.downloadBudgetBytes,
            onProgress = { _, _ -> }
        )

        val report = result.getOrElse { throw AssertionError("prefetch failed: $it") }
        assertEquals(3, report.total)
        assertEquals("only the two 100-byte PDFs that fit the 200 bytes free now are cached", 2, report.retainedCache)
        assertEquals("no file of this batch may be downloaded and then evicted", 0, report.evicted)
        assertEquals(0, report.failed)
        assertEquals(1, report.skippedOverLimit)
        assertEquals(
            report.total,
            report.available + report.evicted + report.failed + report.skippedOverLimit
        )
        assertEquals("the third PDF must be skipped before any request", 4, server.requestCount)
        assertTrue("the file cached while waiting must survive", seeded.exists())
        (1..2).forEach { index ->
            assertTrue(
                "NEWB000$index must be cached",
                File(cacheDir, "NEWB000$index/Paper.pdf").exists()
            )
        }
        assertFalse("NEWB0003 must not be downloaded", File(cacheDir, "NEWB0003/Paper.pdf").exists())
    }
}
