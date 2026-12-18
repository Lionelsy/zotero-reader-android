package io.github.lionelsy.zoteroreader.ui

import android.content.Context
import android.view.inputmethod.InputMethodManager
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.requiredHeight
import androidx.compose.foundation.layout.requiredWidth
import androidx.compose.material3.windowsizeclass.WindowWidthSizeClass
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.SideEffect
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusManager
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.platform.ViewRootForTest
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onAllNodesWithContentDescription
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.onRoot
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performTextReplacement
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.dp
import androidx.lifecycle.viewModelScope
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import io.github.lionelsy.zoteroreader.R
import io.github.lionelsy.zoteroreader.ResourceAppStrings
import io.github.lionelsy.zoteroreader.ZoteroOdApplication
import io.github.lionelsy.zoteroreader.data.db.AppDatabase
import io.github.lionelsy.zoteroreader.data.db.CollectionEntity
import io.github.lionelsy.zoteroreader.data.db.ItemCollectionCrossRef
import io.github.lionelsy.zoteroreader.data.db.ItemEntity
import io.github.lionelsy.zoteroreader.data.db.ItemTagEntity
import io.github.lionelsy.zoteroreader.data.db.NoteEntity
import io.github.lionelsy.zoteroreader.data.prefs.AppPreferences
import io.github.lionelsy.zoteroreader.data.prefs.InMemoryGeneralPrefsStore
import io.github.lionelsy.zoteroreader.domain.AppDependencies
import io.github.lionelsy.zoteroreader.domain.AppStrings
import io.github.lionelsy.zoteroreader.ui.theme.ZoteroStudyTheme
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

/**
 * Drives the real [MainScreen], [MainViewModel] and in-memory database to check the query/list
 * selections the old source checks only read from text:
 *
 * - a search scoped to a collection and a search in the notes view both name their scope and
 *   offer the widen-to-whole-library action, which keeps the term and switches to All Items;
 * - the detail pane's collection and tag chips change the list filter and clear the search term,
 *   while a sidebar view switch (Unread) keeps the term and narrows it to the new view.
 *
 * The `ListSelection` rules and projections are unit-tested on the JVM (`QueryListWiringTest`,
 * `ListOrderingTest`); this test proves the host wires the rendered sidebar, detail chips, search
 * field and action button to them.
 */
@RunWith(AndroidJUnit4::class)
class QueryListMainScreenUiTest {

    @get:Rule
    val composeRule = createComposeRule()

    private val app: ZoteroOdApplication =
        ApplicationProvider.getApplicationContext<ZoteroOdApplication>()
    private val strings = ResourceAppStrings(app.resources)

    private class Dependencies(
        private val app: ZoteroOdApplication,
        override val database: AppDatabase,
        override val prefs: AppPreferences,
        override val strings: AppStrings
    ) : AppDependencies by app

    private class Harness(val db: AppDatabase, val viewModel: MainViewModel)

    private lateinit var focusManager: FocusManager

    private fun text(resId: Int, vararg args: Any): String = app.getString(resId, *args)

    private fun seed(db: AppDatabase) = runBlocking {
        db.libraryDao().upsertCollections(
            listOf(CollectionEntity(key = COLLECTION_KEY, name = COLLECTION_NAME))
        )
        db.libraryDao().upsertItems(
            listOf(
                ItemEntity(
                    key = ITEM_KEY,
                    itemType = "journalArticle",
                    title = ITEM_TITLE,
                    dateAdded = "2026-01-01 00:00:00",
                    dateModified = "2026-01-01 00:00:00"
                )
            )
        )
        db.libraryDao().upsertItemCollectionCrossRefs(
            listOf(ItemCollectionCrossRef(itemKey = ITEM_KEY, collectionKey = COLLECTION_KEY))
        )
        db.libraryDao().upsertItemTags(
            listOf(ItemTagEntity(itemKey = ITEM_KEY, tag = TAG_NAME, isAutomatic = false))
        )
        db.libraryDao().upsertNotes(
            listOf(
                NoteEntity(
                    key = NOTE_KEY,
                    parentItemKey = ITEM_KEY,
                    title = NOTE_TITLE,
                    htmlContent = "<p>$QUERY notes</p>",
                    plainText = "$QUERY notes",
                    dateAdded = "2026-01-01 00:00:00",
                    dateModified = "2026-01-01 00:00:00"
                )
            )
        )
    }

