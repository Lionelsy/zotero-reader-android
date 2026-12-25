package io.github.lionelsy.zoteroreader.data.onedrive

import io.github.lionelsy.zoteroreader.ResourceFileAppStrings
import io.github.lionelsy.zoteroreader.data.prefs.AppPreferences
import io.github.lionelsy.zoteroreader.data.prefs.OneDriveScopeStatus
import io.github.lionelsy.zoteroreader.data.prefs.PersistentFakeSecretStore
import io.github.lionelsy.zoteroreader.domain.OAuthCallbackRejection
import io.github.lionelsy.zoteroreader.domain.OneDriveAccountInfo
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import okhttp3.OkHttpClient
import okhttp3.mockwebserver.Dispatcher
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.RecordedRequest
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

/**
 * P2-13 behaviour tests (red on the baseline): a refresh rejection, an expired session without a
 * refresh token, or the drop of a legacy overbroad grant must clear only the old token set and
 * must never destroy a pending re-authorization. An authorization-code exchange already on the
 * wire must survive an older refresh being rejected with invalid_grant.
 *
 * Every symbol used here exists on the baseline (the token-generation test seam is exercised in
 * the separate red-newapi tier), so the file compiles against the baseline and fails at run time.
 */
class OAuthReauthorizationRefreshBoundaryTest {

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
    fun reauthorization_pendingPkceSurvivesAnOldRefreshFailingWithInvalidGrant() = runBlocking {
        completeSignIn("client-a", "old-access", "old-refresh", "Old User", "old@example.com")
        advancePastAccessTokenExpiry()
        prefs.oneDriveSignInAttemptAt = currentTimeMs
        authManager.buildAuthorizeUrl("client-a", OneDriveAuthManager.PROMPT_SELECT_ACCOUNT).getOrThrow()
        val pendingVerifier = prefs.oneDrivePkceCodeVerifier!!
        val pendingState = prefs.oneDriveOAuthState!!
        val pendingCreatedAt = prefs.oneDriveOAuthStateCreatedAt
        assertEquals(currentTimeMs, pendingCreatedAt)

        val dispatcher = P13InvalidGrantDispatcher()
        server.dispatcher = dispatcher

        val result = authManager.forceRefreshAccessToken()

        val err = p13FailureOf(result)
        assertEquals("invalid_grant", err.oauthError)
        assertTrue("invalid_grant must require re-authentication", err.requiresReauth)
        assertEquals(1, dispatcher.tokenRequests.get())

        assertNull(prefs.oneDriveAccessToken)
        assertNull(prefs.oneDriveRefreshToken)
        assertEquals(0L, prefs.oneDriveTokenExpiresAt)
        assertNull(prefs.oneDriveAccountEmail)
        assertNull(prefs.oneDriveAccountDisplayName)
        assertEquals(OneDriveScopeStatus.UNVERIFIED, prefs.oneDriveScopeStatus)
        assertFalse(prefs.settingsFlow.value.hasOneDriveToken)
        assertFalse(authManager.accountState.value.isSignedIn)

        assertEquals(
            "completing the pending re-authorization must not clear its verifier",
            pendingVerifier,
            prefs.oneDrivePkceCodeVerifier
        )
        assertEquals(
            "completing the pending re-authorization must not clear its state",
            pendingState,
            prefs.oneDriveOAuthState
        )
        assertEquals(
            "completing the pending re-authorization must not clear its timestamp",
            pendingCreatedAt,
            prefs.oneDriveOAuthStateCreatedAt
        )
        assertEquals(
            "the sign-in attempt marker survives a token-only cleanup",
            currentTimeMs,
            prefs.oneDriveSignInAttemptAt
        )
        assertTrue("the pending PKCE session must remain active", authManager.hasActiveOAuthSession())
        assertNull(
            "the new callback state must still classify as valid",
            authManager.classifyPendingOAuthCallbackUrl(p13CallbackUrl(pendingState))
        )
        assertEquals("client-a", prefs.oneDriveClientId)
    }

