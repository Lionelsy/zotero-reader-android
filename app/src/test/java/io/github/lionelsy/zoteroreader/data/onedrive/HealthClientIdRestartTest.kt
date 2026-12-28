package io.github.lionelsy.zoteroreader.data.onedrive

import io.github.lionelsy.zoteroreader.ResourceFileAppStrings
import io.github.lionelsy.zoteroreader.data.backup.ConfigBackupManager
import io.github.lionelsy.zoteroreader.data.prefs.AppPreferences
import io.github.lionelsy.zoteroreader.domain.OAuthCallbackRejection
import kotlinx.coroutines.runBlocking
import okhttp3.OkHttpClient
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

/**
 * H2-01 red-existing behaviour tests (probe `healthClientIdRestart`): after the OneDrive Client ID
 * is changed, a restart must never reuse or refresh an old session under the new Azure application,
 * an exported backup must not pair the new ID with the old credentials, and a pending sign-in
 * started under the old ID must not survive the restart.
 *
 * Every symbol used here exists on the baseline, so this file compiles there and compiles into the
 * red-existing tier: the five RED methods fail at run time until the fix, and the four GREEN_GUARD
 * methods pass on the baseline and must stay green after the fix.
 */
class HealthClientIdRestartTest {

    private val strings = ResourceFileAppStrings()

    private lateinit var server: MockWebServer
    private lateinit var prefs: AppPreferences
    private var currentTimeMs: Long = 1_700_000_000_000L

    @Before
    fun setUp() {
        server = MockWebServer()
        server.start()
        prefs = AppPreferences.createForTesting(strings = strings)
    }

    @After
    fun tearDown() {
        server.shutdown()
    }

    private fun manager(): OneDriveAuthManager = OneDriveAuthManager(
        prefs = prefs,
        strings = strings,
        okHttpClient = OkHttpClient(),
        tokenEndpoint = server.url("/test").toString(),
        graphMeEndpoint = server.url("/me").toString()
    ).apply { clock = { currentTimeMs } }

    private fun seedSession(
        clientId: String,
        accessToken: String = "old-access",
        refreshToken: String? = "old-refresh",
        expiresAt: Long = currentTimeMs + 3_600_000L,
        email: String? = "old@example.com",
        displayName: String? = "Old User"
    ) {
        prefs.oneDriveClientId = clientId
        prefs.oneDriveAccessToken = accessToken
        prefs.oneDriveRefreshToken = refreshToken
        prefs.oneDriveTokenExpiresAt = expiresAt
        prefs.oneDriveAccountEmail = email
        prefs.oneDriveAccountDisplayName = displayName
    }

    @Test
    fun healthClientIdRestart() = runBlocking {
        val firstId = "11111111-2222-3333-4444-555555555555"
        val secondId = "22222222-2222-3333-4444-555555555555"
        prefs.oneDriveClientId = firstId
        prefs.oneDriveBasePath = "Zotero/storage"
        prefs.oneDriveAccessToken = "synthetic-access"
        prefs.oneDriveRefreshToken = "synthetic-refresh"
        prefs.oneDriveTokenExpiresAt = currentTimeMs + 3600000
        val original = manager()
        assertTrue(original.getValidAccessToken().isSuccess)
        prefs.oneDriveClientId = secondId
        val exported = ConfigBackupManager.capture(prefs)
        val second = manager()
        val reused = second.getValidAccessToken().getOrNull() == "synthetic-access"
        val mixedBackup = exported.oneDrive?.clientId == secondId &&
            exported.oneDrive?.refreshToken == "synthetic-refresh"
        println("reused=$reused mixedBackup=$mixedBackup requests=${server.requestCount}")
        assertFalse("session mixed after ID change", reused || mixedBackup)
        assertEquals(0, server.requestCount)
    }

    @Test
    fun changedClientIdAfterRestart_doesNotReuseUnexpiredAccessToken() = runBlocking {
        seedSession("client-a")
        manager()
        prefs.oneDriveClientId = "client-b"
        val restarted = manager()
        val result = restarted.getValidAccessToken()
        assertTrue("a changed client id must not reuse the old access token", result.isFailure)
        assertNull(prefs.oneDriveAccessToken)
        assertNull(prefs.oneDriveRefreshToken)
        assertNull(prefs.oneDriveAccountEmail)
        assertNull(prefs.oneDriveAccountDisplayName)
        assertFalse(restarted.accountState.value.isSignedIn)
        assertEquals(0, server.requestCount)
    }

