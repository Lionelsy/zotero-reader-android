package io.github.lionelsy.zoteroreader

import android.app.Activity
import android.app.Application
import android.content.Context
import android.net.Uri
import android.os.Bundle
import android.webkit.WebView
import io.github.lionelsy.zoteroreader.data.backup.LibraryDaoReadingProgressStore
import io.github.lionelsy.zoteroreader.data.backup.ReadingProgressGroups
import io.github.lionelsy.zoteroreader.data.backup.ReadingProgressRestore
import io.github.lionelsy.zoteroreader.data.backup.ReadingProgressRestoreWiring
import io.github.lionelsy.zoteroreader.data.backup.readingProgressWiring
import io.github.lionelsy.zoteroreader.data.db.AppDatabase
import io.github.lionelsy.zoteroreader.data.db.FtsCreatorsIndexUpgrade
import io.github.lionelsy.zoteroreader.data.notes.NoteImageLocalResolver
import io.github.lionelsy.zoteroreader.data.onedrive.OneDriveAuthManager
import io.github.lionelsy.zoteroreader.data.onedrive.OneDriveFileManager
import io.github.lionelsy.zoteroreader.data.onedrive.PdfCacheManager
import io.github.lionelsy.zoteroreader.data.prefs.AppPreferences
import io.github.lionelsy.zoteroreader.data.prefs.StartupGeneralPrefsReader
import io.github.lionelsy.zoteroreader.data.prefs.StartupUiSeed
import io.github.lionelsy.zoteroreader.data.updates.AppUpdateChecker
import io.github.lionelsy.zoteroreader.data.zotero.ZoteroSyncRepository
import io.github.lionelsy.zoteroreader.domain.AppDependencies
import io.github.lionelsy.zoteroreader.domain.AppStrings
import io.github.lionelsy.zoteroreader.domain.AppUpdateService
import io.github.lionelsy.zoteroreader.domain.ExternalPdfOpenerService
import io.github.lionelsy.zoteroreader.domain.NoteImageAttachmentMetadataSource
import io.github.lionelsy.zoteroreader.domain.NoteImageLimits
import io.github.lionelsy.zoteroreader.domain.NoteImageLocalService
import io.github.lionelsy.zoteroreader.domain.OneDriveAccountInfo
import io.github.lionelsy.zoteroreader.domain.OneDriveAuthService
import io.github.lionelsy.zoteroreader.domain.OneDriveFileService
import io.github.lionelsy.zoteroreader.domain.OAuthCallbackRejection
import io.github.lionelsy.zoteroreader.domain.PdfCacheService
import io.github.lionelsy.zoteroreader.domain.ZoteroSyncService
import io.github.lionelsy.zoteroreader.sync.ClearAllAbort
import io.github.lionelsy.zoteroreader.sync.ClearAllDataController
import io.github.lionelsy.zoteroreader.sync.ClearAllWipeOutcome
import io.github.lionelsy.zoteroreader.sync.ClearAllWipeTargets
import io.github.lionelsy.zoteroreader.sync.MaintenanceGate
import io.github.lionelsy.zoteroreader.sync.SharedPrefsClearAllPendingMarker
import io.github.lionelsy.zoteroreader.sync.SyncController
import io.github.lionelsy.zoteroreader.sync.SyncForegroundService
import io.github.lionelsy.zoteroreader.sync.transfer.AutoSyncCoordinator
import io.github.lionelsy.zoteroreader.sync.transfer.ForegroundWorkTracker
import io.github.lionelsy.zoteroreader.sync.transfer.PdfTransferCoordinator
import io.github.lionelsy.zoteroreader.sync.transfer.TransferBatchState
import io.github.lionelsy.zoteroreader.sync.transfer.TransferKind
import io.github.lionelsy.zoteroreader.sync.transfer.TransferMaintenanceReason
import io.github.lionelsy.zoteroreader.sync.transfer.TransferMaintenanceToken
import io.github.lionelsy.zoteroreader.sync.clearAllLocalLibraryData
import io.github.lionelsy.zoteroreader.sync.releaseAllPersistedSafPermissions
import io.github.lionelsy.zoteroreader.sync.runClearAllWipe
import io.github.lionelsy.zoteroreader.sync.startClearAllOnProcessStart
import io.github.lionelsy.zoteroreader.ui.launchOrphanPartSweep
import io.github.lionelsy.zoteroreader.ui.tracedPrefsLazy
import io.github.lionelsy.zoteroreader.util.ExternalPdfOpener
import io.github.lionelsy.zoteroreader.util.SafeCrashRecorder
import io.github.lionelsy.zoteroreader.util.perfTrace
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import okhttp3.ConnectionSpec
import okhttp3.OkHttpClient
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger

