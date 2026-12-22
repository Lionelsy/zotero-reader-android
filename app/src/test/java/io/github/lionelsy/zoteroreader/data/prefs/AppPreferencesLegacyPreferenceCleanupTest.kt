package io.github.lionelsy.zoteroreader.data.prefs

import io.github.lionelsy.zoteroreader.ResourceFileAppStrings
import io.github.lionelsy.zoteroreader.domain.ThemeMode
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Behaviour of the general-preferences key left behind by the removed display protection feature.
 * It must not be read or written by normal preference access, and clear-all must delete it.
 */
class AppPreferencesLegacyPreferenceCleanupTest {

    private val strings = ResourceFileAppStrings()
    private val legacyKey = "screen_protection_enabled"

    private class RecordingGeneralPrefsStore : GeneralPrefsStore {
        private val base = InMemoryGeneralPrefsStore()

        val stringWrites = mutableListOf<Pair<String, String?>>()
        val longWrites = mutableListOf<Pair<String, Long>>()
        val booleanWrites = mutableListOf<Pair<String, Boolean>>()
        val booleanReads = mutableListOf<String>()
        val removedKeySets = mutableListOf<List<String>>()

        fun seedBoolean(key: String, value: Boolean) = base.putBoolean(key, value)
        fun seedString(key: String, value: String) = base.putString(key, value)

        override fun getString(key: String): String? = base.getString(key)

        override fun putString(key: String, value: String?) {
            stringWrites += key to value
            base.putString(key, value)
        }

        override fun getLong(key: String, defaultValue: Long): Long =
            base.getLong(key, defaultValue)

        override fun putLong(key: String, value: Long) {
            longWrites += key to value
            base.putLong(key, value)
        }

        override fun getBoolean(key: String, defaultValue: Boolean): Boolean {
            booleanReads += key
            return base.getBoolean(key, defaultValue)
        }

        override fun putBoolean(key: String, value: Boolean) {
            booleanWrites += key to value
            base.putBoolean(key, value)
        }

        override fun removeKeys(vararg keys: String) {
            removedKeySets += keys.toList()
            base.removeKeys(*keys)
        }
    }

    private class RecordingSource(
        private val store: GeneralPrefsStore
    ) : StartupGeneralPrefsSource {
        val requestedKeys = mutableListOf<String>()

        override fun getString(key: String): String? {
            requestedKeys += key
            return store.getString(key)
        }

        override fun getBoolean(key: String, defaultValue: Boolean): Boolean {
            requestedKeys += key
            return store.getBoolean(key, defaultValue)
        }

        override fun getLong(key: String, defaultValue: Long): Long {
            requestedKeys += key
            return store.getLong(key, defaultValue)
        }
    }

    @Test
    fun oldPreferenceKeyIsNotReadOrWrittenUntilClearAllSecrets() {
        val store = RecordingGeneralPrefsStore()
        store.seedBoolean(legacyKey, true)
        val prefs = AppPreferences.createForTesting(generalStore = store, strings = strings)

        prefs.themeMode = ThemeMode.DARK
        prefs.showAutoTags = true
        prefs.cacheLimitBytes = 512L * 1024L * 1024L
        prefs.pdfNightInvert = true
        prefs.oneDriveClientId = "client-id"
        prefs.oneDriveBasePath = "Custom/Zotero"

        assertTrue(
            "normal writes must not write the removed key",
            store.booleanWrites.none { it.first == legacyKey } &&
                store.stringWrites.none { it.first == legacyKey } &&
                store.longWrites.none { it.first == legacyKey }
        )
        assertTrue(
            "construction and setters must not delete the old key",
            store.removedKeySets.none { legacyKey in it }
        )
        assertTrue(
            "normal preference reads must not read the removed key",
            legacyKey !in store.booleanReads
        )
        assertTrue("the legacy key is left untouched until clear-all", store.getBoolean(legacyKey, false))

        val source = RecordingSource(store)
        val seed = StartupGeneralPrefsReader.read(source)
        assertEquals(ThemeMode.DARK, seed.themeMode)
        assertTrue(seed.showAutoTags)
        assertFalse(
            "the startup seed must not ask for the removed key",
            legacyKey in source.requestedKeys
        )
    }

    @Test
    fun clearAllSecretsRemovesTheLegacyPreferenceKey() {
        val store = RecordingGeneralPrefsStore()
        store.seedBoolean(legacyKey, true)
        store.seedString(AppPreferences.KEY_THEME_MODE, ThemeMode.DARK.name)
        val prefs = AppPreferences.createForTesting(generalStore = store, strings = strings)
        prefs.showAutoTags = true

        val wipe = prefs.clearAllSecrets()

        assertTrue(wipe.isSuccess)
        assertFalse(
            "clear-all must delete the removed feature's key",
            store.getBoolean(legacyKey, false)
        )
        assertTrue(
            "clear-all must include the legacy key in its removeKeys call",
            store.removedKeySets.any { legacyKey in it }
        )
        assertEquals(ThemeMode.DARK, prefs.themeMode)
        assertTrue(prefs.showAutoTags)
    }

    @Test
    fun removedPropertiesAreAbsentFromTheSnapshotAndPreferencesApi() {
        val snapshotFields = AppSettingsSnapshot::class.java.declaredFields.map { it.name }
        listOf(
            "screen" + "ProtectionEnabled",
            "secure" + "ScreenEnabled"
        ).forEach { fieldName ->
            assertFalse(
                "AppSettingsSnapshot must not declare $fieldName",
                snapshotFields.contains(fieldName)
            )
        }
        val snapshotMethods = AppSettingsSnapshot::class.java.declaredMethods.map { it.name }
        val prefMethods = AppPreferences::class.java.declaredMethods.map { it.name }
        listOf(
            "get" + "Screen" + "ProtectionEnabled",
            "set" + "Screen" + "ProtectionEnabled",
            "get" + "Secure" + "ScreenEnabled",
            "set" + "Secure" + "ScreenEnabled"
        ).forEach { methodName ->
            assertFalse(
                "AppPreferences must not expose $methodName",
                prefMethods.any { it.equals(methodName, ignoreCase = true) }
            )
            assertFalse(
                "AppSettingsSnapshot must not expose $methodName",
                snapshotMethods.any { it.equals(methodName, ignoreCase = true) }
            )
        }
    }
}
