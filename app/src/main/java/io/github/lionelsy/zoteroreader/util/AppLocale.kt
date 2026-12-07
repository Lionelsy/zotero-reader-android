package io.github.lionelsy.zoteroreader.util

import android.content.Context
import android.os.Build
import io.github.lionelsy.zoteroreader.domain.AppLanguage

/**
 * The app language the system stores for this app, or [AppLanguage.SYSTEM] where the per-app
 * language API does not exist.
 *
 * The Android 13 call itself lives in `AppLanguageApi33.kt`, a separate class that is only
 * loaded when the branch below is taken; Android 12 and below never resolve
 * `android.app.LocaleManager`.
 */
internal fun Context.appLanguage(): AppLanguage =
    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
        applicationLanguageFromSystem()
    } else {
        AppLanguage.SYSTEM
    }

/**
 * Hands [language] to the system, which stores it and recreates the Activity with the new
 * resources. Below Android 13 the row is disabled, so this is a no-op there.
 */
internal fun Context.setAppLanguage(language: AppLanguage) {
    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
        setApplicationLanguageInSystem(language)
    }
}
