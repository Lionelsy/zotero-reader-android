package io.github.lionelsy.zoteroreader.ui.pdf

import android.content.res.Configuration
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.requiredHeight
import androidx.compose.foundation.layout.requiredWidth
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.assert
import androidx.compose.ui.test.assertHeightIsAtLeast
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.assertIsNotSelected
import androidx.compose.ui.test.assertIsSelected
import androidx.compose.ui.test.assertWidthIsAtLeast
import androidx.compose.ui.test.hasAnyAncestor
import androidx.compose.ui.test.hasContentDescription
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.isPopup
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onAllNodesWithContentDescription
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.performClick
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.dp
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import io.github.lionelsy.zoteroreader.R
import io.github.lionelsy.zoteroreader.ZoteroOdApplication
import io.github.lionelsy.zoteroreader.data.db.AttachmentEntity
import io.github.lionelsy.zoteroreader.ui.theme.ZoteroStudyTheme
import java.io.ByteArrayOutputStream
import java.io.File
import java.util.Locale
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

/**
 * Rendered accessibility coverage for the real [PdfViewerScreen] chrome on a narrow split pane.
 *
 * A real five-page PDF is opened with the split notes pane already open on an 840dp expanded
 * window at 250% text. The title budget then sheds the mode toggles into the overflow menu, so a
 * single test drives:
 *
 * - the bottom page scrubber: spoken label, page state, previous/next accessibility actions and
 *   48dp turn buttons that actually page through the document;
 * - the overflow menu: selected state of the two-page spread and split-notes entries, the
 *   current attachment mark in the PDF picker and the external-reader callback;
 * - the two-page entry switching the effective spread on and suspending the split pane, after
 *   which the inline toggle appears selected.
 */
@RunWith(AndroidJUnit4::class)
class PdfReaderAccessibilityUiTest {

    @get:Rule
    val composeRule = createComposeRule()

    private val app: ZoteroOdApplication =
        ApplicationProvider.getApplicationContext<ZoteroOdApplication>()

    private fun multiPagePdf(pageCount: Int): ByteArray {
        val objects = mutableListOf<String>()
        objects += "<< /Type /Catalog /Pages 2 0 R >>"
        val pageObjects = (0 until pageCount).map { 3 + it * 2 }
        val contentObjects = (0 until pageCount).map { 4 + it * 2 }
        val fontObject = 3 + pageCount * 2
        objects += "<< /Type /Pages /Kids [${pageObjects.joinToString(" ") { "$it 0 R" }}] " +
            "/Count $pageCount >>"
        for (index in 0 until pageCount) {
            val content = "BT /F1 12 Tf 20 100 Td (Page ${index + 1}) Tj ET"
            objects += "<< /Type /Page /Parent 2 0 R /MediaBox [0 0 100 300] " +
                "/Resources << /Font << /F1 $fontObject 0 R >> >> " +
                "/Contents ${contentObjects[index]} 0 R >>"
            objects += "<< /Length ${content.length} >>\nstream\n$content\nendstream"
        }
        objects += "<< /Type /Font /Subtype /Type1 /BaseFont /Helvetica >>"
        val out = ByteArrayOutputStream()
        out.write("%PDF-1.4\n".toByteArray(Charsets.US_ASCII))
        val offsets = IntArray(objects.size)
        objects.forEachIndexed { index, body ->
            offsets[index] = out.size()
            out.write("${index + 1} 0 obj\n$body\nendobj\n".toByteArray(Charsets.US_ASCII))
        }
        val xrefOffset = out.size()
        out.write("xref\n0 ${objects.size + 1}\n".toByteArray(Charsets.US_ASCII))
        out.write("0000000000 65535 f \n".toByteArray(Charsets.US_ASCII))
        offsets.forEach { offset ->
            out.write(
                String.format(Locale.US, "%010d 00000 n \n", offset)
                    .toByteArray(Charsets.US_ASCII)
            )
        }
        val trailer = "trailer\n<< /Size ${objects.size + 1} /Root 1 0 R >>\n" +
            "startxref\n$xrefOffset\n%%EOF\n"
        out.write(trailer.toByteArray(Charsets.US_ASCII))
        return out.toByteArray()
    }

