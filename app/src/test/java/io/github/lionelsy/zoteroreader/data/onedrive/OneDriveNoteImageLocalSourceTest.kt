package io.github.lionelsy.zoteroreader.data.onedrive

import io.github.lionelsy.zoteroreader.ResourceFileAppStrings
import io.github.lionelsy.zoteroreader.data.db.AttachmentEntity
import io.github.lionelsy.zoteroreader.data.notes.NoteImageLocalResolver
import io.github.lionelsy.zoteroreader.data.prefs.AppPreferences
import io.github.lionelsy.zoteroreader.domain.NoteImageAttachmentMetadataSource
import io.github.lionelsy.zoteroreader.domain.NoteImageLimits
import io.github.lionelsy.zoteroreader.domain.NoteImageLocalResult
import io.github.lionelsy.zoteroreader.domain.NoteImageLocalSource
import io.github.lionelsy.zoteroreader.domain.NoteImageLocalSourceFailure
import io.github.lionelsy.zoteroreader.domain.NoteImageLocalSourceResult
import io.github.lionelsy.zoteroreader.domain.NoteImageMime
import io.github.lionelsy.zoteroreader.domain.NoteImageUnavailableReason
import io.github.lionelsy.zoteroreader.ui.detail.noteImageRenderFingerprint
import kotlinx.coroutines.Dispatchers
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
import java.io.ByteArrayInputStream
import java.io.File
import java.io.IOException
import java.io.InputStream
import java.security.MessageDigest
import java.util.Base64
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

/**
 * Local-only file source behavior of [OneDriveFileManager] for note images.
 *
 * Covers direct-folder mirrors, SAF tree mirrors (through the injected document-access seam),
 * app-cache reuse, path/key/name safety, deletion and cache-wipe consistency, and the strict
 * guarantee that none of these paths request a token or touch Graph.
 */
class OneDriveNoteImageLocalSourceTest {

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

    // -----------------------------------------------------------------------------------------
    // Direct local folder mirror
    // -----------------------------------------------------------------------------------------

    @Test
    fun directMirrorReturnsBytesWithoutTouchingCacheMetadataOrNetwork(): Unit = runBlocking {
        val key = "DIRIMG01"
        val mirrorRoot = tempFolder.newFolder("mirror")
        prefs.localStorageMirrorPath = mirrorRoot.absolutePath
        val mirrorFile = File(File(mirrorRoot, key).apply { mkdirs() }, "diagram.png").apply {
            writeBytes(onePixelPng)
        }
        val attachment = imageAttachment(key)
        metadataStore.putAttachment(attachment)

        val result = fileManager.readMirrorImage(attachment, key, 5L * 1024L * 1024L)

        assertFound(result, NoteImageLocalSource.DIRECT_MIRROR, onePixelPng)
        assertTrue(mirrorFile.exists())
        assertArrayEquals(onePixelPng, mirrorFile.readBytes())
        assertTrue("no file may be staged into pdf_cache: ${snapshot(cacheDir)}", snapshot(cacheDir).isEmpty())
        assertEquals("metadata row must stay untouched", attachment, metadataStore.getAttachmentByKey(key))
        assertTrue(metadataStore.refreshedItemKeys.isEmpty())
        assertEquals(0, metadataStore.lruQueryCount)
        assertNull(fileManager.lastResolutionSource(key))
        assertTrue(fileManager.downloadStates.value.isEmpty())
        assertNoNetworkOrDownload()
    }

