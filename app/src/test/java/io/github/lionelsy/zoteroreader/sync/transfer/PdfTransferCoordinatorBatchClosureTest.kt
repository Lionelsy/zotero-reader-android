package io.github.lionelsy.zoteroreader.sync.transfer

import io.github.lionelsy.zoteroreader.ResourceFileAppStrings
import io.github.lionelsy.zoteroreader.data.db.AttachmentEntity
import io.github.lionelsy.zoteroreader.data.onedrive.DownloadCancelledException
import io.github.lionelsy.zoteroreader.data.onedrive.FakeAttachmentCacheMetadataStore
import io.github.lionelsy.zoteroreader.data.onedrive.OneDriveAuthException
import io.github.lionelsy.zoteroreader.data.onedrive.PdfCacheManager
import io.github.lionelsy.zoteroreader.data.onedrive.SafeDownloadException
import io.github.lionelsy.zoteroreader.data.onedrive.TranslationAttachmentTarget
import io.github.lionelsy.zoteroreader.data.onedrive.TranslationBatchExecutionRequest
import io.github.lionelsy.zoteroreader.data.onedrive.TranslationItemProgress
import io.github.lionelsy.zoteroreader.data.onedrive.TranslationItemState
import io.github.lionelsy.zoteroreader.data.prefs.AppPreferences
import io.github.lionelsy.zoteroreader.domain.DownloadState
import io.github.lionelsy.zoteroreader.domain.OneDriveFileService
import io.github.lionelsy.zoteroreader.sync.MaintenanceGate
import io.github.lionelsy.zoteroreader.domain.translation.TranslationEvidence
import io.github.lionelsy.zoteroreader.domain.translation.TranslationFormat
import io.github.lionelsy.zoteroreader.domain.translation.TranslationSelectionPolicy
import java.io.File
import java.io.IOException
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

