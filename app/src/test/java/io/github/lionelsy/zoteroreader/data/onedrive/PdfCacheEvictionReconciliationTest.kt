package io.github.lionelsy.zoteroreader.data.onedrive

import io.github.lionelsy.zoteroreader.ResourceFileAppStrings
import io.github.lionelsy.zoteroreader.data.db.AttachmentEntity
import io.github.lionelsy.zoteroreader.data.prefs.AppPreferences
import io.github.lionelsy.zoteroreader.domain.DownloadState
import io.github.lionelsy.zoteroreader.domain.NoteImageInvalidationSource
import io.github.lionelsy.zoteroreader.domain.OneDriveFileService
import java.io.ByteArrayInputStream
import java.io.File
import java.io.InputStream
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import okhttp3.OkHttpClient
import okhttp3.mockwebserver.Dispatcher
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.RecordedRequest
import okio.Buffer
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

/**
 * Regression tests for reconciling an orphan that was deleted while a concurrent commit still
 * referenced its path.
 *
 * Uses the path-conditioned metadata clear added for this reconciliation, so it belongs to the
 * new-API compile tier.
 */
class PdfCacheEvictionReconciliationTest {
    private val strings = ResourceFileAppStrings()
    @get:Rule val tempFolder = TemporaryFolder()
    private lateinit var cacheDir: File
    private lateinit var metadata: FakeAttachmentCacheMetadataStore
    private var manager: OneDriveFileManager? = null
    private var server: MockWebServer? = null

    @Before fun setUp() {
        PdfCacheEvictor.resetPostCommitCoalescingForTests()
        cacheDir = tempFolder.newFolder("pdf_cache")
        metadata = FakeAttachmentCacheMetadataStore()
    }

    @After fun tearDown() {
        metadata.attachments.keys.forEach { key -> manager?.cancelDownload(key) }
        manager?.cancelAllDownloads()
        server?.shutdown()
    }

    private fun orphan(key: String, size: Int, mtime: Long): File {
        val file = File(File(cacheDir, key).apply { mkdirs() }, "Paper.pdf")
        file.writeBytes(ByteArray(size) { 0x25 })
        assertTrue("fixture mtime must stick", file.setLastModified(mtime))
        return file
    }

    private fun liveRow(key: String, file: File, lastOpenedAt: Long = 1L): AttachmentEntity =
        pdfAttachment(key).copy(
            localCachePath = file.absolutePath,
            cachedSizeBytes = file.length(),
            lastOpenedAt = lastOpenedAt
        )

    private fun evict(
        store: AttachmentCacheMetadataStore = metadata,
        limitBytes: Long,
        active: () -> Set<String> = { emptySet() }
    ): PdfCacheEvictor.EvictionOutcome = runBlocking {
        PdfCacheEvictor.evictWithOutcome(
            cacheRootDir = cacheDir,
            metadataStore = store,
            limitBytes = limitBytes,
            protectedAttachmentKey = null,
            activeAttachmentKeys = active
        )
    }

    private fun body(key: String): ByteArray = "%PDF-1.7\nConcurrency $key".toByteArray()

    private fun pdfBytes(key: String): ByteArray = "%PDF-1.7\nSAF $key".toByteArray()

