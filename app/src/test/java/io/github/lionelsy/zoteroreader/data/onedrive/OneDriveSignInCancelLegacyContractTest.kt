package io.github.lionelsy.zoteroreader.data.onedrive

import io.github.lionelsy.zoteroreader.ResourceFileAppStrings
import io.github.lionelsy.zoteroreader.data.prefs.AppPreferences
import io.github.lionelsy.zoteroreader.data.prefs.InMemoryGeneralPrefsStore
import io.github.lionelsy.zoteroreader.data.prefs.PersistentFakeSecretStore
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.runBlocking
import okhttp3.mockwebserver.Dispatcher
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.RecordedRequest
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

/**
 * H2-07 red-existing contract tests for cancelling OneDrive sign-in on the baseline surface
 * (zero-argument [OneDriveAuthManager.cancelPendingOAuthSession]).
 *
 * The file only references symbols that already exist at baseline `3ec0541`; it compiles there
 * and is meant to fail at run time for the C-18 clause (#19: a cancel with no pending attempt must
 * not invalidate an in-flight refresh) while the two GREEN_GUARD cases (#20, #21) already pass and
 * must keep passing after the H2-07 fix.
 */
class OneDriveSignInCancelLegacyContractTest {

    private val strings = ResourceFileAppStrings()

    private lateinit var server: MockWebServer
    private lateinit var fake: PersistentFakeSecretStore
    private lateinit var prefs: AppPreferences
    private lateinit var manager: OneDriveAuthManager
    private var currentTimeMs: Long = 1_700_000_000_000L

    @Before
    fun setUp() {
        server = MockWebServer()
        server.start()
        fake = PersistentFakeSecretStore(strings)
        prefs = AppPreferences.createForTesting(secretStore = fake, strings = strings)
        manager = OneDriveAuthManager(
            prefs = prefs,
            tokenEndpoint = server.url("/consumers/oauth2/v2.0/token").toString(),
            graphMeEndpoint = server.url("/v1.0/me").toString(),
            strings = strings
        ).apply {
            clock = { currentTimeMs }
            ioDispatcher = Dispatchers.Unconfined
        }
    }

    @After
    fun tearDown() {
        server.shutdown()
    }

    /** Drives a full authorization-code sign-in against the mock token + Graph endpoints. */
    private suspend fun completeSignIn(
        clientId: String,
        accessToken: String,
        refreshToken: String,
        displayName: String,
        email: String
    ) {
        prefs.oneDriveClientId = clientId
        manager.buildAuthorizeUrl(clientId).getOrThrow()
        val state = prefs.oneDriveOAuthState!!
        server.enqueue(
            MockResponse().setResponseCode(200).setBody(
                """{"token_type":"Bearer","expires_in":3600,"access_token":"$accessToken","refresh_token":"$refreshToken","scope":"Files.Read User.Read offline_access"}"""
            )
        )
        server.enqueue(
            MockResponse().setResponseCode(200).setBody(
                """{"displayName":"$displayName","mail":"$email"}"""
            )
        )
        val result = manager.handleAuthCallbackUrl(
            "zoterood://oauth/callback?code=code-$clientId&state=$state"
        )
        assertTrue(
            "Expected sign-in for $clientId to succeed: ${result.exceptionOrNull()}",
            result.isSuccess
        )
    }

