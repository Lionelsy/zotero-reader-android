package io.github.lionelsy.zoteroreader.ui

import androidx.compose.runtime.saveable.Saver
import io.github.lionelsy.zoteroreader.R
import io.github.lionelsy.zoteroreader.data.db.CollectionEntity
import io.github.lionelsy.zoteroreader.data.db.ItemCoreDetails
import io.github.lionelsy.zoteroreader.data.db.NoteEntity
import io.github.lionelsy.zoteroreader.data.db.NoteSummaryRow
import io.github.lionelsy.zoteroreader.domain.AppStrings
import io.github.lionelsy.zoteroreader.domain.ItemSortOrder

sealed interface NavigationFilter {
    data object AllItems : NavigationFilter
    data object Unread : NavigationFilter
    data object RecentlyRead : NavigationFilter
    data object CachedOffline : NavigationFilter
    data object AllNotes : NavigationFilter
    data class Collection(val collectionKey: String, val collectionName: String) : NavigationFilter
    data class Tag(val tag: String) : NavigationFilter

    fun displayTitle(strings: AppStrings): String = when (this) {
        AllItems -> strings[R.string.viewmodel_navigation_all_items]
        Unread -> strings[R.string.viewmodel_navigation_unread]
        RecentlyRead -> strings[R.string.viewmodel_navigation_recently_read]
        CachedOffline -> strings[R.string.viewmodel_navigation_cached_offline]
        AllNotes -> strings[R.string.viewmodel_navigation_all_notes]
        is Collection -> collectionName
        is Tag -> "#$tag"
    }
}

/** Where a list view was picked; the rule for the search term depends on it. */
internal enum class FilterSelectionOrigin {
    /** A view in the sidebar: the term stays, to apply to the view selected next. */
    SIDEBAR,

    /** A collection or tag chip on the detail pane: the term goes with the jump. */
    DETAIL_PANE_CHIP
}

/**
 * What the list pane is showing or is about to show: the view that backs the list, the search
 * term as typed into the box, and the item selected in the detail pane.
 *
 * Only the typed term is held here: the applied one is derived from it (`appliedSearchQuery`), so
 * there is a single term to change when the list moves to another view.
 */
internal data class ListSelection(
    val filter: NavigationFilter,
    val searchQuery: String,
    val selectedItemKey: String?
)

/**
 * Pure, so both rules are unit-tested.
 *
 * A jump from the detail pane's collection or tag chips starts the tapped list with no search
 * term. The list applies any non-empty applied term (`resolveListSource` returns
 * [ListSource.SEARCH], narrowed to the view when [isSearchScopedToView]), so a jump that kept the
 * term showed a search of the tapped collection or tag instead of its whole list. Clearing the
 * typed term is enough for both search values: the applied one follows it, and an empty term
 * skips the debounce (`applySearchDebounce`), so a term still waiting to be applied cannot arrive
 * after the jump.
 *
 * A sidebar view switch keeps the term: it is meant to apply to the view selected next. Both
 * kinds of selection drop the selected item, which only makes sense while it is in the list beside
 * it; a sidebar switch to the view already shown is the same list and keeps everything.
 */
internal fun ListSelection.afterSelectingFilter(
    filter: NavigationFilter,
    origin: FilterSelectionOrigin
): ListSelection = when (origin) {
    FilterSelectionOrigin.DETAIL_PANE_CHIP ->
        copy(filter = filter, searchQuery = "", selectedItemKey = null)

    FilterSelectionOrigin.SIDEBAR ->
        if (this.filter == filter) this else copy(filter = filter, selectedItemKey = null)
}

/**
 * What a list was loaded for: the filter, the applied search and, for a list that follows the
 * sort order, that order. Another one of these is another list (another collection, tag or
 * built-in view, another search term, or the same selection in another order), and another list
 * starts at its top.
 *
 * [sort] is null for a list that is shown in its own order whatever the user picked (the notes
 * list): the sort order cannot be changed while that list is on screen, and were it to change,
 * there would be nothing in that list to start at the top of.
 */
data class ListQueryKey(
    val filter: NavigationFilter,
    val query: String,
    val sort: ItemSortOrder? = null
)

