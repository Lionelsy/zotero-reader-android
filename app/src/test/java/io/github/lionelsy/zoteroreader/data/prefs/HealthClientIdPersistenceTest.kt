package io.github.lionelsy.zoteroreader.data.prefs

import io.github.lionelsy.zoteroreader.R
import io.github.lionelsy.zoteroreader.ResourceFileAppStrings
import io.github.lionelsy.zoteroreader.data.backup.ConfigBackupCaptureIncompleteException
import io.github.lionelsy.zoteroreader.data.backup.ConfigBackupManager
import io.github.lionelsy.zoteroreader.data.onedrive.OneDriveAuthException
import io.github.lionelsy.zoteroreader.data.onedrive.OneDriveAuthManager
import io.github.lionelsy.zoteroreader.domain.OAuthCallbackRejection
import io.github.lionelsy.zoteroreader.domain.OneDriveClientIdUpdate
import io.github.lionelsy.zoteroreader.util.SafeCrashRecorder
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runBlocking
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import java.io.IOException

/**
 * H2-01 red-newapi persistence tests (#21–#23, #37–#38): the issued Client ID record is plain
 * preference bookkeeping cleared only by session/sign-out/clear-all (never by token clear), and
 * a quarantined startup blocks token reads and the old callback while a fresh re-login clears it
 * only when the commit outcome is `PERSISTED`.
 */
class HealthClientIdPersistenceTest {

    private val strings = ResourceFileAppStrings()
    private val currentTimeMs = 1_700_000_000_000L
    private lateinit var server: MockWebServer

    @Before
    fun setUp() {
        server = MockWebServer()
        server.start()
    }

    @After
    fun tearDown() {
        server.shutdown()
        SafeCrashRecorder.clearRecentNonFatalsForTest()
    }

    @Test
    fun clearOneDriveTokens_keepsIssuedRecord() {
        val fake = PersistentFakeSecretStore(strings)
        val general = TestGeneralPrefsStore()
        val prefs = persistentPrefs(strings, fake = fake, general = general)
        prefs.oneDriveClientId = "client-a"
        prefs.oneDriveIssuedClientId = "client-a"
        prefs.oneDriveAccessToken = "access-a"
        prefs.oneDriveRefreshToken = "refresh-a"
        prefs.oneDriveAccountEmail = "a@example.com"
        prefs.oneDriveAccountDisplayName = "User A"
        prefs.oneDriveTokenExpiresAt = currentTimeMs + 3_600_000L
        prefs.oneDriveScopeStatus = OneDriveScopeStatus.VERIFIED_READ_ONLY
        fake.seedString(AppPreferences.SECRET_ONEDRIVE_SESSION_COMMIT_ID, "commit-a")
        general.putString(AppPreferences.KEY_ONEDRIVE_ACCOUNT_EMAIL, "legacy@example.com")
        general.putString(AppPreferences.KEY_ONEDRIVE_ACCOUNT_DISPLAY_NAME, "Legacy User")
        general.putString(
            AppPreferences.KEY_ONEDRIVE_SCOPE_STATUS,
            OneDriveScopeStatus.VERIFIED_READ_ONLY.persistedValue
        )

        prefs.clearOneDriveTokens()

        assertNull(fake.peekString(AppPreferences.SECRET_ONEDRIVE_ACCESS_TOKEN))
        assertNull(fake.peekString(AppPreferences.SECRET_ONEDRIVE_REFRESH_TOKEN))
        assertEquals(0L, fake.getLong(AppPreferences.SECRET_ONEDRIVE_TOKEN_EXPIRES_AT, 0L))
        assertNull(fake.peekString(AppPreferences.SECRET_ONEDRIVE_ACCOUNT_EMAIL))
        assertNull(fake.peekString(AppPreferences.SECRET_ONEDRIVE_ACCOUNT_DISPLAY_NAME))
        assertNull(fake.peekString(AppPreferences.SECRET_ONEDRIVE_SCOPE_STATUS))
        assertNull(fake.peekString(AppPreferences.SECRET_ONEDRIVE_SESSION_COMMIT_ID))
        assertNull(general.getString(AppPreferences.KEY_ONEDRIVE_ACCOUNT_EMAIL))
        assertNull(general.getString(AppPreferences.KEY_ONEDRIVE_ACCOUNT_DISPLAY_NAME))
        assertNull(general.getString(AppPreferences.KEY_ONEDRIVE_SCOPE_STATUS))
        assertNull(prefs.oneDriveAccessToken)
        assertNull(prefs.oneDriveRefreshToken)
        assertNull(prefs.oneDriveAccountEmail)
        assertNull(prefs.oneDriveAccountDisplayName)
        assertEquals(0L, prefs.oneDriveTokenExpiresAt)
        assertEquals(OneDriveScopeStatus.UNVERIFIED, prefs.oneDriveScopeStatus)
        assertEquals("client-a", prefs.oneDriveIssuedClientId)
        assertEquals("client-a", prefs.oneDriveClientId)
    }

