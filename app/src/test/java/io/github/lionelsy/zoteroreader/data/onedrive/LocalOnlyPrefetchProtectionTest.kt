package io.github.lionelsy.zoteroreader.data.onedrive

import io.github.lionelsy.zoteroreader.ResourceFileAppStrings
import io.github.lionelsy.zoteroreader.data.db.AttachmentEntity
import io.github.lionelsy.zoteroreader.data.prefs.AppPreferences
import io.github.lionelsy.zoteroreader.domain.DownloadState
import io.github.lionelsy.zoteroreader.domain.OneDriveFileService
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.ByteArrayInputStream
import java.io.File
import java.io.InputStream

/**
 * Quality backlog onedrive-2, folder-only half. A local-only prefetch also stages SAF documents
 * through `resolveSafMirrorFile`, whose post-commit LRU pass runs inside the prefetch loop. It used
 * to protect only the key it had just written, so a batch that filled the cache could delete the
 * PDF the reader was showing before the batch's final bounded pass ran.
 *
 * The cache manager half forwards the reader's key to the local-only entry; the SAF half drives
 * the real `OneDriveFileManager` through an injected [SafMirrorDocumentAccess], so all three
 * forwards into the SAF staging commit are exercised with real files and eviction.
 */
class LocalOnlyPrefetchProtectionTest {

    private val strings = ResourceFileAppStrings()

    @get:Rule
    val tempFolder = TemporaryFolder()

    /**
     * Records what `PdfCacheManager` passes to the folder-only entry. Both OneDrive-capable entries
     * fail the test if they are reached: a folder-only batch must never ask for a download.
     */
    private class RecordingLocalMirrorResolver(
        private val cacheDir: File
    ) : OneDriveFileService, PrefetchFileResolver {
        val localPrefetchCalls = mutableListOf<Pair<String, Set<String>>>()

        override val downloadStates: StateFlow<Map<String, DownloadState>> =
            MutableStateFlow(emptyMap())

        override suspend fun ensureCachedAttachment(attachment: AttachmentEntity): Result<File> =
            error("a folder-only prefetch must not use ensureCachedAttachment")

        override suspend fun redownloadAttachment(attachment: AttachmentEntity): Result<File> =
            error("a prefetch never forces a re-download")

        override fun cancelDownload(attachmentKey: String) = Unit

        override suspend fun ensureCachedForPrefetch(
            attachment: AttachmentEntity,
            protectedAttachmentKeys: Set<String>,
            prefetchBudget: Long?
        ): Result<File> = error("a folder-only prefetch must not use ensureCachedForPrefetch")

        override suspend fun ensureLocalMirrorForPrefetch(
            attachment: AttachmentEntity,
            protectedAttachmentKeys: Set<String>
        ): Result<File> {
            localPrefetchCalls.add(attachment.key to protectedAttachmentKeys)
            val file = File(File(cacheDir, attachment.key).apply { mkdirs() }, "Paper.pdf")
            file.writeBytes(ByteArray(PREFETCH_TEST_PDF_BYTES) { 0x25 })
            return Result.success(file)
        }
    }

    @Test
    fun folderOnlyPrefetchHandsTheReaderKeyToTheLocalMirrorEntry() = runBlocking {
        val cacheDir = tempFolder.newFolder("pdf_cache")
        val resolver = RecordingLocalMirrorResolver(cacheDir)
        val store = FakeAttachmentCacheMetadataStore().apply {
            collectionPdfMap["COL1"] = listOf(
                pdfAttachment("FIRST001"),
                pdfAttachment("SECOND01")
            )
        }
        val manager = PdfCacheManager(
            cacheRootDir = cacheDir,
            metadataStore = store,
            prefs = AppPreferences.createForTesting(strings = strings),
            fileService = resolver,
            strings = strings
        )

        val result = manager.prefetchCollectionWithReport(
            collectionKey = "COL1",
            includeSubcollections = false,
            protectedAttachmentKey = "READING1",
            localOnly = true,
            onProgress = { _, _ -> }
        )

        assertTrue("the batch itself must succeed: $result", result.isSuccess)
        assertEquals(
            "every folder-only resolution must carry the PDF the reader is showing",
            listOf(
                "FIRST001" to setOf("READING1"),
                "SECOND01" to setOf("READING1")
            ),
            resolver.localPrefetchCalls
        )
    }

    @Test
    fun folderOnlySafPrefetchKeepsTheReadersPdfThroughEviction() = runBlocking {
        val cacheDir = tempFolder.newFolder("pdf_cache_saf")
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
        manager.safDocumentAccess = object : SafMirrorDocumentAccess {
            override suspend fun selectDocument(
                safeKey: String,
                attachment: AttachmentEntity,
                treeUriString: String,
                operation: ActiveOperation?
            ): SafMirrorDocument = SafMirrorDocument(
                docId = "doc-$safeKey",
                displayName = attachment.filename,
                sizeBytes = pdfBytes.size.toLong(),
                lastModified = 1_700_000_000_000L
            )

            override fun openStream(treeUriString: String, document: SafMirrorDocument): InputStream =
                ByteArrayInputStream(pdfBytes)
        }
        // The reader shows READING1; OTHER01 was opened later, so a plain LRU walk reaches
        // READING1 before OTHER01. The two read copies alone exceed the limit, so the pass has to
        // walk past the never-opened copy instead of stopping before the read ones.
        val reading = metadata.seedCachedCopy(cacheDir, "READING1", openedAt = 1_000L)
        val other = metadata.seedCachedCopy(cacheDir, "OTHER01", openedAt = 5_000L)
        manager.cacheLimitProvider = { 150L }
        metadata.putAttachment(pdfAttachment("NEW00001"))

        val result = manager.ensureLocalMirrorForPrefetch(
            pdfAttachment("NEW00001"),
            protectedAttachmentKeys = setOf("READING1")
        )

        assertTrue(
            "the SAF mirror copy must resolve: ${result.exceptionOrNull()}",
            result.isSuccess
        )
        assertTrue("the PDF the reader is showing must survive the SAF commit eviction", reading.exists())
        assertEquals(
            "and it must keep its cache pointer",
            reading.absolutePath,
            metadata.getAttachmentByKey("READING1")?.localCachePath
        )
        assertFalse("the unprotected read copy is what the pass takes instead", other.exists())
        assertNull(metadata.getAttachmentByKey("OTHER01")?.localCachePath)

        val staged = result.getOrThrow()
        assertTrue("the staged SAF copy must live in the cache", staged.exists())
        assertEquals(
            staged.absolutePath,
            metadata.getAttachmentByKey("NEW00001")?.localCachePath
        )
    }
}
