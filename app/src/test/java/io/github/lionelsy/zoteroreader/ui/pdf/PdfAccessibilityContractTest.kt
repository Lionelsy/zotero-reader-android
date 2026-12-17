package io.github.lionelsy.zoteroreader.ui.pdf

import io.github.lionelsy.zoteroreader.R
import io.github.lionelsy.zoteroreader.ResourceFileAppStrings
import io.github.lionelsy.zoteroreader.ui.theme.DarkPdfReaderPalette
import io.github.lionelsy.zoteroreader.ui.theme.LightPdfReaderPalette
import io.github.lionelsy.zoteroreader.ui.theme.PdfReaderAccessibility
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/**
 * Accessibility contract for the built-in PDF reader and the detail pane.
 *
 * Two kinds of checks live here:
 * - WCAG math against the actual ARGB tokens the reader paints (pure JVM, no Compose runtime).
 * - Source contracts for Compose semantics that plain JVM tests cannot instantiate. Each one pins
 *   the spoken label / selected state / >=48dp layout target so a future refactor cannot silently
 *   turn an accessible control back into an unlabelled, sub-48dp, colour-only one.
 */
class PdfAccessibilityContractTest {

    private val strings = ResourceFileAppStrings()

    private fun source(relativePath: String): String {
        val file = File("src/main/java/io/github/lionelsy/zoteroreader/$relativePath")
        assertTrue("missing source file: ${file.absolutePath}", file.exists())
        return file.readText().replace("\r\n", "\n")
    }

    private fun blockAfter(source: String, marker: String, maxChars: Int = 12_000): String {
        val start = source.indexOf(marker)
        assertTrue("missing source marker: $marker", start >= 0)
        return source.substring(start, minOf(source.length, start + maxChars))
    }

    private fun occurrences(haystack: String, needle: String): Int {
        var count = 0
        var index = haystack.indexOf(needle)
        while (index >= 0) {
            count++
            index = haystack.indexOf(needle, index + needle.length)
        }
        return count
    }

    private val minTouchTarget = "PdfReaderAccessibility.MIN_TOUCH_TARGET_DP.dp"

    @Test
    fun pagePlaceholderLabelClearsWcagAaInLightAndNight() {
        val light = PdfReaderAccessibility.contrastRatio(
            PdfReaderAccessibility.pagePlaceholderLabelLightArgb,
            PdfReaderAccessibility.pagePlaceholderSurfaceLightArgb
        )
        val night = PdfReaderAccessibility.contrastRatio(
            PdfReaderAccessibility.pagePlaceholderLabelNightArgb,
            PdfReaderAccessibility.pagePlaceholderSurfaceNightArgb
        )

        assertTrue(
            "11sp light page placeholder must be >= 4.5:1, measured ${"%.2f".format(light)}:1",
            light >= PdfReaderAccessibility.MIN_TEXT_CONTRAST_RATIO
        )
        assertTrue(
            "11sp night page placeholder must be >= 4.5:1, measured ${"%.2f".format(night)}:1",
            night >= PdfReaderAccessibility.MIN_TEXT_CONTRAST_RATIO
        )

        // Pin the regression itself: both previous colors failed the same threshold.
        assertFalse(
            "the old light #9A9388 was only 3.04:1",
            PdfReaderAccessibility.meetsMinimumTextContrast(
                0xFF9A9388.toInt(),
                PdfReaderAccessibility.pagePlaceholderSurfaceLightArgb
            )
        )
        assertFalse(
            "the old night #778191 was only 4.46:1",
            PdfReaderAccessibility.meetsMinimumTextContrast(
                0xFF778191.toInt(),
                PdfReaderAccessibility.pagePlaceholderSurfaceNightArgb
            )
        )
    }

    @Test
    fun accessibilityTokensMatchAndroidAndWcagMinimums() {
        assertTrue(
            "interactive controls must keep a >=48dp layout target",
            PdfReaderAccessibility.MIN_TOUCH_TARGET_DP >= 48
        )
        assertEquals(
            "WCAG AA normal-size text is 4.5:1",
            4.5,
            PdfReaderAccessibility.MIN_TEXT_CONTRAST_RATIO,
            0.0
        )
    }

