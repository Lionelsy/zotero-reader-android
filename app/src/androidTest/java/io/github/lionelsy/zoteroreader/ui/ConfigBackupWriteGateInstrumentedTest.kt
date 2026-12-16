package io.github.lionelsy.zoteroreader.ui

import android.content.Intent
import androidx.lifecycle.viewModelScope
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import io.github.lionelsy.zoteroreader.R
import io.github.lionelsy.zoteroreader.ZoteroOdApplication
import io.github.lionelsy.zoteroreader.domain.AppDependencies
import io.github.lionelsy.zoteroreader.domain.OneDriveAccountInfo
import io.github.lionelsy.zoteroreader.domain.OneDriveAuthService
import io.github.lionelsy.zoteroreader.domain.OneDriveSignOut
import io.github.lionelsy.zoteroreader.domain.SyncProgress
import io.github.lionelsy.zoteroreader.domain.ZoteroKeyInfo
import io.github.lionelsy.zoteroreader.domain.ZoteroKeySaveOutcome
import io.github.lionelsy.zoteroreader.domain.ZoteroSyncService
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.filterNotNull
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith

/**
 * A configuration backup action (export or import) owns the write gate for its whole run. The
 * ViewModel must refuse every other writer while it is busy: a sync or a sign-out/Key change during
 * an account-switching import would write rows or credentials across accounts.
 *
 * The fakes only count calls; every action is expected to be refused before it reaches a service.
 */
@RunWith(AndroidJUnit4::class)
class ConfigBackupWriteGateInstrumentedTest {

    private val app: ZoteroOdApplication =
        ApplicationProvider.getApplicationContext<ZoteroOdApplication>()

    private class RecordingSyncService : ZoteroSyncService {
        private val _syncProgress = MutableStateFlow(SyncProgress())
        override val syncProgress: StateFlow<SyncProgress> = _syncProgress

        var verifyCalls = 0
        var saveCalls = 0
        var syncCalls = 0
        var abandonCalls = 0
        var lockCalls = 0

        override suspend fun verifyApiKey(apiKey: String): Result<ZoteroKeyInfo> {
            verifyCalls++
            return Result.failure(IllegalStateException("verifyApiKey must be refused"))
        }

        override suspend fun saveVerifiedApiKey(
            verified: ZoteroKeyInfo,
            confirmedSwitchFromUserId: String?
        ): Result<ZoteroKeySaveOutcome> {
            saveCalls++
            return Result.failure(IllegalStateException("saveVerifiedApiKey must be refused"))
        }

        override suspend fun syncLibrary(forceFullSync: Boolean): Result<Unit> {
            syncCalls++
            return Result.failure(IllegalStateException("syncLibrary must be refused"))
        }

        override suspend fun <T> withSyncLock(block: suspend () -> T): T {
            lockCalls++
            return block()
        }

        override suspend fun abandonPendingFullRefetch(): Boolean {
            abandonCalls++
            return false
        }
    }

    private class RecordingAuthService(
        delegate: OneDriveAuthService
    ) : OneDriveAuthService by delegate {
        var authorizeIntents = 0
        var reauthorizeIntents = 0
        var signOuts = 0
        var signOutsForGood = 0
        var pastedCallbacks = 0

        override fun hasActiveOAuthSession(): Boolean = false

        override fun buildAuthorizeIntent(clientId: String): Result<Intent> {
            authorizeIntents++
            return Result.failure(IllegalStateException("sign-in must be refused"))
        }

        override fun buildReauthorizeIntent(clientId: String): Result<Intent> {
            reauthorizeIntents++
            return Result.failure(IllegalStateException("sign-in must be refused"))
        }

        override suspend fun signOut() {
            signOuts++
        }

        override suspend fun signOutForGood(): OneDriveSignOut {
            signOutsForGood++
            return OneDriveSignOut.SIGNED_OUT
        }

        override suspend fun handlePastedCallbackUrl(raw: String): Result<OneDriveAccountInfo> {
            pastedCallbacks++
            return Result.failure(IllegalStateException("pasted callback must be refused"))
        }
    }

    /** The app's dependency graph with only the sync and auth services replaced. */
    private class Dependencies(
        private val app: ZoteroOdApplication,
        override val zoteroSync: ZoteroSyncService,
        override val oneDriveAuth: OneDriveAuthService
    ) : AppDependencies by app

    private data class PrefsSnapshot(
        val zoteroApiKey: String?,
        val zoteroUserId: String?,
        val zoteroUsername: String?,
        val zoteroReadOnlyVerified: Boolean,
        val oneDriveClientId: String?,
        val oneDriveBasePath: String,
        val localStorageMirrorPath: String,
        val oneDriveSignInAttemptAt: Long,
        val pdfNightInvert: Boolean,
        val showAutoTags: Boolean,
        val secureScreenEnabled: Boolean
    )