    @Test
    fun directMirrorMissingUnavailableAndTraversalCasesReturnTypedResults(): Unit = runBlocking {
        val key = "TRAVIMG1"

        val missingRoot = File(tempFolder.root, "no_such_mirror")
        prefs.localStorageMirrorPath = missingRoot.absolutePath
        val attachment = imageAttachment(key)
        metadataStore.putAttachment(attachment)
        assertUnavailableSource(
            fileManager.readMirrorImage(attachment, key, 5L * 1024L * 1024L),
            NoteImageLocalSource.DIRECT_MIRROR,
            NoteImageLocalSourceFailure.FOLDER_UNAVAILABLE
        )

        val rootFile = tempFolder.newFile("mirror_is_a_file")
        prefs.localStorageMirrorPath = rootFile.absolutePath
        assertUnavailableSource(
            fileManager.readMirrorImage(attachment, key, 5L * 1024L * 1024L),
            NoteImageLocalSource.DIRECT_MIRROR,
            NoteImageLocalSourceFailure.FOLDER_UNAVAILABLE
        )

        val mirrorRoot = tempFolder.newFolder("mirror_present")
        prefs.localStorageMirrorPath = mirrorRoot.absolutePath
        File(mirrorRoot, key).mkdirs()
        assertMissing(
            fileManager.readMirrorImage(attachment, key, 5L * 1024L * 1024L)
        )

        val outsideFile = File(mirrorRoot.parentFile, "outside.png").apply { writeBytes(onePixelPng) }
        val traversalAttachment = imageAttachment(key, filename = "../outside.png")
        metadataStore.putAttachment(traversalAttachment)
        assertMissing(
            fileManager.readMirrorImage(traversalAttachment, key, 5L * 1024L * 1024L)
        )
        assertTrue("the traversal target must remain untouched", outsideFile.exists())

        val slashAttachment = imageAttachment(key, filename = "nested/diagram.png")
        val nestedDir = File(File(mirrorRoot, key), "nested").apply { mkdirs() }
        File(nestedDir, "diagram.png").writeBytes(onePixelPng)
        assertMissing(
            fileManager.readMirrorImage(slashAttachment, key, 5L * 1024L * 1024L)
        )

        val invalidKeyAttachment = imageAttachment("../TRAV", filename = "diagram.png")
        val escapedKeyDir = File(mirrorRoot.parentFile, "TRAV").apply { mkdirs() }
        File(escapedKeyDir, "diagram.png").writeBytes(onePixelPng)
        assertMissing(
            fileManager.readMirrorImage(invalidKeyAttachment, "../TRAV", 5L * 1024L * 1024L)
        )
        assertTrue(File(escapedKeyDir, "diagram.png").exists())

        File(File(mirrorRoot, key).apply { mkdirs() }, "diagram.png").writeBytes(ByteArray(0))
        metadataStore.putAttachment(attachment)
        assertMissing(
            fileManager.readMirrorImage(attachment, key, 5L * 1024L * 1024L)
        )

        val caseKey = "CASEKEY1"
        val caseAttachment = imageAttachment(caseKey)
        metadataStore.putAttachment(caseAttachment)
        val caseFile = File(File(mirrorRoot, caseKey).apply { mkdirs() }, "Diagram.PNG")
        caseFile.writeBytes(onePixelPng)
        assertFound(
            fileManager.readMirrorImage(caseAttachment, caseKey, 5L * 1024L * 1024L),
            NoteImageLocalSource.DIRECT_MIRROR,
            onePixelPng
        )
        assertNoNetworkOrDownload()
    }

    // -----------------------------------------------------------------------------------------
    // SAF tree mirror
    // -----------------------------------------------------------------------------------------

    @Test
    fun safMirrorStreamsBytesDirectlyWithoutStagingOrCacheMetadata(): Unit = runBlocking {
        prefs.localStorageMirrorPath = "content://test/tree/root"
        val key = "SAFIMG01"
        val attachment = imageAttachment(key)
        metadataStore.putAttachment(attachment)
        val selects = AtomicInteger()
        val opens = AtomicInteger()
        fileManager.safDocumentAccess = fakeSafAccess(
            bytes = onePixelPng,
            documentSize = onePixelPng.size.toLong(),
            onSelect = { selects.incrementAndGet() },
            onOpen = { opens.incrementAndGet() }
        )

        val result = fileManager.readMirrorImage(attachment, key, onePixelPng.size.toLong())

        assertFound(result, NoteImageLocalSource.SAF_MIRROR, onePixelPng)
        assertEquals(1, selects.get())
        assertEquals(1, opens.get())
        assertTrue("SAF image reads must not stage into pdf_cache: ${snapshot(cacheDir)}", snapshot(cacheDir).isEmpty())
        assertEquals("metadata row must stay untouched", attachment, metadataStore.getAttachmentByKey(key))
        assertTrue(metadataStore.refreshedItemKeys.isEmpty())
        assertEquals(0, metadataStore.lruQueryCount)
        assertNull(fileManager.lastResolutionSource(key))
        assertTrue(fileManager.downloadStates.value.isEmpty())
        assertNoNetworkOrDownload()
    }

