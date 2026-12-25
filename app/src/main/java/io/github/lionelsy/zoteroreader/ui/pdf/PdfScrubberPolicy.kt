package io.github.lionelsy.zoteroreader.ui.pdf

import kotlin.math.roundToInt

/** 1-based visible page range; only returned in two-page spread mode (pageCount > 0). */
internal data class PdfScrubberPageWindow(
    val leftPage1Based: Int,
    val rightPage1Based: Int
)

/**
 * Complete navigation model of the bottom scrubber bar: spread/page row, turn-page availability
 * and targets, the visible page window and the page/total values the label needs.
 */
internal data class PdfScrubberNavigation(
    val rowIndex: Int,
    val canGoPrevious: Boolean,
    val previousTargetPage: Int?,   // 0-based; null when !canGoPrevious
    val canGoNext: Boolean,
    val nextTargetPage: Int?,       // 0-based; null when !canGoNext
    val pageWindow: PdfScrubberPageWindow?,  // null in single-page mode; never null in spread mode (pageCount > 0)
    val currentPage1Based: Int,     // single-page label value (clamped + 1); spread labels use pageWindow
    val pageCount: Int              // coerceAtLeast(0)
)

/**
 * Resolves the complete scrubber navigation model from the displayed page index.
 *
 * In two-page spread mode the turn-page boundaries and targets follow the spread-row model
 * instead of treating the anchor page index as a page step: previous/next move to the left page of
 * the adjacent spread row, and the visible window is the row's (left, right) 1-based pages.
 */
internal fun resolvePdfScrubberNavigation(
    currentPageIndex: Int,
    pageCount: Int,
    isTwoPageSpread: Boolean
): PdfScrubberNavigation {
    if (pageCount <= 0) {
        return PdfScrubberNavigation(
            rowIndex = 0, canGoPrevious = false, previousTargetPage = null,
            canGoNext = false, nextTargetPage = null, pageWindow = null,
            currentPage1Based = 0, pageCount = 0
        )
    }
    val clampedPage = currentPageIndex.coerceIn(0, pageCount - 1)
    val rowIndex = if (isTwoPageSpread) clampedPage / 2 else clampedPage
    val maxRow = PdfSplitLayoutPolicy.maxRowIndex(isTwoPageSpread, pageCount)
    val canGoPrevious = rowIndex > 0
    val canGoNext = rowIndex < maxRow
    val previousTargetPage = if (canGoPrevious) {
        if (isTwoPageSpread) (rowIndex - 1) * 2 else rowIndex - 1
    } else null
    val nextTargetPage = if (canGoNext) {
        if (isTwoPageSpread) (rowIndex + 1) * 2 else rowIndex + 1
    } else null
    val pageWindow = if (isTwoPageSpread) {
        val left = rowIndex * 2 + 1
        PdfScrubberPageWindow(leftPage1Based = left, rightPage1Based = (left + 1).coerceAtMost(pageCount))
    } else null
    return PdfScrubberNavigation(
        rowIndex = rowIndex,
        canGoPrevious = canGoPrevious,
        previousTargetPage = previousTargetPage,
        canGoNext = canGoNext,
        nextTargetPage = nextTargetPage,
        pageWindow = pageWindow,
        currentPage1Based = clampedPage + 1,
        pageCount = pageCount
    )
}

/** In spread mode normalizes any page index to its row's left page (even); single-page clamps. */
internal fun normalizePdfScrubberJumpTarget(
    pageIndex: Int,
    pageCount: Int,
    isTwoPageSpread: Boolean
): Int {
    if (pageCount <= 0) return 0
    val clamped = pageIndex.coerceIn(0, pageCount - 1)
    return if (isTwoPageSpread) (clamped / 2) * 2 else clamped
}

/**
 * Pure target of the visible Slider's release (onValueChangeFinished):
 * - pageCount <= 0 or a non-finite scrubValue (NaN / +/-Infinity) falls back to 0;
 * - otherwise roundToInt (half up) -> coerceIn(0, pageCount - 1) -> [normalizePdfScrubberJumpTarget]
 *   (a right page in spread mode snaps to its row's left, even page; single-page keeps the page).
 */
