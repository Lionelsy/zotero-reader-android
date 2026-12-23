package io.github.lionelsy.zoteroreader.data.onedrive

import io.github.lionelsy.zoteroreader.R
import io.github.lionelsy.zoteroreader.ResourceFileAppStrings
import io.github.lionelsy.zoteroreader.data.backup.ConfigBackupManager
import io.github.lionelsy.zoteroreader.data.backup.ConfigBackupPayload
import io.github.lionelsy.zoteroreader.data.backup.OneDriveConfigBackup
import io.github.lionelsy.zoteroreader.data.backup.ZoteroConfigBackup
import io.github.lionelsy.zoteroreader.data.prefs.AppPreferences
import io.github.lionelsy.zoteroreader.data.prefs.ContainerDestruction
import io.github.lionelsy.zoteroreader.data.prefs.CredentialRemoval
import io.github.lionelsy.zoteroreader.data.prefs.CredentialResilienceBridge
import io.github.lionelsy.zoteroreader.data.prefs.GeneralPrefsStore
import io.github.lionelsy.zoteroreader.data.prefs.InMemorySecretStore
import io.github.lionelsy.zoteroreader.data.prefs.InMemoryGeneralPrefsStore
import io.github.lionelsy.zoteroreader.data.prefs.LegacyCleanupAttempt
import io.github.lionelsy.zoteroreader.data.prefs.LegacySecretCleanupHook
import io.github.lionelsy.zoteroreader.data.prefs.ResilientSecretStore
import io.github.lionelsy.zoteroreader.data.prefs.OneDriveScopeStatus
import io.github.lionelsy.zoteroreader.data.prefs.PersistentFakeSecretStore
import io.github.lionelsy.zoteroreader.data.prefs.SecretStore
import io.github.lionelsy.zoteroreader.data.prefs.WipeRecord
import io.github.lionelsy.zoteroreader.domain.AppStrings
import io.github.lionelsy.zoteroreader.domain.OAuthCallbackRejection
import io.github.lionelsy.zoteroreader.domain.OneDriveSignOut
import io.github.lionelsy.zoteroreader.util.SecretRedactor
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.delay
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.runBlocking
import okhttp3.OkHttpClient
import okhttp3.Dns
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import okhttp3.mockwebserver.Dispatcher
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.RecordedRequest
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Before
import org.junit.Test
import java.io.IOException
import java.net.InetAddress
import java.net.UnknownHostException
import javax.crypto.AEADBadTagException
import java.util.concurrent.CountDownLatch
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.TimeUnit

class OAuthSessionLifecycleTest {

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
            // Deliberately inject an insecure global-style client to verify OneDriveAuthManager
            // derives a hardened tokenHttpClient (no redirects, no retries).
            okHttpClient = OkHttpClient.Builder()
                .followRedirects(true)
                .followSslRedirects(true)
                .retryOnConnectionFailure(true)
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

    /** Drives a full authorization-code sign-in against the mock token + Graph endpoints. */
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

    @Test
    fun unconfiguredOneDrive_returnsSafeSignedOutResultWithoutNetworkOrUncaughtException() = runBlocking {
        assertFalse(authManager.isConfigured())
        assertFalse(authManager.accountState.value.isSignedIn)

        val tokenResult = authManager.getValidAccessToken()
        assertTrue(tokenResult.isFailure)
        val err = tokenResult.exceptionOrNull() as? OneDriveAuthException
        assertNotNull(err)
        assertEquals("not_configured", err!!.oauthError)
        assertFalse(err.requiresReauth)
        assertEquals(strings[R.string.data_onedrive_auth_one_drive_not_configured_before_download], err.message)
        assertEquals(0, server.requestCount)
        assertFalse(authManager.accountState.value.isSignedIn)

        val forceRefreshResult = authManager.forceRefreshAccessToken()
        assertTrue(forceRefreshResult.isFailure)
        assertEquals("not_configured", (forceRefreshResult.exceptionOrNull() as? OneDriveAuthException)?.oauthError)
        assertEquals(0, server.requestCount)

        // signOut on unconfigured/signed-out state is a safe no-op.
        authManager.signOut()
        assertFalse(authManager.accountState.value.isSignedIn)
    }

    @Test
    fun configuredClientWithoutSignIn_returnsNotSignedInWithoutNetworkCall() = runBlocking {
        prefs.oneDriveClientId = "client-configured-only"

        val result = authManager.getValidAccessToken()
        assertTrue(result.isFailure)
        val err = result.exceptionOrNull() as? OneDriveAuthException
        assertNotNull(err)
        assertEquals("not_signed_in", err!!.oauthError)
        assertTrue(err.requiresReauth)
        assertEquals(strings[R.string.data_onedrive_auth_one_drive_not_signed_in_before_download], err.message)
        assertEquals(0, server.requestCount)
    }

    @Test
    fun handleAuthCallback_expiredSessionIsRejectedAndConsumed() = runBlocking {
        authManager.buildAuthorizeUrl("client-ttl").getOrThrow()
        val expiredState = prefs.oneDriveOAuthState!!
        assertTrue(authManager.hasActiveOAuthSession())

        // Advance past the 10-minute PKCE TTL.
        currentTimeMs += TimeUnit.MINUTES.toMillis(11)
        assertFalse(authManager.hasActiveOAuthSession())

        val expiredResult = authManager.handleAuthCallbackUrl(
            "zoterood://oauth/callback?code=late-code&state=$expiredState"
        )
        assertTrue(expiredResult.isFailure)
        val expiredErr = expiredResult.exceptionOrNull() as? OneDriveAuthException
        assertNotNull(expiredErr)
        assertEquals("expired_state", expiredErr!!.oauthError)
        assertFalse(expiredErr.requiresReauth)
        assertNull(prefs.oneDriveOAuthState)
        assertNull(prefs.oneDrivePkceCodeVerifier)
        assertEquals(0L, prefs.oneDriveOAuthStateCreatedAt)
        assertEquals(0, server.requestCount)

        // Start a fresh session and complete within 9 minutes -> succeeds.
        authManager.buildAuthorizeUrl("client-ttl").getOrThrow()
        val validState = prefs.oneDriveOAuthState!!
        currentTimeMs += TimeUnit.MINUTES.toMillis(9)

        server.enqueue(
            MockResponse().setResponseCode(200).setBody(
                """{"token_type":"Bearer","expires_in":3600,"access_token":"ok-acc","refresh_token":"ok-ref","scope":"Files.Read User.Read"}"""
            )
        )
        server.enqueue(
            MockResponse().setResponseCode(200).setBody("""{"displayName":"Ada","mail":"ada@example.com"}""")
        )

        val validResult = authManager.handleAuthCallbackUrl(
            "zoterood://oauth/callback?code=timely-code&state=$validState"
        )
        assertTrue("Expected timely callback to succeed: ${validResult.exceptionOrNull()}", validResult.isSuccess)
    }

    @Test
    fun handleAuthCallback_concurrentDuplicateCallbacks_exchangeExactlyOnce() = runBlocking {
        authManager.buildAuthorizeUrl("client-race").getOrThrow()
        val expectedState = prefs.oneDriveOAuthState!!

        server.enqueue(
            MockResponse()
                .setResponseCode(200)
                .setBodyDelay(80, TimeUnit.MILLISECONDS)
                .setBody(
                    """{"token_type":"Bearer","expires_in":3600,"access_token":"once-acc","refresh_token":"once-ref","scope":"Files.Read User.Read"}"""
                )
        )
        server.enqueue(
            MockResponse()
                .setResponseCode(200)
                .setBody("""{"displayName":"Grace","mail":"grace@example.com"}""")
        )

        val callbackUrl = "zoterood://oauth/callback?code=same-code&state=$expectedState"
        val results = (1..8).map {
            async(Dispatchers.Default) { authManager.handleAuthCallbackUrl(callbackUrl) }
        }.awaitAll()

        assertEquals(1, results.count { it.isSuccess })
        assertEquals(7, results.count { it.isFailure })
        results.filter { it.isFailure }.forEach { failed ->
            val err = failed.exceptionOrNull() as? OneDriveAuthException
            assertEquals("invalid_state", err?.oauthError)
        }
        // Exactly 1 /token call + 1 /me call.
        assertEquals(2, server.requestCount)
    }

    @Test
    fun handleAuthCallback_rejectsSubPathAndWrongSchemeHost_whilePreservingPkceSession() = runBlocking {
        authManager.buildAuthorizeUrl("client-path").getOrThrow()
        val expectedState = prefs.oneDriveOAuthState!!
        val expectedVerifier = prefs.oneDrivePkceCodeVerifier!!
        val expectedCreatedAt = prefs.oneDriveOAuthStateCreatedAt

        val invalidRedirects = listOf(
            "zoterood://oauth/callback/extra?code=c&state=$expectedState",
            "zoterood://oauth/callback/?code=c&state=$expectedState",
            "zoteroods://oauth/callback?code=c&state=$expectedState",
            "zoterood://evil/callback?code=c&state=$expectedState"
        )

        for (url in invalidRedirects) {
            val result = authManager.handleAuthCallbackUrl(url)
            assertTrue("Expected failure for $url", result.isFailure)
        }
        assertEquals(0, server.requestCount)
        assertEquals(expectedState, prefs.oneDriveOAuthState)
        assertEquals(expectedVerifier, prefs.oneDrivePkceCodeVerifier)
        assertEquals(expectedCreatedAt, prefs.oneDriveOAuthStateCreatedAt)
    }

    @Test
    fun tokenResponse_onlyTheRequestedReadOnlyScopesArePersistedAsVerified_andAnAbsentScopeAsUnverified() = runBlocking {
        // 1. Verified read-only scope
        authManager.buildAuthorizeUrl("client-scope").getOrThrow()
        val state1 = prefs.oneDriveOAuthState!!
        server.enqueue(tokenResponse("a1", "r1", scope = "Files.Read User.Read offline_access"))
        server.enqueue(profileResponse("U1"))
        assertTrue(
            authManager.handleAuthCallbackUrl("zoterood://oauth/callback?code=c1&state=$state1").isSuccess
        )
        assertEquals(OneDriveScopeStatus.VERIFIED_READ_ONLY, prefs.oneDriveScopeStatus)
        assertEquals(OneDriveScopeStatus.VERIFIED_READ_ONLY, prefs.settingsFlow.value.oneDriveScopeStatus)

        // 2. Refresh omits scope -> UNVERIFIED (still succeeds for consumers tenant: nothing in the
        //    response says the grant is broader than requested)
        server.enqueue(tokenResponse("a2", "r2", scope = null))
        assertTrue(authManager.forceRefreshAccessToken().isSuccess)
        assertEquals("a2", prefs.oneDriveAccessToken)
        assertEquals("r2", prefs.oneDriveRefreshToken)
        assertEquals(OneDriveScopeStatus.UNVERIFIED, prefs.oneDriveScopeStatus)
        assertTrue(authManager.accountState.value.isSignedIn)
    }

    // ---------------------------------------------------------------------------------------
    // A token response whose scope is broader than the read-only set the app requests
    // ---------------------------------------------------------------------------------------

