package io.github.lionelsy.zoteroreader.ui.theme

import androidx.compose.material3.ColorScheme
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.toArgb
import io.github.lionelsy.zoteroreader.domain.reading.PdfPaperTint
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * WCAG contrast contract for the editorial light/dark themes.
 *
 * The test reads the same Material color schemes and extended color tokens the app paints, so a
 * palette or mapping change cannot silently drop body text below AA or controls below non-text
 * contrast. The same floors also apply when high-contrast colors are requested.
 */
class ThemeContrastTest {

    private data class ContrastPair(
        val name: String,
        val foregroundArgb: Int,
        val backgroundArgb: Int
    )

    private data class ThemeUnderTest(
        val name: String,
        val scheme: ColorScheme,
        val extended: StudyExtendedColors
    )

    private fun themes(): List<ThemeUnderTest> = listOf(
        ThemeUnderTest("light", EditorialLightColorScheme, LightStudyExtendedColors),
        ThemeUnderTest("dark", EditorialDarkColorScheme, DarkStudyExtendedColors),
        ThemeUnderTest(
            "light high contrast",
            EditorialLightColorScheme.forContrast(highContrast = true, dark = false),
            LightHighContrastStudyExtendedColors
        ),
        ThemeUnderTest(
            "dark high contrast",
            EditorialDarkColorScheme.forContrast(highContrast = true, dark = true),
            DarkHighContrastStudyExtendedColors
        )
    )

    private fun surfaces(scheme: ColorScheme): List<Pair<String, Int>> = listOf(
        "background" to scheme.background.toArgb(),
        "surface" to scheme.surface.toArgb(),
        "surfaceVariant" to scheme.surfaceVariant.toArgb(),
        "surfaceContainerLowest" to scheme.surfaceContainerLowest.toArgb(),
        "surfaceContainerLow" to scheme.surfaceContainerLow.toArgb(),
        "surfaceContainer" to scheme.surfaceContainer.toArgb(),
        "surfaceContainerHigh" to scheme.surfaceContainerHigh.toArgb(),
        "surfaceContainerHighest" to scheme.surfaceContainerHighest.toArgb()
    )

