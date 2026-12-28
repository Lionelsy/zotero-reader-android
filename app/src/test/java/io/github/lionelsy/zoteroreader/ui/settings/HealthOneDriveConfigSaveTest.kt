package io.github.lionelsy.zoteroreader.ui.settings

import io.github.lionelsy.zoteroreader.R
import io.github.lionelsy.zoteroreader.ResourceFileAppStrings
import io.github.lionelsy.zoteroreader.data.onedrive.FakeOneDriveAuthService
import io.github.lionelsy.zoteroreader.data.onedrive.OneDriveAuthManager
import io.github.lionelsy.zoteroreader.data.prefs.AppPreferences
import io.github.lionelsy.zoteroreader.data.prefs.PersistentFakeSecretStore
import io.github.lionelsy.zoteroreader.data.prefs.TestGeneralPrefsStore
import io.github.lionelsy.zoteroreader.data.prefs.persistentPrefs
import io.github.lionelsy.zoteroreader.domain.OneDriveAuthService
import io.github.lionelsy.zoteroreader.domain.OneDriveClientIdUpdate
import io.github.lionelsy.zoteroreader.util.SafeCrashRecorder
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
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
 * H2-01 red-newapi settings-save tests (#24–#27, #39): the save helper delegates Client ID
 * changes to the auth service, writes the base path only after a successful outcome, never
 * touches the local mirror path itself, and serializes concurrent saves.
 */
class HealthOneDriveConfigSaveTest {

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
    fun applyOneDriveConfigSave_realIdChangeClearsSessionAndWritesPath() {
        val fake = PersistentFakeSecretStore(strings)
        val general = TestGeneralPrefsStore()
        val prefs = persistentPrefs(strings, fake = fake, general = general)
        prefs.oneDriveClientId = "client-a"
        prefs.oneDriveIssuedClientId = "client-a"
        prefs.oneDriveAccessToken = "access-a"
        prefs.oneDriveRefreshToken = "refresh-a"
        prefs.oneDriveAccountEmail = "a@example.com"
        prefs.oneDriveAccountDisplayName = "User A"
        prefs.oneDriveBasePath = "Zotero/storage"
        val mirrorBefore = prefs.localStorageMirrorPath
        val auth = manager(prefs)

        val result = runBlocking {
            applyOneDriveConfigSave(auth, prefs, "client-b", "New/Storage", "content://mirror")
        }

        assertTrue(result is OneDriveConfigSaveResult.Saved)
        val saved = result as OneDriveConfigSaveResult.Saved
        assertEquals(R.string.settings_onedrive_config_saved, saved.plan.ownFeedbackRes)
        assertEquals("content://mirror", saved.plan.folderHandOff)
        assertEquals("client-b", prefs.oneDriveClientId)
        assertNull(prefs.oneDriveIssuedClientId)
        assertNull(prefs.oneDriveAccessToken)
        assertNull(prefs.oneDriveRefreshToken)
        assertNull(prefs.oneDriveAccountEmail)
        assertNull(prefs.oneDriveAccountDisplayName)
        assertEquals("New/Storage", prefs.oneDriveBasePath)
        assertEquals(mirrorBefore, prefs.localStorageMirrorPath)
        assertEquals(0, server.requestCount)
    }

    @Test
    fun applyOneDriveConfigSave_sameOrCaseEquivalentIdKeepsSessionAndSavesPath() {
        val fake = PersistentFakeSecretStore(strings)
        val general = TestGeneralPrefsStore()
        val prefs = persistentPrefs(strings, fake = fake, general = general)
        prefs.oneDriveClientId = "client-alpha"
        prefs.oneDriveIssuedClientId = "client-alpha"
        prefs.oneDriveAccessToken = "access-a"
        prefs.oneDriveRefreshToken = "refresh-a"
        prefs.oneDriveAccountEmail = "a@example.com"
        prefs.oneDriveAccountDisplayName = "User A"
        prefs.oneDriveTokenExpiresAt = currentTimeMs + 3_600_000L
        val auth = manager(prefs)
        auth.buildAuthorizeUrl("client-alpha").getOrThrow()
        val pendingVerifier = prefs.oneDrivePkceCodeVerifier
        val pendingState = prefs.oneDriveOAuthState
        val pendingCreatedAt = prefs.oneDriveOAuthStateCreatedAt
        val pendingAttempt = auth.pendingOAuthAttemptId()
        assertNotNull(pendingVerifier)
        assertNotNull(pendingState)
        assertTrue(pendingAttempt > 0L)

        val first = runBlocking {
            applyOneDriveConfigSave(auth, prefs, "  CLIENT-Alpha  ", "Same/Path", "content://same")
        }

        assertTrue(first is OneDriveConfigSaveResult.Saved)
        val firstSaved = first as OneDriveConfigSaveResult.Saved
        assertEquals("content://same", firstSaved.plan.folderHandOff)
        assertEquals(R.string.settings_onedrive_config_saved, firstSaved.plan.ownFeedbackRes)
        assertEquals("CLIENT-Alpha", prefs.oneDriveClientId)
        assertEquals("client-alpha", prefs.oneDriveIssuedClientId)
        assertEquals("access-a", prefs.oneDriveAccessToken)
        assertEquals("refresh-a", prefs.oneDriveRefreshToken)
        assertEquals("a@example.com", prefs.oneDriveAccountEmail)
        assertEquals("User A", prefs.oneDriveAccountDisplayName)
        assertEquals(pendingVerifier, prefs.oneDrivePkceCodeVerifier)
        assertEquals(pendingState, prefs.oneDriveOAuthState)
        assertEquals(pendingCreatedAt, prefs.oneDriveOAuthStateCreatedAt)
        assertEquals(pendingAttempt, auth.pendingOAuthAttemptId())
        assertEquals("Same/Path", prefs.oneDriveBasePath)
        assertEquals(0, server.requestCount)

        val writesBeforeSecond = general.stringWrites.size
        val second = runBlocking {
            applyOneDriveConfigSave(auth, prefs, "CLIENT-Alpha", "Second/Path", "content://same")
        }

        assertTrue(second is OneDriveConfigSaveResult.Saved)
        assertEquals(
            listOf(AppPreferences.KEY_ONEDRIVE_BASE_PATH to "Second/Path"),
            general.stringWrites.drop(writesBeforeSecond).toList()
        )
        assertEquals("CLIENT-Alpha", prefs.oneDriveClientId)
        assertEquals("client-alpha", prefs.oneDriveIssuedClientId)
        assertEquals("access-a", prefs.oneDriveAccessToken)
        assertEquals("refresh-a", prefs.oneDriveRefreshToken)
        assertEquals("a@example.com", prefs.oneDriveAccountEmail)
        assertEquals("User A", prefs.oneDriveAccountDisplayName)
        assertEquals(pendingVerifier, prefs.oneDrivePkceCodeVerifier)
        assertEquals(pendingState, prefs.oneDriveOAuthState)
        assertEquals(pendingCreatedAt, prefs.oneDriveOAuthStateCreatedAt)
        assertEquals(pendingAttempt, auth.pendingOAuthAttemptId())
        assertEquals("Second/Path", prefs.oneDriveBasePath)
    }

    @Test
    fun applyOneDriveConfigSave_whenSessionClearFails_leavesClientIdPathAndMirrorUnchanged() {
        val fake = PersistentFakeSecretStore(strings)
        val general = TestGeneralPrefsStore()
        val prefs = persistentPrefs(strings, fake = fake, general = general)
        prefs.oneDriveClientId = "client-a"
        prefs.oneDriveIssuedClientId = "client-a"
        prefs.oneDriveBasePath = "Old/Path"
        prefs.localStorageMirrorPath = "content://old"
        prefs.oneDriveAccessToken = "access-a"
        prefs.oneDriveRefreshToken = "refresh-a"
        prefs.oneDriveAccountEmail = "a@example.com"
        prefs.oneDriveAccountDisplayName = "User A"
        val auth = manager(prefs)
        fake.removeFailure = { IOException("remove busy") }
        val before = general.writeLog.size

        val result = runBlocking {
            applyOneDriveConfigSave(auth, prefs, "client-b", "New/Path", "content://new")
        }

        assertTrue(result is OneDriveConfigSaveResult.Failed)
        val failed = result as OneDriveConfigSaveResult.Failed
        assertEquals(OneDriveClientIdUpdate.FAILED_SESSION_CLEAR, failed.outcome)
        assertEquals("client-a", prefs.oneDriveClientId)
        assertEquals("Old/Path", prefs.oneDriveBasePath)
        assertEquals("content://old", prefs.localStorageMirrorPath)
        assertEquals("client-a", prefs.oneDriveIssuedClientId)
        assertFalse(auth.accountState.value.isSignedIn)
        assertTrue(
            general.writeLog.drop(before).none {
                it.contains("New/Path") || it.contains("content://new")
            }
        )
    }

    @Test
    fun applyOneDriveConfigSave_notSupportedAuth_doesNotWriteBasePath() {
        val prefs = AppPreferences.createForTesting(strings = strings)
        prefs.oneDriveClientId = "kept-id"
        prefs.oneDriveBasePath = "Old/Path"
        prefs.localStorageMirrorPath = "content://old"
        val auth = object : OneDriveAuthService by FakeOneDriveAuthService() {}

        val result = runBlocking {
            applyOneDriveConfigSave(auth, prefs, "new-id", "New/Path", "content://new")
        }

        assertTrue(result is OneDriveConfigSaveResult.Failed)
        val failed = result as OneDriveConfigSaveResult.Failed
        assertEquals(OneDriveClientIdUpdate.NOT_SUPPORTED, failed.outcome)
        assertEquals("kept-id", prefs.oneDriveClientId)
        assertEquals("Old/Path", prefs.oneDriveBasePath)
        assertEquals("content://old", prefs.localStorageMirrorPath)
        assertNull(prefs.oneDriveIssuedClientId)
    }

    @Test
    fun concurrentConfigSavesAreSerializedSoPathMatchesTheLastCompletedSave() = runBlocking {
        val prefs = AppPreferences.createForTesting(strings = strings)
        val order = mutableListOf<String>()
        val firstStarted = CompletableDeferred<Unit>()
        val releaseFirst = CompletableDeferred<Unit>()
        val auth = object : OneDriveAuthService by FakeOneDriveAuthService() {
            override suspend fun applyConfiguredClientId(clientId: String?): OneDriveClientIdUpdate {
                order += clientId.orEmpty()
                if (clientId == "client-one") {
                    firstStarted.complete(Unit)
                    releaseFirst.await()
                }
                return OneDriveClientIdUpdate.SAVED_NO_SESSION
            }
        }
        var first: OneDriveConfigSaveResult? = null
        var second: OneDriveConfigSaveResult? = null
        val firstJob = launch(Dispatchers.Unconfined) {
            first = applyOneDriveConfigSave(auth, prefs, "client-one", "Path/One", "content://one")
        }
        firstStarted.await()
        val secondJob = launch(Dispatchers.Unconfined) {
            second = applyOneDriveConfigSave(auth, prefs, "client-two", "Path/Two", "content://two")
        }
        assertEquals(listOf("client-one"), order)
        releaseFirst.complete(Unit)
        firstJob.join()
        secondJob.join()
        assertTrue(first is OneDriveConfigSaveResult.Saved)
        assertTrue(second is OneDriveConfigSaveResult.Saved)
        assertEquals(listOf("client-one", "client-two"), order)
        assertEquals("Path/Two", prefs.oneDriveBasePath)
        assertEquals(0, server.requestCount)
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
}
