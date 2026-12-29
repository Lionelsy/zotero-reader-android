package io.github.lionelsy.zoteroreader.ui.pdf

import androidx.compose.foundation.lazy.LazyListLayoutInfo
import androidx.compose.foundation.lazy.LazyListState
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlin.math.abs

internal data class PageTransferState(
    val targetAttachmentKey: String,
    val sourcePageIndex: Int,
    val sourceTotalPages: Int
)

/**
 * The page transfer only belongs to the attachment it was recorded for. A transfer for another
 * target is dropped instead of landing an unrelated document on the wrong page.
 */
internal fun consumePageTransferForAttachment(
    pending: PageTransferState?,
    currentAttachmentKey: String
): PageTransferState? = pending?.takeIf { it.targetAttachmentKey == currentAttachmentKey }

/**
 * Holds the document open/close lifecycle around a native renderer handle:
 * - a new open closes the previous renderer first and publishes Loading before starting the open,
 * - the initial probe runs before Ready is published,
 * - an open that lost ownership (cancelled, stale or no longer active) closes its new renderer,
 * - disposing the composition closes the active renderer exactly once.
 */
internal class PdfDocumentRenderLifecycle<R : Any>(
    private val closeRenderer: (R) -> Unit
) {
    private var active: R? = null
    private var generation = 0L
    private var disposed = false

    val activeRenderer: R? get() = active

    /**
     * Closes the renderer still owned by this lifecycle without disposing the lifecycle: later
     * openDocument calls keep working. It does not cancel or intercept an in-flight openDocument:
     * if called while open()/probe() is suspended, active is still null, so the call is a no-op
     * and the pending open still publishes Ready when it returns. Use dispose() to invalidate an
     * in-flight open.
     */
    fun closeActive() {
        val current = active ?: return
        active = null
        closeRenderer(current)
    }

    /**
     * Called when the composition leaves (or the lifecycle identity changes): marks this
     * lifecycle disposed and closes the currently active renderer, regardless of what the caller
     * captured. Idempotent; after dispose() an openDocument call no longer starts an open.
     */
    fun dispose() {
        disposed = true
        closeActive()
    }

    suspend fun openDocument(
        onLoading: () -> Unit,
        open: suspend () -> Result<R>,
        probe: suspend (R) -> Unit,
        isActive: suspend () -> Boolean,
        onError: (Throwable?) -> Unit,
        onReady: (R) -> Unit
    ) {
        if (disposed) return
        generation++
        val attempt = generation
        val previous = active
        active = null
        if (previous != null) closeRenderer(previous)
        onLoading()
        val result = open()
        if (disposed || attempt != generation || !isActive()) {
            result.getOrNull()?.let(closeRenderer)
            return
        }
        val opened = result.getOrNull()
        if (opened == null) {
            onError(result.exceptionOrNull())
            return
        }
        try {
            probe(opened)
        } catch (ce: CancellationException) {
            closeRenderer(opened)
            throw ce
        } catch (_: Throwable) {
            // Metrics are best effort; the visible page still probes on demand.
        }
        if (disposed || attempt != generation || !isActive()) {
            closeRenderer(opened)
            return
        }
        active = opened
        onReady(opened)
    }

    fun closeIfCurrent(renderer: R?) {
        if (renderer == null) return
        if (active === renderer) {
            active = null
            closeRenderer(renderer)
        }
    }
}

/**
 * Resolved restore/visible page for the open probe, built from the resolved landing page by the
 * open seam.
 */
internal class PdfInitialProbeTarget private constructor(val pageIndex: Int) {
    companion object {
        internal fun fromLandingPage(initialPage: Int): PdfInitialProbeTarget =
            PdfInitialProbeTarget(initialPage)
    }
}

/**
 * Resolved background-probe start page. It can only be derived from the viewport geometry so the
 * viewer cannot hand the probe a hard-coded page.
 */
