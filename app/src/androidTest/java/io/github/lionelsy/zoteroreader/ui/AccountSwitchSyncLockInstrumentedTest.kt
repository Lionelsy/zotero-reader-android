package io.github.lionelsy.zoteroreader.ui

import androidx.lifecycle.viewModelScope
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import io.github.lionelsy.zoteroreader.ZoteroOdApplication
import io.github.lionelsy.zoteroreader.data.backup.ConfigBackupManager
import io.github.lionelsy.zoteroreader.data.backup.ConfigBackupPayload
import io.github.lionelsy.zoteroreader.data.backup.ZoteroConfigBackup
import io.github.lionelsy.zoteroreader.data.db.ItemEntity
import io.github.lionelsy.zoteroreader.data.prefs.AppPreferences
import io.github.lionelsy.zoteroreader.domain.AppDependencies
import io.github.lionelsy.zoteroreader.domain.OneDriveAuthService
import io.github.lionelsy.zoteroreader.domain.ZoteroSyncService
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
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

    private class Dependencies(
        private val app: ZoteroOdApplication,
        override val zoteroSync: ZoteroSyncService,
        override val oneDriveAuth: OneDriveAuthService,
        override val prefs: AppPreferences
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
        prefs.zoteroApiKey = "OLD_ACCOUNT_KEY"
        prefs.zoteroUserId = "111"
        prefs.zoteroUsername = "old-user"
        prefs.zoteroReadOnlyVerified = false
        prefs.lastSyncFailureWasFullRefetch = true
        prefs.oneDriveSignInAttemptAt = 0L
        dao.upsertItems(
            listOf(
                ItemEntity(
                    key = itemKey,
                    itemType = "journalArticle",
                    title = "Old account paper"
                )
            )
        )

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
        val viewModel = MainViewModel(
            Dependencies(app, sync, NoSessionAuthService(app.oneDriveAuth), prefs),
            app
        )
        val result = CompletableDeferred<Result<String>>()
        val job = launch(Dispatchers.Default) {
            result.complete(viewModel.applyConfigBackup(plan, confirmedAccountSwitch = true))
        }
        try {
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
        } finally {
            sync.releaseLock.countDown()
            job.cancel()
            viewModel.viewModelScope.cancel()
            prefs.zoteroApiKey = savedApiKey
            prefs.zoteroUserId = savedUserId
            prefs.zoteroUsername = savedUsername
            prefs.zoteroReadOnlyVerified = savedReadOnly
            prefs.lastSyncFailureWasFullRefetch = savedFailureFlag
            prefs.oneDriveSignInAttemptAt = savedSignInAttemptAt
            dao.clearAllLibraryData()
        }
    }
}
