package io.github.lionelsy.zoteroreader.data.prefs

import io.github.lionelsy.zoteroreader.ResourceFileAppStrings
import io.github.lionelsy.zoteroreader.domain.ItemSortOrder
import java.lang.reflect.InvocationTargetException
import java.lang.reflect.Method
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.collect
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Behavior of the persisted three-way theme mode inside [AppPreferences].
 *
 * The new property (`AppPreferences.themeMode`, `AppSettingsSnapshot.themeMode`) and the domain
 * enum are reached through reflection only so this red test compiles against the
 * pre-implementation tree and fails with an [AssertionError] when the API is missing. The raw
 * store write is used only where the scenario is an external writer (a future/foreign value must
 * not break the read); every normal write goes through the preference setter.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class AppPreferencesThemeModeTest {

    private val strings = ResourceFileAppStrings()

    private fun newPrefs(
        store: InMemoryGeneralPrefsStore,
        secretStore: InMemorySecretStore = InMemorySecretStore(strings)
    ): AppPreferences = AppPreferences.createForTesting(
        secretStore = secretStore,
        generalStore = store,
        strings = strings
    )

    // ---------------------------------------------------------------------------------------
    // Reflection access to the new theme-mode API
    // ---------------------------------------------------------------------------------------

    private fun themeModeClass(): Class<*> = try {
        Class.forName("io.github.lionelsy.zoteroreader.domain.ThemeMode")
    } catch (e: ClassNotFoundException) {
        throw AssertionError("domain.ThemeMode is missing", e)
    }

    private fun mode(name: String): Any {
        val type = themeModeClass()
        if (!type.isEnum) throw AssertionError("ThemeMode must be an enum")
        val constants = type.enumConstants?.toList()
            ?: throw AssertionError("ThemeMode has no enum constants")
        return constants.firstOrNull { (it as Enum<*>).name == name }
            ?: throw AssertionError("ThemeMode.$name is missing")
    }

    private fun snapshotThemeMode(snapshot: AppSettingsSnapshot): Any {
        val getter = try {
            snapshot.javaClass.getMethod("getThemeMode")
        } catch (e: NoSuchMethodException) {
            throw AssertionError("AppSettingsSnapshot.themeMode getter is missing", e)
        }
        return invokeUnwrapped(getter, snapshot)
            ?: throw AssertionError("AppSettingsSnapshot.themeMode must not be null")
    }

    private fun prefsThemeMode(prefs: AppPreferences): Any {
        val getter = try {
            prefs.javaClass.getMethod("getThemeMode")
        } catch (e: NoSuchMethodException) {
            throw AssertionError("AppPreferences.themeMode getter is missing", e)
        }
        return invokeUnwrapped(getter, prefs)
            ?: throw AssertionError("AppPreferences.themeMode must not be null")
    }

    private fun setThemeMode(prefs: AppPreferences, mode: Any) {
        val setter = try {
            prefs.javaClass.getMethod("setThemeMode", themeModeClass())
        } catch (e: NoSuchMethodException) {
            throw AssertionError("AppPreferences.themeMode setter is missing", e)
        }
        invokeUnwrapped(setter, prefs, mode)
        assertEquals(
            "setter must leave the matching value readable",
            mode,
            prefsThemeMode(prefs)
        )
    }

    private fun invokeUnwrapped(method: Method, receiver: Any?, vararg args: Any?): Any? = try {
        method.invoke(receiver, *args)
    } catch (e: InvocationTargetException) {
        throw e.cause ?: e
    } catch (e: IllegalAccessException) {
        throw AssertionError("cannot access ${method.name}", e)
    }

    // ---------------------------------------------------------------------------------------
    // Tests
    // ---------------------------------------------------------------------------------------

    @Test
    fun missingThemeModeReadsAsSystemInGetterAndSnapshot() {
        val store = InMemoryGeneralPrefsStore()
        val prefs = newPrefs(store)

        assertEquals(mode("SYSTEM"), prefsThemeMode(prefs))
        assertEquals(mode("SYSTEM"), snapshotThemeMode(prefs.settingsFlow.value))
        assertNull(store.getString(KEY))
    }

    @Test
    fun everyThemeModeRoundTripsThroughGeneralStoreByEnumName() {
        val store = InMemoryGeneralPrefsStore()
        val prefs = newPrefs(store)

        listOf("SYSTEM", "LIGHT", "DARK").forEach { name ->
            val expected = mode(name)
            setThemeMode(prefs, expected)

            assertEquals("getter reflects $name", expected, prefsThemeMode(prefs))
            assertEquals("snapshot reflects $name", expected, snapshotThemeMode(prefs.settingsFlow.value))
            assertEquals("persisted format is the enum name", name, store.getString(KEY))

            // A new instance over the same store is the next process reading what was written.
            val restored = newPrefs(store)
            assertEquals(
                "a fresh instance reads back $name",
                expected,
                prefsThemeMode(restored)
            )
            assertEquals(
                "a fresh instance publishes $name through settingsFlow",
                expected,
                snapshotThemeMode(restored.settingsFlow.value)
            )
        }
    }

    @Test
    fun unknownStoredValueFallsBackToSystemAndCanBeOverwritten() {
        listOf("HIGH_CONTRAST", "2", "dark", "").forEach { raw ->
            val store = InMemoryGeneralPrefsStore()
            store.putString(KEY, raw)
            val prefs = newPrefs(store)

            assertEquals("getter for raw '$raw'", mode("SYSTEM"), prefsThemeMode(prefs))
            assertEquals(
                "snapshot for raw '$raw'",
                mode("SYSTEM"),
                snapshotThemeMode(prefs.settingsFlow.value)
            )

            setThemeMode(prefs, mode("DARK"))
            assertEquals("setter overwrites raw '$raw'", "DARK", store.getString(KEY))
            assertEquals(mode("DARK"), prefsThemeMode(prefs))
            assertEquals(mode("DARK"), snapshotThemeMode(prefs.settingsFlow.value))
            assertEquals(mode("DARK"), prefsThemeMode(newPrefs(store)))
        }
    }

    @Test
    fun settingThemeModeUpdatesSettingsFlowImmediately() = runTest {
        val prefs = newPrefs(InMemoryGeneralPrefsStore())
        assertEquals(mode("SYSTEM"), snapshotThemeMode(prefs.settingsFlow.value))

        val seen = mutableListOf<String>()
        val job = launch(UnconfinedTestDispatcher(testScheduler)) {
            prefs.settingsFlow.collect { snapshot ->
                seen += (snapshotThemeMode(snapshot) as Enum<*>).name
            }
        }
        assertEquals(listOf("SYSTEM"), seen)

        setThemeMode(prefs, mode("DARK"))
        assertEquals(mode("DARK"), snapshotThemeMode(prefs.settingsFlow.value))
        assertEquals(listOf("SYSTEM", "DARK"), seen)

        setThemeMode(prefs, mode("LIGHT"))
        assertEquals(mode("LIGHT"), snapshotThemeMode(prefs.settingsFlow.value))
        assertEquals(listOf("SYSTEM", "DARK", "LIGHT"), seen)

        setThemeMode(prefs, mode("SYSTEM"))
        assertEquals(mode("SYSTEM"), snapshotThemeMode(prefs.settingsFlow.value))
        assertEquals(listOf("SYSTEM", "DARK", "LIGHT", "SYSTEM"), seen)

        job.cancel()
        assertEquals(listOf("SYSTEM", "DARK", "LIGHT", "SYSTEM"), seen)
    }

    @Test
    fun switchingThemeModeLeavesExistingPreferencesAndSecretsUntouched() {
        val store = InMemoryGeneralPrefsStore()
        val secretStore = InMemorySecretStore(strings)
        val prefs = newPrefs(store, secretStore)

        prefs.zoteroUserId = "zotero-user-42"
        prefs.zoteroUsername = "Ada"
        prefs.oneDriveBasePath = "Custom/Zotero"
        prefs.cacheLimitBytes = 512L * 1024L * 1024L
        prefs.showAutoTags = true
        prefs.pdfNightInvert = true
        prefs.screenProtectionEnabled = true
        prefs.itemSortOrder = ItemSortOrder.TITLE_ASC
        prefs.zoteroApiKey = "zotero-secret-key"
        prefs.oneDriveAccessToken = "onedrive-access-token"
        prefs.oneDriveRefreshToken = "onedrive-refresh-token"
        prefs.oneDriveAccountEmail = "ada@example.com"
        prefs.oneDriveAccountDisplayName = "Ada Lovelace"

        listOf("DARK", "LIGHT", "SYSTEM", "DARK").forEach { name ->
            setThemeMode(prefs, mode(name))
            assertEquals(mode(name), snapshotThemeMode(prefs.settingsFlow.value))
        }

        assertEquals("zotero-user-42", prefs.zoteroUserId)
        assertEquals("Ada", prefs.zoteroUsername)
        assertEquals("Custom/Zotero", prefs.oneDriveBasePath)
        assertEquals(512L * 1024L * 1024L, prefs.cacheLimitBytes)
        assertTrue(prefs.showAutoTags)
        assertTrue(prefs.pdfNightInvert)
        assertTrue(prefs.screenProtectionEnabled)
        assertEquals(ItemSortOrder.TITLE_ASC, prefs.itemSortOrder)

        assertEquals("zotero-secret-key", prefs.zoteroApiKey)
        assertEquals("onedrive-access-token", prefs.oneDriveAccessToken)
        assertEquals("onedrive-refresh-token", prefs.oneDriveRefreshToken)
        assertEquals("ada@example.com", prefs.oneDriveAccountEmail)
        assertEquals("Ada Lovelace", prefs.oneDriveAccountDisplayName)

        val snapshot = prefs.settingsFlow.value
        assertEquals("zotero-user-42", snapshot.zoteroUserId)
        assertEquals("Ada", snapshot.zoteroUsername)
        assertTrue(snapshot.hasZoteroApiKey)
        assertTrue(snapshot.hasOneDriveToken)
        assertEquals("Custom/Zotero", snapshot.oneDriveBasePath)
        assertEquals(512L * 1024L * 1024L, snapshot.cacheLimitBytes)
        assertTrue(snapshot.showAutoTags)
        assertTrue(snapshot.pdfNightInvert)
        assertTrue(snapshot.screenProtectionEnabled)
        assertEquals(mode("DARK"), snapshotThemeMode(snapshot))

        assertEquals("DARK", store.getString(KEY))
        assertNull("theme mode must never enter the secret store", secretStore.getString(KEY))
        assertEquals("zotero-secret-key", secretStore.getString("zotero_api_key"))
        assertEquals("onedrive-access-token", secretStore.getString("onedrive_access_token"))
    }

    @Test
    fun clearAllSecretsPreservesThemeModeAndOtherUiPreferences() {
        val store = InMemoryGeneralPrefsStore()
        val secretStore = InMemorySecretStore(strings)
        val prefs = newPrefs(store, secretStore)

        setThemeMode(prefs, mode("DARK"))
        prefs.showAutoTags = true
        prefs.pdfNightInvert = true
        prefs.screenProtectionEnabled = true
        prefs.zoteroApiKey = "zotero-secret-key"
        prefs.oneDriveAccessToken = "onedrive-access-token"
        prefs.oneDriveRefreshToken = "onedrive-refresh-token"
        prefs.oneDriveAccountEmail = "ada@example.com"

        val wipe = prefs.clearAllSecrets()
        assertTrue(wipe.isSuccess)

        assertNull(prefs.zoteroApiKey)
        assertNull(prefs.oneDriveAccessToken)
        assertNull(prefs.oneDriveRefreshToken)
        assertNull(prefs.oneDriveAccountEmail)
        assertNull(secretStore.getString("zotero_api_key"))
        assertFalse(prefs.settingsFlow.value.hasZoteroApiKey)
        assertFalse(prefs.settingsFlow.value.hasOneDriveToken)

        assertEquals(mode("DARK"), prefsThemeMode(prefs))
        assertEquals(mode("DARK"), snapshotThemeMode(prefs.settingsFlow.value))
        assertEquals("DARK", store.getString(KEY))
        val restored = newPrefs(store)
        assertEquals(
            "theme mode survives into the next process after clear-all",
            mode("DARK"),
            prefsThemeMode(restored)
        )
        assertEquals(
            "the next process snapshot publishes DARK after clear-all",
            mode("DARK"),
            snapshotThemeMode(restored.settingsFlow.value)
        )
        assertTrue(prefs.showAutoTags)
        assertTrue(prefs.pdfNightInvert)
        assertTrue(prefs.screenProtectionEnabled)
    }

    private companion object {
        /** The persisted name; a future build has to keep reading it. */
        const val KEY = "theme_mode"
    }
}
