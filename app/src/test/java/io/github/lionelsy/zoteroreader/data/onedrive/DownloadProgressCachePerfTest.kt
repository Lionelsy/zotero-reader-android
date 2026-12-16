package io.github.lionelsy.zoteroreader.data.onedrive

import io.github.lionelsy.zoteroreader.R
import io.github.lionelsy.zoteroreader.ResourceFileAppStrings
import io.github.lionelsy.zoteroreader.data.db.AttachmentEntity
import io.github.lionelsy.zoteroreader.data.prefs.AppPreferences
import io.github.lionelsy.zoteroreader.domain.DownloadState
import io.github.lionelsy.zoteroreader.ui.downloadWaitNoticesOf
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.asCoroutineDispatcher
import kotlinx.coroutines.async
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import okhttp3.OkHttpClient
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.SocketPolicy
import org.junit.After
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
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

/**
 * Low-risk performance fixes around the reader's download/cache path:
 *
 * 1. `Downloading` state copies are coalesced in a time window (first/last/milestone immediate),
 *    and a Retry-After wait exposes its reason + remaining time instead of a bare `(0, -1)`.
 * 2. Cache hits share one name/path/key-directory entry, never re-read a whole file for MD5 when
 *    the same unchanged file was already verified (and never hash on the caller's thread), and
 *    post-commit LRU passes are coalesced instead of rescanning `pdf_cache/` per download.
 * 3. A cancelled/replaced switch job cancels the blocking OkHttp call, so the connection is
 *    released instead of being held until the server finishes sending.
 *
 * These are pure JVM tests (MockWebServer + temp folders). Real-device warm-switch latency is a
 * residual measurement, not asserted here.
 */
class DownloadProgressCachePerfTest {

    private val strings = ResourceFileAppStrings()

    @get:Rule
    val tempFolder = TemporaryFolder()

    private lateinit var server: MockWebServer
    private lateinit var cacheDir: File
    private lateinit var prefs: AppPreferences
    private lateinit var metadataStore: FakeAttachmentCacheMetadataStore

    @Before
    fun setUp() {
        server = MockWebServer()
        server.start()
        cacheDir = tempFolder.newFolder("pdf_cache")
        prefs = AppPreferences.createForTesting(strings = strings).apply { oneDriveBasePath = "Zotero/storage" }
        metadataStore = FakeAttachmentCacheMetadataStore()
    }

    @After
    fun tearDown() {
        server.shutdown()
    }

    private fun manager(io: CoroutineDispatcher = Dispatchers.IO): OneDriveFileManager =
        OneDriveFileManager(
            cacheRootDir = cacheDir,
            metadataStore = metadataStore,
            prefs = prefs,
            authService = FakeOneDriveAuthService(),
            okHttpClient = OkHttpClient.Builder()
                .connectTimeout(5, TimeUnit.SECONDS)
                .readTimeout(10, TimeUnit.SECONDS)
                .build(),
            graphBaseUrl = server.url("/").toString(),
            strings = strings
        ).apply { ioDispatcher = io }

    // ---------------------------------------------------------------------------------------
    // 1. Progress state coalescing
    // ---------------------------------------------------------------------------------------

    @Test
    fun progressGatePublishesFirstMilestonesAndCompletionImmediately_andMergesInsideWindow() {
        var now = 0L
        val gate = DownloadProgressGate(minIntervalMillis = 100L, clock = { now })

        assertTrue("first event of a transfer is immediate", gate.shouldPublish(0L, 1_000L))
        now = 10
        assertFalse("event inside the window is merged", gate.shouldPublish(10L, 1_000L))
        now = 50
        assertFalse(gate.shouldPublish(50L, 1_000L))
        now = 100
        assertTrue("event after the window is published", gate.shouldPublish(100L, 1_000L))
        now = 110
        assertTrue("the final 100% event is never dropped", gate.shouldPublish(1_000L, 1_000L))
    }

    @Test
    fun progressGatePublishesUnknownToKnownTotalAndRestartImmediately() {
        val now = 0L
        val gate = DownloadProgressGate(minIntervalMillis = 100L, clock = { now })

        assertTrue(gate.shouldPublish(0L, -1L))
        assertTrue("unknown -> known total is a milestone", gate.shouldPublish(0L, 5_000L))
        assertFalse(gate.shouldPublish(1_000L, 5_000L))
        assertTrue("a restart (bytes go backwards) is a milestone", gate.shouldPublish(0L, 5_000L))

        gate.reset()
        assertTrue("reset makes the next event immediate", gate.shouldPublish(0L, 5_000L))
    }

