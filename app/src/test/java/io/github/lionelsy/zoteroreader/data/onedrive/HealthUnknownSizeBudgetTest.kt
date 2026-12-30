package io.github.lionelsy.zoteroreader.data.onedrive

import io.github.lionelsy.zoteroreader.ResourceFileAppStrings
import io.github.lionelsy.zoteroreader.data.db.AttachmentEntity
import io.github.lionelsy.zoteroreader.data.prefs.AppPreferences
import io.github.lionelsy.zoteroreader.domain.CacheNoticeKind
import io.github.lionelsy.zoteroreader.domain.DownloadState
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.runBlocking
import okhttp3.mockwebserver.Dispatcher
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.RecordedRequest
import okhttp3.mockwebserver.SocketPolicy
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
import java.io.InputStream

/**
 * H1-06 streaming prefetch byte budget: the baseline probe and its boundary cases.
 *
 * Every symbol used here exists at the baseline commit. Twelve methods are expected to fail on
 * the baseline; the four methods marked [GREEN_GUARD] already pass on the baseline and are not
 * red evidence.
 */
class HealthUnknownSizeBudgetTest {

    private val strings = ResourceFileAppStrings()

    @get:Rule
    val tempFolder = TemporaryFolder()

    private lateinit var server: MockWebServer
    private lateinit var cacheDir: File
    private lateinit var prefs: AppPreferences
    private lateinit var metadata: FakeAttachmentCacheMetadataStore
    private lateinit var manager: OneDriveFileManager

    @Before
    fun setUp() {
        server = MockWebServer().apply { start() }
        cacheDir = tempFolder.newFolder("pdf_cache")
        prefs = AppPreferences.createForTesting(strings = strings).apply {
            oneDriveBasePath = "Zotero/storage"
        }
        metadata = FakeAttachmentCacheMetadataStore()
        manager = newGraphFileManager(
            cacheDir = cacheDir,
            metadata = metadata,
            prefs = prefs,
            authService = FakeOneDriveAuthService(),
            server = server,
            strings = strings
        )
    }

    @After
    fun tearDown() {
        server.shutdown()
    }

    private fun md5Of(bytes: ByteArray): String =
        OneDriveFileManager.computeFileMd5Hex(tempFolder.newFile().apply { writeBytes(bytes) })

    private fun unknownRow(md5: String? = null, version: Long = 0L): AttachmentEntity =
        AttachmentEntity(
            key = UNKNOWN_KEY,
            parentItemKey = "ITEM0001",
            filename = "Paper.pdf",
            contentType = "application/pdf",
            md5 = md5,
            version = version
        )

    private fun currentRow(key: String = UNKNOWN_KEY): AttachmentEntity =
        metadata.attachments.getValue(key)

    private fun targetFile(key: String = UNKNOWN_KEY): File =
        File(File(cacheDir, key), "Paper.pdf").canonicalFile

    private fun keyDirFiles(key: String = UNKNOWN_KEY): List<File> =
        File(cacheDir, key).listFiles().orEmpty().toList()

    private fun partFiles(key: String = UNKNOWN_KEY): List<File> =
        keyDirFiles(key).filter { it.name.endsWith(".part") }

    private fun filesUnderCache(): List<File> =
        cacheDir.walkTopDown().filter { it.isFile }.toList()

    private fun jsonEscape(value: String): String =
        value.replace("\\", "\\\\").replace("\"", "\\\"")

    private fun graphMetadata(
        size: Long,
        eTag: String,
        downloadPath: String = "/download/u"
    ): MockResponse = MockResponse().setResponseCode(200).setBody(
        """
        {
          "id": "drive-item-unknown",
          "name": "Paper.pdf",
          "size": $size,
          "eTag": "${jsonEscape(eTag)}",
          "@microsoft.graph.downloadUrl": "${server.url(downloadPath)}"
        }
        """.trimIndent()
    )

