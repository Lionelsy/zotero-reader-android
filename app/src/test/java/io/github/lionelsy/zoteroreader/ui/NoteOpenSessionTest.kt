package io.github.lionelsy.zoteroreader.ui

import io.github.lionelsy.zoteroreader.data.db.NoteEntity
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withContext
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * JVM behavior tests for the full-screen note open coordinator.
 *
 * A controllable launcher exposes the real jobs handed to [NoteOpenSession], and a gated loader
 * suspends inside [NonCancellable] to mimic a chunked SQLite read that keeps running and returns
 * after its job was cancelled. Each test asserts on published loading/target/unavailable state.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class NoteOpenSessionTest {

    private class GatedLoader {
        private val gates = mutableMapOf<String, CompletableDeferred<NoteEntity?>>()
        val calls = mutableListOf<String>()

        fun gate(key: String): CompletableDeferred<NoteEntity?> =
            gates.getOrPut(key) { CompletableDeferred<NoteEntity?>() }

        suspend fun load(key: String): NoteEntity? {
            calls += key
            val gate = gate(key)
            return withContext(NonCancellable) { gate.await() }
        }

        fun completeAll() {
            gates.values.forEach { gate ->
                if (!gate.isCompleted) gate.complete(NoteEntity(key = "CLEANUP"))
            }
        }
    }

    private class Harness(
        scope: CoroutineScope,
        loader: suspend (String) -> NoteEntity?,
        epoch: () -> Long = { 0L },
        staleEpoch: (Long) -> Boolean = { false },
        blocked: () -> Boolean = { false }
    ) {
        val loadingEvents = mutableListOf<NoteLoadingTarget?>()
        val targetEvents = mutableListOf<NoteViewerTarget?>()
        val jobs = mutableListOf<Job>()
        val loadCalls = mutableListOf<String>()

        var loading: NoteLoadingTarget? = null
            private set
        var target: NoteViewerTarget? = null
            private set
        var unavailableCount = 0
            private set

        val session = NoteOpenSession(
            launch = { block ->
                scope.launch { block() }.also { jobs += it }
            },
            loadNote = { key ->
                loadCalls += key
                loader(key)
            },
            currentEpoch = epoch,
            isStaleEpoch = staleEpoch,
            isBlocked = blocked,
            publishLoading = { next ->
                loading = next
                loadingEvents += next
            },
            publishTarget = { next ->
                target = next
                targetEvents += next
            },
            publishUnavailable = { unavailableCount++ }
        )
    }

    private suspend fun TestScope.gatedTest(
        epoch: () -> Long = { 0L },
        staleEpoch: (Long) -> Boolean = { false },
        blocked: () -> Boolean = { false },
        block: suspend TestScope.(Harness, GatedLoader) -> Unit
    ) {
        val loader = GatedLoader()
        val harness = Harness(
            scope = backgroundScope,
            loader = loader::load,
            epoch = epoch,
            staleEpoch = staleEpoch,
            blocked = blocked
        )
        try {
            this.block(harness, loader)
        } finally {
            loader.completeAll()
            this.advanceUntilIdle()
            loader.completeAll()
            this.advanceUntilIdle()
        }
    }

    private fun assertLoading(harness: Harness, key: String, parentTitle: String?) {
        assertNotNull("a loading placeholder must be published for $key", harness.loading)
        assertEquals(key, harness.loading?.noteKey)
        assertEquals(parentTitle, harness.loading?.parentItemTitle)
    }

    private fun assertTarget(harness: Harness, key: String, parentTitle: String?) {
        assertNotNull("a note target must be published for $key", harness.target)
        assertEquals(key, harness.target?.note?.key)
        assertEquals(parentTitle, harness.target?.parentItemTitle)
    }

    @Test
    fun openingBImmediatelyCancelsAAndOnlyBPublishes() = runTest {
        gatedTest { harness, loader ->
            loader.gate("A")
            val gateB = loader.gate("B")
            val previous = NoteEntity(key = "OLD", title = "Previous")
            harness.session.showDirect(previous, "Previous Parent")
            assertTarget(harness, "OLD", "Previous Parent")

            harness.session.open("A", "Parent A")

            assertLoading(harness, "A", "Parent A")
            assertNull("opening a note clears any previous target immediately", harness.target)
            assertEquals("one load job was launched for A", 1, harness.jobs.size)

            harness.session.open("B", "Parent B")

            assertTrue(
                "opening B cancels the unfinished job for A",
                harness.jobs[0].isCancelled
            )
            assertLoading(harness, "B", "Parent B")
            assertNull("B is still loading, so no target is open", harness.target)

            runCurrent()
            assertEquals("A must not start loading after it was superseded", listOf("B"), loader.calls)
            // A's job was cancelled before it started, so its load wrapper never ran either.
            assertEquals(listOf("B"), harness.loadCalls)

            gateB.complete(NoteEntity(key = "B", title = "Note B"))
            runCurrent()

            assertTarget(harness, "B", "Parent B")
            assertNull("loading clears once B opens", harness.loading)
            assertEquals("no unavailable snackbar was requested", 0, harness.unavailableCount)
        }
    }

    @Test
    fun lateBlockingSuccessFromSupersededNoteDoesNotOverwriteNewerLoading() = runTest {
        gatedTest { harness, loader ->
            val gateA = loader.gate("A")
            val gateB = loader.gate("B")
            val noteA = NoteEntity(key = "A", title = "Note A")
            val noteB = NoteEntity(key = "B", title = "Note B")

            harness.session.open("A", "Parent A")
            assertLoading(harness, "A", "Parent A")
            assertNull(harness.target)
            runCurrent()

            harness.session.open("B", "Parent B")
            assertLoading(harness, "B", "Parent B")
            assertNull(harness.target)
            assertTrue("B cancels A's in-flight job", harness.jobs[0].isCancelled)
            runCurrent()
            assertEquals(listOf("A", "B"), loader.calls)

            gateA.complete(noteA)
            runCurrent()

            assertNull("a late success from A must not open a note", harness.target)
            assertLoading(harness, "B", "Parent B")
            assertEquals("a superseded result must not report unavailable", 0, harness.unavailableCount)

            gateB.complete(noteB)
            runCurrent()

            assertTarget(harness, "B", "Parent B")
            assertNull(harness.loading)
            assertEquals(0, harness.unavailableCount)
        }
    }

    @Test
    fun lateBlockingFailureFromSupersededNoteDoesNotClearLoadingOrReportUnavailable() = runTest {
        gatedTest { harness, loader ->
            val gateA = loader.gate("A")
            val gateB = loader.gate("B")
            val noteB = NoteEntity(key = "B", title = "Note B")

            harness.session.open("A", "Parent A")
            assertLoading(harness, "A", "Parent A")
            runCurrent()

            harness.session.open("B", "Parent B")
            assertLoading(harness, "B", "Parent B")
            assertTrue("B cancels A's in-flight job", harness.jobs[0].isCancelled)
            runCurrent()
            assertEquals(listOf("A", "B"), loader.calls)

            gateA.complete(null)
            runCurrent()

            assertNull(harness.target)
            assertLoading(harness, "B", "Parent B")
            assertEquals(
                "a late failure from A must not report unavailable",
                0,
                harness.unavailableCount
            )

            gateB.complete(noteB)
            runCurrent()

            assertTarget(harness, "B", "Parent B")
            assertNull(harness.loading)
            assertEquals(0, harness.unavailableCount)
        }
    }

    @Test
    fun currentRequestReturningNullClearsLoadingAndReportsUnavailableOnce() = runTest {
        gatedTest { harness, loader ->
            val gate = loader.gate("A")
            harness.session.open("A", "Parent A")
            assertLoading(harness, "A", "Parent A")
            assertNull(harness.target)
            runCurrent()

            gate.complete(null)
            runCurrent()

            assertNull("loading clears for a missing note", harness.loading)
            assertNull("a missing note does not open a target", harness.target)
            assertEquals("unavailable is reported exactly once", 1, harness.unavailableCount)
        }
    }

    @Test
    fun closeWhileLoadingCancelsJobClearsStateAndDropsLateResult() = runTest {
        closeOrResetWhileLoadingDropsLateResult(useReset = false)
    }

    @Test
    fun resetWhileLoadingCancelsJobClearsStateAndDropsLateResult() = runTest {
        closeOrResetWhileLoadingDropsLateResult(useReset = true)
    }

    private suspend fun TestScope.closeOrResetWhileLoadingDropsLateResult(useReset: Boolean) {
        val action = if (useReset) "reset" else "close"
        gatedTest { harness, loader ->
            val gate = loader.gate("A")
            harness.session.open("A", "Parent A")
            assertLoading(harness, "A", "Parent A")
            assertNull(harness.target)
            runCurrent()
            assertEquals(listOf("A"), loader.calls)
            val job = harness.jobs.single()

            if (useReset) {
                harness.session.reset()
            } else {
                harness.session.close()
            }

            assertTrue("$action must cancel the in-flight note load", job.isCancelled)
            assertNull("$action must clear loading", harness.loading)
            assertNull("$action must clear target", harness.target)

            gate.complete(NoteEntity(key = "A", title = "Late A"))
            runCurrent()

            assertNull("a late result after $action must not publish a target", harness.target)
            assertNull("a late result after $action must not publish loading", harness.loading)
            assertEquals(
                "a late result after $action must not request unavailable",
                0,
                harness.unavailableCount
            )
        }
    }

    @Test
    fun blankKeyStartsNoLoadAndPublishesNothing() = runTest {
        gatedTest { harness, loader ->
            harness.session.open("   ", "Parent A")
            harness.session.open("", null)

            assertTrue("no load is launched for a blank key", harness.jobs.isEmpty())
            assertTrue("the loader is never called for a blank key", loader.calls.isEmpty())
            assertTrue("no loading state is published", harness.loadingEvents.isEmpty())
            assertTrue("no target is published", harness.targetEvents.isEmpty())
            assertNull(harness.loading)
            assertNull(harness.target)
            assertEquals(0, harness.unavailableCount)
        }
    }

    @Test
    fun blockedSessionStartsNoLoadAndPublishesNothing() = runTest {
        gatedTest(blocked = { true }) { harness, loader ->
            harness.session.open("A", "Parent A")

            assertTrue("no load is launched while blocked", harness.jobs.isEmpty())
            assertTrue("the loader is never called while blocked", loader.calls.isEmpty())
            assertTrue("no loading state is published", harness.loadingEvents.isEmpty())
            assertTrue("no target is published", harness.targetEvents.isEmpty())
            assertNull(harness.loading)
            assertNull(harness.target)
            assertEquals(0, harness.unavailableCount)
        }
    }

    @Test
    fun showDirectCancelsInFlightKeyLoadAndLateResultDoesNotOverwrite() = runTest {
        gatedTest { harness, loader ->
            val gate = loader.gate("A")
            harness.session.open("A", "Parent A")
            assertLoading(harness, "A", "Parent A")
            runCurrent()
            val job = harness.jobs.single()

            val direct = NoteEntity(key = "DIRECT", title = "Direct Note")
            harness.session.showDirect(direct, "Direct Parent")

            assertTrue("showDirect cancels the in-flight key load", job.isCancelled)
            assertNull("showDirect clears loading", harness.loading)
            assertTarget(harness, "DIRECT", "Direct Parent")
            assertEquals(0, harness.unavailableCount)

            gate.complete(NoteEntity(key = "A", title = "Late A"))
            runCurrent()

            assertTarget(harness, "DIRECT", "Direct Parent")
            assertNull(harness.loading)
            assertEquals(0, harness.unavailableCount)
        }
    }

    @Test
    fun staleEpochResultIsDiscardedWithoutPublishingDeletedNoteOrUnavailable() = runTest {
        var epoch = 1L
        gatedTest(
            epoch = { epoch },
            staleEpoch = { captured -> captured != epoch }
        ) { harness, loader ->
            val gate = loader.gate("A")
            harness.session.open("A", "Parent A")
            assertLoading(harness, "A", "Parent A")
            assertNull(harness.target)
            runCurrent()
            assertEquals(listOf("A"), loader.calls)

            epoch = 2L
            gate.complete(NoteEntity(key = "A", title = "Deleted A", isDeleted = true))
            runCurrent()

            assertNull("a stale load must not publish a deleted note", harness.target)
            assertNull("a stale current request clears its loading", harness.loading)
            assertEquals("a stale result must not report unavailable", 0, harness.unavailableCount)
        }
    }

    @Test
    fun staleEpochResultFromSupersededRequestKeepsNewerLoadingState() = runTest {
        var epoch = 1L
        gatedTest(
            epoch = { epoch },
            staleEpoch = { captured -> captured != epoch }
        ) { harness, loader ->
            val gateA = loader.gate("A")
            val gateB = loader.gate("B")

            harness.session.open("A", "Parent A")
            assertLoading(harness, "A", "Parent A")
            runCurrent()

            epoch = 2L
            harness.session.open("B", "Parent B")
            assertLoading(harness, "B", "Parent B")
            assertTrue("B cancels A's in-flight job", harness.jobs[0].isCancelled)
            runCurrent()
            assertEquals(listOf("A", "B"), loader.calls)

            gateA.complete(NoteEntity(key = "A", title = "Deleted A", isDeleted = true))
            runCurrent()

            assertNull("a stale result must not publish a deleted note", harness.target)
            assertLoading(harness, "B", "Parent B")
            assertEquals(
                "a stale superseded result must not report unavailable",
                0,
                harness.unavailableCount
            )

            gateB.complete(NoteEntity(key = "B", title = "Note B"))
            runCurrent()

            assertTarget(harness, "B", "Parent B")
            assertNull(harness.loading)
            assertEquals(0, harness.unavailableCount)
        }
    }
}
