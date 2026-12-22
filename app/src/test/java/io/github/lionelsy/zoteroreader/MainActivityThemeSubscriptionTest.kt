package io.github.lionelsy.zoteroreader

import io.github.lionelsy.zoteroreader.data.prefs.AppSettingsSnapshot
import io.github.lionelsy.zoteroreader.domain.ThemeMode
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.collect
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Test

/**
 * Behaviour of the narrowed settings subscription used by MainActivity: only theme changes reach
 * the root content, repeated identical themes are dropped, and each subscription starts from the
 * current theme so the first frame matches the stored preference.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class MainActivityThemeSubscriptionTest {

    private fun snapshot(
        themeMode: ThemeMode = ThemeMode.SYSTEM,
        showAutoTags: Boolean = false,
        cacheLimitBytes: Long = 0L,
        zoteroUsername: String? = null
    ): AppSettingsSnapshot = AppSettingsSnapshot(
        zoteroUserId = null,
        zoteroUsername = zoteroUsername,
        hasZoteroApiKey = false,
        maskedZoteroApiKey = "",
        zoteroReadOnlyVerified = false,
        oneDriveClientId = null,
        oneDriveBasePath = "",
        localStorageMirrorPath = "",
        oneDriveAccountEmail = null,
        oneDriveAccountDisplayName = null,
        hasOneDriveToken = false,
        cacheLimitBytes = cacheLimitBytes,
        showAutoTags = showAutoTags,
        pdfNightInvert = false,
        isSecureStorageAvailable = true,
        secureStorageError = null,
        themeMode = themeMode
    )

    @Test
    fun onlyThemeModeChangesReachTheCollector() = runTest {
        val settings = MutableStateFlow(snapshot())
        val seen = mutableListOf<ThemeMode>()
        val job = launch(UnconfinedTestDispatcher(testScheduler)) {
            settingsThemeModeFlow(settings).collect { seen += it }
        }
        assertEquals(listOf(ThemeMode.SYSTEM), seen)

        settings.value = settings.value.copy(showAutoTags = true)
        settings.value = settings.value.copy(cacheLimitBytes = 512L, zoteroUsername = "alice")
        settings.value = settings.value.copy(showAutoTags = false)
        assertEquals("non-theme fields must not re-emit", listOf(ThemeMode.SYSTEM), seen)

        settings.value = settings.value.copy(themeMode = ThemeMode.DARK)
        assertEquals(listOf(ThemeMode.SYSTEM, ThemeMode.DARK), seen)

        settings.value = settings.value.copy(themeMode = ThemeMode.LIGHT)
        settings.value = settings.value.copy(themeMode = ThemeMode.LIGHT)
        assertEquals(listOf(ThemeMode.SYSTEM, ThemeMode.DARK, ThemeMode.LIGHT), seen)

        settings.value = settings.value.copy(themeMode = ThemeMode.SYSTEM)
        assertEquals(
            listOf(ThemeMode.SYSTEM, ThemeMode.DARK, ThemeMode.LIGHT, ThemeMode.SYSTEM),
            seen
        )
        job.cancel()
    }

    @Test
    fun independentSubscriptionsEachStartFromTheCurrentTheme() = runTest {
        val settings = MutableStateFlow(snapshot(themeMode = ThemeMode.DARK))
        val themeFlow = settingsThemeModeFlow(settings)
        val first = mutableListOf<ThemeMode>()
        val firstJob = launch(UnconfinedTestDispatcher(testScheduler)) {
            themeFlow.collect { first += it }
        }
        assertEquals(listOf(ThemeMode.DARK), first)
        firstJob.cancel()

        settings.value = settings.value.copy(themeMode = ThemeMode.LIGHT)
        val second = mutableListOf<ThemeMode>()
        val secondJob = launch(UnconfinedTestDispatcher(testScheduler)) {
            themeFlow.collect { second += it }
        }
        assertEquals(listOf(ThemeMode.LIGHT), second)
        assertEquals("the earlier collector is unaffected", listOf(ThemeMode.DARK), first)
        secondJob.cancel()
    }
}
