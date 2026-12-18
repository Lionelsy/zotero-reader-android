package io.github.lionelsy.zoteroreader.data.onedrive

import io.github.lionelsy.zoteroreader.ResourceFileAppStrings
import io.github.lionelsy.zoteroreader.data.db.AttachmentEntity
import io.github.lionelsy.zoteroreader.data.prefs.AppPreferences
import io.github.lionelsy.zoteroreader.domain.NoteImageLocalSourceResult
import kotlinx.coroutines.runBlocking
import okhttp3.OkHttpClient
import okhttp3.mockwebserver.Dispatcher
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.RecordedRequest
import org.junit.After
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.nio.file.Files
import java.security.MessageDigest
import java.util.Base64
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

/**
 * JVM behaviour tests for note image local file confinement.
 *
 * A hostile local mirror or app cache can contain symlinks. Reading an attachment image must stay
 * inside that attachment's own key directory: a symlinked file or a symlinked key directory that
 * resolves into another key's directory must never be returned as Found, and the read-only paths
 * must not delete or rewrite the symlink, the target file or the attachment metadata row.
 */
class NoteImagePathConfinementTest {

    private val strings = ResourceFileAppStrings()

    @get:Rule
    val tempFolder = TemporaryFolder()

    private lateinit var server: MockWebServer
    private lateinit var cacheDir: File
    private lateinit var prefs: AppPreferences
    private lateinit var metadataStore: FakeAttachmentCacheMetadataStore
    private lateinit var tokenCalls: AtomicInteger
    private lateinit var fileManager: OneDriveFileManager

    private val onePixelPng: ByteArray = Base64.getDecoder().decode(
        "iVBORw0KGgoAAAANSUhEUgAAAAEAAAABCAYAAAAfFcSJAAAADUlEQVR42mP8z8BQDwAEhQGAhKmMIQAAAABJRU5ErkJggg=="
    )