    /**
     * #19 (RED, C-18): once the sign-in completed there is no pending attempt, so the legacy
     * zero-argument cancel must be a no-op: it must not write secrets or bump the revision, and it
     * must not invalidate an in-flight refresh. Baseline clears the transient keys and increments
     * sessionGeneration, so the refresh fails with `session_invalidated`.
     */
    @Test
    fun cancelWithNoPendingAttempt_doesNotInvalidateAnInFlightRefresh() = runBlocking {
        completeSignIn("client-a", "old-access", "old-refresh", "Old User", "old@example.com")
        currentTimeMs += 2L * 60L * 60L * 1000L
        fake.clearLogs()
        val revBefore = prefs.secretRevision

        val refreshArrived = CountDownLatch(1)
        val releaseRefresh = CountDownLatch(1)
        val dispatcher = H207LegacyGatedRefreshSuccessDispatcher(refreshArrived, releaseRefresh)
        server.dispatcher = dispatcher

        val refresh = async(Dispatchers.IO) { manager.forceRefreshAccessToken() }
        try {
            assertTrue("Refresh request was not sent", refreshArrived.await(10, TimeUnit.SECONDS))

            manager.cancelPendingOAuthSession()
            // Snapshot immediately after the cancel returns, before letting the refresh complete.
            val putLog = fake.putStringCalls.toList()
            val putLongLog = fake.putLongCalls.toList()
            val removeLog = fake.removeKeyCalls.toList()
            val writeLog = fake.writeLog.toList()
            val revAfter = prefs.secretRevision

            releaseRefresh.countDown()
            val result = refresh.await()

            assertTrue(
                "Cancel with no pending attempt must not write strings: $putLog",
                putLog.isEmpty()
            )
            assertTrue(
                "Cancel with no pending attempt must not write longs: $putLongLog",
                putLongLog.isEmpty()
            )
            assertTrue(
                "Cancel with no pending attempt must not remove keys: $removeLog",
                removeLog.isEmpty()
            )
            assertTrue(
                "Cancel with no pending attempt must not reach the secret store: $writeLog",
                writeLog.isEmpty()
            )
            assertEquals(
                "Cancel with no pending attempt must not change secretRevision",
                revBefore,
                revAfter
            )
            assertTrue(
                "Refresh must complete after a no-op cancel: ${result.exceptionOrNull()}",
                result.isSuccess
            )
            assertEquals("refreshed-access", result.getOrThrow())
            assertEquals("refreshed-access", prefs.oneDriveAccessToken)
            assertEquals("refreshed-refresh", prefs.oneDriveRefreshToken)
            assertEquals(currentTimeMs + 3_600_000L, prefs.oneDriveTokenExpiresAt)
            assertEquals(1, dispatcher.refreshRequests.get())
            assertNull(prefs.oneDrivePkceCodeVerifier)
            assertNull(prefs.oneDriveOAuthState)
            assertEquals(0L, prefs.oneDriveOAuthStateCreatedAt)
        } finally {
            releaseRefresh.countDown()
        }
    }

    /**
     * #20 (GREEN_GUARD): a restored pending session that was never observed through
     * `hasActiveOAuthSession` is still cleared by the legacy zero-argument cancel.
     */
    @Test
    fun cancelOfRestoredPendingSession_stillClearsPkceState() {
        val general = InMemoryGeneralPrefsStore().apply {
            putString(AppPreferences.KEY_ONEDRIVE_CLIENT_ID, "client-r")
        }
        val fake = PersistentFakeSecretStore(strings).apply {
            seedString(AppPreferences.SECRET_ONEDRIVE_PKCE_VERIFIER, "restored-verifier")
            seedString(AppPreferences.SECRET_ONEDRIVE_OAUTH_STATE, "restored-state")
            seedLong(AppPreferences.SECRET_ONEDRIVE_OAUTH_STATE_CREATED_AT, currentTimeMs)
        }
        val prefs = AppPreferences.createForTesting(
            secretStore = fake,
            generalStore = general,
            strings = strings
        )
        val manager = OneDriveAuthManager(
            prefs = prefs,
            tokenEndpoint = server.url("/consumers/oauth2/v2.0/token").toString(),
            graphMeEndpoint = server.url("/v1.0/me").toString(),
            strings = strings
        ).apply {
            clock = { currentTimeMs }
            ioDispatcher = Dispatchers.Unconfined
        }

        // No hasActiveOAuthSession() observation first: the pending material alone is enough.
        manager.cancelPendingOAuthSession()

        assertNull(prefs.oneDrivePkceCodeVerifier)
        assertNull(prefs.oneDriveOAuthState)
        assertEquals(0L, prefs.oneDriveOAuthStateCreatedAt)
        assertFalse(manager.hasActiveOAuthSession())
    }