    private fun textPairs(theme: ThemeUnderTest): List<ContrastPair> {
        val scheme = theme.scheme
        val extended = theme.extended
        val pairs = mutableListOf(
            ContrastPair("onBackground/background", scheme.onBackground.toArgb(), scheme.background.toArgb()),
            ContrastPair("onSurface/surface", scheme.onSurface.toArgb(), scheme.surface.toArgb()),
            ContrastPair("onPrimary/primary", scheme.onPrimary.toArgb(), scheme.primary.toArgb()),
            ContrastPair(
                "onPrimaryContainer/primaryContainer",
                scheme.onPrimaryContainer.toArgb(),
                scheme.primaryContainer.toArgb()
            ),
            ContrastPair("onSecondary/secondary", scheme.onSecondary.toArgb(), scheme.secondary.toArgb()),
            ContrastPair(
                "onSecondaryContainer/secondaryContainer",
                scheme.onSecondaryContainer.toArgb(),
                scheme.secondaryContainer.toArgb()
            ),
            ContrastPair("onTertiary/tertiary", scheme.onTertiary.toArgb(), scheme.tertiary.toArgb()),
            ContrastPair(
                "onTertiaryContainer/tertiaryContainer",
                scheme.onTertiaryContainer.toArgb(),
                scheme.tertiaryContainer.toArgb()
            ),
            ContrastPair("onError/error", scheme.onError.toArgb(), scheme.error.toArgb()),
            ContrastPair(
                "onErrorContainer/errorContainer",
                scheme.onErrorContainer.toArgb(),
                scheme.errorContainer.toArgb()
            ),
            ContrastPair(
                "inverseOnSurface/inverseSurface",
                scheme.inverseOnSurface.toArgb(),
                scheme.inverseSurface.toArgb()
            ),
            ContrastPair(
                "inversePrimary/inverseSurface",
                scheme.inversePrimary.toArgb(),
                scheme.inverseSurface.toArgb()
            ),
            ContrastPair(
                "secondary/background",
                scheme.secondary.toArgb(),
                scheme.background.toArgb()
            ),
            ContrastPair("secondary/surface", scheme.secondary.toArgb(), scheme.surface.toArgb()),
            ContrastPair(
                "tertiary/background",
                scheme.tertiary.toArgb(),
                scheme.background.toArgb()
            ),
            ContrastPair("tertiary/surface", scheme.tertiary.toArgb(), scheme.surface.toArgb()),
            ContrastPair("error/background", scheme.error.toArgb(), scheme.background.toArgb()),
            ContrastPair("error/surface", scheme.error.toArgb(), scheme.surface.toArgb()),
            ContrastPair(
                "cachedBadgeText/cachedBadgeBg",
                extended.cachedBadgeText.toArgb(),
                extended.cachedBadgeBg.toArgb()
            ),
            ContrastPair(
                "bilingualBadgeText/bilingualBadgeBg",
                extended.bilingualBadgeText.toArgb(),
                extended.bilingualBadgeBg.toArgb()
            ),
            ContrastPair(
                "warningText/warningBg",
                extended.warningText.toArgb(),
                extended.warningBg.toArgb()
            )
        )

        for ((surfaceName, surfaceArgb) in surfaces(scheme)) {
            pairs += ContrastPair(
                "onBackground/$surfaceName",
                scheme.onBackground.toArgb(),
                surfaceArgb
            )
            pairs += ContrastPair(
                "onSurface/$surfaceName",
                scheme.onSurface.toArgb(),
                surfaceArgb
            )
            pairs += ContrastPair(
                "onSurfaceVariant/$surfaceName",
                scheme.onSurfaceVariant.toArgb(),
                surfaceArgb
            )
            pairs += ContrastPair(
                "primary/$surfaceName",
                scheme.primary.toArgb(),
                surfaceArgb
            )
        }

        val extendedSurfaces = listOf(
            "selectedCardBackground" to extended.selectedCardBackground.toArgb(),
            "notePaperSurface" to extended.notePaperSurface.toArgb(),
            "quoteTint" to extended.quoteTint.toArgb()
        )
        for ((surfaceName, surfaceArgb) in extendedSurfaces) {
            pairs += ContrastPair("onBackground/$surfaceName", scheme.onBackground.toArgb(), surfaceArgb)
            pairs += ContrastPair("onSurfaceVariant/$surfaceName", scheme.onSurfaceVariant.toArgb(), surfaceArgb)
            pairs += ContrastPair("primary/$surfaceName", scheme.primary.toArgb(), surfaceArgb)
        }
        return pairs
    }

    private fun nonTextPairs(theme: ThemeUnderTest): List<ContrastPair> {
        val scheme = theme.scheme
        val pairs = mutableListOf<ContrastPair>()
        for ((surfaceName, surfaceArgb) in surfaces(scheme)) {
            pairs += ContrastPair("outline/$surfaceName", scheme.outline.toArgb(), surfaceArgb)
        }
        // Input borders are painted on Settings cards (surfaceContainerLow), text fields
        // (surface / surfaceContainerLow) and the page background.
        val inputBorder = theme.extended.inputBorder.toArgb()
        pairs += ContrastPair("inputBorder/background", inputBorder, scheme.background.toArgb())
        pairs += ContrastPair("inputBorder/surface", inputBorder, scheme.surface.toArgb())
        pairs += ContrastPair(
            "inputBorder/surfaceContainerLow",
            inputBorder,
            scheme.surfaceContainerLow.toArgb()
        )
        // v1.3.0: the accent doubles as an icon tint (unread dot, links, selected marks) and the
        // status chip icons must read against their own chip background (WCAG 1.4.11).
        for ((surfaceName, surfaceArgb) in surfaces(scheme)) {
            pairs += ContrastPair("primary/$surfaceName", scheme.primary.toArgb(), surfaceArgb)
            pairs += ContrastPair("unreadDot/$surfaceName", theme.extended.unreadDot.toArgb(), surfaceArgb)
        }
        val extended = theme.extended
        pairs += ContrastPair(
            "selectedCardBorder/selectedCardBackground",
            extended.selectedCardBorder.toArgb(),
            extended.selectedCardBackground.toArgb()
        )
        pairs += ContrastPair("cachedBadgeIcon/cachedBadgeBg", extended.cachedBadgeIcon.toArgb(), extended.cachedBadgeBg.toArgb())
        pairs += ContrastPair(
            "bilingualBadgeIcon/bilingualBadgeBg",
            extended.bilingualBadgeIcon.toArgb(),
            extended.bilingualBadgeBg.toArgb()
        )
        pairs += ContrastPair("queuedBadgeIcon/queuedBadgeBg", extended.queuedBadgeIcon.toArgb(), extended.queuedBadgeBg.toArgb())
        return pairs
    }