/**
 * DESIGN-B §5.2.2 batch closure matrix for [PdfTransferCoordinator]: read-only batch closure
 * queries, bounded tombstones, close reasons, completed-batch protection, shared detach,
 * retry generation/rollback, and the batch publication tick wake-up.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class PdfTransferCoordinatorBatchClosureTest {

    @get:Rule
    val tempFolder = TemporaryFolder()

    private fun pdfAttachment(key: String): AttachmentEntity = AttachmentEntity(
        key = key,
        parentItemKey = "ITEM_$key",
        filename = "Paper.pdf",
        contentType = "application/pdf"
    )

    private class FakeFileService : OneDriveFileService {
        override val downloadStates = MutableStateFlow<Map<String, DownloadState>>(emptyMap())
        val keys = mutableListOf<String>()
        val cancelledKeys = mutableListOf<String>()
        val gates = mutableMapOf<String, CompletableDeferred<Result<File>>>()

        override suspend fun ensureCachedAttachment(attachment: AttachmentEntity): Result<File> {
            keys += attachment.key
            return gates[attachment.key]?.await() ?: Result.success(File("/tmp/${attachment.key}.pdf"))
        }

        override suspend fun redownloadAttachment(attachment: AttachmentEntity): Result<File> {
            keys += attachment.key
            return gates[attachment.key]?.await() ?: Result.success(File("/tmp/${attachment.key}.pdf"))
        }

        override fun cancelDownload(attachmentKey: String) {
            cancelledKeys += attachmentKey
        }
    }

    private class CoordinatorFixture(scope: CoroutineScope) {
        var startAttempts = 0
        var starts = 0
        var stops = 0
        var failStartAt = 0
        var onStart: () -> Unit = {}
        val gate = MaintenanceGate()
        val fakeService = FakeFileService()
        val tracker = ForegroundWorkTracker(
            startService = {
                startAttempts++
                if (startAttempts == failStartAt) throw CancellationException("start boom")
                starts++
                onStart()
            },
            stopService = { stops++ }
        )
        val coordinator = PdfTransferCoordinator(
            scope = scope,
            fileServiceProvider = { fakeService },
            maintenanceGate = gate,
            workTracker = tracker
        )

        fun assertQuiescent() {
            assertEquals(0, gate.activeSharedCount)
            assertEquals(starts, stops)
            assertEquals(AppWorkSnapshot(), tracker.snapshot.value)
        }
    }

    @Test
    fun isBatchClosedReflectsCancelFinalizeSourceFailureAndCancelAll() = runTest {
        val fixture = CoordinatorFixture(backgroundScope)
        val coordinator = fixture.coordinator

        coordinator.createBatch("B_cancel", "B_cancel", TransferKind.TRANSLATION_BATCH, deferFinalization = false)
        coordinator.createBatch("B_final", "B_final", TransferKind.TRANSLATION_BATCH, deferFinalization = true)
        coordinator.createBatch("B_src", "B_src", TransferKind.TRANSLATION_BATCH, deferFinalization = false)
        coordinator.createBatch("B_all", "B_all", TransferKind.TRANSLATION_BATCH, deferFinalization = false)
        coordinator.cancelBatch("B_cancel")
        coordinator.finalizeBatch("B_final", emptySet())
        val failed = coordinator.enqueue(
            pdfAttachment("SRC00001"),
            TransferKind.TRANSLATION_BATCH,
            batchId = "B_src",
            resolver = { Result.failure(OneDriveAuthException("expired")) }
        )
        runCurrent()
        assertEquals(TransferItemState.FAILED, coordinator.queue.value.items.single { it.id == failed.transferId }.state)

        val beforeOpenQuery = coordinator.queue.value
        assertFalse(coordinator.isBatchClosed("B_open"))
        assertEquals(beforeOpenQuery, coordinator.queue.value)

        coordinator.cancelAll()
        runCurrent()

        val beforeQueries = coordinator.queue.value
        assertTrue(coordinator.isBatchClosed("B_cancel"))
        assertTrue(coordinator.isBatchClosed("B_final"))
        assertTrue(coordinator.isBatchClosed("B_src"))
        assertTrue(coordinator.isBatchClosed("B_all"))
        assertFalse(coordinator.isBatchClosed("B_open"))
        assertEquals(beforeQueries, coordinator.queue.value)
        assertTrue(coordinator.queue.value.batches.none { it.id == "B_open" })

        coordinator.createBatch("B_open", "B_open", TransferKind.TRANSLATION_BATCH, deferFinalization = false)
        assertFalse(coordinator.isBatchClosed("B_open"))
        coordinator.cancelBatch("B_open")
        assertTrue(coordinator.isBatchClosed("B_open"))
        fixture.assertQuiescent()
    }

    @Test
    fun isBatchClosedIsTrueForATombstonedUnknownBatchAndForClearedBatches() = runTest {
        val fixture = CoordinatorFixture(backgroundScope)
        val coordinator = fixture.coordinator

        coordinator.cancelBatch("UNK1")
        coordinator.createBatch("B_closed", "B_closed", TransferKind.TRANSLATION_BATCH, deferFinalization = false)
        coordinator.cancelBatch("B_closed")
        assertTrue(coordinator.isBatchClosed("UNK1"))
        assertTrue(coordinator.isBatchClosed("B_closed"))

        coordinator.clearFinished()
        assertTrue(coordinator.isBatchClosed("UNK1"))
        assertTrue(coordinator.isBatchClosed("B_closed"))
        assertTrue(coordinator.queue.value.batches.none { it.id == "UNK1" || it.id == "B_closed" })
        assertTrue(coordinator.queue.value.batches.isEmpty())
        fixture.assertQuiescent()
    }

    @Test
    fun isBatchCancelledIsTrueForAnUnknownBatchAndFalseAfterSourceFailureClose() = runTest {
        val fixture = CoordinatorFixture(backgroundScope)
        val coordinator = fixture.coordinator

        assertTrue(coordinator.isBatchCancelled("UNK2"))

        coordinator.createBatch("B_src", "B_src", TransferKind.TRANSLATION_BATCH, deferFinalization = false)
        val failed = coordinator.enqueue(
            pdfAttachment("SRC00002"),
            TransferKind.TRANSLATION_BATCH,
            batchId = "B_src",
            resolver = { Result.failure(OneDriveAuthException("expired")) }
        )
        runCurrent()
        assertEquals(TransferItemState.FAILED, coordinator.queue.value.items.single { it.id == failed.transferId }.state)

        coordinator.createBatch("B_cancel", "B_cancel", TransferKind.TRANSLATION_BATCH, deferFinalization = false)
        coordinator.cancelBatch("B_cancel")

        assertFalse(coordinator.isBatchCancelled("B_src"))
        assertTrue(coordinator.isBatchCancelled("B_cancel"))
        assertTrue(coordinator.isBatchClosed("B_src"))
        fixture.assertQuiescent()
    }

    @Test
    fun awaitBatchCancelledReturnsImmediatelyForCancelBatch() = runTest {
        val fixture = CoordinatorFixture(backgroundScope)
        val coordinator = fixture.coordinator

        coordinator.createBatch("B1", "B1", TransferKind.TRANSLATION_BATCH, deferFinalization = false)
        coordinator.cancelBatch("B1")
        val a = async { coordinator.awaitBatchCancelled("B1") }
        runCurrent()
        assertTrue(a.isCompleted)
        withTimeout(1_000) { a.await() }
        fixture.assertQuiescent()
    }

    @Test
    fun awaitBatchCancelledSuspendsUntilCancelAllAndNeverForAFinalizedBatch() = runTest {
        val fixture = CoordinatorFixture(backgroundScope)
        val coordinator = fixture.coordinator

        coordinator.createBatch("B2", "B2", TransferKind.TRANSLATION_BATCH, deferFinalization = true)
        val a = async { coordinator.awaitBatchCancelled("B2") }
        runCurrent()
        assertFalse(a.isCompleted)

        coordinator.finalizeBatch("B2", emptySet())
        runCurrent()
        assertEquals(
            TransferBatchState.COMPLETED_WITH_FAILURES,
            coordinator.queue.value.batches.single { it.id == "B2" }.state
        )
        assertFalse(coordinator.isBatchCancelled("B2"))
        assertFalse(a.isCompleted)

        coordinator.cancelAll()
        runCurrent()
        assertEquals(
            TransferBatchState.CANCELLED,
            coordinator.queue.value.batches.single { it.id == "B2" }.state
        )
        assertTrue(a.isCompleted)
        withTimeout(1_000) { a.await() }

        coordinator.createBatch("B3", "B3", TransferKind.TRANSLATION_BATCH, deferFinalization = true)
        val b = async { coordinator.awaitBatchCancelled("B3") }
        runCurrent()
        assertFalse(b.isCompleted)
        coordinator.finalizeBatch("B3", emptySet())
        runCurrent()
        assertFalse(b.isCompleted)
        b.cancel()
        runCurrent()
        assertTrue(b.isCancelled)
        fixture.assertQuiescent()
    }

    @Test
    fun awaitBatchCancelledReturnsImmediatelyForAMissingBatchId() = runTest {
        val fixture = CoordinatorFixture(backgroundScope)
        val coordinator = fixture.coordinator

        val a = async { coordinator.awaitBatchCancelled("NO-SUCH") }
        runCurrent()
        assertTrue(a.isCompleted)
        withTimeout(1_000) { a.await() }
        fixture.assertQuiescent()
    }

    @Test
    fun tombstonesAreBoundedTo128AndEvictTheOldest() = runTest {
        val fixture = CoordinatorFixture(backgroundScope)
        val coordinator = fixture.coordinator

        val ids = (1..130).map { "T" + it.toString().padStart(4, '0') }
        for (id in ids) {
            assertFalse(coordinator.cancelBatch(id))
        }
        assertFalse(coordinator.isBatchClosed("T0001"))
        assertFalse(coordinator.isBatchClosed("T0002"))
        assertTrue(coordinator.isBatchClosed("T0003"))
        assertTrue(coordinator.isBatchClosed("T0020"))
        assertTrue(coordinator.isBatchClosed("T0130"))

        assertFalse(coordinator.cancelBatch("T0001"))
        assertTrue(coordinator.isBatchClosed("T0001"))
        assertFalse(coordinator.isBatchClosed("T0002"))
        assertFalse(coordinator.isBatchClosed("T0003"))
        assertTrue(coordinator.isBatchClosed("T0004"))
        assertTrue(coordinator.isBatchClosed("T0020"))
        assertTrue(coordinator.isBatchClosed("T0130"))
        assertTrue(coordinator.queue.value.batches.none { it.id in ids.toSet() })
        assertTrue(coordinator.queue.value.batches.isEmpty())
        fixture.assertQuiescent()
    }

    @Test
    fun clearQueueForMaintenanceClearsTombstonesForANewGeneration() = runTest {
        val fixture = CoordinatorFixture(backgroundScope)
        val coordinator = fixture.coordinator

        assertFalse(coordinator.cancelBatch("TW1"))
        assertTrue(coordinator.isBatchClosed("TW1"))
        val token = coordinator.beginMaintenance(TransferMaintenanceReason.CLEAR_ALL)
        assertTrue(coordinator.cancelAllAndAwait(1_000L))
        token.close()
        assertFalse(coordinator.isBatchClosed("TW1"))

        var resolverRuns = 0
        coordinator.createBatch("TW1", "TW1", TransferKind.TRANSLATION_BATCH, deferFinalization = false)
        val handle = coordinator.enqueue(
            pdfAttachment("TW100001"),
            TransferKind.TRANSLATION_BATCH,
            priority = TransferPriority.USER_BATCH,
            batchId = "TW1",
            resolver = { resolverRuns++; Result.success(File("/tmp/tw1.pdf")) }
        )
        runCurrent()
        assertEquals(1, resolverRuns)
        assertTrue(handle.result.isCompleted)
        assertTrue(handle.result.getCompleted().isSuccess)
        assertEquals(
            TransferBatchState.COMPLETED,
            coordinator.queue.value.batches.single { it.id == "TW1" }.state
        )
        fixture.assertQuiescent()
    }

    @Test
    fun retryItemOnAClosedBatchCreatesANewGenerationAndKeepsOldBatchClosed() = runTest {
        val fixture = CoordinatorFixture(backgroundScope)
        val coordinator = fixture.coordinator
        val ok = Result.success(File("/tmp/ok.pdf"))

        coordinator.createBatch("b", "b", TransferKind.TRANSLATION_BATCH, deferFinalization = false)
        var calls = 0
        val handle = coordinator.enqueue(
            pdfAttachment("R2000001"),
            TransferKind.TRANSLATION_BATCH,
            batchId = "b",
            resolver = {
                calls++
                if (calls == 1) Result.failure(IOException("first attempt")) else ok
            }
        )
        runCurrent()
        val transferId = handle.transferId
        val failed = coordinator.queue.value.items.single { it.id == transferId }
        assertEquals(TransferItemState.FAILED, failed.state)
        assertTrue(failed.retryable)

        assertFalse(coordinator.cancelBatch("b"))
        val retry = coordinator.retryItem(transferId)
        assertNotNull(retry)
        val retryHandle = retry!!
        assertEquals(transferId, retryHandle.transferId)
        runCurrent()

        val newId = coordinator.queue.value.batches.map { it.id }.single { it != "b" }
        assertTrue(newId.startsWith("b#g"))
        assertTrue(coordinator.isBatchClosed("b"))
        assertFalse(coordinator.isBatchClosed(newId))
        assertEquals(
            TransferBatchState.CANCELLED,
            coordinator.queue.value.batches.single { it.id == "b" }.state
        )
        assertEquals(
            TransferBatchState.COMPLETED,
            coordinator.queue.value.batches.single { it.id == newId }.state
        )
        assertTrue(retryHandle.result.isCompleted)
        assertTrue(retryHandle.result.getCompleted().isSuccess)
        assertEquals(TransferItemState.SUCCEEDED, coordinator.queue.value.items.single { it.id == transferId }.state)

        var lateRuns = 0
        val lateHandle = coordinator.enqueue(
            pdfAttachment("LATE-R2"),
            TransferKind.TRANSLATION_BATCH,
            priority = TransferPriority.USER_BATCH,
            batchId = "b",
            resolver = { lateRuns++; ok }
        )
        assertTrue(lateHandle.result.isCompleted)
        assertTrue(lateHandle.result.getCompleted().exceptionOrNull() is DownloadCancelledException)
        assertEquals(0, lateRuns)
        assertTrue(coordinator.queue.value.items.none { it.attachmentKey == "LATE-R2" })
        runCurrent()
        assertEquals(0, lateRuns)
        fixture.assertQuiescent()
    }

    @Test
    fun creatingABatchWithALiveClosedRecordIsIgnoredUntilClearFinishedThenOpensANewGeneration() = runTest {
        val fixture = CoordinatorFixture(backgroundScope)
        val coordinator = fixture.coordinator
        val ok = Result.success(File("/tmp/ok.pdf"))

        coordinator.createBatch("b", "b", TransferKind.TRANSLATION_BATCH, deferFinalization = true)
        coordinator.cancelBatch("b")
        assertEquals(
            TransferBatchState.CANCELLED,
            coordinator.queue.value.batches.single { it.id == "b" }.state
        )
        coordinator.createBatch("b", "b", TransferKind.TRANSLATION_BATCH, deferFinalization = false)
        coordinator.createBatch("b", "b", TransferKind.TRANSLATION_BATCH, deferFinalization = false)
        assertEquals(1, coordinator.queue.value.batches.size)
        assertEquals(
            TransferBatchState.CANCELLED,
            coordinator.queue.value.batches.single { it.id == "b" }.state
        )
        assertTrue(coordinator.isBatchClosed("b"))

        var lateRuns = 0
        val lateC1 = coordinator.enqueue(
            pdfAttachment("LATE-C1"),
            TransferKind.TRANSLATION_BATCH,
            priority = TransferPriority.USER_BATCH,
            batchId = "b",
            resolver = { lateRuns++; ok }
        )
        assertTrue(lateC1.result.isCompleted)
        assertTrue(lateC1.result.getCompleted().exceptionOrNull() is DownloadCancelledException)
        assertEquals(0, lateRuns)
        assertTrue(coordinator.queue.value.items.none { it.attachmentKey == "LATE-C1" })
        assertEquals(
            TransferBatchState.CANCELLED,
            coordinator.queue.value.batches.single { it.id == "b" }.state
        )

        coordinator.clearFinished()
        assertTrue(coordinator.queue.value.batches.none { it.id == "b" })
        assertTrue(coordinator.isBatchClosed("b"))
        val lateC2 = coordinator.enqueue(
            pdfAttachment("LATE-C2"),
            TransferKind.TRANSLATION_BATCH,
            priority = TransferPriority.USER_BATCH,
            batchId = "b",
            resolver = { lateRuns++; ok }
        )
        assertTrue(lateC2.result.isCompleted)
        assertTrue(lateC2.result.getCompleted().exceptionOrNull() is DownloadCancelledException)
        assertEquals(0, lateRuns)
        assertTrue(coordinator.queue.value.items.none { it.attachmentKey == "LATE-C2" })

        var resolverRuns = 0
        coordinator.createBatch("b", "b", TransferKind.TRANSLATION_BATCH, deferFinalization = false)
        assertFalse(coordinator.isBatchClosed("b"))
        val handle = coordinator.enqueue(
            pdfAttachment("K"),
            TransferKind.TRANSLATION_BATCH,
            batchId = "b",
            resolver = { resolverRuns++; ok }
        )
        runCurrent()
        assertEquals(1, resolverRuns)
        assertTrue(handle.result.isCompleted)
        assertTrue(handle.result.getCompleted().isSuccess)
        assertEquals(TransferItemState.SUCCEEDED, coordinator.queue.value.items.single().state)
        assertEquals("K", coordinator.queue.value.items.single().attachmentKey)
        assertEquals(
            TransferBatchState.COMPLETED,
            coordinator.queue.value.batches.single { it.id == "b" }.state
        )
        fixture.assertQuiescent()
    }

    @Test
    fun sharedDetachKeepsTheEntryInTheOtherBatchAndReportsTheDetachAsAChange() = runTest {
        val fixture = CoordinatorFixture(backgroundScope)
        val coordinator = fixture.coordinator
        val resolverGate = CompletableDeferred<Result<File>>()
        val file = File("/tmp/shared-detach.pdf")
        var batchRuns = 0

        coordinator.createBatch("A", "A", TransferKind.TRANSLATION_BATCH, deferFinalization = true)
        coordinator.createBatch("B", "B", TransferKind.TRANSLATION_BATCH)
        val handleA = coordinator.enqueue(
            pdfAttachment("K"),
            TransferKind.TRANSLATION_BATCH,
            batchId = "A",
            resolver = { resolverGate.await() }
        )
        runCurrent()
        assertEquals(
            TransferItemState.RUNNING,
            coordinator.queue.value.items.single { it.attachmentKey == "K" }.state
        )
        val handleB = coordinator.enqueue(
            pdfAttachment("K"),
            TransferKind.TRANSLATION_BATCH,
            batchId = "B",
            resolver = { batchRuns++; Result.success(file) }
        )
        assertEquals(handleA.transferId, handleB.transferId)
        runCurrent()
        val joined = coordinator.queue.value.items.single { it.attachmentKey == "K" }
        assertEquals(TransferItemState.RUNNING, joined.state)
        assertEquals(setOf("A", "B"), joined.batchIds)
        assertEquals("A", joined.batchId)
        assertEquals(0, batchRuns)

        assertTrue(coordinator.cancelBatch("A"))
        val detached = coordinator.queue.value.items.single { it.attachmentKey == "K" }
        assertEquals(TransferItemState.RUNNING, detached.state)
        assertEquals(setOf("B"), detached.batchIds)
        assertEquals("B", detached.batchId)
        assertEquals(
            TransferBatchState.CANCELLED,
            coordinator.queue.value.batches.single { it.id == "A" }.state
        )
        assertEquals(
            TransferBatchState.RUNNING,
            coordinator.queue.value.batches.single { it.id == "B" }.state
        )
        assertTrue(coordinator.isBatchClosed("A"))
        assertFalse(coordinator.isBatchClosed("B"))
        assertFalse(coordinator.isBatchCancelled("B"))

        resolverGate.complete(Result.success(file))
        runCurrent()
        assertTrue(handleA.result.isCompleted)
        assertTrue(handleA.result.getCompleted().isSuccess)
        assertTrue(handleB.result.isCompleted)
        assertTrue(handleB.result.getCompleted().isSuccess)
        assertEquals(file, handleB.result.getCompleted().getOrNull())
        assertEquals(
            TransferItemState.SUCCEEDED,
            coordinator.queue.value.items.single { it.attachmentKey == "K" }.state
        )
        assertEquals(
            TransferBatchState.COMPLETED,
            coordinator.queue.value.batches.single { it.id == "B" }.state
        )
        assertEquals(
            TransferBatchState.CANCELLED,
            coordinator.queue.value.batches.single { it.id == "A" }.state
        )
        assertEquals(0, batchRuns)
        fixture.assertQuiescent()
    }

    @Test
    fun snapshotRestoreAfterARetryRollbackRemovesTheGeneratedBatchAndRestoresMembership() = runTest {
        val fixture = CoordinatorFixture(backgroundScope)
        fixture.failStartAt = 2
        val coordinator = fixture.coordinator
        val ok = Result.success(File("/tmp/ok.pdf"))

        coordinator.createBatch("b", "b", TransferKind.TRANSLATION_BATCH, deferFinalization = false)
        var attempts = 0
        val handle = coordinator.enqueue(
            pdfAttachment("R1000001"),
            TransferKind.TRANSLATION_BATCH,
            batchId = "b",
            resolver = {
                attempts++
                if (attempts == 1) Result.failure(IOException("first attempt")) else ok
            }
        )
        runCurrent()
        val transferId = handle.transferId
        val failed = coordinator.queue.value.items.single { it.id == transferId }
        assertEquals(TransferItemState.FAILED, failed.state)
        assertTrue(failed.retryable)
        assertEquals(setOf("b"), failed.batchIds)
        assertEquals("b", failed.batchId)
        assertEquals(1, fixture.startAttempts)
        assertEquals(1, fixture.starts)

        assertFalse(coordinator.cancelBatch("b"))
        assertEquals(
            TransferBatchState.CANCELLED,
            coordinator.queue.value.batches.single { it.id == "b" }.state
        )

        fixture.tracker.onSystemTimeout()
        val thrown = assertThrows(CancellationException::class.java) {
            coordinator.retryItem(transferId)
            Unit
        }
        assertEquals("start boom", thrown.message)
        runCurrent()

        val restored = coordinator.queue.value.items.single { it.id == transferId }
        assertEquals(TransferItemState.FAILED, restored.state)
        assertTrue(restored.retryable)
        assertEquals(setOf("b"), restored.batchIds)
        assertEquals("b", restored.batchId)
        assertTrue(coordinator.queue.value.batches.none { it.id.startsWith("b#g") })
        assertEquals(
            TransferBatchState.CANCELLED,
            coordinator.queue.value.batches.single { it.id == "b" }.state
        )
        assertTrue(coordinator.isBatchClosed("b"))

        var lateRuns = 0
        val lateHandle = coordinator.enqueue(
            pdfAttachment("LATE-R1"),
            TransferKind.TRANSLATION_BATCH,
            priority = TransferPriority.USER_BATCH,
            batchId = "b",
            resolver = { lateRuns++; ok }
        )
        assertTrue(lateHandle.result.isCompleted)
        assertTrue(lateHandle.result.getCompleted().exceptionOrNull() is DownloadCancelledException)
        assertEquals(0, lateRuns)
        assertTrue(coordinator.queue.value.items.none { it.attachmentKey == "LATE-R1" })
        runCurrent()
        assertEquals(0, lateRuns)

        fixture.assertQuiescent()
        assertEquals(2, fixture.startAttempts)
        assertEquals(1, fixture.starts)
        assertEquals(1, fixture.stops)
    }

    @Test
    fun cancelAllClosesEmptyAndDeferredBatchesAndPublishesCancelled() = runTest {
        val fixture = CoordinatorFixture(backgroundScope)
        val coordinator = fixture.coordinator
        val resolverGate = CompletableDeferred<Result<File>>()

        coordinator.createBatch("empty-defer", "empty-defer", TransferKind.TRANSLATION_BATCH, deferFinalization = true)
        coordinator.createBatch("run-defer", "run-defer", TransferKind.TRANSLATION_BATCH, deferFinalization = true)
        val handle = coordinator.enqueue(
            pdfAttachment("RUN00001"),
            TransferKind.TRANSLATION_BATCH,
            batchId = "run-defer",
            resolver = { resolverGate.await() }
        )
        runCurrent()
        assertEquals(
            TransferItemState.RUNNING,
            coordinator.queue.value.items.single { it.attachmentKey == "RUN00001" }.state
        )

        coordinator.cancelAll()
        runCurrent()

        assertTrue(coordinator.isBatchClosed("empty-defer"))
        assertTrue(coordinator.isBatchClosed("run-defer"))
        val emptyBatch = coordinator.queue.value.batches.single { it.id == "empty-defer" }
        val runBatch = coordinator.queue.value.batches.single { it.id == "run-defer" }
        assertEquals(TransferBatchState.CANCELLED, emptyBatch.state)
        assertEquals(TransferBatchState.CANCELLED, runBatch.state)
        assertFalse(emptyBatch.shouldNotifyCompletion)
        assertFalse(runBatch.shouldNotifyCompletion)
        assertEquals(TransferItemState.CANCELLED, coordinator.queue.value.items.single().state)
        assertTrue(coordinator.queue.value.items.none {
            it.state == TransferItemState.QUEUED || it.state == TransferItemState.RUNNING
        })
        assertTrue(handle.result.isCompleted)
        assertTrue(handle.result.getCompleted().exceptionOrNull() is DownloadCancelledException)
        fixture.assertQuiescent()

        val a = async { coordinator.awaitBatchCancelled("empty-defer") }
        val b = async { coordinator.awaitBatchCancelled("run-defer") }
        runCurrent()
        assertTrue(a.isCompleted)
        assertTrue(b.isCompleted)
        withTimeout(1_000) {
            a.await()
            b.await()
        }
        assertTrue(coordinator.isBatchCancelled("empty-defer"))
        assertTrue(coordinator.isBatchCancelled("run-defer"))
        fixture.assertQuiescent()
    }

    @Test
    fun cancelBatchOnACompletedAllSucceededBatchKeepsCompletedAndClosesAdmission() = runTest {
        val fixture = CoordinatorFixture(backgroundScope)
        val coordinator = fixture.coordinator
        val ok = Result.success(File("/tmp/d1.pdf"))

        coordinator.createBatch("b-done", "b-done", TransferKind.TRANSLATION_BATCH, deferFinalization = false)
        val done = coordinator.enqueue(
            pdfAttachment("D1"),
            TransferKind.TRANSLATION_BATCH,
            priority = TransferPriority.USER_BATCH,
            batchId = "b-done",
            resolver = { ok }
        )
        runCurrent()
        assertTrue(done.result.isCompleted)
        assertTrue(done.result.getCompleted().isSuccess)
        val before = coordinator.queue.value.batches.single()
        assertEquals("b-done", before.id)
        assertEquals(TransferBatchState.COMPLETED, before.state)
        assertTrue(before.shouldNotifyCompletion)
        assertEquals(1, before.completedCount)

        assertFalse(coordinator.cancelBatch("b-done"))
        runCurrent()
        val after = coordinator.queue.value.batches.single { it.id == "b-done" }
        assertEquals(TransferBatchState.COMPLETED, after.state)
        assertTrue(after.shouldNotifyCompletion)
        assertEquals(1, after.completedCount)
        assertTrue(coordinator.isBatchClosed("b-done"))
        assertFalse(coordinator.isBatchCancelled("b-done"))

        var lateStarts = 0
        val lateHandle = coordinator.enqueue(
            pdfAttachment("LATE-D1"),
            TransferKind.TRANSLATION_BATCH,
            priority = TransferPriority.USER_BATCH,
            batchId = "b-done",
            resolver = { lateStarts++; Result.success(File("/tmp/late-d1.pdf")) }
        )
        assertTrue(lateHandle.result.isCompleted)
        assertTrue(lateHandle.result.getCompleted().exceptionOrNull() is DownloadCancelledException)
        assertEquals(0, lateStarts)
        runCurrent()
        assertEquals(0, lateStarts)
        assertTrue(coordinator.queue.value.items.none { it.attachmentKey == "LATE-D1" })
        val onlyItem = coordinator.queue.value.items.single()
        assertEquals(done.transferId, onlyItem.id)
        assertEquals(TransferItemState.SUCCEEDED, onlyItem.state)
        fixture.assertQuiescent()
    }

    @Test
    fun cancelAllOnACompletedAllSucceededBatchKeepsCompletedWhileClosingOtherBatches() = runTest {
        val fixture = CoordinatorFixture(backgroundScope)
        val coordinator = fixture.coordinator
        val runGate = CompletableDeferred<Result<File>>()
        val ok = Result.success(File("/tmp/d2.pdf"))

        coordinator.createBatch("b-done2", "b-done2", TransferKind.TRANSLATION_BATCH, deferFinalization = false)
        coordinator.enqueue(
            pdfAttachment("D2"),
            TransferKind.TRANSLATION_BATCH,
            priority = TransferPriority.USER_BATCH,
            batchId = "b-done2",
            resolver = { ok }
        )
        coordinator.createBatch("b-run2", "b-run2", TransferKind.TRANSLATION_BATCH, deferFinalization = false)
        coordinator.enqueue(
            pdfAttachment("R2"),
            TransferKind.TRANSLATION_BATCH,
            priority = TransferPriority.USER_BATCH,
            batchId = "b-run2",
            resolver = { runGate.await() }
        )
        runCurrent()
        assertEquals(
            TransferBatchState.COMPLETED,
            coordinator.queue.value.batches.single { it.id == "b-done2" }.state
        )
        assertEquals(
            TransferBatchState.RUNNING,
            coordinator.queue.value.batches.single { it.id == "b-run2" }.state
        )

        coordinator.cancelAll()
        runCurrent()

        val doneBatch = coordinator.queue.value.batches.single { it.id == "b-done2" }
        assertEquals(TransferBatchState.COMPLETED, doneBatch.state)
        assertTrue(doneBatch.shouldNotifyCompletion)
        assertEquals(1, doneBatch.completedCount)
        assertTrue(coordinator.isBatchClosed("b-done2"))
        assertFalse(coordinator.isBatchCancelled("b-done2"))
        val runBatch = coordinator.queue.value.batches.single { it.id == "b-run2" }
        assertEquals(TransferBatchState.CANCELLED, runBatch.state)
        assertFalse(runBatch.shouldNotifyCompletion)
        assertTrue(coordinator.isBatchClosed("b-run2"))
        assertTrue(coordinator.isBatchCancelled("b-run2"))
        assertEquals(
            TransferItemState.SUCCEEDED,
            coordinator.queue.value.items.single { it.attachmentKey == "D2" }.state
        )
        assertEquals(
            TransferItemState.CANCELLED,
            coordinator.queue.value.items.single { it.attachmentKey == "R2" }.state
        )

        var lateRuns = 0
        val lateHandle = coordinator.enqueue(
            pdfAttachment("LATE-D2"),
            TransferKind.TRANSLATION_BATCH,
            priority = TransferPriority.USER_BATCH,
            batchId = "b-done2",
            resolver = { lateRuns++; ok }
        )
        assertTrue(lateHandle.result.isCompleted)
        assertTrue(lateHandle.result.getCompleted().exceptionOrNull() is DownloadCancelledException)
        assertEquals(0, lateRuns)
        runCurrent()
        assertEquals(0, lateRuns)
        assertTrue(coordinator.queue.value.items.none { it.attachmentKey == "LATE-D2" })
        fixture.assertQuiescent()
    }

    @Test
    fun retryingAnItemAfterAReaderJoinedIsOwnedByTheNewGenerationAndCancellable() = runTest {
        val fixture = CoordinatorFixture(backgroundScope)
        val coordinator = fixture.coordinator
        val stage1 = CompletableDeferred<Unit>()
        val stage2 = CompletableDeferred<Unit>()
        val stage: (Int) -> CompletableDeferred<Unit> = { round -> if (round == 1) stage1 else stage2 }
        val readerFile = File("/tmp/own-reader.pdf")
        val ok = Result.success(File("/tmp/own-batch.pdf"))
        var readerRuns = 0
        var batchRuns = 0

        val readerHandle = coordinator.enqueue(
            pdfAttachment("OWN0001"),
            TransferKind.READER_OPEN,
            batchId = null,
            resolver = {
                readerRuns++
                val round = readerRuns
                stage(round).await()
                if (round == 1) Result.failure(IOException("first")) else Result.success(readerFile)
            }
        )
        runCurrent()
        assertEquals(
            TransferItemState.RUNNING,
            coordinator.queue.value.items.single { it.attachmentKey == "OWN0001" }.state
        )
        assertEquals(1, readerRuns)

        coordinator.createBatch("b-own", "b-own", TransferKind.TRANSLATION_BATCH, deferFinalization = true)
        val batchHandle = coordinator.enqueue(
            pdfAttachment("OWN0001"),
            TransferKind.TRANSLATION_BATCH,
            batchId = "b-own",
            resolver = { batchRuns++; ok }
        )
        assertEquals(readerHandle.transferId, batchHandle.transferId)
        val joined = coordinator.queue.value.items.single { it.attachmentKey == "OWN0001" }
        assertEquals(TransferItemState.RUNNING, joined.state)
        assertEquals(setOf("b-own"), joined.batchIds)
        assertEquals("b-own", joined.batchId)
        assertEquals(0, batchRuns)

        stage1.complete(Unit)
        runCurrent()
        val failed = coordinator.queue.value.items.single { it.attachmentKey == "OWN0001" }
        assertEquals(TransferItemState.FAILED, failed.state)
        assertTrue(failed.retryable)
        assertEquals(1, readerRuns)
        assertEquals(0, batchRuns)

        val transferId = readerHandle.transferId
        assertFalse(coordinator.cancelBatch("b-own"))
        val retry = coordinator.retryItem(transferId)
        assertNotNull(retry)
        val retryHandle = retry!!
        runCurrent()
        assertEquals(2, readerRuns)
        assertEquals(0, batchRuns)
        assertEquals(
            TransferItemState.RUNNING,
            coordinator.queue.value.items.single { it.id == transferId }.state
        )
        val newId = coordinator.queue.value.batches.map { it.id }.single { it != "b-own" }
        assertTrue(newId.startsWith("b-own#g"))
        assertTrue(coordinator.isBatchClosed("b-own"))
        assertFalse(coordinator.isBatchClosed(newId))
        assertEquals(
            TransferBatchState.CANCELLED,
            coordinator.queue.value.batches.single { it.id == "b-own" }.state
        )

        assertTrue(coordinator.cancelBatch(newId))
        runCurrent()
        assertEquals(
            TransferItemState.CANCELLED,
            coordinator.queue.value.items.single { it.id == transferId }.state
        )
        assertTrue(retryHandle.result.isCompleted)
        val retryResult = retryHandle.result.await()
        assertTrue(retryResult.isFailure)
        assertTrue(retryResult.exceptionOrNull() is DownloadCancelledException)
        assertEquals(
            TransferBatchState.CANCELLED,
            coordinator.queue.value.batches.single { it.id == newId }.state
        )
        assertFalse(coordinator.queue.value.batches.single { it.id == newId }.shouldNotifyCompletion)
        assertEquals(
            TransferBatchState.CANCELLED,
            coordinator.queue.value.batches.single { it.id == "b-own" }.state
        )
        assertTrue(coordinator.isBatchClosed(newId))

        stage2.complete(Unit)
        runCurrent()
        assertEquals(
            TransferItemState.CANCELLED,
            coordinator.queue.value.items.single { it.id == transferId }.state
        )
        assertEquals(
            TransferBatchState.CANCELLED,
            coordinator.queue.value.batches.single { it.id == newId }.state
        )
        assertFalse(coordinator.queue.value.batches.single { it.id == newId }.shouldNotifyCompletion)
        assertEquals(
            TransferBatchState.CANCELLED,
            coordinator.queue.value.batches.single { it.id == "b-own" }.state
        )
        assertEquals(2, readerRuns)
        assertEquals(0, batchRuns)
        fixture.assertQuiescent()
    }

    @Test
    fun cancelBatchAndCancelAllOnRunningOnlyBatchesWakeAwaitBatchCancelledBeforeCompleteItem() = runTest {
        // Sub-case 1: cancelBatch on a RUNNING-only batch wakes awaitBatchCancelled before settlement.
        val fixture1 = CoordinatorFixture(backgroundScope)
        val coordinator1 = fixture1.coordinator
        val w1 = CompletableDeferred<Unit>()
        val file1 = File("/tmp/w1.pdf")
        coordinator1.createBatch("b-run-w", "b-run-w", TransferKind.TRANSLATION_BATCH, deferFinalization = false)
        coordinator1.enqueue(
            pdfAttachment("W1"),
            TransferKind.TRANSLATION_BATCH,
            batchId = "b-run-w",
            resolver = {
                withContext(NonCancellable) { w1.await() }
                Result.success(file1)
            }
        )
        runCurrent()
        assertEquals(
            TransferItemState.RUNNING,
            coordinator1.queue.value.items.single { it.attachmentKey == "W1" }.state
        )
        val a = async { coordinator1.awaitBatchCancelled("b-run-w") }
        runCurrent()
        assertFalse(a.isCompleted)

        assertTrue(coordinator1.cancelBatch("b-run-w"))
        runCurrent()
        assertTrue(a.isCompleted)
        assertEquals(
            TransferItemState.RUNNING,
            coordinator1.queue.value.items.single { it.attachmentKey == "W1" }.state
        )
        withTimeout(1_000) { a.await() }

        w1.complete(Unit)
        runCurrent()
        assertEquals(
            TransferItemState.CANCELLED,
            coordinator1.queue.value.items.single { it.attachmentKey == "W1" }.state
        )
        val runBatch = coordinator1.queue.value.batches.single { it.id == "b-run-w" }
        assertEquals(TransferBatchState.CANCELLED, runBatch.state)
        assertFalse(runBatch.shouldNotifyCompletion)
        assertTrue(coordinator1.queue.value.items.none {
            it.state == TransferItemState.QUEUED || it.state == TransferItemState.RUNNING
        })
        fixture1.assertQuiescent()

        // Sub-case 2: cancelAll on a defer-finalization RUNNING-only batch wakes awaitBatchCancelled.
        val fixture2 = CoordinatorFixture(backgroundScope)
        val coordinator2 = fixture2.coordinator
        val w2 = CompletableDeferred<Unit>()
        val file2 = File("/tmp/w2.pdf")
        coordinator2.createBatch("b-all-w", "b-all-w", TransferKind.TRANSLATION_BATCH, deferFinalization = true)
        coordinator2.enqueue(
            pdfAttachment("W2"),
            TransferKind.TRANSLATION_BATCH,
            batchId = "b-all-w",
            resolver = {
                withContext(NonCancellable) { w2.await() }
                Result.success(file2)
            }
        )
        runCurrent()
        assertEquals(
            TransferItemState.RUNNING,
            coordinator2.queue.value.items.single { it.attachmentKey == "W2" }.state
        )
        val c = async { coordinator2.awaitBatchCancelled("b-all-w") }
        runCurrent()
        assertFalse(c.isCompleted)

        coordinator2.cancelAll()
        runCurrent()
        assertTrue(c.isCompleted)
        assertEquals(
            TransferItemState.RUNNING,
            coordinator2.queue.value.items.single { it.attachmentKey == "W2" }.state
        )
        withTimeout(1_000) { c.await() }

        w2.complete(Unit)
        runCurrent()
        assertEquals(
            TransferItemState.CANCELLED,
            coordinator2.queue.value.items.single { it.attachmentKey == "W2" }.state
        )
        val allBatch = coordinator2.queue.value.batches.single { it.id == "b-all-w" }
        assertEquals(TransferBatchState.CANCELLED, allBatch.state)
        assertFalse(allBatch.shouldNotifyCompletion)
        assertTrue(coordinator2.queue.value.items.none {
            it.state == TransferItemState.QUEUED || it.state == TransferItemState.RUNNING
        })
        fixture2.assertQuiescent()
    }

    @Test
    fun closeReasonDistinguishesSourceFailureFromNormalClose() = runTest {
        val fixture = CoordinatorFixture(backgroundScope)
        val coordinator = fixture.coordinator

        coordinator.createBatch("b-src-r", "b-src-r", TransferKind.TRANSLATION_BATCH, deferFinalization = true)
        val failed = coordinator.enqueue(
            pdfAttachment("SRC00009"),
            TransferKind.TRANSLATION_BATCH,
            batchId = "b-src-r",
            resolver = { Result.failure(OneDriveAuthException("expired")) }
        )
        runCurrent()
        assertEquals(TransferItemState.FAILED, coordinator.queue.value.items.single { it.id == failed.transferId }.state)
        coordinator.finalizeBatch("b-src-r", emptySet())

        coordinator.createBatch("b-fin-r", "b-fin-r", TransferKind.TRANSLATION_BATCH, deferFinalization = false)
        val finished = coordinator.enqueue(
            pdfAttachment("FIN00009"),
            TransferKind.TRANSLATION_BATCH,
            batchId = "b-fin-r",
            resolver = { Result.success(File("/tmp/fin-r.pdf")) }
        )
        runCurrent()
        assertEquals(TransferItemState.SUCCEEDED, coordinator.queue.value.items.single { it.id == finished.transferId }.state)
        coordinator.finalizeBatch("b-fin-r", emptySet())

        coordinator.createBatch("b-can-r", "b-can-r", TransferKind.TRANSLATION_BATCH, deferFinalization = false)
        coordinator.cancelBatch("b-can-r")

        coordinator.cancelBatch("b-unk-r")

        assertTrue(coordinator.isBatchClosedBySourceFailure("b-src-r"))
        assertFalse(coordinator.isBatchCancelled("b-src-r"))
        assertFalse(coordinator.isBatchClosedBySourceFailure("b-fin-r"))
        assertFalse(coordinator.isBatchClosedBySourceFailure("b-can-r"))
        assertFalse(coordinator.isBatchClosedBySourceFailure("b-unk-r"))
        assertTrue(coordinator.isBatchClosed("b-src-r"))
        assertTrue(coordinator.isBatchClosed("b-fin-r"))
        assertTrue(coordinator.isBatchClosed("b-can-r"))
        assertTrue(coordinator.isBatchClosed("b-unk-r"))
        assertEquals(
            TransferBatchState.COMPLETED_WITH_FAILURES,
            coordinator.queue.value.batches.single { it.id == "b-src-r" }.state
        )
        assertEquals(
            TransferBatchState.COMPLETED,
            coordinator.queue.value.batches.single { it.id == "b-fin-r" }.state
        )
        assertEquals(
            TransferBatchState.CANCELLED,
            coordinator.queue.value.batches.single { it.id == "b-can-r" }.state
        )

        coordinator.clearFinished()
        assertTrue(coordinator.queue.value.batches.isEmpty())
        assertTrue(coordinator.isBatchClosedBySourceFailure("b-src-r"))
        assertTrue(coordinator.isBatchClosed("b-src-r"))

        val token = coordinator.beginMaintenance(TransferMaintenanceReason.CLEAR_ALL)
        assertTrue(coordinator.cancelAllAndAwait(1_000L))
        token.close()
        assertFalse(coordinator.isBatchClosedBySourceFailure("b-src-r"))
        assertFalse(coordinator.isBatchClosed("b-src-r"))
        fixture.assertQuiescent()
    }

    @Test
    fun sourceFailureWinningBetweenClosedCheckAndEnqueueClassifiesRejectedTargetAsFailed() = runTest {
        val strings = ResourceFileAppStrings()
        val prefs = AppPreferences.createForTesting(strings = strings)
        val metadata = FakeAttachmentCacheMetadataStore()
        val gate = MaintenanceGate()
        var starts = 0
        var stops = 0
        val tracker = ForegroundWorkTracker(
            startService = { starts++ },
            stopService = { stops++ }
        )
        val fakeService = FakeFileService()
        val coordinatorScope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined)
        try {
            val coordinator = PdfTransferCoordinator(
                scope = coordinatorScope,
                fileServiceProvider = { fakeService },
                maintenanceGate = gate,
                workTracker = tracker
            )
            val manager = PdfCacheManager(
                cacheRootDir = tempFolder.newFolder("cache"),
                metadataStore = metadata,
                prefs = prefs,
                fileService = fakeService,
                strings = strings,
                transferCoordinator = coordinator
            ).apply { ioDispatcher = StandardTestDispatcher(testScheduler) }
            val targets = listOf("R0000001", "R0000002").map { key ->
                val attachment = pdfAttachment(key)
                metadata.putAttachment(attachment)
                TranslationAttachmentTarget(
                    itemKey = attachment.parentItemKey ?: "ITEM_$key",
                    itemTitle = "Paper $key",
                    attachment = attachment,
                    evidence = TranslationEvidence.FILENAME_MARKER,
                    format = TranslationFormat.MONO
                )
            }
            val itemStates = mutableListOf<TranslationItemProgress>()
            // The hook closes the batch by a real source-stopping resolver failure right after the
            // producer's isBatchClosed check returned false and before its enqueue takes the lock.
            manager.beforeBatchEnqueueForTest = { key ->
                if (key == "R0000001") {
                    coordinator.enqueue(
                        attachment = pdfAttachment("STOP0002"),
                        kind = TransferKind.TRANSLATION_BATCH,
                        priority = TransferPriority.USER_BATCH,
                        batchId = "b-race",
                        resolver = { Result.failure(OneDriveAuthException("expired")) }
                    )
                }
            }
            val result = manager.prefetchTranslationBatch(
                TranslationBatchExecutionRequest(
                    targets = targets,
                    policy = TranslationSelectionPolicy(),
                    batchId = "b-race"
                ),
                onProgress = { _, _, _ -> },
                onItemState = { itemStates += it }
            )
            runCurrent()

            assertTrue("no resolver should run after the batch closes", fakeService.keys.isEmpty())
            targets.forEach { targetItem ->
                val key = targetItem.attachment.key
                val events = itemStates.filter { it.attachmentKey == key }
                assertEquals(1, events.size)
                assertEquals(TranslationItemState.FAILED, events.single().state)
            }
            assertTrue("an all-failed admission race must settle as failure: $result", result.isFailure)
            val failure = result.exceptionOrNull()
            assertTrue("expected SafeDownloadException, was $failure", failure is SafeDownloadException)
            assertFalse(
                "a source-failure close must not be reported as cancellation",
                failure is DownloadCancelledException
            )
            val batch = coordinator.queue.value.batches.single { it.id == "b-race" }
            assertEquals(TransferBatchState.COMPLETED_WITH_FAILURES, batch.state)
            assertTrue(batch.shouldNotifyCompletion)
            assertTrue(coordinator.notices.value.isEmpty())
            assertTrue("prefetch must be idle", manager.awaitPrefetchIdle(500L))
            assertEquals("no shared maintenance lease may leak", 0, gate.activeSharedCount)
            assertEquals(starts, stops)
            assertEquals(AppWorkSnapshot(), tracker.snapshot.value)
        } finally {
            coordinatorScope.cancel()
        }
    }
}
