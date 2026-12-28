package io.github.lionelsy.zoteroreader.ui.list

import io.github.lionelsy.zoteroreader.data.db.ItemListRow
import io.github.lionelsy.zoteroreader.data.db.LibraryQueryHelpers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.FlowPreview
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.debounce
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.flatMapLatest
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.transform

/**
 * Upper bound for the trimmed search query in UTF-16 chars, the same limit
 * [LibraryQueryHelpers.classifySearchQuery] enforces. It is an over-limit threshold now, not a
 * truncation: queries past it reach the classifier intact and are rejected explicitly.
 */
internal const val SEARCH_MAX_CHARS = LibraryQueryHelpers.MAX_LIKE_QUERY_LENGTH

/** Trailing debounce for typing. Empty queries bypass it entirely (see [applySearchDebounce]). */
internal const val SEARCH_DEBOUNCE_MILLIS = 250L

/** During a sync burst the list projections forward at most one value per sample window. */
internal const val SYNC_LIST_SAMPLE_MILLIS = 500L

/**
 * Normalizes search input (trim only, never truncated), drops consecutive duplicates, then debounces.
 * Edits after character 200 therefore still produce a new value; length and word limits are
 * classified by `LibraryQueryHelpers.classifySearchQuery` downstream.
 *
 * An empty query resolves with a 0 ms timeout (unchanged: cold start and "clear search" are immediate).
 */
@OptIn(FlowPreview::class)
internal fun Flow<String>.applySearchDebounce(
    debounceMillis: Long = SEARCH_DEBOUNCE_MILLIS
): Flow<String> = map { query -> query.trim() }
    .distinctUntilChanged()
    .debounce { query -> if (query.isEmpty()) 0L else debounceMillis }

/**
 * Passes values through untouched while [running] is false. While a sync is running, forwards the
 * first value at once and then at most one value per [periodMillis]:
 * `transform { emit(it); delay(periodMillis) }`, with no `buffer`/`conflate` in between.
 *
 * The missing buffer is the point. Room's `CoroutinesRoom.createFlow` runs queries in a coroutine
 * tied to the flow and hands each result over through a rendezvous channel, while table
 * invalidations arrive on a conflated observer channel. A collector held in the delay leaves the
 * rendezvous channel unread: the query coroutine can compute at most one result ahead, then blocks
 * on the send, and further invalidations collapse into the conflated observer channel instead of
 * each running the query (a `sample` operator collected the upstream eagerly into a conflated
 * buffer and let every invalidation run its SQL, only to drop the result). When [running] flips
 * back to false the upstream is re-subscribed and re-queries immediately, restoring full fidelity
 * and delivering the final state.
 *
 * This only reduces upstream work during bursts (batch writes, FTS/attachment-flag refresh,
 * prefetch); the cost is up to [periodMillis] of extra list refresh latency while syncing.
 */
@OptIn(ExperimentalCoroutinesApi::class)
internal fun <T> Flow<T>.sampleWhileRunning(
    running: Flow<Boolean>,
    periodMillis: Long = SYNC_LIST_SAMPLE_MILLIS
): Flow<T> = running.flatMapLatest { isRunning ->
    if (isRunning) {
        transform { value ->
            emit(value)
            delay(periodMillis)
        }
    } else {
        this@sampleWhileRunning
    }
}

/**
 * Wraps a DAO list projection into an order-annotated snapshot: drop redundant identical row
 * lists (a JOINed `items` write would otherwise rebuild 10k tag rows and a new Map for nothing),
 * pace during sync bursts, then tag the guaranteed ordering.
 */
internal fun Flow<List<ItemListRow>>.asSnapshot(
    source: ListSource,
    running: Flow<Boolean>
): Flow<RowsSnapshot> = distinctUntilChanged()
    .sampleWhileRunning(running)
    .map { rows -> RowsSnapshot(rows, source.preordered) }
