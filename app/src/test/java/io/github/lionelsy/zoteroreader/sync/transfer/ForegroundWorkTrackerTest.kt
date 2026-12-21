package io.github.lionelsy.zoteroreader.sync.transfer

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class ForegroundWorkTrackerTest {

    @Test
    fun serviceStartsOnFirstLeaseAndStopsOnlyWhenTheLastLeaseEnds() {
        var starts = 0
        var stops = 0
        val tracker = ForegroundWorkTracker({ starts++ }, { stops++ })

        tracker.beginSync()
        assertEquals(1, starts)
        assertEquals(0, stops)
        assertEquals(AppWorkSnapshot(syncActive = true), tracker.snapshot.value)

        tracker.beginTransfers()
        assertEquals("a second lease must not start a second service", 1, starts)
        assertEquals(AppWorkSnapshot(syncActive = true, transferActive = true), tracker.snapshot.value)

        tracker.endSync()
        assertEquals("sync ending must not stop PDF work's service", 0, stops)
        assertEquals(AppWorkSnapshot(transferActive = true), tracker.snapshot.value)

        tracker.endTransfers()
        assertEquals(1, starts)
        assertEquals(1, stops)
        assertEquals(AppWorkSnapshot(), tracker.snapshot.value)
    }

    @Test
    fun leaseTransitionsAreIdempotentPerOwner() {
        var starts = 0
        var stops = 0
        val tracker = ForegroundWorkTracker({ starts++ }, { stops++ })

        tracker.beginTransfers()
        tracker.beginTransfers()
        tracker.endTransfers()
        tracker.endTransfers()

        assertEquals(1, starts)
        assertEquals(1, stops)
        assertEquals(AppWorkSnapshot(), tracker.snapshot.value)
    }

    @Test
    fun systemTimeoutEndsBothLeasesAndMarksTheStopReasonUntilNewWorkStarts() {
        var starts = 0
        var stops = 0
        val tracker = ForegroundWorkTracker({ starts++ }, { stops++ })
        tracker.beginSync()
        tracker.beginTransfers()

        tracker.onSystemTimeout()
        assertEquals(1, stops)
        val timedOut = tracker.snapshot.value
        assertFalse(timedOut.hasActiveWork)
        assertTrue(timedOut.systemTimeout)
        assertEquals(AppWorkSnapshot(systemTimeout = true), timedOut)

        tracker.onSystemTimeout()
        assertEquals("repeated timeout must not stop twice", 1, stops)

        tracker.beginTransfers()
        assertEquals(2, starts)
        assertFalse("new work clears the old timeout marker", tracker.snapshot.value.systemTimeout)
        assertTrue(tracker.snapshot.value.transferActive)
    }

    @Test
    fun timeoutWithoutActiveWorkRecordsTheReasonWithoutStoppingTheService() {
        var stops = 0
        val tracker = ForegroundWorkTracker(stopService = { stops++ })
        tracker.onSystemTimeout()
        assertEquals(0, stops)
        assertTrue(tracker.snapshot.value.systemTimeout)
        tracker.clearSystemTimeout()
        assertFalse(tracker.snapshot.value.systemTimeout)
    }

    @Test
    fun startCallbackCanReenterToReadThePublishedSnapshot() {
        lateinit var tracker: ForegroundWorkTracker
        var observed: AppWorkSnapshot? = null
        tracker = ForegroundWorkTracker(startService = { observed = tracker.snapshot.value })
        tracker.beginSync()
        assertEquals(AppWorkSnapshot(syncActive = true), observed)
    }
}
