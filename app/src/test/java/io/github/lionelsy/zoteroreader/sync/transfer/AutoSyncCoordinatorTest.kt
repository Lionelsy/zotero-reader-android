package io.github.lionelsy.zoteroreader.sync.transfer

import io.github.lionelsy.zoteroreader.ResourceFileAppStrings
import io.github.lionelsy.zoteroreader.data.db.SyncStateEntity
import io.github.lionelsy.zoteroreader.data.prefs.AppPreferences
import io.github.lionelsy.zoteroreader.sync.MaintenanceGate
import io.github.lionelsy.zoteroreader.sync.SyncController
import io.github.lionelsy.zoteroreader.sync.SyncTrigger
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class AutoSyncCoordinatorTest {

    private val hour = 60L * 60L * 1_000L

    private class Harness(
        val prefs: AppPreferences,
        val controller: SyncController,
        val coordinator: AutoSyncCoordinator,
        val gate: MaintenanceGate,
        val calls: MutableList<Boolean>,
        val pending: ArrayDeque<CompletableDeferred<Result<Unit>>>,
        val clock: () -> Long
    )

    private fun testHarness(
        autoSyncEnabled: Boolean = true,
        withKey: Boolean = true,
        initiallyRunningGate: CompletableDeferred<Result<Unit>>? = null,
        otherMaintenanceActive: () -> Boolean = { false },
        scope: kotlinx.coroutines.CoroutineScope,
        scheduler: kotlinx.coroutines.test.TestCoroutineScheduler
    ): Harness {
        val prefs = AppPreferences.createForTesting(strings = ResourceFileAppStrings()).apply {
            this.autoSyncEnabled = autoSyncEnabled
            if (withKey) zoteroApiKey = "ZOTERO_KEY_FOR_TEST"
        }
        val gate = MaintenanceGate()
        val calls = mutableListOf<Boolean>()
        val pending = ArrayDeque<CompletableDeferred<Result<Unit>>>()
        initiallyRunningGate?.let { pending.addLast(it) }
        val controller = SyncController(
            syncLibrary = { forceFull ->
                calls += forceFull
                val deferred = if (pending.isEmpty()) {
                    CompletableDeferred<Result<Unit>>().also { pending.addLast(it) }
                } else {
                    pending.removeFirst()
                }
                deferred.await()
            },
            scope = scope,
            maintenanceGate = gate
        )
        val now = { 1_000 * hour }
        val coordinator = AutoSyncCoordinator(
            scope = scope,
            prefs = prefs,
            syncController = controller,
            maintenanceGate = gate,
            clearAllRunning = { false },
            otherMaintenanceActive = otherMaintenanceActive,
            loadSyncState = { SyncStateEntity(libraryVersion = 5L, lastSyncTimestamp = 994 * hour) },
            now = now,
            debounceMillis = 750L,
            ioDispatcher = StandardTestDispatcher(scheduler)
        )
        return Harness(prefs, controller, coordinator, gate, calls, pending, now)
    }

    @Test
    fun auxiliaryKeyOrConfigMaintenanceSkipsAutoSyncBeforeStarting() = runTest {
        var busy = true
        val h = testHarness(
            otherMaintenanceActive = { busy },
            scope = backgroundScope,
            scheduler = testScheduler
        )
        assertEquals(AutoSyncDecision.SKIP_MAINTENANCE, h.coordinator.evaluateAndStart())
        assertTrue(h.calls.isEmpty())
        busy = false
        val decision = h.coordinator.evaluateAndStart()
        assertEquals(AutoSyncDecision.RUN, decision)
        runCurrent()
        assertEquals(listOf(false), h.calls)
        h.pending.removeFirst().complete(Result.success(Unit))
        runCurrent()
    }

    @Test
    fun disabledDefaultsOffAndNeverStartsASync() = runTest {
        val h = testHarness(autoSyncEnabled = false, scope = backgroundScope, scheduler = testScheduler)
        val decision = h.coordinator.evaluateAndStart()
        assertEquals(AutoSyncDecision.SKIP_DISABLED, decision)
        assertTrue(h.calls.isEmpty())
        assertFalse(h.controller.isRunning)
    }

    @Test
    fun foregroundDebounceStartsOnlyAfterDelayAndOnlyIncrementally() = runTest {
        val h = testHarness(scope = backgroundScope, scheduler = testScheduler)
        h.coordinator.onAppForegrounded()
        advanceTimeBy(749L)
        runCurrent()
        assertTrue("must not start before the debounce finishes", h.calls.isEmpty())

        advanceTimeBy(1L)
        runCurrent()
        assertEquals(listOf(false), h.calls)
        assertTrue(h.controller.isRunning)
        assertTrue(h.prefs.autoSyncLastAttemptAt > 0L)

        h.pending.removeFirst().complete(Result.success(Unit))
        runCurrent()
        assertEquals("success clears the attempt and failure streak", 0L, h.prefs.autoSyncLastAttemptAt)
        assertEquals(0, h.prefs.autoSyncFailureStreak)
    }

    @Test
    fun repeatedForegroundCallsRestartTheDebounceInsteadOfStartingTwice() = runTest {
        val h = testHarness(scope = backgroundScope, scheduler = testScheduler)
        h.coordinator.onAppForegrounded()
        advanceTimeBy(500L)
        h.coordinator.onAppForegrounded()
        advanceTimeBy(500L)
        runCurrent()
        assertTrue("the second foreground call must cancel the first timer", h.calls.isEmpty())
        advanceTimeBy(250L)
        runCurrent()
        assertEquals(1, h.calls.size)
        h.pending.removeFirst().complete(Result.success(Unit))
        runCurrent()
    }

    @Test
    fun fastCompletionCannotBeOverwrittenByAStaleAttemptTimestamp() = runTest {
        // The sync source returns immediately; evaluation must still observe attempt reset.
        val immediate = testHarness(scope = backgroundScope, scheduler = testScheduler)
        immediate.pending.addLast(CompletableDeferred<Result<Unit>>().apply { complete(Result.success(Unit)) })
        val decision = immediate.coordinator.evaluateAndStart()
        runCurrent()
        assertEquals(AutoSyncDecision.RUN, decision)
        assertEquals(0L, immediate.prefs.autoSyncLastAttemptAt)
        assertEquals(0, immediate.prefs.autoSyncFailureStreak)
        assertEquals(listOf(false), immediate.calls)
    }

    @Test
    fun failureBacksOffExponentiallyAndKeepsTheAttemptTimestamp() = runTest {
        val h = testHarness(scope = backgroundScope, scheduler = testScheduler)
        val first = h.coordinator.evaluateAndStart()
        assertEquals(AutoSyncDecision.RUN, first)
        runCurrent()
        val attemptAt = h.prefs.autoSyncLastAttemptAt
        assertTrue(attemptAt > 0L)
        h.pending.removeFirst().complete(Result.failure(IllegalStateException("offline")))
        runCurrent()
        assertEquals(1, h.prefs.autoSyncFailureStreak)
        assertEquals(attemptAt, h.prefs.autoSyncLastAttemptAt)

        assertEquals(AutoSyncDecision.SKIP_BACKOFF, h.coordinator.evaluateAndStart())
        assertEquals(1, h.calls.size)
    }

    @Test
    fun manualFailureDoesNotIncrementTheAutoBackoffStreak() = runTest {
        val h = testHarness(scope = backgroundScope, scheduler = testScheduler)
        val started = h.controller.start(forceFullSync = false, trigger = SyncTrigger.MANUAL)
        assertTrue(started is io.github.lionelsy.zoteroreader.sync.SyncStartResult.Started)
        runCurrent()
        h.pending.removeFirst().complete(Result.failure(IllegalStateException("manual failure")))
        runCurrent()
        assertEquals(0, h.prefs.autoSyncFailureStreak)
    }

    @Test
    fun manualSuccessClearsAPreviousAutoFailureStreak() = runTest {
        val h = testHarness(scope = backgroundScope, scheduler = testScheduler)
        h.prefs.autoSyncFailureStreak = 4
        h.prefs.autoSyncLastAttemptAt = 1234L
        val started = h.controller.start(forceFullSync = false, trigger = SyncTrigger.MANUAL)
        assertTrue(started is io.github.lionelsy.zoteroreader.sync.SyncStartResult.Started)
        runCurrent()
        h.pending.removeFirst().complete(Result.success(Unit))
        runCurrent()
        assertEquals(0, h.prefs.autoSyncFailureStreak)
        assertEquals(0L, h.prefs.autoSyncLastAttemptAt)
    }

    @Test
    fun activeMaintenanceSkipsAndNeverRecordsAnAttempt() = runTest {
        val h = testHarness(scope = backgroundScope, scheduler = testScheduler)
        val exclusive = h.gate.tryAcquireExclusive()!!
        assertEquals(AutoSyncDecision.SKIP_MAINTENANCE, h.coordinator.evaluateAndStart())
        assertEquals(0L, h.prefs.autoSyncLastAttemptAt)
        assertTrue(h.calls.isEmpty())
        exclusive.close()
    }

    @Test
    fun autoPolicyNeverRequestsAFullSyncAndSyncStateFailureIsTreatedAsNeverSynced() = runTest {
        val prefs = AppPreferences.createForTesting(strings = ResourceFileAppStrings()).apply {
            autoSyncEnabled = true
            zoteroApiKey = "KEY"
        }
        val gate = MaintenanceGate()
        val calls = mutableListOf<Boolean>()
        val controller = SyncController(
            syncLibrary = { forceFull -> calls += forceFull; Result.success(Unit) },
            scope = backgroundScope,
            maintenanceGate = gate
        )
        val coordinator = AutoSyncCoordinator(
            scope = backgroundScope,
            prefs = prefs,
            syncController = controller,
            maintenanceGate = gate,
            clearAllRunning = { false },
            loadSyncState = { throw IllegalStateException("db unavailable") },
            now = { 10_000 * hour },
            ioDispatcher = StandardTestDispatcher(testScheduler)
        )
        assertEquals(AutoSyncDecision.SKIP_NEVER_SYNCED, coordinator.evaluateAndStart())
        assertTrue(calls.isEmpty())
    }

    @Test
    fun cancelPendingDropsTheDebouncedForegroundCheck() = runTest {
        val h = testHarness(scope = backgroundScope, scheduler = testScheduler)
        h.coordinator.onAppForegrounded()
        advanceTimeBy(300L)
        h.coordinator.cancelPending()
        advanceTimeBy(5_000L)
        runCurrent()
        assertTrue(h.calls.isEmpty())
    }
}