    @Test
    fun refreshFailureForASnapshotTakenBeforeTheNewAuthorization_clearsOnlyOldTokens() = runBlocking {
        completeSignIn("client-a", "old-access", "old-refresh", "Old User", "old@example.com")
        advancePastAccessTokenExpiry()
        prefs.oneDriveSignInAttemptAt = currentTimeMs

        val tokenArrived = CountDownLatch(1)
        val releaseToken = CountDownLatch(1)
        val dispatcher = P13GatedRefreshFailureDispatcher(tokenArrived, releaseToken)
        server.dispatcher = dispatcher

        val refreshDeferred = async(Dispatchers.IO) { authManager.forceRefreshAccessToken() }
        try {
            assertTrue(
                "the old refresh should reach the token endpoint before the new authorization starts",
                tokenArrived.await(10, TimeUnit.SECONDS)
            )

            authManager.buildAuthorizeUrl("client-a", OneDriveAuthManager.PROMPT_SELECT_ACCOUNT).getOrThrow()
            val pendingVerifier = prefs.oneDrivePkceCodeVerifier!!
            val pendingState = prefs.oneDriveOAuthState!!
            val pendingCreatedAt = prefs.oneDriveOAuthStateCreatedAt

            releaseToken.countDown()
            val result = withTimeout(10_000) { refreshDeferred.await() }
            val err = p13FailureOf(result)
            assertEquals("invalid_grant", err.oauthError)
            assertTrue(err.requiresReauth)
            assertEquals(1, dispatcher.tokenRequests.get())

            assertNull(
                "a refresh snapshotted before the new authorization must still clear the old access token",
                prefs.oneDriveAccessToken
            )
            assertNull(prefs.oneDriveRefreshToken)
            assertEquals(0L, prefs.oneDriveTokenExpiresAt)
            assertNull(prefs.oneDriveAccountEmail)
            assertNull(prefs.oneDriveAccountDisplayName)
            assertEquals(OneDriveScopeStatus.UNVERIFIED, prefs.oneDriveScopeStatus)
            assertFalse(prefs.settingsFlow.value.hasOneDriveToken)
            assertFalse(authManager.accountState.value.isSignedIn)

            assertEquals(pendingVerifier, prefs.oneDrivePkceCodeVerifier)
            assertEquals(pendingState, prefs.oneDriveOAuthState)
            assertEquals(pendingCreatedAt, prefs.oneDriveOAuthStateCreatedAt)
            assertEquals(currentTimeMs, prefs.oneDriveSignInAttemptAt)
            assertTrue(authManager.hasActiveOAuthSession())
            assertNull(authManager.classifyPendingOAuthCallbackUrl(p13CallbackUrl(pendingState)))
        } finally {
            releaseToken.countDown()
        }
    }

    @Test
    fun expiredSessionWithoutARefreshToken_clearsOnlyTokensAndKeepsANewPendingPkce() = runBlocking {
        prefs.oneDriveClientId = "client-norefresh"
        prefs.oneDriveAccessToken = "old-access"
        prefs.oneDriveTokenExpiresAt = currentTimeMs - 1_000L
        prefs.oneDriveAccountEmail = "old@example.com"
        prefs.oneDriveAccountDisplayName = "Old User"
        prefs.oneDriveScopeStatus = OneDriveScopeStatus.VERIFIED_READ_ONLY

        authManager.buildAuthorizeUrl("client-norefresh", OneDriveAuthManager.PROMPT_SELECT_ACCOUNT).getOrThrow()
        val pendingVerifier = prefs.oneDrivePkceCodeVerifier!!
        val pendingState = prefs.oneDriveOAuthState!!
        val pendingCreatedAt = prefs.oneDriveOAuthStateCreatedAt
        prefs.oneDriveSignInAttemptAt = currentTimeMs

        val result = authManager.getValidAccessToken()

        val err = p13FailureOf(result)
        assertEquals("session_expired", err.oauthError)
        assertTrue(err.requiresReauth)
        assertEquals(0, server.requestCount)

        assertNull(prefs.oneDriveAccessToken)
        assertNull(prefs.oneDriveRefreshToken)
        assertEquals(0L, prefs.oneDriveTokenExpiresAt)
        assertNull(prefs.oneDriveAccountEmail)
        assertNull(prefs.oneDriveAccountDisplayName)
        assertEquals(OneDriveScopeStatus.UNVERIFIED, prefs.oneDriveScopeStatus)
        assertFalse(prefs.settingsFlow.value.hasOneDriveToken)
        assertFalse(authManager.accountState.value.isSignedIn)

        assertEquals(pendingVerifier, prefs.oneDrivePkceCodeVerifier)
        assertEquals(pendingState, prefs.oneDriveOAuthState)
        assertEquals(pendingCreatedAt, prefs.oneDriveOAuthStateCreatedAt)
        assertEquals(currentTimeMs, prefs.oneDriveSignInAttemptAt)
        assertTrue(authManager.hasActiveOAuthSession())
        assertNull(authManager.classifyPendingOAuthCallbackUrl(p13CallbackUrl(pendingState)))
        assertEquals("client-norefresh", prefs.oneDriveClientId)
    }

