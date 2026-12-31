package io.github.lionelsy.zoteroreader.data.prefs

import io.github.lionelsy.zoteroreader.ResourceFileAppStrings
import io.github.lionelsy.zoteroreader.domain.reading.PdfReadingComfort
import io.github.lionelsy.zoteroreader.domain.reading.PdfPaperTint
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Behaviour of the v1.3.0 reader comfort preferences stored in general preferences: the paper
 * tint with its legacy night-invert migration and two-way sync, and the keep-screen-on /
 * smart-fit switches.
 */
class PdfComfortPreferencesTest {

    private val strings = ResourceFileAppStrings()

    private fun newPrefs(
        store: InMemoryGeneralPrefsStore
    ): AppPreferences = AppPreferences.createForTesting(
        generalStore = store,
        strings = strings
    )

    @Test
    fun unsetTintResolvesFromLegacyNightInvertAndAppTheme() {
        val store = InMemoryGeneralPrefsStore()
        val prefs = newPrefs(store)

        assertNull("no choice is stored until the user picks a tint", prefs.pdfPaperTint)
        assertFalse(
            "the legacy night-invert switch stays off by default",
            prefs.pdfNightInvert
        )
        assertEquals(
            "a legacy night-invert user keeps the night page",
            PdfPaperTint.NIGHT,
            PdfReadingComfort.resolvePaperTint(
                storedTint = null,
                legacyNightInvert = true,
                appDarkTheme = false
            )
        )
        assertEquals(
            "a light app without a choice opens on warm paper",
            PdfPaperTint.WARM_PAPER,
            PdfReadingComfort.resolvePaperTint(
                storedTint = null,
                legacyNightInvert = false,
                appDarkTheme = false
            )
        )
        assertEquals(
            "a dark app without a choice opens on the night page",
            PdfPaperTint.NIGHT,
            PdfReadingComfort.resolvePaperTint(
                storedTint = null,
                legacyNightInvert = false,
                appDarkTheme = true
            )
        )

        store.putString(AppPreferences.KEY_PDF_PAPER_TINT, "NOT_A_TINT")
        assertNull("an unknown stored name reads as no choice", prefs.pdfPaperTint)
    }

    @Test
    fun choosingATintWritesTheMatchingLegacyNightFlagAndRemembersTheLastLightPaper() {
        val store = InMemoryGeneralPrefsStore()
        val prefs = newPrefs(store)

        prefs.pdfPaperTint = PdfPaperTint.SOFT_GRAY
        assertEquals(PdfPaperTint.SOFT_GRAY, prefs.pdfPaperTint)
        assertFalse(prefs.pdfNightInvert)
        assertEquals("SOFT_GRAY", store.getString(AppPreferences.KEY_PDF_PAPER_TINT))
        assertEquals(
            "a light paper is remembered for the legacy switch",
            "SOFT_GRAY",
            store.getString(AppPreferences.KEY_PDF_LAST_LIGHT_PAPER_TINT)
        )

        prefs.pdfPaperTint = PdfPaperTint.NIGHT
        assertEquals(PdfPaperTint.NIGHT, prefs.pdfPaperTint)
        assertTrue(prefs.pdfNightInvert)
        assertEquals("NIGHT", store.getString(AppPreferences.KEY_PDF_PAPER_TINT))
        assertEquals(
            "night must not overwrite the remembered light paper",
            "SOFT_GRAY",
            store.getString(AppPreferences.KEY_PDF_LAST_LIGHT_PAPER_TINT)
        )
        assertEquals(
            "the snapshot carries the remembered light paper to the reader",
            PdfPaperTint.SOFT_GRAY,
            prefs.settingsFlow.value.pdfLastLightPaperTint
        )

        prefs.pdfPaperTint = PdfPaperTint.ORIGINAL_WHITE
        assertEquals(PdfPaperTint.ORIGINAL_WHITE, prefs.pdfPaperTint)
        assertFalse(prefs.pdfNightInvert)
        assertEquals("ORIGINAL_WHITE", store.getString(AppPreferences.KEY_PDF_PAPER_TINT))
        assertEquals("ORIGINAL_WHITE", store.getString(AppPreferences.KEY_PDF_LAST_LIGHT_PAPER_TINT))
    }

