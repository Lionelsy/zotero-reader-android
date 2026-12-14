package io.github.lionelsy.zoteroreader.ui.list

import androidx.compose.foundation.layout.width
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.getOrNull
import androidx.compose.ui.test.SemanticsNodeInteraction
import androidx.compose.ui.test.assertHeightIsAtLeast
import androidx.compose.ui.test.assertIsNotSelected
import androidx.compose.ui.test.assertIsSelected
import androidx.compose.ui.test.assertWidthIsAtLeast
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onAllNodesWithContentDescription
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.text.TextLayoutResult
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.dp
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
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

/**
 * Instrumented checks for the selection state the list pane exposes to TalkBack.
 *
 * In a two- or three-pane layout the highlighted paper card used to be a background tint and a
 * 3dp bar with no matching semantics. The state belongs there only: a list that highlights
 * nothing (the single-pane phone list, the All-Notes list) must not carry it at all, or TalkBack
 * reads "not selected" for every row. These tests render the real pane and ask the merged card
 * nodes what they report, plus the 48dp minimum of the top-bar actions that were 40dp.
 */
@RunWith(AndroidJUnit4::class)
class ListAccessibilityUiTest {

    @get:Rule
    val composeRule = createComposeRule()

    private val app: ZoteroOdApplication =
        ApplicationProvider.getApplicationContext<ZoteroOdApplication>()

    private fun text(resId: Int): String = app.getString(resId)

    @Test
    fun theSelectedPaperCardIsSelectedAndTheOtherIsNot() {
        composeRule.setContent {
            ListPane(
                items = listOf(
                    item(key = "ITEM_1", title = "Attention is all you need"),
                    item(key = "ITEM_2", title = "Deep residual learning")
                ),
                selectedItemKey = "ITEM_1",
                showSelectionIndicator = true
            )
        }

        composeRule.onNodeWithText("Attention is all you need").assertIsSelected()
        composeRule.onNodeWithText("Deep residual learning").assertIsNotSelected()
    }

    @Test
    fun aSinglePanePaperCardReportsNoSelectionStateAndStillOpens() {
        var opened: ItemListRow? = null
        composeRule.setContent {
            ListPane(
                items = listOf(
                    item(key = "ITEM_1", title = "Attention is all you need"),
                    item(key = "ITEM_2", title = "Deep residual learning")
                ),
                // A single-pane phone has no selection indicator, not even for the item it last
                // opened; the host may still pass that key.
                selectedItemKey = "ITEM_1",
                onItemClick = { opened = it }
            )
        }

        composeRule.onNodeWithText("Attention is all you need").assertReportsNoSelectionState()
        composeRule.onNodeWithText("Deep residual learning").assertReportsNoSelectionState()

        composeRule.onNodeWithText("Deep residual learning").performClick()
        assertEquals("Deep residual learning", opened?.title)
    }

    @Test
    fun aNoteCardReportsNoSelectionStateAndStillOpens() {
        var opened: NoteSummaryRow? = null
        composeRule.setContent {
            ListPane(
                activeFilter = NavigationFilter.AllNotes,
                notes = listOf(
                    NoteSummaryRow(key = "NOTE_1", title = "Reading notes"),
                    NoteSummaryRow(key = "NOTE_2", title = "Meeting notes")
                ),
                onNoteClick = { opened = it }
            )
        }

        composeRule.onNodeWithText("Reading notes").assertReportsNoSelectionState()
        composeRule.onNodeWithText("Meeting notes").assertReportsNoSelectionState()

        composeRule.onNodeWithText("Meeting notes").performClick()
        assertEquals("NOTE_2", opened?.key)
    }

    @Test
    fun theExpandSidebarActionClearsTheMinimumTouchTarget() {
        composeRule.setContent { ListPane(showExpandSidebarButton = true) }

        composeRule
            .onNodeWithContentDescription(text(R.string.sidebar_list_action_expand_sidebar))
            .assertWidthIsAtLeast(48.dp)
            .assertHeightIsAtLeast(48.dp)
    }

    @Test
    fun theSettingsActionClearsTheMinimumTouchTarget() {
        composeRule.setContent { ListPane() }

        composeRule
            .onNodeWithContentDescription(text(R.string.sidebar_list_action_settings))
            .assertWidthIsAtLeast(48.dp)
            .assertHeightIsAtLeast(48.dp)
    }

    @Test
    fun theSyncActionClearsTheMinimumTouchTarget() {
        composeRule.setContent { ListPane() }

        composeRule
            .onNodeWithContentDescription(text(R.string.sidebar_list_action_sync))
            .assertWidthIsAtLeast(48.dp)
            .assertHeightIsAtLeast(48.dp)
    }

