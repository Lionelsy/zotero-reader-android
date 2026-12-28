package io.github.lionelsy.zoteroreader.data.onedrive

import io.github.lionelsy.zoteroreader.R
import io.github.lionelsy.zoteroreader.ResourceFileAppStrings
import io.github.lionelsy.zoteroreader.data.db.AttachmentEntity
import io.github.lionelsy.zoteroreader.data.prefs.AppPreferences
import io.github.lionelsy.zoteroreader.domain.DownloadState
import io.github.lionelsy.zoteroreader.domain.NoteImageInvalidationSource
import io.github.lionelsy.zoteroreader.domain.OneDriveFileService
import io.github.lionelsy.zoteroreader.domain.PdfCacheClearIncompleteException
import io.github.lionelsy.zoteroreader.domain.PdfCacheClearReport
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.nio.file.Files

class PdfCacheManagerTest {

    private val strings = ResourceFileAppStrings()

    @get:Rule
    val tempFolder = TemporaryFolder()

    private lateinit var cacheDir: File
    private lateinit var prefs: AppPreferences
    private lateinit var metadataStore: FakeAttachmentCacheMetadataStore
    private lateinit var stubFileService: StubOneDriveFileService
    private lateinit var cacheManager: PdfCacheManager

    @Before
    fun setUp() {
        cacheDir = tempFolder.newFolder("pdf_cache")
        prefs = AppPreferences.createForTesting(strings = strings)
        metadataStore = FakeAttachmentCacheMetadataStore()
        stubFileService = StubOneDriveFileService(cacheDir)
        cacheManager = PdfCacheManager(
            cacheRootDir = cacheDir,
            metadataStore = metadataStore,
            prefs = prefs,
            fileService = stubFileService,
            strings = strings
        )
    }

    @Test
    fun getCacheStats_countsCompletedAndExternalPreviewFiles_ignoringPartAndHiddenMetadata() = runBlocking {
        createCachedAttachment(key = "ATT00001", itemKey = "ITEM1", sizeBytes = 400, lastOpenedAt = 1_000L)
        createCachedAttachment(key = "ATT00002", itemKey = "ITEM2", sizeBytes = 600, lastOpenedAt = 2_000L)

        // Create an in-flight .part file and hidden metadata file that should NOT be counted,
        // plus an external_preview staged file that MUST be counted and LRU-evictable.
        File(cacheDir, "ATT00003").apply { mkdirs() }
        File(cacheDir, "ATT00003/downloading.pdf.part").writeBytes(ByteArray(999))
        File(cacheDir, ".DS_Store").writeBytes(ByteArray(123))
        val previewDir = File(cacheDir, "external_preview").apply { mkdirs() }
        val stagedPreview = File(previewDir, "temp.pdf").apply { writeBytes(ByteArray(500)) }

        val stats = cacheManager.getCacheStats()
        assertEquals(3, stats.fileCount)
        assertEquals(1_500L, stats.totalBytes)
        assertEquals(prefs.cacheLimitBytes, stats.limitBytes)
        assertEquals(cacheDir.absolutePath, stats.cacheDirectoryPath)

        // When cache limit is 1000 bytes, orphan external_preview file is evicted FIRST.
        cacheManager.cacheLimitProvider = { 1_000L }
        val evicted = cacheManager.evictIfNeeded()
        assertEquals(1, evicted)
        assertFalse("Staged external_preview file must be evicted by LRU", stagedPreview.exists())
        assertEquals(1_000L, cacheManager.getCacheStats().totalBytes)
    }

    @Test
    fun removeStaleCachePaths_deletesOnlyFilesInsideCacheDir() = runBlocking {
        val cached = createCachedAttachment(key = "STALE1", itemKey = "IS1", sizeBytes = 256, lastOpenedAt = 100L)
        // Sync commits the DB invalidation before calling removeStaleCachePaths: simulate the
        // post-sync cleared pointer so this fixture matches the production ordering.
        metadataStore.clearAttachmentCache("STALE1")
        val outsideFile = tempFolder.newFile("outside_should_stay.pdf").apply { writeBytes(ByteArray(64)) }

        val deleted = cacheManager.removeStaleCachePaths(listOf(cached.absolutePath, outsideFile.absolutePath))
        assertEquals(1, deleted)
        assertFalse(cached.exists())
        assertTrue("Files outside pdf_cache must never be deleted", outsideFile.exists())
    }

    @Test
    fun evictIfNeeded_evictsLeastRecentlyOpenedFilesFirst_untilWithinLimit() = runBlocking {
        // 4 files x 500 bytes = 2000 bytes total; limit = 1000 bytes -> must evict 2 oldest (OLD1, OLD2).
        val old1 = createCachedAttachment(key = "OLD1", itemKey = "I1", sizeBytes = 500, lastOpenedAt = 100L)
        val recent1 = createCachedAttachment(key = "REC1", itemKey = "I3", sizeBytes = 500, lastOpenedAt = 300L)
        val old2 = createCachedAttachment(key = "OLD2", itemKey = "I2", sizeBytes = 500, lastOpenedAt = 200L)
        val recent2 = createCachedAttachment(key = "REC2", itemKey = "I4", sizeBytes = 500, lastOpenedAt = 400L)

        cacheManager.cacheLimitProvider = { 1_000L }

        val evictedCount = cacheManager.evictIfNeeded()
        assertEquals(2, evictedCount)

        // Oldest two files must be deleted from disk and cleared in metadata store.
        assertFalse(old1.exists())
        assertFalse(old2.exists())
        assertNull(metadataStore.getAttachmentByKey("OLD1")?.localCachePath)
        assertEquals(0L, metadataStore.getAttachmentByKey("OLD1")?.cachedSizeBytes)
        assertNull(metadataStore.getAttachmentByKey("OLD2")?.localCachePath)
        assertTrue("I1" in metadataStore.refreshedItemKeys)
        assertTrue("I2" in metadataStore.refreshedItemKeys)

        // Most recently opened two files must remain intact.
        assertTrue(recent1.exists())
        assertTrue(recent2.exists())
        assertNotNull(metadataStore.getAttachmentByKey("REC1")?.localCachePath)
        assertNotNull(metadataStore.getAttachmentByKey("REC2")?.localCachePath)

        val statsAfter = cacheManager.getCacheStats()
        assertEquals(2, statsAfter.fileCount)
        assertEquals(1_000L, statsAfter.totalBytes)
    }

