package io.github.lionelsy.zoteroreader.ui.theme

import androidx.compose.ui.graphics.toArgb
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/**
 * Contract for the PDF reader colour palette.
 *
 * The guard pins the viewer to the resolved palette and rejects bare colour literals; the
 * remaining tests verify the exact light/dark token table, resolver, shadow/fallback values and
 * WCAG contrast on a plain JVM.
 */
class PdfReaderPaletteTest {

    private fun source(relativePath: String): String {
        val file = File("src/main/java/io/github/lionelsy/zoteroreader/$relativePath")
        assertTrue("missing source file: ${file.absolutePath}", file.exists())
        return file.readText().replace("\r\n", "\n")
    }

    @Test
    fun pdfViewerScreenUsesTheReaderPaletteInsteadOfBareColors() {
        val viewer = source("ui/pdf/PdfViewerScreen.kt")
        val bareColorLiterals = listOf(
            "Color(0x",
            "Color.White",
            "Color.Black",
            "Color.Transparent"
        )
        for (literal in bareColorLiterals) {
            assertFalse(
                "PdfViewerScreen.kt must not contain bare color literal $literal",
                viewer.contains(literal)
            )
        }
        assertFalse(
            "PdfViewerScreen.kt must not read app-theme colors via MaterialTheme.colorScheme",
            viewer.contains("MaterialTheme.colorScheme")
        )
        assertTrue(
            "PdfViewerScreen.kt must read its colors through resolvePdfReaderPalette",
            viewer.contains("resolvePdfReaderPalette")
        )
    }

    @Test
    fun lightPaletteMatchesEveryExistingColorToken() {
        val palette = LightPdfReaderPalette
        assertEquals("canvasArgb", 0xFFEAE6DF.toInt(), palette.canvasArgb)
        assertEquals("pageSheetSurfaceArgb", 0xFFFFFFFF.toInt(), palette.pageSheetSurfaceArgb)
        assertNull("light page sheet has no border", palette.pageSheetBorderArgb)
        assertEquals("pageSheetShadowBaseArgb", 0xFF000000.toInt(), palette.pageSheetShadowBaseArgb)
        assertEquals("pageSheetShadowAmbientAlpha", 0.14f, palette.pageSheetShadowAmbientAlpha)
        assertEquals("pageSheetShadowSpotAlpha", 0.18f, palette.pageSheetShadowSpotAlpha)
        assertEquals("glassSurfaceArgb", 0xEBFAF9F6.toInt(), palette.glassSurfaceArgb)
        assertEquals("menuContainerArgb", 0xFFFAF9F6.toInt(), palette.menuContainerArgb)
        assertEquals("splitPaneBackgroundArgb", 0xFFFAF8F4.toInt(), palette.splitPaneBackgroundArgb)
        assertEquals("splitPaneDividerArgb", 0xFFD6D0C4.toInt(), palette.splitPaneDividerArgb)
        assertEquals("splitPaneCardArgb", 0xFFFFFFFF.toInt(), palette.splitPaneCardArgb)
        assertEquals("borderArgb", 0xFFE6E2D8.toInt(), palette.borderArgb)
        assertEquals("errorCardArgb", 0xFFFAF9F6.toInt(), palette.errorCardArgb)
        assertEquals("errorCardBorderArgb", 0xFFE6E2D8.toInt(), palette.errorCardBorderArgb)
        assertEquals("capsuleTrackArgb", 0xFFEBE5DA.toInt(), palette.capsuleTrackArgb)
        assertEquals("capsuleTrackBorderArgb", 0xFFD9D1C3.toInt(), palette.capsuleTrackBorderArgb)
        assertEquals("sliderInactiveTrackArgb", 0xFFDCD5C9.toInt(), palette.sliderInactiveTrackArgb)
        assertEquals(
            "splitTabInactiveBackgroundArgb",
            0xFFEFEAE1.toInt(),
            palette.splitTabInactiveBackgroundArgb
        )
        assertEquals("transparentArgb", 0x00000000, palette.transparentArgb)
        assertEquals("textPrimaryArgb", 0xFF181A1F.toInt(), palette.textPrimaryArgb)
        assertEquals(
            "chromeSecondaryTextArgb",
            0xFF5D6470.toInt(),
            palette.chromeSecondaryTextArgb
        )
        assertEquals("menuErrorTextArgb", 0xFFB91C1C.toInt(), palette.menuErrorTextArgb)
        assertEquals(
            "pageSheetErrorContentArgb",
            0xFF6B655B.toInt(),
            palette.pageSheetErrorContentArgb
        )
        assertEquals("pagePlaceholderLabelArgb", 0xFF6F6A61.toInt(), palette.pagePlaceholderLabelArgb)
        assertEquals(
            "loadingPrimaryTextArgb",
            0xFF2D2A26.toInt(),
            palette.loadingPrimaryTextArgb
        )
        assertEquals(
            "loadingSecondaryTextArgb",
            0xFF5D6470.toInt(),
            palette.loadingSecondaryTextArgb
        )
        assertEquals(
            "errorCardDetailTextArgb",
            0xFF5D6470.toInt(),
            palette.errorCardDetailTextArgb
        )
        assertEquals("splitPaneBodyTextArgb", 0xFF33302B.toInt(), palette.splitPaneBodyTextArgb)
        assertEquals(
            "splitPaneSecondaryTextArgb",
            0xFF5D6470.toInt(),
            palette.splitPaneSecondaryTextArgb
        )
        assertEquals(
            "capsuleInactiveTextArgb",
            0xFF5D574E.toInt(),
            palette.capsuleInactiveTextArgb
        )
        assertEquals(
            "toolbarToggleForegroundArgb",
            0xFF3D3933.toInt(),
            palette.toolbarToggleForegroundArgb
        )
        assertEquals(
            "splitTabInactiveForegroundArgb",
            0xFF5D574E.toInt(),
            palette.splitTabInactiveForegroundArgb
        )
        assertEquals("accentArgb", 0xFF1E40AF.toInt(), palette.accentArgb)
        assertEquals("onAccentArgb", 0xFFFFFFFF.toInt(), palette.onAccentArgb)
        assertEquals("bilingualAccentArgb", 0xFFB45309.toInt(), palette.bilingualAccentArgb)
        assertEquals(
            "onBilingualAccentArgb",
            0xFFFFFFFF.toInt(),
            palette.onBilingualAccentArgb
        )
        assertEquals(
            "annotationHighlightFallbackArgb",
            0xFFE8B931.toInt(),
            palette.annotationHighlightFallbackArgb
        )
    }

