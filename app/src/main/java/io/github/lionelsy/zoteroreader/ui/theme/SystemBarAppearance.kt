package io.github.lionelsy.zoteroreader.ui.theme

import android.content.Context
import android.content.ContextWrapper
import android.graphics.Color
import androidx.activity.ComponentActivity
import androidx.activity.SystemBarStyle
import androidx.activity.enableEdgeToEdge
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.ui.platform.LocalView

/**
 * Keeps the app's status and navigation bar icon polarity in sync with [LocalDarkTheme], so the
 * bars follow the user's theme mode rather than the device configuration. No-op when composed
 * outside an activity host (previews and plain Compose hosts).
 */
@Composable
internal fun AppSystemBarAppearanceEffect() {
    val view = LocalView.current
    val darkTheme = LocalDarkTheme.current
    val activity = view.context.findComponentActivity()
    DisposableEffect(activity, darkTheme) {
        if (activity != null) {
            activity.enableEdgeToEdge(
                statusBarStyle = appSystemBarStyle(darkTheme),
                navigationBarStyle = appSystemBarStyle(darkTheme)
            )
        }
        onDispose {}
    }
}

private fun appSystemBarStyle(darkTheme: Boolean): SystemBarStyle =
    if (darkTheme) {
        SystemBarStyle.dark(Color.TRANSPARENT)
    } else {
        SystemBarStyle.light(Color.TRANSPARENT, Color.TRANSPARENT)
    }

private fun Context.findComponentActivity(): ComponentActivity? {
    var current: Context? = this
    while (current is ContextWrapper) {
        if (current is ComponentActivity) return current
        current = current.baseContext
    }
    return current as? ComponentActivity
}
