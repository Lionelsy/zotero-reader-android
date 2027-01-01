package io.github.lionelsy.zoteroreader.ui

import io.github.lionelsy.zoteroreader.R
import io.github.lionelsy.zoteroreader.data.backup.ConfigBackupCaptureIncompleteException
import io.github.lionelsy.zoteroreader.data.backup.ConfigBackupException
import io.github.lionelsy.zoteroreader.data.backup.ConfigBackupImportEffects
import io.github.lionelsy.zoteroreader.data.backup.ConfigBackupImportOutcome
import io.github.lionelsy.zoteroreader.data.backup.ConfigBackupImportPlan
import io.github.lionelsy.zoteroreader.data.backup.ConfigBackupImportStep
import io.github.lionelsy.zoteroreader.data.backup.ConfigBackupManager
import io.github.lionelsy.zoteroreader.data.backup.ConfigBackupPayload
import io.github.lionelsy.zoteroreader.data.backup.ReadingProgressConfigBackup
import io.github.lionelsy.zoteroreader.data.backup.ReadingProgressRestore
import io.github.lionelsy.zoteroreader.data.prefs.AppPreferences
import io.github.lionelsy.zoteroreader.data.zotero.cleanupStepLabel
import io.github.lionelsy.zoteroreader.domain.AccountSwitchCleanupReport
import io.github.lionelsy.zoteroreader.domain.AppStrings
import io.github.lionelsy.zoteroreader.domain.CleanupStepOutcome
import io.github.lionelsy.zoteroreader.domain.OneDriveAuthService
import io.github.lionelsy.zoteroreader.domain.PdfCacheClearReport
import io.github.lionelsy.zoteroreader.domain.runCleanupStep
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

/**
 * Why a backup import cannot start right now, or null. Both steps ask, so a confirmation is never
 * requested for an import that is then refused. A pending Key confirmation names the account it
 * would replace: an import must not change the configured account under that dialog.
 *
 * A sign-in whose authorize intent is still being built off the main thread counts as pending: it
 * is rewriting the client id and PKCE secrets and will hand the browser intent to the UI next.
 *
 * The trailing `credentialsPersistable` predicate is evaluated lazily, at most once and only when
 * no earlier blocker matched, so it must be lock-free and do no storage IO (production passes
 * `prefs.canPersistCredentials`). Its default keeps existing six-argument callers compatible; the
 * production ViewModel always passes the real predicate.
 */
internal object ConfigImportGate {
    fun blockReason(
        isClearing: Boolean,
        syncRunning: Boolean,
        keyValidation: ZoteroKeyValidationUiState,
        oneDriveSignInPending: Boolean,
        strings: AppStrings,
        oneDriveSignInBuilding: Boolean = false,
        credentialsPersistable: () -> Boolean = { true }
    ): String? = when {
        isClearing -> strings[R.string.viewmodel_clearing_in_progress]
        syncRunning -> strings[R.string.viewmodel_config_import_blocked_sync]
        // A confirmed switch says so; it is not a Key verification the user started.
        keyValidation is ZoteroKeyValidationUiState.Validating && keyValidation.accountSwitch ->
            strings[R.string.viewmodel_config_import_blocked_account_switch]
        keyValidation is ZoteroKeyValidationUiState.Validating ->
            strings[R.string.viewmodel_config_import_blocked_key_validation]
        keyValidation is ZoteroKeyValidationUiState.AwaitingAccountSwitchConfirmation ->
            strings[R.string.viewmodel_config_import_blocked_pending_switch]
        oneDriveSignInPending || oneDriveSignInBuilding ->
            strings[R.string.viewmodel_config_import_blocked_sign_in]
        !credentialsPersistable() ->
            strings[R.string.viewmodel_config_import_blocked_secure_storage]
        else -> null
    }

    fun blockReason(
        isClearing: Boolean,
        syncRunning: Boolean,
        keyValidation: ZoteroKeyValidationUiState,
        oneDriveSignInPending: Boolean,
        strings: AppStrings,
        oneDriveSignInBuilding: Boolean,
        credentialsPersistable: () -> Boolean,
        clearAllNoteUnresolved: Boolean
    ): String? {
        if (isClearing) return strings[R.string.viewmodel_clearing_in_progress]
        if (clearAllNoteUnresolved) return strings[R.string.viewmodel_clear_note_remains]
        return blockReason(
            isClearing = false,
            syncRunning = syncRunning,
            keyValidation = keyValidation,
            oneDriveSignInPending = oneDriveSignInPending,
            strings = strings,
            oneDriveSignInBuilding = oneDriveSignInBuilding,
            credentialsPersistable = credentialsPersistable
        )
    }
}

internal object ConfigExportGate {
    fun blockReason(isClearing: Boolean, maintenanceBusy: Boolean, strings: AppStrings): String? = when {
        isClearing -> strings[R.string.viewmodel_clearing_in_progress]
        maintenanceBusy -> strings[R.string.viewmodel_maintenance_in_progress]
        else -> null
    }
}

/**
 * The ViewModel's side of a configuration backup import, separated from Android and the ViewModel
 * so the wiring can be driven on the JVM:
 *
 * - [inspect] only decrypts and plans; it clears, signs out, resets, restores and writes nothing;
 * - [apply] hands the whole plan and the consent flag to [ConfigBackupImportStep]. The restored
 *   OneDrive session is adopted only through [OneDriveAuthService.adoptRestoredSession], in the
 *   same call that writes the configuration. The restored reading progress receives the payload's
 *   progress section and the backup's own account ID, and publishes the merged group state to the
 *   caller's flows.
 */
