package io.github.lionelsy.zoteroreader.ui.pdf

import io.github.lionelsy.zoteroreader.ui.detail.resolveNoteDarkTheme
import io.github.lionelsy.zoteroreader.ui.theme.DarkPdfReaderPalette
import io.github.lionelsy.zoteroreader.ui.theme.LightPdfReaderPalette
import io.github.lionelsy.zoteroreader.domain.reading.PdfPaperTint
import io.github.lionelsy.zoteroreader.domain.reading.PdfReadingComfort
import io.github.lionelsy.zoteroreader.ui.theme.PdfReaderAccessibility
import io.github.lionelsy.zoteroreader.ui.theme.resolvePdfReaderPalette
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test

class GazetteReaderColorsTest {
    @Test
    fun storedPaperChangesOnlyThreeSheetTokensAndOwnsThePrintedBlackAndWhiteEndpoints() {
        val choices = listOf<PdfPaperTint?>(null) + PdfPaperTint.entries
        for (darkApp in listOf(false, true)) {
            for (legacyNight in listOf(false, true)) {
                for (stored in choices) {
                    val tint = stored ?: if (legacyNight || darkApp) PdfPaperTint.NIGHT else PdfPaperTint.WARM_PAPER
                    val darkChrome = darkApp || tint.isNight
                    val base = if (darkChrome) DarkPdfReaderPalette else LightPdfReaderPalette
                    val actual = PdfOverlayPalettePolicy.paletteFor(stored, legacyNight, darkApp)
                    val label = "darkApp=$darkApp legacyNight=$legacyNight stored=$stored"

                    assertSame(label, resolvePdfReaderPalette(tint, darkApp), actual)
                    assertEquals(
                        label,
                        base.copy(
                            pageSheetSurfaceArgb = tint.paperArgb,
                            pagePlaceholderLabelArgb = tint.pagePlaceholderLabelArgb,
                            pageSheetErrorContentArgb = tint.pageSheetErrorContentArgb
                        ),
                        actual
                    )
                    assertEquals(label, actual.pageSheetSurfaceArgb, PdfReadingComfort.solidColorOnPaper(tint, 0xFFFFFFFF.toInt()))
                    assertEquals(label, tint.inkArgb, PdfReadingComfort.solidColorOnPaper(tint, 0xFF000000.toInt()))

                    val bars = resolvePdfSystemBarAppearance(nightInvert = darkChrome, darkTheme = darkApp)
                    assertEquals(label, !darkChrome, bars.whileReaderVisible)
                    assertEquals(label, !darkApp, bars.afterReaderLeaves)
                    assertEquals(label, darkChrome, resolveNoteDarkTheme(darkChrome, darkApp))
                    assertEquals(label, darkApp, resolveNoteDarkTheme(null, darkApp))
                }
            }
        }
    }

    @Test
    fun opaqueReaderSurfacesSupportAllTextRolesAndDistinctActionColours() {
        for (palette in listOf(LightPdfReaderPalette, DarkPdfReaderPalette)) {
            with(palette) {
                val text = mapOf(
                    "ink" to textPrimaryArgb,
                    "secondary" to chromeSecondaryTextArgb,
                    "action" to accentArgb,
                    "translation" to bilingualAccentArgb,
                    "failure" to menuErrorTextArgb
                )
                assertEquals(5, text.values.toSet().size)
                val surfaces = mapOf(
                    "toolbar" to glassSurfaceArgb,
                    "menu" to menuContainerArgb,
                    "canvas" to canvasArgb,
                    "split" to splitPaneBackgroundArgb,
                    "split card" to splitPaneCardArgb,
                    "failure" to errorCardArgb,
                    "track" to capsuleTrackArgb,
                    "inactive tab" to splitTabInactiveBackgroundArgb
                )
                for ((name, background) in surfaces) {
                    for ((role, foreground) in text) {
                        assertContrast("$role on $name", foreground, background)
                    }
                }
                assertContrast("ink segment", glassSurfaceArgb, textPrimaryArgb)
                assertContrast("action segment", onAccentArgb, accentArgb)
                assertContrast("translation segment", onBilingualAccentArgb, bilingualAccentArgb)
                assertContrast("toolbar border", borderArgb, glassSurfaceArgb, 3.0)
                assertContrast("track border", capsuleTrackBorderArgb, capsuleTrackArgb, 3.0)
                assertContrast("inactive track", sliderInactiveTrackArgb, glassSurfaceArgb, 3.0)
                assertContrast("pane divider", splitPaneDividerArgb, splitPaneCardArgb, 3.0)
                assertContrast("failure border", errorCardBorderArgb, errorCardArgb, 3.0)
            }
        }
    }

    private fun assertContrast(label: String, foreground: Int, background: Int, minimum: Double = 4.5) {
        assertEquals(label, 255, foreground ushr 24)
        assertEquals(label, 255, background ushr 24)
        val ratio = PdfReaderAccessibility.contrastRatio(foreground, background)
        assertTrue("$label has contrast $ratio, expected at least $minimum", ratio >= minimum)
    }

    @Test
    fun measuredToolbarKeepsTitleSpaceWhenEveryReaderActionIsPresent() {
        val controls = PdfTopBarControls(bilingualCapsule = true, twoPageSpread = true, splitNotes = true)
        for (scale in listOf(0.85f, 1f, 1.3f, 2f)) {
            val widths = buildPdfTopBarWidths("Bilingual", "Two-page", "Notes & annotations 75") {
                it.length * 6.25f * scale
            }
            for (width in listOf(308, 360, 440, 520, 600, 840, 1002)) {
                val expanded = width >= 600
                val layout = resolvePdfTopBarLayout(width, expanded, widths, controls, scale)
                val remaining = layout.titleWidthDp(width, widths, controls)
                assertTrue("title at ${width}dp × $scale", remaining >= 96f * scale.coerceAtLeast(1f))
                if (width == 600 && scale == 2f) assertFalse(layout.inlineBilingualCapsule)
                if (width == 840 && scale == 1f) assertTrue(layout.inlineBilingualCapsule)
            }
        }
    }
}
