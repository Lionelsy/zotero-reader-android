package io.github.lionelsy.zoteroreader.ui.theme

import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.compositeOver
import androidx.compose.ui.graphics.toArgb
import org.junit.Assert.assertEquals
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test

/** Independent sRGB fixtures for the printed page, inset paper and reading-state markers. */
class GazetteColorRolesTest {
    @Test
    fun everyMaterialAndStudyRoleMatchesTheApprovedDayAndNightInks() {
        for (dark in listOf(false, true)) {
            for (highContrast in listOf(false, true)) {
                val base = if (dark) EditorialDarkColorScheme else EditorialLightColorScheme
                val scheme = base.forContrast(highContrast, dark)
                val extended = resolveStudyExtendedColors(dark, highContrast)
                if (!highContrast) assertSame(base, scheme)

                fun checkRole(name: String, actual: Color, lightRgb: Int, darkRgb: Int) {
                    val expected = (if (dark) darkRgb else lightRgb) or 0xFF000000.toInt()
                    assertEquals("$name dark=$dark highContrast=$highContrast", expected, actual.toArgb())
                }

                with(scheme) {
                    checkRole("primary", primary, 0x8A1F24, 0xEAA09A)
                    checkRole("onPrimary", onPrimary, 0xFFF6E8, 0x2E1917)
                    checkRole("primaryContainer", primaryContainer, 0xEDDFCD, 0x392521)
                    checkRole("onPrimaryContainer", onPrimaryContainer, 0x5A141A, 0xF8DBD7)
                    checkRole("inversePrimary", inversePrimary, 0xEAA09A, 0x8A1F24)
                    checkRole("secondary", secondary, 0x4B6743, 0xA7C598)
                    checkRole("onSecondary", onSecondary, 0xFFFFFF, 0x1B2A16)
                    checkRole("secondaryContainer", secondaryContainer, 0xDCE5D2, 0x2C3828)
                    checkRole("onSecondaryContainer", onSecondaryContainer, 0x2F4529, 0xCFE3C0)
                    checkRole("tertiary", tertiary, 0x7D5410, 0xE2BE7A)
                    checkRole("onTertiary", onTertiary, 0xFFFFFF, 0x3B2A08)
                    checkRole("tertiaryContainer", tertiaryContainer, 0xF1E2BF, 0x3E3220)
                    checkRole("onTertiaryContainer", onTertiaryContainer, 0x5A3A08, 0xF0D49A)
                    checkRole("error", error, 0x9B2A14, 0xFFAC89)
                    checkRole("onError", onError, 0xFFFFFF, 0x441707)
                    checkRole("errorContainer", errorContainer, 0xFCE3DD, 0x48251E)
                    checkRole("onErrorContainer", onErrorContainer, 0x721F0F, 0xFFDAD1)
                    checkRole("background", background, 0xF3ECDD, 0x1B1715)
                    checkRole("onBackground", onBackground, 0x1D1A16, 0xF4EBDD)
                    checkRole("surface", surface, 0xE8DEC9, 0x28221F)
                    checkRole("onSurface", onSurface, 0x1D1A16, 0xF4EBDD)
                    checkRole("surfaceVariant", surfaceVariant, 0xE8DEC9, 0x302925)
                    checkRole("surfaceTint", surfaceTint, 0x8A1F24, 0xEAA09A)
                    checkRole("inverseSurface", inverseSurface, 0x1D1A16, 0xF4EBDD)
                    checkRole("inverseOnSurface", inverseOnSurface, 0xF3ECDD, 0x1B1715)
                    checkRole("scrim", scrim, 0x000000, 0x000000)
                    checkRole("surfaceBright", surfaceBright, 0xFCF7EE, 0x392F2A)
                    checkRole("surfaceDim", surfaceDim, 0xE8DEC9, 0x130F0D)
                    checkRole("surfaceContainerLowest", surfaceContainerLowest, 0xFCF7EE, 0x130F0D)
                    checkRole("surfaceContainerLow", surfaceContainerLow, 0xF6EFE1, 0x201B18)
                    checkRole("surfaceContainer", surfaceContainer, 0xEFE5D3, 0x28221F)
                    checkRole("surfaceContainerHigh", surfaceContainerHigh, 0xEBE0CE, 0x302925)
                    checkRole("surfaceContainerHighest", surfaceContainerHighest, 0xE8DEC9, 0x392F2A)
                    if (highContrast) {
                        checkRole("onSurfaceVariant", onSurfaceVariant, 0x372D25, 0xF0E6D9)
                        checkRole("outline", outline, 0x5B5144, 0xC7B7A3)
                        checkRole("outlineVariant", outlineVariant, 0x5B5144, 0xC7B7A3)
                    } else {
                        checkRole("onSurfaceVariant", onSurfaceVariant, 0x5B5144, 0xC7B7A3)
                        checkRole("outline", outline, 0x796B5A, 0x998C7D)
                        checkRole("outlineVariant", outlineVariant, 0xC4BAAA, 0x554940)
                    }
                }
                with(extended) {
                    checkRole("selectedCardBackground", selectedCardBackground, 0xEDDFCD, 0x392521)
                    checkRole("selectedCardBorder", selectedCardBorder, 0x8A1F24, 0xEAA09A)
                    checkRole("unreadDot", unreadDot, 0x8A1F24, 0xEAA09A)
                    checkRole("cachedBadgeText", cachedBadgeText, 0x4A3F36, 0xD9CCC0)
                    checkRole("cachedBadgeBg", cachedBadgeBg, 0xDCE5D2, 0x2C3828)
                    checkRole("bilingualBadgeText", bilingualBadgeText, 0x2F2721, 0xF3EADF)
                    checkRole("bilingualBadgeBg", bilingualBadgeBg, 0xF1E2BF, 0x3E3220)
                    checkRole("bilingualBadgeBorder", bilingualBadgeBorder, 0x7D5410, 0xE2BE7A)
                    checkRole("warningBg", warningBg, 0xF7EBD0, 0x3E3220)
                    checkRole("warningBorder", warningBorder, 0x7D5410, 0xE2BE7A)
                    checkRole("warningText", warningText, 0x7D5410, 0xE2BE7A)
                    checkRole("notePaperSurface", notePaperSurface, 0xF3ECDD, 0x1B1715)
                    checkRole("quoteTint", quoteTint, 0xE8DEC9, 0x28221F)
                    checkRole("cachedBadgeIcon", cachedBadgeIcon, 0x4B6743, 0xA7C598)
                    checkRole("bilingualBadgeIcon", bilingualBadgeIcon, 0x7D5410, 0xE2BE7A)
                    checkRole("queuedBadgeText", queuedBadgeText, 0x4A3F36, 0xD9CCC0)
                    checkRole("queuedBadgeBg", queuedBadgeBg, 0xECE3D5, 0x2E2620)
                    checkRole("queuedBadgeIcon", queuedBadgeIcon, 0x5B5144, 0xC7B7A3)
                    checkRole("gazetteRule", gazetteRule, 0x1D1A16, 0xCEBEAD)
                    if (highContrast) {
                        checkRole("hairlineDivider", hairlineDivider, 0x5B5144, 0xC7B7A3)
                        checkRole("inputBorder", inputBorder, 0x5B5144, 0xC7B7A3)
                        checkRole("gazetteMeta", gazetteMeta, 0x372D25, 0xF0E6D9)
                        checkRole("gazetteRail", gazetteRail, 0x5B5144, 0xC7B7A3)
                    } else {
                        checkRole("hairlineDivider", hairlineDivider, 0xC4BAAA, 0x554940)
                        checkRole("inputBorder", inputBorder, 0x796B5A, 0x998C7D)
                        checkRole("gazetteMeta", gazetteMeta, 0x6E6557, 0xC7B7A3)
                        checkRole("gazetteRail", gazetteRail, 0x998D7A, 0x8C8074)
                    }
                }
            }
        }
    }

