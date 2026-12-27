package io.github.lionelsy.zoteroreader.data.onedrive

import io.github.lionelsy.zoteroreader.ResourceFileAppStrings
import io.github.lionelsy.zoteroreader.data.db.AttachmentEntity
import io.github.lionelsy.zoteroreader.data.prefs.AppPreferences
import io.github.lionelsy.zoteroreader.domain.CacheNoticeKind
import io.github.lionelsy.zoteroreader.domain.DownloadState
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import okhttp3.mockwebserver.Dispatcher
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.RecordedRequest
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
import java.security.MessageDigest
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

/**
 * H1-04 red-existing coverage: a download must never publish the bytes of an older transfer under
 * a metadata row whose identity changed while the transfer was in flight (version bump, rename,
 * deletion, row removal, stale caller filename), and a self-healed cache hit must keep working.
 *
 * The file uses only symbols that exist in the baseline, so it compiles against it and only the
 * GREEN_GUARD method passes before the fix.
 */
class HealthNewVersionDuringDownloadTest {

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
    private val freshBytes = "%PDF-1.7 fresh local copy".toByteArray().copyOf(PDF_SIZE)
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

    private fun md5Of(bytes: ByteArray): String =
        MessageDigest.getInstance("MD5").digest(bytes).joinToString("") { "%02x".format(it.toInt() and 0xFF) }