    @Test
    fun darkPaletteMatchesEveryExistingColorToken() {
        val palette = DarkPdfReaderPalette
        assertEquals("canvasArgb", 0xFF0E1116.toInt(), palette.canvasArgb)
        assertEquals("pageSheetSurfaceArgb", 0xFF19191B.toInt(), palette.pageSheetSurfaceArgb)
        assertNotNull("dark page sheet keeps its hairline border", palette.pageSheetBorderArgb)
        assertEquals("pageSheetBorderArgb", 0xFF2B313C.toInt(), palette.pageSheetBorderArgb!!)
        assertEquals("pageSheetShadowBaseArgb", 0xFF000000.toInt(), palette.pageSheetShadowBaseArgb)
        assertEquals("pageSheetShadowAmbientAlpha", 0.14f, palette.pageSheetShadowAmbientAlpha)
        assertEquals("pageSheetShadowSpotAlpha", 0.18f, palette.pageSheetShadowSpotAlpha)
        assertEquals("glassSurfaceArgb", 0xE8161B24.toInt(), palette.glassSurfaceArgb)
        assertEquals("menuContainerArgb", 0xFF1C222D.toInt(), palette.menuContainerArgb)
        assertEquals("splitPaneBackgroundArgb", 0xFF141820.toInt(), palette.splitPaneBackgroundArgb)
        assertEquals("splitPaneDividerArgb", 0xFF28303D.toInt(), palette.splitPaneDividerArgb)
        assertEquals("splitPaneCardArgb", 0xFF1C222D.toInt(), palette.splitPaneCardArgb)
        assertEquals("borderArgb", 0xFF2B3340.toInt(), palette.borderArgb)
        assertEquals("errorCardArgb", 0xFF1A202B.toInt(), palette.errorCardArgb)
        assertEquals("errorCardBorderArgb", 0xFF2C3442.toInt(), palette.errorCardBorderArgb)
        assertEquals("capsuleTrackArgb", 0xFF232934.toInt(), palette.capsuleTrackArgb)
        assertEquals("capsuleTrackBorderArgb", 0xFF343D4D.toInt(), palette.capsuleTrackBorderArgb)
        assertEquals("sliderInactiveTrackArgb", 0xFF2D3542.toInt(), palette.sliderInactiveTrackArgb)
        assertEquals(
            "splitTabInactiveBackgroundArgb",
            0xFF1D232E.toInt(),
            palette.splitTabInactiveBackgroundArgb
        )
        assertEquals("transparentArgb", 0x00000000, palette.transparentArgb)
        assertEquals("textPrimaryArgb", 0xFFECEAE4.toInt(), palette.textPrimaryArgb)
        assertEquals(
            "chromeSecondaryTextArgb",
            0xFF9EA6B4.toInt(),
            palette.chromeSecondaryTextArgb
        )
        assertEquals("menuErrorTextArgb", 0xFFF87171.toInt(), palette.menuErrorTextArgb)
        assertEquals(
            "pageSheetErrorContentArgb",
            0xFF9AA4B2.toInt(),
            palette.pageSheetErrorContentArgb
        )
        assertEquals("pagePlaceholderLabelArgb", 0xFF9EA8B8.toInt(), palette.pagePlaceholderLabelArgb)
        assertEquals(
            "loadingPrimaryTextArgb",
            0xFFDFDCD5.toInt(),
            palette.loadingPrimaryTextArgb
        )
        assertEquals(
            "loadingSecondaryTextArgb",
            0xFF939CAB.toInt(),
            palette.loadingSecondaryTextArgb
        )
        assertEquals(
            "errorCardDetailTextArgb",
            0xFFA0A9B6.toInt(),
            palette.errorCardDetailTextArgb
        )
        assertEquals("splitPaneBodyTextArgb", 0xFFD2D5DC.toInt(), palette.splitPaneBodyTextArgb)
        assertEquals(
            "splitPaneSecondaryTextArgb",
            0xFF949CA9.toInt(),
            palette.splitPaneSecondaryTextArgb
        )
        assertEquals(
            "capsuleInactiveTextArgb",
            0xFFA2ABB8.toInt(),
            palette.capsuleInactiveTextArgb
        )
        assertEquals(
            "toolbarToggleForegroundArgb",
            0xFFDAD7D0.toInt(),
            palette.toolbarToggleForegroundArgb
        )
        assertEquals(
            "splitTabInactiveForegroundArgb",
            0xFFA7B0BE.toInt(),
            palette.splitTabInactiveForegroundArgb
        )
        assertEquals("accentArgb", 0xFF6B9BFF.toInt(), palette.accentArgb)
        assertEquals("onAccentArgb", 0xFF0B1F4D.toInt(), palette.onAccentArgb)
        assertEquals("bilingualAccentArgb", 0xFFF5B056.toInt(), palette.bilingualAccentArgb)
        assertEquals(
            "onBilingualAccentArgb",
            0xFF3B2102.toInt(),
            palette.onBilingualAccentArgb
        )
        assertEquals(
            "annotationHighlightFallbackArgb",
            0xFFE8B931.toInt(),
            palette.annotationHighlightFallbackArgb
        )

        val darkSecondaryTokens = setOf(
            palette.chromeSecondaryTextArgb,
            palette.pageSheetErrorContentArgb,
            palette.pagePlaceholderLabelArgb,
            palette.loadingSecondaryTextArgb,
            palette.errorCardDetailTextArgb,
            palette.splitPaneSecondaryTextArgb,
            palette.capsuleInactiveTextArgb,
            palette.splitTabInactiveForegroundArgb
        )
        assertEquals(
            "the distinct dark secondary text tokens must not be merged",
            8,
            darkSecondaryTokens.size
        )
    }

