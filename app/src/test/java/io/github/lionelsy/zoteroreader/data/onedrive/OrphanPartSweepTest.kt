package io.github.lionelsy.zoteroreader.data.onedrive

import io.github.lionelsy.zoteroreader.ResourceFileAppStrings
import io.github.lionelsy.zoteroreader.data.db.AttachmentEntity
import io.github.lionelsy.zoteroreader.data.prefs.AppPreferences
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import okhttp3.OkHttpClient
import okhttp3.mockwebserver.Dispatcher
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.RecordedRequest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

/**
 * The `.part` files a killed process leaves in `files/pdf_cache/<KEY>/`: the cache scan ignores
 * them, so nothing reclaimed them once their download was gone, and no cache limit covered them.
 *
 * The rule is a pure predicate plus a sweep over real temporary directories; an "operation in
 * progress" is simulated with a resolver request that the local mock server holds open, so the
 * attachment is registered as active while the sweep runs.
 */
class OrphanPartSweepTest {

    private val strings = ResourceFileAppStrings()

    @get:Rule
    val tempFolder = TemporaryFolder()

    private lateinit var cacheDir: File
    private lateinit var prefs: AppPreferences

    @Before
    fun setUp() {
        cacheDir = tempFolder.newFolder("pdf_cache")
        prefs = AppPreferences.createForTesting(strings = strings)
    }

    private fun newManager(
        graphBaseUrl: String? = null,
        metadataStore: FakeAttachmentCacheMetadataStore = FakeAttachmentCacheMetadataStore()
    ): OneDriveFileManager =
        if (graphBaseUrl == null) {
            OneDriveFileManager(
                cacheRootDir = cacheDir,
                metadataStore = metadataStore,
                prefs = prefs,
                authService = FakeOneDriveAuthService(),
                okHttpClient = OkHttpClient(),
                strings = strings
            )
        } else {
            OneDriveFileManager(
                cacheRootDir = cacheDir,
                metadataStore = metadataStore,
                prefs = prefs,
                authService = FakeOneDriveAuthService(),
                okHttpClient = OkHttpClient(),
                graphBaseUrl = graphBaseUrl,
                strings = strings
            )
        }

    private fun attachment(key: String) = AttachmentEntity(
        key = key,
        parentItemKey = "ITEM0001",
        filename = "Paper.pdf",
        contentType = "application/pdf"
    )

    private fun File.withAge(ageMillis: Long): File = apply {
        setLastModified(System.currentTimeMillis() - ageMillis)
    }

    @Test
    fun onlyAnOldPartFileWithoutAnOperationCountsAsAnOrphan() {
        assertTrue(isOrphanPartFile("Paper.pdf.1a2b3c4d.part", ONE_HOUR_MS, live = false))
        assertFalse(isOrphanPartFile("Paper.pdf.1a2b3c4d.part", ONE_MINUTE_MS, live = false))
        assertFalse(isOrphanPartFile("Paper.pdf.1a2b3c4d.part", ONE_HOUR_MS, live = true))
        assertFalse(isOrphanPartFile("Paper.pdf", ONE_HOUR_MS, live = false))
        assertTrue(isOrphanPartFile("Paper.PDF.1A2B3C4D.PART", ONE_HOUR_MS, live = false))
    }

    @Test
    fun sweepDeletesOnlyOldPartFilesInsideTheCacheRoot() = runBlocking {
        val manager = newManager()
        // Two attachment directories: the sweep must reach the second one as well.
        val freshKeyDir = File(cacheDir, "ATT00001").apply { mkdirs() }
        val staleKeyDir = File(cacheDir, "ATT00002").apply { mkdirs() }
        val oldPart = File(staleKeyDir, "Paper.pdf.1a2b3c4d.part")
            .apply { writeBytes("%PDF-1.7 interrupted download".toByteArray()) }
            .withAge(11 * ONE_MINUTE_MS)
        val freshPart = File(freshKeyDir, "Paper.pdf.5e6f7a8b.part")
            .apply { writeBytes("%PDF-1.7 still downloading".toByteArray()) }
        val oldPdf = File(staleKeyDir, "Paper.pdf")
            .apply { writeBytes("%PDF-1.7 complete copy".toByteArray()) }
            .withAge(11 * ONE_MINUTE_MS)
        val outsidePart = File(tempFolder.newFolder("outside"), "Other.pdf.9a8b7c6d.part")
            .apply { writeBytes("%PDF-1.7 outside the cache".toByteArray()) }
            .withAge(11 * ONE_MINUTE_MS)

        val deleted = manager.sweepOrphanPartFiles()

        assertEquals(1, deleted)
        assertFalse("the stale .part must be gone", oldPart.exists())
        assertTrue("a fresh .part may belong to a new download", freshPart.exists())
        assertTrue("only .part files are swept", oldPdf.exists())
        assertTrue("files outside pdf_cache must never be deleted", outsidePart.exists())
    }

    @Test
    fun sweepSkipsAnAttachmentWhoseOperationIsStillRunning() = runBlocking {
        val key = "ATT00001"
        val keyDir = File(cacheDir, key).apply { mkdirs() }
        val oldPart = File(keyDir, "Paper.pdf.1a2b3c4d.part")
            .apply { writeBytes("%PDF-1.7 interrupted download".toByteArray()) }
            .withAge(11 * ONE_MINUTE_MS)

        val entered = CountDownLatch(1)
        val release = CountDownLatch(1)
        val server = MockWebServer()
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                entered.countDown()
                release.await(10, TimeUnit.SECONDS)
                return MockResponse().setResponseCode(404)
            }
        }
        server.start()
        try {
            val metadata = FakeAttachmentCacheMetadataStore().apply { putAttachment(attachment(key)) }
            val manager = newManager(
                graphBaseUrl = server.url("/").toString(),
                metadataStore = metadata
            )
            val download = launch(Dispatchers.IO) { manager.ensureCachedAttachment(attachment(key)) }
            assertTrue("the download must reach the resolver", entered.await(5, TimeUnit.SECONDS))

            assertEquals(
                "an attachment with an operation in progress is skipped whole",
                0,
                manager.sweepOrphanPartFiles()
            )
            assertTrue(oldPart.exists())

            release.countDown()
            download.join()
            assertTrue(manager.awaitDownloadsIdle(5_000))
            assertEquals("once the operation ended, the same file is an orphan", 1, manager.sweepOrphanPartFiles())
            assertFalse(oldPart.exists())
        } finally {
            release.countDown()
            server.shutdown()
        }
    }

    @Test
    fun cacheStatsSweepsOrphanPartsBeforeMeasuring() = runBlocking {
        val manager = newManager()
        val keyDir = File(cacheDir, "ATT00001").apply { mkdirs() }
        val oldPart = File(keyDir, "Paper.pdf.1a2b3c4d.part")
            .apply { writeBytes(ByteArray(2_048)) }
            .withAge(11 * ONE_MINUTE_MS)
        val pdfCache = PdfCacheManager(
            cacheRootDir = cacheDir,
            metadataStore = FakeAttachmentCacheMetadataStore(),
            prefs = prefs,
            fileService = manager,
            strings = strings
        )

        val stats = pdfCache.getCacheStats()

        assertFalse("measuring the cache must first reclaim the leftover", oldPart.exists())
        assertEquals(0, stats.fileCount)
        assertEquals(0L, stats.totalBytes)
    }

    private companion object {
        const val ONE_MINUTE_MS = 60_000L
        const val ONE_HOUR_MS = 60 * ONE_MINUTE_MS
    }
}
