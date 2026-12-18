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

/**
 * JVM accessibility checks for the built-in PDF reader's page placeholders.
 *
 * The WCAG math runs against the actual ARGB tokens the reader paints and the loading
 * announcement is produced by the same pure function the viewer uses, so no Compose runtime is
 * needed here. The spoken labels, selected states and >=48dp layout targets of the reader chrome
 * are exercised on the rendered screen by `PdfReaderAccessibilityUiTest`,
 * `PdfSegmentedTouchTargetUiTest` and the detail/settings instrumented tests.
 */
class PdfAccessibilityContractTest {

    private val strings = ResourceFileAppStrings()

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
            strings.format(R.string.reader_pdf_viewer_page_loading, 4) == "第 4 页，正在加载"
        )
        assertEquals(
            "page index 3 must announce page 4",
            "第 4 页，正在加载",
            pdfPageLoadingAnnouncement(pageIndex = 3, strings = strings)
        )
        assertEquals(
            "the spoken loading label must match the resource format for the first page",
            strings.format(R.string.reader_pdf_viewer_page_loading, 1),
            pdfPageLoadingAnnouncement(pageIndex = 0, strings = strings)
        )
    }
}