internal class PdfNearbyProbeStart private constructor(val pageIndex: Int) {
    companion object {
        internal fun fromViewport(
            firstVisibleItemIndex: Int,
            layoutInfo: LazyListLayoutInfo,
            pageCount: Int,
            isTwoPageSpread: Boolean,
            zoomScale: Float = 1f,
            zoomOffsetY: Float = 0f,
            anchorPageIndex: Int = -1,
            programmaticAnchorPageIndex: Int = -1
        ): PdfNearbyProbeStart {
            val centeredRowIndex = resolveCenteredRowIndex(
                firstVisibleItemIndex = firstVisibleItemIndex,
                layoutInfo = layoutInfo,
                zoomScale = zoomScale,
                zoomOffsetY = zoomOffsetY
            )
            return PdfNearbyProbeStart(
                resolveCurrentPageIndex(
                    centeredRowIndex = centeredRowIndex,
                    pageCount = pageCount,
                    isTwoPageSpread = isTwoPageSpread,
                    anchorPageIndex = anchorPageIndex,
                    programmaticAnchorPageIndex = programmaticAnchorPageIndex
                )
            )
        }
    }
}

/** Renderer operations the viewer's open and background-probe paths need without Android. */
internal interface PdfMetricProbeHandle {
    suspend fun probeInitialPageMetrics(target: PdfInitialProbeTarget)
    suspend fun probeNearbyPageMetrics(start: PdfNearbyProbeStart)
}

/** Routes the viewer's metric probes to the open [PdfPageRenderer]. */
internal class PdfPageRendererMetricProbe(
    private val renderer: PdfPageRenderer
) : PdfMetricProbeHandle {
    override suspend fun probeInitialPageMetrics(target: PdfInitialProbeTarget) {
        renderer.probeInitialPageMetrics(target)
    }

    override suspend fun probeNearbyPageMetrics(start: PdfNearbyProbeStart) {
        renderer.probeNearbyPageMetrics(start)
    }
}

/**
 * Opens a document through [lifecycle] and probes [initialPage] before Ready is published. The
 * page choice lives in this production seam so the open call site only forwards its restore page.
 */
internal suspend fun <R : Any> openPdfDocumentProbingInitialPage(
    lifecycle: PdfDocumentRenderLifecycle<R>,
    initialPage: Int,
    probeHandle: (R) -> PdfMetricProbeHandle,
    onLoading: () -> Unit,
    open: suspend () -> Result<R>,
    isActive: suspend () -> Boolean,
    onError: (Throwable?) -> Unit,
    onReady: (R) -> Unit
) {
    lifecycle.openDocument(
        onLoading = onLoading,
        open = open,
        probe = { opened ->
            probeHandle(opened).probeInitialPageMetrics(
                PdfInitialProbeTarget.fromLandingPage(initialPage)
            )
        },
        isActive = isActive,
        onError = onError,
        onReady = onReady
    )
}

/**
 * Per-page render state keyed by the renderer instance and page index, plus the render/prefetch
 * jobs working on that key. Switching to another renderer or page cancels the old jobs and
 * returns a blank state, so the previous attachment's bitmap, aspect ratio, failure marker and
 * retry counter cannot survive the switch.
 */
internal class PdfPageRenderSession<R : Any, B : Any> {
    data class State<T>(
        val aspectRatio: Float = 0f,
        val bitmap: T? = null,
        val renderFailed: Boolean = false,
        val retryNonce: Int = 0
    )

    private val _state = MutableStateFlow(State<B>())
    val state: StateFlow<State<B>> = _state.asStateFlow()

    private var renderer: R? = null
    private var pageIndex: Int = -1
    private var renderJob: Job? = null
    private var prefetchJob: Job? = null

    fun bind(renderer: R, pageIndex: Int, aspectRatio: Float, bitmap: B?): State<B> {
        if (this.renderer === renderer && this.pageIndex == pageIndex) return _state.value
        cancelJobs()
        this.renderer = renderer
        this.pageIndex = pageIndex
        val fresh = State(aspectRatio = aspectRatio, bitmap = bitmap)
        _state.value = fresh
        return fresh
    }

