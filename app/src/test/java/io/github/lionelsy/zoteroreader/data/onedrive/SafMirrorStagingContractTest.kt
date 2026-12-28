package io.github.lionelsy.zoteroreader.data.onedrive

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
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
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
import java.util.UUID
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

/**
 * Quality backlog onedrive-3, SAF wiring half. The SAF staging decision is judged by
 * [decideMirrorStage] and [OneDriveFileManager.stageMirrorCopy] (executed for real in
 * [SafMirrorStagingTest]); this class drives the SAF resolver through an injected
 * [SafMirrorDocumentAccess] so the JVM can observe that a copy is decided before staging,
 * a refused copy never replaces or creates cache bytes, and contradictions map to the typed
 * local-folder failure.
 *
 * The old path copied the local file into a `.part` and moved it over whatever `pdf_cache/<KEY>/`
 * already held, checking only that the copy was non-empty. A copy downloaded from OneDrive (for
 * example the one "重新下载" had just repaired) was replaced by a stale or truncated local file.
 */
class SafMirrorStagingContractTest {

    private val strings = ResourceFileAppStrings()

    @get:Rule
    val tempFolder = TemporaryFolder()

    private lateinit var cacheDir: File
    private lateinit var metadata: FakeAttachmentCacheMetadataStore
    private lateinit var manager: OneDriveFileManager

    private val freshBytes = "%PDF-1.7 fresh local document".toByteArray()
    private val cachedBytes = "%PDF-1.7 app-private cached copy".toByteArray()
    private val safDocumentLastModified = 1_700_000_000_000L

    @Before
    fun setUp() {
        cacheDir = tempFolder.newFolder("pdf_cache")
        metadata = FakeAttachmentCacheMetadataStore()
        val prefs = AppPreferences.createForTesting(strings = strings).apply {
            localStorageMirrorPath = "content://test/tree/root"
        }
        manager = OneDriveFileManager(
            cacheRootDir = cacheDir,
            metadataStore = metadata,
            prefs = prefs,
            authService = FakeOneDriveAuthService(),
            strings = strings
        )
    }