    @Test
    fun progressGateSuppressesUnknownTotalNoiseButPublishesEveryKnownTotalMilestone() {
        var now = 0L
        val gate = DownloadProgressGate(minIntervalMillis = 100L, clock = { now })

        assertTrue("the first state of a transfer is always published", gate.shouldPublish(0L, -1L))
        now = 10
        assertFalse(gate.shouldPublish(10L, -1L))
        now = 20
        assertFalse(gate.shouldPublish(20L, -1L))
        now = 30
        assertTrue("unknown -> known total is a milestone", gate.shouldPublish(30L, 2_000L))
        now = 40
        assertFalse(gate.shouldPublish(40L, 2_000L))
        now = 50
        assertTrue("the 100% event is never merged away", gate.shouldPublish(2_000L, 2_000L))
        now = 60
        assertTrue("a retry restart is published immediately", gate.shouldPublish(0L, 2_000L))
        now = 70
        assertFalse(gate.shouldPublish(10L, 2_000L))
        now = 160
        assertTrue("a normal event after the window is published again", gate.shouldPublish(20L, 2_000L))
    }

    @Test
    fun retryWaitLabelShowsReasonAndRemainingSeconds() {
        assertEquals(
            strings.plural(
                R.plurals.data_onedrive_file_wait_label,
                1,
                strings[R.string.data_onedrive_file_wait_reason_throttled],
                1
            ),
            formatDownloadWaitLabel(DownloadWaitReason.THROTTLED, 1L, strings)
        )
        assertEquals(
            strings.plural(
                R.plurals.data_onedrive_file_wait_label,
                5,
                strings[R.string.data_onedrive_file_wait_reason_transient],
                5
            ),
            formatDownloadWaitLabel(DownloadWaitReason.TRANSIENT, 4_001L, strings)
        )
        assertEquals("a zero remainder still reads as 1 second", 1L, waitRemainingSeconds(0L))
        assertEquals(2L, waitRemainingSeconds(1_001L))
    }

    @Test
    fun retryAfterWaitPublishesReasonAndRemainingInsteadOfBareZeroProgress() = runBlocking {
        val key = "WAIT0001"
        val pdfBytes = "%PDF-1.7\nserved after a throttled lookup".toByteArray()
        val attachment = AttachmentEntity(
            key = key,
            parentItemKey = "ITEM_WAIT",
            filename = "Paper.pdf",
            contentType = "application/pdf"
        )
        metadataStore.putAttachment(attachment)

        server.enqueue(
            MockResponse()
                .setResponseCode(429)
                .addHeader("Retry-After", "1")
                .setBody("""{"error":{"code":"tooManyRequests"}}""")
        )
        server.enqueue(
            MockResponse().setResponseCode(200).setBody(
                """
                {
                  "id": "wait-item",
                  "name": "Paper.pdf",
                  "size": ${pdfBytes.size},
                  "eTag": "\"etag-wait\"",
                  "@microsoft.graph.downloadUrl": "${server.url("/download/wait")}"
                }
                """.trimIndent()
            )
        )
        server.enqueue(MockResponse().setResponseCode(200).setBody(okio.Buffer().write(pdfBytes)))

        val manager = manager()
        val result = async(Dispatchers.IO) { manager.ensureCachedAttachment(attachment) }
        val notice = withTimeout(3_000L) {
            manager.downloadWaitNotices.first { it[key] != null }[key]!!
        }

        assertEquals(DownloadWaitReason.THROTTLED, notice.reason)
        assertEquals(1_000L, notice.totalMillis)
        assertTrue(
            "remaining wait must be exposed, was ${notice.remainingMillis}",
            notice.remainingMillis in 1L..1_000L
        )
        assertEquals(
            "label names the reason and the rounded remaining seconds",
            strings.plural(
                R.plurals.data_onedrive_file_wait_label,
                1,
                strings[R.string.data_onedrive_file_wait_reason_throttled],
                1
            ),
            notice.label(strings)
        )

        val completed = result.await()
        assertTrue("retried lookup + download succeed: ${completed.exceptionOrNull()}", completed.isSuccess)
        assertNull(
            "the wait notice must be cleared as soon as the wait ends",
            manager.downloadWaitNotices.value[key]
        )
    }

