package io.github.lionelsy.zoteroreader.sync.transfer

import io.github.lionelsy.zoteroreader.data.db.AttachmentEntity
import io.github.lionelsy.zoteroreader.data.onedrive.DownloadCancelledException
import io.github.lionelsy.zoteroreader.sync.MaintenanceGate
import java.io.File
import java.util.Collections
import kotlin.coroutines.CoroutineContext
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineExceptionHandler
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * P2-5 baseline red tests for the `syncWorkLeaseLocked()` cleanup paths of
 * [PdfTransferCoordinator] when `stopService` / `startService` throw `CancellationException` or
 * `Error` (DESIGN-B §5.1 #21–#25).
 *
 * These reference only production symbols that exist at f6f09ef and exercise real coordinator
 * queues, jobs and [MaintenanceGate] leases. On the unfixed tracker the cancellation / error is
 * swallowed, so the assertions fail at runtime; the fix cleans up and rethrows.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class PdfTransferCoordinatorLeaseCleanupBaselineRedTest {

    private fun attachment(key: String, title: String = "Paper $key") = AttachmentEntity(
        key = key,
        parentItemKey = "ITEM_$key",
        title = title,
        filename = "$key.pdf",
        contentType = "application/pdf"
    )

    private fun snapshotRow(coordinator: PdfTransferCoordinator, handle: TransferHandle): TransferItemSnapshot =
        coordinator.queue.value.items.first { it.id == handle.transferId }

    /** Delegates to a test dispatcher and remembers every [Job] seen while dispatching. */
    private class JobCapturingDispatcher(
        private val delegate: CoroutineDispatcher
    ) : CoroutineDispatcher() {
        val jobs: MutableSet<Job> = Collections.synchronizedSet(LinkedHashSet())

        override fun dispatch(context: CoroutineContext, block: Runnable) {
            context[Job]?.let { jobs += it }
            delegate.dispatch(context, block)
        }

        override fun isDispatchNeeded(context: CoroutineContext): Boolean = delegate.isDispatchNeeded(context)
    }

    @Test
    fun cancellationFromStopServiceWhileCompletingAnItemCancelsTheRunJobAndStillSettlesTheHandleAndReleasesTheLease() = runTest {
        val gate = MaintenanceGate()
        val stopCancellation = CancellationException("stop cancelled")
        var starts = 0
        var stops = 0
        val tracker = ForegroundWorkTracker(
            startService = { starts++ },
            stopService = {
                stops++
                throw stopCancellation
            }
        )
        val dispatcher = JobCapturingDispatcher(StandardTestDispatcher(testScheduler))
        val scope = CoroutineScope(SupervisorJob() + dispatcher)
        try {
            val coordinator = PdfTransferCoordinator(
                scope = scope,
                maintenanceGate = gate,
                workTracker = tracker
            )
            val handle = coordinator.enqueue(
                attachment("A"),
                TransferKind.READER_OPEN,
                resolver = { Result.success(File("/tmp/a.pdf")) }
            )
            runCurrent()

            assertTrue(
                "the handle must be settled before the stop failure is rethrown",
                handle.result.isCompleted
            )
            assertTrue(handle.result.getCompleted().isSuccess)
            assertEquals(
                "the entry lease must be closed before the stop failure is rethrown",
                0,
                gate.activeSharedCount
            )
            assertEquals(TransferItemState.SUCCEEDED, coordinator.queue.value.items.single().state)
            assertEquals(AppWorkSnapshot(), tracker.snapshot.value)
            assertEquals(1, starts)
            assertEquals(1, stops)
            val capturedJobs = dispatcher.jobs.toList()
            assertTrue("the runItem coroutine must have been dispatched", capturedJobs.isNotEmpty())
            capturedJobs.forEach { job ->
                assertTrue(
                    "a rethrown CancellationException must cancel the runItem job",
                    job.isCancelled
                )
            }
        } finally {
            scope.cancel()
        }
    }

    @Test
    fun errorFromStopServiceWhileCompletingAnItemIsReportedAndStillSettlesTheHandleAndReleasesTheLease() = runTest {
        val gate = MaintenanceGate()
        val stopError = AssertionError("stop failed")
        var starts = 0
        var stops = 0
        val tracker = ForegroundWorkTracker(
            startService = { starts++ },
            stopService = {
                stops++
                throw stopError
            }
        )
        val uncaught = Collections.synchronizedList(mutableListOf<Throwable>())
        val dispatcher = JobCapturingDispatcher(StandardTestDispatcher(testScheduler))
        val scope = CoroutineScope(
            SupervisorJob() + dispatcher +
                CoroutineExceptionHandler { _, error -> uncaught += error }
        )
        try {
            val coordinator = PdfTransferCoordinator(
                scope = scope,
                maintenanceGate = gate,
                workTracker = tracker
            )
            val handle = coordinator.enqueue(
                attachment("A"),
                TransferKind.READER_OPEN,
                resolver = { Result.success(File("/tmp/a.pdf")) }
            )
            runCurrent()

            assertTrue(
                "the handle must be settled before the stop failure is rethrown",
                handle.result.isCompleted
            )
            assertTrue(handle.result.getCompleted().isSuccess)
            assertEquals(
                "the entry lease must be closed before the stop failure is rethrown",
                0,
                gate.activeSharedCount
            )
            assertEquals(TransferItemState.SUCCEEDED, coordinator.queue.value.items.single().state)
            assertEquals(AppWorkSnapshot(), tracker.snapshot.value)
            assertEquals(1, starts)
            assertEquals(1, stops)
            assertEquals("the stop Error must reach the handler exactly once", 1, uncaught.size)
            assertSame(stopError, uncaught.single())
        } finally {
            scope.cancel()
        }
    }

    @Test
    fun cancellationFromStopServiceDuringCancelAllStillSettlesQueuedTargetsAndReleasesLeases() = runTest {
        val gate = MaintenanceGate()
        val startFailures = listOf<Throwable?>(
            null,
            CancellationException("second start"),
            CancellationException("third start")
        )
        var startAttempts = 0
        var successfulStarts = 0
        var stops = 0
        var followerCalls = 0
        val tracker = ForegroundWorkTracker(
            startService = {
                val failure = startFailures.getOrNull(startAttempts)
                startAttempts++
                if (failure != null) throw failure
                successfulStarts++
            },
            stopService = { stops++ }
        )
        val coordinator = PdfTransferCoordinator(
            scope = backgroundScope,
            maintenanceGate = gate,
            workTracker = tracker
        )
        val gateP1 = CompletableDeferred<Result<File>>()
        val handleP1 = coordinator.enqueue(
            attachment("K"),
            TransferKind.TRANSLATION_BATCH,
            resolver = { gateP1.await() }
        )
        runCurrent()
        assertEquals(TransferItemState.RUNNING, snapshotRow(coordinator, handleP1).state)

        val handleF = coordinator.enqueue(
            attachment("K"),
            TransferKind.READER_OPEN,
            resolver = {
                followerCalls++
                Result.success(File("/tmp/k-follower.pdf"))
            }
        )
        assertEquals(
            "the same-key reader open must become a queued follower",
            TransferItemState.QUEUED,
            snapshotRow(coordinator, handleF).state
        )
        assertNull(snapshotRow(coordinator, handleF).queuePosition)
        assertEquals(1, startAttempts)

        tracker.onSystemTimeout()
        assertEquals("system timeout stops the service once", 1, stops)

        val thrownOnAdmission = assertThrows(CancellationException::class.java) {
            coordinator.enqueue(
                attachment("X"),
                TransferKind.READER_OPEN,
                resolver = { Result.success(File("/tmp/x.pdf")) }
            )
            Unit
        }
        assertSame(startFailures[1], thrownOnAdmission)

        val thrownOnCancelAll = assertThrows(CancellationException::class.java) {
            coordinator.cancelAll()
        }
        assertSame(startFailures[2], thrownOnCancelAll)
        assertTrue(
            "the queued follower handle must be settled before the failure is rethrown",
            handleF.result.isCompleted
        )
        assertTrue(handleF.result.getCompleted().exceptionOrNull() is DownloadCancelledException)

        runCurrent()

        assertTrue(handleP1.result.isCompleted)
        assertTrue(
            "the running leader handle must be settled as cancelled",
            handleP1.result.getCompleted().exceptionOrNull() is DownloadCancelledException
        )
        val items = coordinator.queue.value.items
        assertEquals(2, items.size)
        assertTrue(items.all { it.state == TransferItemState.CANCELLED })
        assertTrue(items.none {
            it.state == TransferItemState.QUEUED || it.state == TransferItemState.RUNNING
        })
        assertEquals(0, gate.activeSharedCount)
        assertEquals(AppWorkSnapshot(), tracker.snapshot.value)
        assertEquals(3, startAttempts)
        assertEquals(1, successfulStarts)
        assertEquals(1, stops)
        assertEquals("the follower resolver must never run", 0, followerCalls)
    }

    @Test
    fun errorFromStopServiceDuringCancelActiveForKeyStillSettlesCancelledHandlesAndReleasesLeases() = runTest {
        val gate = MaintenanceGate()
        val startFailures = listOf<Throwable?>(
            null,
            CancellationException("second start"),
            AssertionError("fg start")
        )
        var startAttempts = 0
        var successfulStarts = 0
        var stops = 0
        var followerCalls = 0
        val tracker = ForegroundWorkTracker(
            startService = {
                val failure = startFailures.getOrNull(startAttempts)
                startAttempts++
                if (failure != null) throw failure
                successfulStarts++
            },
            stopService = { stops++ }
        )
        val coordinator = PdfTransferCoordinator(
            scope = backgroundScope,
            maintenanceGate = gate,
            workTracker = tracker
        )
        val gateP1 = CompletableDeferred<Result<File>>()
        val handleP1 = coordinator.enqueue(
            attachment("K1"),
            TransferKind.TRANSLATION_BATCH,
            resolver = { gateP1.await() }
        )
        runCurrent()
        assertEquals(TransferItemState.RUNNING, snapshotRow(coordinator, handleP1).state)

        val handleF = coordinator.enqueue(
            attachment("K1"),
            TransferKind.READER_OPEN,
            resolver = {
                followerCalls++
                Result.success(File("/tmp/k1-follower.pdf"))
            }
        )
        assertEquals(
            "the same-key reader open must become a queued follower",
            TransferItemState.QUEUED,
            snapshotRow(coordinator, handleF).state
        )
        assertNull(snapshotRow(coordinator, handleF).queuePosition)
        assertEquals(1, startAttempts)

        tracker.onSystemTimeout()
        assertEquals("system timeout stops the service once", 1, stops)

        val thrownOnAdmission = assertThrows(CancellationException::class.java) {
            coordinator.enqueue(
                attachment("X"),
                TransferKind.READER_OPEN,
                resolver = { Result.success(File("/tmp/x.pdf")) }
            )
            Unit
        }
        assertSame(startFailures[1], thrownOnAdmission)

        val thrownOnCancel = assertThrows(AssertionError::class.java) {
            coordinator.cancelActiveForKey("K1")
            Unit
        }
        assertSame(startFailures[2], thrownOnCancel)
        assertTrue(
            "the queued follower handle must be settled before the failure is rethrown",
            handleF.result.isCompleted
        )
        assertTrue(handleF.result.getCompleted().exceptionOrNull() is DownloadCancelledException)

        runCurrent()

        assertTrue(handleP1.result.isCompleted)
        assertTrue(
            "the running leader handle must be settled as cancelled",
            handleP1.result.getCompleted().exceptionOrNull() is DownloadCancelledException
        )
        val items = coordinator.queue.value.items
        assertEquals(2, items.size)
        assertTrue(items.all { it.state == TransferItemState.CANCELLED })
        assertTrue(items.none {
            it.state == TransferItemState.QUEUED || it.state == TransferItemState.RUNNING
        })
        assertEquals(0, gate.activeSharedCount)
        assertEquals(AppWorkSnapshot(), tracker.snapshot.value)
        assertEquals(3, startAttempts)
        assertEquals(1, successfulStarts)
        assertEquals(1, stops)
        assertEquals("the follower resolver must never run", 0, followerCalls)
    }

    @Test
    fun cancellationFromStartServiceDuringBeginKeyMaintenanceRollsBackTheKeyGateAndReleasesTheLease() = runTest {
        val gate = MaintenanceGate()
        val fileService = P2_5BaselineFakeFileService()
        val startFailures = listOf<Throwable?>(
            null,
            CancellationException("second start"),
            CancellationException("third start"),
            null
        )
        var startAttempts = 0
        var successfulStarts = 0
        var stops = 0
        var followerCalls = 0
        val tracker = ForegroundWorkTracker(
            startService = {
                val failure = startFailures.getOrNull(startAttempts)
                startAttempts++
                if (failure != null) throw failure
                successfulStarts++
            },
            stopService = { stops++ }
        )
        val coordinator = PdfTransferCoordinator(
            scope = backgroundScope,
            fileServiceProvider = { fileService },
            maintenanceGate = gate,
            workTracker = tracker
        )
        val gateP1 = CompletableDeferred<Result<File>>()
        val handleP1 = coordinator.enqueue(
            attachment("K"),
            TransferKind.TRANSLATION_BATCH,
            resolver = { gateP1.await() }
        )
        runCurrent()
        assertEquals(TransferItemState.RUNNING, snapshotRow(coordinator, handleP1).state)

        val handleF = coordinator.enqueue(
            attachment("K"),
            TransferKind.READER_OPEN,
            resolver = {
                followerCalls++
                Result.success(File("/tmp/k-follower.pdf"))
            }
        )
        assertEquals(
            "the same-key reader open must become a queued follower",
            TransferItemState.QUEUED,
            snapshotRow(coordinator, handleF).state
        )
        assertNull(snapshotRow(coordinator, handleF).queuePosition)
        assertEquals(1, startAttempts)

        tracker.onSystemTimeout()
        assertEquals("system timeout stops the service once", 1, stops)

        val thrownOnAdmission = assertThrows(CancellationException::class.java) {
            coordinator.enqueue(
                attachment("X"),
                TransferKind.READER_OPEN,
                resolver = { Result.success(File("/tmp/x.pdf")) }
            )
            Unit
        }
        assertSame(startFailures[1], thrownOnAdmission)

        val thrownOnMaintenance = assertThrows(CancellationException::class.java) {
            coordinator.beginKeyMaintenance("K")
            Unit
        }
        assertSame(startFailures[2], thrownOnMaintenance)
        assertEquals(
            "the key gate must be closed and reopened in a pair before rethrow",
            listOf("begin:K", "end:K"),
            fileService.keyEvents
        )
        assertTrue(
            "the queued follower handle must be settled before the failure is rethrown",
            handleF.result.isCompleted
        )
        assertTrue(handleF.result.getCompleted().exceptionOrNull() is DownloadCancelledException)

        runCurrent()

        assertTrue(handleP1.result.isCompleted)
        assertTrue(
            "the running leader handle must be settled as cancelled",
            handleP1.result.getCompleted().exceptionOrNull() is DownloadCancelledException
        )
        val cancelledItems = coordinator.queue.value.items
        assertEquals(2, cancelledItems.size)
        assertTrue(cancelledItems.all { it.state == TransferItemState.CANCELLED })
        assertTrue(cancelledItems.none {
            it.state == TransferItemState.QUEUED || it.state == TransferItemState.RUNNING
        })
        assertEquals(0, gate.activeSharedCount)
        assertEquals(AppWorkSnapshot(), tracker.snapshot.value)
        assertEquals(3, startAttempts)
        assertEquals(1, successfulStarts)
        assertEquals(1, stops)
        assertEquals("the follower resolver must never run", 0, followerCalls)

        val after = coordinator.enqueue(
            attachment("K"),
            TransferKind.READER_OPEN,
            resolver = { Result.success(File("/tmp/k.pdf")) }
        )
        runCurrent()
        assertTrue(
            "the key must be usable again after the rolled-back maintenance",
            after.result.isCompleted
        )
        assertTrue(after.result.getCompleted().isSuccess)
        assertEquals(TransferItemState.SUCCEEDED, snapshotRow(coordinator, after).state)
        assertEquals(listOf("begin:K", "end:K"), fileService.keyEvents)
        assertEquals(4, startAttempts)
        assertEquals(2, successfulStarts)
        assertEquals(2, stops)
        assertEquals(0, gate.activeSharedCount)
        assertEquals(AppWorkSnapshot(), tracker.snapshot.value)
    }

    @Test
    fun beginKeyMaintenanceCancellingACapacityQueuedEntryClosesItsOpenSharedLease() = runTest {
        val gate = MaintenanceGate()
        var starts = 0
        var stops = 0
        var queuedResolverCalls = 0
        val tracker = ForegroundWorkTracker(
            startService = { starts++ },
            stopService = { stops++ }
        )
        val coordinator = PdfTransferCoordinator(
            scope = backgroundScope,
            maintenanceGate = gate,
            workTracker = tracker
        )
        val gateK1 = CompletableDeferred<Result<File>>()
        val gateK2 = CompletableDeferred<Result<File>>()
        val handleK1 = coordinator.enqueue(
            attachment("K1"),
            TransferKind.TRANSLATION_BATCH,
            resolver = { gateK1.await() }
        )
        val handleK2 = coordinator.enqueue(
            attachment("K2"),
            TransferKind.TRANSLATION_BATCH,
            resolver = { gateK2.await() }
        )
        val handleQueued = coordinator.enqueue(
            attachment("Q"),
            TransferKind.TRANSLATION_BATCH,
            resolver = {
                queuedResolverCalls++
                Result.success(File("/tmp/q.pdf"))
            }
        )
        runCurrent()
        assertEquals(TransferItemState.RUNNING, snapshotRow(coordinator, handleK1).state)
        assertEquals(TransferItemState.RUNNING, snapshotRow(coordinator, handleK2).state)
        assertEquals(TransferItemState.QUEUED, snapshotRow(coordinator, handleQueued).state)
        assertEquals(3, gate.activeSharedCount)
        assertEquals(1, starts)

        val token = coordinator.beginKeyMaintenance("Q")
        assertEquals(TransferItemState.CANCELLED, snapshotRow(coordinator, handleQueued).state)
        assertTrue(handleQueued.result.isCompleted)
        assertTrue(handleQueued.result.getCompleted().exceptionOrNull() is DownloadCancelledException)
        assertEquals("the cancelled QUEUED entry's open shared lease must be closed", 2, gate.activeSharedCount)
        assertEquals(0, queuedResolverCalls)
        token.close()

        coordinator.cancelAll()
        runCurrent()
        assertTrue(handleK1.result.isCompleted)
        assertTrue(handleK2.result.isCompleted)
        assertEquals(TransferItemState.CANCELLED, snapshotRow(coordinator, handleK1).state)
        assertEquals(TransferItemState.CANCELLED, snapshotRow(coordinator, handleK2).state)
        assertEquals(0, gate.activeSharedCount)
        assertEquals(AppWorkSnapshot(), tracker.snapshot.value)
        assertEquals(1, stops)
    }
}
