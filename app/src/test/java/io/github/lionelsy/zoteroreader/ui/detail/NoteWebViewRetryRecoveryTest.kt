package io.github.lionelsy.zoteroreader.ui.detail

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Retry-budget transitions for the note WebView. Repeated failures before a page finishes stay
 * capped; a page that actually renders after a renderer crash or retry restores the budget.
 */
class NoteWebViewRetryRecoveryTest {

    @Test
    fun successfulRenderAfterRendererCrashRestoresTheRetryBudget() {
        var state = NoteWebViewRetryState().afterRenderProcessGone()
        assertTrue(state.plan.canRetry)
        assertEquals(1, state.plan.attemptNumber)

        state = state.afterRetryRequested()
        assertEquals(1, state.retryAttemptsUsed)

        state = state.afterPageFinished()
        assertEquals(0, state.retryAttemptsUsed)
        assertFalse(state.awaitingRenderRecovery)
        assertTrue(state.plan.canRetry)
        assertEquals(1, state.plan.attemptNumber)
    }

    @Test
    fun successfulInitRetryAlsoRestoresTheBudget() {
        var state = NoteWebViewRetryState()
        state = state.afterRetryRequested()
        assertEquals(1, state.retryAttemptsUsed)
        state = state.afterPageFinished()
        assertEquals(0, state.retryAttemptsUsed)
        assertTrue(state.plan.canRetry)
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
