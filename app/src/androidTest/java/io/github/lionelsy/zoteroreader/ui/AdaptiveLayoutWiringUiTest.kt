package io.github.lionelsy.zoteroreader.ui

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.requiredHeight
import androidx.compose.foundation.layout.requiredWidth
import androidx.compose.material3.windowsizeclass.WindowWidthSizeClass
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.text.TextLayoutResult
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.dp
import androidx.lifecycle.viewModelScope
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import io.github.lionelsy.zoteroreader.R
import io.github.lionelsy.zoteroreader.ResourceAppStrings
import io.github.lionelsy.zoteroreader.ZoteroOdApplication
import io.github.lionelsy.zoteroreader.data.db.AttachmentEntity
import io.github.lionelsy.zoteroreader.data.db.AttachmentWithAnnotations
import io.github.lionelsy.zoteroreader.data.db.ItemCoreDetails
import io.github.lionelsy.zoteroreader.data.db.ItemEntity
import io.github.lionelsy.zoteroreader.data.db.NoteSummaryRow
import io.github.lionelsy.zoteroreader.data.prefs.AppPreferences
import io.github.lionelsy.zoteroreader.data.prefs.InMemoryGeneralPrefsStore
import io.github.lionelsy.zoteroreader.domain.AppDependencies
import io.github.lionelsy.zoteroreader.ui.detail.ItemDetailPane
import io.github.lionelsy.zoteroreader.ui.theme.ZoteroStudyTheme
import kotlinx.coroutines.cancel
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

/**
 * Drives the real [MainScreen] and [ItemDetailPane] to check the adaptive layout wiring:
 *
 * - the workspace resolves its panes from the measured content width (840dp Expanded falls back to
 *   the two-pane split; 1002dp becomes three panes with an inline sidebar), and the list top bar
 *   and sidebar header follow that result when the sidebar is collapsed and expanded;
 * - the detail top bar wraps its action row when the measured width and font scale call for it,
 *   and keeps the actions on one row at the same font scale once the detail is wide enough.
 *
 * The layout is rendered at half density so the full widened workspace fits a phone-sized test
 * window; dp geometry and the font relative scale are unchanged.
 */
@RunWith(AndroidJUnit4::class)
class AdaptiveLayoutWiringUiTest {

    @get:Rule
    val composeRule = createComposeRule()

    private val app: ZoteroOdApplication =
        ApplicationProvider.getApplicationContext<ZoteroOdApplication>()

    private enum class Probe { Workspace, Detail }

    private class Dependencies(
        private val app: ZoteroOdApplication,
        override val prefs: AppPreferences
    ) : AppDependencies by app

    private fun actionDescription(resId: Int): String = app.getString(resId)