    private fun withHarness(block: (Harness) -> Unit) {
        val db = AppDatabase.createInMemory(app)
        val prefs = AppPreferences.createForTesting(
            generalStore = InMemoryGeneralPrefsStore(),
            strings = strings
        )
        val viewModel = try {
            seed(db)
            MainViewModel(
                Dependencies(
                    app = app,
                    database = db,
                    prefs = prefs,
                    strings = strings
                ),
                app
            )
        } catch (t: Throwable) {
            db.close()
            throw t
        }
        try {
            block(Harness(db, viewModel))
        } finally {
            viewModel.viewModelScope.cancel()
            db.close()
        }
    }

    private fun render(viewModel: MainViewModel) {
        composeRule.setContent {
            val currentFocusManager = LocalFocusManager.current
            SideEffect { focusManager = currentFocusManager }
            ZoteroStudyTheme(darkTheme = false) {
                CompositionLocalProvider(
                    LocalDensity provides Density(density = 0.5f, fontScale = 1f)
                ) {
                    Box(
                        modifier = Modifier
                            .requiredWidth(1002.dp)
                            .requiredHeight(800.dp)
                    ) {
                        MainScreen(
                            viewModel = viewModel,
                            windowWidthSizeClass = WindowWidthSizeClass.Expanded,
                            modifier = Modifier.fillMaxSize()
                        )
                    }
                }
            }
        }
        composeRule.waitForIdle()
    }

    private fun awaitAppliedQuery(viewModel: MainViewModel, query: String) {
        runBlocking {
            withTimeout(5_000) {
                viewModel.appliedSearchQuery.first { it == query }
            }
        }
        composeRule.waitForIdle()
    }

    /** Hide the IME, whose raw inset is taller than this density-compressed test host. */
    private fun hideSoftKeyboard() {
        val root = composeRule.onRoot().fetchSemanticsNode().root as? ViewRootForTest
            ?: return
        val view = root.view
        val imm = view.context.getSystemService(Context.INPUT_METHOD_SERVICE)
            as InputMethodManager
        composeRule.runOnIdle {
            focusManager.clearFocus(force = true)
            imm.hideSoftInputFromWindow(view.windowToken, 0)
        }
        composeRule.waitUntil(3_000) {
            composeRule.onAllNodesWithContentDescription(
                text(R.string.sidebar_list_action_settings)
            ).fetchSemanticsNodes().any { it.boundsInRoot.height > 0f }
        }
    }

    private fun setAppliedQuery(viewModel: MainViewModel, query: String) {
        composeRule.runOnIdle { viewModel.updateSearchQuery(query) }
        composeRule.waitUntil(5_000) { viewModel.searchQuery.value == query }
        awaitAppliedQuery(viewModel, query)
    }

    /**
     * Waits until the pane's state change reaches composition and [label] is on screen.
     * StateFlow collection can land a frame after the ViewModel value changes.
     */
    private fun awaitDisplayed(label: String) {
        composeRule.waitUntil(5_000) {
            runCatching { composeRule.onNodeWithText(label).assertIsDisplayed() }.isSuccess
        }
        composeRule.onNodeWithText(label).assertIsDisplayed()
    }

    /** Clicks the rightmost clickable node showing [label]; the detail pane is right of the sidebar. */
    private fun clickRightmostNodeWithText(label: String) {
        composeRule.waitUntil(10_000) {
            composeRule.onAllNodesWithText(label).fetchSemanticsNodes().size >= 2
        }
        val nodes = composeRule.onAllNodesWithText(label).fetchSemanticsNodes()
        val rightmost = nodes.indices.maxByOrNull { nodes[it].boundsInRoot.left }!!
        composeRule.onAllNodesWithText(label)[rightmost]
            .performClick()
        composeRule.waitForIdle()
    }

