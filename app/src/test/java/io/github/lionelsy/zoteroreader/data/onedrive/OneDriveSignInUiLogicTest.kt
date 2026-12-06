package io.github.lionelsy.zoteroreader.data.onedrive

import io.github.lionelsy.zoteroreader.ResourceFileAppStrings
import io.github.lionelsy.zoteroreader.domain.OAuthCallbackRejection
import io.github.lionelsy.zoteroreader.hasRecentOneDriveSignInAttempt
import io.github.lionelsy.zoteroreader.shouldReturnToAppOnRejectedCallback
import io.github.lionelsy.zoteroreader.ui.MainViewModel
import io.github.lionelsy.zoteroreader.ui.OAuthBrowserLauncher
import io.github.lionelsy.zoteroreader.userMessageForOAuthCallbackRejection
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Pure JVM logic behind OneDrive sign-in browser selection and callback rejection messaging.
 * No PackageManager / Context is touched, so this runs on the plain JVM unit-test source set.
 */
class OneDriveSignInUiLogicTest {

    private val strings = ResourceFileAppStrings()

    @Test
    fun candidateLists_includeVivoPackages_putEdgeFirst_andStayDisjoint() {
        val trusted = OAuthBrowserLauncher.TRUSTED_CUSTOM_TABS_BROWSERS
        assertEquals("com.microsoft.emmx", trusted.first())
        listOf(
            "com.android.chrome",
            "com.chrome.beta",
            "com.chrome.dev",
            "com.microsoft.emmx",
            "org.mozilla.firefox",
            "com.brave.browser",
            "com.sec.android.app.sbrowser",
            "com.opera.browser"
        ).forEach { pkg ->
            assertTrue("Trusted list must keep $pkg", pkg in trusted)
        }
        assertEquals("Trusted list must not contain duplicates", trusted.size, trusted.distinct().size)

        val oem = OAuthBrowserLauncher.OEM_KNOWN_BROWSERS
        assertTrue(oem.containsKey("com.vivo.browser"))
        assertTrue(oem.containsKey("com.bbk.browser"))
        assertTrue(
            "OEM browsers must never be promoted above trusted browsers",
            trusted.none { it in oem.keys }
        )
    }

    @Test
    fun rankAuthorizeBrowsers_prefersTrustedCustomTabBrowserOverDefaultVivoBrowser() {
        val choice = OAuthBrowserLauncher.rankAuthorizeBrowsers(
            defaultBrowserPackage = "com.vivo.browser",
            supportsCustomTabs = { it == "com.microsoft.emmx" || it == "com.vivo.browser" }
        )
        assertNotNull(choice)
        assertEquals("com.microsoft.emmx", choice!!.packageName)
        assertTrue(choice.asCustomTab)
    }

    @Test
    fun rankAuthorizeBrowsers_usesDefaultVivoAsCustomTab_whenNoTrustedBrowserInstalled() {
        val choice = OAuthBrowserLauncher.rankAuthorizeBrowsers(
            defaultBrowserPackage = "com.vivo.browser",
            supportsCustomTabs = { it == "com.vivo.browser" }
        )
        assertNotNull(choice)
        assertEquals("com.vivo.browser", choice!!.packageName)
        assertTrue(choice.asCustomTab)
    }

    @Test
    fun rankAuthorizeBrowsers_fallsBackToPlainView_whenDefaultBrowserLacksCustomTabs() {
        val choice = OAuthBrowserLauncher.rankAuthorizeBrowsers(
            defaultBrowserPackage = "com.vivo.browser",
            supportsCustomTabs = { false }
        )
        assertNotNull(choice)
        assertEquals("com.vivo.browser", choice!!.packageName)
        assertFalse(choice.asCustomTab)
    }

    @Test
    fun rankAuthorizeBrowsers_skipsUninstalledTrustedEntriesInOrder() {
        val choice = OAuthBrowserLauncher.rankAuthorizeBrowsers(
            defaultBrowserPackage = "com.vivo.browser",
            supportsCustomTabs = { it == "org.mozilla.firefox" }
        )
        assertNotNull(choice)
        assertEquals("org.mozilla.firefox", choice!!.packageName)
        assertTrue(choice.asCustomTab)
    }

    @Test
    fun rankAuthorizeBrowsers_returnsNull_whenNoDefaultBrowser() {
        assertNull(
            OAuthBrowserLauncher.rankAuthorizeBrowsers(
                defaultBrowserPackage = null,
                supportsCustomTabs = { false }
            )
        )
    }

    @Test
    fun shouldReturnToAppOnRejectedCallback_onlyForMissingOrExpiredSession() {
        assertTrue(shouldReturnToAppOnRejectedCallback(OAuthCallbackRejection.NO_SESSION))
        assertTrue(shouldReturnToAppOnRejectedCallback(OAuthCallbackRejection.EXPIRED))
        assertFalse(shouldReturnToAppOnRejectedCallback(OAuthCallbackRejection.STATE_MISMATCH))
        assertFalse(shouldReturnToAppOnRejectedCallback(OAuthCallbackRejection.NOT_OUR_CALLBACK))
        assertFalse(shouldReturnToAppOnRejectedCallback(null))
    }

    @Test
    fun hasRecentOneDriveSignInAttempt_rejectsForgedIntentsOutsideARealAttempt() {
        val now = 10_000_000L
        val window = 15L * 60L * 1_000L
        assertTrue(hasRecentOneDriveSignInAttempt(now - 1_000L, now, window))
        assertTrue(hasRecentOneDriveSignInAttempt(now - window, now, window))
        assertFalse("Never attempted", hasRecentOneDriveSignInAttempt(0L, now, window))
        assertFalse("Stale attempt", hasRecentOneDriveSignInAttempt(now - window - 1L, now, window))
        assertFalse("Clock moved backwards", hasRecentOneDriveSignInAttempt(now + 1L, now, window))
    }

    @Test
    fun userMessageForOAuthCallbackRejection_isStaticPerRejection() {
        val messages = OAuthCallbackRejection.entries.map {
            userMessageForOAuthCallbackRejection(it, strings)
        }
        messages.forEach { message ->
            assertTrue(message.isNotBlank())
            assertFalse(message.contains("code="))
            assertFalse(message.contains("state="))
        }
        assertEquals(
            "Each rejection reason must have its own explanation",
            messages.size,
            messages.distinct().size
        )
    }

    @Test
    fun oneDriveNotReadyMessage_distinguishesMissingClientIdFromMissingSignIn() {
        val notSignedIn = MainViewModel.oneDriveNotReadyMessage(hasClientId = true, strings = strings)
        val notConfigured = MainViewModel.oneDriveNotReadyMessage(hasClientId = false, strings = strings)
        assertTrue(notSignedIn.contains("OneDrive 登录"))
        assertTrue(notConfigured.contains("OneDrive 应用 ID"))
        assertFalse(notSignedIn == notConfigured)
    }
}
