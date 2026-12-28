package io.github.lionelsy.zoteroreader.data.onedrive

import io.github.lionelsy.zoteroreader.R
import io.github.lionelsy.zoteroreader.ResourceFileAppStrings
import io.github.lionelsy.zoteroreader.data.backup.ConfigBackupManager
import io.github.lionelsy.zoteroreader.data.prefs.AppPreferences
import io.github.lionelsy.zoteroreader.data.prefs.GeneralPrefsStore
import io.github.lionelsy.zoteroreader.data.prefs.GeneralPrefsWrite
import io.github.lionelsy.zoteroreader.data.prefs.InMemorySecretStore
import io.github.lionelsy.zoteroreader.data.prefs.OneDriveScopeStatus
import io.github.lionelsy.zoteroreader.data.prefs.PersistentFakeSecretStore
import io.github.lionelsy.zoteroreader.data.prefs.ResilientSecretStore
import io.github.lionelsy.zoteroreader.data.prefs.SecretBatchCommitOutcome
import io.github.lionelsy.zoteroreader.data.prefs.SecretReadHealth
import io.github.lionelsy.zoteroreader.data.prefs.TestGeneralPrefsStore
import io.github.lionelsy.zoteroreader.data.prefs.persistentPrefs
import io.github.lionelsy.zoteroreader.domain.OneDriveClientIdUpdate
import io.github.lionelsy.zoteroreader.util.SafeCrashRecorder
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runBlocking
import okhttp3.mockwebserver.MockWebServer
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import java.io.IOException

/**
 * H2-01 red-newapi behaviour tests (#11–#18 and #28–#36): the issued Client ID record, the
 * fail-closed zero-write preflight, parked/durable failures, startup reconciliation and legacy
 * unattributed material. New symbols are the frozen H2-01/H2-02 ones, so this file compiles only
 * once the implementation lands and must be green after the fix.
 */
class HealthClientIdBindingUpdateTest {

    private val strings = ResourceFileAppStrings()

    private lateinit var server: MockWebServer
    private var currentTimeMs: Long = 1_700_000_000_000L
    private lateinit var fake: PersistentFakeSecretStore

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

    private fun manager(prefs: AppPreferences): OneDriveAuthManager = OneDriveAuthManager(
        prefs = prefs,
        tokenEndpoint = server.url("/consumers/oauth2/v2.0/token").toString(),
        graphMeEndpoint = server.url("/v1.0/me").toString(),
        strings = strings
    ).apply {
        clock = { currentTimeMs }
        ioDispatcher = Dispatchers.Unconfined
    }

    private fun prefsWith(general: GeneralPrefsStore): AppPreferences =
        AppPreferences.createForTesting(
            secretStore = fake,
            generalStore = general,
            strings = strings
        )

    private fun seedLegacyMaterial(
        prefs: AppPreferences,
        expiresAt: Long = currentTimeMs + 3_600_000L
    ) {
        prefs.oneDriveAccessToken = "access-a"
        prefs.oneDriveRefreshToken = "refresh-a"
        prefs.oneDriveTokenExpiresAt = expiresAt
        prefs.oneDriveAccountEmail = "a@example.com"
        prefs.oneDriveAccountDisplayName = "User A"
    }

    private class FailingDurableIssuedGeneralPrefsStore(
        private val delegate: TestGeneralPrefsStore
    ) : GeneralPrefsStore by delegate {
        var failIssuedDurable: Boolean = false

        val writeLog: MutableList<String>
            get() = delegate.writeLog

        override fun writeDurably(write: GeneralPrefsWrite): Boolean {
            if (failIssuedDurable &&
                write.strings.containsKey(AppPreferences.KEY_ONEDRIVE_ISSUED_CLIENT_ID)
            ) {
                return false
            }
            return delegate.writeDurably(write)
        }
    }

    @Test
    fun applyConfiguredClientId_realChangeEndsOldSessionAndRecordsNewConfiguration() = runBlocking {
        val general = TestGeneralPrefsStore()
        val prefs = persistentPrefs(strings, general = general)
        prefs.oneDriveClientId = "client-a"
        prefs.oneDriveIssuedClientId = "client-a"
        prefs.oneDriveBasePath = "Old/Path"
        seedLegacyMaterial(prefs)
        prefs.oneDriveScopeStatus = OneDriveScopeStatus.VERIFIED_READ_ONLY
        val auth = manager(prefs)
        auth.buildAuthorizeUrl("client-a").getOrThrow()
        assertNotNull(prefs.oneDrivePkceCodeVerifier)
        assertNotNull(prefs.oneDriveOAuthState)

        val result = auth.applyConfiguredClientId("client-b")

        assertEquals(OneDriveClientIdUpdate.SAVED_SESSION_ENDED, result)
        assertEquals("client-b", prefs.oneDriveClientId)
        assertNull(prefs.oneDriveIssuedClientId)
        assertNull(prefs.oneDriveAccessToken)
        assertNull(prefs.oneDriveRefreshToken)
        assertNull(prefs.oneDriveAccountEmail)
        assertNull(prefs.oneDriveAccountDisplayName)
        assertNull(prefs.oneDrivePkceCodeVerifier)
        assertNull(prefs.oneDriveOAuthState)
        assertEquals(0L, prefs.oneDriveTokenExpiresAt)
        assertEquals(OneDriveScopeStatus.UNVERIFIED, prefs.oneDriveScopeStatus)
        assertFalse(auth.accountState.value.isSignedIn)
        assertEquals("Old/Path", prefs.oneDriveBasePath)
        assertEquals(0, server.requestCount)
    }