    @Test
    fun clearOneDriveSession_signOutAndClearAllClearIssuedRecord() {
        val fake = PersistentFakeSecretStore(strings)
        val general = TestGeneralPrefsStore()
        val prefs = persistentPrefs(strings, fake = fake, general = general)
        prefs.oneDriveClientId = "client-a"

        prefs.oneDriveIssuedClientId = "client-a"
        val sessionBefore = general.writeLog.size
        prefs.clearOneDriveSession()
        assertNull(prefs.oneDriveIssuedClientId)
        assertEquals("client-a", prefs.oneDriveClientId)
        assertNull(general.getString(AppPreferences.KEY_ONEDRIVE_SESSION_COMMIT_PENDING))
        assertNull(general.getString(AppPreferences.KEY_ONEDRIVE_SESSION_APPLY_PENDING))
        assertTrue(
            general.writeLog.drop(sessionBefore).none {
                it.contains(AppPreferences.KEY_ONEDRIVE_SESSION_COMMIT_PENDING) ||
                    it.contains(AppPreferences.KEY_ONEDRIVE_SESSION_APPLY_PENDING)
            }
        )

        prefs.oneDriveIssuedClientId = "client-a"
        prefs.signOutOneDriveSession()
        assertNull(prefs.oneDriveIssuedClientId)
        assertEquals("client-a", prefs.oneDriveClientId)

        prefs.oneDriveIssuedClientId = "client-a"
        val clearAllBefore = general.writeLog.size
        prefs.clearAllSecrets()
        assertNull(prefs.oneDriveIssuedClientId)
        assertNull(prefs.oneDriveClientId)
        assertNull(general.getString(AppPreferences.KEY_ONEDRIVE_SESSION_COMMIT_PENDING))
        assertNull(general.getString(AppPreferences.KEY_ONEDRIVE_SESSION_APPLY_PENDING))
        assertTrue(
            general.writeLog.drop(clearAllBefore).any {
                it.startsWith("removeKeys:") &&
                    it.contains(AppPreferences.KEY_ONEDRIVE_SESSION_COMMIT_PENDING) &&
                    it.contains(AppPreferences.KEY_ONEDRIVE_SESSION_APPLY_PENDING)
            }
        )
    }

    @Test
    fun issuedRecordIsGeneralPrefBookkeepingWithoutSnapshotEmission() {
        val fake = PersistentFakeSecretStore(strings)
        val general = TestGeneralPrefsStore()
        val prefs = persistentPrefs(strings, fake = fake, general = general)
        val snapshotBefore = prefs.settingsFlow.value
        val revisionBefore = prefs.secretRevision

        prefs.oneDriveIssuedClientId = "  client-issued  "
        assertEquals("client-issued", prefs.oneDriveIssuedClientId)
        assertTrue(
            general.stringWrites.contains(
                AppPreferences.KEY_ONEDRIVE_ISSUED_CLIENT_ID to "client-issued"
            )
        )
        assertTrue(
            fake.putStringCalls.none { it.first == AppPreferences.KEY_ONEDRIVE_ISSUED_CLIENT_ID }
        )
        assertEquals(revisionBefore, prefs.secretRevision)
        assertEquals(snapshotBefore, prefs.settingsFlow.value)

        prefs.oneDriveIssuedClientId = "   "
        assertNull(prefs.oneDriveIssuedClientId)
        assertTrue(
            general.stringWrites.contains(AppPreferences.KEY_ONEDRIVE_ISSUED_CLIENT_ID to null)
        )

        assertTrue(prefs.persistOneDriveIssuedClientIdDurably("client-x"))
        assertEquals("client-x", prefs.oneDriveIssuedClientId)
        assertTrue(prefs.persistOneDriveIssuedClientIdDurably(null))
        assertNull(prefs.oneDriveIssuedClientId)

        assertEquals(revisionBefore, prefs.secretRevision)
        assertEquals(snapshotBefore, prefs.settingsFlow.value)
        assertTrue(fake.putStringCalls.isEmpty())
    }

