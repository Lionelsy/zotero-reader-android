package io.github.lionelsy.zoteroreader.data.onedrive

import io.github.lionelsy.zoteroreader.EnglishTestStrings
import io.github.lionelsy.zoteroreader.R
import io.github.lionelsy.zoteroreader.ResourceFileAppStrings
import io.github.lionelsy.zoteroreader.data.db.AttachmentEntity
import io.github.lionelsy.zoteroreader.data.prefs.AppPreferences
import io.github.lionelsy.zoteroreader.domain.DownloadState
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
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
import java.io.File
import java.io.IOException
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger

/**
 * Several PDFs may download at once, so the transfer layer bounds how many run together and the
 * cache must not delete a file a concurrent download has just written.
 *
 * - At most [DEFAULT_MAX_CONCURRENT_DOWNLOADS] transfers run by default; the rest wait for a free
 *   slot, say so through a [DownloadWaitReason.QUEUED] notice, and can be cancelled while waiting.
 * - A cache wipe stops the queued downloads together with the running ones and waits for all.
 * - An eviction pass never deletes anything inside the key directory of an operation in flight:
 *   between its atomic move and its cache-pointer write, a fresh PDF is an "orphan" to the scan.
 */
class DownloadConcurrencyTest {

    private val strings = ResourceFileAppStrings()

    @get:Rule
    val tempFolder = TemporaryFolder()

    private lateinit var server: MockWebServer
    private lateinit var cacheDir: File
    private lateinit var metadata: FakeAttachmentCacheMetadataStore
    private lateinit var prefs: AppPreferences

    private fun body(key: String): ByteArray = "%PDF-1.7\nConcurrent transfer $key".toByteArray()

    /**
     * One gate per attachment: the metadata lookup announces that the download reached the server
     * and takes the slot, the body answer is released by the test.
     */
    private class GatedDownloads(
        private val keys: List<String>,
        private val downloadBaseUrl: String,
        private val body: (String) -> ByteArray
    ) : Dispatcher() {
        private val lookups = ConcurrentHashMap<String, AtomicInteger>()
        private val release = ConcurrentHashMap<String, CountDownLatch>()

        init {
            keys.forEach { key ->
                lookups[key] = AtomicInteger(0)
                release[key] = CountDownLatch(1)
            }
        }

        fun lookupsFor(key: String): Int = lookups.getValue(key).get()

        fun releaseAll() {
            keys.forEach { release.getValue(it).countDown() }
        }

        override fun dispatch(request: RecordedRequest): MockResponse {
            val path = request.path.orEmpty()
            val key = keys.firstOrNull { path.contains(it) }
                ?: return MockResponse().setResponseCode(404)
            if (path.startsWith("/download/")) {
                release.getValue(key).await(20, TimeUnit.SECONDS)
                return MockResponse().setResponseCode(200).setBody(Buffer().write(body(key)))
            }
            lookups.getValue(key).incrementAndGet()
            return metadataAnswer(key, downloadBaseUrl + key + "/body", body(key).size)
        }
    }

    private class Running(
        val key: String,
        val job: Job,
        val outcome: CompletableDeferred<Result<File>>
    )

    private var manager: OneDriveFileManager? = null

    @Before
    fun setUp() {
        server = MockWebServer()
        server.start()
        cacheDir = tempFolder.newFolder("pdf_cache")
        PdfCacheEvictor.resetPostCommitCoalescingForTests()
        prefs = AppPreferences.createForTesting(strings = strings).apply {
            oneDriveBasePath = "Zotero/storage"
        }
        metadata = FakeAttachmentCacheMetadataStore()
    }

    @After
    fun tearDown() {
        metadata.attachments.keys.forEach { key -> manager?.cancelDownload(key) }
        server.shutdown()
    }

    private fun register(vararg keys: String) {
        keys.forEach { key -> metadata.putAttachment(pdfAttachment(key)) }
    }

    private fun gate(vararg keys: String): GatedDownloads =
        GatedDownloads(keys.toList(), server.url("/download/").toString(), ::body).also { gated ->
            server.dispatcher = gated
        }

