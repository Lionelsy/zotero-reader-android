package io.github.lionelsy.zoteroreader.ui.detail

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * The plain-text fallback rebuilds the WebView at most two times. The limit is written out rather
 * than read from the production constant, so raising the constant fails this test instead of
 * silently moving the boundary. The decision is pure, which makes the button's disappearance after
 * the second failed rebuild testable on the JVM; the actual WebView rebuild and its 48dp touch
 * target still need a device.
 */
class NotePlainTextFallbackRetryTest {

    @Test
    fun theFirstFailureOffersTheFirstRetry() {
        val plan = noteWebViewRetryPlan(attemptsUsed = 0)
        assertTrue(plan.canRetry)
        assertEquals(1, plan.attemptNumber)
    }

    @Test
    fun theSecondFailureOffersTheLastRetry() {
        val plan = noteWebViewRetryPlan(attemptsUsed = 1)
        assertTrue(plan.canRetry)
        assertEquals(2, plan.attemptNumber)
    }

    @Test
    fun exhaustedRetriesHideTheButton() {
        val plan = noteWebViewRetryPlan(attemptsUsed = 2)
        assertFalse(plan.canRetry)
        assertEquals(2, plan.attemptNumber)
    }

    @Test
    fun countsOutsideThePossibleRangeStayBounded() {
        assertEquals(noteWebViewRetryPlan(0), noteWebViewRetryPlan(-5))
        val excessive = noteWebViewRetryPlan(99)
        assertFalse(excessive.canRetry)
        assertEquals(2, excessive.attemptNumber)
    }
}
