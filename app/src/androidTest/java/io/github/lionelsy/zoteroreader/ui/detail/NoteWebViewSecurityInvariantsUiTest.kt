package io.github.lionelsy.zoteroreader.ui.detail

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
import java.util.Base64

/**
 * Device regression guard for the note reader's WebView security invariants.
 *
 * The sanitizer and subresource gate are covered on the JVM; this test asserts the real
 * [WebSettings] applied by [NoteWebView] so a future edit cannot quietly re-enable scripting,
 * network loads, file/content access, storage, mixed content or cookies. It renders a local-only
 * image through a fake service and never touches the network.
 */
@RunWith(AndroidJUnit4::class)
class NoteWebViewSecurityInvariantsUiTest {

    @get:Rule
    val composeRule = createAndroidComposeRule<ComponentActivity>()

    @Suppress("DEPRECATION")
    @Test
    fun noteWebViewKeepsHardenedScriptNetworkFileStorageAndCookieSettings() {
        val onePixelPng = Base64.getDecoder().decode(
            "iVBORw0KGgoAAAANSUhEUgAAAAEAAAABCAYAAAAfFcSJAAAADUlEQVR42mP8z8BQDwAEhQGAhKmMIQAAAABJRU5ErkJggg=="
        )
        val fakeService = object : NoteImageLocalService {
            override suspend fun resolve(keys: Collection<String>): Map<String, NoteImageLocalResult> =
                keys.associateWith { key ->
                    NoteImageLocalResult.Available(
                        attachmentKey = key,
                        source = NoteImageLocalSource.DIRECT_MIRROR,
                        mimeType = NoteImageMime.PNG,
                        bytes = onePixelPng,
                        width = 1,
                        height = 1
                    )
                }

            override suspend fun resolveOne(key: String): NoteImageLocalResult =
                resolve(listOf(key)).getValue(key)
        }
        val html = """
            <p>Hardened note body.</p>
            <img alt="local" width="10" height="20" data-attachment-key="ABCD1234" src="data:image/png;base64,AA">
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

        composeRule.runOnIdle {
            val views = webViews()
            assertEquals("expected exactly one NoteWebView", 1, views.size)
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
