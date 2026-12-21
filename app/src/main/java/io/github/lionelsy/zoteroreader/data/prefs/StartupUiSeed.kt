package io.github.lionelsy.zoteroreader.data.prefs

import android.content.Context
import io.github.lionelsy.zoteroreader.domain.ItemSortOrder
import io.github.lionelsy.zoteroreader.domain.OneDriveAccountInfo
import io.github.lionelsy.zoteroreader.domain.ThemeMode

/**
 * Non-secret preferences read directly from the ordinary SharedPreferences file before the
 * Keystore-backed [AppPreferences] container is ready. It never reads a secret key and never
 * touches [SecretStoreStartup].
 */
data class StartupUiSeed(
    val themeMode: ThemeMode = ThemeMode.SYSTEM,
    val screenProtectionEnabled: Boolean = AppPreferences.DEFAULT_SCREEN_PROTECTION_ENABLED,
    val itemSortOrder: ItemSortOrder = ItemSortOrder.DATE_ADDED_DESC,
    val collapsedCollectionKeys: Set<String> = emptySet(),
    val pinnedCollectionKeys: Set<String> = emptySet(),
    val cacheLimitBytes: Long = AppPreferences.DEFAULT_CACHE_LIMIT_BYTES,
    val showAutoTags: Boolean = AppPreferences.DEFAULT_SHOW_AUTO_TAGS,
    val pdfNightInvert: Boolean = AppPreferences.DEFAULT_PDF_NIGHT_INVERT,
    val localStorageMirrorPath: String = "",
    val oneDriveClientId: String? = null,
    val oneDriveBasePath: String = AppPreferences.DEFAULT_ONEDRIVE_BASE_PATH
) {
    /**
     * First-frame settings snapshot. Secret-derived fields stay at their safe defaults until the
     * real preferences emit; the UI must not draw onboarding or connection conclusions while
     * `settingsLoaded` is false.
     */
    fun toPlaceholderSettings(): AppSettingsSnapshot = AppSettingsSnapshot(
        zoteroUserId = null,
        zoteroUsername = null,
        hasZoteroApiKey = false,
        maskedZoteroApiKey = "",
        zoteroReadOnlyVerified = false,
        oneDriveClientId = oneDriveClientId,
        oneDriveBasePath = oneDriveBasePath,
        localStorageMirrorPath = localStorageMirrorPath,
        oneDriveAccountEmail = null,
        oneDriveAccountDisplayName = null,
        hasOneDriveToken = false,
        cacheLimitBytes = cacheLimitBytes,
        showAutoTags = showAutoTags,
        pdfNightInvert = pdfNightInvert,
        isSecureStorageAvailable = false,
        isHardwareBackedKeystore = false,
        secureStorageError = null,
        oneDriveScopeStatus = OneDriveScopeStatus.UNVERIFIED,
        screenProtectionEnabled = screenProtectionEnabled,
        isStrongBoxBackedKeystore = false,
        themeMode = themeMode
    )

    /** Placeholder account state; never used as a connection conclusion before `settingsLoaded`. */
    fun toPlaceholderAccount(): OneDriveAccountInfo = OneDriveAccountInfo(isSignedIn = false)
}

/** Testable source for [StartupGeneralPrefsReader]; production supplies SharedPreferences. */
internal interface StartupGeneralPrefsSource {
    fun getString(key: String): String?
    fun getBoolean(key: String, defaultValue: Boolean): Boolean
    fun getLong(key: String, defaultValue: Long): Long
}

internal object StartupGeneralPrefsReader {

    fun read(context: Context): StartupUiSeed {
        val prefs = context.applicationContext.getSharedPreferences(
            AppPreferences.GENERAL_PREFS_NAME,
            Context.MODE_PRIVATE
        )
        return read(object : StartupGeneralPrefsSource {
            override fun getString(key: String): String? = prefs.getString(key, null)
            override fun getBoolean(key: String, defaultValue: Boolean): Boolean =
                prefs.getBoolean(key, defaultValue)
            override fun getLong(key: String, defaultValue: Long): Long =
                prefs.getLong(key, defaultValue)
        })
    }

    internal fun read(source: StartupGeneralPrefsSource): StartupUiSeed {
        val basePath = source.getString(AppPreferences.KEY_ONEDRIVE_BASE_PATH)
            ?.trim()
            ?.trim('/')
            ?.ifEmpty { AppPreferences.DEFAULT_ONEDRIVE_BASE_PATH }
            ?: AppPreferences.DEFAULT_ONEDRIVE_BASE_PATH
        val sortOrder = ItemSortOrder.entries.firstOrNull {
            it.name == source.getString(AppPreferences.KEY_ITEM_SORT_ORDER)
        } ?: ItemSortOrder.DATE_ADDED_DESC
        return StartupUiSeed(
            themeMode = ThemeMode.fromPersisted(source.getString(AppPreferences.KEY_THEME_MODE)),
            screenProtectionEnabled = source.getBoolean(
                AppPreferences.KEY_SCREEN_PROTECTION_ENABLED,
                AppPreferences.DEFAULT_SCREEN_PROTECTION_ENABLED
            ),
            itemSortOrder = sortOrder,
            collapsedCollectionKeys = decodeKeySet(
                source.getString(AppPreferences.KEY_COLLAPSED_COLLECTION_KEYS)
            ),
            pinnedCollectionKeys = decodeKeySet(
                source.getString(AppPreferences.KEY_PINNED_COLLECTION_KEYS)
            ),
            cacheLimitBytes = source.getLong(
                AppPreferences.KEY_CACHE_LIMIT_BYTES,
                AppPreferences.DEFAULT_CACHE_LIMIT_BYTES
            ).coerceAtLeast(AppPreferences.MIN_CACHE_LIMIT_BYTES),
            showAutoTags = source.getBoolean(
                AppPreferences.KEY_SHOW_AUTO_TAGS,
                AppPreferences.DEFAULT_SHOW_AUTO_TAGS
            ),
            pdfNightInvert = source.getBoolean(
                AppPreferences.KEY_PDF_NIGHT_INVERT,
                AppPreferences.DEFAULT_PDF_NIGHT_INVERT
            ),
            localStorageMirrorPath = source.getString(
                AppPreferences.KEY_LOCAL_STORAGE_MIRROR_PATH
            )?.trim().orEmpty(),
            oneDriveClientId = source.getString(AppPreferences.KEY_ONEDRIVE_CLIENT_ID),
            oneDriveBasePath = basePath
        )
    }

    private fun decodeKeySet(raw: String?): Set<String> =
        raw?.split('\n')
            ?.asSequence()
            ?.map { it.trim() }
            ?.filter { it.isNotEmpty() }
            ?.toSet()
            .orEmpty()
}
