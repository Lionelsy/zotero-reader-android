package io.github.lionelsy.zoteroreader.ui

import io.github.lionelsy.zoteroreader.ui.ReaderRequestCoordinator.Kind
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * JVM tests for the single-owner open/switch policy used by [MainViewModel].
 *
 * `MainViewModel` itself needs a real Application/Room (see `SyncRetryFlowTest`), so the ordering
 * guarantees live in [ReaderRequestCoordinator] instead:
 *
 * - A→B→C: only the last request may commit a session or own the download overlay.
 * - A superseded request cannot clear the newer attempt's progress or finish it.
 * - Cancelling/closing invalidates the attempt immediately, so a late blocking download return is
 *   discarded instead of resurrecting an old session.
 */
class ReaderRequestCoordinatorTest {

    @Test
    fun aToBToC_onlyCIsCurrent_andOnlyCCanPublishProgress() {
        val coordinator = ReaderRequestCoordinator()
        val a = coordinator.begin(Kind.OPEN, "A")
        val b = coordinator.begin(Kind.SWITCH, "B")
        val c = coordinator.begin(Kind.SWITCH, "C")

        assertFalse("A must be superseded by B/C", coordinator.isCurrent(a))
        assertFalse("B must be superseded by C", coordinator.isCurrent(b))
        assertTrue(coordinator.isCurrent(c))

        assertFalse("B may not publish progress after C began", coordinator.publishProgress(b, "B"))
        assertFalse("A may not publish progress", coordinator.publishProgress(a, "A"))
        assertTrue(coordinator.publishProgress(c, "C"))
        assertEquals("C", coordinator.snapshot().progressTargetKey)
    }

    @Test
    fun supersededSwitchCannotClearNewProgressOrFinishTheNewAttempt() {
        val coordinator = ReaderRequestCoordinator()
        val b = coordinator.begin(Kind.SWITCH, "B")
        coordinator.publishProgress(b, "B")

        val c = coordinator.begin(Kind.SWITCH, "C")
        assertTrue(coordinator.publishProgress(c, "C"))

        // B's late failure/cancel path calls clearProgress/finish; both must be rejected.
        assertFalse(coordinator.clearProgress(b))
        assertFalse(coordinator.finish(b))
        assertEquals("C", coordinator.snapshot().progressTargetKey)
        assertTrue(coordinator.isCurrent(c))
    }

    @Test
    fun progressTargetIsUniqueAndClearedByOwnerFinish() {
        val coordinator = ReaderRequestCoordinator()
        val request = coordinator.begin(Kind.SWITCH, "B")
        assertNull(coordinator.snapshot().progressTargetKey)
        coordinator.publishProgress(request, "B")
        assertEquals("B", coordinator.snapshot().progressTargetKey)

        assertTrue(coordinator.clearProgress(request))
        assertNull(coordinator.snapshot().progressTargetKey)
        // Clearing twice is a no-op, not an error.
        assertFalse(coordinator.clearProgress(request))
        assertTrue(coordinator.finish(request))
        assertNull(coordinator.snapshot().current)
    }

    @Test
    fun openRequestsNeverOwnSwitchProgress_butSupersedeSwitches() {
        val coordinator = ReaderRequestCoordinator()
        val switchRequest = coordinator.begin(Kind.SWITCH, "B")
        assertTrue(coordinator.publishProgress(switchRequest, "B"))

        val open = coordinator.begin(Kind.OPEN, "D")
        assertFalse(coordinator.isCurrent(switchRequest))
        assertNull("begin(open) clears the old switch target", coordinator.snapshot().progressTargetKey)
        assertFalse("an OPEN request must not publish switch progress",
            coordinator.publishProgress(open, "D"))
        assertTrue(coordinator.isCurrent(open))
    }

    @Test
    fun resetIsTerminal_soLateBlockingReturnCannotCommit() {
        val coordinator = ReaderRequestCoordinator()
        val request = coordinator.begin(Kind.SWITCH, "B")
        coordinator.publishProgress(request, "B")

        val cancelled = coordinator.reset()
        assertEquals("B", cancelled?.attachmentKey)
        assertNull(coordinator.snapshot().current)
        assertNull(coordinator.snapshot().progressTargetKey)
        assertFalse("a late return from the cancelled switch must be discarded",
            coordinator.isCurrent(request))
        assertFalse(coordinator.publishProgress(request, "B"))
        assertFalse(coordinator.clearProgress(request))
    }

    @Test
    fun retryOfSameTargetGetsANewToken() {
        val coordinator = ReaderRequestCoordinator()
        val first = coordinator.begin(Kind.SWITCH, "B")
        val retry = coordinator.begin(Kind.SWITCH, "B")
        assertFalse(coordinator.isCurrent(first))
        assertTrue(coordinator.isCurrent(retry))
        assertTrue(retry.id > first.id)
    }
}
