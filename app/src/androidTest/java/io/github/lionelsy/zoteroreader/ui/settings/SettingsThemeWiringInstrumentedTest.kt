package io.github.lionelsy.zoteroreader.ui.settings

import androidx.lifecycle.viewModelScope
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import io.github.lionelsy.zoteroreader.ResourceAppStrings
import io.github.lionelsy.zoteroreader.ZoteroOdApplication
import io.github.lionelsy.zoteroreader.data.prefs.AppPreferences
import io.github.lionelsy.zoteroreader.data.prefs.InMemoryGeneralPrefsStore
import io.github.lionelsy.zoteroreader.domain.AppDependencies
import io.github.lionelsy.zoteroreader.domain.ThemeMode
import io.github.lionelsy.zoteroreader.ui.MainViewModel
import kotlinx.coroutines.cancel
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith

/**
 * The Settings theme callback reaches [MainViewModel.setThemeMode], which updates the settings
 * snapshot immediately and persists the choice in ordinary preferences so a new process reads it
 * back. The app's preferences are replaced with an in-memory store so the test never touches the
 * real device preferences.
 */
@RunWith(AndroidJUnit4::class)
class SettingsThemeWiringInstrumentedTest {

    private val app: ZoteroOdApplication =
        ApplicationProvider.getApplicationContext<ZoteroOdApplication>()

    /** The app's dependency graph with only the preferences replaced. */
    private class Dependencies(
        private val app: ZoteroOdApplication,
        override val prefs: AppPreferences
    ) : AppDependencies by app

    @Test
    fun selectingAThemeUpdatesTheSnapshotAndPersistsInGeneralPreferences() {
        val store = InMemoryGeneralPrefsStore()
        val strings = ResourceAppStrings(app.resources)
        val prefs = AppPreferences.createForTesting(generalStore = store, strings = strings)
        prefs.pdfNightInvert = true
        val viewModel = MainViewModel(Dependencies(app, prefs), app)
        try {
            assertEquals(ThemeMode.SYSTEM, viewModel.settings.value.themeMode)
            assertTrue(prefs.pdfNightInvert)
            assertTrue(viewModel.settings.value.pdfNightInvert)

            listOf(ThemeMode.SYSTEM, ThemeMode.LIGHT, ThemeMode.DARK, ThemeMode.SYSTEM)
                .forEach { expected ->
                    viewModel.setThemeMode(expected)
                    assertEquals(expected, viewModel.settings.value.themeMode)
                    assertEquals(expected, prefs.themeMode)
                    assertEquals(expected.name, store.getString("theme_mode"))
                    assertTrue(
                        "PDF night invert stays independent of ${expected.name}",
                        prefs.pdfNightInvert
                    )
                    assertTrue(viewModel.settings.value.pdfNightInvert)

                    val restored = AppPreferences.createForTesting(
                        generalStore = store,
                        strings = strings
                    )
                    assertEquals(
                        "the selected theme must be read back on the next launch",
                        expected,
                        restored.themeMode
                    )
                    assertEquals(expected, restored.settingsFlow.value.themeMode)
                    assertTrue(restored.pdfNightInvert)
                    assertTrue(restored.settingsFlow.value.pdfNightInvert)
                }
        } finally {
            viewModel.viewModelScope.cancel()
        }
    }
}
