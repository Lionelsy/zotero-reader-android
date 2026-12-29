package io.github.lionelsy.zoteroreader.ui.pdf

import kotlin.math.abs

// Pure, Android-free bitmap-budget/visibility/memory-pressure policy; no android.* or
// Compose imports. Coordinates == resolveCenteredRowIndex: screen = centre + scale*(layout-centre)
// + offset, so visible layout centre = layoutCentre - offset/scale and extent = length/(2*scale).
internal const val PDF_HIGH_RES_BITMAP_BUDGET_BYTES: Long = 48L * 1024L * 1024L
internal const val PDF_BITMAP_BYTES_PER_PIXEL: Long = 4L
internal const val PDF_MEMORY_PRESSURE_MODERATE_LRU_FRACTION: Float = 0.5f
internal const val PDF_MEMORY_PRESSURE_LOW_LRU_FRACTION: Float = 0.25f
// ComponentCallbacks2.TRIM_MEMORY_* values (API 14+, stable), copied so the mapping is pure.
internal const val PDF_TRIM_MEMORY_RUNNING_MODERATE = 5
internal const val PDF_TRIM_MEMORY_RUNNING_LOW = 10
internal const val PDF_TRIM_MEMORY_RUNNING_CRITICAL = 15
internal const val PDF_TRIM_MEMORY_UI_HIDDEN = 20
internal const val PDF_TRIM_MEMORY_BACKGROUND = 40
internal enum class PdfMemoryPressure { NONE, MODERATE, LOW, CRITICAL, BACKGROUND;
    val severity: Int get() = ordinal
}
internal fun PdfMemoryPressure.escalate(other: PdfMemoryPressure): PdfMemoryPressure =
    if (other.severity > severity) other else this
