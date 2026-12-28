package io.github.lionelsy.zoteroreader.data.onedrive

import io.github.lionelsy.zoteroreader.R
import io.github.lionelsy.zoteroreader.ResourceFileAppStrings
import io.github.lionelsy.zoteroreader.data.prefs.AppPreferences
import io.github.lionelsy.zoteroreader.domain.OAuthCallbackRejection
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.runBlocking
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

/**
 * Pasted-callback sign-in channel: the browser stayed on the Microsoft result page and the
 * `zoterood://` hand-back never arrived. Extraction is a pure function; the exchange reuses
 * `handleAuthCallbackUrl` (state + TTL + one-time PKCE consumption) unchanged.
 */
class OneDrivePastedCallbackTest {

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

    private fun enqueueSuccessfulTokenAndProfile() {
        server.enqueue(
            MockResponse().setResponseCode(200).setBody(
                """{"token_type":"Bearer","expires_in":3600,"access_token":"code-paste-acc","refresh_token":"code-paste-ref","scope":"Files.Read User.Read offline_access"}"""
            )
        )
        server.enqueue(
            MockResponse().setResponseCode(200).setBody("""{"displayName":"Paste User","mail":"paste@example.com"}""")
        )
    }

    @Test
    fun extractPastedCallbackUrl_handlesQuotesWhitespaceProseAndRejectsForeignUris() {
        val canonical = "zoterood://oauth/callback?code=M.C5_x&state=abc"
        val positives = listOf(
            canonical,
            "  $canonical  ",
            "\"$canonical\"",
            "<$canonical>",
            "'$canonical'",
            "($canonical)",
            "（$canonical）",
            "登录结果：$canonical，请粘贴"
        )
        positives.forEach { raw ->
            assertEquals("Failed to extract from: $raw", canonical, OneDriveAuthManager.extractPastedCallbackUrl(raw))
        }

        assertEquals(
            "zoterood://oauth/callback?state=abc&code=x",
            OneDriveAuthManager.extractPastedCallbackUrl("zoterood://oauth/callback?state=abc&code=x")
        )
        assertEquals(
            "zoterood://oauth/callback?code=x&state=abc#frag",
            OneDriveAuthManager.extractPastedCallbackUrl("zoterood://oauth/callback?code=x&state=abc#frag")
        )
        assertNotNull(
            OneDriveAuthManager.extractPastedCallbackUrl("ZOTEROOD://OAUTH/CALLBACK?code=x")
        )

        val negatives = listOf(
            "zoteroods://oauth/callback?code=x",
            "zoterood://evil/callback?code=x",
            "zoterood://oauth/callback/extra?code=x",
            "zoterood://oauth/callback/?code=x",
            "zoterood://oauth/callbackX?code=x",
            "https://account.live.com/consent/Update?x=1",
            "",
            "   "
        )
        negatives.forEach { raw ->
            assertNull("Unexpected extraction from: $raw", OneDriveAuthManager.extractPastedCallbackUrl(raw))
        }

        assertNull(
            "Oversized pasted input must be rejected before regex work",
            OneDriveAuthManager.extractPastedCallbackUrl(canonical + "a".repeat(4096))
        )
    }

    @Test
    fun handlePastedCallbackUrl_normalExchange_reusesPkceVerifierAndStoresTokens() = runBlocking {
        authManager.buildAuthorizeUrl("client-paste").getOrThrow()
        val state = prefs.oneDriveOAuthState!!
        val verifier = prefs.oneDrivePkceCodeVerifier!!
        enqueueSuccessfulTokenAndProfile()

        val result = authManager.handlePastedCallbackUrl(
            "  登录完成，请复制：zoterood://oauth/callback?code=code-xyz&state=$state  "
        )
        assertTrue("Expected pasted callback success: ${result.exceptionOrNull()}", result.isSuccess)
        assertTrue(result.getOrThrow().isSignedIn)
        assertEquals("code-paste-acc", prefs.oneDriveAccessToken)
        assertEquals("code-paste-ref", prefs.oneDriveRefreshToken)
        assertNull(prefs.oneDriveOAuthState)
        assertNull(prefs.oneDrivePkceCodeVerifier)
        assertEquals(2, server.requestCount)

        val tokenBody = URLDecoder.decode(
            server.takeRequest(5, TimeUnit.SECONDS)!!.body.readUtf8(),
            "UTF-8"
        )
        assertTrue(tokenBody.contains("grant_type=authorization_code"))
        assertTrue(tokenBody.contains("code=code-xyz"))
        assertTrue(tokenBody.contains("code_verifier=$verifier"))
        assertTrue(tokenBody.contains("client_id=client-paste"))
        assertTrue(tokenBody.contains("scope=Files.Read User.Read offline_access"))
    }

