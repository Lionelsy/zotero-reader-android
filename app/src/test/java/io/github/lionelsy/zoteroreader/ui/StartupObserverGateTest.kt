package io.github.lionelsy.zoteroreader.ui

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger

/**
 * Behaviour tests for the resumable idempotent observer step gate [StartupObserverGate];
 * red-newapi against baseline `3ec0541`.
 */
class StartupObserverGateTest {

    @Test
    fun runStepsRunsEachStepInOrderOnceAndReportsComplete() {
        val gate = StartupObserverGate()
        val order = mutableListOf<String>()
        val steps: List<Pair<String, () -> Unit>> = listOf(
            "a" to { order += "a" },
            "b" to { order += "b" },
            "c" to { order += "c" }
        )
        assertFalse(gate.isComplete)
        assertFalse(gate.isStepComplete("a"))
        assertTrue(gate.runSteps(steps))
        assertTrue(gate.isComplete)
        assertEquals(listOf("a", "b", "c"), order)
        assertTrue(gate.isStepComplete("b"))
        assertFalse(gate.isStepComplete("missing"))
    }

    @Test
    fun halfFailureThenRetryCompletesRegistrationWithoutRepeatingStartedSteps() {
        val gate = StartupObserverGate()
        val ids = listOf(
            "bind-owner",
            "continue-reading-validity",
            "collect-settings",
            "auto-sync-arm",
            "cache-notices",
            "clear-all-wipe",
            "oauth-callback-results",
            "mirror-path-changes"
        )
        val calls = ids.associateWith { 0 }.toMutableMap()
        fun steps(): List<Pair<String, () -> Unit>> = ids.map { id ->
            val action: () -> Unit = {
                calls[id] = calls.getValue(id) + 1
                if (id == "clear-all-wipe" && calls.getValue(id) == 1) {
                    throw IllegalStateException("register clear-all-wipe")
                }
            }
            id to action
        }

        val firstFailure = runCatching { gate.runSteps(steps()) }.exceptionOrNull()
        assertEquals("register clear-all-wipe", firstFailure?.message)
        assertFalse(gate.isComplete)
        assertTrue(gate.isStepComplete("auto-sync-arm"))
        assertFalse(gate.isStepComplete("clear-all-wipe"))
        assertEquals(
            mapOf(
                "bind-owner" to 1,
                "continue-reading-validity" to 1,
                "collect-settings" to 1,
                "auto-sync-arm" to 1,
                "cache-notices" to 1,
                "clear-all-wipe" to 1,
                "oauth-callback-results" to 0,
                "mirror-path-changes" to 0
            ),
            calls
        )

        assertTrue(gate.runSteps(steps()))
        assertTrue(gate.isComplete)
        assertEquals(
            mapOf(
                "bind-owner" to 1,
                "continue-reading-validity" to 1,
                "collect-settings" to 1,
                "auto-sync-arm" to 1,
                "cache-notices" to 1,
                "clear-all-wipe" to 2,
                "oauth-callback-results" to 1,
                "mirror-path-changes" to 1
            ),
            calls
        )
    }

    @Test
    fun successfulRetryDoesNotRegisterAgain() {
        val gate = StartupObserverGate()
        var aCalls = 0
        var bCalls = 0
        val steps: List<Pair<String, () -> Unit>> = listOf(
            "a" to { aCalls += 1 },
            "b" to { bCalls += 1 }
        )
        assertTrue(gate.runSteps(steps))
        assertTrue(gate.runSteps(steps))
        assertTrue(gate.runSteps(steps))
        assertTrue(gate.isComplete)
        assertEquals(1, aCalls)
        assertEquals(1, bCalls)
    }

    @Test
    fun throwingStepIsNotRecordedAndKeepsGateIncompleteUntilItSucceeds() {
        val gate = StartupObserverGate()
        var aCalls = 0
        var bCalls = 0
        var cCalls = 0
        val steps: List<Pair<String, () -> Unit>> = listOf(
            "a" to { aCalls += 1 },
            "b" to {
                bCalls += 1
                if (bCalls <= 2) throw IllegalStateException("b fail")
            },
            "c" to { cCalls += 1 }
        )

        val firstFailure = runCatching { gate.runSteps(steps) }.exceptionOrNull()
        assertEquals("b fail", firstFailure?.message)
        assertFalse(gate.isComplete)
        assertEquals(1, aCalls)
        assertEquals(1, bCalls)
        assertEquals(0, cCalls)
        assertTrue(gate.isStepComplete("a"))
        assertFalse(gate.isStepComplete("b"))

        val secondFailure = runCatching { gate.runSteps(steps) }.exceptionOrNull()
        assertEquals("b fail", secondFailure?.message)
        assertEquals(1, aCalls)
        assertEquals(2, bCalls)
        assertEquals(0, cCalls)
        assertFalse(gate.isComplete)

        assertTrue(gate.runSteps(steps))
        assertTrue(gate.isComplete)
        assertEquals(1, aCalls)
        assertEquals(3, bCalls)
        assertEquals(1, cCalls)
    }

    @Test
    fun concurrentRunStepsNeverExecutesAStepTwice() {
        val gate = StartupObserverGate()
        val entered = CountDownLatch(1)
        val release = CountDownLatch(1)
        val aCalls = AtomicInteger(0)
        val bCalls = AtomicInteger(0)
        val result1 = AtomicBoolean(false)
        val steps: List<Pair<String, () -> Unit>> = listOf(
            "a" to {
                aCalls.incrementAndGet()
                entered.countDown()
                assertTrue(release.await(5, TimeUnit.SECONDS))
            },
            "b" to { bCalls.incrementAndGet() }
        )
        try {
            val thread = Thread { result1.set(gate.runSteps(steps)) }
            thread.start()
            assertTrue(entered.await(5, TimeUnit.SECONDS))
            assertFalse(gate.runSteps(steps))
            release.countDown()
            thread.join(5_000)
            assertFalse(thread.isAlive)
        } finally {
            release.countDown()
        }
        assertEquals(1, aCalls.get())
        assertEquals(1, bCalls.get())
        assertTrue(result1.get())
        assertTrue(gate.isComplete)
    }
}