    @Test
    fun safMirrorFailuresMapToTypedResultsAndRespectBounds(): Unit = runBlocking {
        prefs.localStorageMirrorPath = "content://test/tree/root"
        val key = "SAFERR01"
        val attachment = imageAttachment(key)
        metadataStore.putAttachment(attachment)
        val maxBytes = 1024L

        val unavailableAccess = fakeSafAccess(
            bytes = onePixelPng,
            available = false,
            onSelect = {},
            onOpen = {}
        )
        fileManager.safDocumentAccess = unavailableAccess
        assertUnavailableSource(
            fileManager.readMirrorImage(attachment, key, maxBytes),
            NoteImageLocalSource.SAF_MIRROR,
            NoteImageLocalSourceFailure.SAF_UNAVAILABLE
        )

        var opens = 0
        fileManager.safDocumentAccess = fakeSafAccess(
            bytes = onePixelPng,
            returnMissing = true,
            onOpen = { opens++ }
        )
        assertTrue(fileManager.readMirrorImage(attachment, key, maxBytes) is NoteImageLocalSourceResult.Missing)
        assertEquals(0, opens)

        val selectFailureCases = listOf(
            LocalMirrorPermissionRevokedException("root", strings) to NoteImageLocalSourceFailure.SAF_PERMISSION_REVOKED,
            LocalMirrorUnavailableException("content://test/tree/root", strings) to NoteImageLocalSourceFailure.SAF_UNAVAILABLE,
            LocalMirrorMatchException(
                reason = AttachmentMatchFailureReason.WRONG_NAME_ONLY,
                candidateNames = listOf("other.png"),
                isPdf = false,
                strings = strings
            ) to NoteImageLocalSourceFailure.MATCH_REFUSED,
            IOException("provider failure") to NoteImageLocalSourceFailure.SAF_UNAVAILABLE
        )
        for ((failure, expected) in selectFailureCases) {
            fileManager.safDocumentAccess = fakeSafAccess(selectFailure = failure)
            assertUnavailableSource(fileManager.readMirrorImage(attachment, key, maxBytes), NoteImageLocalSource.SAF_MIRROR, expected)
        }

        opens = 0
        fileManager.safDocumentAccess = fakeSafAccess(
            bytes = onePixelPng,
            documentSize = maxBytes + 1L,
            onOpen = { opens++ }
        )
        assertUnavailableSource(
            fileManager.readMirrorImage(attachment, key, maxBytes),
            NoteImageLocalSource.SAF_MIRROR,
            NoteImageLocalSourceFailure.TOO_LARGE
        )
        assertEquals("announced oversized document must fail before opening the stream", 0, opens)

        opens = 0
        fileManager.safDocumentAccess = fakeSafAccess(
            bytes = ByteArray(maxBytes.toInt() + 1) { 0x41 },
            documentSize = 0L,
            onOpen = { opens++ }
        )
        assertUnavailableSource(
            fileManager.readMirrorImage(attachment, key, maxBytes),
            NoteImageLocalSource.SAF_MIRROR,
            NoteImageLocalSourceFailure.TOO_LARGE
        )
        assertEquals(1, opens)

        fileManager.safDocumentAccess = fakeSafAccess(
            bytes = onePixelPng,
            openFailure = IOException("stream failed")
        )
        assertUnavailableSource(
            fileManager.readMirrorImage(attachment, key, maxBytes),
            NoteImageLocalSource.SAF_MIRROR,
            NoteImageLocalSourceFailure.FILE_UNREADABLE
        )

        fileManager.safDocumentAccess = fakeSafAccess(bytes = ByteArray(0), documentSize = 0L)
        assertUnavailableSource(
            fileManager.readMirrorImage(attachment, key, maxBytes),
            NoteImageLocalSource.SAF_MIRROR,
            NoteImageLocalSourceFailure.FILE_UNREADABLE
        )

        assertTrue(snapshot(cacheDir).isEmpty())
        assertEquals(attachment, metadataStore.getAttachmentByKey(key))
        assertNoNetworkOrDownload()
    }

    // -----------------------------------------------------------------------------------------
    // App cache images
    // -----------------------------------------------------------------------------------------

    @Test
    fun cachedImageReadsVerifiedCopyWithoutDeletingSiblingsOrWritingMetadata(): Unit = runBlocking {
        val key = "CACHEIMG"
        val cachedFile = File(File(cacheDir, key).apply { mkdirs() }, "diagram.png").apply {
            writeBytes(onePixelPng)
        }
        val wrongSibling = File(File(cacheDir, key), "wrong.png").apply { writeBytes(onePixelPng) }
        val otherKeyFile = File(File(cacheDir, "OTHERKEY").apply { mkdirs() }, "diagram.png").apply {
            writeBytes(onePixelPng)
        }
        val attachment = imageAttachment(
            key = key,
            localCachePath = cachedFile.absolutePath,
            md5 = md5Hex(onePixelPng)
        )
        metadataStore.putAttachment(attachment)

        val result = fileManager.readCachedImage(attachment, key, 5L * 1024L * 1024L)

        assertFound(result, NoteImageLocalSource.APP_CACHE, onePixelPng)
        assertTrue(cachedFile.exists())
        assertTrue(wrongSibling.exists())
        assertTrue(otherKeyFile.exists())
        assertEquals("metadata row must stay untouched", attachment, metadataStore.getAttachmentByKey(key))
        assertTrue(metadataStore.refreshedItemKeys.isEmpty())
        assertEquals(0, metadataStore.lruQueryCount)
        assertNull(fileManager.lastResolutionSource(key))
        assertTrue(fileManager.downloadStates.value.isEmpty())
        assertNoNetworkOrDownload()

        val defaultKey = "DEFIMG01"
        val defaultFile = File(File(cacheDir, defaultKey).apply { mkdirs() }, "diagram.png").apply {
            writeBytes(onePixelPng)
        }
        val defaultAttachment = imageAttachment(defaultKey)
        metadataStore.putAttachment(defaultAttachment)
        assertFound(
            fileManager.readCachedImage(defaultAttachment, defaultKey, 5L * 1024L * 1024L),
            NoteImageLocalSource.APP_CACHE,
            onePixelPng
        )
        assertTrue(defaultFile.exists())
        assertNoNetworkOrDownload()
    }

