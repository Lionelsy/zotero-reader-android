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
 * Quality backlog onedrive-2: a collection prefetch is not a read.
 *
 * The prefetch used to stamp `lastOpenedAt = now` on every file it hit or downloaded, so
 * never-opened prefetched PDFs looked "more recently used" than the papers the user had really
 * read. When the cache limit was reached, the LRU pass deleted the read papers first, and the
 * post-commit pass inside the prefetch loop could even delete the PDF the reader was showing.
 *
 * Expected order, stated once for all cases in this class:
 *
 *  1. never-opened cached copies (`lastOpenedAt == 0`), in `key` order;
 *  2. then opened copies, least recently opened first;
 *  3. and never the attachment the reader is currently showing.
 *
 * Each file in these fixtures is [PREFETCH_TEST_PDF_BYTES] bytes.
 */
class PrefetchLruOrderingTest {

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

    /**
     * Production wires both providers to `prefs.cacheLimitBytes`; the post-commit pass inside the
     * loop reads the file manager's, the batch's final pass reads the cache manager's.
     */
    private fun setCacheLimitEverywhere(limitBytes: Long) {
        fileManager.cacheLimitProvider = { limitBytes }
        cacheManager.cacheLimitProvider = { limitBytes }
    }

    private suspend fun cachedKeysInEvictionOrder(): List<String> =
        metadata.getCachedAttachmentsOrderByLru().map { it.key }

    @Test
    fun evictionTakesNeverOpenedCopiesFirstThenTheLeastRecentlyOpenedOnes() = runBlocking {
        metadata.seedCachedCopy(cacheDir, "OPEN0100", openedAt = 100L)
        metadata.seedCachedCopy(cacheDir, "OPEN0200", openedAt = 200L)
        metadata.seedCachedCopy(cacheDir, "OPEN0300", openedAt = 300L)
        val neverA = metadata.seedCachedCopy(cacheDir, "NEVER001", openedAt = 0L)
        val neverB = metadata.seedCachedCopy(cacheDir, "NEVER002", openedAt = 0L)

        assertEquals(
            "LRU order: never opened first (key order), then least recently opened",
            listOf("NEVER001", "NEVER002", "OPEN0100", "OPEN0200", "OPEN0300"),
            cachedKeysInEvictionOrder()
        )

        // 5 x 100 bytes; one file has to go.
        setCacheLimitEverywhere(400L)
        assertEquals(1, cacheManager.evictIfNeeded())
        assertFalse("the first never-opened copy goes first", neverA.exists())
        assertTrue(neverB.exists())
        assertTrue(File(cacheDir, "OPEN0100/Paper.pdf").exists())

        // Two more have to go: the other never-opened copy, and only then the oldest read one.
        setCacheLimitEverywhere(200L)
        assertEquals(2, cacheManager.evictIfNeeded())
        assertFalse(neverB.exists())
        assertFalse(File(cacheDir, "OPEN0100/Paper.pdf").exists())
        assertTrue(File(cacheDir, "OPEN0200/Paper.pdf").exists())
        assertTrue(File(cacheDir, "OPEN0300/Paper.pdf").exists())
    }

