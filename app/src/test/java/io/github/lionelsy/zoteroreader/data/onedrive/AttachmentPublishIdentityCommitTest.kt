package io.github.lionelsy.zoteroreader.data.onedrive

import io.github.lionelsy.zoteroreader.R
import io.github.lionelsy.zoteroreader.ResourceFileAppStrings
import io.github.lionelsy.zoteroreader.data.db.AttachmentEntity
import io.github.lionelsy.zoteroreader.data.prefs.AppPreferences
import io.github.lionelsy.zoteroreader.domain.DownloadState
import io.github.lionelsy.zoteroreader.domain.OneDriveFileService
import io.github.lionelsy.zoteroreader.domain.UNLIMITED_CACHE_LIMIT_BYTES
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import okhttp3.OkHttpClient
import okhttp3.mockwebserver.Dispatcher
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.RecordedRequest
import okio.Buffer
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
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

/**
 * H1-04 commit-path matrix for the conditional cache-pointer write and ownership-controlled
 * cleanup: Graph conditional UPDATE 0/>1, cancellation during the rejection read and during the
 * multi-row rollback, stable rejection message, clear-epoch rejection, cache-open / mirror-reuse
 * fast rejections (removed, tombstoned, version-changed, epoch-bumped), direct collection prefetch
 * isolation, and the SAF conditional commit, already-fresh, cancellation, readability rollback,
 * post-commit refresh cancel and wipe-after-commit paths.
 */
class AttachmentPublishIdentityCommitTest {

    private val strings = ResourceFileAppStrings()

    @get:Rule
    val tempFolder = TemporaryFolder()

    private lateinit var server: MockWebServer
    private lateinit var cacheDir: File
    private lateinit var metadata: FakeAttachmentCacheMetadataStore
    private lateinit var prefs: AppPreferences
    private lateinit var manager: OneDriveFileManager

    private val key = "KEY00001"

    /** Exactly 59 bytes: `%PDF-1.7\n` (9) + fifty digits. */
    private val bytes =
        "%PDF-1.7\n01234567890123456789012345678901234567890123456789".toByteArray()

    /** Exactly 59 bytes with different content. */
    private val otherBytes =
        "%PDF-1.7\n98765432109876543210987654321098765432109876543210".toByteArray()

    @Before
    fun setUp() {
        assertEquals("the fixture payload must be 59 bytes", 59, bytes.size)
        assertEquals("the second fixture payload must be 59 bytes", 59, otherBytes.size)
        server = MockWebServer().apply { start() }
        cacheDir = tempFolder.root.canonicalFile
        prefs = AppPreferences.createForTesting(strings = strings).apply {
            oneDriveBasePath = "Zotero/storage"
        }
        metadata = FakeAttachmentCacheMetadataStore()
        metadata.putAttachment(defaultRow())
    }

    @After
    fun tearDown() {
        server.shutdown()
    }

    // -------------------------------------------------------------------------
    // Fixtures and helpers
    // -------------------------------------------------------------------------

    private fun md5Of(payload: ByteArray): String {
        val digest = MessageDigest.getInstance("MD5").digest(payload)
        return digest.joinToString("") { byte -> "%02x".format(byte.toInt() and 0xFF) }
    }

    private fun defaultRow(): AttachmentEntity = AttachmentEntity(
        key = key,
        parentItemKey = "ITEM0001",
        filename = "Paper.pdf",
        contentType = "application/pdf",
        md5 = md5Of(bytes),
        version = 1L
    )

    private fun currentRow(store: FakeAttachmentCacheMetadataStore = metadata): AttachmentEntity =
        store.attachments.getValue(key)

    private fun paperTarget(): File = File(File(cacheDir, key), "Paper.pdf").canonicalFile

    private fun partFiles(): List<File> =
        cacheDir.walkTopDown().filter { it.isFile && it.name.endsWith(".part") }.toList()

    private fun newManager(store: AttachmentCacheMetadataStore): OneDriveFileManager =
        OneDriveFileManager(
            cacheRootDir = cacheDir,
            metadataStore = store,
            prefs = prefs,
            authService = FakeOneDriveAuthService(),
            okHttpClient = OkHttpClient.Builder()
                .connectTimeout(5, TimeUnit.SECONDS)
                .readTimeout(10, TimeUnit.SECONDS)
                .build(),
            graphBaseUrl = server.url("/").toString(),
            strings = strings
        )

    private fun graphMetadataResponse(
        id: String,
        name: String,
        size: Int,
        etagJson: String,
        downloadUrl: String
    ): MockResponse = MockResponse().setResponseCode(200).setBody(
        """
        {
          "id": "$id",
          "name": "$name",
          "size": $size,
          "eTag": "$etagJson",
          "@microsoft.graph.downloadUrl": "$downloadUrl"
        }
        """.trimIndent()
    )

    private fun enqueueGraphDownload(
        name: String = "Paper.pdf",
        payload: ByteArray = bytes,
        etagJson: String = "\\\"etag-v1\\\"",
        downloadPath: String = "/download/paper"
    ) {
        server.enqueue(
            graphMetadataResponse(
                id = "drive-item-1",
                name = name,
                size = payload.size,
                etagJson = etagJson,
                downloadUrl = server.url(downloadPath).toString()
            )
        )
        server.enqueue(MockResponse().setResponseCode(200).setBody(Buffer().write(payload)))
    }