    @Test
    fun pagePlaceholderUsesTheVerifiedTokensAndAnnouncesLoading() {
        val viewer = source("ui/pdf/PdfViewerScreen.kt")
        val sheet = blockAfter(viewer, "private fun PdfPageSheet(")

        assertEquals(
            "the light palette must derive the placeholder label from the verified token",
            PdfReaderAccessibility.pagePlaceholderLabelLightArgb,
            LightPdfReaderPalette.pagePlaceholderLabelArgb
        )
        assertEquals(
            "the night palette must derive the placeholder label from the verified token",
            PdfReaderAccessibility.pagePlaceholderLabelNightArgb,
            DarkPdfReaderPalette.pagePlaceholderLabelArgb
        )
        assertEquals(
            "the light page sheet surface must match the verified token",
            PdfReaderAccessibility.pagePlaceholderSurfaceLightArgb,
            LightPdfReaderPalette.pageSheetSurfaceArgb
        )
        assertEquals(
            "the night page sheet surface must match the verified token",
            PdfReaderAccessibility.pagePlaceholderSurfaceNightArgb,
            DarkPdfReaderPalette.pageSheetSurfaceArgb
        )
        assertTrue(
            "the 11sp light page placeholder must clear WCAG AA",
            PdfReaderAccessibility.meetsMinimumTextContrast(
                LightPdfReaderPalette.pagePlaceholderLabelArgb,
                LightPdfReaderPalette.pageSheetSurfaceArgb
            )
        )
        assertTrue(
            "the 11sp night page placeholder must clear WCAG AA",
            PdfReaderAccessibility.meetsMinimumTextContrast(
                DarkPdfReaderPalette.pagePlaceholderLabelArgb,
                DarkPdfReaderPalette.pageSheetSurfaceArgb
            )
        )
        assertTrue(
            "an unrendered page must announce its page number and loading state",
            sheet.contains("R.string.reader_pdf_viewer_page_loading") &&
                strings.format(R.string.reader_pdf_viewer_page_loading, 4) == "第 4 页，正在加载"
        )
    }

    @Test
    fun pageNavigationIsSpokenAndOperable() {
        val viewer = source("ui/pdf/PdfViewerScreen.kt")
        val scrubber = blockAfter(viewer, "private fun PdfBottomScrubberBar(")

        assertTrue(
            "the scrubber must be labelled for TalkBack",
            scrubber.contains("R.string.reader_pdf_viewer_page_navigation") &&
                strings[R.string.reader_pdf_viewer_page_navigation] == "页码导航"
        )
        assertTrue(
            "the slider must announce the page label instead of a raw fraction",
            scrubber.contains("stateDescription = pageLabel")
        )
        assertTrue(
            "TalkBack users need an explicit previous-page action",
            scrubber.contains("CustomAccessibilityAction(previousPageLabel)")
        )
        assertTrue(
            "TalkBack users need an explicit next-page action",
            scrubber.contains("CustomAccessibilityAction(nextPageLabel)")
        )
        assertTrue(
            "the previous-page button must be visible and labelled",
            scrubber.contains("Icons.AutoMirrored.Rounded.KeyboardArrowLeft") &&
                scrubber.contains("contentDescription = previousPageLabel")
        )
        assertTrue(
            "the next-page button must be visible and labelled",
            scrubber.contains("Icons.AutoMirrored.Rounded.KeyboardArrowRight") &&
                scrubber.contains("contentDescription = nextPageLabel")
        )
        assertTrue(
            "both page-turn buttons must keep the 48dp layout target",
            occurrences(scrubber, "Modifier.size($minTouchTarget)") >= 2
        )
        assertTrue(
            "the scrubber itself must clear the 48dp layout target",
            scrubber.contains(".height($minTouchTarget)")
        )
    }

    @Test
    fun attachmentSelectionExposesTheCurrentAttachment() {
        val viewer = source("ui/pdf/PdfViewerScreen.kt")
        val capsule = blockAfter(viewer, "internal fun CapsuleSegment(")
        val viewerPicker = blockAfter(viewer, "if (pdfPickerEntries.size > 1) {")

        assertTrue(
            "the Original/Bilingual capsule must expose its selected side",
            capsule.contains(".selectable(") && capsule.contains("selected = selected")
        )
        assertTrue(
            "the capsule segments are tabs and must say so",
            capsule.contains("role = Role.Tab")
        )
        assertTrue(
            "the capsule segment must keep the 48dp layout target",
            capsule.contains(minTouchTarget)
        )
        assertTrue(
            "the reader's PDF picker must announce the current attachment",
            viewerPicker.contains("selected = entrySelected")
        )

        val detail = source("ui/detail/ItemDetailPane.kt")
        val detailPicker = blockAfter(detail, "pdfPickerEntries.forEach { entry ->")
        assertTrue(
            "the detail pane's PDF picker must announce the current attachment",
            detailPicker.contains("selected = entry.isCurrent")
        )
    }