    // ---------------------------------------------------------------------------------------
    // 2a. One cache-hit validation entry + MD5 memo
    // ---------------------------------------------------------------------------------------

    @Test
    fun inspectCachedCandidate_isTheSingleNamePathKeyEntry() {
        val key = "POLICY01"
        val attachment = AttachmentEntity(
            key = key,
            parentItemKey = "ITEM_POLICY",
            filename = "Paper.pdf",
            contentType = "application/pdf"
        )

        fun write(relativePath: String): File = File(cacheDir, relativePath).apply {
            parentFile?.mkdirs()
            writeBytes("%PDF-1.7 strict".toByteArray())
        }

        val valid = write("$key/Paper.pdf")
        val part = write("$key/Paper.pdf.1234.part")
        val hidden = write("$key/.Paper.pdf")
        val crossKey = write("OTHERKEY1/Paper.pdf")
        val wrongName = write("$key/UnrelatedArticle.pdf")

        val usable = inspectCachedCandidate(attachment, cacheDir, valid.absolutePath)
        assertTrue("valid cache copy: $usable", usable is CachedCandidateCheck.Usable)
        assertEquals(valid.canonicalPath, (usable as CachedCandidateCheck.Usable).file.path)

        fun rejection(path: String): CachedCandidateRejection =
            (inspectCachedCandidate(attachment, cacheDir, path) as CachedCandidateCheck.Rejected).reason

        assertEquals(
            CachedCandidateRejection.HIDDEN_OR_PART,
            rejection(part.absolutePath)
        )
        assertEquals(CachedCandidateRejection.HIDDEN_OR_PART, rejection(hidden.absolutePath))
        assertEquals(
            "another key's file is never this attachment's cache",
            CachedCandidateRejection.OUTSIDE_KEY_DIR,
            rejection(crossKey.absolutePath)
        )
        assertEquals(
            CachedCandidateRejection.NOT_NAME_EVIDENCE,
            rejection(wrongName.absolutePath)
        )
        val outside = tempFolder.newFile("outside.pdf").apply {
            writeBytes("%PDF-1.7 outside".toByteArray())
        }
        assertEquals(
            CachedCandidateRejection.OUTSIDE_CACHE_ROOT,
            (inspectCachedCandidate(attachment, cacheDir, outside.absolutePath)
                as CachedCandidateCheck.Rejected).reason
        )
        assertEquals(
            CachedCandidateRejection.NOT_READABLE,
            (inspectCachedCandidate(attachment, cacheDir, File(cacheDir, "$key/Missing.pdf").absolutePath)
                as CachedCandidateCheck.Rejected).reason
        )

        // The offline badge probe and the cache-hit path agree by construction.
        assertTrue(isOfflineTruth(attachment.copy(localCachePath = valid.absolutePath), cacheDir))
        assertFalse(
            isOfflineTruth(
                attachment.copy(localCachePath = File(cacheDir, "$key/UnrelatedArticle.pdf").absolutePath),
                cacheDir
            )
        )
    }

    @Test
    fun repeatedCacheHitsDoNotRereadTheWholeFileForMd5() = runBlocking {
        val key = "MEMO0001"
        val bytes = "%PDF-1.7\nmemoized digest".toByteArray()
        val file = File(File(cacheDir, key).apply { mkdirs() }, "Paper.pdf").apply { writeBytes(bytes) }
        val md5 = OneDriveFileManager.computeFileMd5Hex(file)
        val attachment = AttachmentEntity(
            key = key,
            parentItemKey = "ITEM_MEMO",
            filename = "Paper.pdf",
            contentType = "application/pdf",
            md5 = md5,
            localCachePath = file.absolutePath,
            cachedSizeBytes = bytes.size.toLong()
        )
        metadataStore.putAttachment(attachment)
        val manager = manager()

        assertNotNull("first hit validates MD5", manager.resolveExistingCachedFile(key, attachment))
        assertEquals("first hit reads the file once", 1, manager.md5Memo.hashCount)

        // Same path, same fingerprint: the reader-switch fast path must reuse the verification.
        repeat(3) { assertNotNull(manager.resolveReusableCachedFile(attachment)) }
        assertNotNull(manager.resolveExistingCachedFile(key, attachment))
        assertEquals(
            "repeat hits on the same unchanged file must not re-read it",
            1,
            manager.md5Memo.hashCount
        )
        assertEquals("a cache hit must never touch the network", 0, server.requestCount)
    }