    private fun enqueueRoutedDownloads(badBytes: ByteArray, goodBytes: ByteArray) {
        val responses = mapOf(
            "BAD00001" to mutableListOf(
                graphMetadataResponse(
                    id = "drive-item-bad",
                    name = "Paper.pdf",
                    size = badBytes.size,
                    etagJson = "\\\"etag-bad\\\"",
                    downloadUrl = server.url("/download/bad").toString()
                ),
                MockResponse().setResponseCode(200).setBody(Buffer().write(badBytes))
            ),
            "GOOD0001" to mutableListOf(
                graphMetadataResponse(
                    id = "drive-item-good",
                    name = "Paper.pdf",
                    size = goodBytes.size,
                    etagJson = "\\\"etag-good\\\"",
                    downloadUrl = server.url("/download/good").toString()
                ),
                MockResponse().setResponseCode(200).setBody(Buffer().write(goodBytes))
            )
        )
        val served = mutableMapOf<String, Int>()
        val lock = Any()
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                val path = request.path.orEmpty()
                val targetKey = when {
                    path.startsWith("/download/bad") || path.contains("BAD00001") -> "BAD00001"
                    path.startsWith("/download/good") || path.contains("GOOD0001") -> "GOOD0001"
                    else -> return MockResponse().setResponseCode(404)
                }
                synchronized(lock) {
                    val index = served.getOrDefault(targetKey, 0)
                    val queue = responses.getValue(targetKey)
                    if (index >= queue.size) {
                        return MockResponse().setResponseCode(500)
                    }
                    served[targetKey] = index + 1
                    return queue[index]
                }
            }
        }
    }

    private fun fakeAccess(
        payload: ByteArray,
        onOpen: () -> Unit = {},
        onSelect: () -> Unit = {}
    ): SafMirrorDocumentAccess = object : SafMirrorDocumentAccess {
        override suspend fun selectDocument(
            safeKey: String,
            attachment: AttachmentEntity,
            treeUriString: String,
            operation: ActiveOperation?
        ): SafMirrorDocument {
            onSelect()
            return SafMirrorDocument(
                docId = "doc-$safeKey",
                displayName = attachment.filename,
                sizeBytes = payload.size.toLong(),
                lastModified = SAF_DOC_LAST_MODIFIED
            )
        }

        override fun openStream(treeUriString: String, document: SafMirrorDocument): InputStream {
            onOpen()
            return ByteArrayInputStream(payload)
        }
    }

    private fun seedAlreadyFreshSafCopy(): File {
        val target = paperTarget()
        target.parentFile?.mkdirs()
        target.writeBytes(bytes)
        assertTrue(
            "test setup must stamp the cached copy's mtime",
            target.setLastModified(SAF_DOC_LAST_MODIFIED + 60_000L)
        )
        metadata.putAttachment(
            defaultRow().copy(
                filename = "Paper.pdf",
                localCachePath = target.canonicalPath,
                remoteETag = "saf:1700000000000:59",
                cachedSizeBytes = bytes.size.toLong(),
                lastOpenedAt = 10L
            )
        )
        return target
    }

    /**
     * Runs [call] on the IO dispatcher, blocks it at [checkpoint], invokes [whileStalled] from the
     * test thread, then releases the hook and awaits the result (same template as
     * DownloadCancelCommitWindowTest).
     */
    private suspend fun runStalledAtCheckpoint(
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

    private data class UpdateIdentityArguments(
        val attachmentKey: String,
        val localCachePath: String?,
        val remoteETag: String?,
        val cachedSizeBytes: Long,
        val lastOpenedAt: Long,
        val expectedVersion: Long,
        val expectedFilename: String,
        val expectedMd5: String?
    )

    /**
     * Test-local wrapper around [FakeAttachmentCacheMetadataStore] that explicitly forwards every
     * existing member to the backing store (including the atomic conditional methods) and records
     * call counts; per-case hooks inject failures at deterministic points.
     */
    private class DelegatingStore(
        val delegate: FakeAttachmentCacheMetadataStore
    ) : AttachmentCacheMetadataStore {
        var getAttachmentByKeyCalls: Int = 0
            private set
        var updateIfIdentityMatchesCalls: Int = 0
            private set
        var clearIfPathMatchesCalls: Int = 0
            private set
        var updateAttachmentLastOpenedCalls: Int = 0
            private set
        val clearIfPathMatchesResults = mutableListOf<Int>()

        var onGetAttachmentByKey: (suspend (attachmentKey: String, callIndex: Int) -> AttachmentEntity?)? = null
        var onUpdateIfIdentityMatches: (suspend (UpdateIdentityArguments) -> Int)? = null
        var onClearIfPathMatches: (suspend (attachmentKey: String, expectedPath: String) -> Int)? = null
        var onUpdateAttachmentLastOpened: (suspend (attachmentKey: String, lastOpenedAt: Long) -> Unit)? = null
        var onRefreshItemAttachmentFlags: (suspend (itemKey: String) -> Unit)? = null
        var onClearAttachmentCache: (suspend (attachmentKey: String) -> Unit)? = null

        suspend fun forwardUpdateIfIdentityMatches(args: UpdateIdentityArguments): Int =
            delegate.updateAttachmentCacheIfIdentityMatches(
                attachmentKey = args.attachmentKey,
                localCachePath = args.localCachePath,
                remoteETag = args.remoteETag,
                cachedSizeBytes = args.cachedSizeBytes,
                lastOpenedAt = args.lastOpenedAt,
                expectedVersion = args.expectedVersion,
                expectedFilename = args.expectedFilename,
                expectedMd5 = args.expectedMd5
            )

        suspend fun forwardClearIfPathMatches(attachmentKey: String, expectedPath: String): Int =
            delegate.clearAttachmentCacheIfPathMatches(attachmentKey, expectedPath)

        override suspend fun getAttachmentByKey(attachmentKey: String): AttachmentEntity? {
            getAttachmentByKeyCalls++
            val hook = onGetAttachmentByKey
            return if (hook != null) {
                hook(attachmentKey, getAttachmentByKeyCalls)
            } else {
                delegate.getAttachmentByKey(attachmentKey)
            }
        }

        override suspend fun getCachedAttachmentsOrderByLru(): List<AttachmentEntity> =
            delegate.getCachedAttachmentsOrderByLru()

        override suspend fun updateAttachmentCache(
            attachmentKey: String,
            localCachePath: String?,
            remoteETag: String?,
            cachedSizeBytes: Long,
            lastOpenedAt: Long
        ) = delegate.updateAttachmentCache(
            attachmentKey,
            localCachePath,
            remoteETag,
            cachedSizeBytes,
            lastOpenedAt
        )

        override suspend fun updateAttachmentLastOpened(attachmentKey: String, lastOpenedAt: Long) {
            updateAttachmentLastOpenedCalls++
            val hook = onUpdateAttachmentLastOpened
            if (hook != null) {
                hook(attachmentKey, lastOpenedAt)
            } else {
                delegate.updateAttachmentLastOpened(attachmentKey, lastOpenedAt)
            }
        }

        override suspend fun clearAttachmentCache(attachmentKey: String) {
            val hook = onClearAttachmentCache
            if (hook != null) {
                hook(attachmentKey)
            } else {
                delegate.clearAttachmentCache(attachmentKey)
            }
        }

        override suspend fun clearAttachmentCacheIfPathMatches(
            attachmentKey: String,
            expectedPath: String
        ): Int {
            clearIfPathMatchesCalls++
            val hook = onClearIfPathMatches
            val result = if (hook != null) {
                hook(attachmentKey, expectedPath)
            } else {
                forwardClearIfPathMatches(attachmentKey, expectedPath)
            }
            clearIfPathMatchesResults.add(result)
            return result
        }

        override suspend fun updateAttachmentCacheIfIdentityMatches(
            attachmentKey: String,
            localCachePath: String?,
            remoteETag: String?,
            cachedSizeBytes: Long,
            lastOpenedAt: Long,
            expectedVersion: Long,
            expectedFilename: String,
            expectedMd5: String?
        ): Int {
            updateIfIdentityMatchesCalls++
            val args = UpdateIdentityArguments(
                attachmentKey = attachmentKey,
                localCachePath = localCachePath,
                remoteETag = remoteETag,
                cachedSizeBytes = cachedSizeBytes,
                lastOpenedAt = lastOpenedAt,
                expectedVersion = expectedVersion,
                expectedFilename = expectedFilename,
                expectedMd5 = expectedMd5
            )
            val hook = onUpdateIfIdentityMatches
            return if (hook != null) hook(args) else forwardUpdateIfIdentityMatches(args)
        }

        override suspend fun clearAllAttachmentCaches() = delegate.clearAllAttachmentCaches()

        override suspend fun refreshItemAttachmentFlags(itemKey: String) {
            val hook = onRefreshItemAttachmentFlags
            if (hook != null) {
                hook(itemKey)
            } else {
                delegate.refreshItemAttachmentFlags(itemKey)
            }
        }

        override suspend fun refreshAllItemAttachmentFlags() = delegate.refreshAllItemAttachmentFlags()

        override suspend fun getCollectionTreeKeys(rootCollectionKey: String): List<String> =
            delegate.getCollectionTreeKeys(rootCollectionKey)

        override suspend fun getPdfAttachmentsInCollections(collectionKeys: List<String>): List<AttachmentEntity> =
            delegate.getPdfAttachmentsInCollections(collectionKeys)
    }

    /**
     * Test-local recording wrapper around the real manager, implementing the file service, the
     * prefetch resolvers and the provenance channel; it forwards to the real manager, captures
     * each key's prefetch result and forwards the last resolution source.
     */
    private class RecordingPrefetchService(
        private val real: OneDriveFileManager
    ) : OneDriveFileService, PrefetchFileResolver, BudgetedPrefetchFileResolver, AttachmentResolutionProvenance {
        val results = ConcurrentHashMap<String, Result<File>>()

        override val downloadStates: StateFlow<Map<String, DownloadState>>
            get() = real.downloadStates

        override suspend fun ensureCachedAttachment(attachment: AttachmentEntity): Result<File> =
            real.ensureCachedAttachment(attachment)

        override suspend fun redownloadAttachment(attachment: AttachmentEntity): Result<File> =
            real.redownloadAttachment(attachment)

        override fun cancelDownload(attachmentKey: String) {
            real.cancelDownload(attachmentKey)
        }

        override suspend fun ensureCachedForPrefetch(
            attachment: AttachmentEntity,
            protectedAttachmentKeys: Set<String>,
            prefetchBudget: Long?
        ): Result<File> {
            val result = real.ensureCachedForPrefetch(attachment, protectedAttachmentKeys, prefetchBudget)
            results[attachment.key] = result
            return result
        }

        override suspend fun ensureLocalMirrorForPrefetch(
            attachment: AttachmentEntity,
            protectedAttachmentKeys: Set<String>
        ): Result<File> {
            val result = real.ensureLocalMirrorForPrefetch(attachment, protectedAttachmentKeys)
            results[attachment.key] = result
            return result
        }

        override suspend fun ensureCachedForPrefetch(
            attachment: AttachmentEntity,
            protectedAttachmentKeys: Set<String>,
            prefetchBudget: PrefetchDownloadBudget
        ): Result<File> {
            val result = real.ensureCachedForPrefetch(attachment, protectedAttachmentKeys, prefetchBudget)
            results[attachment.key] = result
            return result
        }

        override suspend fun ensureLocalMirrorForPrefetch(
            attachment: AttachmentEntity,
            protectedAttachmentKeys: Set<String>,
            prefetchBudget: PrefetchDownloadBudget
        ): Result<File> {
            val result = real.ensureLocalMirrorForPrefetch(attachment, protectedAttachmentKeys, prefetchBudget)
            results[attachment.key] = result
            return result
        }

        override fun lastResolutionSource(attachmentKey: String): AttachmentResolutionSource? =
            real.lastResolutionSource(attachmentKey)
    }

    // -------------------------------------------------------------------------
    // Graph conditional UPDATE 0 / >1 and stable message
    // -------------------------------------------------------------------------

    @Test
    fun conditionalUpdateZeroAfterTheRecheckFailsWithTheReReadReasonAndCleansOwnTarget() = runBlocking {
        val store = DelegatingStore(metadata)
        manager = newManager(store)
        store.onUpdateIfIdentityMatches = { args ->
            if (store.updateIfIdentityMatchesCalls == 1) {
                metadata.putAttachment(currentRow(metadata).copy(version = 2L))
            }
            store.forwardUpdateIfIdentityMatches(args)
        }
        enqueueGraphDownload()

        val result = manager.ensureCachedAttachment(currentRow(metadata))

        assertTrue("a rejected conditional update must fail", result.isFailure)
        val error = result.exceptionOrNull()
        assertTrue(
            "expected AttachmentIdentityChangedException, got $error",
            error is AttachmentIdentityChangedException
        )
        val identityError = error as AttachmentIdentityChangedException
        assertEquals(PublishRejectionReason.VERSION_CHANGED, identityError.reason)
        assertEquals(
            "Attachment publish identity changed: VERSION_CHANGED",
            identityError.message
        )
        val row = currentRow(metadata)
        assertNull("the pointer must not be written", row.localCachePath)
        assertNull("the eTag must not be written", row.remoteETag)
        assertEquals("the cached size must not be written", 0L, row.cachedSizeBytes)
        assertFalse("the rejected target must be cleaned", paperTarget().exists())
        assertTrue("no .part file may remain", partFiles().isEmpty())
        assertNull("the rejected key must not publish a state", manager.downloadStates.value[key])
        assertTrue("no notice may be posted", manager.cacheNotices.value.isEmpty())
        assertEquals(2, server.requestCount)
    }

    @Test
    fun conditionalUpdateZeroWithoutRowChangeReportsConditionalUpdateRejectedAndCleansTarget() = runBlocking {
        val store = DelegatingStore(metadata)
        manager = newManager(store)
        store.onUpdateIfIdentityMatches = { args ->
            if (store.updateIfIdentityMatchesCalls == 1) 0 else store.forwardUpdateIfIdentityMatches(args)
        }
        enqueueGraphDownload()

        val result = manager.ensureCachedAttachment(currentRow(metadata))

        assertTrue("a zero-row conditional update must fail", result.isFailure)
        val error = result.exceptionOrNull()
        assertTrue(
            "expected AttachmentIdentityChangedException, got $error",
            error is AttachmentIdentityChangedException
        )
        assertTrue("the rejection must be an IOException", error is IOException)
        assertFalse("the rejection must not be a SafeDownloadException", error is SafeDownloadException)
        val identityError = error as AttachmentIdentityChangedException
        assertEquals(PublishRejectionReason.CONDITIONAL_UPDATE_REJECTED, identityError.reason)
        assertEquals(
            "Attachment publish identity changed: CONDITIONAL_UPDATE_REJECTED",
            identityError.message
        )
        assertFalse("the unreferenced target must be cleaned", paperTarget().exists())
        val row = currentRow(metadata)
        assertNull("the pointer must not be written", row.localCachePath)
        assertNull("the eTag must not be written", row.remoteETag)
        assertEquals("the cached size must not be written", 0L, row.cachedSizeBytes)
        assertTrue("no .part file may remain", partFiles().isEmpty())
        assertNull("the rejected key must not publish a state", manager.downloadStates.value[key])
        assertTrue("no notice may be posted", manager.cacheNotices.value.isEmpty())
    }

    @Test
    fun conditionalUpdateReturningMoreThanOneRowReportsUnexpectedRowCountAndNeverPublishes() = runBlocking {
        val store = DelegatingStore(metadata)
        manager = newManager(store)
        manager.cacheLimitProvider = { UNLIMITED_CACHE_LIMIT_BYTES }
        store.onUpdateIfIdentityMatches = { args ->
            if (store.updateIfIdentityMatchesCalls == 1) 2 else store.forwardUpdateIfIdentityMatches(args)
        }
        enqueueGraphDownload()

        val result = manager.ensureCachedAttachment(currentRow(metadata))

        assertTrue("a multi-row conditional update must fail", result.isFailure)
        val error = result.exceptionOrNull()
        assertTrue(
            "expected AttachmentIdentityChangedException, got $error",
            error is AttachmentIdentityChangedException
        )
        assertEquals(
            PublishRejectionReason.UNEXPECTED_ROW_COUNT,
            (error as AttachmentIdentityChangedException).reason
        )
        assertNull("the row must not be written a new pointer", currentRow(metadata).localCachePath)
        assertFalse("the unreferenced target must be cleaned", paperTarget().exists())
        assertNull("no Cached state may be published", manager.downloadStates.value[key])
        assertTrue("no notice may be posted", manager.cacheNotices.value.isEmpty())
        assertEquals("no post-commit eviction may run", 0, metadata.lruQueryCount)
    }

    @Test
    fun identityRejectionIsReturnedAsAttachmentIdentityChangedExceptionWithStableMessage() = runBlocking {
        val store = DelegatingStore(metadata)
        manager = newManager(store)
        enqueueGraphDownload()

        val result = runStalledAtCheckpoint(
            checkpoint = DownloadCommitCheckpoint.FILE_REPLACED,
            whileStalled = {
                metadata.putAttachment(
                    currentRow(metadata).copy(version = 2L, md5 = md5Of(otherBytes))
                )
            }
        ) {
            manager.ensureCachedAttachment(currentRow(metadata))
        }

        assertTrue("a changed row must fail the commit", result.isFailure)
        val error = result.exceptionOrNull()
        assertTrue(
            "expected AttachmentIdentityChangedException, got $error",
            error is AttachmentIdentityChangedException
        )
        assertTrue("the rejection must be an IOException", error is IOException)
        assertFalse("the rejection must not be a SafeDownloadException", error is SafeDownloadException)
        assertEquals(
            "Attachment publish identity changed: VERSION_CHANGED",
            error?.message
        )
        val message = error?.message.orEmpty()
        assertFalse("the message must not contain the attachment key", message.contains("KEY00001"))
        assertFalse("the message must not contain the filename", message.contains("Paper.pdf"))
        assertFalse("the message must not contain a URL", message.contains("http"))
        assertNull("no state may be published for the rejected commit", manager.downloadStates.value[key])
        assertTrue("no notice may be posted", manager.cacheNotices.value.isEmpty())
    }

    @Test
    fun beginKeyClearBumpsEpochAndRejectsAnInFlightCommitWithEpochChanged() = runBlocking {
        val store = DelegatingStore(metadata)
        manager = newManager(store)
        enqueueGraphDownload()

        val result = runStalledAtCheckpoint(
            checkpoint = DownloadCommitCheckpoint.FILE_REPLACED,
            whileStalled = {
                manager.beginKeyClear("OTHER0001")
                manager.endKeyClear("OTHER0001")
            }
        ) {
            manager.ensureCachedAttachment(currentRow(metadata))
        }

        assertTrue("a global clear epoch bump must fail the in-flight commit", result.isFailure)
        val error = result.exceptionOrNull()
        assertTrue(
            "expected AttachmentIdentityChangedException, got $error",
            error is AttachmentIdentityChangedException
        )
        assertEquals(
            PublishRejectionReason.EPOCH_CHANGED,
            (error as AttachmentIdentityChangedException).reason
        )
        assertFalse("the unreferenced target must be cleaned", paperTarget().exists())
        val row = currentRow(metadata)
        assertNull("the pointer must not be written", row.localCachePath)
        assertNull("the eTag must not be written", row.remoteETag)
        assertEquals("the cached size must not be written", 0L, row.cachedSizeBytes)
        assertTrue("no notice may be posted", manager.cacheNotices.value.isEmpty())
        assertEquals("the download must not retry on its own", 2, server.requestCount)
    }

    // -------------------------------------------------------------------------
    // Reader cache open and mirror reuse fast rejections
    // -------------------------------------------------------------------------

    @Test
    fun openCachedFileRefusesARowRemovedBetweenResolutionAndPointerCheck() = runBlocking {
        val cachedFile = paperTarget()
        cachedFile.parentFile?.mkdirs()
        cachedFile.writeBytes(bytes)
        val original = defaultRow().copy(
            localCachePath = cachedFile.absolutePath,
            remoteETag = "\"etag-cache\"",
            cachedSizeBytes = bytes.size.toLong(),
            lastOpenedAt = 10L
        )
        metadata.putAttachment(original)
        val store = DelegatingStore(metadata)
        manager = newManager(store)
        store.onGetAttachmentByKey = { attachmentKey, callIndex ->
            if (callIndex == 2) {
                metadata.attachments.remove(attachmentKey)
            }
            store.delegate.getAttachmentByKey(attachmentKey)
        }

        val result = manager.ensureCachedAttachmentForReader(original)

        assertTrue("a removed row must fail the cache open", result.isFailure)
        val error = result.exceptionOrNull()
        assertTrue(
            "expected AttachmentIdentityChangedException, got $error",
            error is AttachmentIdentityChangedException
        )
        val identityError = error as AttachmentIdentityChangedException
        assertEquals(PublishRejectionReason.MISSING_ROW, identityError.reason)
        assertEquals(
            "Attachment publish identity changed: MISSING_ROW",
            identityError.message
        )
        assertNull("the row must stay removed", metadata.attachments[key])
        assertNull("no Cached state may be published", manager.downloadStates.value[key])
        assertEquals("no network request may be sent", 0, server.requestCount)
    }

    @Test
    fun openCachedFileRefusesARowMarkedDeletedBetweenResolutionAndPointerCheck() = runBlocking {
        val cachedFile = paperTarget()
        cachedFile.parentFile?.mkdirs()
        cachedFile.writeBytes(bytes)
        val original = defaultRow().copy(
            localCachePath = cachedFile.absolutePath,
            remoteETag = "\"etag-cache\"",
            cachedSizeBytes = bytes.size.toLong(),
            lastOpenedAt = 10L
        )
        metadata.putAttachment(original)
        val store = DelegatingStore(metadata)
        manager = newManager(store)
        store.onGetAttachmentByKey = { attachmentKey, callIndex ->
            if (callIndex == 2) {
                metadata.putAttachment(original.copy(isDeleted = true))
            }
            store.delegate.getAttachmentByKey(attachmentKey)
        }

        val result = manager.ensureCachedAttachmentForReader(original)

        assertTrue("a tombstoned row must fail the cache open", result.isFailure)
        val error = result.exceptionOrNull()
        assertTrue(
            "expected AttachmentIdentityChangedException, got $error",
            error is AttachmentIdentityChangedException
        )
        assertEquals(
            PublishRejectionReason.DELETED,
            (error as AttachmentIdentityChangedException).reason
        )
        val row = currentRow(metadata)
        assertTrue("the row must stay tombstoned", row.isDeleted)
        assertEquals("the pointer must keep its original value", original.localCachePath, row.localCachePath)
        assertEquals("the eTag must keep its original value", original.remoteETag, row.remoteETag)
        assertEquals(
            "the cached size must keep its original value",
            original.cachedSizeBytes,
            row.cachedSizeBytes
        )
        assertEquals("lastOpenedAt must not change", original.lastOpenedAt, row.lastOpenedAt)
        assertNull("no Cached state may be published", manager.downloadStates.value[key])
        assertEquals("no network request may be sent", 0, server.requestCount)
        assertTrue("no notice may be posted", manager.cacheNotices.value.isEmpty())
    }

    @Test
    fun mirrorCacheReuseRejectsARowRemovedBetweenResolutionAndWrite() = runBlocking {
        val cachedFile = paperTarget()
        cachedFile.parentFile?.mkdirs()
        cachedFile.writeBytes(bytes)
        val row = defaultRow().copy(
            filename = "Paper.pdf",
            md5 = md5Of(bytes),
            version = 1L,
            localCachePath = null,
            lastOpenedAt = 10L
        )
        metadata.putAttachment(row)
        val store = DelegatingStore(metadata)
        manager = newManager(store)
        var delegatedUpdateResult = -1
        store.onUpdateIfIdentityMatches = { args ->
            if (store.updateIfIdentityMatchesCalls == 1) {
                metadata.attachments.remove(key)
            }
            store.forwardUpdateIfIdentityMatches(args).also { delegatedUpdateResult = it }
        }
        val budget = PrefetchDownloadBudget(59)

        val result = manager.ensureLocalMirrorForPrefetch(row, emptySet(), budget)

        assertTrue("a removed row must fail the mirror reuse", result.isFailure)
        val error = result.exceptionOrNull()
        assertTrue(
            "expected AttachmentIdentityChangedException, got $error",
            error is AttachmentIdentityChangedException
        )
        assertEquals(
            PublishRejectionReason.MISSING_ROW,
            (error as AttachmentIdentityChangedException).reason
        )
        assertEquals("the delegated conditional update must return 0", 0, delegatedUpdateResult)
        assertNull("the row must stay removed", metadata.attachments[key])
        assertEquals(
            "updateAttachmentLastOpened must not be called",
            0,
            store.updateAttachmentLastOpenedCalls
        )
        assertTrue("the cached file must be kept", cachedFile.exists())
        assertArrayEquals("the cached bytes must be untouched", bytes, cachedFile.readBytes())
        assertNull("no state may be published", manager.downloadStates.value[key])
        assertEquals("the budget must be untouched", 59L, budget.remainingBytes)
        assertEquals("no network request may be sent", 0, server.requestCount)
        assertTrue("no notice may be posted", manager.cacheNotices.value.isEmpty())
    }

    @Test
    fun mirrorCacheReuseRejectsARowMarkedDeletedBetweenResolutionAndWrite() = runBlocking {
        val cachedFile = paperTarget()
        cachedFile.parentFile?.mkdirs()
        cachedFile.writeBytes(bytes)
        val row = defaultRow().copy(
            filename = "Paper.pdf",
            md5 = md5Of(bytes),
            version = 1L,
            localCachePath = null,
            lastOpenedAt = 10L
        )
        metadata.putAttachment(row)
        val store = DelegatingStore(metadata)
        manager = newManager(store)
        store.onUpdateIfIdentityMatches = { args ->
            if (store.updateIfIdentityMatchesCalls == 1) {
                metadata.putAttachment(row.copy(isDeleted = true))
            }
            store.forwardUpdateIfIdentityMatches(args)
        }
        val budget = PrefetchDownloadBudget(59)

        val result = manager.ensureLocalMirrorForPrefetch(row, emptySet(), budget)

        assertTrue("a tombstoned row must fail the mirror reuse", result.isFailure)
        val error = result.exceptionOrNull()
        assertTrue(
            "expected AttachmentIdentityChangedException, got $error",
            error is AttachmentIdentityChangedException
        )
        assertEquals(
            PublishRejectionReason.DELETED,
            (error as AttachmentIdentityChangedException).reason
        )
        val current = currentRow(metadata)
        assertTrue("the row must stay tombstoned", current.isDeleted)
        assertNull("the pointer must stay empty", current.localCachePath)
        assertEquals("lastOpenedAt must be kept", 10L, current.lastOpenedAt)
        assertTrue("the cached file must be kept", cachedFile.exists())
        assertArrayEquals("the cached bytes must be untouched", bytes, cachedFile.readBytes())
        assertNull("no state may be published", manager.downloadStates.value[key])
        assertEquals("the budget must be untouched", 59L, budget.remainingBytes)
        assertEquals("no network request may be sent", 0, server.requestCount)
        assertTrue("no notice may be posted", manager.cacheNotices.value.isEmpty())
    }

    @Test
    fun mirrorPointerAlreadyEqualRejectsARowChangedBeforeTheQuickRecheck() = runBlocking {
        val cachedFile = paperTarget()
        cachedFile.parentFile?.mkdirs()
        cachedFile.writeBytes(bytes)
        val row = defaultRow().copy(
            filename = "Paper.pdf",
            md5 = md5Of(bytes),
            version = 1L,
            localCachePath = cachedFile.canonicalPath,
            remoteETag = "\"etag-e\"",
            cachedSizeBytes = bytes.size.toLong(),
            lastOpenedAt = 10L
        )
        metadata.putAttachment(row)
        val store = DelegatingStore(metadata)
        manager = newManager(store)
        store.onGetAttachmentByKey = { attachmentKey, callIndex ->
            if (callIndex == 2) {
                metadata.putAttachment(row.copy(version = 2L))
            }
            store.delegate.getAttachmentByKey(attachmentKey)
        }
        val budget = PrefetchDownloadBudget(59)

        val result = manager.ensureLocalMirrorForPrefetch(row, emptySet(), budget)

        assertTrue("a row version bump before the quick recheck must fail", result.isFailure)
        val error = result.exceptionOrNull()
        assertTrue(
            "expected AttachmentIdentityChangedException, got $error",
            error is AttachmentIdentityChangedException
        )
        assertEquals(
            PublishRejectionReason.VERSION_CHANGED,
            (error as AttachmentIdentityChangedException).reason
        )
        assertEquals("no conditional update may be attempted", 0, store.updateIfIdentityMatchesCalls)
        assertEquals(
            "updateAttachmentLastOpened must not be called",
            0,
            store.updateAttachmentLastOpenedCalls
        )
        assertTrue("the cached file must be kept", cachedFile.exists())
        assertArrayEquals("the cached bytes must be untouched", bytes, cachedFile.readBytes())
        val current = currentRow(metadata)
        assertEquals("the pointer must be kept", cachedFile.canonicalPath, current.localCachePath)
        assertEquals("lastOpenedAt must be kept", 10L, current.lastOpenedAt)
        assertEquals("the eTag must be kept", "\"etag-e\"", current.remoteETag)
        assertNull("no state may be published", manager.downloadStates.value[key])
        assertEquals("the budget must be untouched", 59L, budget.remainingBytes)
        assertEquals("no network request may be sent", 0, server.requestCount)
    }

    @Test
    fun mirrorPointerAlreadyEqualRejectsAnEpochBumpBeforeTheQuickRecheck() = runBlocking {
        val cachedFile = paperTarget()
        cachedFile.parentFile?.mkdirs()
        cachedFile.writeBytes(bytes)
        val row = defaultRow().copy(
            filename = "Paper.pdf",
            md5 = md5Of(bytes),
            version = 1L,
            localCachePath = cachedFile.canonicalPath,
            remoteETag = "\"etag-e\"",
            cachedSizeBytes = bytes.size.toLong(),
            lastOpenedAt = 10L
        )
        metadata.putAttachment(row)
        val store = DelegatingStore(metadata)
        manager = newManager(store)
        store.onGetAttachmentByKey = { attachmentKey, callIndex ->
            if (callIndex == 2) {
                manager.beginKeyClear("OTHER0001")
                manager.endKeyClear("OTHER0001")
            }
            store.delegate.getAttachmentByKey(attachmentKey)
        }
        val budget = PrefetchDownloadBudget(59)

        val result = manager.ensureLocalMirrorForPrefetch(row, emptySet(), budget)

        assertTrue("an epoch bump before the quick recheck must fail", result.isFailure)
        val error = result.exceptionOrNull()
        assertTrue(
            "expected AttachmentIdentityChangedException, got $error",
            error is AttachmentIdentityChangedException
        )
        assertEquals(
            PublishRejectionReason.EPOCH_CHANGED,
            (error as AttachmentIdentityChangedException).reason
        )
        assertEquals("no conditional update may be attempted", 0, store.updateIfIdentityMatchesCalls)
        assertEquals(
            "updateAttachmentLastOpened must not be called",
            0,
            store.updateAttachmentLastOpenedCalls
        )
        assertTrue("the cached file must be kept", cachedFile.exists())
        assertArrayEquals("the cached bytes must be untouched", bytes, cachedFile.readBytes())
        val current = currentRow(metadata)
        assertEquals("the pointer must be kept", cachedFile.canonicalPath, current.localCachePath)
        assertEquals("lastOpenedAt must be kept", 10L, current.lastOpenedAt)
        assertNull("no state may be published", manager.downloadStates.value[key])
        assertEquals("the budget must be untouched", 59L, budget.remainingBytes)
        assertEquals("no network request may be sent", 0, server.requestCount)
    }

    // -------------------------------------------------------------------------
    // SAF conditional commit, already-fresh hit and direct prefetch isolation
    // -------------------------------------------------------------------------

    @Test
    fun safConditionalUpdateZeroAfterTheRecheckRejectsAndCleansTheStagedTarget() = runBlocking {
        prefs.localStorageMirrorPath = "content://test/tree/root"
        val store = DelegatingStore(metadata)
        manager = newManager(store)
        var selects = 0
        var opens = 0
        manager.safDocumentAccess = fakeAccess(
            payload = bytes,
            onOpen = { opens++ },
            onSelect = { selects++ }
        )
        store.onUpdateIfIdentityMatches = { args ->
            if (store.updateIfIdentityMatchesCalls == 1) {
                metadata.putAttachment(
                    currentRow(metadata).copy(version = 2L, md5 = md5Of(otherBytes))
                )
            }
            store.forwardUpdateIfIdentityMatches(args)
        }

        val result = manager.ensureLocalMirrorForPrefetch(currentRow(metadata), emptySet())

        assertTrue("a changed row must fail the SAF commit", result.isFailure)
        val error = result.exceptionOrNull()
        assertTrue(
            "expected AttachmentIdentityChangedException, got $error",
            error is AttachmentIdentityChangedException
        )
        val identityError = error as AttachmentIdentityChangedException
        assertEquals(PublishRejectionReason.VERSION_CHANGED, identityError.reason)
        assertEquals("Attachment publish identity changed: VERSION_CHANGED", identityError.message)
        assertEquals("the SAF document must be selected once", 1, selects)
        assertEquals("the SAF stream must be opened once to stage the copy", 1, opens)
        assertFalse("the staged target must be cleaned", paperTarget().exists())
        assertTrue("no .part file may remain", partFiles().isEmpty())
        val row = currentRow(metadata)
        assertNull("the pointer must not be written", row.localCachePath)
        assertNull("the eTag must not be written", row.remoteETag)
        assertEquals("the cached size must not be written", 0L, row.cachedSizeBytes)
        assertNull("no state may be published", manager.downloadStates.value[key])
        assertTrue("no notice may be posted", manager.cacheNotices.value.isEmpty())
    }

    @Test
    fun safConditionalUpdateReturningTwoRowsReportsUnexpectedRowCountAndRollsBackPointer() = runBlocking {
        prefs.localStorageMirrorPath = "content://test/tree/root"
        val store = DelegatingStore(metadata)
        manager = newManager(store)
        manager.safDocumentAccess = fakeAccess(payload = bytes)
        store.onUpdateIfIdentityMatches = { args ->
            if (store.updateIfIdentityMatchesCalls == 1) 2 else store.forwardUpdateIfIdentityMatches(args)
        }

        val result = manager.ensureLocalMirrorForPrefetch(currentRow(metadata), emptySet())

        assertTrue("a multi-row SAF conditional update must fail", result.isFailure)
        val error = result.exceptionOrNull()
        assertTrue(
            "expected AttachmentIdentityChangedException, got $error",
            error is AttachmentIdentityChangedException
        )
        assertEquals(
            PublishRejectionReason.UNEXPECTED_ROW_COUNT,
            (error as AttachmentIdentityChangedException).reason
        )
        assertNull("the pointer must stay empty", currentRow(metadata).localCachePath)
        assertFalse("the staged target must be cleaned", paperTarget().exists())
        assertTrue("no .part file may remain", partFiles().isEmpty())
        assertNull("no state may be published", manager.downloadStates.value[key])
        assertTrue("no notice may be posted", manager.cacheNotices.value.isEmpty())
    }

    @Test
    fun directPrefetchIdentityRejectionDoesNotAbortTheOtherTarget() = runBlocking {
        val badBytes = bytes
        val goodBytes = otherBytes
        val badRow = AttachmentEntity(
            key = "BAD00001",
            parentItemKey = "ITEM0001",
            filename = "Paper.pdf",
            contentType = "application/pdf",
            md5 = md5Of(badBytes),
            version = 1L
        )
        val goodRow = AttachmentEntity(
            key = "GOOD0001",
            parentItemKey = "ITEM0001",
            filename = "Paper.pdf",
            contentType = "application/pdf",
            md5 = md5Of(goodBytes),
            version = 1L
        )
        metadata.collectionPdfMap["COL00001"] = listOf(badRow, goodRow)
        metadata.putAttachment(badRow)
        metadata.putAttachment(goodRow)
        val store = DelegatingStore(metadata)
        manager = newManager(store)
        var badInjected = false
        store.onUpdateIfIdentityMatches = { args ->
            if (args.attachmentKey == "BAD00001" && !badInjected) {
                badInjected = true
                metadata.putAttachment(badRow.copy(version = 2L))
            }
            store.forwardUpdateIfIdentityMatches(args)
        }
        enqueueRoutedDownloads(badBytes = badBytes, goodBytes = goodBytes)
        val recording = RecordingPrefetchService(manager)
        val cacheManager = PdfCacheManager(
            cacheRootDir = cacheDir,
            metadataStore = store,
            prefs = prefs,
            fileService = recording,
            strings = strings
        )

        val result = cacheManager.prefetchCollectionWithReport(
            collectionKey = "COL00001",
            includeSubcollections = false,
            protectedAttachmentKey = null,
            localOnly = false,
            maxNewCacheBytes = null
        ) { _, _ -> }

        val report = result.getOrElse { throw AssertionError("the collection prefetch must succeed: $it") }
        assertEquals(1, report.failed)
        assertEquals(1, report.retainedCache)
        assertEquals(0, report.mirrored)
        assertEquals(0, report.evicted)
        assertEquals(0, report.skippedOverLimit)
        assertEquals(2, report.total)
        assertEquals(1, report.available)
        val badFailure = recording.results.getValue("BAD00001").exceptionOrNull()
        assertTrue(
            "the BAD target must fail with AttachmentIdentityChangedException, got $badFailure",
            badFailure is AttachmentIdentityChangedException
        )
        assertEquals(
            PublishRejectionReason.VERSION_CHANGED,
            (badFailure as AttachmentIdentityChangedException).reason
        )
        assertTrue(
            "the GOOD target must succeed: ${recording.results.getValue("GOOD0001").exceptionOrNull()}",
            recording.results.getValue("GOOD0001").isSuccess
        )
        assertEquals(4, server.requestCount)
        val goodFile = File(File(cacheDir, "GOOD0001"), "Paper.pdf").canonicalFile
        assertTrue("the GOOD target must be written", goodFile.exists())
        assertArrayEquals("the GOOD target must hold the good bytes", goodBytes, goodFile.readBytes())
        assertEquals(
            "the GOOD row must point at the written file",
            goodFile.absolutePath,
            metadata.attachments.getValue("GOOD0001").localCachePath
        )
        assertFalse(
            "the BAD target must not be left behind",
            File(File(cacheDir, "BAD00001"), "Paper.pdf").exists()
        )
        assertNull(
            "the BAD row must not get a pointer",
            metadata.attachments.getValue("BAD00001").localCachePath
        )
        assertTrue("no notice may be posted", manager.cacheNotices.value.isEmpty())
    }

    @Test
    fun reuseHitCancelKeepsTheExistingPointerWithoutRollback() = runBlocking {
        val cachedFile = File(File(cacheDir, key), "Paper_old.pdf").canonicalFile
        cachedFile.parentFile?.mkdirs()
        cachedFile.writeBytes(bytes)
        val row = defaultRow().copy(
            filename = "Paper.pdf",
            localCachePath = cachedFile.canonicalPath,
            remoteETag = "\"etag-old\"",
            cachedSizeBytes = bytes.size.toLong(),
            lastOpenedAt = 10L
        )
        metadata.putAttachment(row)
        val store = DelegatingStore(metadata)
        manager = newManager(store)
        store.onUpdateAttachmentLastOpened = { attachmentKey, lastOpenedAt ->
            manager.cancelDownload(attachmentKey)
            store.delegate.updateAttachmentLastOpened(attachmentKey, lastOpenedAt)
        }

        val outcome: Result<File> = try {
            manager.ensureLocalMirrorAttachment(row)
        } catch (ce: CancellationException) {
            Result.failure(ce)
        }

        assertTrue("a cancelled reuse must fail", outcome.isFailure)
        val error = outcome.exceptionOrNull()
        assertTrue(
            "expected DownloadCancelledException, got $error",
            error is DownloadCancelledException
        )
        assertEquals("Download cancelled for attachment KEY00001", error?.message)
        val current = currentRow(metadata)
        assertEquals(
            "the existing pointer must not be rolled back",
            cachedFile.canonicalPath,
            current.localCachePath
        )
        assertTrue("lastOpenedAt must not be cleared", current.lastOpenedAt > 0L)
        assertTrue("the cached file must be kept", cachedFile.exists())
        assertEquals("no network request may be sent", 0, server.requestCount)
        assertTrue("no notice may be posted", manager.cacheNotices.value.isEmpty())
    }

    @Test
    fun alreadyFreshSafHitSurvivesAnUnrelatedEpochBump() = runBlocking {
        prefs.localStorageMirrorPath = "content://test/tree/root"
        val target = seedAlreadyFreshSafCopy()
        val store = DelegatingStore(metadata)
        manager = newManager(store)
        var opens = 0
        manager.safDocumentAccess = fakeAccess(payload = bytes, onOpen = { opens++ })
        store.onUpdateIfIdentityMatches = { args ->
            if (store.updateIfIdentityMatchesCalls == 1) {
                manager.beginKeyClear("OTHER0001")
                manager.endKeyClear("OTHER0001")
            }
            store.forwardUpdateIfIdentityMatches(args)
        }

        val result = manager.ensureLocalMirrorAttachment(currentRow(metadata))

        assertTrue("an already-fresh SAF hit must succeed: ${result.exceptionOrNull()}", result.isSuccess)
        assertEquals(
            "the existing target must be returned",
            target.canonicalPath,
            result.getOrThrow().canonicalPath
        )
        assertEquals("an already-fresh copy must not open the SAF stream", 0, opens)
        assertTrue("the fresh target must stay", target.exists())
        assertEquals("the fresh target must keep 59 bytes", 59L, target.length())
        val row = currentRow(metadata)
        assertEquals("the pointer must still be the target", target.absolutePath, row.localCachePath)
        assertEquals("the eTag must not be rolled back", "saf:1700000000000:59", row.remoteETag)
        assertEquals("the cached size must not be rolled back", 59L, row.cachedSizeBytes)
        assertTrue(
            "the key must be Cached, got ${manager.downloadStates.value[key]}",
            manager.downloadStates.value[key] is DownloadState.Cached
        )
        assertTrue("no notice may be posted", manager.cacheNotices.value.isEmpty())
    }

    @Test
    fun alreadyFreshSafHitSurvivesAnUnrelatedEpochBumpBeforeThePreCommitRecheck() = runBlocking {
        prefs.localStorageMirrorPath = "content://test/tree/root"
        val target = seedAlreadyFreshSafCopy()
        val store = DelegatingStore(metadata)
        manager = newManager(store)
        var opens = 0
        var selects = 0
        manager.safDocumentAccess = fakeAccess(
            payload = bytes,
            onOpen = { opens++ },
            onSelect = { selects++ }
        )
        store.onGetAttachmentByKey = { attachmentKey, callIndex ->
            if (callIndex == 2) {
                manager.beginKeyClear("OTHER0001")
                manager.endKeyClear("OTHER0001")
            }
            store.delegate.getAttachmentByKey(attachmentKey)
        }
        val budget = PrefetchDownloadBudget(59)

        val result = manager.ensureLocalMirrorForPrefetch(currentRow(metadata), emptySet(), budget)

        assertTrue("an already-fresh SAF hit must succeed: ${result.exceptionOrNull()}", result.isSuccess)
        assertEquals(
            "an already-fresh SAF hit must be served by the mirror path, not a cache fallback",
            AttachmentResolutionSource.MIRROR,
            manager.lastResolutionSource(key)
        )
        assertEquals(
            "the existing target must be returned",
            target.canonicalPath,
            result.getOrThrow().canonicalPath
        )
        assertEquals("an already-fresh copy must not open the SAF stream", 0, opens)
        assertEquals("the SAF document must be selected once", 1, selects)
        assertEquals("no budget may be reserved or consumed", 59L, budget.remainingBytes)
        assertTrue("the fresh target must stay", target.exists())
        assertEquals("the fresh target must keep 59 bytes", 59L, target.length())
        val row = currentRow(metadata)
        assertEquals("the pointer must still be the target", target.absolutePath, row.localCachePath)
        assertTrue(
            "the key must be Cached, got ${manager.downloadStates.value[key]}",
            manager.downloadStates.value[key] is DownloadState.Cached
        )
        assertTrue("no notice may be posted", manager.cacheNotices.value.isEmpty())
    }

    // -------------------------------------------------------------------------
    // Cancellation during rejection read / multi-row rollback / SAF hook
    // -------------------------------------------------------------------------

    @Test
    fun conditionalUpdateZeroRejectionReadCancelledStillCleansTargetAndResetsIdle() = runBlocking {
        val store = DelegatingStore(metadata)
        manager = newManager(store)
        val budget = PrefetchDownloadBudget(59)
        val rejectionReadEntered = CompletableDeferred<Unit>()
        val rejectionReadGate = CompletableDeferred<Unit>()
        store.onUpdateIfIdentityMatches = { args ->
            if (store.updateIfIdentityMatchesCalls == 1) 0 else store.forwardUpdateIfIdentityMatches(args)
        }
        store.onGetAttachmentByKey = { attachmentKey, callIndex ->
            if (callIndex == 5) {
                rejectionReadEntered.complete(Unit)
                rejectionReadGate.await()
                throw CancellationException("injected rejection read cancellation")
            }
            store.delegate.getAttachmentByKey(attachmentKey)
        }
        enqueueGraphDownload()

        val job = launch {
            manager.ensureCachedForPrefetch(currentRow(metadata), emptySet(), budget)
        }
        withTimeout(5_000L) { rejectionReadEntered.await() }
        job.cancel()
        rejectionReadGate.complete(Unit)
        withTimeout(5_000L) { job.join() }

        assertTrue("the job must be cancelled", job.isCancelled)
        assertFalse("the rejected target must be cleaned", paperTarget().exists())
        assertTrue("no .part file may remain", partFiles().isEmpty())
        val row = currentRow(metadata)
        assertNull("the pointer must not be written", row.localCachePath)
        assertNull("the eTag must not be written", row.remoteETag)
        assertEquals("the cached size must not be written", 0L, row.cachedSizeBytes)
        assertNull("no state may remain", manager.downloadStates.value[key])
        assertEquals("the reserved budget must be released", 59L, budget.remainingBytes)
        assertTrue("no notice may be posted", manager.cacheNotices.value.isEmpty())
    }

    @Test
    fun conditionalUpdateMultipleRowsRollbackCancelledStillCleansAndResetsIdle() = runBlocking {
        val store = DelegatingStore(metadata)
        manager = newManager(store)
        val budget = PrefetchDownloadBudget(59)
        val rollbackEntered = CompletableDeferred<Unit>()
        val rollbackGate = CompletableDeferred<Unit>()
        store.onUpdateIfIdentityMatches = { args ->
            if (store.updateIfIdentityMatchesCalls == 1) 2 else store.forwardUpdateIfIdentityMatches(args)
        }
        store.onClearIfPathMatches = { _, _ ->
            rollbackEntered.complete(Unit)
            rollbackGate.await()
            throw CancellationException("injected rollback cancellation")
        }
        enqueueGraphDownload()

        val job = launch {
            manager.ensureCachedForPrefetch(currentRow(metadata), emptySet(), budget)
        }
        withTimeout(5_000L) { rollbackEntered.await() }
        job.cancel()
        rollbackGate.complete(Unit)
        withTimeout(5_000L) { job.join() }

        assertTrue("the job must be cancelled", job.isCancelled)
        assertEquals(
            "the conditional rollback must be called exactly once",
            1,
            store.clearIfPathMatchesCalls
        )
        val row = currentRow(metadata)
        assertNull("the pointer must not be written", row.localCachePath)
        assertNull("the eTag must not be written", row.remoteETag)
        assertEquals("the cached size must not be written", 0L, row.cachedSizeBytes)
        assertFalse("the rejected target must be cleaned", paperTarget().exists())
        assertTrue("no .part file may remain", partFiles().isEmpty())
        assertNull("no state may remain", manager.downloadStates.value[key])
        assertEquals("the reserved budget must be released", 59L, budget.remainingBytes)
        assertTrue("no notice may be posted", manager.cacheNotices.value.isEmpty())
    }

    @Test
    fun safConditionalUpdateCancelledDuringHookCleansTargetAndReleasesBudget() = runBlocking {
        prefs.localStorageMirrorPath = "content://test/tree/root"
        val store = DelegatingStore(metadata)
        manager = newManager(store)
        val budget = PrefetchDownloadBudget(59)
        var opens = 0
        manager.safDocumentAccess = fakeAccess(payload = bytes, onOpen = { opens++ })
        val updateEntered = CompletableDeferred<Unit>()
        val updateGate = CompletableDeferred<Unit>()
        store.onUpdateIfIdentityMatches = { args ->
            if (store.updateIfIdentityMatchesCalls == 1) {
                updateEntered.complete(Unit)
                try {
                    updateGate.await()
                    0
                } catch (_: CancellationException) {
                    0
                }
            } else {
                store.forwardUpdateIfIdentityMatches(args)
            }
        }
        val outcome = CompletableDeferred<Result<File>>()
        val job = launch {
            val result: Result<File> = try {
                manager.ensureLocalMirrorForPrefetch(currentRow(metadata), emptySet(), budget)
            } catch (ce: CancellationException) {
                Result.failure(ce)
            }
            outcome.complete(result)
        }
        withTimeout(5_000L) { updateEntered.await() }
        job.cancel()
        updateGate.complete(Unit)
        withTimeout(5_000L) { job.join() }
        val outcomeResult = withTimeout(1_000L) { outcome.await() }

        assertTrue("the job must be cancelled", job.isCancelled)
        assertTrue("the call must report a failure", outcomeResult.isFailure)
        assertTrue(
            "the failure must be a cancellation, got ${outcomeResult.exceptionOrNull()}",
            outcomeResult.exceptionOrNull() is CancellationException
        )
        assertNull("no Cached state may remain", manager.downloadStates.value[key])
        assertFalse("the staged target must be cleaned", paperTarget().exists())
        assertTrue("no .part file may remain", partFiles().isEmpty())
        val row = currentRow(metadata)
        assertNull("the pointer must not be written", row.localCachePath)
        assertNull("the eTag must not be written", row.remoteETag)
        assertEquals("the cached size must not be written", 0L, row.cachedSizeBytes)
        assertEquals("the reservation must be released", 59L, budget.remainingBytes)
        assertEquals("the SAF stream must be opened once", 1, opens)
        assertEquals(
            "the conditional update must be attempted once",
            1,
            store.updateIfIdentityMatchesCalls
        )
        assertTrue("no notice may be posted", manager.cacheNotices.value.isEmpty())
    }

    // -------------------------------------------------------------------------
    // SAF outer catch order, readability rollback, post-commit cancel and wipe
    // -------------------------------------------------------------------------

    @Test
    fun safOuterCatchSetsIdleBeforeSuspendedCleanup() = runBlocking {
        prefs.localStorageMirrorPath = "content://test/tree/root"
        val store = DelegatingStore(metadata)
        manager = newManager(store)
        val budget = PrefetchDownloadBudget(59)
        manager.safDocumentAccess = fakeAccess(payload = bytes)
        val target = paperTarget()
        var updateThrew = false
        var observationRecorded = false
        var observedState: DownloadState? = null
        var observedTargetExists: Boolean? = null
        store.onUpdateIfIdentityMatches = { _ ->
            updateThrew = true
            throw IOException("injected update io")
        }
        store.onGetAttachmentByKey = { attachmentKey, _ ->
            if (updateThrew && !observationRecorded) {
                observationRecorded = true
                observedState = manager.downloadStates.value[key]
                observedTargetExists = target.exists()
            }
            store.delegate.getAttachmentByKey(attachmentKey)
        }

        val result = manager.ensureLocalMirrorForPrefetch(currentRow(metadata), emptySet(), budget)

        assertTrue("the outer catch cleanup must have been observed", observationRecorded)
        assertNull("the outer catch must set Idle before the suspended cleanup", observedState)
        assertTrue(
            "the cleanup must observe the target before deleting it, got $observedTargetExists",
            observedTargetExists == true
        )
        assertTrue("the injected I/O failure must surface as a failure", result.isFailure)
        val error = result.exceptionOrNull()
        assertTrue(
            "expected LocalMirrorAttachmentMissingException, got $error",
            error is LocalMirrorAttachmentMissingException
        )
        assertFalse("the staged target must be cleaned", target.exists())
        assertTrue("no .part file may remain", partFiles().isEmpty())
        val row = currentRow(metadata)
        assertNull("the pointer must not be written", row.localCachePath)
        assertNull("the eTag must not be written", row.remoteETag)
        assertEquals("the cached size must not be written", 0L, row.cachedSizeBytes)
        assertEquals("the reservation must be released", 59L, budget.remainingBytes)
        assertNull("no state may remain", manager.downloadStates.value[key])
        assertTrue("no notice may be posted", manager.cacheNotices.value.isEmpty())
    }

    @Test
    fun safReadabilityRollbackReleasesReservationAndClearsPointer() = runBlocking {
        prefs.localStorageMirrorPath = "content://test/tree/root"
        val store = DelegatingStore(metadata)
        manager = newManager(store)
        val budget = PrefetchDownloadBudget(59)
        manager.safDocumentAccess = fakeAccess(payload = bytes)
        val target = paperTarget()
        manager.onDownloadCommitCheckpoint = { checkpoint ->
            if (checkpoint == DownloadCommitCheckpoint.CACHE_POINTER_WRITTEN) {
                target.delete()
            }
        }

        val result = manager.ensureLocalMirrorForPrefetch(currentRow(metadata), emptySet(), budget)

        assertTrue("an unreadable committed target must fail", result.isFailure)
        val error = result.exceptionOrNull()
        assertTrue(
            "expected SafeDownloadException, got $error",
            error is SafeDownloadException
        )
        assertEquals(
            strings[R.string.data_onedrive_file_cached_file_unreadable],
            error?.message
        )
        assertEquals(
            "the conditional rollback must be attempted exactly once",
            1,
            store.clearIfPathMatchesCalls
        )
        assertEquals(
            "the conditional rollback must clear the pointer row",
            listOf(1),
            store.clearIfPathMatchesResults
        )
        val row = currentRow(metadata)
        assertNull("the pointer must be cleared", row.localCachePath)
        assertNull("the eTag must be cleared", row.remoteETag)
        assertEquals("the cached size must be cleared", 0L, row.cachedSizeBytes)
        assertFalse("the target must stay deleted", target.exists())
        assertTrue("no .part file may remain", partFiles().isEmpty())
        assertEquals("the reservation must be released", 59L, budget.remainingBytes)
        assertNull("no state may remain", manager.downloadStates.value[key])
        assertTrue("no notice may be posted", manager.cacheNotices.value.isEmpty())
    }

    @Test
    fun safPostCommitRefreshCancelKeepsFileAndCommitsBudget() = runBlocking {
        prefs.localStorageMirrorPath = "content://test/tree/root"
        val store = DelegatingStore(metadata)
        manager = newManager(store)
        val budget = PrefetchDownloadBudget(59)
        manager.safDocumentAccess = fakeAccess(payload = bytes)
        val refreshEntered = CompletableDeferred<Unit>()
        val refreshGate = CompletableDeferred<Unit>()
        store.onRefreshItemAttachmentFlags = { itemKey ->
            refreshEntered.complete(Unit)
            refreshGate.await()
            store.delegate.refreshItemAttachmentFlags(itemKey)
        }
        val outcome = CompletableDeferred<Result<File>>()
        val job = launch {
            val result: Result<File> = try {
                manager.ensureLocalMirrorForPrefetch(currentRow(metadata), emptySet(), budget)
            } catch (ce: CancellationException) {
                Result.failure(ce)
            }
            outcome.complete(result)
        }
        withTimeout(5_000L) { refreshEntered.await() }
        job.cancel()
        refreshGate.complete(Unit)
        withTimeout(5_000L) { job.join() }
        withTimeout(1_000L) { outcome.await() }

        val target = paperTarget()
        assertTrue("the committed copy must be kept", target.exists())
        assertArrayEquals("the committed copy must keep the streamed bytes", bytes, target.readBytes())
        assertEquals("the committed copy must keep 59 bytes", 59L, target.length())
        val row = currentRow(metadata)
        assertEquals("the committed pointer must be kept", target.absolutePath, row.localCachePath)
        assertEquals("the SAF eTag must be kept", "saf:1700000000000:59", row.remoteETag)
        assertEquals("the committed bytes must stay charged to the budget", 0L, budget.remainingBytes)
        assertTrue(
            "the key must stay Cached, got ${manager.downloadStates.value[key]}",
            manager.downloadStates.value[key] is DownloadState.Cached
        )
        assertTrue("no .part file may remain", partFiles().isEmpty())
        assertTrue("no notice may be posted", manager.cacheNotices.value.isEmpty())
    }

    @Test
    fun safWipeAfterPointerCommittedRollsBackAndReleasesBudget() = runBlocking {
        prefs.localStorageMirrorPath = "content://test/tree/root"
        val store = DelegatingStore(metadata)
        manager = newManager(store)
        val budget = PrefetchDownloadBudget(59)
        manager.safDocumentAccess = fakeAccess(payload = bytes)
        manager.onDownloadCommitCheckpoint = { checkpoint ->
            if (checkpoint == DownloadCommitCheckpoint.CACHE_POINTER_WRITTEN) {
                manager.beginClear()
            }
        }

        val outcome: Result<File> = try {
            manager.ensureLocalMirrorForPrefetch(currentRow(metadata), emptySet(), budget)
        } catch (ce: CancellationException) {
            Result.failure(ce)
        } finally {
            manager.endClear()
            manager.onDownloadCommitCheckpoint = null
        }

        assertTrue("a wipe after the pointer commit must fail", outcome.isFailure)
        val error = outcome.exceptionOrNull()
        assertTrue(
            "expected DownloadCancelledException, got $error",
            error is DownloadCancelledException
        )
        val row = currentRow(metadata)
        assertNull("the committed pointer must be rolled back", row.localCachePath)
        assertNull("the eTag must be rolled back", row.remoteETag)
        assertEquals("the cached size must be rolled back", 0L, row.cachedSizeBytes)
        assertFalse("the committed target must be deleted", paperTarget().exists())
        assertTrue("no .part file may remain", partFiles().isEmpty())
        assertEquals("the reservation must be released", 59L, budget.remainingBytes)
        assertNull("no state may remain", manager.downloadStates.value[key])
        assertTrue("no notice may be posted", manager.cacheNotices.value.isEmpty())
    }

    @Test
    fun refreshedResolutionRefusesOldGenerationBytesWhenRowIsReplacedDuringInvalidation() = runBlocking {
        val keyDir = File(cacheDir, key).apply { mkdirs() }
        val wrongName = File(keyDir, "Other.pdf").apply { writeBytes(otherBytes) }
        val oldDefault = File(keyDir, "Paper.pdf").apply { writeBytes(bytes) }
        val firstRow = defaultRow().copy(
            filename = "Paper.pdf",
            md5 = md5Of(bytes),
            version = 1L,
            localCachePath = wrongName.absolutePath,
            remoteETag = "\"etag-old\"",
            cachedSizeBytes = bytes.size.toLong()
        )
        val replacementRow = defaultRow().copy(
            filename = "Paper.pdf",
            md5 = md5Of(otherBytes),
            version = 2L,
            localCachePath = null,
            remoteETag = null,
            cachedSizeBytes = 0L
        )
        metadata.putAttachment(firstRow)
        val store = DelegatingStore(metadata)
        manager = newManager(store)
        store.onClearAttachmentCache = { attachmentKey ->
            // The in-process sync replaces the row with the newer version while the targeted
            // invalidation is suspended; the clear then applies to the newer row's cache columns.
            metadata.putAttachment(replacementRow)
            store.delegate.clearAttachmentCache(attachmentKey)
        }
        enqueueGraphDownload(
            name = "Paper.pdf",
            payload = otherBytes,
            etagJson = "\\\"etag-v2\\\"",
            downloadPath = "/download/v2"
        )

        val result = manager.ensureCachedAttachmentForReader(firstRow)

        assertTrue("the new version must download cleanly: ${result.exceptionOrNull()}", result.isSuccess)
        assertArrayEquals(
            "the reader must open the new generation bytes",
            otherBytes,
            result.getOrThrow().readBytes()
        )
        val current = currentRow(metadata)
        assertEquals(2L, current.version)
        assertEquals(md5Of(otherBytes), current.md5)
        assertEquals(oldDefault.absolutePath, current.localCachePath)
        assertArrayEquals(otherBytes, oldDefault.readBytes())
        assertEquals("exactly the v2 metadata and download may be requested", 2, server.requestCount)
        assertFalse("the old wrong-name file must have been invalidated", wrongName.exists())
    }

    private companion object {
        private const val SAF_DOC_LAST_MODIFIED = 1_700_000_000_000L
    }
}