    @Test
    fun scopedSearchesInACollectionAndInNotesWidenToTheWholeLibrary() = withHarness { harness ->
        val viewModel = harness.viewModel
        render(viewModel)

        // Open the seeded collection from the inline sidebar, then type into the scoped search bar.
        composeRule.waitUntil(10_000) {
            composeRule.onAllNodesWithText(COLLECTION_NAME).fetchSemanticsNodes().isNotEmpty()
        }
        composeRule.onNodeWithText(COLLECTION_NAME).performClick()
        composeRule.waitUntil(5_000) {
            viewModel.navigationFilter.value ==
                NavigationFilter.Collection(COLLECTION_KEY, COLLECTION_NAME)
        }
        composeRule.waitForIdle()
        assertNull(viewModel.selectedItemKey.value)

        val searchLabel = text(R.string.sidebar_list_search_accessibility_items)
        composeRule.onNodeWithContentDescription(searchLabel)
            .performTextReplacement(QUERY)
        hideSoftKeyboard()
        composeRule.waitUntil(5_000) { viewModel.searchQuery.value == QUERY }
        awaitAppliedQuery(viewModel, QUERY)

        val wholeLibrary = text(R.string.sidebar_list_action_search_whole_library)
        awaitDisplayed(text(R.string.sidebar_list_search_title_with_filter, QUERY, COLLECTION_NAME))
        awaitDisplayed(wholeLibrary)
        composeRule.onNodeWithText(wholeLibrary).performClick()
        composeRule.waitUntil(5_000) {
            viewModel.navigationFilter.value == NavigationFilter.AllItems
        }
        composeRule.waitForIdle()
        assertEquals(QUERY, viewModel.searchQuery.value)
        awaitDisplayed(text(R.string.sidebar_list_search_title, QUERY))
        composeRule.onNodeWithText(wholeLibrary).assertDoesNotExist()

        // A searched notes view names the notes scope and offers the same widen action; using it
        // switches to All Items while keeping the term.
        composeRule.onNodeWithText(text(R.string.sidebar_library_nav_all_notes)).performClick()
        composeRule.waitUntil(5_000) {
            viewModel.navigationFilter.value == NavigationFilter.AllNotes
        }
        composeRule.waitForIdle()
        assertEquals(QUERY, viewModel.searchQuery.value)
        awaitDisplayed(text(R.string.sidebar_list_search_title_notes, QUERY))
        awaitDisplayed(wholeLibrary)
        composeRule.onNodeWithText(wholeLibrary).performClick()
        composeRule.waitUntil(5_000) {
            viewModel.navigationFilter.value == NavigationFilter.AllItems
        }
        composeRule.waitForIdle()
        assertEquals(QUERY, viewModel.searchQuery.value)
        awaitDisplayed(text(R.string.sidebar_list_search_title, QUERY))
        composeRule.onNodeWithText(wholeLibrary).assertDoesNotExist()
    }

