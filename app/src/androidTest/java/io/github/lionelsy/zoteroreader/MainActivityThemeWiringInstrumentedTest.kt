package io.github.lionelsy.zoteroreader

import android.content.Context
import android.os.SystemClock
import androidx.core.view.WindowCompat
import androidx.test.core.app.ActivityScenario
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import io.github.lionelsy.zoteroreader.data.prefs.AppPreferences
import io.github.lionelsy.zoteroreader.domain.ThemeMode
import org.junit.Assert.assertEquals
import org.junit.Test
import org.junit.runner.RunWith

/**
 * [MainActivity] subscribes to the persisted settings snapshot and passes its theme mode to
 * [io.github.lionelsy.zoteroreader.ui.theme.ZoteroStudyTheme]. The app's system bar polarity
 * follows [io.github.lionelsy.zoteroreader.ui.theme.LocalDarkTheme], so restoring each persisted
 * mode and observing the window's status and navigation bar appearance verifies that the real
 * entry point applies the user's choice.
 */
@RunWith(AndroidJUnit4::class)
class MainActivityThemeWiringInstrumentedTest {

    private val app: ZoteroOdApplication =
        ApplicationProvider.getApplicationContext<ZoteroOdApplication>()

    private fun assertPersistedModeDrivesSystemBarPolarity(
        mode: ThemeMode,
        expectedDark: Boolean
    ) {
        val prefs = app.prefs
        val previous = prefs.themeMode
        try {
            prefs.themeMode = mode
            ActivityScenario.launch(MainActivity::class.java).use { scenario ->
                val observedDark = awaitDarkSystemBars(scenario, expectedDark)
                assertEquals(
                    "persisted theme $mode must drive MainActivity's theme and system bars",
                    expectedDark,
                    observedDark
                )
            }
        } finally {
            prefs.themeMode = previous
        }
    }

    private fun awaitDarkSystemBars(
        scenario: ActivityScenario<MainActivity>,
        expectedDark: Boolean
    ): Boolean? {
        val deadline = SystemClock.uptimeMillis() + 10_000L
        var observed: Boolean? = null
        while (SystemClock.uptimeMillis() < deadline) {
            InstrumentationRegistry.getInstrumentation().waitForIdleSync()
            scenario.onActivity { activity ->
                val controller = WindowCompat.getInsetsController(
                    activity.window,
                    activity.window.decorView
                )
                observed = !controller.isAppearanceLightStatusBars &&
                    !controller.isAppearanceLightNavigationBars
            }
            if (observed == expectedDark) return observed
            SystemClock.sleep(50L)
        }
        return observed
    }

    @Test
    fun darkThemeModeAppliesDarkSystemBarAppearance() {
        assertPersistedModeDrivesSystemBarPolarity(ThemeMode.DARK, expectedDark = true)
    }

    @Test
    fun lightThemeModeAppliesLightSystemBarAppearance() {
        assertPersistedModeDrivesSystemBarPolarity(ThemeMode.LIGHT, expectedDark = false)
    }

    @Test
    fun legacyRemovedDisplayPreferenceDoesNotSetTheWindowFlag() {
        val prefs = app.prefs
        val previous = prefs.themeMode
        val shared = app.getSharedPreferences(
            AppPreferences.GENERAL_PREFS_NAME,
            Context.MODE_PRIVATE
        )
        shared.edit().putBoolean("screen_protection_enabled", true).commit()
        try {
            // Rebuild the settings snapshot from the general preferences, the path the old
            // implementation read this key on before it set the window flag.
            prefs.themeMode = if (previous == ThemeMode.DARK) ThemeMode.LIGHT else ThemeMode.DARK
            ActivityScenario.launch(MainActivity::class.java).use { scenario ->
                InstrumentationRegistry.getInstrumentation().waitForIdleSync()
                scenario.onActivity { activity ->
                    // 0x00002000 is the platform window flag that blocks screen capture and
                    // recents previews; the removed feature must never set it.
                    assertEquals(0, activity.window.attributes.flags and 0x00002000)
                }
            }
        } finally {
            shared.edit().remove("screen_protection_enabled").commit()
            prefs.themeMode = previous
        }
    }
}
