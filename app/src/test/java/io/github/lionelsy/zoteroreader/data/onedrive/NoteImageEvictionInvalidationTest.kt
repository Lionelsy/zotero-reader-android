package io.github.lionelsy.zoteroreader.data.onedrive

import io.github.lionelsy.zoteroreader.ResourceFileAppStrings
import io.github.lionelsy.zoteroreader.data.db.AttachmentEntity
import io.github.lionelsy.zoteroreader.data.prefs.AppPreferences
import io.github.lionelsy.zoteroreader.domain.DownloadState
import io.github.lionelsy.zoteroreader.domain.NoteImageInvalidationSource
import io.github.lionelsy.zoteroreader.domain.OneDriveFileService
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.update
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
import java.io.ByteArrayInputStream
import java.io.File
import java.io.InputStream

/**
 * Every cache eviction that removes bytes or clears a stale cache pointer must bump the note
 * image revision, not only the explicit `evictIfNeeded` pass. Otherwise an open note reader
 * keeps showing bytes rendered before the eviction removed them.
 */
class NoteImageEvictionInvalidationTest {

    private val strings = ResourceFileAppStrings()

    @get:Rule
    val tempFolder = TemporaryFolder()

    private lateinit var server: MockWebServer

    @Before
    fun setUp() {
        server = MockWebServer().apply { start() }
    }

    @After
    fun tearDown() {
        server.shutdown()
    }

    private suspend fun seedCached(
        cacheDir: File,
        metadata: FakeAttachmentCacheMetadataStore,
        key: String,
        openedAt: Long,
        bytes: Int = PREFETCH_TEST_PDF_BYTES
    ): File {
        val file = File(File(cacheDir, key).apply { mkdirs() }, "Paper.pdf").apply {
            writeBytes(ByteArray(bytes) { 0x25 })
        }
        metadata.putAttachment(
            AttachmentEntity(
                key = key,
                parentItemKey = "ITEM_$key",
                filename = "Paper.pdf",
                contentType = "application/pdf",
                localCachePath = file.absolutePath,
                cachedSizeBytes = bytes.toLong(),
                lastOpenedAt = openedAt
            )
        )
        return file
    }

    private class RecordingNoteImageFileService(
        private val onEnsure: suspend (AttachmentEntity) -> Result<File> = {
            Result.failure(IllegalStateException("not used"))
        }
    ) : OneDriveFileService, NoteImageInvalidationSource {
        override val downloadStates: StateFlow<Map<String, DownloadState>> =
            MutableStateFlow(emptyMap())
        private val revision = MutableStateFlow(0L)
        override val noteImageRevision: StateFlow<Long> = revision
        var invalidateCalls: Int = 0
            private set

        override suspend fun ensureCachedAttachment(attachment: AttachmentEntity): Result<File> =
            onEnsure(attachment)

        override suspend fun redownloadAttachment(attachment: AttachmentEntity): Result<File> =
            onEnsure(attachment)

        override fun cancelDownload(attachmentKey: String) = Unit

        override fun invalidateNoteImageState() {
            invalidateCalls++
            revision.update { it + 1L }
        }
    }

    private fun safDocumentAccess(bytes: ByteArray): SafMirrorDocumentAccess =
        object : SafMirrorDocumentAccess {
            override suspend fun selectDocument(
                safeKey: String,
                attachment: AttachmentEntity,
                treeUriString: String,
                operation: ActiveOperation?
            ): SafMirrorDocument = SafMirrorDocument(
                docId = "doc-$safeKey",
                displayName = attachment.filename,
                sizeBytes = bytes.size.toLong(),
                lastModified = 1_700_000_000_000L
            )

            override fun openStream(treeUriString: String, document: SafMirrorDocument): InputStream =
                ByteArrayInputStream(bytes)
        }

