package io.github.lionelsy.zoteroreader.ui.theme

import androidx.compose.material3.ColorScheme
import androidx.compose.ui.graphics.toArgb
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * WCAG contrast contract for the editorial light/dark themes.
 *
 * The test reads the same Material color schemes and extended color tokens the app paints, so a
 * palette or mapping change cannot silently drop body text below AA or controls below non-text
 * contrast. High-contrast tokens are opt-in and intentionally outside this contract.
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
        ThemeUnderTest("dark", EditorialDarkColorScheme, DarkStudyExtendedColors)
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
        return pairs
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

    private companion object {
        /** WCAG 1.4.11 non-text contrast for control boundaries and focus indicators. */
        const val MIN_NON_TEXT_CONTRAST_RATIO = 3.0
    }
}
