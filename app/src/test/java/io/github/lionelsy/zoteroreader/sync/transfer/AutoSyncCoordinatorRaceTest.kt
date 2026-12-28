package io.github.lionelsy.zoteroreader.sync.transfer

import io.github.lionelsy.zoteroreader.ResourceFileAppStrings
import io.github.lionelsy.zoteroreader.data.db.SyncStateEntity
import io.github.lionelsy.zoteroreader.data.prefs.AppPreferences
import io.github.lionelsy.zoteroreader.sync.MaintenanceGate
import io.github.lionelsy.zoteroreader.sync.SyncController
import io.github.lionelsy.zoteroreader.sync.SyncStartResult
import io.github.lionelsy.zoteroreader.sync.SyncTrigger
import kotlin.coroutines.CoroutineContext
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

private const val HOUR: Long = 60L * 60L * 1_000L
private const val T1: Long = 1_000L * HOUR - 45L * 60_000L // 30 分钟退避已过
private const val DUE_NOW: Long = 1_000L * HOUR

private class ManualQueueDispatcher : CoroutineDispatcher() {
    private val queue = ArrayDeque<Runnable>()
    val pending: Int get() = queue.size
    override fun dispatch(context: CoroutineContext, block: Runnable) { queue.addLast(block) }
    fun runNext(): Boolean {
        if (queue.isEmpty()) return false
        queue.removeFirst().run()
        return true
    }
}

private class RaceHarness(
    val prefs: AppPreferences,
    val gate: MaintenanceGate,
    val controller: SyncController,
    val coordinator: AutoSyncCoordinator,
    val calls: MutableList<Boolean>,
    val pending: ArrayDeque<CompletableDeferred<Result<Unit>>>,
    val io: ManualQueueDispatcher
)

@OptIn(ExperimentalCoroutinesApi::class)
private fun TestScope.raceHarness(
    autoSyncEnabled: Boolean = true,
    withKey: Boolean = true,
    failureStreak: Int = 0,
    previousAttemptAt: Long = 0L,
    clearAllRunning: () -> Boolean = { false },
    otherMaintenanceActive: () -> Boolean = { false },
    loadSyncState: suspend () -> SyncStateEntity? = {
        SyncStateEntity(libraryVersion = 5L, lastSyncTimestamp = 994L * HOUR)
    },
    startForegroundService: () -> Unit = {},
    now: () -> Long = { DUE_NOW }
): RaceHarness {
    val prefs = AppPreferences.createForTesting(strings = ResourceFileAppStrings()).apply {
        this.autoSyncEnabled = autoSyncEnabled
        if (withKey) zoteroApiKey = "ZOTERO_KEY_FOR_TEST"
        if (failureStreak > 0) autoSyncFailureStreak = failureStreak
        if (previousAttemptAt > 0) autoSyncLastAttemptAt = previousAttemptAt
    }
    val gate = MaintenanceGate()
    val calls = mutableListOf<Boolean>()
    val pending = ArrayDeque<CompletableDeferred<Result<Unit>>>()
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
        scope = backgroundScope,
        startForegroundService = startForegroundService,
        maintenanceGate = gate
    )
    val io = ManualQueueDispatcher()
    val coordinator = AutoSyncCoordinator(
        scope = backgroundScope,
        prefs = prefs,
        syncController = controller,
        maintenanceGate = gate,
        clearAllRunning = clearAllRunning,
        otherMaintenanceActive = otherMaintenanceActive,
        loadSyncState = loadSyncState,
        now = now,
        debounceMillis = 750L,
        ioDispatcher = io
    )
    return RaceHarness(
        prefs = prefs,
        gate = gate,
        controller = controller,
        coordinator = coordinator,
        calls = calls,
        pending = pending,
        io = io
    )
}

@OptIn(ExperimentalCoroutinesApi::class)
private fun TestScope.runIoAndResume(h: RaceHarness) {
    assertTrue(h.io.runNext())
    runCurrent()
}

@OptIn(ExperimentalCoroutinesApi::class)
private fun TestScope.stepToAttemptWriteQueued(h: RaceHarness) {
    assertEquals(1, h.io.pending)
    runIoAndResume(h)
    assertEquals(1, h.io.pending)
    runIoAndResume(h)
    assertEquals(1, h.io.pending)
    assertTrue(h.calls.isEmpty())
}

@OptIn(ExperimentalCoroutinesApi::class)
private fun TestScope.flushPendingIo(h: RaceHarness, max: Int = 3) {
    runCurrent()
    var steps = 0
    while (h.io.pending > 0 && steps < max) {
        runIoAndResume(h)
        steps++
    }
    assertEquals(0, h.io.pending)
}

