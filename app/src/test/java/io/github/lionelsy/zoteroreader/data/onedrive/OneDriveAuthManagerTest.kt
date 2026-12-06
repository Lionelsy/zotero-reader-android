package io.github.lionelsy.zoteroreader.data.onedrive

import io.github.lionelsy.zoteroreader.R
import io.github.lionelsy.zoteroreader.ResourceFileAppStrings
import io.github.lionelsy.zoteroreader.data.prefs.AppPreferences
import io.github.lionelsy.zoteroreader.domain.OAuthConstants
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.runBlocking
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.OkHttpClient
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import java.net.URLDecoder
import java.util.concurrent.TimeUnit

class OneDriveAuthManagerTest {

    private val strings = ResourceFileAppStrings()

    private lateinit var server: MockWebServer
    private lateinit var prefs: AppPreferences
    private lateinit var authManager: OneDriveAuthManager
    private var currentTimeMs: Long = 1_700_000_000_000L

    @Before
    fun setUp() {
        server = MockWebServer()
        server.start()
        prefs = AppPreferences.createForTesting(strings = strings)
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
    fun pkceHelper_matchesRfc7636S256Vector() {
        // RFC 7636 Appendix B test vector
        val verifier = "dBjftJeZ4CVP-mB92K27uhbUJU1p1r_wW1gFWFOEjXk"
        val expectedChallenge = "E9Melhoa2OwvFrEMTJguCHaoeK1t8URWbuGJSstw-cM"
        assertEquals(expectedChallenge, PkceHelper.computeCodeChallengeS256(verifier))
    }

    @Test
    fun buildAuthorizeUrl_usesConsumersTenantReadOnlyScopesPkceS256AndStoresSecrets() {
        val urlResult = authManager.buildAuthorizeUrl("11111111-2222-3333-4444-555555555555")
        assertTrue(urlResult.isSuccess)
        val parsed = urlResult.getOrThrow().toHttpUrl()

        assertEquals("login.microsoftonline.com", parsed.host)
        assertEquals("/consumers/oauth2/v2.0/authorize", parsed.encodedPath)
        assertEquals("11111111-2222-3333-4444-555555555555", parsed.queryParameter("client_id"))
        assertEquals("code", parsed.queryParameter("response_type"))
        assertEquals(OAuthConstants.REDIRECT_URI, parsed.queryParameter("redirect_uri"))
        assertEquals(OAuthConstants.SCOPES, parsed.queryParameter("scope"))
        assertEquals("S256", parsed.queryParameter("code_challenge_method"))

        val storedVerifier = prefs.oneDrivePkceCodeVerifier
        val storedState = prefs.oneDriveOAuthState
        assertNotNull(storedVerifier)
        assertNotNull(storedState)
        assertEquals(storedState, parsed.queryParameter("state"))
        assertEquals(
            PkceHelper.computeCodeChallengeS256(storedVerifier!!),
            parsed.queryParameter("code_challenge")
        )
    }

    @Test
    fun handleAuthCallback_rejectsMismatchedCsrfState_andPreservesActivePkceSession() = runBlocking {
        authManager.buildAuthorizeUrl("client-123").getOrThrow()
        val expectedState = prefs.oneDriveOAuthState
        val expectedVerifier = prefs.oneDrivePkceCodeVerifier

        // Forged callback with wrong state must NOT wipe the active PKCE session (prevents local app DoS).
        val tampered = authManager.handleAuthCallbackUrl(
            "zoterood://oauth/callback?code=auth-code-1&state=tampered-state"
        )
        assertTrue(tampered.isFailure)
        assertEquals(0, server.requestCount)
        assertEquals(expectedState, prefs.oneDriveOAuthState)
        assertEquals(expectedVerifier, prefs.oneDrivePkceCodeVerifier)

        // Forged error callback without matching state must NOT wipe PKCE state or echo attacker text.
        val forgedError = authManager.handleAuthCallbackUrl(
            "zoterood://oauth/callback?error=access_denied&error_description=ATTACKER_PHISHING_TEXT"
        )
        assertTrue(forgedError.isFailure)
        assertFalse(forgedError.exceptionOrNull()?.message.orEmpty().contains("ATTACKER_PHISHING_TEXT"))
        assertEquals(expectedState, prefs.oneDriveOAuthState)
        assertEquals(expectedVerifier, prefs.oneDrivePkceCodeVerifier)

        // Genuine error callback WITH matching state consumes PKCE state and uses a safe static message.
        val genuineError = authManager.handleAuthCallbackUrl(
            "zoterood://oauth/callback?error=access_denied&error_description=RAW_DESC&state=$expectedState"
        )
        assertTrue(genuineError.isFailure)
        assertFalse(genuineError.exceptionOrNull()?.message.orEmpty().contains("RAW_DESC"))
        assertNull(prefs.oneDriveOAuthState)
        assertNull(prefs.oneDrivePkceCodeVerifier)
    }

    @Test
    fun handleAuthCallback_exchangesCodeWithPkceVerifier_andFetchesGraphProfile() = runBlocking {
        authManager.buildAuthorizeUrl("client-abc").getOrThrow()
        val expectedState = prefs.oneDriveOAuthState!!
        val expectedVerifier = prefs.oneDrivePkceCodeVerifier!!

        server.enqueue(
            MockResponse()
                .setResponseCode(200)
                .setBody(
                    """
                    {
                      "token_type": "Bearer",
                      "expires_in": 3600,
                      "access_token": "acc-token-1",
                      "refresh_token": "ref-token-1"
                    }
                    """.trimIndent()
                )
        )
        server.enqueue(
            MockResponse()
                .setResponseCode(200)
                .setBody(
                    """
                    {
                      "displayName": "Ada Lovelace",
                      "userPrincipalName": "ada@outlook.com"
                    }
                    """.trimIndent()
                )
        )

        val result = authManager.handleAuthCallbackUrl(
            "zoterood://oauth/callback?code=code-xyz&state=$expectedState"
        )
        assertTrue("Expected auth callback success, got: ${result.exceptionOrNull()}", result.isSuccess)

        val account = result.getOrThrow()
        assertTrue(account.isSignedIn)
        assertEquals("Ada Lovelace", account.displayName)
        assertEquals("ada@outlook.com", account.email)
        assertEquals("acc-token-1", prefs.oneDriveAccessToken)
        assertEquals("ref-token-1", prefs.oneDriveRefreshToken)
        assertNull(prefs.oneDrivePkceCodeVerifier)
        assertNull(prefs.oneDriveOAuthState)

        val tokenReq = server.takeRequest(5, TimeUnit.SECONDS)!!
        val tokenBody = tokenReq.body.readUtf8()
        assertTrue(tokenBody.contains("grant_type=authorization_code"))
        assertTrue(tokenBody.contains("code=code-xyz"))
        assertTrue(tokenBody.contains("code_verifier=$expectedVerifier"))
        assertTrue(tokenBody.contains("client_id=client-abc"))
    }

    @Test
    fun getValidAccessToken_refreshesSingleFlightWithinTwoMinuteBuffer() = runBlocking {
        prefs.oneDriveClientId = "client-abc"
        prefs.oneDriveAccessToken = "expiring-token"
        prefs.oneDriveRefreshToken = "refresh-1"
        // Expires in 60 seconds (< 2-minute buffer) -> must refresh.
        prefs.oneDriveTokenExpiresAt = currentTimeMs + 60_000L

        server.enqueue(
            MockResponse()
                .setResponseCode(200)
                .setBodyDelay(150, TimeUnit.MILLISECONDS)
                .setBody(
                    """
                    {
                      "token_type": "Bearer",
                      "expires_in": 3600,
                      "access_token": "fresh-token-2",
                      "refresh_token": "refresh-2"
                    }
                    """.trimIndent()
                )
        )

        val results = (1..5).map {
            async { authManager.getValidAccessToken() }
        }.awaitAll()

        results.forEach { res ->
            assertTrue(res.isSuccess)
            assertEquals("fresh-token-2", res.getOrThrow())
        }
        assertEquals("Single-flight mutex must issue exactly one refresh request", 1, server.requestCount)
        assertEquals("refresh-2", prefs.oneDriveRefreshToken)
    }

    @Test
    fun getValidAccessToken_clearsSessionAndPromptsReauthOnInvalidGrant() = runBlocking {
        prefs.oneDriveClientId = "client-abc"
        prefs.oneDriveAccessToken = "expired-token"
        prefs.oneDriveRefreshToken = "revoked-refresh"
        prefs.oneDriveTokenExpiresAt = currentTimeMs - 1_000L

        server.enqueue(
            MockResponse()
                .setResponseCode(400)
                .setBody("""{"error":"invalid_grant","error_description":"AADSTS70000: token revoked"}""")
        )

        val result = authManager.getValidAccessToken()
        assertTrue(result.isFailure)
        val err = result.exceptionOrNull() as? OneDriveAuthException
        assertNotNull(err)
        assertEquals("invalid_grant", err!!.oauthError)
        assertTrue(err.requiresReauth)

        assertNull(prefs.oneDriveAccessToken)
        assertNull(prefs.oneDriveRefreshToken)
        assertFalse(authManager.accountState.value.isSignedIn)
    }

    @Test
    fun buildAuthorizeUrl_requestsOnlyDocumentedScopes_withoutLogin_andNoPromptByDefault() {
        assertEquals("Files.Read User.Read offline_access", OAuthConstants.SCOPES)

        val parsed = authManager.buildAuthorizeUrl("client-scope-audit").getOrThrow().toHttpUrl()
        val scopes = parsed.queryParameter("scope")!!.split(' ')
        assertEquals(3, scopes.size)
        assertEquals(listOf("Files.Read", "User.Read", "offline_access"), scopes)
        assertFalse("'login' is prompt=login, not a scope", scopes.contains("login"))

        // First sign-in must not force an account picker or a consent screen.
        assertNull(parsed.queryParameter("prompt"))
        assertEquals("code", parsed.queryParameter("response_type"))
        assertEquals(OAuthConstants.REDIRECT_URI, parsed.queryParameter("redirect_uri"))
        assertEquals("S256", parsed.queryParameter("code_challenge_method"))
    }

    @Test
    fun buildAuthorizeUrl_withSelectAccountPrompt_setsPromptOnlyWhenAsked() {
        val reauthorize = authManager.buildAuthorizeUrl(
            "client-scope-reauth",
            prompt = OneDriveAuthManager.PROMPT_SELECT_ACCOUNT
        ).getOrThrow().toHttpUrl()
        assertEquals("select_account", reauthorize.queryParameter("prompt"))

        val fresh = authManager.buildAuthorizeUrl("client-scope-fresh").getOrThrow().toHttpUrl()
        assertNull(fresh.queryParameter("prompt"))
    }

    @Test
    fun tokenRequests_sendTheSameScopeSetOnExchangeAndRefresh() = runBlocking {
        authManager.buildAuthorizeUrl("client-scope-token").getOrThrow()
        val state = prefs.oneDriveOAuthState!!
        server.enqueue(
            MockResponse().setResponseCode(200).setBody(
                """{"token_type":"Bearer","expires_in":3600,"access_token":"scope-acc","refresh_token":"scope-ref","scope":"Files.Read User.Read offline_access"}"""
            )
        )
        server.enqueue(MockResponse().setResponseCode(200).setBody("""{"displayName":"Scope"}"""))
        assertTrue(authManager.handleAuthCallbackUrl("zoterood://oauth/callback?code=c&state=$state").isSuccess)

        val exchangeBody = URLDecoder.decode(
            server.takeRequest(5, TimeUnit.SECONDS)!!.body.readUtf8(),
            "UTF-8"
        )
        // Drain the /me profile request so the next takeRequest returns the refresh call.
        server.takeRequest(5, TimeUnit.SECONDS)
        assertTrue(exchangeBody.contains("grant_type=authorization_code"))
        assertTrue(exchangeBody.contains("scope=Files.Read User.Read offline_access"))

        // Force a refresh and verify the scope set is identical (a subset of the original grant).
        prefs.oneDriveTokenExpiresAt = 0L
        server.enqueue(
            MockResponse().setResponseCode(200).setBody(
                """{"token_type":"Bearer","expires_in":3600,"access_token":"scope-acc-2","refresh_token":"scope-ref-2","scope":"Files.Read User.Read offline_access"}"""
            )
        )
        assertTrue(authManager.forceRefreshAccessToken().isSuccess)

        val refreshBody = URLDecoder.decode(
            server.takeRequest(5, TimeUnit.SECONDS)!!.body.readUtf8(),
            "UTF-8"
        )
        assertTrue(refreshBody.contains("grant_type=refresh_token"))
        assertTrue(refreshBody.contains("scope=Files.Read User.Read offline_access"))
        assertFalse(refreshBody.contains("login"))
    }
}