    /**
     * #21 (GREEN_GUARD): the legacy zero-argument cancel still invalidates an exchange that
     * already consumed the verifier and is waiting on the token endpoint.
     */
    @Test
    fun cancelDuringInFlightExchange_stillInvalidatesTheExchange() = runBlocking {
        manager.buildAuthorizeUrl("client-a").getOrThrow()
        val state = prefs.oneDriveOAuthState!!

        val tokenArrived = CountDownLatch(1)
        val releaseToken = CountDownLatch(1)
        server.dispatcher = H207LegacyGatedExchangeDispatcher(
            tokenBody = H207_LEGACY_TOKEN_BODY,
            profileBody = H207_LEGACY_PROFILE_BODY,
            tokenArrived = tokenArrived,
            releaseToken = releaseToken
        )
        val exchange = async(Dispatchers.IO) {
            manager.handleAuthCallbackUrl("zoterood://oauth/callback?code=code-a&state=$state")
        }
        try {
            assertTrue("Token exchange was not sent", tokenArrived.await(10, TimeUnit.SECONDS))

            manager.cancelPendingOAuthSession()
            releaseToken.countDown()

            val result = exchange.await()
            assertTrue("Expected failure but got: $result", result.isFailure)
            val error = result.exceptionOrNull()
            assertTrue(
                "Expected OneDriveAuthException but got: $error",
                error is OneDriveAuthException
            )
            val authError = error as OneDriveAuthException
            assertEquals("session_invalidated", authError.oauthError)
            assertTrue(authError.requiresReauth)
            assertNull(prefs.oneDriveAccessToken)
            assertNull(prefs.oneDriveRefreshToken)
            assertNull(prefs.oneDriveAccountEmail)
            assertNull(prefs.oneDriveAccountDisplayName)
            assertEquals(0L, prefs.oneDriveTokenExpiresAt)
            assertEquals(2, server.requestCount)
        } finally {
            releaseToken.countDown()
        }
    }
}

private const val H207_LEGACY_TOKEN_BODY =
    """{"token_type":"Bearer","expires_in":3600,"access_token":"a-access","refresh_token":"a-refresh","scope":"Files.Read User.Read offline_access"}"""

private const val H207_LEGACY_PROFILE_BODY =
    """{"displayName":"User A","mail":"a@example.com"}"""

/**
 * MockWebServer dispatcher that holds the refresh `/token` response until the test releases it,
 * and counts those refresh requests.
 */
private class H207LegacyGatedRefreshSuccessDispatcher(
    private val refreshArrived: CountDownLatch,
    private val releaseRefresh: CountDownLatch
) : Dispatcher() {
    val refreshRequests = AtomicInteger()

    override fun dispatch(request: RecordedRequest): MockResponse {
        return when (request.requestUrl?.encodedPath.orEmpty()) {
            "/consumers/oauth2/v2.0/token" -> {
                refreshRequests.incrementAndGet()
                refreshArrived.countDown()
                releaseRefresh.await(10, TimeUnit.SECONDS)
                MockResponse().setResponseCode(200).setBody(
                    """{"token_type":"Bearer","access_token":"refreshed-access","refresh_token":"refreshed-refresh","scope":"Files.Read User.Read offline_access"}"""
                )
            }
            else -> MockResponse().setResponseCode(404).setBody("{}")
        }
    }
}

/**
 * MockWebServer dispatcher that holds the authorization-code `/token` response until the test
 * releases it, while answering `/v1.0/me` immediately.
 */
private class H207LegacyGatedExchangeDispatcher(
    private val tokenBody: String,
    private val profileBody: String,
    private val tokenArrived: CountDownLatch,
    private val releaseToken: CountDownLatch
) : Dispatcher() {
    val tokenRequests = AtomicInteger()
    val profileRequests = AtomicInteger()

    override fun dispatch(request: RecordedRequest): MockResponse {
        return when (request.requestUrl?.encodedPath.orEmpty()) {
            "/consumers/oauth2/v2.0/token" -> {
                tokenRequests.incrementAndGet()
                tokenArrived.countDown()
                releaseToken.await(10, TimeUnit.SECONDS)
                MockResponse().setResponseCode(200).setBody(tokenBody)
            }
            "/v1.0/me" -> {
                profileRequests.incrementAndGet()
                MockResponse().setResponseCode(200).setBody(profileBody)
            }
            else -> MockResponse().setResponseCode(404).setBody("{}")
        }
    }
}