    @Test
    fun prefetchFinalEvictionInvalidatesNoteImageState() = runBlocking {
        val cacheDir = tempFolder.newFolder("pdf_cache_prefetch_evict")
        val metadata = FakeAttachmentCacheMetadataStore()
        val old = seedCached(cacheDir, metadata, "EVICTOLD", openedAt = 100L, bytes = 400)
        val recent = seedCached(cacheDir, metadata, "EVICTNEW", openedAt = 300L, bytes = 400)
        val recentAttachment = metadata.getAttachmentByKey("EVICTNEW")!!
        metadata.collectionPdfMap["COL1"] = listOf(recentAttachment)
        val files = RecordingNoteImageFileService { Result.success(recent) }
        val manager = PdfCacheManager(
            cacheRootDir = cacheDir,
            metadataStore = metadata,
            prefs = AppPreferences.createForTesting(strings = strings),
            fileService = files,
            strings = strings
        )
        manager.cacheLimitProvider = { 400L }

        val result = manager.prefetchCollectionWithReport(
            collectionKey = "COL1",
            includeSubcollections = false,
            protectedAttachmentKey = null,
            onProgress = { _, _ -> }
        )

        val report = result.getOrElse { throw AssertionError("prefetch failed: $it") }
        assertEquals(1, report.retainedCache)
        assertEquals(0, report.evicted)
        assertFalse("the least recently opened file is evicted by the final pass", old.exists())
        assertTrue(recent.exists())
        assertEquals(
            "the final prefetch eviction must bump the note image revision",
            1,
            files.invalidateCalls
        )
        assertEquals(1L, files.noteImageRevision.value)
    }

    @Test
    fun prefetchFinalPassWithoutRemovalsDoesNotInvalidateNoteImageState() = runBlocking {
        val cacheDir = tempFolder.newFolder("pdf_cache_prefetch_noevict")
        val metadata = FakeAttachmentCacheMetadataStore()
        seedCached(cacheDir, metadata, "KEEPOLD1", openedAt = 100L, bytes = 400)
        val recent = seedCached(cacheDir, metadata, "KEEPNEW1", openedAt = 300L, bytes = 400)
        metadata.collectionPdfMap["COL1"] = listOf(metadata.getAttachmentByKey("KEEPNEW1")!!)
        val files = RecordingNoteImageFileService { Result.success(recent) }
        val manager = PdfCacheManager(
            cacheRootDir = cacheDir,
            metadataStore = metadata,
            prefs = AppPreferences.createForTesting(strings = strings),
            fileService = files,
            strings = strings
        )
        manager.cacheLimitProvider = { 10_000L }

        val result = manager.prefetchCollectionWithReport(
            collectionKey = "COL1",
            includeSubcollections = false,
            protectedAttachmentKey = null,
            onProgress = { _, _ -> }
        )

        assertTrue("prefetch must succeed: $result", result.isSuccess)
        assertEquals(0, files.invalidateCalls)
    }

    @Test
    fun prefetchReconciledMissingPointerInvalidatesNoteImageState() = runBlocking {
        val cacheDir = tempFolder.newFolder("pdf_cache_prefetch_ghost")
        val metadata = FakeAttachmentCacheMetadataStore()
        val ghost = AttachmentEntity(
            key = "GHOSTIMAGE",
            parentItemKey = "ITEM_GHOST",
            filename = "Paper.pdf",
            contentType = "application/pdf",
            localCachePath = File(File(cacheDir, "GHOSTIMAGE"), "Paper.pdf").absolutePath,
            cachedSizeBytes = 10L,
            lastOpenedAt = 50L
        )
        metadata.putAttachment(ghost)
        metadata.collectionPdfMap["COL1"] = listOf(ghost)
        val files = RecordingNoteImageFileService()
        val manager = PdfCacheManager(
            cacheRootDir = cacheDir,
            metadataStore = metadata,
            prefs = AppPreferences.createForTesting(strings = strings),
            fileService = files,
            strings = strings
        )
        manager.cacheLimitProvider = { 10_000L }

        manager.prefetchCollectionWithReport(
            collectionKey = "COL1",
            includeSubcollections = false,
            protectedAttachmentKey = null,
            onProgress = { _, _ -> }
        )

        assertNull(
            "the stale pointer must be cleared by the final pass",
            metadata.getAttachmentByKey("GHOSTIMAGE")?.localCachePath
        )
        assertEquals(
            "reconciling a missing cached file must bump the note image revision",
            1,
            files.invalidateCalls
        )
    }

