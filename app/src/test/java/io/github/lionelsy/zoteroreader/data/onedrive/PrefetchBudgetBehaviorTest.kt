package io.github.lionelsy.zoteroreader.data.onedrive

import io.github.lionelsy.zoteroreader.ResourceFileAppStrings
import io.github.lionelsy.zoteroreader.data.db.AttachmentEntity
import io.github.lionelsy.zoteroreader.data.prefs.AppPreferences
import io.github.lionelsy.zoteroreader.domain.UNLIMITED_CACHE_LIMIT_BYTES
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
import java.io.ByteArrayInputStream
import java.io.File
import java.io.InputStream

/**
 * Additional behaviour around the prefetch budget: an entirely skipped batch is a success, the
 * preflight falls back to its configured estimate and treats the unlimited sentinel as having no
 * finite budget, and folder-only SAF staging consumes the same shared budget.
 */
class PrefetchBudgetBehaviorTest {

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
    fun zeroBudgetSkipsEveryUncachedPdfWithoutRequestingMetadata() = runBlocking {
        val attachments = (1..2).map { index ->
            pdfAttachment("SKIP000$index").copy(
                cachedSizeBytes = PREFETCH_TEST_PDF_BYTES.toLong()
            )
        }
        metadata.collectionPdfMap["COL1"] = attachments
        attachments.forEach(metadata::putAttachment)
        repeat(2) { index -> server.enqueuePdfDownload(index) }
        fileManager.cacheLimitProvider = { 200L }
        cacheManager.cacheLimitProvider = { 200L }

        val result = cacheManager.prefetchCollectionWithReport(
            collectionKey = "COL1",
            includeSubcollections = false,
            protectedAttachmentKey = null,
            maxNewCacheBytes = 0L,
            onProgress = { _, _ -> }
        )

        val report = result.getOrElse { throw AssertionError("an all-skipped batch must not fail: $it") }
        assertEquals(2, report.total)
        assertEquals(0, report.available)
        assertEquals(2, report.skippedOverLimit)
        assertEquals(0, report.failed)
        assertEquals(0, report.evicted)
        assertEquals(
            "available + evicted + failed + skippedOverLimit must equal total",
            report.total,
            report.available + report.evicted + report.failed + report.skippedOverLimit
        )
        assertEquals("no request may be sent for a skipped attachment", 0, server.requestCount)
        attachments.forEach { attachment ->
            assertNull(
                "${attachment.key} must not get a cache pointer",
                metadata.getAttachmentByKey(attachment.key)?.localCachePath
            )
        }
    }

    @Test
    fun planPrefetchUsesFallbackEstimateAndTreatsUnlimitedLimitAsNoBudget() = runBlocking {
        metadata.collectionPdfMap["COL1"] = listOf(pdfAttachment("SIZE0001"))
        cacheManager.estimatedPdfBytes = 12_345L
        cacheManager.cacheLimitProvider = { UNLIMITED_CACHE_LIMIT_BYTES }

        val plan = cacheManager.planPrefetch(
            collectionKey = "COL1",
            includeSubcollections = false
        ).getOrElse { throw AssertionError("preflight failed: $it") }

        assertEquals(1, plan.totalCount)
        assertEquals(0, plan.alreadyCachedCount)
        assertEquals(1, plan.toCacheCount)
        assertEquals(12_345L, plan.estimatedDownloadBytes)
        assertEquals(0L, plan.currentCacheBytes)
        assertEquals(Long.MAX_VALUE, plan.availableCacheBytes)
        assertFalse("an unlimited limit never exceeds the cache limit", plan.exceedsCacheLimit)
        assertNull("an unlimited limit carries no finite download budget", plan.downloadBudgetBytes)
    }

    @Test
    fun localOnlySafPrefetchStagesOnlyWhatFitsTheBudget() = runBlocking {
        val safCacheDir = tempFolder.newFolder("pdf_cache_saf_budget")
        val safPrefs = AppPreferences.createForTesting(strings = strings).apply {
            localStorageMirrorPath = "content://test/tree/root"
        }
        val safMetadata = FakeAttachmentCacheMetadataStore()
        val manager = OneDriveFileManager(
            cacheRootDir = safCacheDir,
            metadataStore = safMetadata,
            prefs = safPrefs,
            authService = FakeOneDriveAuthService(),
            strings = strings
        )
        val pdfBytes = ByteArray(PREFETCH_TEST_PDF_BYTES) { 0x25 }
        manager.safDocumentAccess = object : SafMirrorDocumentAccess {
            override suspend fun selectDocument(
                safeKey: String,
                attachment: AttachmentEntity,
                treeUriString: String,
                operation: ActiveOperation?
            ): SafMirrorDocument = SafMirrorDocument(
                docId = "doc-$safeKey",
                displayName = attachment.filename,
                sizeBytes = pdfBytes.size.toLong(),
                lastModified = 1_700_000_000_000L
            )

            override fun openStream(treeUriString: String, document: SafMirrorDocument): InputStream =
                ByteArrayInputStream(pdfBytes)
        }
        manager.cacheLimitProvider = { 300L }
        val safManager = PdfCacheManager(
            cacheRootDir = safCacheDir,
            metadataStore = safMetadata,
            prefs = safPrefs,
            fileService = manager,
            strings = strings
        )
        safManager.cacheLimitProvider = { 300L }
        val attachments = (1..3).map { index -> pdfAttachment("MIR0000$index") }
        safMetadata.collectionPdfMap["COL1"] = attachments
        attachments.forEach(safMetadata::putAttachment)

        val result = safManager.prefetchCollectionWithReport(
            collectionKey = "COL1",
            includeSubcollections = false,
            protectedAttachmentKey = null,
            localOnly = true,
            maxNewCacheBytes = 200L,
            onProgress = { _, _ -> }
        )

        val report = result.getOrElse { throw AssertionError("folder-only budget batch failed: $it") }
        assertEquals(3, report.total)
        assertEquals(2, report.mirrored)
        assertEquals(0, report.failed)
        assertEquals(0, report.evicted)
        assertEquals(1, report.skippedOverLimit)
        assertEquals(
            report.total,
            report.available + report.evicted + report.failed + report.skippedOverLimit
        )
        (1..2).forEach { index ->
            assertTrue(
                "MIR0000$index must be staged",
                File(safCacheDir, "MIR0000$index/Paper.pdf").exists()
            )
        }
        assertFalse(
            "MIR00003 must be skipped instead of staged and then evicted",
            File(safCacheDir, "MIR00003/Paper.pdf").exists()
        )
    }
}