    @Test
    fun expiredSessionWithoutARefreshToken_newPkceStillClassifiesAndCancelsNormally() = runBlocking {
        prefs.oneDriveClientId = "client-norefresh"
        prefs.oneDriveAccessToken = "old-access"
        prefs.oneDriveTokenExpiresAt = currentTimeMs - 1_000L
        prefs.oneDriveAccountEmail = "old@example.com"
        prefs.oneDriveAccountDisplayName = "Old User"
        prefs.oneDriveScopeStatus = OneDriveScopeStatus.VERIFIED_READ_ONLY

        authManager.buildAuthorizeUrl("client-norefresh", OneDriveAuthManager.PROMPT_SELECT_ACCOUNT).getOrThrow()
        val firstState = prefs.oneDriveOAuthState!!
        val firstVerifier = prefs.oneDrivePkceCodeVerifier!!
        val firstCreatedAt = prefs.oneDriveOAuthStateCreatedAt
        prefs.oneDriveSignInAttemptAt = currentTimeMs

        val result = authManager.getValidAccessToken()
        val err = p13FailureOf(result)
        assertEquals("session_expired", err.oauthError)
        assertTrue(err.requiresReauth)

        assertNull(
            "the callback of the new authorization must still be recognised as valid",
            authManager.classifyPendingOAuthCallbackUrl(p13CallbackUrl(firstState))
        )
        assertTrue(authManager.hasActiveOAuthSession())
        assertEquals(firstVerifier, prefs.oneDrivePkceCodeVerifier)
        assertEquals(firstState, prefs.oneDriveOAuthState)
        assertEquals(firstCreatedAt, prefs.oneDriveOAuthStateCreatedAt)

        authManager.cancelPendingOAuthSession()
        assertFalse(authManager.hasActiveOAuthSession())
        assertNull(prefs.oneDrivePkceCodeVerifier)
        assertNull(prefs.oneDriveOAuthState)
        assertEquals(0L, prefs.oneDriveOAuthStateCreatedAt)
        assertEquals(
            OAuthCallbackRejection.NO_SESSION,
            authManager.classifyPendingOAuthCallbackUrl(p13CallbackUrl(firstState))
        )

        val rebuilt = authManager.buildAuthorizeUrl(
            "client-norefresh",
            OneDriveAuthManager.PROMPT_SELECT_ACCOUNT
        )
        assertTrue("a new authorization can still be built: ${rebuilt.exceptionOrNull()}", rebuilt.isSuccess)
        val secondState = prefs.oneDriveOAuthState
        assertTrue(!secondState.isNullOrEmpty())
        assertTrue(authManager.hasActiveOAuthSession())
        assertNull(authManager.classifyPendingOAuthCallbackUrl(p13CallbackUrl(secondState!!)))
    }

