package io.github.lionelsy.zoteroreader.sync

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Baseline (red-existing) behaviour tests for the note that says a "clear all data" wipe is owed
 * (H2-04): a marker whose removal throws must still be retried, must not lose the wipe outcome,
 * and a throwing failure-diagnostic hook must not swallow the outcome or leave the note behind.
 *
 * Uses only symbols present at baseline `3ec0541` (`ClearAllDataController` with its baseline
 * constructor parameters, `ClearAllWipeOutcome`, `CLEAR_ALL_NOTE_CLEAR_ATTEMPTS`). Self-contained:
 * private `FakeMarker` and controller helper; it does not touch the shared fixture of
 * `ClearAllDataControllerTest`.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class ClearAllDataControllerNoteBaselineTest {

    /** The note as a process finds it; `clearThrows` models a marker store that throws on removal. */
    private class FakeMarker : ClearAllPendingMarker {
        var flag = false
        var writable = true

        /** How many removals the disk refuses before it accepts one. */
        var clearRefusals = 0

        /** How many removals throw before they answer again. */
        var clearThrows = 0

        /** True when reading the note throws, as a corrupt preference file would. */
        var isSetThrows = false

        /** Every write, in order: proves the note is marked and how often removal was tried. */
        val writes = mutableListOf<String>()

        override val isSet: Boolean
            get() {
                if (isSetThrows) throw IllegalStateException("marker store unreadable")
                return flag
            }

        override fun mark(): Boolean {
            writes += "mark"
            if (!writable) return false
            flag = true
            return true
        }

        override fun clear(): Boolean {
            writes += "clear"
            if (clearThrows > 0) {
                clearThrows--
                throw IllegalStateException("marker store failed")
            }
            if (!writable) return false
            // As with the real store, a refused write leaves the note as it was on disk.
            if (clearRefusals > 0) {
                clearRefusals--
                return false
            }
            flag = false
            return true
        }
    }

    private fun newController(
        scope: CoroutineScope,
        pending: ClearAllPendingMarker,
        wipe: suspend (suspend () -> Unit) -> ClearAllWipeOutcome,
        onUnexpectedFailure: (Throwable) -> Unit = {}
    ): ClearAllDataController = ClearAllDataController(
        scope = scope,
        pending = pending,
        wipe = wipe,
        onUnexpectedFailure = onUnexpectedFailure
    )

    @Test
    fun markerClearThrowingOnEveryAttempt_keepsOutcomeWithNoteRemains() = runTest {
        val marker = FakeMarker().apply { clearThrows = CLEAR_ALL_NOTE_CLEAR_ATTEMPTS }
        val controller = newController(
            scope = this,
            pending = marker,
            wipe = { ClearAllWipeOutcome(clearedFiles = 1) }
        )

        controller.start()
        runCurrent()

        assertEquals(
            "every removal attempt must be made even when the marker store throws",
            CLEAR_ALL_NOTE_CLEAR_ATTEMPTS,
            marker.writes.count { it == "clear" }
        )
        assertFalse(controller.isRunning.value)
        assertTrue("the note is still what the next launch will read", marker.flag)
        val outcome = controller.takeUnreportedOutcome()
        assertNotNull("a throwing marker clear must not lose the outcome", outcome)
        assertTrue("clearedFiles must stay 1; outcome=$outcome", outcome?.clearedFiles == 1)
        assertTrue("noteRemains must be true; outcome=$outcome", outcome?.noteRemains == true)
        assertTrue("the data itself was wiped; outcome=$outcome", outcome?.isComplete == true)
    }

    @Test
    fun markerClearThrowingOnce_isRetriedAndOutcomeDeliveredWithoutNote() = runTest {
        val marker = FakeMarker().apply { clearThrows = 1 }
        val controller = newController(
            scope = this,
            pending = marker,
            wipe = { ClearAllWipeOutcome(clearedFiles = 2) }
        )

        controller.start()
        runCurrent()

        assertFalse("the second attempt removed the note", marker.flag)
        assertEquals(listOf("mark", "clear", "clear"), marker.writes)
        assertEquals(
            "a note that is gone is not worth a word to the user",
            ClearAllWipeOutcome(clearedFiles = 2),
            controller.takeUnreportedOutcome()
        )
    }

    @Test
    fun throwingUnexpectedFailureHook_doesNotLoseTheOutcomeOrLeaveTheNote() = runTest {
        val marker = FakeMarker()
        val fault = IllegalStateException("a bug in the wipe")
        val failures = mutableListOf<Throwable>()
        var throwOnce = true
        val controller = newController(
            scope = this,
            pending = marker,
            wipe = { throw fault },
            onUnexpectedFailure = { t ->
                failures += t
                if (throwOnce) {
                    throwOnce = false
                    throw IllegalStateException("reporter failed")
                }
            }
        )

        controller.start()
        runCurrent()

        assertEquals(listOf(fault), failures)
        assertFalse("the wipe reported, so it is not owed any more", marker.flag)
        val outcome = controller.takeUnreportedOutcome()
        assertNotNull("a throwing failure hook must not lose the outcome", outcome)
        assertTrue("unexpectedFailure must be true; outcome=$outcome", outcome?.unexpectedFailure == true)
        assertTrue("noteRemains must be false; outcome=$outcome", outcome?.noteRemains == false)
    }
}
