package io.github.lionelsy.zoteroreader.data.onedrive

import io.github.lionelsy.zoteroreader.R
import io.github.lionelsy.zoteroreader.ResourceFileAppStrings
import io.github.lionelsy.zoteroreader.data.db.AttachmentEntity
import io.github.lionelsy.zoteroreader.data.prefs.AppPreferences
import io.github.lionelsy.zoteroreader.domain.DownloadState
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.runBlocking
import okhttp3.OkHttpClient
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
 * "已离线" truth: a path/state only counts when a real readable file backs it.
 *
 * `isOfflineTruth` is the single predicate used by the ViewModel's IO probe. The manager tests here
 * pin the two state transitions that used to lie: a `Cached` state surviving its file's deletion,
 * and `cancelDownload` doing nothing when no operation was registered.
 */
class OfflineTruthTest {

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

    private fun file(name: String, content: ByteArray = "%PDF-1.7 test".toByteArray()): File =
        tempFolder.newFile(name).apply { writeBytes(content) }

    @Test
    fun probeRejectsNullOrBlankAndAcceptsOnlyReadableNonEmptyFiles() {
        val real = file("ok.pdf")
        val empty = file("empty.pdf", ByteArray(0))
        val missing = File(tempFolder.root, "gone.pdf")

        assertFalse(isOfflineTruth(null))
        assertFalse(isOfflineTruth("  "))
        assertTrue(isOfflineTruth(real.absolutePath))
        assertFalse("a zero-byte file is not a cached PDF", isOfflineTruth(empty.absolutePath))
        assertFalse("a deleted file is not offline", isOfflineTruth(missing.absolutePath))
    }

    @Test
    fun fakeProbeControlsTruthSoUiCanBeTestedWithoutFilesystem() {
        val probe = LocalCacheFileProbe { path -> path == "/cache/ATT1/Paper.pdf" }
        assertTrue(isOfflineTruth("/cache/ATT1/Paper.pdf", probe))
        assertFalse(isOfflineTruth("/cache/ATT1/Deleted.pdf", probe))
        assertFalse(isOfflineTruth(null, probe))
    }

    @Test
    fun deletedMirrorFileDropsCachedState_andCancelClearsStateWithoutActiveOperation() = runBlocking {
        val cacheDir = tempFolder.newFolder("pdf_cache")
        val mirrorDir = tempFolder.newFolder("mirror")
        val key = "MIRROR01"
        val mirrorFile = File(mirrorDir, "$key/Paper.pdf").apply {
            parentFile?.mkdirs()
            writeBytes("%PDF-1.7 mirror".toByteArray())
        }
        val prefs = AppPreferences.createForTesting(strings = strings).apply {
            localStorageMirrorPath = mirrorDir.absolutePath
        }
        val metadata = FakeAttachmentCacheMetadataStore()
        val attachment = AttachmentEntity(
            key = key,
            parentItemKey = "ITEM1",
            filename = "Paper.pdf",
            contentType = "application/pdf"
        )
        metadata.putAttachment(attachment)
        val manager = OneDriveFileManager(
            cacheRootDir = cacheDir,
            metadataStore = metadata,
            prefs = prefs,
            authService = FakeOneDriveAuthService(),
            okHttpClient = OkHttpClient(),
            graphBaseUrl = server.url("/").toString(),
            strings = strings
        )

        val resolved = manager.ensureLocalMirrorAttachment(attachment)
        assertTrue(resolved.isSuccess)
        assertEquals(mirrorFile.absolutePath, resolved.getOrNull()?.absolutePath)
        assertTrue(manager.downloadStates.value[key] is DownloadState.Cached)
        assertEquals("mirror-only resolution must never call Graph", 0, server.requestCount)

        assertTrue(mirrorFile.delete())
        manager.dropUnreadableCachedStates()
        assertNull(
            "a Cached state whose file disappeared must be dropped",
            manager.downloadStates.value[key]
        )

        // A second resolution fails on the missing mirror but still performs no network request.
        val failed = manager.ensureLocalMirrorAttachment(attachment)
        assertTrue(failed.isFailure)
        assertTrue(failed.exceptionOrNull() is LocalMirrorAttachmentMissingException)
        assertEquals(0, server.requestCount)

        // cancelDownload with no active operation must still clear any published state.
        manager.cancelDownload(key)
        assertNull(manager.downloadStates.value[key])
    }

