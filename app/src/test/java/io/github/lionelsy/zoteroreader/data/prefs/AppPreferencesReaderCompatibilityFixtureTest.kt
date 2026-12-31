package io.github.lionelsy.zoteroreader.data.prefs

import io.github.lionelsy.zoteroreader.ResourceFileAppStrings
import io.github.lionelsy.zoteroreader.domain.reading.PdfReadingComfort
import io.github.lionelsy.zoteroreader.domain.translation.TranslationFormatPreference
import io.github.lionelsy.zoteroreader.domain.reading.PdfPaperTint
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNotSame
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Compatibility fixture for the reader comfort preferences and the paper-tint palette: the
 * literal preference keys written by older releases, the frozen enum names and order, the ARGB
 * tuples of every tint, and the rounding anchors of the public solid-colour mapping.
 */
class AppPreferencesReaderCompatibilityFixtureTest {

    private val strings = ResourceFileAppStrings()

    private fun newPrefs(store: InMemoryGeneralPrefsStore): AppPreferences =
        AppPreferences.createForTesting(generalStore = store, strings = strings)

    @Test
    fun literalPreferenceKeysSeedCurrentReaders() {
        val store = InMemoryGeneralPrefsStore()
        store.putBoolean("pdf_night_invert", true)
        store.putString("pdf_paper_tint", "NIGHT")
        store.putString("pdf_last_light_paper_tint", "SOFT_GRAY")
        store.putBoolean("pdf_keep_screen_on", true)
        store.putBoolean("pdf_smart_fit_enabled", false)
        store.putString("translation_pdf_format_preference", "DUAL_FIRST")

        val prefs = newPrefs(store)
        assertEquals(PdfPaperTint.NIGHT, prefs.pdfPaperTint)
        assertTrue(prefs.pdfNightInvert)
        assertTrue(prefs.pdfKeepScreenOn)
        assertFalse(prefs.pdfSmartFitEnabled)
        assertEquals(TranslationFormatPreference.DUAL_FIRST, prefs.translationPdfFormatPreference)

        val snapshot = prefs.settingsFlow.value
        assertEquals(PdfPaperTint.NIGHT, snapshot.pdfPaperTint)
        assertEquals(PdfPaperTint.SOFT_GRAY, snapshot.pdfLastLightPaperTint)
        assertTrue(snapshot.pdfNightInvert)
        assertTrue(snapshot.pdfKeepScreenOn)
        assertFalse(snapshot.pdfSmartFitEnabled)
    }

    @Test
    fun legacyNightInvertOnlyUpgradeResolvesNightAndThemeDefault() {
        val nightStore = InMemoryGeneralPrefsStore()
        nightStore.putBoolean("pdf_night_invert", true)
        val nightPrefs = newPrefs(nightStore)
        assertNull(nightPrefs.pdfPaperTint)
        assertTrue(nightPrefs.pdfNightInvert)
        assertEquals(
            PdfPaperTint.NIGHT,
            PdfReadingComfort.resolvePaperTint(
                storedTint = nightPrefs.pdfPaperTint,
                legacyNightInvert = nightPrefs.pdfNightInvert,
                appDarkTheme = false
            )
        )

        val lightStore = InMemoryGeneralPrefsStore()
        lightStore.putBoolean("pdf_night_invert", false)
        val lightPrefs = newPrefs(lightStore)
        assertNull(lightPrefs.pdfPaperTint)
        assertFalse(lightPrefs.pdfNightInvert)
        assertEquals(
            PdfPaperTint.WARM_PAPER,
            PdfReadingComfort.resolvePaperTint(
                storedTint = lightPrefs.pdfPaperTint,
                legacyNightInvert = lightPrefs.pdfNightInvert,
                appDarkTheme = false
            )
        )
        assertEquals(
            PdfPaperTint.NIGHT,
            PdfReadingComfort.resolvePaperTint(
                storedTint = lightPrefs.pdfPaperTint,
                legacyNightInvert = lightPrefs.pdfNightInvert,
                appDarkTheme = true
            )
        )

        val emptyPrefs = newPrefs(InMemoryGeneralPrefsStore())
        assertNull(emptyPrefs.pdfPaperTint)
        assertFalse(emptyPrefs.pdfNightInvert)
        assertEquals(
            PdfPaperTint.WARM_PAPER,
            PdfReadingComfort.resolvePaperTint(
                storedTint = emptyPrefs.pdfPaperTint,
                legacyNightInvert = emptyPrefs.pdfNightInvert,
                appDarkTheme = false
            )
        )
        assertEquals(
            PdfPaperTint.NIGHT,
            PdfReadingComfort.resolvePaperTint(
                storedTint = emptyPrefs.pdfPaperTint,
                legacyNightInvert = emptyPrefs.pdfNightInvert,
                appDarkTheme = true
            )
        )
    }