    @Test
    fun cachedImageRefusesDeletedMissingRowsAndDeletedEntities(): Unit = runBlocking {
        val key = "DELIMG01"
        val cachedFile = File(File(cacheDir, key).apply { mkdirs() }, "diagram.png").apply {
            writeBytes(onePixelPng)
        }
        val attachment = imageAttachment(key, localCachePath = cachedFile.absolutePath)
        val maxBytes = 5L * 1024L * 1024L

        metadataStore.attachments.remove(key)
        assertTrue(fileManager.readCachedImage(attachment, key, maxBytes) is NoteImageLocalSourceResult.Missing)
        assertTrue(cachedFile.exists())

        metadataStore.putAttachment(attachment)
        val deletedAttachment = attachment.copy(isDeleted = true)
        assertTrue(fileManager.readCachedImage(deletedAttachment, key, maxBytes) is NoteImageLocalSourceResult.Missing)
        assertTrue(cachedFile.exists())

        val deletedRow = attachment.copy(isDeleted = true)
        metadataStore.putAttachment(deletedRow)
        assertTrue(fileManager.readCachedImage(attachment, key, maxBytes) is NoteImageLocalSourceResult.Missing)
        assertTrue(cachedFile.exists())

        val mirrorRoot = tempFolder.newFolder("mirror_deleted")
        prefs.localStorageMirrorPath = mirrorRoot.absolutePath
        val mirrorFile = File(File(mirrorRoot, key).apply { mkdirs() }, "diagram.png").apply {
            writeBytes(onePixelPng)
        }
        assertTrue(fileManager.readMirrorImage(attachment, key, maxBytes) is NoteImageLocalSourceResult.Missing)
        metadataStore.attachments.remove(key)
        prefs.localStorageMirrorPath = mirrorRoot.absolutePath
        assertTrue(fileManager.readMirrorImage(attachment, key, maxBytes) is NoteImageLocalSourceResult.Missing)
        assertTrue(mirrorFile.exists())
        assertTrue(cachedFile.exists())
        assertNoNetworkOrDownload()
    }

