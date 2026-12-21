package io.github.lionelsy.zoteroreader.sync

import io.github.lionelsy.zoteroreader.sync.transfer.AppWorkSnapshot
import io.github.lionelsy.zoteroreader.sync.transfer.ForegroundWorkTracker
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import java.util.concurrent.CyclicBarrier
import java.util.concurrent.atomic.AtomicReference
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class SyncControllerMaintenanceTest {

    @Test
    fun maintenanceRefusesSyncStartUntilTheExclusiveLeaseCloses() = runTest {
        val gate = MaintenanceGate()
        val calls = mutableListOf<Boolean>()
        var starts = 0
        val controller = SyncController(
            syncLibrary = { forceFull -> calls += forceFull; Result.success(Unit) },
            scope = backgroundScope,
            startForegroundService = { starts++ },
            maintenanceGate = gate
        )
        val exclusive = gate.tryAcquireExclusive()!!
        assertEquals(SyncStartResult.Maintenance, controller.start(false, SyncTrigger.MANUAL))
        assertTrue(calls.isEmpty())
        assertEquals(0, starts)
        assertFalse(controller.isRunning)

        exclusive.close()
        val result = controller.start(false, SyncTrigger.MANUAL)
        assertTrue(result is SyncStartResult.Started)
        runCurrent()
        assertEquals(listOf(false), calls)
        assertEquals(1, starts)
    }

    @Test
    fun automaticFullSyncIsRefusedBeforeAnyLeaseIsTaken() = runTest {
        val gate = MaintenanceGate()
        val calls = mutableListOf<Boolean>()
        val controller = SyncController(
            syncLibrary = { forceFull -> calls += forceFull; Result.success(Unit) },
            scope = backgroundScope,
            maintenanceGate = gate
        )
        assertEquals(
            SyncStartResult.AutoFullSyncNotAllowed,
            controller.start(forceFullSync = true, trigger = SyncTrigger.AUTO_FOREGROUND)
        )
        assertEquals(0, gate.activeSharedCount)
        assertTrue(calls.isEmpty())
        val started = controller.start(forceFullSync = false, trigger = SyncTrigger.AUTO_FOREGROUND)
        assertTrue(started is SyncStartResult.Started)
        runCurrent()
        assertEquals(listOf(false), calls)
        assertFalse(controller.isRunning)
    }

    @Test
    fun aSyncAndATransferShareOneForegroundServiceLease() = runTest {
        var starts = 0
        var stops = 0
        val tracker = ForegroundWorkTracker({ starts++ }, { stops++ })
        val gate = CompletableDeferred<Result<Unit>>()
        val controller = SyncController(
            syncLibrary = { gate.await() },
            scope = backgroundScope,
            maintenanceGate = MaintenanceGate(),
            foregroundTracker = tracker
        )
        assertTrue(controller.start(false) != null)
        runCurrent()
        assertEquals(1, starts)
        assertEquals(AppWorkSnapshot(syncActive = true), tracker.snapshot.value)

        tracker.beginTransfers()
        assertEquals(AppWorkSnapshot(syncActive = true, transferActive = true), tracker.snapshot.value)
        gate.complete(Result.success(Unit))
        runCurrent()
        assertFalse(controller.isRunning)
        assertEquals("sync ending must keep the service for active transfers", 0, stops)
        assertEquals(AppWorkSnapshot(transferActive = true), tracker.snapshot.value)
        tracker.endTransfers()
        assertEquals(1, stops)
        assertEquals(AppWorkSnapshot(), tracker.snapshot.value)
    }

    @Test
    fun concurrentStartAndExclusiveMaintenanceLeaseOnlyOneWins() {
        repeat(20) {
            val gate = MaintenanceGate()
            val running = CompletableDeferred<Result<Unit>>()
            val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
            val controller = SyncController(
                syncLibrary = { running.await() },
                scope = scope,
                maintenanceGate = gate
            )
            val barrier = CyclicBarrier(2)
            val leaseRef = AtomicReference<MaintenanceGate.Lease?>()
            val startRef = AtomicReference<SyncStartResult?>()
            val leaseThread = Thread {
                barrier.await()
                leaseRef.set(gate.tryAcquireExclusive())
            }
            val startThread = Thread {
                barrier.await()
                startRef.set(controller.start(false, SyncTrigger.MANUAL))
            }
            leaseThread.start()
            startThread.start()
            leaseThread.join(5_000)
            startThread.join(5_000)
            assertFalse(leaseThread.isAlive)
            assertFalse(startThread.isAlive)
            val startResult = startRef.get()
            when (startResult) {
                SyncStartResult.Maintenance -> {
                    assertTrue("refused start must not hold a shared lease", leaseRef.get() != null)
                    assertEquals(0, gate.activeSharedCount)
                }
                is SyncStartResult.Started -> {
                    assertEquals("admitted sync holds one shared lease", 1, gate.activeSharedCount)
                    // Maintenance is allowed to overlap an already-admitted shared owner; it must
                    // be able to stop and join that run before wiping.
                    runBlocking { controller.cancelAndJoin() }
                }
                else -> error("unexpected start result: $startResult")
            }
            leaseRef.get()?.close()
            assertEquals(0, gate.activeSharedCount)
            running.complete(Result.success(Unit))
            scope.cancel()
        }
    }

    @Test
    fun cancellingSyncDoesNotReleaseOrStopTheTransferLease() = runTest {
        var starts = 0
        var stops = 0
        val tracker = ForegroundWorkTracker({ starts++ }, { stops++ })
        val gate = CompletableDeferred<Result<Unit>>()
        val controller = SyncController(
            syncLibrary = { gate.await() },
            scope = backgroundScope,
            foregroundTracker = tracker
        )
        tracker.beginTransfers()
        val started = controller.start(false)
        assertTrue(started != null)
        runCurrent()
        assertEquals(1, starts)
        controller.cancel()
        runCurrent()
        assertTrue(started!!.isCancelled)
        assertEquals(SyncCancelReason.USER, controller.cancellationNotices.value.single().reason)
        assertEquals("PDF work keeps the service alive after sync cancel", 0, stops)
        assertTrue(tracker.snapshot.value.transferActive)
        tracker.endTransfers()
        assertEquals(1, stops)
    }
}
