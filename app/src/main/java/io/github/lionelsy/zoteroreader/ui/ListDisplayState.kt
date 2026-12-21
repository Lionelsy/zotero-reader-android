package io.github.lionelsy.zoteroreader.ui

import io.github.lionelsy.zoteroreader.data.db.ItemListRow
import io.github.lionelsy.zoteroreader.data.db.NoteSummaryRow
import io.github.lionelsy.zoteroreader.domain.ItemSortOrder
import io.github.lionelsy.zoteroreader.ui.list.RowsSnapshot
import io.github.lionelsy.zoteroreader.ui.list.applyOrder
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.FlowPreview
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.catch
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.flowOn
import kotlinx.coroutines.flow.onEach
import kotlinx.coroutines.flow.stateIn

/**
 * Pairs the item rows with the sort order they are shown in: the key travels with the rows, so
 * the order travels with both. Changing the sort order is another list and starts at its top.
 */
internal fun displayedItemsFor(
    key: ListQueryKey,
    snapshot: RowsSnapshot,
    order: ItemSortOrder
): DisplayedList<ItemListRow> =
    DisplayedList(key.copy(sort = order), applyOrder(snapshot, order))

/**
 * Pairs the notes rows with their key. The notes list keeps its own order whatever the user
 * picked for the item list, so its key never carries a sort order.
 */
internal fun displayedNotesFor(
    key: ListQueryKey,
    rows: List<NoteSummaryRow>
): DisplayedList<NoteSummaryRow> =
    DisplayedList(key.copy(sort = null), rows)

/**
 * The shared item-list projection. Starts with no list (null, not a placeholder key) and shares
 * only while a pane subscribes, so the anchor never sees a key that was not loaded and the query
 * does not re-run while no pane shows the list.
 */
@OptIn(ExperimentalCoroutinesApi::class, FlowPreview::class)
internal fun displayedItemsFlow(
    keyedItems: Flow<Pair<ListQueryKey, RowsSnapshot>>,
    sortOrder: Flow<ItemSortOrder>,
    scope: CoroutineScope,
    onError: (Throwable) -> Unit,
    onLoaded: () -> Unit,
    dispatcher: CoroutineDispatcher = Dispatchers.Default
): StateFlow<DisplayedList<ItemListRow>?> = combine(keyedItems, sortOrder) { (key, snapshot), order ->
    displayedItemsFor(key, snapshot, order)
}
    .flowOn(dispatcher)
    .catch<DisplayedList<ItemListRow>?> { e ->
        onError(e)
        emit(null)
    }
    .onEach { onLoaded() }
    .stateIn(scope, SharingStarted.WhileSubscribed(5_000), null)

/**
 * Remembers the picked sort order, writes every pick back to the preference and resets to the
 * default when "clear all data" wipes the library and its preferences.
 */
internal class SortOrderState(
    initial: ItemSortOrder,
    private val persist: (ItemSortOrder) -> Unit
) {
    private val _state = MutableStateFlow(initial)
    val state: StateFlow<ItemSortOrder> = _state.asStateFlow()
    internal val mutableState: MutableStateFlow<ItemSortOrder> get() = _state

    fun update(order: ItemSortOrder) {
        _state.value = order
        persist(order)
    }

    /**
     * Applies the value read from preferences once the runtime binding lands, without writing it
     * back: hydration is not a user choice and must not echo a write during startup.
     */
    fun hydrate(order: ItemSortOrder) {
        _state.value = order
    }

    fun resetForClearAll() {
        _state.value = ItemSortOrder.DATE_ADDED_DESC
    }
}