    @Test
    fun cachedImageRejectsUnsafePathsWrongNamesAndKeepsFilesAndMetadata(): Unit = runBlocking {
        val key = "SAFEIMG1"
        val maxBytes = 5L * 1024L * 1024L

        val outsideFile = tempFolder.newFile("outside.png").apply { writeBytes(onePixelPng) }
        val outsideAttachment = imageAttachment(key, localCachePath = outsideFile.absolutePath)
        metadataStore.putAttachment(outsideAttachment)
        assertTrue(fileManager.readCachedImage(outsideAttachment, key, maxBytes) is NoteImageLocalSourceResult.Missing)
        assertTrue(outsideFile.exists())
        assertEquals(outsideAttachment, metadataStore.getAttachmentByKey(key))

        val otherKeyFile = File(File(cacheDir, "OTHERKEY").apply { mkdirs() }, "diagram.png").apply {
            writeBytes(onePixelPng)
        }
        val crossKeyAttachment = imageAttachment(key, localCachePath = otherKeyFile.absolutePath)
        metadataStore.putAttachment(crossKeyAttachment)
        assertTrue(fileManager.readCachedImage(crossKeyAttachment, key, maxBytes) is NoteImageLocalSourceResult.Missing)
        assertTrue("another key's file must not be deleted", otherKeyFile.exists())
        assertEquals(
            "cross-key refusal must not clear the metadata row",
            crossKeyAttachment,
            metadataStore.getAttachmentByKey(key)
        )

        val wrongFile = File(File(cacheDir, key).apply { mkdirs() }, "unrelated.png").apply {
            writeBytes(onePixelPng)
        }
        val wrongNameAttachment = imageAttachment(key, localCachePath = wrongFile.absolutePath)
        metadataStore.putAttachment(wrongNameAttachment)
        assertTrue(fileManager.readCachedImage(wrongNameAttachment, key, maxBytes) is NoteImageLocalSourceResult.Missing)
        assertTrue("wrong-name refusal must not delete the file", wrongFile.exists())
        assertEquals(
            "wrong-name refusal must not clear the metadata row",
            wrongNameAttachment,
            metadataStore.getAttachmentByKey(key)
        )
        assertTrue(metadataStore.refreshedItemKeys.isEmpty())

        val hiddenFile = File(File(cacheDir, key), ".diagram.png").apply { writeBytes(onePixelPng) }
        val hiddenAttachment = imageAttachment(key, localCachePath = hiddenFile.absolutePath)
        metadataStore.putAttachment(hiddenAttachment)
        assertTrue(fileManager.readCachedImage(hiddenAttachment, key, maxBytes) is NoteImageLocalSourceResult.Missing)
        assertTrue(hiddenFile.exists())
        val partFile = File(File(cacheDir, key), "diagram.png.part").apply { writeBytes(onePixelPng) }
        val partAttachment = imageAttachment(key, localCachePath = partFile.absolutePath)
        metadataStore.putAttachment(partAttachment)
        assertTrue(fileManager.readCachedImage(partAttachment, key, maxBytes) is NoteImageLocalSourceResult.Missing)
        assertTrue(partFile.exists())

        val victimFile = File(cacheDir, "victim.png").apply { writeBytes(onePixelPng) }
        val traversalAttachment = imageAttachment(key, filename = "../../victim.png")
        metadataStore.putAttachment(traversalAttachment)
        assertTrue(fileManager.readCachedImage(traversalAttachment, key, maxBytes) is NoteImageLocalSourceResult.Missing)
        assertTrue(victimFile.exists())

        val invalidKeyAttachment = imageAttachment("../KEY", localCachePath = victimFile.absolutePath)
        metadataStore.putAttachment(invalidKeyAttachment)
        assertMissing(
            fileManager.readCachedImage(invalidKeyAttachment, "../KEY", maxBytes)
        )
        assertTrue(victimFile.exists())
        assertNoNetworkOrDownload()
    }

    @Test
    fun cachedImageEnforcesSizeMd5AndReturnsTypedFailureReasons(): Unit = runBlocking {
        val key = "LIMIMG01"
        val cachedFile = File(File(cacheDir, key).apply { mkdirs() }, "diagram.png").apply {
            writeBytes(onePixelPng)
        }
        val attachment = imageAttachment(key, localCachePath = cachedFile.absolutePath)
        metadataStore.putAttachment(attachment)

        assertUnavailableSource(
            fileManager.readCachedImage(attachment, key, onePixelPng.size - 1L),
            NoteImageLocalSource.APP_CACHE,
            NoteImageLocalSourceFailure.TOO_LARGE
        )
        assertTrue(cachedFile.exists())

        val badMd5Attachment = attachment.copy(md5 = "0".repeat(32))
        metadataStore.putAttachment(badMd5Attachment)
        assertUnavailableSource(
            fileManager.readCachedImage(badMd5Attachment, key, 5L * 1024L * 1024L),
            NoteImageLocalSource.APP_CACHE,
            NoteImageLocalSourceFailure.CACHE_UNVERIFIED
        )
        assertTrue("MD5 mismatch must not delete the cached file", cachedFile.exists())
        assertEquals(badMd5Attachment, metadataStore.getAttachmentByKey(key))

        val invalidMd5Attachment = attachment.copy(md5 = "not-a-valid-md5")
        metadataStore.putAttachment(invalidMd5Attachment)
        assertFound(
            fileManager.readCachedImage(invalidMd5Attachment, key, 5L * 1024L * 1024L),
            NoteImageLocalSource.APP_CACHE,
            onePixelPng
        )

        val blankNameAttachment = attachment.copy(filename = "   ")
        metadataStore.putAttachment(blankNameAttachment)
        assertMissing(
            fileManager.readCachedImage(blankNameAttachment, key, 5L * 1024L * 1024L)
        )

        val dirKey = "DIRCACHE"
        val dirCandidate = File(File(cacheDir, dirKey).apply { mkdirs() }, "diagram.png").apply { mkdirs() }
        val dirAttachment = imageAttachment(dirKey, localCachePath = dirCandidate.absolutePath)
        metadataStore.putAttachment(dirAttachment)
        assertMissing(
            fileManager.readCachedImage(dirAttachment, dirKey, 5L * 1024L * 1024L)
        )
        assertTrue(dirCandidate.isDirectory)
        assertNoNetworkOrDownload()
    }

    // -----------------------------------------------------------------------------------------
    // Clear / delete consistency and end-to-end resolver use
    // -----------------------------------------------------------------------------------------