    @Test
    fun theFoldedSyncAndOverflowActionsClearTheMinimumTouchTarget() {
        // Under 360dp, with a menu or an expand button, sort and settings share one action.
        composeRule.setContent {
            ListPane(showExpandSidebarButton = true, modifier = Modifier.width(340.dp))
        }

        val overflow = listOf(
            R.string.sidebar_list_action_sort_and_settings,
            R.string.sidebar_list_action_settings_compact
        ).map(::text).first {
            composeRule.onAllNodesWithContentDescription(it).fetchSemanticsNodes().isNotEmpty()
        }
        for (description in listOf(text(R.string.sidebar_list_action_sync_compact), overflow)) {
            composeRule
                .onNodeWithContentDescription(description)
                .assertWidthIsAtLeast(48.dp)
                .assertHeightIsAtLeast(48.dp)
        }
    }

    @Test
    fun theSearchHintIsNotTruncatedAtTwoHundredPercentText() {
        // 348dp is the three-pane list width and 200% the largest text scale the release checklist
        // covers; the hint used to be ellipsized there.
        composeRule.setContent {
            val density = LocalDensity.current
            CompositionLocalProvider(
                LocalDensity provides Density(density.density, fontScale = 2f)
            ) {
                ListPane(
                    items = listOf(item("ITEM_1", "Attention is all you need")),
                    showExpandSidebarButton = true,
                    modifier = Modifier.width(348.dp)
                )
            }
        }

        val layouts = mutableListOf<TextLayoutResult>()
        composeRule
            .onNodeWithText(text(R.string.sidebar_list_search_hint_items), useUnmergedTree = true)
            .fetchSemanticsNode()
            .config[SemanticsActions.GetTextLayoutResult]
            .action
            ?.invoke(layouts)

        assertTrue("the hint node exposed no text layout", layouts.isNotEmpty())
        assertFalse(
            "the search hint is clipped or ellipsized at 200% text",
            layouts.first().hasVisualOverflow
        )
    }
}

private fun item(key: String, title: String): ItemListRow = ItemListRow(
    key = key,
    itemType = "journalArticle",
    title = title,
    creatorsSummary = "Shin et al.",
    date = "2017",
    year = "2017",
    publicationTitle = "NeurIPS"
)

/**
 * TalkBack reads "not selected" for any node that carries the state, even as `false`, so a list
 * that has no selection must not carry it at all.
 */
private fun SemanticsNodeInteraction.assertReportsNoSelectionState() {
    val state = fetchSemanticsNode().config.getOrNull(SemanticsProperties.Selected)
    assertNull("the node carries a selection state", state)
}

/** The production list pane with inert callbacks; each test varies only what it asks about. */
@Composable
private fun ListPane(
    items: List<ItemListRow> = emptyList(),
    notes: List<NoteSummaryRow> = emptyList(),
    selectedItemKey: String? = null,
    showSelectionIndicator: Boolean = false,
    showExpandSidebarButton: Boolean = false,
    activeFilter: NavigationFilter = NavigationFilter.AllItems,
    modifier: Modifier = Modifier,
    onItemClick: (ItemListRow) -> Unit = {},
    onNoteClick: (NoteSummaryRow) -> Unit = {}
) {
    ZoteroStudyTheme(darkTheme = false) {
        ItemListPane(
            modifier = modifier,
            activeFilter = activeFilter,
            searchQuery = "",
            sortOrder = ItemSortOrder.DATE_ADDED_DESC,
            items = items,
            notes = notes,
            selectedItemKey = selectedItemKey,
            manualTagsByItem = emptyMap(),
            noteCountsByItem = emptyMap(),
            syncProgress = SyncProgress(),
            prefetchState = null,
            hasZoteroConfigured = true,
            showDrawerMenuButton = false,
            showExpandSidebarButton = showExpandSidebarButton,
            showSelectionIndicator = showSelectionIndicator,
            onOpenDrawerOrSidebar = {},
            onSearchQueryChange = {},
            onSortOrderChange = {},
            onSyncClick = {},
            onRetrySync = {},
            onAbandonSync = null,
            onOpenSettings = {},
            onClearFilterToAll = {},
            onSearchWholeLibrary = {},
            onItemClick = onItemClick,
            onNoteClick = onNoteClick,
            onCancelPrefetch = {},
            appliedSearchQuery = "",
            searchMatchedAuthors = emptyMap(),
            contentLoaded = true,
            syncState = null,
            syncStateLoaded = true,
            isOneDriveReady = false
        )
    }
}