    @Test
    fun legacyOverbroadGrantDrop_keepsANewPendingPkce() = runBlocking {
        // Seeded after the manager was constructed (like a legacy grant written by an earlier
        // version while the process is already running), so the drop happens on the token lookup.
        prefs.oneDriveClientId = "client-legacy"
        prefs.oneDriveAccessToken = "legacy-access"
        prefs.oneDriveRefreshToken = "legacy-refresh"
        prefs.oneDriveTokenExpiresAt = currentTimeMs + 3_600_000L
        prefs.oneDriveAccountEmail = "legacy@example.com"
        prefs.oneDriveAccountDisplayName = "Legacy User"
        prefs.oneDriveScopeStatus = OneDriveScopeStatus.WRITE_DETECTED

        authManager.buildAuthorizeUrl("client-legacy", OneDriveAuthManager.PROMPT_SELECT_ACCOUNT).getOrThrow()
        val pendingVerifier = prefs.oneDrivePkceCodeVerifier!!
        val pendingState = prefs.oneDriveOAuthState!!
        val pendingCreatedAt = prefs.oneDriveOAuthStateCreatedAt
        prefs.oneDriveSignInAttemptAt = currentTimeMs

        val result = authManager.getValidAccessToken()

        val err = p13FailureOf(result)
        assertEquals(OneDriveAuthManager.OAUTH_ERROR_SCOPE_TOO_BROAD, err.oauthError)
        assertTrue(err.requiresReauth)
        assertEquals("an overbroad stored grant must be dropped without any network call", 0, server.requestCount)

        assertNull(prefs.oneDriveAccessToken)
        assertNull(prefs.oneDriveRefreshToken)
        assertEquals(0L, prefs.oneDriveTokenExpiresAt)
        assertNull(prefs.oneDriveAccountEmail)
        assertNull(prefs.oneDriveAccountDisplayName)
        assertEquals(OneDriveScopeStatus.UNVERIFIED, prefs.oneDriveScopeStatus)
        assertFalse(prefs.settingsFlow.value.hasOneDriveToken)
        assertFalse(authManager.accountState.value.isSignedIn)

        assertEquals("client-legacy", prefs.oneDriveClientId)
        assertEquals(
            "dropping the legacy overbroad grant must keep the pending PKCE verifier",
            pendingVerifier,
            prefs.oneDrivePkceCodeVerifier
        )
        assertEquals(pendingState, prefs.oneDriveOAuthState)
        assertEquals(pendingCreatedAt, prefs.oneDriveOAuthStateCreatedAt)
        assertEquals(currentTimeMs, prefs.oneDriveSignInAttemptAt)
        assertTrue(authManager.hasActiveOAuthSession())
        assertNull(authManager.classifyPendingOAuthCallbackUrl(p13CallbackUrl(pendingState)))
    }