    @Test
    fun resolverSelectsLightOrDarkOnlyFromNightInvert() {
        assertSame(
            "nightInvert=false resolves the light palette",
            LightPdfReaderPalette,
            resolvePdfReaderPalette(nightInvert = false)
        )
        assertSame(
            "nightInvert=true resolves the dark palette",
            DarkPdfReaderPalette,
            resolvePdfReaderPalette(nightInvert = true)
        )
        assertFalse(
            "the light and dark palettes must stay distinct",
            LightPdfReaderPalette == DarkPdfReaderPalette
        )
    }

    @Test
    fun pageSheetAndPlaceholderDeriveFromTheAccessibilityContract() {
        assertEquals(
            "light page sheet surface",
            PdfReaderAccessibility.pagePlaceholderSurfaceLightArgb,
            LightPdfReaderPalette.pageSheetSurfaceArgb
        )
        assertEquals(
            "dark page sheet surface",
            PdfReaderAccessibility.pagePlaceholderSurfaceNightArgb,
            DarkPdfReaderPalette.pageSheetSurfaceArgb
        )
        assertEquals(
            "light placeholder label",
            PdfReaderAccessibility.pagePlaceholderLabelLightArgb,
            LightPdfReaderPalette.pagePlaceholderLabelArgb
        )
        assertEquals(
            "dark placeholder label",
            PdfReaderAccessibility.pagePlaceholderLabelNightArgb,
            DarkPdfReaderPalette.pagePlaceholderLabelArgb
        )
        assertTrue(
            "light page placeholder must clear WCAG AA",
            PdfReaderAccessibility.meetsMinimumTextContrast(
                LightPdfReaderPalette.pagePlaceholderLabelArgb,
                LightPdfReaderPalette.pageSheetSurfaceArgb
            )
        )
        assertTrue(
            "dark page placeholder must clear WCAG AA",
            PdfReaderAccessibility.meetsMinimumTextContrast(
                DarkPdfReaderPalette.pagePlaceholderLabelArgb,
                DarkPdfReaderPalette.pageSheetSurfaceArgb
            )
        )
    }