// Mirrors previous onTrimMemory: RUNNING_MODERATE 0.5, RUNNING_LOW 0.25, rest 0.
internal fun pdfMemoryPressureForTrimLevel(level: Int): PdfMemoryPressure = when {
    level >= PDF_TRIM_MEMORY_BACKGROUND || level == PDF_TRIM_MEMORY_UI_HIDDEN -> PdfMemoryPressure.BACKGROUND
    level == PDF_TRIM_MEMORY_RUNNING_CRITICAL -> PdfMemoryPressure.CRITICAL
    level == PDF_TRIM_MEMORY_RUNNING_LOW -> PdfMemoryPressure.LOW
    level == PDF_TRIM_MEMORY_RUNNING_MODERATE -> PdfMemoryPressure.MODERATE
    else -> PdfMemoryPressure.NONE
}
internal enum class PdfPageRenderMode { RELEASE, STANDARD_ONLY, HIGH_RES }
internal data class PdfRowBounds(val rowIndex: Int, val offsetY: Int, val sizePx: Int)
internal data class PdfPageHorizontalBounds(val pageIndex: Int, val startPx: Float, val endPx: Float)
internal data class PdfViewportTransform(
    val scale: Float, val offsetX: Float, val offsetY: Float,
    val viewportWidthPx: Int, val viewportStartOffsetPx: Int, val viewportEndOffsetPx: Int
)
internal data class PdfBitmapBudgetPlan(
    val visiblePages: List<Int>, val highResPages: List<Int>, val demotedPages: List<Int>,
    val releasedPages: List<Int>, val estimatedHighResBytes: Long, val estimatedVisibleBytes: Long,
    val protectedPages: List<Int> = emptyList(),
    val lruKeepHighResPages: Set<Int> = emptySet(),
    val lruKeepAnyTierPages: Set<Int>? = null,
    val lruTrimFraction: Float = 1f,
    val memoryPressure: PdfMemoryPressure = PdfMemoryPressure.NONE,
    val renderModes: Map<Int, PdfPageRenderMode> = emptyMap()
) {
    fun renderModeFor(pageIndex: Int): PdfPageRenderMode = renderModes[pageIndex] ?: when {
        pageIndex in highResPages -> PdfPageRenderMode.HIGH_RES
        pageIndex in visiblePages -> PdfPageRenderMode.STANDARD_ONLY
        // Pages absent from the plan snapshot were composed after it (LazyList layoutInfo is written at the
        // end of measure): treat conservatively, never release on first composition.
        else -> PdfPageRenderMode.STANDARD_ONLY
    }
}
internal fun estimatePdfBitmapBytes(baseWidthPx: Int, tier: PdfRenderTier, aspectRatio: Float): Long {
    val (w, h) = computePdfBitmapSize(bucketPdfWidth(baseWidthPx), tier.scaleMultiplier, aspectRatio)
    return w.toLong() * h.toLong() * PDF_BITMAP_BYTES_PER_PIXEL
}
private class PdfComposedPage(
    val pageIndex: Int, val topY: Float, val bottomY: Float, val centerY: Float,
    val horizontallyVisible: Boolean
)
@Suppress("UNUSED_PARAMETER") // baseWidthPx is part of the frozen contract; estimation is injected.
internal fun planPdfBitmapBudget(
    rowBounds: List<PdfRowBounds>, pageCount: Int, isTwoPageSpread: Boolean,
    transform: PdfViewportTransform, currentPageIndex: Int, baseWidthPx: Int,
    targetTier: PdfRenderTier, estimatedBytes: (pageIndex: Int, tier: PdfRenderTier) -> Long,
    highResBudgetBytes: Long = PDF_HIGH_RES_BITMAP_BUDGET_BYTES,
    memoryPressure: PdfMemoryPressure = PdfMemoryPressure.NONE,
    currentlyHighResPages: Set<Int> = emptySet(),
    pageHorizontalBounds: List<PdfPageHorizontalBounds> = emptyList()
): PdfBitmapBudgetPlan {
    if (pageCount <= 0) {
        return PdfBitmapBudgetPlan(emptyList(), emptyList(), emptyList(), emptyList(), 0L, 0L,
            memoryPressure = memoryPressure)
    }
    val lastPage = pageCount - 1
    val current = currentPageIndex.coerceIn(0, lastPage)
    val protectedSet = linkedSetOf(current)
    val residentHighRes: Set<Int> = currentlyHighResPages.filter { it in 0..lastPage }.toSet()
    // 1. Transform -> visible layout rectangle (identical to resolveCenteredRowIndex).
    val safeScale = if (transform.scale.isFinite() && transform.scale > 0f) transform.scale else 1f
    val safeOffsetX = if (transform.offsetX.isFinite()) transform.offsetX else 0f
    val safeOffsetY = if (transform.offsetY.isFinite()) transform.offsetY else 0f
    val layoutCenterY = (transform.viewportStartOffsetPx + transform.viewportEndOffsetPx) / 2f
    val viewportHeightLayout = (transform.viewportEndOffsetPx - transform.viewportStartOffsetPx).toFloat()
    val viewportWidth = transform.viewportWidthPx.coerceAtLeast(0).toFloat()
    val hasLayoutViewport = viewportHeightLayout > 0f && viewportWidth > 0f
    val visibleCenterY = layoutCenterY - safeOffsetY / safeScale
    val visibleHalfHeight = if (hasLayoutViewport) viewportHeightLayout / (2f * safeScale) else 0f
    val visibleTopY = visibleCenterY - visibleHalfHeight; val visibleBottomY = visibleCenterY + visibleHalfHeight
    val visibleCenterX = viewportWidth / 2f - safeOffsetX / safeScale
    val visibleHalfWidth = if (hasLayoutViewport) viewportWidth / (2f * safeScale) else 0f
    val visibleLeftX = visibleCenterX - visibleHalfWidth
    val visibleRightX = visibleCenterX + visibleHalfWidth
    // 2. Composed rows -> composed pages (deduplicated, first occurrence wins).
    val horizontalByPage = pageHorizontalBounds.associateBy { it.pageIndex }
    val composed = LinkedHashMap<Int, PdfComposedPage>()
    for (row in rowBounds) {
        if (row.rowIndex < 0 || row.sizePx <= 0) continue
        val top = row.offsetY.toFloat()
        val bottom = top + row.sizePx.toFloat()
        val rowPages = if (isTwoPageSpread) intArrayOf(row.rowIndex * 2, row.rowIndex * 2 + 1)
            else intArrayOf(row.rowIndex)
        for (page in rowPages) {
            if (page !in 0..lastPage || composed.containsKey(page)) continue
            val slot = horizontalByPage[page]
            val horizontallyVisible =
                slot == null || (slot.endPx > visibleLeftX && slot.startPx < visibleRightX)
            composed[page] = PdfComposedPage(page, top, bottom, top + row.sizePx / 2f, horizontallyVisible)
        }
    }
    // 3. Transform-visible pages: current first, then nearest visible centre, then page index.
    val visibleFromLayout = composed.values.filter { page ->
        hasLayoutViewport && page.horizontallyVisible && page.bottomY > visibleTopY && page.topY < visibleBottomY
    }
    val visibleSource: List<PdfComposedPage> = when {
        !hasLayoutViewport || composed.isEmpty() -> emptyList()
        visibleFromLayout.isNotEmpty() -> visibleFromLayout
        else -> { // Centre in a spacing gap: keep nearest row (resolveCenteredRowIndex tie).
            val nearest = composed.values.minByOrNull { abs(it.centerY - visibleCenterY) }!!
            composed.values.filter { it.topY == nearest.topY && it.bottomY == nearest.bottomY }
        }
    }
    val visiblePages: List<Int> = visibleSource.sortedWith(
        compareBy<PdfComposedPage> { if (it.pageIndex == current) 0 else 1 }
            .thenBy { abs(it.centerY - visibleCenterY) }.thenBy { it.pageIndex }
    ).map { it.pageIndex }.ifEmpty { listOf(current) }
    val visibleSet = visiblePages.toSet()
    // 4. High-res: current page is mandatory; other visible pages fill the budget.
    val effectiveBudget: Long = when (memoryPressure) {
        PdfMemoryPressure.NONE -> highResBudgetBytes.coerceAtLeast(0L)
        PdfMemoryPressure.MODERATE -> highResBudgetBytes.coerceAtLeast(0L) / 2L
        PdfMemoryPressure.LOW, PdfMemoryPressure.CRITICAL, PdfMemoryPressure.BACKGROUND -> 0L
    }
    val highResPages = ArrayList<Int>()
    var highResBytes = 0L
    if (targetTier != PdfRenderTier.STANDARD) {
        val priorityPages = LinkedHashSet<Int>(visiblePages.size + 1)
        priorityPages += current; priorityPages += visiblePages
        for (page in priorityPages) {
            val bytes = estimatedBytes(page, targetTier).coerceAtLeast(0L)
            val mandatory = page in protectedSet
            val fits = mandatory || (effectiveBudget > 0L && highResBytes + bytes <= effectiveBudget)
            if (!fits) continue
            highResPages += page
            highResBytes += bytes
        }
    }
    val highResSet = highResPages.toHashSet()
    // 5. Demote/release against the composed pages of this layout pass.
    val demotedPages = ArrayList<Int>()
    val releasedPages = ArrayList<Int>()
    for (page in composed.keys.sorted()) {
        if (page in protectedSet) {
            if (page !in highResSet && targetTier == PdfRenderTier.STANDARD) demotedPages += page
            continue
        }
        if (page in visibleSet) {
            if (page in highResSet) continue
            if (targetTier == PdfRenderTier.STANDARD || page in residentHighRes) demotedPages += page
        } else if (hasLayoutViewport) {
            releasedPages += page
        }
    }
    if (current !in composed && current !in visibleSet && targetTier == PdfRenderTier.STANDARD &&
        current in residentHighRes
    ) demotedPages += current
    // 6. Selective LRU cleanup plan (canvas applies it only when memoryPressure != NONE).
    val lruKeepHighResPages: Set<Int> = highResSet
    val lruKeepAnyTierPages: Set<Int>? = if (memoryPressure == PdfMemoryPressure.CRITICAL ||
        memoryPressure == PdfMemoryPressure.BACKGROUND) protectedSet else null
    val lruTrimFraction: Float = when (memoryPressure) {
        PdfMemoryPressure.MODERATE -> PDF_MEMORY_PRESSURE_MODERATE_LRU_FRACTION
        PdfMemoryPressure.LOW -> PDF_MEMORY_PRESSURE_LOW_LRU_FRACTION
        else -> 1f
    }
    // 7. Per-composed-page render mode (current always included so it is never released).
    val renderModes = LinkedHashMap<Int, PdfPageRenderMode>()
    val modeTargets = sortedSetOf<Int>().apply { addAll(composed.keys); add(current) }
    for (page in modeTargets) {
        renderModes[page] = when {
            page in highResSet -> PdfPageRenderMode.HIGH_RES
            page in visibleSet || page in protectedSet -> PdfPageRenderMode.STANDARD_ONLY
            !hasLayoutViewport -> PdfPageRenderMode.STANDARD_ONLY
            else -> PdfPageRenderMode.RELEASE
        }
    }
    val estimatedVisibleBytes = visiblePages.sumOf { estimatedBytes(it, targetTier).coerceAtLeast(0L) }
    return PdfBitmapBudgetPlan(
        visiblePages = visiblePages, highResPages = highResPages, demotedPages = demotedPages,
        releasedPages = releasedPages, estimatedHighResBytes = highResBytes,
        estimatedVisibleBytes = estimatedVisibleBytes, protectedPages = protectedSet.toList(),
        lruKeepHighResPages = lruKeepHighResPages, lruKeepAnyTierPages = lruKeepAnyTierPages,
        lruTrimFraction = lruTrimFraction, memoryPressure = memoryPressure, renderModes = renderModes
    )
}
// NONE keeps everything; pressure keeps high-res only for lruKeepHighResPages, extreme pressure
// keeps any-tier only for lruKeepAnyTierPages.
internal fun pdfLruShouldKeep(plan: PdfBitmapBudgetPlan, pageIndex: Int, tier: PdfRenderTier): Boolean {
    if (plan.memoryPressure == PdfMemoryPressure.NONE) return true
    val keepAnyTier = plan.lruKeepAnyTierPages
    if (keepAnyTier != null && pageIndex !in keepAnyTier) return false
    if (tier != PdfRenderTier.STANDARD && pageIndex !in plan.lruKeepHighResPages) return false
    return true
}
// Prefetch gating (B5): at 1x without pressure keep the baseline plan; above STANDARD or under
// pressure touch only visible pages and warm only budget-allowed pages.
internal fun gatePrefetchActionsForBudget(
    actions: List<PdfPrefetchAction>, plan: PdfBitmapBudgetPlan, targetTier: PdfRenderTier
): List<PdfPrefetchAction> {
    if (targetTier == PdfRenderTier.STANDARD && plan.memoryPressure == PdfMemoryPressure.NONE) return actions
    val visible = plan.visiblePages.toSet()
    return actions.filter { action ->
        when (action) {
            is PdfPrefetchAction.Touch -> action.pageIndex in visible
            is PdfPrefetchAction.Prefetch -> action.pageIndex in plan.highResPages
        }
    }
}
