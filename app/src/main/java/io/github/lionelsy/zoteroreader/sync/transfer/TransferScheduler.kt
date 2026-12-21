package io.github.lionelsy.zoteroreader.sync.transfer

/**
 * Pure-JVM FIFO/priority scheduler for PDF transfers.
 *
 * Concurrency policy: the physical download service keeps a global cap of 3 slots. Interactive
 * work may use all 3, while batch/prefetch work is capped at 2 so one slot always stays free for
 * an interactive open. The scheduler owns the explicit waiting queue (queue positions,
 * promotion and cancellation) instead of treating the download semaphore as a queue.
 *
 * Locking: all methods synchronize on one lock; the coordinator never calls back into the
 * scheduler while holding a different lock.
 */
internal class TransferScheduler(
    private val maxConcurrent: Int = 3,
    private val maxBatchConcurrent: Int = 2
) {
    data class Request(
        val id: String,
        val attachmentKey: String,
        val priority: TransferPriority,
        val kind: TransferKind,
        val batchId: String? = null
    )

    data class Scheduled(val request: Request, val sequence: Long)

    sealed interface SubmitOutcome {
        data class Added(val id: String) : SubmitOutcome
        data class Existing(val id: String, val promoted: Boolean) : SubmitOutcome
    }

    private val lock = Any()
    private val queued = LinkedHashMap<String, Scheduled>()
    private val active = LinkedHashMap<String, Scheduled>()
    private var nextSequence = 0L

    fun submit(request: Request): SubmitOutcome = synchronized(lock) {
        val existing = active.values.firstOrNull { it.request.attachmentKey == request.attachmentKey }
            ?: queued.values.firstOrNull { it.request.attachmentKey == request.attachmentKey }
        if (existing != null) {
            val promoted = request.priority.ordinal < existing.request.priority.ordinal
            if (promoted) {
                val promotedRequest = existing.request.copy(priority = request.priority)
                val updated = existing.copy(request = promotedRequest)
                if (active.containsKey(existing.request.id)) {
                    active[existing.request.id] = updated
                } else {
                    queued[existing.request.id] = updated
                }
            }
            return@synchronized SubmitOutcome.Existing(existing.request.id, promoted)
        }
        val scheduled = Scheduled(request, nextSequence++)
        queued[request.id] = scheduled
        SubmitOutcome.Added(request.id)
    }

    /**
     * Picks the next queued item allowed by the concurrency budget and moves it to the active
     * set. Returns null when the budget is full or the queue is empty.
     */
    fun startNext(): Scheduled? = synchronized(lock) {
        if (active.size >= maxConcurrent) return@synchronized null
        val activeInteractive = active.values.count { it.request.priority == TransferPriority.INTERACTIVE }
        val activeBatch = active.size - activeInteractive
        val candidate = queued.values
            .filter { allowed(it.request.priority, activeInteractive, activeBatch) }
            .minWithOrNull(
                compareBy<Scheduled> { it.request.priority.ordinal }.thenBy { it.sequence }
            )
            ?: return@synchronized null
        queued.remove(candidate.request.id)
        active[candidate.request.id] = candidate
        candidate
    }

    private fun allowed(
        priority: TransferPriority,
        activeInteractive: Int,
        activeBatch: Int
    ): Boolean {
        if (activeInteractive + activeBatch >= maxConcurrent) return false
        return when (priority) {
            TransferPriority.INTERACTIVE -> true
            TransferPriority.USER_BATCH,
            TransferPriority.PREFETCH -> activeBatch < maxBatchConcurrent
        }
    }

    fun finish(id: String): Boolean = synchronized(lock) {
        active.remove(id) != null
    }

    fun removeQueued(id: String): Scheduled? = synchronized(lock) {
        queued.remove(id)
    }

    fun removeActive(id: String): Scheduled? = synchronized(lock) {
        active.remove(id)
    }

    fun removeQueuedForAttachment(attachmentKey: String): List<Scheduled> = synchronized(lock) {
        val matching = queued.values.filter { it.request.attachmentKey == attachmentKey }
        matching.forEach { queued.remove(it.request.id) }
        matching
    }

    fun removeQueuedForBatch(batchId: String): List<Scheduled> = synchronized(lock) {
        val matching = queued.values.filter { it.request.batchId == batchId }
        matching.forEach { queued.remove(it.request.id) }
        matching
    }

    fun activeForAttachment(attachmentKey: String): List<Scheduled> = synchronized(lock) {
        active.values.filter { it.request.attachmentKey == attachmentKey }
    }

    fun activeForBatch(batchId: String): List<Scheduled> = synchronized(lock) {
        active.values.filter { it.request.batchId == batchId }
    }

    fun isQueued(id: String): Boolean = synchronized(lock) { queued.containsKey(id) }

    fun isActive(id: String): Boolean = synchronized(lock) { active.containsKey(id) }

    fun activeCount(): Int = synchronized(lock) { active.size }

    fun queuedCount(): Int = synchronized(lock) { queued.size }

    /** Queue position for every queued item, 1-based in display order (priority, then FIFO). */
    fun queuePositions(): Map<String, Int> = synchronized(lock) {
        queued.values
            .sortedWith(compareBy<Scheduled> { it.request.priority.ordinal }.thenBy { it.sequence })
            .mapIndexed { index, scheduled -> scheduled.request.id to index + 1 }
            .toMap()
    }

    fun clear(): List<Scheduled> = synchronized(lock) {
        val removed = queued.values.toList()
        queued.clear()
        removed
    }

    fun clearAll(): List<Scheduled> = synchronized(lock) {
        val removed = queued.values.toList() + active.values.toList()
        queued.clear()
        active.clear()
        removed
    }
}
