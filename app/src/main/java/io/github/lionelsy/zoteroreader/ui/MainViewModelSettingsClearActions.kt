package io.github.lionelsy.zoteroreader.ui

import io.github.lionelsy.zoteroreader.R
import io.github.lionelsy.zoteroreader.data.onedrive.LocalMirrorProbeGate
import io.github.lionelsy.zoteroreader.data.onedrive.LocalMirrorStatus
import io.github.lionelsy.zoteroreader.data.prefs.AppPreferences
import io.github.lionelsy.zoteroreader.data.prefs.AppSettingsSnapshot
import io.github.lionelsy.zoteroreader.domain.AppStrings
import io.github.lionelsy.zoteroreader.domain.PdfCacheService
import io.github.lionelsy.zoteroreader.domain.ThemeMode
import io.github.lionelsy.zoteroreader.domain.translation.TranslationFormatPreference
import io.github.lionelsy.zoteroreader.sync.ClearAllWipeOutcome
import io.github.lionelsy.zoteroreader.sync.MaintenanceGate
import io.github.lionelsy.zoteroreader.sync.transfer.PdfTransferCoordinator
import io.github.lionelsy.zoteroreader.sync.transfer.TransferMaintenanceReason
import io.github.lionelsy.zoteroreader.sync.transfer.TransferMaintenanceToken
import io.github.lionelsy.zoteroreader.ui.list.applyShowAutoTagsPreference
import io.github.lionelsy.zoteroreader.util.SafeCrashRecorder
import kotlinx.coroutines.CoroutineExceptionHandler
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * Settings mutations, the cache / local-folder refresh helpers and the clear-all entry points.
 * Every dependency is a value, flow or lambda resolved by the ViewModel; the constructor touches
 * no preference, database or string resource.
 */
