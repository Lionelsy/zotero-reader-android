package io.github.lionelsy.zoteroreader.ui.settings

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineExceptionHandler
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Behaviour tests for [ConfigBackupActionRunner]: an action runs in the host-owned scope,
 * publishes busy for its whole lifetime, a second action is refused while the first runs, and
 * both the gate and busy are released however the action ends (including a failure).
 */
@OptIn(ExperimentalCoroutinesApi::class)
class ConfigBackupActionRunnerTest {

    @Test
    fun runsOneActionAtATimeAndPublishesBusyUntilItEnds() = runTest {
        val runner = ConfigBackupActionRunner(backgroundScope)
        val started = CompletableDeferred<Unit>()
        val release = CompletableDeferred<Unit>()
        var runs = 0

        runner.launch {
            runs++
            started.complete(Unit)
            release.await()
        }
        runCurrent()

        assertTrue("the running action must mark the runner busy", runner.busy.value)
        assertTrue(started.isCompleted)

        var overlappingRan = false
        runner.launch { overlappingRan = true }
        runCurrent()
        assertEquals("the second action must be refused while the first runs", 1, runs)
        assertFalse(overlappingRan)
        assertTrue("the refused action must not clear busy", runner.busy.value)

        release.complete(Unit)
        runCurrent()
        assertFalse("the runner is idle once the action ends", runner.busy.value)

        var nextRan = false
        runner.launch { nextRan = true }
        runCurrent()
        assertTrue("the gate is released for the next action", nextRan)
        assertFalse(runner.busy.value)
    }

    @Test
    fun anActionThatThrowsStillReleasesBusyAndTheGate() = runTest {
        val failures = mutableListOf<Throwable>()
        val scope = CoroutineScope(
            SupervisorJob() + StandardTestDispatcher(testScheduler) +
                CoroutineExceptionHandler { _, throwable -> failures += throwable }
        )
        val runner = ConfigBackupActionRunner(scope)
        val boom = IllegalStateException("export failed")
        try {
            runner.launch { throw boom }
            advanceUntilIdle()

            assertFalse("a failed action must still clear busy", runner.busy.value)
            assertSame(boom, failures.single())

            var afterFailure = false
            runner.launch { afterFailure = true }
            advanceUntilIdle()
            assertTrue("a failed action must still release the gate", afterFailure)
            assertFalse(runner.busy.value)
        } finally {
            scope.cancel()
        }
    }
}
