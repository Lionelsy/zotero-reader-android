package io.github.lionelsy.zoteroreader.util

import android.app.LocaleManager
import android.content.Context
import android.os.Build
import android.os.LocaleList
import androidx.annotation.RequiresApi
import io.github.lionelsy.zoteroreader.domain.AppLanguage
import java.util.Locale

/**
 * `android.app.LocaleManager` (API 33) behind two functions.
 *
 * Kept in its own file so a device below Android 13, where the class does not exist, never
 * loads it: only `Context.appLanguage()` and `Context.setAppLanguage()` call these, and only
 * after their SDK check.
 */
@RequiresApi(Build.VERSION_CODES.TIRAMISU)
internal fun Context.applicationLanguageFromSystem(): AppLanguage {
    val locales = getSystemService(LocaleManager::class.java)?.applicationLocales
    val tags = if (locales == null) {
        emptyList()
    } else {
        (0 until locales.size()).map { index -> locales.get(index).toLanguageTag() }
    }
    return AppLanguage.forTags(tags)
}

@RequiresApi(Build.VERSION_CODES.TIRAMISU)
internal fun Context.setApplicationLanguageInSystem(language: AppLanguage) {
    val manager = getSystemService(LocaleManager::class.java) ?: return
    manager.applicationLocales = if (language.tag.isEmpty()) {
        LocaleList.getEmptyLocaleList()
    } else {
        LocaleList(Locale.forLanguageTag(language.tag))
    }
}