    @Test
    fun clearAndDeleteConsistencyBlocksReadsAndReturnsMissingAfterWipe(): Unit = runBlocking {
        val key = "CLEARIMG"
        val maxBytes = 5L * 1024L * 1024L
        val mirrorRoot = tempFolder.newFolder("mirror_clear")
        prefs.localStorageMirrorPath = mirrorRoot.absolutePath
        val mirrorFile = File(File(mirrorRoot, key).apply { mkdirs() }, "diagram.png").apply {
            writeBytes(onePixelPng)
        }
        val cachedFile = File(File(cacheDir, key).apply { mkdirs() }, "diagram.png").apply {
            writeBytes(onePixelPng)
        }
        val attachment = imageAttachment(key, localCachePath = cachedFile.absolutePath)
        metadataStore.putAttachment(attachment)

        fileManager.beginClear()
        try {
            assertUnavailableSource(
                fileManager.readMirrorImage(attachment, key, maxBytes),
                NoteImageLocalSource.DIRECT_MIRROR,
                NoteImageLocalSourceFailure.BUSY
            )
            assertUnavailableSource(
                fileManager.readCachedImage(attachment, key, maxBytes),
                NoteImageLocalSource.APP_CACHE,
                NoteImageLocalSourceFailure.BUSY
            )
        } finally {
            fileManager.endClear()
        }
        assertTrue(mirrorFile.exists())
        assertTrue(cachedFile.exists())
        assertFound(fileManager.readCachedImage(attachment, key, maxBytes), NoteImageLocalSource.APP_CACHE, onePixelPng)

        val cacheManager = PdfCacheManager(
            cacheRootDir = cacheDir,
            metadataStore = metadataStore,
            prefs = prefs,
            fileService = fileManager,
            strings = strings
        ).apply {
            ioDispatcher = Dispatchers.Unconfined
        }
        cacheManager.clearAllCache()
        assertFalse("the cache wipe must remove cached image bytes", cachedFile.exists())
        assertTrue("the local mirror is not pdf_cache's business", mirrorFile.exists())
        assertTrue(fileManager.readCachedImage(attachment, key, maxBytes) is NoteImageLocalSourceResult.Missing)
        assertNull(metadataStore.getAttachmentByKey(key)?.localCachePath)
        assertNoNetworkOrDownload()
    }

    @Test
    fun resolverUsesManagerSeamForLocalOnlyImageResolution(): Unit = runBlocking {
        val key = "E2EIMG01"
        val mirrorRoot = tempFolder.newFolder("mirror_e2e")
        prefs.localStorageMirrorPath = mirrorRoot.absolutePath
        File(File(mirrorRoot, key).apply { mkdirs() }, "diagram.png").writeBytes(onePixelPng)
        val mirrorAttachment = imageAttachment(key)
        val metadataSource = object : NoteImageAttachmentMetadataSource {
            override suspend fun loadAttachments(keys: List<String>): List<AttachmentEntity> =
                keys.mapNotNull { metadataStore.getAttachmentByKey(it) }
        }
        metadataStore.putAttachment(mirrorAttachment)
        val resolver = NoteImageLocalResolver(
            loadAttachments = metadataSource,
            localFiles = fileManager,
            limits = NoteImageLimits(),
            ioDispatcher = Dispatchers.Unconfined
        )

        val results = resolver.resolve(listOf(key, "MISSING1", "../bad"))

        val available = results.getValue(key) as NoteImageLocalResult.Available
        assertEquals(NoteImageLocalSource.DIRECT_MIRROR, available.source)
        assertEquals(NoteImageMime.PNG, available.mimeType)
        assertEquals(1, available.width)
        assertEquals(1, available.height)
        assertArrayEquals(onePixelPng, available.bytes)
        assertEquals(
            NoteImageUnavailableReason.MISSING_ATTACHMENT,
            (results.getValue("MISSING1") as NoteImageLocalResult.Unavailable).reason
        )
        assertEquals(
            NoteImageUnavailableReason.INVALID_KEY,
            (results.getValue("../bad") as NoteImageLocalResult.Unavailable).reason
        )
        assertTrue(snapshot(cacheDir).isEmpty())
        assertEquals(mirrorAttachment, metadataStore.getAttachmentByKey(key))

        val cacheKey = "E2ECACH1"
        val cacheFile = File(File(cacheDir, cacheKey).apply { mkdirs() }, "diagram.png").apply {
            writeBytes(onePixelPng)
        }
        val cacheAttachment = imageAttachment(cacheKey, localCachePath = cacheFile.absolutePath)
        metadataStore.putAttachment(cacheAttachment)
        prefs.localStorageMirrorPath = File(tempFolder.root, "gone_mirror").absolutePath
        val cacheResult = resolver.resolveOne(cacheKey) as NoteImageLocalResult.Available
        assertEquals(NoteImageLocalSource.APP_CACHE, cacheResult.source)
        assertArrayEquals(onePixelPng, cacheResult.bytes)
        assertNoNetworkOrDownload()
    }

