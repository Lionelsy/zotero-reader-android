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
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import java.io.IOException
import java.util.concurrent.TimeUnit

/**
 * H2-02 red-existing: the OAuth callback and token refresh commit paths must not report success
 * or leave a new access token paired with the old refresh token when the new refresh token cannot
 * be stored.
 *
 * Every symbol used here exists at the baseline commit, so this file compiles against the
 * baseline and fails at run time (2 runtime-red methods, 0 GREEN_GUARD).
 */
class OAuthCommitHalfWriteBaselineTest {

    private val strings = ResourceFileAppStrings()

    private lateinit var server: MockWebServer
    private lateinit var fake: PersistentFakeSecretStore
    private lateinit var prefs: AppPreferences
    private var currentTimeMs: Long = 1_700_000_000_000L

    @Before
    fun setUp() {
        server = MockWebServer()
        server.start()
        fake = PersistentFakeSecretStore(strings)
        prefs = AppPreferences.createForTesting(secretStore = fake, strings = strings)
    }

    @After
    fun tearDown() {
        server.shutdown()
    }

    private fun newManager(): OneDriveAuthManager = OneDriveAuthManager(
        prefs = prefs,
        okHttpClient = OkHttpClient.Builder()
            .connectTimeout(5, TimeUnit.SECONDS)
            .readTimeout(5, TimeUnit.SECONDS)
            .build(),
        tokenEndpoint = server.url("/consumers/oauth2/v2.0/token").toString(),
        graphMeEndpoint = server.url("/v1.0/me").toString(),
        strings = strings
    ).apply { clock = { currentTimeMs } }

    private fun seedOldSession(expiresAtMillis: Long) {
        prefs.oneDriveClientId = "client-a"
        prefs.oneDriveAccessToken = "old-access"
        prefs.oneDriveRefreshToken = "old-refresh"
        prefs.oneDriveTokenExpiresAt = expiresAtMillis
        prefs.oneDriveAccountDisplayName = "Old User"
        prefs.oneDriveAccountEmail = "old@example.com"
        prefs.oneDriveScopeStatus = OneDriveScopeStatus.VERIFIED_READ_ONLY
    }

    /** Fails only the write of the new refresh token, with a transient I/O error. */
    private fun failOnlyNewRefreshWrite() {
        fake.writeFailure = { key, value ->
            if (key == AppPreferences.SECRET_ONEDRIVE_REFRESH_TOKEN && value == "new-refresh") {
                IOException("write busy")
            } else {
                null
            }
        }
    }

    private fun tokenResponse(accessToken: String, refreshToken: String): MockResponse =
        MockResponse().setResponseCode(200).setBody(
            "{\"token_type\":\"Bearer\",\"expires_in\":3600,\"access_token\":\"$accessToken\"," +
                "\"refresh_token\":\"$refreshToken\",\"scope\":\"Files.Read User.Read offline_access\"}"
        )

    private fun profileResponse(displayName: String, email: String): MockResponse =
        MockResponse().setResponseCode(200).setBody(
            "{\"displayName\":\"$displayName\",\"mail\":\"$email\"}"
        )

    @Test
    fun callbackTransientRefreshWriteFailure_mustNotReportSuccessOrMixStoredSession() = runBlocking {
        seedOldSession(expiresAtMillis = currentTimeMs + TimeUnit.HOURS.toMillis(1))
        val manager = newManager()
        manager.buildAuthorizeUrl("client-a").getOrThrow()
        val state = prefs.oneDriveOAuthState!!
        failOnlyNewRefreshWrite()
        server.enqueue(tokenResponse("new-access", "new-refresh"))
        server.enqueue(profileResponse("New User", "new@example.com"))

        val result = manager.handleAuthCallbackUrl("zoterood://oauth/callback?code=new-code&state=$state")

        assertTrue(
            "The sign-in must fail when the new refresh token cannot be stored: $result",
            result.isFailure
        )
        val restarted = AppPreferences.createForTesting(secretStore = fake, strings = strings)
        assertEquals("old-access", restarted.oneDriveAccessToken)
        assertEquals("old-refresh", restarted.oneDriveRefreshToken)
    }

    @Test
    fun refreshTransientRefreshTokenWriteFailure_mustNotReportSuccessOrMixTokens() = runBlocking {
        seedOldSession(expiresAtMillis = currentTimeMs - 1_000L)
        val manager = newManager()
        failOnlyNewRefreshWrite()
        server.enqueue(tokenResponse("new-access", "new-refresh"))

        val result = manager.forceRefreshAccessToken()

        assertTrue(
            "The refresh must fail when the new refresh token cannot be stored: $result",
            result.isFailure
        )
        val restarted = AppPreferences.createForTesting(secretStore = fake, strings = strings)
        assertEquals("old-access", restarted.oneDriveAccessToken)
        assertEquals("old-refresh", restarted.oneDriveRefreshToken)
    }
}
