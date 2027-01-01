package io.github.lionelsy.zoteroreader.ui

import android.content.Intent
import androidx.lifecycle.viewModelScope
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import io.github.lionelsy.zoteroreader.R
import io.github.lionelsy.zoteroreader.ZoteroOdApplication
import io.github.lionelsy.zoteroreader.data.backup.ConfigBackupManager
import io.github.lionelsy.zoteroreader.data.backup.ConfigBackupPayload
import io.github.lionelsy.zoteroreader.data.backup.OneDriveConfigBackup
import io.github.lionelsy.zoteroreader.data.db.AppDatabase
import io.github.lionelsy.zoteroreader.data.db.AttachmentEntity
import io.github.lionelsy.zoteroreader.data.db.ItemEntity
import io.github.lionelsy.zoteroreader.data.prefs.AppPreferences
import io.github.lionelsy.zoteroreader.data.prefs.OneDriveScopeStatus
import io.github.lionelsy.zoteroreader.data.prefs.SecretBatchCommitOutcome
import io.github.lionelsy.zoteroreader.domain.AppDependencies
import io.github.lionelsy.zoteroreader.domain.DownloadState
import io.github.lionelsy.zoteroreader.domain.OneDriveAccountInfo
import io.github.lionelsy.zoteroreader.domain.OneDriveAuthService
import io.github.lionelsy.zoteroreader.domain.OneDriveFileService
import io.github.lionelsy.zoteroreader.domain.OneDriveSignOut
import io.github.lionelsy.zoteroreader.domain.SyncProgress
import io.github.lionelsy.zoteroreader.domain.ZoteroKeyInfo
import io.github.lionelsy.zoteroreader.domain.ZoteroKeySaveOutcome
import io.github.lionelsy.zoteroreader.domain.ZoteroSyncService
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.filterNotNull
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.withTimeoutOrNull
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File
import java.io.IOException
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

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

    // A dedicated preferences instance with its own persistent container, not the process-wide
    // app.prefs: in the same instrumentation process SecretStoreInstrumentedTest may already have
    // parked app.prefs in memory-only fallback, where a real import is correctly refused as
    // non-persistable. If Android Keystore fails to initialise on the device, the import assertions
    // below surface that device fault.
    private val prefs: AppPreferences = AppPreferences(app, app.strings)

    private var savedClientIdForCleanup: String? = null
    private var savedRefreshTokenForCleanup: String? = null
    private var cleanupArmed = false

    @After
    fun restoreSharedCredentialsIfSetupFailed() {
        if (!cleanupArmed) return
        prefs.oneDriveClientId = savedClientIdForCleanup
        prefs.oneDriveRefreshToken = savedRefreshTokenForCleanup
    }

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
        val adoptEntered = CountDownLatch(1)
        val releaseAdopt = CountDownLatch(1)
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

        override suspend fun <T> adoptRestoredSession(restore: () -> T): T {
            adoptEntered.countDown()
            check(releaseAdopt.await(5, TimeUnit.SECONDS)) { "the test never released the adopted session" }
            return restore()
        }
    }

    /**
     * A file service whose download never answers: it blocks until the maintenance cancellation
     * cancels the resolver, which records that the running transfer was stopped.
     */
    private class BlockingFileService : OneDriveFileService {
        override val downloadStates: StateFlow<Map<String, DownloadState>> =
            MutableStateFlow(emptyMap())

        val asked = CopyOnWriteArrayList<String>()
        val gate = CompletableDeferred<Unit>()

        @Volatile
        var cancelled = false

        override suspend fun ensureCachedAttachment(attachment: AttachmentEntity): Result<File> {
            asked += attachment.key
            try {
                gate.await()
                return Result.failure(IOException("never"))
            } catch (ce: CancellationException) {
                cancelled = true
                throw ce
            }
        }

        override suspend fun redownloadAttachment(attachment: AttachmentEntity): Result<File> =
            ensureCachedAttachment(attachment)

        override fun cancelDownload(attachmentKey: String) = Unit
    }

    /** The app's dependency graph with the sync and auth services and the test stores replaced. */
    private class Dependencies(
        private val app: ZoteroOdApplication,
        override val zoteroSync: ZoteroSyncService,
        override val oneDriveAuth: OneDriveAuthService,
        override val prefs: AppPreferences,
        override val database: AppDatabase = app.database,
        override val oneDriveFiles: OneDriveFileService = app.oneDriveFiles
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
        val oneDriveRefreshToken: String?,
        val oneDriveIssuedClientId: String?,
        val oneDriveAccountEmail: String?,
        val oneDriveAccountDisplayName: String?,
        val oneDriveAccessToken: String?,
        val oneDriveTokenExpiresAt: Long,
        val oneDriveScopeStatus: OneDriveScopeStatus,
        val oneDriveSessionScopePresent: Boolean,
        val oneDriveLegacyScopePresent: Boolean,
        val oneDriveSessionCommitId: String?,
        val oneDriveSessionCommitPending: String?,
        val pdfNightInvert: Boolean,
        val showAutoTags: Boolean,
        val autoSyncEnabled: Boolean
    )

    private fun snapshotPrefs(): PrefsSnapshot {
        val importSnapshot = prefs.readImportCredentialSnapshot()
        return PrefsSnapshot(
            zoteroApiKey = prefs.zoteroApiKey,
            zoteroUserId = prefs.zoteroUserId,
            zoteroUsername = prefs.zoteroUsername,
            zoteroReadOnlyVerified = prefs.zoteroReadOnlyVerified,
            oneDriveClientId = prefs.oneDriveClientId,
            oneDriveBasePath = prefs.oneDriveBasePath,
            localStorageMirrorPath = prefs.localStorageMirrorPath,
            oneDriveSignInAttemptAt = prefs.oneDriveSignInAttemptAt,
            oneDriveRefreshToken = prefs.oneDriveRefreshToken,
            oneDriveIssuedClientId = prefs.oneDriveIssuedClientId,
            oneDriveAccountEmail = prefs.oneDriveAccountEmail,
            oneDriveAccountDisplayName = prefs.oneDriveAccountDisplayName,
            oneDriveAccessToken = prefs.oneDriveAccessToken,
            oneDriveTokenExpiresAt = prefs.oneDriveTokenExpiresAt,
            oneDriveScopeStatus = prefs.oneDriveScopeStatus,
            oneDriveSessionScopePresent = importSnapshot.oneDriveSessionScopePresent,
            oneDriveLegacyScopePresent = importSnapshot.oneDriveLegacyScopePresent,
            oneDriveSessionCommitId = importSnapshot.oneDriveSessionCommitId,
            oneDriveSessionCommitPending = importSnapshot.oneDriveSessionCommitPending,
            pdfNightInvert = prefs.pdfNightInvert,
            showAutoTags = prefs.showAutoTags,
            autoSyncEnabled = prefs.autoSyncEnabled
        )
    }

    private fun restorePrefs(snapshot: PrefsSnapshot) {
        prefs.zoteroApiKey = snapshot.zoteroApiKey
        prefs.zoteroUserId = snapshot.zoteroUserId
        prefs.zoteroUsername = snapshot.zoteroUsername
        prefs.zoteroReadOnlyVerified = snapshot.zoteroReadOnlyVerified
        prefs.oneDriveClientId = snapshot.oneDriveClientId
        prefs.oneDriveBasePath = snapshot.oneDriveBasePath
        prefs.localStorageMirrorPath = snapshot.localStorageMirrorPath
        prefs.oneDriveSignInAttemptAt = snapshot.oneDriveSignInAttemptAt
        prefs.oneDriveRefreshToken = snapshot.oneDriveRefreshToken
        prefs.oneDriveAccountEmail = snapshot.oneDriveAccountEmail
        prefs.oneDriveAccountDisplayName = snapshot.oneDriveAccountDisplayName
        prefs.oneDriveAccessToken = snapshot.oneDriveAccessToken
        prefs.oneDriveTokenExpiresAt = snapshot.oneDriveTokenExpiresAt
        if (snapshot.oneDriveSessionScopePresent || snapshot.oneDriveSessionCommitId != null) {
            prefs.oneDriveScopeStatus = snapshot.oneDriveScopeStatus
        } else if (snapshot.oneDriveLegacyScopePresent) {
            check(prefs.restoreOneDriveScopeForRollback(snapshot.oneDriveScopeStatus, legacyFormat = true)) {
                "config backup write gate test could not restore the legacy OneDrive scope"
            }
        } else {
            prefs.clearOneDriveScopeForRollback()
        }
        val origin = prefs.restoreOneDriveSessionOrigin(
            snapshot.oneDriveIssuedClientId,
            snapshot.oneDriveSessionCommitId,
            snapshot.oneDriveSessionCommitPending
        )
        check(origin == SecretBatchCommitOutcome.PERSISTED) {
            "config backup write gate test could not restore the OneDrive session origin: $origin"
        }
        prefs.pdfNightInvert = snapshot.pdfNightInvert
        prefs.showAutoTags = snapshot.showAutoTags
        prefs.autoSyncEnabled = snapshot.autoSyncEnabled
    }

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
        val db = AppDatabase.createInMemory(app)
        val files = BlockingFileService()
        val testScope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        val services = MainViewModel.isolatedRuntimeServicesForTests(files, testScope)
        val savedRefreshToken = prefs.oneDriveRefreshToken
        val savedClientId = prefs.oneDriveClientId
        savedClientIdForCleanup = savedClientId
        savedRefreshTokenForCleanup = savedRefreshToken
        cleanupArmed = true
        // A usable OneDrive source so opening the slow attachment is not refused as unconfigured.
        // A refresh token is exported only together with its client id (the payload validator
        // rejects a token without one), so the positive export control needs both.
        prefs.oneDriveClientId = "export-client"
        prefs.oneDriveRefreshToken = "refresh-token-of-the-test"
        val viewModel = MainViewModel(
            Dependencies(app, sync, auth, prefs, database = db, oneDriveFiles = files),
            app,
            runtimeServices = services
        )
        val finishBackup = CompletableDeferred<Unit>()
        val before = snapshotPrefs()
        var external: AutoCloseable? = null
        var openJob: Job? = null
        var applyJob: Job? = null
        try {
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
            assertEquals(before.oneDriveSignInAttemptAt, prefs.oneDriveSignInAttemptAt)

            val intent = viewModel.buildOneDriveSignInIntent("blocked-client")
            assertTrue("a blocked sign-in intent must fail", intent.isFailure)
            assertEquals(expected, intent.exceptionOrNull()?.message)
            assertEquals("a blocked sign-in must not build an authorize intent", 0, auth.authorizeIntents)
            assertEquals(
                "a blocked sign-in must not build a reauthorize intent",
                0,
                auth.reauthorizeIntents
            )
            assertEquals(before.oneDriveClientId, prefs.oneDriveClientId)

            viewModel.saveOneDriveConfig(
                clientId = "blocked-client",
                basePath = "Blocked/storage",
                localMirrorPath = "content://blocked-mirror"
            )
            expectSnackbar(viewModel, expected)
            assertEquals(before.oneDriveClientId, prefs.oneDriveClientId)
            assertEquals(before.oneDriveBasePath, prefs.oneDriveBasePath)
            assertEquals(before.localStorageMirrorPath, prefs.localStorageMirrorPath)

            viewModel.updateLocalMirrorPath("content://blocked-mirror")
            expectSnackbar(viewModel, expected)
            assertEquals(before.localStorageMirrorPath, prefs.localStorageMirrorPath)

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

            viewModel.setAutoSyncEnabled(!before.autoSyncEnabled)
            expectSnackbar(viewModel, expected)

            assertEquals("blocked actions must leave every preference untouched", before, snapshotPrefs())

            finishBackup.complete(Unit)
            withTimeout(5_000L) { viewModel.configBackupBusy.first { !it } }

            // A. An exclusive maintenance lease held elsewhere blocks both import and export;
            // releasing it lets an export through.
            val lease = viewModel.debugTryAcquireExclusiveLease()
            external = lease
            assertNotNull("the idle maintenance gate must grant an exclusive lease", lease)
            try {
                val noSwitch = ConfigBackupManager.planImport(
                    prefs.zoteroUserId,
                    prefs.zoteroUsername,
                    ConfigBackupPayload(
                        oneDrive = OneDriveConfigBackup(clientId = "blocked-client")
                    ),
                    app.strings
                )
                assertFalse(noSwitch.switchesZoteroAccount)
                val blockedImport = viewModel.applyConfigBackup(noSwitch, confirmedAccountSwitch = false)
                assertTrue(blockedImport.isFailure)
                assertEquals(
                    app.getString(R.string.viewmodel_maintenance_in_progress),
                    blockedImport.exceptionOrNull()?.message
                )
                assertEquals(0, sync.lockCalls)
                assertEquals(before, snapshotPrefs())
                val blockedExport = viewModel.exportConfigBackup(
                    "BackupPassphrase-2026!".toCharArray(),
                    includeReadingProgress = false
                )
                assertTrue(blockedExport.isFailure)
                assertEquals(
                    app.getString(R.string.viewmodel_maintenance_in_progress),
                    blockedExport.exceptionOrNull()?.message
                )
            } finally {
                lease?.close()
            }
            val exported = viewModel.exportConfigBackup(
                "BackupPassphrase-2026!".toCharArray(),
                includeReadingProgress = false
            )
            assertTrue(
                "export must pass once the lease is released: ${exported.exceptionOrNull()}",
                exported.isSuccess
            )

            // B. An import holds the exclusive maintenance lease for its whole run and stops the
            // active shared transfer before the restored session is adopted.
            val itemKey = "CBWG_ITEM"
            val slowKey = "CBWG_SLOW"
            val item = ItemEntity(
                key = itemKey,
                itemType = "journalArticle",
                title = "Import gate"
            )
            val slowAttachment = AttachmentEntity(
                key = slowKey,
                parentItemKey = itemKey,
                filename = "Slow.pdf",
                contentType = "application/pdf",
                lastReadPage = 0,
                totalPages = 1
            )
            db.libraryDao().upsertItems(listOf(item))
            db.libraryDao().upsertAttachments(listOf(slowAttachment))
            viewModel.selectItem(itemKey)
            openJob = launch(Dispatchers.Default) {
                viewModel.openAttachmentInReader(item, slowAttachment, listOf(slowAttachment))
            }
            val reachedRunning = try {
                withTimeout(5_000L) {
                    while (viewModel.debugTransferItemStateName(slowKey) != "RUNNING") {
                        delay(10L)
                    }
                }
                true
            } catch (timeout: TimeoutCancellationException) {
                false
            }
            assertTrue(
                "the shared transfer must reach RUNNING: selected=${viewModel.selectedItemKey.value}, " +
                    "asked=${files.asked}",
                reachedRunning
            )
            assertEquals(
                "opening a PDF must hold one active shared maintenance lease",
                1,
                viewModel.debugMaintenanceSharedCount()
            )
            val epochBefore = viewModel.debugTransferMaintenanceEpoch()
            val switchPlan = ConfigBackupManager.planImport(
                prefs.zoteroUserId,
                prefs.zoteroUsername,
                ConfigBackupPayload(
                    oneDrive = OneDriveConfigBackup(
                        clientId = "imported-client",
                        refreshToken = "imported-refresh-token"
                    )
                ),
                app.strings
            )
            assertTrue("the import plan must restore OneDrive", switchPlan.restoresOneDrive)
            assertFalse("the import plan must not switch the Zotero account", switchPlan.switchesZoteroAccount)
            val applyResult = CompletableDeferred<Result<String>>()
            applyJob = launch(Dispatchers.Default) {
                applyResult.complete(viewModel.applyConfigBackup(switchPlan, confirmedAccountSwitch = false))
            }
            assertTrue(
                "the import must reach the restored-session handoff",
                auth.adoptEntered.await(5, TimeUnit.SECONDS)
            )
            assertTrue(
                "the import must hold the exclusive maintenance lease",
                viewModel.debugMaintenanceExclusiveHeld()
            )
            assertEquals(
                "the import must release the shared transfer's lease",
                0,
                viewModel.debugMaintenanceSharedCount()
            )
            assertNull(
                "maintenance must clear the cancelled transfer from the queue",
                viewModel.debugTransferItemStateName(slowKey)
            )
            assertTrue(
                "maintenance must cancel the active shared transfer's resolver",
                files.cancelled
            )
            assertEquals(
                "the cancelled transfer must no longer be active",
                0,
                viewModel.debugTransferActiveCount()
            )
            assertTrue(
                "maintenance must advance the transfer maintenance epoch",
                viewModel.debugTransferMaintenanceEpoch() >= epochBefore + 1L
            )
            val blockedShared = viewModel.debugTryAcquireSharedLease()
            blockedShared?.close()
            assertNull("the maintenance lease must refuse shared admission", blockedShared)
            val blockedExclusive = viewModel.debugTryAcquireExclusiveLease()
            blockedExclusive?.close()
            assertNull("the maintenance lease must refuse a second exclusive lease", blockedExclusive)

            auth.releaseAdopt.countDown()
            val applied = withTimeout(15_000L) { applyResult.await() }
            assertTrue("apply failed: ${applied.exceptionOrNull()}", applied.isSuccess)
            assertFalse(
                "the maintenance lease must be released once the import finishes",
                viewModel.debugMaintenanceExclusiveHeld()
            )
            assertEquals(
                "no shared lease may remain once the import finishes",
                0,
                viewModel.debugMaintenanceSharedCount()
            )
            viewModel.debugTryAcquireSharedLease()?.close()
            viewModel.debugTryAcquireExclusiveLease()?.close()
        } finally {
            finishBackup.complete(Unit)
            auth.releaseAdopt.countDown()
            runCatching { external?.close() }
            openJob?.cancel()
            applyJob?.cancel()
            // The adopted-session restore writes preferences synchronously and ignores
            // cancellation, so let both jobs settle before restoring the container snapshot.
            withTimeoutOrNull(5_000L) {
                applyJob?.join()
                openJob?.join()
            }
            viewModel.viewModelScope.cancel()
            testScope.cancel()
            restorePrefs(before)
            prefs.oneDriveClientId = savedClientId
            prefs.oneDriveRefreshToken = savedRefreshToken
            cleanupArmed = false
            db.close()
        }
    }
}
