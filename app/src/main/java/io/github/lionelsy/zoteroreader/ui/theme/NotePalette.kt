package io.github.lionelsy.zoteroreader.ui.theme

import androidx.compose.runtime.Immutable
import androidx.compose.ui.graphics.toArgb
import java.util.Locale

/**
 * Semantic colour palette for the built-in note WebView document and its loading placeholder.
 *
 * The note owns its light/dark pair selected only by the note document's own dark-theme state; it
 * does not follow the app high-contrast preference. ARGB integers are the single testable source
 * of truth so plain JVM tests can verify exact values and WCAG contrast without a Compose runtime.
 * Existing theme tokens are reused from Color.kt through `toArgb()`; only the note-only tokens
 * (table header and mark highlight) live here as literals.
 */
@Immutable
data class NotePalette(
    val documentBackgroundArgb: Int,
    val paperBackgroundArgb: Int,
    val textPrimaryArgb: Int,
    val textSecondaryArgb: Int,
    val accentArgb: Int,
    val borderArgb: Int,
    val quoteBackgroundArgb: Int,
    val codeBackgroundArgb: Int,
    val tableHeaderBackgroundArgb: Int,
    val markBackgroundArgb: Int,
    val markTextArgb: Int
) {
    fun backgroundColorArgb(usePaperBackground: Boolean): Int =
        if (usePaperBackground) paperBackgroundArgb else documentBackgroundArgb

    fun backgroundColorCss(usePaperBackground: Boolean): String =
        noteCssHexColor(backgroundColorArgb(usePaperBackground))

    val textPrimaryCss: String get() = noteCssHexColor(textPrimaryArgb)
    val textSecondaryCss: String get() = noteCssHexColor(textSecondaryArgb)
    val accentCss: String get() = noteCssHexColor(accentArgb)
    val borderCss: String get() = noteCssHexColor(borderArgb)
    val quoteBackgroundCss: String get() = noteCssHexColor(quoteBackgroundArgb)
    val codeBackgroundCss: String get() = noteCssHexColor(codeBackgroundArgb)
    val tableHeaderBackgroundCss: String get() = noteCssHexColor(tableHeaderBackgroundArgb)
    val markBackgroundCss: String get() = noteCssHexColor(markBackgroundArgb)
    val markTextCss: String get() = noteCssHexColor(markTextArgb)
}

/** Formats an opaque ARGB colour as the uppercase `#RRGGBB` CSS hex used by note HTML. */
internal fun noteCssHexColor(argb: Int): String =
    "#%06X".format(Locale.US, argb and 0xFFFFFF)

/** Note palette for the light document theme with and without the warm paper background. */
val LightNotePalette: NotePalette = NotePalette(
    documentBackgroundArgb = PaperSurface.toArgb(),
    paperBackgroundArgb = LightStudyExtendedColors.notePaperSurface.toArgb(),
    textPrimaryArgb = PaperOnBackground.toArgb(),
    textSecondaryArgb = PaperOnSurfaceVariant.toArgb(),
    accentArgb = AcademicNavyLight.toArgb(),
    borderArgb = PaperOutlineVariant.toArgb(),
    quoteBackgroundArgb = LightStudyExtendedColors.quoteTint.toArgb(),
    codeBackgroundArgb = PaperSurfaceVariant.toArgb(),
    tableHeaderBackgroundArgb = 0xFFF4F2EC.toInt(),
    markBackgroundArgb = 0xFFFEF3C7.toInt(),
    markTextArgb = BilingualOnAmberContainerLight.toArgb()
)

/** Note palette for the dark document theme with and without the deep graphite paper background. */
val DarkNotePalette: NotePalette = NotePalette(
    documentBackgroundArgb = GraphiteSurface.toArgb(),
    paperBackgroundArgb = DarkStudyExtendedColors.notePaperSurface.toArgb(),
    textPrimaryArgb = GraphiteOnBackground.toArgb(),
    textSecondaryArgb = GraphiteOnSurfaceVariant.toArgb(),
    accentArgb = AcademicNavyDark.toArgb(),
    borderArgb = GraphiteOutlineVariant.toArgb(),
    quoteBackgroundArgb = DarkStudyExtendedColors.quoteTint.toArgb(),
    codeBackgroundArgb = GraphiteSurfaceVariant.toArgb(),
    tableHeaderBackgroundArgb = 0xFF1F242E.toInt(),
    markBackgroundArgb = 0xFF423415.toInt(),
    markTextArgb = 0xFFFDE68A.toInt()
)

/** Selects the note palette solely from the note document's own light/dark theme state. */
fun resolveNotePalette(isDarkTheme: Boolean): NotePalette =
    if (isDarkTheme) DarkNotePalette else LightNotePalette
