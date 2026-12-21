package io.github.lionelsy.zoteroreader.sync.transfer

import io.github.lionelsy.zoteroreader.data.db.AttachmentEntity
import io.github.lionelsy.zoteroreader.data.onedrive.DownloadCancelledException
import io.github.lionelsy.zoteroreader.data.onedrive.DownloadWaitNotice
import io.github.lionelsy.zoteroreader.data.onedrive.DownloadWaitNoticeSource
import io.github.lionelsy.zoteroreader.data.onedrive.DownloadWaitReason
import io.github.lionelsy.zoteroreader.data.onedrive.OneDriveAuthException
import io.github.lionelsy.zoteroreader.domain.DownloadState
import io.github.lionelsy.zoteroreader.domain.OneDriveFileService
import io.github.lionelsy.zoteroreader.sync.MaintenanceGate
import java.io.File
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.async
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class PdfTransferCoordinatorTest {

    private fun attachment(key: String, title: String = "Paper $key") = AttachmentEntity(
        key = key,
        parentItemKey = "ITEM_$key",
        title = title,
        filename = "$key.pdf",
        contentType = "application/pdf"
    )

    private class FakeFileService : OneDriveFileService, DownloadWaitNoticeSource {
        override val downloadStates = MutableStateFlow<Map<String, DownloadState>>(emptyMap())
        override val downloadWaitNotices: StateFlow<Map<String, DownloadWaitNotice>> =
            MutableStateFlow(emptyMap())
        val cancelledKeys = mutableListOf<String>()
        var ensureCalls = 0
        var redownloadCalls = 0

        override suspend fun ensureCachedAttachment(attachment: AttachmentEntity): Result<File> {
            ensureCalls++
            return Result.success(File("/tmp/${attachment.key}.pdf"))
        }

        override suspend fun redownloadAttachment(attachment: AttachmentEntity): Result<File> {
            redownloadCalls++
            return Result.success(File("/tmp/${attachment.key}.pdf"))
        }

        override fun cancelDownload(attachmentKey: String) {
            cancelledKeys += attachmentKey
        }
    }

    @Test
    fun enqueueRunsResolverPublishesProgressAndEndsTheForegroundLease() = runTest {
        var starts = 0
        var stops = 0
        val tracker = ForegroundWorkTracker({ starts++ }, { stops++ })
        val coordinator = PdfTransferCoordinator(scope = backgroundScope, workTracker = tracker)
        val file = File("/tmp/a.pdf")
        val handle = coordinator.enqueue(
            attachment("A"),
            kind = TransferKind.READER_OPEN,
            resolver = { Result.success(file) }
        )
        assertTrue(coordinator.queue.value.hasActiveWork || handle.result.isCompleted)
        runCurrent()
        assertTrue(handle.result.isCompleted)
        assertEquals(file, handle.result.getCompleted().getOrNull())
        val item = coordinator.queue.value.items.single()
        assertEquals(TransferItemState.SUCCEEDED, item.state)
        assertEquals("A", item.attachmentKey)
        assertFalse(coordinator.queue.value.hasActiveWork)
        assertEquals(1, starts)
        assertEquals(1, stops)
        assertEquals(AppWorkSnapshot(), tracker.snapshot.value)
    }

    @Test
    fun duplicateKeySharesOnePhysicalTransferAndWaiterCancellationDoesNotStopIt() = runTest {
        val gate = CompletableDeferred<Result<File>>()
        var resolverCalls = 0
        val coordinator = PdfTransferCoordinator(scope = backgroundScope)
        val first = coordinator.enqueue(
            attachment("A"),
            kind = TransferKind.COLLECTION_PREFETCH,
            resolver = { resolverCalls++; gate.await() }
        )
        val second = coordinator.enqueue(
            attachment("A"),
            kind = TransferKind.COLLECTION_PREFETCH,
            priority = TransferPriority.INTERACTIVE,
            resolver = { resolverCalls++; Result.success(File("/tmp/never.pdf")) }
        )
        assertEquals("same attachment key joins the in-flight transfer", first.transferId, second.transferId)
        runCurrent()
        assertEquals(1, resolverCalls)
        assertEquals(TransferPriority.INTERACTIVE, coordinator.queue.value.items.single().priority)

        val waiter = async { first.result.await() }
        runCurrent()
        waiter.cancel()
        runCurrent()
        assertEquals("dropping a waiter must not cancel the physical transfer", TransferItemState.RUNNING, coordinator.queue.value.items.single().state)

        val file = File("/tmp/a.pdf")
        gate.complete(Result.success(file))
        runCurrent()
        assertEquals(file, second.result.getCompleted().getOrNull())
        assertEquals(1, resolverCalls)
    }

    @Test
    fun interactiveWorkTakesTheReservedThirdSlotAheadOfQueuedBatchWork() = runTest {
        val gates = List(4) { CompletableDeferred<Result<File>>() }
        val started = mutableListOf<String>()
        val coordinator = PdfTransferCoordinator(scope = backgroundScope)
        gates.indices.forEach { index ->
            coordinator.enqueue(
                attachment("B$index"),
                kind = TransferKind.TRANSLATION_BATCH,
                batchId = "batch",
                resolver = { started += "B$index"; gates[index].await() }
            )
        }
        runCurrent()
        assertEquals("batch cap is 2", listOf("B0", "B1"), started)
        assertEquals(listOf(1, 2), coordinator.queue.value.items.filter { it.state == TransferItemState.QUEUED }.map { it.queuePosition })

        val interactiveGate = CompletableDeferred<Result<File>>()
        coordinator.enqueue(
            attachment("I0"),
            kind = TransferKind.READER_OPEN,
            resolver = { started += "I0"; interactiveGate.await() }
        )
        runCurrent()
        assertEquals(listOf("B0", "B1", "I0"), started)
        assertEquals(3, coordinator.queue.value.activeCount)
        assertEquals(2, coordinator.queue.value.queuedCount)

        interactiveGate.complete(Result.success(File("/tmp/i.pdf")))
        runCurrent()
        assertEquals("batch remains capped at 2 after interactive work finishes", listOf("B0", "B1", "I0"), started)
        gates[0].complete(Result.success(File("/tmp/b0.pdf")))
        runCurrent()
        assertEquals("finishing a batch item frees a batch slot", listOf("B0", "B1", "I0", "B2"), started)
        gates.forEachIndexed { index, gate -> gate.complete(Result.success(File("/tmp/b$index.pdf"))) }
        runCurrent()
        assertFalse(coordinator.queue.value.hasActiveWork)
    }

    @Test
    fun duplicatePromotionStartsQueuedWorkInTheReservedSlot() = runTest {
        val gates = List(3) { CompletableDeferred<Result<File>>() }
        val started = mutableListOf<String>()
        val coordinator = PdfTransferCoordinator(scope = backgroundScope)
        coordinator.enqueue(attachment("B0"), TransferKind.TRANSLATION_BATCH, resolver = { started += "B0"; gates[0].await() })
        coordinator.enqueue(attachment("B1"), TransferKind.TRANSLATION_BATCH, resolver = { started += "B1"; gates[1].await() })
        val queued = coordinator.enqueue(attachment("B2"), TransferKind.TRANSLATION_BATCH, resolver = { started += "B2"; gates[2].await() })
        runCurrent()
        assertEquals(listOf("B0", "B1"), started)

        val promotedGate = CompletableDeferred<Result<File>>()
        var promotedResolverRan = false
        val promoted = coordinator.enqueue(
            attachment("B2"),
            TransferKind.READER_OPEN,
            priority = TransferPriority.INTERACTIVE,
            resolver = { promotedResolverRan = true; started += "B2"; promotedGate.await() }
        )
        assertEquals(queued.transferId, promoted.transferId)
        runCurrent()
        assertTrue("promotion must replace the queued batch resolver", promotedResolverRan)
        assertEquals("promotion must pump the scheduler", listOf("B0", "B1", "B2"), started)
        val snapshot = coordinator.queue.value.items.first { it.attachmentKey == "B2" }
        assertEquals(TransferPriority.INTERACTIVE, snapshot.priority)
        assertEquals(TransferItemState.RUNNING, snapshot.state)
        promotedGate.complete(Result.success(File("/tmp/b2.pdf")))
        gates.take(2).forEach { it.complete(Result.success(File("/tmp/x.pdf"))) }
        runCurrent()
    }

    @Test
    fun cancelQueuedItemSettlesItsWaiterAndRemovesItsQueuePosition() = runTest {
        val gates = List(3) { CompletableDeferred<Result<File>>() }
        val coordinator = PdfTransferCoordinator(scope = backgroundScope)
        repeat(2) { index ->
            coordinator.enqueue(attachment("A$index"), TransferKind.TRANSLATION_BATCH, resolver = { gates[index].await() })
        }
        val queued = coordinator.enqueue(attachment("A2"), TransferKind.TRANSLATION_BATCH, resolver = { gates[2].await() })
        runCurrent()
        assertEquals(TransferItemState.QUEUED, coordinator.queue.value.items.first { it.attachmentKey == "A2" }.state)
        assertTrue(queued.cancelItem())
        assertFalse("second cancel is a no-op", queued.cancelItem())
        val error = queued.result.getCompleted().exceptionOrNull()
        assertTrue(error is DownloadCancelledException)
        val item = coordinator.queue.value.items.first { it.attachmentKey == "A2" }
        assertEquals(TransferItemState.CANCELLED, item.state)
        assertNull(item.queuePosition)
        assertEquals(2, coordinator.queue.value.activeCount)
        gates.forEach { it.complete(Result.success(File("/tmp/a.pdf"))) }
        runCurrent()
    }

    @Test
    fun cancelRunningItemCancelsTheScopedOperationAndKeepsLeasesConsistent() = runTest {
        val gate = CompletableDeferred<Result<File>>()
        val service = FakeFileService()
        val tracker = ForegroundWorkTracker()
        val coordinator = PdfTransferCoordinator(
            scope = backgroundScope,
            fileServiceProvider = { service },
            workTracker = tracker
        )
        val handle = coordinator.enqueue(
            attachment("A"),
            TransferKind.READER_OPEN,
            resolver = { gate.await() }
        )
        runCurrent()
        assertTrue(tracker.snapshot.value.transferActive)
        assertTrue(coordinator.cancelItem(handle.transferId))
        runCurrent()
        assertTrue(handle.result.getCompleted().exceptionOrNull() is DownloadCancelledException)
        assertEquals(TransferItemState.CANCELLED, coordinator.queue.value.items.single().state)
        assertEquals(listOf("A"), service.cancelledKeys)
        assertFalse(tracker.snapshot.value.transferActive)
    }

    @Test
    fun maintenanceRefusesAdmissionAndResumesAfterClose() = runTest {
        val coordinator = PdfTransferCoordinator(scope = backgroundScope)
        val token = coordinator.beginMaintenance(TransferMaintenanceReason.CLEAR_PDF_CACHE)
        assertEquals(1L, coordinator.queue.value.maintenanceEpoch)
        val rejected = coordinator.enqueue(attachment("A"), TransferKind.READER_OPEN)
        assertTrue(rejected.result.getCompleted().exceptionOrNull() is TransferMaintenanceException)
        assertTrue(coordinator.queue.value.items.isEmpty())
        token.close()
        token.close()
        val accepted = coordinator.enqueue(
            attachment("A"),
            TransferKind.READER_OPEN,
            resolver = { Result.success(File("/tmp/a.pdf")) }
        )
        runCurrent()
        assertTrue(accepted.result.getCompleted().isSuccess)
    }

    @Test
    fun cancelAllAndAwaitCancelsQueuedAndRunningThenMaintenanceClearsHistory() = runTest {
        val coordinator = PdfTransferCoordinator(scope = backgroundScope)
        coordinator.createBatch("B", "Batch", TransferKind.TRANSLATION_BATCH)
        val gates = List(3) { CompletableDeferred<Result<File>>() }
        val handles = gates.mapIndexed { index, gate ->
            coordinator.enqueue(
                attachment("A$index"),
                TransferKind.TRANSLATION_BATCH,
                batchId = "B",
                resolver = { gate.await() }
            )
        }
        runCurrent()
        assertEquals(2, coordinator.queue.value.activeCount)
        assertEquals(1, coordinator.queue.value.queuedCount)

        val maintain = coordinator.beginMaintenance(TransferMaintenanceReason.CLEAR_ALL)
        val await = async { coordinator.cancelAllAndAwait(5_000L) }
        runCurrent()
        assertTrue(await.await())
        handles.forEach {
            assertTrue(it.result.getCompleted().exceptionOrNull() is DownloadCancelledException)
        }
        maintain.close()
        assertTrue("maintenance clear removes queue entries", coordinator.queue.value.items.isEmpty())
        assertTrue(coordinator.queue.value.batches.isEmpty())
    }

    @Test
    fun cancelAllAndAwaitStopsRunningWorkWithCurrentReason() = runTest {
        val coordinator = PdfTransferCoordinator(scope = backgroundScope)
        val gate = CompletableDeferred<Result<File>>()
        val token = coordinator.beginMaintenance(TransferMaintenanceReason.CLEAR_ALL)
        token.close()
        val handle = coordinator.enqueue(attachment("A"), TransferKind.READER_OPEN, resolver = { gate.await() })
        runCurrent()
        val maintenance = coordinator.beginMaintenance(TransferMaintenanceReason.CLEAR_ALL)
        val await = async { coordinator.cancelAllAndAwait(5_000L) }
        runCurrent()
        assertTrue(await.isCompleted)
        assertTrue(await.await())
        maintain_cleanup(maintenance)
        assertTrue(handle.result.getCompleted().exceptionOrNull() is DownloadCancelledException)
    }

    private fun maintain_cleanup(token: TransferMaintenanceToken) = token.close()

    @Test
    fun systemTimeoutRecordsOneNoticeAndCancelsPlannedWork() = runTest {
        val gate = CompletableDeferred<Result<File>>()
        val coordinator = PdfTransferCoordinator(scope = backgroundScope)
        val handle = coordinator.enqueue(
            attachment("A"),
            TransferKind.READER_OPEN,
            resolver = { gate.await() }
        )
        runCurrent()
        coordinator.cancelAllForSystemTimeout()
        assertTrue(handle.result.getCompleted().exceptionOrNull() is DownloadCancelledException)
        val notice = coordinator.notices.value.single()
        assertEquals(TransferCancelReason.SYSTEM_TIMEOUT, notice.reason)
        assertTrue(coordinator.consumeNotice(notice.id))
        assertFalse(coordinator.consumeNotice(notice.id))
        assertTrue(coordinator.notices.value.isEmpty())
    }

    @Test
    fun sourceFailureSkipsRemainingQueuedBatchItemsWithDistinctException() = runTest {
        val secondGate = CompletableDeferred<Result<File>>()
        val queuedGates = List(2) { CompletableDeferred<Result<File>>() }
        val coordinator = PdfTransferCoordinator(scope = backgroundScope)
        coordinator.createBatch("B", "Batch", TransferKind.TRANSLATION_BATCH)
        val failed = coordinator.enqueue(
            attachment("A0"),
            TransferKind.TRANSLATION_BATCH,
            batchId = "B",
            resolver = { Result.failure(OneDriveAuthException("expired")) }
        )
        val running = coordinator.enqueue(
            attachment("A1"),
            TransferKind.TRANSLATION_BATCH,
            batchId = "B",
            resolver = { secondGate.await() }
        )
        val skipped1 = coordinator.enqueue(
            attachment("A2"),
            TransferKind.TRANSLATION_BATCH,
            batchId = "B",
            resolver = { queuedGates[0].await() }
        )
        val skipped2 = coordinator.enqueue(
            attachment("A3"),
            TransferKind.TRANSLATION_BATCH,
            batchId = "B",
            resolver = { queuedGates[1].await() }
        )
        runCurrent()
        assertTrue(failed.result.getCompleted().exceptionOrNull() is OneDriveAuthException)
        val skippedError1 = skipped1.result.getCompleted().exceptionOrNull()
        val skippedError2 = skipped2.result.getCompleted().exceptionOrNull()
        assertTrue(skippedError1 is TransferSourceStoppedException)
        assertTrue(skippedError2 is TransferSourceStoppedException)
        val skippedRows = coordinator.queue.value.items.filter { it.attachmentKey in setOf("A2", "A3") }
        assertTrue(skippedRows.all { it.state == TransferItemState.SKIPPED && !it.retryable })
        val failedRow = coordinator.queue.value.items.first { it.attachmentKey == "A0" }
        assertFalse("auth failure is not retryable", failedRow.retryable)

        secondGate.complete(Result.success(File("/tmp/a1.pdf")))
        runCurrent()
        assertTrue(running.result.getCompleted().isSuccess)
        val batch = coordinator.queue.value.batches.single()
        assertEquals(TransferBatchState.COMPLETED_WITH_FAILURES, batch.state)
        assertEquals(1, batch.completedCount)
        assertEquals(1, batch.failedCount)
        assertEquals(2, batch.skippedCount)
        assertEquals(4, batch.totalCount)
    }

    @Test
    fun failedRetryableItemCanBeRetriedAndClearFinishedRemovesTerminalRows() = runTest {
        val coordinator = PdfTransferCoordinator(scope = backgroundScope)
        var shouldFail = true
        val handle = coordinator.enqueue(
            attachment("A"),
            TransferKind.TRANSLATION_BATCH,
            batchId = "B",
            resolver = {
                if (shouldFail) {
                    Result.failure(IllegalStateException("temporary"))
                } else {
                    Result.success(File("/tmp/a.pdf"))
                }
            }
        )
        runCurrent()
        val failed = coordinator.queue.value.items.single()
        assertEquals(TransferItemState.FAILED, failed.state)
        assertTrue(failed.retryable)
        shouldFail = false
        val retried = coordinator.retryItem(handle.transferId)!!
        assertEquals("A", retried.attachmentKey)
        assertEquals("retry reuses the same logical row", handle.transferId, retried.transferId)
        runCurrent()
        assertEquals(1, coordinator.queue.value.items.size)
        val batch = coordinator.queue.value.batches.single()
        assertEquals(1, batch.totalCount)
        assertEquals(1, batch.completedCount)
        assertEquals(TransferBatchState.COMPLETED, batch.state)
        coordinator.clearFinished()
        assertTrue(coordinator.queue.value.items.isEmpty())
        assertTrue(coordinator.queue.value.batches.isEmpty())
    }

    @Test
    fun cancelThenImmediateOpenStartsANewTransferInsteadOfJoiningTheCancelledOne() = runTest {
        val firstGate = CompletableDeferred<Result<File>>()
        val coordinator = PdfTransferCoordinator(scope = backgroundScope)
        val first = coordinator.enqueue(attachment("A"), TransferKind.READER_OPEN, resolver = { firstGate.await() })
        runCurrent()
        assertTrue(coordinator.cancelItem(first.transferId))
        val second = coordinator.enqueue(
            attachment("A"),
            TransferKind.READER_OPEN,
            resolver = { Result.success(File("/tmp/fresh.pdf")) }
        )
        assertTrue("a new tap after cancel must not join the cancelled transfer", first.transferId != second.transferId)
        runCurrent()
        assertTrue(second.result.getCompleted().isSuccess)
        assertTrue(first.result.getCompleted().exceptionOrNull() is DownloadCancelledException)
    }

    @Test
    fun joinedReaderEntryCountsInTranslationBatchAndCompletesBatch() = runTest {
        val readerGate = CompletableDeferred<Result<File>>()
        val coordinator = PdfTransferCoordinator(scope = backgroundScope)
        coordinator.createBatch("TR", "Translation", TransferKind.TRANSLATION_BATCH)
        val reader = coordinator.enqueue(
            attachment("A"),
            TransferKind.READER_OPEN,
            resolver = { readerGate.await() }
        )
        runCurrent()
        var batchResolverRan = false
        val joined = coordinator.enqueue(
            attachment("A"),
            TransferKind.TRANSLATION_BATCH,
            priority = TransferPriority.USER_BATCH,
            batchId = "TR",
            resolver = { batchResolverRan = true; Result.success(File("/tmp/batch.pdf")) }
        )
        assertEquals(reader.transferId, joined.transferId)
        assertFalse("the in-flight reader resolver keeps ownership", batchResolverRan)
        val batchBefore = coordinator.queue.value.batches.single()
        assertEquals(1, batchBefore.totalCount)
        assertTrue(coordinator.queue.value.items.single().belongsToBatch("TR"))
        readerGate.complete(Result.success(File("/tmp/reader.pdf")))
        runCurrent()
        assertEquals(joined.result.getCompleted().getOrNull()?.path, "/tmp/reader.pdf")
        val batch = coordinator.queue.value.batches.single()
        assertEquals(TransferBatchState.COMPLETED, batch.state)
        assertEquals(1, batch.completedCount)
    }

    @Test
    fun queuedBatchEntryUpgradesToInteractiveRedownloadSemantics() = runTest {
        val coordinator = PdfTransferCoordinator(scope = backgroundScope)
        // Fill both batch slots so the third batch item stays queued.
        val gates = List(2) { CompletableDeferred<Result<File>>() }
        gates.forEachIndexed { index, gate ->
            coordinator.enqueue(
                attachment("B$index"),
                TransferKind.TRANSLATION_BATCH,
                batchId = "B",
                resolver = { gate.await() }
            )
        }
        var prefetchRan = false
        val queued = coordinator.enqueue(
            attachment("K"),
            TransferKind.TRANSLATION_BATCH,
            batchId = "B",
            resolver = { prefetchRan = true; Result.success(File("/tmp/stale.pdf")) }
        )
        runCurrent()
        var redownloadRan = false
        val redownload = coordinator.enqueue(
            attachment("K"),
            TransferKind.REDOWNLOAD,
            priority = TransferPriority.INTERACTIVE,
            redownload = true,
            resolver = { redownloadRan = true; Result.success(File("/tmp/redownload.pdf")) }
        )
        assertEquals(queued.transferId, redownload.transferId)
        gates.forEach { it.complete(Result.success(File("/tmp/other.pdf"))) }
        runCurrent()
        assertTrue("interactive semantics must replace the queued batch resolver", redownloadRan)
        assertFalse(prefetchRan)
        assertEquals("/tmp/redownload.pdf", redownload.result.getCompleted().getOrNull()?.path)
    }

    @Test
    fun clearFinishedKeepsRowsOfAnActiveBatch() = runTest {
        val coordinator = PdfTransferCoordinator(scope = backgroundScope)
        coordinator.createBatch("B", "Batch", TransferKind.TRANSLATION_BATCH)
        val gate = CompletableDeferred<Result<File>>()
        coordinator.enqueue(
            attachment("A"),
            TransferKind.TRANSLATION_BATCH,
            batchId = "B",
            resolver = { Result.success(File("/tmp/a.pdf")) }
        )
        coordinator.enqueue(
            attachment("B"),
            TransferKind.TRANSLATION_BATCH,
            batchId = "B",
            resolver = { gate.await() }
        )
        runCurrent()
        assertEquals(2, coordinator.queue.value.items.size)
        assertTrue(coordinator.queue.value.items.any { it.state == TransferItemState.SUCCEEDED })
        coordinator.clearFinished()
        assertEquals("completed row of an active batch is not removed", 2, coordinator.queue.value.items.size)
        assertEquals("completed row of an active batch stays countable", 2, coordinator.queue.value.batches.single().totalCount)
        assertEquals(1, coordinator.queue.value.batches.single().completedCount)
        gate.complete(Result.success(File("/tmp/b.pdf")))
        runCurrent()
        assertEquals(TransferBatchState.COMPLETED, coordinator.queue.value.batches.single().state)
        coordinator.clearFinished()
        assertTrue(coordinator.queue.value.items.isEmpty())
        assertTrue(coordinator.queue.value.batches.isEmpty())
    }

    @Test
    fun deferFinalizationReconcilesEvictedEntriesBeforePublishingTerminalState() = runTest {
        val coordinator = PdfTransferCoordinator(scope = backgroundScope)
        coordinator.createBatch(
            batchId = "B",
            label = "Batch",
            kind = TransferKind.TRANSLATION_BATCH,
            deferFinalization = true
        )
        coordinator.enqueue(
            attachment("A"),
            TransferKind.TRANSLATION_BATCH,
            batchId = "B",
            resolver = { Result.success(File("/tmp/a.pdf")) }
        )
        runCurrent()
        assertEquals(TransferBatchState.RUNNING, coordinator.queue.value.batches.single().state)
        coordinator.finalizeBatch("B", setOf("A"))
        val item = coordinator.queue.value.items.single()
        assertEquals(TransferItemState.SKIPPED, item.state)
        assertFalse(item.retryable)
        val batch = coordinator.queue.value.batches.single()
        assertEquals(TransferBatchState.COMPLETED_WITH_FAILURES, batch.state)
        assertEquals(1, batch.skippedCount)
        assertEquals(0, batch.completedCount)
    }

    @Test
    fun outOfOrderMaintenanceTokenCloseKeepsTheRemainingReasonsQueuePolicy() = runTest {
        val coordinator = PdfTransferCoordinator(scope = backgroundScope)
        coordinator.enqueue(
            attachment("D"),
            TransferKind.READER_OPEN,
            resolver = { Result.success(File("/tmp/d.pdf")) }
        )
        runCurrent()
        val clearAll = coordinator.beginMaintenance(TransferMaintenanceReason.CLEAR_ALL)
        val remove = coordinator.beginMaintenance(TransferMaintenanceReason.REMOVE_ATTACHMENT)
        clearAll.close()
        coordinator.cancelAllAndAwait()
        assertTrue("remaining REMOVE_ATTACHMENT token must not clear finished history", coordinator.queue.value.items.isNotEmpty())
        remove.close()
    }

    @Test
    fun progressAndWaitNoticesFromTheFileServiceUpdateTheRunningItem() = runTest {
        val service = FakeFileService()
        val gate = CompletableDeferred<Result<File>>()
        val coordinator = PdfTransferCoordinator(
            scope = backgroundScope,
            fileServiceProvider = { service }
        )
        coordinator.enqueue(
            attachment("A"),
            TransferKind.TRANSLATION_BATCH,
            resolver = { gate.await() }
        )
        runCurrent()
        service.downloadStates.value = mapOf(
            "A" to DownloadState.Downloading("A", bytesRead = 40, totalBytes = 100)
        )
        (service.downloadWaitNotices as MutableStateFlow).value = mapOf(
            "A" to DownloadWaitNotice("A", DownloadWaitReason.THROTTLED, 1, 5000, 2500)
        )
        runCurrent()
        val item = coordinator.queue.value.items.single()
        assertEquals(40, item.bytesDownloaded)
        assertEquals(100L, item.bytesTotal)
        assertEquals("THROTTLED", item.waitReason)
        gate.complete(Result.success(File("/tmp/a.pdf").apply { length() }))
        runCurrent()
        assertEquals(TransferItemState.SUCCEEDED, coordinator.queue.value.items.single().state)
    }

    @Test
    fun keyMaintenanceBlocksOnlyThatKeyAndClosesIdempotently() = runTest {
        val gate = CompletableDeferred<Result<File>>()
        val coordinator = PdfTransferCoordinator(scope = backgroundScope)
        val queued = coordinator.enqueue(attachment("A"), TransferKind.READER_OPEN, resolver = { gate.await() })
        runCurrent()
        val token = coordinator.beginKeyMaintenance("A")
        runCurrent()
        assertTrue(queued.result.getCompleted().exceptionOrNull() is DownloadCancelledException)
        val refused = coordinator.enqueue(attachment("A"), TransferKind.READER_OPEN)
        assertTrue(refused.result.getCompleted().exceptionOrNull() is TransferMaintenanceException)
        val other = coordinator.enqueue(
            attachment("B"),
            TransferKind.READER_OPEN,
            resolver = { Result.success(File("/tmp/b.pdf")) }
        )
        runCurrent()
        assertTrue(other.result.getCompleted().isSuccess)
        token.close()
        token.close()
        val after = coordinator.enqueue(
            attachment("A"),
            TransferKind.READER_OPEN,
            resolver = { Result.success(File("/tmp/a.pdf")) }
        )
        runCurrent()
        assertTrue(after.result.getCompleted().isSuccess)
    }

    @Test
    fun coordinatorUsesSharedMaintenanceGateAndRejectsWhenExclusiveIsHeld() {
        val gate = MaintenanceGate()
        val coordinator = PdfTransferCoordinator(scope = kotlinx.coroutines.CoroutineScope(kotlinx.coroutines.Dispatchers.Unconfined), maintenanceGate = gate)
        val exclusive = gate.tryAcquireExclusive()!!
        val handle = coordinator.enqueue(attachment("A"), TransferKind.READER_OPEN)
        assertTrue(handle.result.getCompleted().exceptionOrNull() is TransferMaintenanceException)
        exclusive.close()
    }
}