    fun update(renderer: R, pageIndex: Int, transform: (State<B>) -> State<B>) {
        if (this.renderer !== renderer || this.pageIndex != pageIndex) return
        _state.value = transform(_state.value)
    }

    fun retry(renderer: R, pageIndex: Int) {
        if (this.renderer === renderer && this.pageIndex == pageIndex) {
            _state.value = _state.value.copy(retryNonce = _state.value.retryNonce + 1)
        }
    }

    fun attachRenderJob(renderer: R, pageIndex: Int, job: Job) {
        if (this.renderer !== renderer || this.pageIndex != pageIndex) {
            job.cancel()
            return
        }
        renderJob?.cancel()
        renderJob = job
    }

    fun attachPrefetchJob(renderer: R, pageIndex: Int, job: Job) {
        if (this.renderer !== renderer || this.pageIndex != pageIndex) {
            job.cancel()
            return
        }
        prefetchJob?.cancel()
        prefetchJob = job
    }

    // Disposes the session: cancels in-flight jobs and drops the strong bitmap reference.
    // aspectRatio, renderFailed and retryNonce stay untouched (layout height / retry state).
    fun release() {
        cancelJobs()
        clearBitmapState()
    }
    // Cancels attached render/prefetch jobs and drops the strong bitmap reference of a still-composed
    // session (page left the transformed visible window) without tearing it down; identity-guarded.
    fun clearBitmap(renderer: R, pageIndex: Int) {
        if (this.renderer !== renderer || this.pageIndex != pageIndex) return
        cancelJobs()
        clearBitmapState()
    }
    private fun clearBitmapState() {
        val current = _state.value
        if (current.bitmap != null) _state.value = current.copy(bitmap = null)
    }
    private fun cancelJobs() {
        renderJob?.cancel()
        prefetchJob?.cancel()
        renderJob = null
        prefetchJob = null
    }
}

/**
 * Optimistic attachment-switch indicator state. A change of the active attachment clears both the
 * pending target and the published progress key, so the previous attachment's spinner cannot stay.
 */
internal class PdfAttachmentSwitchUiState {
    data class State(
        val pendingSwitchKey: String? = null,
        val progressShownForKey: String? = null
    )

    private val _state = MutableStateFlow(State())
    val state: StateFlow<State> = _state.asStateFlow()
    val pendingSwitchKey: String? get() = _state.value.pendingSwitchKey
    val progressShownForKey: String? get() = _state.value.progressShownForKey

    fun onActiveAttachmentChanged() {
        _state.value = State()
    }

    fun requestSwitch(targetKey: String) {
        _state.value = _state.value.copy(pendingSwitchKey = targetKey)
    }

    fun onFailedSwitch(failedSwitchKeys: Set<String>) {
        val requestedKey = _state.value.pendingSwitchKey ?: return
        if (requestedKey in failedSwitchKeys) {
            _state.value = _state.value.copy(pendingSwitchKey = null)
        }
    }

    fun onFailedKeysChanged(failedSwitchKeys: Set<String>) {
        onFailedSwitch(failedSwitchKeys)
    }

    fun onSwitchProgress(shownKey: String?, clearMatchingPending: Boolean = false) {
        if (shownKey != null) {
            _state.value = _state.value.copy(progressShownForKey = shownKey)
            return
        }
        val current = _state.value
        _state.value = current.copy(
            pendingSwitchKey = if (clearMatchingPending) null else current.pendingSwitchKey,
            progressShownForKey = null
        )
    }

    fun onSwitchingAttachmentChanged(switchingAttachmentKey: String?) {
        if (switchingAttachmentKey != null) {
            onSwitchProgress(switchingAttachmentKey)
            return
        }
        val current = _state.value
        val previous = current.progressShownForKey
        val clearMatchingPending = previous != null && current.pendingSwitchKey == previous
        onSwitchProgress(shownKey = null, clearMatchingPending = clearMatchingPending)
    }