sealed interface OAuthCallbackStatus {
    data object Idle : OAuthCallbackStatus
    data object Processing : OAuthCallbackStatus
    data class Success(val account: OneDriveAccountInfo) : OAuthCallbackStatus
    data class Failure(val message: String) : OAuthCallbackStatus
}

/**
 * Outcome of submitting a pasted `zoterood://oauth/callback` link. [Rejected] always carries a
 * pure [OAuthCallbackRejection] classification - never the pasted text or URL fragments.
 */
sealed interface OAuthPasteResult {
    data object Accepted : OAuthPasteResult
    data object Busy : OAuthPasteResult
    data object NotCallbackLink : OAuthPasteResult
    data class Rejected(val rejection: OAuthCallbackRejection) : OAuthPasteResult
}

/** Static, non-echoing user-facing explanation for a rejected callback link. */
internal fun userMessageForOAuthCallbackRejection(
    rejection: OAuthCallbackRejection,
    strings: AppStrings
): String = when (rejection) {
    OAuthCallbackRejection.NOT_OUR_CALLBACK ->
        strings[R.string.viewmodel_oauth_rejection_not_our_callback]
    OAuthCallbackRejection.NO_SESSION ->
        strings[R.string.viewmodel_oauth_rejection_no_session]
    OAuthCallbackRejection.EXPIRED ->
        strings[R.string.viewmodel_oauth_rejection_expired]
    OAuthCallbackRejection.STATE_MISMATCH ->
        strings[R.string.viewmodel_oauth_rejection_state_mismatch]
}

private enum class OAuthSubmitResult { Accepted, Busy, Rejected }

class ZoteroOdApplication : Application(), AppDependencies {

    override fun onCreate() {
        // The generic sanitizer cannot know the user's credentials, so hand them in as a
        // late-bound provider; it is only evaluated if a crash or diagnostic display needs it.
        // Never force the lazy: AppPreferences records a Keystore init failure through
        // recordNonFatal while it is being constructed, and reading it again on that same thread
        // would start a second init. Until it is ready there is nothing to redact.
        SafeCrashRecorder.install(this) { currentCrashSanitizerSecrets(prefsDelegate) }
        SafeCrashRecorder.leaveBreadcrumb("app_onCreate")
        super.onCreate()
        perfTrace("app.onCreate") {
            // Nothing heavy on the main thread: prefs/SQLite/network/WebView warm-up all happen on an
            // IO scope, so the first frame is not blocked by Keystore, schema migration or TLS setup.
            warmUpCriticalDependencies()
            // Touching the property is the point: a clear all that an earlier process did not finish
            // is resumed here, before any screen exists that could start something the wipe must stop.
            clearAllData
            registerActivityLifecycleCallbacks(autoSyncLifecycleCallbacks)
            observeTransferBatchCompletions()
        }
    }

