package io.github.lionelsy.zoteroreader.ui.sidebar

import android.content.Context
import android.content.res.Configuration
import android.os.LocaleList
import androidx.compose.foundation.layout.width
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.assert
import androidx.compose.ui.test.assertHeightIsAtLeast
import androidx.compose.ui.test.assertIsNotSelected
import androidx.compose.ui.test.assertIsSelected
import androidx.compose.ui.test.assertWidthIsAtLeast
import androidx.compose.ui.test.hasContentDescription
import androidx.compose.ui.test.hasScrollToNodeAction
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performScrollToNode
import androidx.compose.ui.text.TextLayoutResult
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.dp
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import io.github.lionelsy.zoteroreader.R
import io.github.lionelsy.zoteroreader.ZoteroOdApplication
import io.github.lionelsy.zoteroreader.data.db.CollectionEntity
import io.github.lionelsy.zoteroreader.data.db.TagWithCount
import io.github.lionelsy.zoteroreader.domain.SyncProgress
import io.github.lionelsy.zoteroreader.ui.CollectionTreeNode
import io.github.lionelsy.zoteroreader.ui.NavigationFilter
import io.github.lionelsy.zoteroreader.ui.SidebarCounts
import io.github.lionelsy.zoteroreader.ui.theme.ZoteroStudyTheme
import java.util.Locale
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

/**
 * Instrumented checks for what TalkBack can say about the sidebar.
 *
 * The rows used to be plain `clickable` surfaces whose only selected cue was a background tint and
 * a bolder label, so a screen-reader user could not tell which view, collection or tag was active.
 * These tests pin the semantics the eye cannot replace:
 *
 * - the active row of every selectable group reports "selected", the other rows do not;
 * - the section labels carry heading semantics, so "navigate by heading" reaches them;
 * - the interactive targets that used to be 38–40dp measure at least the 48dp minimum.
 *
 * The host's selection rules themselves are not re-tested here; each case renders the sidebar with
 * one active [NavigationFilter] and asks what the merged row node reports.
 */
@RunWith(AndroidJUnit4::class)
class SidebarAccessibilityUiTest {

    @get:Rule
    val composeRule = createComposeRule()

    private val app: ZoteroOdApplication =
        ApplicationProvider.getApplicationContext<ZoteroOdApplication>()

    private fun text(resId: Int): String = app.getString(resId)

    /**
     * The Chinese labels are the narrowest ones, so the tag-mode segment must keep its 48dp
     * width under a Chinese context regardless of the device locale the suite runs on.
     */
    private val chineseContext: Context by lazy {
        val configuration = Configuration(app.resources.configuration).apply {
            setLocales(LocaleList(Locale.SIMPLIFIED_CHINESE))
        }
        app.createConfigurationContext(configuration)
    }

    private fun chineseText(resId: Int): String = chineseContext.getString(resId)

    /**
     * The quick-view wrapping checks measure the English labels, the longest ones at 252dp + 200%
     * text, regardless of the device locale the suite runs on.
     */
    private val englishContext: Context by lazy {
        val configuration = Configuration(app.resources.configuration).apply {
            setLocales(LocaleList(Locale.ENGLISH))
        }
        app.createConfigurationContext(configuration)
    }

    private fun englishText(resId: Int): String = englishContext.getString(resId)

    private val quickViewLabelResIds = intArrayOf(
        R.string.sidebar_library_nav_all_items,
        R.string.sidebar_library_nav_unread,
        R.string.sidebar_library_nav_recently_read,
        R.string.sidebar_library_nav_cached_offline,
        R.string.sidebar_library_nav_all_notes
    )

    /** Four-digit counts are the narrowest label column a 252dp sidebar has to accommodate. */
    private val fourDigitCounts = SidebarCounts(
        allItems = 1234,
        unread = 1234,
        recentlyRead = 1234,
        cached = 1234,
        allNotes = 1234
    )