    fun expirePending(requestedKey: String) {
        if (_state.value.pendingSwitchKey == requestedKey) {
            _state.value = _state.value.copy(pendingSwitchKey = null)
        }
    }
}

internal sealed interface PdfPrefetchAction {
    data class Touch(val pageIndex: Int) : PdfPrefetchAction
    data class Prefetch(val pageIndex: Int) : PdfPrefetchAction
}

/**
 * Plans one prefetch pass: every visible page is touched before any neighbour is warmed, and the
 * neighbour window is bounded by the bitmap cache budget using the largest visible page's size.
 */
internal fun planPrefetchActions(
    currentPageIndex: Int,
    pageCount: Int,
    isTwoPageSpread: Boolean,
    cacheCapacityBytes: Long,
    estimatedBitmapBytes: (pageIndex: Int) -> Long
): List<PdfPrefetchAction> {
    val visiblePages = visiblePageIndicesForPrefetch(
        currentPageIndex = currentPageIndex,
        pageCount = pageCount,
        isTwoPageSpread = isTwoPageSpread
    )
    val perPageBytes = visiblePages
        .maxOfOrNull { page -> estimatedBitmapBytes(page) }
        ?.coerceAtLeast(1L)
        ?: 1L
    val prefetchPageCount = planPrefetchPageCount(
        cacheCapacityBytes = cacheCapacityBytes,
        visiblePageBytes = perPageBytes,
        visiblePageCount = visiblePages.size
    )
    val availablePrefetchBytes =
        (cacheCapacityBytes - perPageBytes * visiblePages.size).coerceAtLeast(0L)
    val prefetchIndices = planPrefetchPagesWithinBudget(
        candidates = planPrefetchWindow(
            currentPageIndex = currentPageIndex,
            pageCount = pageCount,
            isTwoPageSpread = isTwoPageSpread,
            maxPages = prefetchPageCount
        ),
        availableBytes = availablePrefetchBytes,
        pageBytes = estimatedBitmapBytes
    )
    return buildList(visiblePages.size + prefetchIndices.size) {
        visiblePages.forEach { add(PdfPrefetchAction.Touch(it)) }
        prefetchIndices.forEach { add(PdfPrefetchAction.Prefetch(it)) }
    }
}

/**
 * Resolves the row covering the vertical center of the viewport, falling back to
 * [firstVisibleItemIndex] when no row is laid out yet.
 *
 * The viewer zooms and pans the list with a graphics layer around the viewport center, so the
 * screen-space center maps back to the unscaled layout coordinate
 * `layoutCenterY - zoomOffsetY / zoomScale`. The row that actually contains that point wins over
 * a shorter neighbouring row whose own center happens to be nearer; only when the point falls
 * between rows does the nearest row center decide. Non-finite or non-positive zoom values fall
 * back to an untransformed 1x viewport.
 */
internal fun resolveCenteredRowIndex(
    firstVisibleItemIndex: Int,
    layoutInfo: LazyListLayoutInfo,
    zoomScale: Float = 1f,
    zoomOffsetY: Float = 0f
): Int {
    val visibleRows = layoutInfo.visibleItemsInfo
    if (visibleRows.isEmpty()) return firstVisibleItemIndex
    val layoutCenterY = (layoutInfo.viewportStartOffset + layoutInfo.viewportEndOffset) / 2f
    val safeScale = if (zoomScale.isFinite() && zoomScale > 0f) zoomScale else 1f
    val safeOffsetY = if (zoomOffsetY.isFinite()) zoomOffsetY else 0f
    val visibleCenterY = layoutCenterY - safeOffsetY / safeScale
    val containingRow = visibleRows.firstOrNull { row ->
        row.size > 0 && visibleCenterY >= row.offset && visibleCenterY < row.offset + row.size
    }
    if (containingRow != null) return containingRow.index
    return visibleRows.minByOrNull { row ->
        val rowCenter = row.offset + row.size / 2f
        abs(rowCenter - visibleCenterY)
    }?.index ?: firstVisibleItemIndex
}

