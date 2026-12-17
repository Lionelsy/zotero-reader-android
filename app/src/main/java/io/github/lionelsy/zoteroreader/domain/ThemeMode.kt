package io.github.lionelsy.zoteroreader.domain

/**
 * The user's choice of app theme. Persisted by name in the ordinary (non-sensitive) preferences,
 * so the preferences layer can read it without depending on the UI package; [SYSTEM] is the
 * fallback when nothing usable is stored.
 */
enum class ThemeMode {
    SYSTEM,
    LIGHT,
    DARK;

    /**
     * Resolves this mode into the single dark/light flag the theme publishes through
     * `LocalDarkTheme`. [SYSTEM] follows the device configuration; [LIGHT] and [DARK] force the
     * corresponding appearance regardless of it.
     */
    fun resolveDarkTheme(systemInDarkTheme: Boolean): Boolean = when (this) {
        SYSTEM -> systemInDarkTheme
        LIGHT -> false
        DARK -> true
    }

    companion object {
        /** Reads a persisted enum name; missing or unrecognized values read as [SYSTEM]. */
        fun fromPersisted(raw: String?): ThemeMode =
            entries.firstOrNull { it.name == raw } ?: SYSTEM
    }
}