    @Test
    fun readerChromeExposesNavigationLabelsSelectionAnd48DpTargets() {
        val pdfFile = File(app.cacheDir, "a11y-alpha-${System.nanoTime()}.pdf")
        val betaFile = File(app.cacheDir, "a11y-beta-${System.nanoTime()}.pdf")
        val alpha = AttachmentEntity(
            key = "A11Y_ALPHA",
            parentItemKey = "A11Y_ITEM",
            title = "Alpha",
            filename = "alpha.pdf",
            contentType = "application/pdf",
            totalPages = 5
        )
        val beta = AttachmentEntity(
            key = "A11Y_BETA",
            parentItemKey = "A11Y_ITEM",
            title = "Beta",
            filename = "beta.pdf",
            contentType = "application/pdf",
            totalPages = 2
        )
        val viewerConfiguration = Configuration(app.resources.configuration).apply {
            screenWidthDp = 840
        }
        var openedExternal: File? = null
        val twoPageToggles = mutableListOf<Boolean>()
        val splitToggles = mutableListOf<Boolean>()

        try {
            pdfFile.writeBytes(multiPagePdf(5))
            betaFile.writeBytes(multiPagePdf(2))
            composeRule.setContent {
                ZoteroStudyTheme(darkTheme = false) {
                    CompositionLocalProvider(
                        LocalDensity provides Density(density = 0.5f, fontScale = 2.5f),
                        LocalConfiguration provides viewerConfiguration
                    ) {
                        Box(
                            modifier = Modifier
                                .requiredWidth(840.dp)
                                .requiredHeight(1200.dp)
                        ) {
                            PdfViewerScreen(
                                paperTitle = "Paper",
                                siblingPdfAttachments = listOf(alpha, beta),
                                currentAttachment = alpha,
                                pdfFile = pdfFile,
                                isExpandedScreen = true,
                                initialShowSplitNotes = true,
                                initialTwoPageSpread = false,
                                onSwitchAttachment = {},
                                onPageChanged = { _, _ -> },
                                onOpenExternal = { openedExternal = it },
                                onBack = {},
                                onToggleTwoPageSpread = { twoPageToggles += it },
                                onToggleSplitNotes = { splitToggles += it }
                            )
                        }
                    }
                }
            }

            val pageNavigationDescription =
                app.getString(R.string.reader_pdf_viewer_page_navigation)
            val previousPageLabel = app.getString(R.string.reader_pdf_viewer_previous_page)
            val nextPageLabel = app.getString(R.string.reader_pdf_viewer_next_page)
            val pageOneLabel = app.getString(
                R.string.reader_pdf_viewer_page_of_pages_current,
                1,
                5
            )
            val pageTwoLabel = app.getString(
                R.string.reader_pdf_viewer_page_of_pages_current,
                2,
                5
            )
            val pageFourLabel = app.getString(
                R.string.reader_pdf_viewer_page_of_pages_current,
                4,
                5
            )

            composeRule.waitUntil(15_000) {
                composeRule.onAllNodesWithContentDescription(pageNavigationDescription)
                    .fetchSemanticsNodes()
                    .isNotEmpty()
            }
            composeRule.waitForIdle()

            val slider = composeRule.onNodeWithContentDescription(pageNavigationDescription)
            slider
                .assertHeightIsAtLeast(48.dp)
                .assert(
                    SemanticsMatcher.expectValue(
                        SemanticsProperties.StateDescription,
                        pageOneLabel
                    )
                )
            val sliderConfig = slider.fetchSemanticsNode().config
            assertEquals(
                "the scrubber must announce itself as page navigation",
                pageNavigationDescription,
                sliderConfig[SemanticsProperties.ContentDescription].single()
            )
            val customActions = sliderConfig[SemanticsActions.CustomActions]
            assertEquals(
                listOf(previousPageLabel, nextPageLabel),
                customActions.map { it.label }
            )
            val combinedScrubberMatcher =
                hasContentDescription(pageNavigationDescription) and
                    SemanticsMatcher.keyIsDefined(SemanticsProperties.ProgressBarRangeInfo) and
                    SemanticsMatcher.keyIsDefined(SemanticsActions.SetProgress)
            assertEquals(
                "the labeled scrubber node must expose slider progress and SetProgress",
                1,
                composeRule.onAllNodes(combinedScrubberMatcher).fetchSemanticsNodes().size
            )
            assertEquals(
                "the scrubber must not expose a descendant progress node",
                0,
                composeRule.onAllNodes(
                    hasAnyAncestor(hasContentDescription(pageNavigationDescription)) and
                        SemanticsMatcher.keyIsDefined(SemanticsProperties.ProgressBarRangeInfo)
                ).fetchSemanticsNodes().size
            )
            val initialRange = sliderConfig[SemanticsProperties.ProgressBarRangeInfo]
            assertEquals(0f, initialRange.current, 0.001f)
            assertEquals(0f, initialRange.range.start, 0.001f)
            assertEquals(4f, initialRange.range.endInclusive, 0.001f)
            assertEquals(
                "the page scrubber must expose discrete one-page steps",
                3,
                initialRange.steps
            )

            fun scrubberSetProgressAction(): (Float) -> Boolean = checkNotNull(
                slider.fetchSemanticsNode()
                    .config[SemanticsActions.SetProgress]
                    .action
            ) { "the scrubber must expose a SetProgress action" }
            fun scrubberRangeInfo() = slider.fetchSemanticsNode()
                .config[SemanticsProperties.ProgressBarRangeInfo]

            // Accessibility services request fractional increments for a continuous range;
            // a sub-page request must still advance at least one page instead of rounding back.
            val fractionalAction = scrubberSetProgressAction()
            var fractionalHandled = false
            composeRule.runOnIdle { fractionalHandled = fractionalAction(0.2f) }
            assertTrue(
                "a fractional forward SetProgress must be handled",
                fractionalHandled
            )
            composeRule.waitUntil(10_000) {
                composeRule.onAllNodes(
                    hasContentDescription(pageNavigationDescription) and
                        SemanticsMatcher.expectValue(
                            SemanticsProperties.StateDescription,
                            pageTwoLabel
                        )
                ).fetchSemanticsNodes().isNotEmpty()
            }
            composeRule.waitForIdle()
            assertEquals(
                "a fractional increment must advance to the next page",
                1f,
                scrubberRangeInfo().current,
                0.001f
            )

            val noOpAction = scrubberSetProgressAction()
            var noOpHandled = true
            composeRule.runOnIdle { noOpHandled = noOpAction(1f) }
            assertFalse("SetProgress to the current page must not be handled", noOpHandled)
            val outOfRangeAction = scrubberSetProgressAction()
            var outOfRangeHandled = true
            composeRule.runOnIdle { outOfRangeHandled = outOfRangeAction(5f) }
            assertFalse(
                "SetProgress outside the page range must not be handled",
                outOfRangeHandled
            )
            assertEquals(1f, scrubberRangeInfo().current, 0.001f)

            val setProgressAction = scrubberSetProgressAction()
            var progressHandled = false
            composeRule.runOnIdle { progressHandled = setProgressAction(3f) }
            assertTrue("the scrubber SetProgress action must be handled", progressHandled)
            composeRule.waitUntil(10_000) {
                composeRule.onAllNodes(
                    hasContentDescription(pageNavigationDescription) and
                        SemanticsMatcher.expectValue(
                            SemanticsProperties.StateDescription,
                            pageFourLabel
                        )
                ).fetchSemanticsNodes().isNotEmpty()
            }
            composeRule.waitForIdle()
            assertEquals(
                "SetProgress must move the scrubber to the requested page",
                3f,
                scrubberRangeInfo().current,
                0.001f
            )
            val resetProgressAction = scrubberSetProgressAction()
            var resetHandled = false
            composeRule.runOnIdle { resetHandled = resetProgressAction(0f) }
            assertTrue("the scrubber SetProgress reset must be handled", resetHandled)
            composeRule.waitUntil(10_000) {
                composeRule.onAllNodes(
                    hasContentDescription(pageNavigationDescription) and
                        SemanticsMatcher.expectValue(
                            SemanticsProperties.StateDescription,
                            pageOneLabel
                        )
                ).fetchSemanticsNodes().isNotEmpty()
            }
            composeRule.waitForIdle()
            assertEquals(
                "resetting the scrubber via SetProgress must return to the first page",
                0f,
                scrubberRangeInfo().current,
                0.001f
            )

            composeRule
                .onNodeWithContentDescription(previousPageLabel)
                .assertWidthIsAtLeast(48.dp)
                .assertHeightIsAtLeast(48.dp)
                .assertIsNotEnabled()
            composeRule
                .onNodeWithContentDescription(nextPageLabel)
                .assertWidthIsAtLeast(48.dp)
                .assertHeightIsAtLeast(48.dp)
                .assertIsEnabled()
                .performClick()

            composeRule.waitUntil(10_000) {
                composeRule.onAllNodes(
                    hasContentDescription(pageNavigationDescription) and
                        SemanticsMatcher.expectValue(
                            SemanticsProperties.StateDescription,
                            pageTwoLabel
                        )
                ).fetchSemanticsNodes().isNotEmpty()
            }
            composeRule.waitForIdle()

            val previousAction = composeRule
                .onNodeWithContentDescription(pageNavigationDescription)
                .fetchSemanticsNode()
                .config[SemanticsActions.CustomActions]
                .first { it.label == previousPageLabel }
            var handled = false
            composeRule.runOnIdle { handled = previousAction.action() }
            assertTrue("the previous-page accessibility action must be handled", handled)
            composeRule.waitUntil(10_000) {
                composeRule.onAllNodes(
                    hasContentDescription(pageNavigationDescription) and
                        SemanticsMatcher.expectValue(
                            SemanticsProperties.StateDescription,
                            pageOneLabel
                        )
                ).fetchSemanticsNodes().isNotEmpty()
            }
            composeRule.waitForIdle()

            val moreActionsDescription = app.getString(R.string.reader_pdf_viewer_more_actions)
            val twoPageSpreadLabel = app.getString(R.string.reader_pdf_viewer_two_page_spread)
            val splitNotesLabel = app.getString(R.string.reader_pdf_viewer_split_notes)
            val openExternalLabel = app.getString(R.string.reader_pdf_viewer_open_external)
            val popupItem: (String) -> SemanticsMatcher = { label ->
                hasText(label) and hasAnyAncestor(isPopup())
            }

            composeRule.onNodeWithContentDescription(moreActionsDescription).performClick()
            composeRule.waitUntil(5_000) {
                composeRule.onAllNodes(popupItem(twoPageSpreadLabel))
                    .fetchSemanticsNodes()
                    .isNotEmpty()
            }
            composeRule.waitForIdle()

            composeRule.onNode(popupItem(twoPageSpreadLabel)).assertIsNotSelected()
            composeRule.onNode(popupItem(splitNotesLabel)).assertIsSelected()
            composeRule.onNode(popupItem("alpha.pdf")).assertIsSelected()
            composeRule.onNode(popupItem("beta.pdf")).assertIsNotSelected()

            composeRule.onNode(popupItem(openExternalLabel)).performClick()
            composeRule.waitForIdle()
            composeRule.runOnIdle {
                assertEquals(
                    "the overflow external-reader entry must open the current PDF",
                    pdfFile,
                    openedExternal
                )
            }

            composeRule.onNodeWithContentDescription(moreActionsDescription).performClick()
            composeRule.waitUntil(5_000) {
                composeRule.onAllNodes(popupItem(twoPageSpreadLabel))
                    .fetchSemanticsNodes()
                    .isNotEmpty()
            }
            composeRule.waitForIdle()
            composeRule.onNode(popupItem(twoPageSpreadLabel)).performClick()
            composeRule.waitForIdle()
            composeRule.runOnIdle {
                assertEquals(
                    "tapping the spread entry must request two-page mode",
                    listOf(true),
                    twoPageToggles
                )
                assertEquals(
                    "turning two-page mode on must suspend the split notes pane",
                    listOf(false),
                    splitToggles
                )
            }

            val twoPageToggleDescription =
                app.getString(R.string.reader_pdf_viewer_toggle_two_page)
            val splitToggleDescription =
                app.getString(R.string.reader_pdf_viewer_toggle_split_notes)
            composeRule.waitUntil(10_000) {
                composeRule.onAllNodes(
                    hasContentDescription(twoPageToggleDescription) and
                        SemanticsMatcher.keyIsDefined(SemanticsProperties.Selected)
                ).fetchSemanticsNodes().isNotEmpty()
            }
            composeRule.waitForIdle()
            composeRule
                .onNodeWithContentDescription(twoPageToggleDescription)
                .assertIsSelected()
            composeRule
                .onNodeWithContentDescription(splitToggleDescription)
                .assertIsNotSelected()

            val firstSpreadLabel = app.getString(
                R.string.reader_pdf_viewer_page_range_of_pages,
                1,
                2,
                5
            )
            val secondSpreadLabel = app.getString(
                R.string.reader_pdf_viewer_page_range_of_pages,
                3,
                4,
                5
            )
            val lastPageLabel = app.getString(
                R.string.reader_pdf_viewer_page_of_pages_current,
                5,
                5
            )
            composeRule.waitUntil(10_000) {
                composeRule.onAllNodes(
                    hasContentDescription(pageNavigationDescription) and
                        SemanticsMatcher.expectValue(
                            SemanticsProperties.StateDescription,
                            firstSpreadLabel
                        )
                ).fetchSemanticsNodes().isNotEmpty()
            }
            composeRule.waitForIdle()
            val spreadRange = scrubberRangeInfo()
            assertEquals(0f, spreadRange.current, 0.001f)
            assertEquals(0f, spreadRange.range.start, 0.001f)
            assertEquals(2f, spreadRange.range.endInclusive, 0.001f)
            assertEquals(1, spreadRange.steps)

            val spreadProgressAction = scrubberSetProgressAction()
            var spreadHandled = false
            composeRule.runOnIdle { spreadHandled = spreadProgressAction(1f) }
            assertTrue(
                "SetProgress must advance by a spread row in two-page mode",
                spreadHandled
            )
            composeRule.waitUntil(10_000) {
                composeRule.onAllNodes(
                    hasContentDescription(pageNavigationDescription) and
                        SemanticsMatcher.expectValue(
                            SemanticsProperties.StateDescription,
                            secondSpreadLabel
                        )
                ).fetchSemanticsNodes().isNotEmpty()
            }
            composeRule.waitForIdle()
            assertEquals(1f, scrubberRangeInfo().current, 0.001f)

            val nextSpreadLabel =
                app.getString(R.string.reader_pdf_viewer_next_spread)
            composeRule
                .onNodeWithContentDescription(nextSpreadLabel)
                .assertIsEnabled()
                .performClick()
            composeRule.waitUntil(10_000) {
                composeRule.onAllNodes(
                    hasContentDescription(pageNavigationDescription) and
                        SemanticsMatcher.expectValue(
                            SemanticsProperties.StateDescription,
                            lastPageLabel
                        )
                ).fetchSemanticsNodes().isNotEmpty()
            }
            composeRule.waitForIdle()
            assertEquals(2f, scrubberRangeInfo().current, 0.001f)
        } finally {
            pdfFile.delete()
            betaFile.delete()
        }
    }
}
