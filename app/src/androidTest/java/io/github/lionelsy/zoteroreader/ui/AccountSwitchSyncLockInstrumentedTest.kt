package io.github.lionelsy.zoteroreader.ui

import androidx.lifecycle.viewModelScope
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import io.github.lionelsy.zoteroreader.ZoteroOdApplication
import io.github.lionelsy.zoteroreader.data.backup.ConfigBackupManager
import io.github.lionelsy.zoteroreader.data.backup.ConfigBackupPayload
import io.github.lionelsy.zoteroreader.data.backup.ZoteroConfigBackup
import io.github.lionelsy.zoteroreader.data.db.AttachmentEntity
import io.github.lionelsy.zoteroreader.data.db.ItemEntity
import io.github.lionelsy.zoteroreader.data.prefs.AppPreferences
import io.github.lionelsy.zoteroreader.domain.AppDependencies
import io.github.lionelsy.zoteroreader.domain.DownloadState
import io.github.lionelsy.zoteroreader.domain.OneDriveAuthService
import io.github.lionelsy.zoteroreader.domain.OneDriveFileService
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
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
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
 * A confirmed account-switching backup import must hold the sync repository's mutex for its
 * whole local-library wipe: a sync already in flight finishes first and no sync can start while
 * the rows are being dropped.
 */
@RunWith(AndroidJUnit4::class)
class AccountSwitchSyncLockInstrumentedTest {

    private val app: ZoteroOdApplication =
        ApplicationProvider.getApplicationContext<ZoteroOdApplication>()

    private class GatedSyncService(delegate: ZoteroSyncService) : ZoteroSyncService by delegate {
        val lockEntered = CountDownLatch(1)
        val releaseLock = CountDownLatch(1)

        @Volatile
        var lockCalls = 0
            private set

        override suspend fun <T> withSyncLock(block: suspend () -> T): T {
            lockCalls++
            lockEntered.countDown()
            check(releaseLock.await(5, TimeUnit.SECONDS)) { "the test never released the sync lock" }
            return block()
        }
    }

