package io.github.lionelsy.zoteroreader.ui.list

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.width
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.unit.dp
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import io.github.lionelsy.zoteroreader.R
import io.github.lionelsy.zoteroreader.ZoteroOdApplication
import io.github.lionelsy.zoteroreader.domain.ItemSortOrder
import io.github.lionelsy.zoteroreader.domain.SyncProgress
import io.github.lionelsy.zoteroreader.ui.NavigationFilter
import io.github.lionelsy.zoteroreader.ui.theme.ZoteroStudyTheme
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

/**
 * Instrumented Compose checks for the two branches that consume [offersSortChoice]:
 * the wide sort button and the compact overflow menu. `ListOrderingTest` covers the pure gate;
 * these tests prove the top bar really hides the entry for **Recently read** without a search and
 * brings it back with one. A real composition is required, so this cannot run as a JVM unit test.
 */
@RunWith(AndroidJUnit4::class)
class ItemListSortEntryTest {

    @get:Rule
    val composeRule = createComposeRule()

    private val app: ZoteroOdApplication =
        ApplicationProvider.getApplicationContext<ZoteroOdApplication>()

    private fun text(resId: Int): String = app.getString(resId)

    private fun sortMenuTitle(order: ItemSortOrder): String =
        app.getString(R.string.sidebar_list_sort_menu_title, order.label(app.strings))

    @Test
    fun recentlyReadWithoutSearchHidesTheWideSortButton() {
        composeRule.setContent { ListPane(NavigationFilter.RecentlyRead, query = "", compact = false) }

        composeRule.onNodeWithContentDescription(text(R.string.sidebar_list_action_sort))
            .assertDoesNotExist()
        composeRule.onNodeWithContentDescription(text(R.string.sidebar_list_action_settings))
            .assertIsDisplayed()
    }

    @Test
    fun recentlyReadWithSearchShowsTheWideSortButton() {
        composeRule.setContent {
            ListPane(NavigationFilter.RecentlyRead, query = "attention", compact = false)
        }

        composeRule.onNodeWithContentDescription(text(R.string.sidebar_list_action_sort))
            .assertIsDisplayed()
    }

    @Test
    fun allItemsShowsTheWideSortButton() {
        composeRule.setContent { ListPane(NavigationFilter.AllItems, query = "", compact = false) }

        composeRule.onNodeWithContentDescription(text(R.string.sidebar_list_action_sort))
            .assertIsDisplayed()
    }

    @Test
    fun recentlyReadWithoutSearchFoldsOnlySettingsIntoTheCompactOverflow() {
        composeRule.setContent { ListPane(NavigationFilter.RecentlyRead, query = "", compact = true) }

        composeRule.onNodeWithContentDescription(text(R.string.sidebar_list_action_settings_compact))
            .assertIsDisplayed()
            .performClick()

        composeRule.onNodeWithText(sortMenuTitle(ItemSortOrder.DATE_ADDED_DESC))
            .assertDoesNotExist()
    }

    @Test
    fun allItemsCompactOverflowKeepsTheSortEntries() {
        composeRule.setContent { ListPane(NavigationFilter.AllItems, query = "", compact = true) }

        composeRule.onNodeWithContentDescription(text(R.string.sidebar_list_action_sort_and_settings))
            .assertIsDisplayed()
            .performClick()

        composeRule.onNodeWithText(sortMenuTitle(ItemSortOrder.DATE_ADDED_DESC))
            .assertIsDisplayed()
    }
}

/**
 * The production list pane with empty projections and inert callbacks. `compact` reproduces the
 * narrow top bar (`maxWidth < 360dp` plus a drawer button), which is where the sort entry moves
 * into the overflow menu.
 */
@Composable
private fun ListPane(filter: NavigationFilter, query: String, compact: Boolean) {
    val pane: @Composable () -> Unit = {
        ItemListPane(
            activeFilter = filter,
            searchQuery = query,
            sortOrder = ItemSortOrder.DATE_ADDED_DESC,
            items = emptyList(),
            notes = emptyList(),
            selectedItemKey = null,
            manualTagsByItem = emptyMap(),
            noteCountsByItem = emptyMap(),
            syncProgress = SyncProgress(),
            prefetchState = null,
            hasZoteroConfigured = false,
            showDrawerMenuButton = compact,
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
            contentLoaded = true,
            syncState = null,
            syncStateLoaded = true,
            isOneDriveReady = false
        )
    }
    ZoteroStudyTheme(darkTheme = false) {
        if (compact) {
            Box(modifier = Modifier.width(320.dp)) { pane() }
        } else {
            pane()
        }
    }
}