/**
 * List rows together with the [ListQueryKey] they were loaded for, in one value. The key must not
 * travel beside the rows in a second flow: the list is scrolled to the top when the key changes,
 * and a key that arrives before its rows would scroll against the previous rows, after which the
 * list follows its previous first item to wherever that item sits in the new list.
 */
data class DisplayedList<out T>(val key: ListQueryKey, val rows: List<T>)

/**
 * Pure, so the rule is unit-tested. Remembers which list a scroll position belongs to.
 *
 * [accept] is true exactly when [key] is another list than the remembered one. The first key is
 * only remembered, never a change: a composition that is created or recreated showing the same
 * list (cold start, rotation, a fold, a layout swap, a pane that comes back) keeps its restored
 * or current scroll position. A restored anchor carries the [initialKey] saved with the scroll
 * position, so the first list shown after restoration is only a change when its key differs.
 */
internal class ListScrollAnchor(initialKey: ListQueryKey? = null) {
    private var key: ListQueryKey? = initialKey

    /** The list key a saved anchor carries, if any. */
    internal fun savedKey(): ListQueryKey? = key

    /** Remembers [key]; returns whether it is a different list than the one remembered before. */
    fun accept(key: ListQueryKey): Boolean {
        val previous = this.key
        this.key = key
        return previous != null && previous != key
    }
}

internal fun encodeListQueryKey(key: ListQueryKey): List<String> {
    val (kind, arg1, arg2) = when (val filter = key.filter) {
        NavigationFilter.AllItems -> Triple("all_items", "", "")
        NavigationFilter.Unread -> Triple("unread", "", "")
        NavigationFilter.RecentlyRead -> Triple("recently_read", "", "")
        NavigationFilter.CachedOffline -> Triple("cached_offline", "", "")
        NavigationFilter.AllNotes -> Triple("all_notes", "", "")
        is NavigationFilter.Collection ->
            Triple("collection", filter.collectionKey, filter.collectionName)
        is NavigationFilter.Tag -> Triple("tag", filter.tag, "")
    }
    return listOf("1", kind, arg1, arg2, key.query, key.sort?.name.orEmpty())
}

internal fun decodeListQueryKey(encoded: List<String>): ListQueryKey? {
    if (encoded.size != 6 || encoded[0] != "1") return null
    val filter = when (encoded[1]) {
        "all_items" -> NavigationFilter.AllItems
        "unread" -> NavigationFilter.Unread
        "recently_read" -> NavigationFilter.RecentlyRead
        "cached_offline" -> NavigationFilter.CachedOffline
        "all_notes" -> NavigationFilter.AllNotes
        "collection" -> NavigationFilter.Collection(encoded[2], encoded[3])
        "tag" -> NavigationFilter.Tag(encoded[2])
        else -> return null
    }
    val sortToken = encoded[5]
    val sort = if (sortToken.isEmpty()) {
        null
    } else {
        ItemSortOrder.entries.firstOrNull { it.name == sortToken } ?: return null
    }
    return ListQueryKey(filter, encoded[4], sort)
}

internal val ListScrollAnchorSaver: Saver<ListScrollAnchor, List<String>> = Saver(
    save = { anchor -> anchor.savedKey()?.let(::encodeListQueryKey).orEmpty() },
    restore = { saved ->
        ListScrollAnchor(saved.takeIf { it.isNotEmpty() }?.let(::decodeListQueryKey))
    }
)

data class SidebarCounts(
    val allItems: Int = 0,
    val unread: Int = 0,
    val recentlyRead: Int = 0,
    val cached: Int = 0,
    val allNotes: Int = 0
)

data class CollectionTreeNode(
    val collection: CollectionEntity,
    val directItemCount: Int,
    val recursiveItemCount: Int,
    val depth: Int,
    val hasChildren: Boolean,
    val isExpanded: Boolean
)

data class NoteViewerTarget(
    val note: NoteEntity,
    val parentItemTitle: String?
)

/**
 * CursorWindow-safe detail aggregate combining lightweight [ItemCoreDetails] (without full
 * note blobs) and [NoteSummaryRow] previews; full HTML note bodies are fetched on demand
 * via [MainViewModel.loadNoteSafely].
 */
data class ItemDetailsState(
    val core: ItemCoreDetails,
    val noteSummaries: List<NoteSummaryRow>
)
