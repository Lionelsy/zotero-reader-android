package io.github.lionelsy.zoteroreader.ui.detail

import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.os.SystemClock
import android.view.View
import android.view.ViewGroup
import android.webkit.CookieManager
import android.webkit.WebSettings
import android.webkit.WebView
import androidx.activity.ComponentActivity
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.ui.Modifier
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import io.github.lionelsy.zoteroreader.domain.NoteImageLocalResult
import io.github.lionelsy.zoteroreader.domain.NoteImageLocalService
import io.github.lionelsy.zoteroreader.domain.NoteImageLocalSource
import io.github.lionelsy.zoteroreader.domain.NoteImageMime
import io.github.lionelsy.zoteroreader.ui.theme.ZoteroStudyTheme
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import java.io.ByteArrayOutputStream
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicInteger

/**
 * Device regression guard for the note reader's WebView security invariants.
 *
 * The sanitizer and subresource gate are covered on the JVM; this test asserts the real
 * [WebSettings] applied by [NoteWebView] so a future edit cannot quietly re-enable scripting,
 * network loads, file/content access, storage, mixed content or cookies. It also renders a
 * local-only image through a fake service and checks that the service is called and the inlined
 * bitmap actually appears in the WebView, so breaking the local image path cannot pass by leaving
 * the security settings untouched. It never touches the network.
 */
@RunWith(AndroidJUnit4::class)
class NoteWebViewSecurityInvariantsUiTest {

    @get:Rule
    val composeRule = createAndroidComposeRule<ComponentActivity>()

    @Suppress("DEPRECATION")
    @Test
    fun noteWebViewKeepsHardenedSettingsAndRendersInlinedLocalBitmap() {
        val magentaPng = createSolidPng(Color.MAGENTA, 24, 24)
        val resolvedKeys = CopyOnWriteArrayList<String>()
        val resolveCalls = AtomicInteger()
        val fakeService = object : NoteImageLocalService {
            override suspend fun resolve(keys: Collection<String>): Map<String, NoteImageLocalResult> {
                resolveCalls.incrementAndGet()
                resolvedKeys.addAll(keys)
                return keys.associateWith { key ->
                    NoteImageLocalResult.Available(
                        attachmentKey = key,
                        source = NoteImageLocalSource.DIRECT_MIRROR,
                        mimeType = NoteImageMime.PNG,
                        bytes = magentaPng,
                        width = 24,
                        height = 24
                    )
                }
            }

            override suspend fun resolveOne(key: String): NoteImageLocalResult =
                resolve(listOf(key)).getValue(key)
        }
        val html = """
            <p>Hardened note body.</p>
            <img alt="local" width="96" height="96" data-attachment-key="ABCD1234" src="data:image/png;base64,AA">
            <img src="https://evil.example/pixel.png">
            <a href="javascript:alert(1)">bad link</a>
        """.trimIndent()

        composeRule.setContent {
            ZoteroStudyTheme(darkTheme = false) {
                Box(modifier = Modifier.fillMaxSize()) {
                    NoteWebView(
                        htmlContent = html,
                        onOpenExternalUrl = {},
                        noteImageService = fakeService,
                        modifier = Modifier.fillMaxSize()
                    )
                }
            }
        }
        composeRule.waitForIdle()

        val deadline = SystemClock.uptimeMillis() + 15_000L
        var bitmapRendered = false
        while (SystemClock.uptimeMillis() < deadline) {
            composeRule.waitForIdle()
            val renderedByViewDraw = composeRule.runOnIdle {
                val view = webViews().singleOrNull() ?: return@runOnIdle false
                val bitmap = captureWebViewBitmap(view) ?: return@runOnIdle false
                val rendered = containsMagenta(bitmap)
                bitmap.recycle()
                rendered
            }
            bitmapRendered = renderedByViewDraw || screenShowsMagenta()
            if (bitmapRendered) break
            SystemClock.sleep(100L)
        }

        composeRule.runOnIdle {
            val views = webViews()
            assertEquals("expected exactly one NoteWebView", 1, views.size)
            assertTrue(
                "NoteWebView must ask the local image service for the keyed image",
                resolveCalls.get() >= 1 && resolvedKeys.contains("ABCD1234")
            )
            val settings = views.single().settings

            assertFalse("JavaScript must stay disabled", settings.javaScriptEnabled)
            assertTrue("network loads must stay blocked", settings.blockNetworkLoads)
            assertTrue("network images must stay blocked", settings.blockNetworkImage)
            assertFalse("file access must stay disabled", settings.allowFileAccess)
            assertFalse("content URI access must stay disabled", settings.allowContentAccess)
            assertFalse(
                "file URL access must stay disabled",
                settings.allowFileAccessFromFileURLs
            )
            assertFalse(
                "universal file URL access must stay disabled",
                settings.allowUniversalAccessFromFileURLs
            )
            assertFalse("DOM storage must stay disabled", settings.domStorageEnabled)
            assertFalse("database storage must stay disabled", settings.databaseEnabled)
            assertEquals(
                "cache must stay bypassed",
                WebSettings.LOAD_NO_CACHE,
                settings.cacheMode
            )
            assertEquals(
                "mixed content must stay blocked",
                WebSettings.MIXED_CONTENT_NEVER_ALLOW,
                settings.mixedContentMode
            )
            assertFalse("form data must not be saved", settings.saveFormData)
            assertFalse(
                "cookies must stay disabled for the note WebView",
                CookieManager.getInstance().acceptCookie()
            )
        }
        assertTrue(
            "the validated local image bytes must render as an inlined bitmap in the WebView",
            bitmapRendered
        )
    }

    private fun createSolidPng(color: Int, width: Int, height: Int): ByteArray {
        val bitmap = Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888)
        bitmap.eraseColor(color)
        val out = ByteArrayOutputStream()
        assertTrue(bitmap.compress(Bitmap.CompressFormat.PNG, 100, out))
        bitmap.recycle()
        return out.toByteArray()
    }

    private fun screenShowsMagenta(): Boolean {
        val screenshot = runCatching {
            InstrumentationRegistry.getInstrumentation().uiAutomation.takeScreenshot()
        }.getOrNull() ?: return false
        return try {
            containsMagenta(screenshot)
        } finally {
            screenshot.recycle()
        }
    }

    private fun captureWebViewBitmap(webView: WebView): Bitmap? {
        val width = webView.width
        val height = webView.height
        if (width <= 0 || height <= 0) return null
        val bitmap = Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888)
        webView.draw(Canvas(bitmap))
        return bitmap
    }

    private fun containsMagenta(bitmap: Bitmap): Boolean {
        var y = 0
        while (y < bitmap.height) {
            var x = 0
            while (x < bitmap.width) {
                val pixel = bitmap.getPixel(x, y)
                if (Color.red(pixel) >= 200 &&
                    Color.green(pixel) <= 60 &&
                    Color.blue(pixel) >= 200) {
                    return true
                }
                x += 2
            }
            y += 2
        }
        return false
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