    @Test
    fun splitPaneTabsExposeTheirSelectedState() {
        val viewer = source("ui/pdf/PdfViewerScreen.kt")
        val tabs = blockAfter(viewer, "internal fun SplitPaneTabChip(")
        val toggles = blockAfter(viewer, "internal fun ToolbarModeToggleButton(")
        val overflow = blockAfter(viewer, "private fun PdfTopOverlayBar(", maxChars = 20_000)

        assertTrue(
            "Notes/Annotations tabs and note chips must expose selection",
            tabs.contains("selectable(selected = selected, role = Role.Tab, onClick = onClick)")
        )
        assertTrue(
            "split-pane tabs must keep the 48dp layout target",
            tabs.contains(minTouchTarget)
        )
        assertTrue(
            "the split-mode toolbar toggle must report its active state",
            toggles.contains("selectable(selected = active, role = Role.Button, onClick = onClick)")
        )
        assertTrue(
            "the split-mode toolbar toggle must keep the 48dp layout target",
            toggles.contains(minTouchTarget)
        )
        assertTrue(
            "the narrow-pane overflow menu must report the same selected state",
            overflow.contains("selected = isTwoPageSpread") &&
                overflow.contains("selected = showSplitNotes")
        )
    }

    @Test
    fun cancelAndNoteActionsReachThe48DpLayoutTarget() {
        val detail = source("ui/detail/ItemDetailPane.kt")
        val cancelBlock = blockAfter(
            detail,
            "// Live Inline Download Progress Bar + MB Counter + Cancel Button",
            maxChars = 5_000
        )
        // The whole composable (about 10.6k chars since its two actions moved into a FlowRow):
        // the third 48dp target is the expanded-note footer at its end.
        val noteCard = blockAfter(detail, "private fun EmbeddedNoteCard(", maxChars = 12_000)
        val jumpChip = blockAfter(detail, "private fun DetailJumpChip(", maxChars = 1_500)

        assertTrue(
            "the download cancel action must keep the 48dp layout target",
            cancelBlock.contains(minTouchTarget)
        )
        assertFalse(
            "the 36dp cancel target must be gone",
            cancelBlock.contains("heightIn(min = 36.dp)")
        )
        assertTrue(
            "cancel must explain what it cancels",
            cancelBlock.contains("R.string.reader_item_detail_cancel_download") &&
                strings[R.string.reader_item_detail_cancel_download] == "取消下载"
        )
        assertTrue(
            "cancel must be announced as a button",
            cancelBlock.contains("role = Role.Button")
        )

        assertTrue(
            "expand-preview, full-screen note and the expanded-note footer must all reach 48dp",
            occurrences(noteCard, minTouchTarget) >= 3
        )
        assertFalse(
            "the 40dp note actions must be gone",
            noteCard.contains("heightIn(min = 40.dp)")
        )
        assertTrue(
            "the note section-anchor chip must reach 48dp",
            jumpChip.contains(minTouchTarget)
        )
    }

    @Test
    fun everyInteractiveTargetInTheWorkspaceClears48Dp() {
        // Every interactive target must clear 48 dp, including the controls the earlier tests did
        // not cover; pin the whole surface so a future row/chip cannot fall below the minimum.
        val files = listOf(
            "ui/MainScreen.kt",
            "ui/list/ItemListPane.kt",
            "ui/detail/ItemDetailPane.kt",
            "ui/settings/SettingsScreen.kt",
            "ui/sidebar/LibrarySidebar.kt"
        )
        for (relativePath in files) {
            val text = source(relativePath)
            assertFalse(
                "$relativePath must not keep a 36dp layout target",
                text.contains("heightIn(min = 36.dp)") || text.contains(".size(36.dp)")
            )
        }
    }

