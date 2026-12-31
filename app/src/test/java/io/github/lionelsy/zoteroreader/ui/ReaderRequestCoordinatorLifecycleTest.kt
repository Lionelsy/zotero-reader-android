package io.github.lionelsy.zoteroreader.ui

import io.github.lionelsy.zoteroreader.ui.ReaderRequestCoordinator.Kind
import io.github.lionelsy.zoteroreader.ui.ReaderRequestCoordinator.Snapshot
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Lifecycle edges of [ReaderRequestCoordinator] that the existing ordering tests do not pin:
 * starting a request clears the previous switch progress target, `inFlightFor` answers only for
 * the current request's attachment key, progress is published only by the owning switch request,
 * and a reset returns the previous request while later requests keep getting fresh ids.
 */
class ReaderRequestCoordinatorLifecycleTest {

    @Test
    fun beginClearsThePreviousSwitchProgressTarget() {
        val coordinator = ReaderRequestCoordinator()
        val firstSwitch = coordinator.begin(Kind.SWITCH, "A")
        assertTrue(coordinator.publishProgress(firstSwitch, "progress-a"))
        assertEquals("progress-a", coordinator.snapshot().progressTargetKey)

        val open = coordinator.begin(Kind.OPEN, "B")
        assertEquals(Snapshot(open, null), coordinator.snapshot())
        assertNull("begin(open) must clear the previous switch target", coordinator.snapshot().progressTargetKey)
        assertFalse(coordinator.isCurrent(firstSwitch))

        val secondSwitch = coordinator.begin(Kind.SWITCH, "C")
        assertTrue(coordinator.publishProgress(secondSwitch, "progress-c"))
        assertEquals("progress-c", coordinator.snapshot().progressTargetKey)

        val thirdSwitch = coordinator.begin(Kind.SWITCH, "D")
        assertNull("begin(switch) must clear the previous switch target", coordinator.snapshot().progressTargetKey)
        assertEquals(Snapshot(thirdSwitch, null), coordinator.snapshot())
        assertTrue(coordinator.isCurrent(thirdSwitch))
        assertFalse(coordinator.isCurrent(secondSwitch))
    }

    @Test
    fun inFlightForMatchesOnlyTheCurrentAttachmentKey() {
        val coordinator = ReaderRequestCoordinator()
        val a = coordinator.begin(Kind.OPEN, "A")
        assertSame("the only request in flight is the current one", a, coordinator.inFlightFor("A"))
        assertNull(coordinator.inFlightFor("B"))

        val b = coordinator.begin(Kind.SWITCH, "B")
        assertNull("a superseded request is no longer in flight", coordinator.inFlightFor("A"))
        assertSame(b, coordinator.inFlightFor("B"))
        assertNull("the attachment key match is exact", coordinator.inFlightFor("b"))
        assertFalse(coordinator.isCurrent(a))
        assertTrue(coordinator.isCurrent(b))

        // A second tap on the same attachment keeps the current request.
        assertSame(b, coordinator.inFlightFor("B"))

        // A newer request for the same attachment replaces the one in flight.
        val second = coordinator.begin(Kind.OPEN, "B")
        assertSame(second, coordinator.inFlightFor("B"))
        assertNull(coordinator.inFlightFor("A"))

        assertTrue(coordinator.finish(second))
        assertNull("a finished request is not in flight", coordinator.inFlightFor("B"))
        assertNull(coordinator.currentRequest())
    }

    @Test
    fun publishProgressIsSwitchOnlyAndRecordsTheTarget() {
        val coordinator = ReaderRequestCoordinator()
        val open = coordinator.begin(Kind.OPEN, "A")
        assertFalse("an open request never owns switch progress", coordinator.publishProgress(open, "progress-open"))
        assertEquals(Snapshot(open, null), coordinator.snapshot())

        val switch = coordinator.begin(Kind.SWITCH, "B")
        assertTrue(coordinator.publishProgress(switch, "progress-b"))
        assertEquals("progress-b", coordinator.snapshot().progressTargetKey)
        assertEquals(Snapshot(switch, "progress-b"), coordinator.snapshot())

        // A newer switch supersedes the old one: only the new request records its own target.
        val newer = coordinator.begin(Kind.SWITCH, "C")
        assertFalse("a superseded switch may not publish progress", coordinator.publishProgress(switch, "progress-old"))
        assertEquals(Snapshot(newer, null), coordinator.snapshot())
        assertTrue(coordinator.publishProgress(newer, "progress-c"))
        assertEquals("progress-c", coordinator.snapshot().progressTargetKey)
        assertFalse("a superseded switch may not clear the new target", coordinator.clearProgress(switch))
        assertEquals("progress-c", coordinator.snapshot().progressTargetKey)
        assertTrue(coordinator.clearProgress(newer))
        assertNull(coordinator.snapshot().progressTargetKey)
    }

    @Test
    fun resetReturnsThePreviousRequestAndNeverReusesIds() {
        val coordinator = ReaderRequestCoordinator()
        assertNull("nothing to reset before any request", coordinator.reset())

        val first = coordinator.begin(Kind.SWITCH, "A")
        assertTrue(coordinator.publishProgress(first, "progress-a"))
        val previous = coordinator.reset()
        assertSame("reset returns the request that was in flight", first, previous)
        assertEquals(Snapshot(null, null), coordinator.snapshot())
        assertNull(coordinator.currentRequest())
        assertNull(coordinator.inFlightFor("A"))
        assertFalse(coordinator.isCurrent(first))
        assertNull("a second reset has nothing to return", coordinator.reset())

        val afterReset = coordinator.begin(Kind.OPEN, "B")
        assertTrue("ids keep increasing across reset", afterReset.id > first.id)
        val next = coordinator.begin(Kind.SWITCH, "C")
        assertTrue("ids keep increasing across requests", next.id > afterReset.id)
        assertEquals("ids are never reused", 3, setOf(first.id, afterReset.id, next.id).size)
    }
}