    @Test
    fun mirrorOnlyResolutionWithMissingAttachmentFailsWithoutGraph() = runBlocking {
        val cacheDir = tempFolder.newFolder("pdf_cache2")
        val mirrorDir = tempFolder.newFolder("mirror2")
        File(mirrorDir, "MISSING1").mkdirs()
        val prefs = AppPreferences.createForTesting(strings = strings).apply {
            localStorageMirrorPath = mirrorDir.absolutePath
        }
        val metadata = FakeAttachmentCacheMetadataStore().apply {
            putAttachment(
                AttachmentEntity(
                    key = "MISSING1",
                    parentItemKey = "ITEM1",
                    filename = "NotThere.pdf",
                    contentType = "application/pdf"
                )
            )
        }
        val manager = OneDriveFileManager(
            cacheRootDir = cacheDir,
            metadataStore = metadata,
            prefs = prefs,
            authService = FakeOneDriveAuthService(),
            okHttpClient = OkHttpClient(),
            graphBaseUrl = server.url("/").toString(),
            strings = strings
        )
        val result = manager.ensureLocalMirrorAttachment(
            AttachmentEntity(
                key = "MISSING1",
                parentItemKey = "ITEM1",
                filename = "NotThere.pdf",
                contentType = "application/pdf"
            )
        )
        assertTrue(result.isFailure)
        assertEquals(0, server.requestCount)
        assertTrue(
            "a folder-only setup must never fall through to a Graph download",
            result.exceptionOrNull() is LocalMirrorAttachmentMissingException
        )
    }

    @Test
    fun mirrorHitViaEnsureCachedAttachmentIsMarkedMirrored() = runBlocking {
        val cacheDir = tempFolder.newFolder("pdf_cache3")
        val mirrorDir = tempFolder.newFolder("mirror3")
        val key = "MIRROR02"
        File(mirrorDir, "$key/Paper.pdf").apply {
            parentFile?.mkdirs()
            writeBytes("%PDF-1.7".toByteArray())
        }
        val prefs = AppPreferences.createForTesting(strings = strings).apply {
            localStorageMirrorPath = mirrorDir.absolutePath
        }
        val metadata = FakeAttachmentCacheMetadataStore().apply {
            putAttachment(
                AttachmentEntity(
                    key = key,
                    parentItemKey = "ITEM1",
                    filename = "Paper.pdf",
                    contentType = "application/pdf"
                )
            )
        }
        val manager = OneDriveFileManager(
            cacheRootDir = cacheDir,
            metadataStore = metadata,
            prefs = prefs,
            authService = FakeOneDriveAuthService(),
            okHttpClient = OkHttpClient(),
            graphBaseUrl = server.url("/").toString(),
            strings = strings
        )
        val result = manager.ensureCachedAttachment(
            AttachmentEntity(
                key = key,
                parentItemKey = "ITEM1",
                filename = "Paper.pdf",
                contentType = "application/pdf"
            )
        )
        assertTrue(result.isSuccess)
        assertEquals(AttachmentResolutionSource.MIRROR, manager.lastResolutionSource(key))
        assertEquals(0, server.requestCount)
    }

    @Test
    fun dropCachedStatesUsesScannedStatesWithoutReprobingTheFile() = runBlocking {
        val cacheDir = tempFolder.newFolder("pdf_cache4")
        val mirrorDir = tempFolder.newFolder("mirror4")
        val key = "MIRROR03"
        val mirrorFile = File(mirrorDir, "$key/Paper.pdf").apply {
            parentFile?.mkdirs()
            writeBytes("%PDF-1.7 mirror".toByteArray())
        }
        val prefs = AppPreferences.createForTesting(strings = strings).apply {
            localStorageMirrorPath = mirrorDir.absolutePath
        }
        val metadata = FakeAttachmentCacheMetadataStore()
        val attachment = AttachmentEntity(
            key = key,
            parentItemKey = "ITEM1",
            filename = "Paper.pdf",
            contentType = "application/pdf"
        )
        metadata.putAttachment(attachment)
        val manager = OneDriveFileManager(
            cacheRootDir = cacheDir,
            metadataStore = metadata,
            prefs = prefs,
            authService = FakeOneDriveAuthService(),
            okHttpClient = OkHttpClient(),
            graphBaseUrl = server.url("/").toString(),
            strings = strings
        )

        val resolved = manager.ensureLocalMirrorAttachment(attachment)
        assertTrue(resolved.isSuccess)
        assertEquals(0, server.requestCount)
        val firstState = manager.downloadStates.value[key] as DownloadState.Cached
        assertTrue(mirrorFile.isFile && mirrorFile.canRead() && mirrorFile.length() > 0L)
        assertEquals(mirrorFile.absolutePath, firstState.localFile.absolutePath)

        manager.dropCachedStates(listOf(firstState))
        assertNull(
            "a scanned unreadable state must be dropped without re-probing the readable file",
            manager.downloadStates.value[key]
        )

        val resolvedAgain = manager.ensureLocalMirrorAttachment(attachment)
        assertTrue(resolvedAgain.isSuccess)
        assertEquals(0, server.requestCount)
        val secondState = manager.downloadStates.value[key] as DownloadState.Cached

        manager.dropCachedStates(emptyList())
        assertTrue(manager.downloadStates.value[key] is DownloadState.Cached)
        assertTrue(manager.downloadStates.value[key] === secondState)

        manager.dropCachedStates(
            listOf(DownloadState.Cached("OTHER", File("/nonexistent"), 1L))
        )
        assertTrue(manager.downloadStates.value[key] is DownloadState.Cached)
        assertTrue(manager.downloadStates.value[key] === secondState)
    }
}
