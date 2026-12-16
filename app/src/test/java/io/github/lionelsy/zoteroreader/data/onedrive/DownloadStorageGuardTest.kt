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
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.io.IOException

/**
 * Storage-full failures must be explicit and terminal: a write that fails with ENOSPC is not a
 * transient network error to replay, the user gets the storage-specific message in both
 * languages, and a download whose declared size cannot fit the available space fails before the
 * body request is sent.
 */
class DownloadStorageGuardTest {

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
    fun transientRetryIsTerminalForDiskFullWriteFailures() {
        listOf(
            "write failed: ENOSPC (No space left on device)",
            "No space left on device"
        ).forEach { failureMessage ->
            assertNull(
                "a full disk cannot be cured by replaying the write: $failureMessage",
                OneDriveFileManager.transientDownloadRetryDelayMs(IOException(failureMessage))
            )
        }
    }

    @Test
    fun diskFullFailuresMapToStorageInsufficientMessageInBothLanguages() {
        val english = EnglishTestStrings()
        listOf(
            IOException("No space left on device"),
            IOException("write failed: ENOSPC (No space left on device)")
        ).forEach { failure ->
            val chineseMessage = safeDownloadFailureMessage(failure, strings)
            assertEquals(
                "a disk-full failure must name storage space, not a generic failure",
                strings[R.string.data_onedrive_file_storage_insufficient],
                chineseMessage
            )
            assertNotEquals(
                "must not fall back to the unknown-reason download message",
                strings[R.string.data_onedrive_file_download_failed_retry_unknown],
                chineseMessage
            )

            val englishMessage = safeDownloadFailureMessage(failure, english)
            assertEquals(
                english[R.string.data_onedrive_file_storage_insufficient],
                englishMessage
            )
            assertNotEquals(
                english[R.string.data_onedrive_file_download_failed_retry_unknown],
                englishMessage
            )
        }
    }

    @Test
    fun downloadStopsBeforeTheBodyRequestWhenDiskSpaceIsBelowTheDeclaredSize() = runBlocking {
        val attachment = pdfAttachment("DISK0001")
        metadata.putAttachment(attachment)
        // The Graph metadata announces 100 bytes; only 99 bytes are available on disk.
        server.enqueuePdfDownload(0)
        fileManager.availableDiskSpaceProvider = { 99L }

        val result = fileManager.ensureCachedAttachment(attachment)

        val error = result.exceptionOrNull()
            ?: throw AssertionError("a download larger than the free disk space must fail: $result")
        assertTrue("expected a SafeDownloadException, got $error", error is SafeDownloadException)
        assertEquals(
            strings[R.string.data_onedrive_file_storage_insufficient],
            error.message
        )
        assertEquals(
            "only the metadata lookup may run; the body GET must not be sent",
            1,
            server.requestCount
        )
        assertFalse("no cached file may be committed", File(cacheDir, "DISK0001/Paper.pdf").exists())

        val state = fileManager.downloadStates.value["DISK0001"] as? DownloadState.Failed
        assertNotNull("the failed download state must be published", state)
        assertEquals(strings[R.string.data_onedrive_file_storage_insufficient], state?.message)
    }
}
