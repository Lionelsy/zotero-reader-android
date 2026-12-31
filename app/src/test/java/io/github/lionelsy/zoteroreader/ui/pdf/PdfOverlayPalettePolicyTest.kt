package io.github.lionelsy.zoteroreader.ui.pdf

import io.github.lionelsy.zoteroreader.ui.theme.DarkPdfReaderPalette
import io.github.lionelsy.zoteroreader.ui.theme.LightPdfReaderPalette
import io.github.lionelsy.zoteroreader.domain.reading.PdfPaperTint
import io.github.lionelsy.zoteroreader.ui.theme.SoftGrayPdfReaderPalette
import io.github.lionelsy.zoteroreader.ui.theme.WarmPaperPdfReaderPalette
import io.github.lionelsy.zoteroreader.ui.theme.resolvePdfReaderPalette
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertSame
import org.junit.Test

/**
 * The overlay floating above the PDF page (the switch-download pill) must use the same reader
 * palette as the page underneath: derived from the stored tint, the legacy night flag and the app
 * theme, so a light app with a night reader no longer shows a bright card.
 */
class PdfOverlayPalettePolicyTest {

    @Test
    fun overlayPaletteFollowsTheTintAndTheAppTheme() {
        assertEquals(
            WarmPaperPdfReaderPalette,
            PdfOverlayPalettePolicy.paletteFor(
                storedTint = null,
                legacyNightInvert = false,
                appDarkTheme = false
            )
        )
        assertEquals(
            DarkPdfReaderPalette,
            PdfOverlayPalettePolicy.paletteFor(
                storedTint = PdfPaperTint.NIGHT,
                legacyNightInvert = false,
                appDarkTheme = false
            )
        )
        assertEquals(
            resolvePdfReaderPalette(PdfPaperTint.ORIGINAL_WHITE, appDarkTheme = true),
            PdfOverlayPalettePolicy.paletteFor(
                storedTint = PdfPaperTint.ORIGINAL_WHITE,
                legacyNightInvert = false,
                appDarkTheme = true
            )
        )
    }

    @Test
    fun overlayPaletteMigratesTheLegacyNightFlagAndThemeDefault() {
        assertEquals(
            DarkPdfReaderPalette,
            PdfOverlayPalettePolicy.paletteFor(
                storedTint = null,
                legacyNightInvert = true,
                appDarkTheme = false
            )
        )
        assertEquals(
            DarkPdfReaderPalette,
            PdfOverlayPalettePolicy.paletteFor(
                storedTint = null,
                legacyNightInvert = false,
                appDarkTheme = true
            )
        )
        assertNotEquals(
            DarkPdfReaderPalette,
            PdfOverlayPalettePolicy.paletteFor(
                storedTint = null,
                legacyNightInvert = false,
                appDarkTheme = false
            )
        )
    }

    @Test
    fun overlayPaletteReusesTheSharedPaletteInstances() {
        assertSame(
            LightPdfReaderPalette,
            PdfOverlayPalettePolicy.paletteFor(PdfPaperTint.ORIGINAL_WHITE, false, false)
        )
        assertSame(
            WarmPaperPdfReaderPalette,
            PdfOverlayPalettePolicy.paletteFor(null, false, false)
        )
        assertSame(
            SoftGrayPdfReaderPalette,
            PdfOverlayPalettePolicy.paletteFor(PdfPaperTint.SOFT_GRAY, false, false)
        )
        assertSame(
            DarkPdfReaderPalette,
            PdfOverlayPalettePolicy.paletteFor(PdfPaperTint.NIGHT, false, false)
        )
        assertSame(
            DarkPdfReaderPalette,
            PdfOverlayPalettePolicy.paletteFor(null, true, false)
        )

        val firstDarkThemeWarmPaper = PdfOverlayPalettePolicy.paletteFor(
            storedTint = PdfPaperTint.WARM_PAPER,
            legacyNightInvert = false,
            appDarkTheme = true
        )
        val secondDarkThemeWarmPaper = PdfOverlayPalettePolicy.paletteFor(
            storedTint = PdfPaperTint.WARM_PAPER,
            legacyNightInvert = false,
            appDarkTheme = true
        )
        assertSame(firstDarkThemeWarmPaper, secondDarkThemeWarmPaper)
    }
}