    private data class ContrastPair(
        val name: String,
        val foregroundArgb: Int,
        val backgroundArgb: Int
    )

    private fun assertPairsClearWcagAa(paletteName: String, pairs: List<ContrastPair>) {
        for (pair in pairs) {
            val ratio = PdfReaderAccessibility.contrastRatio(
                pair.foregroundArgb,
                pair.backgroundArgb
            )
            assertTrue(
                "$paletteName ${pair.name} must be >= " +
                    "${PdfReaderAccessibility.MIN_TEXT_CONTRAST_RATIO}:1, " +
                    "measured ${"%.2f".format(ratio)}:1",
                ratio >= PdfReaderAccessibility.MIN_TEXT_CONTRAST_RATIO
            )
        }
    }

    private fun contrastPairs(palette: PdfReaderPalette): List<ContrastPair> = listOf(
        ContrastPair(
            "page placeholder on page sheet",
            palette.pagePlaceholderLabelArgb,
            palette.pageSheetSurfaceArgb
        ),
        ContrastPair("primary text on canvas", palette.textPrimaryArgb, palette.canvasArgb),
        ContrastPair(
            "primary text on glass chrome",
            palette.textPrimaryArgb,
            palette.glassSurfaceArgb
        ),
        ContrastPair(
            "chrome secondary text on glass chrome",
            palette.chromeSecondaryTextArgb,
            palette.glassSurfaceArgb
        ),
        ContrastPair(
            "page sheet error content on page sheet",
            palette.pageSheetErrorContentArgb,
            palette.pageSheetSurfaceArgb
        ),
        ContrastPair(
            "loading primary text on canvas",
            palette.loadingPrimaryTextArgb,
            palette.canvasArgb
        ),
        ContrastPair(
            "loading secondary text on canvas",
            palette.loadingSecondaryTextArgb,
            palette.canvasArgb
        ),
        ContrastPair("primary text on error card", palette.textPrimaryArgb, palette.errorCardArgb),
        ContrastPair(
            "error card detail text on error card",
            palette.errorCardDetailTextArgb,
            palette.errorCardArgb
        ),
        ContrastPair("accent on error card", palette.accentArgb, palette.errorCardArgb),
        ContrastPair("accent on glass chrome", palette.accentArgb, palette.glassSurfaceArgb),
        ContrastPair(
            "split body text on split pane card",
            palette.splitPaneBodyTextArgb,
            palette.splitPaneCardArgb
        ),
        ContrastPair(
            "split secondary text on split pane background",
            palette.splitPaneSecondaryTextArgb,
            palette.splitPaneBackgroundArgb
        ),
        ContrastPair(
            "split secondary text on split pane card",
            palette.splitPaneSecondaryTextArgb,
            palette.splitPaneCardArgb
        ),
        ContrastPair(
            "capsule inactive text on capsule track",
            palette.capsuleInactiveTextArgb,
            palette.capsuleTrackArgb
        ),
        ContrastPair(
            "toolbar toggle foreground on glass chrome",
            palette.toolbarToggleForegroundArgb,
            palette.glassSurfaceArgb
        ),
        ContrastPair(
            "split tab inactive foreground on inactive tab",
            palette.splitTabInactiveForegroundArgb,
            palette.splitTabInactiveBackgroundArgb
        ),
        ContrastPair("onAccent on accent", palette.onAccentArgb, palette.accentArgb),
        ContrastPair(
            "onBilingualAccent on bilingualAccent",
            palette.onBilingualAccentArgb,
            palette.bilingualAccentArgb
        ),
        ContrastPair("accent on canvas", palette.accentArgb, palette.canvasArgb),
        ContrastPair(
            "failed picker status on menu container",
            palette.menuErrorTextArgb,
            palette.menuContainerArgb
        ),
        ContrastPair(
            "picker secondary status on menu container",
            palette.chromeSecondaryTextArgb,
            palette.menuContainerArgb
        )
    )