    @Test
    fun downloadCommitEvictionInvalidatesNoteImageState() = runBlocking {
        val cacheDir = tempFolder.newFolder("pdf_cache_download_evict")
        val prefs = AppPreferences.createForTesting(strings = strings).apply {
            oneDriveBasePath = "Zotero/storage"
        }
        val metadata = FakeAttachmentCacheMetadataStore()
        val manager = newGraphFileManager(
            cacheDir,
            metadata,
            prefs,
            FakeOneDriveAuthService(),
            server,
            strings
        )
        val other = seedCached(cacheDir, metadata, "OTHER01", openedAt = 5_000L)
        server.enqueuePdfDownload(1)
        manager.cacheLimitProvider = { PREFETCH_TEST_PDF_BYTES.toLong() }
        val before = manager.noteImageRevision.value
        metadata.putAttachment(pdfAttachment("NEW00001"))

        val result = manager.ensureCachedAttachmentForReader(pdfAttachment("NEW00001"))

        assertTrue("download must succeed: ${result.exceptionOrNull()}", result.isSuccess)
        assertFalse("the post-download LRU pass evicts the older copy", other.exists())
        assertNull(metadata.getAttachmentByKey("OTHER01")?.localCachePath)
        assertEquals(
            "a post-download eviction must bump the note image revision",
            before + 1L,
            manager.noteImageRevision.value
        )
    }

    @Test
    fun downloadCommitWithoutEvictionDoesNotInvalidateNoteImageState() = runBlocking {
        val cacheDir = tempFolder.newFolder("pdf_cache_download_noevict")
        val prefs = AppPreferences.createForTesting(strings = strings).apply {
            oneDriveBasePath = "Zotero/storage"
        }
        val metadata = FakeAttachmentCacheMetadataStore()
        val manager = newGraphFileManager(
            cacheDir,
            metadata,
            prefs,
            FakeOneDriveAuthService(),
            server,
            strings
        )
        server.enqueuePdfDownload(1)
        manager.cacheLimitProvider = { 10_000L }
        val before = manager.noteImageRevision.value
        metadata.putAttachment(pdfAttachment("NEW00001"))

        val result = manager.ensureCachedAttachmentForReader(pdfAttachment("NEW00001"))

        assertTrue("download must succeed: ${result.exceptionOrNull()}", result.isSuccess)
        assertEquals(before, manager.noteImageRevision.value)
    }

    @Test
    fun safCommitEvictionInvalidatesNoteImageState() = runBlocking {
        val cacheDir = tempFolder.newFolder("pdf_cache_saf_evict")
        val prefs = AppPreferences.createForTesting(strings = strings).apply {
            localStorageMirrorPath = "content://test/tree/root"
        }
        val metadata = FakeAttachmentCacheMetadataStore()
        val manager = OneDriveFileManager(
            cacheRootDir = cacheDir,
            metadataStore = metadata,
            prefs = prefs,
            authService = FakeOneDriveAuthService(),
            strings = strings
        )
        val pdfBytes = ByteArray(PREFETCH_TEST_PDF_BYTES) { 0x25 }
        manager.safDocumentAccess = safDocumentAccess(pdfBytes)
        val other = seedCached(cacheDir, metadata, "OTHER01", openedAt = 5_000L)
        manager.cacheLimitProvider = { PREFETCH_TEST_PDF_BYTES.toLong() }
        val before = manager.noteImageRevision.value
        metadata.putAttachment(pdfAttachment("NEW00001"))

        val result = manager.ensureLocalMirrorAttachment(pdfAttachment("NEW00001"))

        assertTrue("SAF copy must resolve: ${result.exceptionOrNull()}", result.isSuccess)
        assertFalse("the post-commit LRU pass evicts the older copy", other.exists())
        assertNull(metadata.getAttachmentByKey("OTHER01")?.localCachePath)
        assertEquals(
            "a post-commit SAF eviction must bump the note image revision",
            before + 1L,
            manager.noteImageRevision.value
        )
    }

    @Test
    fun safCommitWithoutEvictionDoesNotInvalidateNoteImageState() = runBlocking {
        val cacheDir = tempFolder.newFolder("pdf_cache_saf_noevict")
        val prefs = AppPreferences.createForTesting(strings = strings).apply {
            localStorageMirrorPath = "content://test/tree/root"
        }
        val metadata = FakeAttachmentCacheMetadataStore()
        val manager = OneDriveFileManager(
            cacheRootDir = cacheDir,
            metadataStore = metadata,
            prefs = prefs,
            authService = FakeOneDriveAuthService(),
            strings = strings
        )
        manager.safDocumentAccess = safDocumentAccess(ByteArray(PREFETCH_TEST_PDF_BYTES) { 0x25 })
        manager.cacheLimitProvider = { 10_000L }
        val before = manager.noteImageRevision.value
        metadata.putAttachment(pdfAttachment("NEW00001"))

        val result = manager.ensureLocalMirrorAttachment(pdfAttachment("NEW00001"))

        assertTrue("SAF copy must resolve: ${result.exceptionOrNull()}", result.isSuccess)
        assertEquals(before, manager.noteImageRevision.value)
    }
}
