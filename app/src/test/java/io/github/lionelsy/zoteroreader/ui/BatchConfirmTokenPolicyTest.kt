package io.github.lionelsy.zoteroreader.ui

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Behaviour of the batch confirmation request token: each new plan advances the token, only the
 * newest non-stale request stays current, and dismissing invalidates both the pending plan and
 * the ability to confirm it.
 */
class BatchConfirmTokenPolicyTest {

    @Test
    fun beginAdvancesTheTokenAndRejectsEveryOlderRequestId() {
        val gate = BatchConfirmGate()
        val startedEpoch = 0L
        val first = gate.begin(startedEpoch = startedEpoch)
        val second = gate.begin(startedEpoch = startedEpoch)
        assertTrue("a new plan must supersede the previous token", second > first)
        assertFalse(
            "an older request id must no longer be current",
            gate.isCurrent(requestId = first, startedEpoch = startedEpoch, isStale = false)
        )
        assertTrue(
            "the newest request id must be current",
            gate.isCurrent(requestId = second, startedEpoch = startedEpoch, isStale = false)
        )
    }

    @Test
    fun staleLibraryEpochRejectsEvenTheNewestToken() {
        val gate = BatchConfirmGate()
        val startedEpoch = 0L
        gate.begin(startedEpoch = startedEpoch)
        val newest = gate.begin(startedEpoch = startedEpoch)
        assertTrue(
            gate.isCurrent(requestId = newest, startedEpoch = startedEpoch, isStale = false)
        )
        assertFalse(
            "a stale library epoch must reject the newest token",
            gate.isCurrent(requestId = newest, startedEpoch = startedEpoch, isStale = true)
        )
    }

    @Test
    fun dismissInvalidatesPendingRequestAndConfirm() {
        val gate = BatchConfirmGate()
        val startedEpoch = 0L
        gate.begin(startedEpoch = startedEpoch)
        val pending = gate.begin(startedEpoch = startedEpoch)
        assertTrue(
            gate.isCurrent(requestId = pending, startedEpoch = startedEpoch, isStale = false)
        )
        gate.dismiss()
        assertFalse(
            "dismissing must invalidate the pending request",
            gate.isCurrent(requestId = pending, startedEpoch = startedEpoch, isStale = false)
        )
        assertFalse(
            "a dismissed request must not be confirmable",
            gate.canConfirm(requestId = pending)
        )
        val rebegun = gate.begin(startedEpoch = startedEpoch)
        assertTrue(rebegun > pending)
        assertFalse(
            "only the new request may confirm after a re-begin",
            gate.canConfirm(requestId = pending)
        )
        assertTrue("the new request must be confirmable", gate.canConfirm(requestId = rebegun))
        assertTrue(
            gate.isCurrent(requestId = rebegun, startedEpoch = startedEpoch, isStale = false)
        )
    }

    @Test
    fun updatingPolicyGetsANewTokenAndSupersedesThePreviousPlan() {
        val gate = BatchConfirmGate()
        val startedEpoch = 0L
        val initial = gate.begin(startedEpoch = startedEpoch)
        val updated = gate.begin(startedEpoch = startedEpoch)
        assertTrue("a policy update must advance the token", updated > initial)
        assertFalse(
            "the previous plan must not pass the current check",
            gate.isCurrent(requestId = initial, startedEpoch = startedEpoch, isStale = false)
        )
        assertFalse(
            "the previous plan must not be confirmable",
            gate.canConfirm(requestId = initial)
        )
        assertTrue(
            "the updated plan must pass the current check",
            gate.isCurrent(requestId = updated, startedEpoch = startedEpoch, isStale = false)
        )
        assertTrue("the updated plan must be confirmable", gate.canConfirm(requestId = updated))
    }
}