    /**
     * The v1.3.0 cross product: ten text-like foregrounds on ten surfaces, the way the theme is
     * actually consumed (a status label can sit on a container tone, a chip or the selected card).
     * A token that only clears AA on its "own" background fails here.
     */
    private fun textForegrounds(theme: ThemeUnderTest): List<Pair<String, Int>> {
        val scheme = theme.scheme
        val extended = theme.extended
        return listOf(
            "onBackground" to scheme.onBackground.toArgb(),
            "onSurfaceVariant" to scheme.onSurfaceVariant.toArgb(),
            "primary" to scheme.primary.toArgb(),
            "onPrimaryContainer" to scheme.onPrimaryContainer.toArgb(),
            "secondary" to scheme.secondary.toArgb(),
            "tertiary" to scheme.tertiary.toArgb(),
            "error" to scheme.error.toArgb(),
            "cachedBadgeText" to extended.cachedBadgeText.toArgb(),
            "bilingualBadgeText" to extended.bilingualBadgeText.toArgb(),
            "queuedBadgeText" to extended.queuedBadgeText.toArgb()
        )
    }

    private fun textSurfaces(theme: ThemeUnderTest): List<Pair<String, Int>> {
        val extended = theme.extended
        return surfaces(theme.scheme) + listOf(
            "selectedCardBackground" to extended.selectedCardBackground.toArgb(),
            "notePaperSurface" to extended.notePaperSurface.toArgb()
        )
    }

    @Test
    fun tenTextTokensOnTenSurfacesMeetWcagAaInLightAndDark() {
        for (theme in themes()) {
            val foregrounds = textForegrounds(theme)
            val backgrounds = textSurfaces(theme)
            assertEquals("ten text-like foregrounds", 10, foregrounds.size)
            assertEquals("ten surfaces", 10, backgrounds.size)
            for ((foregroundName, foregroundArgb) in foregrounds) {
                for ((surfaceName, surfaceArgb) in backgrounds) {
                    val ratio = PdfReaderAccessibility.contrastRatio(foregroundArgb, surfaceArgb)
                    assertTrue(
                        "${theme.name} $foregroundName/$surfaceName must be >= " +
                            "${PdfReaderAccessibility.MIN_TEXT_CONTRAST_RATIO}:1, " +
                            "measured ${"%.2f".format(ratio)}:1",
                        ratio >= PdfReaderAccessibility.MIN_TEXT_CONTRAST_RATIO
                    )
                }
            }
        }
    }

