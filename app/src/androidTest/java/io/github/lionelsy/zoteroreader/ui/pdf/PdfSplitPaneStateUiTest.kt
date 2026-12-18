package io.github.lionelsy.zoteroreader.ui.pdf

import android.content.res.Configuration
import androidx.activity.ComponentActivity
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.requiredHeight
import androidx.compose.foundation.layout.requiredWidth
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.assertIsNotSelected
import androidx.compose.ui.test.assertIsSelected
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.StateRestorationTester
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onAllNodesWithContentDescription
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.performClick
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.dp
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import io.github.lionelsy.zoteroreader.R
import io.github.lionelsy.zoteroreader.ZoteroOdApplication
import io.github.lionelsy.zoteroreader.data.db.AttachmentEntity
import io.github.lionelsy.zoteroreader.data.db.NoteSummaryRow
import io.github.lionelsy.zoteroreader.ui.theme.ZoteroStudyTheme
import java.io.File
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

/**
 * Rendered wiring checks for the split-notes selection memory and the width-gated two-page-spread
 * preference in the real [PdfViewerScreen].
 *
 * A missing PDF file keeps the viewer in its error state, where the top overlay bar and the split
 * notes pane are still composed, so these tests drive the real Compose wiring without a renderer:
 *
 * - the spread preference survives state restoration, hides the entry on narrow/folded widths
 *   without losing the choice, and rejects toggling off;
 * - a remembered split-pane note survives a new notes emission, the pane leaving and re-entering
 *   composition, and state restoration.
 */
@RunWith(AndroidJUnit4::class)
class PdfSplitPaneStateUiTest {

    @get:Rule
    val composeRule = createAndroidComposeRule<ComponentActivity>()

    private val app: ZoteroOdApplication =
        ApplicationProvider.getApplicationContext<ZoteroOdApplication>()

    private fun attachment(key: String = "A11Y_ATTACHMENT") = AttachmentEntity(
        key = key,
        parentItemKey = "A11Y_PARENT",
        title = "Paper",
        filename = "paper.pdf",
        contentType = "application/pdf"
    )

    private fun missingPdfFile(): File =
        File(app.cacheDir, "missing-pane-${System.nanoTime()}.pdf").also { it.delete() }

    private fun chipMatcher(title: String): SemanticsMatcher =
        hasText(title) and SemanticsMatcher.keyIsDefined(SemanticsProperties.Selected)

    @Test
    fun spreadPreferenceSurvivesRecreationAndFollowsTheWindowWidthPolicy() {
        val width = mutableStateOf(900)
        val twoPageToggles = mutableListOf<Boolean>()
        val pdfAttachment = attachment()
        val pdfFile = missingPdfFile()
        val restorationTester = StateRestorationTester(composeRule)
        val twoPageDescription = app.getString(R.string.reader_pdf_viewer_toggle_two_page)

        restorationTester.setContent {
            ZoteroStudyTheme(darkTheme = false) {
                val configuration = remember(width.value) {
                    Configuration(app.resources.configuration).apply {
                        screenWidthDp = width.value
                    }
                }
                CompositionLocalProvider(
                    LocalDensity provides Density(density = 0.5f, fontScale = 1f),
                    LocalConfiguration provides configuration
                ) {
                    Box(
                        modifier = Modifier
                            .requiredWidth(width.value.dp)
                            .requiredHeight(600.dp)
                    ) {
                        PdfViewerScreen(
                            paperTitle = "Paper",
                            siblingPdfAttachments = listOf(pdfAttachment),
                            currentAttachment = pdfAttachment,
                            pdfFile = pdfFile,
                            isExpandedScreen = true,
                            initialShowSplitNotes = false,
                            initialTwoPageSpread = false,
                            onSwitchAttachment = {},
                            onPageChanged = { _, _ -> },
                            onOpenExternal = {},
                            onBack = {},
                            onToggleTwoPageSpread = { twoPageToggles += it }
                        )
                    }
                }
            }
        }

        composeRule.waitUntil(10_000) {
            composeRule.onAllNodesWithContentDescription(twoPageDescription)
                .fetchSemanticsNodes()
                .isNotEmpty()
        }
        composeRule.waitForIdle()
        composeRule
            .onNodeWithContentDescription(twoPageDescription)
            .assertIsNotSelected()
            .performClick()
        composeRule.waitForIdle()
        composeRule
            .onNodeWithContentDescription(twoPageDescription)
            .assertIsSelected()
        composeRule.runOnIdle {
            assertEquals(
                "turning the spread on must report true",
                listOf(true),
                twoPageToggles
            )
        }

        restorationTester.emulateSavedInstanceStateRestore()
        composeRule.waitUntil(10_000) {
            composeRule.onAllNodesWithContentDescription(twoPageDescription)
                .fetchSemanticsNodes()
                .isNotEmpty()
        }
        composeRule.waitForIdle()
        composeRule
            .onNodeWithContentDescription(twoPageDescription)
            .assertIsSelected()

        composeRule.runOnIdle { width.value = 400 }
        composeRule.waitForIdle()
        composeRule
            .onNodeWithContentDescription(twoPageDescription)
            .assertDoesNotExist()
        composeRule.runOnIdle { width.value = 839 }
        composeRule.waitForIdle()
        composeRule
            .onNodeWithContentDescription(twoPageDescription)
            .assertDoesNotExist()
        composeRule.runOnIdle { width.value = 840 }
        composeRule.waitUntil(10_000) {
            composeRule.onAllNodesWithContentDescription(twoPageDescription)
                .fetchSemanticsNodes()
                .isNotEmpty()
        }
        composeRule.waitForIdle()
        composeRule
            .onNodeWithContentDescription(twoPageDescription)
            .assertIsSelected()

        composeRule.onNodeWithContentDescription(twoPageDescription).performClick()
        composeRule.waitForIdle()
        composeRule
            .onNodeWithContentDescription(twoPageDescription)
            .assertIsNotSelected()
        composeRule.runOnIdle {
            assertEquals(
                "turning the spread off must report false",
                listOf(true, false),
                twoPageToggles
            )
        }

        restorationTester.emulateSavedInstanceStateRestore()
        composeRule.waitUntil(10_000) {
            composeRule.onAllNodesWithContentDescription(twoPageDescription)
                .fetchSemanticsNodes()
                .isNotEmpty()
        }
        composeRule.waitForIdle()
        composeRule
            .onNodeWithContentDescription(twoPageDescription)
            .assertIsNotSelected()
    }