    @Test
    fun invalidStoredNamesFallBackWithoutPinningDefaults() {
        val unknownTintStore = InMemoryGeneralPrefsStore()
        unknownTintStore.putString("pdf_paper_tint", "NOT_A_TINT")
        val unknownTintPrefs = newPrefs(unknownTintStore)
        assertNull(unknownTintPrefs.pdfPaperTint)
        assertNull(unknownTintPrefs.settingsFlow.value.pdfPaperTint)

        val emptyNameStore = InMemoryGeneralPrefsStore()
        emptyNameStore.putString("pdf_paper_tint", "")
        val emptyNamePrefs = newPrefs(emptyNameStore)
        assertNull(emptyNamePrefs.pdfPaperTint)

        val nightAsLastLightStore = InMemoryGeneralPrefsStore()
        nightAsLastLightStore.putString("pdf_last_light_paper_tint", "NIGHT")
        val nightAsLastLightPrefs = newPrefs(nightAsLastLightStore)
        nightAsLastLightPrefs.pdfNightInvert = false
        assertEquals(PdfPaperTint.WARM_PAPER, nightAsLastLightPrefs.pdfPaperTint)
        assertFalse(nightAsLastLightPrefs.pdfNightInvert)
        assertEquals("WARM_PAPER", nightAsLastLightStore.getString("pdf_paper_tint"))
        assertEquals("NIGHT", nightAsLastLightStore.getString("pdf_last_light_paper_tint"))

        val unknownFormatStore = InMemoryGeneralPrefsStore()
        unknownFormatStore.putString("translation_pdf_format_preference", "UNKNOWN")
        val unknownFormatPrefs = newPrefs(unknownFormatStore)
        assertEquals(
            TranslationFormatPreference.MONO_FIRST,
            unknownFormatPrefs.translationPdfFormatPreference
        )

        val missingFormatPrefs = newPrefs(InMemoryGeneralPrefsStore())
        assertEquals(
            TranslationFormatPreference.MONO_FIRST,
            missingFormatPrefs.translationPdfFormatPreference
        )
    }

