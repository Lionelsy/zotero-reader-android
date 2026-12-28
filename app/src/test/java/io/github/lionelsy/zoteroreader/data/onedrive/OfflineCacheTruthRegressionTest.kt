package io.github.lionelsy.zoteroreader.data.onedrive

import io.github.lionelsy.zoteroreader.R
import io.github.lionelsy.zoteroreader.ResourceFileAppStrings
import io.github.lionelsy.zoteroreader.data.db.AttachmentEntity
import io.github.lionelsy.zoteroreader.data.prefs.AppPreferences
import io.github.lionelsy.zoteroreader.domain.DownloadState
import kotlinx.coroutines.runBlocking
import okhttp3.OkHttpClient
import okhttp3.mockwebserver.MockWebServer
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeFalse
import org.junit.Assume.assumeTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

/**
 * Supplement to [OfflineTruthTest] for the "path exists but is not a usable PDF" shapes.
 *
 * A recorded path is not proof of offline availability. The manager/UI must agree that:
 * - a directory is not a cached PDF (even if its name ends in `.pdf`),
 * - a zero-byte mirror file is not cached and publishes no `Cached` state,
 * - a `Cached` state is dropped when its file becomes empty,
 * - a configured mirror root that is a regular file is unreadable and never falls back to Graph.
 */
class OfflineCacheTruthRegressionTest {

    private val strings = ResourceFileAppStrings()

    @get:Rule
    val tempFolder = TemporaryFolder()

    private lateinit var server: MockWebServer

    @Before
    fun setUp() {
        server = MockWebServer()
        server.start()
    }

    @After
    fun tearDown() {
        server.shutdown()
    }

    private fun manager(
        cacheDir: File,
        mirrorPath: String?,
        metadataStore: FakeAttachmentCacheMetadataStore = FakeAttachmentCacheMetadataStore()
    ): OneDriveFileManager {
        val prefs = AppPreferences.createForTesting(strings = strings).apply {
            if (mirrorPath != null) localStorageMirrorPath = mirrorPath
        }
        return OneDriveFileManager(
            cacheRootDir = cacheDir,
            metadataStore = metadataStore,
            prefs = prefs,
            authService = FakeOneDriveAuthService(),
            okHttpClient = OkHttpClient(),
            graphBaseUrl = server.url("/").toString(),
            strings = strings
        )
    }

    private fun attachment(key: String, filename: String = "Paper.pdf") = AttachmentEntity(
        key = key,
        parentItemKey = "ITEM1",
        filename = filename,
        contentType = "application/pdf"
    )

    @Test
    fun directoryPathIsNotAReadableOfflineFile() {
        val directoryNamedLikePdf = tempFolder.newFolder("paper.pdf")

        assertFalse(
            "a directory is not a cached PDF even when its name ends in .pdf",
            isOfflineTruth(directoryNamedLikePdf.absolutePath)
        )
        assertFalse(OneDriveFileManager.isReadableLocalFile(directoryNamedLikePdf))
        assertFalse(OneDriveFileManager.isReadableLocalFile(null))
    }

    @Test
    fun unreadableFileIsNotOffline() {
        val locked = tempFolder.newFile("locked.pdf").apply {
            writeBytes("%PDF-1.7 locked".toByteArray())
        }

        // Root/CI environments may read anything; the assertion only makes sense when the OS
        // really denies the read permission.
        assumeTrue("could not remove read permission", locked.setReadable(false, false))
        assumeFalse("process can read the locked file", locked.canRead())
        try {
            assertFalse(
                "an existing but unreadable PDF is not offline",
                isOfflineTruth(locked.absolutePath)
            )
            assertFalse(OneDriveFileManager.isReadableLocalFile(locked))
        } finally {
            locked.setReadable(true, false)
        }
    }

    @Test
    fun emptyFileIsNotOfflineAndEmptyMirrorFilePublishesNoCachedState() = runBlocking {
        val cacheDir = tempFolder.newFolder("cache_empty")
        val mirrorDir = tempFolder.newFolder("mirror_empty")
        val key = "EMPTY01"
        val emptyMirror = File(mirrorDir, "$key/Paper.pdf").apply {
            parentFile?.mkdirs()
            writeBytes(ByteArray(0))
        }
        val metadata = FakeAttachmentCacheMetadataStore().apply { putAttachment(attachment(key)) }
        val manager = manager(cacheDir, mirrorDir.absolutePath, metadataStore = metadata)

        assertFalse("a zero-byte file is not offline", isOfflineTruth(emptyMirror.absolutePath))
        assertFalse(OneDriveFileManager.isReadableLocalFile(emptyMirror))

        val result = manager.ensureLocalMirrorAttachment(attachment(key))
        assertTrue("an empty mirror file cannot satisfy the attachment", result.isFailure)
        assertTrue(result.exceptionOrNull() is LocalMirrorAttachmentMissingException)
        assertNull(
            "no Cached state may be published for an unreadable file",
            manager.downloadStates.value[key]
        )
        assertEquals("a folder-only resolution must never call Graph", 0, server.requestCount)
    }

