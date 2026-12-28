package io.github.lionelsy.zoteroreader.data.onedrive

import io.github.lionelsy.zoteroreader.ResourceFileAppStrings
import io.github.lionelsy.zoteroreader.data.backup.ConfigBackupCaptureIncompleteException
import io.github.lionelsy.zoteroreader.data.backup.ConfigBackupManager
import io.github.lionelsy.zoteroreader.data.prefs.AppPreferences
import io.github.lionelsy.zoteroreader.data.prefs.GeneralPrefsStore
import io.github.lionelsy.zoteroreader.data.prefs.GeneralPrefsWrite
import io.github.lionelsy.zoteroreader.data.prefs.InMemoryGeneralPrefsStore
import io.github.lionelsy.zoteroreader.data.prefs.InMemorySecretStore
import io.github.lionelsy.zoteroreader.data.prefs.OneDriveScopeStatus
import io.github.lionelsy.zoteroreader.data.prefs.OneDriveSessionMaterialState
import io.github.lionelsy.zoteroreader.data.prefs.PersistentFakeSecretStore
import io.github.lionelsy.zoteroreader.data.prefs.ResilientSecretStore
import io.github.lionelsy.zoteroreader.data.prefs.SecretBatchCommitOutcome
import io.github.lionelsy.zoteroreader.data.prefs.SecretMutation
import io.github.lionelsy.zoteroreader.data.prefs.SecretReadHealth
import io.github.lionelsy.zoteroreader.data.prefs.SecretStore
import io.github.lionelsy.zoteroreader.data.prefs.SecretWriteBatch
import io.github.lionelsy.zoteroreader.data.prefs.TestGeneralPrefsStore
import io.github.lionelsy.zoteroreader.data.prefs.ZoteroIdentityCommitOutcome
import io.github.lionelsy.zoteroreader.data.prefs.persistentPrefs
import io.github.lionelsy.zoteroreader.domain.AppStrings
import io.github.lionelsy.zoteroreader.domain.OneDriveAccountInfo
import kotlinx.coroutines.runBlocking
import okhttp3.OkHttpClient
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import java.io.IOException
import java.util.concurrent.TimeUnit

/**
 * H2-02 red-newapi tests for atomic OneDrive session commits and origin sealing.
 *
 * The tests drive the frozen new APIs (`SecretWriteBatch`, `SecretBatchCommitOutcome`,
 * `commitOneDriveAuthorization`, `commitOneDriveRefresh`, `sealOneDriveSessionOrigin`,
 * `restoreOneDriveSessionOrigin`, `secretReadHealth`, `oneDriveSessionMaterialState`, ...).
 * No network is used outside the local MockWebServer started by [setUp].
 */
class OAuthCommitAtomicityTest {

    private val strings = ResourceFileAppStrings()

    private lateinit var server: MockWebServer
    private var currentTimeMs: Long = 1_700_000_000_000L

    @Before
    fun setUp() {
        server = MockWebServer()
        server.start()
    }

    @After
    fun tearDown() {
        server.shutdown()
    }