    @Test
    fun applyConfiguredClientId_caseEquivalentSaveKeepsSessionAndSpelling() = runBlocking {
        val prefs = persistentPrefs(strings)
        prefs.oneDriveClientId = "client-alpha"
        prefs.oneDriveIssuedClientId = "client-alpha"
        seedLegacyMaterial(prefs)
        val auth = manager(prefs)
        auth.buildAuthorizeUrl("client-alpha").getOrThrow()
        val pendingVerifier = prefs.oneDrivePkceCodeVerifier!!
        val pendingState = prefs.oneDriveOAuthState!!
        val pendingCreatedAt = prefs.oneDriveOAuthStateCreatedAt

        val first = auth.applyConfiguredClientId("  CLIENT-Alpha  ")

        assertEquals(OneDriveClientIdUpdate.SAVED_SESSION_KEPT, first)
        assertEquals("CLIENT-Alpha", prefs.oneDriveClientId)
        assertEquals("client-alpha", prefs.oneDriveIssuedClientId)
        assertEquals("access-a", prefs.oneDriveAccessToken)
        assertEquals("refresh-a", prefs.oneDriveRefreshToken)
        assertEquals("a@example.com", prefs.oneDriveAccountEmail)
        assertEquals("User A", prefs.oneDriveAccountDisplayName)
        assertEquals(pendingVerifier, prefs.oneDrivePkceCodeVerifier)
        assertEquals(pendingState, prefs.oneDriveOAuthState)
        assertEquals(pendingCreatedAt, prefs.oneDriveOAuthStateCreatedAt)

        val second = auth.applyConfiguredClientId("CLIENT-Alpha")

        assertEquals(OneDriveClientIdUpdate.UNCHANGED, second)
        assertEquals("CLIENT-Alpha", prefs.oneDriveClientId)
        assertEquals("client-alpha", prefs.oneDriveIssuedClientId)
        val valid = auth.getValidAccessToken()
        assertEquals("access-a", valid.getOrThrow())
        assertEquals(0, server.requestCount)
    }

    @Test
    fun applyConfiguredClientId_failedClearKeepsOldConfigurationAndRetryRecovers() = runBlocking {
        val localFake = PersistentFakeSecretStore(strings)
        val localGeneral = TestGeneralPrefsStore()
        val localPrefs = persistentPrefs(strings, fake = localFake, general = localGeneral)
        localPrefs.oneDriveClientId = "client-a"
        localPrefs.oneDriveIssuedClientId = "client-a"
        localPrefs.oneDriveBasePath = "Old/Path"
        seedLegacyMaterial(localPrefs)
        localPrefs.oneDriveScopeStatus = OneDriveScopeStatus.VERIFIED_READ_ONLY
        val localAuth = manager(localPrefs)

        localFake.removeFailure = { IOException("remove busy") }
        val first = localAuth.applyConfiguredClientId("client-b")
        assertEquals(OneDriveClientIdUpdate.FAILED_SESSION_CLEAR, first)
        assertEquals("client-a", localPrefs.oneDriveClientId)
        assertEquals("Old/Path", localPrefs.oneDriveBasePath)
        assertEquals("client-a", localPrefs.oneDriveIssuedClientId)
        assertFalse(localAuth.accountState.value.isSignedIn)
        assertNull(localPrefs.oneDriveAccessToken)
        assertNull(localPrefs.oneDriveRefreshToken)
        assertNull(localPrefs.oneDriveAccountEmail)
        assertNull(localPrefs.oneDriveAccountDisplayName)
        assertNull(localPrefs.oneDrivePkceCodeVerifier)
        assertNull(localPrefs.oneDriveOAuthState)
        assertTrue(localPrefs.hasParkedSecretWrites)
        val blocked = localAuth.getValidAccessToken()
        assertTrue(blocked.isFailure)
        val blockedError = blocked.exceptionOrNull() as? OneDriveAuthException
        assertNotNull(blockedError)
        assertEquals("auth_unavailable", blockedError!!.oauthError)
        assertTrue(blockedError.requiresReauth)
        assertEquals(0, server.requestCount)

        localFake.removeFailure = null
        val retry = localAuth.applyConfiguredClientId("client-b")
        assertEquals(OneDriveClientIdUpdate.SAVED_NO_SESSION, retry)
        assertEquals("client-b", localPrefs.oneDriveClientId)
        assertNull(localPrefs.oneDriveIssuedClientId)
        assertNull(localPrefs.oneDriveAccessToken)
        assertNull(localPrefs.oneDriveRefreshToken)
        assertNull(localPrefs.oneDriveAccountEmail)
        assertNull(localPrefs.oneDriveAccountDisplayName)
        assertNull(localPrefs.oneDrivePkceCodeVerifier)
        assertNull(localPrefs.oneDriveOAuthState)
        assertEquals(0, server.requestCount)
    }

    @Test
    fun applyConfiguredClientId_withoutSessionSavesIdAndClearsStaleIssuedRecord() = runBlocking {
        val prefs = persistentPrefs(strings)
        prefs.oneDriveClientId = "client-a"
        val auth = manager(prefs)
        prefs.oneDriveIssuedClientId = "client-a"

        val result = auth.applyConfiguredClientId("client-b")

        assertEquals(OneDriveClientIdUpdate.SAVED_NO_SESSION, result)
        assertEquals("client-b", prefs.oneDriveClientId)
        assertNull(prefs.oneDriveIssuedClientId)
        assertFalse(auth.accountState.value.isSignedIn)
        assertNull(prefs.oneDriveAccessToken)
        assertNull(prefs.oneDriveRefreshToken)
        assertEquals(0, server.requestCount)
    }