    @Test
    fun changedClientIdAfterRestart_expiredTokenNeverRefreshesUnderNewId() = runBlocking {
        seedSession(
            clientId = "client-a",
            expiresAt = currentTimeMs - 60_000L,
            email = null,
            displayName = null
        )
        manager()
        prefs.oneDriveClientId = "client-b"
        val restarted = manager()
        server.enqueue(
            MockResponse()
                .setResponseCode(200)
                .setBody(
                    """
                    {
                      "token_type": "Bearer",
                      "expires_in": 3600,
                      "access_token": "refreshed-access",
                      "refresh_token": "refreshed-refresh"
                    }
                    """.trimIndent()
                )
        )
        val result = restarted.getValidAccessToken()
        assertTrue("an expired token must not refresh under the changed client id", result.isFailure)
        assertEquals(0, server.requestCount)
        assertNull(prefs.oneDriveAccessToken)
        assertNull(prefs.oneDriveRefreshToken)
    }

    @Test
    fun changedClientIdBeforeBackupExport_omitsMixedSessionCredentials() {
        seedSession("client-a")
        manager()
        prefs.oneDriveClientId = "client-b"
        val exported = ConfigBackupManager.capture(prefs)
        assertEquals("client-b", exported.oneDrive?.clientId)
        assertNull(exported.oneDrive?.refreshToken)
        assertNull(exported.oneDrive?.accountEmail)
        assertNull(exported.oneDrive?.accountDisplayName)
    }

    @Test
    fun pendingAuthorizationStartedUnderOldId_isRejectedAfterRestart() = runBlocking {
        manager().buildAuthorizeUrl("client-a").getOrThrow()
        val pendingState = prefs.oneDriveOAuthState!!
        prefs.oneDriveClientId = "client-b"
        val restarted = manager()
        val callbackUrl = "zoterood://oauth/callback?code=stale-code&state=$pendingState"
        assertNull(prefs.oneDriveOAuthState)
        assertNull(prefs.oneDrivePkceCodeVerifier)
        assertFalse(restarted.hasActiveOAuthSession())
        assertEquals(OAuthCallbackRejection.NO_SESSION, restarted.classifyPendingOAuthCallbackUrl(callbackUrl))
        val callback = restarted.handleAuthCallbackUrl(callbackUrl)
        assertTrue(callback.isFailure)
        assertEquals(0, server.requestCount)
    }

    @Test
    fun sameClientIdDifferentCaseOrWhitespace_restartKeepsSession() = runBlocking {
        seedSession("client-alpha")
        manager()
        prefs.oneDriveClientId = "  CLIENT-Alpha  "
        val restarted = manager()
        val result = restarted.getValidAccessToken()
        assertEquals("old-access", result.getOrThrow())
        assertEquals("old@example.com", prefs.oneDriveAccountEmail)
        assertEquals(0, server.requestCount)
    }

    @Test
    fun legacySessionWithoutIssuedRecord_sameConfigRestartKeepsSession() = runBlocking {
        seedSession("client-a")
        val first = manager()
        assertEquals("old-access", first.getValidAccessToken().getOrThrow())
        val second = manager()
        val result = second.getValidAccessToken()
        assertEquals("old-access", result.getOrThrow())
        assertEquals("old@example.com", prefs.oneDriveAccountEmail)
        assertEquals(0, server.requestCount)
        assertTrue(second.accountState.value.isSignedIn)
    }

    @Test
    fun legacyPendingAuthorizationSameConfigRestartRemainsValid() {
        val first = manager()
        first.buildAuthorizeUrl("client-a").getOrThrow()
        val pendingState = prefs.oneDriveOAuthState!!
        val pendingVerifier = prefs.oneDrivePkceCodeVerifier!!
        val second = manager()
        val callbackUrl = "zoterood://oauth/callback?code=resume-code&state=$pendingState"
        assertTrue(second.hasActiveOAuthSession())
        assertNull(second.classifyPendingOAuthCallbackUrl(callbackUrl))
        assertEquals(pendingState, prefs.oneDriveOAuthState)
        assertEquals(pendingVerifier, prefs.oneDrivePkceCodeVerifier)
        assertEquals(0, server.requestCount)
    }

    @Test
    fun exportWithoutIssuedRecord_keepsLegacyRefreshToken() {
        prefs.oneDriveClientId = "client-a"
        prefs.oneDriveAccessToken = "legacy-access"
        prefs.oneDriveRefreshToken = "legacy-refresh"
        prefs.oneDriveAccountEmail = "legacy@example.com"
        prefs.oneDriveAccountDisplayName = "Legacy User"
        val exported = ConfigBackupManager.capture(prefs)
        assertEquals("client-a", exported.oneDrive?.clientId)
        assertEquals("legacy-refresh", exported.oneDrive?.refreshToken)
        assertEquals("legacy@example.com", exported.oneDrive?.accountEmail)
        assertEquals("Legacy User", exported.oneDrive?.accountDisplayName)
    }
}