    @Test
    fun prefetchKeepsThePapersTheUserReadAndEvictsNeverOpenedCopiesFirst() = runBlocking {
        // Three PDFs the user read earlier; READ0002 is also part of the prefetched collection,
        // so the batch takes the existing-cache branch for it.
        val read1 = metadata.seedCachedCopy(cacheDir, "READ0001", openedAt = 1_000L)
        val read2 = metadata.seedCachedCopy(cacheDir, "READ0002", openedAt = 2_000L)
        val read3 = metadata.seedCachedCopy(cacheDir, "READ0003", openedAt = 3_000L)
        val downloads = (1..6).map { pdfAttachment("NEW00000$it") }
        downloads.forEach(metadata::putAttachment)
        metadata.collectionPdfMap["COL1"] = listOf(pdfAttachment("READ0002")) + downloads
        repeat(6) { index -> server.enqueuePdfDownload(index) }
        // 3 read + 6 prefetched copies = 900 bytes: four have to go.
        setCacheLimitEverywhere(500L)

        val result = cacheManager.prefetchCollectionWithReport(
            collectionKey = "COL1",
            includeSubcollections = true,
            protectedAttachmentKey = null,
            onProgress = { _, _ -> }
        )

        val report = result.getOrElse { throw AssertionError("prefetch failed: $it") }
        assertEquals(7, report.total)
        assertEquals("the three read papers and the two newest prefetched ones remain", 3, report.retainedCache)
        assertEquals(0, report.mirrored)
        assertEquals("only never-opened prefetched copies were evicted", 4, report.evicted)
        assertEquals(0, report.failed)
        assertEquals(
            "available + evicted + failed must equal total",
            report.total,
            report.available + report.evicted + report.failed
        )

        assertTrue("a paper the user read must not be evicted by a prefetch", read1.exists())
        assertTrue(read2.exists())
        assertTrue(read3.exists())
        (1..4).forEach { index ->
            assertFalse("NEW00000$index must be evicted", File(cacheDir, "NEW00000$index/Paper.pdf").exists())
            assertNull(
                "an evicted copy must not keep its cache pointer",
                metadata.getAttachmentByKey("NEW00000$index")?.localCachePath
            )
        }
        assertEquals(
            "surviving LRU order: never opened first, then the read papers oldest first",
            listOf("NEW000005", "NEW000006", "READ0001", "READ0002", "READ0003"),
            cachedKeysInEvictionOrder()
        )

        assertEquals(1_000L, metadata.getAttachmentByKey("READ0001")?.lastOpenedAt)
        assertEquals(
            "a prefetch cache hit is not a read: the real open time must be kept",
            2_000L,
            metadata.getAttachmentByKey("READ0002")?.lastOpenedAt
        )
        assertEquals(3_000L, metadata.getAttachmentByKey("READ0003")?.lastOpenedAt)
        listOf("NEW000005", "NEW000006").forEach { key ->
            assertEquals(
                "a prefetched download is not a read: $key must stay never-opened",
                0L,
                metadata.getAttachmentByKey(key)?.lastOpenedAt
            )
        }
    }

    @Test
    fun postCommitEvictionInsideThePrefetchLoopNeverDeletesThePdfTheReaderShows() = runBlocking {
        // The reader shows READING1. OTHER01 was stamped later (for example by a "重新下载" of
        // another attachment from the detail card), so a plain LRU walk reaches READING1 before
        // OTHER01.
        val reading = metadata.seedCachedCopy(cacheDir, "READING1", openedAt = 1_000L)
        val other = metadata.seedCachedCopy(cacheDir, "OTHER01", openedAt = 5_000L)
        val downloads = (1..3).map { pdfAttachment("NEW00000$it") }
        downloads.forEach(metadata::putAttachment)
        metadata.collectionPdfMap["COL1"] = downloads
        repeat(3) { index -> server.enqueuePdfDownload(index) }
        // The two read copies alone (200 bytes) exceed the limit, so evicting every never-opened
        // file is not enough and the LRU walk has to go on to the read ones.
        setCacheLimitEverywhere(150L)

        val result = cacheManager.prefetchCollectionWithReport(
            collectionKey = "COL1",
            includeSubcollections = true,
            protectedAttachmentKey = "READING1",
            onProgress = { _, _ -> }
        )

        // The first commit of the batch always runs a post-commit pass (the gate's first scan).
        assertTrue("the prefetch itself must not fail", result.isSuccess)
        assertTrue("the PDF the reader is showing must survive the batch", reading.exists())
        assertEquals(
            "and it must keep its cache pointer",
            reading.absolutePath,
            metadata.getAttachmentByKey("READING1")?.localCachePath
        )
        assertFalse("the unprotected read copy is what the pass takes instead", other.exists())
        assertNull(metadata.getAttachmentByKey("OTHER01")?.localCachePath)
        assertEquals(listOf("READING1"), cachedKeysInEvictionOrder())
    }
}