    private fun fakeAccess(
        bytes: ByteArray = freshBytes,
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
                sizeBytes = bytes.size.toLong(),
                lastModified = 1_700_000_000_000L
            )
        }

        override fun openStream(treeUriString: String, document: SafMirrorDocument): InputStream {
            onOpen()
            return ByteArrayInputStream(bytes)
        }
    }

    private fun md5Of(bytes: ByteArray): String {
        val file = tempFolder.newFile("ref-${UUID.randomUUID()}.pdf").apply { writeBytes(bytes) }
        return OneDriveFileManager.computeFileMd5Hex(file)
    }

    private fun cachedFilesUnderCacheDir(): List<String> =
        cacheDir.walkTopDown()
            .filter { it.isFile }
            .map { it.relativeTo(cacheDir).invariantSeparatorsPath }
            .sorted()
            .toList()

    @Test
    fun safPathDecidesBeforeStagingAndNeverSwapsACopyItDidNotJudge() = runBlocking {
        // The app-private copy was downloaded from OneDrive (remote eTag) and Zotero records no
        // checksum for the attachment: decideMirrorStage must keep it before any stream is opened.
        val cached = metadata.seedCachedCopy(cacheDir, "KEY00001", openedAt = 1_000L)
        cached.writeBytes(cachedBytes)
        var opens = 0
        var selects = 0
        manager.safDocumentAccess = fakeAccess(
            bytes = freshBytes,
            onOpen = { opens++ },
            onSelect = { selects++ }
        )

        val result = manager.ensureLocalMirrorForPrefetch(
            pdfAttachment("KEY00001"),
            protectedAttachmentKeys = emptySet()
        )

        val resolved = result.getOrElse { throw AssertionError("expected the cached copy: $it") }
        assertEquals("the SAF document is selected once", 1, selects)
        assertEquals(
            "decideMirrorStage must refuse before stageMirrorCopy opens the document",
            0,
            opens
        )
        assertEquals(
            "the app-private copy is returned untouched",
            cached.absolutePath,
            resolved.absolutePath
        )
        assertTrue(cached.readBytes().contentEquals(cachedBytes))
        assertEquals(
            "nothing was staged or left behind in the cache",
            listOf("KEY00001/Paper.pdf"),
            cachedFilesUnderCacheDir()
        )
    }

    @Test
    fun aMismatchingSafCopyBecomesATypedLocalFolderFailureAndCommitsNothing() = runBlocking {
        val expectedMd5 = md5Of(cachedBytes)
        val attachment = pdfAttachment("KEY00001").copy(md5 = expectedMd5)
        metadata.putAttachment(attachment)
        var opens = 0
        manager.safDocumentAccess = fakeAccess(
            bytes = freshBytes,
            onOpen = { opens++ }
        )

        val result = manager.ensureLocalMirrorForPrefetch(
            attachment,
            protectedAttachmentKeys = emptySet()
        )

        val error = result.exceptionOrNull()
        assertTrue(
            "a copy contradicting Zotero's record must surface the typed local-folder failure, got $error",
            error is LocalMirrorCopyMismatchException
        )
        assertEquals(
            strings[R.string.data_onedrive_file_mirror_copy_mismatch_exception],
            error?.message
        )
        assertEquals("the staged stream was opened to be judged", 1, opens)
        assertFalse(
            "stageMirrorCopy must not move a mismatching .part to the target",
            File(cacheDir, "KEY00001/Paper.pdf").exists()
        )
        assertTrue(
            "a refused copy must not become cache state",
            cachedFilesUnderCacheDir().isEmpty()
        )
        assertNull(metadata.getAttachmentByKey("KEY00001")?.localCachePath)
    }

    @Test
    fun stageOutcomesMapToCommitSkipOrTypedMismatch() {
        assertEquals(SafMirrorStageAction.COMMIT, safMirrorStageOutcomeAction(MirrorStageOutcome.REPLACED))
        assertEquals(
            SafMirrorStageAction.SKIP,
            safMirrorStageOutcomeAction(MirrorStageOutcome.COPY_FAILED)
        )
        assertEquals(
            SafMirrorStageAction.SKIP,
            safMirrorStageOutcomeAction(MirrorStageOutcome.KEPT_EXISTING_COPY)
        )
        assertEquals(
            SafMirrorStageAction.THROW_COPY_MISMATCH,
            safMirrorStageOutcomeAction(MirrorStageOutcome.CHECKSUM_MISMATCH)
        )
    }

    @Test
    fun safPrefetchPublishesLocalCopyProgressAndConvergesToCachedOnSuccess() = runBlocking {
        manager.progressStateIntervalMs = 0L
        val attachment = pdfAttachment("KEY00001")
        metadata.putAttachment(attachment)
        var stateDuringOpen: DownloadState? = null
        manager.safDocumentAccess = fakeAccess(
            bytes = freshBytes,
            onOpen = { stateDuringOpen = manager.downloadStates.value["KEY00001"] }
        )

        val result = manager.ensureLocalMirrorForPrefetch(
            attachment,
            protectedAttachmentKeys = emptySet()
        )

        assertTrue("expected success, got ${result.exceptionOrNull()}", result.isSuccess)
        val downloading = stateDuringOpen as? DownloadState.Downloading
        assertTrue("SAF copy must publish Downloading while reading", downloading != null)
        assertTrue(downloading!!.isLocalCopy)
        assertEquals(freshBytes.size.toLong(), downloading.totalBytes)
        assertEquals(0L, downloading.bytesRead)
        val finalState = manager.downloadStates.value["KEY00001"]
        assertTrue("SAF copy must end Cached, got $finalState", finalState is DownloadState.Cached)
    }

    @Test
    fun safPrefetchPublishesLocalCopyProgressAndConvergesToIdleOnMismatch() = runBlocking {
        manager.progressStateIntervalMs = 0L
        val expectedMd5 = md5Of(cachedBytes)
        val attachment = pdfAttachment("KEY00001").copy(md5 = expectedMd5)
        metadata.putAttachment(attachment)
        var stateDuringOpen: DownloadState? = null
        manager.safDocumentAccess = fakeAccess(
            bytes = freshBytes,
            onOpen = { stateDuringOpen = manager.downloadStates.value["KEY00001"] }
        )

        val result = manager.ensureLocalMirrorForPrefetch(
            attachment,
            protectedAttachmentKeys = emptySet()
        )

        assertTrue(
            "expected the typed mismatch failure, got ${result.exceptionOrNull()}",
            result.exceptionOrNull() is LocalMirrorCopyMismatchException
        )
        val downloading = stateDuringOpen as? DownloadState.Downloading
        assertTrue("SAF copy must publish Downloading while reading", downloading != null)
        assertTrue(downloading!!.isLocalCopy)
        assertEquals(freshBytes.size.toLong(), downloading.totalBytes)
        assertNull("a mismatching SAF copy must converge to Idle", manager.downloadStates.value["KEY00001"])
    }

    @Test
    fun cancellingTheCallerJobDuringTheSafMetadataCommitKeepsTheCommittedCopy() =
        runBlocking {
            val key = "KEY00001"
            val attachment = pdfAttachment(key)
            metadata.putAttachment(attachment)
            manager.progressStateIntervalMs = 0L
            manager.safDocumentAccess = fakeAccess(bytes = freshBytes)
            val reached = CountDownLatch(1)
            val release = CountDownLatch(1)
            manager.onDownloadCommitCheckpoint = { checkpoint ->
                if (checkpoint == DownloadCommitCheckpoint.CACHE_POINTER_WRITTEN) {
                    reached.countDown()
                    release.await(5, TimeUnit.SECONDS)
                }
            }
            val outcome = CompletableDeferred<Result<File>>()
            val job = launch(Dispatchers.IO) {
                val result: Result<File> = try {
                    manager.ensureLocalMirrorAttachment(attachment)
                } catch (ce: CancellationException) {
                    Result.failure(ce)
                }
                outcome.complete(result)
            }
            try {
                assertTrue(
                    "the SAF resolver did not reach the metadata commit window",
                    reached.await(5, TimeUnit.SECONDS)
                )
                job.cancel()
            } finally {
                release.countDown()
            }
            withTimeout(5_000L) { job.join() }
            manager.onDownloadCommitCheckpoint = null

            val result = outcome.await()
            val target = File(File(cacheDir, key), "Paper.pdf")
            assertTrue("a cancelled SAF open must fail instead of opening", result.isFailure)
            assertTrue(
                "a cancelled SAF open reports a cancellation: ${result.exceptionOrNull()}",
                result.exceptionOrNull() is CancellationException
            )
            assertTrue("an ordinary cancel must keep the committed copy: $target", target.exists())
            assertTrue(
                "the committed copy must keep its bytes",
                target.readBytes().contentEquals(freshBytes)
            )
            assertEquals(
                "the committed cache pointer must be kept",
                target.absolutePath,
                metadata.getAttachmentByKey(key)?.localCachePath
            )
            val state = manager.downloadStates.value[key]
            assertNull("no Cached state may be published for a cancelled open, got $state", state)
        }

    /** Seeds an already-fresh SAF cache copy and its matching row, returning the cached file. */
    private fun seedAlreadyFreshSafCopy(key: String): File {
        val target = File(File(cacheDir, key).apply { mkdirs() }, "Paper.pdf").canonicalFile
        target.writeBytes(cachedBytes)
        assertTrue(
            "test setup must stamp the cached copy's mtime",
            target.setLastModified(safDocumentLastModified + 60_000L)
        )
        metadata.putAttachment(
            pdfAttachment(key).copy(
                localCachePath = target.absolutePath,
                remoteETag = "$SAF_ETAG_PREFIX$safDocumentLastModified:${cachedBytes.size}",
                cachedSizeBytes = cachedBytes.size.toLong(),
                lastOpenedAt = 1_000L
            )
        )
        return target
    }

    /**
     * Runs one SAF resolver call that pauses at the metadata commit checkpoint, invokes [cancel]
     * while it is paused there, and returns the resolver's outcome.
     */
    private suspend fun CoroutineScope.cancelAtTheSafMetadataCommit(
        attachment: AttachmentEntity,
        cancel: (Job) -> Unit
    ): Result<File> {
        manager.progressStateIntervalMs = 0L
        val reached = CountDownLatch(1)
        val release = CountDownLatch(1)
        manager.onDownloadCommitCheckpoint = { checkpoint ->
            if (checkpoint == DownloadCommitCheckpoint.CACHE_POINTER_WRITTEN) {
                reached.countDown()
                release.await(5, TimeUnit.SECONDS)
            }
        }
        val outcome = CompletableDeferred<Result<File>>()
        val job = launch(Dispatchers.IO) {
            val result: Result<File> = try {
                manager.ensureLocalMirrorAttachment(attachment)
            } catch (ce: CancellationException) {
                Result.failure(ce)
            }
            outcome.complete(result)
        }
        try {
            try {
                assertTrue(
                    "the SAF resolver did not reach the metadata commit window",
                    reached.await(5, TimeUnit.SECONDS)
                )
                cancel(job)
            } finally {
                release.countDown()
            }
            withTimeout(5_000L) { job.join() }
            return outcome.await()
        } finally {
            manager.onDownloadCommitCheckpoint = null
        }
    }

    @Test
    fun cancellingAfterTheSafMetadataCommitKeepsAnAlreadyFreshCachedCopy() = runBlocking {
        val key = "KEY00001"
        val attachment = pdfAttachment(key)
        val target = seedAlreadyFreshSafCopy(key)
        var opens = 0
        manager.safDocumentAccess = fakeAccess(bytes = cachedBytes, onOpen = { opens++ })

        val result = cancelAtTheSafMetadataCommit(attachment) { _ -> manager.cancelDownload(key) }

        assertTrue("a cancelled SAF open must fail instead of opening", result.isFailure)
        assertTrue(
            "a cancelled SAF open reports a cancellation: ${result.exceptionOrNull()}",
            result.exceptionOrNull() is CancellationException
        )
        assertTrue("an already-fresh cached copy must survive a cancel: $target", target.exists())
        assertTrue(
            "the surviving cached copy must keep its bytes",
            target.readBytes().contentEquals(cachedBytes)
        )
        assertEquals(
            "the already-fresh cache pointer must be kept",
            target.absolutePath,
            metadata.getAttachmentByKey(key)?.localCachePath
        )
        assertNull(
            "no Cached state may be published for a cancelled open",
            manager.downloadStates.value[key]
        )
        assertEquals("the SAF stream must not be opened for an already-fresh copy", 0, opens)
        assertEquals(
            "nothing else may be left in the cache",
            listOf("$key/Paper.pdf"),
            cachedFilesUnderCacheDir()
        )
    }

    @Test
    fun cancellingTheCallerJobAfterTheSafMetadataCommitKeepsAnAlreadyFreshCachedCopy() = runBlocking {
        val key = "KEY00001"
        val attachment = pdfAttachment(key)
        val target = seedAlreadyFreshSafCopy(key)
        var opens = 0
        manager.safDocumentAccess = fakeAccess(bytes = cachedBytes, onOpen = { opens++ })

        val result = cancelAtTheSafMetadataCommit(attachment) { job -> job.cancel() }

        assertTrue("a cancelled SAF open must fail instead of opening", result.isFailure)
        assertTrue(
            "a cancelled SAF open reports a cancellation: ${result.exceptionOrNull()}",
            result.exceptionOrNull() is CancellationException
        )
        assertTrue("an already-fresh cached copy must survive a cancel: $target", target.exists())
        assertTrue(
            "the surviving cached copy must keep its bytes",
            target.readBytes().contentEquals(cachedBytes)
        )
        assertEquals(
            "the already-fresh cache pointer must be kept",
            target.absolutePath,
            metadata.getAttachmentByKey(key)?.localCachePath
        )
        assertNull(
            "no Cached state may be published for a cancelled open",
            manager.downloadStates.value[key]
        )
        assertEquals("the SAF stream must not be opened for an already-fresh copy", 0, opens)
        assertEquals(
            "nothing else may be left in the cache",
            listOf("$key/Paper.pdf"),
            cachedFilesUnderCacheDir()
        )
    }

    @Test
    fun cancellingAStagedSafCopyAfterTheMetadataCommitKeepsTheCommittedCopy() = runBlocking {
        val key = "KEY00001"
        val attachment = pdfAttachment(key)
        metadata.putAttachment(attachment)
        var opens = 0
        manager.safDocumentAccess = fakeAccess(bytes = freshBytes, onOpen = { opens++ })

        val result = cancelAtTheSafMetadataCommit(attachment) { _ -> manager.cancelDownload(key) }

        val target = File(File(cacheDir, key), "Paper.pdf").canonicalFile
        assertTrue("a cancelled SAF open must fail instead of opening", result.isFailure)
        assertTrue(
            "a cancelled SAF open reports a cancellation: ${result.exceptionOrNull()}",
            result.exceptionOrNull() is CancellationException
        )
        assertEquals("the local document must have been staged before the commit", 1, opens)
        assertTrue("an ordinary cancel must keep the committed copy: $target", target.exists())
        assertTrue(
            "the committed copy must keep its bytes",
            target.readBytes().contentEquals(freshBytes)
        )
        assertEquals(
            "the committed cache pointer must be kept",
            target.absolutePath,
            metadata.getAttachmentByKey(key)?.localCachePath
        )
        assertNull(
            "no Cached state may be published for a cancelled open",
            manager.downloadStates.value[key]
        )
        assertEquals(
            "the committed copy is the only cache file left",
            listOf("$key/Paper.pdf"),
            cachedFilesUnderCacheDir()
        )
    }

    @Test
    fun cacheWipeDuringTheSafMetadataCommitDiscardsTheCommittedCopyAndPointer() = runBlocking {
        val key = "KEY00001"
        val attachment = pdfAttachment(key)
        metadata.putAttachment(attachment)
        var opens = 0
        manager.safDocumentAccess = fakeAccess(bytes = freshBytes, onOpen = { opens++ })

        val result = cancelAtTheSafMetadataCommit(attachment) { _ -> manager.cancelAllDownloads() }

        val target = File(File(cacheDir, key), "Paper.pdf").canonicalFile
        assertTrue("a cache-wiped SAF open must fail instead of opening", result.isFailure)
        assertTrue(
            "a cache-wiped SAF open reports a cancellation: ${result.exceptionOrNull()}",
            result.exceptionOrNull() is CancellationException
        )
        assertEquals("the local document must have been staged before the commit", 1, opens)
        assertFalse("a cache wipe must discard the committed copy: $target", target.exists())
        assertNull(
            "a cache wipe must clear the committed cache pointer",
            metadata.getAttachmentByKey(key)?.localCachePath
        )
        assertNull(
            "no Cached state may survive a cache-wiped open",
            manager.downloadStates.value[key]
        )
        assertTrue(
            "no staged file may remain after a cache wipe: ${cachedFilesUnderCacheDir()}",
            cachedFilesUnderCacheDir().isEmpty()
        )
    }
}