    @Test
    fun evictIfNeeded_leavesTheKeyDirectoryOfADownloadInFlightAlone() = runBlocking {
        val idle = createCachedAttachment(key = "IDLE0001", itemKey = "I1", sizeBytes = 500, lastOpenedAt = 100L)
        val recent = createCachedAttachment(key = "REC00001", itemKey = "I2", sizeBytes = 500, lastOpenedAt = 300L)
        // A download is between its atomic move and its cache-pointer write: to the scan this
        // file is an orphan.
        val fresh = File(File(cacheDir, "ACTIVE001").apply { mkdirs() }, "Paper.pdf").apply {
            writeBytes(ByteArray(400))
        }
        val manager = PdfCacheManager(
            cacheRootDir = cacheDir,
            metadataStore = metadataStore,
            prefs = prefs,
            fileService = object : OneDriveFileService by stubFileService, DownloadQuiescer {
                override fun beginClear() = Unit
                override fun endClear() = Unit
                override fun cancelAllDownloads() = Unit
                override suspend fun cancelAllDownloadsAndAwait(timeoutMillis: Long): Boolean = true
                override suspend fun awaitDownloadIdle(attachmentKey: String, timeoutMillis: Long): Boolean = true
                override fun activeOperationKeys(): List<String> = listOf("ACTIVE001")
            },
            strings = strings
        ).apply { cacheLimitProvider = { 1_000L } }

        val evicted = manager.evictIfNeeded()

        assertEquals("400 bytes over the limit: one idle copy pays", 1, evicted)
        assertTrue("the file inside the download's key directory stays", fresh.exists())
        assertFalse(idle.exists())
        assertTrue(recent.exists())
    }

    @Test
    fun removeAttachmentCache_andClearAllCache_cleanDiskAndDatabaseState() = runBlocking {
        val fileA = createCachedAttachment(key = "KEYA", itemKey = "ITEMA", sizeBytes = 300, lastOpenedAt = 100L)
        val fileB = createCachedAttachment(key = "KEYB", itemKey = "ITEMB", sizeBytes = 400, lastOpenedAt = 200L)
        val fileC = createCachedAttachment(key = "KEYC", itemKey = "ITEMC", sizeBytes = 500, lastOpenedAt = 300L)

        val removed = cacheManager.removeAttachmentCache("KEYA")
        assertTrue(removed)
        assertFalse(fileA.exists())
        assertNull(metadataStore.getAttachmentByKey("KEYA")?.localCachePath)
        assertTrue("KEYA" in stubFileService.cancelledKeys)

        val clearedCount = cacheManager.clearAllCache()
        assertEquals(2, clearedCount)
        assertFalse(fileB.exists())
        assertFalse(fileC.exists())
        assertNull(metadataStore.getAttachmentByKey("KEYB")?.localCachePath)
        assertNull(metadataStore.getAttachmentByKey("KEYC")?.localCachePath)
        assertTrue(metadataStore.refreshAllCount >= 1)

        val finalStats = cacheManager.getCacheStats()
        assertEquals(0, finalStats.fileCount)
        assertEquals(0L, finalStats.totalBytes)
    }

    @Test
    fun clearAllCache_alsoDeletesTheReadersTemporaryCopies() = runBlocking {
        val cached = createCachedAttachment(key = "CACHE1", itemKey = "ITEMC", sizeBytes = 100, lastOpenedAt = 1L)
        val unverifiedDir = tempFolder.newFolder("unverified_local_copies")
        val staged = File(File(unverifiedDir, "CACHE1").apply { mkdirs() }, "Paper.pdf")
            .apply { writeBytes(ByteArray(64)) }
        var clearCalls = 0
        val fileService = object : OneDriveFileService, UnverifiedLocalCopyWiper {
            override val downloadStates: StateFlow<Map<String, DownloadState>> =
                MutableStateFlow(emptyMap())

            override suspend fun ensureCachedAttachment(attachment: AttachmentEntity): Result<File> =
                Result.failure(IllegalStateException("not used"))

            override suspend fun redownloadAttachment(attachment: AttachmentEntity): Result<File> =
                ensureCachedAttachment(attachment)

            override fun cancelDownload(attachmentKey: String) = Unit

            override suspend fun clearUnverifiedLocalCopies(): Int {
                clearCalls++
                val files = unverifiedDir.walkTopDown().filter { it.isFile }.toList()
                val deleted = files.count { it.delete() }
                unverifiedDir.deleteRecursively()
                return deleted
            }
        }
        val manager = PdfCacheManager(
            cacheRootDir = cacheDir,
            metadataStore = metadataStore,
            prefs = prefs,
            fileService = fileService,
            strings = strings
        )

        val clearedCount = manager.clearAllCache()

        assertEquals("the wipe must report the cache file and the temporary copy", 2, clearedCount)
        assertEquals("the temporary-copy wipe hook must run exactly once", 1, clearCalls)
        assertFalse(cached.exists())
        assertFalse("a 仍打开 copy must not survive a cache wipe", staged.exists())
    }

