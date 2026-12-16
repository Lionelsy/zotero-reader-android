package io.github.lionelsy.zoteroreader.data.onedrive

import io.github.lionelsy.zoteroreader.EnglishTestStrings
import io.github.lionelsy.zoteroreader.R
import io.github.lionelsy.zoteroreader.ResourceFileAppStrings
import io.github.lionelsy.zoteroreader.data.prefs.AppPreferences
import io.github.lionelsy.zoteroreader.domain.DownloadState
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
import java.io.IOException

/**
 * Behaviour around the download-time storage guard: wrapped disk-full causes are recognised in
 * both languages and never retried, while a download whose declared size still fits the free
 * space proceeds normally through the body request and commit.
 */
class DownloadStorageBehaviorTest {

    private val strings = ResourceFileAppStrings()

    @get:Rule
    val tempFolder = TemporaryFolder()

    private lateinit var server: MockWebServer
    private lateinit var cacheDir: File
    private lateinit var prefs: AppPreferences
    private lateinit var metadata: FakeAttachmentCacheMetadataStore
    private lateinit var fileManager: OneDriveFileManager

    @Before
    fun setUp() {
        server = MockWebServer().apply { start() }
        cacheDir = tempFolder.newFolder("pdf_cache")
        prefs = AppPreferences.createForTesting(strings = strings).apply {
            oneDriveBasePath = "Zotero/storage"
        }
        metadata = FakeAttachmentCacheMetadataStore()
        fileManager = newGraphFileManager(cacheDir, metadata, prefs, FakeOneDriveAuthService(), server, strings)
    }

    @After
    fun tearDown() {
        server.shutdown()
    }

    @Test
    fun wrappedDiskFullCausesAreTerminalAndMapToTheStorageMessageInBothLanguages() {
        val wrapped = IOException("write failed", IOException("ENOSPC (No space left on device)"))
        assertTrue(isStorageFullFailure(wrapped))
        assertTrue(isStorageFullFailure(IOException("EDQUOT")))
        assertTrue(isStorageFullFailure(IOException("Disk quota exceeded")))
        assertFalse(isStorageFullFailure(IOException("connection reset")))

        assertNull(OneDriveFileManager.transientDownloadRetryDelayMs(wrapped))
        assertEquals(
            strings[R.string.data_onedrive_file_storage_insufficient],
            safeDownloadFailureMessage(wrapped, strings)
        )
        val english = EnglishTestStrings()
        assertEquals(
            english[R.string.data_onedrive_file_storage_insufficient],
            safeDownloadFailureMessage(wrapped, english)
        )
    }

    @Test
    fun freeSpaceCoveringTheDeclaredSizeStillAllowsTheDownloadToCommit() = runBlocking {
        val attachment = pdfAttachment("SPACE001")
        metadata.putAttachment(attachment)
        server.enqueuePdfDownload(0)
        // Free space equal to the declared size is enough.
        fileManager.availableDiskSpaceProvider = { PREFETCH_TEST_PDF_BYTES.toLong() }

        val result = fileManager.ensureCachedAttachment(attachment)
        val file = result.getOrElse { throw AssertionError("download should succeed: $it") }

        assertTrue(File(cacheDir, "SPACE001/Paper.pdf").exists())
        assertEquals(File(cacheDir, "SPACE001/Paper.pdf").absolutePath, file.absolutePath)
        assertEquals("metadata + body requests are both sent", 2, server.requestCount)
        val state = fileManager.downloadStates.value["SPACE001"]
        assertTrue("the committed file must publish Cached, got $state", state is DownloadState.Cached)
    }
}
