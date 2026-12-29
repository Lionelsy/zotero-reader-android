package io.github.lionelsy.zoteroreader.ui.list

import android.content.Context
import android.content.res.Configuration
import android.os.LocaleList
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.width
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusManager
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.getOrNull
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.SemanticsNodeInteraction
import androidx.compose.ui.test.assertHeightIsAtLeast
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsFocused
import androidx.compose.ui.test.assertIsNotFocused
import androidx.compose.ui.test.assertIsNotSelected
import androidx.compose.ui.test.assertIsSelected
import androidx.compose.ui.test.assertWidthIsAtLeast
import androidx.compose.ui.test.click
import androidx.compose.ui.test.getUnclippedBoundsInRoot
import androidx.compose.ui.test.hasAnyDescendant
import androidx.compose.ui.test.hasSetTextAction
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onAllNodesWithContentDescription
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performTouchInput
import androidx.compose.ui.text.TextLayoutResult
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.DpRect
import androidx.compose.ui.unit.dp
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import io.github.lionelsy.zoteroreader.R
import io.github.lionelsy.zoteroreader.ZoteroOdApplication
import io.github.lionelsy.zoteroreader.data.db.ItemListRow
import io.github.lionelsy.zoteroreader.data.db.NoteSummaryRow
import io.github.lionelsy.zoteroreader.data.db.SyncStateEntity
import io.github.lionelsy.zoteroreader.domain.ItemSortOrder
import io.github.lionelsy.zoteroreader.domain.SyncProgress
import io.github.lionelsy.zoteroreader.ui.NavigationFilter
import io.github.lionelsy.zoteroreader.ui.assertTextNotClipped
import io.github.lionelsy.zoteroreader.ui.theme.ZoteroStudyTheme
import java.util.Locale
import kotlin.math.abs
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

    /**
     * The hint's line counts below are the English layout's. The Chinese hint is shorter and wraps
     * to fewer lines at the same widths, so the tap tests pin the hint to `values-en` instead of
     * letting the device locale decide how many lines the regression has to tap.
     */
    private val englishContext: Context by lazy {
        val configuration = Configuration(app.resources.configuration).apply {
            setLocales(LocaleList(Locale.ENGLISH))
        }
        app.createConfigurationContext(configuration)
    }

    private fun englishText(resId: Int): String = englishContext.getString(resId)

    /** The Chinese hint is shorter and wraps to two lines even at 200% text. */
    private val chineseContext: Context by lazy {
        val configuration = Configuration(app.resources.configuration).apply {
            setLocales(LocaleList(Locale.SIMPLIFIED_CHINESE))
        }
        app.createConfigurationContext(configuration)
    }

    private fun chineseText(resId: Int): String = chineseContext.getString(resId)

    @Test
    fun theSelectedPaperCardIsSelectedAndTheOtherIsNot() {
        val selectionMode = mutableStateOf(false)
        val selectedKeys = mutableStateOf<Set<String>>(emptySet())
        val toggled = mutableListOf<String>()
        composeRule.setContent {
            ListPane(
                items = listOf(
                    item(key = "ITEM_1", title = "Attention is all you need"),
                    item(key = "ITEM_2", title = "Deep residual learning")
                ),
                selectedItemKey = "ITEM_1",
                showSelectionIndicator = true,
                selectionMode = selectionMode.value,
                selectedItemKeys = selectedKeys.value,
                onToggleItemSelection = { key ->
                    toggled += key
                    selectedKeys.value = if (key in selectedKeys.value) {
                        selectedKeys.value - key
                    } else {
                        selectedKeys.value + key
                    }
                }
            )
        }

        composeRule.onNodeWithText("Attention is all you need").assertIsSelected()
        composeRule.onNodeWithText("Deep residual learning").assertIsNotSelected()

        composeRule.runOnIdle {
            selectionMode.value = true
            selectedKeys.value = setOf("ITEM_1")
        }
        composeRule.onNodeWithText("Attention is all you need").assertIsSelected()
        composeRule.onNodeWithText("Deep residual learning").assertIsNotSelected()
        composeRule.onNodeWithContentDescription(text(R.string.list_batch_action_exit_selection)).assertIsDisplayed()
        composeRule.onNodeWithContentDescription(text(R.string.list_batch_action_select_all)).assertIsDisplayed()
        composeRule.onNodeWithText("Deep residual learning").performClick()
        composeRule.runOnIdle {
            assertEquals(listOf("ITEM_2"), toggled)
            assertEquals(setOf("ITEM_1", "ITEM_2"), selectedKeys.value)
        }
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

    @Test
    fun tappingTheFirstAndLastHintLineFocusesTheSearchFieldOnAThreeSixtyPhoneAtTwoHundredPercentText() {
        setSearchHintContent(width = 360.dp, fontScale = 2f)
        assertFirstAndLastHintLinesFocusTheSearchField(expectedLines = 3)
    }

    @Test
    fun tappingTheFirstAndLastHintLineFocusesTheSearchFieldOnAThreePaneListAtTwoHundredPercentText() {
        setSearchHintContent(width = 348.dp, fontScale = 2f)
        assertFirstAndLastHintLinesFocusTheSearchField(expectedLines = 3)
    }

    @Test
    fun tappingTheHintLinesFocusesTheSearchFieldAtOneHundredPercentText() {
        setSearchHintContent(width = 360.dp, fontScale = 1f)
        assertFirstAndLastHintLinesFocusTheSearchField(expectedLines = 2)
    }

    @Test
    fun theSearchHintEdgeWidthsAndChineseWrapAtTwoHundredPercentText() {
        val width = mutableStateOf(308.dp)
        val chinese = mutableStateOf(false)
        composeRule.setContent {
            val density = LocalDensity.current
            val context = if (chinese.value) chineseContext else englishContext
            CompositionLocalProvider(
                LocalContext provides context,
                LocalDensity provides Density(density.density, fontScale = 2f)
            ) {
                // showExpandSidebarButton stays true at every width: under 360dp the actions fold
                // beside the expand button, and at 360dp the full three-action row is measured.
                ListPane(
                    items = listOf(item("ITEM_1", "Attention is all you need")),
                    showExpandSidebarButton = true,
                    modifier = Modifier.width(width.value)
                )
            }
        }

        fun hintLayout(hint: String): TextLayoutResult {
            composeRule.waitForIdle()
            val layouts = mutableListOf<TextLayoutResult>()
            composeRule
                .onNodeWithText(hint, useUnmergedTree = true)
                .fetchSemanticsNode()
                .config[SemanticsActions.GetTextLayoutResult]
                .action
                ?.invoke(layouts)
            assertTrue("the hint node exposed no text layout for \"$hint\"", layouts.isNotEmpty())
            return layouts.first()
        }

        // 308dp is the two-pane list width: at 200% text the third line still does not fit and is
        // ellipsized. This records the known limitation documented on ItemListPane's hint; update
        // this assertion together with that limitation.
        var layout = hintLayout(englishText(R.string.sidebar_list_search_hint_items))
        assertEquals("the 308dp two-pane hint wraps to three lines", 3, layout.lineCount)
        assertTrue(
            "at 308dp + 200% text the third hint line is known to be ellipsized",
            layout.hasVisualOverflow
        )

        // 320dp folded column: the third line fits whole.
        composeRule.runOnIdle { width.value = 320.dp }
        layout = hintLayout(englishText(R.string.sidebar_list_search_hint_items))
        assertEquals("the 320dp folded hint wraps to three lines", 3, layout.lineCount)
        assertFalse(
            "at 320dp + 200% text the three-line hint must not be clipped or ellipsized",
            layout.hasVisualOverflow
        )

        // 360dp unfolded column: the full three-action row still leaves room for the third line.
        composeRule.runOnIdle { width.value = 360.dp }
        layout = hintLayout(englishText(R.string.sidebar_list_search_hint_items))
        assertEquals("the 360dp unfolded hint wraps to three lines", 3, layout.lineCount)
        assertFalse(
            "at 360dp + 200% text the three-line hint must not be clipped or ellipsized",
            layout.hasVisualOverflow
        )

        // The Chinese hint needs two lines at 348dp + 200% text, with no truncation.
        composeRule.runOnIdle {
            width.value = 348.dp
            chinese.value = true
        }
        layout = hintLayout(chineseText(R.string.sidebar_list_search_hint_items))
        assertEquals("the Chinese hint wraps to two lines", 2, layout.lineCount)
        assertFalse(
            "the Chinese hint at 348dp + 200% text must not be clipped or ellipsized",
            layout.hasVisualOverflow
        )
    }

    @Test
    fun theEmptyListStateScrollsAtTwoHundredPercentTextAndFillsAndCentresAtOneHundredPercentText() {
        val fontScale = mutableStateOf(2f)
        composeRule.setContent {
            val density = LocalDensity.current
            CompositionLocalProvider(
                LocalContext provides englishContext,
                LocalDensity provides Density(density.density, fontScale = fontScale.value)
            ) {
                ListPane(
                    activeFilter = NavigationFilter.RecentlyRead,
                    notes = emptyList(),
                    modifier = Modifier
                        .width(348.dp)
                        .height(300.dp)
                )
            }
        }

        val title = englishText(R.string.sidebar_ui_copy_empty_recent_title)
        val subtitle = englishText(R.string.sidebar_ui_copy_empty_recent_subtitle)
        // In short windows the masthead can scroll independently. Measure the scroller
        // containing the empty-state title, retaining both required accessibility actions.
        val scrollMatcher =
            SemanticsMatcher.keyIsDefined(SemanticsProperties.VerticalScrollAxisRange) and
                SemanticsMatcher.keyIsDefined(SemanticsActions.ScrollBy) and
                hasAnyDescendant(hasText(title))

        fun scrollMaxValue(): Float =
            composeRule
                .onNode(scrollMatcher)
                .fetchSemanticsNode()
                .config[SemanticsProperties.VerticalScrollAxisRange]
                .maxValue()

        assertTrue(
            "the empty state must scroll at 348dp x 300dp + 200% text",
            scrollMaxValue() > 0f
        )
        composeRule.onNodeWithText(subtitle).performScrollTo().assertIsDisplayed()
        composeRule.onNodeWithText(title).performScrollTo().assertIsDisplayed()

        composeRule.runOnIdle { fontScale.value = 1f }
        composeRule.waitForIdle()
        val idleScrollMax = scrollMaxValue()
        assertTrue(
            "at 100% text the empty state must fit without scrolling, got $idleScrollMax",
            idleScrollMax <= 0.5f
        )
        val scrollNode = composeRule.onNode(scrollMatcher).fetchSemanticsNode()
        val titleNode = composeRule.onNodeWithText(title).fetchSemanticsNode()
        val density = scrollNode.layoutInfo.density.density
        val scrollHeightDp = scrollNode.size.height / density
        val scrollCenterDp = scrollNode.boundsInRoot.center.y / density
        val titleCenterDp = titleNode.boundsInRoot.center.y / density
        assertTrue(
            "at 100% text the empty state must keep filling the pane so it stays centred, " +
                "got ${scrollHeightDp}dp",
            scrollHeightDp >= 150f
        )
        val offsetDp = abs(titleCenterDp - scrollCenterDp)
        assertTrue(
            "at 100% text the empty state must centre its content vertically, " +
                "title centre is ${offsetDp}dp from the pane centre",
            offsetDp <= 24f
        )
    }

    @Test
    fun theSyncErrorStripOffersDiscardOnlyWhilePendingAndWrapsAtLargeText() {
        val errorMessage = "Full re-fetch stopped partway; retry it or discard the reminder."
        val abandon = mutableStateOf<(() -> Unit)?>(null)
        val fontScale = mutableStateOf(1f)
        val width = mutableStateOf(360.dp)
        var retryClicks = 0
        var abandonClicks = 0
        composeRule.setContent {
            val density = LocalDensity.current
            CompositionLocalProvider(
                LocalContext provides englishContext,
                LocalDensity provides Density(density.density, fontScale = fontScale.value)
            ) {
                ListPane(
                    activeFilter = NavigationFilter.AllItems,
                    syncState = SyncStateEntity(lastError = errorMessage),
                    onRetrySync = { retryClicks++ },
                    onAbandonSync = abandon.value,
                    modifier = Modifier
                        .width(width.value)
                        .height(600.dp)
                        .testTag(LIST_STRIP_ROOT_TAG)
                )
            }
        }
        val retryLabel = englishText(R.string.sidebar_list_action_retry)
        val abandonLabel = englishText(R.string.sidebar_list_action_abandon_refetch)
        composeRule.waitUntil(5_000) {
            composeRule.onAllNodesWithText(retryLabel).fetchSemanticsNodes().isNotEmpty()
        }
        composeRule.waitForIdle()

        // No full re-fetch pending: only Retry is offered, sharing the row with the message.
        composeRule.onNodeWithText(abandonLabel).assertDoesNotExist()
        composeRule.onNodeWithText(retryLabel).assertIsDisplayed()
        val nullMessageBounds = composeRule.onNodeWithText(errorMessage).getUnclippedBoundsInRoot()
        val nullRetryBounds = composeRule.onNodeWithText(retryLabel).getUnclippedBoundsInRoot()
        assertTrue(
            "the single-row strip keeps the message beside Retry",
            verticalOverlap(nullMessageBounds, nullRetryBounds)
        )
        composeRule.onNodeWithText(retryLabel).performClick()
        composeRule.waitForIdle()
        assertEquals(1, retryClicks)

        // Pending: both actions appear, discard before retry, message on its own row.
        composeRule.runOnIdle { abandon.value = { abandonClicks++ } }
        composeRule.waitForIdle()
        composeRule.onNodeWithText(retryLabel).assertIsDisplayed()
        composeRule.onNodeWithText(abandonLabel).assertIsDisplayed()
        val messageBounds = composeRule.onNodeWithText(errorMessage).getUnclippedBoundsInRoot()
        val discardBounds = composeRule.onNodeWithText(abandonLabel).getUnclippedBoundsInRoot()
        val retryBounds = composeRule.onNodeWithText(retryLabel).getUnclippedBoundsInRoot()
        assertFalse(
            "the discard strip moves the message above the actions",
            verticalOverlap(messageBounds, retryBounds)
        )
        assertTrue(
            "discard stays before retry",
            actionBefore(discardBounds, retryBounds)
        )
        composeRule.onNodeWithText(abandonLabel).performClick()
        composeRule.waitForIdle()
        assertEquals(1, abandonClicks)
        composeRule.onNodeWithText(retryLabel).performClick()
        composeRule.waitForIdle()
        assertEquals(2, retryClicks)

        // Narrow pane at 200% text: both actions wrap onto separate rows inside the pane without
        // overlapping, and neither label is squeezed or clipped.
        composeRule.runOnIdle {
            fontScale.value = 2f
            width.value = 240.dp
        }
        composeRule.waitForIdle()
        val rootBounds = composeRule.onNodeWithTag(LIST_STRIP_ROOT_TAG).getUnclippedBoundsInRoot()
        val narrowDiscard = composeRule.onNodeWithText(abandonLabel).getUnclippedBoundsInRoot()
        val narrowRetry = composeRule.onNodeWithText(retryLabel).getUnclippedBoundsInRoot()
        assertTrue("discard stays inside the narrow pane", boundsInside(narrowDiscard, rootBounds))
        assertTrue("retry stays inside the narrow pane", boundsInside(narrowRetry, rootBounds))
        assertFalse(
            "the two actions wrap instead of overlapping",
            overlaps(narrowDiscard, narrowRetry)
        )
        assertTrue(
            "discard stays before retry when wrapped",
            actionBefore(narrowDiscard, narrowRetry)
        )
        assertTrue(
            "the wrapped retry action must start below discard " +
                "(discard=$narrowDiscard, retry=$narrowRetry)",
            narrowRetry.top.value >= narrowDiscard.bottom.value - 1f
        )
        assertTrue(
            "discard must keep its natural button width " +
                "(width=${(narrowDiscard.right - narrowDiscard.left).value}dp)",
            (narrowDiscard.right - narrowDiscard.left).value >= 48f
        )
        assertTrue(
            "retry must keep its natural button width " +
                "(width=${(narrowRetry.right - narrowRetry.left).value}dp)",
            (narrowRetry.right - narrowRetry.left).value >= 48f
        )
        val discardLayout = textLayoutOf(abandonLabel)
        assertEquals(
            "the discard label must stay on one line at 240dp and 200% text",
            1,
            discardLayout.lineCount
        )
        assertTextNotClipped(
            discardLayout,
            "the discard label must not be squeezed or clipped at 240dp and 200% text"
        )
        val retryLayout = textLayoutOf(retryLabel)
        assertEquals(
            "the retry label must stay on one line at 240dp and 200% text",
            1,
            retryLayout.lineCount
        )
        assertTextNotClipped(
            retryLayout,
            "the retry label must not be squeezed or clipped at 240dp and 200% text"
        )
        composeRule.onNodeWithText(abandonLabel).assertIsDisplayed().performClick()
        composeRule.waitForIdle()
        composeRule.onNodeWithText(retryLabel).assertIsDisplayed().performClick()
        composeRule.waitForIdle()
        assertEquals(2, abandonClicks)
        assertEquals(3, retryClicks)
    }

    private fun textLayoutOf(label: String): TextLayoutResult {
        val layouts = mutableListOf<TextLayoutResult>()
        composeRule
            .onNodeWithText(label, useUnmergedTree = true)
            .fetchSemanticsNode()
            .config[SemanticsActions.GetTextLayoutResult]
            .action
            ?.invoke(layouts)
        assertTrue("the \"$label\" node exposed no text layout", layouts.isNotEmpty())
        return layouts.first()
    }

    private fun verticalOverlap(first: DpRect, second: DpRect): Boolean =
        first.top < second.bottom && second.top < first.bottom

    private fun actionBefore(first: DpRect, second: DpRect): Boolean =
        if (verticalOverlap(first, second)) {
            first.left < second.left
        } else {
            first.top < second.top
        }

    private fun overlaps(first: DpRect, second: DpRect): Boolean =
        first.left < second.right &&
            second.left < first.right &&
            first.top < second.bottom &&
            second.top < first.bottom

    private fun boundsInside(inner: DpRect, outer: DpRect): Boolean =
        inner.left.value >= outer.left.value - 1f &&
            inner.right.value <= outer.right.value + 1f &&
            inner.top.value >= outer.top.value - 1f &&
            inner.bottom.value <= outer.bottom.value + 1f

    private lateinit var focusManager: FocusManager

    private fun setSearchHintContent(width: Dp, fontScale: Float) {
        composeRule.setContent {
            focusManager = LocalFocusManager.current
            val density = LocalDensity.current
            CompositionLocalProvider(
                LocalContext provides englishContext,
                LocalDensity provides Density(density.density, fontScale = fontScale)
            ) {
                ListPane(
                    items = listOf(item("ITEM_1", "Attention is all you need")),
                    showExpandSidebarButton = true,
                    modifier = Modifier.width(width)
                )
            }
        }
    }

    /**
     * The hint may be three lines tall while the field is one line, centred in it: only a tap on
     * the middle line used to reach the field. Tap the first and the last line instead, clearing
     * focus before each tap, and expect the field to take it.
     */
    private fun assertFirstAndLastHintLinesFocusTheSearchField(expectedLines: Int) {
        val hint = composeRule.onNodeWithText(
            englishText(R.string.sidebar_list_search_hint_items),
            useUnmergedTree = true
        )
        val layouts = mutableListOf<TextLayoutResult>()
        hint.fetchSemanticsNode().config[SemanticsActions.GetTextLayoutResult].action?.invoke(layouts)
        assertTrue("the hint node exposed no text layout", layouts.isNotEmpty())
        val layout = layouts.first()
        assertEquals(
            "the hint wraps to the expected number of lines",
            expectedLines,
            layout.lineCount
        )

        val field = composeRule.onNode(hasSetTextAction())
        for (line in listOf(0, layout.lineCount - 1).distinct()) {
            composeRule.runOnIdle { focusManager.clearFocus() }
            composeRule.waitForIdle()
            field.assertIsNotFocused()

            hint.performTouchInput {
                click(
                    Offset(
                        x = (layout.getLineLeft(line) + layout.getLineRight(line)) / 2f,
                        y = (layout.getLineTop(line) + layout.getLineBottom(line)) / 2f
                    )
                )
            }
            field.assertIsFocused()
        }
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
    syncProgress: SyncProgress = SyncProgress(),
    syncState: SyncStateEntity? = null,
    onRetrySync: () -> Unit = {},
    onAbandonSync: (() -> Unit)? = null,
    onItemClick: (ItemListRow) -> Unit = {},
    onNoteClick: (NoteSummaryRow) -> Unit = {},
    selectionMode: Boolean = false,
    selectedItemKeys: Set<String> = emptySet(),
    onToggleItemSelection: (String) -> Unit = {}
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
            syncProgress = syncProgress,
            prefetchState = null,
            hasZoteroConfigured = true,
            showDrawerMenuButton = false,
            showExpandSidebarButton = showExpandSidebarButton,
            showSelectionIndicator = showSelectionIndicator,
            onOpenDrawerOrSidebar = {},
            onSearchQueryChange = {},
            onSortOrderChange = {},
            onSyncClick = {},
            onRetrySync = onRetrySync,
            onCancelSync = {},
            onAbandonSync = onAbandonSync,
            onOpenSettings = {},
            onClearFilterToAll = {},
            onSearchWholeLibrary = {},
            onItemClick = onItemClick,
            onNoteClick = onNoteClick,
            selectionMode = selectionMode,
            selectedItemKeys = selectedItemKeys,
            onToggleItemSelection = onToggleItemSelection,
            onCancelPrefetch = {},
            appliedSearchQuery = "",
            searchMatchedAuthors = emptyMap(),
            contentLoaded = true,
            syncState = syncState,
            syncStateLoaded = true,
            isOneDriveReady = false
        )
    }
}

private const val LIST_STRIP_ROOT_TAG = "list_strip_test_root"
