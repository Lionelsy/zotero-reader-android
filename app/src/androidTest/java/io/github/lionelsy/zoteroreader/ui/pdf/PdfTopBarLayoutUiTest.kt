package io.github.lionelsy.zoteroreader.ui.pdf

import android.content.Context
import android.content.res.Configuration
import android.os.LocaleList
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.requiredHeight
import androidx.compose.foundation.layout.requiredWidth
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.test.assertHeightIsAtLeast
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertWidthIsAtLeast
import androidx.compose.ui.test.getUnclippedBoundsInRoot
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.text.TextLayoutResult
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.DpRect
import androidx.compose.ui.unit.dp
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import io.github.lionelsy.zoteroreader.R
import io.github.lionelsy.zoteroreader.ZoteroOdApplication
import io.github.lionelsy.zoteroreader.data.db.AttachmentEntity
import io.github.lionelsy.zoteroreader.domain.translation.PdfBilingualTargets
import io.github.lionelsy.zoteroreader.ui.theme.ZoteroStudyTheme
import java.util.Locale
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

/**
 * Rendered geometry of the real [PdfTopOverlayBar]: the labels actually painted are measured and
 * fed to the title budget, so at 840dp and 200% text the English toggle labels are shed while the
 * title keeps the minimum width next to the inline capsule and icon toggles; narrower panes move
 * the capsule to the second row; 840dp at 1x keeps the labels; Chinese and the no-pair layout keep
 * their controls and title floor. Bounds, touch targets and painted text style are read from the
 * composed semantics tree.
 */
@RunWith(AndroidJUnit4::class)
class PdfTopBarLayoutUiTest {

    @get:Rule
    val composeRule = createComposeRule()

    private val app: ZoteroOdApplication =
        ApplicationProvider.getApplicationContext<ZoteroOdApplication>()

    private fun localizedContext(locale: Locale): Context {
        val configuration = Configuration(app.resources.configuration).apply {
            setLocales(LocaleList(locale))
        }
        return app.createConfigurationContext(configuration)
    }

    private val englishContext: Context by lazy { localizedContext(Locale.US) }
    private val chineseContext: Context by lazy { localizedContext(Locale.SIMPLIFIED_CHINESE) }

    private val paperTitle =
        "A Deliberately Long Paper Title That Forces The Top Bar Title To Take Its Full Width"

    private val original = AttachmentEntity(
        key = "ORIG",
        parentItemKey = "ITEM",
        title = "Paper",
        filename = "alpha.pdf",
        contentType = "application/pdf"
    )
    private val translation = AttachmentEntity(
        key = "TRANS",
        parentItemKey = "ITEM",
        title = "Translation",
        filename = "beta.pdf",
        contentType = "application/pdf"
    )

    private fun boundsOfText(text: String): DpRect =
        composeRule.onNodeWithText(text, useUnmergedTree = true).getUnclippedBoundsInRoot()

    private fun boundsOfDescription(description: String): DpRect =
        composeRule.onNodeWithContentDescription(description).getUnclippedBoundsInRoot()

    private fun widthDp(bounds: DpRect): Float = (bounds.right - bounds.left).value

    private fun textLayout(text: String): TextLayoutResult {
        val layouts = mutableListOf<TextLayoutResult>()
        composeRule
            .onNodeWithText(text, useUnmergedTree = true)
            .fetchSemanticsNode()
            .config[SemanticsActions.GetTextLayoutResult]
            .action
            ?.invoke(layouts)
        assertTrue("no text layout exposed for \"$text\"", layouts.isNotEmpty())
        return layouts.first()
    }

    private fun assertTitleClearsFloor(
        fontScale: Float,
        message: String
    ): DpRect {
        val titleBounds = boundsOfText(paperTitle)
        val columnWidth = widthDp(titleBounds) + PdfTopBarTitleEndPadding.value
        assertTrue(
            "$message: title column ${columnWidth}dp must keep at least " +
                "${PDF_TOPBAR_MIN_TITLE_WIDTH_DP * fontScale}dp",
            columnWidth + 2f >= PDF_TOPBAR_MIN_TITLE_WIDTH_DP * fontScale
        )
        return titleBounds
    }

    private fun assertWithinWidth(rootWidthDp: Float, vararg bounds: DpRect) {
        for (bounds in bounds) {
            assertTrue("node left ${bounds.left} must stay inside the pane", bounds.left.value >= -1f)
            assertTrue(
                "node right ${bounds.right} must stay inside ${rootWidthDp}dp",
                bounds.right.value <= rootWidthDp + 1f
            )
        }
    }