    @Test
    fun handlePastedCallbackUrl_wrongState_rejectsAndPreservesActiveSession() = runBlocking {
        authManager.buildAuthorizeUrl("client-paste-forged").getOrThrow()
        val state = prefs.oneDriveOAuthState!!
        val verifier = prefs.oneDrivePkceCodeVerifier!!
        val createdAt = prefs.oneDriveOAuthStateCreatedAt

        val forged = authManager.handlePastedCallbackUrl(
            "zoterood://oauth/callback?code=attacker-code&state=forged"
        )
        assertTrue(forged.isFailure)
        val err = forged.exceptionOrNull() as? OneDriveAuthException
        assertNotNull(err)
        assertEquals("invalid_state", err!!.oauthError)
        assertEquals(0, server.requestCount)
        assertEquals(state, prefs.oneDriveOAuthState)
        assertEquals(verifier, prefs.oneDrivePkceCodeVerifier)
        assertEquals(createdAt, prefs.oneDriveOAuthStateCreatedAt)

        enqueueSuccessfulTokenAndProfile()
        val correct = authManager.handlePastedCallbackUrl(
            "zoterood://oauth/callback?code=real-code&state=$state"
        )
        assertTrue("Forged paste must not break the real session", correct.isSuccess)
    }

    @Test
    fun handlePastedCallbackUrl_expiredTtl_rejectsAndClearsTransientState() = runBlocking {
        authManager.buildAuthorizeUrl("client-paste-ttl").getOrThrow()
        val state = prefs.oneDriveOAuthState!!
        currentTimeMs += TimeUnit.MINUTES.toMillis(11)

        val result = authManager.handlePastedCallbackUrl(
            "zoterood://oauth/callback?code=late-code&state=$state"
        )
        assertTrue(result.isFailure)
        val err = result.exceptionOrNull() as? OneDriveAuthException
        assertNotNull(err)
        assertEquals("expired_state", err!!.oauthError)
        assertFalse(err.requiresReauth)
        assertEquals(0, server.requestCount)
        assertNull(prefs.oneDriveOAuthState)
        assertNull(prefs.oneDrivePkceCodeVerifier)
        assertEquals(0L, prefs.oneDriveOAuthStateCreatedAt)
    }

    @Test
    fun handlePastedCallbackUrl_noActiveSession_failsWithoutNetwork() = runBlocking {
        val result = authManager.handlePastedCallbackUrl(
            "zoterood://oauth/callback?code=c&state=whatever"
        )
        assertTrue(result.isFailure)
        assertEquals(0, server.requestCount)
        assertEquals(
            OAuthCallbackRejection.NO_SESSION,
            authManager.classifyPendingOAuthCallbackUrl("zoterood://oauth/callback?code=c&state=whatever")
        )
    }

    @Test
    fun handlePastedCallbackUrl_isOneTime_secondPasteFailsWithInvalidState() = runBlocking {
        authManager.buildAuthorizeUrl("client-paste-once").getOrThrow()
        val state = prefs.oneDriveOAuthState!!
        enqueueSuccessfulTokenAndProfile()
        val callbackUrl = "zoterood://oauth/callback?code=once-code&state=$state"

        assertTrue(authManager.handlePastedCallbackUrl(callbackUrl).isSuccess)
        val second = authManager.handlePastedCallbackUrl(callbackUrl)
        assertTrue(second.isFailure)
        assertEquals(
            "invalid_state",
            (second.exceptionOrNull() as? OneDriveAuthException)?.oauthError
        )
        assertEquals(2, server.requestCount)
    }

    @Test
    fun handlePastedCallbackUrl_concurrentDuplicatePastes_exchangeExactlyOnce() = runBlocking {
        authManager.buildAuthorizeUrl("client-paste-race").getOrThrow()
        val state = prefs.oneDriveOAuthState!!

        server.enqueue(
            MockResponse()
                .setResponseCode(200)
                .setBodyDelay(80, TimeUnit.MILLISECONDS)
                .setBody(
                    """{"token_type":"Bearer","expires_in":3600,"access_token":"paste-once-acc","refresh_token":"paste-once-ref","scope":"Files.Read User.Read offline_access"}"""
                )
        )
        server.enqueue(
            MockResponse().setResponseCode(200).setBody("""{"displayName":"Paste Race"}""")
        )

        val pasted = "zoterood://oauth/callback?code=same-paste&state=$state"
        val results = (1..8).map {
            async(Dispatchers.Default) { authManager.handlePastedCallbackUrl(pasted) }
        }.awaitAll()

        assertEquals(1, results.count { it.isSuccess })
        assertEquals(7, results.count { it.isFailure })
        results.filter { it.isFailure }.forEach { failed ->
            assertEquals(
                "invalid_state",
                (failed.exceptionOrNull() as? OneDriveAuthException)?.oauthError
            )
        }
        // The pasted channel must reuse the same single-flight one-time PKCE consumption:
        // exactly one /token call and one /me call, never a duplicate exchange.
        assertEquals(2, server.requestCount)
        assertNull(prefs.oneDriveOAuthState)
        assertNull(prefs.oneDrivePkceCodeVerifier)
    }