    @Before
    fun setUp() {
        server = MockWebServer()
        server.start()
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse =
                MockResponse().setResponseCode(404)
        }
        cacheDir = tempFolder.newFolder("pdf_cache")
        prefs = AppPreferences.createForTesting(strings = strings).apply {
            oneDriveBasePath = "Zotero/storage"
        }
        metadataStore = FakeAttachmentCacheMetadataStore()
        tokenCalls = AtomicInteger()
        fileManager = OneDriveFileManager(
            cacheRootDir = cacheDir,
            metadataStore = metadataStore,
            prefs = prefs,
            authService = FakeOneDriveAuthService(
                tokenProvider = {
                    tokenCalls.incrementAndGet()
                    Result.success("test-access-token")
                }
            ),
            okHttpClient = OkHttpClient.Builder()
                .connectTimeout(5, TimeUnit.SECONDS)
                .readTimeout(10, TimeUnit.SECONDS)
                .build(),
            graphBaseUrl = server.url("/").toString(),
            strings = strings
        )
    }

    @After
    fun tearDown() {
        server.shutdown()
    }

    @Test
    fun directMirrorRejectsSymlinkedKeyDirectoryAndFile(): Unit = runBlocking {
        val maxBytes = 5L * 1024L * 1024L
        val mirrorRoot = tempFolder.newFolder("mirror_symlink")
        prefs.localStorageMirrorPath = mirrorRoot.absolutePath
        val otherKey = "OTHERKEY"
        val otherDir = File(mirrorRoot, otherKey).apply { mkdirs() }
        val otherFile = File(otherDir, "diagram.png").apply { writeBytes(onePixelPng) }

        // A file inside the victim's own key directory is a symlink to another key's file.
        val fileVictimKey = "FILEVIC1"
        val fileVictimDir = File(mirrorRoot, fileVictimKey).apply { mkdirs() }
        val symlinkedFile = File(fileVictimDir, "diagram.png")
        Files.createSymbolicLink(symlinkedFile.toPath(), otherFile.toPath())
        val fileAttachment = imageAttachment(fileVictimKey)
        metadataStore.putAttachment(fileAttachment)

        val fileResult = fileManager.readMirrorImage(fileAttachment, fileVictimKey, maxBytes)
        assertFalse(
            "a file symlink into another key directory must not be Found: $fileResult",
            fileResult is NoteImageLocalSourceResult.Found
        )
        assertTrue("the symlink itself must not be deleted", Files.isSymbolicLink(symlinkedFile.toPath()))
        assertTrue("the target file must not be deleted", otherFile.exists())
        assertArrayEquals(onePixelPng, otherFile.readBytes())
        assertEquals(
            "the attachment metadata row must stay untouched",
            fileAttachment,
            metadataStore.getAttachmentByKey(fileVictimKey)
        )

        // The victim key directory itself is a symlink to another key's directory.
        val dirVictimKey = "DIRVICT1"
        val symlinkedDir = File(mirrorRoot, dirVictimKey)
        Files.createSymbolicLink(symlinkedDir.toPath(), otherDir.toPath())
        val dirAttachment = imageAttachment(dirVictimKey)
        metadataStore.putAttachment(dirAttachment)

        val dirResult = fileManager.readMirrorImage(dirAttachment, dirVictimKey, maxBytes)
        assertFalse(
            "a symlinked key directory must not be Found: $dirResult",
            dirResult is NoteImageLocalSourceResult.Found
        )
        assertTrue("the symlinked key directory must not be deleted", Files.isSymbolicLink(symlinkedDir.toPath()))
        assertTrue("another key's directory and file must not be deleted", otherDir.isDirectory && otherFile.exists())
        assertArrayEquals(onePixelPng, otherFile.readBytes())
        assertEquals(
            "the attachment metadata row must stay untouched",
            dirAttachment,
            metadataStore.getAttachmentByKey(dirVictimKey)
        )

        assertEquals(0, metadataStore.lruQueryCount)
        assertTrue(metadataStore.refreshedItemKeys.isEmpty())
        assertNull(fileManager.lastResolutionSource(fileVictimKey))
        assertNull(fileManager.lastResolutionSource(dirVictimKey))
        assertTrue(fileManager.downloadStates.value.isEmpty())
        assertTrue("no file may be staged into pdf_cache: ${snapshot(cacheDir)}", snapshot(cacheDir).isEmpty())
        assertNoNetworkOrDownload()
    }

    @Test
    fun cachedImageRejectsSymlinkedKeyDirectory(): Unit = runBlocking {
        val maxBytes = 5L * 1024L * 1024L
        val victimKey = "CACHEVIC"
        val otherKey = "OTHERKEY"
        val otherDir = File(cacheDir, otherKey).apply { mkdirs() }
        val otherFile = File(otherDir, "diagram.png").apply { writeBytes(onePixelPng) }
        val linkedKeyDir = File(cacheDir, victimKey)
        Files.createSymbolicLink(linkedKeyDir.toPath(), otherDir.toPath())
        val lexicalCachePath = File(File(cacheDir, victimKey), "diagram.png").absolutePath
        val attachment = imageAttachment(
            key = victimKey,
            localCachePath = lexicalCachePath,
            md5 = md5Hex(onePixelPng)
        )
        metadataStore.putAttachment(attachment)

        val result = fileManager.readCachedImage(attachment, victimKey, maxBytes)

        assertFalse(
            "a symlinked cache key directory must not be Found: $result",
            result is NoteImageLocalSourceResult.Found
        )
        assertTrue("the symlinked key directory must not be deleted", Files.isSymbolicLink(linkedKeyDir.toPath()))
        assertTrue("another key's file must not be deleted", otherFile.exists())
        assertArrayEquals(onePixelPng, otherFile.readBytes())
        assertEquals(
            "the attachment metadata row must stay untouched",
            attachment,
            metadataStore.getAttachmentByKey(victimKey)
        )
        assertEquals(0, metadataStore.lruQueryCount)
        assertTrue(metadataStore.refreshedItemKeys.isEmpty())
        assertNull(fileManager.lastResolutionSource(victimKey))
        assertTrue(fileManager.downloadStates.value.isEmpty())
        assertNoNetworkOrDownload()
    }

    private fun imageAttachment(
        key: String,
        filename: String = "diagram.png",
        contentType: String = "image/png",
        localCachePath: String? = null,
        md5: String? = null,
        isDeleted: Boolean = false
    ): AttachmentEntity = AttachmentEntity(
        key = key,
        parentItemKey = "ITEM0001",
        filename = filename,
        contentType = contentType,
        md5 = md5,
        localCachePath = localCachePath,
        cachedSizeBytes = if (localCachePath != null) onePixelPng.size.toLong() else 0L,
        isDeleted = isDeleted
    )

    private fun assertNoNetworkOrDownload() {
        assertEquals("local note image resolution must not issue any Graph request", 0, server.requestCount)
        assertEquals("local note image resolution must not request a token", 0, tokenCalls.get())
    }

    private fun snapshot(root: File): List<String> = root.walkTopDown()
        .filter { it.isFile }
        .map { it.relativeTo(root).invariantSeparatorsPath }
        .sorted()
        .toList()

    private fun md5Hex(bytes: ByteArray): String =
        MessageDigest.getInstance("MD5").digest(bytes).joinToString("") { "%02x".format(it.toInt() and 0xFF) }
}