@OptIn(ExperimentalCoroutinesApi::class)
private fun TestScope.triggerDebouncedEvaluation(h: RaceHarness) {
    h.coordinator.onAppForegrounded()
    advanceTimeBy(749L)
    runCurrent()
    assertTrue(h.calls.isEmpty())
    advanceTimeBy(1L)
    runCurrent()
    assertEquals(1, h.io.pending)
}

/**
 * H2-08 red-existing tests for the two `AutoSyncCoordinator.evaluateAndStart` race windows and
 * attempt-time restoration: R1–R11 (runtime red) and G1–G3 (GREEN_GUARD).
 *
 * This file references only symbols present at baseline 3ec0541, so it compiles against the
 * baseline and fails at runtime until the fix lands (G1–G3 pass both before and after the fix).
 */
@OptIn(ExperimentalCoroutinesApi::class)
class AutoSyncCoordinatorRaceTest {

    @Test
    fun switchOffAtBoundaryBeforeAttemptWriteSkipsWithoutWritingOrStarting() = runTest {
        val h = raceHarness(failureStreak = 1, previousAttemptAt = T1)
        var outcome: Result<AutoSyncDecision>? = null
        backgroundScope.launch { outcome = runCatching { h.coordinator.evaluateAndStart() } }
        runCurrent()
        stepToAttemptWriteQueued(h)
        h.prefs.autoSyncEnabled = false
        assertTrue(h.io.runNext())
        assertEquals(T1, h.prefs.autoSyncLastAttemptAt)
        flushPendingIo(h)
        assertEquals(AutoSyncDecision.SKIP_DISABLED, outcome!!.getOrNull())
        assertTrue(h.calls.isEmpty())
        assertFalse(h.controller.isRunning)
        assertEquals(T1, h.prefs.autoSyncLastAttemptAt)
        assertEquals(1, h.prefs.autoSyncFailureStreak)

        val h2 = raceHarness(failureStreak = 1, previousAttemptAt = T1)
        var outcome2: Result<AutoSyncDecision>? = null
        backgroundScope.launch { outcome2 = runCatching { h2.coordinator.evaluateAndStart() } }
        runCurrent()
        stepToAttemptWriteQueued(h2)
        h2.prefs.autoSyncEnabled = false
        h2.coordinator.cancelPending()
        assertTrue(h2.io.runNext())
        assertEquals(T1, h2.prefs.autoSyncLastAttemptAt)
        flushPendingIo(h2)
        assertEquals(AutoSyncDecision.SKIP_DISABLED, outcome2!!.getOrNull())
        assertTrue(h2.calls.isEmpty())
        assertFalse(h2.controller.isRunning)
        assertEquals(T1, h2.prefs.autoSyncLastAttemptAt)
        assertEquals(1, h2.prefs.autoSyncFailureStreak)
    }

    @Test
    fun switchOffAfterAttemptWriteRestoresPreviousAttemptAndSkips() = runTest {
        val h = raceHarness(failureStreak = 1, previousAttemptAt = T1)
        var outcome: Result<AutoSyncDecision>? = null
        backgroundScope.launch { outcome = runCatching { h.coordinator.evaluateAndStart() } }
        runCurrent()
        stepToAttemptWriteQueued(h)
        assertTrue(h.io.runNext())
        assertEquals(DUE_NOW, h.prefs.autoSyncLastAttemptAt)
        h.prefs.autoSyncEnabled = false
        flushPendingIo(h)
        assertEquals(AutoSyncDecision.SKIP_DISABLED, outcome!!.getOrNull())
        assertEquals(T1, h.prefs.autoSyncLastAttemptAt)
        assertEquals(1, h.prefs.autoSyncFailureStreak)
        assertTrue(h.calls.isEmpty())
        assertFalse(h.controller.isRunning)
    }

    @Test
    fun cancelPendingAtBoundaryOneSkipsDirectEvaluationWithoutWriting() = runTest {
        val h = raceHarness(failureStreak = 1, previousAttemptAt = T1)
        var outcome: Result<AutoSyncDecision>? = null
        backgroundScope.launch { outcome = runCatching { h.coordinator.evaluateAndStart() } }
        runCurrent()
        stepToAttemptWriteQueued(h)
        h.coordinator.cancelPending()
        assertTrue(h.io.runNext())
        assertEquals(T1, h.prefs.autoSyncLastAttemptAt)
        flushPendingIo(h)
        assertTrue(outcome!!.getOrNull() != AutoSyncDecision.RUN)
        assertTrue(h.calls.isEmpty())
        assertFalse(h.controller.isRunning)
        assertEquals(T1, h.prefs.autoSyncLastAttemptAt)
        assertEquals(1, h.prefs.autoSyncFailureStreak)
    }