    private fun serveKeys(vararg keys: String): Dispatcher {
        val srv = server!!
        return object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                val path = request.path.orEmpty()
                val key = keys.firstOrNull { path.contains(it) }
                    ?: return MockResponse().setResponseCode(404)
                return if (path.startsWith("/download/")) {
                    MockResponse().setResponseCode(200).setBody(Buffer().write(body(key)))
                } else {
                    metadataAnswer(key, srv.url("/download/$key/body").toString(), body(key).size)
                }
            }
        }
    }

    private fun fakeSafDocumentAccess(): SafMirrorDocumentAccess = object : SafMirrorDocumentAccess {
        override suspend fun selectDocument(
            safeKey: String,
            attachment: AttachmentEntity,
            treeUriString: String,
            operation: ActiveOperation?
        ): SafMirrorDocument? = SafMirrorDocument(
            docId = "doc-$safeKey",
            displayName = attachment.filename,
            sizeBytes = pdfBytes(safeKey).size.toLong(),
            lastModified = 1_700_000_000_000L
        )

        override fun openStream(treeUriString: String, document: SafMirrorDocument): InputStream =
            ByteArrayInputStream(pdfBytes(document.docId.removePrefix("doc-")))
    }

    @Test
    fun deletedOrphanWithLiveRowIsReconciledByAPathConditionedClear() {
        val raceKey = "RACE0001"
        val race = orphan(raceKey, 100, 1_000_000L)
        val conditionalClears = mutableListOf<Pair<String, String>>()
        val store = object : AttachmentCacheMetadataStore by metadata {
            override suspend fun getAttachmentByKey(attachmentKey: String): AttachmentEntity? {
                if (attachmentKey == raceKey && !race.exists() &&
                    metadata.attachments[raceKey]?.localCachePath == null
                ) {
                    metadata.putAttachment(liveRow(raceKey, race, 9L))
                }
                return metadata.getAttachmentByKey(attachmentKey)
            }

            override suspend fun clearAttachmentCacheIfPathMatches(
                attachmentKey: String,
                expectedPath: String
            ): Int {
                conditionalClears += attachmentKey to expectedPath
                val row = metadata.attachments[attachmentKey]
                if (row != null && row.localCachePath == expectedPath) {
                    metadata.clearAttachmentCache(attachmentKey)
                    return 1
                }
                return 0
            }
        }

        val outcome = evict(store, limitBytes = 50L)

        assertFalse(race.exists())
        assertEquals(1, outcome.evictedCount)
        assertTrue(outcome.evictedKeys.isEmpty())
        assertEquals(setOf(raceKey), outcome.clearedMissingKeys)
        assertEquals(listOf(raceKey to race.absolutePath), conditionalClears)
        assertNull(metadata.attachments.getValue(raceKey).localCachePath)
    }

    @Test
    fun deletedOrphanWithANewFileAtTheSamePathIsNotReconciled() {
        val raceKey = "NEWFILE1"
        val race = orphan(raceKey, 100, 1_000_000L)
        val conditionalClears = mutableListOf<String>()
        val store = object : AttachmentCacheMetadataStore by metadata {
            override suspend fun getAttachmentByKey(attachmentKey: String): AttachmentEntity? {
                if (attachmentKey == raceKey && !race.exists() &&
                    metadata.attachments[raceKey]?.localCachePath == null
                ) {
                    metadata.putAttachment(liveRow(raceKey, race, 9L))
                    race.parentFile?.mkdirs()
                    race.writeBytes(ByteArray(60) { 0x33 })
                }
                return metadata.getAttachmentByKey(attachmentKey)
            }

            override suspend fun clearAttachmentCacheIfPathMatches(
                attachmentKey: String,
                expectedPath: String
            ): Int {
                conditionalClears += attachmentKey
                return 0
            }
        }

        val outcome = evict(store, limitBytes = 50L)

        assertTrue("a new file at the same path must not be reconciled away", race.exists())
        assertEquals(60L, race.length())
        assertEquals(race.absolutePath, metadata.attachments.getValue(raceKey).localCachePath)
        assertTrue(
            "no conditional clear may run while a new file owns the path",
            conditionalClears.isEmpty()
        )
        assertEquals(1, outcome.evictedCount)
        assertTrue(outcome.clearedMissingKeys.isEmpty())
    }

    @Test
    fun deletedOrphanWhoseRowWasRewrittenElsewhereIsNotReconciled() {
        val raceKey = "MOVED001"
        val race = orphan(raceKey, 100, 1_000_000L)
        val otherPath = File(File(cacheDir, "OTHER0001").apply { mkdirs() }, "Renamed.pdf")
            .apply { writeBytes(ByteArray(40)) }
        val conditionalClears = mutableListOf<String>()
        val store = object : AttachmentCacheMetadataStore by metadata {
            override suspend fun getAttachmentByKey(attachmentKey: String): AttachmentEntity? {
                if (attachmentKey == raceKey && !race.exists() &&
                    metadata.attachments[raceKey]?.localCachePath == null
                ) {
                    metadata.putAttachment(
                        pdfAttachment(raceKey).copy(
                            localCachePath = otherPath.absolutePath,
                            lastOpenedAt = 9L
                        )
                    )
                }
                return metadata.getAttachmentByKey(attachmentKey)
            }

            override suspend fun clearAttachmentCacheIfPathMatches(
                attachmentKey: String,
                expectedPath: String
            ): Int {
                conditionalClears += attachmentKey
                return 0
            }
        }

        val outcome = evict(store, limitBytes = 50L)

        assertFalse(race.exists())
        assertTrue(otherPath.exists())
        assertEquals(otherPath.absolutePath, metadata.attachments.getValue(raceKey).localCachePath)
        assertTrue("a row that now points elsewhere must not be cleared", conditionalClears.isEmpty())
        assertTrue(outcome.clearedMissingKeys.isEmpty())
        assertEquals(1, outcome.evictedCount)
    }

    @Test
    fun deletedOrphanWhoseConditionalClearAffectsNoRowIsNotReported() {
        val raceKey = "LOST0001"
        val race = orphan(raceKey, 100, 1_000_000L)
        val otherPath = File(cacheDir, "$raceKey/Renamed.pdf")
        val conditionalClears = mutableListOf<Pair<String, String>>()
        val store = object : AttachmentCacheMetadataStore by metadata {
            override suspend fun getAttachmentByKey(attachmentKey: String): AttachmentEntity? {
                if (attachmentKey == raceKey && !race.exists() &&
                    metadata.attachments[raceKey]?.localCachePath == null
                ) {
                    metadata.putAttachment(liveRow(raceKey, race, 9L))
                }
                return metadata.getAttachmentByKey(attachmentKey)
            }

            override suspend fun clearAttachmentCacheIfPathMatches(
                attachmentKey: String,
                expectedPath: String
            ): Int {
                conditionalClears += attachmentKey to expectedPath
                metadata.attachments[attachmentKey]?.let {
                    metadata.putAttachment(it.copy(localCachePath = otherPath.absolutePath))
                }
                return 0
            }
        }

        val outcome = evict(store, limitBytes = 50L)

        assertEquals(listOf(raceKey to race.absolutePath), conditionalClears)
        assertEquals(
            "only a clear that affected a row may be reported",
            emptySet<String>(),
            outcome.clearedMissingKeys
        )
        assertEquals(1, outcome.evictedCount)
    }

    @Test
    fun orphanReconciliationClearsTheCachedStateThroughPdfCacheManagerEvictIfNeeded() = runBlocking {
        val raceKey = "RACE0001"
        val race = orphan(raceKey, 100, 1_000_000L)
        val files = RecordingSynchronizingFileService()
        val conditionalClears = mutableListOf<Pair<String, String>>()
        val store = object : AttachmentCacheMetadataStore by metadata {
            override suspend fun getAttachmentByKey(attachmentKey: String): AttachmentEntity? {
                if (attachmentKey == raceKey && !race.exists() &&
                    metadata.attachments[raceKey]?.localCachePath == null
                ) {
                    metadata.putAttachment(liveRow(raceKey, race, 9L))
                }
                return metadata.getAttachmentByKey(attachmentKey)
            }

            override suspend fun clearAttachmentCacheIfPathMatches(
                attachmentKey: String,
                expectedPath: String
            ): Int {
                conditionalClears += attachmentKey to expectedPath
                val row = metadata.attachments[attachmentKey]
                if (row != null && row.localCachePath == expectedPath) {
                    metadata.clearAttachmentCache(attachmentKey)
                    return 1
                }
                return 0
            }
        }
        val cacheManager = PdfCacheManager(
            cacheRootDir = cacheDir,
            metadataStore = store,
            prefs = AppPreferences.createForTesting(strings = strings),
            fileService = files,
            strings = strings
        ).apply { cacheLimitProvider = { 50L } }

        val evicted = cacheManager.evictIfNeeded()

        assertEquals(1, evicted)
        assertFalse(race.exists())
        assertEquals(listOf(raceKey), files.invalidated)
        assertEquals(1L, files.noteImageRevision.value)
        assertEquals(listOf(raceKey to race.absolutePath), conditionalClears)
        assertNull(metadata.attachments.getValue(raceKey).localCachePath)
    }

    @Test
    fun orphanReconciliationClearsTheCachedStateOfTheCommittedKeyAfterADownloadCommit() = runBlocking {
        val raceKey = "RACE0002"
        val k2 = "DL000002"
        metadata.putAttachment(pdfAttachment(raceKey))
        metadata.putAttachment(pdfAttachment(k2))
        val raceFile = File(File(cacheDir, raceKey), "Paper.pdf")
        val k2File = File(File(cacheDir, k2), "Paper.pdf")
        var armed = false
        val conditionalClears = mutableListOf<Pair<String, String>>()
        val store = object : AttachmentCacheMetadataStore by metadata {
            override suspend fun getAttachmentByKey(attachmentKey: String): AttachmentEntity? {
                if (armed && attachmentKey == raceKey && !raceFile.exists() &&
                    metadata.attachments[raceKey]?.localCachePath == null &&
                    metadata.attachments[raceKey]?.isDeleted == false
                ) {
                    metadata.putAttachment(
                        pdfAttachment(raceKey).copy(
                            localCachePath = raceFile.absolutePath,
                            lastOpenedAt = 9L
                        )
                    )
                }
                return metadata.getAttachmentByKey(attachmentKey)
            }

            override suspend fun clearAttachmentCacheIfPathMatches(
                attachmentKey: String,
                expectedPath: String
            ): Int {
                conditionalClears += attachmentKey to expectedPath
                val row = metadata.attachments[attachmentKey]
                if (row != null && row.localCachePath == expectedPath) {
                    metadata.clearAttachmentCache(attachmentKey)
                    return 1
                }
                return 0
            }
        }
        val prefs = AppPreferences.createForTesting(strings = strings).apply {
            oneDriveBasePath = "Zotero/storage"
        }
        val mockServer = MockWebServer().apply { start() }
        server = mockServer
        mockServer.dispatcher = serveKeys(raceKey, k2)
        val files = OneDriveFileManager(
            cacheRootDir = cacheDir,
            metadataStore = store,
            prefs = prefs,
            authService = FakeOneDriveAuthService(),
            okHttpClient = OkHttpClient.Builder()
                .connectTimeout(5, TimeUnit.SECONDS)
                .readTimeout(30, TimeUnit.SECONDS)
                .build(),
            graphBaseUrl = mockServer.url("/").toString(),
            strings = strings
        )
        manager = files

        val first = withContext(Dispatchers.IO) {
            files.ensureCachedAttachment(metadata.attachments.getValue(raceKey))
        }
        assertTrue("the prewarm download must succeed: ${first.exceptionOrNull()}", first.isSuccess)
        assertTrue(raceFile.exists())
        assertTrue(files.downloadStates.value[raceKey] is DownloadState.Cached)

        metadata.clearAttachmentCache(raceKey)
        assertTrue(raceFile.setLastModified(1L))

        PdfCacheEvictor.resetPostCommitCoalescingForTests()
        files.cacheLimitProvider = { body(k2).size.toLong() }

        armed = true
        val second = withContext(Dispatchers.IO) {
            files.ensureCachedAttachment(metadata.attachments.getValue(k2))
        }

        assertTrue("the second download must succeed: ${second.exceptionOrNull()}", second.isSuccess)
        assertTrue(k2File.exists())
        assertTrue(files.downloadStates.value[k2] is DownloadState.Cached)
        assertNull("the reconciled key's Cached state must be dropped", files.downloadStates.value[raceKey])
        assertFalse(raceFile.exists())
        assertEquals(listOf(raceKey to raceFile.absolutePath), conditionalClears)
        assertNull(metadata.attachments.getValue(raceKey).localCachePath)
        assertEquals(1L, files.noteImageRevision.value)
        assertFalse("the deleted orphan's empty key directory is pruned", File(cacheDir, raceKey).exists())
    }

    @Test
    fun safCommitPathOrphanReconciliationDropsCachedStateAndPrunesKeyDirectory() = runBlocking {
        val raceKey = "RACE0003"
        val k2 = "DL000003"
        metadata.putAttachment(pdfAttachment(raceKey))
        metadata.putAttachment(pdfAttachment(k2))
        val raceFile = File(File(cacheDir, raceKey), "Paper.pdf")
        val k2File = File(File(cacheDir, k2), "Paper.pdf")
        var armed = false
        val conditionalClears = mutableListOf<Pair<String, String>>()
        val store = object : AttachmentCacheMetadataStore by metadata {
            override suspend fun getAttachmentByKey(attachmentKey: String): AttachmentEntity? {
                if (armed && attachmentKey == raceKey && !raceFile.exists() &&
                    metadata.attachments[raceKey]?.localCachePath == null &&
                    metadata.attachments[raceKey]?.isDeleted == false
                ) {
                    metadata.putAttachment(
                        pdfAttachment(raceKey).copy(
                            localCachePath = raceFile.absolutePath,
                            lastOpenedAt = 9L
                        )
                    )
                }
                return metadata.getAttachmentByKey(attachmentKey)
            }

            override suspend fun clearAttachmentCacheIfPathMatches(
                attachmentKey: String,
                expectedPath: String
            ): Int {
                conditionalClears += attachmentKey to expectedPath
                val row = metadata.attachments[attachmentKey]
                if (row != null && row.localCachePath == expectedPath) {
                    metadata.clearAttachmentCache(attachmentKey)
                    return 1
                }
                return 0
            }
        }
        val prefs = AppPreferences.createForTesting(strings = strings).apply {
            oneDriveBasePath = "Zotero/storage"
            localStorageMirrorPath = "content://test/tree/mirror"
        }
        val files = OneDriveFileManager(
            cacheRootDir = cacheDir,
            metadataStore = store,
            prefs = prefs,
            authService = FakeOneDriveAuthService(),
            okHttpClient = OkHttpClient.Builder()
                .connectTimeout(1, TimeUnit.SECONDS)
                .readTimeout(5, TimeUnit.SECONDS)
                .build(),
            graphBaseUrl = "http://127.0.0.1:1/",
            strings = strings
        ).apply { safDocumentAccess = fakeSafDocumentAccess() }
        manager = files

        val first = withContext(Dispatchers.IO) {
            files.ensureCachedAttachment(metadata.attachments.getValue(raceKey))
        }
        assertTrue("the prewarm SAF mirror copy must succeed: ${first.exceptionOrNull()}", first.isSuccess)
        assertTrue(raceFile.exists())
        assertTrue(files.downloadStates.value[raceKey] is DownloadState.Cached)

        metadata.clearAttachmentCache(raceKey)
        assertTrue(raceFile.setLastModified(1L))

        PdfCacheEvictor.resetPostCommitCoalescingForTests()
        files.cacheLimitProvider = { pdfBytes(k2).size.toLong() }

        armed = true
        val second = withContext(Dispatchers.IO) {
            files.ensureCachedAttachment(metadata.attachments.getValue(k2))
        }

        assertTrue("the second SAF mirror commit must succeed: ${second.exceptionOrNull()}", second.isSuccess)
        assertTrue(k2File.exists())
        assertTrue(files.downloadStates.value[k2] is DownloadState.Cached)
        assertNull("the reconciled key's Cached state must be dropped", files.downloadStates.value[raceKey])
        assertFalse(raceFile.exists())
        assertEquals(listOf(raceKey to raceFile.absolutePath), conditionalClears)
        assertNull(metadata.attachments.getValue(raceKey).localCachePath)
        assertEquals(1L, files.noteImageRevision.value)
        assertFalse("the deleted orphan's empty key directory is pruned", File(cacheDir, raceKey).exists())
    }

    @Test
    fun evictionPassUnderTheLimitReadsOneLruSnapshotAndDoesNoRowLookups() {
        val orphanFile = orphan("IDLE00001", 100, 1_000_000L)
        var lookups = 0
        var clears = 0
        val store = object : AttachmentCacheMetadataStore by metadata {
            override suspend fun getAttachmentByKey(attachmentKey: String): AttachmentEntity? {
                lookups++
                return metadata.getAttachmentByKey(attachmentKey)
            }

            override suspend fun clearAttachmentCacheIfPathMatches(
                attachmentKey: String,
                expectedPath: String
            ): Int {
                clears++
                return metadata.clearAttachmentCacheIfPathMatches(attachmentKey, expectedPath)
            }
        }

        val outcome = evict(store, limitBytes = 100L)

        assertTrue(orphanFile.exists())
        assertEquals(0, outcome.evictedCount)
        assertEquals(1, metadata.lruQueryCount)
        assertEquals(0, lookups)
        assertEquals(0, clears)
    }

    private class RecordingSynchronizingFileService : OneDriveFileService,
        DownloadStateSynchronizer, NoteImageInvalidationSource {
        override val downloadStates: StateFlow<Map<String, DownloadState>> = MutableStateFlow(emptyMap())
        private val revision = MutableStateFlow(0L)
        override val noteImageRevision: StateFlow<Long> = revision
        val invalidated = mutableListOf<String>()
        var invalidateNoteStateCalls = 0
            private set

        override suspend fun ensureCachedAttachment(attachment: AttachmentEntity): Result<File> =
            Result.failure(IllegalStateException("not used"))
        override suspend fun redownloadAttachment(attachment: AttachmentEntity): Result<File> =
            ensureCachedAttachment(attachment)
        override fun cancelDownload(attachmentKey: String) = Unit
        override fun invalidateCachedStates(attachmentKeys: Collection<String>) { invalidated += attachmentKeys }
        override fun dropUnreadableCachedStates() = Unit
        override fun invalidateNoteImageState() {
            invalidateNoteStateCalls++
            revision.update { it + 1L }
        }
    }
}

private fun metadataAnswer(key: String, downloadUrl: String, size: Int): MockResponse =
    MockResponse().setResponseCode(200).setBody(
        """
        {
          "id": "item-$key",
          "name": "Paper.pdf",
          "size": $size,
          "eTag": "\"etag-$key\"",
          "@microsoft.graph.downloadUrl": "$downloadUrl"
        }
        """.trimIndent()
    )