    private fun seedRow(
        md5: String? = md5Of(oldBytes),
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
          "id": "drive-item-health",
          "name": ${jsonString(name)},
          "size": $size,
          "eTag": ${jsonString(eTag)},
          "@microsoft.graph.downloadUrl": ${jsonString(server.url(downloadPath).toString())}
        }
        """.trimIndent()

    private fun metadataResponse(name: String, eTag: String, downloadPath: String, size: Int): MockResponse =
        MockResponse().setResponseCode(200).setBody(metadataJson(name, eTag, downloadPath, size))

    private fun enqueueDownload(
        bytes: ByteArray,
        name: String = "Paper.pdf",
        eTag: String = "\"etag-v1\""
    ) {
        downloadSequence++
        val downloadPath = "/download/health-$downloadSequence"
        server.enqueue(metadataResponse(name, eTag, downloadPath, bytes.size))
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
        assertTrue("no .part files may remain in the key directory: $leftovers", leftovers.isEmpty())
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
    fun healthNewVersionDuringDownloadRefusesToPublishOldBytesUnderANewRowVersion() = runBlocking {
        val row = seedRow(md5 = md5Of(oldBytes))
        metadata.putAttachment(row)
        enqueueDownload(oldBytes, eTag = "\"etag-old\"")

        val result = runStalledAtCheckpoint(
            manager = fileManager,
            checkpoint = DownloadCommitCheckpoint.FILE_REPLACED,
            whileStalled = {
                metadata.putAttachment(row.copy(version = 2L, md5 = md5Of(newBytes)))
            }
        ) { fileManager.ensureCachedAttachment(row) }

        assertIdentityFailure(result, "VERSION_CHANGED")
        val target = File(File(cacheDir, key), "Paper.pdf")
        assertFalse("the rejected download must not leave the old bytes as target", target.exists())
        assertNoPartFiles()
        val afterReject = currentRow()
        assertNull("a rejected publish must not write the cache pointer", afterReject.localCachePath)
        assertNull("a rejected publish must not write an eTag", afterReject.remoteETag)
        assertEquals(0L, afterReject.cachedSizeBytes)
        assertTrue("identity rejection must post no notice", fileManager.cacheNotices.value.isEmpty())
        assertNull("identity rejection must converge to Idle", fileManager.downloadStates.value[key])
        assertEquals(2, server.requestCount)

        enqueueDownload(newBytes, eTag = "\"etag-v2\"")
        val second = fileManager.ensureCachedAttachment(currentRow())
        assertTrue("the next open of the new version must succeed: ${second.exceptionOrNull()}", second.isSuccess)
        assertArrayEquals(newBytes, second.getOrThrow().readBytes())
        assertEquals(target.absolutePath, currentRow().localCachePath)
        assertEquals("\"etag-v2\"", currentRow().remoteETag)
        assertEquals(4, server.requestCount)
    }

    @Test
    fun renameDuringDownloadIsNotCommittedAndTheRenamedRowOpensTheNextDownload() = runBlocking {
        val row = seedRow(md5 = md5Of(oldBytes))
        metadata.putAttachment(row)
        enqueueDownload(oldBytes, eTag = "\"etag-old\"")

        val result = runStalledAtCheckpoint(
            manager = fileManager,
            checkpoint = DownloadCommitCheckpoint.FILE_REPLACED,
            whileStalled = {
                metadata.putAttachment(row.copy(filename = "Renamed.pdf", md5 = md5Of(newBytes)))
            }
        ) { fileManager.ensureCachedAttachment(row) }

        assertIdentityFailure(result, "FILENAME_CHANGED")
        assertNull("a rejected publish must not write the cache pointer", currentRow().localCachePath)
        assertFalse("Paper.pdf must not exist after the rejection", File(File(cacheDir, key), "Paper.pdf").exists())
        assertNoPartFiles()
        assertTrue("identity rejection must post no notice", fileManager.cacheNotices.value.isEmpty())
        assertNull("identity rejection must converge to Idle", fileManager.downloadStates.value[key])
        assertEquals(2, server.requestCount)

        enqueueDownload(newBytes, name = "Renamed.pdf", eTag = "\"etag-v2\"")
        val reopened = fileManager.ensureCachedAttachment(currentRow())
        assertTrue("the renamed row must open the next download: ${reopened.exceptionOrNull()}", reopened.isSuccess)
        assertArrayEquals(newBytes, reopened.getOrThrow().readBytes())
        val pointer = currentRow().localCachePath
        assertTrue("pointer must end with Renamed.pdf: $pointer", pointer?.endsWith("Renamed.pdf") == true)
        assertEquals("\"etag-v2\"", currentRow().remoteETag)
        assertTrue("no accepted-mismatch notice may be posted", fileManager.cacheNotices.value.isEmpty())
        assertEquals(4, server.requestCount)
    }

    @Test
    fun deleteDuringDownloadIsNotCommittedAndLeavesTheDeletedRowUnpointed() = runBlocking {
        val row = seedRow(md5 = md5Of(oldBytes))
        metadata.putAttachment(row)
        enqueueDownload(oldBytes, eTag = "\"etag-v1\"")

        val result = runStalledAtCheckpoint(
            manager = fileManager,
            checkpoint = DownloadCommitCheckpoint.FILE_REPLACED,
            whileStalled = {
                metadata.putAttachment(row.copy(isDeleted = true))
            }
        ) { fileManager.ensureCachedAttachment(row) }

        assertIdentityFailure(result, "DELETED")
        val after = currentRow()
        assertTrue("the tombstoned row must still exist", metadata.attachments.containsKey(key))
        assertTrue(after.isDeleted)
        assertNull(after.localCachePath)
        assertNull(after.remoteETag)
        assertEquals(0L, after.cachedSizeBytes)
        assertFalse("the rejected target must not exist", File(File(cacheDir, key), "Paper.pdf").exists())
        assertNoPartFiles()
        assertTrue("identity rejection must post no notice", fileManager.cacheNotices.value.isEmpty())
        assertNull("identity rejection must converge to Idle", fileManager.downloadStates.value[key])
        assertEquals(2, server.requestCount)
    }

    @Test
    fun versionChangeObservedBeforeTheMoveIsRejectedWithoutReplacingTheTarget() = runBlocking {
        val keyDir = File(cacheDir, key).apply { mkdirs() }
        val target = File(keyDir, "Paper.pdf").apply { writeBytes(oldBytes) }
        val row = seedRow(md5 = md5Of(newBytes), localCachePath = target.absolutePath)
        metadata.putAttachment(row)
        val bodyPath = "/download/version-before-move"
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                val path = request.path.orEmpty()
                return if (path == bodyPath) {
                    MockResponse().setResponseCode(200).setBody(Buffer().write(newBytes))
                } else {
                    // The row changes version while the metadata answer is being served, before
                    // the body has finished and before the staged file is moved over the target.
                    metadata.putAttachment(row.copy(version = 2L, md5 = md5Of(newBytes)))
                    metadataResponse("Paper.pdf", "\"etag-v2\"", bodyPath, newBytes.size)
                }
            }
        }

        val result = fileManager.ensureCachedAttachment(row)

        assertIdentityFailure(result, "VERSION_CHANGED")
        assertArrayEquals("the target must keep the old bytes", oldBytes, target.readBytes())
        assertEquals(target.absolutePath, currentRow().localCachePath)
        assertNull("the eTag must keep its old (empty) value", currentRow().remoteETag)
        assertEquals(0L, currentRow().cachedSizeBytes)
        assertNoPartFiles()
        assertEquals(2, server.requestCount)
        assertTrue("identity rejection must post no notice", fileManager.cacheNotices.value.isEmpty())
        assertNull("identity rejection must converge to Idle", fileManager.downloadStates.value[key])
    }

    @Test
    fun newRowReferencingTheMovedTargetKeepsThatFileWhenTheCommitIsRejected() = runBlocking {
        val row = seedRow(md5 = md5Of(oldBytes))
        metadata.putAttachment(row)
        val target = File(File(cacheDir, key), "Paper.pdf")
        enqueueDownload(newBytes, eTag = "\"etag-v1\"")

        val result = runStalledAtCheckpoint(
            manager = fileManager,
            checkpoint = DownloadCommitCheckpoint.FILE_REPLACED,
            whileStalled = {
                metadata.putAttachment(
                    row.copy(
                        version = 2L,
                        md5 = md5Of(otherBytes),
                        localCachePath = target.absolutePath,
                        remoteETag = "\"etag-new\"",
                        cachedSizeBytes = newBytes.size.toLong()
                    )
                )
            }
        ) { fileManager.ensureCachedAttachment(row) }

        assertIdentityFailure(result, "VERSION_CHANGED")
        assertTrue("a file referenced by the current row must be kept", target.exists())
        assertArrayEquals(newBytes, target.readBytes())
        val after = currentRow()
        assertEquals(target.absolutePath, after.localCachePath)
        assertEquals("\"etag-new\"", after.remoteETag)
        assertNoPartFiles()
        assertTrue("identity rejection must post no notice", fileManager.cacheNotices.value.isEmpty())
        assertNull("identity rejection must converge to Idle", fileManager.downloadStates.value[key])
        assertEquals(2, server.requestCount)
    }

    @Test
    fun deletedRowIsRejectedBeforeAnyRequestEvenWithAStaleActiveCaller() = runBlocking {
        val deletedRow = seedRow(md5 = md5Of(oldBytes), isDeleted = true)
        metadata.putAttachment(deletedRow)
        repeat(8) { enqueueDownload(oldBytes) }
        val staleCaller = deletedRow.copy(isDeleted = false)

        val result = fileManager.ensureCachedAttachmentForReader(staleCaller)

        assertIdentityFailure(result, "DELETED")
        assertEquals("no request may be sent for a deleted row", 0, server.requestCount)
        assertFalse("no key directory may be created for a deleted row", File(cacheDir, key).exists())
        assertFalse("no target may exist for a deleted row", File(File(cacheDir, key), "Paper.pdf").exists())
        assertNoPartFiles()
        val after = currentRow()
        assertTrue(after.isDeleted)
        assertNull(after.localCachePath)
        assertNull(after.remoteETag)
        assertEquals(0L, after.cachedSizeBytes)
        assertNull("identity rejection must converge to Idle", fileManager.downloadStates.value[key])
        assertTrue("identity rejection must post no notice", fileManager.cacheNotices.value.isEmpty())
    }

    @Test
    fun resumeAStaleFallbackAfterTheRowWasDeletedOpensNothing() = runBlocking {
        val keyDir = File(cacheDir, key).apply { mkdirs() }
        val oldFile = File(keyDir, "Paper_old.pdf").apply { writeBytes(oldBytes) }
        val row = seedRow(md5 = md5Of(newBytes), localCachePath = oldFile.absolutePath)
        metadata.putAttachment(row)
        enqueueDownload(newBytes, eTag = "\"etag-v1\"")

        val result = runStalledAtCheckpoint(
            manager = fileManager,
            checkpoint = DownloadCommitCheckpoint.FILE_REPLACED,
            whileStalled = { metadata.attachments.remove(key) }
        ) { fileManager.ensureCachedAttachment(row) }

        assertIdentityFailure(result, "MISSING_ROW")
        val message = result.exceptionOrNull()?.message.orEmpty()
        assertFalse("a removed row is MISSING_ROW, not DELETED: $message", message.contains("DELETED"))
        assertTrue(
            "a removed row must not post a stale or mismatch notice",
            fileManager.cacheNotices.value.none {
                it.kind == CacheNoticeKind.OPENED_POSSIBLY_STALE_COPY ||
                    it.kind == CacheNoticeKind.MD5_MISMATCH_ACCEPTED
            }
        )
        assertNull("identity rejection must converge to Idle", fileManager.downloadStates.value[key])
        assertTrue(
            "the stale old file must not be returned as a successful result",
            result.getOrNull()?.canonicalPath != oldFile.canonicalPath
        )
        assertFalse("the rejected target must not exist", File(keyDir, "Paper.pdf").exists())
        assertNoPartFiles()
        assertEquals(2, server.requestCount)
    }

    @Test
    fun staleCallerFilenameNeverReusesACachedCopyThatNoLongerMatchesTheRow() = runBlocking {
        val keyDir = File(cacheDir, key).apply { mkdirs() }
        val oldFile = File(keyDir, "Paper.pdf").apply { writeBytes(oldBytes) }
        val row = seedRow(md5 = null, filename = "Renamed.pdf", localCachePath = oldFile.absolutePath)
        metadata.putAttachment(row)
        enqueueDownload(newBytes, name = "Renamed.pdf", eTag = "\"etag-r\"")
        val staleCaller = row.copy(filename = "Paper.pdf", md5 = null)

        val result = fileManager.ensureCachedAttachment(staleCaller)

        assertEquals("the cached old-name copy must not satisfy the renamed row", 2, server.requestCount)
        assertTrue("the renamed row must download its own copy: ${result.exceptionOrNull()}", result.isSuccess)
        assertArrayEquals(newBytes, result.getOrThrow().readBytes())
        val pointer = currentRow().localCachePath
        assertTrue("pointer must end with Renamed.pdf: $pointer", pointer?.endsWith("Renamed.pdf") == true)
        assertFalse("the old-name copy must be invalidated and removed", oldFile.exists())
        assertTrue("no accepted-mismatch notice may be posted", fileManager.cacheNotices.value.isEmpty())
        assertNull("a row without a recorded MD5 writes no odmm stamp", parseAcceptedMd5Mismatch(currentRow().remoteETag))
        assertTrue(
            "the committed copy must be reported as cached",
            fileManager.downloadStates.value[key] is DownloadState.Cached
        )
    }

    /**
     * [GREEN_GUARD] Baseline passes this regression guard; it is not red evidence.
     *
     * A wrong-name cached candidate is invalidated in place (clearing the row's cache columns);
     * resolution must rebuild its snapshot from the refreshed row so the self-healed default-name
     * copy is opened without being misclassified as cleared.
     */
    @Test
    fun selfHealRefreshesTheResolutionSnapshotAfterTargetedInvalidation() = runBlocking {
        val keyDir = File(cacheDir, key).apply { mkdirs() }
        val otherFile = File(keyDir, "Other.pdf").apply { writeBytes(oldBytes) }
        val bytes = freshBytes
        val target = File(keyDir, "Paper.pdf").apply { writeBytes(bytes) }
        val row = seedRow(
            md5 = md5Of(bytes),
            localCachePath = otherFile.absolutePath,
            remoteETag = "\"etag-old\"",
            cachedSizeBytes = oldBytes.size.toLong()
        )
        metadata.putAttachment(row)

        val result = fileManager.ensureCachedAttachmentForReader(row)

        assertTrue("the self-healed copy must open: ${result.exceptionOrNull()}", result.isSuccess)
        assertArrayEquals(bytes, result.getOrThrow().readBytes())
        assertFalse("the wrong-name candidate must be deleted", otherFile.exists())
        assertTrue("the matching default-name copy must remain", target.exists())
        assertEquals(59L, target.length())
        assertArrayEquals(bytes, target.readBytes())
        assertEquals(target.absolutePath, currentRow().localCachePath)
        assertTrue(fileManager.downloadStates.value[key] is DownloadState.Cached)
        assertEquals("a self-healed cache hit sends no request", 0, server.requestCount)
        assertTrue("a self-healed cache hit posts no notice", fileManager.cacheNotices.value.isEmpty())
    }

    /**
     * Test-local baseline-only store wrapper used as a hook point for existing interface members
     * (refresh / read hooks). It never overrides or references any API added by the fix.
     */
    @Suppress("unused")
    private class DelegatingStore(
        private val delegate: AttachmentCacheMetadataStore
    ) : AttachmentCacheMetadataStore {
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
        ): Int = delegate.clearAttachmentCacheIfPathMatches(attachmentKey, expectedPath)

        override suspend fun clearAllAttachmentCaches() {
            delegate.clearAllAttachmentCaches()
        }

        override suspend fun refreshItemAttachmentFlags(itemKey: String) {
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