    private fun ratio(ink: Color, paper: Color): Double =
        PdfReaderAccessibility.contrastRatio(ink.toArgb(), paper.toArgb())

    private fun requireRatio(name: String, ink: Color, paper: Color, floor: Double = 4.5) {
        val value = ratio(ink, paper)
        assertTrue("$name $ink on $paper measured $value, expected >= $floor", value >= floor)
    }

    @Test
    fun statusTextRetainsItsPreMigrationContrastMarginInEveryMode() {
        for (dark in listOf(false, true)) {
            for (highContrast in listOf(false, true)) {
                with(resolveStudyExtendedColors(dark, highContrast)) {
                    requireRatio("offline", cachedBadgeText, cachedBadgeBg, if (dark) 7.83645 else 7.87251)
                    requireRatio("bilingual", bilingualBadgeText, bilingualBadgeBg, if (dark) 10.49132 else 11.42400)
                    requireRatio("queued", queuedBadgeText, queuedBadgeBg, if (dark) 9.43853 else 8.03478)
                    requireRatio("warning outline", warningBorder, warningBg, 3.0)
                    requireRatio("edition outline", bilingualBadgeBorder, bilingualBadgeBg, 3.0)
                    assertEquals(3, setOf(cachedBadgeBg, bilingualBadgeBg, queuedBadgeBg).size)
                }
            }
        }
    }

    @Test
    fun secondaryInksAndControlBoundariesCoverEveryPanelAndTheCompositeGuideTint() {
        for (dark in listOf(false, true)) {
            val base = if (dark) EditorialDarkColorScheme else EditorialLightColorScheme
            for (hc in listOf(false, true)) {
                val palette = resolveStudyExtendedColors(dark, hc)
                with(base.forContrast(hc, dark)) {
                    val guide = primaryContainer.copy(alpha = 0.32f).compositeOver(surface)
                    val panels = listOf(
                        background, surface, surfaceVariant, surfaceContainerLowest, surfaceContainerLow,
                        surfaceContainer, surfaceContainerHigh, surfaceContainerHighest,
                        palette.selectedCardBackground, palette.notePaperSurface, secondaryContainer,
                        tertiaryContainer, palette.warningBg, errorContainer, palette.queuedBadgeBg, guide
                    )
                    for (panel in panels) {
                        requireRatio("main", onSurface, panel)
                        requireRatio("secondary", onSurfaceVariant, panel)
                        requireRatio("primary", primary, panel)
                        requireRatio("error", error, panel)
                        requireRatio("neutral status", palette.cachedBadgeText, panel)
                        requireRatio("section rule", palette.gazetteRule, panel)
                        requireRatio("input", palette.inputBorder, panel, if (hc) 4.5 else 3.0)
                        requireRatio("outline", outline, panel, if (hc) 4.5 else 3.0)
                    }
                    requireRatio("metadata", palette.gazetteMeta, background)
                    requireRatio("ink action", background, onSurface)
                    requireRatio("system icons", if (dark) Color.White else Color.Black, background)
                }
            }
        }
    }

    @Test
    fun lightMetadataInkIsReservedForThePageAndCannotReplaceThePanelInk() {
        val meta = LightStudyExtendedColors.gazetteMeta
        assertTrue(ratio(meta, EditorialLightColorScheme.surface) < 4.5)
        assertTrue(ratio(meta, LightStudyExtendedColors.selectedCardBackground) < 4.5)
    }
}
