package io.github.lionelsy.zoteroreader.sync.transfer

import io.github.lionelsy.zoteroreader.data.db.AttachmentEntity
import io.github.lionelsy.zoteroreader.data.onedrive.DownloadCancelledException
import io.github.lionelsy.zoteroreader.sync.MaintenanceGate
import java.io.File
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withContext
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * P2-5 new-API red tests for the [PdfTransferCoordinator] foreground reservation API and the
 * [ForegroundLeaseReservation] / [ForegroundReservationScope] helper contracts
 * (DESIGN-B §5.1 #26–#34, #38).
 *
 * References the frozen P2-5 additions (`reserveForegroundLease()`, `ForegroundLeaseReservation`,
 * `ForegroundReservationScope`, `AppWorkSnapshot.foregroundServicePending`, the `onStartFailure`
 * constructor parameter). At f6f09ef these symbols do not exist, so the unit-test compilation is
 * the baseline red signal; after implementation every assertion must pass.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class PdfTransferCoordinatorReservationTest {

    private fun attachment(key: String, title: String = "Paper $key") = AttachmentEntity(
        key = key,
        parentItemKey = "ITEM_$key",
        title = title,
        filename = "$key.pdf",
        contentType = "application/pdf"
    )

    @Test
    fun stopCancellationReleasedByAReservationStillClearsTheLeaseAndKeepsCloseIdempotent() = runTest {
        val gate = MaintenanceGate()
        val stopCancellation = CancellationException("stop cancelled")
        var starts = 0
        var stopCalls = 0
        val tracker = ForegroundWorkTracker(
            startService = { starts++ },
            stopService = {
                stopCalls++
                throw stopCancellation
            }
        )
        val coordinator = PdfTransferCoordinator(
            scope = backgroundScope,
            maintenanceGate = gate,
            workTracker = tracker
        )

        val reservation = coordinator.reserveForegroundLease()
        assertNotNull("a reservation outside maintenance must be granted", reservation)
        val held = reservation!!
        assertEquals(1, starts)
        assertEquals(AppWorkSnapshot(transferActive = true), tracker.snapshot.value)
        assertEquals(0, gate.activeSharedCount)

        val thrown = assertThrows(CancellationException::class.java) { held.close() }
        assertSame(stopCancellation, thrown)
        assertEquals(1, stopCalls)
        assertEquals(
            "the tracker lease must be cleared before stop rethrows",
            AppWorkSnapshot(),
            tracker.snapshot.value
        )

        held.close()
        assertEquals("a repeated close must not release or stop again", 1, stopCalls)
        assertEquals(1, starts)
        assertEquals(0, gate.activeSharedCount)
        assertEquals(AppWorkSnapshot(), tracker.snapshot.value)
    }

    @Test
    fun foregroundReservationStartsSynchronouslyAndStopsWhenReleasedWithoutWork() = runTest {
        val gate = MaintenanceGate()
        var starts = 0
        var stops = 0
        val tracker = ForegroundWorkTracker(
            startService = { starts++ },
            stopService = { stops++ }
        )
        val coordinator = PdfTransferCoordinator(
            scope = backgroundScope,
            maintenanceGate = gate,
            workTracker = tracker
        )

        val reservation = coordinator.reserveForegroundLease()
        assertNotNull(reservation)
        val held = reservation!!
        // No runCurrent(): the service start must happen synchronously inside reserve().
        assertEquals(1, starts)
        assertEquals(0, stops)
        assertEquals(AppWorkSnapshot(transferActive = true), tracker.snapshot.value)
        assertEquals(0, gate.activeSharedCount)

        held.close()
        assertEquals(1, stops)
        assertEquals(AppWorkSnapshot(), tracker.snapshot.value)

        held.close()
        assertEquals(1, stops)
        assertEquals(0, gate.activeSharedCount)
        assertEquals(1, starts)
    }

    @Test
    fun foregroundReservationKeepsTheLeaseAcrossEnqueuedWorkUntilReleased() = runTest {
        val gate = MaintenanceGate()
        var starts = 0
        var stops = 0
        val tracker = ForegroundWorkTracker(
            startService = { starts++ },
            stopService = { stops++ }
        )
        val coordinator = PdfTransferCoordinator(
            scope = backgroundScope,
            maintenanceGate = gate,
            workTracker = tracker
        )

        val reservation = coordinator.reserveForegroundLease()
        assertNotNull(reservation)
        val held = reservation!!
        assertEquals(1, starts)

        val resolverGate = CompletableDeferred<Result<File>>()
        val handle = coordinator.enqueue(
            attachment("A"),
            TransferKind.READER_OPEN,
            resolver = { resolverGate.await() }
        )
        runCurrent()
        assertEquals(TransferItemState.RUNNING, coordinator.queue.value.items.single().state)
        assertEquals(1, gate.activeSharedCount)
        assertEquals(1, starts)

        held.close()
        assertEquals("work still holds the service after the reservation closes", 0, stops)
        assertEquals(1, starts)
        assertEquals(AppWorkSnapshot(transferActive = true), tracker.snapshot.value)

        resolverGate.complete(Result.success(File("/tmp/a.pdf")))
        runCurrent()
        assertTrue(handle.result.isCompleted)
        assertTrue(handle.result.getCompleted().isSuccess)
        assertEquals(1, stops)
        assertEquals(AppWorkSnapshot(), tracker.snapshot.value)
        assertEquals(0, gate.activeSharedCount)
        assertEquals(1, starts)
        assertEquals(1, stops)
    }

    @Test
    fun workCompletingBeforeReservationCloseDoesNotStopTheServiceUntilTheReservationCloses() = runTest {
        val gate = MaintenanceGate()
        var starts = 0
        var stops = 0
        val tracker = ForegroundWorkTracker(
            startService = { starts++ },
            stopService = { stops++ }
        )
        val coordinator = PdfTransferCoordinator(
            scope = backgroundScope,
            maintenanceGate = gate,
            workTracker = tracker
        )

        val resolverGate = CompletableDeferred<Result<File>>()
        val handle = coordinator.enqueue(
            attachment("A"),
            TransferKind.READER_OPEN,
            resolver = { resolverGate.await() }
        )
        runCurrent()
        assertEquals(1, starts)
        assertEquals(TransferItemState.RUNNING, coordinator.queue.value.items.single().state)

        val reservation = coordinator.reserveForegroundLease()
        assertNotNull(reservation)
        val held = reservation!!
        assertEquals("an existing service must not start again for a reservation", 1, starts)

        resolverGate.complete(Result.success(File("/tmp/a.pdf")))
        runCurrent()
        assertTrue(handle.result.isCompleted)
        assertTrue(handle.result.getCompleted().isSuccess)
        assertEquals(TransferItemState.SUCCEEDED, coordinator.queue.value.items.single().state)
        assertEquals("the reservation must keep the service alive after the work completes", 0, stops)
        assertEquals(AppWorkSnapshot(transferActive = true), tracker.snapshot.value)
        assertEquals(0, gate.activeSharedCount)

        held.close()
        assertEquals(1, stops)
        assertEquals(AppWorkSnapshot(), tracker.snapshot.value)
        assertEquals(1, starts)
    }

    @Test
    fun foregroundReservationIsRefusedDuringMaintenance() = runTest {
        val gate = MaintenanceGate()
        var starts = 0
        var stops = 0
        val tracker = ForegroundWorkTracker(
            startService = { starts++ },
            stopService = { stops++ }
        )
        val coordinator = PdfTransferCoordinator(
            scope = backgroundScope,
            maintenanceGate = gate,
            workTracker = tracker
        )

        val token = coordinator.beginMaintenance(TransferMaintenanceReason.CLEAR_PDF_CACHE)
        val refused = coordinator.reserveForegroundLease()
        assertNull("maintenance must refuse a foreground reservation", refused)
        assertEquals(0, starts)
        assertEquals(0, stops)
        assertEquals(AppWorkSnapshot(), tracker.snapshot.value)
        assertEquals(0, gate.activeSharedCount)

        token.close()
        val reservation = coordinator.reserveForegroundLease()
        assertNotNull("after maintenance closes a reservation must be granted", reservation)
        val held = reservation!!
        assertEquals(1, starts)
        assertEquals(AppWorkSnapshot(transferActive = true), tracker.snapshot.value)
        assertEquals(0, gate.activeSharedCount)

        held.close()
        assertEquals(1, stops)
        assertEquals(AppWorkSnapshot(), tracker.snapshot.value)
        assertEquals(0, gate.activeSharedCount)
    }

    @Test
    fun maintenanceQueueClearKeepsAReservationLeaseUntilTheTokenCloses() = runTest {
        val gate = MaintenanceGate()
        var starts = 0
        var stops = 0
        val tracker = ForegroundWorkTracker(
            startService = { starts++ },
            stopService = { stops++ }
        )
        val coordinator = PdfTransferCoordinator(
            scope = backgroundScope,
            maintenanceGate = gate,
            workTracker = tracker
        )

        val reservation = coordinator.reserveForegroundLease()
        assertNotNull(reservation)
        val held = reservation!!
        assertEquals(1, starts)

        val resolverGate = CompletableDeferred<Unit>()
        val handle = coordinator.enqueue(
            attachment("A"),
            TransferKind.READER_OPEN,
            resolver = {
                withContext(NonCancellable) { resolverGate.await() }
                Result.success(File("/tmp/a.pdf"))
            }
        )
        runCurrent()
        assertEquals(TransferItemState.RUNNING, coordinator.queue.value.items.single().state)
        assertEquals(1, gate.activeSharedCount)

        val token = coordinator.beginMaintenance(TransferMaintenanceReason.CLEAR_ALL)
        val idle = coordinator.cancelAllAndAwait(100L)
        assertFalse("a NonCancellable resolver must outlive the await timeout", idle)
        assertTrue("the maintenance clear must drop the queue rows", coordinator.queue.value.items.isEmpty())
        assertTrue(handle.result.isCompleted)
        assertTrue(
            "clearQueueForMaintenance must cancel the cleared handle",
            handle.result.getCompleted().exceptionOrNull() is DownloadCancelledException
        )
        assertEquals(0, gate.activeSharedCount)
        assertEquals("the reservation must hold the lease through the queue clear", 0, stops)
        assertEquals(AppWorkSnapshot(transferActive = true), tracker.snapshot.value)

        token.close()
        assertEquals("closing the maintenance token must not drop the reservation lease", 0, stops)
        assertEquals(AppWorkSnapshot(transferActive = true), tracker.snapshot.value)

        held.close()
        assertEquals(1, stops)
        assertEquals(AppWorkSnapshot(), tracker.snapshot.value)

        resolverGate.complete(Unit)
        runCurrent()
        assertEquals("cleaning up the coroutine must not stop the service again", 1, stops)
        assertEquals(0, gate.activeSharedCount)
        assertEquals(AppWorkSnapshot(), tracker.snapshot.value)
    }

    @Test
    fun pendingTransferStartIsRetriedByANewAdmissionButNotByCompletionEvents() = runTest {
        val gate = MaintenanceGate()
        var startAttempts = 0
        var stops = 0
        val tracker = ForegroundWorkTracker(
            startService = {
                startAttempts++
                when (startAttempts) {
                    1, 2 -> throw IllegalStateException("attempt $startAttempts denied")
                    else -> Unit
                }
            },
            stopService = { stops++ },
            onStartFailure = {}
        )
        val coordinator = PdfTransferCoordinator(
            scope = backgroundScope,
            maintenanceGate = gate,
            workTracker = tracker
        )

        val reservation = coordinator.reserveForegroundLease()
        assertNotNull(reservation)
        val held = reservation!!
        assertEquals(1, startAttempts)
        assertEquals(0, stops)
        assertEquals(
            AppWorkSnapshot(transferActive = true, foregroundServicePending = true),
            tracker.snapshot.value
        )

        val handleA = coordinator.enqueue(
            attachment("A"),
            TransferKind.READER_OPEN,
            resolver = { Result.success(File("/tmp/a.pdf")) }
        )
        assertEquals("a new admission must retry the pending start", 2, startAttempts)
        assertEquals(
            AppWorkSnapshot(transferActive = true, foregroundServicePending = true),
            tracker.snapshot.value
        )

        runCurrent()
        assertTrue(handleA.result.isCompleted)
        assertTrue(handleA.result.getCompleted().isSuccess)
        assertEquals(
            TransferItemState.SUCCEEDED,
            coordinator.queue.value.items.single { it.id == handleA.transferId }.state
        )
        assertEquals("a completion event must not retry the pending start", 2, startAttempts)
        assertEquals("the reservation must keep the service from stopping", 0, stops)
        assertEquals(
            AppWorkSnapshot(transferActive = true, foregroundServicePending = true),
            tracker.snapshot.value
        )

        val handleB = coordinator.enqueue(
            attachment("B"),
            TransferKind.READER_OPEN,
            resolver = { Result.success(File("/tmp/b.pdf")) }
        )
        assertEquals("a second new admission must retry again", 3, startAttempts)
        assertEquals(AppWorkSnapshot(transferActive = true), tracker.snapshot.value)
        assertFalse(tracker.snapshot.value.foregroundServicePending)

        runCurrent()
        assertTrue(handleB.result.isCompleted)
        assertTrue(handleB.result.getCompleted().isSuccess)

        held.close()
        assertEquals(1, stops)
        assertEquals(AppWorkSnapshot(), tracker.snapshot.value)
        assertEquals(0, gate.activeSharedCount)
        assertEquals(3, startAttempts)
    }

    @Test
    fun multipleReservationsShareOneLeaseUntilTheLastOneCloses() = runTest {
        val gate = MaintenanceGate()
        var starts = 0
        var stops = 0
        val tracker = ForegroundWorkTracker(
            startService = { starts++ },
            stopService = { stops++ }
        )
        val coordinator = PdfTransferCoordinator(
            scope = backgroundScope,
            maintenanceGate = gate,
            workTracker = tracker
        )

        val r1 = coordinator.reserveForegroundLease()
        val r2 = coordinator.reserveForegroundLease()
        assertNotNull(r1)
        assertNotNull(r2)
        val first = r1!!
        val second = r2!!
        assertEquals("two reservations must share one service start", 1, starts)
        assertEquals(0, stops)
        assertEquals(AppWorkSnapshot(transferActive = true), tracker.snapshot.value)

        first.close()
        assertEquals("the first reservation closing must not stop the shared service", 0, stops)
        assertEquals(AppWorkSnapshot(transferActive = true), tracker.snapshot.value)

        second.close()
        assertEquals(1, stops)
        assertEquals(AppWorkSnapshot(), tracker.snapshot.value)
        assertEquals(0, gate.activeSharedCount)
        assertEquals(1, starts)
        assertEquals(1, stops)
    }

    @Test
    fun foregroundLeaseReservationCloseIsIdempotentUnderRepeatedAndConcurrentClose() = runTest {
        // 1. Direct reservation: repeated and concurrent close release exactly once.
        val sequentialReleases = AtomicInteger(0)
        val sequential = ForegroundLeaseReservation { sequentialReleases.incrementAndGet() }
        sequential.close()
        sequential.close()
        sequential.close()
        assertEquals(1, sequentialReleases.get())

        val concurrentReleases = AtomicInteger(0)
        val concurrent = ForegroundLeaseReservation { concurrentReleases.incrementAndGet() }
        val ready = CountDownLatch(2)
        val go = CountDownLatch(1)
        val threads = List(2) {
            Thread {
                ready.countDown()
                go.await(5, TimeUnit.SECONDS)
                concurrent.close()
            }
        }
        threads.forEach { it.start() }
        assertTrue(ready.await(5, TimeUnit.SECONDS))
        go.countDown()
        threads.forEach { thread ->
            thread.join(5_000)
            assertFalse("a close thread must finish", thread.isAlive)
        }
        assertEquals(1, concurrentReleases.get())

        // 2. Coordinator-level: repeated/concurrent close of one reservation while another holds.
        val gate = MaintenanceGate()
        var starts = 0
        var stops = 0
        val tracker = ForegroundWorkTracker(
            startService = { starts++ },
            stopService = { stops++ }
        )
        val coordinator = PdfTransferCoordinator(
            scope = backgroundScope,
            maintenanceGate = gate,
            workTracker = tracker
        )
        val r1 = coordinator.reserveForegroundLease()
        val r2 = coordinator.reserveForegroundLease()
        assertNotNull(r1)
        assertNotNull(r2)
        val first = r1!!
        val second = r2!!
        assertEquals(1, starts)

        first.close()
        val ready1 = CountDownLatch(2)
        val go1 = CountDownLatch(1)
        val closeThreads = List(2) {
            Thread {
                ready1.countDown()
                go1.await(5, TimeUnit.SECONDS)
                first.close()
            }
        }
        closeThreads.forEach { it.start() }
        assertTrue(ready1.await(5, TimeUnit.SECONDS))
        go1.countDown()
        closeThreads.forEach { thread ->
            thread.join(5_000)
            assertFalse("a close thread must finish", thread.isAlive)
        }
        assertEquals("the second reservation still holds the shared lease", 0, stops)
        assertEquals(0, gate.activeSharedCount)
        assertEquals(AppWorkSnapshot(transferActive = true), tracker.snapshot.value)

        second.close()
        second.close()
        assertEquals(1, stops)
        assertEquals(AppWorkSnapshot(), tracker.snapshot.value)
        assertEquals(0, gate.activeSharedCount)
        assertEquals(1, starts)
        assertEquals(1, stops)
    }

    @Test
    fun foregroundReservationScopeReleasesExactlyOnceAcrossReturnFailureCancellationEarlyExitAndNullReservation() = runTest {
        // 1. Normal return.
        val returnReleases = AtomicInteger(0)
        val returnScope = ForegroundReservationScope(ForegroundLeaseReservation { returnReleases.incrementAndGet() })
        returnScope.runBatch { }
        assertEquals(1, returnReleases.get())

        // 2. Exception propagates unchanged and releases once.
        val failureReleases = AtomicInteger(0)
        val failureScope = ForegroundReservationScope(ForegroundLeaseReservation { failureReleases.incrementAndGet() })
        val failure = IllegalStateException("batch failed")
        val caughtFailure = try {
            failureScope.runBatch { throw failure }
            null
        } catch (t: Throwable) {
            t
        }
        assertSame(failure, caughtFailure)
        assertEquals(1, failureReleases.get())

        // 3. Cancellation propagates and releases once.
        val cancelReleases = AtomicInteger(0)
        val cancelScope = ForegroundReservationScope(ForegroundLeaseReservation { cancelReleases.incrementAndGet() })
        val started = CompletableDeferred<Unit>()
        var cancellationCaught: Throwable? = null
        val job = launch(start = CoroutineStart.UNDISPATCHED) {
            try {
                cancelScope.runBatch {
                    started.complete(Unit)
                    awaitCancellation()
                }
            } catch (e: CancellationException) {
                cancellationCaught = e
                throw e
            }
        }
        started.await()
        job.cancelAndJoin()
        assertTrue("the cancellation must propagate through runBatch", cancellationCaught is CancellationException)
        assertEquals(1, cancelReleases.get())

        // 4. Early return.
        val earlyReleases = AtomicInteger(0)
        val earlyScope = ForegroundReservationScope(ForegroundLeaseReservation { earlyReleases.incrementAndGet() })
        earlyScope.runBatch { return@runBatch }
        assertEquals(1, earlyReleases.get())

        // 5. Null reservation: body runs, close/runBatch are harmless no-ops.
        var nullBodyRan = false
        val nullScope = ForegroundReservationScope(null)
        nullScope.runBatch { nullBodyRan = true }
        nullScope.close()
        nullScope.close()
        assertTrue(nullBodyRan)

        // 6. close() before runBatch: body still runs, still releases exactly once.
        val earlyCloseReleases = AtomicInteger(0)
        val earlyCloseScope = ForegroundReservationScope(
            ForegroundLeaseReservation { earlyCloseReleases.incrementAndGet() }
        )
        var earlyCloseBodyRan = false
        earlyCloseScope.close()
        assertEquals(1, earlyCloseReleases.get())
        earlyCloseScope.runBatch { earlyCloseBodyRan = true }
        assertTrue("closing the scope before runBatch must not skip the body", earlyCloseBodyRan)
        assertEquals(1, earlyCloseReleases.get())

        // 7. Explicit close() then runBatch and another close(): still one release.
        val explicitReleases = AtomicInteger(0)
        val explicitScope = ForegroundReservationScope(
            ForegroundLeaseReservation { explicitReleases.incrementAndGet() }
        )
        var explicitBodyRan = false
        explicitScope.close()
        explicitScope.runBatch { explicitBodyRan = true }
        explicitScope.close()
        assertTrue(explicitBodyRan)
        assertEquals(1, explicitReleases.get())

        // 8. Normal runBatch followed by close() (invokeOnCompletion fallback): still one release.
        val fallbackReleases = AtomicInteger(0)
        val fallbackScope = ForegroundReservationScope(
            ForegroundLeaseReservation { fallbackReleases.incrementAndGet() }
        )
        fallbackScope.runBatch { }
        fallbackScope.close()
        assertEquals(1, fallbackReleases.get())
    }

    @Test
    fun serviceDestroyedPendingLeaseIsRetriedByTheNextAdmissionAndRejectedRetryIsRetriedAgain() = runTest {
        val gate = MaintenanceGate()
        var startAttempts = 0
        var stops = 0
        val tracker = ForegroundWorkTracker(
            startService = {
                startAttempts++
                if (startAttempts == 2) throw IllegalStateException("retry denied")
            },
            stopService = { stops++ },
            onStartFailure = {}
        )
        val coordinator = PdfTransferCoordinator(
            scope = backgroundScope,
            maintenanceGate = gate,
            workTracker = tracker
        )

        val reservation = coordinator.reserveForegroundLease()
        assertNotNull(reservation)
        val held = reservation!!
        assertEquals(1, startAttempts)
        assertEquals(AppWorkSnapshot(transferActive = true), tracker.snapshot.value)

        tracker.onServiceDestroyed()
        assertEquals(
            AppWorkSnapshot(transferActive = true, foregroundServicePending = true),
            tracker.snapshot.value
        )

        val handleA = coordinator.enqueue(
            attachment("A"),
            TransferKind.READER_OPEN,
            resolver = { Result.success(File("/tmp/a.pdf")) }
        )
        assertEquals("the next admission must retry the pending start", 2, startAttempts)
        assertEquals(
            AppWorkSnapshot(transferActive = true, foregroundServicePending = true),
            tracker.snapshot.value
        )
        runCurrent()
        assertTrue(handleA.result.isCompleted)
        assertTrue(handleA.result.getCompleted().isSuccess)
        assertEquals(
            "a completion event must not retry the pending start",
            2,
            startAttempts
        )

        val handleB = coordinator.enqueue(
            attachment("B"),
            TransferKind.READER_OPEN,
            resolver = { Result.success(File("/tmp/b.pdf")) }
        )
        assertEquals("a rejected retry must be retried by the following admission", 3, startAttempts)
        assertEquals(AppWorkSnapshot(transferActive = true), tracker.snapshot.value)
        assertFalse(tracker.snapshot.value.foregroundServicePending)
        runCurrent()
        assertTrue(handleB.result.isCompleted)
        assertTrue(handleB.result.getCompleted().isSuccess)

        held.close()
        assertEquals(1, stops)
        assertEquals(AppWorkSnapshot(), tracker.snapshot.value)
        assertEquals(0, gate.activeSharedCount)
    }

    @Test
    fun reserveFailureRollsBackTheForegroundReservationForCancellationAndError() = runTest {
        val cancellation = CancellationException("reserve start cancelled")
        var cancelAttempts = 0
        var cancelStops = 0
        val cancelTracker = ForegroundWorkTracker(
            startService = {
                cancelAttempts++
                if (cancelAttempts == 1) throw cancellation
            },
            stopService = { cancelStops++ },
            onStartFailure = {}
        )
        val cancelGate = MaintenanceGate()
        val cancelCoordinator = PdfTransferCoordinator(
            scope = backgroundScope,
            maintenanceGate = cancelGate,
            workTracker = cancelTracker
        )

        val thrown = assertThrows(CancellationException::class.java) {
            cancelCoordinator.reserveForegroundLease()
            Unit
        }
        assertSame(cancellation, thrown)
        assertEquals(1, cancelAttempts)
        assertEquals(0, cancelStops)
        assertEquals(AppWorkSnapshot(), cancelTracker.snapshot.value)

        val cancelReservation = cancelCoordinator.reserveForegroundLease()
        assertNotNull("the rolled-back reservation must allow a later reservation", cancelReservation)
        val cancelHeld = cancelReservation!!
        assertEquals(2, cancelAttempts)
        assertEquals(AppWorkSnapshot(transferActive = true), cancelTracker.snapshot.value)
        cancelHeld.close()
        assertEquals(1, cancelStops)
        assertEquals(AppWorkSnapshot(), cancelTracker.snapshot.value)
        assertEquals(0, cancelGate.activeSharedCount)

        val fatal = OutOfMemoryError("reserve start error")
        var errorAttempts = 0
        var errorStops = 0
        val errorTracker = ForegroundWorkTracker(
            startService = {
                errorAttempts++
                if (errorAttempts == 1) throw fatal
            },
            stopService = { errorStops++ },
            onStartFailure = {}
        )
        val errorGate = MaintenanceGate()
        val errorCoordinator = PdfTransferCoordinator(
            scope = backgroundScope,
            maintenanceGate = errorGate,
            workTracker = errorTracker
        )

        val thrownError = assertThrows(OutOfMemoryError::class.java) {
            errorCoordinator.reserveForegroundLease()
            Unit
        }
        assertSame(fatal, thrownError)
        assertEquals(1, errorAttempts)
        assertEquals(0, errorStops)
        assertEquals(AppWorkSnapshot(), errorTracker.snapshot.value)

        val errorReservation = errorCoordinator.reserveForegroundLease()
        assertNotNull("the Error rollback must allow a later reservation", errorReservation)
        val errorHeld = errorReservation!!
        assertEquals(2, errorAttempts)
        assertEquals(AppWorkSnapshot(transferActive = true), errorTracker.snapshot.value)
        errorHeld.close()
        assertEquals(1, errorStops)
        assertEquals(AppWorkSnapshot(), errorTracker.snapshot.value)
        assertEquals(0, errorGate.activeSharedCount)
    }

    @Test
    fun followerAdmissionCancellationRollsBackOnlyTheFollower() = runTest {
        val gate = MaintenanceGate()
        var startAttempts = 0
        var stops = 0
        val startCancellation = CancellationException("follower start cancelled")
        val tracker = ForegroundWorkTracker(
            startService = {
                startAttempts++
                if (startAttempts == 2) throw startCancellation
            },
            stopService = { stops++ },
            onStartFailure = {}
        )
        val coordinator = PdfTransferCoordinator(
            scope = backgroundScope,
            maintenanceGate = gate,
            workTracker = tracker
        )

        val resolverGate = CompletableDeferred<Result<File>>()
        val leader = coordinator.enqueue(
            attachment("K"),
            TransferKind.TRANSLATION_BATCH,
            resolver = { resolverGate.await() }
        )
        runCurrent()
        assertEquals(
            TransferItemState.RUNNING,
            coordinator.queue.value.items.single { it.id == leader.transferId }.state
        )
        assertEquals(1, gate.activeSharedCount)
        assertEquals(1, startAttempts)

        tracker.onServiceDestroyed()
        assertEquals(
            AppWorkSnapshot(transferActive = true, foregroundServicePending = true),
            tracker.snapshot.value
        )

        val thrown = assertThrows(CancellationException::class.java) {
            coordinator.enqueue(
                attachment("K"),
                TransferKind.READER_OPEN,
                resolver = { Result.success(File("/tmp/f.pdf")) }
            )
        }
        assertSame(startCancellation, thrown)
        assertEquals(
            "the rolled-back follower must not remain in the queue",
            listOf(leader.transferId),
            coordinator.queue.value.items.map { it.id }
        )
        assertEquals(TransferItemState.RUNNING, coordinator.queue.value.items.single().state)
        assertEquals("the rolled-back follower must release its shared lease", 1, gate.activeSharedCount)
        assertEquals(2, startAttempts)
        assertEquals(0, stops)
        assertEquals(
            AppWorkSnapshot(transferActive = true, foregroundServicePending = true),
            tracker.snapshot.value
        )

        resolverGate.complete(Result.success(File("/tmp/k.pdf")))
        runCurrent()
        assertTrue(leader.result.isCompleted)
        assertTrue(leader.result.getCompleted().isSuccess)
        assertEquals(1, stops)
        assertEquals(AppWorkSnapshot(), tracker.snapshot.value)
        assertEquals(0, gate.activeSharedCount)
    }
}
