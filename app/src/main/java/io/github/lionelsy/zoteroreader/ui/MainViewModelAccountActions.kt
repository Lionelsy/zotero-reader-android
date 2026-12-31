package io.github.lionelsy.zoteroreader.ui

import android.content.ContentResolver
import android.content.Intent
import android.net.Uri
import io.github.lionelsy.zoteroreader.R
import io.github.lionelsy.zoteroreader.data.backup.ConfigBackupException
import io.github.lionelsy.zoteroreader.data.backup.ConfigBackupImportOutcome
import io.github.lionelsy.zoteroreader.data.backup.ConfigBackupImportPlan
import io.github.lionelsy.zoteroreader.data.backup.ConfigBackupManager
import io.github.lionelsy.zoteroreader.data.backup.ReadingProgressAttachment
import io.github.lionelsy.zoteroreader.data.backup.ReadingProgressGroups
import io.github.lionelsy.zoteroreader.data.backup.ReadingProgressItem
import io.github.lionelsy.zoteroreader.data.backup.ReadingProgressRestore
import io.github.lionelsy.zoteroreader.data.backup.ReadingProgressStore
import io.github.lionelsy.zoteroreader.data.db.LibraryDao
import io.github.lionelsy.zoteroreader.data.db.ReadingProgressAttachmentRow
import io.github.lionelsy.zoteroreader.data.db.ReadingProgressItemRow
import io.github.lionelsy.zoteroreader.data.db.SyncStateEntity
import io.github.lionelsy.zoteroreader.data.onedrive.LocalMirrorProbeGate
import io.github.lionelsy.zoteroreader.data.onedrive.LocalMirrorStatus
import io.github.lionelsy.zoteroreader.data.onedrive.LocalMirrorUpdateRunner
import io.github.lionelsy.zoteroreader.data.onedrive.LocalMirrorUpdateSnackbar
import io.github.lionelsy.zoteroreader.data.prefs.AppPreferences
import io.github.lionelsy.zoteroreader.data.prefs.AppSettingsSnapshot
import io.github.lionelsy.zoteroreader.data.zotero.ZoteroAccountSwitchCopy
import io.github.lionelsy.zoteroreader.domain.AccountSwitchCleanupReport
import io.github.lionelsy.zoteroreader.domain.AppStrings
import io.github.lionelsy.zoteroreader.domain.OneDriveAuthService
import io.github.lionelsy.zoteroreader.domain.OneDriveClientIdUpdate
import io.github.lionelsy.zoteroreader.domain.PdfCacheService
import io.github.lionelsy.zoteroreader.domain.SyncProgress
import io.github.lionelsy.zoteroreader.domain.ZoteroKeyInfo
import io.github.lionelsy.zoteroreader.domain.ZoteroSyncService
import io.github.lionelsy.zoteroreader.sync.ClearAllDataOwner
import io.github.lionelsy.zoteroreader.sync.MaintenanceGate
import io.github.lionelsy.zoteroreader.sync.SyncController
import io.github.lionelsy.zoteroreader.sync.SyncStartResult
import io.github.lionelsy.zoteroreader.sync.SyncTrigger
import io.github.lionelsy.zoteroreader.sync.releasePersistedSafGrant
import io.github.lionelsy.zoteroreader.sync.transfer.PdfTransferCoordinator
import io.github.lionelsy.zoteroreader.sync.transfer.TransferMaintenanceReason
import io.github.lionelsy.zoteroreader.sync.transfer.TransferMaintenanceToken
import io.github.lionelsy.zoteroreader.ui.settings.OneDriveConfigSaveResult
import io.github.lionelsy.zoteroreader.ui.settings.SettingsFocus
import io.github.lionelsy.zoteroreader.ui.settings.applyOneDriveConfigSave
import io.github.lionelsy.zoteroreader.ui.sidebar.SyncCopy
import io.github.lionelsy.zoteroreader.util.SafeCrashRecorder
import java.io.File
import kotlin.coroutines.coroutineContext
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineExceptionHandler
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * Account actions outside the reader session: Zotero Key validation and save, library sync entry
 * points, OneDrive config save, the local mirror folder runner, portable config backup export /
 * import and the previous-account local data wipe. Every dependency is a value, flow or lambda
 * resolved by the ViewModel; the constructor touches no preference, database or string resource.
 */