    @Test
    fun choosingTintsAndFormatWritesExactLiteralKeysAndEnumNames() {
        val store = InMemoryGeneralPrefsStore()
        val prefs = newPrefs(store)

        prefs.pdfPaperTint = PdfPaperTint.SOFT_GRAY
        assertEquals("SOFT_GRAY", store.getString("pdf_paper_tint"))
        assertEquals(false, store.getBoolean("pdf_night_invert", true))
        assertEquals("SOFT_GRAY", store.getString("pdf_last_light_paper_tint"))
        assertEquals(PdfPaperTint.SOFT_GRAY, prefs.pdfPaperTint)
        assertFalse(prefs.pdfNightInvert)

        prefs.pdfPaperTint = PdfPaperTint.NIGHT
        assertEquals("NIGHT", store.getString("pdf_paper_tint"))
        assertEquals(true, store.getBoolean("pdf_night_invert", false))
        assertEquals("SOFT_GRAY", store.getString("pdf_last_light_paper_tint"))
        assertEquals(PdfPaperTint.NIGHT, prefs.pdfPaperTint)
        assertTrue(prefs.pdfNightInvert)

        prefs.pdfPaperTint = PdfPaperTint.WARM_PAPER
        assertEquals("WARM_PAPER", store.getString("pdf_paper_tint"))
        assertEquals(false, store.getBoolean("pdf_night_invert", true))
        assertEquals("WARM_PAPER", store.getString("pdf_last_light_paper_tint"))

        prefs.pdfPaperTint = PdfPaperTint.ORIGINAL_WHITE
        assertEquals("ORIGINAL_WHITE", store.getString("pdf_paper_tint"))
        assertEquals(false, store.getBoolean("pdf_night_invert", true))
        assertEquals("ORIGINAL_WHITE", store.getString("pdf_last_light_paper_tint"))

        prefs.pdfPaperTint = null
        assertNull(store.getString("pdf_paper_tint"))
        assertNull(prefs.pdfPaperTint)

        prefs.pdfKeepScreenOn = true
        assertEquals(true, store.getBoolean("pdf_keep_screen_on", false))
        prefs.pdfSmartFitEnabled = false
        assertEquals(false, store.getBoolean("pdf_smart_fit_enabled", true))

        prefs.translationPdfFormatPreference = TranslationFormatPreference.BOTH
        assertEquals("BOTH", store.getString("translation_pdf_format_preference"))
        prefs.translationPdfFormatPreference = TranslationFormatPreference.DUAL_FIRST
        assertEquals("DUAL_FIRST", store.getString("translation_pdf_format_preference"))
        prefs.translationPdfFormatPreference = TranslationFormatPreference.MONO_FIRST
        assertEquals("MONO_FIRST", store.getString("translation_pdf_format_preference"))
        assertEquals(
            TranslationFormatPreference.MONO_FIRST,
            prefs.translationPdfFormatPreference
        )
    }

    @Test
    fun restoreLegacyNightInvertWritesOrClearsLiteralKeys() {
        val emptyStore = InMemoryGeneralPrefsStore()
        val emptyPrefs = newPrefs(emptyStore)
        emptyPrefs.restoreLegacyNightInvert(false)
        assertEquals(false, emptyStore.getBoolean("pdf_night_invert", true))
        assertNull(emptyStore.getString("pdf_paper_tint"))
        assertNull(emptyPrefs.pdfPaperTint)
        assertFalse(emptyPrefs.settingsFlow.value.pdfNightInvert)

        val store = InMemoryGeneralPrefsStore()
        val prefs = newPrefs(store)
        prefs.pdfPaperTint = PdfPaperTint.SOFT_GRAY

        prefs.restoreLegacyNightInvert(false)
        assertEquals("SOFT_GRAY", store.getString("pdf_paper_tint"))
        assertEquals(false, store.getBoolean("pdf_night_invert", true))
        assertEquals("SOFT_GRAY", store.getString("pdf_last_light_paper_tint"))
        assertEquals(PdfPaperTint.SOFT_GRAY, prefs.pdfPaperTint)

        prefs.restoreLegacyNightInvert(true)
        assertEquals(true, store.getBoolean("pdf_night_invert", false))
        assertEquals("NIGHT", store.getString("pdf_paper_tint"))
        assertEquals("SOFT_GRAY", store.getString("pdf_last_light_paper_tint"))
        assertEquals(PdfPaperTint.NIGHT, prefs.pdfPaperTint)
        assertTrue(prefs.pdfNightInvert)

        prefs.restoreLegacyNightInvert(false)
        assertEquals("SOFT_GRAY", store.getString("pdf_paper_tint"))
        assertEquals(false, store.getBoolean("pdf_night_invert", true))
        assertEquals("SOFT_GRAY", store.getString("pdf_last_light_paper_tint"))
        assertEquals(PdfPaperTint.SOFT_GRAY, prefs.pdfPaperTint)
        assertFalse(prefs.pdfNightInvert)
    }

