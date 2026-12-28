package io.github.lionelsy.zoteroreader.data.onedrive

import io.github.lionelsy.zoteroreader.ResourceFileAppStrings
import io.github.lionelsy.zoteroreader.data.prefs.AppPreferences
import io.github.lionelsy.zoteroreader.data.prefs.InMemoryGeneralPrefsStore
import io.github.lionelsy.zoteroreader.data.prefs.OneDriveScopeStatus
import io.github.lionelsy.zoteroreader.data.prefs.PersistentFakeSecretStore
import io.github.lionelsy.zoteroreader.domain.OAuthCallbackRejection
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
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

/**
 * H2-07 red-newapi behaviour tests for the process-local OAuth attempt id and conditional cancel
 * (#1-#14). The file references the frozen new API (`pendingOAuthAttemptId()` and
 * `cancelPendingOAuthSession(attemptId: Long)`), so it fails to compile on the baseline and must
 * turn green once H2-07 lands.
 */
class OneDriveSignInCancelAttemptTest {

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
     * #1: the attempt id starts at 0, every new authorization build gets a strictly larger positive
     * id, and both builds produce fresh PKCE material without any network request.
     */
    @Test
    fun pendingAttemptId_isZeroUntilAnAuthorizeBuildAndIncreasesStrictly() {
        assertEquals(0L, manager.pendingOAuthAttemptId())

        manager.buildAuthorizeUrl("client-a").getOrThrow()
        val idA = manager.pendingOAuthAttemptId()
        val verifierA = prefs.oneDrivePkceCodeVerifier
        val stateA = prefs.oneDriveOAuthState
        val createdAtA = prefs.oneDriveOAuthStateCreatedAt

        // The fixture clock is fixed; advance it so the second attempt's PKCE createdAt is fresh too.
        currentTimeMs += 1_000L

        manager.buildAuthorizeUrl("client-a").getOrThrow()
        val idB = manager.pendingOAuthAttemptId()
        val verifierB = prefs.oneDrivePkceCodeVerifier
        val stateB = prefs.oneDriveOAuthState
        val createdAtB = prefs.oneDriveOAuthStateCreatedAt

        assertTrue("First attempt id must be positive: $idA", idA > 0L)
        assertTrue("Second attempt id must increase: idA=$idA idB=$idB", idB > idA)
        assertNotEquals("PKCE verifier must differ between attempts", verifierA, verifierB)
        assertNotEquals("CSRF state must differ between attempts", stateA, stateB)
        assertTrue(
            "PKCE createdAt must differ between attempts: $createdAtA vs $createdAtB",
            createdAtA != createdAtB
        )
        assertEquals(idB, manager.pendingOAuthAttemptId())
        assertTrue(manager.hasActiveOAuthSession())
        assertEquals(0, server.requestCount)
    }