    @Test
    fun topBarMeasuresPaintedLabelsAndKeepsTitleGeometryAndStyle() {
        val widthDp = mutableStateOf(840)
        val fontScale = mutableStateOf(2f)
        val english = mutableStateOf(true)
        val withPair = mutableStateOf(true)

        composeRule.setContent {
            val context = if (english.value) englishContext else chineseContext
            val configuration = remember(english.value) { context.resources.configuration }
            ZoteroStudyTheme(darkTheme = false) {
                CompositionLocalProvider(
                    LocalContext provides context,
                    LocalConfiguration provides configuration,
                    LocalDensity provides Density(density = 0.5f, fontScale = fontScale.value)
                ) {
                    Box(
                        modifier = Modifier
                            .requiredWidth(widthDp.value.dp)
                            .requiredHeight(300.dp)
                    ) {
                        PdfTopOverlayBar(
                            paperTitle = paperTitle,
                            currentAttachment = original,
                            siblingPdfAttachments = listOf(original, translation),
                            pdfListPair = PdfBilingualTargets(original, translation),
                            originalPdf = if (withPair.value) original else null,
                            bilingualPdf = if (withPair.value) translation else null,
                            canToggleBilingual = withPair.value,
                            isCurrentBilingual = false,
                            switchingAttachmentKey = null,
                            failedSwitchKeys = emptySet(),
                            offlineAttachmentKeys = emptySet(),
                            isExpandedScreen = true,
                            canUseTwoPageSpread = true,
                            isTwoPageSpread = false,
                            showSplitNotes = false,
                            notesAndAnnotationsCount = 3,
                            nightInvert = false,
                            isZoomed = false,
                            onBack = {},
                            onSwitchAttachment = {},
                            onToggleTwoPageSpread = {},
                            onToggleSplitNotes = {},
                            onToggleNightInvert = {},
                            onResetZoom = {},
                            onOpenExternal = {},
                            onRedownload = null
                        )
                    }
                }
            }
        }
        composeRule.waitUntil(5_000) {
            composeRule.onAllNodesWithText(paperTitle).fetchSemanticsNodes().isNotEmpty()
        }
        composeRule.waitForIdle()

        val enBilingual = englishContext.getString(R.string.reader_pdf_viewer_bilingual_capsule)
        val enTwoPage = englishContext.getString(R.string.reader_pdf_viewer_two_page_label)
        val enNotes = englishContext.getString(
            R.string.reader_pdf_viewer_notes_and_annotations_with_count,
            3
        )
        val enTwoPageDesc = englishContext.getString(R.string.reader_pdf_viewer_toggle_two_page)
        val enSplitDesc = englishContext.getString(R.string.reader_pdf_viewer_toggle_split_notes)
        val enBackDesc = englishContext.getString(R.string.reader_pdf_viewer_back)
        val enNightDesc = englishContext.getString(R.string.reader_pdf_viewer_night_invert_on)
        val enMoreDesc = englishContext.getString(R.string.reader_pdf_viewer_more_actions)

        // 840dp, 200% text, English labels with a bilingual capsule: labels are shed, capsule
        // and icon toggles remain inline, and the title keeps its 192dp floor.
        val title840 = assertTitleClearsFloor(2f, "840dp/2x English")
        assertTrue(
            "toggle labels must be shed before the title is squeezed",
            composeRule.onAllNodesWithText(enTwoPage).fetchSemanticsNodes().isEmpty()
        )
        assertTrue(composeRule.onAllNodesWithText(enNotes).fetchSemanticsNodes().isEmpty())
        composeRule.onNodeWithText("PDF").assertIsDisplayed()
            .assertWidthIsAtLeast(48.dp).assertHeightIsAtLeast(48.dp)
        composeRule.onNodeWithText(enBilingual).assertIsDisplayed()
            .assertWidthIsAtLeast(48.dp).assertHeightIsAtLeast(48.dp)
        composeRule.onNodeWithContentDescription(enTwoPageDesc).assertIsDisplayed()
            .assertWidthIsAtLeast(48.dp).assertHeightIsAtLeast(48.dp)
        composeRule.onNodeWithContentDescription(enSplitDesc).assertIsDisplayed()
            .assertWidthIsAtLeast(48.dp).assertHeightIsAtLeast(48.dp)
        composeRule.onNodeWithContentDescription(enNightDesc).assertIsDisplayed()
            .assertWidthIsAtLeast(48.dp).assertHeightIsAtLeast(48.dp)
        composeRule.onNodeWithContentDescription(enMoreDesc).assertIsDisplayed()
            .assertWidthIsAtLeast(48.dp).assertHeightIsAtLeast(48.dp)
        composeRule.onNodeWithContentDescription(enBackDesc).assertIsDisplayed()
            .assertWidthIsAtLeast(48.dp).assertHeightIsAtLeast(48.dp)

        val pdfCapsule840 = composeRule.onNodeWithText("PDF").getUnclippedBoundsInRoot()
        val bilingual840 = composeRule.onNodeWithText(enBilingual).getUnclippedBoundsInRoot()
        val twoPage840 = boundsOfDescription(enTwoPageDesc)
        val split840 = boundsOfDescription(enSplitDesc)
        val night840 = boundsOfDescription(enNightDesc)
        val more840 = boundsOfDescription(enMoreDesc)
        val back840 = boundsOfDescription(enBackDesc)
        assertTrue("the back button must stay left of the title", back840.right <= title840.left + 1.dp)
        assertTrue("the title must stay left of the capsule", title840.right <= pdfCapsule840.left + 1.dp)
        assertTrue(bilingual840.right <= twoPage840.left + 1.dp)
        assertTrue(twoPage840.right <= split840.left + 1.dp)
        assertTrue(split840.right <= night840.left + 1.dp)
        assertTrue(night840.right <= more840.left + 1.dp)
        assertWithinWidth(
            840f,
            back840,
            title840,
            pdfCapsule840,
            bilingual840,
            twoPage840,
            split840,
            night840,
            more840
        )

        val selectedLabelLayout = textLayout("PDF")
        assertEquals(PdfTopBarLabelFontSize, selectedLabelLayout.layoutInput.style.fontSize)
        assertEquals(FontWeight.SemiBold, selectedLabelLayout.layoutInput.style.fontWeight)

        // 600dp, 200% text: the capsule moves to the second row and the title keeps its floor.
        composeRule.runOnIdle {
            widthDp.value = 600
            fontScale.value = 2f
            english.value = true
            withPair.value = true
        }
        composeRule.waitForIdle()
        val title600 = assertTitleClearsFloor(2f, "600dp/2x English")
        val capsule600 = composeRule.onNodeWithText(enBilingual).getUnclippedBoundsInRoot()
        assertTrue(
            "at 600dp/2x the capsule moves below the title row",
            capsule600.top >= title600.bottom - 1.dp
        )
        val twoPage600 = boundsOfDescription(enTwoPageDesc)
        val split600 = boundsOfDescription(enSplitDesc)
        val night600 = boundsOfDescription(enNightDesc)
        val more600 = boundsOfDescription(enMoreDesc)
        assertTrue(title600.right <= twoPage600.left + 1.dp)
        assertTrue(twoPage600.right <= split600.left + 1.dp)
        assertTrue(split600.right <= night600.left + 1.dp)
        assertTrue(night600.right <= more600.left + 1.dp)
        assertWithinWidth(600f, title600, capsule600, twoPage600, split600, night600, more600)
        assertTrue(
            "labels stay shed at 600dp/2x",
            composeRule.onAllNodesWithText(enTwoPage).fetchSemanticsNodes().isEmpty()
        )

        // 840dp at 1x: the labels fit and are painted, and the title keeps its 96dp floor.
        composeRule.runOnIdle {
            widthDp.value = 840
            fontScale.value = 1f
            english.value = true
            withPair.value = true
        }
        composeRule.waitForIdle()
        val title840x1 = assertTitleClearsFloor(1f, "840dp/1x English")
        composeRule.onNodeWithText(enTwoPage).assertIsDisplayed()
        composeRule.onNodeWithText(enNotes).assertIsDisplayed()
        val twoPage840x1 = composeRule.onNodeWithText(enTwoPage).getUnclippedBoundsInRoot()
        assertTrue("the capsule must stay inline at 840dp/1x", title840x1.right <= twoPage840x1.left + 1.dp)

        // Chinese at 840dp/2x keeps its controls and the title floor.
        composeRule.runOnIdle {
            widthDp.value = 840
            fontScale.value = 2f
            english.value = false
            withPair.value = true
        }
        composeRule.waitForIdle()
        val zhBilingual = chineseContext.getString(R.string.reader_pdf_viewer_bilingual_capsule)
        val zhTwoPageDesc = chineseContext.getString(R.string.reader_pdf_viewer_toggle_two_page)
        val zhSplitDesc = chineseContext.getString(R.string.reader_pdf_viewer_toggle_split_notes)
        val zhNightDesc = chineseContext.getString(R.string.reader_pdf_viewer_night_invert_on)
        val zhMoreDesc = chineseContext.getString(R.string.reader_pdf_viewer_more_actions)
        assertTitleClearsFloor(2f, "840dp/2x Chinese")
        composeRule.onNodeWithText(zhBilingual).assertIsDisplayed()
        composeRule.onNodeWithContentDescription(zhTwoPageDesc).assertIsDisplayed()
        composeRule.onNodeWithContentDescription(zhSplitDesc).assertIsDisplayed()
        composeRule.onNodeWithContentDescription(zhNightDesc).assertIsDisplayed()
        composeRule.onNodeWithContentDescription(zhMoreDesc).assertIsDisplayed()

        // Without an effective pair the capsule disappears and the labels fit at 840dp/2x.
        composeRule.runOnIdle {
            widthDp.value = 840
            fontScale.value = 2f
            english.value = true
            withPair.value = false
        }
        composeRule.waitForIdle()
        assertTitleClearsFloor(2f, "840dp/2x English without pair")
        assertTrue(
            "the capsule must disappear when no pair exists",
            composeRule.onAllNodesWithText(enBilingual).fetchSemanticsNodes().isEmpty() &&
                composeRule.onAllNodesWithText("PDF").fetchSemanticsNodes().isEmpty()
        )
        composeRule.onNodeWithText(enTwoPage).assertIsDisplayed()
        composeRule.onNodeWithText(enNotes).assertIsDisplayed()
    }
}
