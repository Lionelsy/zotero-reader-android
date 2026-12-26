package io.github.lionelsy.zoteroreader.sync.transfer

import io.github.lionelsy.zoteroreader.sync.MaintenanceGate
import io.github.lionelsy.zoteroreader.sync.SyncController
import io.github.lionelsy.zoteroreader.sync.SyncStartResult
import io.github.lionelsy.zoteroreader.sync.SyncTrigger
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * P2-5 baseline-green regression guards from DESIGN-B §5.1 (one per affected component).
 *
 * These already pass at f6f09ef and must keep passing after the fix; they are NOT red tests and
 * contain no P2-5 new API references.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class P2_5BaselineGreenRegressionGuardsTest {

    @Test
    fun stopServiceRuntimeFailureAfterTheLeaseIsClearedIsContained() {
        var starts = 0
        var stops = 0
        val tracker = ForegroundWorkTracker(
            startService = { starts++ },
            stopService = {
                stops++
                throw IllegalStateException("stop failed")
            }
        )

        tracker.beginSync()
        assertEquals(1, starts)

        tracker.endSync()
        assertEquals(1, stops)
        assertEquals(AppWorkSnapshot(), tracker.snapshot.value)
    }

    @Test
    fun reentrantBeginDuringAnInFlightStartDoesNotStartASecondService() {
        var starts = 0
        var stops = 0
        lateinit var tracker: ForegroundWorkTracker
        tracker = ForegroundWorkTracker(
            startService = {
                starts++
                tracker.beginTransfers()
            },
            stopService = { stops++ }
        )

        tracker.beginSync()
        assertEquals("a reentrant begin during an in-flight start must not start again", 1, starts)
        assertTrue(tracker.snapshot.value.syncActive)
        assertTrue(tracker.snapshot.value.transferActive)

        tracker.endSync()
        assertEquals("transfer work still holds the lease", 0, stops)
        tracker.endTransfers()
        assertEquals(1, stops)
        assertEquals(AppWorkSnapshot(), tracker.snapshot.value)
    }

    @Test
    fun ordinaryForegroundStartRejectionStillRunsTheSyncAndEndsClean() = runTest {
        val gate = MaintenanceGate()
        val calls = mutableListOf<Boolean>()
        var starts = 0
        var stops = 0
        val tracker = ForegroundWorkTracker(
            startService = {
                starts++
                throw IllegalStateException("startForegroundService not allowed")
            },
            stopService = { stops++ }
        )
        val controller = SyncController(
            syncLibrary = { force -> calls += force; Result.success(Unit) },
            scope = backgroundScope,
            maintenanceGate = gate,
            foregroundTracker = tracker
        )

        val result = controller.start(false, SyncTrigger.MANUAL)
        assertTrue("a plain RuntimeException must not drop the sync", result is SyncStartResult.Started)
        runCurrent()
        assertEquals(listOf(false), calls)
        assertFalse(controller.isRunning)
        assertEquals(1, starts)
        assertEquals(1, stops)
        assertEquals(0, gate.activeSharedCount)
        assertEquals(AppWorkSnapshot(), tracker.snapshot.value)
    }
}