    /**
     * #2: a pending session restored from disk gets an attempt id on the first observation and can
     * only be cancelled by that id; a stale id is rejected without any write or revision change.
     */
    @Test
    fun restoredPendingSessionGetsAnAttemptIdOnFirstObservationAndCancelsOnlyByIt() {
        val general = InMemoryGeneralPrefsStore().apply {
            putString(AppPreferences.KEY_ONEDRIVE_CLIENT_ID, "client-restored")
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

        assertEquals(0L, manager.pendingOAuthAttemptId())
        assertTrue(manager.hasActiveOAuthSession())
        val restoredId = manager.pendingOAuthAttemptId()
        assertTrue(
            "Observing a restored pending session must assign a positive id: $restoredId",
            restoredId > 0L
        )
        assertTrue(manager.hasActiveOAuthSession())
        assertEquals(
            "Repeated observation must keep the same id",
            restoredId,
            manager.pendingOAuthAttemptId()
        )

        fake.clearLogs()
        val rev = prefs.secretRevision
        assertFalse(manager.cancelPendingOAuthSession(restoredId + 100L))
        assertEquals("restored-verifier", prefs.oneDrivePkceCodeVerifier)
        assertEquals("restored-state", prefs.oneDriveOAuthState)
        assertEquals(currentTimeMs, prefs.oneDriveOAuthStateCreatedAt)
        assertTrue(
            "Stale cancel must not write: ${fake.writeLog}",
            fake.writeLog.isEmpty()
        )
        assertEquals(rev, prefs.secretRevision)

        assertTrue(manager.cancelPendingOAuthSession(restoredId))
        assertEquals(0L, manager.pendingOAuthAttemptId())
        assertNull(prefs.oneDrivePkceCodeVerifier)
        assertNull(prefs.oneDriveOAuthState)
        assertEquals(0L, prefs.oneDriveOAuthStateCreatedAt)
        assertFalse(manager.hasActiveOAuthSession())
    }

    /**
     * #3: a stale cancel matching an older attempt leaves the newer pending attempt untouched with
     * zero reads/writes, and the newer callback still completes.
     */
    @Test
    fun staleAttemptCancelLeavesNewerPendingAttemptUntouchedAndNewCallbackCompletes() = runBlocking {
        manager.buildAuthorizeUrl("client-a").getOrThrow()
        val idA = manager.pendingOAuthAttemptId()
        manager.buildAuthorizeUrl("client-a").getOrThrow()
        val idB = manager.pendingOAuthAttemptId()
        val verifierB = prefs.oneDrivePkceCodeVerifier
        val stateB = prefs.oneDriveOAuthState!!
        val createdAtB = prefs.oneDriveOAuthStateCreatedAt

        fake.clearLogs()
        val rev = prefs.secretRevision
        val cancelled = manager.cancelPendingOAuthSession(idA)
        // Snapshot immediately after cancel returns, before any observation reads the secrets.
        val getLog = fake.getStringCalls.toList()
        val putLog = fake.putStringCalls.toList()
        val putLongLog = fake.putLongCalls.toList()
        val removeLog = fake.removeKeyCalls.toList()
        val writeLog = fake.writeLog.toList()
        val revAfter = prefs.secretRevision

        assertFalse(cancelled)
        assertTrue("Stale cancel must not read secrets: $getLog", getLog.isEmpty())
        assertTrue("Stale cancel must not write strings: $putLog", putLog.isEmpty())
        assertTrue("Stale cancel must not write longs: $putLongLog", putLongLog.isEmpty())
        assertTrue("Stale cancel must not remove keys: $removeLog", removeLog.isEmpty())
        assertTrue("Stale cancel must not write: $writeLog", writeLog.isEmpty())
        assertEquals(rev, revAfter)

        assertEquals(idB, manager.pendingOAuthAttemptId())
        assertTrue(manager.hasActiveOAuthSession())
        assertEquals(verifierB, prefs.oneDrivePkceCodeVerifier)
        assertEquals(stateB, prefs.oneDriveOAuthState)
        assertEquals(createdAtB, prefs.oneDriveOAuthStateCreatedAt)

        server.enqueue(MockResponse().setResponseCode(200).setBody(H207_ATTEMPT_TOKEN_B))
        server.enqueue(MockResponse().setResponseCode(200).setBody(H207_ATTEMPT_PROFILE_B))
        val result = manager.handleAuthCallbackUrl(h207AttemptCallback(stateB))
        assertTrue(
            "Newer attempt must complete after a stale cancel: ${result.exceptionOrNull()}",
            result.isSuccess
        )
        assertEquals("b-access", prefs.oneDriveAccessToken)
        assertEquals("b-refresh", prefs.oneDriveRefreshToken)
        assertEquals("b@example.com", prefs.oneDriveAccountEmail)
        assertEquals("B User", prefs.oneDriveAccountDisplayName)
        assertEquals(0L, manager.pendingOAuthAttemptId())
        assertFalse(manager.hasActiveOAuthSession())
    }

    /**
     * #4: a matching cancel clears only the pending PKCE material, keeps signed-in tokens, makes
     * the callback URL classify as NO_SESSION, and a second identical cancel is an idempotent no-op.
     */
    @Test
    fun matchingAttemptCancelClearsPendingPkceKeepsTokensAndIsIdempotent() {
        prefs.oneDriveClientId = "client-a"
        prefs.oneDriveAccessToken = "existing-access"
        prefs.oneDriveRefreshToken = "existing-refresh"
        manager.buildAuthorizeUrl("client-a").getOrThrow()
        val id = manager.pendingOAuthAttemptId()
        val state = prefs.oneDriveOAuthState!!

        assertTrue(manager.cancelPendingOAuthSession(id))
        assertEquals(0L, manager.pendingOAuthAttemptId())
        assertNull(prefs.oneDrivePkceCodeVerifier)
        assertNull(prefs.oneDriveOAuthState)
        assertEquals(0L, prefs.oneDriveOAuthStateCreatedAt)
        assertEquals("existing-access", prefs.oneDriveAccessToken)
        assertEquals("existing-refresh", prefs.oneDriveRefreshToken)
        assertEquals(
            OAuthCallbackRejection.NO_SESSION,
            manager.classifyPendingOAuthCallbackUrl(h207AttemptCallback(state))
        )

        fake.clearLogs()
        val rev = prefs.secretRevision
        assertFalse(manager.cancelPendingOAuthSession(id))
        assertEquals(rev, prefs.secretRevision)
        assertTrue("Repeated cancel must not write: ${fake.writeLog}", fake.writeLog.isEmpty())
    }

    /**
     * #5: zero, negative and unknown attempt ids are rejected without side effects, and the real
     * id still cancels afterwards.
     */
    @Test
    fun zeroOrUnknownAttemptIdCancelIsRejectedWithoutSideEffects() {
        assertFalse(manager.cancelPendingOAuthSession(0L))
        assertFalse(manager.cancelPendingOAuthSession(-3L))

        manager.buildAuthorizeUrl("client-a").getOrThrow()
        val idA = manager.pendingOAuthAttemptId()
        val verifierA = prefs.oneDrivePkceCodeVerifier
        val stateA = prefs.oneDriveOAuthState
        val createdAtA = prefs.oneDriveOAuthStateCreatedAt
        fake.clearLogs()
        val rev = prefs.secretRevision

        assertFalse(manager.cancelPendingOAuthSession(0L))
        assertFalse(manager.cancelPendingOAuthSession(idA + 1L))

        assertTrue("Cancelling 0 must not write strings: ${fake.putStringCalls}", fake.putStringCalls.isEmpty())
        assertTrue("Cancelling 0 must not write longs: ${fake.putLongCalls}", fake.putLongCalls.isEmpty())
        assertTrue("Cancelling 0 must not remove keys: ${fake.removeKeyCalls}", fake.removeKeyCalls.isEmpty())
        assertTrue("Cancelling 0 must not write: ${fake.writeLog}", fake.writeLog.isEmpty())
        assertEquals(rev, prefs.secretRevision)
        assertEquals(idA, manager.pendingOAuthAttemptId())
        assertEquals(verifierA, prefs.oneDrivePkceCodeVerifier)
        assertEquals(stateA, prefs.oneDriveOAuthState)
        assertEquals(createdAtA, prefs.oneDriveOAuthStateCreatedAt)

        assertTrue(manager.cancelPendingOAuthSession(idA))
        assertEquals(0L, manager.pendingOAuthAttemptId())
        assertNull(prefs.oneDrivePkceCodeVerifier)
        assertNull(prefs.oneDriveOAuthState)
        assertEquals(0L, prefs.oneDriveOAuthStateCreatedAt)
    }

    /**
     * #6: cancelling the matching attempt while its code exchange is waiting on the token endpoint
     * invalidates the exchange and writes no token or profile.
     */
    @Test
    fun matchingCancelDuringInFlightExchangeInvalidatesAndWritesNothing() = runBlocking {
        manager.buildAuthorizeUrl("client-a").getOrThrow()
        val idA = manager.pendingOAuthAttemptId()
        val stateA = prefs.oneDriveOAuthState!!

        val tokenArrived = CountDownLatch(1)
        val releaseToken = CountDownLatch(1)
        server.dispatcher = H207AttemptGatedExchangeDispatcher(
            tokenBody = H207_ATTEMPT_TOKEN_A,
            profileBody = H207_ATTEMPT_PROFILE_A,
            tokenArrived = tokenArrived,
            releaseToken = releaseToken
        )
        val exchange = async(Dispatchers.IO) {
            manager.handleAuthCallbackUrl(h207AttemptCallback(stateA))
        }
        try {
            assertTrue("Token exchange was not sent", tokenArrived.await(10, TimeUnit.SECONDS))

            assertEquals(idA, manager.pendingOAuthAttemptId())
            assertTrue(manager.cancelPendingOAuthSession(idA))
            assertEquals(0L, manager.pendingOAuthAttemptId())
            releaseToken.countDown()

            val result = exchange.await()
            h207AttemptAssertFailure(result, "session_invalidated", expectedRequiresReauth = true)
            assertNull(prefs.oneDriveAccessToken)
            assertNull(prefs.oneDriveRefreshToken)
            assertNull(prefs.oneDriveAccountEmail)
            assertNull(prefs.oneDriveAccountDisplayName)
            assertEquals(0L, prefs.oneDriveTokenExpiresAt)
            assertFalse(manager.accountState.value.isSignedIn)
            assertEquals(2, server.requestCount)
            assertEquals(0L, manager.pendingOAuthAttemptId())
        } finally {
            releaseToken.countDown()
        }
    }

    /**
     * #7: a stale cancel issued while a newer attempt's exchange is on the wire returns false and
     * lets the newer exchange commit.
     */
    @Test
    fun staleCancelDuringNewerInFlightExchangeLeavesItToCommit() = runBlocking {
        manager.buildAuthorizeUrl("client-a").getOrThrow()
        val idA = manager.pendingOAuthAttemptId()
        manager.buildAuthorizeUrl("client-a").getOrThrow()
        val idB = manager.pendingOAuthAttemptId()
        val stateB = prefs.oneDriveOAuthState!!

        val tokenArrived = CountDownLatch(1)
        val releaseToken = CountDownLatch(1)
        server.dispatcher = H207AttemptGatedExchangeDispatcher(
            tokenBody = H207_ATTEMPT_TOKEN_B,
            profileBody = H207_ATTEMPT_PROFILE_B,
            tokenArrived = tokenArrived,
            releaseToken = releaseToken
        )
        val exchange = async(Dispatchers.IO) {
            manager.handleAuthCallbackUrl(h207AttemptCallback(stateB))
        }
        try {
            assertTrue("Token exchange was not sent", tokenArrived.await(10, TimeUnit.SECONDS))

            assertEquals(idB, manager.pendingOAuthAttemptId())
            assertFalse(manager.cancelPendingOAuthSession(idA))
            assertEquals(idB, manager.pendingOAuthAttemptId())
            releaseToken.countDown()

            val result = exchange.await()
            assertTrue(
                "Newer exchange must complete: ${result.exceptionOrNull()}",
                result.isSuccess
            )
            assertEquals("b-access", prefs.oneDriveAccessToken)
            assertEquals("b-refresh", prefs.oneDriveRefreshToken)
            assertEquals("b@example.com", prefs.oneDriveAccountEmail)
            assertEquals(0L, manager.pendingOAuthAttemptId())
            assertFalse(manager.hasActiveOAuthSession())
            assertEquals(2, server.requestCount)
        } finally {
            releaseToken.countDown()
        }
    }

    /**
     * #8: building a newer attempt while an older exchange is in flight leaves the newer attempt
     * owning the id; the older exchange is discarded and its finally must not release the newer id
     * (sub-scenario A), including in quarantine when only the current isolated re-login attempt may
     * be observed/cancelled/committed (sub-scenario B).
     */
    @Test
    fun newerBuildDuringInFlightExchangeReleasesOnlyTheOldAttemptId() = runBlocking {
        // ---- (A) healthy session ----
        manager.buildAuthorizeUrl("client-a").getOrThrow()
        val stateA = prefs.oneDriveOAuthState!!

        val tokenArrived = CountDownLatch(1)
        val releaseToken = CountDownLatch(1)
        server.dispatcher = H207AttemptGatedExchangeDispatcher(
            tokenBody = H207_ATTEMPT_TOKEN_A,
            profileBody = H207_ATTEMPT_PROFILE_A,
            tokenArrived = tokenArrived,
            releaseToken = releaseToken
        )
        val callbackA = async(Dispatchers.IO) {
            manager.handleAuthCallbackUrl(h207AttemptCallback(stateA))
        }
        try {
            assertTrue("Token exchange was not sent", tokenArrived.await(10, TimeUnit.SECONDS))

            manager.buildAuthorizeUrl("client-a").getOrThrow()
            val idB = manager.pendingOAuthAttemptId()
            val verifierB = prefs.oneDrivePkceCodeVerifier
            val stateB = prefs.oneDriveOAuthState!!
            val createdAtB = prefs.oneDriveOAuthStateCreatedAt
            releaseToken.countDown()

            val aResult = callbackA.await()
            h207AttemptAssertFailure(aResult, "session_invalidated", expectedRequiresReauth = true)
            assertNull(prefs.oneDriveAccessToken)
            assertNull(prefs.oneDriveRefreshToken)
            assertNull(prefs.oneDriveAccountEmail)
            assertNull(prefs.oneDriveAccountDisplayName)
            assertEquals(0L, prefs.oneDriveTokenExpiresAt)
            assertEquals(idB, manager.pendingOAuthAttemptId())
            assertEquals(verifierB, prefs.oneDrivePkceCodeVerifier)
            assertEquals(stateB, prefs.oneDriveOAuthState)
            assertEquals(createdAtB, prefs.oneDriveOAuthStateCreatedAt)
            assertTrue(manager.hasActiveOAuthSession())

            server.dispatcher = H207AttemptStaticExchangeDispatcher(
                tokenBody = H207_ATTEMPT_TOKEN_B,
                profileBody = H207_ATTEMPT_PROFILE_B
            )
            val bResult = manager.handleAuthCallbackUrl(h207AttemptCallback(stateB))
            assertTrue("Newer callback must complete: ${bResult.exceptionOrNull()}", bResult.isSuccess)
            assertEquals("b-access", prefs.oneDriveAccessToken)
            assertEquals("b-refresh", prefs.oneDriveRefreshToken)
        } finally {
            releaseToken.countDown()
        }

        // ---- (B) quarantined session: only the current isolated re-login attempt may proceed ----
        val qg = InMemoryGeneralPrefsStore().apply {
            putString(AppPreferences.KEY_ONEDRIVE_CLIENT_ID, "client-a")
            putString(AppPreferences.KEY_ONEDRIVE_ISSUED_CLIENT_ID, "client-a")
            putString(AppPreferences.KEY_ONEDRIVE_SESSION_APPLY_PENDING, "true")
        }
        val qfake = PersistentFakeSecretStore(strings).apply {
            seedString(AppPreferences.SECRET_ONEDRIVE_ACCESS_TOKEN, "old-access")
            seedString(AppPreferences.SECRET_ONEDRIVE_REFRESH_TOKEN, "old-refresh")
            seedLong(AppPreferences.SECRET_ONEDRIVE_TOKEN_EXPIRES_AT, currentTimeMs + 3_600_000L)
        }
        val qprefs = AppPreferences.createForTesting(
            secretStore = qfake,
            generalStore = qg,
            strings = strings
        )
        val qmanager = OneDriveAuthManager(
            prefs = qprefs,
            tokenEndpoint = server.url("/consumers/oauth2/v2.0/token").toString(),
            graphMeEndpoint = server.url("/v1.0/me").toString(),
            strings = strings,
            startupSeed = qprefs.oneDriveStartupSeedIfCurrent()
        ).apply {
            clock = { currentTimeMs }
            ioDispatcher = Dispatchers.Unconfined
        }
        assertTrue(qprefs.oneDriveSessionQuarantined)

        qmanager.buildAuthorizeUrl("client-b").getOrThrow()
        val qIdA = qmanager.pendingOAuthAttemptId()
        val qStateA = qprefs.oneDriveOAuthState!!

        val qTokenArrived = CountDownLatch(1)
        val qReleaseToken = CountDownLatch(1)
        server.dispatcher = H207AttemptGatedExchangeDispatcher(
            tokenBody = H207_ATTEMPT_TOKEN_A,
            profileBody = H207_ATTEMPT_PROFILE_A,
            tokenArrived = qTokenArrived,
            releaseToken = qReleaseToken
        )
        val qCallbackA = async(Dispatchers.IO) {
            qmanager.handleAuthCallbackUrl(h207AttemptCallback(qStateA))
        }
        try {
            assertTrue(
                "Quarantined token exchange was not sent",
                qTokenArrived.await(10, TimeUnit.SECONDS)
            )
            assertEquals(qIdA, qmanager.pendingOAuthAttemptId())

            qmanager.buildAuthorizeUrl("client-b").getOrThrow()
            val qIdB = qmanager.pendingOAuthAttemptId()
            val qVerifierB = qprefs.oneDrivePkceCodeVerifier
            val qStateB = qprefs.oneDriveOAuthState!!
            val qCreatedAtB = qprefs.oneDriveOAuthStateCreatedAt
            qReleaseToken.countDown()

            val qResultA = qCallbackA.await()
            h207AttemptAssertFailure(qResultA, "session_invalidated", expectedRequiresReauth = true)
            assertEquals(
                "The discarded exchange must not write the old access token",
                "old-access",
                qfake.peekString(AppPreferences.SECRET_ONEDRIVE_ACCESS_TOKEN)
            )
            assertEquals(qIdB, qmanager.pendingOAuthAttemptId())
            assertEquals(qVerifierB, qprefs.oneDrivePkceCodeVerifier)
            assertEquals(qStateB, qprefs.oneDriveOAuthState)
            assertEquals(qCreatedAtB, qprefs.oneDriveOAuthStateCreatedAt)
            assertTrue(qmanager.hasActiveOAuthSession())

            server.dispatcher = H207AttemptStaticExchangeDispatcher(
                tokenBody = H207_ATTEMPT_TOKEN_B,
                profileBody = H207_ATTEMPT_PROFILE_B
            )
            val qResultB = qmanager.handleAuthCallbackUrl(h207AttemptCallback(qStateB))
            assertTrue(
                "Isolated re-login callback must complete: ${qResultB.exceptionOrNull()}",
                qResultB.isSuccess
            )
            assertFalse(qprefs.oneDriveSessionQuarantined)
            assertEquals("b-access", qprefs.oneDriveAccessToken)
            assertEquals("b-refresh", qprefs.oneDriveRefreshToken)
            assertEquals(0L, qmanager.pendingOAuthAttemptId())
            assertFalse(qmanager.hasActiveOAuthSession())
        } finally {
            qReleaseToken.countDown()
        }
    }

    /**
     * #9: both a completed exchange and an OAuth `error` callback release the attempt id.
     */
    @Test
    fun completedAndFailedExchangesReleaseTheirAttemptId() = runBlocking {
        // (a) completed exchange
        manager.buildAuthorizeUrl("client-a").getOrThrow()
        val stateA = prefs.oneDriveOAuthState!!
        server.enqueue(MockResponse().setResponseCode(200).setBody(H207_ATTEMPT_TOKEN_A))
        server.enqueue(MockResponse().setResponseCode(200).setBody(H207_ATTEMPT_PROFILE_A))
        val completed = manager.handleAuthCallbackUrl(h207AttemptCallback(stateA))
        assertTrue(
            "Sign-in must complete: ${completed.exceptionOrNull()}",
            completed.isSuccess
        )
        assertEquals(0L, manager.pendingOAuthAttemptId())
        assertFalse(manager.hasActiveOAuthSession())

        // (b) failed exchange (access_denied)
        manager.buildAuthorizeUrl("client-a").getOrThrow()
        val stateB = prefs.oneDriveOAuthState!!
        val failed = manager.handleAuthCallbackUrl(
            "zoterood://oauth/callback?error=access_denied&state=$stateB"
        )
        h207AttemptAssertFailure(failed, "access_denied", expectedRequiresReauth = true)
        assertEquals(0L, manager.pendingOAuthAttemptId())
        assertNull(prefs.oneDrivePkceCodeVerifier)
        assertNull(prefs.oneDriveOAuthState)
        assertEquals(0L, prefs.oneDriveOAuthStateCreatedAt)
    }

    /**
     * #10: a callback with a wrong CSRF state is rejected as invalid_state without consuming the
     * pending PKCE material or releasing the active attempt id.
     */
    @Test
    fun wrongStateCallbackPreservesPendingAttemptId() = runBlocking {
        manager.buildAuthorizeUrl("client-a").getOrThrow()
        val id = manager.pendingOAuthAttemptId()
        val verifier = prefs.oneDrivePkceCodeVerifier
        val state = prefs.oneDriveOAuthState
        val createdAt = prefs.oneDriveOAuthStateCreatedAt

        val result = manager.handleAuthCallbackUrl(
            "zoterood://oauth/callback?code=c&state=forged"
        )
        h207AttemptAssertFailure(result, "invalid_state", expectedRequiresReauth = false)
        assertEquals(id, manager.pendingOAuthAttemptId())
        assertEquals(verifier, prefs.oneDrivePkceCodeVerifier)
        assertEquals(state, prefs.oneDriveOAuthState)
        assertEquals(createdAt, prefs.oneDriveOAuthStateCreatedAt)
        assertTrue(manager.hasActiveOAuthSession())

        assertTrue(manager.cancelPendingOAuthSession(id))
        assertEquals(0L, manager.pendingOAuthAttemptId())
        assertNull(prefs.oneDrivePkceCodeVerifier)
        assertNull(prefs.oneDriveOAuthState)
        assertEquals(0L, prefs.oneDriveOAuthStateCreatedAt)
    }

    /**
     * #11: observing an expired pending session retires the attempt id in memory only; the pre-check
     * then discards the three PKCE keys, and the retired id can no longer cancel anything.
     */
    @Test
    fun expiredPendingSessionRetiresAttemptIdWithoutStorageWrites() {
        manager.buildAuthorizeUrl("client-a").getOrThrow()
        val id = manager.pendingOAuthAttemptId()
        val state = prefs.oneDriveOAuthState!!
        currentTimeMs += TimeUnit.MINUTES.toMillis(11)

        fake.clearLogs()
        val rev = prefs.secretRevision

        assertFalse(manager.hasActiveOAuthSession())
        assertEquals(0L, manager.pendingOAuthAttemptId())
        assertTrue(
            "Observing an expired session must not write: ${fake.writeLog}",
            fake.writeLog.isEmpty()
        )
        assertEquals(rev, prefs.secretRevision)

        assertFalse(manager.isValidPendingOAuthCallbackUrl(h207AttemptCallback(state)))
        assertNull(prefs.oneDrivePkceCodeVerifier)
        assertNull(prefs.oneDriveOAuthState)
        assertEquals(0L, prefs.oneDriveOAuthStateCreatedAt)
        assertEquals(
            setOf(
                AppPreferences.SECRET_ONEDRIVE_PKCE_VERIFIER,
                AppPreferences.SECRET_ONEDRIVE_OAUTH_STATE,
                AppPreferences.SECRET_ONEDRIVE_OAUTH_STATE_CREATED_AT
            ),
            fake.removeKeyCalls.flatten().toSet()
        )
        assertFalse(manager.cancelPendingOAuthSession(id))
    }

    /**
     * #12: signOut clears the active attempt id; a configured Client ID change clears it through the
     * sync reconciliation on the next observation, and both old ids are rejected afterwards.
     */
    @Test
    fun signOutAndClientIdChangeClearPendingAttemptId() = runBlocking {
        manager.buildAuthorizeUrl("client-a").getOrThrow()
        val idA = manager.pendingOAuthAttemptId()
        manager.signOut()
        assertEquals(0L, manager.pendingOAuthAttemptId())
        assertFalse(manager.hasActiveOAuthSession())
        assertFalse(manager.cancelPendingOAuthSession(idA))

        manager.buildAuthorizeUrl("client-a").getOrThrow()
        val idB = manager.pendingOAuthAttemptId()
        prefs.oneDriveClientId = "client-other"
        assertFalse(manager.hasActiveOAuthSession())
        assertEquals(0L, manager.pendingOAuthAttemptId())
        assertNull(prefs.oneDrivePkceCodeVerifier)
        assertFalse(manager.cancelPendingOAuthSession(idB))
    }

    /**
     * #13: adopting a restored session clears the pending attempt id; the old id can no longer
     * cancel, and the adopted tokens are live while the pending PKCE material is left as adopted.
     */
    @Test
    fun adoptRestoredSessionClearsPendingAttemptId() = runBlocking {
        manager.buildAuthorizeUrl("client-c").getOrThrow()
        val idC = manager.pendingOAuthAttemptId()
        val verifierC = prefs.oneDrivePkceCodeVerifier
        val stateC = prefs.oneDriveOAuthState
        val createdAtC = prefs.oneDriveOAuthStateCreatedAt

        manager.adoptRestoredSession {
            prefs.oneDriveAccessToken = "adopted-access"
            prefs.oneDriveRefreshToken = "adopted-refresh"
        }

        assertEquals(0L, manager.pendingOAuthAttemptId())
        assertFalse(manager.cancelPendingOAuthSession(idC))
        assertEquals("adopted-access", prefs.oneDriveAccessToken)
        assertEquals("adopted-refresh", prefs.oneDriveRefreshToken)
        assertEquals(verifierC, prefs.oneDrivePkceCodeVerifier)
        assertEquals(stateC, prefs.oneDriveOAuthState)
        assertEquals(createdAtC, prefs.oneDriveOAuthStateCreatedAt)
        assertTrue(manager.accountState.value.isSignedIn)
    }

    /**
     * #14: a token-only cleanup (invalid_grant on refresh) clears tokens/profile/scope but keeps the
     * pending re-authorization's attempt id and PKCE material intact; a matching cancel still works.
     */
    @Test
    fun tokenOnlyCleanupPreservesPendingAttemptId() = runBlocking {
        completeSignIn("client-a", "old-access", "old-refresh", "Old User", "old@example.com")
        currentTimeMs += 2L * 60L * 60L * 1000L
        manager.buildAuthorizeUrl("client-a").getOrThrow()
        val idP = manager.pendingOAuthAttemptId()
        val verifierP = prefs.oneDrivePkceCodeVerifier
        val stateP = prefs.oneDriveOAuthState
        val createdAtP = prefs.oneDriveOAuthStateCreatedAt

        server.dispatcher = H207AttemptInvalidGrantRefreshDispatcher()
        val result = manager.forceRefreshAccessToken()

        h207AttemptAssertFailure(result, "invalid_grant", expectedRequiresReauth = true)
        assertNull(prefs.oneDriveAccessToken)
        assertNull(prefs.oneDriveRefreshToken)
        assertNull(prefs.oneDriveAccountEmail)
        assertNull(prefs.oneDriveAccountDisplayName)
        assertEquals(0L, prefs.oneDriveTokenExpiresAt)
        assertEquals(OneDriveScopeStatus.UNVERIFIED, prefs.oneDriveScopeStatus)
        assertEquals(verifierP, prefs.oneDrivePkceCodeVerifier)
        assertEquals(stateP, prefs.oneDriveOAuthState)
        assertEquals(createdAtP, prefs.oneDriveOAuthStateCreatedAt)
        assertEquals(idP, manager.pendingOAuthAttemptId())
        assertTrue(manager.hasActiveOAuthSession())

        assertTrue(manager.cancelPendingOAuthSession(idP))
        assertEquals(0L, manager.pendingOAuthAttemptId())
        assertNull(prefs.oneDrivePkceCodeVerifier)
        assertNull(prefs.oneDriveOAuthState)
        assertEquals(0L, prefs.oneDriveOAuthStateCreatedAt)
    }
}

private const val H207_ATTEMPT_TOKEN_A =
    """{"token_type":"Bearer","expires_in":3600,"access_token":"a-access","refresh_token":"a-refresh","scope":"Files.Read User.Read offline_access"}"""

private const val H207_ATTEMPT_PROFILE_A =
    """{"displayName":"User A","mail":"a@example.com"}"""

private const val H207_ATTEMPT_TOKEN_B =
    """{"token_type":"Bearer","expires_in":3600,"access_token":"b-access","refresh_token":"b-refresh","scope":"Files.Read User.Read offline_access"}"""

private const val H207_ATTEMPT_PROFILE_B =
    """{"displayName":"B User","mail":"b@example.com"}"""

private fun h207AttemptCallback(state: String): String =
    "zoterood://oauth/callback?code=c&state=$state"

private fun h207AttemptAssertFailure(
    result: Result<*>,
    expectedOAuthError: String,
    expectedRequiresReauth: Boolean
): OneDriveAuthException {
    assertTrue("Expected failure but got: $result", result.isFailure)
    val error = result.exceptionOrNull()
    assertTrue("Expected OneDriveAuthException but got: $error", error is OneDriveAuthException)
    val authError = error as OneDriveAuthException
    assertEquals(expectedOAuthError, authError.oauthError)
    if (expectedRequiresReauth) {
        assertTrue("Expected requiresReauth=true", authError.requiresReauth)
    } else {
        assertFalse("Expected requiresReauth=false", authError.requiresReauth)
    }
    return authError
}

/**
 * MockWebServer dispatcher that holds the `/token` response until the test releases it, answers
 * `/v1.0/me` immediately, and counts both.
 */
private class H207AttemptGatedExchangeDispatcher(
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

/**
 * MockWebServer dispatcher that answers the authorization-code `/token` and `/v1.0/me` endpoints
 * with fixed token/profile bodies and counts both.
 */
private class H207AttemptStaticExchangeDispatcher(
    private val tokenBody: String,
    private val profileBody: String
) : Dispatcher() {
    val tokenRequests = AtomicInteger()
    val profileRequests = AtomicInteger()

    override fun dispatch(request: RecordedRequest): MockResponse {
        return when (request.requestUrl?.encodedPath.orEmpty()) {
            "/consumers/oauth2/v2.0/token" -> {
                tokenRequests.incrementAndGet()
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

/**
 * MockWebServer dispatcher that rejects a refresh-token grant with HTTP 400 `invalid_grant`.
 */
private class H207AttemptInvalidGrantRefreshDispatcher : Dispatcher() {
    val refreshRequests = AtomicInteger()

    override fun dispatch(request: RecordedRequest): MockResponse {
        return when (request.requestUrl?.encodedPath.orEmpty()) {
            "/consumers/oauth2/v2.0/token" -> {
                val body = request.body.readUtf8()
                if (body.contains("grant_type=refresh_token")) {
                    refreshRequests.incrementAndGet()
                    MockResponse().setResponseCode(400).setBody(
                        """{"error":"invalid_grant","error_description":"refresh token expired"}"""
                    )
                } else {
                    MockResponse().setResponseCode(400).setBody(
                        """{"error":"unsupported_grant_type"}"""
                    )
                }
            }
            else -> MockResponse().setResponseCode(404).setBody("{}")
        }
    }
}