    @Test
    fun evaluateGrantedScopeStatus_acceptsOnlyTheRequestedReadOnlyScopes() {
        fun status(raw: String?) = OneDriveAuthManager.evaluateGrantedScopeStatus(raw)

        // Exactly what the app asks for, in any order, case and spacing.
        assertEquals(OneDriveScopeStatus.VERIFIED_READ_ONLY, status("Files.Read User.Read offline_access"))
        assertEquals(
            OneDriveScopeStatus.VERIFIED_READ_ONLY,
            status("  files.read   USER.Read\tOffline_Access ")
        )
        // Absent, blank, or requested scopes that cannot read files: not verified, not broader.
        assertEquals(OneDriveScopeStatus.UNVERIFIED, status(null))
        assertEquals(OneDriveScopeStatus.UNVERIFIED, status(""))
        assertEquals(OneDriveScopeStatus.UNVERIFIED, status("   "))
        assertEquals(OneDriveScopeStatus.UNVERIFIED, status("User.Read offline_access"))

        // Anything else is a broader grant, whether it writes or merely reads more than Files.Read.
        val broaderGrants = listOf(
            "Files.ReadWrite User.Read",
            "Files.ReadWrite User.Read offline_access",
            "Files.ReadWrite.All User.Read offline_access",
            "Files.ReadWrite.AppFolder",
            "Files.ReadWrite.Selected",
            "files.read user.read offline_access Files.ReadWrite",
            "Files.Read User.Read offline_access Sites.Read.All",
            "Sites.Read.All Sites.ReadWrite.All",
            "Files.Read.All User.Read",
            "Files.Read User.Read offline_access Mail.Read",
            "Files.Read User.Read offline_access openid",
            "Files.Read User.Read offline_access email profile",
            "Files.Read User.Read offline_access Directory.Read.All",
            "https://graph.microsoft.com/Files.Read.ReadWrite.All"
        )
        broaderGrants.forEach { raw ->
            assertEquals("must be refused as broader than requested: $raw", OneDriveScopeStatus.WRITE_DETECTED, status(raw))
        }
    }

    @Test
    fun signIn_tokenResponseWithAScopeBeyondTheRequestedReadOnlySet_isRejectedAndNothingIsStored() = runBlocking {
        val broaderGrants = listOf(
            "Files.ReadWrite User.Read offline_access",
            "Files.ReadWrite.All User.Read offline_access",
            "files.read user.read offline_access Files.ReadWrite.AppFolder",
            "Files.Read User.Read offline_access Sites.Read.All",
            "Files.Read.All User.Read offline_access",
            "Files.Read User.Read offline_access Mail.Read"
        )
        // Served by path, so a response nobody asks for cannot shift the queue; the profile counter
        // proves the refused token set never gets as far as /me.
        val dispatcher = ScriptedAuthDispatcher(
            tokenResponse = { index ->
                tokenResponse("overbroad-access-$index", "overbroad-refresh-$index", scope = broaderGrants[index])
            }
        )
        server.dispatcher = dispatcher

        broaderGrants.forEachIndexed { index, scope ->
            val tag = "case $index ($scope)"
            authManager.buildAuthorizeUrl("client-overbroad-$index").getOrThrow()
            val state = prefs.oneDriveOAuthState!!

            val result = authManager.handleAuthCallbackUrl(
                "zoterood://oauth/callback?code=code-$index&state=$state"
            )

            assertTrue("$tag: sign-in must be refused", result.isFailure)
            val err = result.exceptionOrNull()
            assertTrue("$tag: an OneDriveAuthException", err is OneDriveAuthException)
            err as OneDriveAuthException
            assertEquals(tag, OneDriveAuthManager.OAUTH_ERROR_SCOPE_TOO_BROAD, err.oauthError)
            assertTrue("$tag: the user has to sign in again (after revoking)", err.requiresReauth)
            assertNull("$tag: no cause that could echo the response", err.cause)

            // The explanation says what happened and what to do about it.
            assertEquals(tag, strings[R.string.data_onedrive_auth_scope_too_broad], err.message)
            listOf("授权过宽", "只读范围", "不会保存或使用", "应用与服务权限", "撤销对本应用的授权", "重新登录")
                .forEach { part -> assertTrue("$tag: message must mention \"$part\"", err.message.orEmpty().contains(part)) }
            // …and reaches the UI unchanged through the shared sanitizer.
            assertEquals(
                tag,
                strings[R.string.data_onedrive_auth_scope_too_broad],
                SecretRedactor.userFacing(err, "fallback")
            )
            assertFalse(
                "$tag: the rejected tokens must not appear anywhere in the failure",
                err.toString().contains("overbroad-access") || err.toString().contains("overbroad-refresh")
            )

            // Not stored: neither the new tokens, nor the profile, nor the scope status.
            assertNull("$tag: access token", prefs.oneDriveAccessToken)
            assertNull("$tag: refresh token", prefs.oneDriveRefreshToken)
            assertEquals("$tag: expiry", 0L, prefs.oneDriveTokenExpiresAt)
            assertNull("$tag: profile display name", prefs.oneDriveAccountDisplayName)
            assertNull("$tag: profile email", prefs.oneDriveAccountEmail)
            assertEquals("$tag: scope status", OneDriveScopeStatus.UNVERIFIED, prefs.oneDriveScopeStatus)
            assertEquals("$tag: settings snapshot", OneDriveScopeStatus.UNVERIFIED, prefs.settingsFlow.value.oneDriveScopeStatus)
            assertFalse("$tag: settings snapshot still reports a token", prefs.settingsFlow.value.hasOneDriveToken)
            assertFalse("$tag: account state", authManager.accountState.value.isSignedIn)
            assertNull("$tag: the one-time PKCE session is consumed", prefs.oneDriveOAuthState)

            // One /token request per attempt, and no /me for a refused token set.
            assertEquals("$tag: token exchanges so far", index + 1, dispatcher.tokenRequests.get())
            assertEquals("$tag: the profile of a refused token set is never fetched", 0, dispatcher.profileRequests.get())
        }
    }

    @Test
    fun signIn_afterTheConsentIsNarrowedTheSameAccountCanSignInAgain() = runBlocking {
        val dispatcher = ScriptedAuthDispatcher(
            tokenResponse = { index ->
                if (index == 0) {
                    // The Microsoft account still hands out a broader grant than requested.
                    tokenResponse("broad-access", "broad-refresh", scope = "Files.ReadWrite User.Read offline_access")
                } else {
                    tokenResponse("narrow-access", "narrow-refresh", scope = "Files.Read User.Read offline_access")
                }
            },
            profileResponse = { profileResponse("Recover User", "recover@example.com") }
        )
        server.dispatcher = dispatcher

        authManager.buildAuthorizeUrl("client-recover").getOrThrow()
        val rejectedState = prefs.oneDriveOAuthState!!
        assertTrue(authManager.handleAuthCallbackUrl("zoterood://oauth/callback?code=b&state=$rejectedState").isFailure)
        assertNull(prefs.oneDriveAccessToken)
        assertEquals(0, dispatcher.profileRequests.get())

        // The user revokes the app in the Microsoft account and signs in again: the grant is now
        // exactly what the app asks for, and the sign-in completes normally.
        authManager.buildAuthorizeUrl("client-recover").getOrThrow()
        val acceptedState = prefs.oneDriveOAuthState!!
        val result = authManager.handleAuthCallbackUrl(
            "zoterood://oauth/callback?code=c&state=$acceptedState"
        )
        assertTrue("Expected the read-only sign-in to succeed: ${result.exceptionOrNull()}", result.isSuccess)
        assertEquals("narrow-access", prefs.oneDriveAccessToken)
        assertEquals("narrow-refresh", prefs.oneDriveRefreshToken)
        assertEquals(OneDriveScopeStatus.VERIFIED_READ_ONLY, prefs.oneDriveScopeStatus)
        assertTrue(authManager.accountState.value.isSignedIn)
        assertEquals("Recover User", authManager.accountState.value.displayName)
        assertEquals(2, dispatcher.tokenRequests.get())
        assertEquals(1, dispatcher.profileRequests.get())
    }

    @Test
    fun signIn_overbroadScope_leavesAnExistingReadOnlySessionUntouched() = runBlocking {
        completeSignIn(
            clientId = "client-keep",
            accessToken = "keep-access",
            refreshToken = "keep-refresh",
            displayName = "Keep User",
            email = "keep@example.com"
        )
        val requestsBefore = server.requestCount

        // Re-authorization (for example to switch accounts) comes back with a broader grant.
        authManager.buildAuthorizeUrl("client-keep").getOrThrow()
        val state = prefs.oneDriveOAuthState!!
        server.enqueue(tokenResponse("overbroad-access", "overbroad-refresh", scope = "Files.ReadWrite User.Read"))
        server.enqueue(profileResponse("Other Account", "other@example.com"))

        val result = authManager.handleAuthCallbackUrl("zoterood://oauth/callback?code=c&state=$state")
        assertTrue(result.isFailure)
        assertEquals(
            OneDriveAuthManager.OAUTH_ERROR_SCOPE_TOO_BROAD,
            (result.exceptionOrNull() as? OneDriveAuthException)?.oauthError
        )

        // Like any other failed re-authorization, it does not damage the session that is on the
        // device: that one was verified read-only and stays exactly as it was.
        assertEquals("keep-access", prefs.oneDriveAccessToken)
        assertEquals("keep-refresh", prefs.oneDriveRefreshToken)
        assertEquals(OneDriveScopeStatus.VERIFIED_READ_ONLY, prefs.oneDriveScopeStatus)
        assertEquals("Keep User", prefs.oneDriveAccountDisplayName)
        assertEquals("keep@example.com", prefs.oneDriveAccountEmail)
        assertTrue(authManager.accountState.value.isSignedIn)
        assertEquals("Keep User", authManager.accountState.value.displayName)
        // One /token request; the refused token set never got as far as /me.
        assertEquals(requestsBefore + 1, server.requestCount)
    }

    @Test
    fun refresh_tokenResponseWithAScopeBeyondTheRequestedReadOnlySet_requiresSignInAgain_andDropsTheWholeSession() = runBlocking {
        completeSignIn(
            clientId = "client-refresh",
            accessToken = "good-access",
            refreshToken = "good-refresh",
            displayName = "Refresh User",
            email = "refresh@example.com"
        )
        assertTrue(authManager.accountState.value.isSignedIn)
        val requestsBefore = server.requestCount

        server.enqueue(
            tokenResponse("overbroad-access", "overbroad-refresh", scope = "Files.Read User.Read offline_access Files.ReadWrite")
        )
        val result = authManager.forceRefreshAccessToken()

        assertTrue("a broader grant must not produce an access token", result.isFailure)
        val err = result.exceptionOrNull()
        assertTrue(err is OneDriveAuthException)
        err as OneDriveAuthException
        assertEquals(OneDriveAuthManager.OAUTH_ERROR_SCOPE_TOO_BROAD, err.oauthError)
        assertTrue("handled as 'sign in again'", err.requiresReauth)
        assertEquals(strings[R.string.data_onedrive_auth_scope_too_broad], err.message)
        assertFalse(err.toString().contains("overbroad-access"))
        assertEquals("one refresh request, nothing else", requestsBefore + 1, server.requestCount)

        // The tokens that came back are discarded, and so is the session that asked for them: its
        // grant is evidently broader than the app is willing to use, and it cannot be narrowed
        // from inside the app.
        assertNull(prefs.oneDriveAccessToken)
        assertNull(prefs.oneDriveRefreshToken)
        assertEquals(0L, prefs.oneDriveTokenExpiresAt)
        assertNull(prefs.oneDriveAccountDisplayName)
        assertNull(prefs.oneDriveAccountEmail)
        // No "signed in with a write grant" state is left behind for the Settings badge to show.
        assertEquals(OneDriveScopeStatus.UNVERIFIED, prefs.oneDriveScopeStatus)
        assertEquals(OneDriveScopeStatus.UNVERIFIED, prefs.settingsFlow.value.oneDriveScopeStatus)
        assertFalse(prefs.settingsFlow.value.hasOneDriveToken)
        assertFalse(authManager.accountState.value.isSignedIn)
        assertEquals("client-refresh", prefs.oneDriveClientId)

        // The rejected grant is not retried either: the next request is an ordinary signed-out
        // failure and sends nothing.
        val next = authManager.getValidAccessToken()
        assertTrue(next.isFailure)
        assertEquals("not_signed_in", (next.exceptionOrNull() as? OneDriveAuthException)?.oauthError)
        val nextRefresh = authManager.forceRefreshAccessToken()
        assertTrue(nextRefresh.isFailure)
        assertEquals("not_signed_in", (nextRefresh.exceptionOrNull() as? OneDriveAuthException)?.oauthError)
        assertEquals(requestsBefore + 1, server.requestCount)
    }