    @Test
    fun imageAttachmentsAreRefusedByAllPdfReaderAndPrefetchEntries(): Unit = runBlocking {
        val key = "PDFENTRY1"
        val mirrorRoot = tempFolder.newFolder("mirror_guard")
        prefs.localStorageMirrorPath = mirrorRoot.absolutePath
        val mirrorFile = File(File(mirrorRoot, key).apply { mkdirs() }, "diagram.png").apply {
            writeBytes(onePixelPng)
        }
        val attachment = imageAttachment(key)
        metadataStore.putAttachment(attachment)

        val readerResult = fileManager.ensureCachedAttachmentForReader(attachment)
        val prefetchResult = fileManager.ensureCachedForPrefetch(attachment, emptySet())
        val localPrefetchResult = fileManager.ensureLocalMirrorForPrefetch(attachment, emptySet())

        assertTrue("reader entry must refuse image attachments: $readerResult", readerResult.isFailure)
        assertTrue("prefetch entry must refuse image attachments: $prefetchResult", prefetchResult.isFailure)
        assertTrue(
            "local prefetch entry must refuse image attachments: $localPrefetchResult",
            localPrefetchResult.isFailure
        )
        assertTrue("no file may be staged into pdf_cache: ${snapshot(cacheDir)}", snapshot(cacheDir).isEmpty())
        assertTrue(mirrorFile.exists())
        assertEquals(attachment, metadataStore.getAttachmentByKey(key))
        assertTrue(fileManager.downloadStates.value.isEmpty())
        assertNoNetworkOrDownload()
    }

    @Test
    fun cacheWipeInvalidatesImageStateAndStopsOldCachedImageReads(): Unit = runBlocking {
        val cacheKey = "CACHEIMG"
        val mirrorKey = "MIRRORIM"
        val mirrorRoot = tempFolder.newFolder("mirror_wipe")
        prefs.localStorageMirrorPath = mirrorRoot.absolutePath
        val mirrorFile = File(File(mirrorRoot, mirrorKey).apply { mkdirs() }, "diagram.png").apply {
            writeBytes(onePixelPng)
        }
        val cachedFile = File(File(cacheDir, cacheKey).apply { mkdirs() }, "diagram.png").apply {
            writeBytes(onePixelPng)
        }
        val cacheAttachment = imageAttachment(cacheKey, localCachePath = cachedFile.absolutePath)
        val mirrorAttachment = imageAttachment(mirrorKey)
        metadataStore.putAttachment(cacheAttachment)
        metadataStore.putAttachment(mirrorAttachment)
        val metadataSource = object : NoteImageAttachmentMetadataSource {
            override suspend fun loadAttachments(keys: List<String>): List<AttachmentEntity> =
                keys.mapNotNull { metadataStore.getAttachmentByKey(it) }
        }
        val resolver = NoteImageLocalResolver(
            loadAttachments = metadataSource,
            localFiles = fileManager,
            limits = NoteImageLimits(),
            ioDispatcher = Dispatchers.Unconfined
        )

        val beforeWipeRevision = fileManager.noteImageRevision.value
        assertEquals(beforeWipeRevision, resolver.noteImageRevision.value)
        val cachedBefore = resolver.resolveOne(cacheKey) as NoteImageLocalResult.Available
        assertEquals(NoteImageLocalSource.APP_CACHE, cachedBefore.source)
        assertArrayEquals(onePixelPng, cachedBefore.bytes)
        val mirrorBefore = resolver.resolveOne(mirrorKey) as NoteImageLocalResult.Available
        assertEquals(NoteImageLocalSource.DIRECT_MIRROR, mirrorBefore.source)
        assertArrayEquals(onePixelPng, mirrorBefore.bytes)

        val cacheManager = PdfCacheManager(
            cacheRootDir = cacheDir,
            metadataStore = metadataStore,
            prefs = prefs,
            fileService = fileManager,
            strings = strings
        ).apply {
            ioDispatcher = Dispatchers.Unconfined
        }
        cacheManager.clearAllCache()

        assertTrue(
            "a cache wipe must bump the note image invalidation revision",
            fileManager.noteImageRevision.value > beforeWipeRevision
        )
        assertEquals(fileManager.noteImageRevision.value, resolver.noteImageRevision.value)
        assertFalse(cachedFile.exists())
        assertTrue("a cache wipe must not delete the local mirror file", mirrorFile.exists())
        val cachedAfter = resolver.resolveOne(cacheKey)
        assertTrue(
            "a wiped cache image must resolve as unavailable, got $cachedAfter",
            cachedAfter is NoteImageLocalResult.Unavailable
        )
        assertEquals(
            NoteImageUnavailableReason.LOCAL_FILE_NOT_FOUND,
            (cachedAfter as NoteImageLocalResult.Unavailable).reason
        )
        val mirrorAfter = resolver.resolveOne(mirrorKey) as NoteImageLocalResult.Available
        assertEquals(NoteImageLocalSource.DIRECT_MIRROR, mirrorAfter.source)
        assertArrayEquals(onePixelPng, mirrorAfter.bytes)
        assertTrue(
            "note image reads must not create files in pdf_cache: ${snapshot(cacheDir)}",
            snapshot(cacheDir).isEmpty()
        )

        val newMirrorBytes = pngHeader(width = 2, height = 2)
        val fingerprintBefore = noteImageRenderFingerprint(mapOf(mirrorKey to mirrorAfter))
        mirrorFile.writeBytes(newMirrorBytes)
        val beforeResumeRevision = fileManager.noteImageRevision.value
        fileManager.invalidateNoteImageState()

        assertTrue(fileManager.noteImageRevision.value > beforeResumeRevision)
        val rewritten = resolver.resolveOne(mirrorKey) as NoteImageLocalResult.Available
        assertArrayEquals(newMirrorBytes, rewritten.bytes)
        assertEquals(2, rewritten.width)
        assertEquals(2, rewritten.height)
        assertTrue(
            "changed mirror bytes must change the render fingerprint",
            noteImageRenderFingerprint(mapOf(mirrorKey to rewritten)) != fingerprintBefore
        )
        assertNoNetworkOrDownload()
    }