    @Test
    fun cacheHitWithoutARemoteMd5NeverReadsTheFile() = runBlocking {
        val key = "NOMD5001"
        val bytes = "%PDF-1.7\nno remote digest".toByteArray()
        val file = File(File(cacheDir, key).apply { mkdirs() }, "Paper.pdf").apply { writeBytes(bytes) }
        val attachment = AttachmentEntity(
            key = key,
            parentItemKey = "ITEM_NOMD5",
            filename = "Paper.pdf",
            contentType = "application/pdf",
            localCachePath = file.absolutePath,
            cachedSizeBytes = bytes.size.toLong()
        )
        metadataStore.putAttachment(attachment)
        val manager = manager()
        val digestReads = mutableListOf<String>()
        manager.onDigestReadStarted = { digestReads += it.name }

        assertNotNull("the cache copy is still reusable", manager.resolveExistingCachedFile(key, attachment))
        assertTrue("with no expected MD5 there is nothing to verify", digestReads.isEmpty())
        assertEquals("a no-MD5 hit must not hash anything", 0, manager.md5Memo.hashCount)
    }

    @Test
    fun md5MemoAcceptsOnlyTheSizeAndMtimeItVerified() {
        val memo = Md5VerificationMemo()
        val file = File(tempFolder.newFolder("memo-fingerprint"), "Paper.pdf").apply {
            writeBytes("%PDF-1.7 fingerprint".toByteArray())
        }
        val path = file.canonicalPath
        val size = file.length()
        val mtime = file.lastModified()

        assertNull("nothing is trusted before a real read", memo.cachedMd5(path, size, mtime))
        memo.recordVerification(path, size, mtime, "abc123")
        assertEquals(1, memo.hashCount)
        assertEquals("abc123", memo.cachedMd5(path, size, mtime))
        assertEquals("a memo hit is not another read", 1, memo.hashCount)

        assertNull("a different size is a different file", memo.cachedMd5(path, size + 1, mtime))
        memo.recordVerification(path, size, mtime, "abc123")
        assertNull("a different mtime is a different file", memo.cachedMd5(path, size, mtime + 1))
        assertEquals("fingerprint checks never hash by themselves", 2, memo.hashCount)
    }

    @Test
    fun md5MemoIsBoundedAndInvalidatesUnderADirectory() {
        val memo = Md5VerificationMemo(maxEntries = 2)
        val root = tempFolder.newFolder("memo-lru")
        fun create(relativePath: String): File = File(root, relativePath).apply {
            parentFile?.mkdirs()
            writeBytes("%PDF-1.7 $relativePath".toByteArray())
        }
        val first = create("a/Paper.pdf")
        val second = create("a/Supplement.pdf")
        val third = create("b/Paper.pdf")
        listOf(first, second, third).forEach { file ->
            memo.recordVerification(
                canonicalPath = file.canonicalPath,
                sizeBytes = file.length(),
                lastModified = file.lastModified(),
                md5 = file.name
            )
        }
        assertEquals(3, memo.hashCount)
        assertNull(
            "maxEntries=2 evicts the oldest verification",
            memo.cachedMd5(first.canonicalPath, first.length(), first.lastModified())
        )
        assertEquals(
            second.name,
            memo.cachedMd5(second.canonicalPath, second.length(), second.lastModified())
        )

        memo.invalidateUnder(File(root, "a"))
        assertNull(
            "invalidating a directory drops every digest below it",
            memo.cachedMd5(second.canonicalPath, second.length(), second.lastModified())
        )
        assertEquals(
            "an unrelated directory survives",
            third.name,
            memo.cachedMd5(third.canonicalPath, third.length(), third.lastModified())
        )

        memo.invalidate(third.canonicalPath)
        assertNull(memo.cachedMd5(third.canonicalPath, third.length(), third.lastModified()))
        assertEquals(0, memo.entryCount())
    }

