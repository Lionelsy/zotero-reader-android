package io.github.lionelsy.zoteroreader.ui.theme

import androidx.compose.runtime.Immutable
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.toArgb
import java.util.Locale

/**
 * Semantic colour palette for the built-in note WebView document and its loading placeholder.
 *
 * The note's effective dark flag selects the document palette independently of app contrast.
 * Shared colours come from Color.kt. The default <mark> pair is separate from author-specified
 * highlight colours, which are handled by the sanitizer.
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
    accentArgb = OxbloodLight.toArgb(),
    borderArgb = PaperOutlineVariant.toArgb(),
    quoteBackgroundArgb = LightStudyExtendedColors.quoteTint.toArgb(),
    codeBackgroundArgb = PaperSurfaceVariant.toArgb(),
    tableHeaderBackgroundArgb = PaperSurfaceContainer.toArgb(),
    markBackgroundArgb = Color(0xFFF7E3A8).toArgb(),
    markTextArgb = OnHoneyContainerLight.toArgb()
)

/** Note palette for the dark document theme with and without the warm charcoal paper background. */
val DarkNotePalette: NotePalette = NotePalette(
    documentBackgroundArgb = CocoaSurface.toArgb(),
    paperBackgroundArgb = DarkStudyExtendedColors.notePaperSurface.toArgb(),
    textPrimaryArgb = CocoaOnBackground.toArgb(),
    textSecondaryArgb = CocoaOnSurfaceVariant.toArgb(),
    accentArgb = OxbloodDark.toArgb(),
    borderArgb = CocoaOutlineVariant.toArgb(),
    quoteBackgroundArgb = DarkStudyExtendedColors.quoteTint.toArgb(),
    codeBackgroundArgb = CocoaSurfaceVariant.toArgb(),
    tableHeaderBackgroundArgb = CocoaSurfaceContainer.toArgb(),
    markBackgroundArgb = Color(0xFF4A3B1A).toArgb(),
    markTextArgb = Color(0xFFF5DFA6).toArgb()
)

/** Selects the note palette solely from the note document's own light/dark theme state. */
fun resolveNotePalette(isDarkTheme: Boolean): NotePalette =
    if (isDarkTheme) DarkNotePalette else LightNotePalette