    @Test
    fun refresh_overbroadScopeAfterAnExpiredAccessToken_isHandledTheSameWay() = runBlocking {
        // The everyday shape: the access token has run out, so an ordinary token request refreshes.
        prefs.oneDriveClientId = "client-expired"
        prefs.oneDriveAccessToken = "expired-access"
        prefs.oneDriveRefreshToken = "expired-refresh"
        prefs.oneDriveTokenExpiresAt = currentTimeMs - 1_000L
        prefs.oneDriveAccountEmail = "expired@example.com"
        prefs.oneDriveScopeStatus = OneDriveScopeStatus.VERIFIED_READ_ONLY

        server.enqueue(tokenResponse("overbroad-access", "overbroad-refresh", scope = "Sites.Read.All User.Read"))

        val result = authManager.getValidAccessToken()

        assertTrue(result.isFailure)
        val err = result.exceptionOrNull() as? OneDriveAuthException
        assertEquals(OneDriveAuthManager.OAUTH_ERROR_SCOPE_TOO_BROAD, err?.oauthError)
        assertTrue(err!!.requiresReauth)
        assertNull(prefs.oneDriveAccessToken)
        assertNull(prefs.oneDriveRefreshToken)
        assertNull(prefs.oneDriveAccountEmail)
        assertFalse(authManager.accountState.value.isSignedIn)
        assertEquals(1, server.requestCount)
    }

    /** What an earlier version left behind: write-scoped tokens that it only badged. */
    private fun storeLegacyOverbroadSession() {
        prefs.oneDriveClientId = "client-legacy"
        prefs.oneDriveAccessToken = "legacy-broad-access"
        prefs.oneDriveRefreshToken = "legacy-broad-refresh"
        prefs.oneDriveTokenExpiresAt = currentTimeMs + TimeUnit.HOURS.toMillis(1)
        prefs.oneDriveAccountDisplayName = "Legacy User"
        prefs.oneDriveAccountEmail = "legacy@example.com"
        prefs.oneDriveScopeStatus = OneDriveScopeStatus.WRITE_DETECTED
    }

    private fun assertLegacySessionIsGone() {
        assertNull("access token", prefs.oneDriveAccessToken)
        assertNull("refresh token", prefs.oneDriveRefreshToken)
        assertEquals(0L, prefs.oneDriveTokenExpiresAt)
        assertNull(prefs.oneDriveAccountDisplayName)
        assertNull(prefs.oneDriveAccountEmail)
        assertEquals(OneDriveScopeStatus.UNVERIFIED, prefs.oneDriveScopeStatus)
        assertEquals(OneDriveScopeStatus.UNVERIFIED, prefs.settingsFlow.value.oneDriveScopeStatus)
        assertFalse(prefs.settingsFlow.value.hasOneDriveToken)
        // The Client ID is configuration, not a credential: it stays, so signing in again is one tap.
        assertEquals("client-legacy", prefs.oneDriveClientId)
    }

    @Test
    fun storedSessionWithAnOverbroadGrant_isDroppedAsSoonAsTheManagerStarts() = runBlocking {
        storeLegacyOverbroadSession()

        val upgradedManager = newManager()
        assertFalse("not signed in from the first moment", upgradedManager.accountState.value.isSignedIn)
        assertLegacySessionIsGone()

        // Nothing of it is used or refreshed afterwards.
        val token = upgradedManager.getValidAccessToken()
        assertTrue(token.isFailure)
        assertEquals("not_signed_in", (token.exceptionOrNull() as? OneDriveAuthException)?.oauthError)
        assertEquals(0, server.requestCount)
    }

    @Test
    fun storedSessionWithAnOverbroadGrant_isNeverUsedOrRefreshed_evenWhenTheAccessTokenLooksFresh() = runBlocking {
        // The manager already exists when the broader grant lands in storage (a build that still
        // kept such tokens sharing the same storage). The access token is still "valid" for an hour.
        storeLegacyOverbroadSession()

        val token = authManager.getValidAccessToken()

        assertTrue("a fresh-looking access token with a broader grant must not be handed out", token.isFailure)
        val err = token.exceptionOrNull() as? OneDriveAuthException
        assertEquals(OneDriveAuthManager.OAUTH_ERROR_SCOPE_TOO_BROAD, err?.oauthError)
        assertTrue(err!!.requiresReauth)
        assertEquals(strings[R.string.data_onedrive_auth_scope_too_broad], err.message)
        assertFalse(authManager.accountState.value.isSignedIn)
        assertLegacySessionIsGone()
        assertEquals("nothing may be sent with or for the broader grant", 0, server.requestCount)

        // A forced refresh does not resurrect it either.
        val refresh = authManager.forceRefreshAccessToken()
        assertTrue(refresh.isFailure)
        assertEquals("not_signed_in", (refresh.exceptionOrNull() as? OneDriveAuthException)?.oauthError)
        assertEquals(0, server.requestCount)
    }

    @Test
    fun storedReadOnlySession_isNotTouchedByTheOverbroadGrantCheck() = runBlocking {
        // The guard must key on the scope status, not on the mere presence of tokens.
        completeSignIn(
            clientId = "client-fine",
            accessToken = "fine-access",
            refreshToken = "fine-refresh",
            displayName = "Fine User",
            email = "fine@example.com"
        )
        val requestsBefore = server.requestCount
        val restartedManager = newManager()
        assertTrue(restartedManager.accountState.value.isSignedIn)
        assertEquals("fine-access", restartedManager.getValidAccessToken().getOrThrow())
        assertEquals("fine-refresh", prefs.oneDriveRefreshToken)
        assertEquals(OneDriveScopeStatus.VERIFIED_READ_ONLY, prefs.oneDriveScopeStatus)
        // The restart dropped nothing and the still-valid token is reused: no request was made.
        assertEquals(requestsBefore, server.requestCount)
    }

    /** An OkHttp client that cannot open a socket: a guard that fails shows up as the wrong failure. */
    private fun offlineClient(): OkHttpClient = OkHttpClient.Builder()
        .callTimeout(5, TimeUnit.SECONDS)
        .dns(object : Dns {
            override fun lookup(hostname: String): List<InetAddress> =
                throw UnknownHostException("network access is disabled in this test")
        })
        .build()

    private fun nonGetRequests(url: String): List<Pair<String, Request>> =
        listOf("POST", "PUT", "PATCH", "DELETE", "HEAD").map { method ->
            val body = if (method == "DELETE" || method == "HEAD") null else "{}".toRequestBody()
            method to Request.Builder().url(url).method(method, body).build()
        }

    @Test
    fun graphMeClient_refusesEveryNonGetRequest_includingForTheProductionHost() {
        // Default endpoints: the real Graph host, on a client that cannot reach the network.
        val productionManager = OneDriveAuthManager(prefs, offlineClient(), strings = strings)
        assertEquals("https://graph.microsoft.com/v1.0/me", OneDriveAuthManager.DEFAULT_GRAPH_ME_ENDPOINT)

        for ((method, request) in nonGetRequests(OneDriveAuthManager.DEFAULT_GRAPH_ME_ENDPOINT)) {
            try {
                productionManager.graphMeHttpClient.newCall(request).execute().use { }
                fail("Expected the read-only guard to block $method to Graph")
            } catch (blocked: IOException) {
                assertTrue(
                    "$method must be refused by the read-only guard, got: $blocked",
                    blocked.message.orEmpty().contains("read-only", ignoreCase = true)
                )
                assertFalse(
                    "the refusal must name the method only",
                    blocked.message.orEmpty().contains("graph.microsoft.com")
                )
            }
        }

        // The guard is installed on both layers of the /me client…
        assertTrue(productionManager.graphMeHttpClient.interceptors.any { it is GraphReadOnlyInterceptor })
        assertTrue(productionManager.graphMeHttpClient.networkInterceptors.any { it is GraphReadOnlyInterceptor })
        // …and not on the token client, whose POST to the token endpoint is the one exception.
        assertFalse(productionManager.tokenHttpClient.interceptors.any { it is GraphReadOnlyInterceptor })
        assertFalse(productionManager.tokenHttpClient.networkInterceptors.any { it is GraphReadOnlyInterceptor })
    }

    @Test
    fun graphMeClient_stillFetchesTheProfileWithGet() = runBlocking {
        completeSignIn(
            clientId = "client-profile",
            accessToken = "profile-access",
            refreshToken = "profile-refresh",
            displayName = "Profile User",
            email = "profile@example.com"
        )
        val tokenRequest = server.takeRequest(5, TimeUnit.SECONDS)!! // the code exchange
        assertEquals("POST", tokenRequest.method)
        val meRequest = server.takeRequest(5, TimeUnit.SECONDS)!!
        assertEquals("/v1.0/me", meRequest.requestUrl?.encodedPath)
        assertEquals("GET", meRequest.method)
        assertEquals("Bearer profile-access", meRequest.getHeader("Authorization"))
        assertEquals("Profile User", authManager.accountState.value.displayName)
    }

    private fun newManager(): OneDriveAuthManager = OneDriveAuthManager(
        prefs = prefs,
        okHttpClient = OkHttpClient(),
        tokenEndpoint = server.url("/consumers/oauth2/v2.0/token").toString(),
        graphMeEndpoint = server.url("/v1.0/me").toString(),
        strings = strings
    ).apply { clock = { currentTimeMs } }

    private fun tokenResponse(accessToken: String, refreshToken: String, scope: String?): MockResponse =
        MockResponse().setResponseCode(200).setBody(
            buildString {
                append("{\"token_type\":\"Bearer\",\"expires_in\":3600,")
                append("\"access_token\":\"$accessToken\",\"refresh_token\":\"$refreshToken\"")
                if (scope != null) append(",\"scope\":\"$scope\"")
                append("}")
            }
        )