    private fun textLayout(label: String): TextLayoutResult {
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

    @Test
    fun mainScreenWiresTheMeasuredWidthPolicyAndDetailTopBarWrapsByWidthAndFontScale() {
        val store = InMemoryGeneralPrefsStore()
        val strings = ResourceAppStrings(app.resources)
        val prefs = AppPreferences.createForTesting(generalStore = store, strings = strings)
        val viewModel = MainViewModel(Dependencies(app, prefs), app)

        val probe = mutableStateOf(Probe.Workspace)
        val workspaceWidth = mutableStateOf(840.dp)
        val detailWidth = mutableStateOf(360.dp)
        val detailFontScale = mutableStateOf(2f)

        val collapse = actionDescription(R.string.sidebar_library_action_collapse_sidebar)
        val expand = actionDescription(R.string.sidebar_list_action_expand_sidebar)
        val openMenu = actionDescription(R.string.sidebar_list_action_open_menu)

        val longTitle =
            "Attention is all you need: a longitudinal study of transformer architectures in " +
                "low-resource settings"
        val core = ItemCoreDetails(
            item = ItemEntity(
                key = "ITEM_1",
                itemType = "journalArticle",
                title = longTitle
            ),
            attachments = listOf(
                AttachmentWithAnnotations(
                    attachment = AttachmentEntity(
                        key = "ATT_1",
                        parentItemKey = "ITEM_1",
                        title = "Paper",
                        filename = "paper.pdf",
                        contentType = "application/pdf"
                    ),
                    annotations = emptyList()
                )
            ),
            tags = emptyList(),
            collections = emptyList()
        )
        val readLabel = app.getString(R.string.reader_item_detail_mark_read)
        val pdfLabel = app.getString(R.string.reader_item_detail_read_pdf)

        try {
            composeRule.setContent {
                when (probe.value) {
                    Probe.Workspace -> {
                        ZoteroStudyTheme(darkTheme = false) {
                            CompositionLocalProvider(
                                LocalDensity provides Density(density = 0.5f, fontScale = 1f)
                            ) {
                                Box(
                                    modifier = Modifier
                                        .requiredWidth(workspaceWidth.value)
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

                    Probe.Detail -> {
                        ZoteroStudyTheme(darkTheme = false) {
                            CompositionLocalProvider(
                                LocalDensity provides Density(
                                    density = 0.5f,
                                    fontScale = detailFontScale.value
                                )
                            ) {
                                Box(
                                    modifier = Modifier
                                        .requiredWidth(detailWidth.value)
                                        .requiredHeight(800.dp)
                                ) {
                                    ItemDetailPane(
                                        itemDetails = ItemDetailsState(
                                            core = core,
                                            noteSummaries = emptyList()
                                        ),
                                        downloadStates = emptyMap(),
                                        downloadWaitNotices = emptyMap(),
                                        showAutoTags = false,
                                        showBackButton = true,
                                        onBack = {},
                                        onToggleReadStatus = {},
                                        onSelectCollection = {},
                                        onSelectTag = {},
                                        onOpenUrl = {},
                                        onOpenAttachmentInReader = { _, _, _ -> },
                                        onOpenAttachmentExternal = { _, _ -> },
                                        onRedownloadAttachment = {},
                                        onRemoveAttachmentCache = {},
                                        onCancelDownload = {},
                                        onOpenNoteFullScreen = { _, _ -> },
                                        onLoadNoteContent = { null },
                                        modifier = Modifier.fillMaxSize(),
                                        selectedItemKey = "ITEM_1",
                                        detailLookup = DetailLookup.Ready(
                                            "ITEM_1",
                                            core,
                                            emptyList<NoteSummaryRow>()
                                        )
                                    )
                                }
                            }
                        }
                    }
                }
            }
            composeRule.waitForIdle()

            // 840dp Expanded: the three-pane detail would be 238dp, so the workspace uses the
            // two-pane split and the sidebar stays a drawer. The list keeps a drawer route.
            composeRule.onNodeWithContentDescription(openMenu).assertIsDisplayed()
            composeRule.onNodeWithContentDescription(expand).assertDoesNotExist()
            composeRule.onNodeWithContentDescription(collapse).assertDoesNotExist()

            // 1002dp Expanded: the detail is 400dp, so the sidebar is laid out inline with its
            // collapse control, and the list no longer needs a drawer or inline expand route.
            composeRule.runOnIdle { workspaceWidth.value = 1002.dp }
            composeRule.waitForIdle()
            composeRule.onNodeWithContentDescription(collapse).assertIsDisplayed()
            composeRule.onNodeWithContentDescription(openMenu).assertDoesNotExist()
            composeRule.onNodeWithContentDescription(expand).assertDoesNotExist()

            // Collapsing the inline sidebar at 1002dp falls back to two panes that still fit a
            // third column: the list offers the inline expand control instead of the drawer menu.
            composeRule.onNodeWithContentDescription(collapse).performClick()
            composeRule.waitForIdle()
            composeRule.onNodeWithContentDescription(expand).assertIsDisplayed()
            composeRule.onNodeWithContentDescription(openMenu).assertDoesNotExist()
            composeRule.onNodeWithContentDescription(collapse).assertDoesNotExist()

            // Expanding it again through the list's inline control restores the three-pane layout.
            composeRule.onNodeWithContentDescription(expand).performClick()
            composeRule.waitForIdle()
            composeRule.onNodeWithContentDescription(collapse).assertIsDisplayed()
            composeRule.onNodeWithContentDescription(expand).assertDoesNotExist()
            composeRule.onNodeWithContentDescription(openMenu).assertDoesNotExist()

            // Detail probe: 360dp at 200% text must wrap the action rows.
            composeRule.runOnIdle { probe.value = Probe.Detail }
            composeRule.waitForIdle()
            val wrappedRead = composeRule
                .onNodeWithText(readLabel, useUnmergedTree = true)
                .fetchSemanticsNode()
                .boundsInRoot
            val wrappedPdf = composeRule
                .onNodeWithText(pdfLabel, useUnmergedTree = true)
                .fetchSemanticsNode()
                .boundsInRoot
            assertTrue(
                "at 360dp + 200% text the PDF action must move below the read toggle " +
                    "(read bottom=${wrappedRead.bottom}, pdf top=${wrappedPdf.top})",
                wrappedPdf.top >= wrappedRead.bottom
            )
            val titleLayout = textLayout(longTitle)
            assertTrue(
                "the long detail title must wrap instead of overflowing",
                !titleLayout.hasVisualOverflow && titleLayout.lineCount >= 2
            )

            // Same 360dp width at 100% text: the actions share one row again, proving the
            // measured font scale reaches the wrap decision.
            composeRule.runOnIdle { detailFontScale.value = 1f }
            composeRule.waitForIdle()
            val singleRead = composeRule
                .onNodeWithText(readLabel, useUnmergedTree = true)
                .fetchSemanticsNode()
                .boundsInRoot
            val singlePdf = composeRule
                .onNodeWithText(pdfLabel, useUnmergedTree = true)
                .fetchSemanticsNode()
                .boundsInRoot
            assertTrue(
                "at 360dp + 100% text the read and PDF actions must share a row " +
                    "(read=$singleRead, pdf=$singlePdf)",
                singleRead.top < singlePdf.bottom && singlePdf.top < singleRead.bottom
            )
            assertTrue(
                "the PDF action stays to the right of the read toggle on the shared row",
                singlePdf.center.x > singleRead.center.x
            )

            // 720dp at 200% text: just above the font-scaled wrap threshold, so the measured
            // width decides and the actions share one row even at the larger font scale.
            composeRule.runOnIdle {
                detailWidth.value = 720.dp
                detailFontScale.value = 2f
            }
            composeRule.waitForIdle()
            val wideRead = composeRule
                .onNodeWithText(readLabel, useUnmergedTree = true)
                .fetchSemanticsNode()
                .boundsInRoot
            val widePdf = composeRule
                .onNodeWithText(pdfLabel, useUnmergedTree = true)
                .fetchSemanticsNode()
                .boundsInRoot
            assertTrue(
                "at 720dp + 200% text the read and PDF actions must share a row " +
                    "(read=$wideRead, pdf=$widePdf)",
                wideRead.top < widePdf.bottom && widePdf.top < wideRead.bottom
            )
            assertTrue(
                "the PDF action stays to the right of the read toggle when the detail is wide",
                widePdf.center.x > wideRead.center.x
            )
        } finally {
            viewModel.viewModelScope.cancel()
        }
    }
}