/**
 * Pixel delta to pass to `scrollBy` so the row of [targetRowIndex] is centred on the effective
 * visible center (`layoutCenterY - zoomOffsetY / zoomScale`). Rows that already cover that
 * center, tall rows, missing or zero-height rows and degenerate viewports return 0, matching
 * [resolveCenteredRowIndex]'s center mapping.
 */
internal fun resolveProgrammaticCenterScrollDelta(
    targetRowIndex: Int,
    layoutInfo: LazyListLayoutInfo,
    zoomScale: Float = 1f,
    zoomOffsetY: Float = 0f
): Float {
    val row = layoutInfo.visibleItemsInfo.firstOrNull { it.index == targetRowIndex } ?: return 0f
    if (row.size <= 0) return 0f
    val viewportStart = layoutInfo.viewportStartOffset.toFloat()
    val viewportEnd = layoutInfo.viewportEndOffset.toFloat()
    if (viewportEnd <= viewportStart) return 0f
    val layoutCenterY = (viewportStart + viewportEnd) / 2f
    val safeScale = if (zoomScale.isFinite() && zoomScale > 0f) zoomScale else 1f
    val safeOffsetY = if (zoomOffsetY.isFinite()) zoomOffsetY else 0f
    val visibleCenterY = layoutCenterY - safeOffsetY / safeScale
    val rowStart = row.offset.toFloat()
    val rowEnd = rowStart + row.size.toFloat()
    if (visibleCenterY >= rowStart && visibleCenterY < rowEnd) return 0f
    val delta = (rowStart + row.size / 2f) - visibleCenterY
    return if (delta.isFinite()) delta else 0f
}

/**
 * True when [current] is a different layout instance than [before] and already contains
 * [targetRowIndex]; the pre-scroll layout instance is stale even when it already lists the row.
 */
internal fun isProgrammaticLayoutRefreshed(
    before: LazyListLayoutInfo?,
    current: LazyListLayoutInfo,
    targetRowIndex: Int
): Boolean = current !== before && current.visibleItemsInfo.any { it.index == targetRowIndex }

/**
 * Maps the row covering the viewport center to the 0-based page index. In two-page spread mode
 * each row holds two pages, and the result is clamped to the document.
 *
 * [anchorPageIndex] keeps the explicit open/jump target page while that page belongs to the
 * centered spread row: landing on or jumping to an odd page in a spread therefore reports the
 * original page instead of degrading to the left page. Leaving the row reports that row's left
 * page, while the anchor itself stays put, so scrolling back to the anchored row reports the
 * original page again. The default `-1` means no anchor and matches the left-page behaviour.
 *
 * [programmaticAnchorPageIndex] is the currently active programmatic target page; while it lies
 * inside the document it wins over the centred row. On short single pages
 * `anchorPageIndex <= centeredRowIndex` keeps the target page through a top-aligned landing (an
 * anchor before or above the centred row is not pulled back, preserving `anchor=7, centered=3 → 3`).
 */
internal fun resolveCurrentPageIndex(
    centeredRowIndex: Int,
    pageCount: Int,
    isTwoPageSpread: Boolean,
    anchorPageIndex: Int = -1,
    programmaticAnchorPageIndex: Int = -1
): Int {
    if (pageCount <= 0) return 0
    val lastPage = (pageCount - 1).coerceAtLeast(0)
    if (programmaticAnchorPageIndex in 0..lastPage) return programmaticAnchorPageIndex
    if (!isTwoPageSpread) {
        if (anchorPageIndex in 0..lastPage && anchorPageIndex <= centeredRowIndex) {
            return anchorPageIndex
        }
        return centeredRowIndex.coerceIn(0, lastPage)
    }
    val rawLeftPage = centeredRowIndex * 2
    if (anchorPageIndex in rawLeftPage..(rawLeftPage + 1) && anchorPageIndex in 0..lastPage) {
        return anchorPageIndex
    }
    return rawLeftPage.coerceIn(0, lastPage)
}

