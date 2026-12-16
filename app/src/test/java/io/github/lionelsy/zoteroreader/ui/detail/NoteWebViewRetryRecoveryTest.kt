package io.github.lionelsy.zoteroreader.ui.detail

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Retry-budget transitions for the note WebView. Every retry spends the capped budget; a page
 * that finishes after a renderer crash or init retry only clears the recovery marker, so a
 * renderer that finishes and then crashes on every rebuild still stops at the cap.
 */
class NoteWebViewRetryRecoveryTest {

    @Test
    fun finishedPageAfterRendererCrashDoesNotRestoreTheRetryBudget() {
        var state = NoteWebViewRetryState().afterRenderProcessGone()
        assertTrue(state.plan.canRetry)
        assertEquals(1, state.plan.attemptNumber)

        state = state.afterRetryRequested()
        assertEquals(1, state.retryAttemptsUsed)

        state = state.afterPageFinished()
        assertEquals(1, state.retryAttemptsUsed)
        assertFalse(state.awaitingRenderRecovery)
        assertTrue(state.plan.canRetry)
        assertEquals(2, state.plan.attemptNumber)

        // Finishing a page and crashing again must keep spending the same capped budget.
        state = state.afterRenderProcessGone()
        assertEquals(1, state.retryAttemptsUsed)
        assertTrue(state.plan.canRetry)
        assertEquals(2, state.plan.attemptNumber)

        state = state.afterRetryRequested()
        state = state.afterPageFinished()
        assertEquals(2, state.retryAttemptsUsed)
        assertFalse(state.awaitingRenderRecovery)
        state = state.afterRenderProcessGone()
        assertFalse(state.plan.canRetry)
        assertEquals(2, state.plan.attemptNumber)
    }

    @Test
    fun successfulInitRetryKeepsItsSpentAttempt() {
        var state = NoteWebViewRetryState()
        state = state.afterRetryRequested()
        assertEquals(1, state.retryAttemptsUsed)
        state = state.afterPageFinished()
        assertEquals(1, state.retryAttemptsUsed)
        assertFalse(state.awaitingRenderRecovery)
        assertTrue(state.plan.canRetry)
        assertEquals(2, state.plan.attemptNumber)
    }

    @Test
    fun failedRetriesBeforeAnyFinishedPageRemainCapped() {
        var state = NoteWebViewRetryState()
        state = state.afterRenderProcessGone()
        state = state.afterRetryRequested()
        state = state.afterRenderProcessGone()
        assertTrue(state.plan.canRetry)
        assertEquals(2, state.plan.attemptNumber)

        state = state.afterRetryRequested()
        state = state.afterRenderProcessGone()
        assertFalse(state.plan.canRetry)
        assertEquals(2, state.plan.attemptNumber)

        // Even an accidental extra click cannot make the plan offer another attempt.
        state = state.afterRetryRequested()
        assertFalse(state.plan.canRetry)
    }
}