    /** Text that sits on a tinted chip or container: checked against that tint, both themes. */
    @Test
    fun statusChipAndWarningTextMeetWcagAaOnTheirOwnTint() {
        for (theme in themes()) {
            val extended = theme.extended
            val scheme = theme.scheme
            val pairs = listOf(
                ContrastPair("queuedBadgeText/queuedBadgeBg", extended.queuedBadgeText.toArgb(), extended.queuedBadgeBg.toArgb()),
                ContrastPair("cachedBadgeText/queuedBadgeBg", extended.cachedBadgeText.toArgb(), extended.queuedBadgeBg.toArgb()),
                ContrastPair(
                    "onSurfaceVariant/queuedBadgeBg",
                    scheme.onSurfaceVariant.toArgb(),
                    extended.queuedBadgeBg.toArgb()
                ),
                ContrastPair("onPrimaryContainer/primaryContainer", scheme.onPrimaryContainer.toArgb(), scheme.primaryContainer.toArgb()),
                // The open paper and selected entries place metadata on the primary container.
                ContrastPair("primary/primaryContainer", scheme.primary.toArgb(), scheme.primaryContainer.toArgb()),
                ContrastPair("onSurfaceVariant/primaryContainer", scheme.onSurfaceVariant.toArgb(), scheme.primaryContainer.toArgb()),
                ContrastPair(
                    "onSecondaryContainer/secondaryContainer",
                    scheme.onSecondaryContainer.toArgb(),
                    scheme.secondaryContainer.toArgb()
                ),
                ContrastPair(
                    "onTertiaryContainer/tertiaryContainer",
                    scheme.onTertiaryContainer.toArgb(),
                    scheme.tertiaryContainer.toArgb()
                ),
                ContrastPair("onErrorContainer/errorContainer", scheme.onErrorContainer.toArgb(), scheme.errorContainer.toArgb()),
                ContrastPair("onBackground/primaryContainer", scheme.onBackground.toArgb(), scheme.primaryContainer.toArgb()),
                ContrastPair("onBackground/secondaryContainer", scheme.onBackground.toArgb(), scheme.secondaryContainer.toArgb()),
                ContrastPair("onBackground/tertiaryContainer", scheme.onBackground.toArgb(), scheme.tertiaryContainer.toArgb()),
                ContrastPair("onBackground/warningBg", scheme.onBackground.toArgb(), extended.warningBg.toArgb())
            )
            for (pair in pairs) {
                val ratio = PdfReaderAccessibility.contrastRatio(pair.foregroundArgb, pair.backgroundArgb)
                assertTrue(
                    "${theme.name} ${pair.name} must be >= " +
                        "${PdfReaderAccessibility.MIN_TEXT_CONTRAST_RATIO}:1, " +
                        "measured ${"%.2f".format(ratio)}:1",
                    ratio >= PdfReaderAccessibility.MIN_TEXT_CONTRAST_RATIO
                )
            }
        }
    }

    /**
     * Status chips carry a neutral text colour. The hue
     * lives only in the chip background and the icon. A tinted chip text would read as noise in a
     * list and sits closest to the contrast floor of the whole palette.
     */
    @Test
    fun statusChipTextIsNeutralWhileOnlyTheChipAndIconCarryTheHue() {
        val light = LightStudyExtendedColors
        val dark = DarkStudyExtendedColors
        for ((name, colors) in listOf("light" to light, "dark" to dark)) {
            assertEquals("$name offline chip text is the neutral secondary text", colors.cachedBadgeText, colors.queuedBadgeText)
            assertNotEquals("$name the offline chip background is tinted", colors.cachedBadgeBg, colors.queuedBadgeBg)
            assertNotEquals("$name the translated chip background is tinted", colors.bilingualBadgeBg, colors.queuedBadgeBg)
        }
        assertEquals("light offline chip text is the neutral secondary text", Color(0xFF4A3F36), light.cachedBadgeText)
        assertEquals("light queued chip text is the neutral secondary text", Color(0xFF4A3F36), light.queuedBadgeText)
        assertEquals("light translated chip text is the neutral primary text", Color(0xFF2F2721), light.bilingualBadgeText)
        assertEquals("dark offline chip text is the neutral secondary text", Color(0xFFD9CCC0), dark.cachedBadgeText)
        assertEquals("dark queued chip text is the neutral secondary text", Color(0xFFD9CCC0), dark.queuedBadgeText)
        assertEquals("dark translated chip text is the neutral primary text", Color(0xFFF3EADF), dark.bilingualBadgeText)
        // The hue is on the icon and the chip, never on the text.
        assertEquals(SageLight, light.cachedBadgeIcon)
        assertEquals(HoneyLight, light.bilingualBadgeIcon)
        assertEquals(SageDark, dark.cachedBadgeIcon)
        assertEquals(HoneyDark, dark.bilingualBadgeIcon)
    }