    @Test
    fun togglingTheLegacyNightSwitchWritesTheNightTintAndRestoresTheLastLightPaper() {
        val store = InMemoryGeneralPrefsStore()
        val prefs = newPrefs(store)
        prefs.pdfPaperTint = PdfPaperTint.SOFT_GRAY

        prefs.pdfNightInvert = true
        assertTrue(prefs.pdfNightInvert)
        assertEquals(PdfPaperTint.NIGHT, prefs.pdfPaperTint)

        prefs.pdfNightInvert = false
        assertFalse(prefs.pdfNightInvert)
        assertEquals(PdfPaperTint.SOFT_GRAY, prefs.pdfPaperTint)

        val fresh = newPrefs(InMemoryGeneralPrefsStore())
        fresh.pdfNightInvert = true
        assertTrue(fresh.pdfNightInvert)
        assertEquals(PdfPaperTint.NIGHT, fresh.pdfPaperTint)
        fresh.pdfNightInvert = false
        assertFalse(fresh.pdfNightInvert)
        assertEquals(
            "without a remembered light paper, switching night off falls back to warm paper",
            PdfPaperTint.WARM_PAPER,
            fresh.pdfPaperTint
        )
    }

    @Test
    fun readerNightOnOffAfterChoosingSoftGrayInSettingsKeepsSoftGray() {
        val store = InMemoryGeneralPrefsStore()
        val prefs = newPrefs(store)
        prefs.pdfPaperTint = PdfPaperTint.SOFT_GRAY
        assertEquals(
            "the reader starts from the persisted light paper, not the theme default",
            PdfPaperTint.SOFT_GRAY,
            PdfReadingComfort.lastLightPaperTintFor(prefs.pdfPaperTint)
        )

        var lastNonNightTint = PdfReadingComfort.lastLightPaperTintFor(prefs.pdfPaperTint)

        // First reader night tap: SOFT_GRAY -> NIGHT, both callbacks the reader fires.
        val night = PdfReadingComfort.toggledPaperTint(prefs.pdfPaperTint!!, lastNonNightTint)
        assertEquals(PdfPaperTint.NIGHT, night)
        if (!night.isNight) lastNonNightTint = night
        prefs.pdfPaperTint = night
        prefs.pdfNightInvert = PdfReadingComfort.legacyNightInvertValue(night)
        assertEquals(PdfPaperTint.NIGHT, prefs.pdfPaperTint)
        assertEquals("SOFT_GRAY", store.getString(AppPreferences.KEY_PDF_LAST_LIGHT_PAPER_TINT))

        // Second reader night tap: NIGHT -> SOFT_GRAY, never WARM_PAPER.
        val back = PdfReadingComfort.toggledPaperTint(prefs.pdfPaperTint!!, lastNonNightTint)
        assertEquals(PdfPaperTint.SOFT_GRAY, back)
        if (!back.isNight) lastNonNightTint = back
        prefs.pdfPaperTint = back
        prefs.pdfNightInvert = PdfReadingComfort.legacyNightInvertValue(back)

        assertEquals(PdfPaperTint.SOFT_GRAY, prefs.pdfPaperTint)
        assertFalse(prefs.pdfNightInvert)
        assertEquals("SOFT_GRAY", store.getString(AppPreferences.KEY_PDF_PAPER_TINT))
        assertEquals(
            "the remembered light paper must not be overwritten with warm paper",
            "SOFT_GRAY",
            store.getString(AppPreferences.KEY_PDF_LAST_LIGHT_PAPER_TINT)
        )
    }