    @Test
    fun handlePastedCallbackUrl_afterClientIdChange_rejectsCallbackFromPreviousApplication() = runBlocking {
        authManager.buildAuthorizeUrl("client-paste-old").getOrThrow()
        val oldState = prefs.oneDriveOAuthState!!
        assertNotNull(prefs.oneDrivePkceCodeVerifier)

        // Settings save switches the Azure application after the authorize URL was handed out.
        prefs.oneDriveClientId = "client-paste-new"

        val result = authManager.handlePastedCallbackUrl(
            "登录已完成，请粘贴：zoterood://oauth/callback?code=old-app-code&state=$oldState"
        )
        assertTrue(result.isFailure)
        val err = result.exceptionOrNull() as? OneDriveAuthException
        assertNotNull(err)
        assertEquals("client_id_changed", err!!.oauthError)
        assertTrue(err.requiresReauth)
        assertEquals(
            "A pasted callback for the previous application must never reach /token",
            0,
            server.requestCount
        )
        assertNull(prefs.oneDriveOAuthState)
        assertNull(prefs.oneDrivePkceCodeVerifier)
        assertEquals(0L, prefs.oneDriveOAuthStateCreatedAt)
        assertNull(prefs.oneDriveAccessToken)
        assertNull(prefs.oneDriveRefreshToken)
        assertEquals(
            OAuthCallbackRejection.NO_SESSION,
            authManager.classifyPendingOAuthCallbackUrl(
                "zoterood://oauth/callback?code=c&state=$oldState"
            )
        )
    }

    @Test
    fun handlePastedCallbackUrl_failureNeverEchoesCodeOrState() = runBlocking {
        authManager.buildAuthorizeUrl("client-paste-leak").getOrThrow()
        val state = prefs.oneDriveOAuthState!!
        server.enqueue(
            MockResponse().setResponseCode(400)
                .setBody("""{"error":"invalid_grant","error_description":"AADSTS70000: revoked"}""")
        )

        val result = authManager.handlePastedCallbackUrl(
            "zoterood://oauth/callback?code=code-xyz&state=$state"
        )
        assertTrue(result.isFailure)
        val err = result.exceptionOrNull()
        assertNotNull(err)
        assertNull("Token exchange failure must drop its cause", err!!.cause)
        assertFalse(err.message.orEmpty().contains("code-xyz"))
        assertFalse(err.message.orEmpty().contains(state))
        assertFalse(err.toString().contains("code-xyz"))
        assertFalse(err.toString().contains(state))
    }

    @Test
    fun oauthCallbackRejection_classifiesWithoutConsumingActiveSession() = runBlocking {
        assertEquals(
            OAuthCallbackRejection.NO_SESSION,
            authManager.classifyPendingOAuthCallbackUrl("zoterood://oauth/callback?code=c&state=any")
        )

        authManager.buildAuthorizeUrl("client-precheck").getOrThrow()
        val state = prefs.oneDriveOAuthState!!
        val verifier = prefs.oneDrivePkceCodeVerifier!!

        assertEquals(
            OAuthCallbackRejection.STATE_MISMATCH,
            authManager.classifyPendingOAuthCallbackUrl("zoterood://oauth/callback?code=c&state=forged")
        )
        assertEquals(state, prefs.oneDriveOAuthState)
        assertEquals(verifier, prefs.oneDrivePkceCodeVerifier)
        assertEquals(
            OAuthCallbackRejection.NOT_OUR_CALLBACK,
            authManager.classifyPendingOAuthCallbackUrl("zoterood://oauth/callback/extra?code=c&state=$state")
        )
        assertNull(
            authManager.classifyPendingOAuthCallbackUrl("zoterood://oauth/callback?code=c&state=$state")
        )
        assertEquals("Valid classification must not consume the session", state, prefs.oneDriveOAuthState)

        currentTimeMs += TimeUnit.MINUTES.toMillis(11)
        assertEquals(
            OAuthCallbackRejection.EXPIRED,
            authManager.classifyPendingOAuthCallbackUrl("zoterood://oauth/callback?code=c&state=$state")
        )
        assertNull(prefs.oneDriveOAuthState)
        assertNull(prefs.oneDrivePkceCodeVerifier)
        assertEquals(0L, prefs.oneDriveOAuthStateCreatedAt)
    }

    @Test
    fun cancelPendingOAuthSession_clearsPkceStateButKeepsTokens() {
        prefs.oneDriveClientId = "client-cancel"
        prefs.oneDriveAccessToken = "existing-access"
        prefs.oneDriveRefreshToken = "existing-refresh"
        authManager.buildAuthorizeUrl("client-cancel").getOrThrow()
        assertTrue(authManager.hasActiveOAuthSession())

        authManager.cancelPendingOAuthSession()

        assertFalse(authManager.hasActiveOAuthSession())
        assertNull(prefs.oneDriveOAuthState)
        assertNull(prefs.oneDrivePkceCodeVerifier)
        assertEquals(0L, prefs.oneDriveOAuthStateCreatedAt)
        assertEquals("existing-access", prefs.oneDriveAccessToken)
        assertEquals("existing-refresh", prefs.oneDriveRefreshToken)
    }
}