    @Test
    fun startupWithMismatchedIssuedRecordClearsSessionInsteadOfAdoptingConfiguredId() = runBlocking {
        val prefs = persistentPrefs(strings)
        prefs.oneDriveClientId = "client-b"
        prefs.oneDriveIssuedClientId = "client-a"
        seedLegacyMaterial(prefs)
        prefs.oneDrivePkceCodeVerifier = "verifier-a"
        prefs.oneDriveOAuthState = "state-a"
        prefs.oneDriveOAuthStateCreatedAt = currentTimeMs
        prefs.oneDriveScopeStatus = OneDriveScopeStatus.VERIFIED_READ_ONLY

        val auth = manager(prefs)

        assertNull(prefs.oneDriveAccessToken)
        assertNull(prefs.oneDriveRefreshToken)
        assertNull(prefs.oneDriveAccountEmail)
        assertNull(prefs.oneDriveAccountDisplayName)
        assertNull(prefs.oneDrivePkceCodeVerifier)
        assertNull(prefs.oneDriveOAuthState)
        assertEquals(0L, prefs.oneDriveTokenExpiresAt)
        assertEquals(OneDriveScopeStatus.UNVERIFIED, prefs.oneDriveScopeStatus)
        assertNull(prefs.oneDriveIssuedClientId)
        assertFalse(auth.accountState.value.isSignedIn)
        val result = auth.getValidAccessToken()
        assertTrue(result.isFailure)
        val error = result.exceptionOrNull() as? OneDriveAuthException
        assertNotNull(error)
        assertTrue(error!!.requiresReauth)
        assertEquals(0, server.requestCount)
    }

    @Test
    fun startupLegacySessionWithoutIssuedRecordMigratesIssuedRecord() = runBlocking {
        val prefs = persistentPrefs(strings)
        prefs.oneDriveClientId = "client-a"
        seedLegacyMaterial(prefs)

        val first = manager(prefs)
        assertEquals("client-a", prefs.oneDriveIssuedClientId)
        val firstToken = first.getValidAccessToken()
        assertEquals("access-a", firstToken.getOrThrow())
        assertEquals(0, server.requestCount)

        val second = manager(prefs)
        assertEquals("client-a", prefs.oneDriveIssuedClientId)
        val secondToken = second.getValidAccessToken()
        assertEquals("access-a", secondToken.getOrThrow())
        assertEquals(0, server.requestCount)
    }

    @Test
    fun capture_omitsSessionFieldsWhenIssuedRecordNamesAnotherClientId() {
        val prefs = persistentPrefs(strings)
        prefs.oneDriveClientId = "client-b"
        prefs.oneDriveIssuedClientId = "client-a"
        prefs.oneDriveBasePath = "Old/Path"
        seedLegacyMaterial(prefs)

        val payload = ConfigBackupManager.capture(prefs)
        val oneDrive = payload.oneDrive

        assertNotNull(oneDrive)
        assertEquals("client-b", oneDrive!!.clientId)
        assertNull(oneDrive.refreshToken)
        assertNull(oneDrive.accountEmail)
        assertNull(oneDrive.accountDisplayName)
        assertEquals("Old/Path", oneDrive.basePath)
    }

    @Test
    fun capture_keepsSessionFieldsWhenIssuedRecordMatchesIgnoringCase() {
        val prefs = persistentPrefs(strings)
        prefs.oneDriveClientId = "Client-Alpha"
        prefs.oneDriveIssuedClientId = "client-alpha"
        seedLegacyMaterial(prefs)

        val payload = ConfigBackupManager.capture(prefs)
        val oneDrive = payload.oneDrive

        assertNotNull(oneDrive)
        assertEquals("Client-Alpha", oneDrive!!.clientId)
        assertEquals("refresh-a", oneDrive.refreshToken)
        assertEquals("a@example.com", oneDrive.accountEmail)
        assertEquals("User A", oneDrive.accountDisplayName)
    }

    @Test
    fun startupMismatchWithParkedRemoval_doesNotAdoptOldTokensAfterRestart() = runBlocking {
        val localFake = PersistentFakeSecretStore(strings)
        val prefs = persistentPrefs(strings, fake = localFake)
        prefs.oneDriveClientId = "client-a"
        prefs.oneDriveIssuedClientId = "client-a"
        seedLegacyMaterial(prefs)
        manager(prefs)
        prefs.oneDriveClientId = "client-b"
        localFake.removeFailure = { IOException("parked") }

        val restarted = manager(prefs)

        assertEquals("client-b", prefs.oneDriveClientId)
        assertEquals("client-a", prefs.oneDriveIssuedClientId)
        assertFalse(restarted.accountState.value.isSignedIn)
        assertTrue(prefs.hasParkedSecretWrites)
        assertNull(prefs.oneDriveAccessToken)
        assertNull(prefs.oneDriveRefreshToken)
        assertNull(prefs.oneDriveAccountEmail)
        assertNull(prefs.oneDriveAccountDisplayName)
        val blocked = restarted.getValidAccessToken()
        assertTrue(blocked.isFailure)
        val blockedError = blocked.exceptionOrNull() as? OneDriveAuthException
        assertNotNull(blockedError)
        assertEquals("auth_unavailable", blockedError!!.oauthError)
        assertTrue(blockedError.requiresReauth)
        assertEquals(0, server.requestCount)

        localFake.removeFailure = null
        val recovered = restarted.getValidAccessToken()
        assertTrue(recovered.isFailure)
        assertEquals(0, server.requestCount)
        assertNull(prefs.oneDriveAccessToken)
        assertNull(prefs.oneDriveRefreshToken)
        assertNull(prefs.oneDriveAccountEmail)
        assertNull(prefs.oneDriveAccountDisplayName)
        assertNull(prefs.oneDriveIssuedClientId)
    }

