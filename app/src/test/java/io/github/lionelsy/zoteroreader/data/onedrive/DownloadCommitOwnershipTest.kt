package io.github.lionelsy.zoteroreader.data.onedrive

import io.github.lionelsy.zoteroreader.R
import io.github.lionelsy.zoteroreader.ResourceFileAppStrings
import io.github.lionelsy.zoteroreader.data.db.AttachmentEntity
import io.github.lionelsy.zoteroreader.data.prefs.AppPreferences
import io.github.lionelsy.zoteroreader.domain.DownloadState
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import okhttp3.OkHttpClient
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okio.Buffer
import org.junit.After
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.nio.file.Files
import java.security.MessageDigest
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

/**
 * H1-04 red-existing coverage for commit ownership: a post-commit refresh failure must not delete
 * the committed copy, a rollback must clear a pointer only while it still names the committed
 * path, and commit cleanup must keep files referenced by the latest row and never sweep a
 * symlink. The `.part` sibling guard already passes on the baseline.
 *
 * Only symbols present in the baseline are referenced here.
 */
class DownloadCommitOwnershipTest {

    private val strings = ResourceFileAppStrings()

    @get:Rule
    val tempFolder = TemporaryFolder()

    private lateinit var server: MockWebServer
    private lateinit var cacheDir: File
    private lateinit var prefs: AppPreferences
    private lateinit var metadata: FakeAttachmentCacheMetadataStore
    private lateinit var fileManager: OneDriveFileManager

    private val key = "KEY00001"
    private val oldBytes = "%PDF-1.7 old copy".toByteArray().copyOf(PDF_SIZE)
    private val newBytes = "%PDF-1.7 new copy".toByteArray().copyOf(PDF_SIZE)
    private val otherBytes = "%PDF-1.7 other copy".toByteArray().copyOf(PDF_SIZE)
    private val winningBytes = "%PDF-1.7 winning copy".toByteArray().copyOf(PDF_SIZE)
    private val outsideBytes = "%PDF-1.7 outside copy".toByteArray().copyOf(PDF_SIZE)
    private var downloadSequence = 0

    @Before
    fun setUp() {
        server = MockWebServer().apply { start() }
        cacheDir = tempFolder.root.canonicalFile
        prefs = AppPreferences.createForTesting(strings = strings).apply {
            oneDriveBasePath = "Zotero/storage"
        }
        metadata = FakeAttachmentCacheMetadataStore()
        fileManager = newGraphFileManager(
            cacheDir = cacheDir,
            metadata = metadata,
            prefs = prefs,
            authService = FakeOneDriveAuthService(tokenProvider = { Result.success("test-access-token") }),
            server = server,
            strings = strings
        )
    }

    @After
    fun tearDown() {
        server.shutdown()
    }

    private fun newManager(store: AttachmentCacheMetadataStore): OneDriveFileManager =
        OneDriveFileManager(
            cacheRootDir = cacheDir,
            metadataStore = store,
            prefs = prefs,
            authService = FakeOneDriveAuthService(tokenProvider = { Result.success("test-access-token") }),
            okHttpClient = OkHttpClient.Builder()
                .connectTimeout(5, TimeUnit.SECONDS)
                .readTimeout(10, TimeUnit.SECONDS)
                .build(),
            graphBaseUrl = server.url("/").toString(),
            strings = strings
        )

    private fun md5Of(bytes: ByteArray): String =
        MessageDigest.getInstance("MD5").digest(bytes).joinToString("") { "%02x".format(it.toInt() and 0xFF) }

    private fun seedRow(
        md5: String? = md5Of(newBytes),
        filename: String = "Paper.pdf",
        version: Long = 1L,
        localCachePath: String? = null,
        remoteETag: String? = null,
        cachedSizeBytes: Long = 0L,
        isDeleted: Boolean = false
    ): AttachmentEntity = AttachmentEntity(
        key = key,
        parentItemKey = "ITEM0001",
        filename = filename,
        contentType = "application/pdf",
        md5 = md5,
        localCachePath = localCachePath,
        remoteETag = remoteETag,
        cachedSizeBytes = cachedSizeBytes,
        version = version,
        isDeleted = isDeleted
    )

    private fun currentRow(): AttachmentEntity = metadata.attachments.getValue(key)

