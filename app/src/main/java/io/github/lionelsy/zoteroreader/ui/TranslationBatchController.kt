package io.github.lionelsy.zoteroreader.ui

import io.github.lionelsy.zoteroreader.R
import io.github.lionelsy.zoteroreader.data.db.ItemEntity
import io.github.lionelsy.zoteroreader.data.db.LibraryDao
import io.github.lionelsy.zoteroreader.data.onedrive.LocalMirrorStatus
import io.github.lionelsy.zoteroreader.data.onedrive.PrefetchPlan
import io.github.lionelsy.zoteroreader.data.onedrive.PrefetchPreflightService
import io.github.lionelsy.zoteroreader.data.onedrive.PrefetchReport
import io.github.lionelsy.zoteroreader.data.onedrive.PrefetchReportService
import io.github.lionelsy.zoteroreader.data.onedrive.ScopedDownloadCanceller
import io.github.lionelsy.zoteroreader.data.onedrive.TranslationBatchExecutionRequest
import io.github.lionelsy.zoteroreader.data.onedrive.TranslationBatchPrefetchService
import io.github.lionelsy.zoteroreader.data.onedrive.TranslationBatchRequest
import io.github.lionelsy.zoteroreader.data.onedrive.TranslationPaperInput
import io.github.lionelsy.zoteroreader.data.prefs.AppPreferences
import io.github.lionelsy.zoteroreader.data.prefs.AppSettingsSnapshot
import io.github.lionelsy.zoteroreader.domain.AppStrings
import io.github.lionelsy.zoteroreader.domain.OneDriveFileService
import io.github.lionelsy.zoteroreader.domain.PdfCacheService
import io.github.lionelsy.zoteroreader.domain.PdfDocumentSession
import io.github.lionelsy.zoteroreader.domain.translation.TranslationDownloadScope
import io.github.lionelsy.zoteroreader.domain.translation.TranslationFormatPreference
import io.github.lionelsy.zoteroreader.domain.translation.TranslationSelectionPolicy
import io.github.lionelsy.zoteroreader.sync.transfer.ForegroundLeaseReservation
import io.github.lionelsy.zoteroreader.sync.transfer.ForegroundReservationScope
import io.github.lionelsy.zoteroreader.sync.transfer.PdfTransferCoordinator
import io.github.lionelsy.zoteroreader.sync.transfer.TransferCancelReason
import io.github.lionelsy.zoteroreader.sync.transfer.TransferKind
import io.github.lionelsy.zoteroreader.sync.transfer.TransferQueueSnapshot
import io.github.lionelsy.zoteroreader.ui.transfer.BatchDownloadConfirmState
import io.github.lionelsy.zoteroreader.ui.transfer.translationBatchSummary
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineExceptionHandler
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * Owns collection prefetch and the translation batch confirmation flow: planning, debounced
 * policy updates, explicit confirmation, execution and cancellation, plus the transfer-queue
 * entries the docked bar invokes. Every dependency is a value, flow or lambda resolved by the
 * ViewModel; the constructor touches no preference, database or string resource.
 */
