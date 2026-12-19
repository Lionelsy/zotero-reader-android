package io.github.lionelsy.zoteroreader.ui

import io.github.lionelsy.zoteroreader.data.db.AttachmentEntity
import io.github.lionelsy.zoteroreader.data.onedrive.DownloadQuiescer
import io.github.lionelsy.zoteroreader.data.onedrive.ScopedDownloadCanceller
import io.github.lionelsy.zoteroreader.domain.DownloadState
import io.github.lionelsy.zoteroreader.domain.OneDriveFileService
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/**
 * Scoped download cancellation and offline-truth refresh helpers used by [MainViewModel]: only
 * the operation owned by the cancelled task is stopped, and the offline badge is refreshed once
 * after that download has actually stopped.
 */
class DownloadCancelRefreshTest {

    private class RecordingCancelService : OneDriveFileService, ScopedDownloadCanceller {
        override val downloadStates: StateFlow<Map<String, DownloadState>> =
            MutableStateFlow<Map<String, DownloadState>>(emptyMap())

        val events = mutableListOf<String>()
        val cancelOperationJobs = mutableListOf<Job>()

        override suspend fun ensureCachedAttachment(attachment: AttachmentEntity): Result<File> =
            Result.failure(UnsupportedOperationException("not used"))

        override suspend fun redownloadAttachment(attachment: AttachmentEntity): Result<File> =
            Result.failure(UnsupportedOperationException("not used"))

        override fun cancelDownload(attachmentKey: String) {
            events += "cancelDownload:$attachmentKey"
        }

        override fun cancelOperation(attachmentKey: String, ownerJob: Job): Boolean {
            events += "cancelOperation:$attachmentKey"
            cancelOperationJobs += ownerJob
            return true
        }

        override fun cancelActiveDownload(attachmentKey: String): Boolean {
            events += "cancelActiveDownload:$attachmentKey"
            return true
        }

        override fun cancelOperationsOwnedBy(ownerJob: Job): Int {
            events += "cancelOperationsOwnedBy"
            return 1
        }
    }

    private class PlainCancelService : OneDriveFileService {
        override val downloadStates: StateFlow<Map<String, DownloadState>> =
            MutableStateFlow<Map<String, DownloadState>>(emptyMap())

        val cancelDownloadCalls = mutableListOf<String>()

        override suspend fun ensureCachedAttachment(attachment: AttachmentEntity): Result<File> =
            Result.failure(UnsupportedOperationException("not used"))

        override suspend fun redownloadAttachment(attachment: AttachmentEntity): Result<File> =
            Result.failure(UnsupportedOperationException("not used"))

        override fun cancelDownload(attachmentKey: String) {
            cancelDownloadCalls += attachmentKey
        }
    }

    private class GatedQuiescer : DownloadQuiescer {
        val awaitCalls = mutableListOf<Pair<String, Long>>()
        val release = CompletableDeferred<Boolean>()

        override fun beginClear() = Unit
        override fun endClear() = Unit
        override fun cancelAllDownloads() = Unit
        override suspend fun cancelAllDownloadsAndAwait(timeoutMillis: Long): Boolean = true

        override suspend fun awaitDownloadIdle(attachmentKey: String, timeoutMillis: Long): Boolean {
            awaitCalls += attachmentKey to timeoutMillis
            return release.await()
        }

        override fun activeOperationKeys(): List<String> = emptyList()
    }

    @Test
    fun cancelOwnedDownloadOperationWithOwnerJobUsesOnlyScopedCancel() {
        val service = RecordingCancelService()
        val ownerJob = Job()

        val cancelled = cancelOwnedDownloadOperation(service, "ATT1", ownerJob)

        assertTrue("a scoped hit reports true", cancelled)
        assertEquals(listOf("cancelOperation:ATT1"), service.events)
        assertEquals(listOf(ownerJob), service.cancelOperationJobs)
    }

    @Test
    fun cancelOwnedDownloadOperationWithoutOwnerJobCancelsOnlyTheActiveDownload() {
        val service = RecordingCancelService()

        val cancelled = cancelOwnedDownloadOperation(service, "ATT1", null)

        assertTrue("an active transfer hit reports true", cancelled)
        assertEquals(listOf("cancelActiveDownload:ATT1"), service.events)
    }

    @Test
    fun cancelOwnedDownloadOperationFallsBackToWholeKeyForNonScopedService() {
        val service = PlainCancelService()

        cancelOwnedDownloadOperation(service, "ATT1", Job())

        assertEquals(listOf("ATT1"), service.cancelDownloadCalls)
    }

    @Test
    fun refreshAfterDownloadStopsWaitsForOwnerJobThenRefreshesExactlyOnce() = runBlocking {
        val ownerJob = Job()
        var refreshes = 0
        val finished = CompletableDeferred<Unit>()
        val worker = launch {
            refreshOfflineTruthAfterDownloadStops(
                ownerJob = ownerJob,
                quiescer = null,
                attachmentKey = "KEY1",
                timeoutMillis = 5_000L
            ) { refreshes++ }
            finished.complete(Unit)
        }
        try {
            delay(150L)
            assertFalse("must not refresh before the owner job completes", finished.isCompleted)
            assertEquals("no refresh before the owner job completes", 0, refreshes)
        } finally {
            ownerJob.complete()
        }

        withTimeout(2_000L) { worker.join() }
        assertEquals("refresh exactly once after the owner job completes", 1, refreshes)
    }

    @Test
    fun refreshAfterDownloadStopsWaitsForQuiesceThenRefreshesExactlyOnce() = runBlocking {
        val quiescer = GatedQuiescer()
        var refreshes = 0
        val finished = CompletableDeferred<Unit>()
        val worker = launch {
            refreshOfflineTruthAfterDownloadStops(
                ownerJob = null,
                quiescer = quiescer,
                attachmentKey = "KEY2",
                timeoutMillis = 5_000L
            ) { refreshes++ }
            finished.complete(Unit)
        }
        try {
            delay(150L)
            assertFalse("must wait for the quiescer before refreshing", finished.isCompleted)
            assertEquals("no refresh before the download is idle", 0, refreshes)
            assertEquals(
                "must await idle for the attachment key and timeout",
                listOf("KEY2" to 5_000L),
                quiescer.awaitCalls
            )
        } finally {
            quiescer.release.complete(true)
        }

        withTimeout(2_000L) { worker.join() }
        assertEquals("refresh exactly once after the quiesce wait", 1, refreshes)
    }

    @Test
    fun refreshAfterDownloadStopsRefreshesOnceEvenWhenTheQuiesceWaitTimesOut() = runBlocking {
        val quiescer = GatedQuiescer()
        var refreshes = 0
        val worker = launch {
            refreshOfflineTruthAfterDownloadStops(
                ownerJob = null,
                quiescer = quiescer,
                attachmentKey = "KEY3",
                timeoutMillis = 150L
            ) { refreshes++ }
        }

        withTimeout(2_000L) { worker.join() }

        assertEquals("a timed-out quiesce wait still refreshes exactly once", 1, refreshes)
        assertEquals(
            "the wait must be bounded by the requested timeout",
            listOf("KEY3" to 150L),
            quiescer.awaitCalls
        )
    }
}
