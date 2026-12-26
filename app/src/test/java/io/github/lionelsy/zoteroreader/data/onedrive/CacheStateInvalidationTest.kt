package io.github.lionelsy.zoteroreader.data.onedrive

import io.github.lionelsy.zoteroreader.R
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
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

/**
 * Cache removal/eviction must invalidate the in-memory `Cached` download state for the same keys.
 *
 * Otherwise the reader overlay/list badge would keep advertising "已离线" for a file the cache just
 * deleted. The synchronizer is the production hand-off between `PdfCacheManager` and
 * `OneDriveFileManager`; a fake records the keys here.
 */
class CacheStateInvalidationTest {

    private val strings = ResourceFileAppStrings()

    @get:Rule
    val tempFolder = TemporaryFolder()

    private lateinit var cacheDir: File
    private lateinit var metadata: FakeAttachmentCacheMetadataStore
    private lateinit var files: RecordingFileService
    private lateinit var cacheManager: PdfCacheManager

    @Before
    fun setUp() {
        cacheDir = tempFolder.newFolder("pdf_cache")
        metadata = FakeAttachmentCacheMetadataStore()
        files = RecordingFileService()
        cacheManager = PdfCacheManager(
            cacheRootDir = cacheDir,
            metadataStore = metadata,
            prefs = AppPreferences.createForTesting(strings = strings),
            fileService = files,
            strings = strings
        )
    }

    @Test
    fun removeAttachmentCacheInvalidatesThatKey() = runBlocking {
        val key = "REMOVE01"
        cacheFile(key, "Paper.pdf")
        metadata.putAttachment(cachedAttachment(key, File(cacheDir, "$key/Paper.pdf")))

        assertTrue(cacheManager.removeAttachmentCache(key))
        assertTrue(
            "removing a cache must drop its Cached state",
            files.invalidated.contains(key)
        )
    }

    @Test
    fun clearAllCacheInvalidatesEveryAffectedKey() = runBlocking {
        val keys = listOf("CLEAR001", "CLEAR002")
        keys.forEach { key ->
            cacheFile(key, "Paper.pdf")
            metadata.putAttachment(cachedAttachment(key, File(cacheDir, "$key/Paper.pdf")))
        }

        cacheManager.clearAllCache()
        assertTrue(files.invalidated.containsAll(keys))
    }

    @Test
    fun evictionInvalidatesTheEvictedKeyOnly() = runBlocking {
        val oldKey = "EVICTOLD"
        val newKey = "EVICTNEW"
        cacheFile(oldKey, "Old.pdf")
        cacheFile(newKey, "New.pdf")
        metadata.putAttachment(cachedAttachment(oldKey, File(cacheDir, "$oldKey/Old.pdf"), lastOpenedAt = 1L))
        metadata.putAttachment(cachedAttachment(newKey, File(cacheDir, "$newKey/New.pdf"), lastOpenedAt = 2L))

        cacheManager.cacheLimitProvider = { 100L }
        val evicted = cacheManager.evictIfNeeded()

        assertTrue(evicted >= 1)
        assertTrue("the oldest file must be invalidated", files.invalidated.contains(oldKey))
        assertFalse("the surviving file must keep its state", files.invalidated.contains(newKey))
    }

    @Test
    fun removeStaleCachePathsInvalidatesTheDeletedKeys() = runBlocking {
        val key = "STALE001"
        val staleFile = cacheFile(key, "Paper.pdf")
        metadata.putAttachment(cachedAttachment(key, staleFile))
        // Sync commits the DB invalidation before this callback: simulate the post-sync cleared
        // pointer so the fixture matches the production ordering.
        metadata.clearAttachmentCache(key)

        val deleted = cacheManager.removeStaleCachePaths(listOf(staleFile.absolutePath))

        assertEquals(1, deleted)
        assertFalse("the invalidated file is deleted", staleFile.exists())
        assertTrue(
            "deleting a stale cache path must drop its Cached state immediately",
            files.invalidated.contains(key)
        )
    }

    private fun cacheFile(key: String, name: String): File =
        File(cacheDir, "$key/$name").apply {
            parentFile?.mkdirs()
            writeBytes(ByteArray(100) { 2 })
        }

    private fun cachedAttachment(
        key: String,
        file: File,
        lastOpenedAt: Long = 1L
    ): AttachmentEntity = AttachmentEntity(
        key = key,
        parentItemKey = "ITEM_$key",
        filename = file.name,
        contentType = "application/pdf",
        localCachePath = file.absolutePath,
        cachedSizeBytes = file.length(),
        lastOpenedAt = lastOpenedAt
    )

    private class RecordingFileService : OneDriveFileService, DownloadStateSynchronizer {
        override val downloadStates: StateFlow<Map<String, DownloadState>> =
            MutableStateFlow(emptyMap())

        val invalidated = mutableListOf<String>()

        override fun invalidateCachedStates(attachmentKeys: Collection<String>) {
            invalidated += attachmentKeys
        }

        override fun dropUnreadableCachedStates() = Unit

        override suspend fun ensureCachedAttachment(attachment: AttachmentEntity): Result<File> =
            Result.failure(UnsupportedOperationException("not used"))

        override suspend fun redownloadAttachment(attachment: AttachmentEntity): Result<File> =
            Result.failure(UnsupportedOperationException("not used"))

        override fun cancelDownload(attachmentKey: String) = Unit
    }
}
