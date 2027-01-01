package io.github.lionelsy.zoteroreader.ui.pdf

import io.github.lionelsy.zoteroreader.domain.reading.PdfPaperTint
import io.github.lionelsy.zoteroreader.domain.reading.PdfReadingComfort
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotSame
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Policy of the v1.3.0 reader comfort features: the paper tint the reader opens with, the
 * migration of the old night-invert switch, the night button, the switch defaults and the
 * pure-colour check of every paper matrix.
 */
class PdfReadingComfortTest {

    @Test
    fun defaultTintFollowsTheAppTheme() {
        assertEquals("a light app opens on warm paper", PdfPaperTint.WARM_PAPER, PdfReadingComfort.defaultPaperTint(appDarkTheme = false))
        assertEquals("a dark app opens on the night page", PdfPaperTint.NIGHT, PdfReadingComfort.defaultPaperTint(appDarkTheme = true))
    }

    @Test
    fun storedTintWinsOverTheLegacyFlagAndOverTheTheme() {
        for (tint in PdfPaperTint.entries) {
            for (legacyNight in listOf(false, true)) {
                for (appDark in listOf(false, true)) {
                    assertEquals(
                        "stored $tint with legacyNightInvert=$legacyNight appDark=$appDark",
                        tint,
                        PdfReadingComfort.resolvePaperTint(storedTint = tint, legacyNightInvert = legacyNight, appDarkTheme = appDark)
                    )
                }
            }
        }
    }

    @Test
    fun theLegacyNightSwitchMigratesToTheNightTint() {
        for (appDark in listOf(false, true)) {
            assertEquals(
                "a user who had night inversion on keeps the night page (appDark=$appDark)",
                PdfPaperTint.NIGHT,
                PdfReadingComfort.resolvePaperTint(storedTint = null, legacyNightInvert = true, appDarkTheme = appDark)
            )
        }
        assertEquals(
            "a light app without a choice opens on warm paper",
            PdfPaperTint.WARM_PAPER,
            PdfReadingComfort.resolvePaperTint(storedTint = null, legacyNightInvert = false, appDarkTheme = false)
        )
        assertEquals(
            "a dark app without a choice opens on night",
            PdfPaperTint.NIGHT,
            PdfReadingComfort.resolvePaperTint(storedTint = null, legacyNightInvert = false, appDarkTheme = true)
        )
    }

    @Test
    fun theNightButtonTogglesBetweenNightAndTheLastLightPaper() {
        assertEquals(
            "a light paper goes to night",
            PdfPaperTint.NIGHT,
            PdfReadingComfort.toggledPaperTint(PdfPaperTint.WARM_PAPER, PdfPaperTint.SOFT_GRAY)
        )
        assertEquals(
            "night returns to the last light paper",
            PdfPaperTint.SOFT_GRAY,
            PdfReadingComfort.toggledPaperTint(PdfPaperTint.NIGHT, PdfPaperTint.SOFT_GRAY)
        )
        assertEquals(
            "night without a remembered light paper returns to warm paper",
            PdfPaperTint.WARM_PAPER,
            PdfReadingComfort.toggledPaperTint(PdfPaperTint.NIGHT, PdfPaperTint.NIGHT)
        )
    }

    @Test
    fun theNightButtonReturnsToThePersistedLightPaperNotTheThemeDefault() {
        assertEquals(PdfPaperTint.SOFT_GRAY, PdfReadingComfort.lastLightPaperTintFor(PdfPaperTint.SOFT_GRAY))
        assertEquals(PdfPaperTint.ORIGINAL_WHITE, PdfReadingComfort.lastLightPaperTintFor(PdfPaperTint.ORIGINAL_WHITE))
        assertEquals(PdfPaperTint.WARM_PAPER, PdfReadingComfort.lastLightPaperTintFor(PdfPaperTint.NIGHT))
        assertEquals(PdfPaperTint.WARM_PAPER, PdfReadingComfort.lastLightPaperTintFor(null))
        assertEquals(
            "a stored light paper wins over the remembered light paper",
            PdfPaperTint.SOFT_GRAY,
            PdfReadingComfort.lastLightPaperTintFor(
                selectedTint = PdfPaperTint.SOFT_GRAY,
                rememberedLightTint = PdfPaperTint.ORIGINAL_WHITE
            )
        )
        assertEquals(
            "no stored light paper falls back to the remembered light paper",
            PdfPaperTint.SOFT_GRAY,
            PdfReadingComfort.lastLightPaperTintFor(
                selectedTint = PdfPaperTint.NIGHT,
                rememberedLightTint = PdfPaperTint.SOFT_GRAY
            )
        )
        assertEquals(
            PdfPaperTint.SOFT_GRAY,
            PdfReadingComfort.lastLightPaperTintFor(
                selectedTint = null,
                rememberedLightTint = PdfPaperTint.SOFT_GRAY
            )
        )
        assertEquals(
            "a night value is never a remembered light paper",
            PdfPaperTint.WARM_PAPER,
            PdfReadingComfort.lastLightPaperTintFor(
                selectedTint = null,
                rememberedLightTint = PdfPaperTint.NIGHT
            )
        )
    }

