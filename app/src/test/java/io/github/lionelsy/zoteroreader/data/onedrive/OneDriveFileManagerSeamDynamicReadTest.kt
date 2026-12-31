package io.github.lionelsy.zoteroreader.data.onedrive

import io.github.lionelsy.zoteroreader.ResourceFileAppStrings
import io.github.lionelsy.zoteroreader.data.db.AttachmentEntity
import io.github.lionelsy.zoteroreader.data.prefs.AppPreferences
import io.github.lionelsy.zoteroreader.domain.DownloadState
import io.github.lionelsy.zoteroreader.domain.NoteImageLocalSource
import io.github.lionelsy.zoteroreader.domain.NoteImageLocalSourceResult
import kotlin.coroutines.CoroutineContext
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import okhttp3.mockwebserver.MockWebServer
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.ByteArrayInputStream
import java.io.File
import java.io.InputStream
import java.util.concurrent.atomic.AtomicInteger

/**
 * Behaviour guard for the test seams of [OneDriveFileManager]. Each seam is assigned after the
 * manager has been constructed and must take effect on the very next call on that same instance:
 * IO dispatcher, SAF document access, progress interval, cache limit and commit checkpoint.
 */
class OneDriveFileManagerSeamDynamicReadTest {

    private val strings = ResourceFileAppStrings()

    @get:Rule
    val tempFolder = TemporaryFolder()

    private lateinit var server: MockWebServer
    private lateinit var cacheDir: File
    private lateinit var metadata: FakeAttachmentCacheMetadataStore
    private lateinit var prefs: AppPreferences
    private lateinit var manager: OneDriveFileManager

    @Before
    fun setUp() {
        server = MockWebServer().apply { start() }
        cacheDir = tempFolder.newFolder("pdf_cache")
        prefs = AppPreferences.createForTesting(strings = strings).apply {
            oneDriveBasePath = "Zotero/storage"
        }
        metadata = FakeAttachmentCacheMetadataStore()
        PdfCacheEvictor.resetPostCommitCoalescingForTests()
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
        manager.onDownloadCommitCheckpoint = null
        metadata.attachments.keys.forEach { key -> manager.cancelDownload(key) }
        server.shutdown()
    }

    /** Queues dispatched work instead of running it, so the test can see which dispatcher got it. */
    private class DeferredDispatcher : CoroutineDispatcher() {
        private val queue = ArrayDeque<Runnable>()

        var dispatched: Int = 0
            private set

        override fun dispatch(context: CoroutineContext, block: Runnable) {
            dispatched++
            queue.addLast(block)
        }

        fun runAll() {
            while (true) {
                val next = queue.removeFirstOrNull() ?: break
                next.run()
            }
        }
    }

    @Test
    fun postConstructionIoDispatcherIsUsedByEveryIoEntryPoint() = runBlocking {
        val first = DeferredDispatcher()
        val second = DeferredDispatcher()
        manager.ioDispatcher = first

        val sweep = launch(start = CoroutineStart.UNDISPATCHED) { manager.sweepOrphanPartFiles() }
        assertEquals("the sweep must run on the dispatcher assigned after construction", 1, first.dispatched)
        first.runAll()
        withTimeout(5_000L) { sweep.join() }

        val firstCount = first.dispatched
        manager.ioDispatcher = second
        val clear = launch(start = CoroutineStart.UNDISPATCHED) {
            manager.clearUnverifiedLocalCopiesWithReport()
        }
        assertTrue(
            "the clear must run on the reassigned dispatcher",
            second.dispatched >= 1
        )
        assertEquals(
            "the replaced dispatcher must not receive any further work",
            firstCount,
            first.dispatched
        )
        second.runAll()
        withTimeout(5_000L) { clear.join() }
    }