    @Test
    fun cancellingTheEvaluationAfterTheAttemptWriteRestoresThePreviousAttempt() = runTest {
        val h = raceHarness(failureStreak = 1, previousAttemptAt = T1)
        var outcome: Result<AutoSyncDecision>? = null
        val job = backgroundScope.launch { outcome = runCatching { h.coordinator.evaluateAndStart() } }
        runCurrent()
        stepToAttemptWriteQueued(h)
        assertTrue(h.io.runNext())
        assertEquals(DUE_NOW, h.prefs.autoSyncLastAttemptAt)
        job.cancel()
        flushPendingIo(h)
        assertTrue(job.isCancelled)
        assertTrue(outcome!!.exceptionOrNull() is CancellationException)
        assertTrue(h.calls.isEmpty())
        assertFalse(h.controller.isRunning)
        assertEquals(T1, h.prefs.autoSyncLastAttemptAt)
        assertEquals(1, h.prefs.autoSyncFailureStreak)
    }

    @Test
    fun activeMaintenanceStartingAtBoundaryOneSkipsWithoutStartOrResidualAttempt() = runTest {
        var busy = false
        val h = raceHarness(
            failureStreak = 1,
            previousAttemptAt = T1,
            otherMaintenanceActive = { busy }
        )
        var outcome: Result<AutoSyncDecision>? = null
        backgroundScope.launch { outcome = runCatching { h.coordinator.evaluateAndStart() } }
        runCurrent()
        stepToAttemptWriteQueued(h)
        busy = true
        assertTrue(h.io.runNext())
        assertEquals(T1, h.prefs.autoSyncLastAttemptAt)
        flushPendingIo(h)
        assertEquals(AutoSyncDecision.SKIP_MAINTENANCE, outcome!!.getOrNull())
        assertTrue(h.calls.isEmpty())
        assertEquals(T1, h.prefs.autoSyncLastAttemptAt)
        assertEquals(1, h.prefs.autoSyncFailureStreak)
        assertFalse(h.controller.isRunning)
    }

    @Test
    fun cancelledForegroundEvaluationDoesNotEnterBackoffOnTheNextForegroundCheck() = runTest {
        var clock = DUE_NOW
        val h = raceHarness(failureStreak = 1, previousAttemptAt = T1, now = { clock })
        triggerDebouncedEvaluation(h)
        stepToAttemptWriteQueued(h)
        assertTrue(h.io.runNext())
        assertEquals(DUE_NOW, h.prefs.autoSyncLastAttemptAt)
        h.coordinator.cancelPending()
        flushPendingIo(h)
        assertEquals(T1, h.prefs.autoSyncLastAttemptAt)
        assertEquals(1, h.prefs.autoSyncFailureStreak)
        assertTrue(h.calls.isEmpty())

        clock = DUE_NOW + 5 * 60_000L
        triggerDebouncedEvaluation(h)
        runIoAndResume(h)
        runIoAndResume(h)
        runIoAndResume(h)
        assertEquals(listOf(false), h.calls)
        assertEquals(DUE_NOW + 5 * 60_000L, h.prefs.autoSyncLastAttemptAt)
        h.pending.removeFirst().complete(Result.success(Unit))
        runCurrent()
        assertEquals(0L, h.prefs.autoSyncLastAttemptAt)
        assertEquals(0, h.prefs.autoSyncFailureStreak)
    }

