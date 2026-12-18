package io.github.lionelsy.zoteroreader.data.onedrive

import io.github.lionelsy.zoteroreader.ResourceFileAppStrings
import io.github.lionelsy.zoteroreader.data.db.AttachmentEntity
import io.github.lionelsy.zoteroreader.data.prefs.AppPreferences
import kotlinx.coroutines.runBlocking
import okhttp3.OkHttpClient
import okhttp3.mockwebserver.Dispatcher
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.RecordedRequest
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.ByteArrayInputStream
import java.io.File
import java.io.InputStream
import java.util.Base64
import java.util.concurrent.TimeUnit

/**
 * Preconditions for local-only note inline images: the PDF cache/download pipeline must refuse
 * image attachments and deleted rows instead of handing them to Graph or reusing cached bytes.
 *
 * Every case drives the generic OneDrive entry points the reader already uses, so this test
 * compiles against the pre-implementation tree and fails on the current behavior until the image
 * and deletion guards exist.
 */
class NoteImageLocalResolutionPreconditionTest {

    private val strings = ResourceFileAppStrings()

    @get:Rule
    val tempFolder = TemporaryFolder()

    private lateinit var server: MockWebServer
    private lateinit var cacheDir: File
    private lateinit var prefs: AppPreferences
    private lateinit var metadataStore: FakeAttachmentCacheMetadataStore
    private lateinit var fileManager: OneDriveFileManager

    /** A complete 1x1 transparent PNG (signature, IHDR, IDAT, IEND). */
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
        fileManager = OneDriveFileManager(
            cacheRootDir = cacheDir,
            metadataStore = metadataStore,
            prefs = prefs,
            authService = FakeOneDriveAuthService(),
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
    fun imageAttachmentNeverUsesOneDriveDownloadEntries() = runBlocking {
        val image = AttachmentEntity(
            key = "IMGKEY01",
            parentItemKey = "ITEM0001",
            filename = "diagram.png",
            contentType = "image/png"
        )
        metadataStore.putAttachment(image)

        val ensureResult = fileManager.ensureCachedAttachment(image)
        val redownloadResult = fileManager.redownloadAttachment(image)

        assertTrue(
            "ensureCachedAttachment must fail for an image attachment instead of downloading it: $ensureResult",
            ensureResult.isFailure
        )
        assertTrue(
            "redownloadAttachment must fail for an image attachment instead of downloading it: $redownloadResult",
            redownloadResult.isFailure
        )
        assertEquals(
            "note image resolution must never issue a OneDrive Graph request",
            0,
            server.requestCount
        )
    }

    @Test
    fun deletedAttachmentNeverReusesCachedFile() = runBlocking {
        val key = "IMGDEL01"
        val cachedFile = File(File(cacheDir, key).apply { mkdirs() }, "diagram.png").apply {
            writeBytes(onePixelPng)
        }
        val active = AttachmentEntity(
            key = key,
            parentItemKey = "ITEM0001",
            filename = "diagram.png",
            contentType = "image/png",
            localCachePath = cachedFile.absolutePath,
            cachedSizeBytes = cachedFile.length()
        )

        // State 1: the attachment passed by the caller is marked deleted.
        metadataStore.putAttachment(active)
        val deletedAttachment = active.copy(isDeleted = true)
        assertNull(
            "resolveReusableCachedFile must refuse a deleted attachment",
            fileManager.resolveReusableCachedFile(deletedAttachment)
        )
        assertNull(
            "resolveExistingCachedFile must refuse a deleted attachment",
            fileManager.resolveExistingCachedFile(key, deletedAttachment)
        )
        assertTrue(
            "refusing a deleted attachment must not delete the cached file",
            cachedFile.exists()
        )

        // State 2: the metadata row is marked deleted while the caller's entity still looks active.
        metadataStore.putAttachment(active.copy(isDeleted = true))
        assertNull(
            "resolveReusableCachedFile must refuse a metadata row marked deleted",
            fileManager.resolveReusableCachedFile(active)
        )
        assertNull(
            "resolveExistingCachedFile must refuse a metadata row marked deleted",
            fileManager.resolveExistingCachedFile(key, active)
        )
        assertTrue(
            "refusing a deleted metadata row must not delete the cached file",
            cachedFile.exists()
        )
    }

    @Test
    fun localMirrorPdfResolutionRefusesToStageImageAttachmentIntoPdfCache() = runBlocking {
        val key = "IMGMIR01"
        val imageAttachment = AttachmentEntity(
            key = key,
            parentItemKey = "ITEM0001",
            filename = "diagram.png",
            contentType = "image/png"
        )
        metadataStore.putAttachment(imageAttachment)
        prefs.localStorageMirrorPath = "content://test/tree/root"
        fileManager.safDocumentAccess = object : SafMirrorDocumentAccess {
            override suspend fun selectDocument(
                safeKey: String,
                attachment: AttachmentEntity,
                treeUriString: String,
                operation: ActiveOperation?
            ): SafMirrorDocument = SafMirrorDocument(
                docId = "doc-$safeKey",
                displayName = "diagram.png",
                sizeBytes = onePixelPng.size.toLong(),
                lastModified = 1_700_000_000_000L
            )

            override fun openStream(treeUriString: String, document: SafMirrorDocument): InputStream =
                ByteArrayInputStream(onePixelPng)
        }

        val result = fileManager.ensureLocalMirrorAttachment(imageAttachment)

        assertTrue(
            "ensureLocalMirrorAttachment must not stage an image attachment: $result",
            result.isFailure
        )
        val stagedFiles = cacheDir.walkTopDown()
            .filter { it.isFile }
            .map { it.relativeTo(cacheDir).invariantSeparatorsPath }
            .sorted()
            .toList()
        assertTrue(
            "the local mirror resolver must not write image bytes into pdf_cache: $stagedFiles",
            stagedFiles.isEmpty()
        )
        val storedRow = metadataStore.getAttachmentByKey(key)
        assertNotNull("the metadata row must remain after refusing the image attachment", storedRow)
        assertNull(
            "refusing the image attachment must not write localCachePath",
            storedRow?.localCachePath
        )
    }
}
