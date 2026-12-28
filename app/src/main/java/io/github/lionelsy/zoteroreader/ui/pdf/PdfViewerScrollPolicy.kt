package io.github.lionelsy.zoteroreader.ui.pdf

/** 0-based page -> row index in the given mode (clamped); spread row = page / 2, single row = page. */
internal fun pdfRowForPage(pageIndex: Int, pageCount: Int, isTwoPageSpread: Boolean): Int {
    if (pageCount <= 0) return 0
    val page = pageIndex.coerceIn(0, pageCount - 1)
    val row = if (isTwoPageSpread) page / 2 else page
    return row.coerceIn(0, PdfSplitLayoutPolicy.maxRowIndex(isTwoPageSpread, pageCount))
}

internal fun resolveProgrammaticModeCenteredRow(
    centeredRowIndex: Int,
    programmaticAnchorPageIndex: Int,
    pageCount: Int,
    layoutMode: Boolean
): Int = if (programmaticAnchorPageIndex in 0 until pageCount) {
    pdfRowForPage(programmaticAnchorPageIndex, pageCount, layoutMode)
} else {
    centeredRowIndex
}
internal fun shouldReleaseProgrammaticAnchorForListMove(
    programmaticScrollInFlight: Boolean,
    anchorActive: Boolean,
    oldIndex: Int,
    oldOffset: Int,
    newIndex: Int,
    newOffset: Int
): Boolean = anchorActive && !programmaticScrollInFlight && (oldIndex != newIndex || oldOffset != newOffset)

internal data class ProgrammaticScrollReleaseOutcome(
    val pendingSettledPositions: List<Pair<Int, Int>>,
    val releaseAnchor: Boolean
)
/**
 * Decides one snapshotFlow list-move observation. While a programmatic scroll is in flight the
 * anchor is never released; an emission that matches a recorded programmatic settle position
 * consumes that position (and any earlier pending positions conflated past it) even while in
 * flight. Once no programmatic scroll is in flight, an unmatched emission clears pending
 * positions and releases the anchor only when [shouldReleaseProgrammaticAnchorForListMove] says a
 * real list move happened while an anchor was active.
 */
internal fun resolveProgrammaticListMove(
    programmaticScrollInFlight: Boolean,
    pendingSettledPositions: List<Pair<Int, Int>>,
    anchorActive: Boolean,
    oldIndex: Int,
    oldOffset: Int,
    newIndex: Int,
    newOffset: Int
): ProgrammaticScrollReleaseOutcome {
    val position = newIndex to newOffset
    val matchIndex = pendingSettledPositions.indexOf(position)
    if (matchIndex >= 0) {
        return ProgrammaticScrollReleaseOutcome(
            pendingSettledPositions = pendingSettledPositions.drop(matchIndex + 1),
            releaseAnchor = false
        )
    }
    if (programmaticScrollInFlight) {
        return ProgrammaticScrollReleaseOutcome(pendingSettledPositions, releaseAnchor = false)
    }
    return ProgrammaticScrollReleaseOutcome(
        pendingSettledPositions = emptyList(),
        releaseAnchor = shouldReleaseProgrammaticAnchorForListMove(
            programmaticScrollInFlight = false,
            anchorActive = anchorActive,
            oldIndex = oldIndex,
            oldOffset = oldOffset,
            newIndex = newIndex,
            newOffset = newOffset
        )
    )
}

internal data class PdfLandingScrollPlan<R : Any>(
    val rendererToken: R,
    val destinationPage: Int,   // D (already clamped by resolvePdfViewerLanding)
    val targetRow: Int,
    val anchorPage: Int,        // == destinationPage
    val attemptId: Long
)

internal data class PdfModeScrollPlan<R : Any>(
    val requestId: Long,
    val targetRow: Int,
    val anchorPage: Int,
    /** Renderer to mark settled after this scroll completes when it takes over a landing; else null. */
    val settlesRenderer: R?
)