    private fun jsonString(value: String): String =
        "\"" + value.replace("\\", "\\\\").replace("\"", "\\\"") + "\""

    private fun metadataJson(name: String, eTag: String, downloadPath: String, size: Int): String =
        """
        {
          "id": "drive-item-ownership",
          "name": ${jsonString(name)},
          "size": $size,
          "eTag": ${jsonString(eTag)},
          "@microsoft.graph.downloadUrl": ${jsonString(server.url(downloadPath).toString())}
        }
        """.trimIndent()

    private fun enqueueDownload(
        bytes: ByteArray,
        name: String = "Paper.pdf",
        eTag: String = "\"etag-v1\""
    ) {
        downloadSequence++
        val downloadPath = "/download/ownership-$downloadSequence"
        server.enqueue(
            MockResponse().setResponseCode(200).setBody(metadataJson(name, eTag, downloadPath, bytes.size))
        )
        server.enqueue(MockResponse().setResponseCode(200).setBody(Buffer().write(bytes)))
    }

    private fun assertIdentityFailure(result: Result<File>, expectedReason: String) {
        assertTrue("expected a failure, got ${result.getOrNull()}", result.isFailure)
        val failure = result.exceptionOrNull()
        assertNotNull("expected a failure exception", failure)
        assertFalse("identity rejection must not be a SafeDownloadException", failure is SafeDownloadException)
        val message = failure?.message.orEmpty()
        assertTrue(
            "stable message prefix missing: $message",
            message.startsWith("Attachment publish identity changed: ")
        )
        assertTrue("expected reason $expectedReason in message: $message", message.contains(expectedReason))
    }

    private fun assertNoPartFiles() {
        val leftovers = File(cacheDir, key).listFiles()
            ?.filter { it.name.endsWith(".part", ignoreCase = true) }
            .orEmpty()
        assertTrue("no .part files may remain: $leftovers", leftovers.isEmpty())
    }

    /**
     * Runs [call] on the IO dispatcher, blocks it at [checkpoint], runs [whileStalled] from the
     * test thread, then releases the hook and awaits the result (template of
     * `DownloadCancelCommitWindowTest.runStalledAtCheckpoint`).
     */
    private suspend fun runStalledAtCheckpoint(
        manager: OneDriveFileManager,
        checkpoint: DownloadCommitCheckpoint,
        whileStalled: () -> Unit,
        call: suspend () -> Result<File>
    ): Result<File> = coroutineScope {
        val reached = CountDownLatch(1)
        val release = CountDownLatch(1)
        manager.onDownloadCommitCheckpoint = { at ->
            if (at == checkpoint) {
                reached.countDown()
                release.await(5, TimeUnit.SECONDS)
            }
        }
        var result: Result<File>? = null
        val job = launch(Dispatchers.IO) { result = call() }
        try {
            assertTrue("download did not reach $checkpoint", reached.await(5, TimeUnit.SECONDS))
            whileStalled()
        } finally {
            release.countDown()
        }
        withTimeout(5_000L) { job.join() }
        manager.onDownloadCommitCheckpoint = null
        requireNotNull(result) { "the download did not return a result" }
    }

    @Test
    fun refreshFlagFailureAfterCommitKeepsFileAndPointer() = runBlocking {
        val row = seedRow(md5 = md5Of(newBytes))
        metadata.putAttachment(row)
        val store = DelegatingStore(metadata).apply {
            refreshFailure = IllegalStateException("refresh boom")
        }
        val manager = newManager(store)
        enqueueDownload(newBytes, eTag = "\"etag-v1\"")
        val target = File(File(cacheDir, key), "Paper.pdf")

        val result = manager.ensureCachedAttachment(row)

        assertTrue("a post-commit refresh failure must be swallowed: ${result.exceptionOrNull()}", result.isSuccess)
        assertTrue("the committed target must survive: $target", target.exists())
        assertArrayEquals(newBytes, target.readBytes())
        assertEquals(target.absolutePath, currentRow().localCachePath)
        assertEquals(newBytes.size.toLong(), currentRow().cachedSizeBytes)
        assertTrue(
            "the committed copy must be reported as cached",
            manager.downloadStates.value[key] is DownloadState.Cached
        )
        assertEquals(2, server.requestCount)
        assertTrue("no notice may be posted for a matching download", manager.cacheNotices.value.isEmpty())
    }

