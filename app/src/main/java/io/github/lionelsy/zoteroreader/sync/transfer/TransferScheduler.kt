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
    private val scheduledIdByAttachmentKey = HashMap<String, String>()
    private var queuedInteractiveCount = 0
    private var nextSequence = 0L

    fun submit(request: Request): SubmitOutcome = synchronized(lock) {
        val existing = scheduledIdByAttachmentKey[request.attachmentKey]?.let { queued[it] ?: active[it] }
        if (existing != null) {
            val promoted = request.priority.ordinal < existing.request.priority.ordinal
            if (promoted) {
                val promotedRequest = existing.request.copy(priority = request.priority)
                val updated = existing.copy(request = promotedRequest)
                if (active.containsKey(existing.request.id)) {
                    active[existing.request.id] = updated
                } else {
                    queued[existing.request.id] = updated
                    if (request.priority == TransferPriority.INTERACTIVE) queuedInteractiveCount++
                }
            }
            return@synchronized SubmitOutcome.Existing(existing.request.id, promoted)
        }
        val scheduled = Scheduled(request, nextSequence++)
        queued[request.id] = scheduled
        scheduledIdByAttachmentKey[request.attachmentKey] = request.id
        if (request.priority == TransferPriority.INTERACTIVE) queuedInteractiveCount++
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
        // Batch/prefetch slots are full and no queued interactive item can use a remaining slot,
        // so allowed() is false for every queued item: skip the O(Q) filter allocation.
        if (activeBatch >= maxBatchConcurrent && queuedInteractiveCount == 0) return@synchronized null
        val candidate = queued.values
            .filter { allowed(it.request.priority, activeInteractive, activeBatch) }
            .minWithOrNull(
                compareBy<Scheduled> { it.request.priority.ordinal }.thenBy { it.sequence }
            )
            ?: return@synchronized null
        if (candidate.request.priority == TransferPriority.INTERACTIVE) queuedInteractiveCount--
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
        val removed = active.remove(id)
        if (removed != null) removeScheduledIndex(removed)
        removed != null
    }

    fun removeQueued(id: String): Scheduled? = synchronized(lock) {
        val removed = queued.remove(id)
        if (removed != null) {
            if (removed.request.priority == TransferPriority.INTERACTIVE) queuedInteractiveCount--
            removeScheduledIndex(removed)
        }
        removed
    }

    fun removeActive(id: String): Scheduled? = synchronized(lock) {
        val removed = active.remove(id)
        if (removed != null) removeScheduledIndex(removed)
        removed
    }

    fun removeQueuedForAttachment(attachmentKey: String): List<Scheduled> = synchronized(lock) {
        val matching = queued.values.filter { it.request.attachmentKey == attachmentKey }
        matching.forEach { scheduled ->
            queued.remove(scheduled.request.id)
            if (scheduled.request.priority == TransferPriority.INTERACTIVE) queuedInteractiveCount--
            removeScheduledIndex(scheduled)
        }
        matching
    }

    fun removeQueuedForBatch(batchId: String): List<Scheduled> = synchronized(lock) {
        val matching = queued.values.filter { it.request.batchId == batchId }
        matching.forEach { scheduled ->
            queued.remove(scheduled.request.id)
            if (scheduled.request.priority == TransferPriority.INTERACTIVE) queuedInteractiveCount--
            removeScheduledIndex(scheduled)
        }
        matching
    }

    private fun removeScheduledIndex(scheduled: Scheduled) {
        val key = scheduled.request.attachmentKey
        if (scheduledIdByAttachmentKey[key] == scheduled.request.id) scheduledIdByAttachmentKey.remove(key)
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
        queuedInteractiveCount = 0
        removed.forEach { removeScheduledIndex(it) }
        removed
    }

    fun clearAll(): List<Scheduled> = synchronized(lock) {
        val removed = queued.values.toList() + active.values.toList()
        queued.clear()
        active.clear()
        queuedInteractiveCount = 0
        scheduledIdByAttachmentKey.clear()
        removed
    }
}
