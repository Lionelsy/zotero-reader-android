package io.github.lionelsy.zoteroreader.sync.transfer

import io.github.lionelsy.zoteroreader.data.db.AttachmentEntity
import io.github.lionelsy.zoteroreader.data.onedrive.DownloadCancelledException
import io.github.lionelsy.zoteroreader.data.onedrive.OneDriveAuthException
import io.github.lionelsy.zoteroreader.data.onedrive.pdfAttachment
import io.github.lionelsy.zoteroreader.domain.DownloadState
import io.github.lionelsy.zoteroreader.domain.OneDriveFileService
import io.github.lionelsy.zoteroreader.sync.MaintenanceGate
import java.io.File
import java.io.IOException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * H1-05 red-existing tests for late batch admission, shared waiters and retry generations
 * (DESIGN-B §5.2.2 `HealthLateBatchAdmissionTest`, 12 red).
 *
 * The whole file references only symbols already present at baseline `061136c`; it compiles
 * against the baseline and fails at runtime until the batch-closure fix lands.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class HealthLateBatchAdmissionTest {

    /**
     * Minimal [OneDriveFileService] for the coordinator fixture. Every test supplies an explicit
     * resolver, so this service is only a baseline-shaped collaborator for the constructor.
     */
    private class FakeService : OneDriveFileService {
        val keys = mutableListOf<String>()
        val cancelledKeys = mutableListOf<String>()
        var nextResult: CompletableDeferred<Result<File>>? = null

        override val downloadStates: StateFlow<Map<String, DownloadState>> =
            MutableStateFlow<Map<String, DownloadState>>(emptyMap())

        override suspend fun ensureCachedAttachment(attachment: AttachmentEntity): Result<File> {
            keys += attachment.key
            val gate = nextResult ?: CompletableDeferred(Result.success(defaultFile(attachment.key)))
            return gate.await()
        }

        override suspend fun redownloadAttachment(attachment: AttachmentEntity): Result<File> =
            ensureCachedAttachment(attachment)

        override fun cancelDownload(attachmentKey: String) {
            cancelledKeys += attachmentKey
        }

        private fun defaultFile(key: String): File = File("health-default-$key.pdf")
    }

    private class Harness(scope: CoroutineScope) {
        val gate = MaintenanceGate()
        var starts = 0
        var stops = 0
        val fakeService = FakeService()
        val tracker = ForegroundWorkTracker(
            startService = { starts++ },
            stopService = { stops++ }
        )
        val coordinator = PdfTransferCoordinator(
            scope = scope,
            fileServiceProvider = { fakeService },
            maintenanceGate = gate,
            workTracker = tracker
        )

        fun createBatch(batchId: String, deferFinalization: Boolean = false) {
            coordinator.createBatch(
                batchId = batchId,
                label = batchId,
                kind = TransferKind.TRANSLATION_BATCH,
                policySummary = null,
                deferFinalization = deferFinalization
            )
        }

        fun enqueue(key: String, batchId: String?, resolver: suspend () -> Result<File>): TransferHandle =
            coordinator.enqueue(
                attachment = pdfAttachment(key),
                kind = TransferKind.TRANSLATION_BATCH,
                priority = TransferPriority.USER_BATCH,
                batchId = batchId,
                resolver = resolver
            )

        fun finalizeBatch(batchId: String) {
            coordinator.finalizeBatch(batchId, emptySet())
        }

        fun cancelBatch(batchId: String): Boolean = coordinator.cancelBatch(batchId)

        fun cancelAll() = coordinator.cancelAll()

        suspend fun cancelAllForSystemTimeout() = coordinator.cancelAllForSystemTimeout()

        fun clearFinished() = coordinator.clearFinished()

        fun retryItem(transferId: String): TransferHandle? = coordinator.retryItem(transferId)

        fun item(key: String): TransferItemSnapshot =
            coordinator.queue.value.items.single { it.attachmentKey == key }

        fun batch(batchId: String): TransferBatchSnapshot =
            coordinator.queue.value.batches.single { it.id == batchId }

        fun assertSettled() {
            assertEquals("no shared maintenance lease may leak", 0, gate.activeSharedCount)
            assertEquals("successful starts must pair with stops", starts, stops)
            assertEquals(AppWorkSnapshot(), tracker.snapshot.value)
            assertTrue(
                "no active or queued item may remain",
                coordinator.queue.value.items.none {
                    it.state == TransferItemState.QUEUED || it.state == TransferItemState.RUNNING
                }
            )
        }
    }

    private fun TestScope.newHarness(): Harness = Harness(backgroundScope)

    private fun okFile(key: String): File = File("health-ok-$key.pdf")

    private suspend fun assertRejectedLate(handle: TransferHandle, key: String) {
        assertTrue("late enqueue must return an already-settled handle", handle.result.isCompleted)
        val error = handle.result.await().exceptionOrNull()
        assertTrue(
            "late enqueue must fail with DownloadCancelledException, was $error",
            error is DownloadCancelledException
        )
        assertEquals("Download cancelled for attachment $key", error?.message)
        assertEquals(key, handle.attachmentKey)
    }

    @Test
    fun healthLateBatchAdmissionRejectsALateEnqueueAfterCancelBatch() = runTest {
        val h = newHarness()
        with(h) {
            val gateA1 = CompletableDeferred<Result<File>>()
            createBatch("B1", deferFinalization = true)
            enqueue("A1", batchId = "B1", resolver = { gateA1.await() })
            runCurrent()
            assertEquals(TransferItemState.RUNNING, item("A1").state)
            assertTrue(cancelBatch("B1"))
            runCurrent()
            assertEquals(TransferItemState.CANCELLED, item("A1").state)
            assertEquals(TransferBatchState.CANCELLED, batch("B1").state)
            assertFalse(batch("B1").shouldNotifyCompletion)

            var lateStarts = 0
            val late = enqueue("LATE0001", batchId = "B1", resolver = {
                lateStarts++
                Result.success(okFile("LATE0001"))
            })
            assertRejectedLate(late, "LATE0001")
            assertEquals(0, lateStarts)
            assertEquals(listOf("A1"), coordinator.queue.value.items.map { it.attachmentKey })
            assertEquals(TransferItemState.CANCELLED, item("A1").state)
            assertEquals(listOf("B1"), coordinator.queue.value.batches.map { it.id })
            assertEquals(TransferBatchState.CANCELLED, batch("B1").state)
            assertFalse(batch("B1").shouldNotifyCompletion)
            assertTrue(coordinator.notices.value.isEmpty())
            assertEquals(0, gate.activeSharedCount)
            assertEquals(starts, stops)
            assertEquals(AppWorkSnapshot(), tracker.snapshot.value)

            gateA1.complete(Result.success(okFile("A1")))
            runCurrent()
            assertEquals(0, lateStarts)
            assertEquals(listOf("A1"), coordinator.queue.value.items.map { it.attachmentKey })
            assertSettled()
        }
    }

    @Test
    fun lateEnqueueAfterCancelAllIsRejectedWithoutRunningItsResolver() = runTest {
        val h = newHarness()
        with(h) {
            val gateA1 = CompletableDeferred<Result<File>>()
            val gateA2 = CompletableDeferred<Result<File>>()
            createBatch("B1")
            enqueue("A1", batchId = "B1", resolver = { gateA1.await() })
            runCurrent()
            assertEquals(TransferItemState.RUNNING, item("A1").state)
            enqueue("A2", batchId = "B1", resolver = { gateA2.await() })
            runCurrent()
            assertEquals(TransferItemState.RUNNING, item("A1").state)
            assertEquals(TransferItemState.RUNNING, item("A2").state)
            assertEquals(2, coordinator.queue.value.activeCount)
            cancelAll()
            runCurrent()
            assertEquals(TransferItemState.CANCELLED, item("A1").state)
            assertEquals(TransferItemState.CANCELLED, item("A2").state)
            assertEquals(TransferBatchState.CANCELLED, batch("B1").state)
            assertFalse(batch("B1").shouldNotifyCompletion)
            assertEquals(0, gate.activeSharedCount)
            assertEquals(starts, stops)
            assertEquals(AppWorkSnapshot(), tracker.snapshot.value)

            var lateStarts = 0
            var newReadStarts = 0
            val late = enqueue("LATE2", batchId = "B1", resolver = {
                lateStarts++
                Result.success(okFile("LATE2"))
            })
            val newRead = coordinator.enqueue(
                attachment = pdfAttachment("NEWREAD1"),
                kind = TransferKind.READER_OPEN,
                batchId = null,
                resolver = {
                    newReadStarts++
                    Result.success(okFile("NEWREAD1"))
                }
            )
            runCurrent()
            assertRejectedLate(late, "LATE2")
            assertEquals(0, lateStarts)
            assertTrue(newRead.result.isCompleted)
            assertTrue(newRead.result.await().isSuccess)
            assertEquals(1, newReadStarts)
            assertEquals(TransferItemState.SUCCEEDED, item("NEWREAD1").state)
            assertTrue(coordinator.queue.value.items.none { it.attachmentKey == "LATE2" })
            assertTrue(coordinator.notices.value.isEmpty())
            assertSettled()
        }
    }

    @Test
    fun lateEnqueueAfterSystemTimeoutIsRejectedAndTheTimeoutNoticeStays() = runTest {
        val h = newHarness()
        with(h) {
            val gateA1 = CompletableDeferred<Result<File>>()
            createBatch("B1")
            enqueue("A1", batchId = "B1", resolver = { gateA1.await() })
            runCurrent()
            assertEquals(TransferItemState.RUNNING, item("A1").state)
            cancelAllForSystemTimeout()
            runCurrent()
            assertEquals(TransferItemState.CANCELLED, item("A1").state)
            assertEquals(TransferBatchState.CANCELLED, batch("B1").state)
            assertEquals(1, coordinator.notices.value.size)
            assertEquals(TransferCancelReason.SYSTEM_TIMEOUT, coordinator.notices.value.single().reason)

            var lateStarts = 0
            var newReadStarts = 0
            val late = enqueue("LATE3", batchId = "B1", resolver = {
                lateStarts++
                Result.success(okFile("LATE3"))
            })
            val newRead = coordinator.enqueue(
                attachment = pdfAttachment("NEWREAD2"),
                kind = TransferKind.READER_OPEN,
                batchId = null,
                resolver = {
                    newReadStarts++
                    Result.success(okFile("NEWREAD2"))
                }
            )
            runCurrent()
            assertRejectedLate(late, "LATE3")
            assertEquals(0, lateStarts)
            assertTrue(newRead.result.isCompleted)
            assertTrue(newRead.result.await().isSuccess)
            assertEquals(1, newReadStarts)
            assertEquals(TransferItemState.SUCCEEDED, item("NEWREAD2").state)
            assertEquals(1, coordinator.notices.value.size)
            assertEquals(TransferCancelReason.SYSTEM_TIMEOUT, coordinator.notices.value.single().reason)
            assertTrue(coordinator.queue.value.items.none { it.attachmentKey == "LATE3" })
            assertSettled()
        }
    }

    @Test
    fun lateEnqueueAfterFinalizeBatchIsRejected() = runTest {
        val h = newHarness()
        with(h) {
            createBatch("B2", deferFinalization = true)
            val a2 = enqueue("A2", batchId = "B2", resolver = { Result.success(okFile("A2")) })
            runCurrent()
            assertTrue(a2.result.isCompleted)
            assertTrue(a2.result.await().isSuccess)
            assertEquals(TransferItemState.SUCCEEDED, item("A2").state)

            finalizeBatch("B2")
            assertEquals(TransferBatchState.COMPLETED, batch("B2").state)
            assertTrue(batch("B2").shouldNotifyCompletion)

            var lateStarts = 0
            val late = enqueue("LATE4", batchId = "B2", resolver = {
                lateStarts++
                Result.success(okFile("LATE4"))
            })
            assertRejectedLate(late, "LATE4")
            assertEquals(0, lateStarts)
            assertTrue(coordinator.queue.value.items.none { it.attachmentKey == "LATE4" })
            runCurrent()
            assertEquals(TransferBatchState.COMPLETED, batch("B2").state)
            assertTrue(batch("B2").shouldNotifyCompletion)
            assertEquals(listOf("A2"), coordinator.queue.value.items.map { it.attachmentKey })
            assertEquals(TransferItemState.SUCCEEDED, item("A2").state)
            assertEquals(0, lateStarts)
            assertSettled()
        }
    }

    @Test
    fun lateEnqueueAfterSourceFailureClosesTheBatch() = runTest {
        val h = newHarness()
        with(h) {
            createBatch("B3")
            val a3 = enqueue("A3", batchId = "B3", resolver = {
                Result.failure(OneDriveAuthException("expired"))
            })
            runCurrent()
            assertTrue(a3.result.isCompleted)
            assertTrue(a3.result.await().isFailure)
            assertEquals(TransferItemState.FAILED, item("A3").state)
            val batchBefore = batch("B3")
            assertEquals(TransferBatchState.COMPLETED_WITH_FAILURES, batchBefore.state)
            assertTrue(batchBefore.failedCount > 0)
            assertTrue(batchBefore.shouldNotifyCompletion)
            assertTrue(coordinator.notices.value.isEmpty())

            var lateStarts = 0
            val late = enqueue("LATE5", batchId = "B3", resolver = {
                lateStarts++
                Result.success(okFile("LATE5"))
            })
            assertRejectedLate(late, "LATE5")
            assertEquals(0, lateStarts)
            assertTrue(coordinator.queue.value.items.none { it.attachmentKey == "LATE5" })
            assertEquals(TransferItemState.FAILED, item("A3").state)
            runCurrent()
            assertEquals(0, lateStarts)
            assertTrue(coordinator.notices.value.isEmpty())
            assertEquals(TransferBatchState.COMPLETED_WITH_FAILURES, batch("B3").state)
            assertTrue(batch("B3").shouldNotifyCompletion)
            assertEquals(listOf("A3"), coordinator.queue.value.items.map { it.attachmentKey })
            assertSettled()
        }
    }

    @Test
    fun lateEnqueueAfterClearFinishedStillSeesTheClosedBatch() = runTest {
        val h = newHarness()
        with(h) {
            val gateA4 = CompletableDeferred<Result<File>>()
            createBatch("B4")
            val a4 = enqueue("A4", batchId = "B4", resolver = { gateA4.await() })
            runCurrent()
            assertEquals(TransferItemState.RUNNING, item("A4").state)
            assertTrue(cancelBatch("B4"))
            gateA4.complete(Result.success(okFile("A4")))
            runCurrent()
            assertTrue(a4.result.isCompleted)
            val a4Error = a4.result.await().exceptionOrNull()
            assertTrue("a cancelled item settles with DownloadCancelledException", a4Error is DownloadCancelledException)
            assertEquals(TransferItemState.CANCELLED, item("A4").state)
            assertEquals(TransferBatchState.CANCELLED, batch("B4").state)
            assertFalse(batch("B4").shouldNotifyCompletion)

            clearFinished()
            assertTrue(coordinator.queue.value.items.isEmpty())
            assertTrue(coordinator.queue.value.batches.isEmpty())

            var lateStarts = 0
            val late = enqueue("LATE6", batchId = "B4", resolver = {
                lateStarts++
                Result.success(okFile("LATE6"))
            })
            assertRejectedLate(late, "LATE6")
            assertEquals(0, lateStarts)
            assertTrue(coordinator.queue.value.items.isEmpty())
            assertTrue(coordinator.queue.value.batches.isEmpty())
            runCurrent()
            assertEquals(0, lateStarts)
            assertTrue(coordinator.queue.value.items.isEmpty())
            assertTrue(coordinator.queue.value.batches.isEmpty())
            assertSettled()
        }
    }

    @Test
    fun unknownBatchCancelIsRejectedAndExplicitCreateBatchOpensANewGeneration() = runTest {
        val h = newHarness()
        with(h) {
            assertFalse(cancelBatch("UNKNOWN1"))
            assertTrue(coordinator.queue.value.batches.isEmpty())

            var lateStarts = 0
            val late = enqueue("LATE7", batchId = "UNKNOWN1", resolver = {
                lateStarts++
                Result.success(okFile("LATE7"))
            })
            assertRejectedLate(late, "LATE7")
            assertEquals(0, lateStarts)
            assertTrue(coordinator.queue.value.items.none { it.attachmentKey == "LATE7" })
            assertTrue(coordinator.queue.value.batches.isEmpty())

            createBatch("UNKNOWN1")
            assertEquals(listOf("UNKNOWN1"), coordinator.queue.value.batches.map { it.id })
            var a7Starts = 0
            val a7 = enqueue("A7", batchId = "UNKNOWN1", resolver = {
                a7Starts++
                Result.success(okFile("A7"))
            })
            runCurrent()
            assertTrue(a7.result.isCompleted)
            assertTrue(a7.result.await().isSuccess)
            assertEquals(1, a7Starts)
            assertEquals(TransferItemState.SUCCEEDED, item("A7").state)
            assertEquals(TransferBatchState.COMPLETED, batch("UNKNOWN1").state)
            assertTrue(coordinator.queue.value.items.none { it.attachmentKey == "LATE7" })
            runCurrent()
            assertEquals(0, lateStarts)
            assertSettled()
        }
    }

    @Test
    fun cancellingARunningReaderEntryThroughABatchDoesNotKillTheReader() = runTest {
        val h = newHarness()
        with(h) {
            val readerGate = CompletableDeferred<Result<File>>()
            val readerFile = okFile("SHARED01")
            var readerRuns = 0
            var batchRuns = 0
            val readerHandle = coordinator.enqueue(
                attachment = pdfAttachment("SHARED01"),
                kind = TransferKind.READER_OPEN,
                batchId = null,
                resolver = {
                    readerRuns++
                    readerGate.await()
                }
            )
            runCurrent()
            assertEquals(1, readerRuns)
            assertEquals(TransferItemState.RUNNING, item("SHARED01").state)

            createBatch("B5")
            val batchHandle = enqueue("SHARED01", batchId = "B5", resolver = {
                batchRuns++
                Result.success(okFile("batch-SHARED01"))
            })
            assertEquals(readerHandle.transferId, batchHandle.transferId)
            assertEquals(setOf("B5"), item("SHARED01").batchIds)

            assertTrue(cancelBatch("B5"))
            runCurrent()
            assertFalse(
                "cancelling the batch must not cancel the shared reader result",
                readerHandle.result.isCompleted
            )
            val sharedItem = item("SHARED01")
            assertEquals(TransferItemState.RUNNING, sharedItem.state)
            assertFalse("the cancelled batch must be detached from the shared entry", "B5" in sharedItem.batchIds)
            assertTrue(sharedItem.batchIds.isEmpty())
            assertNull(sharedItem.batchId)
            assertEquals(TransferBatchState.CANCELLED, batch("B5").state)
            assertFalse(batch("B5").shouldNotifyCompletion)
            assertEquals(0, batchRuns)
            assertEquals(1, readerRuns)

            readerGate.complete(Result.success(readerFile))
            runCurrent()
            assertTrue(readerHandle.result.isCompleted)
            val readerResult = readerHandle.result.await()
            assertTrue(readerResult.isSuccess)
            assertEquals(readerFile, readerResult.getOrNull())
            assertEquals(1, readerRuns)
            assertEquals(0, batchRuns)
            assertEquals(TransferItemState.SUCCEEDED, item("SHARED01").state)
            assertSettled()
        }
    }

    @Test
    fun cancellingABatchDoesNotKillAnEntrySharedWithAnotherBatch() = runTest {
        val h = newHarness()
        with(h) {
            val sharedGate = CompletableDeferred<Result<File>>()
            val sharedFile = okFile("SHARED02")
            var batch7Runs = 0
            createBatch("B6")
            val b6Handle = enqueue("SHARED02", batchId = "B6", resolver = { sharedGate.await() })
            runCurrent()
            assertEquals(TransferItemState.RUNNING, item("SHARED02").state)

            createBatch("B7")
            val b7Handle = enqueue("SHARED02", batchId = "B7", resolver = {
                batch7Runs++
                Result.success(okFile("batch7-SHARED02"))
            })
            assertEquals(b6Handle.transferId, b7Handle.transferId)
            assertEquals(setOf("B6", "B7"), item("SHARED02").batchIds)

            assertTrue(cancelBatch("B6"))
            runCurrent()
            val sharedItem = item("SHARED02")
            assertEquals(TransferItemState.RUNNING, sharedItem.state)
            assertEquals(setOf("B7"), sharedItem.batchIds)
            assertEquals("B7", sharedItem.batchId)
            assertEquals(TransferBatchState.CANCELLED, batch("B6").state)
            assertFalse(batch("B6").shouldNotifyCompletion)
            assertTrue(batch("B7").state != TransferBatchState.CANCELLED)
            assertEquals(0, batch7Runs)

            sharedGate.complete(Result.success(sharedFile))
            runCurrent()
            assertTrue(b7Handle.result.isCompleted)
            val sharedResult = b7Handle.result.await()
            assertTrue(sharedResult.isSuccess)
            assertEquals(sharedFile, sharedResult.getOrNull())
            assertEquals(0, batch7Runs)
            assertEquals(TransferItemState.SUCCEEDED, item("SHARED02").state)
            assertEquals(TransferBatchState.COMPLETED, batch("B7").state)
            assertEquals(TransferBatchState.CANCELLED, batch("B6").state)
            assertTrue(b6Handle.result.await().isSuccess)
            assertSettled()
        }
    }

    @Test
    fun cancellingABatchAfterAReaderUpgradedAQueuedEntryRunsTheReaderInstead() = runTest {
        val h = newHarness()
        with(h) {
            val fillerGates = List(3) { CompletableDeferred<Unit>() }
            val fillerKeys = listOf("FILL0001", "FILL0002", "FILL0003")
            fillerKeys.forEachIndexed { index, key ->
                coordinator.enqueue(
                    attachment = pdfAttachment(key),
                    kind = TransferKind.READER_OPEN,
                    batchId = null,
                    resolver = {
                        fillerGates[index].await()
                        Result.success(okFile("filler-$key"))
                    }
                )
            }
            runCurrent()
            assertEquals(3, coordinator.queue.value.activeCount)
            assertEquals(3, coordinator.queue.value.items.size)
            assertEquals(fillerKeys.toSet(), coordinator.queue.value.items.map { it.attachmentKey }.toSet())
            assertTrue(coordinator.queue.value.items.all { it.state == TransferItemState.RUNNING })

            createBatch("B8")
            var batchRuns = 0
            val queued = enqueue("UPG0001", batchId = "B8", resolver = {
                batchRuns++
                Result.success(okFile("batch-UPG0001"))
            })
            val queuedSnapshot = item("UPG0001")
            assertEquals(TransferItemState.QUEUED, queuedSnapshot.state)
            assertNotNull(queuedSnapshot.queuePosition)

            var readerRuns = 0
            val readerFile = okFile("reader-UPG0001")
            val readerHandle = coordinator.enqueue(
                attachment = pdfAttachment("UPG0001"),
                kind = TransferKind.READER_OPEN,
                batchId = null,
                resolver = {
                    readerRuns++
                    Result.success(readerFile)
                }
            )
            assertEquals(queued.transferId, readerHandle.transferId)
            val upgraded = item("UPG0001")
            assertEquals(TransferItemState.QUEUED, upgraded.state)
            assertEquals(TransferPriority.INTERACTIVE, upgraded.priority)
            assertEquals(setOf("B8"), upgraded.batchIds)
            assertEquals("B8", upgraded.batchId)
            assertNotNull(upgraded.queuePosition)

            assertTrue(cancelBatch("B8"))
            val held = item("UPG0001")
            assertEquals(TransferItemState.QUEUED, held.state)
            assertTrue(held.batchIds.isEmpty())
            assertNull(held.batchId)
            assertEquals(TransferBatchState.CANCELLED, batch("B8").state)
            assertFalse(batch("B8").shouldNotifyCompletion)
            assertEquals(0, batchRuns)
            assertEquals(0, readerRuns)

            fillerGates.forEach { fillerGate ->
                fillerGate.complete(Unit)
                runCurrent()
            }
            assertTrue(readerHandle.result.isCompleted)
            val readerResult = readerHandle.result.await()
            assertTrue(readerResult.isSuccess)
            assertEquals(readerFile, readerResult.getOrNull())
            assertEquals(1, readerRuns)
            assertEquals(0, batchRuns)
            assertEquals(TransferItemState.SUCCEEDED, item("UPG0001").state)
            assertEquals(TransferBatchState.CANCELLED, batch("B8").state)
            assertFalse(batch("B8").shouldNotifyCompletion)
            assertTrue(
                coordinator.queue.value.items
                    .filter { it.attachmentKey in fillerKeys }
                    .all { it.state == TransferItemState.SUCCEEDED }
            )
            assertSettled()
        }
    }

    @Test
    fun retryingAnItemOfACancelledBatchMovesItToANewGeneration() = runTest {
        val h = newHarness()
        with(h) {
            createBatch("B9")
            var calls = 0
            val a9 = enqueue("A9", batchId = "B9", resolver = {
                calls++
                if (calls == 1) {
                    Result.failure(IOException("first attempt"))
                } else {
                    Result.success(okFile("A9"))
                }
            })
            runCurrent()
            assertTrue(a9.result.isCompleted)
            assertTrue(a9.result.await().isFailure)
            val failed = item("A9")
            assertEquals(TransferItemState.FAILED, failed.state)
            assertTrue(failed.retryable)
            assertEquals(1, calls)
            val transferId = a9.transferId

            val cancelled = cancelBatch("B9")
            runCurrent()
            assertFalse(cancelled)
            assertEquals(TransferBatchState.CANCELLED, batch("B9").state)
            assertFalse(batch("B9").shouldNotifyCompletion)
            assertEquals(TransferItemState.FAILED, item("A9").state)

            val retried = retryItem(transferId)
            assertNotNull(retried)
            val retryHandle = retried!!
            assertEquals(transferId, retryHandle.transferId)
            runCurrent()
            assertTrue(retryHandle.result.isCompleted)
            assertTrue(retryHandle.result.await().isSuccess)
            assertEquals(2, calls)
            assertEquals(TransferItemState.SUCCEEDED, item("A9").state)
            assertEquals(TransferBatchState.CANCELLED, batch("B9").state)
            assertFalse(batch("B9").shouldNotifyCompletion)
            val newBatch = coordinator.queue.value.batches.single { it.id != "B9" }
            assertTrue("the retried batch must move to a new #g generation", newBatch.id.startsWith("B9#g"))
            assertEquals(TransferBatchState.COMPLETED, newBatch.state)
            assertEquals(2, coordinator.queue.value.batches.size)

            var lateStarts = 0
            val late = enqueue("LATE9", batchId = "B9", resolver = {
                lateStarts++
                Result.success(okFile("LATE9"))
            })
            assertRejectedLate(late, "LATE9")
            assertEquals(0, lateStarts)
            assertTrue(coordinator.queue.value.items.none { it.attachmentKey == "LATE9" })
            runCurrent()
            assertEquals(0, lateStarts)
            assertEquals(TransferItemState.SUCCEEDED, item("A9").state)
            assertSettled()
        }
    }

    @Test
    fun cancellingABatchWhereOnlyAFailedItemRemainsStillReturnsFalseAndBlocksLateAdmission() = runTest {
        val h = newHarness()
        with(h) {
            createBatch("B10")
            val a10 = enqueue("A10", batchId = "B10", resolver = {
                Result.failure(IOException("boom"))
            })
            runCurrent()
            assertTrue(a10.result.isCompleted)
            assertTrue(a10.result.await().isFailure)
            assertEquals(TransferItemState.FAILED, item("A10").state)
            val batchBefore = batch("B10")
            assertEquals(TransferBatchState.COMPLETED_WITH_FAILURES, batchBefore.state)
            assertTrue(batchBefore.shouldNotifyCompletion)

            val cancelled = cancelBatch("B10")
            runCurrent()
            assertFalse(cancelled)
            assertEquals(TransferBatchState.CANCELLED, batch("B10").state)
            assertFalse(batch("B10").shouldNotifyCompletion)
            assertEquals(TransferItemState.FAILED, item("A10").state)
            assertEquals(1, coordinator.queue.value.items.size)

            var lateStarts = 0
            val late = enqueue("LATE10", batchId = "B10", resolver = {
                lateStarts++
                Result.success(okFile("LATE10"))
            })
            assertRejectedLate(late, "LATE10")
            assertEquals(0, lateStarts)
            assertTrue(coordinator.queue.value.items.none { it.attachmentKey == "LATE10" })
            assertEquals(TransferItemState.FAILED, item("A10").state)
            runCurrent()
            assertEquals(0, lateStarts)
            assertEquals(TransferItemState.FAILED, item("A10").state)
            assertSettled()
        }
    }
}