    private fun profileResponse(displayName: String, email: String? = null): MockResponse =
        MockResponse().setResponseCode(200).setBody(
            if (email == null) """{"displayName":"$displayName"}""" else """{"displayName":"$displayName","mail":"$email"}"""
        )

    @Test
    fun tokenResponse_nonBearerTypeIsRejected() = runBlocking {
        authManager.buildAuthorizeUrl("client-type").getOrThrow()
        val state = prefs.oneDriveOAuthState!!
        server.enqueue(
            MockResponse().setResponseCode(200).setBody(
                """{"token_type":"Basic","expires_in":3600,"access_token":"bad-type-token","refresh_token":"r1"}"""
            )
        )

        val result = authManager.handleAuthCallbackUrl("zoterood://oauth/callback?code=c&state=$state")
        assertTrue(result.isFailure)
        val err = result.exceptionOrNull() as? OneDriveAuthException
        assertNotNull(err)
        assertEquals("token_type_invalid", err!!.oauthError)
        assertTrue(err.requiresReauth)
        assertNull(prefs.oneDriveAccessToken)
    }

    @Test
    fun handleAuthCallback_reauthorizationClearsStaleAccountAndRefreshToken() = runBlocking {
        // Pre-populate old account session.
        prefs.oneDriveAccessToken = "old-access"
        prefs.oneDriveRefreshToken = "old-refresh"
        prefs.oneDriveAccountDisplayName = "Old Account"
        prefs.oneDriveAccountEmail = "old@example.com"

        authManager.buildAuthorizeUrl("client-switch").getOrThrow()
        val state = prefs.oneDriveOAuthState!!

        // New token response has NO refresh_token, and /me fails with 500.
        server.enqueue(
            MockResponse().setResponseCode(200).setBody(
                """{"token_type":"Bearer","expires_in":3600,"access_token":"new-access"}"""
            )
        )
        server.enqueue(MockResponse().setResponseCode(500).setBody("""{"error":"server_error"}"""))

        val result = authManager.handleAuthCallbackUrl("zoterood://oauth/callback?code=new-code&state=$state")
        assertTrue(result.isSuccess)
        assertEquals("new-access", prefs.oneDriveAccessToken)
        assertNull("Old refresh token must not survive re-authorization", prefs.oneDriveRefreshToken)
        assertNull("Old display name must be cleared when /me fails", prefs.oneDriveAccountDisplayName)
        assertNull("Old email must be cleared when /me fails", prefs.oneDriveAccountEmail)
        assertNull(authManager.accountState.value.email)
        assertNull(authManager.accountState.value.displayName)
    }

    @Test
    fun clientIdChange_invalidatesTokensProfileAndPendingSessionWithoutNetwork() = runBlocking {
        completeSignIn(
            clientId = "client-alpha",
            accessToken = "alpha-access",
            refreshToken = "alpha-refresh",
            displayName = "Alpha User",
            email = "alpha@example.com"
        )
        assertEquals(OneDriveScopeStatus.VERIFIED_READ_ONLY, prefs.oneDriveScopeStatus)
        assertTrue(authManager.accountState.value.isSignedIn)

        // A pending sign-in for the old application is on disk when the settings save switches IDs.
        authManager.buildAuthorizeUrl("client-alpha").getOrThrow()
        val pendingState = prefs.oneDriveOAuthState!!
        assertNotNull(prefs.oneDrivePkceCodeVerifier)
        val requestsBeforeSwitch = server.requestCount

        // The settings-save path writes AppPreferences directly, outside OneDriveAuthManager.
        prefs.oneDriveClientId = "client-beta"

        val tokenResult = authManager.getValidAccessToken()
        assertTrue(tokenResult.isFailure)
        val err = tokenResult.exceptionOrNull() as? OneDriveAuthException
        assertNotNull(err)
        assertEquals("client_id_changed", err!!.oauthError)
        assertTrue(err.requiresReauth)
        assertEquals(
            "Tokens bound to the previous Azure application must never reach the network",
            requestsBeforeSwitch,
            server.requestCount
        )

        assertNull(prefs.oneDriveAccessToken)
        assertNull(prefs.oneDriveRefreshToken)
        assertEquals(0L, prefs.oneDriveTokenExpiresAt)
        assertNull(prefs.oneDriveAccountDisplayName)
        assertNull(prefs.oneDriveAccountEmail)
        assertEquals(OneDriveScopeStatus.UNVERIFIED, prefs.oneDriveScopeStatus)
        assertNull("Pending PKCE state from the old application must be dropped", prefs.oneDriveOAuthState)
        assertNull("PKCE verifier from the old application must be dropped", prefs.oneDrivePkceCodeVerifier)
        assertEquals(0L, prefs.oneDriveOAuthStateCreatedAt)
        assertFalse(authManager.hasActiveOAuthSession())
        assertFalse(authManager.accountState.value.isSignedIn)
        assertFalse(prefs.settingsFlow.value.hasOneDriveToken)

        // The old callback link is inert: neither the non-consuming pre-check nor the handler
        // may accept it after the Client ID moved.
        assertEquals(
            OAuthCallbackRejection.NO_SESSION,
            authManager.classifyPendingOAuthCallbackUrl("zoterood://oauth/callback?code=old&state=$pendingState")
        )
        val lateCallback = authManager.handleAuthCallbackUrl(
            "zoterood://oauth/callback?code=old&state=$pendingState"
        )
        assertTrue(lateCallback.isFailure)
        assertEquals(requestsBeforeSwitch, server.requestCount)
    }

    @Test
    fun clientIdChange_rejectsPendingCallbackIssuedForPreviousApplication() = runBlocking {
        authManager.buildAuthorizeUrl("client-alpha").getOrThrow()
        val oldState = prefs.oneDriveOAuthState!!
        assertNotNull(prefs.oneDrivePkceCodeVerifier)

        prefs.oneDriveClientId = "client-beta"

        val result = authManager.handleAuthCallbackUrl(
            "zoterood://oauth/callback?code=old-app-code&state=$oldState"
        )
        assertTrue(result.isFailure)
        val err = result.exceptionOrNull() as? OneDriveAuthException
        assertNotNull(err)
        assertEquals("client_id_changed", err!!.oauthError)
        assertTrue(err.requiresReauth)
        assertEquals(
            "No code exchange may be attempted for the previous application",
            0,
            server.requestCount
        )
        assertNull(prefs.oneDriveOAuthState)
        assertNull(prefs.oneDrivePkceCodeVerifier)
        assertEquals(0L, prefs.oneDriveOAuthStateCreatedAt)
        assertNull(prefs.oneDriveAccessToken)
        assertNull(prefs.oneDriveRefreshToken)
        assertEquals("client-beta", prefs.oneDriveClientId)
    }

    @Test
    fun buildAuthorizeUrl_withDifferentClientId_clearsPreviousSessionAndStartsFreshPending() = runBlocking {
        completeSignIn(
            clientId = "client-alpha",
            accessToken = "alpha-access",
            refreshToken = "alpha-refresh",
            displayName = "Alpha User",
            email = "alpha@example.com"
        )
        // Leave an abandoned pending sign-in for the old application behind as well.
        authManager.buildAuthorizeUrl("client-alpha").getOrThrow()
        val oldState = prefs.oneDriveOAuthState!!
        val oldVerifier = prefs.oneDrivePkceCodeVerifier!!
        val requestsBeforeSwitch = server.requestCount

        // The settings screen saves the new ID and the user taps "sign in": the manager must
        // discard the old application's tokens/profile/pending before issuing the new URL.
        val authorizeUrl = authManager.buildAuthorizeUrl("client-beta").getOrThrow()
        val newState = prefs.oneDriveOAuthState!!
        val newVerifier = prefs.oneDrivePkceCodeVerifier!!

        assertTrue("Authorize URL must carry the new Client ID", authorizeUrl.contains("client_id=client-beta"))
        assertTrue("Authorize URL must carry the new CSRF state", authorizeUrl.contains("state=$newState"))
        assertEquals("client-beta", prefs.oneDriveClientId)
        assertTrue("New PKCE session must be active", authManager.hasActiveOAuthSession())
        assertNotEquals(oldState, newState)
        assertNotEquals(oldVerifier, newVerifier)
        assertEquals(requestsBeforeSwitch, server.requestCount)

        assertNull(prefs.oneDriveAccessToken)
        assertNull(prefs.oneDriveRefreshToken)
        assertEquals(0L, prefs.oneDriveTokenExpiresAt)
        assertNull(prefs.oneDriveAccountDisplayName)
        assertNull(prefs.oneDriveAccountEmail)
        assertEquals(OneDriveScopeStatus.UNVERIFIED, prefs.oneDriveScopeStatus)
        assertFalse(authManager.accountState.value.isSignedIn)

        // The fresh session for the new application completes normally.
        server.enqueue(
            MockResponse().setResponseCode(200).setBody(
                """{"token_type":"Bearer","expires_in":3600,"access_token":"beta-access","refresh_token":"beta-refresh","scope":"Files.Read User.Read offline_access"}"""
            )
        )
        server.enqueue(
            MockResponse().setResponseCode(200).setBody(
                """{"displayName":"Beta User","mail":"beta@example.com"}"""
            )
        )
        val callback = authManager.handleAuthCallbackUrl(
            "zoterood://oauth/callback?code=beta-code&state=$newState"
        )
        assertTrue("New application callback should succeed: ${callback.exceptionOrNull()}", callback.isSuccess)
        assertEquals("beta-access", prefs.oneDriveAccessToken)
        assertEquals("beta-refresh", prefs.oneDriveRefreshToken)
        assertEquals("Beta User", prefs.oneDriveAccountDisplayName)
    }

    @Test
    fun sameClientIdResaved_keepsTokensProfileAndPendingSession() = runBlocking {
        completeSignIn(
            clientId = "client-alpha",
            accessToken = "alpha-access",
            refreshToken = "alpha-refresh",
            displayName = "Alpha User",
            email = "alpha@example.com"
        )
        val requestsAfterSignIn = server.requestCount

        // Exact re-save (settings UI saving the unchanged value) keeps the live session.
        prefs.oneDriveClientId = "client-alpha"
        val tokenResult = authManager.getValidAccessToken()
        assertTrue(tokenResult.isSuccess)
        assertEquals("alpha-access", tokenResult.getOrThrow())
        assertEquals("alpha-refresh", prefs.oneDriveRefreshToken)
        assertEquals("Alpha User", prefs.oneDriveAccountDisplayName)
        assertEquals("alpha@example.com", prefs.oneDriveAccountEmail)
        assertEquals(
            "Re-saving the same Client ID must not force a refresh",
            requestsAfterSignIn,
            server.requestCount
        )

        // A pending sign-in also survives; Azure client IDs are case-insensitive GUIDs.
        authManager.buildAuthorizeUrl("client-alpha").getOrThrow()
        val state = prefs.oneDriveOAuthState!!
        val verifier = prefs.oneDrivePkceCodeVerifier!!
        prefs.oneDriveClientId = "CLIENT-Alpha"

        assertTrue(
            "Case-only Client ID re-save must keep the pending PKCE session",
            authManager.hasActiveOAuthSession()
        )
        assertEquals(state, prefs.oneDriveOAuthState)
        assertEquals(verifier, prefs.oneDrivePkceCodeVerifier)

        server.enqueue(
            MockResponse().setResponseCode(200).setBody(
                """{"token_type":"Bearer","expires_in":3600,"access_token":"alpha-access-2","refresh_token":"alpha-refresh-2","scope":"Files.Read User.Read offline_access"}"""
            )
        )
        server.enqueue(
            MockResponse().setResponseCode(200).setBody(
                """{"displayName":"Alpha User","mail":"alpha@example.com"}"""
            )
        )

        val callback = authManager.handleAuthCallbackUrl(
            "zoterood://oauth/callback?code=same-app&state=$state"
        )
        assertTrue(
            "Same-Client-ID callback should complete: ${callback.exceptionOrNull()}",
            callback.isSuccess
        )
        assertEquals("alpha-access-2", prefs.oneDriveAccessToken)
        assertEquals("alpha-refresh-2", prefs.oneDriveRefreshToken)
    }