    /**
     * The tag section is the last one in the sidebar's lazy list. On a short window its rows are
     * not composed until the list scrolls, so bring the node [matcher] names into view first; on a
     * tall window it is found right away and nothing scrolls.
     */
    private fun reveal(matcher: SemanticsMatcher) {
        composeRule.onNode(hasScrollToNodeAction()).performScrollToNode(matcher)
    }

    @Test
    fun theActiveQuickViewRowIsSelectedAndTheOthersAreNot() {
        composeRule.setContent { Sidebar(activeFilter = NavigationFilter.AllItems) }

        composeRule
            .onNodeWithText(text(R.string.sidebar_library_nav_all_items))
            .assertIsSelected()
        composeRule
            .onNodeWithText(text(R.string.sidebar_library_nav_unread))
            .assertIsNotSelected()
    }

    @Test
    fun theActiveCollectionRowIsSelectedAndTheOthersAreNot() {
        composeRule.setContent {
            Sidebar(
                activeFilter = NavigationFilter.Collection("COLLECTION_1", "机器学习"),
                collections = listOf(
                    collectionNode(key = "COLLECTION_1", name = "机器学习"),
                    collectionNode(key = "COLLECTION_2", name = "深度学习")
                )
            )
        }

        composeRule.onNodeWithText("机器学习").assertIsSelected()
        composeRule.onNodeWithText("深度学习").assertIsNotSelected()
    }

    @Test
    fun theActiveTagRowIsSelectedAndTheOthersAreNot() {
        composeRule.setContent {
            Sidebar(
                activeFilter = NavigationFilter.Tag("attention"),
                tags = listOf(
                    TagWithCount(tag = "attention", isAutomatic = false, itemCount = 3),
                    TagWithCount(tag = "transformer", isAutomatic = false, itemCount = 1)
                )
            )
        }

        reveal(hasText("attention"))

        // `selectable` merges the row into one node: the name and the count must both be in it.
        composeRule.onNode(hasText("attention") and hasText("3")).assertIsSelected()
        composeRule.onNodeWithText("transformer").assertIsNotSelected()
    }

    @Test
    fun theActiveTagModeSegmentIsSelectedAndTheOtherIsNot() {
        composeRule.setContent {
            Sidebar(activeFilter = NavigationFilter.AllItems, showAutoTags = false)
        }

        reveal(hasText(text(R.string.sidebar_library_tag_mode_manual)))

        composeRule
            .onNodeWithText(text(R.string.sidebar_library_tag_mode_manual))
            .assertIsSelected()
        composeRule
            .onNodeWithText(text(R.string.sidebar_library_tag_mode_manual_and_automatic))
            .assertIsNotSelected()
    }

    @Test
    fun theSectionLabelsAreHeadings() {
        composeRule.setContent { Sidebar(activeFilter = NavigationFilter.AllItems) }

        composeRule
            .onNodeWithText(text(R.string.sidebar_library_section_views_title))
            .assert(SemanticsMatcher.keyIsDefined(SemanticsProperties.Heading))
    }

    @Test
    fun theCollapseButtonClearsTheMinimumTouchTarget() {
        composeRule.setContent {
            Sidebar(
                activeFilter = NavigationFilter.AllItems,
                showCollapseButton = true
            )
        }

        composeRule
            .onNodeWithContentDescription(text(R.string.sidebar_library_action_collapse_sidebar))
            .assertWidthIsAtLeast(48.dp)
            .assertHeightIsAtLeast(48.dp)
    }

    @Test
    fun theCollectionExpandChevronClearsTheMinimumTouchTarget() {
        composeRule.setContent {
            Sidebar(
                activeFilter = NavigationFilter.AllItems,
                collections = listOf(
                    collectionNode("C1", "Machine learning").copy(hasChildren = true)
                )
            )
        }

        composeRule
            .onNodeWithContentDescription(text(R.string.sidebar_library_action_expand_subcollections))
            .assertWidthIsAtLeast(48.dp)
            .assertHeightIsAtLeast(48.dp)
    }

