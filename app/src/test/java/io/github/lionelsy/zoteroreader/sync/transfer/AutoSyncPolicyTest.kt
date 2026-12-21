package io.github.lionelsy.zoteroreader.sync.transfer

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class AutoSyncPolicyTest {

    private val hour = 60L * 60L * 1_000L

    private fun input(
        autoSyncEnabled: Boolean = true,
        hasZoteroApiKey: Boolean = true,
        lastSyncTimestamp: Long = 1_000 * hour,
        libraryVersion: Long = 7L,
        lastSyncFailureWasFullRefetch: Boolean = false,
        lastAttemptAt: Long = 0L,
        failureStreak: Int = 0,
        nowMillis: Long = 1_006 * hour,
        maintenanceActive: Boolean = false,
        syncRunning: Boolean = false
    ) = AutoSyncInput(
        autoSyncEnabled = autoSyncEnabled,
        hasZoteroApiKey = hasZoteroApiKey,
        lastSyncTimestamp = lastSyncTimestamp,
        libraryVersion = libraryVersion,
        lastSyncFailureWasFullRefetch = lastSyncFailureWasFullRefetch,
        lastAttemptAt = lastAttemptAt,
        failureStreak = failureStreak,
        nowMillis = nowMillis,
        maintenanceActive = maintenanceActive,
        syncRunning = syncRunning
    )

    @Test
    fun runsOnlyWhenEnabledKeyedNeverSyncedFullPendingAndSixHoursHavePassed() {
        assertEquals(AutoSyncDecision.SKIP_DISABLED, AutoSyncPolicy.evaluate(input(autoSyncEnabled = false)))
        assertEquals(AutoSyncDecision.SKIP_NO_API_KEY, AutoSyncPolicy.evaluate(input(hasZoteroApiKey = false)))
        assertEquals(
            AutoSyncDecision.SKIP_NEVER_SYNCED,
            AutoSyncPolicy.evaluate(input(lastSyncTimestamp = 0L))
        )
        assertEquals(
            AutoSyncDecision.SKIP_NEVER_SYNCED,
            AutoSyncPolicy.evaluate(input(libraryVersion = 0L))
        )
        assertEquals(
            AutoSyncDecision.SKIP_FULL_PENDING,
            AutoSyncPolicy.evaluate(input(lastSyncFailureWasFullRefetch = true))
        )
        assertEquals(AutoSyncDecision.SKIP_MAINTENANCE, AutoSyncPolicy.evaluate(input(maintenanceActive = true)))
        assertEquals(AutoSyncDecision.SKIP_RUNNING, AutoSyncPolicy.evaluate(input(syncRunning = true)))
        assertEquals(AutoSyncDecision.RUN, AutoSyncPolicy.evaluate(input()))
    }

    @Test
    fun intervalBoundaryIsExactlySixHours() {
        val base = 1_000 * hour
        assertEquals(
            AutoSyncDecision.SKIP_NOT_DUE,
            AutoSyncPolicy.evaluate(input(lastSyncTimestamp = base, nowMillis = base + 6 * hour - 1))
        )
        assertEquals(
            AutoSyncDecision.RUN,
            AutoSyncPolicy.evaluate(input(lastSyncTimestamp = base, nowMillis = base + 6 * hour))
        )
    }

    @Test
    fun clockSkewInThePastOrAttemptTimeIsRefused() {
        val base = 1_000 * hour
        assertEquals(
            AutoSyncDecision.SKIP_CLOCK_SKEW,
            AutoSyncPolicy.evaluate(input(lastSyncTimestamp = base, nowMillis = base - 1))
        )
        assertEquals(
            AutoSyncDecision.SKIP_CLOCK_SKEW,
            AutoSyncPolicy.evaluate(
                input(lastSyncTimestamp = base, lastAttemptAt = base + 7 * hour, nowMillis = base + 6 * hour)
            )
        )
    }

    @Test
    fun failureStreakUsesThirtyMinuteExponentialBackoffCappedAtTwentyFourHours() {
        assertEquals(0L, AutoSyncPolicy.backoffMillis(0))
        assertEquals(30 * 60_000L, AutoSyncPolicy.backoffMillis(1))
        assertEquals(60 * 60_000L, AutoSyncPolicy.backoffMillis(2))
        assertEquals(2 * hour, AutoSyncPolicy.backoffMillis(3))
        assertEquals(24 * hour, AutoSyncPolicy.backoffMillis(32))
        assertEquals(0L, AutoSyncPolicy.backoffMillis(-3))

        val base = 1_000 * hour
        val failed = input(
            lastSyncTimestamp = base,
            lastAttemptAt = base + 6 * hour,
            failureStreak = 1,
            nowMillis = base + 6 * hour + 30 * 60_000L - 1
        )
        assertEquals(AutoSyncDecision.SKIP_BACKOFF, AutoSyncPolicy.evaluate(failed))
        assertEquals(
            AutoSyncDecision.RUN,
            AutoSyncPolicy.evaluate(failed.copy(nowMillis = base + 6 * hour + 30 * 60_000L))
        )
        assertEquals(
            AutoSyncDecision.SKIP_BACKOFF,
            AutoSyncPolicy.evaluate(failed.copy(failureStreak = 8, lastAttemptAt = 0L, nowMillis = base + 6 * hour + 1))
        )
    }

    @Test
    fun constantsPinDecisionA() {
        assertEquals(6 * hour, AUTO_SYNC_INTERVAL_MS)
        assertTrue(AUTO_SYNC_BACKOFF_BASE_MS < AUTO_SYNC_BACKOFF_MAX_MS)
    }
}