    @Test
    fun postConstructionSafDocumentAccessIsConsultedByMirrorImageResolution() = runBlocking {
        val key = "IMGKEY01"
        prefs.localStorageMirrorPath = "content://test/tree/root"
        val attachment = imageAttachment(key)
        metadata.putAttachment(attachment)
        val selects = AtomicInteger()
        manager.safDocumentAccess = object : SafMirrorDocumentAccess {
            override val isAvailable: Boolean = true

            override suspend fun selectDocument(
                safeKey: String,
                attachment: AttachmentEntity,
                treeUriString: String,
                operation: ActiveOperation?
            ): SafMirrorDocument? {
                selects.incrementAndGet()
                return null
            }

            override fun openStream(treeUriString: String, document: SafMirrorDocument): InputStream =
                throw UnsupportedOperationException("no document was selected")
        }

        val result = manager.readMirrorImage(attachment, key, 1024L)

        assertEquals("the access installed after construction must select the document", 1, selects.get())
        assertEquals(
            "a null selection is Missing, not the default access's SAF_UNAVAILABLE",
            NoteImageLocalSourceResult.Missing(NoteImageLocalSource.SAF_MIRROR),
            result
        )
    }

    @Test
    fun changingProgressIntervalOnTheSameManagerTakesEffectOnTheNextStagingCall() = runBlocking {
        val key = "KEY00001"
        val keyDir = File(cacheDir, key).apply { mkdirs() }
        val target = File(keyDir, "Paper.pdf")

        manager.progressStateIntervalMs = 60_000L
        val firstBytes = ByteArray(48 * 1024) { 'A'.code.toByte() }
        val firstObserved = mutableListOf<DownloadState?>()
        val firstOutcome = stageMirrorCopy(
            key = key,
            keyDir = keyDir,
            stream = {
                observingStream(firstBytes, 16 * 1024) {
                    firstObserved += manager.downloadStates.value[key]
                }
            },
            target = target,
            announcedBytes = firstBytes.size.toLong()
        )
        assertEquals(MirrorStageOutcome.REPLACED, firstOutcome)
        val firstDownloads = firstObserved.filterIsInstance<DownloadState.Downloading>()
        assertTrue("local-copy progress must be published", firstDownloads.isNotEmpty())
        assertTrue("local-copy progress frames must carry isLocalCopy", firstDownloads.all { it.isLocalCopy })
        assertTrue(
            "a wide progress interval must publish no intermediate chunk, got ${firstDownloads.map { it.bytesRead }}",
            firstDownloads.none { it.bytesRead > 0L && it.bytesRead < firstBytes.size.toLong() }
        )
        assertTrue("the first staging must end Cached", manager.downloadStates.value[key] is DownloadState.Cached)

        manager.progressStateIntervalMs = 0L
        val secondBytes = ByteArray(48 * 1024) { 'B'.code.toByte() }
        val secondObserved = mutableListOf<DownloadState?>()
        val secondOutcome = stageMirrorCopy(
            key = key,
            keyDir = keyDir,
            stream = {
                observingStream(secondBytes, 16 * 1024) {
                    secondObserved += manager.downloadStates.value[key]
                }
            },
            target = target,
            announcedBytes = secondBytes.size.toLong()
        )
        assertEquals(MirrorStageOutcome.REPLACED, secondOutcome)
        val secondDownloads = secondObserved.filterIsInstance<DownloadState.Downloading>()
        assertTrue("local-copy progress must be published", secondDownloads.isNotEmpty())
        assertTrue("local-copy progress frames must carry isLocalCopy", secondDownloads.all { it.isLocalCopy })
        assertTrue(
            "an open progress interval must publish intermediate chunks, got ${secondDownloads.map { it.bytesRead }}",
            secondDownloads.any { it.bytesRead > 0L && it.bytesRead < secondBytes.size.toLong() }
        )
        assertTrue("the second staging must end Cached", manager.downloadStates.value[key] is DownloadState.Cached)
    }

