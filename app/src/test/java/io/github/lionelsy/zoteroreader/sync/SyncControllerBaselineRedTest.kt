package io.github.lionelsy.zoteroreader.sync

import io.github.lionelsy.zoteroreader.sync.transfer.AppWorkSnapshot
import io.github.lionelsy.zoteroreader.sync.transfer.ForegroundWorkTracker
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertSame
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * P2-5 baseline red tests for [SyncController.start] (DESIGN-B §5.1 #39–#40).
 *
 * Uses only the existing SyncController constructor, MaintenanceGate and ForegroundWorkTracker
 * API present at f6f09ef. On the unfixed tracker the startup CancellationException / Error is
 * swallowed, so assertThrows fails at runtime; the fix rethrows after releasing the shared lease.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class SyncControllerBaselineRedTest {

    @Test
    fun cancellationFromBeginSyncReleasesTheSharedLease() = runTest {
        val gate = MaintenanceGate()
        val calls = mutableListOf<Boolean>()
        var starts = 0
        var stops = 0
        val cancellation = CancellationException("start cancelled")
        var failNext: Throwable? = cancellation
        val tracker = ForegroundWorkTracker(
            startService = {
                starts++
                val failure = failNext
                if (failure != null) {
                    failNext = null
                    throw failure
                }
            },
            stopService = { stops++ }
        )
        val controller = SyncController(
            syncLibrary = { force -> calls += force; Result.success(Unit) },
            scope = backgroundScope,
            maintenanceGate = gate,
            foregroundTracker = tracker
        )

        val thrown = assertThrows(CancellationException::class.java) {
            controller.start(false, SyncTrigger.MANUAL)
            Unit
        }
        assertSame("cancellation must be rethrown as the original instance", cancellation, thrown)
        assertEquals("a refused admission must release its shared maintenance lease", 0, gate.activeSharedCount)
        assertFalse(controller.isRunning)
        assertEquals("no sync job may start when beginSync throws", emptyList<Boolean>(), calls)
        assertEquals(1, starts)
        assertEquals(0, stops)
        assertFalse(tracker.snapshot.value.hasActiveWork)
        assertEquals(AppWorkSnapshot(), tracker.snapshot.value)

        val second = controller.start(false, SyncTrigger.MANUAL)
        assertTrue(second is SyncStartResult.Started)
        runCurrent()
        assertEquals(listOf(false), calls)
        assertFalse(controller.isRunning)
        assertEquals(2, starts)
        assertEquals(1, stops)
        assertEquals(0, gate.activeSharedCount)
        assertEquals(AppWorkSnapshot(), tracker.snapshot.value)
    }

    @Test
    fun errorFromBeginSyncReleasesTheSharedLease() = runTest {
        val gate = MaintenanceGate()
        val calls = mutableListOf<Boolean>()
        var starts = 0
        var stops = 0
        val startError = AssertionError("start boom")
        var failNext: Throwable? = startError
        val tracker = ForegroundWorkTracker(
            startService = {
                starts++
                val failure = failNext
                if (failure != null) {
                    failNext = null
                    throw failure
                }
            },
            stopService = { stops++ }
        )
        val controller = SyncController(
            syncLibrary = { force -> calls += force; Result.success(Unit) },
            scope = backgroundScope,
            maintenanceGate = gate,
            foregroundTracker = tracker
        )

        val thrown = assertThrows(AssertionError::class.java) {
            controller.start(false, SyncTrigger.MANUAL)
            Unit
        }
        assertSame("Error must be rethrown as the original instance", startError, thrown)
        assertEquals("a refused admission must release its shared maintenance lease", 0, gate.activeSharedCount)
        assertFalse(controller.isRunning)
        assertEquals("no sync job may start when beginSync throws", emptyList<Boolean>(), calls)
        assertEquals(1, starts)
        assertEquals(0, stops)
        assertFalse(tracker.snapshot.value.hasActiveWork)
        assertEquals(AppWorkSnapshot(), tracker.snapshot.value)

        val second = controller.start(false, SyncTrigger.MANUAL)
        assertTrue(second is SyncStartResult.Started)
        runCurrent()
        assertEquals(listOf(false), calls)
        assertFalse(controller.isRunning)
        assertEquals(2, starts)
        assertEquals(1, stops)
        assertEquals(0, gate.activeSharedCount)
        assertEquals(AppWorkSnapshot(), tracker.snapshot.value)
    }
}
