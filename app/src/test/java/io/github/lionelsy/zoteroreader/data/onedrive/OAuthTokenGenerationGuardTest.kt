package io.github.lionelsy.zoteroreader.data.onedrive

import io.github.lionelsy.zoteroreader.ResourceFileAppStrings
import io.github.lionelsy.zoteroreader.data.prefs.AppPreferences
import io.github.lionelsy.zoteroreader.data.prefs.OneDriveScopeStatus
import io.github.lionelsy.zoteroreader.data.prefs.PersistentFakeSecretStore
import kotlinx.coroutines.runBlocking
import okhttp3.OkHttpClient
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import java.util.concurrent.TimeUnit

/**
 * P2-13 compile-red test (red-newapi): references the frozen design's internal refresh-commit seam
 * (`beforeRefreshCommitForTest`, `commitTokensForTest`), which does not exist on the baseline.
 *
 * The seam forces the interleaving "a refresh success is already on its way to commit when a newer
 * token commit lands"; it is always reset in a finally block.
 */
class OAuthTokenGenerationGuardTest {

    private val strings = ResourceFileAppStrings()

    private lateinit var server: MockWebServer
    private lateinit var prefs: AppPreferences
    private lateinit var authManager: OneDriveAuthManager
    private var currentTimeMs: Long = 1_700_000_000_000L

    @Before
    fun setUp() {
        server = MockWebServer()
        server.start()
        prefs = AppPreferences.createForTesting(
            secretStore = PersistentFakeSecretStore(strings),
            strings = strings
        )
        authManager = OneDriveAuthManager(
            prefs = prefs,
            okHttpClient = OkHttpClient.Builder()
                .connectTimeout(5, TimeUnit.SECONDS)
                .readTimeout(5, TimeUnit.SECONDS)
                .build(),
            tokenEndpoint = server.url("/consumers/oauth2/v2.0/token").toString(),
            graphMeEndpoint = server.url("/v1.0/me").toString(),
            strings = strings
        ).apply {
            clock = { currentTimeMs }
        }
    }

    @After
    fun tearDown() {
        server.shutdown()
    }

    @Test
    fun refreshSuccessCannotOverwriteTokensCommittedAfterItsSnapshot() = runBlocking {
        authManager.buildAuthorizeUrl("client-a").getOrThrow()
        val state = prefs.oneDriveOAuthState!!
        server.enqueue(
            MockResponse().setResponseCode(200).setBody(
                """{"token_type":"Bearer","expires_in":3600,"access_token":"old-access","refresh_token":"old-refresh","scope":"Files.Read User.Read offline_access"}"""
            )
        )
        server.enqueue(
            MockResponse().setResponseCode(200).setBody(
                """{"displayName":"Old User","mail":"old@example.com"}"""
            )
        )
        val signIn = authManager.handleAuthCallbackUrl(
            "zoterood://oauth/callback?code=code-old&state=$state"
        )
        assertTrue("Expected sign-in to succeed: ${signIn.exceptionOrNull()}", signIn.isSuccess)

        // Move past the access token expiry so forceRefreshAccessToken really refreshes.
        currentTimeMs += 2L * 60L * 60L * 1000L
        val futureExpiresAt = currentTimeMs + 3_600_000L
        server.enqueue(
            MockResponse().setResponseCode(200).setBody(
                """{"token_type":"Bearer","expires_in":3600,"access_token":"stale-refreshed-access","refresh_token":"stale-refreshed-refresh","scope":"Files.Read User.Read offline_access"}"""
            )
        )

        val result = try {
            authManager.beforeRefreshCommitForTest = {
                authManager.commitTokensForTest(
                    "client-a",
                    "new-access",
                    "new-refresh",
                    futureExpiresAt,
                    OneDriveScopeStatus.VERIFIED_READ_ONLY,
                    "new@example.com",
                    "New User"
                )
            }
            authManager.forceRefreshAccessToken()
        } finally {
            authManager.beforeRefreshCommitForTest = null
        }

        assertTrue("Expected the stale refresh commit to be discarded: $result", result.isFailure)
        val err = result.exceptionOrNull() as? OneDriveAuthException
        assertNotNull("Expected OneDriveAuthException: ${result.exceptionOrNull()}", err)
        assertEquals("session_invalidated", err!!.oauthError)
        assertTrue(err.requiresReauth)

        assertEquals(
            "a stale refresh success must not overwrite the newer access token",
            "new-access",
            prefs.oneDriveAccessToken
        )
        assertEquals("new-refresh", prefs.oneDriveRefreshToken)
        assertEquals(futureExpiresAt, prefs.oneDriveTokenExpiresAt)
        assertEquals("new@example.com", prefs.oneDriveAccountEmail)
        assertEquals("New User", prefs.oneDriveAccountDisplayName)
        assertEquals(OneDriveScopeStatus.VERIFIED_READ_ONLY, prefs.oneDriveScopeStatus)
        assertTrue(prefs.settingsFlow.value.hasOneDriveToken)

        val stateAfter = authManager.accountState.value
        assertTrue(stateAfter.isSignedIn)
        assertEquals("new@example.com", stateAfter.email)
        assertEquals("New User", stateAfter.displayName)
        assertEquals(futureExpiresAt, stateAfter.expiresAtMillis)
    }
}
