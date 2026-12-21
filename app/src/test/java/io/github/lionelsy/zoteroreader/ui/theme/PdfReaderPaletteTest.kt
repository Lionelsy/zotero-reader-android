package io.github.lionelsy.zoteroreader.ui.theme

import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.toArgb
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Contract for the PDF reader colour palette.
 *
 * The tests verify the exact light/dark token table, both resolvers (the legacy night-invert flag
 * and the four paper tints), the paper colour matrices, shadow/fallback values and WCAG contrast
 * on a plain JVM.
 */
class PdfReaderPaletteTest {

    @Test
    fun lightPaletteMatchesEveryColorToken() {
        val palette = LightPdfReaderPalette
        assertEquals("canvasArgb", 0xFFE9E0D2.toInt(), palette.canvasArgb)
        assertEquals("pageSheetSurfaceArgb", 0xFFFFFFFF.toInt(), palette.pageSheetSurfaceArgb)
        assertNull("pageSheetBorderArgb", palette.pageSheetBorderArgb)
        assertEquals("pageSheetShadowBaseArgb", 0xFF000000.toInt(), palette.pageSheetShadowBaseArgb)
        assertEquals("pageSheetShadowAmbientAlpha", 0.14f, palette.pageSheetShadowAmbientAlpha)
        assertEquals("pageSheetShadowSpotAlpha", 0.18f, palette.pageSheetShadowSpotAlpha)
        assertEquals("glassSurfaceArgb", 0xEBFBF5EB.toInt(), palette.glassSurfaceArgb)
        assertEquals("menuContainerArgb", 0xFFFBF5EB.toInt(), palette.menuContainerArgb)
        assertEquals("splitPaneBackgroundArgb", 0xFFF5EEE3.toInt(), palette.splitPaneBackgroundArgb)
        assertEquals("splitPaneDividerArgb", 0xFFE4D9C9.toInt(), palette.splitPaneDividerArgb)
        assertEquals("splitPaneCardArgb", 0xFFFDF8F0.toInt(), palette.splitPaneCardArgb)
        assertEquals("borderArgb", 0xFFE4D9C9.toInt(), palette.borderArgb)
        assertEquals("errorCardArgb", 0xFFFBF5EB.toInt(), palette.errorCardArgb)
        assertEquals("errorCardBorderArgb", 0xFFE4D9C9.toInt(), palette.errorCardBorderArgb)
        assertEquals("capsuleTrackArgb", 0xFFDCCFB9.toInt(), palette.capsuleTrackArgb)
        assertEquals("capsuleTrackBorderArgb", 0xFFCDBFA6.toInt(), palette.capsuleTrackBorderArgb)
        assertEquals("sliderInactiveTrackArgb", 0xFFDCCFB9.toInt(), palette.sliderInactiveTrackArgb)
        assertEquals("splitTabInactiveBackgroundArgb", 0xFFF0E6D6.toInt(), palette.splitTabInactiveBackgroundArgb)
        assertEquals("transparentArgb", 0x00000000, palette.transparentArgb)
        assertEquals("textPrimaryArgb", 0xFF2F2721.toInt(), palette.textPrimaryArgb)
        assertEquals("chromeSecondaryTextArgb", 0xFF6A5C4E.toInt(), palette.chromeSecondaryTextArgb)
        assertEquals("menuErrorTextArgb", 0xFFA33A2E.toInt(), palette.menuErrorTextArgb)
        assertEquals("pageSheetErrorContentArgb", 0xFF6B655B.toInt(), palette.pageSheetErrorContentArgb)
        assertEquals("pagePlaceholderLabelArgb", 0xFF6F6A61.toInt(), palette.pagePlaceholderLabelArgb)
        assertEquals("loadingPrimaryTextArgb", 0xFF2F2721.toInt(), palette.loadingPrimaryTextArgb)
        assertEquals("loadingSecondaryTextArgb", 0xFF6A5C4E.toInt(), palette.loadingSecondaryTextArgb)
        assertEquals("errorCardDetailTextArgb", 0xFF6A5C4E.toInt(), palette.errorCardDetailTextArgb)
        assertEquals("splitPaneBodyTextArgb", 0xFF3A2F27.toInt(), palette.splitPaneBodyTextArgb)
        assertEquals("splitPaneSecondaryTextArgb", 0xFF6A5C4E.toInt(), palette.splitPaneSecondaryTextArgb)
        assertEquals("capsuleInactiveTextArgb", 0xFF5F5044.toInt(), palette.capsuleInactiveTextArgb)
        assertEquals("toolbarToggleForegroundArgb", 0xFF3D322A.toInt(), palette.toolbarToggleForegroundArgb)
        assertEquals("splitTabInactiveForegroundArgb", 0xFF5F5044.toInt(), palette.splitTabInactiveForegroundArgb)
        assertEquals("accentArgb", 0xFF974B29.toInt(), palette.accentArgb)
        assertEquals("onAccentArgb", 0xFFFFF6EE.toInt(), palette.onAccentArgb)
        assertEquals("bilingualAccentArgb", 0xFF7D5410.toInt(), palette.bilingualAccentArgb)
        assertEquals("onBilingualAccentArgb", 0xFFFFFFFF.toInt(), palette.onBilingualAccentArgb)
        assertEquals("annotationHighlightFallbackArgb", 0xFFE8B931.toInt(), palette.annotationHighlightFallbackArgb)
    }