    @Test
    fun quarantinedSession_blocksGetValidAndOldCallback_andFreshReloginClearsQuarantine() {
        val (prefs, fake, general) = rawQuarantinePrefs()
        assertTrue(prefs.oneDriveSessionQuarantined)
        val seed = prefs.oneDriveStartupSeedIfCurrent()
        val manager = quarantineManager(prefs, server)
        val oldUrl = "zoterood://oauth/callback?code=old-code&state=old-state"

        // Phase B: quarantined startup is read-only and fail-closed.
        assertNotNull(seed)
        val startupSeed = seed!!
        assertTrue(startupSeed.complete)
        assertTrue(startupSeed.hasAccessToken)
        assertTrue(startupSeed.hasRefreshToken)
        assertTrue(startupSeed.hasAnySessionMaterial)
        assertFalse(startupSeed.account.isSignedIn)
        assertNull(startupSeed.account.email)
        assertNull(startupSeed.account.displayName)
        assertEquals(OneDriveScopeStatus.UNVERIFIED, startupSeed.oneDriveScopeStatus)
        assertFalse(manager.accountState.value.isSignedIn)
        assertNull(manager.accountState.value.email)
        assertNull(manager.accountState.value.displayName)
        val getValid = runBlocking { manager.getValidAccessToken() }
        assertAuthFailure(
            getValid,
            "auth_unavailable",
            true,
            strings[R.string.data_onedrive_auth_state_check_failed_relogin]
        )
        val forceRefresh = runBlocking { manager.forceRefreshAccessToken() }
        assertAuthFailure(
            forceRefresh,
            "auth_unavailable",
            true,
            strings[R.string.data_onedrive_auth_state_check_failed_relogin]
        )
        assertEquals(0, server.requestCount)
        assertNull(prefs.oneDriveAccessToken)
        assertNull(prefs.oneDriveRefreshToken)
        assertNull(prefs.oneDriveAccountEmail)
        assertNull(prefs.oneDriveAccountDisplayName)
        assertEquals(0L, prefs.oneDriveTokenExpiresAt)
        assertEquals(OneDriveScopeStatus.UNVERIFIED, prefs.oneDriveScopeStatus)
        assertTrue(
            runCatching { ConfigBackupManager.capture(prefs) }.exceptionOrNull()
                is ConfigBackupCaptureIncompleteException
        )
        assertFalse(manager.hasActiveOAuthSession())
        assertEquals(OAuthCallbackRejection.NO_SESSION, manager.classifyPendingOAuthCallbackUrl(oldUrl))
        val oldCb = runBlocking { manager.handleAuthCallbackUrl(oldUrl) }
        assertAuthFailure(
            oldCb,
            "client_id_changed",
            true,
            strings[R.string.data_onedrive_auth_client_id_changed_relogin]
        )
        assertNull(prefs.oneDrivePkceCodeVerifier)
        assertNull(prefs.oneDriveOAuthState)
        assertEquals(0L, prefs.oneDriveOAuthStateCreatedAt)
        assertEquals("client-a", prefs.oneDriveClientId)
        assertEquals("client-a", prefs.oneDriveIssuedClientId)
        assertNull(general.getString(AppPreferences.KEY_ONEDRIVE_SESSION_COMMIT_PENDING))
        assertEquals("true", general.getString(AppPreferences.KEY_ONEDRIVE_SESSION_APPLY_PENDING))
        assertTrue(general.writeLog.isEmpty())
        assertEquals("old-access", fake.peekString(AppPreferences.SECRET_ONEDRIVE_ACCESS_TOKEN))
        assertEquals("old-refresh", fake.peekString(AppPreferences.SECRET_ONEDRIVE_REFRESH_TOKEN))
        assertEquals("old@example.com", fake.peekString(AppPreferences.SECRET_ONEDRIVE_ACCOUNT_EMAIL))
        assertEquals("Old User", fake.peekString(AppPreferences.SECRET_ONEDRIVE_ACCOUNT_DISPLAY_NAME))
        assertEquals(0, server.requestCount)

        // Phase C1: saving a new Client ID in quarantine writes only the configured ID.
        val beforeSave = general.stringWrites.size
        val saved = runBlocking { manager.applyConfiguredClientId("client-b") }
        val saveWrites = general.stringWrites.drop(beforeSave).toList()
        assertEquals(OneDriveClientIdUpdate.SAVED_SIGN_IN_REQUIRED, saved)
        assertEquals("client-b", prefs.oneDriveClientId)
        assertEquals("client-a", prefs.oneDriveIssuedClientId)
        assertEquals("true", general.getString(AppPreferences.KEY_ONEDRIVE_SESSION_APPLY_PENDING))
        assertNull(general.getString(AppPreferences.KEY_ONEDRIVE_SESSION_COMMIT_PENDING))
        assertTrue(prefs.oneDriveSessionQuarantined)
        assertEquals(listOf(AppPreferences.KEY_ONEDRIVE_CLIENT_ID to "client-b"), saveWrites)
        assertNull(prefs.oneDriveAccessToken)
        assertNull(prefs.oneDriveRefreshToken)
        assertNull(prefs.oneDriveAccountEmail)
        assertNull(prefs.oneDriveAccountDisplayName)
        assertEquals(0L, prefs.oneDriveTokenExpiresAt)
        assertEquals(OneDriveScopeStatus.UNVERIFIED, prefs.oneDriveScopeStatus)
        assertEquals("old-access", fake.peekString(AppPreferences.SECRET_ONEDRIVE_ACCESS_TOKEN))
        assertEquals("old-refresh", fake.peekString(AppPreferences.SECRET_ONEDRIVE_REFRESH_TOKEN))
        assertEquals("old@example.com", fake.peekString(AppPreferences.SECRET_ONEDRIVE_ACCOUNT_EMAIL))
        assertEquals("Old User", fake.peekString(AppPreferences.SECRET_ONEDRIVE_ACCOUNT_DISPLAY_NAME))
        assertEquals(
            OneDriveScopeStatus.VERIFIED_READ_ONLY.persistedValue,
            fake.peekString(AppPreferences.SECRET_ONEDRIVE_SCOPE_STATUS)
        )
        assertFalse(manager.accountState.value.isSignedIn)

        // Phase C2: a fresh authorization attempt starts under the new configuration.
        val authUrl = manager.buildAuthorizeUrl("client-b").getOrThrow()
        assertTrue(authUrl.contains("client_id=client-b"))
        val stateAfterBuild = prefs.oneDriveOAuthState
        assertNotNull(stateAfterBuild)
        assertNotEquals("old-state", stateAfterBuild)
        val verifierAfterBuild = prefs.oneDrivePkceCodeVerifier
        assertNotNull(verifierAfterBuild)
        assertNotEquals("old-verifier", verifierAfterBuild)
        assertEquals(currentTimeMs, prefs.oneDriveOAuthStateCreatedAt)
        assertTrue(manager.pendingOAuthAttemptId() > 0L)
        assertTrue(manager.hasActiveOAuthSession())
        assertNull(
            manager.classifyPendingOAuthCallbackUrl(
                "zoterood://oauth/callback?code=x&state=${prefs.oneDriveOAuthState}"
            )
        )

        // Phase C3: only a PERSISTED callback commit clears quarantine and restores the session.
        enqueueToken("new-access", "new-refresh")
        enqueueMe("New User", "new@example.com")
        val newState = prefs.oneDriveOAuthState!!
        val result = runBlocking {
            manager.handleAuthCallbackUrl("zoterood://oauth/callback?code=code-client-b&state=$newState")
        }
        val captured = ConfigBackupManager.capture(prefs)
        assertTrue(result.isSuccess)
        assertEquals(2, server.requestCount)
        assertFalse(prefs.oneDriveSessionQuarantined)
        assertEquals("client-b", prefs.oneDriveIssuedClientId)
        assertEquals("client-b", prefs.oneDriveClientId)
        assertNull(general.getString(AppPreferences.KEY_ONEDRIVE_SESSION_COMMIT_PENDING))
        assertNull(general.getString(AppPreferences.KEY_ONEDRIVE_SESSION_APPLY_PENDING))
        assertEquals("new-access", prefs.oneDriveAccessToken)
        assertEquals("new-refresh", prefs.oneDriveRefreshToken)
        assertEquals("new@example.com", prefs.oneDriveAccountEmail)
        assertEquals("New User", prefs.oneDriveAccountDisplayName)
        assertEquals(currentTimeMs + 3_600_000L, prefs.oneDriveTokenExpiresAt)
        assertEquals(OneDriveScopeStatus.VERIFIED_READ_ONLY, prefs.oneDriveScopeStatus)
        assertNotNull(prefs.oneDriveSessionCommitId)
        assertEquals(0L, manager.pendingOAuthAttemptId())
        assertFalse(manager.hasActiveOAuthSession())
        assertTrue(manager.accountState.value.isSignedIn)
        assertEquals("new@example.com", manager.accountState.value.email)
        assertEquals("New User", manager.accountState.value.displayName)
        assertEquals("new-access", runBlocking { manager.getValidAccessToken() }.getOrThrow())
        assertEquals(2, server.requestCount)
        assertEquals("client-b", captured.oneDrive?.clientId)
        assertEquals("new-refresh", captured.oneDrive?.refreshToken)
        assertEquals("new@example.com", captured.oneDrive?.accountEmail)
        assertEquals("New User", captured.oneDrive?.accountDisplayName)

        // Phase D: a fresh re-login whose commit is NOT_PERSISTED keeps quarantine and old evidence.
        val (prefs2, fake2, general2) = rawQuarantinePrefs(marker = "old-marker")
        val manager2 = quarantineManager(prefs2, server)
        val saved2 = runBlocking { manager2.applyConfiguredClientId("client-b") }
        manager2.buildAuthorizeUrl("client-b").getOrThrow()
        fake2.writeFailure = { key, value ->
            if (key == AppPreferences.SECRET_ONEDRIVE_REFRESH_TOKEN && value == "relogin-refresh") {
                IOException("refresh write refused")
            } else {
                null
            }
        }
        enqueueToken("relogin-access", "relogin-refresh")
        enqueueMe("Relogin User", "relogin@example.com")
        val state2 = prefs2.oneDriveOAuthState!!
        val failed = runBlocking {
            manager2.handleAuthCallbackUrl("zoterood://oauth/callback?code=code-relogin&state=$state2")
        }
        assertEquals(OneDriveClientIdUpdate.SAVED_SIGN_IN_REQUIRED, saved2)
        assertAuthFailure(
            failed,
            "credential_commit_failed",
            false,
            strings[R.string.data_onedrive_auth_sign_in_verification_failed]
        )
        assertEquals(4, server.requestCount)
        assertTrue(prefs2.oneDriveSessionQuarantined)
        assertEquals("client-a", prefs2.oneDriveIssuedClientId)
        assertEquals("old-marker", general2.getString(AppPreferences.KEY_ONEDRIVE_SESSION_COMMIT_PENDING))
        assertEquals("true", general2.getString(AppPreferences.KEY_ONEDRIVE_SESSION_APPLY_PENDING))
        assertEquals("client-b", prefs2.oneDriveClientId)
        assertNull(prefs2.oneDriveAccessToken)
        assertNull(prefs2.oneDriveRefreshToken)
        assertNull(prefs2.oneDriveAccountEmail)
        assertNull(prefs2.oneDriveAccountDisplayName)
        assertEquals(0L, prefs2.oneDriveTokenExpiresAt)
        assertEquals(OneDriveScopeStatus.UNVERIFIED, prefs2.oneDriveScopeStatus)
        assertEquals("old-access", fake2.peekString(AppPreferences.SECRET_ONEDRIVE_ACCESS_TOKEN))
        assertEquals("old-refresh", fake2.peekString(AppPreferences.SECRET_ONEDRIVE_REFRESH_TOKEN))
        assertEquals("old@example.com", fake2.peekString(AppPreferences.SECRET_ONEDRIVE_ACCOUNT_EMAIL))
        assertEquals("Old User", fake2.peekString(AppPreferences.SECRET_ONEDRIVE_ACCOUNT_DISPLAY_NAME))
        assertTrue(
            fake2.putStringCalls.any {
                it.first == AppPreferences.SECRET_ONEDRIVE_REFRESH_TOKEN &&
                    it.second == "relogin-refresh"
            }
        )
        assertEquals(0L, manager2.pendingOAuthAttemptId())
        assertFalse(manager2.hasActiveOAuthSession())
        assertFalse(manager2.accountState.value.isSignedIn)
        assertTrue(
            runCatching { ConfigBackupManager.capture(prefs2) }.exceptionOrNull()
                is ConfigBackupCaptureIncompleteException
        )
        val afterFailed = runBlocking { manager2.getValidAccessToken() }
        assertAuthFailure(afterFailed, "auth_unavailable", true)
        assertEquals(4, server.requestCount)
    }