    @Test
    fun lateAuthorizationCodeResponse_afterClientIdChange_isDiscardedWithoutWritingTokensOrProfile() = runBlocking {
        val tokenArrived = CountDownLatch(1)
        val releaseToken = CountDownLatch(1)
        server.dispatcher = GatedTokenDispatcher(
            tokenBody = """{"token_type":"Bearer","expires_in":3600,"access_token":"late-access","refresh_token":"late-refresh"}""",
            profileBody = """{"displayName":"Late Profile","mail":"late@example.com"}""",
            tokenArrived = tokenArrived,
            releaseToken = releaseToken
        )

        authManager.buildAuthorizeUrl("client-old").getOrThrow()
        val state = prefs.oneDriveOAuthState!!

        try {
            val pending = async(Dispatchers.IO) {
                authManager.handleAuthCallbackUrl("zoterood://oauth/callback?code=old-code&state=$state")
            }
            assertTrue("Token exchange was not sent", tokenArrived.await(10, TimeUnit.SECONDS))

            // The settings save switches the Azure application while the exchange is on the wire.
            prefs.oneDriveClientId = "client-new"
            releaseToken.countDown()

            val result = pending.await()
            assertTrue(result.isFailure)
            val err = result.exceptionOrNull() as? OneDriveAuthException
            assertNotNull(err)
            assertEquals("session_invalidated", err!!.oauthError)
            assertTrue(err.requiresReauth)

            assertNull("Late exchange must not write an access token", prefs.oneDriveAccessToken)
            assertNull("Late exchange must not write a refresh token", prefs.oneDriveRefreshToken)
            assertNull("Late exchange must not write profile display name", prefs.oneDriveAccountDisplayName)
            assertNull("Late exchange must not write profile email", prefs.oneDriveAccountEmail)
            assertEquals(0L, prefs.oneDriveTokenExpiresAt)
            assertFalse(authManager.accountState.value.isSignedIn)
            // One /token + one /me request were made, but neither response was committed.
            assertEquals(2, server.requestCount)
        } finally {
            releaseToken.countDown()
        }
    }

    @Test
    fun lateAuthorizationCodeResponse_afterTheUsersSignOut_isDiscardedWithoutSigningIn() = runBlocking {
        val tokenArrived = CountDownLatch(1)
        val releaseToken = CountDownLatch(1)
        server.dispatcher = GatedTokenDispatcher(
            tokenBody = """{"token_type":"Bearer","expires_in":3600,"access_token":"late-access","refresh_token":"late-refresh"}""",
            profileBody = """{"displayName":"Late Profile","mail":"late@example.com"}""",
            tokenArrived = tokenArrived,
            releaseToken = releaseToken
        )

        authManager.buildAuthorizeUrl("client-signout").getOrThrow()
        val state = prefs.oneDriveOAuthState!!

        try {
            val pending = async(Dispatchers.IO) {
                authManager.handleAuthCallbackUrl("zoterood://oauth/callback?code=late-code&state=$state")
            }
            assertTrue("Token exchange was not sent", tokenArrived.await(10, TimeUnit.SECONDS))

            // The user signs out for good while the exchange is on the wire. The exchange holds no
            // lock here (refreshMutex is taken only to commit), so the sign-out ends the session and
            // advances sessionGeneration before the token response is let through.
            assertEquals(OneDriveSignOut.SIGNED_OUT, authManager.signOutForGood())
            releaseToken.countDown()

            val result = pending.await()
            assertTrue(result.isFailure)
            val err = result.exceptionOrNull() as? OneDriveAuthException
            assertNotNull(err)
            assertEquals("session_invalidated", err!!.oauthError)
            assertTrue(err.requiresReauth)

            assertNull("Late exchange must not write an access token", prefs.oneDriveAccessToken)
            assertNull("Late exchange must not write a refresh token", prefs.oneDriveRefreshToken)
            assertEquals(0L, prefs.oneDriveTokenExpiresAt)
            assertNull("Late exchange must not write profile display name", prefs.oneDriveAccountDisplayName)
            assertNull("Late exchange must not write profile email", prefs.oneDriveAccountEmail)
            assertFalse(authManager.accountState.value.isSignedIn)
        } finally {
            releaseToken.countDown()
        }
    }

    @Test
    fun lateRefreshResponse_afterClientIdChange_isDiscardedWithoutRevivingSession() = runBlocking {
        prefs.oneDriveClientId = "client-old"
        prefs.oneDriveAccessToken = "old-access"
        prefs.oneDriveRefreshToken = "old-refresh"
        prefs.oneDriveTokenExpiresAt = currentTimeMs - 1_000L

        val tokenArrived = CountDownLatch(1)
        val releaseToken = CountDownLatch(1)
        server.dispatcher = GatedTokenDispatcher(
            tokenBody = """{"token_type":"Bearer","expires_in":3600,"access_token":"late-refreshed-access","refresh_token":"late-refreshed-refresh"}""",
            profileBody = """{"displayName":"Unused"}""",
            tokenArrived = tokenArrived,
            releaseToken = releaseToken
        )

        try {
            val pending = async(Dispatchers.IO) { authManager.forceRefreshAccessToken() }
            assertTrue("Refresh request was not sent", tokenArrived.await(10, TimeUnit.SECONDS))

            prefs.oneDriveClientId = "client-new"
            releaseToken.countDown()

            val result = pending.await()
            assertTrue(result.isFailure)
            val err = result.exceptionOrNull() as? OneDriveAuthException
            assertNotNull(err)
            assertEquals("session_invalidated", err!!.oauthError)
            assertTrue(err.requiresReauth)

            assertNull("Late refresh must not write an access token", prefs.oneDriveAccessToken)
            assertNull("Late refresh must not write a refresh token", prefs.oneDriveRefreshToken)
            assertEquals(0L, prefs.oneDriveTokenExpiresAt)
            assertEquals(OneDriveScopeStatus.UNVERIFIED, prefs.oneDriveScopeStatus)
            assertFalse(authManager.accountState.value.isSignedIn)
            assertEquals(1, server.requestCount)
        } finally {
            releaseToken.countDown()
        }
    }

    @Test
    fun tokenEndpoint_307RedirectIsNotFollowed_andClientDisablesRetries() = runBlocking {
        assertFalse(authManager.tokenHttpClient.followRedirects)
        assertFalse(authManager.tokenHttpClient.followSslRedirects)
        assertFalse(authManager.tokenHttpClient.retryOnConnectionFailure)

        val redirectTarget = MockWebServer()
        redirectTarget.start()
        try {
            authManager.buildAuthorizeUrl("client-redir").getOrThrow()
            val state = prefs.oneDriveOAuthState!!

            server.enqueue(
                MockResponse()
                    .setResponseCode(307)
                    .addHeader("Location", redirectTarget.url("/consumed-secret").toString())
            )
            redirectTarget.enqueue(MockResponse().setResponseCode(200).setBody("{}"))

            val result = authManager.handleAuthCallbackUrl("zoterood://oauth/callback?code=c&state=$state")
            assertTrue(result.isFailure)
            assertEquals(
                "307 redirect on /token must never be followed",
                0,
                redirectTarget.requestCount
            )
        } finally {
            redirectTarget.shutdown()
        }
    }

    @Test
    fun tokenResponse_malformedJson_failureCarriesNoCauseOrTokenFragment() = runBlocking {
        authManager.buildAuthorizeUrl("client-badjson").getOrThrow()
        val state = prefs.oneDriveOAuthState!!
        server.enqueue(
            MockResponse()
                .setResponseCode(200)
                .setBody("""{"access_token":"LEAK_TOKEN_XYZ_999","broken""")
        )

        val result = authManager.handleAuthCallbackUrl("zoterood://oauth/callback?code=c&state=$state")
        assertTrue(result.isFailure)
        val err = result.exceptionOrNull()
        assertNotNull(err)
        assertNull("Parse failure must drop SerializationException cause", err!!.cause)
        assertFalse(err.message.orEmpty().contains("LEAK_TOKEN_XYZ_999"))
        assertFalse(err.toString().contains("LEAK_TOKEN_XYZ_999"))
    }

    @Test
    fun sanitizeOAuthErrorCode_stripsControlCharsAndTruncates() {
        val dirty = "access_denied\r\n<script>=bad&evil_" + "a".repeat(100)
        val cleaned = OneDriveAuthManager.sanitizeOAuthErrorCode(dirty)
        assertTrue(cleaned.length <= 64)
        assertTrue(cleaned.all { it.isLetterOrDigit() || it == '_' || it == '.' || it == '-' })
        assertTrue(cleaned.startsWith("access_deniedscriptbadevil_"))
    }

    @Test
    fun appPreferences_keystoreRuntimeFailureFallsBackToMemoryOnly_withoutWritingPlaintext() {
        val generalStore = InMemoryGeneralPrefsStore()
        // Throw a confirmed-corrupt failure (AEADBadTagException): a plain GeneralSecurityException
        // is treated as possibly transient and deliberately does not switch to memory-only.
        val throwingStore = object : SecretStore {
            override val strings = this@OAuthSessionLifecycleTest.strings
            override val isHardwareBackedPersistent: Boolean = true
            override val isInsideSecureHardware: Boolean = true
            override fun getString(key: String): String? = throw AEADBadTagException("Keystore key invalidated")
            override fun putString(key: String, value: String?) = throw AEADBadTagException("Encrypt failed")
            override fun getLong(key: String, defaultValue: Long): Long = throw AEADBadTagException("Decrypt failed")
            override fun putLong(key: String, value: Long) = throw AEADBadTagException("Encrypt failed")
            override fun removeKeys(vararg keys: String) = throw AEADBadTagException("Remove failed")
            override fun clearAll() = throw AEADBadTagException("Clear failed")
        }

        // Constructor calls readSnapshot() immediately -> must NOT crash.
        val resilientPrefs = AppPreferences.createForTesting(
            secretStore = throwingStore,
            generalStore = generalStore,
            strings = strings
        )

        assertFalse(resilientPrefs.isSecureStorageAvailable)
        assertFalse(resilientPrefs.isHardwareBackedKeystore)
        assertNotNull(resilientPrefs.secureStorageError)
        assertFalse(resilientPrefs.settingsFlow.value.isSecureStorageAvailable)

        // Subsequent writes work in volatile memory and NEVER touch generalStore.
        resilientPrefs.zoteroApiKey = "SECRET_ZOTERO_MEMORY_ONLY"
        assertEquals("SECRET_ZOTERO_MEMORY_ONLY", resilientPrefs.zoteroApiKey)
        assertNull(generalStore.getString("zotero_api_key"))
    }

