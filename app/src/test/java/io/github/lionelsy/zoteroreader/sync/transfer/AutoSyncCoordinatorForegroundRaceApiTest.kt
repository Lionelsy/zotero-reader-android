package io.github.lionelsy.zoteroreader.sync.transfer

import io.github.lionelsy.zoteroreader.ResourceFileAppStrings
import io.github.lionelsy.zoteroreader.data.db.SyncStateEntity
import io.github.lionelsy.zoteroreader.data.prefs.AppPreferences
import io.github.lionelsy.zoteroreader.sync.MaintenanceGate
import io.github.lionelsy.zoteroreader.sync.SyncController
import kotlin.coroutines.CoroutineContext
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

private const val HOUR: Long = 60L * 60L * 1_000L
private const val T1: Long = 1_000L * HOUR - 45L * 60_000L // 30 分钟退避已过
private const val DUE_NOW: Long = 1_000L * HOUR

/**
 * H2-08 red-newapi tests for the foreground-generation skip decisions (N1–N3).
 *
 * These reference the frozen new enum constant `AutoSyncDecision.SKIP_FOREGROUND_CHANGED`, so
 * they fail to compile against baseline 3ec0541 and pass once the fix lands. The per-file
 * `ManualQueueDispatcher`/`RaceHarness` helper classes are nested inside the test class so they do
 * not duplicate same-package top-level private class names from AutoSyncCoordinatorRaceTest.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class AutoSyncCoordinatorForegroundRaceApiTest {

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

    private fun TestScope.runIoAndResume(h: RaceHarness) {
        assertTrue(h.io.runNext())
        runCurrent()
    }

    private fun TestScope.stepToAttemptWriteQueued(h: RaceHarness) {
        assertEquals(1, h.io.pending)
        runIoAndResume(h)
        assertEquals(1, h.io.pending)
        runIoAndResume(h)
        assertEquals(1, h.io.pending)
        assertTrue(h.calls.isEmpty())
    }

    private fun TestScope.flushPendingIo(h: RaceHarness, max: Int = 3) {
        runCurrent()
        var steps = 0
        while (h.io.pending > 0 && steps < max) {
            runIoAndResume(h)
            steps++
        }
        assertEquals(0, h.io.pending)
    }

    @Test
    fun foregroundGenerationChangeAtBoundaryTwoReturnsSkipForegroundChanged() = runTest {
        val h = raceHarness(failureStreak = 1, previousAttemptAt = T1)
        var outcome: Result<AutoSyncDecision>? = null
        backgroundScope.launch { outcome = runCatching { h.coordinator.evaluateAndStart() } }
        runCurrent()
        stepToAttemptWriteQueued(h)
        assertTrue(h.io.runNext())
        assertEquals(DUE_NOW, h.prefs.autoSyncLastAttemptAt)
        h.coordinator.cancelPending()
        flushPendingIo(h)
        assertEquals(AutoSyncDecision.SKIP_FOREGROUND_CHANGED, outcome!!.getOrNull())
        assertEquals(T1, h.prefs.autoSyncLastAttemptAt)
        assertEquals(1, h.prefs.autoSyncFailureStreak)
        assertTrue(h.calls.isEmpty())
        assertFalse(h.controller.isRunning)
    }

    @Test
    fun cancelPendingAtBoundaryOneReturnsSkipForegroundChangedForDirectEvaluation() = runTest {
        val h = raceHarness(failureStreak = 1, previousAttemptAt = T1)
        var outcome: Result<AutoSyncDecision>? = null
        backgroundScope.launch { outcome = runCatching { h.coordinator.evaluateAndStart() } }
        runCurrent()
        stepToAttemptWriteQueued(h)
        h.coordinator.cancelPending()
        assertTrue(h.io.runNext())
        assertEquals(T1, h.prefs.autoSyncLastAttemptAt)
        flushPendingIo(h)
        assertEquals(AutoSyncDecision.SKIP_FOREGROUND_CHANGED, outcome!!.getOrNull())
        assertTrue(h.calls.isEmpty())
        assertEquals(T1, h.prefs.autoSyncLastAttemptAt)
        assertFalse(h.controller.isRunning)
    }

    @Test
    fun newForegroundCallAtBoundaryTwoInvalidatesTheInFlightDirectEvaluation() = runTest {
        val h = raceHarness(failureStreak = 1, previousAttemptAt = T1)
        var outcome: Result<AutoSyncDecision>? = null
        backgroundScope.launch { outcome = runCatching { h.coordinator.evaluateAndStart() } }
        runCurrent()
        stepToAttemptWriteQueued(h)
        assertTrue(h.io.runNext())
        assertEquals(DUE_NOW, h.prefs.autoSyncLastAttemptAt)
        h.coordinator.onAppForegrounded()
        flushPendingIo(h)
        assertEquals(AutoSyncDecision.SKIP_FOREGROUND_CHANGED, outcome!!.getOrNull())
        assertEquals(T1, h.prefs.autoSyncLastAttemptAt)
        assertTrue(h.calls.isEmpty())
        h.coordinator.cancelPending()
        runCurrent()
        assertTrue(h.calls.isEmpty())
    }
}