    @Test
    fun isCachedFileUsable_enforcesCacheRootKeyDirAndNameEvidenceOnRealDirectory() {
        val key = "USABLE01"
        fun write(relativePath: String): File = File(cacheDir, relativePath).apply {
            parentFile?.mkdirs()
            writeBytes("%PDF-1.7 usable".toByteArray())
        }
        fun attachmentFor(path: File?) = AttachmentEntity(
            key = key,
            parentItemKey = "ITEM_USABLE",
            filename = "Paper.pdf",
            contentType = "application/pdf",
            localCachePath = path?.absolutePath
        )

        val valid = write("$key/Paper.pdf")
        val part = write("$key/Paper.pdf.1234.part")
        val hidden = write("$key/.Paper.pdf")
        val crossKey = write("OTHER01/Paper.pdf")
        val unrelatedName = write("$key/UnrelatedArticle.pdf")
        val outsideRoot = tempFolder.newFile("outside-cache.pdf").apply {
            writeBytes("%PDF-1.7 outside".toByteArray())
        }

        assertTrue(
            "a readable cache file inside its own key directory with name evidence is usable",
            cacheManager.isCachedFileUsable(attachmentFor(valid))
        )
        assertFalse(cacheManager.isCachedFileUsable(attachmentFor(part)))
        assertFalse(cacheManager.isCachedFileUsable(attachmentFor(hidden)))
        assertFalse(cacheManager.isCachedFileUsable(attachmentFor(crossKey)))
        assertFalse(cacheManager.isCachedFileUsable(attachmentFor(unrelatedName)))
        assertFalse(cacheManager.isCachedFileUsable(attachmentFor(outsideRoot)))
        assertFalse(cacheManager.isCachedFileUsable(attachmentFor(null)))
    }

    @Test
    fun prefetchCollection_fetchesSubcollectionPdfsSequentiallyAndReportsProgress() = runBlocking {
        val att1 = AttachmentEntity(key = "P1", parentItemKey = "I1", filename = "a.pdf", contentType = "application/pdf")
        val att2 = AttachmentEntity(key = "P2", parentItemKey = "I2", filename = "b.pdf", contentType = "application/pdf")
        metadataStore.collectionTreeMap["COL_ROOT"] = listOf("COL_ROOT", "COL_CHILD")
        metadataStore.collectionPdfMap["COL_ROOT"] = listOf(att1)
        metadataStore.collectionPdfMap["COL_CHILD"] = listOf(att2)

        val progressLog = mutableListOf<Pair<Int, Int>>()
        val result = cacheManager.prefetchCollection(
            collectionKey = "COL_ROOT",
            includeSubcollections = true
        ) { completed, total ->
            progressLog.add(completed to total)
        }

        assertTrue(result.isSuccess)
        assertEquals(2, result.getOrThrow())
        assertEquals(listOf("P1", "P2"), stubFileService.requestedKeys)
        assertEquals(listOf(0 to 2, 1 to 2, 2 to 2), progressLog)
    }

    @Test
    fun prefetchCollection_shortCircuitsImmediatelyWhenOneDriveNotConfigured() = runBlocking {
        val attachments = (1..10).map { idx ->
            AttachmentEntity(
                key = "ATT$idx",
                parentItemKey = "ITEM$idx",
                filename = "paper_$idx.pdf",
                contentType = "application/pdf"
            )
        }
        metadataStore.collectionPdfMap["COL_BIG"] = attachments

        val unconfiguredFileService = object : OneDriveFileService {
            override val downloadStates: StateFlow<Map<String, DownloadState>> =
                MutableStateFlow(emptyMap())
            var callCount = 0

            override suspend fun ensureCachedAttachment(attachment: AttachmentEntity): Result<File> {
                callCount++
                return Result.failure(
                    OneDriveAuthException(
                        message = "尚未配置 OneDrive，请前往「设置」完成配置后再下载 PDF",
                        oauthError = "not_configured",
                        requiresReauth = false
                    )
                )
            }

            override suspend fun redownloadAttachment(attachment: AttachmentEntity): Result<File> =
                ensureCachedAttachment(attachment)

            override fun cancelDownload(attachmentKey: String) = Unit
        }

        val manager = PdfCacheManager(
            cacheRootDir = cacheDir,
            metadataStore = metadataStore,
            prefs = prefs,
            fileService = unconfiguredFileService,
            strings = strings
        )

        val result = manager.prefetchCollection(collectionKey = "COL_BIG")
        assertTrue(result.isFailure)
        assertEquals(
            "Prefetch must stop immediately on OneDriveAuthException rather than looping 10 times",
            1,
            unconfiguredFileService.callCount
        )
        val err = result.exceptionOrNull() as? OneDriveAuthException
        assertNotNull(err)
        assertEquals("not_configured", err!!.oauthError)
    }