    @Test
    fun adoptRestoredSession_usesTokenOrProfileMaterialOnlyWhenRecordingIssued() {
        val fakeA = PersistentFakeSecretStore(strings)
        val generalA = TestGeneralPrefsStore()
        val prefsA = persistentPrefs(strings, fakeA, generalA)
        prefsA.oneDriveClientId = "client-a"
        prefsA.oneDrivePkceCodeVerifier = "verifier-a"
        prefsA.oneDriveOAuthState = "state-a"
        prefsA.oneDriveOAuthStateCreatedAt = currentTimeMs
        val managerA = manager(prefsA)
        assertEquals("client-a", prefsA.oneDriveIssuedClientId)

        runBlocking { managerA.adoptRestoredSession { } }

        assertNull(prefsA.oneDriveIssuedClientId)
        assertNull(generalA.getString(AppPreferences.KEY_ONEDRIVE_ISSUED_CLIENT_ID))
        assertEquals("verifier-a", prefsA.oneDrivePkceCodeVerifier)
        assertEquals("state-a", prefsA.oneDriveOAuthState)
        assertEquals(currentTimeMs, prefsA.oneDriveOAuthStateCreatedAt)
        assertEquals("client-a", prefsA.oneDriveClientId)
        assertFalse(managerA.accountState.value.isSignedIn)

        val fakeB = PersistentFakeSecretStore(strings)
        val generalB = TestGeneralPrefsStore()
        val prefsB = persistentPrefs(strings, fakeB, generalB)
        prefsB.oneDriveClientId = "client-b"
        val managerB = manager(prefsB)
        runBlocking {
            managerB.adoptRestoredSession {
                prefsB.oneDriveAccessToken = "a"
                prefsB.oneDriveRefreshToken = "r"
                prefsB.oneDriveTokenExpiresAt = currentTimeMs + 3_600_000L
                prefsB.oneDriveAccountEmail = "e"
                prefsB.oneDriveAccountDisplayName = "d"
            }
        }
        assertEquals("client-b", prefsB.oneDriveIssuedClientId)
        assertEquals("client-b", prefsB.oneDriveClientId)
        assertEquals("a", runBlocking { managerB.getValidAccessToken() }.getOrThrow())
        assertEquals(0, server.requestCount)
        assertTrue(managerB.accountState.value.isSignedIn)
    }