    private fun managerFor(targetPrefs: AppPreferences): OneDriveAuthManager =
        OneDriveAuthManager(
            prefs = targetPrefs,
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

    private fun prefsFor(fake: PersistentFakeSecretStore, general: GeneralPrefsStore): AppPreferences =
        AppPreferences.createForTesting(
            secretStore = fake,
            generalStore = general,
            strings = strings
        )

    private fun tokenResponse(accessToken: String, refreshToken: String?): MockResponse {
        val refreshField = if (refreshToken == null) "" else ""","refresh_token":"$refreshToken""""
        return MockResponse().setResponseCode(200).setBody(
            """{"token_type":"Bearer","expires_in":3600,"access_token":"$accessToken"$refreshField,"scope":"Files.Read User.Read offline_access"}"""
        )
    }

    private fun profileResponse(displayName: String, email: String): MockResponse =
        MockResponse().setResponseCode(200).setBody(
            """{"displayName":"$displayName","mail":"$email"}"""
        )

    private fun seedNewFormatSession(
        fake: PersistentFakeSecretStore,
        base: InMemoryGeneralPrefsStore,
        access: String,
        refresh: String,
        expiresAt: Long,
        email: String,
        display: String,
        scope: OneDriveScopeStatus,
        commitId: String,
        issued: String?,
        configuredClientId: String?,
        basePath: String = "Zotero/storage",
        marker: String? = null,
        applyPending: String? = null,
        legacyGeneralScope: OneDriveScopeStatus? = null
    ) {
        fake.seedString(AppPreferences.SECRET_ONEDRIVE_ACCESS_TOKEN, access)
        fake.seedString(AppPreferences.SECRET_ONEDRIVE_REFRESH_TOKEN, refresh)
        fake.seedLong(AppPreferences.SECRET_ONEDRIVE_TOKEN_EXPIRES_AT, expiresAt)
        fake.seedString(AppPreferences.SECRET_ONEDRIVE_ACCOUNT_EMAIL, email)
        fake.seedString(AppPreferences.SECRET_ONEDRIVE_ACCOUNT_DISPLAY_NAME, display)
        fake.seedString(AppPreferences.SECRET_ONEDRIVE_SCOPE_STATUS, scope.persistedValue)
        fake.seedString(AppPreferences.SECRET_ONEDRIVE_SESSION_COMMIT_ID, commitId)
        if (configuredClientId != null) base.putString(AppPreferences.KEY_ONEDRIVE_CLIENT_ID, configuredClientId)
        base.putString(AppPreferences.KEY_ONEDRIVE_BASE_PATH, basePath)
        if (issued != null) base.putString(AppPreferences.KEY_ONEDRIVE_ISSUED_CLIENT_ID, issued)
        if (marker != null) base.putString(AppPreferences.KEY_ONEDRIVE_SESSION_COMMIT_PENDING, marker)
        if (applyPending != null) base.putString(AppPreferences.KEY_ONEDRIVE_SESSION_APPLY_PENDING, applyPending)
        if (legacyGeneralScope != null) {
            base.putString(AppPreferences.KEY_ONEDRIVE_SCOPE_STATUS, legacyGeneralScope.persistedValue)
        }
    }

    private fun seedLegacySession(
        fake: PersistentFakeSecretStore,
        base: InMemoryGeneralPrefsStore,
        access: String,
        refresh: String,
        expiresAt: Long,
        email: String,
        display: String,
        legacyScope: OneDriveScopeStatus?,
        configuredClientId: String?,
        basePath: String = "Zotero/storage",
        issued: String? = null,
        marker: String? = null,
        applyPending: String? = null
    ) {
        fake.seedString(AppPreferences.SECRET_ONEDRIVE_ACCESS_TOKEN, access)
        fake.seedString(AppPreferences.SECRET_ONEDRIVE_REFRESH_TOKEN, refresh)
        fake.seedLong(AppPreferences.SECRET_ONEDRIVE_TOKEN_EXPIRES_AT, expiresAt)
        fake.seedString(AppPreferences.SECRET_ONEDRIVE_ACCOUNT_EMAIL, email)
        fake.seedString(AppPreferences.SECRET_ONEDRIVE_ACCOUNT_DISPLAY_NAME, display)
        if (configuredClientId != null) base.putString(AppPreferences.KEY_ONEDRIVE_CLIENT_ID, configuredClientId)
        base.putString(AppPreferences.KEY_ONEDRIVE_BASE_PATH, basePath)
        if (legacyScope != null) base.putString(AppPreferences.KEY_ONEDRIVE_SCOPE_STATUS, legacyScope.persistedValue)
        if (issued != null) base.putString(AppPreferences.KEY_ONEDRIVE_ISSUED_CLIENT_ID, issued)
        if (marker != null) base.putString(AppPreferences.KEY_ONEDRIVE_SESSION_COMMIT_PENDING, marker)
        if (applyPending != null) base.putString(AppPreferences.KEY_ONEDRIVE_SESSION_APPLY_PENDING, applyPending)
    }

    private fun assertQuarantinedMask(prefs: AppPreferences) {
        assertTrue("session must be quarantined", prefs.oneDriveSessionQuarantined)
        assertNull(prefs.oneDriveAccessToken)
        assertNull(prefs.oneDriveRefreshToken)
        assertNull(prefs.oneDriveAccountEmail)
        assertNull(prefs.oneDriveAccountDisplayName)
        assertEquals(0L, prefs.oneDriveTokenExpiresAt)
        assertEquals(OneDriveScopeStatus.UNVERIFIED, prefs.oneDriveScopeStatus)
        assertNull(prefs.oneDriveSessionIssuerClientId)
        assertNull(prefs.oneDriveSessionCommitId)
        val snapshot = prefs.settingsFlow.value
        assertFalse("quarantined session must not publish a token", snapshot.hasOneDriveToken)
        assertNull(snapshot.oneDriveAccountEmail)
        assertNull(snapshot.oneDriveAccountDisplayName)
        assertEquals(OneDriveScopeStatus.UNVERIFIED, snapshot.oneDriveScopeStatus)
        assertThrows(ConfigBackupCaptureIncompleteException::class.java) {
            ConfigBackupManager.capture(prefs, nowMillis = 1L)
        }
    }

    @Test
    fun callbackCommitPersistsAllSessionFieldsTogetherWithIssuerAndCommitId() = runBlocking {
        // Phase A: a transient scope failure keeps the legacy general scope and surfaces the pending value.
        val fakeA = PersistentFakeSecretStore(strings)
        val baseA = InMemoryGeneralPrefsStore()
        seedLegacySession(
            fake = fakeA,
            base = baseA,
            access = "legacy-access",
            refresh = "legacy-refresh",
            expiresAt = 1_800_000_000_000L,
            email = "legacy@example.com",
            display = "Legacy User",
            legacyScope = OneDriveScopeStatus.UNVERIFIED,
            configuredClientId = "client-a"
        )
        val generalA = TestGeneralPrefsStore(baseA)
        val prefsA = prefsFor(fakeA, generalA)
        fakeA.writeFailure = { key, value ->
            if (
                key == AppPreferences.SECRET_ONEDRIVE_SCOPE_STATUS &&
                value == OneDriveScopeStatus.VERIFIED_READ_ONLY.persistedValue
            ) {
                IOException("scope write busy")
            } else {
                null
            }
        }

        prefsA.oneDriveScopeStatus = OneDriveScopeStatus.VERIFIED_READ_ONLY

        assertNotNull(
            "the legacy general scope must stay while the secret scope write is parked",
            generalA.getString(AppPreferences.KEY_ONEDRIVE_SCOPE_STATUS)
        )
        assertEquals(
            OneDriveScopeStatus.UNVERIFIED.persistedValue,
            generalA.getString(AppPreferences.KEY_ONEDRIVE_SCOPE_STATUS)
        )
        assertTrue(prefsA.hasParkedSecretWrites)
        assertEquals(
            "the getter must surface the pending new value",
            OneDriveScopeStatus.VERIFIED_READ_ONLY,
            prefsA.oneDriveScopeStatus
        )

        // Phase B: a successful callback commits every session field, scope, issuer and commit id.
        val fakeB = PersistentFakeSecretStore(strings)
        val baseB = InMemoryGeneralPrefsStore()
        seedLegacySession(
            fake = fakeB,
            base = baseB,
            access = "legacy-access",
            refresh = "legacy-refresh",
            expiresAt = 1_800_000_000_000L,
            email = "legacy@example.com",
            display = "Legacy User",
            legacyScope = OneDriveScopeStatus.VERIFIED_READ_ONLY,
            configuredClientId = "client-b"
        )
        val generalB = TestGeneralPrefsStore(baseB)
        val prefsB = prefsFor(fakeB, generalB)
        val managerB = managerFor(prefsB)

        managerB.buildAuthorizeUrl("client-b").getOrThrow()
        val state = prefsB.oneDriveOAuthState!!
        server.enqueue(tokenResponse("new-access", "new-refresh"))
        server.enqueue(profileResponse("New User", "new@example.com"))

        val result = managerB.handleAuthCallbackUrl(
            "zoterood://oauth/callback?code=code-b&state=$state"
        )

        assertTrue("Expected sign-in to succeed: ${result.exceptionOrNull()}", result.isSuccess)
        assertEquals("new-access", prefsB.oneDriveAccessToken)
        assertEquals("new-refresh", prefsB.oneDriveRefreshToken)
        assertEquals("new@example.com", prefsB.oneDriveAccountEmail)
        assertEquals("New User", prefsB.oneDriveAccountDisplayName)
        assertEquals(currentTimeMs + 3_600_000L, prefsB.oneDriveTokenExpiresAt)
        assertEquals(OneDriveScopeStatus.VERIFIED_READ_ONLY, prefsB.oneDriveScopeStatus)
        assertEquals(
            OneDriveScopeStatus.VERIFIED_READ_ONLY.persistedValue,
            fakeB.peekString(AppPreferences.SECRET_ONEDRIVE_SCOPE_STATUS)
        )
        assertNull(
            "the legacy general scope must be removed only after a durable secret commit",
            generalB.getString(AppPreferences.KEY_ONEDRIVE_SCOPE_STATUS)
        )
        assertEquals("client-b", prefsB.oneDriveIssuedClientId)
        assertEquals("client-b", generalB.getString(AppPreferences.KEY_ONEDRIVE_ISSUED_CLIENT_ID))

        val commitId = fakeB.peekString(AppPreferences.SECRET_ONEDRIVE_SESSION_COMMIT_ID)
        assertNotNull(commitId)
        assertTrue(commitId!!.isNotBlank())
        val sessionWrites = fakeB.writeLog.filter {
            it.startsWith("putString:") || it.startsWith("putLong:")
        }
        assertEquals(
            "commit id must be the last session mutation in the batch",
            "putString:${AppPreferences.SECRET_ONEDRIVE_SESSION_COMMIT_ID}=$commitId",
            sessionWrites.last()
        )
        assertTrue(
            "a secret issuer key must never be written",
            fakeB.putStringCalls.none { (key, _) -> key.contains("issuer", ignoreCase = true) }
        )
        assertTrue(
            "a secret issuer key must never appear in the write log",
            fakeB.writeLog.none { it.contains("issuer", ignoreCase = true) }
        )

        val snapshot = prefsB.readOneDriveSessionSnapshot()
        assertTrue("oneDrive snapshot must be complete", snapshot.complete)
        assertEquals("client-b", snapshot.issuerClientId)
        assertEquals(commitId, snapshot.commitId)
        assertEquals(OneDriveScopeStatus.VERIFIED_READ_ONLY, snapshot.scopeStatus)

        assertEquals(
            OneDriveScopeStatus.VERIFIED_READ_ONLY,
            prefsB.settingsFlow.value.oneDriveScopeStatus
        )
        assertTrue(prefsB.readImportCredentialSnapshot().complete)
    }

    @Test
    fun callbackCommitTransientFailureLeavesOldSessionIntactAndReturnsFailure() = runBlocking {
        val fake = PersistentFakeSecretStore(strings)
        val base = InMemoryGeneralPrefsStore()
        seedNewFormatSession(
            fake = fake,
            base = base,
            access = "old-access",
            refresh = "old-refresh",
            expiresAt = 1_800_000_000_000L,
            email = "old@example.com",
            display = "Old User",
            scope = OneDriveScopeStatus.VERIFIED_READ_ONLY,
            commitId = "old-commit",
            issued = "client-old",
            configuredClientId = "client-old"
        )
        val general = TestGeneralPrefsStore(base)
        val prefs = prefsFor(fake, general)
        val manager = managerFor(prefs)

        manager.buildAuthorizeUrl("client-old").getOrThrow()
        val state = prefs.oneDriveOAuthState!!
        server.enqueue(tokenResponse("new-access", "new-refresh"))
        server.enqueue(profileResponse("New User", "new@example.com"))
        fake.writeFailure = { key, value ->
            if (key == AppPreferences.SECRET_ONEDRIVE_REFRESH_TOKEN && value == "new-refresh") {
                IOException("write busy")
            } else {
                null
            }
        }

        val result = manager.handleAuthCallbackUrl(
            "zoterood://oauth/callback?code=code-old&state=$state"
        )
        fake.writeFailure = null

        assertTrue("expected the callback commit to fail", result.isFailure)
        val error = result.exceptionOrNull() as? OneDriveAuthException
        assertNotNull("expected OneDriveAuthException, got ${result.exceptionOrNull()}", error)
        assertEquals("credential_commit_failed", error!!.oauthError)
        assertFalse("NOT_PERSISTED must not require reauth", error.requiresReauth)

        assertEquals("old-access", prefs.oneDriveAccessToken)
        assertEquals("old-refresh", prefs.oneDriveRefreshToken)
        assertEquals("old@example.com", prefs.oneDriveAccountEmail)
        assertEquals("Old User", prefs.oneDriveAccountDisplayName)
        assertEquals(1_800_000_000_000L, prefs.oneDriveTokenExpiresAt)
        assertEquals(OneDriveScopeStatus.VERIFIED_READ_ONLY, prefs.oneDriveScopeStatus)
        assertEquals("client-old", prefs.oneDriveIssuedClientId)
        assertEquals("client-old", general.getString(AppPreferences.KEY_ONEDRIVE_ISSUED_CLIENT_ID))
        assertEquals("old-commit", prefs.oneDriveSessionCommitId)

        assertEquals("old-access", fake.peekString(AppPreferences.SECRET_ONEDRIVE_ACCESS_TOKEN))
        assertEquals("old-refresh", fake.peekString(AppPreferences.SECRET_ONEDRIVE_REFRESH_TOKEN))
        assertEquals("old@example.com", fake.peekString(AppPreferences.SECRET_ONEDRIVE_ACCOUNT_EMAIL))
        assertEquals("Old User", fake.peekString(AppPreferences.SECRET_ONEDRIVE_ACCOUNT_DISPLAY_NAME))
        assertEquals("old-commit", fake.peekString(AppPreferences.SECRET_ONEDRIVE_SESSION_COMMIT_ID))
        assertNull(general.getString(AppPreferences.KEY_ONEDRIVE_SESSION_COMMIT_PENDING))
        assertFalse("a rolled-back transient write must not stay parked", prefs.hasParkedSecretWrites)
        assertFalse(prefs.oneDriveSessionQuarantined)

        val payload = ConfigBackupManager.capture(prefs, nowMillis = 1L)
        assertEquals("old-refresh", payload.oneDrive?.refreshToken)
        assertEquals("old@example.com", payload.oneDrive?.accountEmail)
        assertEquals("Old User", payload.oneDrive?.accountDisplayName)

        val restarted = prefsFor(fake, general)
        assertEquals("old-access", restarted.oneDriveAccessToken)
        assertEquals("old-refresh", restarted.oneDriveRefreshToken)
        assertEquals("old@example.com", restarted.oneDriveAccountEmail)
        assertEquals("Old User", restarted.oneDriveAccountDisplayName)
        assertEquals(1_800_000_000_000L, restarted.oneDriveTokenExpiresAt)
        assertEquals(OneDriveScopeStatus.VERIFIED_READ_ONLY, restarted.oneDriveScopeStatus)
        assertEquals("old-commit", restarted.oneDriveSessionCommitId)
        assertNotNull(ConfigBackupManager.capture(restarted, nowMillis = 1L))
    }

    @Test
    fun refreshCommitSuccessUpdatesAllFieldsAndFailureKeepsPreviousSet() = runBlocking {
        val fake = PersistentFakeSecretStore(strings)
        val base = InMemoryGeneralPrefsStore()
        seedNewFormatSession(
            fake = fake,
            base = base,
            access = "old-access",
            refresh = "old-refresh",
            expiresAt = currentTimeMs - 1_000L,
            email = "old@example.com",
            display = "Old User",
            scope = OneDriveScopeStatus.UNVERIFIED,
            commitId = "old-commit",
            issued = "client-refresh",
            configuredClientId = "client-refresh"
        )
        val general = TestGeneralPrefsStore(base)
        val prefs = prefsFor(fake, general)
        val manager = managerFor(prefs)

        server.enqueue(tokenResponse("first-access", "first-refresh"))
        val first = manager.forceRefreshAccessToken()
        val firstExpires = currentTimeMs + 3_600_000L
        assertTrue("Expected the first refresh to succeed: ${first.exceptionOrNull()}", first.isSuccess)
        assertEquals("first-access", first.getOrNull())
        assertEquals("first-access", prefs.oneDriveAccessToken)
        assertEquals("first-refresh", prefs.oneDriveRefreshToken)
        assertEquals("first-refresh", fake.peekString(AppPreferences.SECRET_ONEDRIVE_REFRESH_TOKEN))
        assertEquals(firstExpires, prefs.oneDriveTokenExpiresAt)
        assertEquals(OneDriveScopeStatus.VERIFIED_READ_ONLY, prefs.oneDriveScopeStatus)
        assertEquals("client-refresh", prefs.oneDriveIssuedClientId)
        assertEquals("client-refresh", general.getString(AppPreferences.KEY_ONEDRIVE_ISSUED_CLIENT_ID))
        val firstCommitId = prefs.oneDriveSessionCommitId
        assertNotNull(firstCommitId)
        assertNotEquals("old-commit", firstCommitId)
        assertEquals(firstCommitId, fake.peekString(AppPreferences.SECRET_ONEDRIVE_SESSION_COMMIT_ID))
        assertNull(general.getString(AppPreferences.KEY_ONEDRIVE_SESSION_COMMIT_PENDING))

        currentTimeMs += 60_000L
        server.enqueue(tokenResponse("second-access", "second-refresh"))
        fake.writeFailure = { key, value ->
            if (key == AppPreferences.SECRET_ONEDRIVE_REFRESH_TOKEN && value == "second-refresh") {
                IOException("write busy")
            } else {
                null
            }
        }

        val second = manager.forceRefreshAccessToken()
        fake.writeFailure = null

        assertTrue("expected the second refresh to fail", second.isFailure)
        val error = second.exceptionOrNull() as? OneDriveAuthException
        assertNotNull("expected OneDriveAuthException, got ${second.exceptionOrNull()}", error)
        assertEquals("credential_commit_failed", error!!.oauthError)
        assertFalse(error.requiresReauth)

        assertEquals("first-access", prefs.oneDriveAccessToken)
        assertEquals("first-refresh", prefs.oneDriveRefreshToken)
        assertEquals("first-refresh", fake.peekString(AppPreferences.SECRET_ONEDRIVE_REFRESH_TOKEN))
        assertEquals(firstExpires, prefs.oneDriveTokenExpiresAt)
        assertEquals(OneDriveScopeStatus.VERIFIED_READ_ONLY, prefs.oneDriveScopeStatus)
        assertEquals("client-refresh", prefs.oneDriveIssuedClientId)
        assertEquals("client-refresh", general.getString(AppPreferences.KEY_ONEDRIVE_ISSUED_CLIENT_ID))
        assertEquals(firstCommitId, prefs.oneDriveSessionCommitId)
        assertEquals(firstCommitId, fake.peekString(AppPreferences.SECRET_ONEDRIVE_SESSION_COMMIT_ID))
        assertNull(general.getString(AppPreferences.KEY_ONEDRIVE_SESSION_COMMIT_PENDING))
        assertFalse(prefs.hasParkedSecretWrites)
        assertFalse(prefs.oneDriveSessionQuarantined)
    }

    @Test
    fun refreshWithoutNewRefreshTokenKeepsStoredRefreshAndUpdatesMetadata() = runBlocking {
        val fake = PersistentFakeSecretStore(strings)
        val base = InMemoryGeneralPrefsStore()
        seedNewFormatSession(
            fake = fake,
            base = base,
            access = "old-access",
            refresh = "old-refresh",
            expiresAt = currentTimeMs - 1_000L,
            email = "old@example.com",
            display = "Old User",
            scope = OneDriveScopeStatus.UNVERIFIED,
            commitId = "old-commit",
            issued = "client-refresh",
            configuredClientId = "client-refresh"
        )
        val general = TestGeneralPrefsStore(base)
        val prefs = prefsFor(fake, general)
        val manager = managerFor(prefs)

        server.enqueue(
            MockResponse().setResponseCode(200).setBody(
                """{"token_type":"Bearer","expires_in":3600,"access_token":"next-access","scope":"Files.Read User.Read offline_access"}"""
            )
        )

        val result = manager.forceRefreshAccessToken()
        val expectedExpires = currentTimeMs + 3_600_000L

        assertTrue("Expected refresh to succeed: ${result.exceptionOrNull()}", result.isSuccess)
        assertEquals("next-access", result.getOrNull())
        assertEquals(
            "a refresh response without a new refresh token must keep the stored one",
            "old-refresh",
            prefs.oneDriveRefreshToken
        )
        assertEquals("old-refresh", fake.peekString(AppPreferences.SECRET_ONEDRIVE_REFRESH_TOKEN))
        assertTrue(
            "the refresh batch must not write the refresh token key when the response omits it",
            fake.putStringCalls.none { (key, _) ->
                key == AppPreferences.SECRET_ONEDRIVE_REFRESH_TOKEN
            }
        )
        assertEquals("next-access", prefs.oneDriveAccessToken)
        assertEquals(expectedExpires, prefs.oneDriveTokenExpiresAt)
        assertEquals(OneDriveScopeStatus.VERIFIED_READ_ONLY, prefs.oneDriveScopeStatus)
        assertEquals("client-refresh", prefs.oneDriveIssuedClientId)
        assertEquals("client-refresh", general.getString(AppPreferences.KEY_ONEDRIVE_ISSUED_CLIENT_ID))
        val commitId = prefs.oneDriveSessionCommitId
        assertNotNull(commitId)
        assertNotEquals("old-commit", commitId)
        assertEquals(commitId, fake.peekString(AppPreferences.SECRET_ONEDRIVE_SESSION_COMMIT_ID))
        assertNull(general.getString(AppPreferences.KEY_ONEDRIVE_SESSION_COMMIT_PENDING))

        val payload = ConfigBackupManager.capture(prefs, nowMillis = 1L)
        assertEquals("old-refresh", payload.oneDrive?.refreshToken)
    }

    @Test
    fun partialUnknownCommitQuarantinesSessionAndStartupClearsMixedState() = runBlocking {
        // A: a partial rollback leaves mixed evidence and quarantines the session.
        val fakeA = PersistentFakeSecretStore(strings)
        val baseA = InMemoryGeneralPrefsStore()
        val generalA = TestGeneralPrefsStore(baseA)
        val prefsA = AppPreferences.createForTesting(
            secretStore = fakeA,
            generalStore = generalA,
            strings = strings
        )
        val managerA = managerFor(prefsA)
        // Seed after construction so the manager's startup grant check does not drop WRITE_DETECTED.
        seedNewFormatSession(
            fake = fakeA,
            base = baseA,
            access = "old-access",
            refresh = "old-refresh",
            expiresAt = 1_900_000_000_000L,
            email = "old@example.com",
            display = "Old User",
            scope = OneDriveScopeStatus.WRITE_DETECTED,
            commitId = "old-commit",
            issued = "old-client",
            configuredClientId = "old-client"
        )

        managerA.buildAuthorizeUrl("old-client").getOrThrow()
        val state = prefsA.oneDriveOAuthState!!
        server.enqueue(tokenResponse("new-access", "new-refresh"))
        server.enqueue(profileResponse("New User", "new@example.com"))
        var scopeFailureTriggered = false
        fakeA.writeFailure = { key, value ->
            if (
                key == AppPreferences.SECRET_ONEDRIVE_SCOPE_STATUS &&
                value == OneDriveScopeStatus.VERIFIED_READ_ONLY.persistedValue
            ) {
                scopeFailureTriggered = true
                IOException("scope write busy")
            } else if (
                scopeFailureTriggered &&
                key == AppPreferences.SECRET_ONEDRIVE_ACCESS_TOKEN &&
                value == "old-access"
            ) {
                IOException("rollback write busy")
            } else {
                null
            }
        }

        val callback = managerA.handleAuthCallbackUrl(
            "zoterood://oauth/callback?code=code-a&state=$state"
        )

        assertTrue("expected the callback commit to fail", callback.isFailure)
        val callbackError = callback.exceptionOrNull() as? OneDriveAuthException
        assertNotNull("expected OneDriveAuthException, got ${callback.exceptionOrNull()}", callbackError)
        assertTrue("PARTIAL_UNKNOWN must require reauth", callbackError!!.requiresReauth)
        assertEquals("credential_commit_failed", callbackError.oauthError)
        assertFalse("account must be signed out after PARTIAL_UNKNOWN", managerA.accountState.value.isSignedIn)
        assertTrue(scopeFailureTriggered)
        assertTrue(prefsA.oneDriveSessionQuarantined)

        val markerA = generalA.getString(AppPreferences.KEY_ONEDRIVE_SESSION_COMMIT_PENDING)
        assertNotNull("the new commit token must stay as quarantine evidence", markerA)
        assertTrue(markerA!!.isNotBlank())
        assertNotEquals("old-commit", markerA)
        assertEquals("old-client", prefsA.oneDriveIssuedClientId)
        assertEquals("old-client", generalA.getString(AppPreferences.KEY_ONEDRIVE_ISSUED_CLIENT_ID))
        assertQuarantinedMask(prefsA)

        assertEquals("new-access", fakeA.peekString(AppPreferences.SECRET_ONEDRIVE_ACCESS_TOKEN))
        assertEquals("old-refresh", fakeA.peekString(AppPreferences.SECRET_ONEDRIVE_REFRESH_TOKEN))
        assertEquals("WriteDetected", fakeA.peekString(AppPreferences.SECRET_ONEDRIVE_SCOPE_STATUS))
        assertEquals("old-commit", fakeA.peekString(AppPreferences.SECRET_ONEDRIVE_SESSION_COMMIT_ID))
        assertTrue(
            "write log must show the partially committed access token",
            fakeA.writeLog.contains(
                "putString:${AppPreferences.SECRET_ONEDRIVE_ACCESS_TOKEN}=new-access"
            )
        )
        assertTrue(
            "write log must show the successful rollback of the refresh token",
            fakeA.writeLog.contains(
                "putString:${AppPreferences.SECRET_ONEDRIVE_REFRESH_TOKEN}=old-refresh"
            )
        )

        // B: a NOT_PERSISTED refresh commit restores the prior quarantine evidence.
        val T1 = generalA.getString(AppPreferences.KEY_ONEDRIVE_SESSION_COMMIT_PENDING)!!
        val issued1 = prefsA.oneDriveIssuedClientId
        assertEquals(issued1, generalA.getString(AppPreferences.KEY_ONEDRIVE_ISSUED_CLIENT_ID))
        val applyPendingBefore = generalA.getString(AppPreferences.KEY_ONEDRIVE_SESSION_APPLY_PENDING)
        assertNull(applyPendingBefore)

        fakeA.writeFailure = null
        var injectedRefreshFailures = 0
        fakeA.writeFailure = { key, value ->
            if (key == AppPreferences.SECRET_ONEDRIVE_REFRESH_TOKEN && value == "new-refresh-b") {
                injectedRefreshFailures++
                IOException("write busy")
            } else {
                null
            }
        }
        val putCallsBefore = fakeA.putStringCalls.size
        val outcomeB = prefsA.commitOneDriveRefresh(
            accessToken = "new-access-b",
            refreshToken = "new-refresh-b",
            expiresAtMillis = 1_900_000_000_000L,
            scopeStatus = OneDriveScopeStatus.VERIFIED_READ_ONLY,
            issuerClientId = "client-b"
        )
        fakeA.writeFailure = null

        assertEquals(SecretBatchCommitOutcome.NOT_PERSISTED, outcomeB)
        assertEquals("the injected refresh write failure must have fired once", 1, injectedRefreshFailures)
        assertTrue(
            "the refresh batch must have attempted delegated writes",
            fakeA.putStringCalls.size > putCallsBefore
        )
        val attemptsAfter = fakeA.putStringCalls.drop(putCallsBefore)
        val refreshIndex = attemptsAfter.indexOf(
            AppPreferences.SECRET_ONEDRIVE_REFRESH_TOKEN to "new-refresh-b"
        )
        val accessIndex = attemptsAfter.indexOf(
            AppPreferences.SECRET_ONEDRIVE_ACCESS_TOKEN to "new-access-b"
        )
        assertTrue("expected the new refresh write attempt: $attemptsAfter", refreshIndex >= 0)
        assertTrue("expected the access write before the refresh write: $attemptsAfter", accessIndex >= 0)
        assertTrue("expected the access write before the refresh write: $attemptsAfter", accessIndex < refreshIndex)

        assertEquals(T1, generalA.getString(AppPreferences.KEY_ONEDRIVE_SESSION_COMMIT_PENDING))
        assertEquals(issued1, prefsA.oneDriveIssuedClientId)
        assertEquals(issued1, generalA.getString(AppPreferences.KEY_ONEDRIVE_ISSUED_CLIENT_ID))
        assertTrue(prefsA.oneDriveSessionQuarantined)
        assertEquals(applyPendingBefore, generalA.getString(AppPreferences.KEY_ONEDRIVE_SESSION_APPLY_PENDING))
        assertNull(applyPendingBefore)
        assertNull(generalA.getString(AppPreferences.KEY_ZOTERO_IDENTITY_APPLY_PENDING))
        assertQuarantinedMask(prefsA)

        // C: restart on a fresh disk with marker=T1 (mismatching the secret commit id) clears everything.
        val fakeC = PersistentFakeSecretStore(strings)
        val baseC = InMemoryGeneralPrefsStore()
        seedNewFormatSession(
            fake = fakeC,
            base = baseC,
            access = "restart-access",
            refresh = "restart-refresh",
            expiresAt = 1_800_000_000_000L,
            email = "restart@example.com",
            display = "Restart User",
            scope = OneDriveScopeStatus.VERIFIED_READ_ONLY,
            commitId = "restart-commit",
            issued = "client-stale",
            configuredClientId = "client-stale",
            marker = T1
        )
        val generalC = TestGeneralPrefsStore(baseC)
        val prefsC = prefsFor(fakeC, generalC)

        assertFalse(prefsC.oneDriveSessionQuarantined)
        assertNull(prefsC.oneDriveAccessToken)
        assertNull(prefsC.oneDriveRefreshToken)
        assertNull(prefsC.oneDriveAccountEmail)
        assertNull(prefsC.oneDriveAccountDisplayName)
        assertEquals(0L, prefsC.oneDriveTokenExpiresAt)
        assertEquals(OneDriveScopeStatus.UNVERIFIED, prefsC.oneDriveScopeStatus)
        assertNull(prefsC.oneDriveIssuedClientId)
        assertNull(generalC.getString(AppPreferences.KEY_ONEDRIVE_ISSUED_CLIENT_ID))
        assertNull(generalC.getString(AppPreferences.KEY_ONEDRIVE_SESSION_COMMIT_PENDING))
        assertNull(prefsC.oneDriveSessionIssuerClientId)
        assertNull(prefsC.oneDriveSessionCommitId)
        assertNull(fakeC.peekString(AppPreferences.SECRET_ONEDRIVE_ACCESS_TOKEN))
        assertNull(fakeC.peekString(AppPreferences.SECRET_ONEDRIVE_REFRESH_TOKEN))
        assertNull(fakeC.peekString(AppPreferences.SECRET_ONEDRIVE_ACCOUNT_EMAIL))
        assertNull(fakeC.peekString(AppPreferences.SECRET_ONEDRIVE_ACCOUNT_DISPLAY_NAME))
        assertNull(fakeC.peekString(AppPreferences.SECRET_ONEDRIVE_SCOPE_STATUS))
        assertNull(fakeC.peekString(AppPreferences.SECRET_ONEDRIVE_SESSION_COMMIT_ID))

        // D: restart with a matching marker promotes the new session instead of clearing it.
        val fakeD = PersistentFakeSecretStore(strings)
        val baseD = InMemoryGeneralPrefsStore()
        seedNewFormatSession(
            fake = fakeD,
            base = baseD,
            access = "keep-access",
            refresh = "keep-refresh",
            expiresAt = 1_800_000_000_000L,
            email = "keep@example.com",
            display = "Keep User",
            scope = OneDriveScopeStatus.VERIFIED_READ_ONLY,
            commitId = "match-commit",
            issued = "match-client",
            configuredClientId = "match-client",
            marker = "match-commit"
        )
        val generalD = TestGeneralPrefsStore(baseD)
        val prefsD = prefsFor(fakeD, generalD)

        assertFalse(prefsD.oneDriveSessionQuarantined)
        assertEquals("keep-access", prefsD.oneDriveAccessToken)
        assertEquals("keep-refresh", prefsD.oneDriveRefreshToken)
        assertEquals("keep@example.com", prefsD.oneDriveAccountEmail)
        assertEquals("Keep User", prefsD.oneDriveAccountDisplayName)
        assertEquals(1_800_000_000_000L, prefsD.oneDriveTokenExpiresAt)
        assertEquals(OneDriveScopeStatus.VERIFIED_READ_ONLY, prefsD.oneDriveScopeStatus)
        assertEquals("match-client", prefsD.oneDriveSessionIssuerClientId)
        assertEquals("match-commit", prefsD.oneDriveSessionCommitId)
        assertNull(generalD.getString(AppPreferences.KEY_ONEDRIVE_SESSION_COMMIT_PENDING))
        val payloadD = ConfigBackupManager.capture(prefsD, nowMillis = 1L)
        assertEquals("keep-refresh", payloadD.oneDrive?.refreshToken)
    }

    @Test
    fun clearOneDriveTokensClearsMetadataAndPendingMarker() {
        // A: new-format session plus legacy general keys; a durable control cleanup clears everything.
        val fakeA = PersistentFakeSecretStore(strings)
        val baseA = InMemoryGeneralPrefsStore()
        seedNewFormatSession(
            fake = fakeA,
            base = baseA,
            access = "access-a",
            refresh = "refresh-a",
            expiresAt = 1_800_000_000_000L,
            email = "a@example.com",
            display = "Alice A",
            scope = OneDriveScopeStatus.VERIFIED_READ_ONLY,
            commitId = "commit-a",
            issued = "client-a",
            configuredClientId = "client-a"
        )
        val generalA = TestGeneralPrefsStore(baseA)
        val prefsA = prefsFor(fakeA, generalA)
        // Seed the legacy plaintext keys after construction so the constructor migration cannot
        // consume them before clearOneDriveTokens removes them.
        generalA.putString(AppPreferences.KEY_ONEDRIVE_ACCOUNT_EMAIL, "legacy-a@example.com")
        generalA.putString(AppPreferences.KEY_ONEDRIVE_ACCOUNT_DISPLAY_NAME, "Legacy A")
        generalA.putString(
            AppPreferences.KEY_ONEDRIVE_SCOPE_STATUS,
            OneDriveScopeStatus.VERIFIED_READ_ONLY.persistedValue
        )
        fakeA.clearLogs()

        prefsA.clearOneDriveTokens()

        val expectedRemoved = setOf(
            AppPreferences.SECRET_ONEDRIVE_ACCESS_TOKEN,
            AppPreferences.SECRET_ONEDRIVE_REFRESH_TOKEN,
            AppPreferences.SECRET_ONEDRIVE_TOKEN_EXPIRES_AT,
            AppPreferences.SECRET_ONEDRIVE_ACCOUNT_EMAIL,
            AppPreferences.SECRET_ONEDRIVE_ACCOUNT_DISPLAY_NAME,
            AppPreferences.SECRET_ONEDRIVE_SCOPE_STATUS,
            AppPreferences.SECRET_ONEDRIVE_SESSION_COMMIT_ID
        )
        val removedKeys = fakeA.removeKeyCalls.flatten()
        assertEquals("clearOneDriveTokens must delete exactly the seven session keys", expectedRemoved, removedKeys.toSet())
        assertEquals("clearOneDriveTokens must not delete any other secret key", 7, removedKeys.size)
        assertNull(generalA.getString(AppPreferences.KEY_ONEDRIVE_ACCOUNT_EMAIL))
        assertNull(generalA.getString(AppPreferences.KEY_ONEDRIVE_ACCOUNT_DISPLAY_NAME))
        assertNull(generalA.getString(AppPreferences.KEY_ONEDRIVE_SCOPE_STATUS))
        assertNull(generalA.getString(AppPreferences.KEY_ONEDRIVE_SESSION_COMMIT_PENDING))
        assertNull(generalA.getString(AppPreferences.KEY_ONEDRIVE_SESSION_APPLY_PENDING))
        assertEquals("client-a", prefsA.oneDriveIssuedClientId)
        assertEquals("client-a", generalA.getString(AppPreferences.KEY_ONEDRIVE_ISSUED_CLIENT_ID))
        assertEquals("client-a", generalA.getString(AppPreferences.KEY_ONEDRIVE_CLIENT_ID))
        assertNull(prefsA.oneDriveAccessToken)
        assertNull(prefsA.oneDriveRefreshToken)
        assertNull(prefsA.oneDriveAccountEmail)
        assertNull(prefsA.oneDriveAccountDisplayName)
        assertEquals(0L, prefsA.oneDriveTokenExpiresAt)
        assertEquals(OneDriveScopeStatus.UNVERIFIED, prefsA.oneDriveScopeStatus)
        assertFalse(prefsA.oneDriveSessionQuarantined)

        val restartedA = prefsFor(fakeA, generalA)
        assertNull(restartedA.oneDriveAccessToken)
        assertNull(restartedA.oneDriveRefreshToken)
        assertNull(restartedA.oneDriveAccountEmail)
        assertNull(restartedA.oneDriveAccountDisplayName)
        assertEquals(0L, restartedA.oneDriveTokenExpiresAt)
        assertEquals(OneDriveScopeStatus.UNVERIFIED, restartedA.oneDriveScopeStatus)
        assertEquals("client-a", restartedA.oneDriveIssuedClientId)
        assertNull(generalA.getString(AppPreferences.KEY_ONEDRIVE_SESSION_COMMIT_PENDING))

        // B: a failed durable marker cleanup keeps the marker and quarantines the session; the next
        // launch only clears the marker and keeps the issued client id.
        val fakeB = PersistentFakeSecretStore(strings)
        val baseB = InMemoryGeneralPrefsStore()
        seedNewFormatSession(
            fake = fakeB,
            base = baseB,
            access = "access-b",
            refresh = "refresh-b",
            expiresAt = 1_800_000_000_000L,
            email = "b@example.com",
            display = "Bob B",
            scope = OneDriveScopeStatus.VERIFIED_READ_ONLY,
            commitId = "commit-b",
            issued = "client-a",
            configuredClientId = "client-a"
        )
        val generalB = FailingDurableGeneralStore(backing = baseB, failNullCleanup = true)
        val prefsB = prefsFor(fakeB, generalB)
        generalB.putString(AppPreferences.KEY_ONEDRIVE_SESSION_COMMIT_PENDING, "T")

        prefsB.clearOneDriveTokens()

        assertNull(prefsB.oneDriveAccessToken)
        assertNull(prefsB.oneDriveRefreshToken)
        assertNull(prefsB.oneDriveAccountEmail)
        assertNull(prefsB.oneDriveAccountDisplayName)
        assertEquals(0L, prefsB.oneDriveTokenExpiresAt)
        assertEquals(OneDriveScopeStatus.UNVERIFIED, prefsB.oneDriveScopeStatus)
        assertNull(prefsB.oneDriveSessionCommitId)
        assertNull(fakeB.peekString(AppPreferences.SECRET_ONEDRIVE_ACCESS_TOKEN))
        assertNull(fakeB.peekString(AppPreferences.SECRET_ONEDRIVE_REFRESH_TOKEN))
        assertNull(fakeB.peekString(AppPreferences.SECRET_ONEDRIVE_ACCOUNT_EMAIL))
        assertNull(fakeB.peekString(AppPreferences.SECRET_ONEDRIVE_ACCOUNT_DISPLAY_NAME))
        assertNull(fakeB.peekString(AppPreferences.SECRET_ONEDRIVE_SCOPE_STATUS))
        assertNull(fakeB.peekString(AppPreferences.SECRET_ONEDRIVE_SESSION_COMMIT_ID))
        assertEquals("T", generalB.getString(AppPreferences.KEY_ONEDRIVE_SESSION_COMMIT_PENDING))
        assertEquals("client-a", prefsB.oneDriveIssuedClientId)
        assertEquals("client-a", generalB.getString(AppPreferences.KEY_ONEDRIVE_ISSUED_CLIENT_ID))
        assertTrue("a failed marker cleanup must quarantine the session", prefsB.oneDriveSessionQuarantined)

        generalB.failNullCleanup = false
        val restartedB = prefsFor(fakeB, generalB)

        assertNull(generalB.getString(AppPreferences.KEY_ONEDRIVE_SESSION_COMMIT_PENDING))
        assertEquals("client-a", restartedB.oneDriveIssuedClientId)
        assertEquals("client-a", generalB.getString(AppPreferences.KEY_ONEDRIVE_ISSUED_CLIENT_ID))
        assertFalse("the token-only residual must not stay quarantined", restartedB.oneDriveSessionQuarantined)
        assertNull(restartedB.oneDriveAccessToken)
        assertNull(restartedB.oneDriveRefreshToken)
        assertEquals(OneDriveScopeStatus.UNVERIFIED, restartedB.oneDriveScopeStatus)
        assertTrue(restartedB.readOneDriveSessionSnapshot().complete)
        val payloadB = ConfigBackupManager.capture(restartedB, nowMillis = 1L)
        assertEquals("client-a", payloadB.oneDrive?.clientId)
        assertNull(payloadB.oneDrive?.refreshToken)
    }

    @Test
    fun runNonAtomicBatchClassifiesAppliedRollbackAndTypeConflict() {
        val fake = PersistentFakeSecretStore(strings)
        val store = ResilientSecretStore(fake)

        // a) A normal batch persists every mutation.
        fake.seedString("batch-r", "old-r")
        fake.seedString("batch-clear", "old-clear")
        val outcomeA = store.writeBatch(
            SecretWriteBatch(
                listOf(
                    SecretMutation.PutString("batch-a", "one"),
                    SecretMutation.PutLong("batch-l", 42L),
                    SecretMutation.Remove("batch-r"),
                    SecretMutation.PutString("batch-clear", null)
                )
            )
        )
        assertEquals(SecretBatchCommitOutcome.PERSISTED, outcomeA)
        assertEquals("one", fake.peekString("batch-a"))
        assertEquals(42L, fake.getLong("batch-l", 0L))
        assertNull(fake.peekString("batch-r"))
        assertNull(fake.peekString("batch-clear"))
        assertFalse(store.hasParkedWrites)

        // b) A later forward failure rolls the applied keys back to their old values.
        fake.seedString("keep-string", "before")
        fake.seedLong("keep-long", 7L)
        fake.writeFailure = { key, value ->
            if (key == "fail-key" && value == "boom") IOException("write busy") else null
        }
        val outcomeB = store.writeBatch(
            SecretWriteBatch(
                listOf(
                    SecretMutation.PutString("keep-string", "after"),
                    SecretMutation.PutLong("keep-long", 99L),
                    SecretMutation.PutString("fresh-key", "fresh"),
                    SecretMutation.PutString("fail-key", "boom")
                )
            )
        )
        fake.writeFailure = null
        assertEquals(SecretBatchCommitOutcome.NOT_PERSISTED, outcomeB)
        assertEquals("before", fake.peekString("keep-string"))
        assertEquals(7L, fake.getLong("keep-long", 0L))
        assertNull(fake.peekString("fresh-key"))
        assertNull(fake.peekString("fail-key"))

        // c) A rollback failure leaves mixed evidence and classifies PARTIAL_UNKNOWN.
        fake.seedString("c-ok", "old-ok")
        fake.seedString("c-ok2", "old-ok2")
        fake.writeFailure = { key, value ->
            when {
                key == "c-fail" && value == "new-fail" -> IOException("forward busy")
                key == "c-ok" && value == "old-ok" -> IOException("rollback busy")
                else -> null
            }
        }
        val outcomeC = store.writeBatch(
            SecretWriteBatch(
                listOf(
                    SecretMutation.PutString("c-ok", "new-ok"),
                    SecretMutation.PutString("c-ok2", "new-ok2"),
                    SecretMutation.PutString("c-fail", "new-fail")
                )
            )
        )
        fake.writeFailure = null
        assertEquals(SecretBatchCommitOutcome.PARTIAL_UNKNOWN, outcomeC)
        assertEquals("the failed rollback must keep the new value", "new-ok", fake.peekString("c-ok"))
        assertEquals("the successful rollback must restore the old value", "old-ok2", fake.peekString("c-ok2"))
        assertNull(fake.peekString("c-fail"))

        // d) A key that currently holds both a string and a long is a type conflict: no writes.
        fake.seedString("conflict", "text")
        fake.seedLong("conflict", 5L)
        val putStringsBefore = fake.putStringCalls.size
        val putLongsBefore = fake.putLongCalls.size
        val outcomeD = store.writeBatch(
            SecretWriteBatch(listOf(SecretMutation.PutString("conflict", "new-text")))
        )
        assertEquals(SecretBatchCommitOutcome.PARTIAL_UNKNOWN, outcomeD)
        assertEquals(putStringsBefore, fake.putStringCalls.size)
        assertEquals(putLongsBefore, fake.putLongCalls.size)
        assertEquals("text", fake.peekString("conflict"))
        assertEquals(5L, fake.getLong("conflict", 0L))

        // e) A non-persistent delegate remaps PERSISTED to APPLIED_VOLATILE_ONLY.
        val volatileFake = PersistentFakeSecretStore(strings, persistent = false)
        val volatileStore = ResilientSecretStore(volatileFake)
        val outcomeE = volatileStore.writeBatch(
            SecretWriteBatch(
                listOf(
                    SecretMutation.PutString("vol-key", "value"),
                    SecretMutation.PutLong("vol-long", 11L)
                )
            )
        )
        assertEquals(SecretBatchCommitOutcome.APPLIED_VOLATILE_ONLY, outcomeE)
        assertEquals("value", volatileFake.peekString("vol-key"))
        assertEquals(11L, volatileFake.getLong("vol-long", 0L))
    }

    @Test
    fun secretHealthMaterialStateAndInitFailureFallbackGuard() = runBlocking {
        // A: health and material state over a healthy persistent store, parking and replaying.
        val fakeA = PersistentFakeSecretStore(strings)
        val prefsA = persistentPrefs(strings, fakeA, TestGeneralPrefsStore())
        assertEquals(SecretReadHealth.HEALTHY, prefsA.secretReadHealth())
        assertEquals(OneDriveSessionMaterialState.NONE, prefsA.oneDriveSessionMaterialState())

        prefsA.oneDriveAccessToken = "access-a"
        prefsA.oneDriveRefreshToken = "refresh-a"
        prefsA.oneDrivePkceCodeVerifier = "verifier-a"
        prefsA.oneDriveOAuthState = "state-a"
        assertEquals(SecretReadHealth.HEALTHY, prefsA.secretReadHealth())
        assertEquals(OneDriveSessionMaterialState.PRESENT, prefsA.oneDriveSessionMaterialState())

        fakeA.writeFailure = { key, value ->
            if (key == AppPreferences.SECRET_ONEDRIVE_ACCESS_TOKEN && value == null) {
                IOException("delete busy")
            } else {
                null
            }
        }
        prefsA.oneDriveAccessToken = null
        assertTrue(prefsA.hasParkedSecretWrites)
        assertEquals(SecretReadHealth.UNKNOWN, prefsA.secretReadHealth())
        assertEquals(OneDriveSessionMaterialState.UNKNOWN, prefsA.oneDriveSessionMaterialState())

        fakeA.writeFailure = null
        assertNull(prefsA.oneDriveAccessToken)
        assertFalse(prefsA.hasParkedSecretWrites)
        assertEquals(SecretReadHealth.HEALTHY, prefsA.secretReadHealth())
        assertEquals(OneDriveSessionMaterialState.PRESENT, prefsA.oneDriveSessionMaterialState())

        // B: an init-failed launch stays fail-closed while the in-memory fallback keeps material.
        val inMemory = InMemorySecretStore(strings)
        inMemory.putString(AppPreferences.SECRET_ONEDRIVE_ACCESS_TOKEN, "mem-access")
        inMemory.putString(AppPreferences.SECRET_ONEDRIVE_REFRESH_TOKEN, "mem-refresh")
        inMemory.putString(AppPreferences.SECRET_ONEDRIVE_ACCOUNT_EMAIL, "mem@example.com")
        inMemory.putString(AppPreferences.SECRET_ONEDRIVE_ACCOUNT_DISPLAY_NAME, "Mem User")
        inMemory.putLong(AppPreferences.SECRET_ONEDRIVE_TOKEN_EXPIRES_AT, 1_800_000_000_000L)
        val resilient = ResilientSecretStore(inMemory)
        val generalB = TestGeneralPrefsStore()
        val prefsB = AppPreferences(
            secretStore = resilient,
            generalStore = generalB,
            initFailure = AppPreferences.StoreInitFailure(null, "KeystoreInit")
        )
        assertEquals(SecretReadHealth.UNKNOWN, prefsB.secretReadHealth())
        assertEquals(OneDriveSessionMaterialState.UNKNOWN, prefsB.oneDriveSessionMaterialState())
        assertFalse(prefsB.canPersistCredentials)
        assertTrue(generalB.writeLog.isEmpty())

        val batchOutcome = resilient.writeBatch(
            SecretWriteBatch(
                listOf(
                    SecretMutation.PutString(AppPreferences.SECRET_ZOTERO_API_KEY, "KEY_UNTRIED")
                )
            )
        )
        assertEquals(SecretBatchCommitOutcome.APPLIED_VOLATILE_ONLY, batchOutcome)
        assertEquals("KEY_UNTRIED", inMemory.getString(AppPreferences.SECRET_ZOTERO_API_KEY))

        assertEquals(
            SecretBatchCommitOutcome.STORAGE_DEGRADED,
            prefsB.commitOneDriveAuthorization(
                accessToken = "auth-access",
                refreshToken = "auth-refresh",
                expiresAtMillis = 1_900_000_000_000L,
                scopeStatus = OneDriveScopeStatus.VERIFIED_READ_ONLY,
                accountEmail = "auth@example.com",
                accountDisplayName = "Auth User",
                issuerClientId = "client-b"
            )
        )
        assertEquals(
            SecretBatchCommitOutcome.STORAGE_DEGRADED,
            prefsB.commitOneDriveRefresh(
                accessToken = "refresh-access",
                refreshToken = "refresh-refresh",
                expiresAtMillis = 1_900_000_000_000L,
                scopeStatus = OneDriveScopeStatus.VERIFIED_READ_ONLY,
                issuerClientId = "client-b"
            )
        )
        assertEquals(
            ZoteroIdentityCommitOutcome.NOT_COMMITTED,
            prefsB.commitZoteroIdentity("KEY", "222", "user", true)
        )
        assertEquals(
            SecretBatchCommitOutcome.STORAGE_DEGRADED,
            prefsB.sealOneDriveSessionOrigin("client-b")
        )

        assertTrue("blocked commits must not write general preferences", generalB.writeLog.isEmpty())
        assertNull(generalB.getString(AppPreferences.KEY_ONEDRIVE_SESSION_COMMIT_PENDING))
        assertNull(generalB.getString(AppPreferences.KEY_ONEDRIVE_ISSUED_CLIENT_ID))
        assertNull(generalB.getString(AppPreferences.KEY_ONEDRIVE_SESSION_APPLY_PENDING))
        assertNull(generalB.getString(AppPreferences.KEY_ZOTERO_IDENTITY_COMMIT_ID))
        assertNull(generalB.getString(AppPreferences.KEY_ZOTERO_IDENTITY_APPLY_PENDING))
        assertNull(generalB.getString(AppPreferences.KEY_ZOTERO_IDENTITY_PENDING_COMMIT_ID))

        val seed = prefsB.oneDriveStartupSeedIfCurrent()
        assertEquals(OneDriveAccountInfo(isSignedIn = false), seed.account)
        assertNull(seed.account.displayName)
        assertNull(seed.account.email)
        assertEquals(0L, seed.account.expiresAtMillis)
        assertTrue(seed.hasAccessToken)
        assertTrue(seed.hasRefreshToken)
        assertTrue(seed.hasAnySessionMaterial)
        assertTrue(seed.complete)

        val managerB = managerFor(prefsB)
        val callback = managerB.handleAuthCallbackUrl(
            "zoterood://oauth/callback?code=code-b&state=state-b"
        )
        assertTrue("a callback on an init-failed launch must fail", callback.isFailure)
        val callbackError = callback.exceptionOrNull() as? OneDriveAuthException
        assertNotNull("expected OneDriveAuthException, got ${callback.exceptionOrNull()}", callbackError)
        assertTrue(callbackError!!.requiresReauth)
        assertFalse("an init-failed launch must not publish a signed-in account", managerB.accountState.value.isSignedIn)

        // C: a non-persistent delegate never reports a batch as PERSISTED.
        val volatileFake = PersistentFakeSecretStore(strings, persistent = false)
        val volatileStore = ResilientSecretStore(volatileFake)
        val outcomeC = volatileStore.writeBatch(
            SecretWriteBatch(listOf(SecretMutation.PutString("volatile-key", "volatile-value")))
        )
        assertEquals(SecretBatchCommitOutcome.APPLIED_VOLATILE_ONLY, outcomeC)
        assertEquals("volatile-value", volatileFake.peekString("volatile-key"))
    }

    @Test
    fun appliedVolatileOnlyCommitIsRejectedAndDoesNotPublishPersistentSession() = runBlocking {
        val store = VolatileBatchSecretStore(strings)
        store.seedString(AppPreferences.SECRET_ONEDRIVE_ACCESS_TOKEN, "old-access")
        store.seedString(AppPreferences.SECRET_ONEDRIVE_REFRESH_TOKEN, "old-refresh")
        store.seedString(AppPreferences.SECRET_ONEDRIVE_ACCOUNT_EMAIL, "old@example.com")
        store.seedString(AppPreferences.SECRET_ONEDRIVE_ACCOUNT_DISPLAY_NAME, "Old User")
        store.seedLong(AppPreferences.SECRET_ONEDRIVE_TOKEN_EXPIRES_AT, 1_800_000_000_000L)
        val base = InMemoryGeneralPrefsStore()
        base.putString(AppPreferences.KEY_ONEDRIVE_CLIENT_ID, "client-a")
        base.putString(AppPreferences.KEY_ONEDRIVE_BASE_PATH, "Zotero/storage")
        base.putString(AppPreferences.KEY_ONEDRIVE_ISSUED_CLIENT_ID, "client-a")
        base.putString(
            AppPreferences.KEY_ONEDRIVE_SCOPE_STATUS,
            OneDriveScopeStatus.VERIFIED_READ_ONLY.persistedValue
        )
        val general = TestGeneralPrefsStore(base)
        val prefs = AppPreferences.createForTesting(
            secretStore = store,
            generalStore = general,
            strings = strings
        )
        assertEquals("old-access", prefs.oneDriveAccessToken)
        assertEquals(OneDriveScopeStatus.VERIFIED_READ_ONLY, prefs.oneDriveScopeStatus)

        val authorizationOutcome = prefs.commitOneDriveAuthorization(
            accessToken = "new-access",
            refreshToken = "new-refresh",
            expiresAtMillis = 1_900_000_000_000L,
            scopeStatus = OneDriveScopeStatus.VERIFIED_READ_ONLY,
            accountEmail = "new@example.com",
            accountDisplayName = "New User",
            issuerClientId = "client-a"
        )
        assertEquals(SecretBatchCommitOutcome.STORAGE_DEGRADED, authorizationOutcome)
        assertNull(general.getString(AppPreferences.KEY_ONEDRIVE_SESSION_COMMIT_PENDING))
        assertEquals("client-a", prefs.oneDriveIssuedClientId)
        assertEquals("client-a", general.getString(AppPreferences.KEY_ONEDRIVE_ISSUED_CLIENT_ID))
        assertQuarantinedMask(prefs)

        val refreshOutcome = prefs.commitOneDriveRefresh(
            accessToken = "refresh-access",
            refreshToken = "refresh-refresh",
            expiresAtMillis = 1_900_000_000_000L,
            scopeStatus = OneDriveScopeStatus.VERIFIED_READ_ONLY,
            issuerClientId = "client-a"
        )
        assertEquals(SecretBatchCommitOutcome.STORAGE_DEGRADED, refreshOutcome)
        assertNull(general.getString(AppPreferences.KEY_ONEDRIVE_SESSION_COMMIT_PENDING))
        assertEquals("client-a", prefs.oneDriveIssuedClientId)
        assertEquals("client-a", general.getString(AppPreferences.KEY_ONEDRIVE_ISSUED_CLIENT_ID))
        assertQuarantinedMask(prefs)

        val manager = managerFor(prefs)
        manager.buildAuthorizeUrl("client-a").getOrThrow()
        val state = prefs.oneDriveOAuthState!!
        server.enqueue(tokenResponse("cb-access", "cb-refresh"))
        server.enqueue(profileResponse("Callback User", "cb@example.com"))

        val result = manager.handleAuthCallbackUrl(
            "zoterood://oauth/callback?code=code-cb&state=$state"
        )

        assertTrue("expected the callback commit to fail", result.isFailure)
        val error = result.exceptionOrNull() as? OneDriveAuthException
        assertNotNull("expected OneDriveAuthException, got ${result.exceptionOrNull()}", error)
        assertTrue("a degraded commit must require reauth", error!!.requiresReauth)
        assertEquals("credential_commit_failed", error.oauthError)
        assertFalse("account must be signed out after STORAGE_DEGRADED", manager.accountState.value.isSignedIn)
        assertNull(general.getString(AppPreferences.KEY_ONEDRIVE_SESSION_COMMIT_PENDING))
        assertEquals("client-a", prefs.oneDriveIssuedClientId)
        assertEquals("client-a", general.getString(AppPreferences.KEY_ONEDRIVE_ISSUED_CLIENT_ID))
        assertQuarantinedMask(prefs)
    }

    @Test
    fun sealAndRestoreOriginManagePendingMarker() {
        // A: seal replaces the origin, clears the legacy scope and leaves no pending marker.
        val fakeA = PersistentFakeSecretStore(strings)
        val baseA = InMemoryGeneralPrefsStore()
        seedNewFormatSession(
            fake = fakeA,
            base = baseA,
            access = "a-access",
            refresh = "a-refresh",
            expiresAt = 1_800_000_000_000L,
            email = "a@example.com",
            display = "A User",
            scope = OneDriveScopeStatus.VERIFIED_READ_ONLY,
            commitId = "commit-a-old",
            issued = "old-issued",
            configuredClientId = "seal-a",
            legacyGeneralScope = OneDriveScopeStatus.VERIFIED_READ_ONLY
        )
        val generalA = TestGeneralPrefsStore(baseA)
        val prefsA = prefsFor(fakeA, generalA)

        val outcomeA = prefsA.sealOneDriveSessionOrigin("seal-a")

        assertEquals(SecretBatchCommitOutcome.PERSISTED, outcomeA)
        assertEquals("seal-a", prefsA.oneDriveIssuedClientId)
        assertEquals("seal-a", generalA.getString(AppPreferences.KEY_ONEDRIVE_ISSUED_CLIENT_ID))
        val newCommitIdA = prefsA.oneDriveSessionCommitId
        assertNotNull(newCommitIdA)
        assertNotEquals("commit-a-old", newCommitIdA)
        assertEquals(newCommitIdA, fakeA.peekString(AppPreferences.SECRET_ONEDRIVE_SESSION_COMMIT_ID))
        assertNull(generalA.getString(AppPreferences.KEY_ONEDRIVE_SESSION_COMMIT_PENDING))
        assertNull(
            "seal must remove the legacy general scope",
            generalA.getString(AppPreferences.KEY_ONEDRIVE_SCOPE_STATUS)
        )
        val snapshotA = prefsA.readOneDriveSessionSnapshot()
        assertTrue(snapshotA.complete)
        assertEquals("seal-a", snapshotA.issuerClientId)
        assertEquals(newCommitIdA, snapshotA.commitId)
        val payloadA = ConfigBackupManager.capture(prefsA, nowMillis = 1L)
        assertEquals("a-refresh", payloadA.oneDrive?.refreshToken)

        // B: a marker equal to the current secret commit id is accepted and cleared by seal.
        val fakeB = PersistentFakeSecretStore(strings)
        val baseB = InMemoryGeneralPrefsStore()
        seedNewFormatSession(
            fake = fakeB,
            base = baseB,
            access = "b-access",
            refresh = "b-refresh",
            expiresAt = 1_800_000_000_000L,
            email = "b@example.com",
            display = "B User",
            scope = OneDriveScopeStatus.VERIFIED_READ_ONLY,
            commitId = "commit-b-old",
            issued = "old-issued-b",
            configuredClientId = "seal-b",
            legacyGeneralScope = OneDriveScopeStatus.VERIFIED_READ_ONLY
        )
        val generalB = TestGeneralPrefsStore(baseB)
        val prefsB = prefsFor(fakeB, generalB)
        generalB.putString(AppPreferences.KEY_ONEDRIVE_SESSION_COMMIT_PENDING, "commit-b-old")

        val outcomeB = prefsB.sealOneDriveSessionOrigin("seal-b")

        assertEquals(SecretBatchCommitOutcome.PERSISTED, outcomeB)
        assertNull(generalB.getString(AppPreferences.KEY_ONEDRIVE_SESSION_COMMIT_PENDING))
        assertEquals("seal-b", prefsB.oneDriveIssuedClientId)
        val newCommitIdB = prefsB.oneDriveSessionCommitId
        assertNotNull(newCommitIdB)
        assertNotEquals("commit-b-old", newCommitIdB)
        assertEquals(newCommitIdB, fakeB.peekString(AppPreferences.SECRET_ONEDRIVE_SESSION_COMMIT_ID))
        assertTrue(prefsB.readOneDriveSessionSnapshot().complete)
        assertNotNull(ConfigBackupManager.capture(prefsB, nowMillis = 1L))

        // C: a stale pending marker rejects seal with zero writes.
        val fakeC = PersistentFakeSecretStore(strings)
        val baseC = InMemoryGeneralPrefsStore()
        seedNewFormatSession(
            fake = fakeC,
            base = baseC,
            access = "c-access",
            refresh = "c-refresh",
            expiresAt = 1_800_000_000_000L,
            email = "c@example.com",
            display = "C User",
            scope = OneDriveScopeStatus.VERIFIED_READ_ONLY,
            commitId = "commit-c-old",
            issued = "old-issued-c",
            configuredClientId = "seal-c"
        )
        val generalC = TestGeneralPrefsStore(baseC)
        val prefsC = prefsFor(fakeC, generalC)
        generalC.putString(AppPreferences.KEY_ONEDRIVE_SESSION_COMMIT_PENDING, "stale")
        assertThrows(ConfigBackupCaptureIncompleteException::class.java) {
            ConfigBackupManager.capture(prefsC, nowMillis = 1L)
        }
        val fakeLogBefore = fakeC.writeLog.toList()
        val putCallsBefore = fakeC.putStringCalls.size
        val removeCallsBefore = fakeC.removeKeyCalls.size
        val generalLogBefore = generalC.writeLog.toList()

        val outcomeC = prefsC.sealOneDriveSessionOrigin("seal-c")

        assertEquals(SecretBatchCommitOutcome.STORAGE_DEGRADED, outcomeC)
        assertEquals(fakeLogBefore, fakeC.writeLog)
        assertEquals(putCallsBefore, fakeC.putStringCalls.size)
        assertEquals(removeCallsBefore, fakeC.removeKeyCalls.size)
        assertEquals(generalLogBefore, generalC.writeLog)
        assertEquals("stale", generalC.getString(AppPreferences.KEY_ONEDRIVE_SESSION_COMMIT_PENDING))
        assertEquals("old-issued-c", prefsC.oneDriveIssuedClientId)
        assertEquals("commit-c-old", fakeC.peekString(AppPreferences.SECRET_ONEDRIVE_SESSION_COMMIT_ID))
        assertThrows(ConfigBackupCaptureIncompleteException::class.java) {
            ConfigBackupManager.capture(prefsC, nowMillis = 1L)
        }

        // D: restore writes the old origin, then restores null origin values.
        val fakeD = PersistentFakeSecretStore(strings)
        val baseD = InMemoryGeneralPrefsStore()
        seedNewFormatSession(
            fake = fakeD,
            base = baseD,
            access = "d-access",
            refresh = "d-refresh",
            expiresAt = 1_800_000_000_000L,
            email = "d@example.com",
            display = "D User",
            scope = OneDriveScopeStatus.VERIFIED_READ_ONLY,
            commitId = "commit-d",
            issued = "current-issued",
            configuredClientId = "client-d"
        )
        val generalD = TestGeneralPrefsStore(baseD)
        val prefsD = prefsFor(fakeD, generalD)
        val oldCommitId = prefsD.oneDriveSessionCommitId
        assertNotNull(oldCommitId)

        val firstRestore = prefsD.restoreOneDriveSessionOrigin("old-issued", oldCommitId, "T-restore")

        assertEquals(SecretBatchCommitOutcome.PERSISTED, firstRestore)
        assertEquals("T-restore", generalD.getString(AppPreferences.KEY_ONEDRIVE_SESSION_COMMIT_PENDING))
        assertEquals("old-issued", prefsD.oneDriveIssuedClientId)
        assertEquals("old-issued", generalD.getString(AppPreferences.KEY_ONEDRIVE_ISSUED_CLIENT_ID))
        assertEquals(oldCommitId, prefsD.oneDriveSessionCommitId)
        assertEquals(oldCommitId, fakeD.peekString(AppPreferences.SECRET_ONEDRIVE_SESSION_COMMIT_ID))

        val secondRestore = prefsD.restoreOneDriveSessionOrigin(null, null, null)

        assertEquals(SecretBatchCommitOutcome.PERSISTED, secondRestore)
        assertNull(generalD.getString(AppPreferences.KEY_ONEDRIVE_SESSION_COMMIT_PENDING))
        assertNull(prefsD.oneDriveIssuedClientId)
        assertNull(generalD.getString(AppPreferences.KEY_ONEDRIVE_ISSUED_CLIENT_ID))
        assertNull(prefsD.oneDriveSessionCommitId)
        assertNull(fakeD.peekString(AppPreferences.SECRET_ONEDRIVE_SESSION_COMMIT_ID))

        // E: a failed commit-id write restores the old issued client id and keeps the old commit id.
        val fakeE = PersistentFakeSecretStore(strings)
        val baseE = InMemoryGeneralPrefsStore()
        seedNewFormatSession(
            fake = fakeE,
            base = baseE,
            access = "e-access",
            refresh = "e-refresh",
            expiresAt = 1_800_000_000_000L,
            email = "e@example.com",
            display = "E User",
            scope = OneDriveScopeStatus.VERIFIED_READ_ONLY,
            commitId = "c-e-old",
            issued = "old-issued-e",
            configuredClientId = "seal-fail"
        )
        val generalE = TestGeneralPrefsStore(baseE)
        val prefsE = prefsFor(fakeE, generalE)
        fakeE.writeFailure = { key, _ ->
            if (key == AppPreferences.SECRET_ONEDRIVE_SESSION_COMMIT_ID) {
                IOException("write busy")
            } else {
                null
            }
        }

        val outcomeE = prefsE.sealOneDriveSessionOrigin("seal-fail")
        fakeE.writeFailure = null

        assertEquals(SecretBatchCommitOutcome.NOT_PERSISTED, outcomeE)
        assertEquals("old-issued-e", prefsE.oneDriveIssuedClientId)
        assertEquals("old-issued-e", generalE.getString(AppPreferences.KEY_ONEDRIVE_ISSUED_CLIENT_ID))
        assertNull(generalE.getString(AppPreferences.KEY_ONEDRIVE_SESSION_COMMIT_PENDING))
        assertEquals("c-e-old", prefsE.oneDriveSessionCommitId)
        assertEquals("c-e-old", fakeE.peekString(AppPreferences.SECRET_ONEDRIVE_SESSION_COMMIT_ID))
        assertFalse(prefsE.oneDriveSessionQuarantined)
    }

    private class VolatileBatchSecretStore(
        override val strings: AppStrings
    ) : SecretStore {
        private val lock = Any()
        private val values = LinkedHashMap<String, String>()
        private val longs = LinkedHashMap<String, Long>()

        override val isHardwareBackedPersistent: Boolean = true
        override val supportsAtomicBatchWrites: Boolean = true

        fun seedString(key: String, value: String?) = synchronized(lock) {
            if (value == null) values.remove(key) else values[key] = value
        }

        fun seedLong(key: String, value: Long) = synchronized(lock) {
            longs[key] = value
        }

        fun peekString(key: String): String? = synchronized(lock) { values[key] }

        override fun getString(key: String): String? = synchronized(lock) { values[key] }

        override fun putString(key: String, value: String?) {
            synchronized(lock) {
                if (value == null) values.remove(key) else values[key] = value
            }
        }

        override fun getLong(key: String, defaultValue: Long): Long = synchronized(lock) {
            longs[key] ?: defaultValue
        }

        override fun putLong(key: String, value: Long) = synchronized(lock) {
            longs[key] = value
        }

        override fun removeKeys(vararg keys: String) = synchronized(lock) {
            keys.forEach {
                values.remove(it)
                longs.remove(it)
            }
        }

        override fun clearAll() = synchronized(lock) {
            values.clear()
            longs.clear()
        }

        override fun writeBatch(batch: SecretWriteBatch): SecretBatchCommitOutcome = synchronized(lock) {
            batch.mutations.forEach { mutation ->
                when (mutation) {
                    is SecretMutation.PutString -> {
                        val value = mutation.value
                        if (value == null) values.remove(mutation.key) else values[mutation.key] = value
                    }
                    is SecretMutation.PutLong -> {
                        val value = mutation.value
                        if (value == null) longs.remove(mutation.key) else longs[mutation.key] = value
                    }
                    is SecretMutation.Remove -> {
                        values.remove(mutation.key)
                        longs.remove(mutation.key)
                    }
                }
            }
            SecretBatchCommitOutcome.APPLIED_VOLATILE_ONLY
        }
    }

    private class FailingDurableGeneralStore(
        private val backing: InMemoryGeneralPrefsStore = InMemoryGeneralPrefsStore(),
        var failNullCleanup: Boolean = false
    ) : GeneralPrefsStore {
        override fun getString(key: String): String? = backing.getString(key)

        override fun putString(key: String, value: String?) = backing.putString(key, value)

        override fun getLong(key: String, defaultValue: Long): Long = backing.getLong(key, defaultValue)

        override fun putLong(key: String, value: Long) = backing.putLong(key, value)

        override fun getBoolean(key: String, defaultValue: Boolean): Boolean =
            backing.getBoolean(key, defaultValue)

        override fun putBoolean(key: String, value: Boolean) = backing.putBoolean(key, value)

        override fun putBooleanDurable(key: String, value: Boolean): Boolean =
            backing.putBooleanDurable(key, value)

        override fun removeKeys(vararg keys: String) = backing.removeKeys(*keys)

        override fun writeDurably(write: GeneralPrefsWrite): Boolean {
            if (failNullCleanup && clearsControlMarker(write)) return false
            return backing.writeDurably(write)
        }

        private fun clearsControlMarker(write: GeneralPrefsWrite): Boolean {
            val clearsPending =
                write.strings.containsKey(AppPreferences.KEY_ONEDRIVE_SESSION_COMMIT_PENDING) &&
                    write.strings[AppPreferences.KEY_ONEDRIVE_SESSION_COMMIT_PENDING] == null
            val clearsApplyPending =
                write.strings.containsKey(AppPreferences.KEY_ONEDRIVE_SESSION_APPLY_PENDING) &&
                    write.strings[AppPreferences.KEY_ONEDRIVE_SESSION_APPLY_PENDING] == null
            return clearsPending || clearsApplyPending
        }
    }
}