    @Test
    fun prefetchBatchKeepsTheSafeDownloadFailureThatRequiresASignIn() = runBlocking {
        val failure = SafeDownloadException(
            "OneDrive needs a new sign-in",
            requiresOneDriveSignIn = true
        )
        metadataStore.collectionPdfMap["COL_FAIL"] = listOf(
            AttachmentEntity(
                key = "ATT_FAIL",
                parentItemKey = "ITEM_FAIL",
                filename = "paper.pdf",
                contentType = "application/pdf"
            )
        )
        val manager = PdfCacheManager(
            cacheRootDir = cacheDir,
            metadataStore = metadataStore,
            prefs = prefs,
            fileService = FailingPrefetchFileService(failure),
            strings = strings
        )

        val result = manager.prefetchCollectionWithReport(
            collectionKey = "COL_FAIL",
            includeSubcollections = false,
            protectedAttachmentKey = null,
            onProgress = { _, _ -> }
        )

        val error = result.exceptionOrNull()
        assertSame(
            "an already sanitized, typed download failure must travel unchanged",
            failure,
            error
        )
        assertTrue(
            "the batch must keep the sign-in fact the failure carries",
            (error as SafeDownloadException).requiresOneDriveSignIn
        )
    }

    @Test
    fun prefetchBatchTurnsAPlainGraph401IntoASafeFailureThatRequiresASignIn() = runBlocking {
        metadataStore.collectionPdfMap["COL_FAIL"] = listOf(
            AttachmentEntity(
                key = "ATT_FAIL",
                parentItemKey = "ITEM_FAIL",
                filename = "paper.pdf",
                contentType = "application/pdf"
            )
        )
        val manager = PdfCacheManager(
            cacheRootDir = cacheDir,
            metadataStore = metadataStore,
            prefs = prefs,
            fileService = FailingPrefetchFileService(GraphUnauthorizedException()),
            strings = strings
        )

        val result = manager.prefetchCollectionWithReport(
            collectionKey = "COL_FAIL",
            includeSubcollections = false,
            protectedAttachmentKey = null,
            onProgress = { _, _ -> }
        )

        val error = result.exceptionOrNull()
        assertTrue("the batch must fail with the sanitized type, got $error", error is SafeDownloadException)
        assertFalse("the raw Graph exception must not travel", error is GraphUnauthorizedException)
        assertTrue(
            "the factory must copy the sign-in fact over from the Graph type",
            (error as SafeDownloadException).requiresOneDriveSignIn
        )
    }

    @Test
    fun clearAllCacheInvalidatesImageStateAfterEndingClear() = runBlocking {
        val cached = createCachedAttachment(key = "IMGCLR01", itemKey = "ITEM_CLR", sizeBytes = 256, lastOpenedAt = 100L)
        val files = RecordingInvalidatingCacheFileService()
        val manager = PdfCacheManager(
            cacheRootDir = cacheDir,
            metadataStore = metadataStore,
            prefs = prefs,
            fileService = files,
            strings = strings
        )

        val before = files.noteImageRevision.value
        val cleared = manager.clearAllCache()

        assertEquals(1, cleared)
        assertFalse(cached.exists())
        assertEquals(1, files.invalidateCalls)
        assertTrue(files.noteImageRevision.value > before)
        val endClearIndex = files.events.indexOf("endClear")
        val invalidateIndex = files.events.indexOf("invalidate")
        assertTrue("endClear must be recorded: ${files.events}", endClearIndex >= 0)
        assertTrue("invalidate must be recorded: ${files.events}", invalidateIndex >= 0)
        assertTrue(
            "image invalidation must happen after endClear: ${files.events}",
            invalidateIndex > endClearIndex
        )
    }

    @Test
    fun cacheRemovalsInvalidateImageStateOnlyWhenSomethingWasRemoved() = runBlocking {
        val files = RecordingInvalidatingCacheFileService()
        val manager = PdfCacheManager(
            cacheRootDir = cacheDir,
            metadataStore = metadataStore,
            prefs = prefs,
            fileService = files,
            strings = strings
        )

        assertFalse(manager.removeAttachmentCache("NOPEKEY1"))
        assertEquals(0, files.invalidateCalls)

        val removedFile = createCachedAttachment(key = "IMGRMV01", itemKey = "ITEM_RMV", sizeBytes = 128, lastOpenedAt = 100L)
        assertTrue(manager.removeAttachmentCache("IMGRMV01"))
        assertFalse(removedFile.exists())
        assertEquals(1, files.invalidateCalls)
        assertEquals(1L, files.noteImageRevision.value)

        val staleFile = createCachedAttachment(key = "IMGSTL01", itemKey = "ITEM_STL", sizeBytes = 128, lastOpenedAt = 200L)
        // Sync commits the DB invalidation before calling removeStaleCachePaths: simulate the
        // post-sync cleared pointer so this fixture matches the production ordering.
        metadataStore.clearAttachmentCache("IMGSTL01")
        val outside = tempFolder.newFile("outside_image_stale.bin").apply { writeBytes(ByteArray(32)) }
        assertEquals(1, manager.removeStaleCachePaths(listOf(staleFile.absolutePath, outside.absolutePath)))
        assertFalse(staleFile.exists())
        assertTrue(outside.exists())
        assertEquals(2, files.invalidateCalls)

        assertEquals(0, manager.removeStaleCachePaths(emptyList()))
        assertEquals(0, manager.removeStaleCachePaths(listOf(outside.absolutePath)))
        assertEquals(2, files.invalidateCalls)
    }

