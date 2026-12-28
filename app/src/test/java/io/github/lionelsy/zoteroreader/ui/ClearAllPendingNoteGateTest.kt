package io.github.lionelsy.zoteroreader.ui

import io.github.lionelsy.zoteroreader.EnglishTestStrings
import io.github.lionelsy.zoteroreader.R
import io.github.lionelsy.zoteroreader.ResourceFileAppStrings
import io.github.lionelsy.zoteroreader.data.db.SyncStateEntity
import io.github.lionelsy.zoteroreader.data.prefs.AppPreferences
import io.github.lionelsy.zoteroreader.domain.AppStrings
import io.github.lionelsy.zoteroreader.domain.ZoteroKeyInfo
import io.github.lionelsy.zoteroreader.sync.ClearAllDataController
import io.github.lionelsy.zoteroreader.sync.ClearAllPendingMarker
import io.github.lionelsy.zoteroreader.sync.ClearAllWipeOutcome
import io.github.lionelsy.zoteroreader.sync.MaintenanceGate
import io.github.lionelsy.zoteroreader.sync.SyncController
import io.github.lionelsy.zoteroreader.sync.transfer.AutoSyncCoordinator
import io.github.lionelsy.zoteroreader.sync.transfer.AutoSyncDecision
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * JVM behaviour tests for the gates that stay shut while a clear-all note is still owed (H2-04):
 * the write-operation gate, the configuration-import gate, and the auto-sync coordinator fed by the
 * real controller's `blocksNewWork`.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class ClearAllPendingNoteGateTest {

    private val strings = ResourceFileAppStrings()
    private val english = EnglishTestStrings()

    private class TestMarker(
        var flag: Boolean = false,
        var writable: Boolean = true
    ) : ClearAllPendingMarker {
        val writes = mutableListOf<String>()

        override val isSet: Boolean get() = flag

        override fun mark(): Boolean {
            writes += "mark"
            if (!writable) return false
            flag = true
            return true
        }

        override fun clear(): Boolean {
            writes += "clear"
            if (!writable) return false
            flag = false
            return true
        }
    }

    private fun configImportBlockReason(
        localized: AppStrings,
        isClearing: Boolean = false,
        syncRunning: Boolean = false,
        keyValidation: ZoteroKeyValidationUiState = ZoteroKeyValidationUiState.Idle,
        oneDriveSignInPending: Boolean = false,
        oneDriveSignInBuilding: Boolean = false,
        credentialsPersistable: () -> Boolean = { true },
        clearAllNoteUnresolved: Boolean
    ): String? = ConfigImportGate.blockReason(
        isClearing = isClearing,
        syncRunning = syncRunning,
        keyValidation = keyValidation,
        oneDriveSignInPending = oneDriveSignInPending,
        strings = localized,
        oneDriveSignInBuilding = oneDriveSignInBuilding,
        credentialsPersistable = credentialsPersistable,
        clearAllNoteUnresolved = clearAllNoteUnresolved
    )

    private fun keyValidationStates(): List<ZoteroKeyValidationUiState> = listOf(
        ZoteroKeyValidationUiState.Idle,
        ZoteroKeyValidationUiState.Validating("Verifying"),
        ZoteroKeyValidationUiState.Validating("Switching", accountSwitch = true),
        ZoteroKeyValidationUiState.AwaitingAccountSwitchConfirmation(
            keyInfo = ZoteroKeyInfo(
                userId = "222",
                username = "bob",
                key = "KEY_222",
                canReadLibrary = true
            ),
            currentUserId = "111",
            currentUsername = "alice"
        ),
        ZoteroKeyValidationUiState.Success(
            userId = "111",
            username = "alice",
            canReadLibrary = true,
            canReadNotes = true,
            hasWriteAccess = false,
            readOnlyVerified = true
        ),
        ZoteroKeyValidationUiState.Error("bad")
    )

    @Test
    fun writeGate_rejectsUnresolvedNoteWithTheNoteWarning_andKeepsOldDefaults() {
        for (localized in listOf<AppStrings>(strings, english)) {
            assertEquals(
                localized[R.string.viewmodel_clear_note_remains],
                WriteOperationGate.blockReason(
                    isClearing = false,
                    configBackupBusy = false,
                    strings = localized,
                    clearAllNoteUnresolved = true
                )
            )
            assertNull(
                WriteOperationGate.blockReason(
                    isClearing = false,
                    configBackupBusy = false,
                    strings = localized
                )
            )
        }
    }

    @Test
    fun writeGate_priority_clearingThenNoteThenConfigBackup() {
        for (localized in listOf<AppStrings>(strings, english)) {
            assertEquals(
                localized[R.string.viewmodel_clearing_in_progress],
                WriteOperationGate.blockReason(
                    isClearing = true,
                    configBackupBusy = true,
                    strings = localized,
                    clearAllNoteUnresolved = true
                )
            )
            assertEquals(
                localized[R.string.viewmodel_clear_note_remains],
                WriteOperationGate.blockReason(
                    isClearing = false,
                    configBackupBusy = true,
                    strings = localized,
                    clearAllNoteUnresolved = true
                )
            )
            assertEquals(
                localized[R.string.viewmodel_config_backup_in_progress],
                WriteOperationGate.blockReason(
                    isClearing = false,
                    configBackupBusy = true,
                    strings = localized,
                    clearAllNoteUnresolved = false
                )
            )
            assertNull(
                WriteOperationGate.blockReason(
                    isClearing = false,
                    configBackupBusy = false,
                    strings = localized,
                    clearAllNoteUnresolved = false
                )
            )
        }
    }

    @Test
    fun configImportGate_rejectsUnresolvedNoteInBothLanguages_andSevenArgUnchanged() {
        for (localized in listOf<AppStrings>(strings, english)) {
            assertEquals(
                localized[R.string.viewmodel_clear_note_remains],
                configImportBlockReason(localized, clearAllNoteUnresolved = true)
            )
            assertNull(
                configImportBlockReason(localized, clearAllNoteUnresolved = false)
            )
            assertNull(
                ConfigImportGate.blockReason(
                    isClearing = false,
                    syncRunning = false,
                    keyValidation = ZoteroKeyValidationUiState.Idle,
                    oneDriveSignInPending = false,
                    strings = localized
                )
            )
        }
    }

    @Test
    fun configImportGate_noteOutranksSyncKeySignInStorage_butClearingOutranksNote() {
        for (localized in listOf<AppStrings>(strings, english)) {
            val note = localized[R.string.viewmodel_clear_note_remains]

            assertEquals(
                localized[R.string.viewmodel_clearing_in_progress],
                configImportBlockReason(
                    localized,
                    isClearing = true,
                    clearAllNoteUnresolved = true
                )
            )
            assertEquals(
                note,
                configImportBlockReason(
                    localized,
                    syncRunning = true,
                    clearAllNoteUnresolved = true
                )
            )
            for (keyState in keyValidationStates()) {
                assertEquals(
                    note,
                    configImportBlockReason(
                        localized,
                        keyValidation = keyState,
                        clearAllNoteUnresolved = true
                    )
                )
            }
            assertEquals(
                note,
                configImportBlockReason(
                    localized,
                    oneDriveSignInPending = true,
                    clearAllNoteUnresolved = true
                )
            )
            assertEquals(
                note,
                configImportBlockReason(
                    localized,
                    oneDriveSignInBuilding = true,
                    clearAllNoteUnresolved = true
                )
            )

            var evaluations = 0
            assertEquals(
                note,
                configImportBlockReason(
                    localized,
                    clearAllNoteUnresolved = true,
                    credentialsPersistable = {
                        evaluations++
                        throw AssertionError("must not be evaluated")
                    }
                )
            )
            assertEquals(0, evaluations)

            assertEquals(
                localized[R.string.viewmodel_config_import_blocked_sync],
                configImportBlockReason(
                    localized,
                    syncRunning = true,
                    clearAllNoteUnresolved = false
                )
            )
            assertEquals(
                note,
                configImportBlockReason(localized, clearAllNoteUnresolved = true)
            )
        }
    }

    @Test
    fun autoSync_skipsWithoutAttemptWhileNoteUnresolved_andRunsOnceResolved() = runTest {
        val hour = 3_600_000L
        val now = { 1_000L * 3_600_000L }

        val markerA = TestMarker(flag = true)
        val controllerA = ClearAllDataController(
            scope = backgroundScope,
            pending = markerA,
            wipe = { ClearAllWipeOutcome() },
            acquireStartLease = { null }
        )
        assertFalse(controllerA.isRunning.value)
        assertTrue(controllerA.pendingNoteUnresolved.value)
        assertTrue(controllerA.blocksNewWork)

        val prefs = AppPreferences.createForTesting(strings = strings).apply {
            autoSyncEnabled = true
            zoteroApiKey = "KEY"
        }
        val gate = MaintenanceGate()
        val calls = mutableListOf<Boolean>()
        val completion = CompletableDeferred<Result<Unit>>()
        val syncController = SyncController(
            syncLibrary = { forceFull ->
                calls += forceFull
                completion.await()
            },
            scope = backgroundScope,
            maintenanceGate = gate
        )
        val loadSyncState: suspend () -> SyncStateEntity? = {
            SyncStateEntity(libraryVersion = 5L, lastSyncTimestamp = 994L * hour)
        }
        val whileUnresolved = AutoSyncCoordinator(
            scope = backgroundScope,
            prefs = prefs,
            syncController = syncController,
            maintenanceGate = gate,
            clearAllRunning = { controllerA.blocksNewWork },
            loadSyncState = loadSyncState,
            now = now,
            ioDispatcher = StandardTestDispatcher(testScheduler)
        )

        assertEquals(AutoSyncDecision.SKIP_MAINTENANCE, whileUnresolved.evaluateAndStart())
        assertTrue(calls.isEmpty())
        assertEquals(0L, prefs.autoSyncLastAttemptAt)

        val controllerB = ClearAllDataController(
            scope = backgroundScope,
            pending = TestMarker(flag = false),
            wipe = { ClearAllWipeOutcome() }
        )
        assertFalse(controllerB.isRunning.value)
        assertFalse(controllerB.pendingNoteUnresolved.value)
        assertFalse(controllerB.blocksNewWork)
        val afterResolved = AutoSyncCoordinator(
            scope = backgroundScope,
            prefs = prefs,
            syncController = syncController,
            maintenanceGate = gate,
            clearAllRunning = { controllerB.blocksNewWork },
            loadSyncState = loadSyncState,
            now = now,
            ioDispatcher = StandardTestDispatcher(testScheduler)
        )

        assertEquals(AutoSyncDecision.RUN, afterResolved.evaluateAndStart())
        runCurrent()
        assertEquals(listOf(false), calls)
        completion.complete(Result.success(Unit))
        runCurrent()
    }
}