    @Test
    fun changedFileFingerprintForcesReverificationAndMd5MismatchKeepsTheStaleCopy() = runBlocking {
        val key = "MEMO0002"
        val bytes = "%PDF-1.7\noriginal".toByteArray()
        val file = File(File(cacheDir, key).apply { mkdirs() }, "Paper.pdf").apply { writeBytes(bytes) }
        val md5 = OneDriveFileManager.computeFileMd5Hex(file)
        val attachment = AttachmentEntity(
            key = key,
            parentItemKey = "ITEM_MEMO2",
            filename = "Paper.pdf",
            contentType = "application/pdf",
            md5 = md5,
            localCachePath = file.absolutePath,
            cachedSizeBytes = bytes.size.toLong()
        )
        metadataStore.putAttachment(attachment)
        val manager = manager()

        assertNotNull(manager.resolveExistingCachedFile(key, attachment))
        assertEquals(1, manager.md5Memo.hashCount)

        file.writeBytes("%PDF-1.7\nreplaced content".toByteArray())
        assertTrue(file.setLastModified(file.lastModified() + 2_000L))

        assertNull("a changed copy no longer matches the expected MD5", manager.resolveExistingCachedFile(key, attachment))
        assertEquals("a changed fingerprint forces one re-read", 2, manager.md5Memo.hashCount)
        assertTrue("the mismatching copy is kept until a replacement exists", file.exists())
        val resolution = manager.resolveCachedResolution(key, attachment)
        assertTrue("it is offered as the stale copy to fall back to", resolution is CachedResolution.Stale)
        assertEquals(file.canonicalPath, (resolution as CachedResolution.Stale).file.canonicalPath)
    }

    @Test
    fun md5ReadRunsOnTheIoDispatcherNotTheCallingThread() = runBlocking {
        val key = "MEMO0003"
        val bytes = "%PDF-1.7\noff main".toByteArray()
        val file = File(File(cacheDir, key).apply { mkdirs() }, "Paper.pdf").apply { writeBytes(bytes) }
        val md5 = OneDriveFileManager.computeFileMd5Hex(file)
        val attachment = AttachmentEntity(
            key = key,
            parentItemKey = "ITEM_MEMO3",
            filename = "Paper.pdf",
            contentType = "application/pdf",
            md5 = md5,
            localCachePath = file.absolutePath,
            cachedSizeBytes = bytes.size.toLong()
        )
        metadataStore.putAttachment(attachment)

        val executor = Executors.newSingleThreadExecutor { runnable ->
            Thread(runnable, "pdf-digest-io").apply { isDaemon = true }
        }
        val dispatcher = executor.asCoroutineDispatcher()
        val manager = manager(io = dispatcher)
        val digestThreads = mutableListOf<String>()
        // Coroutine debug mode suffixes the running thread name with " @coroutine#<id>".
        manager.onDigestReadStarted = {
            digestThreads += Thread.currentThread().name.substringBefore(" @coroutine")
        }
        try {
            assertNotNull(manager.resolveExistingCachedFile(key, attachment))
        } finally {
            dispatcher.close()
        }
        assertEquals(listOf("pdf-digest-io"), digestThreads)
        assertEquals(
            "the caller (test) thread must not be the one that hashes",
            "pdf-digest-io",
            digestThreads.single()
        )
        assertTrue(Thread.currentThread().name.substringBefore(" @coroutine") != "pdf-digest-io")
    }

    // ---------------------------------------------------------------------------------------
    // 2b. Coalesced post-commit LRU scans
    // ---------------------------------------------------------------------------------------

    @Test
    fun postCommitGateCoalescesUntilIntervalCommitsOrBytes() {
        var now = 0L
        val gate = PostCommitEvictionGate(
            minIntervalMillis = 2_000L,
            maxDeferredCommits = 8,
            clock = { now }
        )
        assertTrue("first commit scans", gate.onCommit(1L, 1_000_000L))
        gate.recordScan()
        now = 100
        assertFalse("commit inside the window is merged", gate.onCommit(1L, 1_000_000L))
        repeat(6) { assertFalse(gate.onCommit(1L, 1_000_000L)) }
        assertTrue("the 8th deferred commit forces a pass", gate.onCommit(1L, 1_000_000L))
        gate.recordScan()

        now = 200
        val limit = 64L * 1024 * 1024
        assertTrue(
            "deferred bytes over a quarter of the limit force a pass",
            gate.onCommit(limit / 4, limit)
        )
        gate.recordScan()
        now = 2_200
        assertTrue("the time window forces a pass", gate.onCommit(1L, limit))
        gate.recordScan()
        assertFalse("no commit since the scan -> nothing to do", gate.onCommit(0L, limit))
    }