    @Test
    fun theTagModeSegmentAndTagRowClearTheMinimumTouchTarget() {
        composeRule.setContent {
            Sidebar(
                activeFilter = NavigationFilter.AllItems,
                tags = listOf(TagWithCount(tag = "attention", isAutomatic = false, itemCount = 3))
            )
        }

        reveal(hasText("attention"))

        composeRule
            .onNodeWithText(text(R.string.sidebar_library_tag_mode_manual))
            .assertWidthIsAtLeast(48.dp)
            .assertHeightIsAtLeast(48.dp)
        composeRule
            .onNodeWithText(text(R.string.sidebar_library_tag_mode_manual_and_automatic))
            .assertWidthIsAtLeast(48.dp)
            .assertHeightIsAtLeast(48.dp)
        composeRule
            .onNodeWithText("attention")
            .assertWidthIsAtLeast(48.dp)
            .assertHeightIsAtLeast(48.dp)
    }

    @Test
    fun theChineseTagModeSegmentsClearTheMinimumTouchTarget() {
        composeRule.setContent {
            val density = LocalDensity.current
            CompositionLocalProvider(
                LocalContext provides chineseContext,
                LocalDensity provides Density(density.density, fontScale = 1f)
            ) {
                Sidebar(activeFilter = NavigationFilter.AllItems, showAutoTags = false)
            }
        }

        reveal(hasText(chineseText(R.string.sidebar_library_tag_mode_manual)))

        for (resId in intArrayOf(
            R.string.sidebar_library_tag_mode_manual,
            R.string.sidebar_library_tag_mode_manual_and_automatic
        )) {
            composeRule
                .onNodeWithText(chineseText(resId))
                .assertWidthIsAtLeast(48.dp)
                .assertHeightIsAtLeast(48.dp)
        }
    }

    @Test
    fun theQuickViewRowsClearTheMinimumTouchTarget() {
        composeRule.setContent {
            val density = LocalDensity.current
            CompositionLocalProvider(
                LocalDensity provides Density(density.density, fontScale = 1f)
            ) {
                Sidebar(activeFilter = NavigationFilter.AllItems)
            }
        }

        val labels = intArrayOf(
            R.string.sidebar_library_nav_all_items,
            R.string.sidebar_library_nav_unread,
            R.string.sidebar_library_nav_recently_read,
            R.string.sidebar_library_nav_cached_offline,
            R.string.sidebar_library_nav_all_notes
        )
        for (resId in labels) {
            val label = text(resId)
            reveal(hasText(label))
            composeRule
                .onNodeWithText(label)
                .assertWidthIsAtLeast(48.dp)
                .assertHeightIsAtLeast(48.dp)
        }
    }

    @Test
    fun theQuickViewAndCollectionRowsKeepAGapBeforeTheirCount() {
        val collectionName = "Computer vision"
        val quickViewCount = 73
        val collectionCount = 86
        composeRule.setContent {
            Sidebar(
                activeFilter = NavigationFilter.AllItems,
                collections = listOf(
                    collectionNode("COLLECTION_1", collectionName).copy(
                        recursiveItemCount = collectionCount
                    )
                ),
                counts = SidebarCounts(
                    allItems = 12,
                    unread = 3,
                    recentlyRead = 2,
                    cached = quickViewCount,
                    allNotes = 4
                ),
                modifier = Modifier.width(252.dp)
            )
        }

        assertGapBeforeCount(
            label = text(R.string.sidebar_library_nav_cached_offline),
            count = quickViewCount.toString(),
            row = "quick-view"
        )

        reveal(hasText(collectionName))
        assertGapBeforeCount(
            label = collectionName,
            count = collectionCount.toString(),
            row = "collection"
        )
    }