    @Test
    fun appPreferences_clearAllSecretsWipesCloudConfigAndKeepsUiPreferences() {
        val testPrefs = AppPreferences.createForTesting(strings = strings)

        testPrefs.zoteroApiKey = "KEY_123456"
        testPrefs.oneDriveClientId = "cid-123"
        testPrefs.oneDriveBasePath = "Custom/Zotero"
        testPrefs.localStorageMirrorPath = "content://com.android.externalstorage/tree/primary"
        testPrefs.oneDriveScopeStatus = OneDriveScopeStatus.VERIFIED_READ_ONLY
        testPrefs.oneDriveOAuthState = "state-1"
        testPrefs.oneDriveOAuthStateCreatedAt = 123_456L

        testPrefs.clearAllSecrets()

        assertNull(testPrefs.zoteroApiKey)
        assertNull(testPrefs.oneDriveClientId)
        assertEquals(AppPreferences.DEFAULT_ONEDRIVE_BASE_PATH, testPrefs.oneDriveBasePath)
        assertEquals("", testPrefs.localStorageMirrorPath)
        assertEquals(OneDriveScopeStatus.UNVERIFIED, testPrefs.oneDriveScopeStatus)
        assertEquals(0L, testPrefs.oneDriveOAuthStateCreatedAt)
        assertFalse(testPrefs.settingsFlow.value.hasOneDriveToken)
    }

    @Test
    fun isValidPendingOAuthCallbackUrl_preValidatesStateAndTtlWithoutConsumingActiveSession() = runBlocking {
        // No session active -> rejected
        assertFalse(authManager.isValidPendingOAuthCallbackUrl("zoterood://oauth/callback?code=c&state=any"))

        authManager.buildAuthorizeUrl("client-precheck").getOrThrow()
        val expectedState = prefs.oneDriveOAuthState!!
        val expectedVerifier = prefs.oneDrivePkceCodeVerifier!!

        // Forged state, missing state, or wrong path must be rejected WITHOUT clearing the active PKCE session.
        assertFalse(authManager.isValidPendingOAuthCallbackUrl("zoterood://oauth/callback?code=c&state=forged"))
        assertFalse(authManager.isValidPendingOAuthCallbackUrl("zoterood://oauth/callback?error=access_denied"))
        assertFalse(authManager.isValidPendingOAuthCallbackUrl("zoterood://oauth/callback/extra?code=c&state=$expectedState"))
        assertEquals(expectedState, prefs.oneDriveOAuthState)
        assertEquals(expectedVerifier, prefs.oneDrivePkceCodeVerifier)

        // Matching state within TTL passes pre-check WITHOUT consuming the session.
        assertTrue(authManager.isValidPendingOAuthCallbackUrl("zoterood://oauth/callback?code=c&state=$expectedState"))
        assertEquals(expectedState, prefs.oneDriveOAuthState)
        assertEquals(expectedVerifier, prefs.oneDrivePkceCodeVerifier)

        // Advance past 10-minute TTL -> pre-check rejects AND cleans up stale abandoned PKCE state.
        currentTimeMs += TimeUnit.MINUTES.toMillis(11)
        assertFalse(authManager.isValidPendingOAuthCallbackUrl("zoterood://oauth/callback?code=c&state=$expectedState"))
        assertNull("Expired state should be cleaned up on stale callback", prefs.oneDriveOAuthState)
        assertNull("Expired verifier should be cleaned up on stale callback", prefs.oneDrivePkceCodeVerifier)
        assertEquals(0L, prefs.oneDriveOAuthStateCreatedAt)
    }

    // ---------------------------------------------------------------------------------------
    // Restored session: an imported configuration backup wrote the credentials outside the manager
    // ---------------------------------------------------------------------------------------

    private fun restoredBackup(clientId: String = "restored-client") = ConfigBackupPayload(
        zotero = ZoteroConfigBackup(
            apiKey = "zotero-key",
            userId = "12345",
            username = "alice",
            readOnlyVerified = true
        ),
        oneDrive = OneDriveConfigBackup(
            clientId = clientId,
            basePath = "Zotero/storage",
            refreshToken = "restored-refresh",
            accountEmail = "restored@example.com",
            accountDisplayName = "Restored User"
        )
    )

    private fun tokenResponseJson(accessToken: String, refreshToken: String) =
        """{"token_type":"Bearer","expires_in":3600,"access_token":"$accessToken","refresh_token":"$refreshToken","scope":"Files.Read User.Read offline_access"}"""

    @Test
    fun adoptRestoredSession_firstTokenRequestAfterAnImportRefreshesInsteadOfReportingClientIdChange() = runBlocking {
        // Fresh install, or after "clear all data": no Client ID and no session on the device.
        assertNull(prefs.oneDriveClientId)
        authManager.signOut()

        // The import: the old session is signed out, the credentials are written inside the adopt.
        authManager.adoptRestoredSession {
            ConfigBackupManager.apply(prefs, restoredBackup(), strings)
        }
        assertTrue(
            "every credential write of the import must be persisted",
            CredentialResilienceBridge.allCredentialWritesPersisted(prefs)
        )
        assertEquals(0, server.requestCount)
        assertTrue("the settings screen must show the restored account", authManager.accountState.value.isSignedIn)
        assertEquals("restored@example.com", authManager.accountState.value.email)
        assertEquals("Restored User", authManager.accountState.value.displayName)

        server.enqueue(
            MockResponse().setResponseCode(200)
                .setBody(tokenResponseJson("refreshed-access", "rotated-refresh"))
        )
        val token = authManager.getValidAccessToken()

        assertTrue(
            "the restored session must be usable in the same process: ${token.exceptionOrNull()}",
            token.isSuccess
        )
        assertEquals("refreshed-access", token.getOrThrow())
        val request = server.takeRequest()
        assertEquals("POST", request.method)
        assertEquals("/consumers/oauth2/v2.0/token", request.requestUrl?.encodedPath)
        val body = request.body.readUtf8()
        assertTrue(body.contains("grant_type=refresh_token"))
        assertTrue(body.contains("client_id=restored-client"))
        assertTrue(body.contains("refresh_token=restored-refresh"))
        assertEquals("rotated-refresh", prefs.oneDriveRefreshToken)
        assertEquals("restored-client", prefs.oneDriveClientId)
        assertEquals("restored@example.com", prefs.oneDriveAccountEmail)
    }

    @Test
    fun adoptRestoredSession_afterALiveSessionUnderAnotherClientId_usesTheRestoredToken() = runBlocking {
        completeSignIn(
            clientId = "device-alpha",
            accessToken = "alpha-access",
            refreshToken = "alpha-refresh",
            displayName = "Alpha User",
            email = "alpha@example.com"
        )
        val requestsBeforeImport = server.requestCount

        authManager.signOut()
        authManager.adoptRestoredSession {
            ConfigBackupManager.apply(prefs, restoredBackup(clientId = "backup-beta"), strings)
        }
        assertTrue(
            "every credential write of the import must be persisted",
            CredentialResilienceBridge.allCredentialWritesPersisted(prefs)
        )

        server.enqueue(
            MockResponse().setResponseCode(200)
                .setBody(tokenResponseJson("beta-access", "beta-refresh-2"))
        )
        val token = authManager.getValidAccessToken()

        assertTrue(
            "the imported session must not be wiped as 'client ID changed': ${token.exceptionOrNull()}",
            token.isSuccess
        )
        assertEquals("beta-access", token.getOrThrow())
        assertEquals("exactly one request: the refresh", requestsBeforeImport + 1, server.requestCount)
        // Drop the two requests of the sign-in above so the next one is the refresh.
        repeat(requestsBeforeImport) { server.takeRequest() }
        val request = server.takeRequest()
        assertTrue(request.body.readUtf8().contains("client_id=backup-beta"))
        assertEquals("backup-beta", prefs.oneDriveClientId)
        assertEquals("beta-refresh-2", prefs.oneDriveRefreshToken)
        assertEquals("beta-access", prefs.oneDriveAccessToken)
    }

    @Test
    fun adoptRestoredSession_doesNotWeakenTheSettingsClientIdChangeGuard() = runBlocking {
        authManager.signOut()
        authManager.adoptRestoredSession {
            ConfigBackupManager.apply(prefs, restoredBackup(), strings)
        }
        assertTrue(
            "every credential write of the import must be persisted",
            CredentialResilienceBridge.allCredentialWritesPersisted(prefs)
        )

        // The settings screen saves another application's ID straight into the preferences.
        prefs.oneDriveClientId = "switched-in-settings"

        val result = authManager.getValidAccessToken()
        assertTrue(result.isFailure)
        assertEquals("client_id_changed", (result.exceptionOrNull() as? OneDriveAuthException)?.oauthError)
        assertEquals(
            "tokens of the restored application must never be sent to another application",
            0,
            server.requestCount
        )
        assertNull(prefs.oneDriveRefreshToken)
        assertFalse(authManager.accountState.value.isSignedIn)
    }

    @Test
    fun refreshAccountStateFromPrefs_aloneLeavesTheManagerBoundToThePreviousClientId() = runBlocking {
        // The sequence the import used before adoptRestoredSession existed: sign out, write, and
        // only re-read the account cache.
        authManager.signOut()
        ConfigBackupManager.apply(prefs, restoredBackup(), strings)
        assertTrue(
            "every credential write of the import must be persisted",
            CredentialResilienceBridge.allCredentialWritesPersisted(prefs)
        )
        authManager.refreshAccountStateFromPrefs()

        assertTrue("the account cache alone already looks restored", authManager.accountState.value.isSignedIn)
        val result = authManager.getValidAccessToken()
        assertEquals("client_id_changed", (result.exceptionOrNull() as? OneDriveAuthException)?.oauthError)
        assertNull("…but the first token request wiped the restored session", prefs.oneDriveRefreshToken)
        assertEquals(0, server.requestCount)
    }

    @Test
    fun adoptRestoredSession_keepsTokenRequestsOutUntilTheCredentialsAreAdopted() = runBlocking {
        authManager.signOut()
        lateinit var concurrentRequest: Deferred<Result<String>>

        authManager.adoptRestoredSession {
            ConfigBackupManager.apply(prefs, restoredBackup(), strings)
            // A download that needs a token right after the credentials landed: it must not see
            // the restored refresh token while the manager is still bound to the previous ID.
            server.enqueue(
                MockResponse().setResponseCode(200)
                    .setBody(tokenResponseJson("queued-access", "queued-refresh"))
            )
            concurrentRequest = CoroutineScope(Dispatchers.IO).async { authManager.getValidAccessToken() }
            runBlocking { delay(300) }
            assertFalse(
                "a token request must wait while the restored credentials are written and adopted",
                concurrentRequest.isCompleted
            )
        }
        assertTrue(
            "every credential write of the import must be persisted",
            CredentialResilienceBridge.allCredentialWritesPersisted(prefs)
        )

        assertEquals("queued-access", concurrentRequest.await().getOrThrow())
        assertEquals("queued-refresh", prefs.oneDriveRefreshToken)
        assertEquals(1, server.requestCount)
    }

