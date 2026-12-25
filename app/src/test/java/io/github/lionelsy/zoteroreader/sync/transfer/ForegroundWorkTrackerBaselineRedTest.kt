package io.github.lionelsy.zoteroreader.sync.transfer

import io.github.lionelsy.zoteroreader.util.SafeCrashRecorder
import java.util.Collections
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.CancellationException
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertSame
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * P2-5 baseline red tests for [ForegroundWorkTracker] (DESIGN-B §5.1 #1–#7).
 *
 * These reference only production symbols that exist at f6f09ef (two-argument constructor,
 * `begin`/`end`/`onSystemTimeout`/`clearSystemTimeout`/`snapshot`). On the unfixed tracker the
 * assertions fail at runtime; the fix makes them pass.
 */
class ForegroundWorkTrackerBaselineRedTest {

    @Test
    fun failedStartIsRetriedByTheNextOwnerAndReleasesWithOneStop() {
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

        tracker.beginSync()
        assertEquals("the first start attempt must be made once", 1, starts)
        assertEquals("a rejected start must not count as a stop", 0, stops)

        tracker.beginTransfers()
        assertEquals("the next owner must retry the pending foreground start", 2, starts)

        tracker.endSync()
        assertEquals("ending sync must keep the service for active transfers", 0, stops)

        tracker.endTransfers()
        assertEquals(1, stops)
        assertEquals(AppWorkSnapshot(), tracker.snapshot.value)
    }

    @Test
    fun cancellationFromStartServiceIsRethrownAndRollsBackTheLease() {
        var starts = 0
        var stops = 0
        val cancellation = CancellationException("start cancelled")
        var throwOnFirst = true
        val tracker = ForegroundWorkTracker(
            startService = {
                starts++
                if (throwOnFirst) {
                    throwOnFirst = false
                    throw cancellation
                }
            },
            stopService = { stops++ }
        )

        val thrown = assertThrows(CancellationException::class.java) { tracker.beginSync() }
        assertSame("cancellation must be rethrown as the original instance", cancellation, thrown)
        assertEquals(AppWorkSnapshot(), tracker.snapshot.value)
        assertFalse(tracker.snapshot.value.syncActive)
        assertEquals(1, starts)

        tracker.beginTransfers()
        assertEquals("the rolled-back lease must allow a later start attempt", 2, starts)
        assertEquals(AppWorkSnapshot(transferActive = true), tracker.snapshot.value)
        tracker.endTransfers()
        assertEquals(1, stops)
        assertEquals(AppWorkSnapshot(), tracker.snapshot.value)
    }

    @Test
    fun errorFromStartServiceIsRethrownAndRollsBackTheLease() {
        var starts = 0
        var stops = 0
        val startError = AssertionError("start boom")
        var throwOnFirst = true
        val tracker = ForegroundWorkTracker(
            startService = {
                starts++
                if (throwOnFirst) {
                    throwOnFirst = false
                    throw startError
                }
            },
            stopService = { stops++ }
        )

        val thrown = assertThrows(AssertionError::class.java) { tracker.beginSync() }
        assertSame("Error must be rethrown as the original instance", startError, thrown)
        assertEquals(AppWorkSnapshot(), tracker.snapshot.value)
        assertFalse(tracker.snapshot.value.syncActive)
        assertEquals(1, starts)

        tracker.beginTransfers()
        assertEquals("the rolled-back lease must allow a later start attempt", 2, starts)
        assertEquals(AppWorkSnapshot(transferActive = true), tracker.snapshot.value)
        tracker.endTransfers()
        assertEquals(1, stops)
        assertEquals(AppWorkSnapshot(), tracker.snapshot.value)
    }

    @Test
    fun rejectedStartRecordsAFixedTagNonFatalDiagnostic() {
        SafeCrashRecorder.clearRecentNonFatalsForTest()
        try {
            var starts = 0
            val tracker = ForegroundWorkTracker(
                startService = {
                    starts++
                    throw IllegalStateException(
                        "denied ?token=SENTINEL_TEST_TOKEN at /data/user/0/test/secret.pdf"
                    )
                },
                stopService = {}
            )

            tracker.beginSync()
            assertEquals(1, starts)

            val tagEntries = SafeCrashRecorder.getRecentNonFatals()
                .filter { it.contains("[foreground_service_start]") }
            assertEquals(
                "a rejected start must record exactly one fixed-tag diagnostic",
                1,
                tagEntries.size
            )
            val entry = tagEntries.single()
            assertTrue(entry.contains("IllegalStateException"))
            assertFalse("the diagnostic must not contain a token value", entry.contains("SENTINEL_TEST_TOKEN"))
            assertFalse(
                "the diagnostic must not contain a raw file path",
                entry.contains("/data/user/0/test/secret.pdf")
            )
        } finally {
            SafeCrashRecorder.clearRecentNonFatalsForTest()
        }
    }

    @Test
    fun secondOwnerBeginAfterARejectedStartRetriesAndDoesNotStopTheFirstOwner() {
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

        tracker.beginTransfers()
        assertEquals(1, starts)
        assertTrue(tracker.snapshot.value.transferActive)

        tracker.beginSync()
        assertEquals("the other owner's begin must retry the rejected start", 2, starts)
        assertTrue(tracker.snapshot.value.transferActive)
        assertTrue(tracker.snapshot.value.syncActive)

        tracker.endSync()
        assertEquals(AppWorkSnapshot(transferActive = true), tracker.snapshot.value)
        assertEquals("ending sync must not stop the first owner's service", 0, stops)

        tracker.endTransfers()
        assertEquals(1, stops)
        assertEquals(2, starts)
        assertEquals(AppWorkSnapshot(), tracker.snapshot.value)
    }

    @Test
    fun cancellationFromStopServiceIsRethrownAfterTheLeaseIsCleared() {
        var starts = 0
        var stops = 0
        val stopCancellation = CancellationException("stop cancelled")
        val tracker = ForegroundWorkTracker(
            startService = { starts++ },
            stopService = {
                stops++
                throw stopCancellation
            }
        )

        tracker.beginSync()
        assertEquals(1, starts)
        assertTrue(tracker.snapshot.value.syncActive)

        val thrown = assertThrows(CancellationException::class.java) { tracker.endSync() }
        assertSame("stop cancellation must be rethrown as the original instance", stopCancellation, thrown)
        assertEquals(1, stops)
        assertEquals("the lease state must be cleared before stop rethrows", AppWorkSnapshot(), tracker.snapshot.value)
        assertFalse(tracker.snapshot.value.hasActiveWork)
    }

    @Test
    fun stopRequestedDuringAnInFlightStartStopsOnlyAfterStartReturns() {
        val startEntered = CountDownLatch(1)
        val releaseStart = CountDownLatch(1)
        val events = Collections.synchronizedList(mutableListOf<String>())
        var starts = 0
        var stops = 0
        val tracker = ForegroundWorkTracker(
            startService = {
                starts++
                startEntered.countDown()
                if (!releaseStart.await(5, TimeUnit.SECONDS)) {
                    throw AssertionError("start callback was never released")
                }
                events += "start"
            },
            stopService = {
                stops++
                events += "stop"
            }
        )

        val beginThread = Thread { tracker.beginSync() }
        beginThread.start()
        try {
            assertTrue("start callback must be entered", startEntered.await(5, TimeUnit.SECONDS))

            // The only owner ends while startService is still in flight.
            tracker.endSync()

            assertEquals("stopService must not run while startService is in flight", 0, stops)
            assertFalse(
                "no stop event may be recorded while startService is in flight",
                events.contains("stop")
            )

            releaseStart.countDown()
            beginThread.join(5_000)
            assertFalse("beginSync must return after start completes", beginThread.isAlive)

            assertEquals(
                "the stop must follow the in-flight start once it returns",
                listOf("start", "stop"),
                events.toList()
            )
            assertEquals(1, starts)
            assertEquals(1, stops)
            assertEquals(AppWorkSnapshot(), tracker.snapshot.value)
        } finally {
            releaseStart.countDown()
            beginThread.join(5_000)
        }
    }
}