    @Test
    fun theQuickViewLabelsUseAtMostTwoLinesAndEllipsizeWhenStillOverflowing() {
        val fontScale = mutableStateOf(2f)
        composeRule.setContent {
            val density = LocalDensity.current
            CompositionLocalProvider(
                LocalContext provides englishContext,
                LocalDensity provides Density(density.density, fontScale = fontScale.value)
            ) {
                Sidebar(
                    activeFilter = NavigationFilter.AllItems,
                    counts = fourDigitCounts,
                    modifier = Modifier.width(252.dp)
                )
            }
        }

        for (resId in quickViewLabelResIds) {
            val label = englishText(resId)
            reveal(hasText(label))
            val layout = quickViewLabelLayout(label)
            assertFalse(
                "\"$label\" is clipped or ellipsized at 252dp + 200% text",
                layout.hasVisualOverflow
            )
            assertTrue(
                "\"$label\" must fit in one or two lines at 252dp + 200% text, got " +
                    "${layout.lineCount}",
                layout.lineCount in 1..2
            )
            assertWrappedAtWordBoundaries(label, layout)
        }

        // At an even larger font scale the labels no longer fit two lines. Two lines with an
        // ellipsis on the second is the contract: one line would cut the first line short, three
        // would let the row grow without bound, and clipping would hide the ellipsis.
        composeRule.runOnIdle { fontScale.value = 4f }
        composeRule.waitForIdle()
        for (resId in intArrayOf(
            R.string.sidebar_library_nav_recently_read,
            R.string.sidebar_library_nav_cached_offline
        )) {
            val label = englishText(resId)
            reveal(hasText(label))
            val layout = quickViewLabelLayout(label)
            assertEquals(
                "\"$label\" must stop at two lines under overflow pressure",
                2,
                layout.lineCount
            )
            assertTrue(
                "\"$label\" must ellipsize the overflowing second line instead of clipping",
                layout.isLineEllipsized(1)
            )
        }
    }

    @Test
    fun theQuickViewLabelsStayWholeWithinTwoLinesAtTwoHundredPercentTextAndChineseStayOnOneLine() {
        val chinese = mutableStateOf(false)
        composeRule.setContent {
            val density = LocalDensity.current
            val context = if (chinese.value) chineseContext else englishContext
            CompositionLocalProvider(
                LocalContext provides context,
                LocalDensity provides Density(
                    density.density,
                    fontScale = if (chinese.value) 1f else 2f
                )
            ) {
                Sidebar(
                    activeFilter = NavigationFilter.AllItems,
                    counts = fourDigitCounts,
                    modifier = Modifier.width(252.dp)
                )
            }
        }

        // Every English word stays whole inside the label column at 200% text and the whole label
        // fits in at most two lines.
        for (resId in quickViewLabelResIds) {
            val label = englishText(resId)
            reveal(hasText(label))
            val layout = quickViewLabelLayout(label)
            assertFalse(
                "\"$label\" is clipped or ellipsized at 252dp + 200% text",
                layout.hasVisualOverflow
            )
            assertTrue(
                "\"$label\" must fit in at most two lines at 252dp + 200% text, got " +
                    "${layout.lineCount}",
                layout.lineCount <= 2
            )
            assertWrappedAtWordBoundaries(label, layout)
        }

        // The Chinese labels are shorter and must stay on a single line at 100% text.
        composeRule.runOnIdle { chinese.value = true }
        composeRule.waitForIdle()
        for (resId in quickViewLabelResIds) {
            val label = chineseText(resId)
            reveal(hasText(label))
            val layout = quickViewLabelLayout(label)
            assertFalse(
                "the Chinese label \"$label\" is clipped or ellipsized",
                layout.hasVisualOverflow
            )
            assertEquals(
                "the Chinese label \"$label\" must stay on one line",
                1,
                layout.lineCount
            )
        }
    }

    private fun quickViewLabelLayout(label: String): TextLayoutResult {
        val layouts = mutableListOf<TextLayoutResult>()
        composeRule
            .onNodeWithText(label, useUnmergedTree = true)
            .fetchSemanticsNode()
            .config[SemanticsActions.GetTextLayoutResult]
            .action
            ?.invoke(layouts)
        assertTrue("no text layout exposed for \"$label\"", layouts.isNotEmpty())
        return layouts.first()
    }

