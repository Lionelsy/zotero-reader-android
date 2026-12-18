package io.github.lionelsy.zoteroreader.ui.list

import androidx.compose.runtime.Composable
import androidx.compose.ui.test.assert
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.hasImeAction
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.text.input.ImeAction
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import io.github.lionelsy.zoteroreader.R
import io.github.lionelsy.zoteroreader.ZoteroOdApplication
import io.github.lionelsy.zoteroreader.data.db.ItemListRow
import io.github.lionelsy.zoteroreader.data.db.NoteSummaryRow
import io.github.lionelsy.zoteroreader.domain.ItemSortOrder
import io.github.lionelsy.zoteroreader.domain.SyncProgress
import io.github.lionelsy.zoteroreader.ui.NavigationFilter
import io.github.lionelsy.zoteroreader.ui.theme.ZoteroStudyTheme
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

/**
 * Instrumented Compose checks for the search UI of [ItemListPane], whose wording and visibility
 * depend on the active filter:
 *
 * - the field must advertise [ImeAction.Search] so the keyboard offers the search key;
 * - a searched collection names the view it is scoped to and offers the widen-to-All-Items action,
 *   while a searched All Items is already the whole library and offers nothing to widen to;
 * - a searched notes view names the notes scope;
 * - a result that matched a later author names that author on its card.
 *
 * The decisions themselves are pure and tested on the JVM (`ListOrderingTest`,
 * `CreatorNamesTest`); what needs a real composition is that the pane shows them.
 */
@RunWith(AndroidJUnit4::class)
class ItemListSearchUiTest {

    @get:Rule
    val composeRule = createComposeRule()

    private val app: ZoteroOdApplication =
        ApplicationProvider.getApplicationContext<ZoteroOdApplication>()

    private fun text(resId: Int, vararg args: Any): String = app.getString(resId, *args)

    @Test
    fun theSearchFieldAdvertisesTheSearchImeAction() {
        composeRule.setContent { ListPane(NavigationFilter.AllItems, query = "") }

        composeRule
            .onNodeWithContentDescription(text(R.string.sidebar_list_search_accessibility_items))
            .assert(hasImeAction(ImeAction.Search))
    }

    @Test
    fun aScopedSearchNamesTheViewAndOffersTheWholeLibraryAction() {
        composeRule.setContent {
            ListPane(
                filter = NavigationFilter.Collection("COLLECTION_1", "机器学习"),
                query = "attention"
            )
        }

        composeRule
            .onNodeWithText(text(R.string.sidebar_list_search_title_with_filter, "attention", "机器学习"))
            .assertIsDisplayed()
        composeRule
            .onNodeWithText(text(R.string.sidebar_list_action_search_whole_library))
            .assertIsDisplayed()
    }

    @Test
    fun aSearchInAllItemsNamesTheWholeLibraryAndOffersNothingToWidenTo() {
        composeRule.setContent { ListPane(NavigationFilter.AllItems, query = "attention") }

        composeRule
            .onNodeWithText(text(R.string.sidebar_list_search_title, "attention"))
            .assertIsDisplayed()
        composeRule
            .onNodeWithText(text(R.string.sidebar_list_action_search_whole_library))
            .assertDoesNotExist()
    }

    @Test
    fun aNotesSearchNamesTheNotesScope() {
        composeRule.setContent { ListPane(NavigationFilter.AllNotes, query = "attention") }

        composeRule
            .onNodeWithText(text(R.string.sidebar_list_search_title_notes, "attention"))
            .assertIsDisplayed()
        composeRule
            .onNodeWithContentDescription(
                text(R.string.sidebar_list_search_accessibility_notes)
            )
            .assertIsDisplayed()
        composeRule
            .onNodeWithText(text(R.string.sidebar_list_action_search_whole_library))
            .assertIsDisplayed()
    }

    @Test
    fun aMatchedHiddenAuthorIsNamedOnTheResultCard() {
        val item = ItemListRow(
            key = "ITEM_1",
            itemType = "journalArticle",
            title = "Attention is all you need",
            creatorsSummary = "Shin et al.",
            date = "2017",
            year = "2017",
            publicationTitle = "NeurIPS"
        )

        composeRule.setContent {
            ListPane(
                filter = NavigationFilter.AllItems,
                query = "Jaehoon",
                items = listOf(item),
                matchedAuthors = mapOf(item.key to "Jaehoon Lee")
            )
        }

        composeRule
            .onNodeWithText(
                text(R.string.sidebar_list_search_matched_author, "Jaehoon Lee"),
                substring = true
            )
            .assertIsDisplayed()
    }
}

/**
 * The production list pane with the given projections and inert callbacks. Search is applied as
 * the user types, so the raw [query] and the debounced [appliedQuery] are the same here.
 */
@Composable
private fun ListPane(
    filter: NavigationFilter,
    query: String,
    items: List<ItemListRow> = emptyList(),
    notes: List<NoteSummaryRow> = emptyList(),
    appliedQuery: String = query,
    matchedAuthors: Map<String, String> = emptyMap()
) {
    ZoteroStudyTheme(darkTheme = false) {
        ItemListPane(
            activeFilter = filter,
            searchQuery = query,
            sortOrder = ItemSortOrder.DATE_ADDED_DESC,
            items = items,
            notes = notes,
            selectedItemKey = null,
            manualTagsByItem = emptyMap(),
            noteCountsByItem = emptyMap(),
            syncProgress = SyncProgress(),
            prefetchState = null,
            hasZoteroConfigured = true,
            showDrawerMenuButton = false,
            showExpandSidebarButton = false,
            showSelectionIndicator = false,
            onOpenDrawerOrSidebar = {},
            onSearchQueryChange = {},
            onSortOrderChange = {},
            onSyncClick = {},
            onRetrySync = {},
            onCancelSync = {},
            onAbandonSync = null,
            onOpenSettings = {},
            onClearFilterToAll = {},
            onSearchWholeLibrary = {},
            onItemClick = {},
            onNoteClick = {},
            onCancelPrefetch = {},
            appliedSearchQuery = appliedQuery,
            searchMatchedAuthors = matchedAuthors,
            contentLoaded = true,
            syncState = null,
            syncStateLoaded = true,
            isOneDriveReady = false
        )
    }
}