internal fun resolvePdfScrubberReleaseTarget(
    scrubValue: Float,
    pageCount: Int,
    isTwoPageSpread: Boolean
): Int {
    if (pageCount <= 0 || !scrubValue.isFinite()) return 0
    val rawPage = scrubValue.roundToInt().coerceIn(0, pageCount - 1)
    return normalizePdfScrubberJumpTarget(rawPage, pageCount, isTwoPageSpread)
}

internal data class PdfScrubberAccessibilityModel(
    val maxProgress: Float,
    val steps: Int
)

/** Accessibility progress range and step count, measured in spread rows in spread mode. */
internal fun pdfScrubberAccessibilityModel(
    pageCount: Int,
    isTwoPageSpread: Boolean
): PdfScrubberAccessibilityModel {
    val maxPageIndex = (pageCount - 1).coerceAtLeast(0)
    val maxSpreadRowIndex = (((pageCount + 1) / 2).coerceAtLeast(1) - 1).coerceAtLeast(0)
    val maxProgress = (if (isTwoPageSpread) maxSpreadRowIndex else maxPageIndex).toFloat()
    return PdfScrubberAccessibilityModel(
        maxProgress = maxProgress,
        steps = (maxProgress.roundToInt() - 1).coerceAtLeast(0)
    )
}

/** Accessibility progress value for the current scrub position (spread rows in spread mode). */
internal fun pdfScrubberAccessibilityCurrent(
    scrubValue: Float,
    pageCount: Int,
    isTwoPageSpread: Boolean
): Float {
    val maxPageIndex = (pageCount - 1).coerceAtLeast(0)
    return if (isTwoPageSpread) {
        (scrubValue.roundToInt().coerceIn(0, maxPageIndex) / 2).toFloat()
    } else {
        scrubValue.coerceIn(0f, maxPageIndex.toFloat())
    }
}

/**
 * Pure equivalent of the accessibility SetProgress handler (keeps the existing formula and step
 * semantics). Returns the target 0-based page (a row's left, even page in spread mode); null
 * means the request is not handled (the accessibility action returns false).
 */
internal fun resolvePdfScrubberSetProgressTarget(
    rawTarget: Float,
    currentPageIndex: Int,
    pageCount: Int,
    isTwoPageSpread: Boolean
): Int? {
    if (pageCount <= 0) return null
    val maxPageIndex = (pageCount - 1).coerceAtLeast(0)
    val maxProgressIndex = if (isTwoPageSpread) {
        (((pageCount + 1) / 2).coerceAtLeast(1) - 1).coerceAtLeast(0)
    } else {
        maxPageIndex
    }
    val maxProgressValue = maxProgressIndex.toFloat()
    if (!rawTarget.isFinite() || rawTarget < 0f || rawTarget > maxProgressValue) return null
    val currentIndex = if (isTwoPageSpread) {
        currentPageIndex.coerceIn(0, maxPageIndex) / 2
    } else {
        currentPageIndex.coerceIn(0, maxPageIndex)
    }
    val roundedTarget = rawTarget.roundToInt().coerceIn(0, maxProgressIndex)
    // Accessibility sliders without steps (for example a two-unit range) request fractional
    // increments. Move one unit in the requested direction when rounding would stay.
    val targetIndex = when {
        roundedTarget == currentIndex && rawTarget > currentIndex.toFloat() ->
            (currentIndex + 1).coerceAtMost(maxProgressIndex)
        roundedTarget == currentIndex && rawTarget < currentIndex.toFloat() ->
            (currentIndex - 1).coerceAtLeast(0)
        else -> roundedTarget
    }
    if (targetIndex == currentIndex) return null
    return if (isTwoPageSpread) (targetIndex * 2).coerceAtMost(maxPageIndex) else targetIndex
}