    @Test
    fun rollbackNeverClearsANewerPointerObservedAfterTheRead() = runBlocking {
        val row = seedRow(md5 = md5Of(newBytes))
        metadata.putAttachment(row)
        val store = DelegatingStore(metadata)
        val manager = newManager(store)
        val target = File(File(cacheDir, key), "Paper.pdf")
        val otherFile = File(File(cacheDir, key), "Paper_other.pdf")
        enqueueDownload(newBytes, eTag = "\"etag-v1\"")

        val result = runStalledAtCheckpoint(
            manager = manager,
            checkpoint = DownloadCommitCheckpoint.CACHE_POINTER_WRITTEN,
            whileStalled = {
                target.delete()
                otherFile.writeBytes(otherBytes)
                metadata.putAttachment(
                    row.copy(
                        localCachePath = otherFile.absolutePath,
                        cachedSizeBytes = otherBytes.size.toLong(),
                        lastOpenedAt = 5L
                    )
                )
            }
        ) { manager.ensureCachedAttachment(row) }

        val failure = result.exceptionOrNull()
        assertTrue("expected the readability failure, got ${result.getOrNull()}", result.isFailure)
        assertTrue("expected SafeDownloadException, got $failure", failure is SafeDownloadException)
        assertEquals(strings[R.string.data_onedrive_file_cached_file_unreadable], failure?.message)
        assertFalse(
            "the readability rollback is not an identity rejection",
            failure?.message.orEmpty().startsWith("Attachment publish identity changed: ")
        )
        assertEquals("the conditional clear must be attempted exactly once", 1, store.clearPathCalls.size)
        assertEquals(target.absolutePath, store.clearPathCalls.single())
        assertEquals(1, store.clearPathResults.size)
        assertEquals(0, store.clearPathResults.single())
        val after = currentRow()
        assertEquals(otherFile.absolutePath, after.localCachePath)
        assertEquals(otherBytes.size.toLong(), after.cachedSizeBytes)
        assertEquals(5L, after.lastOpenedAt)
        assertTrue("the newer winner file must survive", otherFile.exists())
        assertFalse("the unreadable target must not exist", target.exists())
        assertNull("the failed download must converge to Idle", manager.downloadStates.value[key])
        assertTrue("no notice may be posted", manager.cacheNotices.value.isEmpty())
        assertEquals(2, server.requestCount)
    }

    @Test
    fun cleanupAfterCommitRejectionKeepsAFileReferencedByTheCurrentRow() = runBlocking {
        val row = seedRow(md5 = md5Of(newBytes))
        metadata.putAttachment(row)
        val target = File(File(cacheDir, key), "Paper.pdf")
        enqueueDownload(newBytes, eTag = "\"etag-v1\"")

        val result = runStalledAtCheckpoint(
            manager = fileManager,
            checkpoint = DownloadCommitCheckpoint.FILE_REPLACED,
            whileStalled = {
                metadata.putAttachment(
                    row.copy(
                        filename = "Renamed.pdf",
                        localCachePath = target.absolutePath,
                        remoteETag = "\"etag-keep\"",
                        cachedSizeBytes = newBytes.size.toLong()
                    )
                )
            }
        ) { fileManager.ensureCachedAttachment(row) }

        assertIdentityFailure(result, "FILENAME_CHANGED")
        assertTrue("a file referenced by the current row must be kept", target.exists())
        assertArrayEquals(newBytes, target.readBytes())
        val after = currentRow()
        assertEquals(target.absolutePath, after.localCachePath)
        assertEquals("\"etag-keep\"", after.remoteETag)
        assertNoPartFiles()
        assertTrue("identity rejection must post no notice", fileManager.cacheNotices.value.isEmpty())
        assertNull("identity rejection must converge to Idle", fileManager.downloadStates.value[key])
        assertEquals(2, server.requestCount)
    }