    /** Answers every request of [keys] at once, with no gating. */
    private fun serveImmediately(vararg keys: String) {
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                val path = request.path.orEmpty()
                val key = keys.firstOrNull { path.contains(it) }
                    ?: return MockResponse().setResponseCode(404)
                return if (path.startsWith("/download/")) {
                    MockResponse().setResponseCode(200).setBody(Buffer().write(body(key)))
                } else {
                    metadataAnswer(key, server.url("/download/$key/body").toString(), body(key).size)
                }
            }
        }
    }

    private fun newManager(
        maxConcurrentDownloads: Int? = null,
        metadataStore: AttachmentCacheMetadataStore = metadata
    ): OneDriveFileManager {
        val authService = FakeOneDriveAuthService(tokenProvider = { Result.success("test-access-token") })
        val client = OkHttpClient.Builder()
            .connectTimeout(5, TimeUnit.SECONDS)
            .readTimeout(30, TimeUnit.SECONDS)
            .build()
        val created = if (maxConcurrentDownloads == null) {
            OneDriveFileManager(
                cacheRootDir = cacheDir,
                metadataStore = metadataStore,
                prefs = prefs,
                authService = authService,
                okHttpClient = client,
                graphBaseUrl = server.url("/").toString(),
                strings = strings
            )
        } else {
            OneDriveFileManager(
                cacheRootDir = cacheDir,
                metadataStore = metadataStore,
                prefs = prefs,
                authService = authService,
                okHttpClient = client,
                graphBaseUrl = server.url("/").toString(),
                strings = strings,
                maxConcurrentDownloads = maxConcurrentDownloads
            )
        }
        manager = created
        return created
    }

    private suspend fun CoroutineScope.startDownload(
        files: OneDriveFileManager,
        key: String
    ): Running {
        val outcome = CompletableDeferred<Result<File>>()
        val job = launch(Dispatchers.IO) {
            outcome.complete(
                try {
                    files.ensureCachedAttachment(metadata.attachments.getValue(key))
                } catch (ce: CancellationException) {
                    Result.failure(ce)
                }
            )
        }
        return Running(key, job, outcome)
    }

    /** Waits until [count] downloads have reached the server; returns the keys that did. */
    private fun awaitReached(gated: GatedDownloads, keys: List<String>, count: Int): Set<String> {
        val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(10L)
        while (System.nanoTime() < deadline) {
            val reached = keys.filter { gated.lookupsFor(it) > 0 }
            if (reached.size >= count) return reached.toSet()
            Thread.sleep(20L)
        }
        throw AssertionError(
            "only ${keys.count { gated.lookupsFor(it) > 0 }} of $count downloads reached the server"
        )
    }

    private fun cachedFile(key: String): File = File(File(cacheDir, key), "Paper.pdf")

    private suspend fun awaitResult(running: Running): Result<File> =
        withTimeout(5_000L) { running.outcome.await() }

    @Test
    fun threeTransfersRunAtOnceByDefaultAndTheRestQueueUntilOneFinishes() = runBlocking {
        val keys = listOf("CONC0001", "CONC0002", "CONC0003", "CONC0004")
        register(*keys.toTypedArray())
        val gated = gate(*keys.toTypedArray())
        val files = newManager()

        val downloads = keys.map { key -> startDownload(files, key) }

        val reached = awaitReached(gated, keys, DEFAULT_MAX_CONCURRENT_DOWNLOADS)
        assertEquals("the default limit is three concurrent transfers", 3, DEFAULT_MAX_CONCURRENT_DOWNLOADS)
        val queuedKey = keys.single { it !in reached }
        delay(300L)
        assertEquals("a fourth download must wait for a free slot", 0, gated.lookupsFor(queuedKey))
        assertTrue(
            "the waiting download still reads as in progress: ${files.downloadStates.value[queuedKey]}",
            files.downloadStates.value[queuedKey] is DownloadState.Downloading
        )
        val notice = withTimeout(5_000L) {
            files.downloadWaitNotices.first { it[queuedKey] != null }
        }[queuedKey]
        assertTrue("a queued download says why nothing moves", notice != null)
        assertEquals(DownloadWaitReason.QUEUED, notice?.reason)

        gated.releaseAll()
        downloads.forEach { withTimeout(20_000L) { it.job.join() } }
        downloads.forEach { download ->
            val result = awaitResult(download)
            assertTrue(
                "download ${download.key} must succeed: ${result.exceptionOrNull()}",
                result.isSuccess
            )
            assertTrue("download ${download.key} must land on disk", cachedFile(download.key).exists())
            assertArrayEquals(body(download.key), cachedFile(download.key).readBytes())
            assertTrue(
                "download ${download.key} publishes Cached: ${files.downloadStates.value[download.key]}",
                files.downloadStates.value[download.key] is DownloadState.Cached
            )
        }
        assertEquals(
            "the queued download started once a slot freed",
            1,
            gated.lookupsFor(queuedKey)
        )
        assertTrue("no wait outlives its download", files.downloadWaitNotices.value.isEmpty())
        assertTrue(files.activeOperationKeys().isEmpty())
    }

    @Test
    fun theLimitIsInjectableAndAQueuedDownloadCanBeCancelledWithoutTouchingTheRunningOnes() = runBlocking {
        val first = "CONC0001"
        val second = "CONC0002"
        val queued = "CONC0003"
        register(first, second, queued)
        val gated = gate(first, second, queued)
        val files = newManager(maxConcurrentDownloads = 2)

        val running = listOf(startDownload(files, first), startDownload(files, second))
        assertEquals(setOf(first, second), awaitReached(gated, listOf(first, second, queued), 2))
        val waiting = startDownload(files, queued)
        withTimeout(5_000L) { files.downloadWaitNotices.first { it[queued] != null } }
        assertEquals("a queued download sends nothing", 0, gated.lookupsFor(queued))

        assertTrue(
            "cancelOperation must hit the queued download",
            files.cancelOperation(queued, waiting.job)
        )
        withTimeout(5_000L) { waiting.job.join() }
        assertTrue("the cancelled download must fail", awaitResult(waiting).isFailure)
        assertTrue(
            "cancelling a queued download must not disturb the running ones: " +
                "${files.downloadStates.value[first]} / ${files.downloadStates.value[second]}",
            files.downloadStates.value[first] is DownloadState.Downloading &&
                files.downloadStates.value[second] is DownloadState.Downloading
        )
        assertNull(
            "the cancelled download's queue notice is gone",
            files.downloadWaitNotices.value[queued]
        )

        gated.releaseAll()
        running.forEach { withTimeout(20_000L) { it.job.join() } }
        running.forEach { download ->
            val result = awaitResult(download)
            assertTrue(
                "download ${download.key} must still succeed: ${result.exceptionOrNull()}",
                result.isSuccess
            )
            assertArrayEquals(body(download.key), cachedFile(download.key).readBytes())
        }
        assertEquals("the cancelled download never reached the server", 0, gated.lookupsFor(queued))
        assertFalse("a cancelled download leaves no file", cachedFile(queued).exists())
    }

    @Test
    fun aCacheWipeStopsTheRunningAndTheQueuedDownloadsAndWaitsForThem() = runBlocking {
        val active = "CONC0001"
        val queued = "CONC0002"
        register(active, queued)
        val gated = gate(active, queued)
        val files = newManager(maxConcurrentDownloads = 1)

        val running = startDownload(files, active)
        assertEquals(setOf(active), awaitReached(gated, listOf(active, queued), 1))
        val waiting = startDownload(files, queued)
        withTimeout(5_000L) { files.downloadWaitNotices.first { it[queued] != null } }

        files.beginClear()
        try {
            assertTrue(
                "the wipe must wait for the running and the queued download",
                files.cancelAllDownloadsAndAwait()
            )
        } finally {
            files.endClear()
        }
        withTimeout(5_000L) { running.job.join() }
        withTimeout(5_000L) { waiting.job.join() }
        assertTrue(awaitResult(running).isFailure)
        assertTrue(awaitResult(waiting).isFailure)
        assertEquals("the queued download never reached the server", 0, gated.lookupsFor(queued))
        assertTrue(files.activeOperationKeys().isEmpty())
        assertTrue(files.downloadWaitNotices.value.isEmpty())
        assertFalse(cachedFile(queued).exists())
        // Let the mock server's dispatcher thread return before it is shut down.
        gated.releaseAll()
    }

    @Test
    fun anEvictionPassLeavesTheKeyDirectoryOfAnOperationInFlightAlone() = runBlocking {
        val active = "ACTIVE0001"
        val idle = "IDLE00001"
        // The window of a concurrent commit: the file is on disk, the row does not point at it yet.
        val fresh = File(File(cacheDir, active).apply { mkdirs() }, "Paper.pdf").apply {
            writeBytes(ByteArray(100) { 1 })
        }
        val old = File(File(cacheDir, idle).apply { mkdirs() }, "Paper.pdf").apply {
            writeBytes(ByteArray(100) { 2 })
        }
        metadata.putAttachment(pdfAttachment(idle).copy(localCachePath = old.path, lastOpenedAt = 5L))

        val untracked = PdfCacheEvictor.evictWithOutcome(
            cacheRootDir = cacheDir,
            metadataStore = metadata,
            limitBytes = 150L,
            protectedAttachmentKey = null,
            activeAttachmentKeys = setOf(active)
        )
        assertTrue("a file a download just wrote must not be evicted as an orphan", fresh.exists())
        assertEquals(setOf(idle), untracked.evictedKeys)
        assertFalse(old.exists())

        // A tracked copy of the same key is protected too: the operation may still replace it, and
        // it is the least recently opened one, so without the protection the LRU order takes it first.
        requireNotNull(old.parentFile).mkdirs()
        old.writeBytes(ByteArray(100) { 2 })
        metadata.putAttachment(pdfAttachment(idle).copy(localCachePath = old.path, lastOpenedAt = 5L))
        metadata.putAttachment(pdfAttachment(active).copy(localCachePath = fresh.path, lastOpenedAt = 1L))
        val tracked = PdfCacheEvictor.evictWithOutcome(
            cacheRootDir = cacheDir,
            metadataStore = metadata,
            limitBytes = 150L,
            protectedAttachmentKey = null,
            activeAttachmentKeys = setOf(active)
        )
        assertTrue("the tracked copy of an active key survives", fresh.exists())
        assertFalse("the idle copy still goes", old.exists())
        assertEquals(setOf(idle), tracked.evictedKeys)
        assertEquals(
            "the active key keeps its cache pointer",
            fresh.path,
            metadata.attachments.getValue(active).localCachePath
        )

        // Without an operation in flight the same untracked file is the first thing to go.
        requireNotNull(old.parentFile).mkdirs()
        old.writeBytes(ByteArray(100) { 2 })
        metadata.putAttachment(pdfAttachment(idle).copy(localCachePath = old.path, lastOpenedAt = 5L))
        metadata.clearAttachmentCache(active)
        val unprotected = PdfCacheEvictor.evictWithOutcome(
            cacheRootDir = cacheDir,
            metadataStore = metadata,
            limitBytes = 150L,
            protectedAttachmentKey = null
        )
        assertFalse("an orphan nobody owns is evicted first", fresh.exists())
        assertTrue(old.exists())
        assertEquals(1, unprotected.evictedCount)
    }

    @Test
    fun aConcurrentCommitSurvivesAnotherDownloadsPostCommitEviction() = runBlocking {
        val paused = "PAUSED01"
        val other = "OTHER001"
        register(paused, other)
        val reachedCommit = CountDownLatch(1)
        val releaseCommit = CountDownLatch(1)
        val heldOnce = AtomicBoolean(false)
        serveImmediately(paused, other)
        val files = newManager(maxConcurrentDownloads = 2).apply {
            // Both files together exceed the limit, so the second commit's eviction pass has to
            // delete something unless the paused download's file is protected.
            cacheLimitProvider = { (body(paused).size + body(other).size - 1).toLong() }
        }
        files.onDownloadCommitCheckpoint = { checkpoint ->
            // Hold whichever download reaches the window first; the other one must run through.
            if (checkpoint == DownloadCommitCheckpoint.FILE_REPLACED && heldOnce.compareAndSet(false, true)) {
                reachedCommit.countDown()
                releaseCommit.await(10, TimeUnit.SECONDS)
            }
        }

        val pausedDownload = startDownload(files, paused)
        try {
            assertTrue(
                "the first download must reach its commit window",
                reachedCommit.await(5, TimeUnit.SECONDS)
            )
            assertTrue(
                "the file is on disk before its row points at it",
                cachedFile(paused).exists() &&
                    metadata.attachments.getValue(paused).localCachePath == null
            )

            val otherDownload = startDownload(files, other)
            val otherResult = withTimeout(15_000L) { otherDownload.outcome.await() }
            withTimeout(5_000L) { otherDownload.job.join() }
            assertTrue(
                "the second download must succeed: ${otherResult.exceptionOrNull()}",
                otherResult.isSuccess
            )
            assertTrue(
                "the paused download's freshly written file survives the other download's eviction pass",
                cachedFile(paused).exists()
            )
        } finally {
            releaseCommit.countDown()
        }
        files.onDownloadCommitCheckpoint = null
        withTimeout(15_000L) { pausedDownload.job.join() }
        val pausedResult = awaitResult(pausedDownload)
        assertTrue(
            "the paused download must still succeed: ${pausedResult.exceptionOrNull()}",
            pausedResult.isSuccess
        )
        assertTrue(cachedFile(paused).exists())
        assertTrue(
            "the paused download publishes Cached: ${files.downloadStates.value[paused]}",
            files.downloadStates.value[paused] is DownloadState.Cached
        )
        assertEquals(
            "its row points at the kept copy",
            cachedFile(paused).path,
            metadata.attachments.getValue(paused).localCachePath
        )
    }

    @Test
    fun aCommittedFileThatVanishesBeforePublishLeavesNoDanglingPointer() = runBlocking {
        val key = "VANISH01"
        register(key)
        serveImmediately(key)
        // The row must be cleaned up by the download itself: the post-commit eviction pass, which
        // would also reconcile a missing file, is made to fail here.
        var failNextLruQuery = true
        val files = newManager(
            metadataStore = object : AttachmentCacheMetadataStore by metadata {
                override suspend fun getCachedAttachmentsOrderByLru(): List<AttachmentEntity> {
                    if (failNextLruQuery) {
                        failNextLruQuery = false
                        throw IOException("cache scan unavailable")
                    }
                    return metadata.getCachedAttachmentsOrderByLru()
                }
            }
        )
        files.onDownloadCommitCheckpoint = { checkpoint ->
            if (checkpoint == DownloadCommitCheckpoint.CACHE_POINTER_WRITTEN) {
                // An external cleaner removed the file between the commit and the publish.
                cachedFile(key).delete()
            }
        }

        val download = startDownload(files, key)
        withTimeout(15_000L) { download.job.join() }
        files.onDownloadCommitCheckpoint = null

        assertTrue("a vanished file is not opened", awaitResult(download).isFailure)
        assertNull(
            "the row must not keep pointing at a file that is gone",
            metadata.attachments.getValue(key).localCachePath
        )
        assertNull(
            "no download state may advertise the missing copy",
            files.downloadStates.value[key]
        )
    }

    @Test
    fun aFailureNobodyWaitsForIsPublishedOnItsOwnCard() {
        val key = "CONC0001"
        register(key)
        val files = newManager()

        files.publishDetachedFailure(key, LocalMirrorCopyMismatchException(strings))

        assertEquals(
            "the card shows the checksum contradiction the way a focused open would word it",
            DownloadState.Failed(
                key,
                strings[R.string.data_onedrive_file_local_folder_copy_mismatch],
                isNotFound = false
            ),
            files.downloadStates.value[key]
        )

        files.publishDetachedFailure("CONC0002", SafeAttachmentNotFoundException("Paper.pdf is not in OneDrive"))
        assertTrue(
            "a missing file stays the not-found kind the card routes to its own message",
            (files.downloadStates.value["CONC0002"] as? DownloadState.Failed)?.isNotFound == true
        )
    }

    @Test
    fun aQueuedDownloadIsExplainedWithoutARetryCountdown() {
        val queued = DownloadWaitNotice(
            attachmentKey = "QUEUED01",
            reason = DownloadWaitReason.QUEUED,
            attempt = 0,
            totalMillis = 0L,
            remainingMillis = 0L
        )
        val english = EnglishTestStrings()
        assertEquals(strings[R.string.data_onedrive_file_wait_reason_queued], queued.label(strings))
        assertEquals(english[R.string.data_onedrive_file_wait_reason_queued], queued.label(english))
        assertFalse("a queue has no countdown", queued.label(english).contains("0"))
        assertEquals(
            strings[R.string.data_onedrive_file_wait_reason_queued],
            DownloadWaitReason.QUEUED.label(strings)
        )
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
