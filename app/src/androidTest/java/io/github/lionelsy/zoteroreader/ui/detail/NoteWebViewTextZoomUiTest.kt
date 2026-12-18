package io.github.lionelsy.zoteroreader.ui.detail

import android.view.View
import android.view.ViewGroup
import android.webkit.WebView
import androidx.activity.ComponentActivity
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.unit.Density
import androidx.test.ext.junit.runners.AndroidJUnit4
import io.github.lionelsy.zoteroreader.data.db.NoteEntity
import io.github.lionelsy.zoteroreader.ui.theme.ZoteroStudyTheme
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

/**
 * Device check for the note reader's text zoom hand-off: [NoteWebView] applies the resolved font
 * scale (explicit parameter first, [LocalDensity] otherwise) to [android.webkit.WebSettings.textZoom]
 * on creation and re-applies it when the scale changes. The full-screen reader follows the system
 * font scale through the same WebView.
 */
@RunWith(AndroidJUnit4::class)
class NoteWebViewTextZoomUiTest {

    @get:Rule
    val composeRule = createAndroidComposeRule<ComponentActivity>()

    @Test
    fun noteWebViewAppliesTextZoomFromLocalDensityExplicitParameterAndUpdatesOnChange() {
        val localFontScale = mutableStateOf(1f)
        val explicitFontScale = mutableStateOf<Float?>(null)
        val showFullReader = mutableStateOf(false)
        val note = NoteEntity(
            key = "NOTE_ZOOM",
            parentItemKey = "ITEM_ZOOM",
            title = "Reader zoom note",
            htmlContent = "<p>Hello world.</p>",
            plainText = "Hello world.",
            dateModified = "2026-01-02 00:00:00"
        )

        composeRule.setContent {
            ZoteroStudyTheme(darkTheme = false) {
                val baseDensity = LocalDensity.current
                CompositionLocalProvider(
                    LocalDensity provides Density(
                        density = baseDensity.density,
                        fontScale = localFontScale.value
                    )
                ) {
                    Box(modifier = Modifier.fillMaxSize()) {
                        if (showFullReader.value) {
                            FullScreenNoteReader(
                                note = note,
                                parentItemTitle = "Parent item",
                                onClose = {},
                                onOpenExternalUrl = {},
                                modifier = Modifier.fillMaxSize()
                            )
                        } else {
                            NoteWebView(
                                htmlContent = "<p>Hello world.</p>",
                                onOpenExternalUrl = {},
                                fontScale = explicitFontScale.value,
                                modifier = Modifier.fillMaxSize()
                            )
                        }
                    }
                }
            }
        }

        // LocalDensity supplies the default scale and updates the existing WebView in place.
        assertZoom(100)
        composeRule.runOnIdle { localFontScale.value = 2f }
        assertZoom(200)

        // An explicit parameter wins over LocalDensity in both directions.
        composeRule.runOnIdle { explicitFontScale.value = 1f }
        assertZoom(100)
        composeRule.runOnIdle {
            localFontScale.value = 1f
            explicitFontScale.value = 2f
        }
        assertZoom(200)

        // Clearing the override returns to LocalDensity.
        composeRule.runOnIdle { explicitFontScale.value = null }
        assertZoom(100)

        val beforeFullReader = composeRule.runOnIdle { webViews().single() }

        // The full-screen reader creates its own WebView and follows the 200% system scale.
        composeRule.runOnIdle {
            localFontScale.value = 2f
            showFullReader.value = true
        }
        composeRule.waitForIdle()
        composeRule.onNodeWithText("Reader zoom note").assertIsDisplayed()
        composeRule.runOnIdle {
            val newWebViews = webViews().filter { it !== beforeFullReader }
            assertEquals(
                "the full-screen reader must create its own WebView",
                1,
                newWebViews.size
            )
            assertEquals(
                "the full-screen reader must apply 200% text zoom",
                200,
                newWebViews.single().settings.textZoom
            )
        }
    }

    private fun assertZoom(expected: Int) {
        composeRule.waitForIdle()
        composeRule.runOnIdle {
            val views = webViews()
            assertEquals("expected exactly one NoteWebView", 1, views.size)
            assertEquals(
                "WebSettings.textZoom must follow the resolved font scale",
                expected,
                views.single().settings.textZoom
            )
        }
    }

    private fun webViews(): List<WebView> {
        val found = mutableListOf<WebView>()
        fun visit(view: View) {
            if (view is WebView) found += view
            if (view is ViewGroup) {
                for (index in 0 until view.childCount) {
                    visit(view.getChildAt(index))
                }
            }
        }
        visit(composeRule.activity.window.decorView)
        return found
    }
}