    // ---------------------------------------------------------------------------------------------
    // How a session ends: the app's own ways only park the removal; the Settings button is the one
    // deletion the user asked for, and the only one that may cost the saved credentials.
    // ---------------------------------------------------------------------------------------------

    private fun managerOver(
        store: SecretStore,
        generalStore: GeneralPrefsStore = InMemoryGeneralPrefsStore()
    ): Pair<AppPreferences, OneDriveAuthManager> {
        val preferences = AppPreferences.createForTesting(
            secretStore = store,
            generalStore = generalStore,
            strings = strings
        )
        val manager = OneDriveAuthManager(
            prefs = preferences,
            okHttpClient = OkHttpClient.Builder().build(),
            tokenEndpoint = server.url("/consumers/oauth2/v2.0/token").toString(),
            graphMeEndpoint = server.url("/v1.0/me").toString(),
            strings = strings
        )
        return preferences to manager
    }

    private fun signInLocally(preferences: AppPreferences) {
        preferences.oneDriveClientId = "client-scope"
        preferences.oneDriveAccessToken = "access"
        preferences.oneDriveRefreshToken = "refresh"
        preferences.oneDriveAccountEmail = "user@example.com"
        preferences.oneDriveAccountDisplayName = "User"
    }

    /**
     * The real wrapper around a disk store whose write-through removal reports failure. [record] is
     * what the regular preferences then say about the next launch retrying the destruction.
     */
    private fun storeRefusingTheRemoval(
        keyDeletionSucceeds: Boolean,
        record: WipeRecord = WipeRecord.SETTLED
    ): ResilientSecretStore {
        val delegate = RecordingSecretStore(strings).apply { refusesWriteThroughRemovals = true }
        return ResilientSecretStore(
            delegate = delegate,
            deleteDiskContainer = {
                ContainerDestruction(filesGone = true, keyDeleted = keyDeletionSucceeds, record = record)
            }
        )
    }

    @Test
    fun signOut_onlyParksTheRemoval_becauseASessionAlsoEndsWithoutTheUser() = runBlocking {
        val store = RecordingSecretStore(strings)
        val (preferences, manager) = managerOver(store)
        signInLocally(preferences)

        manager.signOut()

        assertFalse(manager.accountState.value.isSignedIn)
        assertTrue(
            "clear-all, an imported configuration and a late OAuth result all end the session through signOut: none of them is the user deleting a credential",
            store.removedForGood.isEmpty()
        )
        assertTrue(store.parked.contains("onedrive_refresh_token"))
    }

    @Test
    fun aChangedClientId_endsTheOldSessionWithoutRemovingForGood() = runBlocking {
        val store = RecordingSecretStore(strings)
        val (preferences, manager) = managerOver(store)
        signInLocally(preferences)

        manager.buildAuthorizeIntent("another-app").getOrThrow()

        assertTrue("the old app's session is replaced, not deleted by the user", store.removedForGood.isEmpty())
        assertTrue(store.parked.contains("onedrive_refresh_token"))
    }

    @Test
    fun signOutForGood_removesTheCredentialsForGood_andIsReportedAsASignOut() = runBlocking {
        val store = RecordingSecretStore(strings)
        val (preferences, manager) = managerOver(store)
        signInLocally(preferences)

        val outcome = manager.signOutForGood()

        assertEquals(OneDriveSignOut.SIGNED_OUT, outcome)
        assertEquals(
            "tokens and account identity are what must not come back",
            setOf(
                "onedrive_access_token",
                "onedrive_refresh_token",
                "onedrive_account_email",
                "onedrive_account_display_name"
            ),
            store.removedForGood.toSet()
        )
        assertFalse(manager.accountState.value.isSignedIn)
        assertNull(preferences.oneDriveAccessToken)
        assertNull(preferences.oneDriveRefreshToken)
        assertTrue(preferences.isSecureStorageAvailable)
    }

    @Test
    fun signOutForGood_saysWhenTheSavedCredentialsAreGone() = runBlocking {
        val (preferences, manager) = managerOver(storeRefusingTheRemoval(keyDeletionSucceeds = true))
        signInLocally(preferences)

        val outcome = manager.signOutForGood()

        assertEquals(OneDriveSignOut.SAVED_CREDENTIALS_CLEARED, outcome)
        assertFalse("the user is told, and the store really did stop persisting", preferences.isSecureStorageAvailable)
        assertFalse(manager.accountState.value.isSignedIn)
    }

    @Test
    fun signOutForGood_saysSavedCredentialsAreGone_whenMemoryOnlySignOutDestroysReadableLegacyContainer() = runBlocking {
        val store = ResilientSecretStore(
            delegate = InMemorySecretStore(strings),
            deleteDiskContainer = { ContainerDestruction(filesGone = true, keyDeleted = true) }
        )
        store.legacyCleanupHook = object : LegacySecretCleanupHook {
            override fun retryForUserAction(): LegacyCleanupAttempt = LegacyCleanupAttempt(
                attempted = true,
                outcome = ContainerDestruction(filesGone = true, keyDeleted = true),
                residualReadable = false,
                retryRecorded = true,
                destroyedReadableContainer = true
            )
        }
        val (preferences, manager) = managerOver(store)
        signInLocally(preferences)

        val outcome = manager.signOutForGood()

        assertEquals(
            "the Zotero Key and other saved credentials in the legacy container are gone too",
            OneDriveSignOut.SAVED_CREDENTIALS_CLEARED,
            outcome
        )
        assertNull(preferences.oneDriveRefreshToken)
        assertFalse("nothing readable is left behind", preferences.savedSecretsMaySurviveWipe)
        assertFalse(manager.accountState.value.isSignedIn)
    }

    @Test
    fun signOutForGood_saysWhenTheDeletedSessionMayStillComeBack() = runBlocking {
        val (preferences, manager) = managerOver(storeRefusingTheRemoval(keyDeletionSucceeds = false))
        signInLocally(preferences)

        val outcome = manager.signOutForGood()

        assertEquals(OneDriveSignOut.SAVED_CREDENTIALS_LEFT_BEHIND, outcome)
        assertTrue(preferences.savedSecretsMaySurviveWipe)
        assertTrue("the next launch is told to destroy the container", preferences.wipeRetryIsRecorded)
        assertFalse(manager.accountState.value.isSignedIn)
    }

    @Test
    fun signOutForGood_saysWhenNoLaterLaunchWillDestroyTheSessionByItself() = runBlocking {
        // The container survived and the disk refused the record of that. Reported as the outcome
        // above, the notice would promise a retry that is never made.
        val (preferences, manager) = managerOver(
            storeRefusingTheRemoval(keyDeletionSucceeds = false, record = WipeRecord.UNRECORDED)
        )
        signInLocally(preferences)

        val outcome = manager.signOutForGood()

        assertEquals(OneDriveSignOut.SAVED_CREDENTIALS_LEFT_UNRECORDED, outcome)
        assertFalse(preferences.wipeRetryIsRecorded)
        assertFalse("the session has still ended for this run", manager.accountState.value.isSignedIn)
        assertFalse(preferences.settingsFlow.value.hasOneDriveToken)
    }

    @Test
    fun signOutForGood_stillSaysNoLaterLaunchWillRetry_whenSomethingAfterwardsThrows() = runBlocking {
        val general = BrokenGeneralStore()
        val (preferences, manager) = managerOver(
            store = storeRefusingTheRemoval(keyDeletionSucceeds = false, record = WipeRecord.UNRECORDED),
            generalStore = general
        )
        signInLocally(preferences)
        general.broken = true

        val outcome = manager.signOutForGood()

        assertTrue("something after the removal did throw", general.refused > 0)
        assertEquals(OneDriveSignOut.SAVED_CREDENTIALS_LEFT_UNRECORDED, outcome)
        assertFalse(manager.accountState.value.isSignedIn)
    }

    @Test
    fun signOutForGood_stillSaysTheDeletedSessionMayComeBack_whenSomethingAfterwardsThrows() = runBlocking {
        val general = BrokenGeneralStore()
        val (preferences, manager) = managerOver(
            store = storeRefusingTheRemoval(keyDeletionSucceeds = false),
            generalStore = general
        )
        signInLocally(preferences)
        general.broken = true

        val outcome = manager.signOutForGood()

        assertTrue("something after the removal did throw", general.refused > 0)
        assertEquals("the record is on the disk, so this is the outcome that promises a retry", OneDriveSignOut.SAVED_CREDENTIALS_LEFT_BEHIND, outcome)
    }

    @Test
    fun signOut_thatFailsAfterTheRemoval_endsTheSessionInWhatSettingsShowsToo() = runBlocking {
        // The app's own way of ending a session, and the regular preferences refuse the cleanup
        // that comes after the removal. The session has still ended.
        val store = RecordingSecretStore(strings)
        val general = BrokenGeneralStore()
        val (preferences, manager) = managerOver(store, generalStore = general)
        signInLocally(preferences)
        general.broken = true

        manager.signOut()

        assertTrue(general.refused > 0)
        assertFalse(manager.accountState.value.isSignedIn)
        assertFalse(preferences.settingsFlow.value.hasOneDriveToken)
        assertTrue("still the ordinary removal: nothing was removed for good", store.removedForGood.isEmpty())
    }

    @Test
    fun signOutForGood_endsTheSessionEvenWhenSomethingAfterTheRemovalThrows() = runBlocking {
        // The credentials are gone from the store by then; the failure is in bookkeeping. The
        // sign-out must still end the session, and must still say what came of the removal.
        val store = RecordingSecretStore(strings)
        val general = BrokenGeneralStore()
        val (preferences, manager) = managerOver(store, generalStore = general)
        signInLocally(preferences)
        general.broken = true

        val outcome = manager.signOutForGood()

        assertTrue("something after the removal did throw", general.refused > 0)
        assertEquals(OneDriveSignOut.SIGNED_OUT, outcome)
        assertFalse(manager.accountState.value.isSignedIn)
        assertTrue(store.removedForGood.contains("onedrive_refresh_token"))
        assertFalse(
            "Settings reads the snapshot: it must not go on showing the account that was signed out of",
            preferences.settingsFlow.value.hasOneDriveToken
        )
        assertEquals("", preferences.settingsFlow.value.oneDriveAccountEmail.orEmpty())
    }

    @Test
    fun signOutForGood_stillSaysTheSavedCredentialsAreGone_whenSomethingAfterwardsThrows() = runBlocking {
        val general = BrokenGeneralStore()
        val (preferences, manager) = managerOver(
            store = storeRefusingTheRemoval(keyDeletionSucceeds = true),
            generalStore = general
        )
        signInLocally(preferences)
        general.broken = true

        val outcome = manager.signOutForGood()

        assertTrue("something after the removal did throw", general.refused > 0)
        assertEquals(OneDriveSignOut.SAVED_CREDENTIALS_CLEARED, outcome)
        assertFalse(manager.accountState.value.isSignedIn)
    }

    /** A launch that fell back to memory while a container that can still be read was left behind. */
    private fun storeOfALaunchThatLeftAContainerBehind(): ResilientSecretStore = ResilientSecretStore(
        delegate = InMemorySecretStore(strings),
        deleteDiskContainer = { ContainerDestruction(filesGone = true, keyDeleted = true) },
        unfinishedDestruction = ContainerDestruction(filesGone = false, keyDeleted = false)
    )