    @Test
    fun externalResetsBetweenWriteAndStartAreNeverOverwrittenByRestore() = runTest {
        val h = raceHarness(failureStreak = 1, previousAttemptAt = T1)
        var outcome: Result<AutoSyncDecision>? = null
        backgroundScope.launch { outcome = runCatching { h.coordinator.evaluateAndStart() } }
        runCurrent()
        stepToAttemptWriteQueued(h)
        assertTrue(h.io.runNext())
        assertEquals(DUE_NOW, h.prefs.autoSyncLastAttemptAt)
        h.prefs.autoSyncLastAttemptAt = 0L
        h.prefs.autoSyncEnabled = false
        flushPendingIo(h)
        assertEquals(AutoSyncDecision.SKIP_DISABLED, outcome!!.getOrNull())
        assertEquals(0L, h.prefs.autoSyncLastAttemptAt)
        assertTrue(h.calls.isEmpty())
        assertFalse(h.controller.isRunning)

        val h2 = raceHarness(failureStreak = 1, previousAttemptAt = T1)
        var outcome2: Result<AutoSyncDecision>? = null
        backgroundScope.launch { outcome2 = runCatching { h2.coordinator.evaluateAndStart() } }
        runCurrent()
        stepToAttemptWriteQueued(h2)
        assertTrue(h2.io.runNext())
        assertEquals(DUE_NOW, h2.prefs.autoSyncLastAttemptAt)
        h2.prefs.autoSyncLastAttemptAt = DUE_NOW + 60_000L
        h2.prefs.autoSyncEnabled = false
        flushPendingIo(h2)
        assertEquals(AutoSyncDecision.SKIP_DISABLED, outcome2!!.getOrNull())
        assertEquals(DUE_NOW + 60_000L, h2.prefs.autoSyncLastAttemptAt)
        assertTrue(h2.calls.isEmpty())
        assertFalse(h2.controller.isRunning)
        assertEquals(1, h2.prefs.autoSyncFailureStreak)
    }

    @Test
    fun startThrowingAtBoundaryTwoRestoresTheAttemptAndRethrows() = runTest {
        val h = raceHarness(
            failureStreak = 1,
            previousAttemptAt = T1,
            startForegroundService = { throw CancellationException("service start refused") }
        )
        var outcome: Result<AutoSyncDecision>? = null
        backgroundScope.launch { outcome = runCatching { h.coordinator.evaluateAndStart() } }
        runCurrent()
        stepToAttemptWriteQueued(h)
        assertTrue(h.io.runNext())
        assertEquals(DUE_NOW, h.prefs.autoSyncLastAttemptAt)
        flushPendingIo(h)
        assertTrue(outcome!!.exceptionOrNull() is CancellationException)
        assertTrue(h.calls.isEmpty())
        assertFalse(h.controller.isRunning)
        assertEquals(T1, h.prefs.autoSyncLastAttemptAt)
        assertEquals(1, h.prefs.autoSyncFailureStreak)
    }

    @Test
    fun cancellationThrownByLoadSyncStateIsNotSwallowed() = runTest {
        val h = raceHarness(
            previousAttemptAt = 0L,
            loadSyncState = { throw CancellationException("db cancelled") }
        )
        var outcome: Result<AutoSyncDecision>? = null
        backgroundScope.launch { outcome = runCatching { h.coordinator.evaluateAndStart() } }
        runCurrent()
        assertEquals(1, h.io.pending)
        assertTrue(h.io.runNext())
        runCurrent()
        assertTrue(outcome!!.exceptionOrNull() is CancellationException)
        assertTrue(h.calls.isEmpty())
        assertEquals(0L, h.prefs.autoSyncLastAttemptAt)
    }

    @Test
    fun apiKeyClearedAtBoundaryOneReturnsSkipNoApiKeyWithoutWriting() = runTest {
        val h = raceHarness(failureStreak = 1, previousAttemptAt = T1, withKey = true)
        var outcome: Result<AutoSyncDecision>? = null
        backgroundScope.launch { outcome = runCatching { h.coordinator.evaluateAndStart() } }
        runCurrent()
        stepToAttemptWriteQueued(h)
        h.prefs.zoteroApiKey = null
        assertTrue(h.io.runNext())
        assertEquals(T1, h.prefs.autoSyncLastAttemptAt)
        flushPendingIo(h)
        assertEquals(AutoSyncDecision.SKIP_NO_API_KEY, outcome!!.getOrNull())
        assertTrue(h.calls.isEmpty())
        assertEquals(T1, h.prefs.autoSyncLastAttemptAt)
        assertFalse(h.controller.isRunning)
    }

