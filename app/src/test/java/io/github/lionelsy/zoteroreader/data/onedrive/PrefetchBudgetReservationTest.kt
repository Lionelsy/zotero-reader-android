package io.github.lionelsy.zoteroreader.data.onedrive

import io.github.lionelsy.zoteroreader.R
import io.github.lionelsy.zoteroreader.ResourceFileAppStrings
import io.github.lionelsy.zoteroreader.data.db.AttachmentEntity
import io.github.lionelsy.zoteroreader.data.prefs.AppPreferences
import io.github.lionelsy.zoteroreader.domain.DownloadState
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.joinAll
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.runTest
import okhttp3.MediaType
import okhttp3.OkHttpClient
import okhttp3.ResponseBody
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.SocketPolicy
import okio.Buffer
import okio.BufferedSource
import okio.ForwardingSource
import okio.buffer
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
import java.io.ByteArrayInputStream
import java.io.File
import java.io.FileOutputStream
import java.io.InputStream
import java.util.concurrent.ConcurrentLinkedQueue
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong

/**
 * Behaviour of the operation-scoped prefetch byte budget ([PrefetchDownloadBudget] and
 * [PrefetchBudgetReservation]) and of the streaming Graph/SAF prefetch paths that use it:
 *
 *  - reservations reserve only the bytes actually written chunk by chunk, move them into the shared
 *    committed balance only when the cached copy is retained, and release them idempotently when
 *    the operation fails, is rejected, is wiped or is cancelled;
 *  - the legacy `consume` entry shares the same committed balance;
 *  - a chunk that would exceed the remaining budget stops the stream before it is written, and the
 *    temp `.part` file and the reserved bytes are always cleaned up;
 *  - direct opens and cache hits (including an already-fresh SAF hit with zero remaining budget)
 *    never create a reservation or consume bytes.
 *
 * Graph and SAF fixtures are the real [OneDriveFileManager] against a MockWebServer / fake
 * [SafMirrorDocumentAccess]; the multi-chunk Graph observation uses a test-local [OkHttpClient]
 * and `DelegatingStore` lives in this test file only.
 */
class PrefetchBudgetReservationTest {

    private val strings = ResourceFileAppStrings()

    @get:Rule
    val tempFolder = TemporaryFolder()

    private lateinit var server: MockWebServer
    private lateinit var cacheDir: File
    private lateinit var prefs: AppPreferences
    private lateinit var metadata: FakeAttachmentCacheMetadataStore
    private lateinit var manager: OneDriveFileManager

    private val key = "KEY00001"
    private val referenceCounter = AtomicInteger(0)

    @Before
    fun setUp() {
        server = MockWebServer().apply { start() }
        cacheDir = tempFolder.newFolder("pdf_cache").canonicalFile
        prefs = AppPreferences.createForTesting(strings = strings).apply {
            oneDriveBasePath = "Zotero/storage"
        }
        metadata = FakeAttachmentCacheMetadataStore()
        manager = newGraphFileManager(cacheDir, metadata, prefs, FakeOneDriveAuthService(), server, strings)
    }

    @After
    fun tearDown() {
        server.shutdown()
    }

    // -----------------------------------------------------------------------------------------
    // Test-local helpers (kept private to this file)
    // -----------------------------------------------------------------------------------------

    private fun currentRow(): AttachmentEntity = metadata.attachments.getValue(key)

    private fun keyDirectory(): File = File(cacheDir, key)

    private fun targetFile(): File = File(keyDirectory(), "Paper.pdf")

    /** The unique staged `*.part` file in this attachment's key directory, or null if none/many. */
    private fun uniquePartFile(): File? =
        runCatching { keyDirectory().listFiles()?.single { it.name.endsWith(".part") } }.getOrNull()

    private fun partFilesInKeyDirectory(): List<File> =
        keyDirectory().listFiles().orEmpty().filter { it.isFile && it.name.endsWith(".part") }

    private fun md5Of(bytes: ByteArray): String =
        OneDriveFileManager.computeFileMd5Hex(
            tempFolder.newFile("ref-${referenceCounter.incrementAndGet()}.pdf").apply { writeBytes(bytes) }
        )

    private fun jsonString(value: String): String =
        "\"" + value.replace("\\", "\\\\").replace("\"", "\\\"") + "\""

    /**
     * Queues the Graph metadata lookup (with the requested announced size and optional eTag) and
     * the body response for one attachment.
     */
    private fun enqueueGraphDownload(
        bytes: ByteArray,
        announcedSize: Long = bytes.size.toLong(),
        eTag: String? = null,
        downloadPath: String = "/download/budget-${server.requestCount}"
    ) {
        val eTagField = eTag?.let { ", \"eTag\": ${jsonString(it)}" }.orEmpty()
        val metadataBody =
            """
            {
              "id": "drive-item-budget",
              "name": "Paper.pdf",
              "size": $announcedSize$eTagField,
              "@microsoft.graph.downloadUrl": "${server.url(downloadPath)}"
            }
            """.trimIndent()
        server.enqueue(MockResponse().setResponseCode(200).setBody(metadataBody))
        server.enqueue(MockResponse().setResponseCode(200).setBody(Buffer().write(bytes)))
    }

