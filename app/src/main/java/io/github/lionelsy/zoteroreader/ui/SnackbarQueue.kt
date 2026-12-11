package io.github.lionelsy.zoteroreader.ui

import java.util.concurrent.atomic.AtomicLong
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.update

/** A message in the queue, with the identity the screen reports back once it is done with it. */
data class QueuedSnackbar(val id: Long, val snackbar: UiSnackbar)

/**
 * The messages waiting to be shown, owned by the ViewModel so that they outlive the Activity.
 *
 * A message leaves the queue only when the screen reports that it was shown to its end (timed out,
 * dismissed, or its action was tapped). Cancelling the screen's observer, which is what an Activity
 * recreation does, leaves the queue as it was: the message that was on screen is still first and is
 * shown again. Messages that arrive while nobody observes simply wait.
 *
 * - Only the first message is shown, one at a time.
 * - A message equal to the last one waiting is not queued again.
 * - Past [capacity] messages, the oldest transient ones (not persistent, no action) are dropped.
 *   Persistent and must-read messages are never dropped, so the queue can exceed [capacity] when
 *   it holds nothing else.
 * - A [UiSnackbar.mustRead] message goes ahead of every other waiting message that is not itself
 *   must-read, and replaces a persistent message that is on screen (which then comes back after
 *   it): a report must not wait for someone to dismiss something else.
 *
 * Pure Kotlin, safe to call from any thread.
 */
class SnackbarQueue(private val capacity: Int = DEFAULT_CAPACITY) {
    private val ids = AtomicLong()
    private val _entries = MutableStateFlow<List<QueuedSnackbar>>(emptyList())

    /** Everything waiting, first one first. */
    val entries: StateFlow<List<QueuedSnackbar>> = _entries.asStateFlow()

    /** The message that should be on screen now, or null. Replays the latest value to a new observer. */
    val current: Flow<QueuedSnackbar?> = _entries.map { it.firstOrNull() }.distinctUntilChanged()

    fun enqueue(snackbar: UiSnackbar) {
        val entry = QueuedSnackbar(ids.incrementAndGet(), snackbar)
        _entries.update { list -> trim(insert(list, entry)) ?: list }
    }

    /** The screen finished showing [id]. Unknown ids (already removed) are ignored. */
    fun onShown(id: Long) {
        _entries.update { list -> if (list.any { it.id == id }) list.filterNot { it.id == id } else list }
    }

    /**
     * Withdraws every message tagged with [topic], also the one on screen: it said something that
     * has stopped being true.
     */
    fun removeTopic(topic: String) {
        _entries.update { list -> if (list.any { it.snackbar.topic == topic }) list.filterNot { it.snackbar.topic == topic } else list }
    }

    private fun insert(list: List<QueuedSnackbar>, entry: QueuedSnackbar): List<QueuedSnackbar>? {
        val last = list.lastOrNull()
        if (last != null && last.snackbar.sameAs(entry.snackbar)) return null
        val head = list.firstOrNull()
        val index = when {
            !entry.snackbar.mustRead -> list.size
            head != null && head.snackbar.persistent && !head.snackbar.mustRead -> 0
            else -> {
                var i = 1.coerceAtMost(list.size)
                while (i < list.size && list[i].snackbar.mustRead) i++
                i
            }
        }
        return list.toMutableList().apply { add(index, entry) }
    }

    private fun trim(list: List<QueuedSnackbar>?): List<QueuedSnackbar>? {
        if (list == null) return null
        val result = list.toMutableList()
        while (result.size > capacity) {
            // Never the first one: it may be on screen.
            val victim = (1 until result.size).firstOrNull { result[it].snackbar.isTransient() } ?: break
            result.removeAt(victim)
        }
        return result
    }

    private fun UiSnackbar.isTransient() = !persistent && !mustRead && actionLabel == null

    private fun UiSnackbar.sameAs(other: UiSnackbar) =
        message == other.message &&
            actionLabel == other.actionLabel &&
            persistent == other.persistent &&
            mustRead == other.mustRead

    companion object {
        const val DEFAULT_CAPACITY = 16
    }
}