    @Test
    fun overbroadGrantDropDuringAnInFlightExchangeLeavesTheNewAuthorizationToCommit() = runBlocking {
        prefs.oneDriveClientId = "client-legacy"
        prefs.oneDriveAccessToken = "legacy-access"
        prefs.oneDriveRefreshToken = "legacy-refresh"
        prefs.oneDriveTokenExpiresAt = currentTimeMs + 3_600_000L
        prefs.oneDriveAccountEmail = "legacy@example.com"
        prefs.oneDriveAccountDisplayName = "Legacy User"
        prefs.oneDriveScopeStatus = OneDriveScopeStatus.WRITE_DETECTED

        authManager.buildAuthorizeUrl("client-legacy", OneDriveAuthManager.PROMPT_SELECT_ACCOUNT).getOrThrow()
        val pendingState = prefs.oneDriveOAuthState!!

        val meArrived = CountDownLatch(1)
        val releaseMe = CountDownLatch(1)
        val dispatcher = P13MeGatedExchangeDispatcher(meArrived, releaseMe)
        server.dispatcher = dispatcher

        val callbackDeferred = async(Dispatchers.IO) {
            authManager.handleAuthCallbackUrl(p13CallbackUrl(pendingState))
        }
        try {
            assertTrue(
                "the authorization-code exchange must reach /me before the legacy grant is dropped",
                meArrived.await(10, TimeUnit.SECONDS)
            )
            assertEquals(1, dispatcher.authorizationCodeRequests.get())

            val dropResult = authManager.getValidAccessToken()
            val dropErr = p13FailureOf(dropResult)
            assertEquals(OneDriveAuthManager.OAUTH_ERROR_SCOPE_TOO_BROAD, dropErr.oauthError)
            assertTrue(dropErr.requiresReauth)
            assertEquals("dropping an overbroad grant must not refresh", 0, dispatcher.refreshRequests.get())
            assertNull("PKCE is consumed before the network exchange starts", prefs.oneDriveOAuthState)
            assertNull(prefs.oneDriveAccessToken)

            releaseMe.countDown()
            val callbackResult = withTimeout(10_000) { callbackDeferred.await() }
            assertTrue(
                "dropping the legacy overbroad grant must not invalidate the in-flight exchange: " +
                    "${callbackResult.exceptionOrNull()}",
                callbackResult.isSuccess
            )
            val info = callbackResult.getOrThrow()
            assertTrue(info.isSignedIn)
            assertEquals("new-access", prefs.oneDriveAccessToken)
            assertEquals("new-refresh", prefs.oneDriveRefreshToken)
            assertEquals("new@example.com", prefs.oneDriveAccountEmail)
            assertEquals("New User", prefs.oneDriveAccountDisplayName)
            assertEquals(OneDriveScopeStatus.VERIFIED_READ_ONLY, prefs.oneDriveScopeStatus)
            assertEquals("new@example.com", info.email)
            assertEquals("New User", info.displayName)
            assertTrue(authManager.accountState.value.isSignedIn)
            assertEquals("new@example.com", authManager.accountState.value.email)
            assertEquals("New User", authManager.accountState.value.displayName)
            assertFalse(authManager.hasActiveOAuthSession())
            assertNull(prefs.oneDriveOAuthState)
            assertNull(prefs.oneDrivePkceCodeVerifier)
            assertEquals(1, dispatcher.authorizationCodeRequests.get())
            assertEquals(1, dispatcher.profileRequests.get())
        } finally {
            releaseMe.countDown()
        }
    }

    @Test
    fun inFlightAuthorizationCodeExchangeCommitsAfterAnOldRefreshFailure() = runBlocking {
        completeSignIn("client-a", "old-access", "old-refresh", "Old User", "old@example.com")
        advancePastAccessTokenExpiry()
        authManager.buildAuthorizeUrl("client-a", OneDriveAuthManager.PROMPT_SELECT_ACCOUNT).getOrThrow()
        val newState = prefs.oneDriveOAuthState!!

        val refreshArrived = CountDownLatch(1)
        val releaseRefresh = CountDownLatch(1)
        val profileArrived = CountDownLatch(1)
        val dispatcher = P13GrantTypeLatchDispatcher(refreshArrived, releaseRefresh, profileArrived)
        server.dispatcher = dispatcher

        val refreshDeferred = async(Dispatchers.IO) { authManager.forceRefreshAccessToken() }
        var callbackDeferred: Deferred<Result<OneDriveAccountInfo>>? = null
        try {
            assertTrue(
                "the old refresh must reach the token endpoint first",
                refreshArrived.await(10, TimeUnit.SECONDS)
            )
            assertTrue(refreshDeferred.isActive)

            callbackDeferred = async(Dispatchers.IO) {
                authManager.handleAuthCallbackUrl(p13CallbackUrl(newState))
            }
            assertTrue(
                "the authorization-code exchange and /me must finish while the old refresh is still held",
                profileArrived.await(10, TimeUnit.SECONDS)
            )
            assertFalse("the old refresh must still be held in the token endpoint", refreshDeferred.isCompleted)
            assertEquals(1, dispatcher.profileRequests.get())
            assertEquals(1, dispatcher.authorizationCodeRequests.get())
            assertEquals("old-access", prefs.oneDriveAccessToken)
            assertEquals("old-refresh", prefs.oneDriveRefreshToken)
            assertNull(prefs.oneDriveOAuthState)
            assertNull(prefs.oneDrivePkceCodeVerifier)

            releaseRefresh.countDown()
            val refreshResult = withTimeout(10_000) { refreshDeferred.await() }
            val callbackResult = withTimeout(10_000) { callbackDeferred!!.await() }

            val refreshErr = p13FailureOf(refreshResult)
            assertEquals("invalid_grant", refreshErr.oauthError)
            assertTrue(refreshErr.requiresReauth)

            assertTrue(
                "the in-flight authorization-code exchange must commit after the old refresh failure: " +
                    "${callbackResult.exceptionOrNull()}",
                callbackResult.isSuccess
            )
            val info = callbackResult.getOrThrow()
            assertTrue(info.isSignedIn)
            assertEquals("new-access", prefs.oneDriveAccessToken)
            assertEquals("new-refresh", prefs.oneDriveRefreshToken)
            assertEquals("new@example.com", prefs.oneDriveAccountEmail)
            assertEquals("New User", prefs.oneDriveAccountDisplayName)
            assertEquals(OneDriveScopeStatus.VERIFIED_READ_ONLY, prefs.oneDriveScopeStatus)
            assertEquals("new@example.com", info.email)
            assertEquals("New User", info.displayName)
            assertTrue(authManager.accountState.value.isSignedIn)
            assertEquals("new@example.com", authManager.accountState.value.email)
            assertFalse("the PKCE session is consumed once", authManager.hasActiveOAuthSession())
            assertNull(prefs.oneDriveOAuthState)
            assertNull(prefs.oneDrivePkceCodeVerifier)
            assertEquals(1, dispatcher.refreshRequests.get())
            assertEquals(1, dispatcher.authorizationCodeRequests.get())
            assertEquals(1, dispatcher.profileRequests.get())
        } finally {
            releaseRefresh.countDown()
        }
    }

