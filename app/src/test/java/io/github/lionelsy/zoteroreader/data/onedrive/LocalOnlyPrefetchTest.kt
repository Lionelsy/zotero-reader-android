package io.github.lionelsy.zoteroreader.data.onedrive

import io.github.lionelsy.zoteroreader.R
import io.github.lionelsy.zoteroreader.ResourceFileAppStrings
import io.github.lionelsy.zoteroreader.data.prefs.AppPreferences
import kotlinx.coroutines.runBlocking
import okhttp3.mockwebserver.MockWebServer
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
 * Quality backlog onedrive-1: a collection prefetch in a folder-only setup (a local folder is
 * connected, OneDrive is not configured).
 *
 * The reader open of such a setup goes through `ensureLocalMirrorAttachment` and never contacts
 * Graph. The prefetch used to call `ensureCachedAttachment` instead, whose third step is a Graph
 * download; the first PDF missing from the folder therefore came back as a OneDrive
 * "not configured" auth failure, which stopped the whole batch and offered "去设置" for OneDrive.
 *
 * Expected: the folder is the only source, each PDF missing from it is one failed attachment, the
 * batch continues with the next PDF, and neither the auth service nor Graph is ever contacted.
 */
class LocalOnlyPrefetchTest {

    private val strings = ResourceFileAppStrings()

    @get:Rule
    val tempFolder = TemporaryFolder()

    private lateinit var server: MockWebServer
    private lateinit var cacheDir: File
    private lateinit var mirrorDir: File
    private lateinit var prefs: AppPreferences
    private lateinit var metadata: FakeAttachmentCacheMetadataStore
    private lateinit var fileManager: OneDriveFileManager
    private lateinit var cacheManager: PdfCacheManager
    private lateinit var authCalls: AtomicInteger

