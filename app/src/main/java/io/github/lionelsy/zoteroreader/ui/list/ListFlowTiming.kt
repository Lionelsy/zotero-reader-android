package io.github.lionelsy.zoteroreader.ui.list

import io.github.lionelsy.zoteroreader.data.db.ItemListRow
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.FlowPreview
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.debounce
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.flatMapLatest
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.sample

/** Mirrors `LibraryQueryHelpers.buildLikePattern`'s 200-character cap. */
internal const val SEARCH_MAX_CHARS = 200

/** Trailing debounce for typing. Empty queries bypass it entirely (see [applySearchDebounce]). */
internal const val SEARCH_DEBOUNCE_MILLIS = 250L

/** During a sync burst the list projections collapse to at most two emissions per second. */
internal const val SYNC_LIST_SAMPLE_MILLIS = 500L

/**
 * Normalizes search input (trim + length cap), drops consecutive duplicates, then debounces.
 *
 * An empty query resolves with a 0 ms timeout: `debounceInternal` waits for the timeout even for
 * the very first element, so a fixed timeout would also delay the cold-start emission and the
 * instant "clear search" path. Note that `debounce` (not `throttleLatest`, which does not exist in
 * kotlinx-coroutines 1.9.0) is the right operator here: it must skip intermediate keystrokes.
 */
@OptIn(FlowPreview::class)
internal fun Flow<String>.applySearchDebounce(
    debounceMillis: Long = SEARCH_DEBOUNCE_MILLIS
): Flow<String> = map { query -> query.trim().take(SEARCH_MAX_CHARS) }
    .distinctUntilChanged()
    .debounce { query -> if (query.isEmpty()) 0L else debounceMillis }

/**
 * Passes values through untouched while [running] is false, and through `sample(periodMillis)`
 * while a sync is running. `sample` always emits the latest value (never a stale one), and the
 * Room flows never complete, so no terminal value is lost; when `running` flips back to false the
 * upstream is re-subscribed and re-queries immediately, restoring full fidelity.
 *
 * This only reduces emissions during bursts (batch writes, FTS/attachment-flag refresh, prefetch);
 * the cost is up to [periodMillis] of extra list refresh latency while syncing.
 */
@OptIn(ExperimentalCoroutinesApi::class, FlowPreview::class)
internal fun <T> Flow<T>.sampleWhileRunning(
    running: Flow<Boolean>,
    periodMillis: Long = SYNC_LIST_SAMPLE_MILLIS
): Flow<T> = running.flatMapLatest { isRunning ->
    if (isRunning) sample(periodMillis) else this@sampleWhileRunning
}

/**
 * Wraps a DAO list projection into an order-annotated snapshot: drop redundant identical row
 * lists (a JOINed `items` write would otherwise rebuild 10k tag rows and a new Map for nothing),
 * sample during sync bursts, then tag the guaranteed ordering.
 */
internal fun Flow<List<ItemListRow>>.asSnapshot(
    source: ListSource,
    running: Flow<Boolean>
): Flow<RowsSnapshot> = distinctUntilChanged()
    .sampleWhileRunning(running)
    .map { rows -> RowsSnapshot(rows, source.preordered) }