    @Test
    fun detailChipsClearTheSearchWhileASidebarUnreadSwitchKeepsIt() = withHarness { harness ->
        val viewModel = harness.viewModel
        render(viewModel)

        composeRule.waitUntil(10_000) {
            composeRule.onAllNodesWithText(ITEM_TITLE).fetchSemanticsNodes().isNotEmpty()
        }
        composeRule.onNodeWithText(ITEM_TITLE).performClick()
        composeRule.waitUntil(10_000) {
            viewModel.selectedItemKey.value == ITEM_KEY &&
                (viewModel.selectedDetailLookup.value as? DetailLookup.Ready<*, *>)?.itemKey == ITEM_KEY
        }
        composeRule.waitForIdle()

        // The collection chip on the detail pane clears the search and selects the collection list.
        setAppliedQuery(viewModel, QUERY)
        awaitDisplayed(text(R.string.sidebar_list_search_title, QUERY))
        clickRightmostNodeWithText(COLLECTION_NAME)
        awaitAppliedQuery(viewModel, "")
        composeRule.waitUntil(5_000) { viewModel.selectedItemKey.value == null }
        assertEquals(
            NavigationFilter.Collection(COLLECTION_KEY, COLLECTION_NAME),
            viewModel.navigationFilter.value
        )
        assertEquals("", viewModel.searchQuery.value)
        assertEquals("", viewModel.appliedSearchQuery.value)
        composeRule
            .onNodeWithText(text(R.string.sidebar_list_search_title, QUERY))
            .assertDoesNotExist()
        composeRule
            .onNodeWithText(
                text(R.string.sidebar_list_search_title_with_filter, QUERY, COLLECTION_NAME)
            )
            .assertDoesNotExist()
        composeRule.onNodeWithText(text(R.string.sidebar_list_action_search_whole_library))
            .assertDoesNotExist()

        // Reselect the item, arm a search, and use the detail pane's tag chip: the term clears too.
        composeRule.waitUntil(10_000) {
            composeRule.onAllNodesWithText(ITEM_TITLE).fetchSemanticsNodes().isNotEmpty()
        }
        composeRule.onNodeWithText(ITEM_TITLE).performClick()
        composeRule.waitUntil(10_000) {
            viewModel.selectedItemKey.value == ITEM_KEY &&
                (viewModel.selectedDetailLookup.value as? DetailLookup.Ready<*, *>)?.itemKey == ITEM_KEY
        }
        composeRule.waitForIdle()
        setAppliedQuery(viewModel, QUERY)
        awaitDisplayed(
            text(R.string.sidebar_list_search_title_with_filter, QUERY, COLLECTION_NAME)
        )
        clickRightmostNodeWithText(TAG_NAME)
        awaitAppliedQuery(viewModel, "")
        composeRule.waitUntil(5_000) { viewModel.selectedItemKey.value == null }
        assertEquals(NavigationFilter.Tag(TAG_NAME), viewModel.navigationFilter.value)
        assertEquals("", viewModel.searchQuery.value)
        assertEquals("", viewModel.appliedSearchQuery.value)
        awaitDisplayed("#$TAG_NAME")
        composeRule
            .onNodeWithText(
                text(R.string.sidebar_list_search_title_with_filter, QUERY, "#$TAG_NAME")
            )
            .assertDoesNotExist()
        composeRule.onNodeWithText(text(R.string.sidebar_list_action_search_whole_library))
            .assertDoesNotExist()

        // A sidebar view switch keeps the term and narrows the applied search to Unread.
        setAppliedQuery(viewModel, QUERY)
        composeRule.onNodeWithText(text(R.string.sidebar_library_nav_unread)).performClick()
        composeRule.waitUntil(5_000) {
            viewModel.navigationFilter.value == NavigationFilter.Unread
        }
        composeRule.waitForIdle()
        assertEquals(QUERY, viewModel.searchQuery.value)
        assertEquals(QUERY, viewModel.appliedSearchQuery.value)
        assertNull(viewModel.selectedItemKey.value)
        awaitDisplayed(
            text(
                R.string.sidebar_list_search_title_with_filter,
                QUERY,
                text(R.string.viewmodel_navigation_unread)
            )
        )
        awaitDisplayed(text(R.string.sidebar_list_action_search_whole_library))
    }

    private companion object {
        const val ITEM_KEY = "QUERY_ITEM"
        const val ITEM_TITLE = "Attention is all you need"
        const val COLLECTION_KEY = "QUERY_COLL"
        const val COLLECTION_NAME = "机器学习"
        const val TAG_NAME = "transformers"
        const val NOTE_KEY = "QUERY_NOTE"
        const val NOTE_TITLE = "Attention reading notes"
        const val QUERY = "attention"
    }
}
