package io.github.lionelsy.zoteroreader.sync.transfer

/** Fixed interval for the optional foreground-only incremental sync (not exposed as a setting). */
const val AUTO_SYNC_INTERVAL_MS: Long = 6L * 60L * 60L * 1_000L
const val AUTO_SYNC_BACKOFF_BASE_MS: Long = 30L * 60L * 1_000L
const val AUTO_SYNC_BACKOFF_MAX_MS: Long = 24L * 60L * 60L * 1_000L

data class AutoSyncInput(
    val autoSyncEnabled: Boolean,
    val hasZoteroApiKey: Boolean,
    val lastSyncTimestamp: Long,
    val libraryVersion: Long,
    val lastSyncFailureWasFullRefetch: Boolean,
    val lastAttemptAt: Long,
    val failureStreak: Int,
    val nowMillis: Long,
    val maintenanceActive: Boolean,
    val syncRunning: Boolean
)

enum class AutoSyncDecision {
    RUN,
    SKIP_DISABLED,
    SKIP_NO_API_KEY,
    SKIP_NEVER_SYNCED,
    SKIP_FULL_PENDING,
    SKIP_MAINTENANCE,
    SKIP_RUNNING,
    SKIP_CLOCK_SKEW,
    SKIP_NOT_DUE,
    SKIP_BACKOFF,
    /** The foreground generation changed (left the foreground or a newer foreground event). */
    SKIP_FOREGROUND_CHANGED
}

/**
 * Pure policy for the optional A-tier foreground incremental sync.
 *
 * It never requests a full sync, never runs without a successful previous sync, and backs off
 * failures using persisted attempt time/streak. No OS connectivity check is made: offline runs
 * fail through the normal sync path and then back off.
 */
object AutoSyncPolicy {

    fun evaluate(input: AutoSyncInput): AutoSyncDecision {
        if (!input.autoSyncEnabled) return AutoSyncDecision.SKIP_DISABLED
        if (!input.hasZoteroApiKey) return AutoSyncDecision.SKIP_NO_API_KEY
        if (input.lastSyncTimestamp <= 0L || input.libraryVersion <= 0L) {
            return AutoSyncDecision.SKIP_NEVER_SYNCED
        }
        if (input.lastSyncFailureWasFullRefetch) return AutoSyncDecision.SKIP_FULL_PENDING
        if (input.maintenanceActive) return AutoSyncDecision.SKIP_MAINTENANCE
        if (input.syncRunning) return AutoSyncDecision.SKIP_RUNNING
        if (input.nowMillis < input.lastSyncTimestamp) return AutoSyncDecision.SKIP_CLOCK_SKEW
        if (input.lastAttemptAt > 0L && input.nowMillis < input.lastAttemptAt) {
            return AutoSyncDecision.SKIP_CLOCK_SKEW
        }
        if (input.nowMillis - input.lastSyncTimestamp < AUTO_SYNC_INTERVAL_MS) {
            return AutoSyncDecision.SKIP_NOT_DUE
        }
        if (input.failureStreak > 0) {
            val backoff = backoffMillis(input.failureStreak)
            val sinceAttempt = if (input.lastAttemptAt > 0L) {
                input.nowMillis - input.lastAttemptAt
            } else {
                input.nowMillis - input.lastSyncTimestamp
            }
            if (sinceAttempt < backoff) return AutoSyncDecision.SKIP_BACKOFF
        }
        return AutoSyncDecision.RUN
    }

    fun backoffMillis(failureStreak: Int): Long {
        if (failureStreak <= 0) return 0L
        var delay = AUTO_SYNC_BACKOFF_BASE_MS
        repeat((failureStreak - 1).coerceAtMost(16)) {
            if (delay >= AUTO_SYNC_BACKOFF_MAX_MS) return AUTO_SYNC_BACKOFF_MAX_MS
            delay = (delay * 2L).coerceAtMost(AUTO_SYNC_BACKOFF_MAX_MS)
        }
        return delay.coerceAtMost(AUTO_SYNC_BACKOFF_MAX_MS)
    }
}
