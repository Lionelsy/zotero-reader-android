package io.github.lionelsy.zoteroreader

import android.content.pm.ActivityInfo
import android.content.ComponentName
import android.content.Context
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import org.junit.Assert.assertEquals
import org.junit.Test
import org.junit.runner.RunWith

/**
 * Checks the merged manifest of the installed APK for [MainActivity]'s `configChanges` rule.
 *
 * Orientation, screen size and layout configuration changes keep the Activity alive so the
 * reader and the workspace survive rotation and fold/unfold without rebuilding. Dark mode and
 * font-size changes arrive as `uiMode` and must keep recreating the Activity so night resources
 * and text metrics reload; swallowing them would leave the UI stale.
 */
@RunWith(AndroidJUnit4::class)
class MainActivityConfigChangesInstrumentedTest {

    @Test
    @Suppress("DEPRECATION")
    fun mainActivityKeepsThemeAndFontRecreationThroughConfigChanges() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val info = context.packageManager.getActivityInfo(
            ComponentName(context, MainActivity::class.java),
            0
        )
        val expected = ActivityInfo.CONFIG_ORIENTATION or
            ActivityInfo.CONFIG_SCREEN_SIZE or
            ActivityInfo.CONFIG_SCREEN_LAYOUT or
            ActivityInfo.CONFIG_SMALLEST_SCREEN_SIZE or
            ActivityInfo.CONFIG_KEYBOARD_HIDDEN
        assertEquals(
            "configChanges must stay limited to orientation|screenSize|screenLayout|" +
                "smallestScreenSize|keyboardHidden",
            expected,
            info.configChanges
        )
        assertEquals(
            "uiMode must not be swallowed by configChanges",
            0,
            info.configChanges and ActivityInfo.CONFIG_UI_MODE
        )
    }
}
