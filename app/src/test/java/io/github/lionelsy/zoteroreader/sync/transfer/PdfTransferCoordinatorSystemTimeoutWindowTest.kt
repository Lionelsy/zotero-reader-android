package io.github.lionelsy.zoteroreader.sync.transfer

import io.github.lionelsy.zoteroreader.data.onedrive.DownloadCancelledException
import io.github.lionelsy.zoteroreader.data.onedrive.pdfAttachment
import io.github.lionelsy.zoteroreader.sync.MaintenanceGate
import io.github.lionelsy.zoteroreader.sync.SyncCancelReason
import io.github.lionelsy.zoteroreader.sync.SyncController
import io.github.lionelsy.zoteroreader.sync.SyncStartResult
import io.github.lionelsy.zoteroreader.sync.SyncTrigger
import java.io.File
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Regression guards for the Android 15 `onTimeout` cancellation window across
 * [PdfTransferCoordinator] and [SyncController]. Every method is green on the baseline and must
 * stay green after the tracker command-serialization fix: work admitted after the timeout and
 * cancellation re-registers a lease and starts the service, work admitted inside the window is
 * cancelled and converges to an empty queue, and a new sync run starts after the old run settles.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class PdfTransferCoordinatorSystemTimeoutWindowTest {

    private class TrackerRecorder {
        val events = mutableListOf<String>()
        var starts = 0
        var stops = 0
        val tracker = ForegroundWorkTracker(
            startService = {
                events += "start"
                starts++
            },
            stopService = {
                events += "stop"
                stops++
            }
        )
    }

    private fun assertNoActiveQueueItems(coordinator: PdfTransferCoordinator) {
        assertFalse(
            "no transfer may remain queued or running",
            coordinator.queue.value.items.any {
                it.state == TransferItemState.QUEUED || it.state == TransferItemState.RUNNING
            }
        )
    }

    @Test
    fun windowEnqueueAfterSystemTimeoutAndCancelAllReregistersAndStarts() = runTest {
        val gate = MaintenanceGate()
        val recorder = TrackerRecorder()
        val tracker = recorder.tracker
        val coordinator = PdfTransferCoordinator(
            scope = backgroundScope,
            maintenanceGate = gate,
            workTracker = tracker
        )
        val gateP1 = CompletableDeferred<Result<File>>()
        val handleP1 = coordinator.enqueue(
            pdfAttachment("P1"),
            TransferKind.READER_OPEN,
            resolver = { gateP1.await() }
        )
        runCurrent()
        assertEquals(1, recorder.starts)
        assertEquals(AppWorkSnapshot(transferActive = true), tracker.snapshot.value)

        tracker.onSystemTimeout()
        assertEquals(1, recorder.stops)
        assertEquals(AppWorkSnapshot(systemTimeout = true), tracker.snapshot.value)
        coordinator.cancelAll(TransferCancelReason.SYSTEM_TIMEOUT)

        val handleX = coordinator.enqueue(
            pdfAttachment("X1"),
            TransferKind.READER_OPEN,
            resolver = { Result.success(File("/tmp/X1.pdf")) }
        )
        assertEquals(2, recorder.starts)
        assertEquals(AppWorkSnapshot(transferActive = true), tracker.snapshot.value)

        runCurrent()
        assertTrue(handleX.result.await().isSuccess)
        val p1Failure = handleP1.result.await().exceptionOrNull()
        assertTrue("P1 must be cancelled after the system timeout", p1Failure is DownloadCancelledException)
        assertEquals("Download cancelled for attachment P1", p1Failure?.message)
        assertEquals(2, recorder.stops)
        assertEquals(AppWorkSnapshot(), tracker.snapshot.value)
        assertNoActiveQueueItems(coordinator)
        assertEquals(0, gate.activeSharedCount)
    }

    @Test
    fun windowRetryAfterSystemTimeoutAndCancelAllReregistersAndStarts() = runTest {
        val gate = MaintenanceGate()
        val recorder = TrackerRecorder()
        val tracker = recorder.tracker
        val coordinator = PdfTransferCoordinator(
            scope = backgroundScope,
            maintenanceGate = gate,
            workTracker = tracker
        )
        val gateP1 = CompletableDeferred<Result<File>>()
        var fAttempts = 0
        val handleF = coordinator.enqueue(
            pdfAttachment("F1"),
            TransferKind.READER_OPEN,
            resolver = {
                fAttempts++
                if (fAttempts == 1) {
                    Result.failure(IllegalStateException("temporary"))
                } else {
                    Result.success(File("/tmp/F1.pdf"))
                }
            }
        )
        val handleP1 = coordinator.enqueue(
            pdfAttachment("P1"),
            TransferKind.READER_OPEN,
            resolver = { gateP1.await() }
        )
        runCurrent()
        assertTrue(handleF.result.await().isFailure)
        assertEquals(
            TransferItemState.FAILED,
            coordinator.queue.value.items.single { it.id == handleF.transferId }.state
        )
        assertEquals(
            TransferItemState.RUNNING,
            coordinator.queue.value.items.single { it.id == handleP1.transferId }.state
        )
        assertEquals(1, recorder.starts)

        tracker.onSystemTimeout()
        assertEquals(1, recorder.stops)
        coordinator.cancelAll(TransferCancelReason.SYSTEM_TIMEOUT)

        val retried = coordinator.retryItem(handleF.transferId)
        assertNotNull("a failed item must be retryable", retried)
        val retriedHandle = retried!!
        assertEquals(handleF.transferId, retriedHandle.transferId)
        assertEquals(2, recorder.starts)
        assertEquals(AppWorkSnapshot(transferActive = true), tracker.snapshot.value)
        assertEquals(
            TransferItemState.RUNNING,
            coordinator.queue.value.items.single { it.id == handleF.transferId }.state
        )

        runCurrent()
        assertTrue(retriedHandle.result.await().isSuccess)
        val p1Failure = handleP1.result.await().exceptionOrNull()
        assertTrue("P1 must be cancelled after the system timeout", p1Failure is DownloadCancelledException)
        assertEquals("Download cancelled for attachment P1", p1Failure?.message)
        assertEquals(2, recorder.stops)
        assertEquals(AppWorkSnapshot(), tracker.snapshot.value)
        assertNoActiveQueueItems(coordinator)
        assertEquals(0, gate.activeSharedCount)
    }

    @Test
    fun windowReservationAfterSystemTimeoutAndCancelAllStartsAndKeepsLeaseUntilClose() = runTest {
        // Part A: reservation taken after the timeout and cancel-all.
        val gateA = MaintenanceGate()
        val recorderA = TrackerRecorder()
        val trackerA = recorderA.tracker
        val coordinatorA = PdfTransferCoordinator(
            scope = backgroundScope,
            maintenanceGate = gateA,
            workTracker = trackerA
        )
        val gateP1 = CompletableDeferred<Result<File>>()
        val handleP1 = coordinatorA.enqueue(
            pdfAttachment("P1"),
            TransferKind.READER_OPEN,
            resolver = { gateP1.await() }
        )
        runCurrent()
        assertEquals(1, recorderA.starts)
        assertEquals(AppWorkSnapshot(transferActive = true), trackerA.snapshot.value)

        trackerA.onSystemTimeout()
        assertEquals(1, recorderA.stops)
        coordinatorA.cancelAll(TransferCancelReason.SYSTEM_TIMEOUT)
        val reservation = coordinatorA.reserveForegroundLease()
        assertNotNull("a reservation after a timeout must be granted", reservation)
        val held = reservation!!
        assertEquals(2, recorderA.starts)
        assertEquals(AppWorkSnapshot(transferActive = true), trackerA.snapshot.value)

        runCurrent()
        val p1Failure = handleP1.result.await().exceptionOrNull()
        assertTrue("P1 must be cancelled after the system timeout", p1Failure is DownloadCancelledException)
        assertEquals(1, recorderA.stops)
        assertEquals(AppWorkSnapshot(transferActive = true), trackerA.snapshot.value)

        held.close()
        assertEquals(2, recorderA.stops)
        assertEquals(AppWorkSnapshot(), trackerA.snapshot.value)
        assertEquals(0, gateA.activeSharedCount)

        // Part B: reservation first, then timeout and cancel-all, then a new enqueue joins it.
        val gateB = MaintenanceGate()
        val recorderB = TrackerRecorder()
        val trackerB = recorderB.tracker
        val coordinatorB = PdfTransferCoordinator(
            scope = backgroundScope,
            maintenanceGate = gateB,
            workTracker = trackerB
        )
        val reservationB = coordinatorB.reserveForegroundLease()
        assertNotNull("a fresh reservation must be granted", reservationB)
        val heldB = reservationB!!
        assertEquals(1, recorderB.starts)
        assertEquals(AppWorkSnapshot(transferActive = true), trackerB.snapshot.value)

        trackerB.onSystemTimeout()
        assertEquals(1, recorderB.stops)
        assertEquals(AppWorkSnapshot(systemTimeout = true), trackerB.snapshot.value)
        coordinatorB.cancelAll(TransferCancelReason.SYSTEM_TIMEOUT)

        val handleX2 = coordinatorB.enqueue(
            pdfAttachment("X2"),
            TransferKind.READER_OPEN,
            resolver = { Result.success(File("/tmp/X2.pdf")) }
        )
        assertEquals(2, recorderB.starts)
        assertEquals(AppWorkSnapshot(transferActive = true), trackerB.snapshot.value)

        runCurrent()
        assertTrue(handleX2.result.await().isSuccess)
        assertEquals(1, recorderB.stops)
        assertEquals(AppWorkSnapshot(transferActive = true), trackerB.snapshot.value)

        heldB.close()
        assertEquals(2, recorderB.stops)
        assertEquals(AppWorkSnapshot(), trackerB.snapshot.value)
        assertEquals(0, gateB.activeSharedCount)
    }

    @Test
    fun windowSyncStartsFirstThenTransferAdmissionJoinsTheRunningLease() = runTest {
        val gate = MaintenanceGate()
        val recorder = TrackerRecorder()
        val tracker = recorder.tracker
        val syncGate = CompletableDeferred<Unit>()
        var syncRuns = 0
        val controller = SyncController(
            syncLibrary = {
                syncRuns++
                syncGate.await()
                Result.success(Unit)
            },
            scope = backgroundScope,
            maintenanceGate = gate,
            foregroundTracker = tracker
        )
        val coordinator = PdfTransferCoordinator(
            scope = backgroundScope,
            maintenanceGate = gate,
            workTracker = tracker
        )
        val gateP1 = CompletableDeferred<Result<File>>()
        val handleP1 = coordinator.enqueue(
            pdfAttachment("P1"),
            TransferKind.READER_OPEN,
            resolver = { gateP1.await() }
        )
        runCurrent()
        assertEquals(1, recorder.starts)
        assertEquals(AppWorkSnapshot(transferActive = true), tracker.snapshot.value)

        tracker.onSystemTimeout()
        assertEquals(1, recorder.stops)
        coordinator.cancelAll(TransferCancelReason.SYSTEM_TIMEOUT)
        val startResult = controller.start(false, SyncTrigger.MANUAL)
        assertTrue("the new sync run must start", startResult is SyncStartResult.Started)
        assertEquals(2, recorder.starts)
        assertEquals(AppWorkSnapshot(syncActive = true), tracker.snapshot.value)
        runCurrent()
        assertEquals(1, syncRuns)

        val handleX3 = coordinator.enqueue(
            pdfAttachment("X3"),
            TransferKind.READER_OPEN,
            resolver = { Result.success(File("/tmp/X3.pdf")) }
        )
        assertEquals(2, recorder.starts)
        assertEquals(
            AppWorkSnapshot(syncActive = true, transferActive = true),
            tracker.snapshot.value
        )

        runCurrent()
        assertTrue(handleX3.result.await().isSuccess)
        val p1Failure = handleP1.result.await().exceptionOrNull()
        assertTrue("P1 must be cancelled after the system timeout", p1Failure is DownloadCancelledException)
        assertEquals(1, recorder.stops)
        assertEquals(AppWorkSnapshot(syncActive = true), tracker.snapshot.value)
        assertEquals(1, gate.activeSharedCount)

        syncGate.complete(Unit)
        runCurrent()
        assertFalse(controller.isRunning)
        assertEquals(2, recorder.stops)
        assertEquals(AppWorkSnapshot(), tracker.snapshot.value)
        assertEquals(0, gate.activeSharedCount)
        assertEquals(1, syncRuns)
    }

    @Test
    fun admissionBetweenTimeoutAndCancelAllIsCancelledNotLeftWithoutLease() = runTest {
        val gate = MaintenanceGate()
        val recorder = TrackerRecorder()
        val tracker = recorder.tracker
        val coordinator = PdfTransferCoordinator(
            scope = backgroundScope,
            maintenanceGate = gate,
            workTracker = tracker
        )
        val gateP1 = CompletableDeferred<Result<File>>()
        val handleP1 = coordinator.enqueue(
            pdfAttachment("P1"),
            TransferKind.READER_OPEN,
            resolver = { gateP1.await() }
        )
        runCurrent()
        assertEquals(1, recorder.starts)

        tracker.onSystemTimeout()
        assertEquals(1, recorder.stops)
        val handleX4 = coordinator.enqueue(
            pdfAttachment("X4"),
            TransferKind.READER_OPEN,
            resolver = { Result.success(File("/tmp/X4.pdf")) }
        )
        assertEquals(2, recorder.starts)
        assertEquals(AppWorkSnapshot(transferActive = true), tracker.snapshot.value)

        coordinator.cancelAll(TransferCancelReason.SYSTEM_TIMEOUT)
        runCurrent()
        val x4Failure = handleX4.result.await().exceptionOrNull()
        assertTrue("X4 must be cancelled by cancelAll", x4Failure is DownloadCancelledException)
        assertEquals("Download cancelled for attachment X4", x4Failure?.message)
        val p1Failure = handleP1.result.await().exceptionOrNull()
        assertTrue("P1 must be cancelled by cancelAll", p1Failure is DownloadCancelledException)
        assertEquals("Download cancelled for attachment P1", p1Failure?.message)
        assertEquals(2, recorder.stops)
        assertEquals(AppWorkSnapshot(), tracker.snapshot.value)
        assertNoActiveQueueItems(coordinator)
        assertEquals(0, gate.activeSharedCount)
    }

    @Test
    fun systemTimeoutThenNewSyncAfterOldRunSettlesStartsAgain() = runTest {
        val gate = MaintenanceGate()
        val recorder = TrackerRecorder()
        val tracker = recorder.tracker
        val firstRunGate = CompletableDeferred<Unit>()
        var runs = 0
        val controller = SyncController(
            syncLibrary = {
                runs++
                if (runs == 1) firstRunGate.await()
                Result.success(Unit)
            },
            scope = backgroundScope,
            maintenanceGate = gate,
            foregroundTracker = tracker
        )

        assertTrue(controller.start(false, SyncTrigger.MANUAL) is SyncStartResult.Started)
        runCurrent()
        assertEquals(1, runs)
        assertEquals(1, recorder.starts)
        assertEquals(AppWorkSnapshot(syncActive = true), tracker.snapshot.value)

        tracker.onSystemTimeout()
        assertEquals(1, recorder.stops)
        assertEquals(AppWorkSnapshot(systemTimeout = true), tracker.snapshot.value)
        controller.requestCancel(SyncCancelReason.SYSTEM_TIMEOUT)

        assertTrue(
            "a cancelling run must still block a new start",
            controller.start(false, SyncTrigger.MANUAL) is SyncStartResult.AlreadyRunning
        )
        assertEquals(1, runs)
        assertEquals(1, recorder.starts)

        runCurrent()
        assertFalse(controller.isRunning)
        assertEquals(1, recorder.stops)
        assertEquals(AppWorkSnapshot(systemTimeout = true), tracker.snapshot.value)
        assertEquals(0, gate.activeSharedCount)

        assertTrue(controller.start(false, SyncTrigger.MANUAL) is SyncStartResult.Started)
        assertEquals(2, recorder.starts)
        assertEquals(AppWorkSnapshot(syncActive = true), tracker.snapshot.value)
        runCurrent()
        assertFalse(controller.isRunning)
        assertEquals(2, recorder.stops)
        assertEquals(AppWorkSnapshot(), tracker.snapshot.value)
        assertEquals(0, gate.activeSharedCount)
        assertEquals(2, runs)
    }
}