    @Test
    fun evictionInvalidatesImageStateWhenFilesOrDirtyPointersChange() = runBlocking {
        val files = RecordingInvalidatingCacheFileService()
        val manager = PdfCacheManager(
            cacheRootDir = cacheDir,
            metadataStore = metadataStore,
            prefs = prefs,
            fileService = files,
            strings = strings
        )
        val old = createCachedAttachment(key = "IMGOLD01", itemKey = "ITEM_OLD", sizeBytes = 500, lastOpenedAt = 100L)
        val recent = createCachedAttachment(key = "IMGNEW01", itemKey = "ITEM_NEW", sizeBytes = 500, lastOpenedAt = 300L)

        manager.cacheLimitProvider = { 1_000L }
        assertEquals(0, manager.evictIfNeeded())
        assertEquals(0, files.invalidateCalls)

        manager.cacheLimitProvider = { 500L }
        assertEquals(1, manager.evictIfNeeded())
        assertFalse(old.exists())
        assertTrue(recent.exists())
        assertEquals(1, files.invalidateCalls)
        assertEquals(1L, files.noteImageRevision.value)

        val ghostPath = File(File(cacheDir, "IMGGHOST"), "ghost.pdf").absolutePath
        metadataStore.putAttachment(
            AttachmentEntity(
                key = "IMGGHOST",
                parentItemKey = "ITEM_GHOST",
                filename = "ghost.pdf",
                contentType = "application/pdf",
                localCachePath = ghostPath,
                cachedSizeBytes = 10L,
                lastOpenedAt = 50L
            )
        )
        manager.cacheLimitProvider = { 10_000L }
        assertEquals(0, manager.evictIfNeeded())
        assertEquals("a reconciled missing pointer must invalidate image state", 2, files.invalidateCalls)
    }

    @Test
    fun removeAttachmentCache_doesNotDeleteThroughSymlinkedKeyDirectory() = runBlocking {
        val victimKey = "VICTIM01"
        val otherDir = File(cacheDir, "OTHER001").apply { mkdirs() }
        val otherBytes = "%PDF-1.7 other attachment".toByteArray()
        val otherFile = File(otherDir, "Paper.pdf").apply { writeBytes(otherBytes) }
        val linkedKeyDir = File(cacheDir, victimKey)
        Files.createSymbolicLink(linkedKeyDir.toPath(), otherDir.toPath())
        metadataStore.putAttachment(
            AttachmentEntity(
                key = victimKey,
                parentItemKey = "ITEM_VICTIM",
                filename = "Paper.pdf",
                contentType = "application/pdf",
                localCachePath = File(linkedKeyDir, "Paper.pdf").absolutePath,
                cachedSizeBytes = otherBytes.size.toLong()
            )
        )

        cacheManager.removeAttachmentCache(victimKey)

        assertTrue("another attachment's file must survive", otherFile.exists())
        assertEquals(
            "another attachment's bytes must be untouched",
            "%PDF-1.7 other attachment",
            otherFile.readText()
        )
        assertTrue(
            "the symlinked key directory itself must survive",
            Files.isSymbolicLink(linkedKeyDir.toPath())
        )

        cacheManager.removeAttachmentCache(victimKey)
        assertTrue("repeating the removal must not follow the symlink either", otherFile.exists())
    }

    @Test
    fun clearAllCache_doesNotFollowSymlinkedDirectories() = runBlocking {
        val realKeyDir = File(cacheDir, "REALKEY1").apply { mkdirs() }
        val normalFile = File(realKeyDir, "Paper.pdf").apply { writeBytes(ByteArray(128)) }
        val outsideDir = tempFolder.newFolder("outside_cache_target")
        val outsideFile = File(outsideDir, "keep.pdf").apply { writeBytes(ByteArray(256)) }
        val topLevelLink = File(cacheDir, "LINKED01")
        Files.createSymbolicLink(topLevelLink.toPath(), outsideDir.toPath())
        val nestedLink = File(realKeyDir, "nested")
        Files.createSymbolicLink(nestedLink.toPath(), outsideDir.toPath())

        val cleared = cacheManager.clearAllCache()

        assertEquals("only the real cache file counts as cleared", 1, cleared)
        assertFalse("regular cache files are still cleared", normalFile.exists())
        assertTrue("a linked directory must not lead outside the cache", outsideFile.exists())
        assertTrue(
            "the top-level symlink itself must survive",
            Files.isSymbolicLink(topLevelLink.toPath())
        )
        assertTrue(
            "a nested symlink itself must survive",
            Files.isSymbolicLink(nestedLink.toPath())
        )
    }

    @Test
    fun removeStaleCachePaths_doesNotDeleteThroughSymlinkedKeyDirectoryOrFile() = runBlocking {
        val otherDir = File(cacheDir, "OTHER002").apply { mkdirs() }
        val otherFile = File(otherDir, "Paper.pdf").apply { writeBytes(ByteArray(64)) }
        val linkedKeyDir = File(cacheDir, "VICTIM02")
        Files.createSymbolicLink(linkedKeyDir.toPath(), otherDir.toPath())

        val viaLinkedDir = File(linkedKeyDir, "Paper.pdf").absolutePath
        assertEquals(
            "a path through a symlinked key directory must not be deleted",
            0,
            cacheManager.removeStaleCachePaths(listOf(viaLinkedDir))
        )

        val realKeyDir = File(cacheDir, "REALKEY2").apply { mkdirs() }
        val linkedFile = File(realKeyDir, "Linked.pdf")
        Files.createSymbolicLink(linkedFile.toPath(), otherFile.toPath())
        assertEquals(
            "a symlinked cache file must not delete its target",
            0,
            cacheManager.removeStaleCachePaths(listOf(linkedFile.absolutePath))
        )

        assertTrue("the other key's file must survive", otherFile.exists())
        assertTrue(
            "the symlinked key directory must survive",
            Files.isSymbolicLink(linkedKeyDir.toPath())
        )
        assertTrue(
            "the symlinked file must survive",
            Files.isSymbolicLink(linkedFile.toPath())
        )
    }