    @Test
    fun applyConfiguredClientId_parkedFailureThenBuildAuthorize_failsWithoutAdvancingIdOrPkce() = runBlocking {
        val localFake = PersistentFakeSecretStore(strings)
        val localGeneral = TestGeneralPrefsStore()
        val prefs = persistentPrefs(strings, fake = localFake, general = localGeneral)
        prefs.oneDriveClientId = "client-a"
        prefs.oneDriveIssuedClientId = "client-a"
        seedLegacyMaterial(prefs)
        val auth = manager(prefs)

        localFake.removeFailure = { IOException("parked") }
        val applyResult = auth.applyConfiguredClientId("client-b")
        assertEquals(OneDriveClientIdUpdate.FAILED_SESSION_CLEAR, applyResult)
        assertEquals("client-a", prefs.oneDriveClientId)
        assertEquals("client-a", prefs.oneDriveIssuedClientId)
        assertFalse(auth.accountState.value.isSignedIn)
        assertTrue(prefs.hasParkedSecretWrites)

        val blockedUrl = auth.buildAuthorizeUrl("client-b")
        assertTrue(blockedUrl.isFailure)
        val blockedError = blockedUrl.exceptionOrNull() as? OneDriveAuthException
        assertNotNull(blockedError)
        assertEquals("session_clear_unconfirmed", blockedError!!.oauthError)
        assertEquals(
            strings[R.string.settings_onedrive_client_id_change_clear_failed],
            blockedError.message
        )
        assertEquals("client-a", prefs.oneDriveClientId)
        assertEquals("client-a", prefs.oneDriveIssuedClientId)
        assertNull(prefs.oneDrivePkceCodeVerifier)
        assertNull(prefs.oneDriveOAuthState)
        assertEquals(0, server.requestCount)

        localFake.removeFailure = null
        val retryUrl = auth.buildAuthorizeUrl("client-b")

        assertTrue(retryUrl.isSuccess)
        assertEquals("client-b", prefs.oneDriveClientId)
        assertEquals("client-b", prefs.oneDriveIssuedClientId)
        assertNotNull(prefs.oneDrivePkceCodeVerifier)
        assertNotNull(prefs.oneDriveOAuthState)
        assertFalse(auth.accountState.value.isSignedIn)
        assertEquals(0, server.requestCount)
    }

    @Test
    fun startupTransientReadFailureWithMismatch_preservesIssuedRecordUntilRecovery() = runBlocking {
        val localFake = PersistentFakeSecretStore(strings)
        val general = TestGeneralPrefsStore()
        val prefs = persistentPrefs(strings, fake = localFake, general = general)
        prefs.oneDriveClientId = "client-b"
        prefs.oneDriveIssuedClientId = "client-a"
        seedLegacyMaterial(prefs)
        val beforeConstruction = general.writeLog.size

        localFake.getFailure = { IOException("read down") }
        val auth = manager(prefs)

        assertEquals("client-a", prefs.oneDriveIssuedClientId)
        assertEquals("client-b", prefs.oneDriveClientId)
        assertTrue(
            general.writeLog.drop(beforeConstruction).none {
                it.contains(AppPreferences.KEY_ONEDRIVE_ISSUED_CLIENT_ID)
            }
        )
        assertFalse(auth.accountState.value.isSignedIn)
        val blocked = auth.getValidAccessToken()
        assertTrue(blocked.isFailure)
        val blockedError = blocked.exceptionOrNull() as? OneDriveAuthException
        assertNotNull(blockedError)
        assertEquals("auth_unavailable", blockedError!!.oauthError)
        assertTrue(blockedError.requiresReauth)
        assertEquals(0, server.requestCount)
        assertEquals("client-a", prefs.oneDriveIssuedClientId)
        assertTrue(
            general.writeLog.drop(beforeConstruction).none {
                it.contains(AppPreferences.KEY_ONEDRIVE_ISSUED_CLIENT_ID)
            }
        )

        localFake.getFailure = null
        val recovered = auth.getValidAccessToken()

        assertTrue(recovered.isFailure)
        val recoveredError = recovered.exceptionOrNull() as? OneDriveAuthException
        assertNotNull(recoveredError)
        assertEquals("client_id_changed", recoveredError!!.oauthError)
        assertNull(prefs.oneDriveIssuedClientId)
        assertNull(prefs.oneDriveAccessToken)
        assertNull(prefs.oneDriveRefreshToken)
        assertNull(prefs.oneDriveAccountEmail)
        assertNull(prefs.oneDriveAccountDisplayName)
        assertEquals(0, server.requestCount)
        assertFalse(auth.accountState.value.isSignedIn)
    }

