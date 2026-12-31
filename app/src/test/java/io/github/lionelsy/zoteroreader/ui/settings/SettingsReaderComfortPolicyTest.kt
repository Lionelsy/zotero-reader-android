package io.github.lionelsy.zoteroreader.ui.settings

import io.github.lionelsy.zoteroreader.EnglishTestStrings
import io.github.lionelsy.zoteroreader.R
import io.github.lionelsy.zoteroreader.ResourceFileAppStrings
import io.github.lionelsy.zoteroreader.domain.reading.PdfPaperTint
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Behaviour of the Setting screen "Reader comfort" card's pure policy: which paper tint is
 * selected, what the legacy night-invert switch shows beside it (both read the same resolved
 * tint, so the two controls stay in sync), and the fixed tile order, tags, labels and widths.
 */
class SettingsReaderComfortPolicyTest {

    private val chinese = ResourceFileAppStrings()
    private val english = EnglishTestStrings()

    @Test
    fun lightThemeFirstRunSelectsWarmPaperAndNightSwitchOff() {
        assertEquals(
            PdfPaperTint.WARM_PAPER,
            SettingsReaderComfortPolicy.effectiveTint(null, false, false)
        )
        assertFalse(SettingsReaderComfortPolicy.nightSwitchChecked(null, false, false))
    }

    @Test
    fun darkThemeFirstRunSelectsNightPaperAndNightSwitchOn() {
        assertEquals(
            PdfPaperTint.NIGHT,
            SettingsReaderComfortPolicy.effectiveTint(null, false, true)
        )
        assertTrue(SettingsReaderComfortPolicy.nightSwitchChecked(null, false, true))
    }

    @Test
    fun storedTintAndLegacyFlagResolveToOneSelectionAndSwitchState() {
        for (appDarkTheme in listOf(false, true)) {
            for (legacyNightInvert in listOf(false, true)) {
                assertEquals(
                    "a stored light tint wins over the legacy flag and the app theme",
                    PdfPaperTint.SOFT_GRAY,
                    SettingsReaderComfortPolicy.effectiveTint(
                        PdfPaperTint.SOFT_GRAY,
                        legacyNightInvert,
                        appDarkTheme
                    )
                )
                assertFalse(
                    "a stored light tint keeps the night switch off",
                    SettingsReaderComfortPolicy.nightSwitchChecked(
                        PdfPaperTint.SOFT_GRAY,
                        legacyNightInvert,
                        appDarkTheme
                    )
                )
            }
        }

        for (appDarkTheme in listOf(false, true)) {
            assertEquals(
                PdfPaperTint.NIGHT,
                SettingsReaderComfortPolicy.effectiveTint(null, true, appDarkTheme)
            )
            assertTrue(
                SettingsReaderComfortPolicy.nightSwitchChecked(null, true, appDarkTheme)
            )
        }

        for (tint in PdfPaperTint.entries) {
            for (appDarkTheme in listOf(false, true)) {
                assertEquals(
                    "the legacy switch follows the stored tint $tint",
                    tint.isNight,
                    SettingsReaderComfortPolicy.nightSwitchChecked(
                        tint,
                        !tint.isNight,
                        appDarkTheme
                    )
                )
            }
        }
    }

    @Test
    fun paperTintTagsTileOrderAndLabelsMatchTheContract() {
        assertEquals(4, SettingsReaderComfortPolicy.PAPER_TINT_TILE_COUNT)
        assertEquals(
            listOf(
                PdfPaperTint.ORIGINAL_WHITE,
                PdfPaperTint.WARM_PAPER,
                PdfPaperTint.SOFT_GRAY,
                PdfPaperTint.NIGHT
            ),
            SettingsReaderComfortPolicy.PAPER_TINT_ORDER
        )
        assertEquals(
            "settings_paper_tint_original_white",
            SettingsReaderComfortPolicy.paperTintTag(PdfPaperTint.ORIGINAL_WHITE)
        )
        assertEquals(
            "settings_paper_tint_warm_paper",
            SettingsReaderComfortPolicy.paperTintTag(PdfPaperTint.WARM_PAPER)
        )
        assertEquals(
            "settings_paper_tint_soft_gray",
            SettingsReaderComfortPolicy.paperTintTag(PdfPaperTint.SOFT_GRAY)
        )
        assertEquals(
            "settings_paper_tint_night",
            SettingsReaderComfortPolicy.paperTintTag(PdfPaperTint.NIGHT)
        )

        val labels = mapOf(
            PdfPaperTint.ORIGINAL_WHITE to Triple(
                R.string.settings_reader_comfort_tint_original_white,
                "原白",
                "Original white"
            ),
            PdfPaperTint.WARM_PAPER to Triple(
                R.string.settings_reader_comfort_tint_warm_paper,
                "暖纸",
                "Warm paper"
            ),
            PdfPaperTint.SOFT_GRAY to Triple(
                R.string.settings_reader_comfort_tint_soft_gray,
                "柔灰",
                "Soft gray"
            ),
            PdfPaperTint.NIGHT to Triple(
                R.string.settings_reader_comfort_tint_night,
                "夜间",
                "Night"
            )
        )
        labels.forEach { (tint, expected) ->
            val (resId, chineseText, englishText) = expected
            assertEquals(resId, SettingsReaderComfortPolicy.paperTintLabelRes(tint))
            assertEquals(chineseText, chinese[resId])
            assertEquals(englishText, english[resId])
            assertTrue(chineseText.isNotBlank())
            assertTrue(englishText.isNotBlank())
        }
    }

    @Test
    fun fourPaperTintTilesClearTheMinimumTouchTargetAtThePhoneContentWidth() {
        assertEquals(8f, SettingsReaderComfortPolicy.PAPER_TINT_TILE_GAP_DP, 0f)
        assertEquals(67f, SettingsReaderComfortPolicy.paperTintTileWidthDp(292f), 0f)
        assertEquals(
            SettingsReaderComfortPolicy.paperTintTileWidthDp(292f),
            SettingsReaderComfortPolicy.paperTintTileWidthDp(292f, gapDp = 8f),
            0f
        )
        assertTrue(SettingsReaderComfortPolicy.paperTintTileWidthDp(292f) >= 48f)
        assertTrue(
            "four tiles must stay wider than 48dp even on a 220dp content width",
            SettingsReaderComfortPolicy.paperTintTileWidthDp(220f) > 48f
        )
        assertEquals(49f, SettingsReaderComfortPolicy.paperTintTileWidthDp(220f), 0.001f)
    }
}
