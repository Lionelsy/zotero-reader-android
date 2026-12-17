package io.github.lionelsy.zoteroreader.ui

import androidx.activity.ComponentActivity
import androidx.compose.material3.SnackbarHost
import androidx.compose.material3.SnackbarHostState
import androidx.compose.runtime.remember
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.lifecycle.Lifecycle
import androidx.test.ext.junit.runners.AndroidJUnit4
import io.github.lionelsy.zoteroreader.ui.theme.ZoteroStudyTheme
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

/**
 * How the message queue is shown on screen.
 *
 * A transient message used to time out on a screen nobody saw when the app went to the
 * background, and then left the queue without having been read. Only persistent and must-read
 * messages, which have no timeout, were safe.
 */
@RunWith(AndroidJUnit4::class)
class SnackbarQueueDisplayUiTest {

    @get:Rule
    val composeRule = createAndroidComposeRule<ComponentActivity>()

    private fun show(queue: SnackbarQueue) {
        composeRule.setContent {
            val hostState = remember { SnackbarHostState() }
            val strings = rememberAppStrings()
            ZoteroStudyTheme(darkTheme = false) {
                SnackbarQueueDisplay(queue.current, hostState, queue::onShown, strings)
                SnackbarHost(hostState)
            }
        }
    }

    @Test
    fun aTransientMessageOutlivesATripToTheBackground() {
        val queue = SnackbarQueue()
        queue.enqueue(UiSnackbar(message = "Saved"))
        show(queue)
        composeRule.onNodeWithText("Saved").assertIsDisplayed()

        // The app goes to the background for longer than the message's time on screen. Time in a
        // composition runs on the test clock, which only moves when it is told to: sleeping here
        // would leave the snackbar's timeout untouched and prove nothing.
        composeRule.activityRule.scenario.moveToState(Lifecycle.State.CREATED)
        composeRule.waitForIdle()
        composeRule.onNodeWithText("Saved").assertDoesNotExist()
        composeRule.mainClock.autoAdvance = false
        composeRule.mainClock.advanceTimeBy(60_000)
        composeRule.mainClock.autoAdvance = true
        composeRule.waitForIdle()
        assertEquals(
            "nothing was shown to its end, so the message is still first in the queue",
            1,
            queue.entries.value.size
        )

        composeRule.activityRule.scenario.moveToState(Lifecycle.State.RESUMED)
        composeRule.onNodeWithText("Saved").assertIsDisplayed()
        composeRule.waitUntil(15_000) { queue.entries.value.isEmpty() }
    }

    @Test
    fun anActionRunsAfterItsMessageHasLeftTheQueue() {
        val queue = SnackbarQueue()
        val seen = mutableListOf<Boolean>()
        queue.enqueue(
            UiSnackbar(
                message = "Not synced",
                actionLabel = "Retry",
                action = { seen += queue.entries.value.isEmpty() }
            )
        )
        show(queue)

        composeRule.onNodeWithText("Retry").performClick()

        composeRule.waitUntil(5_000) { seen.isNotEmpty() }
        assertEquals(listOf(true), seen)
        assertTrue(queue.entries.value.isEmpty())
    }

    @Test
    fun theNextMessageIsShownWhenTheOneOnScreenIsDone() {
        val queue = SnackbarQueue()
        queue.enqueue(UiSnackbar(message = "First", actionLabel = "Dismiss", action = {}))
        queue.enqueue(UiSnackbar(message = "Second"))
        show(queue)
        composeRule.onNodeWithText("First").assertIsDisplayed()
        composeRule.onNodeWithText("Second").assertDoesNotExist()

        composeRule.onNodeWithText("Dismiss").performClick()

        composeRule.waitUntil(5_000) {
            composeRule.onAllNodesWithText("Second").fetchSemanticsNodes().isNotEmpty()
        }
        composeRule.onNodeWithText("Second").assertIsDisplayed()
    }

    @Test
    fun aMustReadReportTakesTheScreenFromAPersistentMessage() {
        val queue = SnackbarQueue()
        queue.enqueue(UiSnackbar(message = "Sign-in required", persistent = true))
        show(queue)
        composeRule.onNodeWithText("Sign-in required").assertIsDisplayed()

        composeRule.runOnIdle {
            queue.enqueue(UiSnackbar(message = "Sync failed", persistent = true, mustRead = true))
        }
        composeRule.waitForIdle()

        composeRule.onNodeWithText("Sync failed").assertIsDisplayed()
        composeRule.waitUntil(5_000) {
            composeRule.onAllNodesWithText("Sign-in required").fetchSemanticsNodes().isEmpty()
        }
        composeRule.onNodeWithText("Sign-in required").assertDoesNotExist()
    }

    @Test
    fun aWithdrawnTopicLeavesTheScreenAtOnce() {
        val queue = SnackbarQueue()
        queue.enqueue(
            UiSnackbar(message = "Finishing OneDrive sign-in", persistent = true, topic = "oauth")
        )
        show(queue)
        composeRule.onNodeWithText("Finishing OneDrive sign-in").assertIsDisplayed()

        composeRule.runOnIdle { queue.removeTopic("oauth") }
        composeRule.waitUntil(5_000) {
            composeRule.onAllNodesWithText("Finishing OneDrive sign-in").fetchSemanticsNodes().isEmpty()
        }
        composeRule.onNodeWithText("Finishing OneDrive sign-in").assertDoesNotExist()
        assertTrue(queue.entries.value.isEmpty())
    }
}
