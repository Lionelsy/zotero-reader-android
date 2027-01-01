package io.github.lionelsy.zoteroreader.data.onedrive

import io.github.lionelsy.zoteroreader.ResourceFileAppStrings
import io.github.lionelsy.zoteroreader.data.prefs.AppPreferences
import io.github.lionelsy.zoteroreader.domain.DownloadState
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.Job
import kotlinx.coroutines.async
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withTimeout
import okhttp3.mockwebserver.MockWebServer
import org.junit.After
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
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

/**
 * Interleaving guards for [OneDriveFileManager]'s operation lock and idle waits: an unmatched
 * scoped cancel touches nothing, a clear that starts while a download is paused at its commit
 * window neither deadlocks nor admits new work, and idle waits report a timeout as false without
 * clearing the running state.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class OneDriveOperationLockInterleavingTest {

    private val strings = ResourceFileAppStrings()

    @get:Rule
    val tempFolder = TemporaryFolder()

    private lateinit var server: MockWebServer
    private lateinit var cacheDir: File
    private lateinit var metadata: FakeAttachmentCacheMetadataStore
    private lateinit var manager: OneDriveFileManager

    @Before
    fun setUp() {
        server = MockWebServer().apply { start() }
        cacheDir = tempFolder.newFolder("pdf_cache")
        val prefs = AppPreferences.createForTesting(strings = strings).apply {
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
        runBlocking { manager.awaitDownloadsIdle(5_000L) }
        server.shutdown()
    }

    private suspend fun captureOutcome(block: suspend () -> Result<File>): Result<File> =
        try {
            block()
        } catch (ce: CancellationException) {
            Result.failure(ce)
        }

    private fun CoroutineScope.startDownload(
        key: String,
        outcome: CompletableDeferred<Result<File>>
    ): Job = launch(Dispatchers.IO) {
        outcome.complete(captureOutcome { manager.ensureCachedAttachment(pdfAttachment(key)) })
    }

    @Test
    fun unmatchedScopedCancelReturnsFalseWithoutTouchingActiveState() = runBlocking {
        val key = "LOCK0001"
        metadata.putAttachment(pdfAttachment(key))
        assertFalse(
            "a key with no operation cannot be cancelled",
            manager.cancelOperation(key, Job())
        )

        server.enqueuePdfDownload(1)
        val reached = CountDownLatch(1)
        val release = CountDownLatch(1)
        manager.onDownloadCommitCheckpoint = { checkpoint ->
            if (checkpoint == DownloadCommitCheckpoint.FILE_REPLACED) {
                reached.countDown()
                release.await(10, TimeUnit.SECONDS)
            }
        }
        val outcome = CompletableDeferred<Result<File>>()
        val job = startDownload(key, outcome)
        try {
            assertTrue("download did not reach the commit window", reached.await(5, TimeUnit.SECONDS))
            val before = manager.downloadStates.value[key]
            assertTrue(
                "the paused download must show Downloading, was $before",
                before is DownloadState.Downloading
            )

            assertFalse(
                "an unrelated job must not cancel the running operation",
                manager.cancelOperation(key, Job())
            )
            assertEquals(
                "an unmatched cancel must not touch the active state",
                before,
                manager.downloadStates.value[key]
            )

            manager.publishDetachedFailure(key, IOException("late"))
            assertEquals(
                "an in-flight operation owns its card",
                before,
                manager.downloadStates.value[key]
            )
        } finally {
            manager.onDownloadCommitCheckpoint = null
            release.countDown()
        }

        withTimeout(15_000L) { job.join() }
        val result = outcome.await()
        assertTrue("the download must complete after release: ${result.exceptionOrNull()}", result.isSuccess)
        assertTrue("the finished operation must release the key", manager.awaitDownloadsIdle(5_000L))
        assertTrue(
            "the released download must publish Cached: ${manager.downloadStates.value[key]}",
            manager.downloadStates.value[key] is DownloadState.Cached
        )
    }

    @Test
    fun beginClearWhileDownloadPausedAtCommitCancelsAndBlocksNewRegistrationWithoutDeadlock() = runBlocking {
        val key1 = "CLEAR001"
        val key2 = "CLEAR002"
        val key3 = "CLEAR003"
        metadata.putAttachment(pdfAttachment(key1))
        metadata.putAttachment(pdfAttachment(key3))

        server.enqueuePdfDownload(1)
        val reached = CountDownLatch(1)
        val release = CountDownLatch(1)
        manager.onDownloadCommitCheckpoint = { checkpoint ->
            if (checkpoint == DownloadCommitCheckpoint.FILE_REPLACED) {
                reached.countDown()
                release.await(10, TimeUnit.SECONDS)
            }
        }
        val outcome = CompletableDeferred<Result<File>>()
        val job = startDownload(key1, outcome)
        try {
            assertTrue("download did not reach the commit window", reached.await(5, TimeUnit.SECONDS))
            manager.publishDetachedFailure(key1, IOException("late"))
            assertTrue(
                "the paused download must still own its card: ${manager.downloadStates.value[key1]}",
                manager.downloadStates.value[key1] is DownloadState.Downloading
            )

            val clearCall = async(Dispatchers.IO) { manager.beginClear() }
            withTimeout(2_000L) { clearCall.await() }

            val blocked = runCatching { manager.ensureCachedAttachment(pdfAttachment(key2)) }
            val rejected = blocked.exceptionOrNull() != null || blocked.getOrNull()?.isFailure == true
            assertTrue("a registration during a clear must not succeed", rejected)
            assertNull(
                "a rejected registration must publish no download state",
                manager.downloadStates.value[key2]
            )
            assertFalse(
                "a rejected registration must leave no cache directory",
                File(cacheDir, key2).exists()
            )
        } finally {
            manager.onDownloadCommitCheckpoint = null
            release.countDown()
        }

        withTimeout(15_000L) { job.join() }
        val firstResult = outcome.await()
        assertTrue("a wiped download must fail: ${firstResult.exceptionOrNull()}", firstResult.isFailure)
        assertFalse(
            "a wiped download must not end Cached: ${manager.downloadStates.value[key1]}",
            manager.downloadStates.value[key1] is DownloadState.Cached
        )
        assertTrue(
            "no .part file may remain after the wipe",
            cacheDir.walkTopDown().none { it.isFile && it.name.endsWith(".part", ignoreCase = true) }
        )
        assertTrue("the wiped operation must have exited", manager.awaitDownloadsIdle(5_000L))
        manager.endClear()

        server.enqueuePdfDownload(3)
        val third = manager.ensureCachedAttachment(pdfAttachment(key3))
        assertTrue("a download after endClear must succeed: ${third.exceptionOrNull()}", third.isSuccess)
        assertTrue(
            "the post-clear download must publish Cached: ${manager.downloadStates.value[key3]}",
            manager.downloadStates.value[key3] is DownloadState.Cached
        )
    }

    @Test
    fun awaitDownloadIdleAndAwaitDownloadsIdleTimeOutAsFalseWithoutClearingRunningState() = runTest {
        val key = "WAIT0001"
        metadata.putAttachment(pdfAttachment(key))
        server.enqueuePdfDownload(1)
        val reached = CountDownLatch(1)
        val release = CountDownLatch(1)
        manager.onDownloadCommitCheckpoint = { checkpoint ->
            if (checkpoint == DownloadCommitCheckpoint.FILE_REPLACED) {
                reached.countDown()
                release.await(10, TimeUnit.SECONDS)
            }
        }
        val outcome = CompletableDeferred<Result<File>>()
        val job = startDownload(key, outcome)
        val completed = CountDownLatch(1)
        job.invokeOnCompletion { completed.countDown() }
        try {
            assertTrue("download did not reach the commit window", reached.await(5, TimeUnit.SECONDS))

            val singleWait = async { manager.awaitDownloadIdle(key, 50L) }
            runCurrent()
            advanceTimeBy(50L)
            runCurrent()
            assertFalse("awaitDownloadIdle must report a timeout as false", singleWait.await())
            assertTrue(
                "a timed-out wait must keep the running state: ${manager.downloadStates.value[key]}",
                manager.downloadStates.value[key] is DownloadState.Downloading
            )

            val allWait = async { manager.awaitDownloadsIdle(50L) }
            runCurrent()
            advanceTimeBy(50L)
            runCurrent()
            assertFalse("awaitDownloadsIdle must report a timeout as false", allWait.await())
            assertTrue(
                "a timed-out wait must keep the running state: ${manager.downloadStates.value[key]}",
                manager.downloadStates.value[key] is DownloadState.Downloading
            )
        } finally {
            manager.onDownloadCommitCheckpoint = null
            release.countDown()
        }

        assertTrue("the download must finish after release", completed.await(10, TimeUnit.SECONDS))
        job.join()
        val result = outcome.await()
        assertTrue("the download must succeed: ${result.exceptionOrNull()}", result.isSuccess)
        assertTrue("the finished operation must release the key", manager.awaitDownloadsIdle(5_000L))
        assertTrue(
            "the completed download must publish Cached: ${manager.downloadStates.value[key]}",
            manager.downloadStates.value[key] is DownloadState.Cached
        )
    }
}