    @Test
    fun keyReaderTextPairsClearWcagAaInLightAndDark() {
        assertPairsClearWcagAa("light", contrastPairs(LightPdfReaderPalette))
        assertPairsClearWcagAa("dark", contrastPairs(DarkPdfReaderPalette))
    }

    @Test
    fun pickerStatusTextColorFollowsReaderPaletteNotAppTheme() {
        assertEquals(
            "failed picker status uses the light reader error token",
            LightPdfReaderPalette.menuErrorText,
            resolvePdfPickerStatusTextColor(LightPdfReaderPalette, isFailed = true)
        )
        assertEquals(
            "failed picker status uses the dark reader error token",
            DarkPdfReaderPalette.menuErrorText,
            resolvePdfPickerStatusTextColor(DarkPdfReaderPalette, isFailed = true)
        )
        assertEquals(
            "non-failed picker status keeps the light muted token",
            LightPdfReaderPalette.chromeSecondaryText,
            resolvePdfPickerStatusTextColor(LightPdfReaderPalette, isFailed = false)
        )
        assertEquals(
            "non-failed picker status keeps the dark muted token",
            DarkPdfReaderPalette.chromeSecondaryText,
            resolvePdfPickerStatusTextColor(DarkPdfReaderPalette, isFailed = false)
        )
        for ((name, nightInvert) in listOf("light" to false, "dark" to true)) {
            val palette = resolvePdfReaderPalette(nightInvert)
            for (isFailed in listOf(false, true)) {
                val colorArgb = resolvePdfPickerStatusTextColor(palette, isFailed).toArgb()
                assertTrue(
                    "$name picker status (isFailed=$isFailed) must clear WCAG AA on menuContainer",
                    PdfReaderAccessibility.meetsMinimumTextContrast(
                        colorArgb,
                        palette.menuContainerArgb
                    )
                )
            }
        }
    }

    @Test
    fun shadowAndAnnotationFallbackTokensStayExact() {
        for ((name, palette) in listOf(
            "light" to LightPdfReaderPalette,
            "dark" to DarkPdfReaderPalette
        )) {
            assertEquals("$name shadow base", 0xFF000000.toInt(), palette.pageSheetShadowBaseArgb)
            assertEquals("$name shadow ambient alpha", 0.14f, palette.pageSheetShadowAmbientAlpha)
            assertEquals("$name shadow spot alpha", 0.18f, palette.pageSheetShadowSpotAlpha)
            assertEquals(
                "$name annotation fallback",
                0xFFE8B931.toInt(),
                palette.annotationHighlightFallbackArgb
            )
            assertEquals("$name transparent", 0x00000000, palette.transparentArgb)
        }
        assertNull("light page sheet border", LightPdfReaderPalette.pageSheetBorderArgb)
        assertNotNull("dark page sheet border", DarkPdfReaderPalette.pageSheetBorderArgb)
    }
}
