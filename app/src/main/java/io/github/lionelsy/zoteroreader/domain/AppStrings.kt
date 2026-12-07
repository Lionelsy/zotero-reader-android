package io.github.lionelsy.zoteroreader.domain

import androidx.annotation.PluralsRes
import androidx.annotation.StringRes

/**
 * The one way non-UI code (ViewModels, repositories, managers, copy objects) obtains text that
 * the user can read. An instance is read-only and holds no mutable state; it is handed in by the
 * owner (constructor or function parameter, [AppDependencies.strings] at the application entry),
 * never fetched from a global. There is no global singleton on purpose.
 *
 * Implementations:
 *  - production: `ResourceAppStrings`, a thin wrapper over `Resources`, so text follows the app's
 *    language (the system language, or the per-app language picked in Settings on Android 13+);
 *  - plain JVM unit tests: `ResourceFileAppStrings`, which parses the default (Chinese) resource
 *    files, so tests keep asserting the same Chinese wording.
 *
 * Text is resolved on every call, so a message produced after a language change is in the new
 * language. Nothing is cached here.
 *
 * Placeholders are always numbered (`%1$s`, `%2$s`, ...). `get` returns the resource verbatim
 * and must not be used on a resource that carries placeholders; `format` and `plural` are the
 * calls that substitute arguments (a literal percent sign is then written `%%`).
 */
interface AppStrings {
    /** A string without arguments: `Resources.getString(id)`. No formatting is applied. */
    operator fun get(@StringRes id: Int): String

    /** A string with placeholders: `Resources.getString(id, *args)`. */
    fun format(@StringRes id: Int, vararg args: Any?): String

    /**
     * A plural: the form is picked for [count] first, then [args] fill the placeholders, exactly
     * like `Resources.getQuantityString(id, count, *args)`. The count that selects the form is
     * also an argument whenever it is printed, hence the usual `plural(id, n, n)` shape.
     */
    fun plural(@PluralsRes id: Int, count: Int, vararg args: Any?): String
}
