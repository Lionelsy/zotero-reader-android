package io.github.lionelsy.zoteroreader.ui.detail

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * The plain-text fallback rebuilds the WebView at most [MAX_NOTE_WEBVIEW_RETRY_ATTEMPTS] times.
 * The decision is pure so the button's disappearance after the second failed rebuild is testable
 * on the JVM; the actual WebView rebuild and its 48dp touch target still need a device.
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
        val plan = noteWebViewRetryPlan(attemptsUsed = MAX_NOTE_WEBVIEW_RETRY_ATTEMPTS)
        assertFalse(plan.canRetry)
        assertEquals(MAX_NOTE_WEBVIEW_RETRY_ATTEMPTS, plan.attemptNumber)
    }

    @Test
    fun countsOutsideThePossibleRangeStayBounded() {
        assertEquals(noteWebViewRetryPlan(0), noteWebViewRetryPlan(-5))
        val excessive = noteWebViewRetryPlan(99)
        assertFalse(excessive.canRetry)
        assertEquals(MAX_NOTE_WEBVIEW_RETRY_ATTEMPTS, excessive.attemptNumber)
    }
}