internal class MainViewModelSettingsClearActions(
    private val scope: CoroutineScope,
    private val safeHandler: CoroutineExceptionHandler,
    private val strings: () -> AppStrings,
    private val prefs: () -> AppPreferences,
    private val pointers: LibraryUiPointers,
    private val localFolderStatus: MutableStateFlow<LocalMirrorStatus>,
    private val runtimeReady: StateFlow<Boolean>,
    private val deferredRuntime: Boolean,
    private val settings: StateFlow<AppSettingsSnapshot>,
    private val clearAllHandoff: ClearAllHandoff,
    private val snackbarQueue: SnackbarQueue,
    private val localFolderProbe: LocalMirrorProbeGate,
    private val cacheRefreshCoordinator: () -> CacheRefreshCoordinator,
    private val pdfCache: () -> PdfCacheService,
    private val runtimeCoordinator: () -> PdfTransferCoordinator?,
    private val runtimeGate: () -> MaintenanceGate?,
    private val checkLocalMirrorStatus: (String, AppStrings) -> LocalMirrorStatus,
    private val rejectWhileBusy: () -> Boolean,
    private val dismissBatchConfirm: () -> Unit,
    private val configBackupBusy: () -> Boolean,
    private val emitSnackbar: (String) -> Unit
) {
    fun setShowAutoTags(enabled: Boolean) {
        if (rejectWhileBusy()) return
        applyShowAutoTagsPreference(
            previous = prefs().showAutoTags,
            requested = enabled,
            writePreference = { prefs().showAutoTags = it },
            onScopeChanged = {
                pointers.listSelection.clear()
                dismissBatchConfirm()
            }
        )
    }

    /** Optional A-tier silent incremental sync switch; default off. */
    fun setAutoSyncEnabled(enabled: Boolean) {
        if (rejectWhileBusy()) return
        prefs().autoSyncEnabled = enabled
    }

    fun setThemeMode(mode: ThemeMode) {
        prefs().themeMode = mode
    }

    fun setTranslationPdfFormatPreference(preference: TranslationFormatPreference) {
        if (rejectWhileBusy()) return
        prefs().translationPdfFormatPreference = preference
    }

    fun setCacheLimitBytes(limitBytes: Long) {
        if (rejectWhileBusy()) return
        scope.launch(safeHandler) {
            prefs().cacheLimitBytes = limitBytes
            val evicted = pdfCache().evictIfNeeded()
            refreshCacheStats()
            if (evicted > 0) {
                emitSnackbar(
                    strings().plural(
                        R.plurals.viewmodel_cache_limit_updated,
                        evicted,
                        evicted
                    )
                )
            }
        }
    }

    fun clearAllPdfCache() {
        if (rejectWhileBusy()) return
        scope.launch(safeHandler) {
            val coordinator = runtimeCoordinator()
            val gate = runtimeGate()
            val lease = if (gate != null) gate.tryAcquireExclusive() else null
            if (gate != null && lease == null) {
                emitSnackbar(strings()[R.string.viewmodel_maintenance_in_progress])
                return@launch
            }
            var token: TransferMaintenanceToken? = null
            try {
                if (coordinator != null) {
                    token = coordinator.beginMaintenance(TransferMaintenanceReason.CLEAR_PDF_CACHE)
                    if (!coordinator.cancelAllAndAwait()) {
                        SafeCrashRecorder.recordNonFatal(
                            "clear_pdf_cache_transfer_timeout",
                            IllegalStateException("PDF transfers did not become idle")
                        )
                    }
                }
                val report = pdfCache().clearAllCacheWithReport()
                refreshCacheStats()
                if (report.isComplete) {
                    emitSnackbar(
                        strings().plural(R.plurals.viewmodel_pdf_cache_cleared, report.deletedFileCount, report.deletedFileCount)
                    )
                } else {
                    emitSnackbar(strings()[R.string.viewmodel_pdf_cache_clear_failed])
                }
            } finally {
                token?.close()
                lease?.close()
            }
        }
    }

    /**
     * "Clear all data": drops this ViewModel's own pointers and hands the wipe to the
     * application-scoped owner.
     *
     * The wipe does not run here. It runs in the application scope
     * (`ZoteroOdApplication.clearAllData`), so it survives this ViewModel, and a note on disk has
     * the next launch finish it if the process dies first; `ClearAllDataController` owns both and
     * `runClearAllWipe` owns the order of the steps. What stays here is what only this ViewModel
     * knows: which coroutines of its own have to stop before anything is wiped, and the state it
     * shows. The result, of a wipe this ViewModel started and of one it did not, is reported in
     * [reportClearAllOutcome].
     *
     * The owner is asked first, and nothing is touched until it has answered. A start that is
     * refused (the note that lets the next launch finish an interrupted wipe could not be
     * written) must leave the user exactly where they were, reader open and sign-in still in
     * flight, and only say why. That order is safe because the wipe cannot reach anything that
     * persists before this function returns: on the main dispatcher it runs inline only up to its
     * first real wait (it joins this ViewModel's writers, the sync and the sign-in callbacks, and
     * the first step that touches storage is dispatched to IO behind them). Everything reset
     * below is therefore reset while the wipe is still waiting, and a writer that finishes later
     * finds the generation already bumped.
     */
    fun clearAllCredentials() {
        if (rejectWhileBusy()) return
        // An import/export is writing credentials and configuration; let it finish before a wipe
        // can start. A wipe already in progress keeps the handoff's own silent return below.
        if (configBackupBusy()) {
            emitSnackbar(strings()[R.string.viewmodel_config_backup_in_progress])
            return
        }
        // The handoff resets every library pointer through LibraryUiPointers.resetForClearAll(),
        // which calls lastReadAtWrites.cancel() so no pending pause write races the wipe.
        clearAllHandoff.clearAllCredentials()
    }

    /** Turns the outcome of a wipe into what the user sees. One place for every wipe, whether this
     * ViewModel started it, another one did, or an earlier process did and this one finished it.
     *
     * A wipe that was aborted touched nothing and a failed step is named, so neither is ever shown
     * as a success: the user may be left with a credential-free but non-empty library, or with
     * credentials still on disk.
     */
    fun reportClearAllOutcome(outcome: ClearAllWipeOutcome) {
        val notice = clearAllOutcomeNotice(outcome, strings())
        if (notice.refreshStats) refreshCacheStats()
        enqueueClearAllNotice(notice)
    }

    /**
     * Shows [notice]. Any older note-remains warning is withdrawn first, so a stale "the next launch
     * wipes again" line can neither outlive a successful retry nor stand in front of its result.
     */
    fun enqueueClearAllNotice(notice: ClearAllOutcomeNotice) {
        snackbarQueue.removeTopic(CLEAR_ALL_NOTE_REMAINS_TOPIC)
        snackbarQueue.enqueue(
            UiSnackbar(
                message = notice.message,
                persistent = notice.persistent,
                mustRead = notice.mustRead,
                topic = notice.topic
            )
        )
    }

    /** Refreshes cache statistics and offline truth in one generation of [cacheRefreshCoordinator]:
     * one stats traversal + one single-pass offline scan, replacing every paired call. */
    fun refreshCacheStats() {
        if (deferredRuntime && !runtimeReady.value) return
        cacheRefreshCoordinator().request(includeStats = true)
    }

    /**
     * Probes the persisted local folder on IO. `checkLocalMirrorStatus` touches
     * `ContentResolver.persistedUriPermissions` and the filesystem, so it must never run during
     * composition or on the main thread.
     */
    fun refreshLocalFolderStatus() {
        val path = settings.value.localStorageMirrorPath
        val probeId = localFolderProbe.begin()
        if (path.isBlank()) {
            localFolderStatus.value = LocalMirrorStatus.Disabled
            return
        }
        localFolderStatus.value = LocalMirrorStatus.Checking
        scope.launch(safeHandler) {
            val status = withContext(Dispatchers.IO) {
                checkLocalMirrorStatus(path, strings())
            }
            // A newer probe (folder changed again) wins; an older result must not overwrite it.
            if (localFolderProbe.current() == probeId) {
                localFolderStatus.value = status
            }
        }
    }

    /** Offline-only refresh (no stats scan) for the three startup/mirror-path points; shares
     * [cacheRefreshCoordinator]'s generation with stats refreshes so a newer request always wins. */
    fun refreshOfflineTruth() {
        if (deferredRuntime && !runtimeReady.value) return
        cacheRefreshCoordinator().request(includeStats = false)
    }
}
