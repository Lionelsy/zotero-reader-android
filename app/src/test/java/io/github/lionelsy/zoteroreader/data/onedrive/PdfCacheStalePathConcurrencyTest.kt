package io.github.lionelsy.zoteroreader.data.onedrive

import io.github.lionelsy.zoteroreader.ResourceFileAppStrings
import io.github.lionelsy.zoteroreader.data.db.AttachmentEntity
import io.github.lionelsy.zoteroreader.data.prefs.AppPreferences
import io.github.lionelsy.zoteroreader.domain.DownloadState
import io.github.lionelsy.zoteroreader.domain.NoteImageInvalidationSource
import io.github.lionelsy.zoteroreader.domain.OneDriveFileService
import java.io.File
import java.io.IOException
import java.nio.file.Files
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

/**
 * Regression tests for stale cache path removal against active operations and fresh commits.
 *
 * Baseline-compilable: only existing production interfaces and [PdfCacheManager.removeStaleCachePaths]
 * are used.
 */
class PdfCacheStalePathConcurrencyTest {
    private val strings = ResourceFileAppStrings()
    @get:Rule val tempFolder = TemporaryFolder()
    private lateinit var cacheDir: File
    private lateinit var metadata: FakeAttachmentCacheMetadataStore
    private lateinit var files: StalePathRecordingFileService
    private lateinit var manager: PdfCacheManager

    @Before fun setUp() {
        cacheDir = tempFolder.newFolder("pdf_cache")
        metadata = FakeAttachmentCacheMetadataStore()
        files = StalePathRecordingFileService()
        manager = PdfCacheManager(
            cacheRootDir = cacheDir,
            metadataStore = metadata,
            prefs = AppPreferences.createForTesting(strings = strings),
            fileService = files,
            strings = strings
        )
    }

    private fun cacheFile(key: String, name: String = "Paper.pdf", size: Int = 100): File =
        File(File(cacheDir, key).apply { mkdirs() }, name).apply { writeBytes(ByteArray(size) { 0x25 }) }

    private fun row(
        key: String,
        file: File,
        isDeleted: Boolean = false,
        lastOpenedAt: Long = 1L
    ): AttachmentEntity = pdfAttachment(key, file.name).copy(
        localCachePath = file.absolutePath,
        cachedSizeBytes = file.length(),
        lastOpenedAt = lastOpenedAt,
        isDeleted = isDeleted
    )

    private fun managerWith(store: AttachmentCacheMetadataStore): PdfCacheManager = PdfCacheManager(
        cacheRootDir = cacheDir,
        metadataStore = store,
        prefs = AppPreferences.createForTesting(strings = strings),
        fileService = files,
        strings = strings
    )

    private class StalePathRecordingFileService : OneDriveFileService, DownloadQuiescer,
        DownloadStateSynchronizer, NoteImageInvalidationSource, CachedDigestMemoInvalidator {
        override val downloadStates: StateFlow<Map<String, DownloadState>> = MutableStateFlow(emptyMap())
        private val revision = MutableStateFlow(0L)
        override val noteImageRevision: StateFlow<Long> = revision
        var activeKeys: List<String> = emptyList()
        val invalidated = mutableListOf<String>()
        val digestInvalidations = mutableListOf<String>()
        var invalidateNoteStateCalls = 0
            private set

        override suspend fun ensureCachedAttachment(attachment: AttachmentEntity): Result<File> =
            Result.failure(IllegalStateException("not used"))
        override suspend fun redownloadAttachment(attachment: AttachmentEntity): Result<File> =
            ensureCachedAttachment(attachment)
        override fun cancelDownload(attachmentKey: String) = Unit
        override fun beginClear() = Unit
        override fun endClear() = Unit
        override fun cancelAllDownloads() = Unit
        override suspend fun cancelAllDownloadsAndAwait(timeoutMillis: Long): Boolean = true
        override suspend fun awaitDownloadIdle(attachmentKey: String, timeoutMillis: Long): Boolean = true
        override fun activeOperationKeys(): List<String> = activeKeys
        override fun invalidateCachedStates(attachmentKeys: Collection<String>) { invalidated += attachmentKeys }
        override fun dropUnreadableCachedStates() = Unit
        override fun invalidateNoteImageState() {
            invalidateNoteStateCalls++
            revision.update { it + 1L }
        }
        override fun invalidateCachedDigest(path: String) { digestInvalidations += path }
        override fun invalidateCachedDigestsUnder(directory: File) = Unit
        override fun invalidateAllCachedDigests() = Unit
    }

