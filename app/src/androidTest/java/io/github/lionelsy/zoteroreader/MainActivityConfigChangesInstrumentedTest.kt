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
        // The package manager reports mcc/mnc as platform-managed config bits even when the
        // manifest does not spell them out. Mask them off and compare the manifest-controlled bits,
        // which must stay exactly the declared orientation/size/layout/keyboard subset.
        val platformManaged = ActivityInfo.CONFIG_MCC or ActivityInfo.CONFIG_MNC
        assertEquals(
            "configChanges must stay limited to orientation|screenSize|screenLayout|" +
                "smallestScreenSize|keyboardHidden",
            expected,
            info.configChanges and platformManaged.inv()
        )
        assertEquals(
            "uiMode must not be swallowed by configChanges",
            0,
            info.configChanges and ActivityInfo.CONFIG_UI_MODE
        )
    }
}