internal class ConfigBackupImportFlow(
    private val currentUserId: () -> String?,
    private val currentUsername: () -> String?,
    private val prefs: AppPreferences,
    private val oneDriveAuth: OneDriveAuthService,
    private val readingProgressRestore: ReadingProgressRestore,
    private val onGroupsApplied: (collapsed: Set<String>, pinned: Set<String>) -> Unit,
    private val signOutOneDrive: suspend () -> Unit,
    private val clearPreviousAccountData: suspend () -> Unit,
    private val strings: AppStrings
) {
    suspend fun inspect(bytes: ByteArray, passphrase: CharArray): ConfigBackupImportPlan =
        ConfigBackupManager.planImport(
            currentUserId = currentUserId(),
            currentUsername = currentUsername(),
            payload = ConfigBackupManager.decode(bytes, passphrase, strings),
            strings = strings
        )

    suspend fun apply(
        plan: ConfigBackupImportPlan,
        confirmedAccountSwitch: Boolean
    ): ConfigBackupImportOutcome {
        val step = ConfigBackupImportStep(
            currentUserId = currentUserId,
            currentUsername = currentUsername,
            effects = ConfigBackupImportEffects(
                clearPreviousAccountData = clearPreviousAccountData,
                signOutOneDrive = signOutOneDrive,
                writeConfiguration = {
                    ConfigBackupManager.apply(prefs, plan.payload, strings)
                },
                adoptRestoredOneDriveSession = { write ->
                    oneDriveAuth.adoptRestoredSession(write)
                },
                restoreReadingProgress = {
                    readingProgressRestore.restore(
                        progress = plan.payload.progress,
                        backupUserId = plan.payload.zotero?.userId
                    ) { collapsed, pinned ->
                        // The preferences are already written; the sidebar must show the union.
                        onGroupsApplied(collapsed, pinned)
                    }
                },
                recordPendingImportRollbackWipe = {
                    if (prefs.hasParkedOneDriveSessionWrites) {
                        // Only the session removals parked by this import's sign-out remain: replaying
                        // them removes the old session for good, so a successful drain can withdraw
                        // the marker and reopen the store for a later import. Bookkeeping removals
                        // (the sign-in attempt timestamp, PKCE state) cannot bring the session back
                        // and must not trigger destroying the container.
                        prefs.recordPendingImportRollbackWipe(armAutoClear = true)
                    } else {
                        true
                    }
                }
            ),
            strings = strings,
            canPersist = { prefs.canPersistCredentials },
            allCredentialWritesPersisted = { prefs.allCredentialWritesPersisted }
        )
        return step.apply(plan, confirmedAccountSwitch)
    }
}

/**
 * Drops the previous account's local data for a confirmed import: the pointers and reader session
 * first, on the main dispatcher the reader coordinator is documented for, then the library rows;
 * staged imported progress belongs to the library that just went and is discarded after it. The
 * sync watermarks, parse-failure counts and the PDF cache follow.
 */
internal suspend fun dropPreviousAccountLocalDataForImport(
    mainDispatcher: CoroutineDispatcher, resetSelectionAndReaderSession: () -> Unit, clearLibraryRows: suspend () -> Unit,
    discardStagedProgress: () -> CleanupStepOutcome, clearParseFailureCounts: () -> Unit,
    clearPendingFullRefetch: () -> Unit, clearPdfCache: suspend () -> PdfCacheClearReport
): AccountSwitchCleanupReport {
    withContext(mainDispatcher) { resetSelectionAndReaderSession() }
    clearLibraryRows()
    val staged = runCleanupStep { discardStagedProgress() }
    clearParseFailureCounts(); clearPendingFullRefetch()
    val pdf = runCleanupStep { clearPdfCache().toCleanupStepOutcome() }
    return AccountSwitchCleanupReport(libraryRows = CleanupStepOutcome.Completed, pdfCache = pdf, stagedProgress = staged)
}
internal fun importCleanupIncompleteMessage(report: AccountSwitchCleanupReport, strings: AppStrings): String =
    strings.format(R.string.settings_backup_import_cleanup_incomplete,
        report.failedSteps().joinToString(strings[R.string.viewmodel_clear_problem_separator]) { cleanupStepLabel(it, strings) })

/**
 * One backup export, with the three steps injected so a JVM test can observe what reaches the
 * backup and what happens when the progress read fails:
 *
 * - the progress read only happens when the export asked for it;
 * - it runs on [ioDispatcher], off the main thread, because a large library means thousands of rows;
 * - a failed read is wrapped in [ConfigBackupException] with the user-facing message and fails the
 *   whole export, so neither the payload capture nor the encryption runs and no file is written
 *   without the progress the user asked for.
 */
internal class ConfigBackupExport(
    private val capture: (ReadingProgressConfigBackup?) -> ConfigBackupPayload,
    private val encode: (ConfigBackupPayload) -> ByteArray,
    private val readProgress: suspend () -> ReadingProgressConfigBackup,
    private val strings: AppStrings,
    private val ioDispatcher: CoroutineDispatcher = Dispatchers.IO,
    private val workDispatcher: CoroutineDispatcher = Dispatchers.Default
) {
    suspend fun export(includeReadingProgress: Boolean): Result<ByteArray> =
        withContext(workDispatcher) {
            runCatching {
                val progress = if (includeReadingProgress) captureReadingProgress() else null
                val payload = try {
                    capture(progress)
                } catch (e: ConfigBackupCaptureIncompleteException) {
                    throw ConfigBackupException(
                        strings[R.string.settings_backup_credentials_incomplete],
                        e
                    )
                }
                encode(payload)
            }
        }

    private suspend fun captureReadingProgress(): ReadingProgressConfigBackup =
        withContext(ioDispatcher) {
            try {
                readProgress()
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                throw ConfigBackupException(
                    strings[R.string.settings_backup_progress_read_failed],
                    e
                )
            }
        }
}