internal data class PdfJumpScrollPlan<R : Any>(
    val requestId: Long,
    val targetRow: Int,
    val anchorPage: Int,
    /** Renderer to mark settled after this jump completes when it supersedes an unsettled landing; else null. */
    val settlesRenderer: R?
)

/**
 * Single-conversion state machine for the reader landing, mode switches and explicit jumps (no
 * Compose/Android dependency).
 *
 * Constraints: every method is called serially on the Compose main thread (tests drive it serially
 * too). State records only logical intent; whether a scroll actually applied is committed by the
 * caller through `on*ScrollCompleted` after `scrollToItem` returns normally. Cancellation
 * (CancellationException / leaving composition) never commits a settled renderer.
 */
internal class PdfViewerScrollCoordinator<R : Any>(initialMode: Boolean) {
    // The nested records use T so their type parameter does not shadow the outer R (the public
    // signature is unchanged).
    private data class LandingRecord<T : Any>(
        val attemptId: Long,
        val rendererToken: T,
        val pageIndex: Int,
        val mode: Boolean,
        val rowIndex: Int
    )
    private data class ModeSwitchRecord<T : Any>(
        val requestId: Long,
        val fromMode: Boolean,
        val toMode: Boolean,
        val targetRow: Int,
        val targetAnchorPage: Int,
        val replacesLanding: Boolean,
        val rendererToken: T?
    )
    private data class JumpRecord<T : Any>(
        val requestId: Long,
        val rendererToken: T?,
        val settleAfter: Boolean
    )

    var layoutMode: Boolean = initialMode
        private set
    private var activeRenderer: R? = null
    private var landing: LandingRecord<R>? = null
    private var modeSwitch: ModeSwitchRecord<R>? = null
    private var pendingJump: JumpRecord<R>? = null
    private var settledRenderer: R? = null
    private var nextId: Long = 0L
    private var activeProgrammaticAnchorPage: Int = -1

    fun activeRendererToken(): R? = activeRenderer
    fun settledRendererToken(): R? = settledRenderer

    fun programmaticAnchorPageIndex(): Int = activeProgrammaticAnchorPage

    /** 激活的程序化锚点页仍存在时返回 true（供快照释放判定）；释放/清锚后 false。 */
    fun hasActiveAnchor(): Boolean = activeProgrammaticAnchorPage != -1

    /** 真实用户拖动/惯性/捏合/缩放平移开始：释放程序化锚点。幂等。 */
    fun onUserScrollStarted() {
        activeProgrammaticAnchorPage = -1
    }

    /** 当前有效页：激活的程序化锚点在文档内时优先于居中行。 */
    fun currentPageIndex(
        centeredRowIndex: Int,
        pageCount: Int,
        isTwoPageSpread: Boolean,
        anchorPageIndex: Int = -1
    ): Int = resolveCurrentPageIndex(
        centeredRowIndex = centeredRowIndex,
        pageCount = pageCount,
        isTwoPageSpread = isTwoPageSpread,
        anchorPageIndex = anchorPageIndex,
        programmaticAnchorPageIndex = activeProgrammaticAnchorPage
    )

    /**
     * 模式滚动被取消：清当前模式计划（若它替代了仍在途的落点，同时清该落点）；不 settle，
     * 不动 activeProgrammaticAnchorPage。未知 requestId 为 no-op。
     */
    fun onModeScrollAbandoned(requestId: Long) {
        val current = modeSwitch ?: return
        if (current.requestId != requestId) return
        val abandoned = current
        modeSwitch = null
        if (abandoned.replacesLanding && landing?.attemptId == requestId) {
            landing = null
        }
    }

    private fun rememberProgrammaticAnchor(pageIndex: Int, pageCount: Int) {
        activeProgrammaticAnchorPage = if (pageIndex in 0 until pageCount) pageIndex else -1
    }