    // -----------------------------------------------------------------------------------------
    // Helpers
    // -----------------------------------------------------------------------------------------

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

    private fun assertFound(
        result: NoteImageLocalSourceResult,
        source: NoteImageLocalSource,
        bytes: ByteArray
    ) {
        assertTrue("expected Found but was $result", result is NoteImageLocalSourceResult.Found)
        val found = result as NoteImageLocalSourceResult.Found
        assertEquals(source, found.source)
        assertArrayEquals(bytes, found.bytes)
    }

    private fun assertUnavailableSource(
        result: NoteImageLocalSourceResult,
        source: NoteImageLocalSource,
        failure: NoteImageLocalSourceFailure
    ) {
        assertTrue("expected Unavailable but was $result", result is NoteImageLocalSourceResult.Unavailable)
        val unavailable = result as NoteImageLocalSourceResult.Unavailable
        assertEquals(source, unavailable.source)
        assertEquals(failure, unavailable.failure)
    }

    private fun assertMissing(result: NoteImageLocalSourceResult) {
        assertTrue("expected Missing but was $result", result is NoteImageLocalSourceResult.Missing)
    }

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

    private fun pngHeader(width: Int, height: Int): ByteArray {
        val out = ByteArray(33)
        byteArrayOf(0x89.toByte(), 0x50, 0x4E, 0x47, 0x0D, 0x0A, 0x1A, 0x0A).copyInto(out, 0)
        out[11] = 13
        out[12] = 'I'.code.toByte()
        out[13] = 'H'.code.toByte()
        out[14] = 'D'.code.toByte()
        out[15] = 'R'.code.toByte()
        out[16] = (width ushr 24).toByte()
        out[17] = (width ushr 16).toByte()
        out[18] = (width ushr 8).toByte()
        out[19] = width.toByte()
        out[20] = (height ushr 24).toByte()
        out[21] = (height ushr 16).toByte()
        out[22] = (height ushr 8).toByte()
        out[23] = height.toByte()
        return out
    }

    private fun fakeSafAccess(
        bytes: ByteArray = onePixelPng,
        documentSize: Long = bytes.size.toLong(),
        available: Boolean = true,
        returnMissing: Boolean = false,
        selectFailure: Throwable? = null,
        openFailure: Throwable? = null,
        onSelect: () -> Unit = {},
        onOpen: () -> Unit = {}
    ): SafMirrorDocumentAccess = object : SafMirrorDocumentAccess {
        override val isAvailable: Boolean get() = available

        override suspend fun selectDocument(
            safeKey: String,
            attachment: AttachmentEntity,
            treeUriString: String,
            operation: ActiveOperation?
        ): SafMirrorDocument? {
            onSelect()
            selectFailure?.let { throw it }
            if (returnMissing) return null
            return SafMirrorDocument(
                docId = "doc-$safeKey",
                displayName = attachment.filename,
                sizeBytes = documentSize,
                lastModified = 1_700_000_000_000L
            )
        }

        override fun openStream(treeUriString: String, document: SafMirrorDocument): InputStream {
            onOpen()
            openFailure?.let { throw it }
            return ByteArrayInputStream(bytes)
        }
    }
}