    @Test
    fun transientReadFailure_failsClosedAcrossSaveAuthorizeAndGetValidThenRecovers() = runBlocking {
        // Part 1: healthy session, transient read failure injected before apply/authorize/getValid.
        val fakePart1 = PersistentFakeSecretStore(strings)
        val generalPart1 = TestGeneralPrefsStore()
        val prefsPart1 = persistentPrefs(strings, fake = fakePart1, general = generalPart1)
        prefsPart1.oneDriveClientId = "client-a"
        prefsPart1.oneDriveIssuedClientId = "client-a"
        seedLegacyMaterial(prefsPart1)
        val managerPart1 = manager(prefsPart1)
        assertTrue(managerPart1.accountState.value.isSignedIn)
        fakePart1.getFailure = { IOException("read down") }

        val applyDuringFault = managerPart1.applyConfiguredClientId("client-b")
        assertEquals(OneDriveClientIdUpdate.FAILED_SESSION_CLEAR, applyDuringFault)
        assertEquals("client-a", prefsPart1.oneDriveClientId)
        assertEquals("client-a", prefsPart1.oneDriveIssuedClientId)
        assertEquals("access-a", fakePart1.peekString(AppPreferences.SECRET_ONEDRIVE_ACCESS_TOKEN))
        assertEquals("refresh-a", fakePart1.peekString(AppPreferences.SECRET_ONEDRIVE_REFRESH_TOKEN))
        assertEquals("a@example.com", fakePart1.peekString(AppPreferences.SECRET_ONEDRIVE_ACCOUNT_EMAIL))
        assertEquals("User A", fakePart1.peekString(AppPreferences.SECRET_ONEDRIVE_ACCOUNT_DISPLAY_NAME))
        assertNull(fakePart1.peekString(AppPreferences.SECRET_ONEDRIVE_PKCE_VERIFIER))
        assertNull(fakePart1.peekString(AppPreferences.SECRET_ONEDRIVE_OAUTH_STATE))
        assertTrue(managerPart1.accountState.value.isSignedIn)

        val authorizeDuringFault = managerPart1.buildAuthorizeUrl("client-b")
        assertTrue(authorizeDuringFault.isFailure)
        assertEquals(
            "session_clear_unconfirmed",
            (authorizeDuringFault.exceptionOrNull() as? OneDriveAuthException)?.oauthError
        )
        assertEquals("client-a", prefsPart1.oneDriveClientId)
        assertEquals("client-a", prefsPart1.oneDriveIssuedClientId)
        assertNull(prefsPart1.oneDrivePkceCodeVerifier)
        assertNull(prefsPart1.oneDriveOAuthState)

        val getValidDuringFault = managerPart1.getValidAccessToken()
        assertTrue(getValidDuringFault.isFailure)
        val getValidError = getValidDuringFault.exceptionOrNull() as? OneDriveAuthException
        assertNotNull(getValidError)
        assertEquals("auth_unavailable", getValidError!!.oauthError)
        assertTrue(getValidError.requiresReauth)
        assertEquals(0, server.requestCount)
        assertFalse(managerPart1.accountState.value.isSignedIn)

        fakePart1.getFailure = null
        val recovered = managerPart1.getValidAccessToken()
        assertEquals("access-a", recovered.getOrThrow())
        assertEquals(0, server.requestCount)
        assertTrue(managerPart1.accountState.value.isSignedIn)

        val ended = managerPart1.applyConfiguredClientId("client-b")
        assertEquals(OneDriveClientIdUpdate.SAVED_SESSION_ENDED, ended)
        assertEquals("client-b", prefsPart1.oneDriveClientId)
        assertNull(prefsPart1.oneDriveIssuedClientId)
        assertEquals(0, server.requestCount)

        // Part 2: precheck passes healthy, then the read during sync hits a transient failure.
        val fakePart2 = PersistentFakeSecretStore(strings)
        val generalPart2 = TestGeneralPrefsStore()
        val prefsPart2 = persistentPrefs(strings, fake = fakePart2, general = generalPart2)
        prefsPart2.oneDriveClientId = "client-a"
        prefsPart2.oneDriveIssuedClientId = "client-a"
        prefsPart2.oneDriveAccessToken = "old-access"
        prefsPart2.oneDriveRefreshToken = "old-refresh"
        prefsPart2.oneDriveTokenExpiresAt = currentTimeMs + 3_600_000L
        prefsPart2.oneDriveAccountEmail = "old@example.com"
        prefsPart2.oneDriveAccountDisplayName = "Old User"
        val managerPart2 = manager(prefsPart2)
        assertTrue(managerPart2.accountState.value.isSignedIn)
        prefsPart2.oneDriveClientId = "client-b"
        fakePart2.getFailure = { IOException("race read down") }
        val beforeRaced = generalPart2.writeLog.size

        val raced = managerPart2.getValidAccessToken()

        assertTrue(raced.isFailure)
        val racedError = raced.exceptionOrNull() as? OneDriveAuthException
        assertNotNull(racedError)
        assertEquals("auth_unavailable", racedError!!.oauthError)
        assertTrue(racedError.requiresReauth)
        assertEquals(
            strings[R.string.data_onedrive_auth_state_check_failed_relogin],
            racedError.message
        )
        assertFalse(managerPart2.accountState.value.isSignedIn)
        assertEquals(0, server.requestCount)
        assertEquals("client-b", prefsPart2.oneDriveClientId)
        assertEquals("client-a", prefsPart2.oneDriveIssuedClientId)
        assertEquals("old-access", fakePart2.peekString(AppPreferences.SECRET_ONEDRIVE_ACCESS_TOKEN))
        assertEquals("old-refresh", fakePart2.peekString(AppPreferences.SECRET_ONEDRIVE_REFRESH_TOKEN))
        assertTrue(
            generalPart2.writeLog.drop(beforeRaced).none {
                it.contains(AppPreferences.KEY_ONEDRIVE_ISSUED_CLIENT_ID)
            }
        )

        fakePart2.getFailure = null
        prefsPart2.oneDriveClientId = "client-a"
        val recoveredPart2 = managerPart2.getValidAccessToken()
        assertEquals("old-access", recoveredPart2.getOrThrow())
        assertEquals(0, server.requestCount)
        assertEquals("client-a", prefsPart2.oneDriveIssuedClientId)
        assertTrue(managerPart2.accountState.value.isSignedIn)

        prefsPart2.oneDriveClientId = "client-b"
        val mismatched = managerPart2.getValidAccessToken()
        assertTrue(mismatched.isFailure)
        val mismatchedError = mismatched.exceptionOrNull() as? OneDriveAuthException
        assertNotNull(mismatchedError)
        assertEquals("client_id_changed", mismatchedError!!.oauthError)
        assertTrue(mismatchedError.requiresReauth)
        assertEquals(0, server.requestCount)
        assertNull(prefsPart2.oneDriveAccessToken)
        assertNull(prefsPart2.oneDriveRefreshToken)
        assertNull(prefsPart2.oneDriveAccountEmail)
        assertNull(prefsPart2.oneDriveAccountDisplayName)
        assertNull(prefsPart2.oneDriveIssuedClientId)
        assertFalse(managerPart2.accountState.value.isSignedIn)
    }