/**
 * Background metric probing starts at the page under the viewport center instead of sweeping
 * from cover 0. Zoom/pan and the spread anchor use the same defaults as the viewer's page
 * resolution so the probe and the recorded page agree.
 */
internal suspend fun probeNearbyMetricsForViewport(
    firstVisibleItemIndex: Int,
    layoutInfo: LazyListLayoutInfo,
    pageCount: Int,
    isTwoPageSpread: Boolean,
    probeHandle: PdfMetricProbeHandle,
    zoomScale: Float = 1f,
    zoomOffsetY: Float = 0f,
    anchorPageIndex: Int = -1,
    programmaticAnchorPageIndex: Int = -1
) {
    probeHandle.probeNearbyPageMetrics(
        PdfNearbyProbeStart.fromViewport(
            firstVisibleItemIndex = firstVisibleItemIndex,
            layoutInfo = layoutInfo,
            pageCount = pageCount,
            isTwoPageSpread = isTwoPageSpread,
            zoomScale = zoomScale,
            zoomOffsetY = zoomOffsetY,
            anchorPageIndex = anchorPageIndex,
            programmaticAnchorPageIndex = programmaticAnchorPageIndex
        )
    )
}

/**
 * Reads the live viewer list state into the background probe seam; the state itself is forwarded
 * so the probe page is always derived from the layout under the viewport center.
 */
internal suspend fun probeNearbyMetricsForListState(
    listState: LazyListState,
    pageCount: Int,
    isTwoPageSpread: Boolean,
    probeHandle: PdfMetricProbeHandle,
    zoomScale: Float = 1f,
    zoomOffsetY: Float = 0f,
    anchorPageIndex: Int = -1,
    programmaticAnchorPageIndex: Int = -1
) {
    probeNearbyMetricsForViewport(
        firstVisibleItemIndex = listState.firstVisibleItemIndex,
        layoutInfo = listState.layoutInfo,
        pageCount = pageCount,
        isTwoPageSpread = isTwoPageSpread,
        probeHandle = probeHandle,
        zoomScale = zoomScale,
        zoomOffsetY = zoomOffsetY,
        anchorPageIndex = anchorPageIndex,
        programmaticAnchorPageIndex = programmaticAnchorPageIndex
    )
}

internal enum class PdfRenderFailureDecision { ABORT, TRIM_AND_RETRY }

internal object PdfRenderCachePolicy {
    /** A cancelled render must not spend the fallback trim the new page depends on. */
    fun decideAfterRenderFailure(isActive: Boolean): PdfRenderFailureDecision =
        if (isActive) PdfRenderFailureDecision.TRIM_AND_RETRY else PdfRenderFailureDecision.ABORT

    /** Only an active, full-resolution render of a live document may enter the LRU cache. */
    fun shouldCacheRendered(
        isActive: Boolean,
        isRecycled: Boolean,
        isClosed: Boolean,
        isFullResolution: Boolean
    ): Boolean = isActive && !isRecycled && !isClosed && isFullResolution
}

/**
 * Opens the native document handle and reads only its page count: the open path never scans
 * pages or probes metrics. A document whose page count cannot be read or is empty is closed
 * before the failure is reported.
 */
internal fun <D, R> openPdfRendererDocument(
    openDocument: () -> D,
    readPageCount: (D) -> Int,
    closeDocument: (D) -> Unit,
    pageCountFailure: (Throwable) -> Throwable,
    emptyDocumentFailure: () -> Throwable,
    createRenderer: (D, Int) -> R
): R {
    val document = openDocument()
    val pageCount = try {
        readPageCount(document)
    } catch (t: Throwable) {
        runCatching { closeDocument(document) }
        throw pageCountFailure(t)
    }
    if (pageCount <= 0) {
        runCatching { closeDocument(document) }
        throw emptyDocumentFailure()
    }
    return createRenderer(document, pageCount)
}