    @Test
    fun concurrentCommitLivePointerToTheTargetIsNotDeleted() = runBlocking {
        val target = cacheFile("FRESH001")
        metadata.putAttachment(row("FRESH001", target, lastOpenedAt = 9L))
        files.activeKeys = emptyList()

        val deleted = manager.removeStaleCachePaths(listOf(target.absolutePath))

        assertEquals("a fresh commit must not be deleted", 0, deleted)
        assertTrue(target.exists())
        assertTrue(target.parentFile!!.exists())
        assertEquals(target.absolutePath, metadata.attachments.getValue("FRESH001").localCachePath)
        assertTrue(files.invalidated.isEmpty())
        assertTrue(files.digestInvalidations.isEmpty())
        assertEquals(0, files.invalidateNoteStateCalls)
        assertEquals(0L, files.noteImageRevision.value)
    }

    @Test
    fun concurrentCommitPointerThroughASymlinkAliasIsNotDeleted() = runBlocking {
        val target = cacheFile("FRESH002")
        val aliasDir = File(tempFolder.root, "alias_fresh002")
        Files.createSymbolicLink(aliasDir.toPath(), File(cacheDir, "FRESH002").toPath())
        val aliasPath = File(aliasDir, "Paper.pdf").absolutePath
        metadata.putAttachment(
            pdfAttachment("FRESH002", "Paper.pdf").copy(
                localCachePath = aliasPath,
                lastOpenedAt = 9L
            )
        )

        val deleted = manager.removeStaleCachePaths(listOf(target.absolutePath))

        assertEquals("a fresh commit must not be deleted", 0, deleted)
        assertTrue(target.exists())
        assertTrue(target.parentFile!!.exists())
        assertEquals(aliasPath, metadata.attachments.getValue("FRESH002").localCachePath)
        assertTrue(files.invalidated.isEmpty())
        assertTrue(files.digestInvalidations.isEmpty())
        assertEquals(0, files.invalidateNoteStateCalls)
        assertEquals(0L, files.noteImageRevision.value)
    }

    @Test
    fun activeOperationWithMissingRowIsSkipped() = runBlocking {
        val target = cacheFile("ACTIVE001")
        files.activeKeys = listOf("ACTIVE001")

        val deleted = manager.removeStaleCachePaths(listOf(target.absolutePath))

        assertEquals(0, deleted)
        assertTrue(target.exists())
        assertTrue(files.invalidated.isEmpty())
        assertTrue(files.digestInvalidations.isEmpty())
        assertEquals(0, files.invalidateNoteStateCalls)
        assertEquals(0L, files.noteImageRevision.value)
        assertTrue(metadata.attachments.isEmpty())
    }

    @Test
    fun activeOperationWithClearedPointerIsSkipped() = runBlocking {
        val target = cacheFile("ACTIVE002")
        metadata.putAttachment(row("ACTIVE002", target))
        metadata.clearAttachmentCache("ACTIVE002")
        files.activeKeys = listOf("ACTIVE002")

        val deleted = manager.removeStaleCachePaths(listOf(target.absolutePath))

        assertEquals(0, deleted)
        assertTrue(target.exists())
        assertTrue(files.invalidated.isEmpty())
        assertTrue(files.digestInvalidations.isEmpty())
        assertEquals(0, files.invalidateNoteStateCalls)
        assertEquals(0L, files.noteImageRevision.value)
        assertNull(metadata.attachments.getValue("ACTIVE002").localCachePath)
    }

    @Test
    fun activeOperationWithMissingTargetFileIsSkippedWithoutStateInvalidation() = runBlocking {
        val key = "ACTIVE003"
        File(cacheDir, key).mkdirs()
        val missingTarget = File(File(cacheDir, key), "Paper.pdf")
        metadata.putAttachment(row(key, missingTarget))
        files.activeKeys = listOf(key)

        val deleted = manager.removeStaleCachePaths(listOf(missingTarget.absolutePath))

        assertEquals(0, deleted)
        assertFalse(missingTarget.exists())
        assertTrue("an active key skip must not invalidate states", files.invalidated.isEmpty())
        assertEquals(0, files.invalidateNoteStateCalls)
        assertEquals(0L, files.noteImageRevision.value)
    }