    @Test
    fun textTokensMeetWcagAaInLightAndDark() {
        for (theme in themes()) {
            for (pair in textPairs(theme)) {
                val ratio = PdfReaderAccessibility.contrastRatio(pair.foregroundArgb, pair.backgroundArgb)
                assertTrue(
                    "${theme.name} ${pair.name} must be >= " +
                        "${PdfReaderAccessibility.MIN_TEXT_CONTRAST_RATIO}:1, " +
                        "measured ${"%.2f".format(ratio)}:1",
                    ratio >= PdfReaderAccessibility.MIN_TEXT_CONTRAST_RATIO
                )
            }
        }
    }

    @Test
    fun outlinesAndInputBordersMeetNonTextContrastInLightAndDark() {
        for (theme in themes()) {
            for (pair in nonTextPairs(theme)) {
                val ratio = PdfReaderAccessibility.contrastRatio(pair.foregroundArgb, pair.backgroundArgb)
                assertTrue(
                    "${theme.name} ${pair.name} must be >= $MIN_NON_TEXT_CONTRAST_RATIO:1, " +
                        "measured ${"%.2f".format(ratio)}:1",
                    ratio >= MIN_NON_TEXT_CONTRAST_RATIO
                )
            }
        }
    }

    /**
     * B+ list cards: status chips keep neutral text on their tinted capsule, the hue only on the
     * chip background and icon, and the unread dot must read on both card surfaces.
     */
    @Test
    fun bPlusListStatusChipsAndUnreadDotMeetContrastInLightAndDark() {
        for (theme in themes()) {
            val scheme = theme.scheme
            val extended = theme.extended
            val textPairs = listOf(
                ContrastPair(
                    "cachedBadgeText/cachedBadgeBg",
                    extended.cachedBadgeText.toArgb(),
                    extended.cachedBadgeBg.toArgb()
                ),
                ContrastPair(
                    "bilingualBadgeText/bilingualBadgeBg",
                    extended.bilingualBadgeText.toArgb(),
                    extended.bilingualBadgeBg.toArgb()
                ),
                ContrastPair(
                    "cachedBadgeText/selectedCardBackground",
                    extended.cachedBadgeText.toArgb(),
                    extended.selectedCardBackground.toArgb()
                ),
                ContrastPair(
                    "bilingualBadgeText/selectedCardBackground",
                    extended.bilingualBadgeText.toArgb(),
                    extended.selectedCardBackground.toArgb()
                ),
                ContrastPair(
                    "queuedBadgeText/queuedBadgeBg",
                    extended.queuedBadgeText.toArgb(),
                    extended.queuedBadgeBg.toArgb()
                ),
                ContrastPair("onSurface/surfaceVariant", scheme.onSurface.toArgb(), scheme.surfaceVariant.toArgb()),
                ContrastPair(
                    "onSurfaceVariant/surfaceVariant",
                    scheme.onSurfaceVariant.toArgb(),
                    scheme.surfaceVariant.toArgb()
                )
            )
            for (pair in textPairs) {
                val ratio = PdfReaderAccessibility.contrastRatio(pair.foregroundArgb, pair.backgroundArgb)
                assertTrue(
                    "${theme.name} ${pair.name} must be >= " +
                        "${PdfReaderAccessibility.MIN_TEXT_CONTRAST_RATIO}:1, " +
                        "measured ${"%.2f".format(ratio)}:1",
                    ratio >= PdfReaderAccessibility.MIN_TEXT_CONTRAST_RATIO
                )
            }
            val nonTextPairs = listOf(
                ContrastPair("unreadDot/surface", extended.unreadDot.toArgb(), scheme.surface.toArgb()),
                ContrastPair(
                    "unreadDot/selectedCardBackground",
                    extended.unreadDot.toArgb(),
                    extended.selectedCardBackground.toArgb()
                ),
                ContrastPair(
                    "cachedBadgeIcon/cachedBadgeBg",
                    extended.cachedBadgeIcon.toArgb(),
                    extended.cachedBadgeBg.toArgb()
                ),
                ContrastPair(
                    "bilingualBadgeIcon/bilingualBadgeBg",
                    extended.bilingualBadgeIcon.toArgb(),
                    extended.bilingualBadgeBg.toArgb()
                )
            )
            for (pair in nonTextPairs) {
                val ratio = PdfReaderAccessibility.contrastRatio(pair.foregroundArgb, pair.backgroundArgb)
                assertTrue(
                    "${theme.name} ${pair.name} must be >= $MIN_NON_TEXT_CONTRAST_RATIO:1, " +
                        "measured ${"%.2f".format(ratio)}:1",
                    ratio >= MIN_NON_TEXT_CONTRAST_RATIO
                )
            }
        }
    }

