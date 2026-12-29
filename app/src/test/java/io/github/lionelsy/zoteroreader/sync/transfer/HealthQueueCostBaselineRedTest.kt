package io.github.lionelsy.zoteroreader.sync.transfer

import io.github.lionelsy.zoteroreader.data.db.AttachmentEntity
import io.github.lionelsy.zoteroreader.data.onedrive.OneDriveAuthException
import java.io.File
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Historical-cap red tests for [PdfTransferCoordinator] that compile against the baseline API
 * surface: they only use the public coordinator methods, the public queue snapshot and baseline
 * transfer models. They assert that completed history stays bounded at 256 rows while newest rows
 * are retained and active entries survive trimming; on the unfixed baseline the queue keeps every
 * terminal row, so every test here fails deterministically at runtime.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class HealthQueueCostBaselineRedTest {

    private fun attachment(key: String, title: String = "Paper $key") = AttachmentEntity(
        key = key,
        parentItemKey = "ITEM_$key",
        title = title,
        filename = "$key.pdf",
        contentType = "application/pdf"
    )

    @Test
    fun healthQueueCostPublicEnqueueTerminalHistoryIsBounded() = runTest {
        val coordinator = PdfTransferCoordinator(scope = backgroundScope)
        val resultFile = File("/tmp/health-queue-public.pdf")
        val total = 300
        repeat(total) { index ->
            coordinator.enqueue(
                attachment = attachment("K$index"),
                kind = TransferKind.TRANSLATION_BATCH,
                priority = TransferPriority.INTERACTIVE,
                resolver = { Result.success(resultFile) }
            )
        }
        runCurrent()

        val snapshot = coordinator.queue.value
        assertTrue(
            "terminal history must stay within 256 rows, was ${snapshot.items.size}",
            snapshot.items.size <= 256
        )
        val expectedKeys = (total - 256 until total).map { "K$it" }
        assertEquals(expectedKeys, snapshot.items.map { it.attachmentKey })
        assertTrue(snapshot.items.all { it.state == TransferItemState.SUCCEEDED })
        assertTrue("the oldest rows must be trimmed first", snapshot.items.none { it.attachmentKey == "K0" })
    }

    @Test
    fun healthQueueCostSourceStoppedHistoryStaysBoundedWithExactBatchCounts() = runTest {
        val coordinator = PdfTransferCoordinator(scope = backgroundScope)
        coordinator.createBatch(
            batchId = "B",
            label = "B",
            kind = TransferKind.TRANSLATION_BATCH
        )
        val gateA1 = CompletableDeferred<Result<File>>()
        val gateA2 = CompletableDeferred<Result<File>>()
        val authFailure: suspend () -> Result<File> =
            { Result.failure(OneDriveAuthException("expired")) }
        val suspendA1: suspend () -> Result<File> = { gateA1.await() }
        val suspendA2: suspend () -> Result<File> = { gateA2.await() }
        val success: suspend () -> Result<File> =
            { Result.success(File("/tmp/health-queue-skipped.pdf")) }
        for (index in 0..300) {
            val resolver = when (index) {
                0 -> authFailure
                1 -> suspendA1
                2 -> suspendA2
                else -> success
            }
            coordinator.enqueue(
                attachment = attachment("A$index"),
                kind = TransferKind.TRANSLATION_BATCH,
                priority = TransferPriority.INTERACTIVE,
                batchId = "B",
                resolver = resolver
            )
        }
        runCurrent()

        val snapshot = coordinator.queue.value
        assertEquals(258, snapshot.items.size)
        assertEquals(1, snapshot.failedCount)
        assertEquals(2, snapshot.activeCount)
        assertEquals(0, snapshot.queuedCount)
        assertEquals(
            setOf("A1", "A2"),
            snapshot.items.filter { it.state == TransferItemState.RUNNING }.map { it.attachmentKey }.toSet()
        )
        assertEquals(256, snapshot.items.count { it.state == TransferItemState.SKIPPED })
        val batch = snapshot.batches.single { it.id == "B" }
        assertEquals(1, batch.failedCount)
        assertEquals(298, batch.skippedCount)
        assertEquals(301, batch.totalCount)
        assertEquals(0, batch.completedCount)

        gateA1.complete(Result.success(File("/tmp/health-queue-a1.pdf")))
        gateA2.complete(Result.success(File("/tmp/health-queue-a2.pdf")))
        runCurrent()
    }

    @Test
    fun healthQueueCostCancelledHistoryIsBoundedAfterCancelAll() = runTest {
        val coordinator = PdfTransferCoordinator(scope = backgroundScope)
        coordinator.createBatch(
            batchId = "B",
            label = "B",
            kind = TransferKind.TRANSLATION_BATCH
        )
        repeat(500) { index ->
            coordinator.enqueue(
                attachment = attachment("C$index"),
                kind = TransferKind.TRANSLATION_BATCH,
                priority = TransferPriority.INTERACTIVE,
                batchId = "B",
                resolver = { awaitCancellation() }
            )
        }
        val beforeCancel = coordinator.queue.value
        assertEquals(3, beforeCancel.activeCount)
        assertEquals(497, beforeCancel.queuedCount)
        assertEquals(
            (1..497).toList(),
            beforeCancel.items.filter { it.state == TransferItemState.QUEUED }.map { it.queuePosition }
        )

        coordinator.cancelAll()
        runCurrent()

        val snapshot = coordinator.queue.value
        assertEquals(256, snapshot.items.size)
        assertEquals(256, snapshot.items.count { it.state == TransferItemState.CANCELLED })
        assertEquals(0, snapshot.activeCount)
        assertEquals(0, snapshot.queuedCount)
        assertEquals(TransferBatchState.CANCELLED, snapshot.batches.single { it.id == "B" }.state)
    }
}