    @Test
    fun legacyNullConfigSession_getValidAndForceRefreshFailClosedWithoutClearing() = runBlocking {
        val localFake = PersistentFakeSecretStore(strings)
        val general = TestGeneralPrefsStore()
        val prefs = persistentPrefs(strings, fake = localFake, general = general)
        val expiresAt = currentTimeMs + 3_600_000L
        seedLegacyMaterial(prefs, expiresAt = expiresAt)
        val before = general.writeLog.size
        val auth = manager(prefs)

        val valid = auth.getValidAccessToken()
        val refreshed = auth.forceRefreshAccessToken()

        assertEquals("not_configured", (valid.exceptionOrNull() as? OneDriveAuthException)?.oauthError)
        assertEquals("not_configured", (refreshed.exceptionOrNull() as? OneDriveAuthException)?.oauthError)
        val validError = valid.exceptionOrNull() as OneDriveAuthException
        val refreshedError = refreshed.exceptionOrNull() as OneDriveAuthException
        assertTrue(validError.requiresReauth)
        assertTrue(refreshedError.requiresReauth)
        assertEquals(
            strings[R.string.data_onedrive_auth_one_drive_not_configured_requires_reauth],
            validError.message
        )
        assertEquals(
            strings[R.string.data_onedrive_auth_one_drive_not_configured_requires_reauth],
            refreshedError.message
        )
        assertEquals(0, server.requestCount)
        assertEquals("access-a", prefs.oneDriveAccessToken)
        assertEquals("refresh-a", prefs.oneDriveRefreshToken)
        assertEquals("a@example.com", prefs.oneDriveAccountEmail)
        assertEquals("User A", prefs.oneDriveAccountDisplayName)
        assertEquals(expiresAt, prefs.oneDriveTokenExpiresAt)
        assertNull(prefs.oneDriveIssuedClientId)
        assertNull(prefs.oneDriveClientId)
        assertFalse(auth.accountState.value.isSignedIn)
        assertTrue(
            general.writeLog.drop(before).none {
                it.contains(AppPreferences.KEY_ONEDRIVE_ISSUED_CLIENT_ID)
            }
        )
    }

    @Test
    fun legacyNullConfigMaterial_buildAuthorizeAndApplyConfiguredClearConsistently() = runBlocking {
        // (a) brand-new authorization over legacy unattributed material
        val prefsA = persistentPrefs(strings, fake = PersistentFakeSecretStore(strings))
        seedLegacyMaterial(prefsA)
        val managerA = manager(prefsA)
        val authorize = managerA.buildAuthorizeUrl("client-b")

        assertTrue(authorize.isSuccess)
        assertNull(prefsA.oneDriveAccessToken)
        assertNull(prefsA.oneDriveRefreshToken)
        assertNull(prefsA.oneDriveAccountEmail)
        assertNull(prefsA.oneDriveAccountDisplayName)
        assertEquals("client-b", prefsA.oneDriveClientId)
        assertEquals("client-b", prefsA.oneDriveIssuedClientId)
        assertNotNull(prefsA.oneDrivePkceCodeVerifier)
        assertNotNull(prefsA.oneDriveOAuthState)
        assertFalse(managerA.accountState.value.isSignedIn)
        assertEquals(0, server.requestCount)

        // (b) settings save over the same legacy unattributed material
        val prefsB = persistentPrefs(strings, fake = PersistentFakeSecretStore(strings))
        seedLegacyMaterial(prefsB)
        val managerB = manager(prefsB)
        val applied = managerB.applyConfiguredClientId("client-b")

        assertEquals(OneDriveClientIdUpdate.SAVED_SESSION_ENDED, applied)
        assertNull(prefsB.oneDriveAccessToken)
        assertNull(prefsB.oneDriveRefreshToken)
        assertNull(prefsB.oneDriveAccountEmail)
        assertNull(prefsB.oneDriveAccountDisplayName)
        assertEquals("client-b", prefsB.oneDriveClientId)
        assertEquals("client-b", prefsB.oneDriveIssuedClientId)
        assertFalse(managerB.accountState.value.isSignedIn)
        assertEquals(0, server.requestCount)

        // (c) removal failure while clearing the legacy material keeps id and PKCE untouched
        val fakeC = PersistentFakeSecretStore(strings)
        val prefsC = persistentPrefs(strings, fake = fakeC)
        seedLegacyMaterial(prefsC)
        val managerC = manager(prefsC)
        fakeC.removeFailure = { IOException("remove busy") }
        val blocked = managerC.buildAuthorizeUrl("client-c")

        assertTrue(blocked.isFailure)
        assertEquals(
            "session_clear_unconfirmed",
            (blocked.exceptionOrNull() as? OneDriveAuthException)?.oauthError
        )
        assertNull(prefsC.oneDriveClientId)
        assertNull(prefsC.oneDriveIssuedClientId)
        assertNull(prefsC.oneDrivePkceCodeVerifier)
        assertNull(prefsC.oneDriveOAuthState)
        assertEquals(0, server.requestCount)
    }