    @Test
    fun theNightButtonNeverLandsOnTheTintThatWasAlreadyShowing() {
        for (current in PdfPaperTint.entries) {
            for (last in PdfPaperTint.entries) {
                val next = PdfReadingComfort.toggledPaperTint(current, last)
                assertNotEquals("current=$current last=$last", current, next)
                assertEquals("the result is night exactly when it left a light paper", !current.isNight, next.isNight)
            }
        }
    }

    @Test
    fun theLegacyFlagMirrorsWhetherTheTintIsNight() {
        for (tint in PdfPaperTint.entries) {
            assertEquals(tint.isNight, PdfReadingComfort.legacyNightInvertValue(tint))
        }
        assertEquals(true, PdfReadingComfort.legacyNightInvertValue(PdfPaperTint.NIGHT))
        assertEquals(false, PdfReadingComfort.legacyNightInvertValue(PdfPaperTint.WARM_PAPER))
    }

    @Test
    fun comfortSwitchesFallBackToTheirDefaults() {
        assertEquals(false, PdfReadingComfort.DEFAULT_KEEP_SCREEN_ON)
        assertEquals(true, PdfReadingComfort.DEFAULT_SMART_FIT_ENABLED)
        assertEquals(false, PdfReadingComfort.resolveKeepScreenOn(null))
        assertEquals(true, PdfReadingComfort.resolveKeepScreenOn(true))
        assertEquals(false, PdfReadingComfort.resolveKeepScreenOn(false))
        assertEquals(true, PdfReadingComfort.resolveSmartFitEnabled(null))
        assertEquals(false, PdfReadingComfort.resolveSmartFitEnabled(false))
        assertTrue("smart fit stays below the pinch limit", PdfReadingComfort.SMART_FIT_MAX_SCALE < 3.5f)
        assertTrue("smart fit only ever zooms in", PdfReadingComfort.SMART_FIT_MAX_SCALE >= 1f)
    }

    @Test
    fun everySolidColorLandsOnThePaperAndInkOfItsTint() {
        val white = 0xFFFFFFFF.toInt()
        val black = 0xFF000000.toInt()
        val midGrey = 0xFF808080.toInt()
        for (tint in PdfPaperTint.entries) {
            assertEquals("$tint white becomes the paper", tint.paperArgb, PdfReadingComfort.solidColorOnPaper(tint, white))
            assertEquals("$tint black becomes the ink", tint.inkArgb, PdfReadingComfort.solidColorOnPaper(tint, black))
            val grey = PdfReadingComfort.solidColorOnPaper(tint, midGrey)
            fun between(ink: Int, paper: Int, value: Int): Boolean = value in minOf(ink, paper)..maxOf(ink, paper)
            fun channel(argb: Int, shift: Int): Int = (argb shr shift) and 0xFF
            assertTrue(
                "$tint a mid grey stays between ink and paper in every channel",
                between(channel(tint.inkArgb, 16), channel(tint.paperArgb, 16), channel(grey, 16)) &&
                    between(channel(tint.inkArgb, 8), channel(tint.paperArgb, 8), channel(grey, 8)) &&
                    between(channel(tint.inkArgb, 0), channel(tint.paperArgb, 0), channel(grey, 0))
            )
        }
        assertNull("the untouched page has no matrix", PdfReadingComfort.paperTintColorMatrix(PdfPaperTint.ORIGINAL_WHITE))
        assertEquals(
            "the untouched page keeps its colours",
            0xFF123456.toInt(),
            PdfReadingComfort.solidColorOnPaper(PdfPaperTint.ORIGINAL_WHITE, 0xFF123456.toInt())
        )
    }

    @Test
    fun everyTintMatrixIsAFreshFullRowMajorMatrix() {
        for (tint in PdfPaperTint.entries) {
            val first = PdfReadingComfort.paperTintColorMatrix(tint)
            val second = PdfReadingComfort.paperTintColorMatrix(tint)
            if (tint == PdfPaperTint.ORIGINAL_WHITE) {
                assertNull(first)
                assertNull(second)
                continue
            }
            val matrix = requireNotNull(first)
            assertEquals("$tint 4x5 matrix", 20, matrix.size)
            assertTrue("$tint callers must not share one array", matrix !== requireNotNull(second))
            // Alpha passes through untouched.
            assertEquals("$tint alpha scale", 1f, matrix[18], 0f)
            assertEquals("$tint alpha offset", 0f, matrix[19], 0f)
            assertEquals("$tint alpha ignores colour", 0f, matrix[15], 0f)
            assertEquals("$tint alpha ignores colour", 0f, matrix[16], 0f)
            assertEquals("$tint alpha ignores colour", 0f, matrix[17], 0f)
        }
    }
}
