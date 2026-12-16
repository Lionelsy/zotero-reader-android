package io.github.lionelsy.zoteroreader.ui

import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.WindowInsetsSides
import androidx.compose.foundation.layout.only
import androidx.compose.foundation.layout.safeDrawing
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.runtime.Composable
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.ui.Modifier

/**
 * Shared horizontal safe-area rule for every full-screen page and dialog root. Landscape display
 * cutouts and side navigation bars are kept out of the content by applying only the horizontal
 * sides of [WindowInsets.safeDrawing]; vertical chrome keeps its own status/navigation bar pads.
 */
internal object SafeDrawingInsetsPolicy {
    /** Keeps only left/right insets, dropping top/bottom bars from the root padding. */
    fun horizontalOnly(insets: WindowInsets): WindowInsets =
        insets.only(WindowInsetsSides.Horizontal)
}

/**
 * Layout-test seam for the safe-drawing insets of the current window. Production leaves it null,
 * so every root reads [WindowInsets.safeDrawing] from the window; instrumented layout tests
 * provide a synthetic landscape cutout and side navigation bar inset set.
 */
internal val LocalHorizontalSafeDrawingInsets = staticCompositionLocalOf<WindowInsets?> { null }

/** Applies the horizontal safe-drawing insets of the current window to this root modifier. */
@Composable
internal fun Modifier.horizontalSafeDrawingPadding(): Modifier =
    horizontalSafeDrawingPadding(
        LocalHorizontalSafeDrawingInsets.current ?: WindowInsets.safeDrawing
    )

/** Applies the horizontal safe-drawing insets of [insets] to this root modifier. */
internal fun Modifier.horizontalSafeDrawingPadding(insets: WindowInsets): Modifier =
    windowInsetsPadding(SafeDrawingInsetsPolicy.horizontalOnly(insets))