    @Test
    fun darkPaletteMatchesEveryColorToken() {
        val palette = DarkPdfReaderPalette
        assertEquals("canvasArgb", 0xFF0F0C0A.toInt(), palette.canvasArgb)
        assertEquals("pageSheetSurfaceArgb", 0xFF19191B.toInt(), palette.pageSheetSurfaceArgb)
        assertEquals("pageSheetBorderArgb", 0xFF332A24.toInt(), palette.pageSheetBorderArgb)
        assertEquals("pageSheetShadowBaseArgb", 0xFF000000.toInt(), palette.pageSheetShadowBaseArgb)
        assertEquals("pageSheetShadowAmbientAlpha", 0.14f, palette.pageSheetShadowAmbientAlpha)
        assertEquals("pageSheetShadowSpotAlpha", 0.18f, palette.pageSheetShadowSpotAlpha)
        assertEquals("glassSurfaceArgb", 0xE8211B17.toInt(), palette.glassSurfaceArgb)
        assertEquals("menuContainerArgb", 0xFF211B17.toInt(), palette.menuContainerArgb)
        assertEquals("splitPaneBackgroundArgb", 0xFF171311.toInt(), palette.splitPaneBackgroundArgb)
        assertEquals("splitPaneDividerArgb", 0xFF332A24.toInt(), palette.splitPaneDividerArgb)
        assertEquals("splitPaneCardArgb", 0xFF211B17.toInt(), palette.splitPaneCardArgb)
        assertEquals("borderArgb", 0xFF332A24.toInt(), palette.borderArgb)
        assertEquals("errorCardArgb", 0xFF1C1714.toInt(), palette.errorCardArgb)
        assertEquals("errorCardBorderArgb", 0xFF3A3029.toInt(), palette.errorCardBorderArgb)
        assertEquals("capsuleTrackArgb", 0xFF3A3029.toInt(), palette.capsuleTrackArgb)
        assertEquals("capsuleTrackBorderArgb", 0xFF4A3D33.toInt(), palette.capsuleTrackBorderArgb)
        assertEquals("sliderInactiveTrackArgb", 0xFF3A3029.toInt(), palette.sliderInactiveTrackArgb)
        assertEquals("splitTabInactiveBackgroundArgb", 0xFF27201B.toInt(), palette.splitTabInactiveBackgroundArgb)
        assertEquals("transparentArgb", 0x00000000, palette.transparentArgb)
        assertEquals("textPrimaryArgb", 0xFFF3EADF.toInt(), palette.textPrimaryArgb)
        assertEquals("chromeSecondaryTextArgb", 0xFFC3B3A1.toInt(), palette.chromeSecondaryTextArgb)
        assertEquals("menuErrorTextArgb", 0xFFF2A08E.toInt(), palette.menuErrorTextArgb)
        assertEquals("pageSheetErrorContentArgb", 0xFF9AA4B2.toInt(), palette.pageSheetErrorContentArgb)
        assertEquals("pagePlaceholderLabelArgb", 0xFF9EA8B8.toInt(), palette.pagePlaceholderLabelArgb)
        assertEquals("loadingPrimaryTextArgb", 0xFFF3EADF.toInt(), palette.loadingPrimaryTextArgb)
        assertEquals("loadingSecondaryTextArgb", 0xFFA99C8D.toInt(), palette.loadingSecondaryTextArgb)
        assertEquals("errorCardDetailTextArgb", 0xFFB3A593.toInt(), palette.errorCardDetailTextArgb)
        assertEquals("splitPaneBodyTextArgb", 0xFFE9DDD0.toInt(), palette.splitPaneBodyTextArgb)
        assertEquals("splitPaneSecondaryTextArgb", 0xFFC3B3A1.toInt(), palette.splitPaneSecondaryTextArgb)
        assertEquals("capsuleInactiveTextArgb", 0xFFC3B3A1.toInt(), palette.capsuleInactiveTextArgb)
        assertEquals("toolbarToggleForegroundArgb", 0xFFE9DDD0.toInt(), palette.toolbarToggleForegroundArgb)
        assertEquals("splitTabInactiveForegroundArgb", 0xFFC3B3A1.toInt(), palette.splitTabInactiveForegroundArgb)
        assertEquals("accentArgb", 0xFFEBA986.toInt(), palette.accentArgb)
        assertEquals("onAccentArgb", 0xFF3B1A0B.toInt(), palette.onAccentArgb)
        assertEquals("bilingualAccentArgb", 0xFFE2BE7A.toInt(), palette.bilingualAccentArgb)
        assertEquals("onBilingualAccentArgb", 0xFF3B2A08.toInt(), palette.onBilingualAccentArgb)
        assertEquals("annotationHighlightFallbackArgb", 0xFFE8B931.toInt(), palette.annotationHighlightFallbackArgb)
    }
    @Test
    fun theDarkSecondaryTextTokensShareOneNeutralRampValue() {
        val palette = DarkPdfReaderPalette
        // v1.3.0 folds the eight near-identical dark secondary greys into the warm ramp; each
        // still has to clear AA on its own surface, which keyReaderTextPairsClearWcagAaInEvery
        // Palette checks for every tint.
        val ramp = CocoaOnSurfaceVariant.toArgb()
        assertEquals(ramp, palette.chromeSecondaryTextArgb)
        assertEquals(ramp, palette.splitPaneSecondaryTextArgb)
        assertEquals(ramp, palette.capsuleInactiveTextArgb)
        assertEquals(ramp, palette.splitTabInactiveForegroundArgb)
        assertEquals(Color(0xFFA99C8D).toArgb(), palette.loadingSecondaryTextArgb)
        assertEquals(Color(0xFFB3A593).toArgb(), palette.errorCardDetailTextArgb)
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
    fun tintResolverKeepsTheSharedInstancesAndTheChromeFollowsNightOrTheDarkApp() {
        assertSame(
            "the untouched page on a light app is the legacy light palette",
            LightPdfReaderPalette,
            resolvePdfReaderPalette(PdfPaperTint.ORIGINAL_WHITE, appDarkTheme = false)
        )
        assertSame(
            "warm paper on a light app is the shared warm-paper palette",
            WarmPaperPdfReaderPalette,
            resolvePdfReaderPalette(PdfPaperTint.WARM_PAPER, appDarkTheme = false)
        )
        assertSame(
            "soft gray on a light app is the shared soft-gray palette",
            SoftGrayPdfReaderPalette,
            resolvePdfReaderPalette(PdfPaperTint.SOFT_GRAY, appDarkTheme = false)
        )
        assertSame(
            "night paper forces the dark chrome even while the app is light",
            DarkPdfReaderPalette,
            resolvePdfReaderPalette(PdfPaperTint.NIGHT, appDarkTheme = false)
        )
        assertSame(
            "night paper on a dark app is the same palette",
            DarkPdfReaderPalette,
            resolvePdfReaderPalette(PdfPaperTint.NIGHT, appDarkTheme = true)
        )
        for (tint in PdfPaperTint.entries) {
            assertSame(
                "$tint on a dark app must resolve to one shared instance",
                resolvePdfReaderPalette(tint, appDarkTheme = true),
                resolvePdfReaderPalette(tint, appDarkTheme = true)
            )
            assertSame(
                "$tint on a light app must resolve to one shared instance",
                resolvePdfReaderPalette(tint, appDarkTheme = false),
                resolvePdfReaderPalette(tint, appDarkTheme = false)
            )
        }
    }

    @Test
    fun everyTintResolvesToTheDarkChromeWhileThePageFollowsTheTintAlone() {
        for (tint in PdfPaperTint.entries) {
            for (appDarkTheme in listOf(false, true)) {
                val palette = resolvePdfReaderPalette(tint, appDarkTheme)
                val chromeDark = tint == PdfPaperTint.NIGHT || appDarkTheme
                val chrome = if (chromeDark) DarkPdfReaderPalette else LightPdfReaderPalette
                val label = "$tint/appDarkTheme=$appDarkTheme"
                assertEquals("$label canvas", chrome.canvasArgb, palette.canvasArgb)
                assertEquals("$label glass", chrome.glassSurfaceArgb, palette.glassSurfaceArgb)
                assertEquals("$label menu", chrome.menuContainerArgb, palette.menuContainerArgb)
                assertEquals("$label primary text", chrome.textPrimaryArgb, palette.textPrimaryArgb)
                assertEquals("$label secondary text", chrome.chromeSecondaryTextArgb, palette.chromeSecondaryTextArgb)
                assertEquals("$label accent", chrome.accentArgb, palette.accentArgb)
                assertEquals("$label sheet border", chrome.pageSheetBorderArgb, palette.pageSheetBorderArgb)
                // The page never takes a chrome token: its sheet, placeholder and error text
                // are the tint's own, so nothing is mixed for the wrong paper.
                assertEquals("$label sheet", tint.pageSheetSurfaceArgb, palette.pageSheetSurfaceArgb)
                assertEquals("$label placeholder", tint.pagePlaceholderLabelArgb, palette.pagePlaceholderLabelArgb)
                assertEquals("$label error text", tint.pageSheetErrorContentArgb, palette.pageSheetErrorContentArgb)
                assertTrue("$label is night", tint.isNight == (tint == PdfPaperTint.NIGHT))
            }
        }
        // A light app and a dark app show the same warm page; only the chrome differs.
        assertEquals(
            resolvePdfReaderPalette(PdfPaperTint.WARM_PAPER, appDarkTheme = false).pageSheetSurfaceArgb,
            resolvePdfReaderPalette(PdfPaperTint.WARM_PAPER, appDarkTheme = true).pageSheetSurfaceArgb
        )
        assertFalse(
            "the warm page on a dark app is not the light chrome palette",
            resolvePdfReaderPalette(PdfPaperTint.WARM_PAPER, appDarkTheme = true) ==
                resolvePdfReaderPalette(PdfPaperTint.WARM_PAPER, appDarkTheme = false)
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
            "bilingual accent on glass chrome",
            palette.bilingualAccentArgb,
            palette.glassSurfaceArgb
        ),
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

    /** The tinted pages: every paper on both chrome modes must keep its own page text readable. */
    @Test
    fun keyReaderTextPairsClearWcagAaInEveryTintPalette() {
        for (tint in PdfPaperTint.entries) {
            for (appDarkTheme in listOf(false, true)) {
                val palette = resolvePdfReaderPalette(tint, appDarkTheme)
                assertPairsClearWcagAa("$tint/appDarkTheme=$appDarkTheme", contrastPairs(palette))
            }
        }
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
            "dark" to DarkPdfReaderPalette,
            "warm" to WarmPaperPdfReaderPalette,
            "gray" to SoftGrayPdfReaderPalette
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

    // ------------------------------------------------------------------ paper tint matrices

    private val white = 0xFFFFFFFF.toInt()
    private val black = 0xFF000000.toInt()

    @Test
    fun originalWhiteLeavesThePageUntouchedAndNightKeepsTheSoftInversion() {
        assertNull(PdfPaperTint.ORIGINAL_WHITE.colorMatrixArgb())

        val night = requireNotNull(PdfPaperTint.NIGHT.colorMatrixArgb())
        val softInvert = SOFT_NIGHT_INVERT_COLOR_MATRIX
        assertEquals(20, night.size)
        for (index in night.indices) {
            assertEquals("night matrix cell $index", softInvert[index], night[index], 0f)
        }
        assertFalse("each caller gets its own copy", night === softInvert)
        assertEquals(0xFF19191B.toInt(), mapSolidColorArgb(night, white))
        assertEquals(0xFFE5E0D8.toInt(), mapSolidColorArgb(night, black))
        assertEquals("night paper", PdfPaperTint.NIGHT.paperArgb, mapSolidColorArgb(night, white))
        assertEquals("night ink", PdfPaperTint.NIGHT.inkArgb, mapSolidColorArgb(night, black))
    }

    @Test
    fun warmAndGrayMatricesLandExactlyOnTheirPaperAndInk() {
        for (tint in listOf(PdfPaperTint.WARM_PAPER, PdfPaperTint.SOFT_GRAY)) {
            val matrix = requireNotNull(tint.colorMatrixArgb())
            assertEquals("$tint has a 4x5 matrix", 20, matrix.size)
            assertEquals("$tint white lands on the paper", tint.paperArgb, mapSolidColorArgb(matrix, white))
            assertEquals("$tint black lands on the ink", tint.inkArgb, mapSolidColorArgb(matrix, black))
            assertEquals(
                "$tint paper equals the page sheet so the page and the sheet agree",
                tint.paperArgb,
                tint.pageSheetSurfaceArgb
            )
            // Alpha is passed through: a transparent PDF pixel stays transparent (the fourth row
            // of the row-major 4x5 layout neither reads nor writes the colour channels).
            assertEquals(0f, matrix[15])
            assertEquals(0f, matrix[16])
            assertEquals(0f, matrix[17])
            assertEquals(1f, matrix[18])
            assertEquals(0f, matrix[19])
            // Only the diagonal carries the scale and the last column the offset.
            for (row in 0 until 3) {
                for (column in 0 until 4) {
                    if (column != row) {
                        assertEquals("$tint row $row column $column stays 0", 0f, matrix[row * 5 + column], 0f)
                    }
                }
            }
        }
    }

    @Test
    fun linearMatricesStayMonotonicAndKeepTheDominantChannelOfPureColours() {
        val samples = listOf(0, 64, 128, 192, 255)
        for (tint in listOf(PdfPaperTint.WARM_PAPER, PdfPaperTint.SOFT_GRAY)) {
            val matrix = requireNotNull(tint.colorMatrixArgb())
            var previous = -1
            for (level in samples) {
                val mapped = mapSolidColorArgb(matrix, 0xFF shl 24 or (level shl 16) or (level shl 8) or level)
                val grey = mapped and 0xFF
                assertTrue("$tint grey $level must not decrease", grey >= previous)
                previous = grey
            }
            fun dominant(argb: Int): Int {
                val mapped = mapSolidColorArgb(matrix, argb)
                val r = (mapped shr 16) and 0xFF
                val g = (mapped shr 8) and 0xFF
                val b = mapped and 0xFF
                return when (maxOf(r, g, b)) {
                    r -> 0
                    g -> 1
                    else -> 2
                }
            }
            assertEquals("$tint red stays red", 0, dominant(0xFFFF0000.toInt()))
            assertEquals("$tint green stays green", 1, dominant(0xFF00FF00.toInt()))
            assertEquals("$tint blue stays blue", 2, dominant(0xFF0000FF.toInt()))
            assertEquals("$tint cyan stays a blue-green (green dominant)", 1, dominant(0xFF00FFFF.toInt()))
            assertEquals("$tint yellow stays a red-green (red dominant)", 0, dominant(0xFFFFFF00.toInt()))
        }
    }

    @Test
    fun solidColorMappingClampsAndKeepsAlphaOpaque() {
        // A matrix that would overflow a channel must clamp to 255, never wrap.
        val overshoot = floatArrayOf(2f, 0f, 0f, 0f, 100f, 0f, 1f, 0f, 0f, 0f, 0f, 0f, 1f, 0f, 0f, 0f, 0f, 0f, 1f, 0f)
        assertEquals(0xFFFF8080.toInt(), mapSolidColorArgb(overshoot, 0xFF808080.toInt()))
        // Rounding, not truncation: 127.5 becomes 128.
        val half = floatArrayOf(0.5f, 0f, 0f, 0f, 0f, 0f, 0.5f, 0f, 0f, 0f, 0f, 0f, 0.5f, 0f, 0f, 0f, 0f, 0f, 1f, 0f)
        assertEquals(0xFF808080.toInt(), mapSolidColorArgb(half, white))
        assertEquals(0xFF010101.toInt(), mapSolidColorArgb(half, 0xFF020202.toInt()))
    }
}