    @Test
    fun conditionalUpdateRejectionLeavesStaleSiblingsUntouched() = runBlocking {
        val row = seedRow(md5 = md5Of(newBytes))
        metadata.putAttachment(row)
        val keyDir = File(cacheDir, key).apply { mkdirs() }
        val staleSibling = File(keyDir, "Old.pdf").apply { writeBytes(oldBytes) }
        val target = File(keyDir, "Paper.pdf")
        enqueueDownload(newBytes, eTag = "\"etag-v1\"")

        val result = runStalledAtCheckpoint(
            manager = fileManager,
            checkpoint = DownloadCommitCheckpoint.FILE_REPLACED,
            whileStalled = {
                metadata.putAttachment(row.copy(version = 2L))
            }
        ) { fileManager.ensureCachedAttachment(row) }

        assertIdentityFailure(result, "VERSION_CHANGED")
        assertFalse("the rejected target must not exist", target.exists())
        assertTrue("a stale sibling must not be swept on a rejected commit", staleSibling.exists())
        val after = currentRow()
        assertNull(after.localCachePath)
        assertNull(after.remoteETag)
        assertEquals(0L, after.cachedSizeBytes)
        assertNoPartFiles()
        assertTrue("identity rejection must post no notice", fileManager.cacheNotices.value.isEmpty())
        assertNull("identity rejection must converge to Idle", fileManager.downloadStates.value[key])
        assertEquals(2, server.requestCount)
    }

    @Test
    fun newWinnerSiblingReferencedByTheLatestRowIsNotSwept() = runBlocking {
        val row = seedRow(md5 = md5Of(newBytes))
        metadata.putAttachment(row)
        val keyDir = File(cacheDir, key).apply { mkdirs() }
        val winningFile = File(keyDir, "New.pdf").apply { writeBytes(winningBytes) }
        val target = File(keyDir, "Paper.pdf")
        enqueueDownload(newBytes, eTag = "\"etag-v1\"")

        val result = runStalledAtCheckpoint(
            manager = fileManager,
            checkpoint = DownloadCommitCheckpoint.FILE_REPLACED,
            whileStalled = {
                metadata.putAttachment(
                    row.copy(
                        version = 2L,
                        localCachePath = winningFile.absolutePath,
                        remoteETag = "\"etag-win\"",
                        cachedSizeBytes = winningBytes.size.toLong()
                    )
                )
            }
        ) { fileManager.ensureCachedAttachment(row) }

        assertIdentityFailure(result, "VERSION_CHANGED")
        assertTrue("the new winning sibling must survive", winningFile.exists())
        assertArrayEquals(winningBytes, winningFile.readBytes())
        assertFalse("the rejected target must not exist", target.exists())
        val after = currentRow()
        assertEquals(winningFile.absolutePath, after.localCachePath)
        assertEquals("\"etag-win\"", after.remoteETag)
        assertNoPartFiles()
        assertTrue("identity rejection must post no notice", fileManager.cacheNotices.value.isEmpty())
        assertNull("identity rejection must converge to Idle", fileManager.downloadStates.value[key])
        assertEquals(2, server.requestCount)
    }

    @Test
    fun symlinkInsideTheKeyDirectoryIsNotSweptByCommitCleanup() = runBlocking {
        val row = seedRow(md5 = md5Of(newBytes))
        metadata.putAttachment(row)
        val keyDir = File(cacheDir, key).apply { mkdirs() }
        val outsideDir = tempFolder.newFolder("outside").canonicalFile
        val outsideTarget = File(outsideDir, "outsideTarget.pdf").apply { writeBytes(outsideBytes) }
        val link = File(keyDir, "link.pdf")
        Files.createSymbolicLink(link.toPath(), outsideTarget.toPath())
        val target = File(keyDir, "Paper.pdf")
        enqueueDownload(newBytes, eTag = "\"etag-v1\"")

        val result = fileManager.ensureCachedAttachment(row)

        assertTrue("expected success, got ${result.exceptionOrNull()}", result.isSuccess)
        assertTrue("target must exist", target.exists())
        assertArrayEquals(newBytes, target.readBytes())
        assertEquals(target.absolutePath, currentRow().localCachePath)
        assertTrue("the symlink must not be swept by commit cleanup", link.exists())
        assertTrue("the symlink must remain a symbolic link", Files.isSymbolicLink(link.toPath()))
        assertTrue("the symlink target must remain", outsideTarget.exists())
        assertArrayEquals(outsideBytes, outsideTarget.readBytes())
        assertNoPartFiles()
        assertTrue(
            "the committed copy must be reported as cached",
            fileManager.downloadStates.value[key] is DownloadState.Cached
        )
        assertTrue("no notice may be posted for a matching download", fileManager.cacheNotices.value.isEmpty())
        assertEquals(2, server.requestCount)
    }