    /**
     * B+ sidebar: selected rows sit on the warm selected tint with primary text/icon, the oat
     * drawer background carries neutral text, and the tag search field keeps a visible border.
     */
    @Test
    fun bPlusSidebarSelectedRowsAndSearchCapsuleMeetContrastInLightAndDark() {
        for (theme in themes()) {
            val scheme = theme.scheme
            val extended = theme.extended
            val textPairs = listOf(
                ContrastPair(
                    "primary/selectedCardBackground",
                    scheme.primary.toArgb(),
                    extended.selectedCardBackground.toArgb()
                ),
                ContrastPair("onSurface/background", scheme.onSurface.toArgb(), scheme.background.toArgb()),
                ContrastPair(
                    "onSurfaceVariant/background",
                    scheme.onSurfaceVariant.toArgb(),
                    scheme.background.toArgb()
                ),
                ContrastPair("primary/surface", scheme.primary.toArgb(), scheme.surface.toArgb()),
                ContrastPair("onSurface/surface", scheme.onSurface.toArgb(), scheme.surface.toArgb()),
                ContrastPair(
                    "onSurfaceVariant/surfaceVariant",
                    scheme.onSurfaceVariant.toArgb(),
                    scheme.surfaceVariant.toArgb()
                )
            )
            for (pair in textPairs) {
                val ratio = PdfReaderAccessibility.contrastRatio(pair.foregroundArgb, pair.backgroundArgb)
                assertTrue(
                    "${theme.name} ${pair.name} must be >= " +
                        "${PdfReaderAccessibility.MIN_TEXT_CONTRAST_RATIO}:1, " +
                        "measured ${"%.2f".format(ratio)}:1",
                    ratio >= PdfReaderAccessibility.MIN_TEXT_CONTRAST_RATIO
                )
            }
            val nonTextPairs = listOf(
                ContrastPair("unreadDot/background", extended.unreadDot.toArgb(), scheme.background.toArgb()),
                ContrastPair("inputBorder/surface", extended.inputBorder.toArgb(), scheme.surface.toArgb()),
                ContrastPair(
                    "inputBorder/surfaceContainerLow",
                    extended.inputBorder.toArgb(),
                    scheme.surfaceContainerLow.toArgb()
                )
            )
            for (pair in nonTextPairs) {
                val ratio = PdfReaderAccessibility.contrastRatio(pair.foregroundArgb, pair.backgroundArgb)
                assertTrue(
                    "${theme.name} ${pair.name} must be >= $MIN_NON_TEXT_CONTRAST_RATIO:1, " +
                        "measured ${"%.2f".format(ratio)}:1",
                    ratio >= MIN_NON_TEXT_CONTRAST_RATIO
                )
            }
        }
    }