    @Test
    fun consecutiveCommitsShareOneFullDirectoryLruScan() = runBlocking {
        val root = tempFolder.newFolder("evict_coalesce")
        val store = FakeAttachmentCacheMetadataStore()
        PdfCacheEvictor.resetPostCommitCoalescingForTests()

        assertNotNull(
            "the first commit always scans",
            PdfCacheEvictor.evictAfterCommit(root, store, 1_000_000L, committedBytes = 10L)
        )
        assertEquals(1, store.lruQueryCount)

        repeat(3) {
            assertNull(
                "commits inside the window are merged",
                PdfCacheEvictor.evictAfterCommit(root, store, 1_000_000L, committedBytes = 10L)
            )
        }
        assertEquals("no extra full-directory scan", 1, store.lruQueryCount)

        var forced: PdfCacheEvictor.EvictionOutcome? = null
        for (i in 0 until POST_COMMIT_EVICT_MAX_DEFERRED_COMMITS) {
            forced = PdfCacheEvictor.evictAfterCommit(root, store, 1_000_000L, committedBytes = 10L)
            if (forced != null) break
        }
        assertNotNull("the deferred-commit cap forces a scan", forced)
        assertEquals(2, store.lruQueryCount)
    }

    // ---------------------------------------------------------------------------------------
    // 3. Cancelled switch job releases the blocking call
    // ---------------------------------------------------------------------------------------

    @Test
    fun cancelledSwitchJobCancelsTheBlockingCallInsteadOfHoldingTheConnection() = runBlocking {
        val key = "SWCANCEL1"
        val attachment = AttachmentEntity(
            key = key,
            parentItemKey = "ITEM_SW",
            filename = "Paper.pdf",
            contentType = "application/pdf"
        )
        metadataStore.putAttachment(attachment)

        server.enqueue(
            MockResponse().setResponseCode(200).setBody(
                """
                {
                  "id": "switch-item",
                  "name": "Paper.pdf",
                  "size": 1024,
                  "eTag": "\"etag-sw\"",
                  "@microsoft.graph.downloadUrl": "${server.url("/download/stall")}"
                }
                """.trimIndent()
            )
        )
        // The download request connects but the server never answers: only cancelling the Call can
        // release the client (a read timeout would take 10s here).
        server.enqueue(MockResponse().setSocketPolicy(SocketPolicy.NO_RESPONSE))

        val manager = manager()
        var result: Result<File>? = null
        val job = launch(Dispatchers.IO) { result = manager.ensureCachedAttachment(attachment) }

        try {
            withTimeout(3_000L) {
                while (server.requestCount < 2) delay(20)
            }
            // Give `Call.execute()` time to genuinely block on the response.
            delay(200L)

            val startedAtMs = System.nanoTime() / 1_000_000L
            withTimeout(2_500L) { job.cancelAndJoin() }
            val elapsedMs = (System.nanoTime() / 1_000_000L) - startedAtMs
            assertTrue(
                "cancelling the switch job must abort the blocked Call, took ${elapsedMs}ms",
                elapsedMs < 2_000L
            )
        } finally {
            manager.cancelDownload(key)
            job.cancel()
        }

        assertTrue("the abandoned switch must not report success", result == null || result!!.isFailure)
        assertTrue(
            "no operation may stay registered after the switch was replaced",
            manager.activeOperationKeys().isEmpty()
        )
        assertNull("a cancelled switch publishes no Cached state", manager.downloadStates.value[key])
        val leftovers = cacheDir.walkTopDown().filter { it.isFile }.toList()
        assertTrue("no .part/final file may remain after cancel: $leftovers", leftovers.isEmpty())
    }

    @Test
    fun cancelledSwitchJobAlsoStopsTheRetryWaitPromptly() = runBlocking {
        val key = "SWCANCEL2"
        val attachment = AttachmentEntity(
            key = key,
            parentItemKey = "ITEM_SW2",
            filename = "Paper.pdf",
            contentType = "application/pdf"
        )
        metadataStore.putAttachment(attachment)
        server.enqueue(MockResponse().setResponseCode(429).addHeader("Retry-After", "30"))

        val manager = manager()
        var result: Result<File>? = null
        val job = launch(Dispatchers.IO) { result = manager.ensureCachedAttachment(attachment) }
        try {
            withTimeout(3_000L) { manager.downloadWaitNotices.first { it[key] != null } }
            val startedAtMs = System.nanoTime() / 1_000_000L
            withTimeout(2_500L) { job.cancelAndJoin() }
            val elapsedMs = (System.nanoTime() / 1_000_000L) - startedAtMs
            assertTrue(
                "a replaced switch must not sit out a 30s Retry-After (took ${elapsedMs}ms)",
                elapsedMs < 2_000L
            )
        } finally {
            manager.cancelDownload(key)
            job.cancel()
        }
        assertNull("the wait notice is cleared", manager.downloadWaitNotices.value[key])
        assertTrue(result == null || result!!.isFailure)
    }