    private fun rawQuarantinePrefs(
        marker: String? = null
    ): Triple<AppPreferences, PersistentFakeSecretStore, TestGeneralPrefsStore> {
        val fake = PersistentFakeSecretStore(strings).apply {
            seedString(AppPreferences.SECRET_ONEDRIVE_ACCESS_TOKEN, "old-access")
            seedString(AppPreferences.SECRET_ONEDRIVE_REFRESH_TOKEN, "old-refresh")
            seedString(AppPreferences.SECRET_ONEDRIVE_ACCOUNT_EMAIL, "old@example.com")
            seedString(AppPreferences.SECRET_ONEDRIVE_ACCOUNT_DISPLAY_NAME, "Old User")
            seedLong(AppPreferences.SECRET_ONEDRIVE_TOKEN_EXPIRES_AT, currentTimeMs + 3_600_000L)
            seedString(
                AppPreferences.SECRET_ONEDRIVE_SCOPE_STATUS,
                OneDriveScopeStatus.VERIFIED_READ_ONLY.persistedValue
            )
            seedString(AppPreferences.SECRET_ONEDRIVE_PKCE_VERIFIER, "old-verifier")
            seedString(AppPreferences.SECRET_ONEDRIVE_OAUTH_STATE, "old-state")
            seedLong(AppPreferences.SECRET_ONEDRIVE_OAUTH_STATE_CREATED_AT, currentTimeMs)
        }
        val base = InMemoryGeneralPrefsStore().apply {
            putString(AppPreferences.KEY_ONEDRIVE_CLIENT_ID, "client-a")
            putString(AppPreferences.KEY_ONEDRIVE_ISSUED_CLIENT_ID, "client-a")
            putString(AppPreferences.KEY_ONEDRIVE_BASE_PATH, "Old/Path")
            putString(AppPreferences.KEY_ONEDRIVE_SESSION_APPLY_PENDING, "true")
            if (marker != null) {
                putString(AppPreferences.KEY_ONEDRIVE_SESSION_COMMIT_PENDING, marker)
            }
        }
        val general = TestGeneralPrefsStore(base = base)
        val prefs = persistentPrefs(strings, fake = fake, general = general)
        return Triple(prefs, fake, general)
    }

