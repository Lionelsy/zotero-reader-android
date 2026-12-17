package io.github.lionelsy.zoteroreader.ui.settings

import androidx.annotation.StringRes
import io.github.lionelsy.zoteroreader.R
import io.github.lionelsy.zoteroreader.domain.ThemeMode

/**
 * The theme choices offered in Settings: the three supported modes in display order.
 * High contrast is not offered here yet.
 */
object SettingsThemeSelection {

    fun options(): List<ThemeMode> = ThemeMode.entries

    @StringRes
    fun labelRes(mode: ThemeMode): Int = when (mode) {
        ThemeMode.SYSTEM -> R.string.settings_theme_follow_system
        ThemeMode.LIGHT -> R.string.settings_theme_light
        ThemeMode.DARK -> R.string.settings_theme_dark
    }
}