    @Before
    fun setUp() {
        server = MockWebServer().apply { start() }
        cacheDir = tempFolder.newFolder("pdf_cache")
        mirrorDir = tempFolder.newFolder("local_mirror")
        prefs = AppPreferences.createForTesting(strings = strings).apply {
            oneDriveBasePath = "Zotero/storage"
            localStorageMirrorPath = mirrorDir.absolutePath
        }
        metadata = FakeAttachmentCacheMetadataStore()
        authCalls = AtomicInteger()
        // OneDrive is not configured: asking for a token is exactly the failure the old prefetch
        // ran into. It must never be asked.
        val unconfiguredAuth = FakeOneDriveAuthService(
            tokenProvider = {
                authCalls.incrementAndGet()
                Result.failure(
                    OneDriveAuthException(
                        message = strings[R.string.data_onedrive_auth_one_drive_not_configured_before_download],
                        oauthError = "not_configured",
                        requiresReauth = false
                    )
                )
            }
        )
        fileManager = newGraphFileManager(cacheDir, metadata, prefs, unconfiguredAuth, server, strings)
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

    private fun putMirrorPdf(key: String, filename: String): File =
        File(File(mirrorDir, key).apply { mkdirs() }, filename).apply {
            writeBytes(ByteArray(PREFETCH_TEST_PDF_BYTES) { 0x25 })
        }

    /**
     * [MISS0001, HAVE0001, HAVE0002, MISS0002] in this order: a PDF missing from the folder comes
     * first, so "count it and move on" is what separates the fixed batch from the old one.
     * HAVE0001 is in the folder; HAVE0002 is not in the folder any more but still has its earlier
     * staged copy in the app cache.
     */
    private suspend fun seedFolderOnlyCollection() {
        putMirrorPdf("HAVE0001", "paper_b.pdf")
        metadata.seedCachedCopy(cacheDir, "HAVE0002", openedAt = 0L, filename = "paper_c.pdf")
        val batch = listOf(
            pdfAttachment("MISS0001", "paper_a.pdf"),
            pdfAttachment("HAVE0001", "paper_b.pdf"),
            pdfAttachment("HAVE0002", "paper_c.pdf"),
            pdfAttachment("MISS0002", "paper_d.pdf")
        )
        // Every attachment has a library row, as after a sync, so "no cache pointer" below is a
        // statement about the row and not about a row that never existed.
        batch.forEach { attachment ->
            if (metadata.getAttachmentByKey(attachment.key) == null) metadata.putAttachment(attachment)
        }
        metadata.collectionPdfMap["COL1"] = batch
    }

    /** The batch as the ViewModel starts it in a folder-only setup. */
    private suspend fun prefetchFolderOnlyCollection(onProgress: (Int, Int) -> Unit = { _, _ -> }) =
        cacheManager.prefetchCollectionWithReport(
            collectionKey = "COL1",
            includeSubcollections = true,
            protectedAttachmentKey = null,
            localOnly = true,
            onProgress = onProgress
        )

    @Test
    fun folderOnlyPrefetchCountsEachMissingPdfOnceAndMovesOn() = runBlocking {
        seedFolderOnlyCollection()

        val result = prefetchFolderOnlyCollection()

        val report = result.getOrElse { throw AssertionError("prefetch failed: $it") }
        assertEquals(4, report.total)
        assertEquals("the PDF in the folder is a mirror hit", 1, report.mirrored)
        assertEquals("the earlier staged copy is reused", 1, report.retainedCache)
        assertEquals("each PDF missing from the folder is one failed attachment", 2, report.failed)
        assertEquals(0, report.evicted)
        assertEquals(
            "available + evicted + failed must equal total",
            report.total,
            report.available + report.evicted + report.failed
        )
        assertEquals(2, report.available)

        assertEquals("OneDrive is not configured and must never be asked for a token", 0, authCalls.get())
        assertEquals("a folder-only prefetch must not contact Graph", 0, server.requestCount)

        listOf("MISS0001", "MISS0002").forEach { key ->
            assertNull(
                "a missing local PDF must not publish a OneDrive failure banner for $key",
                fileManager.downloadStates.value[key]
            )
            assertNull("and must not get a cache pointer", metadata.getAttachmentByKey(key)?.localCachePath)
        }
        assertEquals("a prefetch is not a read", 0L, metadata.getAttachmentByKey("HAVE0002")?.lastOpenedAt)
    }

    @Test
    fun folderOnlyPrefetchWalksPastAMissingPdfInsteadOfStoppingAtIt() = runBlocking {
        seedFolderOnlyCollection()
        val progress = mutableListOf<Pair<Int, Int>>()

        prefetchFolderOnlyCollection { completed, total -> progress.add(completed to total) }

        assertEquals(listOf(0 to 4, 1 to 4, 2 to 4, 3 to 4, 4 to 4), progress)
    }

    @Test
    fun folderOnlyPrefetchWithNothingToCacheReportsTheFolderNotOneDrive() = runBlocking {
        metadata.collectionPdfMap["COL1"] = listOf(pdfAttachment("MISS0001", "paper_a.pdf"))

        val result = prefetchFolderOnlyCollection()

        val error = result.exceptionOrNull()
        assertNotNull("nothing could be cached, so the batch must fail", error)
        assertFalse(
            "a folder-only prefetch must not send the user to configure OneDrive: $error",
            error is OneDriveAuthException
        )
        // Same typed failure as a reader open takes in a folder-only setup, so the host offers
        // the folder picker for it rather than the OneDrive settings.
        assertTrue("expected the typed local-folder failure, got $error", error is LocalMirrorAttachmentMissingException)
        assertEquals(
            strings[R.string.data_onedrive_file_mirror_attachment_missing_exception],
            error?.message
        )
        assertEquals(0, authCalls.get())
        assertEquals(0, server.requestCount)
    }

    @Test
    fun batchThatIsNotMarkedFolderOnlyKeepsTheAuthShortCircuit() = runBlocking {
        // The plain `ensureCachedAttachment` path keeps its short-circuit: when the batch is not
        // marked folder-only, a OneDrive auth failure stays terminal for the whole batch.
        seedFolderOnlyCollection()

        val result = cacheManager.prefetchCollectionWithReport(
            collectionKey = "COL1",
            includeSubcollections = true,
            protectedAttachmentKey = null,
            onProgress = { _, _ -> }
        )

        val error = result.exceptionOrNull()
        assertTrue("expected the batch to stop with an auth failure, got $result", error is OneDriveAuthException)
        assertEquals("not_configured", (error as OneDriveAuthException).oauthError)
        assertEquals(
            "the short-circuit asks OneDrive once, for the first PDF, and stops there",
            1,
            authCalls.get()
        )
    }

    @Test
    fun viewModelMarksTheBatchFolderOnlyWhenNoOneDriveSourceExists() {
        val viewModel = File("src/main/java/io/github/lionelsy/zoteroreader/ui/MainViewModel.kt")
        assertTrue("missing source file: ${viewModel.absolutePath}", viewModel.exists())
        val text = viewModel.readText().replace("\r\n", "\n")
        val start = text.indexOf("    fun prefetchCollection(collectionKey: String, collectionName: String) {")
        val end = text.indexOf("    fun cancelCollectionPrefetch() {", start)
        assertTrue("missing prefetchCollection in MainViewModel", start >= 0 && end > start)
        val block = text.substring(start, end)

        assertTrue(
            "the prefetch call must tell the cache manager when only a folder is configured",
            block.contains("localOnly = !hasOneDriveSource() && hasLocalFolderSource()")
        )
    }
}