    private val applicationScope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)

    /** Application-level read/write maintenance gate shared by sync and PDF transfers. */
    internal val maintenanceGate = MaintenanceGate()

    /** Non-transfer configuration work (Zotero key validation/save) excluded from auto-sync. */
    private val auxiliaryMaintenanceDepth = AtomicInteger(0)

    internal fun beginAuxiliaryMaintenance(): () -> Unit {
        auxiliaryMaintenanceDepth.incrementAndGet()
        val released = AtomicBoolean(false)
        return {
            if (released.compareAndSet(false, true)) {
                auxiliaryMaintenanceDepth.updateAndGet { current -> (current - 1).coerceAtLeast(0) }
            }
        }
    }

    /**
     * Shared foreground-work leases for sync and PDF transfers. The service starts on the first
     * no-work -> work transition and stops only after both have ended (or on a system timeout).
     */
    internal val foregroundWorkTracker: ForegroundWorkTracker by lazy {
        ForegroundWorkTracker(
            startService = { SyncForegroundService.start(this) },
            stopService = { SyncForegroundService.stop(this) }
        )
    }

    /** Application-scoped owner of the PDF transfer queue and its lifecycle. */
    internal val transferCoordinator: PdfTransferCoordinator by lazy {
        PdfTransferCoordinator(
            scope = applicationScope,
            fileServiceProvider = { oneDriveFileManager },
            maintenanceGate = maintenanceGate,
            workTracker = foregroundWorkTracker,
            ioDispatcher = Dispatchers.IO
        )
    }

    /** A-tier silent incremental sync driver; never triggers from onCreate or the background. */
    internal val autoSyncCoordinator: AutoSyncCoordinator by lazy {
        AutoSyncCoordinator(
            scope = applicationScope,
            prefs = prefs,
            syncController = syncController,
            maintenanceGate = maintenanceGate,
            clearAllRunning = { clearAllData.isRunning.value },
            otherMaintenanceActive = { auxiliaryMaintenanceDepth.get() > 0 },
            loadSyncState = { database.libraryDao().getSyncState() },
            now = { System.currentTimeMillis() },
            debounceMillis = 750L,
            ioDispatcher = Dispatchers.IO
        )
    }

    private var startedActivityCount = 0
    private var appInBackground = true
    private var autoSyncArmed = false
    private var pendingForegroundTrigger = false

    private val autoSyncLifecycleCallbacks = object : ActivityLifecycleCallbacks {
        override fun onActivityCreated(activity: Activity, savedInstanceState: Bundle?) = Unit
        override fun onActivityStarted(activity: Activity) {
            startedActivityCount++
            if (startedActivityCount == 1 && appInBackground && !activity.isChangingConfigurations) {
                appInBackground = false
                triggerAutoSyncOnForeground()
            }
        }

        override fun onActivityResumed(activity: Activity) = Unit
        override fun onActivityPaused(activity: Activity) = Unit
        override fun onActivityStopped(activity: Activity) {
            if (startedActivityCount > 0) startedActivityCount--
            if (startedActivityCount == 0 && !appInBackground && !activity.isChangingConfigurations) {
                appInBackground = true
                pendingForegroundTrigger = false
                autoSyncCoordinator.cancelPending()
            }
        }

        override fun onActivitySaveInstanceState(activity: Activity, outState: Bundle) = Unit
        override fun onActivityDestroyed(activity: Activity) = Unit
    }

    private fun triggerAutoSyncOnForeground() {
        if (!autoSyncArmed) {
            pendingForegroundTrigger = true
            return
        }
        autoSyncCoordinator.onAppForegrounded()
    }

    /**
     * Called once the startup runtime and settings snapshot are ready; releases a deferred
     * first-foreground auto-sync trigger without ever touching Keystore on the constructor thread.
     */
    internal fun onAppStartupReadyForAutoSync() {
        autoSyncArmed = true
        if (pendingForegroundTrigger && !appInBackground) {
            pendingForegroundTrigger = false
            autoSyncCoordinator.onAppForegrounded()
        }
    }

    /**
     * Application-scoped owner of the "clear all data" wipe (`sync/ClearAllDataController.kt`).
     *
     * The wipe must not die with the Activity that asked for it, so it runs here and not in a
     * ViewModel. The order of the steps, and why the library goes before the credentials, is
     * `runClearAllWipe`; this is only where each step gets its real dependency. The threading is
     * the one the steps had when the ViewModel ran them: the wipe itself stays on Main.
     */
    val clearAllData: ClearAllDataController by lazy {
        startClearAllOnProcessStart(
            scope = applicationScope,
            pending = SharedPrefsClearAllPendingMarker(
                getSharedPreferences(SharedPrefsClearAllPendingMarker.FILE, Context.MODE_PRIVATE)
            ),
            wipe = { stopWriters ->
                // The controller acquired the exclusive maintenance lease before the note or any
                // hand-off side effect; everything else takes a shared lease and is refused from
                // here on. The lease is released by the controller on every exit path.
                var transferToken: TransferMaintenanceToken? = null
                try {
                    runClearAllWipe(
                        targets = ClearAllWipeTargets(
                            joinSync = { syncController.cancelAndJoin() },
                            awaitOAuthCallbacks = { awaitOAuthCallbacksIdle() },
                            releaseFolderGrants = {
                                withContext(Dispatchers.IO) {
                                    val savedMirrorUri = prefs.localStorageMirrorPath.trim()
                                    releaseAllPersistedSafPermissions(contentResolver, savedMirrorUri)
                                }
                            },
                            clearPdfCache = { pdfCache.clearAllCache() },
                            clearLibrary = {
                                clearAllLocalLibraryData(
                                    clearLibraryRows = {
                                        database.libraryDao().clearAllLibraryData()
                                    },
                                    // The staged progress belongs to the library that just went.
                                    discardStagedProgress = { readingProgressRestore.discardPending() },
                                    checkpoint = { database.walCheckpointTruncate() },
                                    vacuum = { database.vacuum() }
                                )
                            },
                            signOutOneDrive = { oneDriveAuth.signOut() },
                            clearCredentials = { withContext(Dispatchers.IO) { prefs.clearAllSecrets() } },
                            stopTransfers = {
                                // Normal cancellation preserves committed files; the cache wipe
                                // immediately after is the only path that discards them.
                                transferToken = transferCoordinator.beginMaintenance(
                                    TransferMaintenanceReason.CLEAR_ALL
                                )
                                if (!transferCoordinator.cancelAllAndAwait()) {
                                    SafeCrashRecorder.recordNonFatal(
                                        "clear_all_stop_transfers_timeout",
                                        IllegalStateException("PDF transfers did not become idle")
                                    )
                                }
                            }
                        ),
                        stopWriters = stopWriters,
                        strings = strings,
                        recordNonFatal = SafeCrashRecorder::recordNonFatal
                    )
                } finally {
                    transferToken?.close()
                }
            },
            onUnexpectedFailure = { SafeCrashRecorder.recordNonFatal("clear_all_unexpected", it) },
            acquireStartLease = {
                maintenanceGate.tryAcquireExclusive()?.let { lease -> { lease.close() } }
            }
        )
    }

    /** Background cold-start warm-up; `by lazy` keeps every dependency a singleton. */
    private val startupScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    private val webViewHardeningDone = AtomicBoolean(false)

    /**
     * Disables WebView remote debugging, exactly once per process and before the first WebView is
     * created. Debug builds (`android:debuggable="true"`, which this side-loaded APK is) enable
     * WebView debugging by default, so this call is a real security control, not a no-op.
     *
     * Only a successful call marks the work done, so a failure can be retried at the WebView
     * creation site (see `NoteWebView`'s `AndroidView` factory).
     */
    fun ensureWebViewHardening() {
        if (webViewHardeningDone.get()) return
        runCatching { WebView.setWebContentsDebuggingEnabled(false) }
            .onSuccess { webViewHardeningDone.set(true) }
            .onFailure { SafeCrashRecorder.recordNonFatal("webview_hardening", it) }
    }

    private val observedBatchStates = HashMap<String, TransferBatchState>()

    /**
     * Posts one low-priority completion notification only when a translation/collection batch
     * finishes while the app is in the background. In-app completion still uses the ViewModel's
     * summary snackbar; the observer never touches sync or interactive single-file transfers.
     */
    private fun observeTransferBatchCompletions() {
        applicationScope.launch {
            transferCoordinator.queue.collect { snapshot ->
                val relevant = snapshot.batches.filter {
                    it.kind == TransferKind.TRANSLATION_BATCH ||
                        it.kind == TransferKind.COLLECTION_PREFETCH
                }
                val currentIds = relevant.map { it.id }.toSet()
                observedBatchStates.keys.retainAll(currentIds)
                relevant.forEach { batch ->
                    val previous = observedBatchStates[batch.id]
                    observedBatchStates[batch.id] = batch.state
                    val newlyTerminal = batch.isTerminal && previous != batch.state
                    if (newlyTerminal && batch.shouldNotifyCompletion && appInBackground) {
                        SyncForegroundService.notifyBatchCompleted(
                            context = this@ZoteroOdApplication,
                            completed = batch.completedCount,
                            failed = batch.failedCount,
                            skipped = batch.skippedCount
                        )
                    }
                }
            }
        }
    }

    /**
     * Warms the four cold-start costs in parallel on [Dispatchers.IO]: Keystore-backed prefs,
     * SQLite (open + migrations + `PRAGMA secure_delete`), the OkHttp/Retrofit singletons and the
     * WebView hardening. If the UI thread reaches one of them first, `by lazy`'s lock only waits
     * for the remaining time, so total startup is never worse than doing it all up front.
     */
    private fun warmUpCriticalDependencies() {
        startupScope.launch {
            // tracedPrefsLazy records the entry under app.warmup.prefs whichever coroutine (or
            // later caller) forces the lazy first, so a concurrent path cannot move Keystore
            // initialization outside the trace.
            runCatching { prefs }
                .onFailure { SafeCrashRecorder.recordNonFatal("warmup_prefs", it) }
        }
        startupScope.launch {
            perfTrace("app.warmup.database") {
                runCatching { database.openHelper.writableDatabase }
                    .onFailure { SafeCrashRecorder.recordNonFatal("warmup_database", it) }
            }
            // Only after the database is open (and its schema migration has run) can the derived
            // index be rebuilt from the creator arrays. `runOnce` keeps it to one background pass
            // and leaves the marker unset if the rebuild fails, so the next launch retries.
            runCatching { rebuildCreatorsFtsOnce() }
                .onFailure { SafeCrashRecorder.recordNonFatal("fts_creators_upgrade", it) }
        }
        startupScope.launch {
            runCatching {
                zoteroSync
                oneDriveAuth
                oneDriveFiles
                pdfCache
                externalOpener
            }.onFailure { SafeCrashRecorder.recordNonFatal("warmup_services", it) }
        }
        // A process killed mid-download/mid-copy leaves `.part` files the cache scan ignores;
        // reclaim them now that the manager exists instead of waiting for the next download.
        launchOrphanPartSweep(
            scope = startupScope,
            files = { oneDriveFiles },
            onFailure = { SafeCrashRecorder.recordNonFatal("warmup_part_sweep", it) }
        )
        startupScope.launch { ensureWebViewHardening() }
    }

    /**
     * Fills `item_fts.creatorsText` once after the v4 upgrade. [FtsCreatorsIndexUpgrade.runOnce]
     * owns the "already done" decision; this only supplies the real DAO calls and the durable
     * preference marker. The marker is removed by clear-all, so a later sync of the empty library
     * gets creatorsText from the incremental path and the next launch marks it done again.
     */
    private suspend fun rebuildCreatorsFtsOnce() {
        val dao = database.libraryDao()
        FtsCreatorsIndexUpgrade.runOnce(
            markerRecorded = prefs.ftsCreatorsRebuiltForV4,
            activeItemCount = { dao.countActiveItems() },
            rebuild = { dao.rebuildFtsIndex() },
            recordDone = { prefs.ftsCreatorsRebuiltForV4 = true }
        )
    }

    private val baseOkHttpClient: OkHttpClient by lazy {
        OkHttpClient.Builder()
            .connectTimeout(20, TimeUnit.SECONDS)
            .readTimeout(60, TimeUnit.SECONDS)
            .writeTimeout(30, TimeUnit.SECONDS)
            .connectionSpecs(listOf(ConnectionSpec.MODERN_TLS))
            .build()
    }

    // Zotero API client: never follow redirects so Zotero-API-Key cannot be forwarded cross-host.
    private val zoteroOkHttpClient: OkHttpClient by lazy {
        baseOkHttpClient.newBuilder()
            .followRedirects(false)
            .followSslRedirects(false)
            .build()
    }

    // OAuth /token client: never follow 307/308 redirects or replay non-idempotent token exchanges.
    private val oauthOkHttpClient: OkHttpClient by lazy {
        baseOkHttpClient.newBuilder()
            .followRedirects(false)
            .followSslRedirects(false)
            .retryOnConnectionFailure(false)
            .callTimeout(30, TimeUnit.SECONDS)
            .build()
    }

    // Graph file download client: allow HTTPS redirects for pre-signed URLs, forbid HTTPS->HTTP downgrade.
    private val graphOkHttpClient: OkHttpClient by lazy {
        baseOkHttpClient.newBuilder()
            .followRedirects(true)
            .followSslRedirects(false)
            .retryOnConnectionFailure(true)
            .build()
    }

    // GitHub release lookup (the manual update check): one anonymous GET, never a redirect, and
    // no automatic retry that would spend a second request of the hourly anonymous quota.
    private val githubOkHttpClient: OkHttpClient by lazy {
        baseOkHttpClient.newBuilder()
            .followRedirects(false)
            .followSslRedirects(false)
            .retryOnConnectionFailure(false)
            .callTimeout(20, TimeUnit.SECONDS)
            .build()
    }

    override val database: AppDatabase by lazy {
        AppDatabase.getInstance(this)
    }

    // Named so the crash recorder's provider can ask whether it is safe to read yet without
    // forcing the initialization that may be recording the failure it is part of. The lazy
    // initializer is traced so the first access, from whichever startup path, covers full init.
    private val prefsDelegate = tracedPrefsLazy { AppPreferences(this, strings) }

    override val prefs: AppPreferences by prefsDelegate

    /**
     * General (non-secret) preferences read directly for the first UI frame. This never opens
     * the encrypted container or waits on the prefs lazy, so the Activity can paint the right
     * theme and first-run skeleton before Keystore initialization finishes.
     */
    internal val startupUiSeed: StartupUiSeed by lazy {
        StartupGeneralPrefsReader.read(this)
    }

    // Lazy like the other dependencies: the base Context is only attached after construction.
    // A bare wrapper over Resources, so it reads whatever app language applies at each call.
    override val strings: AppStrings by lazy {
        ResourceAppStrings(resources)
    }

    /**
     * Restores the optional reading progress an imported configuration backup carries. Owned by
     * the application, not by the ViewModel: after an import it stages the rows the library does
     * not have yet and fills them in when a later sync completes, which may happen long after the
     * screen that started the import is gone.
     */
    private val readingProgressRestoreWiring: ReadingProgressRestoreWiring by lazy {
        readingProgressWiring(
            filesDir = filesDir,
            currentUserId = { prefs.zoteroUserId },
            library = LibraryDaoReadingProgressStore(database.libraryDao()),
            groups = ReadingProgressGroups(
                collapsed = { prefs.collapsedCollectionKeys },
                pinned = { prefs.pinnedCollectionKeys },
                save = { collapsed, pinned ->
                    prefs.collapsedCollectionKeys = collapsed
                    prefs.pinnedCollectionKeys = pinned
                }
            ),
            clearPdfCache = { pdfCache.clearAllCache() }
        )
    }

    internal val readingProgressRestore: ReadingProgressRestore
        get() = readingProgressRestoreWiring.restore

    override val zoteroSync: ZoteroSyncService by lazy {
        ZoteroSyncRepository(
            database = database,
            prefs = prefs,
            okHttpClient = zoteroOkHttpClient,
            onAccountSwitched = {
                readingProgressRestoreWiring.onAccountSwitched()
                oneDriveFileManager.invalidateNoteImageState()
            },
            onInvalidateCachedFiles = { paths ->
                pdfCache.removeStaleCachePaths(paths)
                oneDriveFileManager.invalidateNoteImageState()
            },
            onSyncCompleted = {
                readingProgressRestoreWiring.onSyncCompleted()
                oneDriveFileManager.invalidateNoteImageState()
            },
            strings = strings
        )
    }

    /** Application-scoped owner of the long-running sync job and its foreground service. */
    val syncController: SyncController by lazy {
        SyncController(
            context = this,
            sync = zoteroSync,
            scope = applicationScope,
            maintenanceGate = maintenanceGate,
            foregroundTracker = foregroundWorkTracker
        )
    }

    override val oneDriveAuth: OneDriveAuthService by lazy {
        OneDriveAuthManager(
            prefs,
            oauthOkHttpClient,
            strings = strings,
            startupSeed = prefs.oneDriveStartupSeedIfCurrent()
        )
    }

    private val oneDriveFileManager: OneDriveFileManager by lazy {
        OneDriveFileManager(
            this,
            database,
            prefs,
            oneDriveAuth,
            graphOkHttpClient,
            strings = strings
        )
    }

    override val oneDriveFiles: OneDriveFileService
        get() = oneDriveFileManager

    override val noteImages: NoteImageLocalService by lazy {
        NoteImageLocalResolver(
            loadAttachments = NoteImageAttachmentMetadataSource { keys ->
                database.libraryDao().getAttachmentsByKeysChunked(keys)
            },
            localFiles = oneDriveFileManager,
            limits = NoteImageLimits()
        )
    }

    override val pdfCache: PdfCacheService by lazy {
        PdfCacheManager(
            this,
            database,
            prefs,
            oneDriveFiles,
            strings = strings,
            transferCoordinator = transferCoordinator
        )
    }

    override val externalOpener: ExternalPdfOpenerService by lazy {
        ExternalPdfOpener()
    }

    /**
     * Created on the first "Check for updates" tap and never before: nothing at startup reads
     * GitHub. The version in the `User-Agent` is the only thing this call says about the app.
     */
    override val appUpdates: AppUpdateService by lazy {
        AppUpdateChecker(
            okHttpClient = githubOkHttpClient,
            currentVersion = { BuildConfig.VERSION_NAME },
            userAgent = "${AppUpdateChecker.DEFAULT_USER_AGENT}/${BuildConfig.VERSION_NAME}"
        )
    }

    private val _oauthCallbackStatus = MutableStateFlow<OAuthCallbackStatus>(OAuthCallbackStatus.Idle)
    val oauthCallbackStatus: StateFlow<OAuthCallbackStatus> = _oauthCallbackStatus.asStateFlow()

    /**
     * Identity token for one submitted callback exchange. The generation is captured at submit
     * time; [cancelOAuthCallbacks] bumps [oauthCallbackGeneration], so a task from before the
     * cancel can never publish a terminal status or clear a newer task's slot.
     */
    private class OAuthCallbackTask(val generation: Long) {
        /** Set while the task is current; cleared by [settleOAuthCallback] under the lock. */
        var job: Job? = null
    }

    /**
     * Guards [oauthCallbackTask] and [oauthCallbackGeneration]. Submission and cancellation both
     * take it, so "slot free" and "job reference published" can never disagree.
     */
    private val oauthCallbackLock = Any()

    /** The one callback exchange in flight, across browser redirects and pasted links. */
    private var oauthCallbackTask: OAuthCallbackTask? = null

    /** Guards [oauthRedirectJob] so a recreated redirect Activity can see the running work. */
    private val oauthRedirectLock = Any()

    /** The redirect Activity's encrypted-store check/submission, owned by the application scope. */
    private var oauthRedirectJob: Job? = null

    /**
     * Runs [OAuthRedirectActivity]'s encrypted-store check/submission in the application scope
     * instead of the Activity's lifecycleScope: the redirect Activity is `noHistory` and can be
     * destroyed by rotation or leaving the task while Keystore work is still running, which must
     * not cancel the callback before it is submitted. A replacement job supersedes the previous
     * one.
     */
    internal fun launchOAuthRedirectWork(block: suspend () -> Unit): Job {
        val job = synchronized(oauthRedirectLock) {
            oauthRedirectJob?.cancel()
            applicationScope.launch(start = CoroutineStart.LAZY) { block() }.also {
                oauthRedirectJob = it
            }
        }
        job.invokeOnCompletion {
            synchronized(oauthRedirectLock) {
                if (oauthRedirectJob === job) oauthRedirectJob = null
            }
        }
        job.start()
        return job
    }

    /** True while a redirect check/submission from the application scope is still running. */
    internal fun isOAuthRedirectWorkActive(): Boolean = synchronized(oauthRedirectLock) {
        oauthRedirectJob?.isActive == true
    }

    /**
     * Bumped by [cancelOAuthCallbacks]. A task may only publish its terminal status while its
     * captured generation is still current, so an exchange that comes back after a clear-all
     * cannot report success or resurrect the sign-in state.
     */
    private var oauthCallbackGeneration = 0L

    fun handleOAuthCallback(redirectUri: Uri): Boolean {
        return submitOAuthCallback(redirectUri) { oneDriveAuth.handleAuthCallback(redirectUri) } ==
            OAuthSubmitResult.Accepted
    }

    /**
     * Pasted-callback channel entry point. Extraction and rejection classification happen first
     * (so callers can show a specific static reason), then the exchange is submitted through the
     * very same in-flight latch and [oauthCallbackStatus] stream as browser redirects: across both
     * channels a duplicate/concurrent callback can still exchange the code at most once.
     */
    fun handlePastedOAuthCallback(raw: String): OAuthPasteResult {
        val extracted = OneDriveAuthManager.extractPastedCallbackUrl(raw)
            ?: return OAuthPasteResult.NotCallbackLink
        val uri = runCatching { Uri.parse(extracted) }.getOrNull()
            ?: return OAuthPasteResult.NotCallbackLink
        oneDriveAuth.oauthCallbackRejection(uri)?.let { rejection ->
            return OAuthPasteResult.Rejected(rejection)
        }
        return when (submitOAuthCallback(uri) { oneDriveAuth.handlePastedCallbackUrl(raw) }) {
            OAuthSubmitResult.Accepted -> OAuthPasteResult.Accepted
            OAuthSubmitResult.Busy -> OAuthPasteResult.Busy
            OAuthSubmitResult.Rejected -> OAuthPasteResult.Rejected(OAuthCallbackRejection.STATE_MISMATCH)
        }
    }

    /**
     * Surfaces a statically-mapped reason for a callback that was structurally ours but had no
     * active session (or an expired one). Never echoes intent content.
     */
    fun notifyOAuthCallbackRejected(rejection: OAuthCallbackRejection) {
        runCatching { SafeCrashRecorder.leaveBreadcrumb("oauth_cb_rejected:${rejection.name}") }
        if (_oauthCallbackStatus.value is OAuthCallbackStatus.Processing) return
        _oauthCallbackStatus.value = OAuthCallbackStatus.Failure(
            userMessageForOAuthCallbackRejection(rejection, strings)
        )
    }

    /**
     * Shared submission path for browser redirects and pasted links.
     *
     * Constant-time state & TTL pre-check before taking the in-flight slot so a forged local
     * intent during an active sign-in can never hijack UI state or block real callbacks.
     */
    private fun submitOAuthCallback(
        redirectUri: Uri,
        exchange: suspend () -> Result<OneDriveAccountInfo>
    ): OAuthSubmitResult {
        if (!oneDriveAuth.isValidPendingOAuthCallback(redirectUri)) {
            return OAuthSubmitResult.Rejected
        }
        val task = synchronized(oauthCallbackLock) {
            if (oauthCallbackTask != null) {
                return OAuthSubmitResult.Busy
            }
            val newTask = OAuthCallbackTask(oauthCallbackGeneration)
            _oauthCallbackStatus.value = OAuthCallbackStatus.Processing
            // LAZY so the task and its job reference are published before the exchange can run;
            // otherwise a fast completion could clear a slot that was never assigned yet.
            val newJob = applicationScope.launch(start = CoroutineStart.LAZY) {
                var terminal: OAuthCallbackStatus = OAuthCallbackStatus.Idle
                try {
                    val result = exchange()
                    terminal = result.fold(
                        onSuccess = { account ->
                            OAuthCallbackStatus.Success(account)
                        },
                        onFailure = { error ->
                            if (_oauthCallbackStatus.value is OAuthCallbackStatus.Success) {
                                // A success was already delivered; never replace it with a later
                                // failure emitted while unwinding the same task.
                                _oauthCallbackStatus.value
                            } else {
                                OAuthCallbackStatus.Failure(
                                    error.message?.takeIf { it.isNotBlank() }
                                        ?: strings[R.string.viewmodel_onedrive_sign_in_failed]
                                )
                            }
                        }
                    )
                } catch (ce: CancellationException) {
                    throw ce
                } catch (_: Exception) {
                    // Static message only: exception text must never echo token-endpoint bodies.
                    terminal = OAuthCallbackStatus.Failure(
                        strings[R.string.viewmodel_onedrive_sign_in_failed_unexpected]
                    )
                } finally {
                    settleOAuthCallback(newTask, terminal)
                }
            }
            newTask.job = newJob
            oauthCallbackTask = newTask
            // Covers cancellation before the coroutine ever starts: the body (and its finally)
            // never runs, so the slot must be released from the completion hook instead.
            newJob.invokeOnCompletion { settleOAuthCallback(newTask, OAuthCallbackStatus.Idle) }
            newTask
        }
        // If a clear-all cancelled the task between publishing it and this line, start() returns
        // false; the completion hook has already released everything, so report acceptance.
        task.job?.start()
        return OAuthSubmitResult.Accepted
    }

    /**
     * Single exit path for every callback task: success, failure and cancellation all clear the
     * in-flight slot here, and only a task whose generation is still current may publish a
     * terminal status.
     */
    private fun settleOAuthCallback(task: OAuthCallbackTask, terminal: OAuthCallbackStatus) {
        synchronized(oauthCallbackLock) {
            if (oauthCallbackTask !== task) return
            oauthCallbackTask = null
            task.job = null
            if (oauthCallbackGeneration == task.generation) {
                _oauthCallbackStatus.value = terminal
            }
        }
    }

    /**
     * Cancels the in-flight callback exchange, whether it came from the browser redirect or a
     * pasted link, and immediately resets [oauthCallbackStatus] to [OAuthCallbackStatus.Idle].
     *
     * Does not wait: a blocking token exchange can take up to its OkHttp call timeout to observe
     * cancellation, and it may still write tokens as it unwinds. Callers that are wiping
     * credentials must use [cancelAndAwaitOAuthCallbacks] (cancel, then await) so the exchange
     * has fully exited before the wipe begins.
     */
    fun cancelOAuthCallbacks() {
        val task = synchronized(oauthCallbackLock) {
            oauthCallbackGeneration++
            // Inside the lock so a callback submitted immediately after this cancel cannot have
            // its Processing status overwritten by this reset.
            resetOAuthCallbackStatus()
            oauthCallbackTask
        }
        if (task != null) {
            runCatching { SafeCrashRecorder.leaveBreadcrumb("oauth_cb_cancelled") }
            task.job?.cancel()
        }
    }

    /**
     * Suspends until no callback exchange is running. New submissions that arrive while waiting
     * are waited for too, so this returns only when the slot is idle.
     */
    suspend fun awaitOAuthCallbacksIdle() {
        while (true) {
            val snapshot = synchronized(oauthCallbackLock) {
                val task = oauthCallbackTask ?: return
                val job = task.job ?: return
                task to job
            }
            val task = snapshot.first
            val job = snapshot.second
            if (job.isCompleted) {
                // The completion hook may not have run yet (e.g. cancelled before start).
                synchronized(oauthCallbackLock) {
                    if (oauthCallbackTask === task && job.isCompleted) {
                        oauthCallbackTask = null
                        task.job = null
                    }
                }
                continue
            }
            job.join()
        }
    }

    /**
     * The clear-all entry point: cancel both callback channels and wait for the network exchange
     * to exit before credentials/caches are wiped. Call this before `signOut()` and
     * `clearAllSecrets()`.
     */
    suspend fun cancelAndAwaitOAuthCallbacks() {
        cancelOAuthCallbacks()
        awaitOAuthCallbacksIdle()
    }

    /**
     * Alias matching the clear-all inventory's blueprint name; both channels are cancelled.
     */
    fun cancelOAuthCallback() = cancelOAuthCallbacks()

    private fun resetOAuthCallbackStatus() {
        _oauthCallbackStatus.value = OAuthCallbackStatus.Idle
    }

    fun consumeOAuthCallbackStatus() {
        resetOAuthCallbackStatus()
    }
}

/**
 * Explicit credential values for [SafeCrashRecorder], or empty while the preferences are still
 * uninitialized (including mid-construction, when a Keystore failure is being recorded). Never
 * forces the lazy delegate.
 */
internal fun currentCrashSanitizerSecrets(prefsDelegate: Lazy<AppPreferences>): Collection<String> =
    if (prefsDelegate.isInitialized()) {
        prefsDelegate.value.diagnosticsSecretValues()
    } else {
        emptyList()
    }

fun Context.zoteroApplication(): ZoteroOdApplication =
    applicationContext as ZoteroOdApplication

fun Context.appDependencies(): AppDependencies =
    applicationContext as AppDependencies
