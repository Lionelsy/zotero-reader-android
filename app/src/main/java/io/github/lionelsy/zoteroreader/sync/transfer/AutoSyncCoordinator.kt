package io.github.lionelsy.zoteroreader.sync.transfer

import io.github.lionelsy.zoteroreader.data.db.SyncStateEntity
import io.github.lionelsy.zoteroreader.data.prefs.AppPreferences
import io.github.lionelsy.zoteroreader.sync.MaintenanceGate
import io.github.lionelsy.zoteroreader.sync.SyncController
import io.github.lionelsy.zoteroreader.sync.SyncStartResult
import io.github.lionelsy.zoteroreader.sync.SyncTrigger
import java.util.concurrent.atomic.AtomicLong
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * Application-level A-tier auto-sync driver: a short foreground debounce, pure [AutoSyncPolicy]
 * decision, and an incremental-only [SyncController] start. It never pops UI dialogs or snackbars,
 * never requests a full sync, and persists attempts/backoff in general preferences.
 */
class AutoSyncCoordinator(
    private val scope: CoroutineScope,
    private val prefs: AppPreferences,
    private val syncController: SyncController,
    private val maintenanceGate: MaintenanceGate,
    private val clearAllRunning: () -> Boolean,
    private val otherMaintenanceActive: () -> Boolean = { false },
    private val loadSyncState: suspend () -> SyncStateEntity?,
    private val now: () -> Long = { System.currentTimeMillis() },
    private val debounceMillis: Long = 750L,
    private val ioDispatcher: CoroutineDispatcher = Dispatchers.IO
) {
    private val lock = Any()
    private var pendingForeground: Job? = null

    /** Invalidates in-flight evaluations on each foreground entry or background leave. */
    private val foregroundGeneration = AtomicLong(0L)

    init {
        syncController.onRunFinished = { trigger, result ->
            onSyncFinished(trigger, result)
        }
    }

    /**
     * Called when a start that is not a configuration change takes the app from the background to
     * the foreground, once startup has armed auto-sync; or once when startup becomes ready while
     * such a start had been deferred until then.
     */
    fun onAppForegrounded() {
        synchronized(lock) {
            foregroundGeneration.incrementAndGet()
            pendingForeground?.cancel()
            pendingForeground = scope.launch {
                delay(debounceMillis)
                evaluateAndStart()
            }
        }
    }

    fun cancelPending() {
        synchronized(lock) {
            foregroundGeneration.incrementAndGet()
            pendingForeground?.cancel()
            pendingForeground = null
        }
    }

    /** Evaluates the policy now and starts the incremental sync when eligible. */
    suspend fun evaluateAndStart(): AutoSyncDecision {
        val generationAtStart = foregroundGeneration.get()
        val input = withContext(ioDispatcher) {
            val state = loadSyncStateOrNull()
            AutoSyncInput(
                autoSyncEnabled = prefs.autoSyncEnabled,
                hasZoteroApiKey = prefs.settingsFlow.value.hasZoteroApiKey,
                lastSyncTimestamp = state?.lastSyncTimestamp ?: 0L,
                libraryVersion = state?.libraryVersion ?: 0L,
                lastSyncFailureWasFullRefetch = prefs.lastSyncFailureWasFullRefetch,
                lastAttemptAt = prefs.autoSyncLastAttemptAt,
                failureStreak = prefs.autoSyncFailureStreak,
                nowMillis = now(),
                maintenanceActive = maintenanceGate.isExclusiveHeld ||
                    clearAllRunning() ||
                    otherMaintenanceActive(),
                syncRunning = syncController.isRunning
            )
        }
        val decision = AutoSyncPolicy.evaluate(input)
        if (decision != AutoSyncDecision.RUN) return decision

        val previousAttemptAt = withContext(ioDispatcher) { prefs.autoSyncLastAttemptAt }
        val attemptAt = now()
        var started = false
        try {
            // Record the attempt before the sync can finish, but re-check in the same dispatch:
            // turning auto-sync off or leaving the foreground while the policy ran must not leave
            // an attempt behind.
            val skipBeforeWrite = withContext(ioDispatcher) {
                val skip = recheckSkipDecision(generationAtStart)
                if (skip == null) prefs.autoSyncLastAttemptAt = attemptAt
                skip
            }
            if (skipBeforeWrite != null) return skipBeforeWrite
            // Last synchronous re-check immediately before start; nothing suspends in between.
            val skipBeforeStart = recheckSkipDecision(generationAtStart)
            if (skipBeforeStart != null) return skipBeforeStart
            return when (syncController.start(forceFullSync = false, trigger = SyncTrigger.AUTO_FOREGROUND)) {
                is SyncStartResult.Started -> {
                    started = true
                    AutoSyncDecision.RUN
                }
                SyncStartResult.Maintenance -> AutoSyncDecision.SKIP_MAINTENANCE
                SyncStartResult.AlreadyRunning -> AutoSyncDecision.SKIP_RUNNING
                SyncStartResult.AutoFullSyncNotAllowed -> AutoSyncDecision.SKIP_FULL_PENDING
            }
        } finally {
            if (!started) restoreAttemptIfUnchanged(previousAttemptAt, attemptAt)
        }
    }

    /**
     * Synchronous re-check of the conditions that can change while the policy is evaluated.
     * Time-based policy branches and the database snapshot are not re-evaluated here.
     */
    private fun recheckSkipDecision(generationAtStart: Long): AutoSyncDecision? {
        if (!prefs.autoSyncEnabled) return AutoSyncDecision.SKIP_DISABLED
        if (!prefs.settingsFlow.value.hasZoteroApiKey) return AutoSyncDecision.SKIP_NO_API_KEY
        if (foregroundGeneration.get() != generationAtStart) {
            return AutoSyncDecision.SKIP_FOREGROUND_CHANGED
        }
        if (maintenanceGate.isExclusiveHeld || clearAllRunning() || otherMaintenanceActive()) {
            return AutoSyncDecision.SKIP_MAINTENANCE
        }
        if (syncController.isRunning) return AutoSyncDecision.SKIP_RUNNING
        return null
    }

    private suspend fun loadSyncStateOrNull(): SyncStateEntity? =
        try {
            loadSyncState()
        } catch (cancellation: CancellationException) {
            throw cancellation
        } catch (_: Throwable) {
            null
        }

    private suspend fun restoreAttemptIfUnchanged(previousAttemptAt: Long, attemptAt: Long) {
        try {
            withContext(NonCancellable + ioDispatcher) {
                if (prefs.autoSyncLastAttemptAt == attemptAt) prefs.autoSyncLastAttemptAt = previousAttemptAt
            }
        } catch (cancellation: CancellationException) {
            throw cancellation
        } catch (_: Exception) {
            // Best-effort restore must not mask the skip decision, cancellation or start failure.
        }
    }

    private fun onSyncFinished(trigger: SyncTrigger, result: Result<Unit>) {
        if (result.isSuccess) {
            prefs.autoSyncFailureStreak = 0
            prefs.autoSyncLastAttemptAt = 0L
            return
        }
        if (trigger != SyncTrigger.AUTO_FOREGROUND) return
        // Any failed or cancelled automatic attempt backs off exponentially before the next one.
        prefs.autoSyncFailureStreak = (prefs.autoSyncFailureStreak + 1).coerceAtMost(32)
    }
}