    /**
     * [GREEN_GUARD] Baseline passes this regression guard; it is not red evidence.
     *
     * Commit cleanup must keep a `.part` sibling that does not belong to this operation.
     */
    @Test
    fun activePartSiblingIsNotSweptByCommitCleanup() = runBlocking {
        val row = seedRow(md5 = md5Of(newBytes))
        metadata.putAttachment(row)
        val keyDir = File(cacheDir, key).apply { mkdirs() }
        val activePartSibling = File(keyDir, "Paper.pdf.x8a1b2c3.part").apply {
            writeBytes("partial".toByteArray())
        }
        val target = File(keyDir, "Paper.pdf")
        enqueueDownload(newBytes, eTag = "\"etag-v1\"")

        val result = fileManager.ensureCachedAttachment(row)

        assertTrue("expected success, got ${result.exceptionOrNull()}", result.isSuccess)
        assertTrue("the .part sibling must not be swept", activePartSibling.exists())
        assertTrue("target must exist", target.exists())
        assertEquals(59L, target.length())
        assertArrayEquals(newBytes, target.readBytes())
        assertEquals(target.absolutePath, currentRow().localCachePath)
        assertTrue(
            "the committed copy must be reported as cached",
            fileManager.downloadStates.value[key] is DownloadState.Cached
        )
        assertTrue("no notice may be posted for a matching download", fileManager.cacheNotices.value.isEmpty())
        assertEquals(2, server.requestCount)
    }

    /**
     * Test-local baseline-only store wrapper. It forwards every existing interface member to the
     * backing store and adds hooks for the existing refresh and conditional-clear members; it
     * never overrides or references any API added by the fix.
     */
    private class DelegatingStore(
        private val delegate: AttachmentCacheMetadataStore
    ) : AttachmentCacheMetadataStore {

        var refreshFailure: Throwable? = null
        val clearPathCalls = CopyOnWriteArrayList<String>()
        val clearPathResults = CopyOnWriteArrayList<Int>()

        override suspend fun getAttachmentByKey(attachmentKey: String): AttachmentEntity? =
            delegate.getAttachmentByKey(attachmentKey)

        override suspend fun getCachedAttachmentsOrderByLru(): List<AttachmentEntity> =
            delegate.getCachedAttachmentsOrderByLru()

        override suspend fun updateAttachmentCache(
            attachmentKey: String,
            localCachePath: String?,
            remoteETag: String?,
            cachedSizeBytes: Long,
            lastOpenedAt: Long
        ) {
            delegate.updateAttachmentCache(
                attachmentKey = attachmentKey,
                localCachePath = localCachePath,
                remoteETag = remoteETag,
                cachedSizeBytes = cachedSizeBytes,
                lastOpenedAt = lastOpenedAt
            )
        }

        override suspend fun updateAttachmentLastOpened(attachmentKey: String, lastOpenedAt: Long) {
            delegate.updateAttachmentLastOpened(attachmentKey, lastOpenedAt)
        }

        override suspend fun clearAttachmentCache(attachmentKey: String) {
            delegate.clearAttachmentCache(attachmentKey)
        }

        override suspend fun clearAttachmentCacheIfPathMatches(
            attachmentKey: String,
            expectedPath: String
        ): Int {
            clearPathCalls.add(expectedPath)
            val result = delegate.clearAttachmentCacheIfPathMatches(attachmentKey, expectedPath)
            clearPathResults.add(result)
            return result
        }

        override suspend fun clearAllAttachmentCaches() {
            delegate.clearAllAttachmentCaches()
        }

        override suspend fun refreshItemAttachmentFlags(itemKey: String) {
            refreshFailure?.let { throw it }
            delegate.refreshItemAttachmentFlags(itemKey)
        }

        override suspend fun refreshAllItemAttachmentFlags() {
            delegate.refreshAllItemAttachmentFlags()
        }

        override suspend fun getCollectionTreeKeys(rootCollectionKey: String): List<String> =
            delegate.getCollectionTreeKeys(rootCollectionKey)

        override suspend fun getPdfAttachmentsInCollections(collectionKeys: List<String>): List<AttachmentEntity> =
            delegate.getPdfAttachmentsInCollections(collectionKeys)
    }

    private companion object {
        const val PDF_SIZE = 59
    }
}