    @Test
    fun evictionAndCacheScan_doNotFollowSymlinkedKeyDirectoryOrFiles() = runBlocking {
        val otherDir = File(cacheDir, "OTHER003").apply { mkdirs() }
        val otherFile = File(otherDir, "Paper.pdf").apply { writeBytes(ByteArray(512)) }
        val linkedKeyDir = File(cacheDir, "VICTIM03")
        Files.createSymbolicLink(linkedKeyDir.toPath(), otherDir.toPath())
        metadataStore.putAttachment(
            AttachmentEntity(
                key = "VICTIM03",
                parentItemKey = "ITEM_VICTIM3",
                filename = "Paper.pdf",
                contentType = "application/pdf",
                localCachePath = File(linkedKeyDir, "Paper.pdf").absolutePath,
                cachedSizeBytes = 512L,
                lastOpenedAt = 1L
            )
        )
        metadataStore.putAttachment(
            AttachmentEntity(
                key = "OTHER003",
                parentItemKey = "ITEM_OTHER3",
                filename = "Paper.pdf",
                contentType = "application/pdf",
                localCachePath = otherFile.absolutePath,
                cachedSizeBytes = 512L,
                lastOpenedAt = 2L
            )
        )
        val realKeyDir = File(cacheDir, "REALKEY3").apply { mkdirs() }
        val outsideFile = tempFolder.newFile("outside_link_target.pdf")
            .apply { writeBytes(ByteArray(512)) }
        val linkedFile = File(realKeyDir, "Linked.pdf")
        Files.createSymbolicLink(linkedFile.toPath(), outsideFile.toPath())

        cacheManager.cacheLimitProvider = { 600L }
        val evicted = cacheManager.evictIfNeeded()

        assertEquals("nothing reachable through a symlink may be evicted", 0, evicted)
        assertTrue("another key's file must survive eviction", otherFile.exists())
        assertTrue("a symlinked file's outside target must survive eviction", outsideFile.exists())
        assertTrue(
            "the symlinked key directory must survive",
            Files.isSymbolicLink(linkedKeyDir.toPath())
        )
        assertTrue(
            "the symlinked file must survive",
            Files.isSymbolicLink(linkedFile.toPath())
        )
        val stats = cacheManager.getCacheStats()
        assertEquals("cache scans must ignore symlinked entries", 1, stats.fileCount)
        assertEquals(512L, stats.totalBytes)
    }

    @Test
    fun clearAllCacheWithReport_reportsUnenumerableRootAndChildDir_andRetrySucceeds() = runBlocking {
        prefs.zoteroUserId = "111"
        val file = createCachedAttachment(key = "ATT00001", itemKey = "ITEM1", sizeBytes = 400, lastOpenedAt = 1_000L, filename = "Paper.pdf")
        val row = requireNotNull(metadataStore.getAttachmentByKey("ATT00001"))
        CacheOwnership.ensureMarker(file.parentFile, prefs)

        cacheManager.cacheFileLister = { dir -> if (dir == cacheDir) null else dir.listFiles() }

        val r1 = cacheManager.clearAllCacheWithReport()

        assertEquals(0, r1.deletedFileCount)
        assertEquals(1, r1.enumerationFailureCount)
        assertEquals(0, r1.failedDeletionCount)
        assertFalse(r1.isComplete)
        assertTrue(file.exists())
        assertNotNull(metadataStore.getAttachmentByKey("ATT00001")?.localCachePath)
        assertEquals(0L, prefs.cacheGeneration)
        assertTrue(cacheManager.isCachedFileUsable(row))
        val legacyFailure1 = runCatching { cacheManager.clearAllCache() }.exceptionOrNull()
        assertTrue(legacyFailure1 is PdfCacheClearIncompleteException)
        assertEquals(r1, (legacyFailure1 as PdfCacheClearIncompleteException).report)

        cacheManager.cacheFileLister = { dir -> if (dir.name == "ATT00001") null else dir.listFiles() }

        val r2 = cacheManager.clearAllCacheWithReport()

        assertEquals(0, r2.deletedFileCount)
        assertEquals(1, r2.enumerationFailureCount)
        assertFalse(r2.isComplete)
        assertTrue(file.exists())
        assertNotNull(metadataStore.getAttachmentByKey("ATT00001")?.localCachePath)
        assertEquals(0L, prefs.cacheGeneration)
        assertTrue(cacheManager.isCachedFileUsable(row))
        val legacyFailure2 = runCatching { cacheManager.clearAllCache() }.exceptionOrNull()
        assertTrue(legacyFailure2 is PdfCacheClearIncompleteException)
        assertEquals(1, (legacyFailure2 as PdfCacheClearIncompleteException).report.enumerationFailureCount)

        cacheManager.cacheFileLister = { it.listFiles() }

        val r3 = cacheManager.clearAllCacheWithReport()

        assertTrue(r3.isComplete)
        assertEquals(1, r3.deletedFileCount)
        assertEquals(0, r3.enumerationFailureCount)
        assertEquals(0, r3.failedDeletionCount)
        assertFalse(file.exists())
        assertNull(metadataStore.getAttachmentByKey("ATT00001")?.localCachePath)
        assertEquals(1L, prefs.cacheGeneration)
        assertFalse(cacheManager.isCachedFileUsable(row))

        assertTrue(cacheDir.delete())

        val r4 = cacheManager.clearAllCacheWithReport()

        assertTrue(r4.isComplete)
        assertEquals(0, r4.deletedFileCount)
        assertEquals(0, r4.enumerationFailureCount)
        assertEquals(0, r4.failedDeletionCount)
        assertEquals(2L, prefs.cacheGeneration)
        assertEquals(0, cacheManager.clearAllCache())
    }