    @Test
    fun legacyIssuedRecordPersistenceFailure_failsClosedInBothEntryPoints() = runBlocking {
        fake = PersistentFakeSecretStore(strings)
        val delegate = TestGeneralPrefsStore()
        val general = FailingDurableIssuedGeneralPrefsStore(delegate).apply { failIssuedDurable = true }
        val prefs = prefsWith(general)
        prefs.oneDriveClientId = "client-a"
        seedLegacyMaterial(prefs)

        val auth = manager(prefs)

        assertNull(prefs.oneDriveIssuedClientId)
        val authorize = auth.buildAuthorizeUrl("client-a")
        assertTrue(authorize.isFailure)
        assertEquals(
            "session_clear_unconfirmed",
            (authorize.exceptionOrNull() as? OneDriveAuthException)?.oauthError
        )
        assertEquals("client-a", prefs.oneDriveClientId)
        assertNull(prefs.oneDriveIssuedClientId)
        assertNull(prefs.oneDrivePkceCodeVerifier)
        assertNull(prefs.oneDriveOAuthState)
        assertEquals(0, server.requestCount)

        val applied = auth.applyConfiguredClientId("client-a")

        assertEquals(OneDriveClientIdUpdate.FAILED_SESSION_CLEAR, applied)
        assertTrue(auth.accountState.value.isSignedIn)
        assertEquals("client-a", prefs.oneDriveClientId)
        assertNull(prefs.oneDriveIssuedClientId)
        assertEquals("access-a", prefs.oneDriveAccessToken)
        assertEquals("refresh-a", prefs.oneDriveRefreshToken)
        assertEquals("a@example.com", prefs.oneDriveAccountEmail)
        assertEquals("User A", prefs.oneDriveAccountDisplayName)
        assertEquals(0, server.requestCount)

        general.failIssuedDurable = false
        val retry = auth.applyConfiguredClientId("client-a")

        assertEquals(OneDriveClientIdUpdate.SAVED_SESSION_KEPT, retry)
        assertEquals("client-a", prefs.oneDriveIssuedClientId)
        assertEquals("client-a", prefs.oneDriveClientId)
        assertEquals("access-a", prefs.oneDriveAccessToken)
        assertEquals("refresh-a", prefs.oneDriveRefreshToken)
        assertEquals("a@example.com", prefs.oneDriveAccountEmail)
        assertEquals("User A", prefs.oneDriveAccountDisplayName)
        val valid = auth.getValidAccessToken()
        assertEquals("access-a", valid.getOrThrow())
        assertEquals(0, server.requestCount)
        assertTrue(auth.accountState.value.isSignedIn)
    }

    @Test
    fun initFailureFallback_blocksConfigAdvanceAndCallbackCommitUntilHealthyRestart() = runBlocking {
        val general = TestGeneralPrefsStore()
        val secret = InMemorySecretStore(strings).apply {
            putString(AppPreferences.SECRET_ONEDRIVE_ACCESS_TOKEN, "old-access")
            putString(AppPreferences.SECRET_ONEDRIVE_REFRESH_TOKEN, "old-refresh")
            putString(AppPreferences.SECRET_ONEDRIVE_ACCOUNT_EMAIL, "old@example.com")
            putString(AppPreferences.SECRET_ONEDRIVE_ACCOUNT_DISPLAY_NAME, "Old User")
        }
        val prefs = AppPreferences(
            secretStore = ResilientSecretStore(secret),
            generalStore = general,
            initFailure = AppPreferences.StoreInitFailure(pendingWipe = null, errorType = "KeystoreInit")
        )
        prefs.oneDriveClientId = "client-a"
        prefs.oneDriveIssuedClientId = "client-a"
        val auth = manager(prefs)

        assertEquals(SecretReadHealth.UNKNOWN, prefs.secretReadHealth())
        assertFalse(prefs.canPersistCredentials)
        val applied = auth.applyConfiguredClientId("client-b")
        assertEquals(OneDriveClientIdUpdate.FAILED_SESSION_CLEAR, applied)
        assertEquals("client-a", prefs.oneDriveClientId)
        assertEquals("client-a", prefs.oneDriveIssuedClientId)
        assertEquals("old-access", prefs.oneDriveAccessToken)
        assertEquals("old-refresh", prefs.oneDriveRefreshToken)
        assertEquals("old@example.com", prefs.oneDriveAccountEmail)
        assertEquals("Old User", prefs.oneDriveAccountDisplayName)
        assertNull(prefs.oneDrivePkceCodeVerifier)
        assertNull(prefs.oneDriveOAuthState)

        val authorize = auth.buildAuthorizeUrl("client-b")
        assertTrue(authorize.isFailure)
        assertEquals(
            "session_clear_unconfirmed",
            (authorize.exceptionOrNull() as? OneDriveAuthException)?.oauthError
        )
        assertEquals("client-a", prefs.oneDriveClientId)
        assertEquals("client-a", prefs.oneDriveIssuedClientId)
        assertNull(prefs.oneDrivePkceCodeVerifier)
        assertNull(prefs.oneDriveOAuthState)

        val valid = auth.getValidAccessToken()
        assertTrue(valid.isFailure)
        val validError = valid.exceptionOrNull() as? OneDriveAuthException
        assertNotNull(validError)
        assertEquals("auth_unavailable", validError!!.oauthError)
        assertTrue(validError.requiresReauth)
        assertEquals(0, server.requestCount)

        val beforeCommit = general.writeLog.size
        val outcome = prefs.commitOneDriveAuthorization(
            accessToken = "new-access",
            refreshToken = "new-refresh",
            expiresAtMillis = currentTimeMs + 3_600_000L,
            scopeStatus = OneDriveScopeStatus.VERIFIED_READ_ONLY,
            accountEmail = "new@example.com",
            accountDisplayName = "New User",
            issuerClientId = "client-b"
        )
        assertEquals(SecretBatchCommitOutcome.STORAGE_DEGRADED, outcome)
        assertFalse(outcome == SecretBatchCommitOutcome.PERSISTED)
        assertTrue(
            general.writeLog.drop(beforeCommit).none {
                it.contains(AppPreferences.KEY_ONEDRIVE_ISSUED_CLIENT_ID) ||
                    it.contains(AppPreferences.KEY_ONEDRIVE_SESSION_COMMIT_PENDING)
            }
        )
        assertEquals("old-access", prefs.oneDriveAccessToken)
        assertEquals("old-refresh", prefs.oneDriveRefreshToken)
        assertEquals("old@example.com", prefs.oneDriveAccountEmail)
        assertEquals("Old User", prefs.oneDriveAccountDisplayName)
        assertFalse(prefs.oneDriveSessionQuarantined)
        assertFalse(auth.accountState.value.isSignedIn)

        val healthyPrefs = persistentPrefs(
            strings,
            fake = PersistentFakeSecretStore(strings),
            general = TestGeneralPrefsStore()
        )
        healthyPrefs.oneDriveClientId = "client-a"
        healthyPrefs.oneDriveIssuedClientId = "client-a"
        seedLegacyMaterial(healthyPrefs)
        val healthyAuth = manager(healthyPrefs)
        val healthyValid = healthyAuth.getValidAccessToken()
        assertEquals("access-a", healthyValid.getOrThrow())
        val healthyApply = healthyAuth.applyConfiguredClientId("client-b")
        assertEquals(OneDriveClientIdUpdate.SAVED_SESSION_ENDED, healthyApply)
        assertNull(healthyPrefs.oneDriveIssuedClientId)
        assertEquals(0, server.requestCount)
    }