internal class MainViewModelAccountActions(
    private val scope: CoroutineScope,
    private val safeHandler: CoroutineExceptionHandler,
    private val strings: () -> AppStrings,
    private val prefs: () -> AppPreferences,
    private val boundPrefs: () -> AppPreferences?,
    private val libraryDao: () -> LibraryDao,
    private val pdfCache: () -> PdfCacheService,
    private val oneDriveAuth: () -> OneDriveAuthService,
    private val zoteroSync: () -> ZoteroSyncService,
    private val syncProgress: StateFlow<SyncProgress>,
    private val settings: StateFlow<AppSettingsSnapshot>,
    private val settingsLoaded: StateFlow<Boolean>,
    private val syncState: StateFlow<SyncStateEntity?>,
    private val isClearingAllData: StateFlow<Boolean>,
    private val isStaleClearEpoch: (Long) -> Boolean,
    private val libraryEpoch: () -> Long,
    private val clearAllEpoch: () -> Long,
    private val advanceAccountEpoch: () -> Unit,
    private val clearableWriters: ClearAllWriters,
    private val launchWriter: (name: String, attachmentKey: String?, block: suspend () -> Unit) -> Job,
    private val emitSnackbar: (String) -> Unit,
    private val emitActionable: (String, String, () -> Unit) -> Unit,
    private val openSettingsFor: (SettingsFocus) -> Unit,
    private val rejectWhileBusy: () -> Boolean,
    private val rejectWhileBusyForSync: () -> Boolean,
    private val refreshCacheStats: () -> Unit,
    private val refreshLocalFolderStatus: () -> Unit,
    private val runtimeCoordinator: () -> PdfTransferCoordinator?,
    private val runtimeGate: () -> MaintenanceGate?,
    private val runtimeClearAllOwner: () -> ClearAllDataOwner?,
    private val runtimeReadingProgressRestore: () -> ReadingProgressRestore?,
    private val runtimeBeginAuxiliaryMaintenance: () -> (() -> Unit),
    private val runtimeSyncController: () -> SyncController,
    private val checkLocalMirrorStatus: (String, AppStrings) -> LocalMirrorStatus,
    private val contentResolver: () -> ContentResolver,
    private val cacheDir: () -> File,
    private val resetSelectionAndReaderSession: () -> Unit,
    private val endOneDriveSignInPendingNow: suspend () -> Unit,
    private val onExternalProgressRestored: () -> Unit,
    private val resyncLibrary: (Boolean) -> Unit,
    private val snackbarQueue: SnackbarQueue,
    private val keyChange: ZoteroKeyChangeController,
    private val keyValidationState: MutableStateFlow<ZoteroKeyValidationUiState>,
    private val oneDriveAuthBrowserLabel: MutableStateFlow<String?>,
    private val lastRequestedFullSync: () -> Boolean?,
    private val setLastRequestedFullSync: (Boolean?) -> Unit,
    private val collapsedCollectionKeys: MutableStateFlow<Set<String>>,
    private val pinnedCollectionKeys: MutableStateFlow<Set<String>>,
    private val deferredRuntime: Boolean,
    private val configBackupBusy: () -> Boolean,
    private val startupRuntimeState: StateFlow<StartupRuntimeState>
) {
    /** Monotonic id for local-folder probes so an older IO result cannot overwrite a newer one. */
    val localFolderProbe = LocalMirrorProbeGate()

    /**
     * Stages a SAF folder pick that arrives before the deferred startup runtime is bound and
     * replays it once settingsLoaded turns true; every effect is thin wiring onto existing
     * ViewModel helpers so the staging/replay decisions stay JVM-testable.
     */
    val localMirrorStartup = LocalMirrorStartupCoordinator(
        strings = strings(),
        registerSafRequest = { path -> localFolderProbe.begin(path) },
        takeSafGrant = ::takeLocalMirrorSafGrant,
        releaseSafGrant = ::releasePersistedSafPermission,
        launchPick = { path, grantAlreadyTaken ->
            localMirrorUpdateRunner.update(path, grantAlreadyTaken)
        },
        emitReject = { message -> emitSnackbar(message) }
    )

    private val localMirrorUpdateRunner: LocalMirrorUpdateRunner by lazy(LazyThreadSafetyMode.NONE) {
        LocalMirrorUpdateRunner(
            gate = localFolderProbe,
            currentEpoch = { libraryEpoch() },
            isStaleEpoch = { epoch -> isStaleClearEpoch(epoch) },
            isClearing = { isClearingAllData.value },
            launchWriter = { name, block -> launchClearableWriter(name) { block() } },
            configuredPath = { prefs().localStorageMirrorPath },
            takeSafGrant = ::takeLocalMirrorSafGrant,
            persistPath = { path -> prefs().localStorageMirrorPath = path },
            releasePreviousPath = { path ->
                withContext(Dispatchers.IO) { releasePersistedSafPermission(path) }
            },
            releaseSafGrantNow = { path -> releasePersistedSafPermission(path) },
            releaseSafGrant = { path ->
                withContext(Dispatchers.IO) { releasePersistedSafPermission(path) }
            },
            probeStatus = { path ->
                withContext(Dispatchers.IO) {
                    checkLocalMirrorStatus(path, strings())
                }
            },
            emitSnackbar = { snackbar -> emitLocalMirrorSnackbar(snackbar) },
            refreshStatus = { refreshLocalFolderStatus() },
            strings = strings()
        )
    }

    private val isolatedReadingProgressRestore: ReadingProgressRestore by lazy {
        ReadingProgressRestore(
            pendingFile = File(cacheDir(), "isolated-imported-reading-progress.json"),
            currentUserId = { prefs().zoteroUserId },
            library = object : ReadingProgressStore {
                override suspend fun itemRows(keys: List<String>): Map<String, ReadingProgressItemRow> = emptyMap()
                override suspend fun attachmentRows(keys: List<String>): Map<String, ReadingProgressAttachmentRow> = emptyMap()
                override suspend fun writeItem(item: ReadingProgressItem) = Unit
                override suspend fun writeAttachment(attachment: ReadingProgressAttachment) = Unit
            },
            groups = ReadingProgressGroups(
                collapsed = { prefs().collapsedCollectionKeys },
                pinned = { prefs().pinnedCollectionKeys },
                save = { collapsed, pinned -> prefs().collapsedCollectionKeys = collapsed; prefs().pinnedCollectionKeys = pinned }
            )
        )
    }

    private fun launchClearableWriter(
        name: String,
        attachmentKey: String? = null,
        block: suspend () -> Unit
    ): Job = launchWriter(name, attachmentKey, block)

    fun validateAndSaveZoteroApiKey(rawApiKey: String) {
        if (rejectWhileBusy()) return
        if (syncProgress.value.isRunning) {
            emitSnackbar(strings()[R.string.viewmodel_zotero_key_change_blocked_sync])
            return
        }
        val key = rawApiKey.trim()
        if (key.isEmpty()) {
            keyValidationState.value =
                ZoteroKeyValidationUiState.Error(strings()[R.string.viewmodel_zotero_key_paste_hint])
            return
        }
        val startedEpoch = libraryEpoch()
        launchClearableWriter(name = "zotero-key-validation") {
            // Step 1 only asks Zotero whose Key this is; it writes nothing. The repository persists
            // a Key inside the save call (a clear joins this writer before wiping, so the Key
            // is deleted even if a result is discarded), never during the check. Auto-sync must
            // not start while the account key is being validated/saved.
            val releaseKeyMaintenance = runtimeBeginAuxiliaryMaintenance()
            try {
                keyChange.verifyAndSave(key, startedEpoch)
            } finally {
                releaseKeyMaintenance()
            }
        }
    }

    /**
     * Step 2 of a Key change: stores a Key [ZoteroSyncService.verifyApiKey] accepted.
     *
     * [ZoteroKeyValidationUiState.AwaitingAccountSwitchConfirmation.currentUserId] is the account
     * the user agreed to replace, or null when they have not agreed to anything. The repository
     * honours the consent only while that is still the configured account, so it can only ever
     * apply to the switch the user was shown.
     */
    fun onZoteroApiKeySaved(info: ZoteroKeyInfo, switchedAccount: Boolean) {
        keyValidationState.value = ZoteroKeyValidationUiState.Success(
            userId = info.userId,
            username = info.username,
            canReadLibrary = info.canReadLibrary,
            canReadNotes = info.canReadNotes,
            hasWriteAccess = info.hasWriteAccess,
            readOnlyVerified = info.readOnlyVerified
        )
        refreshCacheStats()
        val statusLabel = if (info.readOnlyVerified) {
            strings()[R.string.viewmodel_zotero_key_read_only_verified]
        } else {
            strings()[R.string.viewmodel_zotero_key_saved_with_write_access]
        }
        // A switch deleted the previous account's local library, read marks and reading positions
        // (the repository did that before storing the Key): say so instead of a plain "connected",
        // and keep it on screen until dismissed: it is the only report of that clearing.
        if (switchedAccount) {
            snackbarQueue.enqueue(
                UiSnackbar(
                    message = ZoteroAccountSwitchCopy.keySavedAfterSwitch(info, statusLabel, strings()),
                    persistent = true,
                    mustRead = true
                )
            )
        } else {
            emitSnackbar(
                strings().format(R.string.viewmodel_zotero_connected, info.username, statusLabel)
            )
        }
    }

    fun showZoteroKeyError(error: Throwable) {
        val msg = error.message?.takeIf { it.isNotBlank() }
            ?: strings()[R.string.viewmodel_zotero_key_validation_failed]
        keyValidationState.value = ZoteroKeyValidationUiState.Error(msg)
    }

    fun syncLibrary(forceFullSync: Boolean) {
        if (syncProgress.value.isRunning) return
        if (!settings.value.hasZoteroApiKey) {
            emitSnackbar(strings()[R.string.viewmodel_zotero_key_missing])
            openSettingsFor(SettingsFocus.ZOTERO_KEY)
            return
        }
        // Capture the pre-run timestamp: `syncState` is a Room flow and may not have re-emitted
        // the completed row by the time the success snackbar is built.
        val hasSyncedBefore = (syncState.value?.lastSyncTimestamp ?: 0L) > 0L
        val deferred = when (
            val started = runtimeSyncController().start(forceFullSync, SyncTrigger.MANUAL)
        ) {
            is SyncStartResult.Started -> started.job
            SyncStartResult.Maintenance -> {
                emitSnackbar(strings()[R.string.viewmodel_maintenance_in_progress])
                return
            }
            SyncStartResult.AlreadyRunning,
            SyncStartResult.AutoFullSyncNotAllowed -> return
        }
        // Record the requested mode only once the controller accepted the run: a blocked or
        // duplicate attempt never becomes the "failed operation" a retry should replay.
        setLastRequestedFullSync(forceFullSync)
        val startedEpoch = libraryEpoch()
        // Built before the wait (without reading prefs): the record is read only when a failure
        // arrives, and the action captures the mode read at that moment.
        val failureFeedback = SyncFailureFeedback(
            forceFullSync = forceFullSync,
            readPersistedFailureIsFullRefetch = { prefs().lastSyncFailureWasFullRefetch },
            fallbackMessage = { strings()[R.string.viewmodel_zotero_sync_failed] },
            retryLabel = { strings()[R.string.viewmodel_action_retry] }
        )
        // The sync job itself lives in the application scope. This coroutine only waits for its
        // result to show the in-app snackbar; leaving the Activity cancels the waiter, not the
        // sync (the foreground service keeps the process alive and the repository checkpoints).
        scope.launch(safeHandler) {
            val result = try {
                deferred.await()
            } catch (e: CancellationException) {
                throw e
            } catch (t: Throwable) {
                Result.failure(t)
            }
            handleSyncRunResult(
                result = result,
                isStaleEpoch = { isStaleClearEpoch(startedEpoch) },
                onSuccess = {
                    emitSnackbar(
                        SyncCopy.completionMessage(
                            progress = zoteroSync().syncProgress.value,
                            forceFullSync = forceFullSync,
                            hasSyncedBefore = hasSyncedBefore,
                            strings = strings()
                        )
                    )
                    refreshCacheStats()
                },
                failureFeedback = failureFeedback,
                emitFailure = { snackbar ->
                    emitActionable(
                        snackbar.message,
                        snackbar.actionLabel,
                        snackbar.action
                    )
                },
                retry = { replayAsFullRefetch ->
                    resyncLibrary(replayAsFullRefetch)
                }
            )
        }
    }

    /**
     * Stops the running sync from the in-app strip or the notification action. Refused while a
     * clear-all is in progress, because the wipe already cancels and joins the sync itself. Not a
     * write, so this deliberately does not pass through [WriteOperationGate].
     */
    fun cancelSync() {
        if (isClearingAllData.value) return
        runtimeSyncController().cancel()
    }

    /**
     * Retry the sync operation that failed, preserving its type: a failed full pull re-runs with
     * `forceFullSync = true`, while a failed routine pull stays incremental.
     *
     * Used by the persistent error strip (list pane) and the sidebar footer, so it also has to
     * work for an error that outlived the process: neither the requested mode nor the progress
     * of that run is in memory any more, and the repository's record next to the persisted error
     * is what says which run left it. The failure snackbar captures its own run's mode directly.
     * The decision itself lives in [nextSyncRetryMode] so it can be unit-tested without an
     * Android runtime.
     */
    fun retryFailedSync() {
        if (deferredRuntime && boundPrefs() == null) return
        resyncLibrary(
            resolveSyncRetryMode(
                lastRequestedFullSync = lastRequestedFullSync(),
                progress = syncProgress.value,
                persistedFailureIsFullRefetch = prefs().lastSyncFailureWasFullRefetch
            )
        )
    }

    /**
     * The user gives up on a "re-fetch everything" that did not complete. Its error stops being
     * shown and later failures are reported as their own. Nothing is rolled back, and
     * "Re-fetch everything" in Settings starts the pull over whenever they want it back.
     *
     * The entry point sits on the list pane's error strip, which is offered only while
     * [fullRefetchPending] is true; the repository decides once more, against what is on record
     * when it gets the turn, and reports whether anything was dropped. The snackbar is shown only
     * then, so a tap that found nothing to drop promises nothing.
     */
    fun abandonFullRefetch() {
        abandonFullRefetchIfAllowed(
            rejectWhileBusy = rejectWhileBusy,
            // The strip is not on screen while a sync runs; this also covers a tap that raced one.
            isSyncRunning = { syncProgress.value.isRunning },
            currentEpoch = { libraryEpoch() },
            // A writer like any other: clear-all stops and waits for it before wiping, so no sync
            // state can be written after the wipe.
            launchWriter = { name, block -> launchClearableWriter(name = name) { block() } },
            abandonPendingFullRefetch = { zoteroSync().abandonPendingFullRefetch() },
            isStaleEpoch = isStaleClearEpoch,
            strings = strings(),
            emitSnackbar = { message -> emitSnackbar(message) }
        )
    }

    fun saveOneDriveConfig(clientId: String, basePath: String, localMirrorPath: String) {
        if (rejectWhileBusy()) return
        launchClearableWriter(name = "onedrive-config-save") {
            if (rejectWhileBusy()) return@launchClearableWriter
            when (val result = applyOneDriveConfigSave(oneDriveAuth(), prefs(), clientId, basePath, localMirrorPath)) {
                is OneDriveConfigSaveResult.Saved -> {
                    result.plan.folderHandOff?.let { updateLocalMirrorPath(it) }
                    emitSnackbar(strings()[result.plan.ownFeedbackRes])
                }
                is OneDriveConfigSaveResult.Failed -> when (result.outcome) {
                    OneDriveClientIdUpdate.NOT_SUPPORTED -> SafeCrashRecorder.recordNonFatal(
                        "onedrive_config_save",
                        UnsupportedOperationException("configured client id updates are not supported")
                    )
                    else -> emitSnackbar(strings()[R.string.settings_onedrive_client_id_change_clear_failed])
                }
            }
        }
    }

    /**
     * Applies a user-selected local folder. Entry goes through [LocalMirrorStartupCoordinator]:
     * a pick that arrives while the deferred startup runtime is still binding (the sole block is
     * deferred && !settingsLoaded) is staged with its SAF grant taken synchronously and never
     * rejected as preparing or clearing; clearing / config-backup busy / FAILED still get the
     * existing gate wording. [LocalMirrorUpdateRunner] stays the single probe/persist flow and
     * is shared with replay.
     */
    fun updateLocalMirrorPath(mirrorPathOrTreeUri: String) {
        localMirrorStartup.onPick(mirrorPathOrTreeUri, localMirrorStartupSnapshot())
    }

    private fun emitLocalMirrorSnackbar(snackbar: LocalMirrorUpdateSnackbar) {
        when (snackbar) {
            is LocalMirrorUpdateSnackbar.Rejected -> {
                // Keep the previous path; never persist a folder we could not verify.
                SafeCrashRecorder.leaveBreadcrumb("saf_grant_rejected")
                emitActionable(
                    snackbar.message,
                    strings()[snackbar.actionLabelRes],
                    { openSettingsFor(SettingsFocus.ONEDRIVE) }
                )
            }
            is LocalMirrorUpdateSnackbar.Connected ->
                emitSnackbar(strings()[snackbar.messageRes])
            is LocalMirrorUpdateSnackbar.Disabled ->
                emitSnackbar(strings()[snackbar.messageRes])
        }
    }

    /**
     * Snapshot for [LocalMirrorStartupCoordinator]. Reads no unbound [prefs]: while the deferred
     * runtime is loading the configured path is the startup-seed value exposed by [settings].
     * The clear-all flags come from the already-started application controller so clearing and
     * an owed note are visible before the deferred owner is bound; a completed startup resume
     * (result present but nothing running or pending) no longer taints a later pick.
     * [startupStateOverride] lets [handleStartupRuntimeFailure] pass FAILED because the binder
     * publishes FAILED only after `onLoaded` returns (StartupRuntimeBinder.kt:65-89).
     */
    fun localMirrorStartupSnapshot(
        startupStateOverride: StartupRuntimeState? = null
    ): LocalMirrorStartupSnapshot {
        val clearAll = runtimeClearAllOwner()
        return LocalMirrorStartupSnapshot(
            deferred = deferredRuntime,
            settingsLoaded = settingsLoaded.value,
            startupState = startupStateOverride ?: startupRuntimeState.value,
            isClearing = clearAll?.isRunning?.value ?: false,
            configBackupBusy = configBackupBusy(),
            currentEpoch = libraryEpoch(),
            clearEpoch = clearAllEpoch(),
            configuredPath = boundPrefs()?.localStorageMirrorPath ?: settings.value.localStorageMirrorPath,
            pendingNoteUnresolved = clearAll?.pendingNoteUnresolved?.value ?: false,
            startupResumePresent = clearAll?.startupResumeResult?.value != null &&
                (clearAll?.isRunning?.value == true || clearAll?.pendingNoteUnresolved?.value == true)
        )
    }

    /** Takes the persistable read grant for a SAF tree and records a non-fatal diagnostic on failure. */
    private fun takeLocalMirrorSafGrant(path: String) {
        runCatching {
            contentResolver().takePersistableUriPermission(
                Uri.parse(path),
                Intent.FLAG_GRANT_READ_URI_PERMISSION
            )
        }.onFailure {
            SafeCrashRecorder.recordNonFatal("saf_take_permission", it)
        }
    }

    /**
     * Portable config backup: Zotero Key, OneDrive app ID + refresh token, reading preferences and
     * — when [includeReadingProgress] is true — the local reading progress, encrypted with a user
     * passphrase. The library and PDF cache stay local; they can be re-synced or re-downloaded.
     * Runs off the main thread because PBKDF2 is intentionally expensive.
     *
     * A failed progress read fails the export instead of writing a backup without the progress the
     * user asked for; the dialog reports that failure and no file is written.
     */
    suspend fun exportConfigBackup(
        passphrase: CharArray,
        includeReadingProgress: Boolean
    ): Result<ByteArray> {
        val gate = runtimeGate()
        val lease = gate?.tryAcquireShared()
        val blocked = ConfigExportGate.blockReason(
            isClearing = isClearingAllData.value,
            maintenanceBusy = gate != null && lease == null,
            strings = strings()
        )
        if (blocked != null) {
            lease?.close()
            return Result.failure(IllegalStateException(blocked))
        }
        return try {
            val export = ConfigBackupExport(
                capture = { progress ->
                    ConfigBackupManager.capture(prefs(), progress = progress)
                },
                encode = { payload ->
                    ConfigBackupManager.encode(payload, passphrase, strings())
                },
                readProgress = {
                    val restore = runtimeReadingProgressRestore()
                    if (restore != null) {
                        restore.exportProgress(
                            items = { libraryDao().getItemsWithReadTimestamps() },
                            attachments = { libraryDao().getAttachmentsWithReadingPosition() },
                            collapsedCollectionKeys = prefs().collapsedCollectionKeys,
                            pinnedCollectionKeys = prefs().pinnedCollectionKeys
                        )
                    } else {
                        ConfigBackupManager.mergeReadingProgress(
                            items = libraryDao().getItemsWithReadTimestamps(),
                            attachments = libraryDao().getAttachmentsWithReadingPosition(),
                            collapsedCollectionKeys = prefs().collapsedCollectionKeys,
                            pinnedCollectionKeys = prefs().pinnedCollectionKeys,
                            pending = null
                        )
                    }
                },
                strings = strings()
            )
            export.export(includeReadingProgress)
        } finally {
            lease?.close()
        }
    }

    /** The ViewModel's listener/effect wiring for an import, bound to this instance's state. */
    fun configBackupImportFlow(): ConfigBackupImportFlow = ConfigBackupImportFlow(
        currentUserId = { prefs().zoteroUserId },
        currentUsername = { prefs().zoteroUsername },
        prefs = prefs(),
        oneDriveAuth = oneDriveAuth(),
        readingProgressRestore = runtimeReadingProgressRestore() ?: isolatedReadingProgressRestore,
        onGroupsApplied = { collapsed, pinned ->
            // The preferences are already written; the sidebar must show the union without
            // waiting for the next process start.
            collapsedCollectionKeys.value = collapsed
            pinnedCollectionKeys.value = pinned
        },
        signOutOneDrive = {
            endOneDriveSignInPendingNow()
            oneDriveAuth().signOut()
        },
        clearPreviousAccountData = { val report = dropPreviousAccountLocalData(); if (!report.isComplete) throw ConfigBackupException(importCleanupIncompleteMessage(report, strings())) },
        strings = strings()
    )

    suspend fun applyConfigBackup(
        plan: ConfigBackupImportPlan,
        confirmedAccountSwitch: Boolean,
        applyFlow: suspend (ConfigBackupImportPlan, Boolean) -> ConfigBackupImportOutcome
    ): Result<String> {
        val switchingAccount = plan.switchesZoteroAccount
        val coordinator = runtimeCoordinator()
        val gate = runtimeGate()
        val lease = if (gate != null) gate.tryAcquireExclusive() else null
        if (gate != null && lease == null) {
            return Result.failure(IllegalStateException(strings()[R.string.viewmodel_maintenance_in_progress]))
        }
        if (switchingAccount) advanceAccountEpoch()
        val startedEpoch = libraryEpoch()
        // Clearing the previous account's library and deleting its PDFs can take a while; a
        // clear-all started meanwhile must either wait for this write or prevent it. Registering
        // the caller's job makes `clearAllCredentials` cancel-and-join the import before it wipes,
        // instead of letting the import write credentials back afterwards.
        val callerJob = coroutineContext[Job]
        if (callerJob != null) clearableWriters.track("config-backup-import", callerJob)
        var token: TransferMaintenanceToken? = null
        try {
            if (coordinator != null) {
                // No withSyncLock/syncMutex is held here: the maintenance lease is acquired first
                // so lock order stays MaintenanceGate -> writers -> sync lock. Every import can
                // restore OneDrive credentials and cache limits, so even a non-switch import stops
                // and excludes concurrent sync/PDF transfers for its whole window.
                token = coordinator.beginMaintenance(
                    if (switchingAccount) TransferMaintenanceReason.ACCOUNT_SWITCH
                    else TransferMaintenanceReason.CONFIG_BACKUP
                )
                if (!coordinator.cancelAllAndAwait()) {
                    SafeCrashRecorder.recordNonFatal(
                        "config_import_transfer_timeout",
                        IllegalStateException("PDF transfers did not become idle")
                    )
                }
            }
            val result = withContext(Dispatchers.Default) {
                runCatching {
                    val outcome = applyFlow(plan, confirmedAccountSwitch)
                    if (isStaleClearEpoch(startedEpoch)) error(strings()[R.string.viewmodel_clearing_in_progress])
                    val report = when (outcome) {
                        // Shown when the apply step finds an account switch nobody agreed to: the
                        // device's Zotero account is not the one the plan (and any confirmation the
                        // user gave for it) described. The normal UI never gets here (it asks
                        // first, and refuses to start under a pending Key confirmation); it guards
                        // an account that changed between the two steps.
                        ConfigBackupImportOutcome.NeedsAccountSwitchConfirmation ->
                            error(strings()[R.string.viewmodel_config_import_account_mismatch])
                        is ConfigBackupImportOutcome.Applied -> outcome.report
                    }
                    keyValidationState.value = ZoteroKeyValidationUiState.Idle
                    if (report.restoredOneDrive) {
                        oneDriveAuthBrowserLabel.value = null
                    }
                    if (report.restoredCacheLimit) {
                        pdfCache().evictIfNeeded()
                    }
                    // The cache was either wiped (account switch) or re-limited: do not leave the
                    // previous numbers on screen.
                    refreshCacheStats()
                    report.summary(strings())
                }
            }
            if (result.isSuccess) {
                withContext(Dispatchers.Main.immediate) {
                    onExternalProgressRestored()
                }
            }
            return result
        } finally {
            token?.close()
            lease?.close()
            if (callerJob != null) clearableWriters.untrack(callerJob)
        }
    }

    /**
     * Drops the previous account's local library, its sync watermark and its downloaded PDFs before
     * a backup from another Zotero account is applied. Runs only after the user confirmed the
     * switch, and mirrors what the repository does when a foreign Key is saved.
     */
    private suspend fun dropPreviousAccountLocalData(): AccountSwitchCleanupReport {
        // Hold the sync repository's mutex for the whole wipe: a sync already in flight finishes
        // first, so its watermark and rows cannot land after the clear, and no sync can start from
        // this ViewModel while the config-backup action is busy.
        return zoteroSync().withSyncLock {
            // The user has agreed to the wipe: drop every pointer into the old library before its rows
            // go, on the main dispatcher the reader coordinator is documented for, so no frame shows a
            // selection whose item is gone and no late reader request republishes a deleted file.
            dropPreviousAccountLocalDataForImport(
                mainDispatcher = Dispatchers.Main.immediate,
                resetSelectionAndReaderSession = { resetSelectionAndReaderSession() },
                clearLibraryRows = { libraryDao().clearAllLibraryData() },
                // Staged imported progress describes rows of the library that just went; the account
                // check before every use is the real guard, this only keeps the file from lingering.
                discardStagedProgress = { (runtimeReadingProgressRestore() ?: isolatedReadingProgressRestore).discardPending() },
                clearParseFailureCounts = {
                    prefs().parseFailureCounts = emptyMap()
                    prefs().parseFailureAppliedThroughVersion = 0L
                },
                // The sync state row is gone, and with it the error this record described.
                clearPendingFullRefetch = { prefs().lastSyncFailureWasFullRefetch = false },
                clearPdfCache = { pdfCache().clearAllCacheWithReport() }
            )
        }
    }

    private fun releasePersistedSafPermission(uriString: String) {
        val resolver = runCatching { contentResolver() }.getOrNull() ?: return
        releasePersistedSafGrant(resolver, uriString)
    }
}