    @Test
    fun incompleteClearKeepsSameAccountOfflineTruth_andRetryBumpsGeneration() = runBlocking {
        prefs.zoteroUserId = "111"
        val file = createCachedAttachment(key = "ATT_M3", itemKey = "ITEM_M3", sizeBytes = 400, lastOpenedAt = 1_000L, filename = "Paper.pdf")
        CacheOwnership.ensureMarker(file.parentFile, prefs)
        val row = requireNotNull(metadataStore.getAttachmentByKey("ATT_M3"))
        cacheManager.cacheFileLister = { dir -> if (dir == cacheDir) null else dir.listFiles() }

        val r1 = cacheManager.clearAllCacheWithReport()

        assertFalse(r1.isComplete)
        assertEquals(0L, prefs.cacheGeneration)
        assertEquals(file.absolutePath, metadataStore.getAttachmentByKey("ATT_M3")?.localCachePath)
        assertTrue(file.exists())
        assertTrue(cacheManager.isCachedFileUsable(row))
        assertTrue(isOfflineTruth(row, cacheDir, ownership = CacheOwnership.rule(prefs)))

        prefs.zoteroUserId = "222"

        assertFalse(cacheManager.isCachedFileUsable(row))
        assertFalse(isOfflineTruth(row, cacheDir, ownership = CacheOwnership.rule(prefs)))

        prefs.zoteroUserId = "111"
        cacheManager.cacheFileLister = { it.listFiles() }

        val r2 = cacheManager.clearAllCacheWithReport()

        assertTrue(r2.isComplete)
        assertEquals(1L, prefs.cacheGeneration)
        assertNull(metadataStore.getAttachmentByKey("ATT_M3")?.localCachePath)
        assertFalse(file.exists())

        val newFile = createCachedAttachment(key = "ATT_M3_NEW", itemKey = "ITEM_M3_NEW", sizeBytes = 300, lastOpenedAt = 2_000L, filename = "Paper.pdf")
        CacheOwnership.ensureMarker(newFile.parentFile, prefs)

        val token = requireNotNull(CacheOwnership.currentToken(prefs))
        assertTrue(token.startsWith("v1:"))
        assertTrue(token.endsWith(":1"))
        assertEquals(token, File(newFile.parentFile, CacheOwnership.MARKER_FILE_NAME).readText())
        assertTrue(cacheManager.isCachedFileUsable(requireNotNull(metadataStore.getAttachmentByKey("ATT_M3_NEW"))))
    }

    @Test
    fun clearAllCacheWithReport_reportsSingleFileDeleteFailure_andLegacyClearThrows() = runBlocking {
        prefs.zoteroUserId = "111"
        val file = createCachedAttachment(key = "ATT00002", itemKey = "ITEM2", sizeBytes = 400, lastOpenedAt = 200L, filename = "Paper.pdf")
        val row = requireNotNull(metadataStore.getAttachmentByKey("ATT00002"))
        CacheOwnership.ensureMarker(file.parentFile, prefs)
        cacheManager.cacheFileDeleter = { target ->
            target.canonicalFile != file.canonicalFile && target.delete()
        }

        val r1 = cacheManager.clearAllCacheWithReport()

        assertEquals(0, r1.deletedFileCount)
        assertTrue(r1.failedDeletionCount >= 1)
        assertFalse(r1.isComplete)
        assertTrue(file.exists())
        assertNotNull(metadataStore.getAttachmentByKey("ATT00002")?.localCachePath)
        assertEquals(0L, prefs.cacheGeneration)
        assertTrue(cacheManager.isCachedFileUsable(row))
        val legacyFailure = runCatching { cacheManager.clearAllCache() }.exceptionOrNull()
        assertTrue(legacyFailure is PdfCacheClearIncompleteException)
        assertTrue((legacyFailure as PdfCacheClearIncompleteException).report.failedDeletionCount >= 1)

        cacheManager.cacheFileDeleter = { it.delete() }

        val r2 = cacheManager.clearAllCacheWithReport()

        assertTrue(r2.isComplete)
        assertEquals(0, r2.failedDeletionCount)
        assertEquals(1, r2.deletedFileCount)
        assertFalse(file.exists())
        assertNull(metadataStore.getAttachmentByKey("ATT00002")?.localCachePath)
        assertEquals(1L, prefs.cacheGeneration)
    }

    @Test
    fun clearAllCacheWithReport_countsUnverifiedCopyFailures() = runBlocking {
        val cached = createCachedAttachment(key = "CACHE2", itemKey = "ITEMC", sizeBytes = 100, lastOpenedAt = 1L)
        val base = StubOneDriveFileService(cacheDir)
        var legacyCalls = 0
        var withReportCalls = 0
        var unverifiedReport = PdfCacheClearReport(deletedFileCount = 1, failedDeletionCount = 1)
        val fileService = object : OneDriveFileService by base, UnverifiedLocalCopyWiper {
            override suspend fun clearUnverifiedLocalCopies(): Int {
                legacyCalls++
                return 0
            }

            override suspend fun clearUnverifiedLocalCopiesWithReport(): PdfCacheClearReport {
                withReportCalls++
                return unverifiedReport
            }
        }
        val manager = PdfCacheManager(
            cacheRootDir = cacheDir,
            metadataStore = metadataStore,
            prefs = prefs,
            fileService = fileService,
            strings = strings
        )

        val r1 = manager.clearAllCacheWithReport()

        assertEquals(1, withReportCalls)
        assertEquals(0, legacyCalls)
        assertEquals(2, r1.deletedFileCount)
        assertTrue(r1.failedDeletionCount >= 1)
        assertFalse(r1.isComplete)
        assertFalse(cached.exists())
        assertNotNull(metadataStore.getAttachmentByKey("CACHE2")?.localCachePath)
        assertEquals(0L, prefs.cacheGeneration)

        unverifiedReport = PdfCacheClearReport(deletedFileCount = 2)

        assertEquals(2, manager.clearAllCache())
        assertEquals(2, withReportCalls)
        assertNull(metadataStore.getAttachmentByKey("CACHE2")?.localCachePath)
        assertEquals(1L, prefs.cacheGeneration)
    }