    /**
     * Single cleanup point for pending records: landing, mode plan and jump together;
     * settledRenderer is left to the caller.
     */
    private fun resetPendingRecords() {
        landing = null
        modeSwitch = null
        pendingJump = null
    }

    /**
     * activeRenderer became null (Loading/destroyed): pending landing/mode plan/jump records of the
     * old renderer are cleared through [resetPendingRecords]; settled identity is retained.
     */
    fun onRendererCleared() {
        activeRenderer = null
        resetPendingRecords()
    }

    /**
     * A new renderer is Ready (called by the landing effect with D resolved when pageCount > 0;
     * pageCount <= 0 passes D = 0). Whether or not Loading was observed, pending records of the
     * previous renderer (in-flight landing, mode scroll, jump) are discarded first, then the new
     * landing is recorded for [mode]; settledRenderer is retained until the new landing completes.
     */
    fun onRendererReady(
        renderer: R,
        destinationPage: Int,
        pageCount: Int,
        mode: Boolean
    ): PdfLandingScrollPlan<R>? {
        activeRenderer = renderer
        resetPendingRecords()
        layoutMode = mode
        if (pageCount <= 0) return null
        val row = pdfRowForPage(destinationPage, pageCount, mode)
        rememberProgrammaticAnchor(destinationPage, pageCount)
        val id = nextId++
        landing = LandingRecord(id, renderer, destinationPage, mode, row)
        return PdfLandingScrollPlan(renderer, destinationPage, row, destinationPage, id)
    }

    /**
     * Landing scrollToItem returned normally: settle and return the renderer when this is still
     * the current landing, otherwise null.
     */
    fun onLandingScrollCompleted(attemptId: Long): R? {
        val current = landing ?: return null
        if (current.attemptId != attemptId) return null
        landing = null
        modeSwitch = null
        settledRenderer = current.rendererToken
        layoutMode = current.mode
        return current.rendererToken
    }

    /** Landing scrollToItem was cancelled/abandoned: clear only the current landing; never settle. */
    fun onLandingScrollAbandoned(attemptId: Long) {
        val current = landing ?: return
        if (current.attemptId != attemptId) return
        landing = null
        layoutMode = current.mode
    }

    /**
     * Mode change (called once per start of LaunchedEffect(effectiveTwoPageSpread, pageCount)).
     * Returns null when no scroll should be issued (same-frame landing already computed in the new
     * mode / loading absorbed and pending records cleared / already in the target mode).
     */
    fun onModeChanged(
        newMode: Boolean,
        centeredRowIndex: Int,
        pageCount: Int,
        anchorPage: Int
    ): PdfModeScrollPlan<R>? {
        if (pageCount <= 0) {
            // Loading absorption: no row to convert; also clear the old renderer's pending
            // landing/mode plan/jump, independent of the sibling effect's call order.
            resetPendingRecords()
            layoutMode = newMode
            return null
        }
        pendingJump = null                // a mode change supersedes a pending jump intent
        val pendingLanding = landing
        if (pendingLanding != null) {
            if (pendingLanding.mode == newMode) {
                layoutMode = newMode      // same-frame Ready + flip: the landing row is already in the new mode
                return null
            }
            // The landing was issued in the old mode and the mode flipped: convert the landing
            // record (row, mode, D) exactly once.
            val plan = PdfSplitLayoutPolicy.planModeSwitch(
                previousRowIndex = pendingLanding.rowIndex,
                wasTwoPageSpread = pendingLanding.mode,
                nowTwoPageSpread = newMode,
                totalPages = pageCount,
                anchorPageIndex = pendingLanding.pageIndex
            )
            val id = nextId++
            landing = pendingLanding.copy(
                attemptId = id,
                mode = newMode,
                rowIndex = plan.targetRow
            )
            modeSwitch = ModeSwitchRecord(
                requestId = id,
                fromMode = pendingLanding.mode,
                toMode = newMode,
                targetRow = plan.targetRow,
                targetAnchorPage = plan.anchorPageIndex,
                replacesLanding = true,
                rendererToken = pendingLanding.rendererToken
            )
            layoutMode = newMode
            rememberProgrammaticAnchor(plan.anchorPageIndex, pageCount)
            return PdfModeScrollPlan(
                requestId = id,
                targetRow = plan.targetRow,
                anchorPage = plan.anchorPageIndex,
                settlesRenderer = pendingLanding.rendererToken
            )
        }
        val inFlight = modeSwitch
        val baseMode = inFlight?.toMode ?: layoutMode
        val baseRow = inFlight?.targetRow ?: centeredRowIndex
        val baseAnchor = inFlight?.targetAnchorPage ?: anchorPage
        if (baseMode == newMode && inFlight == null) return null
        val plan = PdfSplitLayoutPolicy.planModeSwitch(
            previousRowIndex = baseRow,
            wasTwoPageSpread = baseMode,
            nowTwoPageSpread = newMode,
            totalPages = pageCount,
            anchorPageIndex = baseAnchor
        )
        val id = nextId++
        modeSwitch = ModeSwitchRecord(
            requestId = id,
            fromMode = baseMode,
            toMode = newMode,
            targetRow = plan.targetRow,
            targetAnchorPage = plan.anchorPageIndex,
            replacesLanding = false,
            rendererToken = activeRenderer
        )
        layoutMode = newMode
        rememberProgrammaticAnchor(plan.anchorPageIndex, pageCount)
        return PdfModeScrollPlan(id, plan.targetRow, plan.anchorPageIndex, settlesRenderer = null)
    }

