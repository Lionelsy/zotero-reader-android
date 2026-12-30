package io.github.lionelsy.zoteroreader.data.onedrive

import java.io.IOException

/**
 * Shared cooldown for Microsoft Graph 429/503 answers, owned by one [OneDriveFileManager]
 * instance (never a `companion object`: each fresh test manager is isolated; the production
 * manager shares one deadline across all metadata lookups and content downloads).
 * On [clock] (monotonic ms): idle -> [Permit.Proceed]; `Retry-After <= maxWaitSeconds` ->
 * [Permit.Wait] until the shared deadline (only moves forward); `Retry-After > maxWaitSeconds`
 * records the true server deadline (never truncated to the cap), every request inside it gets
 * [Permit.FastFail] with no request/wait, and a later short registration keeps the long mode;
 * `now >= deadlineMs` releases exactly at the deadline. [check] is a pure read: FastFail never
 * re-registers, shrinks or extends the deadline.
 */
internal class OneDriveThrottleGate(
    private val clock: () -> Long = { System.nanoTime() / 1_000_000L },
    private val defaultWaitSeconds: Long = OneDriveFileManager.DEFAULT_THROTTLE_WAIT_SECONDS
) {
    sealed interface Permit {
        /** No active cooldown: the request may be sent now. */
        data object Proceed : Permit
        /** Active cooldown: wait this many milliseconds, then check again. */
        data class Wait(val remainingMillis: Long) : Permit
        /** Long (> cap) cooldown window: fail fast with no request and no waiting. */
        data class FastFail(val remainingSeconds: Long) : Permit
    }
    data class ThrottleOutcome(
        /** How long this entry waits before replaying; `null` when it must not replay. */
        val ownWaitMillis: Long?,
        /** Whether the active window is a long (> cap) cooldown later entries fast-fail in. */
        val longCooldown: Boolean
    )
    private val lock = Any()
    /** Shared deadline on [clock]; `null` = idle. Never moves backwards while active. */
    private var deadlineMs: Long? = null
    /** True while [deadlineMs] was opened by a `Retry-After` above the cap. */
    private var longCooldown: Boolean = false

    /** Records one real Graph 429/503 answer; advances the shared deadline forward only. */
    fun recordThrottle(retryAfterSeconds: Long?, maxWaitSeconds: Long): ThrottleOutcome {
        val requestedSeconds = (retryAfterSeconds ?: defaultWaitSeconds).coerceAtLeast(1L)
        val capSeconds = maxWaitSeconds.coerceAtLeast(1L)
        val requestedIsLong = requestedSeconds > capSeconds
        synchronized(lock) {
            val nowMs = clock()
            val durationMs = saturatingSecondsToMillis(requestedSeconds)
            val endMs = saturatingAddMillis(nowMs, durationMs)
            val current = deadlineMs
            val previousDeadline = if (current != null && current > nowMs) current else null
            val nextDeadline = if (previousDeadline != null) maxOf(previousDeadline, endMs) else endMs
            val nextLong = requestedIsLong || (previousDeadline != null && longCooldown)
            deadlineMs = nextDeadline
            longCooldown = nextLong
            return if (requestedIsLong) {
                // Over the cap: this entry does not wait; the true server deadline is remembered so
                // later entries fail fast instead of sending inside the server's window.
                ThrottleOutcome(ownWaitMillis = null, longCooldown = true)
            } else {
                ThrottleOutcome(
                    ownWaitMillis = (nextDeadline - nowMs).coerceAtLeast(0L),
                    longCooldown = nextLong
                )
            }
        }
    }
    /** Classifies a new request at [nowMs]; pure read, never mutates the gate. */
    fun check(nowMs: Long = clock()): Permit {
        val deadline: Long
        val isLong: Boolean
        synchronized(lock) {
            val current = deadlineMs
            if (current == null || nowMs >= current) return Permit.Proceed
            deadline = current
            isLong = longCooldown
        }
        val remainingMs = deadline - nowMs
        return if (isLong) Permit.FastFail(ceilSeconds(remainingMs)) else Permit.Wait(remainingMs)
    }
    /** Milliseconds left on the shared deadline at [nowMs]; 0 when idle or expired. */
    fun remainingMillis(nowMs: Long = clock()): Long {
        val current = synchronized(lock) { deadlineMs } ?: return 0L
        return if (current > nowMs) current - nowMs else 0L
    }
    fun isCoolingDown(nowMs: Long = clock()): Boolean = remainingMillis(nowMs) > 0L
    private companion object {
        fun ceilSeconds(remainingMs: Long): Long =
            remainingMs / 1_000L + if (remainingMs % 1_000L == 0L) 0L else 1L
    }
}
/**
 * Local fast-fail for a Graph request refused by the shared gate inside a long (> cap) cooldown.
 * Deliberately not a [GraphDownloadHttpException]: terminal for
 * [OneDriveFileManager.transientDownloadRetryDelayMs], re-thrown by the whole-file retry loop
 * without calling `recordThrottle` again, and mapped to the existing throttled download string.
 */
internal class GraphThrottleCooldownException(
    val remainingSeconds: Long
) : IOException("OneDrive Graph cooldown active (${remainingSeconds}s remaining)")
/** `seconds * 1000` without overflowing Long; a saturated value stays positive. */
private fun saturatingSecondsToMillis(seconds: Long): Long =
    seconds.coerceAtMost(Long.MAX_VALUE / 1_000L) * 1_000L
/** `base + delta` clamped to [Long.MAX_VALUE] instead of wrapping negative. */
private fun saturatingAddMillis(base: Long, delta: Long): Long =
    if (delta > 0L && base > Long.MAX_VALUE - delta) Long.MAX_VALUE else base + delta
