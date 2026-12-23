package io.github.lionelsy.zoteroreader.sync.transfer

import io.github.lionelsy.zoteroreader.data.db.SyncStateEntity
import io.github.lionelsy.zoteroreader.data.prefs.AppPreferences
import io.github.lionelsy.zoteroreader.sync.MaintenanceGate
import io.github.lionelsy.zoteroreader.sync.SyncController
import io.github.lionelsy.zoteroreader.sync.SyncStartResult
import io.github.lionelsy.zoteroreader.sync.SyncTrigger
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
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
            pendingForeground?.cancel()
            pendingForeground = scope.launch {
                delay(debounceMillis)
                evaluateAndStart()
            }
        }
    }

    fun cancelPending() {
        synchronized(lock) {
            pendingForeground?.cancel()
            pendingForeground = null
        }
    }

    /** Evaluates the policy now and starts the incremental sync when eligible. */
    suspend fun evaluateAndStart(): AutoSyncDecision {
        val input = withContext(ioDispatcher) {
            val state = runCatching { loadSyncState() }.getOrNull()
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
        // Record the attempt before the sync can finish: a fast completion resets this field on
        // success, and writing after start() would overwrite that reset with a stale timestamp.
        val previousAttemptAt = withContext(ioDispatcher) { prefs.autoSyncLastAttemptAt }
        val attemptAt = now()
        withContext(ioDispatcher) { prefs.autoSyncLastAttemptAt = attemptAt }
        return when (syncController.start(forceFullSync = false, trigger = SyncTrigger.AUTO_FOREGROUND)) {
            is SyncStartResult.Started -> AutoSyncDecision.RUN
            SyncStartResult.Maintenance -> {
                restoreAttemptIfUnchanged(previousAttemptAt, attemptAt)
                AutoSyncDecision.SKIP_MAINTENANCE
            }
            SyncStartResult.AlreadyRunning -> {
                restoreAttemptIfUnchanged(previousAttemptAt, attemptAt)
                AutoSyncDecision.SKIP_RUNNING
            }
            SyncStartResult.AutoFullSyncNotAllowed -> {
                restoreAttemptIfUnchanged(previousAttemptAt, attemptAt)
                AutoSyncDecision.SKIP_FULL_PENDING
            }
        }
    }

    private suspend fun restoreAttemptIfUnchanged(previousAttemptAt: Long, attemptAt: Long) {
        withContext(ioDispatcher) {
            if (prefs.autoSyncLastAttemptAt == attemptAt) {
                prefs.autoSyncLastAttemptAt = previousAttemptAt
            }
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