    @Test
    fun rememberedNoteSelectionSurvivesPaneRebuildReEmissionAndRecreation() {
        val width = mutableStateOf(1000)
        val expanded = mutableStateOf(true)
        val notesState = mutableStateOf(
            listOf(
                NoteSummaryRow(key = "NOTE_1", parentItemKey = "A11Y_PARENT", title = "First note"),
                NoteSummaryRow(key = "NOTE_2", parentItemKey = "A11Y_PARENT", title = "Second note")
            )
        )
        val pdfAttachment = attachment()
        val pdfFile = missingPdfFile()
        val restorationTester = StateRestorationTester(composeRule)
        val splitTitle = app.getString(R.string.reader_pdf_viewer_split_title)

        restorationTester.setContent {
            ZoteroStudyTheme(darkTheme = false) {
                val configuration = remember(width.value) {
                    Configuration(app.resources.configuration).apply {
                        screenWidthDp = width.value
                    }
                }
                CompositionLocalProvider(
                    LocalDensity provides Density(density = 0.5f, fontScale = 1f),
                    LocalConfiguration provides configuration
                ) {
                    Box(
                        modifier = Modifier
                            .requiredWidth(width.value.dp)
                            .requiredHeight(600.dp)
                    ) {
                        PdfViewerScreen(
                            paperTitle = "Paper",
                            siblingPdfAttachments = listOf(pdfAttachment),
                            currentAttachment = pdfAttachment,
                            pdfFile = pdfFile,
                            notes = notesState.value,
                            isExpandedScreen = expanded.value,
                            initialShowSplitNotes = true,
                            initialTwoPageSpread = false,
                            onSwitchAttachment = {},
                            onPageChanged = { _, _ -> },
                            onOpenExternal = {},
                            onBack = {}
                        )
                    }
                }
            }
        }

        composeRule.waitUntil(10_000) {
            composeRule.onAllNodesWithText(splitTitle).fetchSemanticsNodes().isNotEmpty()
        }
        composeRule.waitForIdle()
        composeRule.onNode(chipMatcher("First note")).assertIsSelected()
        composeRule.onNode(chipMatcher("Second note")).assertIsNotSelected()

        composeRule.onNode(chipMatcher("Second note")).performClick()
        composeRule.waitForIdle()
        composeRule.onNode(chipMatcher("Second note")).assertIsSelected()
        composeRule.onNode(chipMatcher("First note")).assertIsNotSelected()

        // A new list instance and order, as a sync/Room re-emission produces, must not reset the
        // remembered selection to the first note.
        composeRule.runOnIdle {
            notesState.value = listOf(
                notesState.value[1].copy(),
                notesState.value[0].copy()
            )
        }
        composeRule.waitForIdle()
        composeRule.onNode(chipMatcher("Second note")).assertIsSelected()
        composeRule.onNode(chipMatcher("First note")).assertIsNotSelected()

        // Folding removes the split pane from composition; unfolding brings it back.
        composeRule.runOnIdle { expanded.value = false }
        composeRule.waitUntil(5_000) {
            composeRule.onAllNodesWithText(splitTitle).fetchSemanticsNodes().isEmpty()
        }
        composeRule.runOnIdle { expanded.value = true }
        composeRule.waitUntil(10_000) {
            composeRule.onAllNodesWithText(splitTitle).fetchSemanticsNodes().isNotEmpty()
        }
        composeRule.waitForIdle()
        composeRule.onNode(chipMatcher("Second note")).assertIsSelected()
        composeRule.onNode(chipMatcher("First note")).assertIsNotSelected()

        restorationTester.emulateSavedInstanceStateRestore()
        composeRule.waitUntil(10_000) {
            composeRule.onAllNodesWithText(splitTitle).fetchSemanticsNodes().isNotEmpty()
        }
        composeRule.waitForIdle()
        composeRule.onNode(chipMatcher("Second note")).assertIsSelected()
        composeRule.onNode(chipMatcher("First note")).assertIsNotSelected()

        composeRule.onNode(chipMatcher("First note")).performClick()
        composeRule.waitForIdle()
        composeRule.onNode(chipMatcher("First note")).assertIsSelected()
        composeRule.onNode(chipMatcher("Second note")).assertIsNotSelected()
    }
}