    @Test
    fun pdfSwitchOverlayAnnouncesItsStateAndKeeps48DpCancel() {
        val main = source("ui/MainScreen.kt")
        val overlay = blockAfter(main, "internal fun PdfSwitchDownloadOverlay(", maxChars = 4_000)

        assertTrue(
            "the download/switch status must be a live region so TalkBack announces it",
            overlay.contains("liveRegion = LiveRegionMode.Polite")
        )
        assertTrue(
            "cancelling a PDF switch must keep the 48dp target",
            overlay.contains(".size(48.dp)")
        )
        assertTrue(
            "cancelling a PDF switch must be announced as a button",
            overlay.contains("role = Role.Button")
        )
    }

    @Test
    fun settingsSurfaceExposesSelectionAndAnAccessibilityBoundary() {
        val settings = source("ui/settings/SettingsScreen.kt")
        // The whole picker and nothing else: it now measures its labels before rendering the
        // segments (the English-layout fix), so its length is not something to put a number on.
        // Everything asserted below must belong to the picker, wherever in it the controls sit.
        val pickerStart = settings.indexOf("// Segmented Cache Limit Picker")
        assertTrue("missing the cache-limit picker", pickerStart >= 0)
        val pickerEnd = settings.indexOf("// Security Overview & Keystore Encryption Status Box", pickerStart)
        assertTrue("missing the end of the cache-limit picker", pickerEnd > pickerStart)
        val selector = settings.substring(pickerStart, pickerEnd)
        assertTrue(
            "the cache-limit segment must expose its checked state to TalkBack",
            selector.contains("selectable(") && selector.contains("selected = selected")
        )
        assertTrue(
            "the cache-limit segment must announce a radio-button role",
            selector.contains("role = Role.RadioButton")
        )
        assertTrue(
            "the cache-limit segment must reach the 48dp target",
            selector.contains("heightIn(min = 48.dp)")
        )
        assertTrue(
            "the clear-all dialog body must scroll at 200% font",
            settings.contains(".heightIn(max = 320.dp)") && settings.contains("verticalScroll(")
        )

        val main = source("ui/MainScreen.kt")
        assertTrue(
            "Settings is a full-screen overlay and needs its own traversal boundary",
            main.contains("R.string.viewmodel_pane_title_settings") &&
                strings[R.string.viewmodel_pane_title_settings] == "设置"
        )
    }

    @Test
    fun librarySearchFieldCarriesAnAccessibleName() {
        val list = source("ui/list/ItemListPane.kt")
        // The spoken name is a string resource now; the field must still bind both variants.
        assertTrue(
            "the bare BasicTextField must name itself for TalkBack",
            list.contains("sidebar_list_search_accessibility_items") &&
                list.contains("sidebar_list_search_accessibility_notes")
        )
        val values = ResourceFileAppStrings().allStrings()
        assertTrue(
            "the item search field must keep its spoken label",
            values.contains("搜索标题、作者、标签")
        )
        assertTrue(
            "the notes search field must keep its spoken label",
            values.contains("搜索笔记")
        )
    }

    @Test
    fun closingAReaderReturnsFocusToTheTriggeringRow() {
        val main = source("ui/MainScreen.kt")
        assertTrue(
            "the note reader must focus the trigger card before the pane fallback",
            main.contains("noteReturnFocusRequester.requestFocus()")
        )
        assertTrue(
            "the PDF reader must focus the trigger row before the pane fallback",
            main.contains("pdfReturnFocusRequester.requestFocus()")
        )
        assertTrue(
            "a note still open above the workspace must block PDF focus return",
            main.contains("if (noteTarget != null) return@LaunchedEffect")
        )
    }

    @Test
    fun externalReaderStaysAvailableForTextLayerPdfs() {
        val viewer = source("ui/pdf/PdfViewerScreen.kt")
        val detail = source("ui/detail/ItemDetailPane.kt")

        assertTrue(
            "the reader's overflow menu must keep the external-reader path",
            viewer.contains("R.string.reader_pdf_viewer_open_external") &&
                strings[R.string.reader_pdf_viewer_open_external] == "用外部阅读器打开"
        )
        assertTrue(
            "the attachment menu must keep the external-reader path",
            detail.contains("R.string.reader_item_detail_open_external") &&
                strings[R.string.reader_item_detail_open_external] == "用外部阅读器打开"
        )
        assertTrue(
            "both external-reader entries must still invoke the open callback",
            viewer.contains("onOpenExternal()") && detail.contains("onOpenExternal()")
        )
    }
}
