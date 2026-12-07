package io.github.lionelsy.zoteroreader

import android.content.res.Resources
import io.github.lionelsy.zoteroreader.domain.AppStrings

/**
 * [AppStrings] over the platform [Resources], so every text follows the app's language: the
 * system language, or the per-app language the user picked in Settings on Android 13 and above.
 *
 * It holds no text of its own: each call goes through [resources], whose configuration Android
 * updates in place on a language change. Created only where an Android [Resources] is in reach,
 * namely the application entry ([ZoteroOdApplication], exposed as `AppDependencies.strings`) and
 * `rememberAppStrings()` for Composables. Non-UI code must depend on [AppStrings] only and never
 * construct this class itself, so a JVM test can hand in another implementation.
 */
class ResourceAppStrings(private val resources: Resources) : AppStrings {

    /**
     * Deliberately without the guard of the JVM implementation: reading a resource that carries a
     * placeholder through `get` is a programming mistake, and it must not crash the app in a user's
     * hands (the raw placeholder would show). That mistake is caught before release by
     * `ResourceFileAppStrings` in tests and by `StringResourceCallSiteTest` over every call site.
     */
    override fun get(id: Int): String = resources.getString(id)

    override fun format(id: Int, vararg args: Any?): String = resources.getString(id, *args)

    override fun plural(id: Int, count: Int, vararg args: Any?): String =
        resources.getQuantityString(id, count, *args)
}
