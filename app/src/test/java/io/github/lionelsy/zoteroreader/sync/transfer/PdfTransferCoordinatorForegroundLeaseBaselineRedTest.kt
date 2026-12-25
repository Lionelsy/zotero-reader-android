package io.github.lionelsy.zoteroreader.sync.transfer

import io.github.lionelsy.zoteroreader.data.db.AttachmentEntity
import io.github.lionelsy.zoteroreader.data.onedrive.DownloadCancelledException
import io.github.lionelsy.zoteroreader.data.onedrive.DownloadWaitNotice
import io.github.lionelsy.zoteroreader.data.onedrive.DownloadWaitReason
import io.github.lionelsy.zoteroreader.domain.DownloadState
import io.github.lionelsy.zoteroreader.sync.MaintenanceGate
import java.io.File
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * P2-5 baseline red tests for [PdfTransferCoordinator] admission, rollback and reentrant
 * scheduling (DESIGN-B §5.1 #16–#20, #35–#37).
 *
 * These reference only production symbols that exist at f6f09ef (the existing
 * `PdfTransferCoordinator` constructor, `enqueue`/`retryItem`/`cancelAll`/`cancelBatch`,
 * `ForegroundWorkTracker` with two lambdas and `AppWorkSnapshot`). On the unfixed code the
 * assertions fail at runtime; the fix makes them pass.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class PdfTransferCoordinatorForegroundLeaseBaselineRedTest {

    private fun attachment(key: String, title: String = "Paper $key") = AttachmentEntity(
        key = key,
        parentItemKey = "ITEM_$key",
        title = title,
        filename = "$key.pdf",
        contentType = "application/pdf"
    )

    private fun snapshotRow(coordinator: PdfTransferCoordinator, handle: TransferHandle): TransferItemSnapshot =
        coordinator.queue.value.items.first { it.id == handle.transferId }

    @Test
    fun enqueueRetriesTheForegroundStartAfterABackgroundRejection() = runTest {
        var starts = 0
        var stops = 0
        var firstAttempt = true
        val tracker = ForegroundWorkTracker(
            startService = {
                starts++
                if (firstAttempt) {
                    firstAttempt = false
                    throw IllegalStateException("startForegroundService not allowed")
                }
            },
            stopService = { stops++ }
        )
        val coordinator = PdfTransferCoordinator(scope = backgroundScope, workTracker = tracker)
        val gateA = CompletableDeferred<Result<File>>()
        val handleA = coordinator.enqueue(
            attachment("A"),
            TransferKind.READER_OPEN,
            resolver = { gateA.await() }
        )
        runCurrent()
        assertEquals("the first start attempt is made on A's admission", 1, starts)
        assertEquals(TransferItemState.RUNNING, snapshotRow(coordinator, handleA).state)

        val handleB = coordinator.enqueue(
            attachment("B"),
            TransferKind.READER_OPEN,
            resolver = { Result.success(File("/tmp/b.pdf")) }
        )
        assertEquals("a new admission must retry the rejected foreground start", 2, starts)
        runCurrent()

        gateA.complete(Result.success(File("/tmp/a.pdf")))
        runCurrent()

        assertTrue(handleA.result.isCompleted)
        assertTrue(handleA.result.getCompleted().isSuccess)
        assertTrue(handleB.result.isCompleted)
        assertTrue(handleB.result.getCompleted().isSuccess)
        assertEquals(2, starts)
        assertEquals(1, stops)
        assertFalse(coordinator.queue.value.hasActiveWork)
        assertEquals(AppWorkSnapshot(), tracker.snapshot.value)
    }

    @Test
    fun cancellationFromBeginTransfersDuringEnqueueLeavesNoEntryLeaseOrActiveFlag() = runTest {
        val gate = MaintenanceGate()
        var stops = 0
        var resolverCalls = 0
        val cancellation = CancellationException("start cancelled")
        val tracker = ForegroundWorkTracker(
            startService = { throw cancellation },
            stopService = { stops++ }
        )
        val coordinator = PdfTransferCoordinator(
            scope = backgroundScope,
            maintenanceGate = gate,
            workTracker = tracker
        )

        val thrown = assertThrows(CancellationException::class.java) {
            coordinator.enqueue(
                attachment("A"),
                TransferKind.READER_OPEN,
                resolver = {
                    resolverCalls++
                    Result.success(File("/tmp/a.pdf"))
                }
            )
            Unit
        }
        assertSame(cancellation, thrown)
        assertTrue("the rolled-back entry must not appear in the queue", coordinator.queue.value.items.isEmpty())
        assertFalse(coordinator.queue.value.hasActiveWork)
        assertEquals("the refused enqueue must release its shared maintenance lease", 0, gate.activeSharedCount)
        assertEquals(0, stops)
        assertEquals(0, resolverCalls)
        assertEquals(AppWorkSnapshot(), tracker.snapshot.value)
    }

    @Test
    fun errorFromBeginTransfersDuringEnqueueLeavesNoEntryLeaseOrActiveFlag() = runTest {
        val gate = MaintenanceGate()
        var stops = 0
        var resolverCalls = 0
        val startError = AssertionError("start boom")
        val tracker = ForegroundWorkTracker(
            startService = { throw startError },
            stopService = { stops++ }
        )
        val coordinator = PdfTransferCoordinator(
            scope = backgroundScope,
            maintenanceGate = gate,
            workTracker = tracker
        )

        val thrown = assertThrows(AssertionError::class.java) {
            coordinator.enqueue(
                attachment("A"),
                TransferKind.READER_OPEN,
                resolver = {
                    resolverCalls++
                    Result.success(File("/tmp/a.pdf"))
                }
            )
            Unit
        }
        assertSame(startError, thrown)
        assertTrue("the rolled-back entry must not appear in the queue", coordinator.queue.value.items.isEmpty())
        assertFalse(coordinator.queue.value.hasActiveWork)
        assertEquals("the refused enqueue must release its shared maintenance lease", 0, gate.activeSharedCount)
        assertEquals(0, stops)
        assertEquals(0, resolverCalls)
        assertEquals(AppWorkSnapshot(), tracker.snapshot.value)
    }

    @Test
    fun cancellationFromBeginTransfersDuringRetryRestoresTheFailedEntry() = runTest {
        val gate = MaintenanceGate()
        val fileService = P2_5BaselineFakeFileService()
        var startAttempts = 0
        var successfulStarts = 0
        var stops = 0
        val retryCancellation = CancellationException("start cancelled during retry")
        var joinHandle: TransferHandle? = null
        lateinit var coordinator: PdfTransferCoordinator
        val tracker = ForegroundWorkTracker(
            startService = {
                startAttempts++
                if (startAttempts == 2) {
                    joinHandle = coordinator.enqueue(attachment("K"), TransferKind.TRANSLATION_BATCH)
                    throw retryCancellation
                }
                successfulStarts++
            },
            stopService = { stops++ }
        )
        coordinator = PdfTransferCoordinator(
            scope = backgroundScope,
            fileServiceProvider = { fileService },
            maintenanceGate = gate,
            workTracker = tracker
        )

        val gateA = CompletableDeferred<Result<File>>()
        val gateP1 = CompletableDeferred<Result<File>>()
        val gateP2 = CompletableDeferred<Result<File>>()
        val gateB = CompletableDeferred<Result<File>>()
        val gateC = CompletableDeferred<Result<File>>()

        val handleA = coordinator.enqueue(
            attachment("K"),
            TransferKind.TRANSLATION_BATCH,
            batchId = "b1",
            resolver = { gateA.await() }
        )
        val handleP1 = coordinator.enqueue(
            attachment("P1"),
            TransferKind.TRANSLATION_BATCH,
            resolver = { gateP1.await() }
        )
        val handleP2 = coordinator.enqueue(
            attachment("P2"),
            TransferKind.TRANSLATION_BATCH,
            resolver = { gateP2.await() }
        )
        runCurrent()
        assertEquals("only the initial admission may start the service", 1, startAttempts)
        assertEquals(TransferItemState.RUNNING, snapshotRow(coordinator, handleA).state)
        assertEquals(TransferItemState.RUNNING, snapshotRow(coordinator, handleP1).state)
        assertEquals(TransferItemState.QUEUED, snapshotRow(coordinator, handleP2).state)

        fileService.states.value = mapOf(
            "K" to DownloadState.Downloading("K", bytesRead = 1200, totalBytes = 5000)
        )
        fileService.waits.value = mapOf(
            "K" to DownloadWaitNotice("K", DownloadWaitReason.THROTTLED, 1, 5000, 2500)
        )
        runCurrent()
        val progressRow = snapshotRow(coordinator, handleA)
        assertEquals(1200L, progressRow.bytesDownloaded)
        assertEquals(5000L, progressRow.bytesTotal)
        assertEquals("THROTTLED", progressRow.waitReason)
        assertEquals(2500L, progressRow.waitRemainingMillis)

        gateA.complete(Result.failure(IllegalStateException("temporary")))
        runCurrent()
        assertEquals(TransferItemState.FAILED, snapshotRow(coordinator, handleA).state)
        assertEquals("P2 must take the freed batch slot", TransferItemState.RUNNING, snapshotRow(coordinator, handleP2).state)

        val handleB = coordinator.enqueue(
            attachment("K"),
            TransferKind.COLLECTION_PREFETCH,
            resolver = { gateB.await() }
        )
        val handleC = coordinator.enqueue(
            attachment("C"),
            TransferKind.TRANSLATION_BATCH,
            resolver = { gateC.await() }
        )
        runCurrent()

        assertFalse(
            "cancelBatch must report false when only a FAILED item belongs to it",
            coordinator.cancelBatch("b1")
        )

        val bBefore = snapshotRow(coordinator, handleB)
        val cBefore = snapshotRow(coordinator, handleC)
        assertEquals(TransferPriority.PREFETCH, bBefore.priority)
        assertEquals(TransferItemState.QUEUED, bBefore.state)
        assertEquals(2, bBefore.queuePosition)
        assertEquals(1, cBefore.queuePosition)
        val positionsBeforeRetry = coordinator.queue.value.items.associate { it.id to it.queuePosition }
        val sharedLeasesBeforeRetry = gate.activeSharedCount
        assertEquals(1, startAttempts)

        // Timeout clears the tracker's intentions but leaves the coordinator's registered /
        // outstanding flags set, so the retry admission must detect the lost intent and
        // re-register the lease.
        tracker.onSystemTimeout()
        assertEquals("only the timeout stop has happened so far", 1, stops)

        val thrown = assertThrows(CancellationException::class.java) {
            coordinator.retryItem(handleA.transferId)
            Unit
        }
        assertSame(retryCancellation, thrown)

        // 1. A is fully restored to its previous FAILED state.
        val restored = snapshotRow(coordinator, handleA)
        assertEquals(TransferItemState.FAILED, restored.state)
        assertEquals("temporary", restored.failureMessage)
        assertTrue(restored.retryable)
        assertEquals(1200L, restored.bytesDownloaded)
        assertEquals(5000L, restored.bytesTotal)
        assertEquals("THROTTLED", restored.waitReason)
        assertEquals(2500L, restored.waitRemainingMillis)
        assertNull(restored.queuePosition)
        assertTrue(restored.state != TransferItemState.QUEUED && restored.state != TransferItemState.RUNNING)
        // 2. The batch cancelRequested flag is restored too.
        assertEquals(TransferBatchState.CANCELLED, coordinator.queue.value.batches.single { it.id == "b1" }.state)
        // 3. The leader was never promoted: B keeps PREFETCH and the queue positions are unchanged.
        val bAfter = snapshotRow(coordinator, handleB)
        assertEquals(TransferPriority.PREFETCH, bAfter.priority)
        assertEquals(TransferItemState.QUEUED, bAfter.state)
        assertEquals(2, bAfter.queuePosition)
        assertEquals(1, snapshotRow(coordinator, handleC).queuePosition)
        assertEquals(positionsBeforeRetry, coordinator.queue.value.items.associate { it.id to it.queuePosition })
        // 4. The reentrant join handle completed with the exact thrown CancellationException.
        val joined = joinHandle
        assertNotNull("the retry start callback must have joined the retried entry", joined)
        val joinedHandle = joined!!
        assertTrue(joinedHandle.result.isCompleted)
        assertSame(retryCancellation, joinedHandle.result.getCompleted().exceptionOrNull())
        // 5. No maintenance lease leaked: A's new lease was closed again.
        assertEquals(sharedLeasesBeforeRetry, gate.activeSharedCount)

        // Cleanup: cancel everything still active and settle the run.
        coordinator.cancelAll()
        runCurrent()
        listOf(handleA, handleP1, handleP2, handleB, handleC, joinedHandle).forEach { handle ->
            assertTrue("handle ${handle.transferId} must be completed after cleanup", handle.result.isCompleted)
        }
        assertEquals(0, gate.activeSharedCount)
        assertEquals(AppWorkSnapshot(), tracker.snapshot.value)
    }

    @Test
    fun reentrantCancelDuringRetryLeaseSyncObservesNoQueuePositionAndLeavesTheEntryTerminal() = runTest {
        val gate = MaintenanceGate()
        var starts = 0
        var stops = 0
        var cancelAccepted: Boolean? = null
        lateinit var coordinator: PdfTransferCoordinator
        lateinit var handleA: TransferHandle
        val tracker = ForegroundWorkTracker(
            startService = {
                starts++
                if (starts == 2) {
                    val retryRow = coordinator.queue.value.items.single { it.id == handleA.transferId }
                    assertEquals(TransferItemState.QUEUED, retryRow.state)
                    assertNull(
                        "a retry must not be submitted to the scheduler before its lease is secured",
                        retryRow.queuePosition
                    )
                    cancelAccepted = coordinator.cancelItem(handleA.transferId)
                }
            },
            stopService = { stops++ }
        )
        coordinator = PdfTransferCoordinator(
            scope = backgroundScope,
            maintenanceGate = gate,
            workTracker = tracker
        )
        val gateA = CompletableDeferred<Result<File>>()
        handleA = coordinator.enqueue(
            attachment("A"),
            TransferKind.READER_OPEN,
            resolver = { gateA.await() }
        )
        runCurrent()
        gateA.complete(Result.failure(IllegalStateException("temporary")))
        runCurrent()
        assertEquals(TransferItemState.FAILED, snapshotRow(coordinator, handleA).state)
        assertEquals(1, starts)
        assertEquals(1, stops)

        val retried = coordinator.retryItem(handleA.transferId)
        assertNotNull("a successful retry admission must return a handle", retried)
        val retryHandle = retried!!
        assertTrue(retryHandle.result.isCompleted)
        assertTrue(
            "the reentrant cancel must settle the retried handle as cancelled",
            retryHandle.result.getCompleted().exceptionOrNull() is DownloadCancelledException
        )
        val row = snapshotRow(coordinator, handleA)
        assertEquals(TransferItemState.CANCELLED, row.state)
        assertNull(row.queuePosition)
        assertTrue(coordinator.queue.value.items.none {
            it.state == TransferItemState.QUEUED || it.state == TransferItemState.RUNNING
        })
        assertEquals(2, starts)
        assertEquals(2, stops)
        assertEquals(true, cancelAccepted)
        assertEquals(0, gate.activeSharedCount)
        assertEquals(AppWorkSnapshot(), tracker.snapshot.value)

        coordinator.clearFinished()
        assertTrue("clearFinished must remove the cancelled terminal row", coordinator.queue.value.items.isEmpty())
    }

    @Test
    fun enqueueCancelledReentrantlyFromStartServiceDoesNotScheduleTheTerminalEntry() = runTest {
        val gate = MaintenanceGate()
        var starts = 0
        var stops = 0
        var resolverCalls = 0
        lateinit var coordinator: PdfTransferCoordinator
        val tracker = ForegroundWorkTracker(
            startService = {
                starts++
                if (starts == 1) {
                    val row = coordinator.queue.value.items.single { it.attachmentKey == "A" }
                    assertEquals(TransferItemState.QUEUED, row.state)
                    assertNull(
                        "an entry must not be submitted to the scheduler before its lease is secured",
                        row.queuePosition
                    )
                    coordinator.cancelAll()
                }
            },
            stopService = { stops++ }
        )
        coordinator = PdfTransferCoordinator(
            scope = backgroundScope,
            maintenanceGate = gate,
            workTracker = tracker
        )

        val handle = coordinator.enqueue(
            attachment("A"),
            TransferKind.READER_OPEN,
            resolver = {
                resolverCalls++
                Result.success(File("/tmp/a.pdf"))
            }
        )

        assertTrue("the outer enqueue must return the terminal handle", handle.result.isCompleted)
        assertTrue(
            "the reentrant cancel must settle the handle as cancelled",
            handle.result.getCompleted().exceptionOrNull() is DownloadCancelledException
        )
        val row = snapshotRow(coordinator, handle)
        assertEquals(TransferItemState.CANCELLED, row.state)
        assertNull(row.queuePosition)
        assertTrue(coordinator.queue.value.items.none {
            it.state == TransferItemState.QUEUED || it.state == TransferItemState.RUNNING
        })
        assertEquals(1, starts)
        assertEquals(1, stops)
        assertEquals(0, resolverCalls)
        assertEquals(0, gate.activeSharedCount)
        assertEquals(AppWorkSnapshot(), tracker.snapshot.value)
    }

    @Test
    fun reentrantEnqueueDuringStartServiceJoinsTheUnscheduledOuterEntryWithoutDoubleScheduling() = runTest {
        val gate = MaintenanceGate()
        var starts = 0
        var stops = 0
        var outerResolverCalls = 0
        var joinResolverCalls = 0
        var bResolverCalls = 0
        var joinHandle: TransferHandle? = null
        var bHandle: TransferHandle? = null
        lateinit var coordinator: PdfTransferCoordinator
        val tracker = ForegroundWorkTracker(
            startService = {
                starts++
                if (starts == 1) {
                    val outerRow = coordinator.queue.value.items.single { it.attachmentKey == "A" }
                    assertEquals(TransferItemState.QUEUED, outerRow.state)
                    assertNull(
                        "an entry must not be submitted to the scheduler before its lease is secured",
                        outerRow.queuePosition
                    )
                    val joined = coordinator.enqueue(
                        attachment("A"),
                        TransferKind.READER_OPEN,
                        priority = TransferPriority.INTERACTIVE,
                        resolver = {
                            joinResolverCalls++
                            Result.success(File("/tmp/join.pdf"))
                        }
                    )
                    joinHandle = joined
                    assertEquals(
                        "the reentrant reader open must join the outer entry",
                        outerRow.id,
                        joined.transferId
                    )
                    val promotedRow = coordinator.queue.value.items.single { it.id == outerRow.id }
                    assertEquals(TransferItemState.RUNNING, promotedRow.state)
                    assertNull(promotedRow.queuePosition)

                    val b = coordinator.enqueue(
                        attachment("B"),
                        TransferKind.READER_OPEN,
                        resolver = {
                            bResolverCalls++
                            Result.success(File("/tmp/b.pdf"))
                        }
                    )
                    bHandle = b
                }
            },
            stopService = { stops++ }
        )
        coordinator = PdfTransferCoordinator(
            scope = backgroundScope,
            maintenanceGate = gate,
            workTracker = tracker
        )

        val outer = coordinator.enqueue(
            attachment("A"),
            TransferKind.COLLECTION_PREFETCH,
            resolver = {
                outerResolverCalls++
                Result.success(File("/tmp/outer.pdf"))
            }
        )

        val joined = joinHandle
        val b = bHandle
        assertNotNull("the start callback must have joined the outer entry", joined)
        assertNotNull("the start callback must have enqueued B", b)
        val joinedHandle = joined!!
        val bTransfer = b!!
        assertEquals("the joined handle must reuse the outer transfer id", outer.transferId, joinedHandle.transferId)
        assertTrue("B must be a separate transfer", outer.transferId != bTransfer.transferId)
        val items = coordinator.queue.value.items
        assertEquals(2, items.size)
        assertEquals(1, items.count { it.attachmentKey == "A" })
        assertEquals(1, items.count { it.attachmentKey == "B" })
        assertTrue("promotion must immediately start the outer entry: $items", items.all { it.state == TransferItemState.RUNNING })
        assertTrue("running entries have no queue position", items.all { it.queuePosition == null })
        assertEquals(1, starts)

        runCurrent()

        val after = coordinator.queue.value.items
        assertTrue("both entries must finish: $after", after.all { it.state == TransferItemState.SUCCEEDED })
        assertEquals("only the promoted join resolver may run for the outer entry", 1, joinResolverCalls)
        assertEquals("the outer prefetch resolver must never run", 0, outerResolverCalls)
        assertEquals(1, bResolverCalls)
        assertTrue(outer.result.isCompleted && outer.result.getCompleted().isSuccess)
        assertTrue(joinedHandle.result.isCompleted && joinedHandle.result.getCompleted().isSuccess)
        assertTrue(bTransfer.result.isCompleted && bTransfer.result.getCompleted().isSuccess)
        assertEquals(1, starts)
        assertEquals(1, stops)
        assertEquals(0, gate.activeSharedCount)
        assertEquals(AppWorkSnapshot(), tracker.snapshot.value)
    }

    @Test
    fun reentrantCancelThenStartFailureLeavesTheCancelledEntryTerminalAndClosesLeases() = runTest {
        val gate = MaintenanceGate()
        var starts = 0
        var stops = 0
        var joinResolverCalls = 0
        val startCancellation = CancellationException("start cancelled")
        var joinHandle: TransferHandle? = null
        lateinit var coordinator: PdfTransferCoordinator
        val tracker = ForegroundWorkTracker(
            startService = {
                starts++
                if (starts == 1) {
                    val joined = coordinator.enqueue(
                        attachment("A"),
                        TransferKind.READER_OPEN,
                        resolver = {
                            joinResolverCalls++
                            Result.success(File("/tmp/join.pdf"))
                        }
                    )
                    joinHandle = joined
                    coordinator.cancelAll()
                    throw startCancellation
                }
            },
            stopService = { stops++ }
        )
        coordinator = PdfTransferCoordinator(
            scope = backgroundScope,
            maintenanceGate = gate,
            workTracker = tracker
        )

        val thrown = assertThrows(CancellationException::class.java) {
            coordinator.enqueue(
                attachment("A"),
                TransferKind.READER_OPEN,
                resolver = { Result.success(File("/tmp/a.pdf")) }
            )
            Unit
        }
        assertSame(startCancellation, thrown)

        val joined = joinHandle
        assertNotNull("the start callback must have observed the join handle", joined)
        val joinedHandle = joined!!
        assertTrue(joinedHandle.result.isCompleted)
        assertTrue(
            "the cancelling callback must settle the joined handle as cancelled",
            joinedHandle.result.getCompleted().exceptionOrNull() is DownloadCancelledException
        )
        val items = coordinator.queue.value.items
        assertEquals(1, items.size)
        val row = items.single()
        assertEquals("the reentrant cancel must not be rolled back", TransferItemState.CANCELLED, row.state)
        assertNull(row.queuePosition)
        assertTrue(items.none {
            it.state == TransferItemState.QUEUED || it.state == TransferItemState.RUNNING
        })
        assertEquals(1, starts)
        assertEquals(0, stops)
        assertEquals(0, joinResolverCalls)
        assertEquals(0, gate.activeSharedCount)
        assertEquals(AppWorkSnapshot(), tracker.snapshot.value)
    }

    @Test
    fun reentrantJoinDuringStartFailureCompletesTheJoinedHandleWithTheFailure() = runTest {
        for (failure in listOf<Throwable>(
            CancellationException("start cancelled after join"),
            AssertionError("start error after join")
        )) {
            val gate = MaintenanceGate()
            var starts = 0
            var stops = 0
            var joinResolverCalls = 0
            var joinHandle: TransferHandle? = null
            lateinit var coordinator: PdfTransferCoordinator
            val tracker = ForegroundWorkTracker(
                startService = {
                    starts++
                    if (starts == 1) {
                        val joined = coordinator.enqueue(
                            attachment("A"),
                            TransferKind.TRANSLATION_BATCH,
                            resolver = {
                                joinResolverCalls++
                                Result.success(File("/tmp/join.pdf"))
                            }
                        )
                        joinHandle = joined
                        throw failure
                    }
                },
                stopService = { stops++ }
            )
            coordinator = PdfTransferCoordinator(
                scope = backgroundScope,
                maintenanceGate = gate,
                workTracker = tracker
            )

            val thrown = try {
                coordinator.enqueue(
                    attachment("A"),
                    TransferKind.TRANSLATION_BATCH,
                    resolver = { Result.success(File("/tmp/a.pdf")) }
                )
                null
            } catch (t: Throwable) {
                t
            }
            assertSame("the exact start failure must propagate", failure, thrown)

            val joined = joinHandle
            assertNotNull("the start callback must have joined the outer entry", joined)
            val joinedHandle = joined!!
            assertTrue("rollback must complete the joined handle", joinedHandle.result.isCompleted)
            assertSame(
                "the joined handle must fail with the exact start failure",
                failure,
                joinedHandle.result.getCompleted().exceptionOrNull()
            )
            assertTrue("the rolled-back entry must not remain in the queue", coordinator.queue.value.items.isEmpty())
            assertEquals(0, joinResolverCalls)
            assertEquals(1, starts)
            assertEquals(0, stops)
            assertEquals(0, gate.activeSharedCount)
            assertEquals(AppWorkSnapshot(), tracker.snapshot.value)
        }
    }
}