    @Test
    fun cachedStateIsDroppedWhenItsFileBecomesEmpty() = runBlocking {
        val cacheDir = tempFolder.newFolder("cache_drop")
        val mirrorDir = tempFolder.newFolder("mirror_drop")
        val key = "DROP01"
        val mirrorFile = File(mirrorDir, "$key/Paper.pdf").apply {
            parentFile?.mkdirs()
            writeBytes("%PDF-1.7 real".toByteArray())
        }
        val metadata = FakeAttachmentCacheMetadataStore().apply { putAttachment(attachment(key)) }
        val manager = manager(cacheDir, mirrorDir.absolutePath, metadataStore = metadata)

        val resolved = manager.ensureLocalMirrorAttachment(attachment(key))
        assertTrue(resolved.isSuccess)
        assertTrue(manager.downloadStates.value[key] is DownloadState.Cached)

        mirrorFile.writeBytes(ByteArray(0))
        manager.dropUnreadableCachedStates()

        assertNull(
            "an emptied file must invalidate the previously published Cached state",
            manager.downloadStates.value[key]
        )
        assertEquals(0, server.requestCount)
    }

    @Test
    fun mirrorRootThatIsARegularFileIsUnreadableAndNeverFallsBackToGraph() = runBlocking {
        val cacheDir = tempFolder.newFolder("cache_root_file")
        val rootAsFile = tempFolder.newFile("not_a_folder")
        val metadata = FakeAttachmentCacheMetadataStore().apply { putAttachment(attachment("ROOT01")) }
        val manager = manager(cacheDir, rootAsFile.absolutePath, metadataStore = metadata)

        val result = manager.ensureLocalMirrorAttachment(attachment("ROOT01"))
        assertTrue(result.isFailure)
        assertTrue(
            "a non-directory mirror root is a recoverable local-source failure",
            result.exceptionOrNull() is LocalMirrorUnavailableException
        )
        assertNull(manager.downloadStates.value["ROOT01"])
        assertEquals("no Graph request may be made for a broken local source", 0, server.requestCount)
    }

    @Test
    fun strictOfflineTruthRejectsPartHiddenCrossKeyAndWrongNamePointers() {
        val cacheDir = tempFolder.newFolder("cache_strict")
        val key = "STRICT01"

        fun write(relativePath: String): File = File(cacheDir, relativePath).apply {
            parentFile?.mkdirs()
            writeBytes("%PDF-1.7 strict".toByteArray())
        }

        fun attachmentFor(path: File?): AttachmentEntity = AttachmentEntity(
            key = key,
            parentItemKey = "ITEM_STRICT",
            filename = "Paper.pdf",
            contentType = "application/pdf",
            localCachePath = path?.absolutePath
        )

        val valid = write("$key/Paper.pdf")
        val part = write("$key/Paper.pdf.1234.part")
        val hidden = write("$key/.Paper.pdf")
        val crossKey = write("OTHER01/Paper.pdf")
        val unrelatedName = write("$key/UnrelatedArticle.pdf")

        assertTrue(
            "a readable cache file inside this key directory with name evidence is offline",
            isOfflineTruth(attachmentFor(valid), cacheDir)
        )
        assertFalse(
            "an active .part staging file is not offline",
            isOfflineTruth(attachmentFor(part), cacheDir)
        )
        assertFalse(
            "a hidden metadata file is not offline",
            isOfflineTruth(attachmentFor(hidden), cacheDir)
        )
        assertFalse(
            "another attachment's key-directory file is not this attachment's offline copy",
            isOfflineTruth(attachmentFor(crossKey), cacheDir)
        )
        assertFalse(
            "a file with no name evidence for the expected filename is not offline",
            isOfflineTruth(attachmentFor(unrelatedName), cacheDir)
        )
        assertFalse(
            "a blank cache pointer is never offline",
            isOfflineTruth(attachmentFor(null), cacheDir)
        )
    }
}