internal class TranslationBatchController(
    private val scope: CoroutineScope,
    private val safeHandler: CoroutineExceptionHandler,
    private val strings: () -> AppStrings,
    private val snackbarQueue: SnackbarQueue,
    private val libraryDao: () -> LibraryDao,
    private val pdfCache: () -> PdfCacheService,
    private val oneDriveFiles: () -> OneDriveFileService,
    private val prefs: () -> AppPreferences,
    private val settings: StateFlow<AppSettingsSnapshot>,
    private val localFolderStatus: StateFlow<LocalMirrorStatus>,
    private val selectedItemKeys: StateFlow<Set<String>>,
    private val pdfSession: StateFlow<PdfDocumentSession?>,
    private val prefetchState: MutableStateFlow<CollectionPrefetchState?>,
    private val activePrefetchJob: () -> Job?,
    private val setActivePrefetchJob: (Job?) -> Unit,
    private val libraryEpoch: () -> Long,
    private val isStaleClearEpoch: (Long) -> Boolean,
    private val launchWriter: (name: String, attachmentKey: String?, block: suspend () -> Unit) -> Job,
    private val emitSnackbar: (String) -> Unit,
    private val formatAttachmentError: (Throwable) -> String,
    private val showAttachmentFailure: (String?, Throwable) -> Unit,
    private val showOneDriveNotReady: () -> Unit,
    private val showLocalFolderUnavailable: (LocalMirrorStatus) -> Unit,
    private val refreshCacheStats: () -> Unit,
    private val rejectWhileBusy: () -> Boolean,
    private val hasOneDriveSource: () -> Boolean,
    private val hasLocalFolderSource: () -> Boolean,
    private val isOneDriveOrMirrorConfigured: () -> Boolean,
    private val exitListSelection: () -> Unit,
    private val scheduleOfflineTruthRefreshAfterStops: (Job?, String?) -> Unit,
    private val transferQueueSlot: StateFlow<TransferQueueSnapshot>,
    private val runtimeCoordinator: () -> PdfTransferCoordinator?,
    private val transferCoordinator: () -> PdfTransferCoordinator?
) {
    private val _batchConfirmState = MutableStateFlow<BatchDownloadConfirmState?>(null)
    val batchConfirmState: StateFlow<BatchDownloadConfirmState?> = _batchConfirmState.asStateFlow()

    private var batchConfirmRequest: TranslationBatchRequest? = null
    private val batchConfirmGate = BatchConfirmGate()
    private var batchConfirmDebounceJob: Job? = null
    private var activeTranslationBatchJob: Job? = null
    private var activeTranslationBatchId: String? = null
    private var activeCollectionBatchId: String? = null
    private val collectionBatchIds = HashMap<String, String>()

    private fun launchClearableWriter(
        name: String,
        attachmentKey: String? = null,
        block: suspend () -> Unit
    ): Job = launchWriter(name, attachmentKey, block)

    fun prefetchCollection(collectionKey: String, collectionName: String) {
        if (rejectWhileBusy()) return
        if (!isOneDriveOrMirrorConfigured()) {
            showPrefetchSourceUnavailable()
            return
        }
        val service = pdfCache() as? TranslationBatchPrefetchService
        if (service == null) {
            legacyPrefetchCollection(collectionKey, collectionName)
            return
        }
        if (isTranslationBatchRunning()) {
            emitSnackbar(strings()[R.string.viewmodel_prefetch_already_running])
            return
        }
        openTranslationBatchForCollection(service, collectionKey, collectionName)
    }

    /** Opens the shared translation-batch confirm card for the current list selection. */
    fun openTranslationBatchForSelection() {
        if (rejectWhileBusy()) return
        val keys = selectedItemKeys.value.toList()
        if (keys.isEmpty()) return
        if (!isOneDriveOrMirrorConfigured()) {
            showPrefetchSourceUnavailable()
            return
        }
        val service = pdfCache() as? TranslationBatchPrefetchService
        if (service == null) {
            emitSnackbar(strings()[R.string.translation_batch_failed_prefix])
            return
        }
        if (isTranslationBatchRunning()) {
            emitSnackbar(strings()[R.string.viewmodel_prefetch_already_running])
            return
        }
        dismissBatchConfirm()
        val startedEpoch = libraryEpoch()
        val requestId = batchConfirmGate.begin(startedEpoch)
        val sourceLabel = strings().format(R.string.transfer_batch_label_selected, keys.size.toString())
        startBatchPlanning(
            requestId = requestId,
            startedEpoch = startedEpoch,
            sourceLabel = sourceLabel,
            originCollectionKey = null,
            originCollectionName = null,
            service = service,
            loadRequest = { loadSelectedBatchRequest(keys) }
        )
    }

    private fun openTranslationBatchForCollection(
        service: TranslationBatchPrefetchService,
        collectionKey: String,
        collectionName: String
    ) {
        dismissBatchConfirm()
        val startedEpoch = libraryEpoch()
        val requestId = batchConfirmGate.begin(startedEpoch)
        startBatchPlanning(
            requestId = requestId,
            startedEpoch = startedEpoch,
            sourceLabel = collectionName,
            originCollectionKey = collectionKey,
            originCollectionName = collectionName,
            service = service,
            loadRequest = { loadCollectionBatchRequest(collectionKey) }
        )
    }

    private fun startBatchPlanning(
        requestId: Long,
        startedEpoch: Long,
        sourceLabel: String,
        originCollectionKey: String?,
        originCollectionName: String?,
        service: TranslationBatchPrefetchService,
        loadRequest: suspend () -> TranslationBatchRequest
    ) {
        val localOnly = prefetchLocalOnly(hasOneDriveSource(), hasLocalFolderSource())
        scope.launch(safeHandler) {
            try {
                val request = withContext(Dispatchers.IO) { loadRequest() }
                if (!batchConfirmGate.isCurrent(requestId, startedEpoch, isStaleClearEpoch(startedEpoch))) {
                    return@launch
                }
                val planResult = withContext(Dispatchers.IO) {
                    service.planTranslationBatch(request, localOnly)
                }
                if (!batchConfirmGate.isCurrent(requestId, startedEpoch, isStaleClearEpoch(startedEpoch))) {
                    return@launch
                }
                planResult.fold(
                    onSuccess = { plan ->
                        batchConfirmRequest = request
                        _batchConfirmState.value = BatchDownloadConfirmState(
                            requestId = requestId,
                            sourceLabel = sourceLabel,
                            plan = plan,
                            scope = request.policy.scope,
                            formatPreference = request.policy.formatPreference,
                            originCollectionKey = originCollectionKey,
                            originCollectionName = originCollectionName
                        )
                    },
                    onFailure = { error ->
                        batchConfirmRequest = null
                        _batchConfirmState.value = null
                        emitSnackbar(
                            strings().format(
                                R.string.batch_confirm_plan_failed,
                                formatAttachmentError(error)
                            )
                        )
                    }
                )
            } catch (ce: CancellationException) {
                throw ce
            } catch (t: Throwable) {
                if (batchConfirmGate.isCurrent(requestId, startedEpoch, isStaleClearEpoch(startedEpoch))) {
                    batchConfirmRequest = null
                    _batchConfirmState.value = null
                    emitSnackbar(
                        strings().format(
                            R.string.batch_confirm_plan_failed,
                            formatAttachmentError(t)
                        )
                    )
                }
            }
        }
    }

    private suspend fun loadSelectedBatchRequest(keys: List<String>): TranslationBatchRequest {
        val itemsByKey = libraryDao().getItemsByKeysChunked(keys).associateBy { it.key }
        val orderedItems = keys.map { key ->
            itemsByKey[key] ?: ItemEntity(
                key = key,
                itemType = "",
                title = "",
                deleted = true
            )
        }
        val attachmentsByItem = libraryDao()
            .getAttachmentsForItemsChunked(keys)
            .groupBy { it.parentItemKey.orEmpty() }
        val pairsByItem = libraryDao()
            .getBilingualPairsForItemsChunked(keys)
            .associateBy { it.itemKey }
        val preference = prefs().translationPdfFormatPreference
        return TranslationBatchRequest(
            papers = orderedItems.map { item ->
                TranslationPaperInput(
                    item = item,
                    attachments = attachmentsByItem[item.key].orEmpty(),
                    manualPair = pairsByItem[item.key]
                )
            },
            policy = TranslationSelectionPolicy(
                formatPreference = preference,
                scope = TranslationDownloadScope.TRANSLATIONS_ONLY
            )
        )
    }

    private suspend fun loadCollectionBatchRequest(collectionKey: String): TranslationBatchRequest {
        val collectionKeys = libraryDao().getCollectionTreeKeys(collectionKey)
            .ifEmpty { listOf(collectionKey) }
        val attachmentsByItem = libraryDao()
            .getPdfAttachmentsInCollections(collectionKeys)
            .filter { !it.isDeleted && it.isPdf() && !it.parentItemKey.isNullOrBlank() }
            .groupBy { it.parentItemKey.orEmpty() }
        val orderedKeys = attachmentsByItem.keys.toList()
        val itemsByKey = libraryDao().getItemsByKeysChunked(orderedKeys).associateBy { it.key }
        val pairsByItem = libraryDao()
            .getBilingualPairsForItemsChunked(orderedKeys)
            .associateBy { it.itemKey }
        val preference = prefs().translationPdfFormatPreference
        return TranslationBatchRequest(
            papers = orderedKeys.mapNotNull { key ->
                val item = itemsByKey[key] ?: return@mapNotNull null
                TranslationPaperInput(
                    item = item,
                    attachments = attachmentsByItem[key].orEmpty(),
                    manualPair = pairsByItem[key]
                )
            },
            policy = TranslationSelectionPolicy(
                formatPreference = preference,
                scope = TranslationDownloadScope.TRANSLATIONS_ONLY
            )
        )
    }

    /** Temporary scope pill on the confirm card; debounced recomputation never auto-starts. */
    fun updateBatchConfirmScope(scope: TranslationDownloadScope) {
        val state = _batchConfirmState.value ?: return
        updateBatchConfirmPolicy(scope = scope, formatPreference = state.formatPreference)
    }

    /** Temporary format-priority pill on the confirm card; does not write back to Settings. */
    fun updateBatchConfirmFormatPreference(preference: TranslationFormatPreference) {
        val state = _batchConfirmState.value ?: return
        updateBatchConfirmPolicy(scope = state.scope, formatPreference = preference)
    }

    private fun updateBatchConfirmPolicy(
        scope: TranslationDownloadScope,
        formatPreference: TranslationFormatPreference
    ) {
        val current = _batchConfirmState.value ?: return
        if (current.scope == scope && current.formatPreference == formatPreference) return
        val request = batchConfirmRequest ?: return
        val service = pdfCache() as? TranslationBatchPrefetchService ?: return
        val updatedRequest = request.copy(
            policy = TranslationSelectionPolicy(
                formatPreference = formatPreference,
                scope = scope
            )
        )
        batchConfirmDebounceJob?.cancel()
        val startedEpoch = libraryEpoch()
        val requestId = batchConfirmGate.begin(startedEpoch)
        val localOnly = prefetchLocalOnly(hasOneDriveSource(), hasLocalFolderSource())
        _batchConfirmState.value = current.copy(
            requestId = requestId,
            scope = scope,
            formatPreference = formatPreference,
            updating = true,
            errorMessage = null
        )
        batchConfirmDebounceJob = this.scope.launch(safeHandler) {
            delay(BATCH_CONFIRM_DEBOUNCE_MS)
            if (!batchConfirmGate.isCurrent(requestId, startedEpoch, isStaleClearEpoch(startedEpoch))) {
                return@launch
            }
            val planResult = try {
                withContext(Dispatchers.IO) {
                    service.planTranslationBatch(updatedRequest, localOnly)
                }
            } catch (ce: CancellationException) {
                throw ce
            } catch (t: Throwable) {
                Result.failure(t)
            }
            if (!batchConfirmGate.isCurrent(requestId, startedEpoch, isStaleClearEpoch(startedEpoch))) {
                return@launch
            }
            planResult.fold(
                onSuccess = { plan ->
                    batchConfirmRequest = updatedRequest
                    _batchConfirmState.value = _batchConfirmState.value
                        ?.takeIf { it.requestId == requestId }
                        ?.copy(plan = plan, updating = false, errorMessage = null)
                },
                onFailure = { error ->
                    _batchConfirmState.value = _batchConfirmState.value
                        ?.takeIf { it.requestId == requestId }
                        ?.copy(
                            updating = false,
                            errorMessage = strings().format(
                                R.string.batch_confirm_plan_failed,
                                formatAttachmentError(error)
                            )
                        )
                }
            )
        }
    }

    /** Explicit user confirmation only: no policy change or timer ever starts a batch. */
    fun confirmBatchDownload() {
        if (rejectWhileBusy()) return
        val state = _batchConfirmState.value ?: return
        if (!batchConfirmGate.canConfirm(state.requestId)) return
        if (!state.canStart) return
        val request = batchConfirmRequest ?: return
        val service = pdfCache() as? TranslationBatchPrefetchService ?: return
        if (isTranslationBatchRunning()) {
            emitSnackbar(strings()[R.string.viewmodel_prefetch_already_running])
            return
        }
        val startedEpoch = libraryEpoch()
        val batchId = "translation-batch-${state.requestId}-$startedEpoch"
        val execution = TranslationBatchExecutionRequest(
            targets = state.plan.downloadTargets,
            policy = TranslationSelectionPolicy(
                formatPreference = state.formatPreference,
                scope = state.scope
            ),
            batchId = batchId,
            batchLabel = state.sourceLabel,
            localOnly = prefetchLocalOnly(hasOneDriveSource(), hasLocalFolderSource()),
            protectedAttachmentKey = pdfSession.value?.activeAttachment?.key,
            protectedAttachmentKeyProvider = { pdfSession.value?.activeAttachment?.key },
            maxNewCacheBytes = state.plan.downloadBudgetBytes,
            selectedPaperCount = state.plan.selectedPaperCount,
            noTranslationPapers = state.plan.papersWithoutTranslation,
            ambiguousPapers = state.plan.papersAmbiguous,
            alreadyOfflineFiles = state.plan.alreadyOfflineFiles,
            alreadyOfflinePapers = state.plan.papersAlreadyOffline
        )
        val originCollectionKey = state.originCollectionKey
        val originCollectionName = state.originCollectionName
        val sourceLabel = state.sourceLabel
        dismissBatchConfirm()
        if (originCollectionKey == null) {
            exitListSelection()
        }
        val reservation: ForegroundLeaseReservation? = if (execution.targets.isNotEmpty()) {
            transferCoordinator()?.reserveForegroundLease()
        } else {
            null
        }
        val reservationScope = ForegroundReservationScope(reservation)
        try {
            startTranslationBatchExecution(
                service = service,
                execution = execution,
                sourceLabel = sourceLabel,
                originCollectionKey = originCollectionKey,
                originCollectionName = originCollectionName,
                startedEpoch = startedEpoch,
                reservationScope = reservationScope
            )
        } catch (t: Throwable) {
            reservationScope.close()
            throw t
        }
    }

    private fun startTranslationBatchExecution(
        service: TranslationBatchPrefetchService,
        execution: TranslationBatchExecutionRequest,
        sourceLabel: String,
        originCollectionKey: String?,
        originCollectionName: String?,
        startedEpoch: Long,
        reservationScope: ForegroundReservationScope
    ) {
        val batchId = execution.batchId.orEmpty()
        val job = launchClearableWriter(name = "translation-batch:$batchId") {
            reservationScope.runBatch {
                if (originCollectionKey != null) {
                    prefetchState.value = CollectionPrefetchState(
                        collectionKey = originCollectionKey,
                        collectionName = originCollectionName ?: sourceLabel,
                        completed = 0,
                        total = 0
                    )
                }
                val result = service.prefetchTranslationBatch(
                    request = execution,
                    onProgress = { completed, total, _ ->
                        if (!isStaleClearEpoch(startedEpoch) && originCollectionKey != null) {
                            prefetchState.value = CollectionPrefetchState(
                                collectionKey = originCollectionKey,
                                collectionName = originCollectionName ?: sourceLabel,
                                completed = completed,
                                total = total
                            )
                        }
                    },
                    onItemState = {}
                )
                if (isStaleClearEpoch(startedEpoch)) return@runBatch
                if (originCollectionKey != null) prefetchState.value = null
                result.onSuccess { report ->
                    emitSnackbar(translationBatchSummary(sourceLabel, report, strings()))
                    refreshCacheStats()
                }.onFailure { error ->
                    if (error !is CancellationException) {
                        showAttachmentFailure(
                            strings()[R.string.translation_batch_failed_prefix],
                            error
                        )
                    }
                }
            }
        }
        activeTranslationBatchJob = job
        activeTranslationBatchId = batchId
        if (originCollectionKey != null) {
            collectionBatchIds[originCollectionKey] = batchId
            activeCollectionBatchId = batchId
        }
        setActivePrefetchJob(job)
        job.invokeOnCompletion {
            reservationScope.close()
            if (activeTranslationBatchJob === job) {
                activeTranslationBatchJob = null
                activeTranslationBatchId = null
            }
            if (originCollectionKey != null && collectionBatchIds[originCollectionKey] == batchId) {
                collectionBatchIds.remove(originCollectionKey)
                if (activeCollectionBatchId == batchId) activeCollectionBatchId = null
            }
            if (activePrefetchJob() === job) setActivePrefetchJob(null)
        }
    }

    private fun isTranslationBatchRunning(): Boolean {
        if (activeTranslationBatchJob?.isActive == true) return true
        val queue = runtimeCoordinator()?.queue?.value ?: transferQueueSlot.value
        return queue.items.any { item ->
            (item.kind == TransferKind.TRANSLATION_BATCH ||
                item.kind == TransferKind.COLLECTION_PREFETCH) &&
                (item.state == io.github.lionelsy.zoteroreader.sync.transfer.TransferItemState.QUEUED ||
                    item.state == io.github.lionelsy.zoteroreader.sync.transfer.TransferItemState.RUNNING)
        }
    }

    private fun legacyPrefetchCollection(collectionKey: String, collectionName: String) {
        if (isPrefetchBusy()) {
            emitSnackbar(strings()[R.string.viewmodel_prefetch_already_running])
            return
        }
        val startedEpoch = libraryEpoch()
        // A newly requested prefetch supersedes an unanswered over-limit prompt.
        snackbarQueue.removeTopic(PREFETCH_LIMIT_PROMPT_TOPIC)
        val job = launchClearableWriter(name = "pdf-prefetch:$collectionKey") {
            val plan = planPrefetchOrNull(collectionKey)
            if (isStaleClearEpoch(startedEpoch)) return@launchClearableWriter
            if (plan != null && plan.exceedsCacheLimit) {
                snackbarQueue.enqueue(
                    UiSnackbar(
                        message = prefetchLimitPromptMessage(collectionName, plan, strings()),
                        actionLabel = strings()[R.string.viewmodel_prefetch_limit_continue],
                        action = {
                            startConfirmedPrefetch(
                                collectionKey = collectionKey,
                                collectionName = collectionName,
                                startedEpoch = startedEpoch,
                                maxNewCacheBytes = plan.downloadBudgetBytes
                            )
                        },
                        persistent = true,
                        mustRead = true,
                        topic = PREFETCH_LIMIT_PROMPT_TOPIC
                    )
                )
                return@launchClearableWriter
            }
            runPrefetchCollection(
                collectionKey = collectionKey,
                collectionName = collectionName,
                startedEpoch = startedEpoch,
                maxNewCacheBytes = plan?.downloadBudgetBytes
            )
        }
        setActivePrefetchJob(job)
        job.invokeOnCompletion {
            if (activePrefetchJob() === job) setActivePrefetchJob(null)
        }
    }

    private fun isPrefetchBusy(): Boolean =
        prefetchState.value != null ||
            activePrefetchJob()?.isActive == true ||
            activeTranslationBatchJob?.isActive == true

    private fun showPrefetchSourceUnavailable() {
        if (settings.value.localStorageMirrorPath.isNotBlank()) {
            showLocalFolderUnavailable(localFolderStatus.value)
        } else {
            showOneDriveNotReady()
        }
    }

    private suspend fun planPrefetchOrNull(collectionKey: String): PrefetchPlan? {
        val preflight = pdfCache() as? PrefetchPreflightService ?: return null
        return try {
            preflight.planPrefetch(
                collectionKey = collectionKey,
                includeSubcollections = true,
                localOnly = prefetchLocalOnly(hasOneDriveSource(), hasLocalFolderSource())
            ).getOrNull()
        } catch (ce: CancellationException) {
            throw ce
        } catch (_: Throwable) {
            null
        }
    }

    /**
     * Runs the prefetch the user confirmed after the over-limit prompt. The prompt may have waited
     * a long time, so the clear generation, busy gate, configured source and remaining cache
     * budget are checked again before anything downloads.
     */
    private fun startConfirmedPrefetch(
        collectionKey: String,
        collectionName: String,
        startedEpoch: Long,
        maxNewCacheBytes: Long?
    ) {
        if (isStaleClearEpoch(startedEpoch)) return
        if (rejectWhileBusy()) return
        if (!isOneDriveOrMirrorConfigured()) {
            showPrefetchSourceUnavailable()
            return
        }
        if (isPrefetchBusy()) {
            emitSnackbar(strings()[R.string.viewmodel_prefetch_already_running])
            return
        }
        snackbarQueue.removeTopic(PREFETCH_LIMIT_PROMPT_TOPIC)
        val job = launchClearableWriter(name = "pdf-prefetch:$collectionKey") {
            // The cache may have grown while the prompt waited; recompute the plan so the batch is
            // bounded by the space free now instead of the snapshot shown when it was queued.
            val freshPlan = planPrefetchOrNull(collectionKey)
            if (isStaleClearEpoch(startedEpoch)) return@launchClearableWriter
            val freshBudget = if (freshPlan != null) freshPlan.downloadBudgetBytes else maxNewCacheBytes
            runPrefetchCollection(
                collectionKey = collectionKey,
                collectionName = collectionName,
                startedEpoch = startedEpoch,
                maxNewCacheBytes = freshBudget
            )
        }
        setActivePrefetchJob(job)
        job.invokeOnCompletion {
            if (activePrefetchJob() === job) setActivePrefetchJob(null)
        }
    }

    private suspend fun runPrefetchCollection(
        collectionKey: String,
        collectionName: String,
        startedEpoch: Long,
        maxNewCacheBytes: Long?
    ) {
        val protectedKey = pdfSession.value?.activeAttachment?.key
        prefetchState.value = CollectionPrefetchState(
            collectionKey = collectionKey,
            collectionName = collectionName,
            completed = 0,
            total = 0
        )
        val onProgress: (Int, Int) -> Unit = { completed, total ->
            // A cancelled prefetch can still be finishing its current attachment; never
            // let that late callback put the progress card back after the wipe.
            if (!isStaleClearEpoch(startedEpoch)) {
                prefetchState.value = CollectionPrefetchState(
                    collectionKey = collectionKey,
                    collectionName = collectionName,
                    completed = completed,
                    total = total
                )
            }
        }
        val reportService = pdfCache() as? PrefetchReportService
        val result: Result<PrefetchReport> = if (reportService != null) {
            reportService.prefetchCollectionWithReport(
                collectionKey = collectionKey,
                includeSubcollections = true,
                protectedAttachmentKey = protectedKey,
                // Same source decision as `resolveAttachmentFile`: a folder without a OneDrive
                // source is the batch's only source (PrefetchReportService.localOnly).
                localOnly = prefetchLocalOnly(hasOneDriveSource(), hasLocalFolderSource()),
                maxNewCacheBytes = maxNewCacheBytes,
                onProgress = onProgress
            )
        } else {
            pdfCache().prefetchCollection(
                collectionKey = collectionKey,
                includeSubcollections = true,
                onProgress = onProgress
            ).map { count ->
                // Unknown breakdown for a plain service: report the terminal count it returned
                // as retained cache and leave eviction/failure unreported.
                PrefetchReport(
                    retainedCache = count,
                    mirrored = 0,
                    evicted = 0,
                    failed = 0,
                    total = count
                )
            }
        }
        if (isStaleClearEpoch(startedEpoch)) return
        prefetchState.value = null
        completePrefetchRun(
            collectionName = collectionName,
            result = result,
            isStaleEpoch = { isStaleClearEpoch(startedEpoch) },
            strings = strings(),
            emitSnackbar = emitSnackbar,
            onSuccess = {
                refreshCacheStats()
            },
            onFailure = { prefix, error ->
                showAttachmentFailure(prefix, error)
            }
        )
    }

    fun cancelCollectionPrefetch() {
        val job = activePrefetchJob()
        val collectionBatchId = activeCollectionBatchId
        val coordinator = transferCoordinator()
        if (collectionBatchId != null && coordinator != null) {
            coordinator.cancelBatch(collectionBatchId)
        } else if (job != null) {
            // Stop only the operations owned by this prefetch job; a reader open queued behind one
            // of its downloads for the same attachment stays alive.
            (oneDriveFiles() as? ScopedDownloadCanceller)?.cancelOperationsOwnedBy(job)
        }
        job?.cancel()
        if (job != null && activePrefetchJob() === job) setActivePrefetchJob(null)
        if (collectionBatchId != null) activeCollectionBatchId = null
        prefetchState.value = null
        refreshCacheStats()
        if (job != null) {
            scheduleOfflineTruthRefreshAfterStops(job, null)
        }
        emitSnackbar(strings()[R.string.viewmodel_prefetch_cancelled])
    }

    fun cancelTransferBatch(batchId: String) {
        transferCoordinator()?.cancelBatch(batchId)
    }

    fun cancelAllTransfers() {
        transferCoordinator()?.cancelAll(TransferCancelReason.USER)
    }

    fun cancelTransferItem(transferId: String) {
        transferCoordinator()?.cancelItem(transferId, TransferCancelReason.USER)
    }

    fun retryTransferItem(transferId: String) {
        transferCoordinator()?.retryItem(transferId)
    }

    fun clearFinishedTransfers() {
        transferCoordinator()?.clearFinished()
    }

    fun consumeTransferNotice(id: Long): Boolean =
        runtimeCoordinator()?.consumeNotice(id) ?: false

    fun dismissBatchConfirm() {
        batchConfirmGate.dismiss()
        batchConfirmDebounceJob?.cancel()
        batchConfirmDebounceJob = null
        batchConfirmRequest = null
        _batchConfirmState.value = null
    }
}
