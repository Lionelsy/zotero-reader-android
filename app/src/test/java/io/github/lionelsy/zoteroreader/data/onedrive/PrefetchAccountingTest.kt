package io.github.lionelsy.zoteroreader.data.onedrive

import io.github.lionelsy.zoteroreader.R
import io.github.lionelsy.zoteroreader.ResourceFileAppStrings
import io.github.lionelsy.zoteroreader.data.db.AttachmentEntity
import io.github.lionelsy.zoteroreader.data.prefs.AppPreferences
import io.github.lionelsy.zoteroreader.domain.DownloadState
import io.github.lionelsy.zoteroreader.domain.OneDriveFileService
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

/**
 * Prefetch must report the terminal, still-usable count - not the number of mid-loop successes.
 *
 * Scenario (mirrors the plan's table): 5 attachments, one of them a local-folder hit, cache limit
 * fits exactly 2 app-private files. The batch downloads 4 cache files, then the final LRU pass
 * removes the two oldest. The report must be retainedCache=2, mirrored=1, evicted=2, failed=0,
 * available=3 (= what can really be opened offline), and available+evicted+failed == total.
 */
class PrefetchAccountingTest {

    private val strings = ResourceFileAppStrings()

    @get:Rule
    val tempFolder = TemporaryFolder()

    private lateinit var cacheDir: File
    private lateinit var mirrorDir: File
    private lateinit var metadata: FakeAttachmentCacheMetadataStore
    private lateinit var files: AccountingFileService
    private lateinit var cacheManager: PdfCacheManager

    @Before
    fun setUp() {
        cacheDir = tempFolder.newFolder("pdf_cache")
        mirrorDir = tempFolder.newFolder("mirror")
        metadata = FakeAttachmentCacheMetadataStore()
        files = AccountingFileService(cacheDir, mirrorDir, metadata)
        cacheManager = PdfCacheManager(
            cacheRootDir = cacheDir,
            metadataStore = metadata,
            prefs = AppPreferences.createForTesting(strings = strings),
            fileService = files,
            strings = strings
        )
    }

    @Test
    fun reportCountsOnlyFilesStillUsableAfterFinalEviction() = runBlocking {
        val attachments = (1..5).map { index ->
            AttachmentEntity(
                key = "ATT0000$index",
                parentItemKey = "ITEM$index",
                filename = "Paper$index.pdf",
                contentType = "application/pdf"
            )
        }
        // ATT00003 is provided by the read-only local folder; the other four are app cache.
        files.mirrorKeys = setOf("ATT00003")
        metadata.collectionPdfMap["COL1"] = attachments

        cacheManager.cacheLimitProvider = { 250L }

        val result = cacheManager.prefetchCollectionWithReport(
            collectionKey = "COL1",
            includeSubcollections = true,
            protectedAttachmentKey = null,
            onProgress = { _, _ -> }
        )

        val report = result.getOrElse { throw AssertionError("prefetch failed: $it") }
        assertEquals("total is every attachment in the batch", 5, report.total)
        assertEquals("mirror hit is reported separately", 1, report.mirrored)
        assertEquals("only two cache files fit under the 250-byte limit", 2, report.retainedCache)
        assertEquals("two downloaded files were evicted by the final LRU pass", 2, report.evicted)
        assertEquals(0, report.failed)
        assertEquals("available is the real offline-openable count", 3, report.available)
        assertEquals(
            "available + evicted + failed must equal total",
            report.total,
            report.available + report.evicted + report.failed
        )

        // Every item (including the mirror hit) succeeded during the loop; the terminal count must
        // still be 3, not 5.
        assertEquals(5, files.successCount)
        assertTrue("evicted keys must have their Cached state invalidated", files.invalidatedKeys.isNotEmpty())
    }

    @Test
    fun baseServicePrefetchReturnsTheSameAvailableCount() = runBlocking {
        val attachments = (1..5).map { index ->
            AttachmentEntity(
                key = "ATT0000$index",
                parentItemKey = "ITEM$index",
                filename = "Paper$index.pdf",
                contentType = "application/pdf"
            )
        }
        files.mirrorKeys = setOf("ATT00003")
        metadata.collectionPdfMap["COL1"] = attachments
        cacheManager.cacheLimitProvider = { 250L }

        val count = cacheManager.prefetchCollection("COL1", true) { _, _ -> }
            .getOrElse { throw AssertionError("prefetch failed: $it") }
        assertEquals(3, count)
    }

    private class AccountingFileService(
        private val cacheDir: File,
        private val mirrorDir: File,
        private val metadata: FakeAttachmentCacheMetadataStore
    ) : OneDriveFileService, AttachmentResolutionProvenance, DownloadStateSynchronizer {

        override val downloadStates: StateFlow<Map<String, DownloadState>> =
            MutableStateFlow(emptyMap())

        var mirrorKeys: Set<String> = emptySet()
        var successCount: Int = 0
        val invalidatedKeys = mutableListOf<String>()
        private val sources = mutableMapOf<String, AttachmentResolutionSource>()
        private var clock = 0L

        override fun lastResolutionSource(attachmentKey: String): AttachmentResolutionSource? =
            sources[attachmentKey]

        override fun invalidateCachedStates(attachmentKeys: Collection<String>) {
            invalidatedKeys += attachmentKeys
        }

        override fun dropUnreadableCachedStates() = Unit

        override suspend fun ensureCachedAttachment(attachment: AttachmentEntity): Result<File> {
            val isMirror = attachment.key in mirrorKeys
            val root = if (isMirror) mirrorDir else cacheDir
            val file = File(root, "${attachment.key}/${attachment.filename}").apply {
                parentFile?.mkdirs()
                writeBytes(ByteArray(100) { 1 })
            }
            if (!isMirror) {
                clock += 1
                metadata.updateAttachmentCache(
                    attachmentKey = attachment.key,
                    localCachePath = file.absolutePath,
                    remoteETag = null,
                    cachedSizeBytes = file.length(),
                    lastOpenedAt = clock
                )
            }
            sources[attachment.key] =
                if (isMirror) AttachmentResolutionSource.MIRROR else AttachmentResolutionSource.CACHE
            successCount++
            return Result.success(file)
        }

        override suspend fun redownloadAttachment(attachment: AttachmentEntity): Result<File> =
            ensureCachedAttachment(attachment)

        override fun cancelDownload(attachmentKey: String) = Unit
    }
}