    private class NoSessionAuthService(delegate: OneDriveAuthService) :
        OneDriveAuthService by delegate {
        override fun hasActiveOAuthSession(): Boolean = false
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

    private class Dependencies(
        private val app: ZoteroOdApplication,
        override val zoteroSync: ZoteroSyncService,
        override val oneDriveAuth: OneDriveAuthService,
        override val prefs: AppPreferences,
        override val oneDriveFiles: OneDriveFileService
    ) : AppDependencies by app

    @Test
    fun aConfirmedAccountSwitchWipesTheLibraryInsideTheSyncLock() = runBlocking {
        val dao = app.database.libraryDao()
        // A dedicated preferences instance with its own persistent container, not the process-wide
        // app.prefs: in the same instrumentation process SecretStoreInstrumentedTest may already
        // have parked app.prefs in memory-only fallback, where a real import is correctly blocked
        // and this sync-lock test would fail for a reason unrelated to the lock. If Android Keystore
        // fails to initialise on the device, that is a real device fault and the "apply failed"
        // diagnostic below keeps the exception.
        val prefs = AppPreferences(
            ApplicationProvider.getApplicationContext<ZoteroOdApplication>(),
            app.strings
        )
        val itemKey = "ACCSWITCH_ITEM"
        val savedApiKey = prefs.zoteroApiKey
        val savedUserId = prefs.zoteroUserId
        val savedUsername = prefs.zoteroUsername
        val savedReadOnly = prefs.zoteroReadOnlyVerified
        val savedFailureFlag = prefs.lastSyncFailureWasFullRefetch
        val savedSignInAttemptAt = prefs.oneDriveSignInAttemptAt
        val savedRefreshToken = prefs.oneDriveRefreshToken
        prefs.zoteroApiKey = "OLD_ACCOUNT_KEY"
        prefs.zoteroUserId = "111"
        prefs.zoteroUsername = "old-user"
        prefs.zoteroReadOnlyVerified = false
        prefs.lastSyncFailureWasFullRefetch = true
        prefs.oneDriveSignInAttemptAt = 0L
        // A usable OneDrive source so opening the slow attachment is not refused as unconfigured.
        prefs.oneDriveRefreshToken = "refresh-token-of-the-test"
        val item = ItemEntity(
            key = itemKey,
            itemType = "journalArticle",
            title = "Old account paper"
        )
        val slowAttachmentKey = "ACCSWITCH_ATT"
        val slowAttachment = AttachmentEntity(
            key = slowAttachmentKey,
            parentItemKey = itemKey,
            filename = "Slow.pdf",
            contentType = "application/pdf",
            lastReadPage = 0,
            totalPages = 1
        )
        dao.upsertItems(listOf(item))
        dao.upsertAttachments(listOf(slowAttachment))

        val plan = ConfigBackupManager.planImport(
            currentUserId = prefs.zoteroUserId,
            currentUsername = prefs.zoteroUsername,
            payload = ConfigBackupPayload(
                zotero = ZoteroConfigBackup(
                    apiKey = "NEW_ACCOUNT_KEY",
                    userId = "222",
                    username = "new-user"
                )
            ),
            strings = app.strings
        )
        assertTrue("the import plan must describe an account switch", plan.switchesZoteroAccount)

        val sync = GatedSyncService(app.zoteroSync)
        val files = BlockingFileService()
        val testScope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        val services = MainViewModel.isolatedRuntimeServicesForTests(files, testScope)
        val viewModel = MainViewModel(
            Dependencies(app, sync, NoSessionAuthService(app.oneDriveAuth), prefs, files),
            app,
            runtimeServices = services
        )
        val result = CompletableDeferred<Result<String>>()
        var openJob: Job? = null
        var job: Job? = null
        try {
            // An active shared transfer must be running before the account switch takes the lock.
            viewModel.selectItem(itemKey)
            openJob = launch(Dispatchers.Default) {
                viewModel.openAttachmentInReader(item, slowAttachment, listOf(slowAttachment))
            }
            val reachedRunning = try {
                withTimeout(5_000L) {
                    while (viewModel.debugTransferItemStateName(slowAttachmentKey) != "RUNNING") {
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

            job = launch(Dispatchers.Default) {
                result.complete(viewModel.applyConfigBackup(plan, confirmedAccountSwitch = true))
            }
            assertTrue(
                "the account switch must take the sync repository's lock",
                sync.lockEntered.await(5, TimeUnit.SECONDS)
            )
            assertEquals("one lock acquisition", 1, sync.lockCalls)
            assertFalse("the import must wait for the lock before it can finish", result.isCompleted)
            assertEquals(
                "the library rows must not be wiped before the lock is acquired",
                1,
                dao.getItemsByKeys(listOf(itemKey)).size
            )
            assertEquals(
                "the old account must stay configured while the lock is held",
                "111",
                prefs.zoteroUserId
            )

            // The maintenance window is open: the shared transfer was cancelled and cleared from
            // the queue, and the exclusive lease refuses every other admission.
            assertNull(
                "maintenance must clear the cancelled transfer from the queue",
                viewModel.debugTransferItemStateName(slowAttachmentKey)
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
            assertEquals(
                "maintenance must release the shared transfer's lease",
                0,
                viewModel.debugMaintenanceSharedCount()
            )
            assertTrue(
                "maintenance must advance the transfer maintenance epoch",
                viewModel.debugTransferMaintenanceEpoch() >= epochBefore + 1L
            )
            assertTrue(
                "the account switch must hold the exclusive maintenance lease",
                viewModel.debugMaintenanceExclusiveHeld()
            )
            val blockedShared = viewModel.debugTryAcquireSharedLease()
            blockedShared?.close()
            assertNull("the maintenance lease must refuse shared admission", blockedShared)
            val blockedExclusive = viewModel.debugTryAcquireExclusiveLease()
            blockedExclusive?.close()
            assertNull("the maintenance lease must refuse a second exclusive lease", blockedExclusive)

            sync.releaseLock.countDown()
            val applied = withTimeout(15_000L) { result.await() }
            assertTrue("apply failed: ${applied.exceptionOrNull()}", applied.isSuccess)
            assertTrue(
                "the library must be wiped once the lock is released",
                dao.getItemsByKeys(listOf(itemKey)).isEmpty()
            )
            assertEquals("the backup's account is configured", "222", prefs.zoteroUserId)
            assertFalse(
                "the pending full-refetch record is cleared with the sync state",
                prefs.lastSyncFailureWasFullRefetch
            )
            assertEquals("the lock is acquired exactly once", 1, sync.lockCalls)
            assertFalse(
                "the maintenance lease must be released once the import finishes",
                viewModel.debugMaintenanceExclusiveHeld()
            )
            assertEquals(
                "no shared lease may remain once the import finishes",
                0,
                viewModel.debugMaintenanceSharedCount()
            )
            val regained = viewModel.debugTryAcquireExclusiveLease()
            regained?.close()
            assertTrue(
                "the exclusive maintenance lease must be grantable again after the import",
                regained != null
            )
        } finally {
            sync.releaseLock.countDown()
            openJob?.cancel()
            job?.cancel()
            viewModel.viewModelScope.cancel()
            testScope.cancel()
            prefs.zoteroApiKey = savedApiKey
            prefs.zoteroUserId = savedUserId
            prefs.zoteroUsername = savedUsername
            prefs.zoteroReadOnlyVerified = savedReadOnly
            prefs.lastSyncFailureWasFullRefetch = savedFailureFlag
            prefs.oneDriveSignInAttemptAt = savedSignInAttemptAt
            prefs.oneDriveRefreshToken = savedRefreshToken
            dao.clearAllLibraryData()
        }
    }
}
