package io.github.lionelsy.zoteroreader.sync.transfer

import kotlinx.coroutines.CancellationException
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertSame
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * P2-5 new-API red tests for [ForegroundWorkTracker] recovery (DESIGN-B §5.1 #8–#15).
 *
 * References the frozen P2-5 additions (`AppWorkSnapshot.foregroundServicePending`,
 * `ForegroundWorkTracker(..., onStartFailure)`, `retryPendingServiceStart()`,
 * `onServiceDestroyed()`). At f6f09ef these names do not exist, so the unit-test compilation is
 * the baseline red signal; after implementation every assertion must pass.
 */
class ForegroundWorkTrackerRecoveryTest {

    @Test
    fun rejectedStartPublishesPendingAndClearsItOnTheRetry() {
        var startAttempts = 0
        var stops = 0
        var firstAttempt = true
        val tracker = ForegroundWorkTracker(
            startService = {
                startAttempts++
                if (firstAttempt) {
                    firstAttempt = false
                    throw IllegalStateException("startForegroundService not allowed")
                }
            },
            stopService = { stops++ }
        )

        tracker.beginSync()
        assertEquals(1, startAttempts)
        assertEquals(
            AppWorkSnapshot(syncActive = true, foregroundServicePending = true),
            tracker.snapshot.value
        )
        assertTrue(tracker.snapshot.value.hasActiveWork)
        assertEquals(0, stops)

        assertTrue(tracker.retryPendingServiceStart())
        assertEquals(2, startAttempts)
        assertEquals(AppWorkSnapshot(syncActive = true), tracker.snapshot.value)
        assertFalse(tracker.snapshot.value.foregroundServicePending)

        tracker.endSync()
        assertEquals(1, stops)
        assertEquals(AppWorkSnapshot(), tracker.snapshot.value)
    }

    @Test
    fun retryPendingServiceStartOnlyStartsWorkThatHasNotStarted() {
        var idleStarts = 0
        val idle = ForegroundWorkTracker({ idleStarts++ }, {})
        assertFalse(idle.retryPendingServiceStart())
        assertEquals("an idle tracker must not start the service", 0, idleStarts)

        var startedStarts = 0
        val started = ForegroundWorkTracker({ startedStarts++ }, {})
        started.beginSync()
        assertEquals(1, startedStarts)
        assertFalse("a started service must not be started again", started.retryPendingServiceStart())
        assertEquals(1, startedStarts)
        started.endSync()

        lateinit var inFlightTracker: ForegroundWorkTracker
        var inFlightStarts = 0
        var reentrantRetry: Boolean? = null
        inFlightTracker = ForegroundWorkTracker(
            startService = {
                inFlightStarts++
                reentrantRetry = inFlightTracker.retryPendingServiceStart()
            },
            stopService = {}
        )
        inFlightTracker.beginSync()
        assertEquals("an in-flight start must not be started a second time", 1, inFlightStarts)
        assertEquals(false, reentrantRetry)
        inFlightTracker.endSync()

        var pendingStarts = 0
        var pendingFirstAttempt = true
        val pending = ForegroundWorkTracker(
            startService = {
                pendingStarts++
                if (pendingFirstAttempt) {
                    pendingFirstAttempt = false
                    throw IllegalStateException("denied")
                }
            },
            stopService = {}
        )
        pending.beginSync()
        assertEquals(
            AppWorkSnapshot(syncActive = true, foregroundServicePending = true),
            pending.snapshot.value
        )
        assertTrue(
            "active work whose start was refused must be retried",
            pending.retryPendingServiceStart()
        )
        assertEquals(2, pendingStarts)
        assertEquals(AppWorkSnapshot(syncActive = true), pending.snapshot.value)
        pending.endSync()
    }

    @Test
    fun retryPendingServiceStartFailureIsThrottledToOneDiagnosticPerPeriod() {
        val failures = mutableListOf<Throwable>()
        var startAttempts = 0
        var stops = 0
        val tracker = ForegroundWorkTracker(
            startService = {
                startAttempts++
                when (startAttempts) {
                    1, 2, 3, 5 -> throw IllegalStateException("attempt $startAttempts denied")
                    else -> Unit
                }
            },
            stopService = { stops++ },
            onStartFailure = { failures += it }
        )

        tracker.beginSync()
        assertEquals(1, startAttempts)
        assertEquals(1, failures.size)
        assertEquals(
            AppWorkSnapshot(syncActive = true, foregroundServicePending = true),
            tracker.snapshot.value
        )

        assertTrue(tracker.retryPendingServiceStart())
        assertEquals(2, startAttempts)
        assertTrue(tracker.retryPendingServiceStart())
        assertEquals(3, startAttempts)
        assertEquals(
            "retries in the same failure period must not record another diagnostic",
            1,
            failures.size
        )
        assertEquals(
            AppWorkSnapshot(syncActive = true, foregroundServicePending = true),
            tracker.snapshot.value
        )

        assertTrue(tracker.retryPendingServiceStart())
        assertEquals(4, startAttempts)
        assertEquals(AppWorkSnapshot(syncActive = true), tracker.snapshot.value)
        assertEquals(1, failures.size)
        tracker.endSync()
        assertEquals(1, stops)
        assertEquals(AppWorkSnapshot(), tracker.snapshot.value)

        tracker.beginSync()
        assertEquals(5, startAttempts)
        assertEquals("a new failure period must record one new diagnostic", 2, failures.size)
        assertEquals(
            AppWorkSnapshot(syncActive = true, foregroundServicePending = true),
            tracker.snapshot.value
        )
    }

    @Test
    fun onSystemTimeoutClearsPendingAndStopsOnce() {
        var starts = 0
        var stops = 0
        var firstAttempt = true
        val tracker = ForegroundWorkTracker(
            startService = {
                starts++
                if (firstAttempt) {
                    firstAttempt = false
                    throw IllegalStateException("denied")
                }
            },
            stopService = { stops++ }
        )

        tracker.beginSync()
        assertEquals(
            AppWorkSnapshot(syncActive = true, foregroundServicePending = true),
            tracker.snapshot.value
        )

        tracker.onSystemTimeout()
        assertEquals(1, stops)
        assertEquals(AppWorkSnapshot(systemTimeout = true), tracker.snapshot.value)
        assertFalse(tracker.snapshot.value.foregroundServicePending)
        assertFalse(tracker.snapshot.value.syncActive)
        assertFalse(tracker.snapshot.value.transferActive)
        assertEquals(
            AppWorkSnapshot(systemTimeout = true, foregroundServicePending = false),
            tracker.snapshot.value
        )

        tracker.beginTransfers()
        assertEquals(2, starts)
        assertFalse(tracker.snapshot.value.systemTimeout)
        assertTrue(tracker.snapshot.value.transferActive)
        assertEquals(AppWorkSnapshot(transferActive = true), tracker.snapshot.value)
        tracker.endTransfers()
        assertEquals(2, stops)
        assertEquals(AppWorkSnapshot(), tracker.snapshot.value)
    }

    @Test
    fun onServiceDestroyedMarksPendingWhileActiveAndRecoversOnRetry() {
        var starts = 0
        var stops = 0
        val tracker = ForegroundWorkTracker(
            startService = { starts++ },
            stopService = { stops++ }
        )
        tracker.beginSync()
        assertEquals(1, starts)
        assertEquals(AppWorkSnapshot(syncActive = true), tracker.snapshot.value)

        tracker.onServiceDestroyed()
        assertEquals(
            "destroying the service must mark active work as pending",
            AppWorkSnapshot(syncActive = true, foregroundServicePending = true),
            tracker.snapshot.value
        )
        assertEquals(1, starts)
        assertEquals(0, stops)

        assertTrue(tracker.retryPendingServiceStart())
        assertEquals(2, starts)
        assertEquals(AppWorkSnapshot(syncActive = true), tracker.snapshot.value)
        assertFalse(tracker.snapshot.value.foregroundServicePending)

        tracker.endSync()
        assertEquals(1, stops)
        assertEquals(AppWorkSnapshot(), tracker.snapshot.value)
    }

    @Test
    fun onServiceDestroyedWithoutWorkLeavesTrackerClean() {
        var starts = 0
        var stops = 0
        var firstAttempt = true
        val tracker = ForegroundWorkTracker(
            startService = {
                starts++
                if (firstAttempt) {
                    firstAttempt = false
                    throw IllegalStateException("denied")
                }
            },
            stopService = { stops++ }
        )

        tracker.onServiceDestroyed()
        assertEquals("an idle tracker stays clean", AppWorkSnapshot(), tracker.snapshot.value)
        assertEquals(0, starts)
        assertEquals(0, stops)

        tracker.beginSync()
        tracker.onSystemTimeout()
        assertEquals(1, stops)
        assertEquals(AppWorkSnapshot(systemTimeout = true), tracker.snapshot.value)

        tracker.onServiceDestroyed()
        assertEquals(AppWorkSnapshot(systemTimeout = true), tracker.snapshot.value)
        assertFalse(tracker.snapshot.value.foregroundServicePending)
        assertEquals(1, starts)
        assertEquals(1, stops)
    }

    @Test
    fun cancellationFromStartServiceWithAnotherOwnersIntentLeavesPendingForRetry() {
        var startAttempts = 0
        var stops = 0
        val cancellation = CancellationException("start cancelled")
        val tracker = ForegroundWorkTracker(
            startService = {
                startAttempts++
                when (startAttempts) {
                    1 -> throw IllegalStateException("denied")
                    2 -> throw cancellation
                    else -> Unit
                }
            },
            stopService = { stops++ }
        )

        tracker.beginTransfers()
        assertEquals(1, startAttempts)
        assertEquals(
            AppWorkSnapshot(transferActive = true, foregroundServicePending = true),
            tracker.snapshot.value
        )

        val thrown = assertThrows(CancellationException::class.java) { tracker.beginSync() }
        assertSame(cancellation, thrown)
        assertEquals(2, startAttempts)
        assertEquals(
            "only the sync bit is rolled back; the pending transfer intent stays pending",
            AppWorkSnapshot(transferActive = true, foregroundServicePending = true),
            tracker.snapshot.value
        )
        assertFalse(tracker.snapshot.value.syncActive)
        assertTrue(tracker.snapshot.value.transferActive)
        assertEquals(0, stops)

        assertTrue(tracker.retryPendingServiceStart())
        assertEquals(3, startAttempts)
        assertEquals(AppWorkSnapshot(transferActive = true), tracker.snapshot.value)
        assertFalse(tracker.snapshot.value.foregroundServicePending)

        tracker.endTransfers()
        assertEquals(1, stops)
        assertEquals(AppWorkSnapshot(), tracker.snapshot.value)
    }

    @Test
    fun cancellationFromRetryPendingIsRethrownAndPendingFollowsActiveIntent() {
        var startAttempts = 0
        var stops = 0
        val firstCancellation = CancellationException("retry cancelled")
        val secondCancellation = CancellationException("retry cancelled after end")
        var snapshotAfterEndDuringFlight: AppWorkSnapshot? = null
        lateinit var tracker: ForegroundWorkTracker
        tracker = ForegroundWorkTracker(
            startService = {
                startAttempts++
                when (startAttempts) {
                    1 -> throw IllegalStateException("denied")
                    2 -> throw firstCancellation
                    3 -> {
                        tracker.endSync()
                        snapshotAfterEndDuringFlight = tracker.snapshot.value
                        throw secondCancellation
                    }
                    else -> Unit
                }
            },
            stopService = { stops++ }
        )
        tracker.beginSync()
        assertEquals(
            AppWorkSnapshot(syncActive = true, foregroundServicePending = true),
            tracker.snapshot.value
        )

        val firstThrown = assertThrows(CancellationException::class.java) {
            tracker.retryPendingServiceStart()
            Unit
        }
        assertSame(firstCancellation, firstThrown)
        assertEquals(2, startAttempts)
        assertEquals(
            "an active intent keeps pending after a cancelled retry",
            AppWorkSnapshot(syncActive = true, foregroundServicePending = true),
            tracker.snapshot.value
        )

        val secondThrown = assertThrows(CancellationException::class.java) {
            tracker.retryPendingServiceStart()
            Unit
        }
        assertSame(secondCancellation, secondThrown)
        assertEquals(3, startAttempts)
        assertEquals(
            "ending the last intent while the retry is in flight must not stop the service",
            AppWorkSnapshot(foregroundServicePending = true),
            snapshotAfterEndDuringFlight
        )
        assertEquals(
            "an empty intent must clear the stale pending flag after the rollback",
            AppWorkSnapshot(),
            tracker.snapshot.value
        )
        assertEquals("no stop must be called for a start that never completed", 0, stops)
        assertFalse(tracker.retryPendingServiceStart())
        assertEquals(3, startAttempts)
    }

    @Test
    fun successfulEmptyStartEndsFailurePeriodSoTheNextFailureRecordsAgain() {
        val failures = mutableListOf<Throwable>()
        var attempts = 0
        var stops = 0
        lateinit var tracker: ForegroundWorkTracker
        tracker = ForegroundWorkTracker(
            startService = {
                attempts++
                when (attempts) {
                    1, 3 -> throw IllegalStateException("attempt $attempts denied")
                    else -> tracker.endSync()
                }
            },
            stopService = { stops++ },
            onStartFailure = { failures += it }
        )

        tracker.beginSync()
        assertEquals(1, attempts)
        assertEquals(1, failures.size)
        assertEquals(
            AppWorkSnapshot(syncActive = true, foregroundServicePending = true),
            tracker.snapshot.value
        )

        assertTrue(tracker.retryPendingServiceStart())
        assertEquals(2, attempts)
        assertEquals("the empty-intent successful start still stops the service once", 1, stops)
        assertEquals(AppWorkSnapshot(), tracker.snapshot.value)

        tracker.beginSync()
        assertEquals(3, attempts)
        assertEquals("a new failure period must record one new diagnostic", 2, failures.size)
        assertEquals(
            AppWorkSnapshot(syncActive = true, foregroundServicePending = true),
            tracker.snapshot.value
        )
        tracker.endSync()
        assertEquals(2, stops)
        assertEquals(AppWorkSnapshot(), tracker.snapshot.value)
    }

    @Test
    fun rolledBackRetryWithEmptyIntentEndsFailurePeriodSoTheNextFailureRecordsAgain() {
        val failures = mutableListOf<Throwable>()
        var attempts = 0
        var stops = 0
        val cancellation = CancellationException("retry cancelled after end")
        lateinit var tracker: ForegroundWorkTracker
        tracker = ForegroundWorkTracker(
            startService = {
                attempts++
                when (attempts) {
                    1 -> throw IllegalStateException("attempt 1 denied")
                    2 -> {
                        tracker.endSync()
                        throw cancellation
                    }
                    3 -> throw IllegalStateException("attempt 3 denied")
                    else -> Unit
                }
            },
            stopService = { stops++ },
            onStartFailure = { failures += it }
        )

        tracker.beginSync()
        assertEquals(1, attempts)
        assertEquals(1, failures.size)
        val thrown = assertThrows(CancellationException::class.java) {
            tracker.retryPendingServiceStart()
            Unit
        }
        assertSame(cancellation, thrown)
        assertEquals(2, attempts)
        assertEquals("no stop is issued for a rolled-back start", 0, stops)
        assertEquals(AppWorkSnapshot(), tracker.snapshot.value)

        tracker.beginSync()
        assertEquals(3, attempts)
        assertEquals("a new failure period must record one new diagnostic", 2, failures.size)
        assertEquals(
            AppWorkSnapshot(syncActive = true, foregroundServicePending = true),
            tracker.snapshot.value
        )
        tracker.endSync()
        assertEquals(1, stops)
        assertEquals(AppWorkSnapshot(), tracker.snapshot.value)
    }

    @Test
    fun rolledBackRetryWithActiveIntentKeepsTheFailurePeriodDiagnosticThrottled() {
        val failures = mutableListOf<Throwable>()
        var attempts = 0
        var stops = 0
        val cancellation = CancellationException("sync start cancelled")
        val tracker = ForegroundWorkTracker(
            startService = {
                attempts++
                when (attempts) {
                    1 -> throw IllegalStateException("attempt 1 denied")
                    2 -> throw cancellation
                    3 -> throw IllegalStateException("attempt 3 denied")
                    4 -> Unit
                    5 -> throw IllegalStateException("attempt 5 denied")
                    else -> Unit
                }
            },
            stopService = { stops++ },
            onStartFailure = { failures += it }
        )

        tracker.beginTransfers()
        assertEquals(1, attempts)
        assertEquals(
            AppWorkSnapshot(transferActive = true, foregroundServicePending = true),
            tracker.snapshot.value
        )

        val thrown = assertThrows(CancellationException::class.java) { tracker.beginSync() }
        assertSame(cancellation, thrown)
        assertEquals(2, attempts)
        assertEquals(
            "a CE rollback while another intent stays active must not reset the failure period",
            1,
            failures.size
        )
        assertEquals(
            AppWorkSnapshot(transferActive = true, foregroundServicePending = true),
            tracker.snapshot.value
        )

        assertTrue(tracker.retryPendingServiceStart())
        assertEquals(3, attempts)
        assertEquals("the same failure period still records only one diagnostic", 1, failures.size)
        assertEquals(
            AppWorkSnapshot(transferActive = true, foregroundServicePending = true),
            tracker.snapshot.value
        )

        assertTrue(tracker.retryPendingServiceStart())
        assertEquals(4, attempts)
        assertEquals(AppWorkSnapshot(transferActive = true), tracker.snapshot.value)
        assertEquals(1, failures.size)
        tracker.endTransfers()
        assertEquals(1, stops)
        assertEquals(AppWorkSnapshot(), tracker.snapshot.value)

        tracker.beginTransfers()
        assertEquals(5, attempts)
        assertEquals("a new failure period must record one new diagnostic", 2, failures.size)
        assertEquals(
            AppWorkSnapshot(transferActive = true, foregroundServicePending = true),
            tracker.snapshot.value
        )
        tracker.endTransfers()
        assertEquals(2, stops)
        assertEquals(AppWorkSnapshot(), tracker.snapshot.value)
    }
}