    @Test
    fun cancelledPendingOAuthSession_oldRefreshInvalidGrantClearsOldTokensAndLeavesTheNewAuthorizationIntact() =
        runBlocking {
            completeSignIn("client-a", "old-access", "old-refresh", "Old User", "old@example.com")
            advancePastAccessTokenExpiry()
            prefs.oneDriveSignInAttemptAt = currentTimeMs

            val refreshArrived = CountDownLatch(1)
            val releaseRefresh = CountDownLatch(1)
            val profileArrived = CountDownLatch(1)
            val dispatcher = P13GrantTypeLatchDispatcher(refreshArrived, releaseRefresh, profileArrived)
            server.dispatcher = dispatcher

            val refreshDeferred = async(Dispatchers.IO) { authManager.forceRefreshAccessToken() }
            try {
                assertTrue(
                    "the old refresh should reach the token endpoint before the pending session is cancelled",
                    refreshArrived.await(10, TimeUnit.SECONDS)
                )

                authManager.cancelPendingOAuthSession()
                assertEquals(
                    "cancelling a pending session leaves the old tokens until the rejection arrives",
                    "old-access",
                    prefs.oneDriveAccessToken
                )
                assertEquals("old-refresh", prefs.oneDriveRefreshToken)

                authManager.buildAuthorizeUrl("client-a", OneDriveAuthManager.PROMPT_SELECT_ACCOUNT).getOrThrow()
                val newVerifier = prefs.oneDrivePkceCodeVerifier!!
                val newState = prefs.oneDriveOAuthState!!
                val newCreatedAt = prefs.oneDriveOAuthStateCreatedAt

                releaseRefresh.countDown()
                val refreshResult = withTimeout(10_000) { refreshDeferred.await() }
                val refreshErr = p13FailureOf(refreshResult)
                assertEquals("invalid_grant", refreshErr.oauthError)
                assertTrue(refreshErr.requiresReauth)
                assertEquals(1, dispatcher.refreshRequests.get())

                assertNull(
                    "the rejected old refresh must clear the old access token",
                    prefs.oneDriveAccessToken
                )
                assertNull(prefs.oneDriveRefreshToken)
                assertEquals(0L, prefs.oneDriveTokenExpiresAt)
                assertNull(prefs.oneDriveAccountEmail)
                assertNull(prefs.oneDriveAccountDisplayName)
                assertEquals(OneDriveScopeStatus.UNVERIFIED, prefs.oneDriveScopeStatus)
                assertFalse(prefs.settingsFlow.value.hasOneDriveToken)
                assertFalse(authManager.accountState.value.isSignedIn)

                assertEquals(
                    "the new PKCE verifier must survive the old refresh rejection",
                    newVerifier,
                    prefs.oneDrivePkceCodeVerifier
                )
                assertEquals(newState, prefs.oneDriveOAuthState)
                assertEquals(newCreatedAt, prefs.oneDriveOAuthStateCreatedAt)
                assertEquals(currentTimeMs, prefs.oneDriveSignInAttemptAt)
                assertTrue("sessionGeneration must not have been bumped again", authManager.hasActiveOAuthSession())
                assertNull(
                    "the new authorization's callback must still classify as valid",
                    authManager.classifyPendingOAuthCallbackUrl(p13CallbackUrl(newState))
                )

                val callbackResult = authManager.handleAuthCallbackUrl(p13CallbackUrl(newState))
                assertTrue(
                    "the new authorization must commit after the old refresh rejection: " +
                        "${callbackResult.exceptionOrNull()}",
                    callbackResult.isSuccess
                )
                val info = callbackResult.getOrThrow()
                assertTrue(info.isSignedIn)
                assertEquals("new-access", prefs.oneDriveAccessToken)
                assertEquals("new-refresh", prefs.oneDriveRefreshToken)
                assertEquals("new@example.com", prefs.oneDriveAccountEmail)
                assertEquals("New User", prefs.oneDriveAccountDisplayName)
                assertEquals(OneDriveScopeStatus.VERIFIED_READ_ONLY, prefs.oneDriveScopeStatus)
                assertEquals("new@example.com", info.email)
                assertTrue(authManager.accountState.value.isSignedIn)
                assertEquals("new@example.com", authManager.accountState.value.email)
                assertFalse(authManager.hasActiveOAuthSession())
                assertNull(prefs.oneDriveOAuthState)
                assertNull(prefs.oneDrivePkceCodeVerifier)
                assertEquals(1, dispatcher.refreshRequests.get())
                assertEquals(1, dispatcher.authorizationCodeRequests.get())
                assertEquals(1, dispatcher.profileRequests.get())
            } finally {
                releaseRefresh.countDown()
            }
        }

