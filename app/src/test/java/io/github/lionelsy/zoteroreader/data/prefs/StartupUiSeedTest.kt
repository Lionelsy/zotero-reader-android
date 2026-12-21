package io.github.lionelsy.zoteroreader.data.prefs

import io.github.lionelsy.zoteroreader.domain.ItemSortOrder
import io.github.lionelsy.zoteroreader.domain.ThemeMode
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** JVM behaviour tests for the direct general-preferences startup seed. */
class StartupUiSeedTest {

    private class MapSource(
        val strings: Map<String, String> = emptyMap(),
        val booleans: Map<String, Boolean> = emptyMap(),
        val longs: Map<String, Long> = emptyMap()
    ) : StartupGeneralPrefsSource {
        override fun getString(key: String): String? = strings[key]
        override fun getBoolean(key: String, defaultValue: Boolean): Boolean = booleans[key] ?: defaultValue
        override fun getLong(key: String, defaultValue: Long): Long = longs[key] ?: defaultValue
    }

    @Test
    fun emptySourceUsesSafeDefaultsAndPlaceholderSettingsDoNotClaimConnections() {
        val seed = StartupGeneralPrefsReader.read(MapSource())

        assertEquals(ThemeMode.SYSTEM, seed.themeMode)
        assertEquals(AppPreferences.DEFAULT_SCREEN_PROTECTION_ENABLED, seed.screenProtectionEnabled)
        assertEquals(ItemSortOrder.DATE_ADDED_DESC, seed.itemSortOrder)
        assertTrue(seed.collapsedCollectionKeys.isEmpty())
        assertTrue(seed.pinnedCollectionKeys.isEmpty())
        assertEquals(AppPreferences.DEFAULT_CACHE_LIMIT_BYTES, seed.cacheLimitBytes)
        assertNull(seed.oneDriveClientId)
        assertEquals(AppPreferences.DEFAULT_ONEDRIVE_BASE_PATH, seed.oneDriveBasePath)

        val placeholder = seed.toPlaceholderSettings()
        assertFalse(placeholder.hasZoteroApiKey)
        assertFalse(placeholder.hasOneDriveToken)
        assertEquals("", placeholder.maskedZoteroApiKey)
        assertNull(placeholder.oneDriveAccountEmail)
        assertNull(placeholder.oneDriveAccountDisplayName)
        assertFalse(placeholder.isSecureStorageAvailable)
        assertFalse(placeholder.isHardwareBackedKeystore)
        assertFalse(placeholder.isStrongBoxBackedKeystore)
        assertEquals(OneDriveScopeStatus.UNVERIFIED, placeholder.oneDriveScopeStatus)
        assertFalse(seed.toPlaceholderAccount().isSignedIn)
    }

    @Test
    fun populatedGeneralPrefsAreDecodedWithoutTouchingAnySecretKey() {
        val source = MapSource(
            strings = mapOf(
                AppPreferences.KEY_THEME_MODE to ThemeMode.DARK.name,
                AppPreferences.KEY_ITEM_SORT_ORDER to ItemSortOrder.TITLE_ASC.name,
                AppPreferences.KEY_COLLAPSED_COLLECTION_KEYS to "col-b\n  col-a \n\n",
                AppPreferences.KEY_PINNED_COLLECTION_KEYS to "col-c\ncol-c\n",
                AppPreferences.KEY_LOCAL_STORAGE_MIRROR_PATH to "  /storage/mirror  ",
                AppPreferences.KEY_ONEDRIVE_CLIENT_ID to "client-id",
                AppPreferences.KEY_ONEDRIVE_BASE_PATH to " //Custom/Path/ "
            ),
            booleans = mapOf(
                AppPreferences.KEY_SCREEN_PROTECTION_ENABLED to false,
                AppPreferences.KEY_SHOW_AUTO_TAGS to false,
                AppPreferences.KEY_PDF_NIGHT_INVERT to true
            ),
            longs = mapOf(
                AppPreferences.KEY_CACHE_LIMIT_BYTES to 42L
            )
        )
        val seed = StartupGeneralPrefsReader.read(source)

        assertEquals(ThemeMode.DARK, seed.themeMode)
        assertEquals(ItemSortOrder.TITLE_ASC, seed.itemSortOrder)
        assertEquals(setOf("col-a", "col-b"), seed.collapsedCollectionKeys)
        assertEquals(setOf("col-c"), seed.pinnedCollectionKeys)
        assertEquals("/storage/mirror", seed.localStorageMirrorPath)
        assertEquals("client-id", seed.oneDriveClientId)
        assertEquals("Custom/Path", seed.oneDriveBasePath)
        assertFalse(seed.screenProtectionEnabled)
        assertFalse(seed.showAutoTags)
        assertTrue(seed.pdfNightInvert)
        assertEquals(AppPreferences.MIN_CACHE_LIMIT_BYTES, seed.cacheLimitBytes)

        val placeholder = seed.toPlaceholderSettings()
        assertEquals(ThemeMode.DARK, placeholder.themeMode)
        assertEquals(ItemSortOrder.TITLE_ASC, seed.itemSortOrder)
        assertEquals("client-id", placeholder.oneDriveClientId)
        assertEquals("Custom/Path", placeholder.oneDriveBasePath)
        assertEquals("/storage/mirror", placeholder.localStorageMirrorPath)
        assertEquals(AppPreferences.MIN_CACHE_LIMIT_BYTES, placeholder.cacheLimitBytes)
        assertTrue(placeholder.pdfNightInvert)
    }

    @Test
    fun unknownPersistedValuesFallBackToDefaultsAndBlankKeysAreIgnored() {
        val source = MapSource(
            strings = mapOf(
                AppPreferences.KEY_THEME_MODE to "not-a-theme",
                AppPreferences.KEY_ITEM_SORT_ORDER to "NOT_AN_ORDER",
                AppPreferences.KEY_ONEDRIVE_BASE_PATH to "   ",
                AppPreferences.KEY_COLLAPSED_COLLECTION_KEYS to "\n  \n"
            )
        )
        val seed = StartupGeneralPrefsReader.read(source)

        assertEquals(ThemeMode.SYSTEM, seed.themeMode)
        assertEquals(ItemSortOrder.DATE_ADDED_DESC, seed.itemSortOrder)
        assertEquals(AppPreferences.DEFAULT_ONEDRIVE_BASE_PATH, seed.oneDriveBasePath)
        assertTrue(seed.collapsedCollectionKeys.isEmpty())
    }
}