    @Test
    fun removeAttachmentCache_reportsIncompleteDeletion_andKeepsPointerUntilRetry() = runBlocking {
        val file = createCachedAttachment(key = "KEYREM", itemKey = "ITEMREM", sizeBytes = 300, lastOpenedAt = 100L)
        cacheManager.cacheFileDeleter = { target ->
            target.canonicalFile != file.canonicalFile && target.delete()
        }

        assertFalse(cacheManager.removeAttachmentCache("KEYREM"))
        assertTrue(file.exists())
        assertNotNull(metadataStore.getAttachmentByKey("KEYREM")?.localCachePath)
        assertFalse("ITEMREM" in metadataStore.refreshedItemKeys)

        cacheManager.cacheFileDeleter = { it.delete() }

        assertTrue(cacheManager.removeAttachmentCache("KEYREM"))
        assertFalse(file.exists())
        assertNull(metadataStore.getAttachmentByKey("KEYREM")?.localCachePath)
        assertTrue("ITEMREM" in metadataStore.refreshedItemKeys)
    }

    private fun createCachedAttachment(
        key: String,
        itemKey: String,
        sizeBytes: Int,
        lastOpenedAt: Long,
        filename: String = "$key.pdf"
    ): File {
        val dir = File(cacheDir, key).apply { mkdirs() }
        val file = File(dir, filename).apply {
            writeBytes(ByteArray(sizeBytes) { 0x25 })
        }
        metadataStore.putAttachment(
            AttachmentEntity(
                key = key,
                parentItemKey = itemKey,
                filename = filename,
                contentType = "application/pdf",
                localCachePath = file.absolutePath,
                cachedSizeBytes = sizeBytes.toLong(),
                lastOpenedAt = lastOpenedAt
            )
        )
        return file
    }

    private class FailingPrefetchFileService(
        private val failure: Throwable
    ) : OneDriveFileService {
        override val downloadStates: StateFlow<Map<String, DownloadState>> =
            MutableStateFlow(emptyMap())

        override suspend fun ensureCachedAttachment(attachment: AttachmentEntity): Result<File> =
            Result.failure(failure)

        override suspend fun redownloadAttachment(attachment: AttachmentEntity): Result<File> =
            Result.failure(failure)

        override fun cancelDownload(attachmentKey: String) = Unit
    }

    private class StubOneDriveFileService(
        private val cacheDir: File
    ) : OneDriveFileService {
        override val downloadStates: StateFlow<Map<String, DownloadState>> =
            MutableStateFlow(emptyMap())

        val requestedKeys = mutableListOf<String>()
        val cancelledKeys = mutableListOf<String>()

        override suspend fun ensureCachedAttachment(attachment: AttachmentEntity): Result<File> {
            requestedKeys.add(attachment.key)
            val file = File(cacheDir, "${attachment.key}/${attachment.filename}").apply {
                parentFile?.mkdirs()
                writeBytes(ByteArray(128))
            }
            return Result.success(file)
        }

        override suspend fun redownloadAttachment(attachment: AttachmentEntity): Result<File> =
            ensureCachedAttachment(attachment)

        override fun cancelDownload(attachmentKey: String) {
            cancelledKeys.add(attachmentKey)
        }
    }

    private class RecordingInvalidatingCacheFileService :
        OneDriveFileService, DownloadQuiescer, NoteImageInvalidationSource {
        override val downloadStates: StateFlow<Map<String, DownloadState>> =
            MutableStateFlow(emptyMap())
        private val revision = MutableStateFlow(0L)
        override val noteImageRevision: StateFlow<Long> = revision
        val events = ArrayList<String>()
        var invalidateCalls: Int = 0
            private set

        override suspend fun ensureCachedAttachment(attachment: AttachmentEntity): Result<File> =
            Result.failure(IllegalStateException("not used"))

        override suspend fun redownloadAttachment(attachment: AttachmentEntity): Result<File> =
            ensureCachedAttachment(attachment)

        override fun cancelDownload(attachmentKey: String) = Unit

        override fun beginClear() {
            events.add("beginClear")
        }

        override fun endClear() {
            events.add("endClear")
        }

        override fun cancelAllDownloads() = Unit

        override suspend fun cancelAllDownloadsAndAwait(timeoutMillis: Long): Boolean {
            events.add("cancelAllDownloadsAndAwait")
            return true
        }

        override suspend fun awaitDownloadIdle(attachmentKey: String, timeoutMillis: Long): Boolean = true

        override fun activeOperationKeys(): List<String> = emptyList()

        override fun invalidateNoteImageState() {
            invalidateCalls++
            events.add("invalidate")
            revision.update { it + 1L }
        }
    }
}