    private suspend fun completeSignIn(
        clientId: String,
        accessToken: String,
        refreshToken: String,
        displayName: String,
        email: String
    ) {
        authManager.buildAuthorizeUrl(clientId).getOrThrow()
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
        val result = authManager.handleAuthCallbackUrl(
            "zoterood://oauth/callback?code=code-$clientId&state=$state"
        )
        assertTrue(
            "Expected sign-in for $clientId to succeed: ${result.exceptionOrNull()}",
            result.isSuccess
        )
    }

    private fun advancePastAccessTokenExpiry() {
        currentTimeMs += 2L * 60L * 60L * 1000L
    }
}

private const val P13_INVALID_GRANT_BODY =
    """{"error":"invalid_grant","error_description":"refresh token expired"}"""

private const val P13_NEW_TOKEN_BODY =
    """{"token_type":"Bearer","expires_in":3600,"access_token":"new-access","refresh_token":"new-refresh","scope":"Files.Read User.Read offline_access"}"""

private const val P13_NEW_PROFILE_BODY =
    """{"displayName":"New User","mail":"new@example.com"}"""

private fun p13CallbackUrl(state: String): String =
    "zoterood://oauth/callback?code=code-new&state=$state"

private fun p13FailureOf(result: Result<*>): OneDriveAuthException {
    assertTrue("Expected failure but got: $result", result.isFailure)
    val err = result.exceptionOrNull() as? OneDriveAuthException
    assertNotNull("Expected OneDriveAuthException but got: ${result.exceptionOrNull()}", err)
    return err!!
}

private class P13InvalidGrantDispatcher : Dispatcher() {
    val tokenRequests = AtomicInteger()