    @Test
    fun clearAllRunningAtBoundariesSkipsWithoutStartOrResidualAttempt() = runTest {
        var clearAll = false
        val h = raceHarness(
            failureStreak = 1,
            previousAttemptAt = T1,
            clearAllRunning = { clearAll },
            otherMaintenanceActive = { false }
        )
        var outcome: Result<AutoSyncDecision>? = null
        backgroundScope.launch { outcome = runCatching { h.coordinator.evaluateAndStart() } }
        runCurrent()
        stepToAttemptWriteQueued(h)
        clearAll = true
        assertTrue(h.io.runNext())
        assertEquals(T1, h.prefs.autoSyncLastAttemptAt)
        flushPendingIo(h)
        assertEquals(AutoSyncDecision.SKIP_MAINTENANCE, outcome!!.getOrNull())
        assertTrue(h.calls.isEmpty())
        assertFalse(h.controller.isRunning)
        assertEquals(T1, h.prefs.autoSyncLastAttemptAt)
        assertEquals(1, h.prefs.autoSyncFailureStreak)

        var clearAll2 = false
        val h2 = raceHarness(
            failureStreak = 1,
            previousAttemptAt = T1,
            clearAllRunning = { clearAll2 },
            otherMaintenanceActive = { false }
        )
        var outcome2: Result<AutoSyncDecision>? = null
        backgroundScope.launch { outcome2 = runCatching { h2.coordinator.evaluateAndStart() } }
        runCurrent()
        stepToAttemptWriteQueued(h2)
        assertTrue(h2.io.runNext())
        assertEquals(DUE_NOW, h2.prefs.autoSyncLastAttemptAt)
        clearAll2 = true
        flushPendingIo(h2)
        assertEquals(AutoSyncDecision.SKIP_MAINTENANCE, outcome2!!.getOrNull())
        assertTrue(h2.calls.isEmpty())
        assertFalse(h2.controller.isRunning)
        assertEquals(T1, h2.prefs.autoSyncLastAttemptAt)
        assertEquals(1, h2.prefs.autoSyncFailureStreak)
    }

    @Test
    fun exclusiveGateAtBoundaryTwoSkipsAsMaintenanceAndRestoresAttempt() = runTest {
        val h = raceHarness(failureStreak = 1, previousAttemptAt = T1)
        var outcome: Result<AutoSyncDecision>? = null
        backgroundScope.launch { outcome = runCatching { h.coordinator.evaluateAndStart() } }
        runCurrent()
        stepToAttemptWriteQueued(h)
        assertTrue(h.io.runNext())
        assertEquals(DUE_NOW, h.prefs.autoSyncLastAttemptAt)
        val lease = h.gate.tryAcquireExclusive()!!
        flushPendingIo(h)
        assertEquals(AutoSyncDecision.SKIP_MAINTENANCE, outcome!!.getOrNull())
        assertEquals(T1, h.prefs.autoSyncLastAttemptAt)
        assertEquals(1, h.prefs.autoSyncFailureStreak)
        assertTrue(h.calls.isEmpty())
        lease.close()
    }

    @Test
    fun manualSyncStartedAtBoundaryTwoSkipsAsRunningAndRestoresAttempt() = runTest {
        val h = raceHarness(failureStreak = 1, previousAttemptAt = T1)
        var outcome: Result<AutoSyncDecision>? = null
        backgroundScope.launch { outcome = runCatching { h.coordinator.evaluateAndStart() } }
        runCurrent()
        stepToAttemptWriteQueued(h)
        assertTrue(h.io.runNext())
        assertEquals(DUE_NOW, h.prefs.autoSyncLastAttemptAt)
        val started = h.controller.start(forceFullSync = false, trigger = SyncTrigger.MANUAL)
        assertTrue(started is SyncStartResult.Started)
        flushPendingIo(h)
        assertEquals(AutoSyncDecision.SKIP_RUNNING, outcome!!.getOrNull())
        assertEquals(T1, h.prefs.autoSyncLastAttemptAt)
        assertEquals(listOf(false), h.calls)
        assertTrue(h.controller.isRunning)
        h.pending.removeFirst().complete(Result.success(Unit))
        runCurrent()
        assertEquals(0L, h.prefs.autoSyncLastAttemptAt)
        assertEquals(0, h.prefs.autoSyncFailureStreak)
    }

    @Test
    fun normalStartAfterBoundaryTwoKeepsTheNewAttemptAndIsNotRestored() = runTest {
        val h = raceHarness(failureStreak = 1, previousAttemptAt = T1)
        var outcome: Result<AutoSyncDecision>? = null
        backgroundScope.launch { outcome = runCatching { h.coordinator.evaluateAndStart() } }
        runCurrent()
        stepToAttemptWriteQueued(h)
        assertTrue(h.io.runNext())
        assertEquals(DUE_NOW, h.prefs.autoSyncLastAttemptAt)
        runCurrent()
        assertEquals(AutoSyncDecision.RUN, outcome!!.getOrNull())
        assertEquals(listOf(false), h.calls)
        assertTrue(h.controller.isRunning)
        assertEquals(DUE_NOW, h.prefs.autoSyncLastAttemptAt)
        assertEquals(1, h.prefs.autoSyncFailureStreak)
        h.pending.removeFirst().complete(Result.success(Unit))
        runCurrent()
        assertEquals(0L, h.prefs.autoSyncLastAttemptAt)
        assertEquals(0, h.prefs.autoSyncFailureStreak)
    }
}