    @Test
    fun failedDurableIssuedRestore_keepsOldConfigurationAndFailsClosed() = runBlocking {
        fake = PersistentFakeSecretStore(strings)
        val delegate = TestGeneralPrefsStore()
        val general = FailingDurableIssuedGeneralPrefsStore(delegate)
        val prefs = prefsWith(general)
        prefs.oneDriveClientId = "client-a"
        prefs.oneDriveIssuedClientId = "client-a"
        prefs.oneDriveBasePath = "Old/Path"
        seedLegacyMaterial(prefs)
        val auth = manager(prefs)
        val before = general.writeLog.size

        general.failIssuedDurable = true
        val first = auth.applyConfiguredClientId("client-b")

        assertEquals(OneDriveClientIdUpdate.FAILED_SESSION_CLEAR, first)
        assertEquals("client-a", prefs.oneDriveClientId)
        assertEquals("client-a", prefs.oneDriveIssuedClientId)
        assertEquals("Old/Path", prefs.oneDriveBasePath)
        assertNull(prefs.oneDriveAccessToken)
        assertNull(prefs.oneDriveRefreshToken)
        assertNull(prefs.oneDriveAccountEmail)
        assertNull(prefs.oneDriveAccountDisplayName)
        assertNull(prefs.oneDrivePkceCodeVerifier)
        assertNull(prefs.oneDriveOAuthState)
        assertFalse(auth.accountState.value.isSignedIn)
        assertFalse(prefs.hasParkedSecretWrites)
        assertTrue(general.writeLog.drop(before).none { it.contains("client-b") })
        assertTrue(fake.writeLog.none { it.contains("client-b") })
        assertEquals(0, server.requestCount)

        val getValid = auth.getValidAccessToken()
        assertTrue(getValid.isFailure)
        val getValidError = getValid.exceptionOrNull() as? OneDriveAuthException
        assertNotNull(getValidError)
        assertEquals("not_signed_in", getValidError!!.oauthError)
        assertTrue(getValidError.requiresReauth)
        assertEquals(
            strings[R.string.data_onedrive_auth_one_drive_not_signed_in_before_download],
            getValidError.message
        )
        assertFalse(auth.accountState.value.isSignedIn)
        assertEquals(0, server.requestCount)
        assertEquals("client-a", prefs.oneDriveIssuedClientId)
        assertEquals("client-a", prefs.oneDriveClientId)
        assertNull(prefs.oneDriveAccessToken)
        assertNull(prefs.oneDriveRefreshToken)
        assertNull(prefs.oneDriveAccountEmail)
        assertNull(prefs.oneDriveAccountDisplayName)
        assertNull(prefs.oneDrivePkceCodeVerifier)

        general.failIssuedDurable = false
        val retry = auth.applyConfiguredClientId("client-b")

        assertEquals(OneDriveClientIdUpdate.SAVED_NO_SESSION, retry)
        assertEquals("client-b", prefs.oneDriveClientId)
        assertNull(prefs.oneDriveIssuedClientId)
        assertNull(prefs.oneDriveAccessToken)
        assertNull(prefs.oneDriveRefreshToken)
        assertNull(prefs.oneDriveAccountEmail)
        assertNull(prefs.oneDriveAccountDisplayName)
        assertFalse(auth.accountState.value.isSignedIn)
        assertEquals(0, server.requestCount)
    }
}