    @Test
    fun readerNightOffUsesTheRememberedLightPaperWhenTheStoredTintIsNight() {
        val store = InMemoryGeneralPrefsStore()
        val prefs = newPrefs(store)
        prefs.pdfPaperTint = PdfPaperTint.SOFT_GRAY

        // Settings night switch on: stored tint is NIGHT while soft gray stays remembered.
        prefs.pdfNightInvert = true
        assertEquals(PdfPaperTint.NIGHT, prefs.pdfPaperTint)
        val snapshot = prefs.settingsFlow.value
        assertEquals(PdfPaperTint.NIGHT, snapshot.pdfPaperTint)
        assertEquals(PdfPaperTint.SOFT_GRAY, snapshot.pdfLastLightPaperTint)

        // The reader opens on night and seeds its return paper from the snapshot's last light.
        val lastNonNightTint = PdfReadingComfort.lastLightPaperTintFor(
            selectedTint = snapshot.pdfPaperTint,
            rememberedLightTint = snapshot.pdfLastLightPaperTint
        )
        assertEquals(PdfPaperTint.SOFT_GRAY, lastNonNightTint)

        // Turning night off in the reader returns to the same paper as the Settings switch.
        val back = PdfReadingComfort.toggledPaperTint(PdfPaperTint.NIGHT, lastNonNightTint)
        assertEquals(PdfPaperTint.SOFT_GRAY, back)
        prefs.pdfPaperTint = back
        prefs.pdfNightInvert = PdfReadingComfort.legacyNightInvertValue(back)

        assertEquals(PdfPaperTint.SOFT_GRAY, prefs.pdfPaperTint)
        assertFalse(prefs.pdfNightInvert)
        assertEquals("SOFT_GRAY", store.getString(AppPreferences.KEY_PDF_PAPER_TINT))
        assertEquals("SOFT_GRAY", store.getString(AppPreferences.KEY_PDF_LAST_LIGHT_PAPER_TINT))
    }

    @Test
    fun comfortSwitchesDefaultToKeepScreenOffAndSmartFitOnAndPersistTheirValues() {
        val store = InMemoryGeneralPrefsStore()
        val prefs = newPrefs(store)

        assertFalse(prefs.pdfKeepScreenOn)
        assertTrue(prefs.pdfSmartFitEnabled)
        assertEquals(PdfReadingComfort.DEFAULT_KEEP_SCREEN_ON, prefs.pdfKeepScreenOn)
        assertEquals(PdfReadingComfort.DEFAULT_SMART_FIT_ENABLED, prefs.pdfSmartFitEnabled)
        assertFalse(prefs.settingsFlow.value.pdfKeepScreenOn)
        assertTrue(prefs.settingsFlow.value.pdfSmartFitEnabled)

        prefs.pdfKeepScreenOn = true
        prefs.pdfSmartFitEnabled = false

        assertTrue(prefs.pdfKeepScreenOn)
        assertFalse(prefs.pdfSmartFitEnabled)
        assertEquals(true, store.getBoolean(AppPreferences.KEY_PDF_KEEP_SCREEN_ON, false))
        assertEquals(false, store.getBoolean(AppPreferences.KEY_PDF_SMART_FIT_ENABLED, true))

        val reopened = newPrefs(store)
        assertTrue(reopened.pdfKeepScreenOn)
        assertFalse(reopened.pdfSmartFitEnabled)

        val snapshot = prefs.settingsFlow.value
        assertTrue(snapshot.pdfKeepScreenOn)
        assertFalse(snapshot.pdfSmartFitEnabled)
    }

    @Test
    fun comfortPreferencesSurviveClearAllSecretsLikeTheLegacyNightFlag() {
        val store = InMemoryGeneralPrefsStore()
        val prefs = newPrefs(store)
        prefs.pdfPaperTint = PdfPaperTint.SOFT_GRAY
        prefs.pdfKeepScreenOn = true
        prefs.pdfSmartFitEnabled = false
        prefs.pdfNightInvert = false

        val wipe = prefs.clearAllSecrets()
        assertTrue(wipe.isSuccess)

        assertEquals(PdfPaperTint.SOFT_GRAY, prefs.pdfPaperTint)
        assertTrue(prefs.pdfKeepScreenOn)
        assertFalse(prefs.pdfSmartFitEnabled)
        assertFalse(prefs.pdfNightInvert)

        val snapshot = prefs.settingsFlow.value
        assertEquals(PdfPaperTint.SOFT_GRAY, snapshot.pdfPaperTint)
        assertTrue(snapshot.pdfKeepScreenOn)
        assertFalse(snapshot.pdfSmartFitEnabled)
        assertFalse(snapshot.pdfNightInvert)
    }
}
