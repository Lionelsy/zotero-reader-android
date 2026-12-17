package io.github.lionelsy.zoteroreader.ui

import io.github.lionelsy.zoteroreader.domain.AppStrings
import io.github.lionelsy.zoteroreader.domain.CacheNoticeKind

/**
 * What a snackbar says, before it is resolved to the language active when it is shown.
 *
 * The queue keeps this payload instead of a fixed [String], so a message that waited through a
 * language change is shown in the new language rather than the one it was enqueued in.
 */
sealed interface SnackbarContent {
    /** The text to display, in the language [strings] currently resolves to. */
    fun resolve(strings: AppStrings): String

    /** Text decided at emission time, for messages that carry no localizable wording of their own. */
    data class Literal(val text: String) : SnackbarContent {
        override fun resolve(strings: AppStrings): String = text
    }

    /** A cache notice whose wording follows the active language whenever it is displayed. */
    data class CacheNotice(val kind: CacheNoticeKind) : SnackbarContent {
        override fun resolve(strings: AppStrings): String = cacheNoticeMessage(kind, strings)
    }
}

/** The resolved text of a snackbar and the duration that text calls for. */
data class SnackbarPresentation(val message: String, val timing: SnackbarTiming)

/**
 * Resolves [snackbar] in [strings] and computes its timing from the resolved text, so both the
 * wording and the time on screen follow the language active at display time.
 */
internal fun snackbarPresentation(
    snackbar: UiSnackbar,
    strings: AppStrings
): SnackbarPresentation {
    val message = snackbar.content.resolve(strings)
    return SnackbarPresentation(message, snackbarTiming(snackbar, message))
}