    @Test
    fun activeKeyRegisteringDuringTheRowLookupStillSkipsThePath() = runBlocking {
        val key = "LATE0009"
        val target = cacheFile(key)
        metadata.putAttachment(row(key, target))
        metadata.clearAttachmentCache(key)
        val store = object : AttachmentCacheMetadataStore by metadata {
            override suspend fun getAttachmentByKey(attachmentKey: String): AttachmentEntity? {
                if (attachmentKey == key) files.activeKeys = listOf(key)
                return metadata.getAttachmentByKey(attachmentKey)
            }
        }
        manager = managerWith(store)
        files.activeKeys = emptyList()

        val deleted = manager.removeStaleCachePaths(listOf(target.absolutePath))

        assertEquals(listOf(key), files.activeKeys)
        assertEquals("active keys must be refreshed after the row read", 0, deleted)
        assertTrue(target.exists())
        assertTrue(files.invalidated.isEmpty())
        assertEquals(0L, files.noteImageRevision.value)
    }

    @Test
    fun rowLookupFailureSkipsThePathConservatively() = runBlocking {
        val key = "DBFAIL01"
        val target = cacheFile(key)
        metadata.putAttachment(row(key, target))
        var lookups = 0
        val store = object : AttachmentCacheMetadataStore by metadata {
            override suspend fun getAttachmentByKey(attachmentKey: String): AttachmentEntity? {
                lookups++
                if (attachmentKey == key) throw IOException("simulated row read failure")
                return metadata.getAttachmentByKey(attachmentKey)
            }
        }
        manager = managerWith(store)

        val deleted = manager.removeStaleCachePaths(listOf(target.absolutePath))

        assertEquals(1, lookups)
        assertEquals("a failed row lookup must skip the path", 0, deleted)
        assertTrue(target.exists())
        assertTrue(files.invalidated.isEmpty())
        assertTrue(files.digestInvalidations.isEmpty())
        assertEquals(0, files.invalidateNoteStateCalls)
        assertEquals(target.absolutePath, metadata.attachments.getValue(key).localCachePath)
    }

    @Test
    fun liveRowWhosePointerCannotBeCanonicalizedIsTreatedAsAConcurrentCommit() = runBlocking {
        val loops = tempFolder.newFolder("loops2")
        Files.createSymbolicLink(File(loops, "a").toPath(), File(loops, "b").toPath())
        Files.createSymbolicLink(File(loops, "b").toPath(), File(loops, "a").toPath())
        val target = cacheFile("LOOP0001")
        // A child path under the looping link cannot be canonicalized (ELOOP); the bare loop
        // link itself is reported as a lexically resolved path by File.canonicalFile.
        val pointer = File(File(loops, "a"), "Paper.pdf").absolutePath
        metadata.putAttachment(
            pdfAttachment("LOOP0001", "Paper.pdf").copy(
                localCachePath = pointer,
                lastOpenedAt = 9L
            )
        )

        val deleted = manager.removeStaleCachePaths(listOf(target.absolutePath))

        assertEquals(0, deleted)
        assertTrue(target.exists())
        assertTrue(files.invalidated.isEmpty())
        assertTrue(files.digestInvalidations.isEmpty())
        assertEquals(0, files.invalidateNoteStateCalls)
        assertEquals(0L, files.noteImageRevision.value)
        assertEquals(pointer, metadata.attachments.getValue("LOOP0001").localCachePath)
    }

    @Test
    fun mixedListOnlySkipsActiveAndFreshCommits() = runBlocking {
        files.activeKeys = listOf("ACTIVE001")
        val activeFile = cacheFile("ACTIVE001")
        metadata.putAttachment(row("ACTIVE001", activeFile))
        metadata.clearAttachmentCache("ACTIVE001")
        val freshFile = cacheFile("FRESH001")
        metadata.putAttachment(row("FRESH001", freshFile, lastOpenedAt = 5L))
        val staleFile = cacheFile("STALE003")
        metadata.putAttachment(row("STALE003", staleFile))
        metadata.clearAttachmentCache("STALE003")
        val missingTarget = File(File(cacheDir, "MISS0003").apply { mkdirs() }, "Paper.pdf")
        metadata.putAttachment(pdfAttachment("MISS0003", "Paper.pdf"))

        val deleted = manager.removeStaleCachePaths(
            listOf(
                activeFile.absolutePath,
                freshFile.absolutePath,
                staleFile.absolutePath,
                missingTarget.absolutePath
            )
        )

        assertEquals(1, deleted)
        assertTrue(activeFile.exists())
        assertTrue(freshFile.exists())
        assertFalse(staleFile.exists())
        assertFalse(File(cacheDir, "STALE003").exists())
        assertEquals(
            listOf(staleFile.canonicalPath),
            files.digestInvalidations.map { File(it).canonicalPath }
        )
        assertEquals(
            "only the stale and missing keys may be invalidated",
            listOf("STALE003", "MISS0003"),
            files.invalidated
        )
        assertEquals(1, files.invalidateNoteStateCalls)
        assertEquals(1L, files.noteImageRevision.value)
    }