    /**
     * B+ settings: status pill badges carry neutral on-surface text on their tinted capsule, the
     * backup buttons keep on-primary-container text on the primary container, and the
     * OutlinedTextField border stays >= 3:1 on every container it can sit on.
     */
    @Test
    fun settingsStatusBadgesAndInputBordersMeetContrastInLightAndDark() {
        for (theme in themes()) {
            val scheme = theme.scheme
            val extended = theme.extended
            val textPairs = listOf(
                ContrastPair(
                    "onSurface/cachedBadgeBg",
                    scheme.onSurface.toArgb(),
                    extended.cachedBadgeBg.toArgb()
                ),
                ContrastPair(
                    "onSurface/warningBg",
                    scheme.onSurface.toArgb(),
                    extended.warningBg.toArgb()
                ),
                ContrastPair("onSurface/surfaceVariant", scheme.onSurface.toArgb(), scheme.surfaceVariant.toArgb()),
                ContrastPair("onSurface/surface", scheme.onSurface.toArgb(), scheme.surface.toArgb()),
                ContrastPair(
                    "onSurface/surfaceContainerLow",
                    scheme.onSurface.toArgb(),
                    scheme.surfaceContainerLow.toArgb()
                ),
                ContrastPair(
                    "onPrimaryContainer/primaryContainer",
                    scheme.onPrimaryContainer.toArgb(),
                    scheme.primaryContainer.toArgb()
                )
            )
            for (pair in textPairs) {
                val ratio = PdfReaderAccessibility.contrastRatio(pair.foregroundArgb, pair.backgroundArgb)
                assertTrue(
                    "${theme.name} ${pair.name} must be >= " +
                        "${PdfReaderAccessibility.MIN_TEXT_CONTRAST_RATIO}:1, " +
                        "measured ${"%.2f".format(ratio)}:1",
                    ratio >= PdfReaderAccessibility.MIN_TEXT_CONTRAST_RATIO
                )
            }
            val nonTextPairs = listOf(
                ContrastPair("inputBorder/surface", extended.inputBorder.toArgb(), scheme.surface.toArgb()),
                ContrastPair(
                    "inputBorder/surfaceContainerLow",
                    extended.inputBorder.toArgb(),
                    scheme.surfaceContainerLow.toArgb()
                ),
                ContrastPair(
                    "inputBorder/surfaceVariant",
                    extended.inputBorder.toArgb(),
                    scheme.surfaceVariant.toArgb()
                ),
                ContrastPair("outline/surface", scheme.outline.toArgb(), scheme.surface.toArgb()),
                ContrastPair("outline/surfaceVariant", scheme.outline.toArgb(), scheme.surfaceVariant.toArgb()),
                ContrastPair(
                    "outline/primaryContainer",
                    scheme.outline.toArgb(),
                    scheme.primaryContainer.toArgb()
                ),
                ContrastPair("primary/surface", scheme.primary.toArgb(), scheme.surface.toArgb())
            )
            for (pair in nonTextPairs) {
                val ratio = PdfReaderAccessibility.contrastRatio(pair.foregroundArgb, pair.backgroundArgb)
                assertTrue(
                    "${theme.name} ${pair.name} must be >= $MIN_NON_TEXT_CONTRAST_RATIO:1, " +
                        "measured ${"%.2f".format(ratio)}:1",
                    ratio >= MIN_NON_TEXT_CONTRAST_RATIO
                )
            }
            // Settings paper-tint swatches: the ink dot inside each paper disc must stay
            // readable in both themes for every paper.
            for (tint in PdfPaperTint.entries) {
                val ratio = PdfReaderAccessibility.contrastRatio(tint.inkArgb, tint.pageSheetSurfaceArgb)
                assertTrue(
                    "${theme.name} ${tint.name} ink/paper must be >= $MIN_NON_TEXT_CONTRAST_RATIO:1, " +
                        "measured ${"%.2f".format(ratio)}:1",
                    ratio >= MIN_NON_TEXT_CONTRAST_RATIO
                )
            }
        }
    }

    private companion object {
        /** WCAG 1.4.11 non-text contrast for control boundaries and focus indicators. */
        const val MIN_NON_TEXT_CONTRAST_RATIO = 3.0
    }
}