    private fun quarantineManager(prefs: AppPreferences, server: MockWebServer): OneDriveAuthManager =
        OneDriveAuthManager(
            prefs = prefs,
            tokenEndpoint = server.url("/consumers/oauth2/v2.0/token").toString(),
            graphMeEndpoint = server.url("/v1.0/me").toString(),
            strings = strings,
            startupSeed = prefs.oneDriveStartupSeedIfCurrent()
        ).apply {
            clock = { currentTimeMs }
            ioDispatcher = Dispatchers.Unconfined
        }

    private fun manager(prefs: AppPreferences): OneDriveAuthManager =
        OneDriveAuthManager(
            prefs = prefs,
            tokenEndpoint = server.url("/consumers/oauth2/v2.0/token").toString(),
            graphMeEndpoint = server.url("/v1.0/me").toString(),
            strings = strings
        ).apply {
            clock = { currentTimeMs }
            ioDispatcher = Dispatchers.Unconfined
        }

    private fun enqueueToken(
        access: String,
        refresh: String,
        scope: String = "Files.Read User.Read offline_access"
    ) {
        server.enqueue(
            MockResponse().setResponseCode(200).setBody(
                """{"token_type":"Bearer","expires_in":3600,"access_token":"$access","refresh_token":"$refresh","scope":"$scope"}"""
            )
        )
    }

    private fun enqueueMe(display: String, mail: String) {
        server.enqueue(
            MockResponse().setResponseCode(200)
                .setBody("""{"displayName":"$display","mail":"$mail"}""")
        )
    }

    private fun assertAuthFailure(
        result: Result<*>,
        oauthError: String,
        requiresReauth: Boolean,
        message: String? = null
    ) {
        assertTrue("expected failure, but was success", result.isFailure)
        val error = result.exceptionOrNull()
        assertTrue("expected OneDriveAuthException, but was $error", error is OneDriveAuthException)
        val auth = error as OneDriveAuthException
        assertEquals(oauthError, auth.oauthError)
        assertEquals(requiresReauth, auth.requiresReauth)
        if (message != null) {
            assertEquals(message, auth.message)
        }
    }
}