    @Test
    fun tombstonedRowStillAllowsDeletionAndInvalidation() = runBlocking {
        val target = cacheFile("DEAD0001")
        metadata.putAttachment(row("DEAD0001", target, isDeleted = true))
        files.activeKeys = emptyList()

        val deleted = manager.removeStaleCachePaths(listOf(target.absolutePath))

        assertEquals(1, deleted)
        assertFalse(target.exists())
        assertFalse(File(cacheDir, "DEAD0001").exists())
        assertEquals(
            listOf(target.canonicalPath),
            files.digestInvalidations.map { File(it).canonicalPath }
        )
        assertEquals(listOf("DEAD0001"), files.invalidated)
        assertEquals(1, files.invalidateNoteStateCalls)
        assertEquals(1L, files.noteImageRevision.value)
        assertTrue(metadata.attachments.getValue("DEAD0001").isDeleted)
        assertEquals(target.absolutePath, metadata.attachments.getValue("DEAD0001").localCachePath)
    }

    @Test
    fun clearedPointerRowStillDeletesAndInvalidates() = runBlocking {
        val target = cacheFile("STALE001")
        metadata.putAttachment(row("STALE001", target))
        metadata.clearAttachmentCache("STALE001")

        val deleted = manager.removeStaleCachePaths(listOf(target.absolutePath))

        assertEquals(1, deleted)
        assertFalse(target.exists())
        assertFalse(File(cacheDir, "STALE001").exists())
        assertEquals(
            listOf(target.canonicalPath),
            files.digestInvalidations.map { File(it).canonicalPath }
        )
        assertEquals(listOf("STALE001"), files.invalidated)
        assertEquals(1, files.invalidateNoteStateCalls)
        assertEquals(1L, files.noteImageRevision.value)
        assertFalse(metadata.attachments.getValue("STALE001").isDeleted)
        assertNull(metadata.attachments.getValue("STALE001").localCachePath)
    }

    @Test
    fun pointerMovedElsewhereStillDeletesTheOldTarget() = runBlocking {
        val target = cacheFile("MOVE0001")
        val newFile = cacheFile("MOVE0001", "Renamed.pdf")
        metadata.putAttachment(row("MOVE0001", newFile, lastOpenedAt = 9L))

        val deleted = manager.removeStaleCachePaths(listOf(target.absolutePath))

        assertEquals(1, deleted)
        assertFalse(target.exists())
        assertTrue(newFile.exists())
        assertEquals(
            listOf(target.canonicalPath),
            files.digestInvalidations.map { File(it).canonicalPath }
        )
        assertEquals(listOf("MOVE0001"), files.invalidated)
        assertEquals(1L, files.noteImageRevision.value)
        assertEquals(newFile.absolutePath, metadata.attachments.getValue("MOVE0001").localCachePath)
    }

    @Test
    fun missingRowStillDeletesAndInvalidates() = runBlocking {
        val target = cacheFile("STALE002")

        val deleted = manager.removeStaleCachePaths(listOf(target.absolutePath))

        assertEquals(1, deleted)
        assertFalse(target.exists())
        assertFalse(File(cacheDir, "STALE002").exists())
        assertEquals(
            listOf(target.canonicalPath),
            files.digestInvalidations.map { File(it).canonicalPath }
        )
        assertEquals(listOf("STALE002"), files.invalidated)
        assertEquals(1, files.invalidateNoteStateCalls)
        assertEquals(1L, files.noteImageRevision.value)
        assertTrue(metadata.attachments.isEmpty())
    }

    @Test
    fun missingFileWithoutActiveOperationStillInvalidatesState() = runBlocking {
        val m1 = "MISS0001"
        File(cacheDir, m1).mkdirs()
        val t1 = File(File(cacheDir, m1), "Paper.pdf")
        metadata.putAttachment(row(m1, t1))
        val m2 = "MISS0002"
        File(cacheDir, m2).mkdirs()
        val t2 = File(File(cacheDir, m2), "Paper.pdf")
        metadata.putAttachment(pdfAttachment(m2, "Paper.pdf"))
        files.activeKeys = emptyList()

        val deleted = manager.removeStaleCachePaths(listOf(t1.absolutePath, t2.absolutePath))

        assertEquals(0, deleted)
        assertFalse(t1.exists())
        assertFalse(t2.exists())
        assertEquals(listOf(m1, m2), files.invalidated)
        assertTrue(files.digestInvalidations.isEmpty())
        assertEquals(1, files.invalidateNoteStateCalls)
        assertEquals(1L, files.noteImageRevision.value)
    }
}