    /** Serves metadata for the lookup path and [body] for every `/download/` path. */
    private fun serveGraph(size: Long, eTag: String, body: ByteArray) {
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                val path = request.path.orEmpty()
                return if (path.startsWith("/download/")) {
                    MockResponse().setResponseCode(200).setBody(Buffer().write(body))
                } else {
                    graphMetadata(size = size, eTag = eTag)
                }
            }
        }
    }

    /** Fails a stray Graph request quickly in local-only SAF cases. */
    private fun serveNoGraph() {
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse =
                MockResponse().setResponseCode(404)
        }
    }

    private fun fakeSafAccess(
        sizeBytes: Long,
        onSelect: () -> Unit = {},
        onOpen: () -> Unit = {},
        open: () -> InputStream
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
                sizeBytes = sizeBytes,
                lastModified = SAF_LAST_MODIFIED
            )
        }

        override fun openStream(treeUriString: String, document: SafMirrorDocument): InputStream {
            onOpen()
            return open()
        }
    }

    /** Copies at most [chunkSize] bytes per read and reports the 0-based read index first. */
    private fun observingStream(
        bytes: ByteArray,
        chunkSize: Int,
        onBeforeRead: (Int) -> Unit = {}
    ): InputStream = object : InputStream() {
        private val source = ByteArrayInputStream(bytes)
        private var reads = 0

        override fun read(): Int = source.read()

        override fun read(b: ByteArray, off: Int, len: Int): Int {
            onBeforeRead(reads++)
            if (source.available() == 0) return -1
            val count = minOf(len, chunkSize, source.available())
            return source.read(b, off, count)
        }
    }

    private suspend fun localMirrorPrefetchOutcome(
        row: AttachmentEntity,
        budget: PrefetchDownloadBudget
    ): Result<File> = try {
        manager.ensureLocalMirrorForPrefetch(row, emptySet(), budget)
    } catch (ce: CancellationException) {
        Result.failure(ce)
    }

    // ---------------------------------------------------------------------------------------
    // Red methods (expected to fail on the baseline commit)
    // ---------------------------------------------------------------------------------------

    @Test
    fun healthUnknownSizeBudgetStopsAtTheFirstChunkAndRestoresTheBudget() = runBlocking {
        val row = unknownRow()
        metadata.putAttachment(row)
        val offlineBytes = "%PDF-1.7\nan existing offline copy".toByteArray()
        val offlineFile = File(File(cacheDir, OFFLINE_KEY).apply { mkdirs() }, "Paper.pdf").canonicalFile
        offlineFile.writeBytes(offlineBytes)
        val offlineRow = AttachmentEntity(
            key = OFFLINE_KEY,
            parentItemKey = "ITEM0001",
            filename = "Paper.pdf",
            contentType = "application/pdf",
            localCachePath = offlineFile.absolutePath,
            remoteETag = "\"etag-offline\"",
            cachedSizeBytes = offlineBytes.size.toLong()
        )
        metadata.putAttachment(offlineRow)
        val body = ByteArray(59) { 0x25 }
        serveGraph(size = 0L, eTag = "\"etag-u\"", body = body)
        val budget = PrefetchDownloadBudget(5L)

        val result = manager.ensureCachedForPrefetch(row, setOf("READING1"), budget)

        assertTrue("unknown-size download over budget must fail", result.isFailure)
        val failure = result.exceptionOrNull()
        assertTrue("expected PrefetchBudgetExceededException, got $failure", failure is PrefetchBudgetExceededException)
        assertFalse("budget failure must not be wrapped as SafeDownloadException", failure is SafeDownloadException)
        val saved = currentRow()
        assertNull("pointer must stay empty", saved.localCachePath)
        assertNull("etag must stay empty", saved.remoteETag)
        assertEquals("cached size must stay 0", 0L, saved.cachedSizeBytes)
        assertFalse("no target may exist", targetFile().exists())
        assertTrue("no .part may remain", partFiles().isEmpty())
        assertEquals("budget must be fully restored", 5L, budget.remainingBytes)
        assertTrue("no notice may be posted", manager.cacheNotices.value.isEmpty())
        assertFalse(
            "no MD5 mismatch notice may be posted",
            manager.cacheNotices.value.any { it.kind == CacheNoticeKind.MD5_MISMATCH_ACCEPTED }
        )
        val offlineAfter = currentRow(OFFLINE_KEY)
        assertEquals("offline pointer must be unchanged", offlineFile.absolutePath, offlineAfter.localCachePath)
        assertArrayEquals("offline bytes must be unchanged", offlineBytes, offlineFile.readBytes())
        assertEquals("eviction must not run", 0, metadata.lruQueryCount)
        assertEquals("metadata request plus one body request", 2, server.requestCount)
        assertNull("no state may linger for the key", manager.downloadStates.value[UNKNOWN_KEY])
    }

    @Test
    fun unknownSizeRefusedAtZeroBalanceBeforeAnyBodyRequest() = runBlocking {
        val row = unknownRow()
        metadata.putAttachment(row)
        val body = ByteArray(59) { 0x25 }
        serveGraph(size = 0L, eTag = "\"etag-u\"", body = body)
        val budget = PrefetchDownloadBudget(0L)

        val result = manager.ensureCachedForPrefetch(row, setOf("READING1"), budget)

        assertTrue("zero-balance unknown-size download must fail", result.isFailure)
        assertTrue(
            "expected PrefetchBudgetExceededException, got ${result.exceptionOrNull()}",
            result.exceptionOrNull() is PrefetchBudgetExceededException
        )
        assertEquals("no Graph request may be sent at zero balance", 0, server.requestCount)
        assertFalse("no key directory may be created", File(cacheDir, UNKNOWN_KEY).exists())
        assertFalse("no target may exist", targetFile().exists())
        assertTrue("no .part may remain", partFiles().isEmpty())
        assertTrue("no cache file may be created", filesUnderCache().isEmpty())
        assertNull("pointer must stay empty", currentRow().localCachePath)
        assertEquals("zero balance must stay zero", 0L, budget.remainingBytes)
        assertNull("no state may linger for the key", manager.downloadStates.value[UNKNOWN_KEY])
        assertTrue("no notice may be posted", manager.cacheNotices.value.isEmpty())
    }

    @Test
    fun declaredSizeUnderReportIsStoppedByTheStreamingBudget() = runBlocking {
        val row = unknownRow()
        metadata.putAttachment(row)
        val body = ByteArray(59) { 0x25 }
        serveGraph(size = 5L, eTag = "\"etag-low\"", body = body)
        val budget = PrefetchDownloadBudget(10L)

        val result = manager.ensureCachedForPrefetch(row, setOf("READING1"), budget)

        assertTrue("under-reported size over budget must fail", result.isFailure)
        assertTrue(
            "expected PrefetchBudgetExceededException, got ${result.exceptionOrNull()}",
            result.exceptionOrNull() is PrefetchBudgetExceededException
        )
        assertEquals("budget hard stop must not enter whole-file retry", 2, server.requestCount)
        assertEquals("budget must be fully restored", 10L, budget.remainingBytes)
        assertFalse("no target may exist", targetFile().exists())
        assertTrue("no .part may remain", partFiles().isEmpty())
        assertNull("pointer must stay empty", currentRow().localCachePath)
        assertNull("etag must stay empty", currentRow().remoteETag)
        assertNull("no state may linger for the key", manager.downloadStates.value[UNKNOWN_KEY])
        assertTrue("no notice may be posted", manager.cacheNotices.value.isEmpty())
    }

    @Test
    fun safUnknownSizeGrowthIsStoppedByTheStreamingBudget() = runBlocking {
        val row = unknownRow()
        metadata.putAttachment(row)
        prefs.localStorageMirrorPath = "content://test/tree/root"
        serveNoGraph()
        val body = ByteArray(59) { 0x25 }
        var selects = 0
        var opens = 0
        manager.safDocumentAccess = fakeSafAccess(
            sizeBytes = 0L,
            onSelect = { selects++ },
            onOpen = { opens++ },
            open = { ByteArrayInputStream(body) }
        )
        val budget = PrefetchDownloadBudget(5L)

        val result = localMirrorPrefetchOutcome(row, budget)

        assertTrue("SAF growth over budget must fail", result.isFailure)
        assertTrue(
            "expected PrefetchBudgetExceededException, got ${result.exceptionOrNull()}",
            result.exceptionOrNull() is PrefetchBudgetExceededException
        )
        assertEquals("the SAF stream must be opened once", 1, opens)
        assertEquals("the SAF document must be selected once", 1, selects)
        assertFalse("no target may exist", targetFile().exists())
        assertTrue("no .part may remain", partFiles().isEmpty())
        assertNull("pointer must stay empty", currentRow().localCachePath)
        assertNull("etag must stay empty", currentRow().remoteETag)
        assertEquals("budget must be fully restored", 5L, budget.remainingBytes)
        assertEquals("local-only SAF must not contact Graph", 0, server.requestCount)
        assertNull("no state may linger for the key", manager.downloadStates.value[UNKNOWN_KEY])
        assertTrue("no notice may be posted", manager.cacheNotices.value.isEmpty())
    }

    @Test
    fun safDeclaredSizeUnderReportIsStoppedWhileCopying() = runBlocking {
        val row = unknownRow()
        metadata.putAttachment(row)
        prefs.localStorageMirrorPath = "content://test/tree/root"
        serveNoGraph()
        val body = ByteArray(59) { 0x25 }
        var opens = 0
        manager.safDocumentAccess = fakeSafAccess(
            sizeBytes = 10L,
            onOpen = { opens++ },
            open = { ByteArrayInputStream(body) }
        )
        val budget = PrefetchDownloadBudget(10L)

        val result = localMirrorPrefetchOutcome(row, budget)

        assertTrue("under-reported SAF copy over budget must fail", result.isFailure)
        assertTrue(
            "expected PrefetchBudgetExceededException, got ${result.exceptionOrNull()}",
            result.exceptionOrNull() is PrefetchBudgetExceededException
        )
        assertEquals("the SAF stream must be opened once", 1, opens)
        assertFalse("no target may exist", targetFile().exists())
        assertTrue("no .part may remain", partFiles().isEmpty())
        assertNull("pointer must stay empty", currentRow().localCachePath)
        assertEquals("budget must be fully restored", 10L, budget.remainingBytes)
        assertEquals("local-only SAF must not contact Graph", 0, server.requestCount)
        assertNull("no state may linger for the key", manager.downloadStates.value[UNKNOWN_KEY])
        assertTrue("no notice may be posted", manager.cacheNotices.value.isEmpty())
    }

    @Test
    fun zeroBalanceRefusesAnUnknownSizeSafDocumentBeforeOpeningItsStream() = runBlocking {
        val row = unknownRow()
        metadata.putAttachment(row)
        prefs.localStorageMirrorPath = "content://test/tree/root"
        serveNoGraph()
        val body = ByteArray(59) { 0x25 }
        var selects = 0
        var opens = 0
        manager.safDocumentAccess = fakeSafAccess(
            sizeBytes = 0L,
            onSelect = { selects++ },
            onOpen = { opens++ },
            open = { ByteArrayInputStream(body) }
        )
        val budget = PrefetchDownloadBudget(0L)

        val result = localMirrorPrefetchOutcome(row, budget)

        assertTrue("zero-balance SAF prefetch must fail", result.isFailure)
        assertTrue(
            "expected PrefetchBudgetExceededException, got ${result.exceptionOrNull()}",
            result.exceptionOrNull() is PrefetchBudgetExceededException
        )
        assertEquals("the SAF document must be selected once", 1, selects)
        assertEquals("no SAF stream may be opened at zero balance", 0, opens)
        assertFalse("no target may exist", targetFile().exists())
        assertTrue("no .part may remain", partFiles().isEmpty())
        assertNull("pointer must stay empty", currentRow().localCachePath)
        assertEquals("zero balance must stay zero", 0L, budget.remainingBytes)
        assertNull("no state may linger for the key", manager.downloadStates.value[UNKNOWN_KEY])
        assertTrue("no notice may be posted", manager.cacheNotices.value.isEmpty())
    }

    @Test
    fun transientRetryReleasesTheFailedAttemptsReservationAndStopsWhenTheReplayExceedsTheBudget() = runBlocking {
        val row = unknownRow()
        metadata.putAttachment(row)
        val eightBytes = ByteArray(8) { 0x25 }
        val replayBytes = ByteArray(59) { 0x25 }
        server.enqueue(graphMetadata(size = 0L, eTag = "\"etag-u\""))
        server.enqueue(
            MockResponse()
                .setResponseCode(200)
                .setBody(Buffer().write(eightBytes))
                .setSocketPolicy(SocketPolicy.DISCONNECT_DURING_RESPONSE_BODY)
        )
        server.enqueue(MockResponse().setResponseCode(200).setBody(Buffer().write(replayBytes)))
        val budget = PrefetchDownloadBudget(7L)

        val result = manager.ensureCachedForPrefetch(row, setOf("READING1"), budget)

        assertTrue("replayed body over budget must fail", result.isFailure)
        assertTrue(
            "expected PrefetchBudgetExceededException, got ${result.exceptionOrNull()}",
            result.exceptionOrNull() is PrefetchBudgetExceededException
        )
        assertEquals("metadata plus two body attempts", 3, server.requestCount)
        assertEquals(
            "the failed attempt's bytes must be returned and no residue may remain",
            7L,
            budget.remainingBytes
        )
        assertFalse("no target may exist", targetFile().exists())
        assertTrue("no .part may remain", partFiles().isEmpty())
        assertNull("pointer must stay empty", currentRow().localCachePath)
        assertNull("etag must stay empty", currentRow().remoteETag)
        assertNull("no state may linger for the key", manager.downloadStates.value[UNKNOWN_KEY])
        assertTrue("no notice may be posted", manager.cacheNotices.value.isEmpty())
    }

    @Test
    fun cancellingAfterThePointerKeepsTheCopyAndStillConsumesTheBudget() = runBlocking {
        val row = unknownRow()
        metadata.putAttachment(row)
        val body = ByteArray(59) { 0x25 }
        serveGraph(size = 59L, eTag = "\"etag-59\"", body = body)
        manager.onDownloadCommitCheckpoint = { checkpoint ->
            if (checkpoint == DownloadCommitCheckpoint.CACHE_POINTER_WRITTEN) {
                manager.cancelDownload(row.key)
            }
        }
        val budget = PrefetchDownloadBudget(59L)

        val result = manager.ensureCachedForPrefetch(row, setOf("READING1"), budget)

        assertTrue("cancelled open must fail", result.isFailure)
        val failure = result.exceptionOrNull()
        assertTrue("expected DownloadCancelledException, got $failure", failure is DownloadCancelledException)
        val target = targetFile()
        assertTrue("the kept copy must exist: $target", target.exists())
        assertEquals("the kept copy must hold 59 bytes", 59L, target.length())
        assertArrayEquals("the kept copy must hold the downloaded bytes", body, target.readBytes())
        val saved = currentRow()
        assertEquals("pointer must reference the kept copy", target.absolutePath, saved.localCachePath)
        assertEquals("etag must be the Graph eTag", "\"etag-59\"", saved.remoteETag)
        assertEquals("cached size must be 59", 59L, saved.cachedSizeBytes)
        assertEquals("the kept copy must consume the budget", 0L, budget.remainingBytes)
        assertTrue("no .part may remain", partFiles().isEmpty())
        assertTrue("no notice may be posted", manager.cacheNotices.value.isEmpty())
        assertNull("no state may linger for the key", manager.downloadStates.value[UNKNOWN_KEY])
    }

    @Test
    fun graphMultiChunkBodyStopsBeforeExceedingTheBudget() = runBlocking {
        val row = unknownRow()
        metadata.putAttachment(row)
        val body = ByteArray(20_480) { 0x25 }
        serveGraph(size = 0L, eTag = "\"etag-big\"", body = body)
        val budget = PrefetchDownloadBudget(17_000L)

        val result = manager.ensureCachedForPrefetch(row, setOf("READING1"), budget)

        assertTrue("multi-chunk body over budget must fail", result.isFailure)
        assertTrue(
            "expected PrefetchBudgetExceededException, got ${result.exceptionOrNull()}",
            result.exceptionOrNull() is PrefetchBudgetExceededException
        )
        assertEquals("budget hard stop must not enter whole-file retry", 2, server.requestCount)
        assertEquals("all chunk bytes must be returned", 17_000L, budget.remainingBytes)
        assertFalse("no target may exist", targetFile().exists())
        assertTrue("no .part may remain", partFiles().isEmpty())
        val saved = currentRow()
        assertNull("pointer must stay empty", saved.localCachePath)
        assertNull("etag must stay empty", saved.remoteETag)
        assertEquals("cached size must stay 0", 0L, saved.cachedSizeBytes)
        assertNull("no state may linger for the key", manager.downloadStates.value[UNKNOWN_KEY])
        assertTrue("no notice may be posted", manager.cacheNotices.value.isEmpty())
    }

    @Test
    fun safMultiChunkCopyStopsAtTheChunkThatCrossesTheBudget() = runBlocking {
        val row = unknownRow()
        metadata.putAttachment(row)
        prefs.localStorageMirrorPath = "content://test/tree/root"
        serveNoGraph()
        val body = ByteArray(59) { 0x25 }
        var selects = 0
        var opens = 0
        manager.safDocumentAccess = fakeSafAccess(
            sizeBytes = 0L,
            onSelect = { selects++ },
            onOpen = { opens++ },
            open = { observingStream(body, chunkSize = 2) }
        )
        val budget = PrefetchDownloadBudget(10L)

        val result = localMirrorPrefetchOutcome(row, budget)

        assertTrue("multi-chunk SAF copy over budget must fail", result.isFailure)
        assertTrue(
            "expected PrefetchBudgetExceededException, got ${result.exceptionOrNull()}",
            result.exceptionOrNull() is PrefetchBudgetExceededException
        )
        assertEquals("the SAF stream must be opened once", 1, opens)
        assertEquals("the SAF document must be selected once", 1, selects)
        assertFalse("no target may exist", targetFile().exists())
        assertTrue("no .part may remain", partFiles().isEmpty())
        assertNull("pointer must stay empty", currentRow().localCachePath)
        assertNull("etag must stay empty", currentRow().remoteETag)
        assertEquals("all charged chunk bytes must be returned", 10L, budget.remainingBytes)
        assertEquals("local-only SAF must not contact Graph", 0, server.requestCount)
        assertNull("no state may linger for the key", manager.downloadStates.value[UNKNOWN_KEY])
        assertTrue("no notice may be posted", manager.cacheNotices.value.isEmpty())
    }

    @Test
    fun identityRejectedAfterFileReplacedRestoresTheBudget() = runBlocking {
        val body = ByteArray(59) { 0x25 }
        val row = unknownRow(md5 = md5Of(body), version = 1L)
        metadata.putAttachment(row)
        serveGraph(size = 59L, eTag = "\"etag-59\"", body = body)
        manager.onDownloadCommitCheckpoint = { checkpoint ->
            if (checkpoint == DownloadCommitCheckpoint.FILE_REPLACED) {
                metadata.putAttachment(row.copy(version = 2L))
            }
        }
        val budget = PrefetchDownloadBudget(59L)

        val result = manager.ensureCachedForPrefetch(row, emptySet(), budget)

        assertTrue("a replaced row must reject the publish", result.isFailure)
        val failure = result.exceptionOrNull()
        assertFalse("identity rejection must not be wrapped as SafeDownloadException", failure is SafeDownloadException)
        assertTrue(
            "identity rejection must use the literal rejection message prefix: $failure",
            failure?.message.orEmpty().contains("Attachment publish identity changed: ")
        )
        assertTrue(
            "identity rejection must name the reason: $failure",
            failure?.message.orEmpty().contains("VERSION_CHANGED")
        )
        assertEquals("metadata lookup plus one body request", 2, server.requestCount)
        assertFalse("no target may exist", targetFile().exists())
        assertTrue("no .part may remain", partFiles().isEmpty())
        val saved = currentRow()
        assertNull("pointer must stay empty", saved.localCachePath)
        assertNull("etag must stay empty", saved.remoteETag)
        assertEquals("cached size must stay 0", 0L, saved.cachedSizeBytes)
        assertEquals("the downloaded bytes must be returned to the budget", 59L, budget.remainingBytes)
        assertNull("no state may linger for the key", manager.downloadStates.value[UNKNOWN_KEY])
        assertTrue("no notice may be posted", manager.cacheNotices.value.isEmpty())
    }

    @Test
    fun safPointerWrittenOrdinaryCancelKeepsTheCopyAndConsumesTheBudget() = runBlocking {
        val body = ByteArray(59) { 0x25 }
        val row = pdfAttachment("UNKNOWN01").copy(md5 = md5Of(body))
        metadata.putAttachment(row)
        prefs.localStorageMirrorPath = "content://test/tree/root"
        serveNoGraph()
        manager.safDocumentAccess = fakeSafAccess(
            sizeBytes = 59L,
            open = { ByteArrayInputStream(body) }
        )
        manager.onDownloadCommitCheckpoint = { checkpoint ->
            if (checkpoint == DownloadCommitCheckpoint.CACHE_POINTER_WRITTEN) {
                manager.cancelDownload("UNKNOWN01")
            }
        }
        val budget = PrefetchDownloadBudget(59L)

        val result = localMirrorPrefetchOutcome(row, budget)

        assertTrue("cancelled SAF prefetch must fail", result.isFailure)
        assertTrue(
            "expected DownloadCancelledException, got ${result.exceptionOrNull()}",
            result.exceptionOrNull() is DownloadCancelledException
        )
        val target = targetFile()
        assertTrue("the kept copy must exist: $target", target.exists())
        assertEquals("the kept copy must hold 59 bytes", 59L, target.length())
        assertArrayEquals("the kept copy must hold the staged bytes", body, target.readBytes())
        val saved = currentRow()
        assertEquals("pointer must reference the kept copy", target.absolutePath, saved.localCachePath)
        assertEquals("etag must be the SAF stamp", "saf:1700000000000:59", saved.remoteETag)
        assertEquals("cached size must be 59", 59L, saved.cachedSizeBytes)
        assertEquals("the kept copy must consume the budget", 0L, budget.remainingBytes)
        assertTrue("no .part may remain", partFiles().isEmpty())
        assertTrue("no notice may be posted", manager.cacheNotices.value.isEmpty())
        assertNull("no state may linger for the key", manager.downloadStates.value[UNKNOWN_KEY])
    }

    // ---------------------------------------------------------------------------------------
    // GREEN_GUARD methods (baseline-green regression guards, not red evidence)
    // ---------------------------------------------------------------------------------------

    /**
     * [GREEN_GUARD] Baseline-green regression guard (not red evidence): the bytes charged for the
     * failed first attempt are returned before the replay, so an 8-byte replay fits an 8-byte
     * budget and is retained with its exact size.
     */
    @Test
    fun transientRetryReleasesBeforeTheReplaySoTheReplayFits() = runBlocking {
        val row = unknownRow()
        metadata.putAttachment(row)
        val eightBytes = ByteArray(8) { 0x25 }
        val eTag = "\"etag-8\""
        server.enqueue(graphMetadata(size = 0L, eTag = eTag))
        server.enqueue(
            MockResponse()
                .setResponseCode(200)
                .setBody(Buffer().write(eightBytes))
                .setSocketPolicy(SocketPolicy.DISCONNECT_DURING_RESPONSE_BODY)
        )
        server.enqueue(MockResponse().setResponseCode(200).setBody(Buffer().write(eightBytes)))
        val budget = PrefetchDownloadBudget(8L)

        val result = manager.ensureCachedForPrefetch(row, setOf("READING1"), budget)

        assertTrue("the replay within budget must succeed: ${result.exceptionOrNull()}", result.isSuccess)
        val target = targetFile()
        assertTrue("target must exist", target.exists())
        assertEquals("target must hold 8 bytes", 8L, target.length())
        assertArrayEquals("target must hold the replayed bytes", eightBytes, target.readBytes())
        val saved = currentRow()
        assertEquals("pointer must reference the target", target.absolutePath, saved.localCachePath)
        assertEquals("cached size must be 8", 8L, saved.cachedSizeBytes)
        assertEquals("etag must be written", eTag, saved.remoteETag)
        assertEquals("metadata plus two body attempts", 3, server.requestCount)
        assertEquals("the retained copy must consume exactly 8 bytes", 0L, budget.remainingBytes)
        assertTrue("no .part may remain", partFiles().isEmpty())
        assertTrue("the state must settle on Cached", manager.downloadStates.value[UNKNOWN_KEY] is DownloadState.Cached)
    }

    /**
     * [GREEN_GUARD] Baseline-green regression guard (not red evidence): a SAF copy cancelled
     * before its third 2-byte chunk leaves no target and returns the budget to its full value.
     */
    @Test
    fun safChunkedCopyCancelledMidwayRestoresTheBudget() = runBlocking {
        val row = pdfAttachment("UNKNOWN01")
        metadata.putAttachment(row)
        prefs.localStorageMirrorPath = "content://test/tree/root"
        serveNoGraph()
        val body = ByteArray(59) { 0x25 }
        var opens = 0
        manager.safDocumentAccess = fakeSafAccess(
            sizeBytes = 0L,
            onOpen = { opens++ },
            open = {
                observingStream(body, chunkSize = 2, onBeforeRead = { index ->
                    if (index == 2) manager.cancelDownload("UNKNOWN01")
                })
            }
        )
        val budget = PrefetchDownloadBudget(10L)

        val result = localMirrorPrefetchOutcome(row, budget)

        assertTrue("cancelled SAF copy must fail", result.isFailure)
        assertTrue(
            "expected DownloadCancelledException, got ${result.exceptionOrNull()}",
            result.exceptionOrNull() is DownloadCancelledException
        )
        assertEquals("the SAF stream must be opened once", 1, opens)
        assertFalse("no target may exist", targetFile().exists())
        assertTrue("no .part may remain", partFiles().isEmpty())
        assertNull("pointer must stay empty", currentRow().localCachePath)
        assertNull("etag must stay empty", currentRow().remoteETag)
        assertEquals("all charged chunk bytes must be returned on cancel", 10L, budget.remainingBytes)
        assertNull("no state may linger for the key", manager.downloadStates.value[UNKNOWN_KEY])
        assertTrue("no notice may be posted", manager.cacheNotices.value.isEmpty())
        assertEquals("local-only SAF must not contact Graph", 0, server.requestCount)
    }

    /**
     * [GREEN_GUARD] Baseline-green regression guard (not red evidence): a copied document whose
     * checksum contradicts Zotero's record fails with the typed local mismatch and leaves the
     * budget untouched.
     */
    @Test
    fun safChecksumMismatchAfterBudgetedCopyReleasesTheReservation() = runBlocking {
        val body = ByteArray(59) { 0x25 }
        val row = unknownRow(md5 = md5Of("other content".toByteArray()))
        metadata.putAttachment(row)
        prefs.localStorageMirrorPath = "content://test/tree/root"
        serveNoGraph()
        var opens = 0
        manager.safDocumentAccess = fakeSafAccess(
            sizeBytes = 59L,
            onOpen = { opens++ },
            open = { ByteArrayInputStream(body) }
        )
        val budget = PrefetchDownloadBudget(59L)

        val result = localMirrorPrefetchOutcome(row, budget)

        assertTrue("a checksum mismatch must fail", result.isFailure)
        val failure = result.exceptionOrNull()
        assertTrue("expected LocalMirrorCopyMismatchException, got $failure", failure is LocalMirrorCopyMismatchException)
        assertFalse("checksum mismatch must not become a budget failure", failure is PrefetchBudgetExceededException)
        assertFalse("checksum mismatch must not become a Graph failure", failure is SafeDownloadException)
        assertEquals("the SAF stream must be opened once", 1, opens)
        assertFalse("no target may exist", targetFile().exists())
        assertTrue("no .part may remain", partFiles().isEmpty())
        assertNull("pointer must stay empty", currentRow().localCachePath)
        assertNull("etag must stay empty", currentRow().remoteETag)
        assertEquals("the staged bytes must not stay charged", 59L, budget.remainingBytes)
        assertNull("no state may linger for the key", manager.downloadStates.value[UNKNOWN_KEY])
        assertTrue("no notice may be posted", manager.cacheNotices.value.isEmpty())
        assertEquals("local-only SAF must not contact Graph", 0, server.requestCount)
    }

    /**
     * [GREEN_GUARD] Baseline-green regression guard (not red evidence): a cache wipe at the
     * pointer checkpoint discards the target and pointer and leaves the full budget available.
     */
    @Test
    fun safWipeAtThePointerReleasesTheBudget() = runBlocking {
        val body = ByteArray(59) { 0x25 }
        val row = unknownRow(md5 = md5Of(body))
        metadata.putAttachment(row)
        prefs.localStorageMirrorPath = "content://test/tree/root"
        serveNoGraph()
        manager.safDocumentAccess = fakeSafAccess(
            sizeBytes = 59L,
            open = { ByteArrayInputStream(body) }
        )
        manager.onDownloadCommitCheckpoint = { checkpoint ->
            if (checkpoint == DownloadCommitCheckpoint.CACHE_POINTER_WRITTEN) {
                manager.beginClear()
            }
        }
        val budget = PrefetchDownloadBudget(59L)

        val result: Result<File> = try {
            manager.ensureLocalMirrorForPrefetch(row, emptySet(), budget)
        } catch (ce: CancellationException) {
            Result.failure(ce)
        } finally {
            manager.endClear()
        }

        assertTrue("wiped SAF prefetch must fail", result.isFailure)
        assertTrue(
            "expected DownloadCancelledException, got ${result.exceptionOrNull()}",
            result.exceptionOrNull() is DownloadCancelledException
        )
        assertFalse("no target may survive a wipe", targetFile().exists())
        assertTrue("no .part may remain", partFiles().isEmpty())
        val saved = currentRow()
        assertNull("pointer must be cleared", saved.localCachePath)
        assertNull("etag must be cleared", saved.remoteETag)
        assertEquals("cached size must be cleared", 0L, saved.cachedSizeBytes)
        assertEquals("the wiped copy must not consume the budget", 59L, budget.remainingBytes)
        assertNull("no state may linger for the key", manager.downloadStates.value[UNKNOWN_KEY])
        assertTrue("no notice may be posted", manager.cacheNotices.value.isEmpty())
        assertEquals("local-only SAF must not contact Graph", 0, server.requestCount)
    }

    private companion object {
        const val UNKNOWN_KEY = "UNKNOWN01"
        const val OFFLINE_KEY = "OFFLINE01"
        const val SAF_LAST_MODIFIED = 1_700_000_000_000L
    }
}