    /**
     * Mode scroll returned normally: commit layoutMode when it is still the current request; when
     * it took over a landing, settle and return that renderer.
     */
    fun onModeScrollCompleted(requestId: Long): R? {
        val request = modeSwitch ?: return null
        if (request.requestId != requestId) return null
        modeSwitch = null
        layoutMode = request.toMode
        if (!request.replacesLanding) return null
        val current = landing
        val renderer = request.rendererToken
        if (current == null || renderer == null ||
            current.attemptId != requestId || current.rendererToken !== renderer
        ) return null
        landing = null
        settledRenderer = renderer
        return renderer
    }

    /**
     * Explicit user jump: cancels pending landing / modeSwitch, scrolls to the target row in the
     * current mode and sets the anchor to the target page. When it supersedes an unsettled landing
     * of the current renderer, that renderer is settled once this jump's scroll completes.
     */
    fun onJumpToPage(
        pageIndex: Int,
        pageCount: Int,
        mode: Boolean,
        activeRenderer: R?
    ): PdfJumpScrollPlan<R>? {
        if (pageCount <= 0) return null
        this.activeRenderer = activeRenderer
        val clamped = pageIndex.coerceIn(0, pageCount - 1)
        activeProgrammaticAnchorPage = clamped
        val row = pdfRowForPage(clamped, pageCount, mode)
        val renderer = activeRenderer
        val settleAfter = renderer != null && settledRenderer !== renderer
        landing = null
        modeSwitch = null
        pendingJump = null
        layoutMode = mode
        val id = nextId++
        pendingJump = JumpRecord(id, renderer, settleAfter)
        return PdfJumpScrollPlan(
            requestId = id,
            targetRow = row,
            anchorPage = clamped,
            settlesRenderer = if (settleAfter) renderer else null
        )
    }

    /**
     * Jump scroll returned normally: settle and return the renderer when this jump is still
     * current and must settle.
     */
    fun onJumpScrollCompleted(requestId: Long): R? {
        val jump = pendingJump ?: return null
        if (jump.requestId != requestId) return null
        pendingJump = null
        val renderer = jump.rendererToken
        if (jump.settleAfter && renderer != null && activeRenderer === renderer) {
            settledRenderer = renderer
            return renderer
        }
        return null
    }
}