    @Test
    fun cancelDownloadAloneAbortsABlockedCallAndCleansThePartFile() = runBlocking {
        val key = "SWCANCEL3"
        val attachment = AttachmentEntity(
            key = key,
            parentItemKey = "ITEM_SW3",
            filename = "Paper.pdf",
            contentType = "application/pdf"
        )
        metadataStore.putAttachment(attachment)

        server.enqueue(
            MockResponse().setResponseCode(200).setBody(
                """
                {
                  "id": "switch-item-3",
                  "name": "Paper.pdf",
                  "size": 1024,
                  "eTag": "\"etag-sw3\"",
                  "@microsoft.graph.downloadUrl": "${server.url("/download/stall3")}"
                }
                """.trimIndent()
            )
        )
        server.enqueue(MockResponse().setSocketPolicy(SocketPolicy.NO_RESPONSE))

        val manager = manager()
        var result: Result<File>? = null
        val job = launch(Dispatchers.IO) { result = manager.ensureCachedAttachment(attachment) }
        try {
            withTimeout(3_000L) {
                while (server.requestCount < 2) delay(20)
            }
            delay(200L)

            val startedAtMs = System.nanoTime() / 1_000_000L
            // The ViewModel's switch path cancels the reader job *and* calls cancelDownload; this
            // test proves the service-side cancel is enough to release a blocked OkHttp Call.
            manager.cancelDownload(key)
            withTimeout(2_500L) { job.join() }
            val elapsedMs = (System.nanoTime() / 1_000_000L) - startedAtMs
            assertTrue(
                "cancelDownload must abort the blocked Call, took ${elapsedMs}ms",
                elapsedMs < 2_000L
            )
        } finally {
            manager.cancelDownload(key)
            job.cancel()
        }

        assertTrue("the cancelled transfer must not report success", result == null || result!!.isFailure)
        assertTrue("no operation may survive cancelDownload", manager.activeOperationKeys().isEmpty())
        assertNull(
            "cancelDownload resets the published state to Idle (Idle is an absent map entry)",
            manager.downloadStates.value[key]
        )
        val leftovers = cacheDir.walkTopDown().filter { it.isFile }.toList()
        assertTrue("cancelDownload must remove the .part staging file: $leftovers", leftovers.isEmpty())
    }

    @Test
    fun downloadStateMapStillPublishesFirstProgressAndCachedTerminalState() = runBlocking {
        val key = "PROG0001"
        val pdfBytes = ByteArray(1 shl 20) { 'P'.code.toByte() }
        val attachment = AttachmentEntity(
            key = key,
            parentItemKey = "ITEM_PROG",
            filename = "Paper.pdf",
            contentType = "application/pdf"
        )
        metadataStore.putAttachment(attachment)

        server.enqueue(
            MockResponse().setResponseCode(200).setBody(
                """
                {
                  "id": "prog-item",
                  "name": "Paper.pdf",
                  "size": ${pdfBytes.size},
                  "eTag": "\"etag-prog\"",
                  "@microsoft.graph.downloadUrl": "${server.url("/download/prog")}"
                }
                """.trimIndent()
            )
        )
        server.enqueue(MockResponse().setResponseCode(200).setBody(okio.Buffer().write(pdfBytes)))

        val manager = manager()
        val result = manager.ensureCachedAttachment(attachment)
        assertTrue(result.isSuccess)
        val state = manager.downloadStates.value[key]
        assertTrue("terminal state is published immediately, not coalesced", state is DownloadState.Cached)
    }

    @Test
    fun realManager_isDownloadWaitNoticeSourceAndExposesWaitNotices() {
        val manager = manager()
        assertTrue(
            "OneDriveFileManager must implement DownloadWaitNoticeSource",
            manager is DownloadWaitNoticeSource
        )
        assertSame(
            "The UI helper must expose the manager's live wait-notice flow",
            manager.downloadWaitNotices,
            downloadWaitNoticesOf(manager)
        )
    }
}
