package io.github.lionelsy.zoteroreader.sync

/**
 * Application-wide admission gate between long-running shared work (sync, PDF transfers) and
 * exclusive maintenance (clear all, cache wipe, account switch, configuration restore).
 *
 * An exclusive lease is granted immediately even while shared leases are still open: maintenance
 * must be able to stop those owners and wait for them, so refusing the exclusive lease until the
 * shared count reaches zero would deadlock the stop phase. From the instant the exclusive lease is
 * held, every new shared request is refused; existing shared leases keep running only until the
 * maintenance owner cancels and joins them.
 *
 * Lock order (callers must keep it):
 * `MaintenanceGate lease -> ClearAllDataController/ClearAllWriters -> SyncController.lock ->
 *  ZoteroSyncRepository.syncMutex / MainViewModel.withSyncLock -> file/queue locks`.
 */
class MaintenanceGate {

    interface Lease : AutoCloseable {
        override fun close()
    }

    private val lock = Any()
    private var exclusiveHeld = false
    private var sharedCount = 0

    val isExclusiveHeld: Boolean
        get() = synchronized(lock) { exclusiveHeld }

    val activeSharedCount: Int
        get() = synchronized(lock) { sharedCount }

    /**
     * Admits one shared owner unless maintenance is active. The returned lease must be closed in a
     * `finally` block; closing twice is harmless.
     */
    fun tryAcquireShared(): Lease? {
        synchronized(lock) {
            if (exclusiveHeld) return null
            sharedCount++
        }
        val closed = java.util.concurrent.atomic.AtomicBoolean(false)
        return object : Lease {
            override fun close() {
                if (!closed.compareAndSet(false, true)) return
                synchronized(lock) {
                    if (sharedCount > 0) sharedCount--
                }
            }
        }
    }

    /**
     * Enters maintenance. Only one exclusive lease may be held at a time; a second request
     * (including a re-entrant clear-all request) returns null so callers can report busy instead
     * of waiting or deadlocking.
     */
    fun tryAcquireExclusive(): Lease? {
        synchronized(lock) {
            if (exclusiveHeld) return null
            exclusiveHeld = true
        }
        val closed = java.util.concurrent.atomic.AtomicBoolean(false)
        return object : Lease {
            override fun close() {
                if (!closed.compareAndSet(false, true)) return
                synchronized(lock) { exclusiveHeld = false }
            }
        }
    }
}