    private fun fakeSafAccess(
        docSizeBytes: Long,
        lastModified: Long = 1_700_000_000_000L,
        bytes: ByteArray = ByteArray(0),
        onSelect: () -> Unit = {},
        onOpen: () -> Unit = {},
        streamFactory: (() -> InputStream)? = null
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
                sizeBytes = docSizeBytes,
                lastModified = lastModified
            )
        }

        override fun openStream(treeUriString: String, document: SafMirrorDocument): InputStream {
            onOpen()
            return streamFactory?.invoke() ?: ByteArrayInputStream(bytes)
        }
    }

    // -----------------------------------------------------------------------------------------
    // Pure reservation accounting
    // -----------------------------------------------------------------------------------------

    @Test
    fun reservationReservesAndReleasesPerChunkAgainstTheSharedCapacity() {
        val budget = PrefetchDownloadBudget(10L)
        val reservation = budget.newReservation()

        assertEquals(10L, budget.remainingBytes)
        assertEquals(0L, reservation.reservedBytes)
        assertEquals(0L, reservation.committedBytes)

        assertTrue(reservation.reserve(4L))
        assertEquals(4L, reservation.reservedBytes)
        assertEquals(6L, budget.remainingBytes)

        assertTrue(reservation.reserve(3L))
        assertEquals(7L, reservation.reservedBytes)
        assertEquals(3L, budget.remainingBytes)

        reservation.releaseAll()
        assertEquals(0L, reservation.reservedBytes)
        assertEquals(10L, budget.remainingBytes)
        assertEquals(0L, reservation.committedBytes)

        assertTrue("a released reservation can be reused for a retry", reservation.reserve(5L))
        assertEquals(5L, reservation.reservedBytes)
        assertEquals(5L, budget.remainingBytes)
    }

    @Test
    fun reserveFailsWithoutChangingTheBalanceWhenTheChunkExceedsAvailableBytes() {
        val budget = PrefetchDownloadBudget(10L)
        val reservation = budget.newReservation()
        assertTrue(reservation.reserve(4L))
        assertEquals(4L, reservation.reservedBytes)
        assertEquals(6L, budget.remainingBytes)

        assertFalse(
            "7 bytes exceed the 6 available although they fit the capacity of 10",
            reservation.reserve(7L)
        )
        assertEquals(4L, reservation.reservedBytes)
        assertEquals(6L, budget.remainingBytes)

        val smallBudget = PrefetchDownloadBudget(5L)
        val smallReservation = smallBudget.newReservation()
        assertFalse("6 bytes exceed the capacity of 5", smallReservation.reserve(6L))
        assertEquals(0L, smallReservation.reservedBytes)
        assertEquals(5L, smallBudget.remainingBytes)
        assertTrue("the failed reserve left the whole 5 bytes available", smallReservation.reserve(5L))
        assertEquals(5L, smallReservation.reservedBytes)
        assertEquals(0L, smallBudget.remainingBytes)
    }

    @Test
    fun exactlyMatchingRemainingBytesIsAcceptedAndCommitsToRemainingZero() {
        val budget = PrefetchDownloadBudget(5L)
        val reservation = budget.newReservation()

        assertTrue(reservation.reserve(5L))
        reservation.commit()

        assertEquals(0L, reservation.reservedBytes)
        assertEquals(5L, reservation.committedBytes)
        assertEquals(0L, budget.remainingBytes)
        assertFalse(reservation.reserve(1L))
    }

    @Test
    fun releaseAllIsIdempotentAndDoesNotCloseTheBudgetForRetry() {
        val budget = PrefetchDownloadBudget(5L)
        val reservation = budget.newReservation()
        assertTrue(reservation.reserve(3L))

        reservation.releaseAll()
        reservation.releaseAll()
        assertEquals(5L, budget.remainingBytes)

        val retry = budget.newReservation()
        assertTrue(retry.reserve(5L))
        retry.releaseAll()
        assertEquals(5L, budget.remainingBytes)

        val another = budget.newReservation()
        assertTrue("the budget still accepts reservations after releases", another.reserve(5L))
        assertEquals(5L, another.reservedBytes)
        assertEquals(0L, budget.remainingBytes)
    }

    @Test
    fun commitMovesReservedBytesIntoCommittedAndIsIdempotent() {
        val budget = PrefetchDownloadBudget(10L)
        val reservation = budget.newReservation()
        assertTrue(reservation.reserve(4L))

        reservation.commit()
        assertEquals(4L, reservation.committedBytes)
        assertEquals(0L, reservation.reservedBytes)
        assertEquals(6L, budget.remainingBytes)

        reservation.commit()
        assertEquals(4L, reservation.committedBytes)
        assertEquals(0L, reservation.reservedBytes)
        assertEquals(6L, budget.remainingBytes)
    }

    @Test
    fun commitThenReleaseAllDoesNotReturnCommittedBytes() {
        val budget = PrefetchDownloadBudget(10L)
        val reservation = budget.newReservation()
        assertTrue(reservation.reserve(4L))
        reservation.commit()

        reservation.releaseAll()
        reservation.releaseAll()

        assertEquals(6L, budget.remainingBytes)
        assertEquals(4L, reservation.committedBytes)
        assertEquals(0L, reservation.reservedBytes)
        assertFalse(reservation.reserve(7L))
        assertTrue(reservation.reserve(6L))
    }

    @Test
    fun concurrentReservationsNeverExceedTheBudget() = runBlocking(Dispatchers.Default) {
        val budget = PrefetchDownloadBudget(100L)
        val reservations = List(20) { budget.newReservation() }
        val successes = AtomicInteger(0)
        val start = CountDownLatch(1)
        val jobs = reservations.map { reservation ->
            launch {
                start.await()
                var n = 0
                while (n < 40 && reservation.reserve(7L)) n++
                successes.addAndGet(n)
            }
        }
        start.countDown()
        jobs.joinAll()

        val totalSuccesses = successes.get()
        val totalReserved = reservations.sumOf { it.reservedBytes }
        assertTrue(
            "successful reservations must fit the budget: successes=$totalSuccesses reserved=$totalReserved",
            totalSuccesses * 7L <= 100L
        )
        assertEquals("every successful reservation holds 7 bytes", totalSuccesses * 7L, totalReserved)
        assertTrue("the outstanding reservations must not exceed the capacity", totalReserved <= 100L)
        assertEquals("the balance is capacity minus reserved", 100L - totalReserved, budget.remainingBytes)
        assertTrue("the remaining balance never goes negative", budget.remainingBytes >= 0L)
        assertEquals(14, totalSuccesses)

        reservations.forEach { it.releaseAll() }
        assertEquals(100L, budget.remainingBytes)
    }

    @Test
    fun legacyConsumeSharesTheSameCommittedBalanceAsReservations() {
        val budget = PrefetchDownloadBudget(10L)
        budget.consume(4L)
        assertEquals(6L, budget.remainingBytes)

        val reservation = budget.newReservation()
        assertTrue(reservation.reserve(5L))
        assertEquals(1L, budget.remainingBytes)
        assertFalse("only 1 byte is left after consume(4) and reserve(5)", reservation.reserve(2L))

        reservation.releaseAll()
        assertEquals(6L, budget.remainingBytes)
        assertTrue(budget.canFit(6L))
        assertFalse(budget.canFit(7L))
    }

    @Test
    fun remainingBytesNeverGoesNegativeAndCanFitZeroAlwaysPasses() {
        val budget = PrefetchDownloadBudget(3L)
        budget.consume(10L)

        assertEquals(0L, budget.remainingBytes)
        assertTrue("zero bytes always fit", budget.canFit(0L))
        assertFalse(budget.canFit(1L))

        val clamped = PrefetchDownloadBudget(-5L)
        assertEquals(0L, clamped.remainingBytes)
        assertTrue("zero bytes always fit even for a clamped budget", clamped.canFit(0L))
    }

    // -----------------------------------------------------------------------------------------
    // Graph and SAF positive contracts
    // -----------------------------------------------------------------------------------------

    @Test
    fun graphUnknownSizeMatchingTheBudgetExactlyIsRetainedAndCommitted() = runTest {
        val bytes = ByteArray(59) { (it + 1).toByte() }
        val row = pdfAttachment(key)
        metadata.putAttachment(row)
        enqueueGraphDownload(bytes = bytes, announcedSize = 0L, eTag = "\"etag-59\"")
        val budget = PrefetchDownloadBudget(59L)

        val first = manager.ensureCachedForPrefetch(row, emptySet(), budget)

        assertTrue("an unknown-size download that exactly fits must succeed: ${first.exceptionOrNull()}", first.isSuccess)
        val target = targetFile()
        assertEquals(target.absolutePath, first.getOrThrow().absolutePath)
        assertArrayEquals(bytes, target.readBytes())
        assertEquals(59L, target.length())
        assertEquals(target.absolutePath, currentRow().localCachePath)
        assertEquals("\"etag-59\"", currentRow().remoteETag)
        assertEquals(59L, currentRow().cachedSizeBytes)
        assertEquals(0L, budget.remainingBytes)
        assertEquals(2, server.requestCount)
        assertTrue(manager.downloadStates.value[key] is DownloadState.Cached)
        assertTrue(partFilesInKeyDirectory().isEmpty())

        val second = manager.ensureCachedForPrefetch(row, emptySet(), budget)

        assertTrue("the second prefetch must be a cache hit: ${second.exceptionOrNull()}", second.isSuccess)
        assertEquals("a cache hit sends no request", 2, server.requestCount)
        assertEquals(0L, budget.remainingBytes)
        assertEquals(target.absolutePath, currentRow().localCachePath)
        assertArrayEquals(bytes, second.getOrThrow().readBytes())
        assertTrue(manager.downloadStates.value[key] is DownloadState.Cached)
    }

    @Test
    fun safGrowthWithinTheBudgetIsCommittedWithItsActualLength() = runTest {
        prefs.localStorageMirrorPath = "content://test/tree/root"
        val row = pdfAttachment(key)
        metadata.putAttachment(row)
        val bytes = ByteArray(59) { (it + 1).toByte() }
        var selects = 0
        var opens = 0
        manager.safDocumentAccess = fakeSafAccess(
            docSizeBytes = 0L,
            bytes = bytes,
            onSelect = { selects++ },
            onOpen = { opens++ }
        )
        val budget = PrefetchDownloadBudget(59L)

        val first = manager.ensureLocalMirrorForPrefetch(row, emptySet(), budget)

        assertTrue("a local copy that grows within the budget must be staged: ${first.exceptionOrNull()}", first.isSuccess)
        val target = targetFile()
        assertArrayEquals(bytes, target.readBytes())
        assertEquals(59L, target.length())
        assertEquals(target.absolutePath, currentRow().localCachePath)
        assertEquals("saf:1700000000000:0", currentRow().remoteETag)
        assertEquals(59L, currentRow().cachedSizeBytes)
        assertEquals(0L, budget.remainingBytes)
        assertEquals(1, opens)
        assertEquals(1, selects)
        assertTrue(manager.downloadStates.value[key] is DownloadState.Cached)
        assertTrue(partFilesInKeyDirectory().isEmpty())
        assertTrue(
            "the staged copy's mtime must not predate the second document",
            target.lastModified() >= 1_700_000_000_000L
        )

        manager.safDocumentAccess = fakeSafAccess(
            docSizeBytes = 59L,
            lastModified = 1_700_000_000_000L,
            bytes = ByteArray(0),
            onSelect = { selects++ },
            onOpen = { opens++ }
        )

        val second = manager.ensureLocalMirrorForPrefetch(row, emptySet(), budget)

        assertTrue("the fresh copy must be reused without a stream: ${second.exceptionOrNull()}", second.isSuccess)
        assertEquals("the already-fresh path must still select the document", 2, selects)
        assertEquals("no stream may be opened for an already-fresh copy", 1, opens)
        assertEquals(0L, budget.remainingBytes)
        assertEquals(target.absolutePath, currentRow().localCachePath)
        assertEquals("saf:1700000000000:59", currentRow().remoteETag)
        assertEquals(59L, currentRow().cachedSizeBytes)
        assertArrayEquals(bytes, target.readBytes())
        assertTrue(manager.downloadStates.value[key] is DownloadState.Cached)
    }

    @Test
    fun directOpenAndCacheHitNeverConsumeABudget() = runTest {
        val bytes = ByteArray(59) { (it + 1).toByte() }
        val row = pdfAttachment(key)
        metadata.putAttachment(row)
        enqueueGraphDownload(bytes = bytes, announcedSize = 59L, eTag = "\"etag-59\"")
        val budget = PrefetchDownloadBudget(10L)

        // (a) a direct reader open takes no budget parameter and consumes nothing.
        val opened = manager.ensureCachedAttachment(row)
        assertTrue("direct open must download without a budget: ${opened.exceptionOrNull()}", opened.isSuccess)
        assertEquals(10L, budget.remainingBytes)
        assertEquals(2, server.requestCount)
        val target = targetFile()
        assertArrayEquals(bytes, target.readBytes())

        // (b) cache hits through both entries consume nothing either.
        val hit = manager.ensureCachedAttachment(row)
        assertTrue("the second direct open must hit the cache: ${hit.exceptionOrNull()}", hit.isSuccess)
        assertEquals(2, server.requestCount)
        val prefetchedHit = manager.ensureCachedForPrefetch(row, emptySet(), budget)
        assertTrue("the budgeted entry must hit the cache: ${prefetchedHit.exceptionOrNull()}", prefetchedHit.isSuccess)
        assertEquals(2, server.requestCount)
        assertEquals(10L, budget.remainingBytes)
        assertEquals(target.absolutePath, currentRow().localCachePath)

        // (c) an already-fresh SAF hit with a budget consumes nothing either.
        assertTrue(target.setLastModified(1_700_000_000_010L))
        metadata.putAttachment(
            row.copy(
                localCachePath = target.absolutePath,
                cachedSizeBytes = 59L,
                remoteETag = "saf:1700000000000:59"
            )
        )
        prefs.localStorageMirrorPath = "content://test/tree/root"
        var selects = 0
        var opens = 0
        manager.safDocumentAccess = fakeSafAccess(
            docSizeBytes = 59L,
            lastModified = 1_700_000_000_000L,
            bytes = ByteArray(0),
            onSelect = { selects++ },
            onOpen = { opens++ }
        )

        val safHit = manager.ensureLocalMirrorForPrefetch(row, emptySet(), budget)

        assertTrue("an already-fresh SAF hit must succeed: ${safHit.exceptionOrNull()}", safHit.isSuccess)
        assertEquals("an already-fresh hit must not open the stream", 0, opens)
        assertEquals(1, selects)
        assertEquals(10L, budget.remainingBytes)
        assertEquals(target.absolutePath, currentRow().localCachePath)
        assertEquals("saf:1700000000000:59", currentRow().remoteETag)
        assertArrayEquals(bytes, target.readBytes())
        assertTrue(manager.downloadStates.value[key] is DownloadState.Cached)
    }

    @Test
    fun wipeAtThePointerReleasesTheReservationInsteadOfConsumingIt() = runTest {
        val bytes = ByteArray(59) { (it + 1).toByte() }
        val row = pdfAttachment(key)
        metadata.putAttachment(row)
        enqueueGraphDownload(bytes = bytes, announcedSize = 59L, eTag = "\"etag-59\"")
        val budget = PrefetchDownloadBudget(59L)
        manager.onDownloadCommitCheckpoint = { checkpoint ->
            if (checkpoint == DownloadCommitCheckpoint.CACHE_POINTER_WRITTEN) {
                manager.beginClear()
            }
        }

        val result = try {
            manager.ensureCachedForPrefetch(row, emptySet(), budget)
        } finally {
            manager.onDownloadCommitCheckpoint = null
            manager.endClear()
        }

        assertTrue(result.isFailure)
        assertTrue(
            "a wipe at the pointer must report a cancellation: ${result.exceptionOrNull()}",
            result.exceptionOrNull() is DownloadCancelledException
        )
        val target = targetFile()
        assertFalse("the wiped copy must be removed", target.exists())
        assertNull("the wiped pointer must be cleared", currentRow().localCachePath)
        assertNull("the wiped eTag must be cleared", currentRow().remoteETag)
        assertEquals(0L, currentRow().cachedSizeBytes)
        assertEquals("a wipe never commits the reservation", 59L, budget.remainingBytes)
        assertTrue(manager.cacheNotices.value.isEmpty())
        assertNull("Idle removes the state key", manager.downloadStates.value[key])
        assertTrue(partFilesInKeyDirectory().isEmpty())
    }

    @Test
    fun cumulativeChunksAcrossTheSharedCapacity() {
        val budget = PrefetchDownloadBudget(10L)
        val reservation = budget.newReservation()

        assertTrue(reservation.reserve(4L))
        assertTrue(reservation.reserve(3L))
        assertFalse("the third 4-byte chunk exceeds the 3 bytes still available", reservation.reserve(4L))
        assertEquals(7L, reservation.reservedBytes)
        assertEquals(3L, budget.remainingBytes)

        reservation.releaseAll()
        assertEquals(10L, budget.remainingBytes)
        assertTrue("the whole capacity is available again", reservation.reserve(10L))
        assertEquals(10L, reservation.reservedBytes)
        assertEquals(0L, budget.remainingBytes)
    }

    // -----------------------------------------------------------------------------------------
    // SAF contracts and streaming budget-hold observations
    // -----------------------------------------------------------------------------------------

    @Test
    fun safAlreadyFreshHitWithZeroRemainingBudgetUsesNoReservation() = runTest {
        prefs.localStorageMirrorPath = "content://test/tree/root"
        val bytes = ByteArray(59) { (it + 1).toByte() }
        val target = targetFile()
        target.parentFile?.mkdirs()
        target.writeBytes(bytes)
        assertTrue(target.setLastModified(1_700_000_000_010L))
        val row = pdfAttachment(key).copy(
            filename = "Paper.pdf",
            localCachePath = target.absolutePath,
            cachedSizeBytes = 59L,
            remoteETag = "saf:1700000000000:59"
        )
        metadata.putAttachment(row)
        var selects = 0
        var opens = 0
        manager.safDocumentAccess = fakeSafAccess(
            docSizeBytes = 59L,
            lastModified = 1_700_000_000_000L,
            bytes = ByteArray(0),
            onSelect = { selects++ },
            onOpen = { opens++ }
        )
        val budget = PrefetchDownloadBudget(0L)

        val result = manager.ensureLocalMirrorForPrefetch(row, emptySet(), budget)

        assertTrue("an already-fresh hit must bypass the zero-balance refusal: ${result.exceptionOrNull()}", result.isSuccess)
        assertEquals("the hit must return the cached copy", target.absolutePath, result.getOrThrow().absolutePath)
        assertEquals("an already-fresh hit must not open the stream", 0, opens)
        assertEquals(1, selects)
        assertEquals(0L, budget.remainingBytes)
        assertEquals(59L, target.length())
        assertArrayEquals(bytes, target.readBytes())
        assertEquals(target.absolutePath, currentRow().localCachePath)
        assertEquals("saf:1700000000000:59", currentRow().remoteETag)
        assertEquals(59L, currentRow().cachedSizeBytes)
        assertTrue(manager.downloadStates.value[key] is DownloadState.Cached)
        assertTrue(manager.cacheNotices.value.isEmpty())
    }

    @Test
    fun safConditionalUpdateRejectedAfterBudgetedCopyReleasesTheReservation() = runTest {
        prefs.localStorageMirrorPath = "content://test/tree/root"
        val bytes = ByteArray(59) { (it + 1).toByte() }
        val otherBytes = ByteArray(59) { (it + 101).toByte() }
        val otherMd5 = md5Of(otherBytes)
        val row = pdfAttachment(key).copy(version = 1L, md5 = md5Of(bytes))
        metadata.putAttachment(row)
        var selects = 0
        var opens = 0
        val store = DelegatingStore(delegate = metadata)
        store.beforeUpdateIdentityMatch = { call ->
            if (call == 1) {
                metadata.putAttachment(row.copy(version = 2L, md5 = otherMd5))
            }
        }
        manager = OneDriveFileManager(
            cacheRootDir = cacheDir,
            metadataStore = store,
            prefs = prefs,
            authService = FakeOneDriveAuthService(),
            strings = strings
        )
        manager.safDocumentAccess = fakeSafAccess(
            docSizeBytes = 59L,
            bytes = bytes,
            onSelect = { selects++ },
            onOpen = { opens++ }
        )
        val budget = PrefetchDownloadBudget(59L)

        val result = manager.ensureLocalMirrorForPrefetch(row, emptySet(), budget)

        assertTrue(result.isFailure)
        val failure = result.exceptionOrNull()
        assertTrue(
            "a rejected conditional update must surface an identity change: $failure",
            failure is AttachmentIdentityChangedException
        )
        assertFalse(failure is SafeDownloadException)
        val identityFailure = failure as AttachmentIdentityChangedException
        assertEquals(PublishRejectionReason.VERSION_CHANGED, identityFailure.reason)
        assertEquals("Attachment publish identity changed: VERSION_CHANGED", identityFailure.message)
        assertEquals(1, store.updateIdentityCalls)
        assertEquals(1, opens)
        assertEquals(1, selects)
        assertFalse("the rejected staged target must be removed", targetFile().exists())
        assertTrue(partFilesInKeyDirectory().isEmpty())
        assertNull(currentRow().localCachePath)
        assertNull(currentRow().remoteETag)
        assertEquals(0L, currentRow().cachedSizeBytes)
        assertEquals(59L, budget.remainingBytes)
        assertNull("Idle removes the state key", manager.downloadStates.value[key])
        assertTrue(manager.cacheNotices.value.isEmpty())
        assertEquals(0, server.requestCount)
    }

    @Test
    fun safBlockingStreamNeverReadsTheChunkThatWouldExceedTheBudget() = runTest {
        prefs.localStorageMirrorPath = "content://test/tree/root"
        val row = pdfAttachment(key)
        metadata.putAttachment(row)
        val chunkBytes = ByteArray(6 * 4_096) { (it % 251 + 1).toByte() }
        val budget = PrefetchDownloadBudget(10_240L)
        val readEntryRemaining = mutableListOf<Long>()
        val readEntryPartLengths = mutableListOf<Long>()
        var closedPartLength = -1L
        var observedPart: File? = null
        var selects = 0
        var opens = 0
        val stream = ObservingChunkedStream(
            bytes = chunkBytes,
            chunkSize = 4_096,
            onBeforeRead = {
                readEntryRemaining += budget.remainingBytes
                val part = uniquePartFile()
                readEntryPartLengths += (part?.length() ?: -1L)
                if (observedPart == null) observedPart = part
            },
            onClose = { closedPartLength = (uniquePartFile()?.length() ?: -1L) }
        )
        manager.safDocumentAccess = fakeSafAccess(
            docSizeBytes = 0L,
            bytes = ByteArray(0),
            onSelect = { selects++ },
            onOpen = { opens++ },
            streamFactory = { stream }
        )

        val result = manager.ensureLocalMirrorForPrefetch(row, emptySet(), budget)

        assertTrue(result.isFailure)
        val failure = result.exceptionOrNull()
        assertTrue(
            "an over-budget copy must surface the budget failure: $failure",
            failure is PrefetchBudgetExceededException
        )
        assertFalse(failure is LocalMirrorAttachmentMissingException)
        assertFalse(failure is LocalMirrorCopyMismatchException)
        assertEquals(1, opens)
        assertEquals(1, selects)
        assertEquals("the third chunk is the first one that does not fit", 3, stream.readCalls)
        assertEquals(3 * 4_096L, stream.bytesRead)
        assertEquals(listOf(10_240L, 6_144L, 2_048L), readEntryRemaining)
        assertEquals(listOf(0L, 4_096L, 8_192L), readEntryPartLengths)
        assertEquals(2_048L, readEntryRemaining[2])
        assertEquals(8_192L, readEntryPartLengths[2])
        assertEquals("the rejected chunk must not be written before the stream closes", 8_192L, closedPartLength)
        assertNotNull("the staged .part file must exist while copying", observedPart)
        assertFalse("the staged .part file must be cleaned up", observedPart!!.exists())
        assertFalse(targetFile().exists())
        assertTrue(partFilesInKeyDirectory().isEmpty())
        assertNull(currentRow().localCachePath)
        assertNull(currentRow().remoteETag)
        assertEquals(0L, currentRow().cachedSizeBytes)
        assertEquals(10_240L, budget.remainingBytes)
        assertNull("Idle removes the state key", manager.downloadStates.value[key])
        assertTrue(manager.cacheNotices.value.isEmpty())
        assertEquals(0, server.requestCount)
    }

    @Test
    fun graphMultiChunkBodyNeverWritesPastTheBudget() = runBlocking {
        val bodyBytes = ByteArray(61_440) { (it % 251 + 1).toByte() }
        val row = pdfAttachment(key)
        metadata.putAttachment(row)
        val budget = PrefetchDownloadBudget(30_720L)
        val observations = ConcurrentLinkedQueue<BudgetObservation>()
        val deliveredBytes = AtomicLong(0L)
        val maxChunkBytes = 8_192L

        val observedClient = OkHttpClient.Builder()
            .connectTimeout(5, TimeUnit.SECONDS)
            .readTimeout(10, TimeUnit.SECONDS)
            .addInterceptor { chain ->
                val request = chain.request()
                val response = chain.proceed(request)
                if (!request.url.encodedPath.startsWith("/download/")) {
                    return@addInterceptor response
                }
                val originalBody = response.body ?: return@addInterceptor response
                val wrapped = object : ResponseBody() {
                    override fun contentType(): MediaType? = originalBody.contentType()
                    override fun contentLength(): Long = originalBody.contentLength()
                    override fun source(): BufferedSource {
                        val upstream = originalBody.source()
                        val observed = object : ForwardingSource(upstream) {
                            override fun read(sink: Buffer, byteCount: Long): Long {
                                if (byteCount == 0L) return 0L
                                observations.add(
                                    BudgetObservation(
                                        remainingBytes = budget.remainingBytes,
                                        partLength = uniquePartFile()?.length() ?: -1L
                                    )
                                )
                                val limit = minOf(byteCount, maxChunkBytes)
                                var delivered = 0L
                                while (delivered < limit) {
                                    val read = upstream.read(sink, limit - delivered)
                                    if (read <= 0L) break
                                    delivered += read
                                }
                                if (delivered > 0L) deliveredBytes.addAndGet(delivered)
                                return if (delivered == 0L) -1L else delivered
                            }
                        }
                        return observed.buffer()
                    }

                    override fun close() = originalBody.close()
                }
                response.newBuilder().body(wrapped).build()
            }
            .build()
        val observedManager = OneDriveFileManager(
            cacheRootDir = cacheDir,
            metadataStore = metadata,
            prefs = prefs,
            authService = FakeOneDriveAuthService(tokenProvider = { Result.success("test-access-token") }),
            okHttpClient = observedClient,
            graphBaseUrl = server.url("/").toString(),
            strings = strings
        )
        enqueueGraphDownload(
            bytes = bodyBytes,
            announcedSize = 0L,
            eTag = "\"etag-multi\"",
            downloadPath = "/download/multi-chunk"
        )

        val result = observedManager.ensureCachedForPrefetch(row, emptySet(), budget)

        assertTrue(result.isFailure)
        val failure = result.exceptionOrNull()
        assertTrue(
            "the multi-chunk body must stop with the budget failure: $failure",
            failure is PrefetchBudgetExceededException
        )
        assertFalse(failure is SafeDownloadException)
        assertEquals(key, (failure as PrefetchBudgetExceededException).attachmentKey)
        assertEquals(2, server.requestCount)
        val points = observations.toList()
        assertTrue("the interceptor must observe the chunk deliveries", points.isNotEmpty())
        assertTrue(
            "at least one delivery must observe reserved bytes in flight: $points",
            points.any { it.remainingBytes > 0L && it.remainingBytes < 30_720L }
        )
        points.forEach { point ->
            assertTrue("every observation must see the unique .part file: $point", point.partLength >= 0L)
            assertTrue(
                "written bytes must not exceed the reserved bytes: $point",
                point.partLength <= 30_720L - point.remainingBytes
            )
        }
        assertEquals("the source delivered exactly four 8 KiB chunks", 32_768L, deliveredBytes.get())
        assertEquals(30_720L, budget.remainingBytes)
        assertFalse(targetFile().exists())
        assertTrue(partFilesInKeyDirectory().isEmpty())
        assertNull(currentRow().localCachePath)
        assertNull(currentRow().remoteETag)
        assertEquals(0L, currentRow().cachedSizeBytes)
        assertNull("Idle removes the state key", observedManager.downloadStates.value[key])
        assertTrue(observedManager.cacheNotices.value.isEmpty())
    }

    @Test
    fun safStagedLengthMismatchIsStoppedByTheStreamingBudgetAfterCopy() = runTest {
        prefs.localStorageMirrorPath = "content://test/tree/root"
        val bytes = ByteArray(59) { (it + 1).toByte() }
        val row = pdfAttachment(key).copy(version = 1L, md5 = md5Of(bytes))
        metadata.putAttachment(row)
        val budget = PrefetchDownloadBudget(59L)
        var selects = 0
        var opens = 0
        var digestReads = 0
        val appendedAtEof = AtomicBoolean(false)
        manager.onDigestReadStarted = { _ -> digestReads++ }
        manager.safDocumentAccess = fakeSafAccess(
            docSizeBytes = 0L,
            bytes = ByteArray(0),
            onSelect = { selects++ },
            onOpen = { opens++ },
            streamFactory = {
                EofAppendingStream(bytes) {
                    val part = uniquePartFile()
                    if (part != null) {
                        FileOutputStream(part, true).use { it.write(0) }
                        appendedAtEof.set(true)
                    }
                }
            }
        )

        val result = try {
            manager.ensureLocalMirrorForPrefetch(row, emptySet(), budget)
        } finally {
            manager.onDigestReadStarted = null
        }

        assertTrue(result.isFailure)
        val failure = result.exceptionOrNull()
        assertTrue(
            "a staged length mismatch must surface the budget failure: $failure",
            failure is PrefetchBudgetExceededException
        )
        assertFalse(failure is LocalMirrorCopyMismatchException)
        assertFalse(failure is SafeDownloadException)
        assertTrue("the fixture must append the extra byte at EOF", appendedAtEof.get())
        assertEquals("the post-copy length check must run before hashing or judging", 0, digestReads)
        assertEquals(1, opens)
        assertEquals(1, selects)
        assertFalse(targetFile().exists())
        assertTrue(partFilesInKeyDirectory().isEmpty())
        assertNull(currentRow().localCachePath)
        assertNull(currentRow().remoteETag)
        assertEquals(0L, currentRow().cachedSizeBytes)
        assertEquals(59L, budget.remainingBytes)
        assertNull("Idle removes the state key", manager.downloadStates.value[key])
        assertTrue(manager.cacheNotices.value.isEmpty())
        assertEquals(0, server.requestCount)
    }

    // -----------------------------------------------------------------------------------------
    // Graph retry, mismatch retention and readability rollback
    // -----------------------------------------------------------------------------------------

    @Test
    fun transientRetryReleasesTheFailedAttemptsReservationAndCommitsOnlyTheFinalCopy() = runBlocking {
        val bytes = ByteArray(59) { (it + 1).toByte() }
        val partialBytes = ByteArray(8) { (it + 1).toByte() }
        val row = pdfAttachment(key)
        metadata.putAttachment(row)
        val budget = PrefetchDownloadBudget(59L)
        server.enqueue(
            MockResponse().setResponseCode(200).setBody(
                """
                {
                  "id": "drive-item-budget",
                  "name": "Paper.pdf",
                  "size": 0,
                  "eTag": "\"etag-59\"",
                  "@microsoft.graph.downloadUrl": "${server.url("/download/transient")}"
                }
                """.trimIndent()
            )
        )
        server.enqueue(
            MockResponse()
                .setResponseCode(200)
                .setBody(Buffer().write(partialBytes))
                .setSocketPolicy(SocketPolicy.DISCONNECT_DURING_RESPONSE_BODY)
        )
        server.enqueue(MockResponse().setResponseCode(200).setBody(Buffer().write(bytes)))

        val result = manager.ensureCachedForPrefetch(row, emptySet(), budget)

        assertTrue(
            "the replay must fit after the failed attempt released its reservation: ${result.exceptionOrNull()}",
            result.isSuccess
        )
        val target = targetFile()
        assertArrayEquals(bytes, target.readBytes())
        assertEquals(59L, target.length())
        assertEquals(target.absolutePath, currentRow().localCachePath)
        assertEquals("\"etag-59\"", currentRow().remoteETag)
        assertEquals(59L, currentRow().cachedSizeBytes)
        assertEquals("lookup + failed body + replayed body", 3, server.requestCount)
        assertEquals("only the final 59-byte copy may be committed", 0L, budget.remainingBytes)
        assertTrue(partFilesInKeyDirectory().isEmpty())
        val state = manager.downloadStates.value[key]
        assertTrue("the committed copy must be Cached: $state", state is DownloadState.Cached)
        assertTrue(manager.cacheNotices.value.isEmpty())
    }

    @Test
    fun budgetFailureLeavesAnExistingAcceptedMismatchRowAndOfflineCopyUntouched() = runTest {
        val newBytes = ByteArray(59) { (it + 1).toByte() }
        val oldBytes = ByteArray(59) { (it + 2).toByte() }
        val oldFileBytes = ByteArray(59) { (it + 3).toByte() }
        val newMd5 = md5Of(newBytes)
        val oldMd5 = md5Of(oldBytes)
        val oldFileMd5 = md5Of(oldFileBytes)
        assertTrue("fixture: the old Zotero checksum must differ from the new one", oldMd5 != newMd5)
        assertTrue("fixture: the old offline file must differ from the new bytes", oldFileMd5 != newMd5)

        val oldFile = targetFile()
        oldFile.parentFile?.mkdirs()
        oldFile.writeBytes(oldFileBytes)
        val previousETag = "odmm:$oldMd5:$oldFileMd5"
        val row = pdfAttachment(key).copy(
            md5 = newMd5,
            version = 1L,
            localCachePath = oldFile.absolutePath,
            cachedSizeBytes = oldFileBytes.size.toLong(),
            remoteETag = previousETag
        )
        metadata.putAttachment(row)
        val responseBytes = ByteArray(20_480) { (it % 251 + 1).toByte() }
        enqueueGraphDownload(bytes = responseBytes, announcedSize = 0L, eTag = "\"etag-new\"")
        val budget = PrefetchDownloadBudget(10_240L)

        val result = manager.ensureCachedForPrefetch(row, emptySet(), budget)

        assertTrue(result.isFailure)
        val failure = result.exceptionOrNull()
        assertTrue(
            "the body larger than the budget must fail with the budget exception: $failure",
            failure is PrefetchBudgetExceededException
        )
        assertFalse(failure is SafeDownloadException)
        assertTrue("the old offline copy must survive untouched", oldFile.exists())
        assertArrayEquals(oldFileBytes, oldFile.readBytes())
        val rowAfter = currentRow()
        assertEquals(newMd5, rowAfter.md5)
        assertEquals(previousETag, rowAfter.remoteETag)
        assertEquals(1L, rowAfter.version)
        assertEquals(oldFile.absolutePath, rowAfter.localCachePath)
        assertEquals(oldFileBytes.size.toLong(), rowAfter.cachedSizeBytes)
        assertEquals(
            "no new target or .part may be left beside the old copy",
            listOf("Paper.pdf"),
            keyDirectory().listFiles().orEmpty().map { it.name }.sorted()
        )
        assertTrue(partFilesInKeyDirectory().isEmpty())
        assertEquals("the failed download must not enter eviction", 0, metadata.lruQueryCount)
        assertTrue(manager.cacheNotices.value.isEmpty())
        assertEquals(10_240L, budget.remainingBytes)
        assertNull("Idle removes the state key", manager.downloadStates.value[key])
        assertEquals(2, server.requestCount)
    }

    @Test
    fun graphReadabilityRollbackReleasesReservationAndClearsPointer() = runBlocking {
        val bytes = ByteArray(59) { (it + 1).toByte() }
        val row = pdfAttachment(key).copy(version = 1L, md5 = md5Of(bytes))
        metadata.putAttachment(row)
        val store = DelegatingStore(delegate = metadata)
        manager = OneDriveFileManager(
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
        val target = targetFile()
        val deletedAtCheckpoint = AtomicBoolean(false)
        manager.onDownloadCommitCheckpoint = { checkpoint ->
            if (checkpoint == DownloadCommitCheckpoint.CACHE_POINTER_WRITTEN) {
                deletedAtCheckpoint.set(target.delete())
            }
        }
        enqueueGraphDownload(bytes = bytes, announcedSize = 59L, eTag = "\"etag-59\"")
        val budget = PrefetchDownloadBudget(59L)

        val result = manager.ensureCachedForPrefetch(row, emptySet(), budget)

        assertTrue(result.isFailure)
        val failure = result.exceptionOrNull()
        assertTrue(
            "a vanished target must fail with the unreadable-copy error: $failure",
            failure is SafeDownloadException
        )
        assertFalse(failure is AttachmentIdentityChangedException)
        assertFalse(failure is LocalMirrorAttachmentMissingException)
        assertEquals(
            strings[R.string.data_onedrive_file_cached_file_unreadable],
            (failure as SafeDownloadException).message
        )
        assertTrue("the checkpoint injector must delete the moved target", deletedAtCheckpoint.get())
        assertEquals("the rollback must conditionally clear this pointer once", 1, store.clearIfPathMatchesCalls)
        assertEquals("the conditional clear must match and clear the row", 1, store.clearIfPathMatchesResult)
        assertTrue("the rollback path reads the row through the store", store.getAttachmentByKeyCalls > 0)
        val rowAfter = currentRow()
        assertNull(rowAfter.localCachePath)
        assertNull(rowAfter.remoteETag)
        assertEquals(0L, rowAfter.cachedSizeBytes)
        assertFalse("the vanished target must not remain", target.exists())
        assertTrue(partFilesInKeyDirectory().isEmpty())
        assertEquals("a readability rollback never commits the reservation", 59L, budget.remainingBytes)
        assertNull("Idle removes the state key", manager.downloadStates.value[key])
        assertTrue(manager.cacheNotices.value.isEmpty())
    }

    // -----------------------------------------------------------------------------------------
    // Private test-local fixtures
    // -----------------------------------------------------------------------------------------

    private data class BudgetObservation(val remainingBytes: Long, val partLength: Long)

    /**
     * Delegating store used by the injection/count fixtures. Every member is forwarded explicitly
     * to [delegate], so the atomic conditional methods run on the backing store's synchronised
     * implementation instead of inheriting the interface's read-then-write default.
     */
    private class DelegatingStore(
        private val delegate: AttachmentCacheMetadataStore
    ) : AttachmentCacheMetadataStore {

        var updateIdentityCalls: Int = 0
            private set
        var clearIfPathMatchesCalls: Int = 0
            private set
        var clearIfPathMatchesResult: Int = 0
            private set
        var getAttachmentByKeyCalls: Int = 0
            private set

        /** Runs before the n-th (1-based) conditional identity update reaches [delegate]. */
        var beforeUpdateIdentityMatch: (suspend (call: Int) -> Unit)? = null

        override suspend fun getAttachmentByKey(attachmentKey: String): AttachmentEntity? {
            getAttachmentByKeyCalls++
            return delegate.getAttachmentByKey(attachmentKey)
        }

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
                attachmentKey,
                localCachePath,
                remoteETag,
                cachedSizeBytes,
                lastOpenedAt
            )
        }

        override suspend fun updateAttachmentLastOpened(attachmentKey: String, lastOpenedAt: Long) {
            delegate.updateAttachmentLastOpened(attachmentKey, lastOpenedAt)
        }

        override suspend fun clearAttachmentCache(attachmentKey: String) {
            delegate.clearAttachmentCache(attachmentKey)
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
            updateIdentityCalls++
            beforeUpdateIdentityMatch?.invoke(updateIdentityCalls)
            return delegate.updateAttachmentCacheIfIdentityMatches(
                attachmentKey = attachmentKey,
                localCachePath = localCachePath,
                remoteETag = remoteETag,
                cachedSizeBytes = cachedSizeBytes,
                lastOpenedAt = lastOpenedAt,
                expectedVersion = expectedVersion,
                expectedFilename = expectedFilename,
                expectedMd5 = expectedMd5
            )
        }

        override suspend fun clearAttachmentCacheIfPathMatches(
            attachmentKey: String,
            expectedPath: String
        ): Int {
            clearIfPathMatchesCalls++
            val rows = delegate.clearAttachmentCacheIfPathMatches(attachmentKey, expectedPath)
            clearIfPathMatchesResult = rows
            return rows
        }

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

    /**
     * Fixed-chunk stream that records every read entry (before returning bytes) and the close
     * event; the budget tests observe `remainingBytes` and the unique staged `.part` length there.
     */
    private class ObservingChunkedStream(
        private val bytes: ByteArray,
        private val chunkSize: Int,
        private val onBeforeRead: (call: Int) -> Unit,
        private val onClose: () -> Unit
    ) : InputStream() {

        var readCalls: Int = 0
            private set
        var bytesRead: Long = 0L
            private set
        private var position: Int = 0

        override fun read(): Int {
            if (position >= bytes.size) return -1
            val value = bytes[position++].toInt() and 0xFF
            bytesRead += 1L
            return value
        }

        override fun read(b: ByteArray, off: Int, len: Int): Int {
            if (len == 0) return 0
            readCalls++
            onBeforeRead(readCalls)
            if (position >= bytes.size) return -1
            val count = minOf(len, chunkSize, bytes.size - position)
            System.arraycopy(bytes, position, b, off, count)
            position += count
            bytesRead += count.toLong()
            return count
        }

        override fun close() {
            onClose()
            super.close()
        }
    }

    /**
     * Stream that appends one extra byte to the staged `.part` file at the moment it reports EOF
     * (`read` returns -1), so the copy ends up one byte longer than the reserved stream bytes.
     */
    private class EofAppendingStream(
        private val bytes: ByteArray,
        private val onEof: () -> Unit
    ) : InputStream() {

        private var position: Int = 0
        private var eofHandled: Boolean = false

        override fun read(): Int {
            if (position < bytes.size) return bytes[position++].toInt() and 0xFF
            handleEofOnce()
            return -1
        }

        override fun read(b: ByteArray, off: Int, len: Int): Int {
            if (len == 0) return 0
            if (position >= bytes.size) {
                handleEofOnce()
                return -1
            }
            val count = minOf(len, bytes.size - position)
            System.arraycopy(bytes, position, b, off, count)
            position += count
            return count
        }

        private fun handleEofOnce() {
            if (!eofHandled) {
                eofHandled = true
                onEof()
            }
        }
    }
}