    override fun dispatch(request: RecordedRequest): MockResponse {
        return when (request.requestUrl?.encodedPath.orEmpty()) {
            "/consumers/oauth2/v2.0/token" -> {
                tokenRequests.incrementAndGet()
                MockResponse().setResponseCode(400).setBody(P13_INVALID_GRANT_BODY)
            }
            else -> MockResponse().setResponseCode(404).setBody("{}")
        }
    }
}

private class P13GatedRefreshFailureDispatcher(
    private val tokenArrived: CountDownLatch,
    private val releaseToken: CountDownLatch
) : Dispatcher() {
    val tokenRequests = AtomicInteger()

    override fun dispatch(request: RecordedRequest): MockResponse {
        return when (request.requestUrl?.encodedPath.orEmpty()) {
            "/consumers/oauth2/v2.0/token" -> {
                tokenRequests.incrementAndGet()
                tokenArrived.countDown()
                releaseToken.await(10, TimeUnit.SECONDS)
                MockResponse().setResponseCode(400).setBody(P13_INVALID_GRANT_BODY)
            }
            else -> MockResponse().setResponseCode(404).setBody("{}")
        }
    }
}

private class P13GrantTypeLatchDispatcher(
    private val refreshArrived: CountDownLatch,
    private val releaseRefresh: CountDownLatch,
    private val profileArrived: CountDownLatch
) : Dispatcher() {
    val refreshRequests = AtomicInteger()
    val authorizationCodeRequests = AtomicInteger()
    val profileRequests = AtomicInteger()

    override fun dispatch(request: RecordedRequest): MockResponse {
        return when (request.requestUrl?.encodedPath.orEmpty()) {
            "/consumers/oauth2/v2.0/token" -> {
                val body = request.body.readUtf8()
                when {
                    body.contains("grant_type=refresh_token") -> {
                        refreshRequests.incrementAndGet()
                        refreshArrived.countDown()
                        releaseRefresh.await(10, TimeUnit.SECONDS)
                        MockResponse().setResponseCode(400).setBody(P13_INVALID_GRANT_BODY)
                    }
                    body.contains("grant_type=authorization_code") -> {
                        authorizationCodeRequests.incrementAndGet()
                        MockResponse().setResponseCode(200).setBody(P13_NEW_TOKEN_BODY)
                    }
                    else -> MockResponse().setResponseCode(400)
                        .setBody("""{"error":"unsupported_grant_type"}""")
                }
            }
            "/v1.0/me" -> {
                profileRequests.incrementAndGet()
                profileArrived.countDown()
                MockResponse().setResponseCode(200).setBody(P13_NEW_PROFILE_BODY)
            }
            else -> MockResponse().setResponseCode(404).setBody("{}")
        }
    }
}

private class P13MeGatedExchangeDispatcher(
    private val meArrived: CountDownLatch,
    private val releaseMe: CountDownLatch
) : Dispatcher() {
    val authorizationCodeRequests = AtomicInteger()
    val refreshRequests = AtomicInteger()
    val profileRequests = AtomicInteger()

    override fun dispatch(request: RecordedRequest): MockResponse {
        return when (request.requestUrl?.encodedPath.orEmpty()) {
            "/consumers/oauth2/v2.0/token" -> {
                val body = request.body.readUtf8()
                when {
                    body.contains("grant_type=refresh_token") -> {
                        refreshRequests.incrementAndGet()
                        MockResponse().setResponseCode(400).setBody(P13_INVALID_GRANT_BODY)
                    }
                    body.contains("grant_type=authorization_code") -> {
                        authorizationCodeRequests.incrementAndGet()
                        MockResponse().setResponseCode(200).setBody(P13_NEW_TOKEN_BODY)
                    }
                    else -> MockResponse().setResponseCode(400)
                        .setBody("""{"error":"unsupported_grant_type"}""")
                }
            }
            "/v1.0/me" -> {
                profileRequests.incrementAndGet()
                meArrived.countDown()
                releaseMe.await(10, TimeUnit.SECONDS)
                MockResponse().setResponseCode(200).setBody(P13_NEW_PROFILE_BODY)
            }
            else -> MockResponse().setResponseCode(404).setBody("{}")
        }
    }
}