    @Test
    fun paperTintEnumKeepsFrozenNamesOrderAndArgbFixture() {
        assertEquals(
            listOf("ORIGINAL_WHITE", "WARM_PAPER", "SOFT_GRAY", "NIGHT"),
            PdfPaperTint.entries.map { it.name }
        )

        val fixtures = mapOf(
            PdfPaperTint.ORIGINAL_WHITE to listOf(
                0xFFFFFFFF.toInt(),
                0xFF000000.toInt(),
                0xFFFFFFFF.toInt(),
                0xFF6F6A61.toInt(),
                0xFF6B655B.toInt()
            ),
            PdfPaperTint.WARM_PAPER to listOf(
                0xFFF3E4CC.toInt(),
                0xFF33261B.toInt(),
                0xFFF3E4CC.toInt(),
                0xFF5F584F.toInt(),
                0xFF625A50.toInt()
            ),
            PdfPaperTint.SOFT_GRAY to listOf(
                0xFFE0DCD5.toInt(),
                0xFF262320.toInt(),
                0xFFE0DCD5.toInt(),
                0xFF57534C.toInt(),
                0xFF5A554D.toInt()
            ),
            PdfPaperTint.NIGHT to listOf(
                0xFF19191B.toInt(),
                0xFFE5E0D8.toInt(),
                0xFF19191B.toInt(),
                0xFF9EA8B8.toInt(),
                0xFF9AA4B2.toInt()
            )
        )
        fixtures.forEach { (tint, expected) ->
            val actual = listOf(
                tint.paperArgb,
                tint.inkArgb,
                tint.pageSheetSurfaceArgb,
                tint.pagePlaceholderLabelArgb,
                tint.pageSheetErrorContentArgb
            )
            assertEquals("$tint ARGB fixture", expected, actual)
            assertEquals("$tint isNight", tint == PdfPaperTint.NIGHT, tint.isNight)
        }

        assertNull(PdfPaperTint.ORIGINAL_WHITE.colorMatrixArgb())
        listOf(PdfPaperTint.WARM_PAPER, PdfPaperTint.SOFT_GRAY, PdfPaperTint.NIGHT).forEach { tint ->
            val first = tint.colorMatrixArgb()
            val second = tint.colorMatrixArgb()
            assertNotNull("$tint must provide a colour matrix", first)
            assertNotNull("$tint must provide a colour matrix", second)
            val firstMatrix = first!!
            val secondMatrix = second!!
            assertEquals("$tint matrix length", 20, firstMatrix.size)
            assertEquals("$tint matrix length", 20, secondMatrix.size)
            assertNotSame("$tint must hand out a fresh matrix", firstMatrix, secondMatrix)
            assertArrayEquals(
                "$tint matrix must be stable",
                secondMatrix,
                tint.colorMatrixArgb()!!,
                0f
            )
            val original = secondMatrix[0]
            firstMatrix[0] = original + 1f
            assertEquals(
                "$tint matrix must not be shared between calls",
                original,
                tint.colorMatrixArgb()!![0],
                0f
            )
        }
    }

    @Test
    fun solidColorMappingRoundsHalfUpForWarmPaperAndNight() {
        val midGrey = 0xFF808080.toInt()
        assertEquals(
            0xFF938574.toInt(),
            PdfReadingComfort.solidColorOnPaper(PdfPaperTint.WARM_PAPER, midGrey)
        )
        assertEquals(
            0xFF7F7C79.toInt(),
            PdfReadingComfort.solidColorOnPaper(PdfPaperTint.NIGHT, midGrey)
        )

        assertEquals(
            0xFFF3E4CC.toInt(),
            PdfReadingComfort.solidColorOnPaper(PdfPaperTint.WARM_PAPER, 0xFFFFFFFF.toInt())
        )
        assertEquals(
            0xFF33261B.toInt(),
            PdfReadingComfort.solidColorOnPaper(PdfPaperTint.WARM_PAPER, 0xFF000000.toInt())
        )
        assertEquals(
            0xFF19191B.toInt(),
            PdfReadingComfort.solidColorOnPaper(PdfPaperTint.NIGHT, 0xFFFFFFFF.toInt())
        )
        assertEquals(
            0xFFE5E0D8.toInt(),
            PdfReadingComfort.solidColorOnPaper(PdfPaperTint.NIGHT, 0xFF000000.toInt())
        )

        assertEquals(midGrey, PdfReadingComfort.solidColorOnPaper(PdfPaperTint.ORIGINAL_WHITE, midGrey))
        assertEquals(
            0xFF123456.toInt(),
            PdfReadingComfort.solidColorOnPaper(PdfPaperTint.ORIGINAL_WHITE, 0xFF123456.toInt())
        )
    }
}