    private fun snapshotPrefs(): PrefsSnapshot = PrefsSnapshot(
        zoteroApiKey = app.prefs.zoteroApiKey,
        zoteroUserId = app.prefs.zoteroUserId,
        zoteroUsername = app.prefs.zoteroUsername,
        zoteroReadOnlyVerified = app.prefs.zoteroReadOnlyVerified,
        oneDriveClientId = app.prefs.oneDriveClientId,
        oneDriveBasePath = app.prefs.oneDriveBasePath,
        localStorageMirrorPath = app.prefs.localStorageMirrorPath,
        oneDriveSignInAttemptAt = app.prefs.oneDriveSignInAttemptAt,
        pdfNightInvert = app.prefs.pdfNightInvert,
        showAutoTags = app.prefs.showAutoTags,
        secureScreenEnabled = app.prefs.secureScreenEnabled
    )

    private suspend fun expectSnackbar(viewModel: MainViewModel, expected: String) {
        val queued = withTimeout(5_000L) {
            viewModel.currentSnackbar.filterNotNull().first()
        }
        assertEquals(expected, queued.snackbar.message)
        viewModel.onSnackbarShown(queued.id)
    }

    @Test
    fun aConfigBackupActionBlocksEveryOtherWriterUntilItEnds() = runBlocking<Unit> {
        val sync = RecordingSyncService()
        val auth = RecordingAuthService(app.oneDriveAuth)
        val viewModel = MainViewModel(Dependencies(app, sync, auth), app)
        val finishBackup = CompletableDeferred<Unit>()
        try {
            val before = snapshotPrefs()
            val browserLabelBefore = viewModel.oneDriveAuthBrowserLabel.value
            val clearingBefore = viewModel.isClearingAllData.value

            viewModel.launchConfigBackupAction { finishBackup.await() }
            withTimeout(5_000L) { viewModel.configBackupBusy.first { it } }

            val expected = app.getString(R.string.viewmodel_config_backup_in_progress)

            viewModel.signOutOneDrive()
            expectSnackbar(viewModel, expected)
            assertEquals("a blocked sign-out must not reach the auth service", 0, auth.signOutsForGood)
            assertEquals("a blocked sign-out must not fall back to plain signOut", 0, auth.signOuts)

            viewModel.syncLibrary(forceFullSync = false)
            expectSnackbar(viewModel, expected)
            assertEquals("a blocked sync must not reach the repository", 0, sync.syncCalls)
            assertEquals("a blocked sync must not acquire the sync lock", 0, sync.lockCalls)

            viewModel.validateAndSaveZoteroApiKey("BLOCKED_KEY")
            expectSnackbar(viewModel, expected)
            assertEquals("a blocked Key save must not verify", 0, sync.verifyCalls)
            assertEquals("a blocked Key save must not persist", 0, sync.saveCalls)

            viewModel.completeOneDriveSignInFromPastedUrl(
                "zoterood://oauth/callback?code=blocked&state=blocked"
            )
            expectSnackbar(viewModel, expected)
            assertEquals("a blocked pasted callback must not reach auth", 0, auth.pastedCallbacks)

            viewModel.onOneDriveAuthorizeLaunched("Chrome")
            assertFalse(
                "a blocked authorize launch must not arm the pending sign-in state",
                viewModel.oneDriveSignInPending.value
            )
            assertEquals(browserLabelBefore, viewModel.oneDriveAuthBrowserLabel.value)
            assertEquals(before.oneDriveSignInAttemptAt, app.prefs.oneDriveSignInAttemptAt)

            val intent = viewModel.buildOneDriveSignInIntent("blocked-client")
            assertTrue("a blocked sign-in intent must fail", intent.isFailure)
            assertEquals(expected, intent.exceptionOrNull()?.message)
            assertEquals("a blocked sign-in must not build an authorize intent", 0, auth.authorizeIntents)
            assertEquals(
                "a blocked sign-in must not build a reauthorize intent",
                0,
                auth.reauthorizeIntents
            )
            assertEquals(before.oneDriveClientId, app.prefs.oneDriveClientId)

            viewModel.saveOneDriveConfig(
                clientId = "blocked-client",
                basePath = "Blocked/storage",
                localMirrorPath = "content://blocked-mirror"
            )
            expectSnackbar(viewModel, expected)
            assertEquals(before.oneDriveClientId, app.prefs.oneDriveClientId)
            assertEquals(before.oneDriveBasePath, app.prefs.oneDriveBasePath)
            assertEquals(before.localStorageMirrorPath, app.prefs.localStorageMirrorPath)

            viewModel.updateLocalMirrorPath("content://blocked-mirror")
            expectSnackbar(viewModel, expected)
            assertEquals(before.localStorageMirrorPath, app.prefs.localStorageMirrorPath)

            viewModel.clearAllCredentials()
            expectSnackbar(viewModel, expected)
            assertEquals(
                "a blocked clear-all must not start a wipe",
                clearingBefore,
                viewModel.isClearingAllData.value
            )

            viewModel.togglePdfNightInvert(!before.pdfNightInvert)
            expectSnackbar(viewModel, expected)

            viewModel.setShowAutoTags(!before.showAutoTags)
            expectSnackbar(viewModel, expected)

            viewModel.setSecureScreenEnabled(!before.secureScreenEnabled)
            expectSnackbar(viewModel, expected)

            assertEquals("blocked actions must leave every preference untouched", before, snapshotPrefs())

            finishBackup.complete(Unit)
            withTimeout(5_000L) { viewModel.configBackupBusy.first { !it } }
        } finally {
            finishBackup.complete(Unit)
            viewModel.viewModelScope.cancel()
        }
    }
}