    private fun assertWrappedAtWordBoundaries(label: String, layout: TextLayoutResult) {
        val lines = (0 until layout.lineCount).map { line ->
            label.substring(
                layout.getLineStart(line),
                layout.getLineEnd(line, visibleEnd = true)
            ).trim()
        }
        assertTrue(
            "\"$label\" must wrap only between whole words, got $lines",
            lines.all { it.isNotEmpty() } && lines.joinToString(" ") == label
        )
    }

    private fun assertGapBeforeCount(label: String, count: String, row: String) {
        val labelNode = composeRule
            .onNodeWithText(label, useUnmergedTree = true)
            .fetchSemanticsNode()
        val countNode = composeRule
            .onNodeWithText(count, useUnmergedTree = true)
            .fetchSemanticsNode()
        val gapDp = (countNode.boundsInRoot.left - labelNode.boundsInRoot.right) /
            labelNode.layoutInfo.density.density
        assertTrue(
            "the $row name and its count must keep at least 8dp between them, got ${gapDp}dp",
            gapDp >= 8f - 0.5f
        )
    }

    @Test
    fun thePrefetchAndClearTagSearchButtonsClearTheMinimumTouchTarget() {
        composeRule.setContent {
            Sidebar(
                activeFilter = NavigationFilter.AllItems,
                collections = listOf(collectionNode(key = "COLLECTION_1", name = "机器学习")),
                tagFilterQuery = "att"
            )
        }

        composeRule
            .onNodeWithContentDescription(text(R.string.sidebar_library_action_prefetch_collection_pdf))
            .assertWidthIsAtLeast(48.dp)
            .assertHeightIsAtLeast(48.dp)

        // The clear button only exists while the tag filter is not empty; it sits at the end of
        // the sidebar's lazy list.
        reveal(hasContentDescription(text(R.string.sidebar_library_action_clear_tag_search)))
        composeRule
            .onNodeWithContentDescription(text(R.string.sidebar_library_action_clear_tag_search))
            .assertWidthIsAtLeast(48.dp)
            .assertHeightIsAtLeast(48.dp)
    }
}

private fun collectionNode(key: String, name: String): CollectionTreeNode = CollectionTreeNode(
    collection = CollectionEntity(key = key, name = name),
    directItemCount = 0,
    recursiveItemCount = 5,
    depth = 0,
    hasChildren = false,
    isExpanded = false
)

/** The production sidebar with inert callbacks; each test varies only the selection it asks about. */
@Composable
private fun Sidebar(
    activeFilter: NavigationFilter,
    collections: List<CollectionTreeNode> = emptyList(),
    tags: List<TagWithCount> = emptyList(),
    counts: SidebarCounts = SidebarCounts(
        allItems = 12,
        unread = 3,
        recentlyRead = 2,
        cached = 1,
        allNotes = 4
    ),
    showAutoTags: Boolean = false,
    showCollapseButton: Boolean = false,
    tagFilterQuery: String = "",
    modifier: Modifier = Modifier
) {
    ZoteroStudyTheme(darkTheme = false) {
        LibrarySidebar(
            activeFilter = activeFilter,
            counts = counts,
            collections = collections,
            tags = tags,
            showAutoTags = showAutoTags,
            tagFilterQuery = tagFilterQuery,
            hasZoteroConfigured = true,
            syncProgress = SyncProgress(),
            syncState = null,
            prefetchState = null,
            showCollapseButton = showCollapseButton,
            onCollapseSidebar = {},
            onSelectFilter = {},
            onToggleCollectionExpand = {},
            onPrefetchCollection = { _, _ -> },
            onCancelPrefetch = {},
            onToggleShowAutoTags = {},
            onTagFilterQueryChange = {},
            onOpenSettings = {},
            modifier = modifier
        )
    }
}