    @Test
    fun reassignedCacheLimitProviderControlsPostCommitEvictionOnTheSameManager() = runBlocking {
        val idleFile = metadata.seedCachedCopy(cacheDir, key = "IDLE00001", openedAt = 1L, bytes = 100)
        metadata.putAttachment(pdfAttachment("NEW00001"))
        metadata.putAttachment(pdfAttachment("NEW00002"))

        manager.cacheLimitProvider = { Long.MAX_VALUE }
        server.enqueuePdfDownload(1)
        val first = manager.ensureCachedAttachment(pdfAttachment("NEW00001"))
        assertTrue("the first download must succeed: ${first.exceptionOrNull()}", first.isSuccess)
        assertTrue("a huge cache limit must keep the idle copy", idleFile.exists())

        PdfCacheEvictor.resetPostCommitCoalescingForTests()
        manager.cacheLimitProvider = { 1L }
        server.enqueuePdfDownload(2)
        val second = manager.ensureCachedAttachment(pdfAttachment("NEW00002"))
        assertTrue("the second download must succeed: ${second.exceptionOrNull()}", second.isSuccess)
        assertFalse("the reassigned limit must evict the idle copy", idleFile.exists())
        assertTrue(
            "the freshly downloaded copy must stay on disk",
            File(File(cacheDir, "NEW00002"), "Paper.pdf").exists()
        )
        assertTrue(
            "the second download must publish Cached: ${manager.downloadStates.value["NEW00002"]}",
            manager.downloadStates.value["NEW00002"] is DownloadState.Cached
        )
    }

    @Test
    fun commitCheckpointInstalledAfterConstructionFiresAndClearingItStopsIt() = runBlocking {
        val firstKey = "KEY00001"
        val secondKey = "KEY00002"
        metadata.putAttachment(pdfAttachment(firstKey))
        metadata.putAttachment(pdfAttachment(secondKey))
        val seen = mutableListOf<DownloadCommitCheckpoint>()
        manager.onDownloadCommitCheckpoint = { checkpoint -> seen += checkpoint }

        server.enqueuePdfDownload(1)
        val first = manager.ensureCachedAttachment(pdfAttachment(firstKey))

        assertTrue("the first download must succeed: ${first.exceptionOrNull()}", first.isSuccess)
        assertTrue(
            "the installed callback must see FILE_REPLACED, got $seen",
            seen.contains(DownloadCommitCheckpoint.FILE_REPLACED)
        )
        assertTrue(
            "the installed callback must see CACHE_POINTER_WRITTEN, got $seen",
            seen.contains(DownloadCommitCheckpoint.CACHE_POINTER_WRITTEN)
        )

        seen.clear()
        manager.onDownloadCommitCheckpoint = null
        server.enqueuePdfDownload(2)
        val second = manager.ensureCachedAttachment(pdfAttachment(secondKey))

        assertTrue("the second download must succeed: ${second.exceptionOrNull()}", second.isSuccess)
        assertTrue("clearing the callback must stop every checkpoint, got $seen", seen.isEmpty())
    }

    private suspend fun stageMirrorCopy(
        key: String,
        keyDir: File,
        stream: () -> InputStream,
        target: File,
        announcedBytes: Long
    ): MirrorStageOutcome = manager.stageMirrorCopy(
        openStream = stream,
        partFile = File(keyDir, "Paper.pdf.abcdef12.part"),
        targetFile = target,
        announcedBytes = announcedBytes,
        documentLastModified = 1_700_000_000_000L,
        expectedMd5 = null,
        hasExistingCopy = target.exists(),
        operation = ActiveOperation(key),
        safeKey = key
    )

    private fun observingStream(
        bytes: ByteArray,
        chunkSize: Int,
        onBeforeRead: () -> Unit
    ): InputStream = object : InputStream() {
        private val source = ByteArrayInputStream(bytes)

        override fun read(): Int = source.read()

        override fun read(b: ByteArray, off: Int, len: Int): Int {
            onBeforeRead()
            if (source.available() == 0) return -1
            val count = minOf(len, chunkSize, source.available())
            return source.read(b, off, count)
        }
    }

    private fun imageAttachment(key: String, filename: String = "diagram.png"): AttachmentEntity =
        AttachmentEntity(
            key = key,
            parentItemKey = "ITEM0001",
            filename = filename,
            contentType = "image/png"
        )
}