    @Test
    fun signOutForGood_stillSaysTheSavedCredentialsAreGone_whenThisSignOutDestroyedALeftOverContainer() = runBlocking {
        // The launch was memory-only to begin with, so the store's own way of telling this
        // outcome apart (it stopped persisting in this call) does not apply. And the bookkeeping
        // after the removal throws, so the outcome is taken from what was known before it.
        val general = BrokenGeneralStore()
        val (preferences, manager) = managerOver(
            store = storeOfALaunchThatLeftAContainerBehind(),
            generalStore = general
        )
        signInLocally(preferences)
        general.broken = true

        val outcome = manager.signOutForGood()

        assertTrue("something after the removal did throw", general.refused > 0)
        assertEquals("the Zotero Key in that container is gone too", OneDriveSignOut.SAVED_CREDENTIALS_CLEARED, outcome)
        assertFalse(preferences.savedSecretsMaySurviveWipe)
        assertFalse(manager.accountState.value.isSignedIn)
    }

    @Test
    fun signOutForGood_onAStoreThatOnlyEverHeldMemory_isReportedAsASignOut() = runBlocking {
        // Nothing a later launch could have read changed, so this is not blamed on the sign-out.
        val (preferences, manager) = managerOver(InMemorySecretStore(strings))
        signInLocally(preferences)

        val outcome = manager.signOutForGood()

        assertEquals(OneDriveSignOut.SIGNED_OUT, outcome)
        assertNull(preferences.oneDriveAccessToken)
        assertFalse(manager.accountState.value.isSignedIn)
    }

    @Test
    fun signOutForGood_alsoRemovesWhatAnEarlierVersionLeftInPlainPreferences() = runBlocking {
        val general = RecordingGeneralStore()
        val store = RecordingSecretStore(strings)
        val (preferences, manager) = managerOver(store, generalStore = general)
        signInLocally(preferences)

        manager.signOutForGood()

        assertTrue(
            "the account identity and the scope state an earlier version kept unencrypted go too",
            general.removed.containsAll(listOf("onedrive_account_email", "onedrive_account_display_name", "onedrive_scope_status"))
        )
    }

    @Test
    fun signOutForGood_waitsForAnInFlightRefresh_thenRemovesTheTokensThatRefreshWrote() = runBlocking {
        val store = RecordingSecretStore(strings)
        val (preferences, manager) = managerOver(store)
        signInLocally(preferences)
        preferences.oneDriveTokenExpiresAt = currentTimeMs - 1_000L

        val tokenArrived = CountDownLatch(1)
        val releaseToken = CountDownLatch(1)
        server.dispatcher = GatedTokenDispatcher(
            tokenBody = """{"token_type":"Bearer","expires_in":3600,"access_token":"late-refreshed-access","refresh_token":"late-refreshed-refresh"}""",
            profileBody = """{"displayName":"Unused"}""",
            tokenArrived = tokenArrived,
            releaseToken = releaseToken
        )

        try {
            val pending = async(Dispatchers.IO) { manager.forceRefreshAccessToken() }
            assertTrue("Refresh request was not sent", tokenArrived.await(10, TimeUnit.SECONDS))

            // A refresh holds refreshMutex from the token request through the commit, and ending the
            // session waits on that same mutex. Released here, the refresh lands and commits its
            // rotated tokens; the sign-out runs afterwards and removes what the refresh wrote. So
            // nothing here is a discarded late response: the refresh had already finished.
            releaseToken.countDown()
            assertEquals(OneDriveSignOut.SIGNED_OUT, manager.signOutForGood())

            val result = pending.await()
            assertTrue(
                "the refresh completes while the sign-out waits for the mutex: ${result.exceptionOrNull()}",
                result.isSuccess
            )
            assertEquals("late-refreshed-access", result.getOrThrow())

            assertNull("The sign-out removes the access token the refresh wrote", preferences.oneDriveAccessToken)
            assertNull("The sign-out removes the refresh token the refresh wrote", preferences.oneDriveRefreshToken)
            assertEquals(0L, preferences.oneDriveTokenExpiresAt)
            assertEquals(OneDriveScopeStatus.UNVERIFIED, preferences.oneDriveScopeStatus)
            assertFalse(manager.accountState.value.isSignedIn)
        } finally {
            releaseToken.countDown()
        }
    }

    @Test
    fun aRefreshWithABroaderGrant_endsTheSessionWithoutRemovingForGood() = runBlocking {
        val store = RecordingSecretStore(strings)
        val (preferences, manager) = managerOver(store)
        signInLocally(preferences)
        server.enqueue(
            tokenResponse(
                "overbroad-access",
                "overbroad-refresh",
                scope = "Files.Read User.Read offline_access Files.ReadWrite"
            )
        )

        val result = manager.forceRefreshAccessToken()

        assertTrue(result.isFailure)
        assertFalse(manager.accountState.value.isSignedIn)
        assertTrue("a grant the app will not use is not worth the Zotero Key", store.removedForGood.isEmpty())
        assertTrue(store.parked.contains("onedrive_refresh_token"))
    }

    @Test
    fun aSessionThatExpiredWithoutARefreshToken_endsWithoutRemovingForGood() = runBlocking {
        val store = RecordingSecretStore(strings)
        val (preferences, manager) = managerOver(store)
        signInLocally(preferences)
        preferences.oneDriveRefreshToken = null
        preferences.oneDriveTokenExpiresAt = 1L

        val result = manager.getValidAccessToken()

        assertEquals("session_expired", (result.exceptionOrNull() as OneDriveAuthException).oauthError)
        assertFalse(manager.accountState.value.isSignedIn)
        assertTrue(store.removedForGood.isEmpty())
        assertTrue(store.parked.contains("onedrive_access_token"))
    }

    @Test
    fun signOutForGood_runsTheRemovalOffTheCallersThread() = runBlocking {
        // The Settings button calls it from the main dispatcher; the removal waits for the disk.
        val store = RecordingSecretStore(strings)
        val (preferences, manager) = managerOver(store)
        signInLocally(preferences)
        manager.ioDispatcher = Dispatchers.Default

        manager.signOutForGood()

        assertNotNull("the removal did reach the store", store.threadOfLastRemoval)
        assertNotEquals(Thread.currentThread(), store.threadOfLastRemoval)
    }
}

/**
 * MockWebServer dispatcher that holds the `/token` response until the test counts down
 * [releaseToken], while answering `/v1.0/me` immediately. Tests use the latch to run something
 * else (a Client ID change, a sign-out) while the exchange is still on the wire, so the ordering
 * of the late response against that change is deterministic instead of timing-based.
 */
private class GatedTokenDispatcher(
    private val tokenBody: String,
    private val profileBody: String,
    private val tokenArrived: CountDownLatch,
    private val releaseToken: CountDownLatch
) : Dispatcher() {
    override fun dispatch(request: RecordedRequest): MockResponse {
        val path = request.path.orEmpty()
        return when {
            path.startsWith("/consumers/oauth2/v2.0/token") -> {
                tokenArrived.countDown()
                releaseToken.await(10, TimeUnit.SECONDS)
                MockResponse().setResponseCode(200).setBody(tokenBody)
            }
            path.startsWith("/v1.0/me") ->
                MockResponse().setResponseCode(200).setBody(profileBody)
            else -> MockResponse().setResponseCode(404).setBody("{}")
        }
    }
}

/**
 * MockWebServer dispatcher that answers `/token` and `/v1.0/me` by path instead of from a FIFO
 * queue, and counts both. A sign-in that is refused before `/me` would otherwise leave the profile
 * response at the head of the queue, where the next exchange picks it up as its token response.
 */
private class ScriptedAuthDispatcher(
    private val tokenResponse: (requestIndex: Int) -> MockResponse,
    private val profileResponse: () -> MockResponse = {
        MockResponse().setResponseCode(200).setBody("""{"displayName":"Profile"}""")
    }
) : Dispatcher() {
    val tokenRequests = AtomicInteger()
    val profileRequests = AtomicInteger()

    override fun dispatch(request: RecordedRequest): MockResponse {
        val path = request.requestUrl?.encodedPath.orEmpty()
        return when (path) {
            "/consumers/oauth2/v2.0/token" -> tokenResponse(tokenRequests.getAndIncrement())
            "/v1.0/me" -> {
                profileRequests.incrementAndGet()
                profileResponse()
            }
            else -> MockResponse().setResponseCode(404).setBody("{}")
        }
    }}

/**
 * In-memory secret store that remembers which way a removal went, and can refuse the write-through
 * one the way a disk that cannot take the removal does.
 */
private class RecordingSecretStore(
    strings: AppStrings,
    private val persistent: Boolean = true
) : SecretStore {
    private val base = InMemorySecretStore(strings)
    val removedForGood = mutableListOf<String>()
    val parked = mutableListOf<String>()

    /** Makes the write-through removal report failure, like a `commit()` that did not reach the disk. */
    var refusesWriteThroughRemovals = false
    var threadOfLastRemoval: Thread? = null

    override val strings get() = base.strings
    override val isHardwareBackedPersistent get() = persistent

    override fun getString(key: String): String? = base.getString(key)
    override fun putString(key: String, value: String?) = base.putString(key, value)
    override fun getLong(key: String, defaultValue: Long): Long = base.getLong(key, defaultValue)
    override fun putLong(key: String, value: Long) = base.putLong(key, value)

    override fun removeKeys(vararg keys: String) {
        keys.forEach { parked += it }
        base.removeKeys(*keys)
    }

    override fun removeCredentials(vararg keys: String): CredentialRemoval {
        threadOfLastRemoval = Thread.currentThread()
        keys.forEach { removedForGood += it }
        if (refusesWriteThroughRemovals) throw IOException("EncryptedSharedPreferences removal commit returned false")
        base.removeKeys(*keys)
        return CredentialRemoval.PERSISTED
    }

    override fun clearAll() = base.clearAll()
}

/**
 * Regular preferences that fail as soon as anything is removed from them once [broken] is set, and
 * count how often they did.
 */
private class BrokenGeneralStore : GeneralPrefsStore {
    var broken = false
    var refused = 0
        private set

    override fun getString(key: String): String? = null
    override fun putString(key: String, value: String?) = Unit
    override fun getLong(key: String, defaultValue: Long): Long = defaultValue
    override fun putLong(key: String, value: Long) = Unit
    override fun getBoolean(key: String, defaultValue: Boolean): Boolean = defaultValue
    override fun putBoolean(key: String, value: Boolean) = Unit
    override fun removeKeys(vararg keys: String) {
        if (!broken) return
        refused++
        throw IllegalStateException("general preferences are broken")
    }
}

/** Regular preferences that only remember what was removed from them. */
private class RecordingGeneralStore : GeneralPrefsStore {
    val removed = mutableListOf<String>()

    override fun getString(key: String): String? = null
    override fun putString(key: String, value: String?) = Unit
    override fun getLong(key: String, defaultValue: Long): Long = defaultValue
    override fun putLong(key: String, value: Long) = Unit
    override fun getBoolean(key: String, defaultValue: Boolean): Boolean = defaultValue
    override fun putBoolean(key: String, value: Boolean) = Unit
    override fun removeKeys(vararg keys: String) {
        keys.forEach { removed += it }
    }
}
