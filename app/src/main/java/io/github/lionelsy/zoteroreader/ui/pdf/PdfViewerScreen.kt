package io.github.lionelsy.zoteroreader.ui.pdf

import android.app.Activity
import android.content.ComponentCallbacks2
import android.content.Context
import android.content.ContextWrapper
import android.content.res.Configuration
import android.graphics.Bitmap
import android.view.Window
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.core.FastOutSlowInEasing
import androidx.compose.animation.core.animate
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.slideInVertically
import androidx.compose.animation.slideOutVertically
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.gestures.calculateCentroid
import androidx.compose.foundation.gestures.calculatePan
import androidx.compose.foundation.gestures.calculateZoom
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.gestures.scrollBy
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.asPaddingValues
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.navigationBars
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBars
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyListLayoutInfo
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.ArrowBack
import androidx.compose.material.icons.automirrored.rounded.KeyboardArrowLeft
import androidx.compose.material.icons.automirrored.rounded.KeyboardArrowRight
import androidx.compose.material.icons.automirrored.rounded.OpenInNew
import androidx.compose.material.icons.rounded.Check
import androidx.compose.material.icons.rounded.Close
import androidx.compose.material.icons.rounded.DarkMode
import androidx.compose.material.icons.rounded.Description
import androidx.compose.material.icons.rounded.Download
import androidx.compose.material.icons.rounded.ErrorOutline
import androidx.compose.material.icons.rounded.FormatQuote
import androidx.compose.material.icons.rounded.LightMode
import androidx.compose.material.icons.rounded.MoreVert
import androidx.compose.material.icons.rounded.PictureAsPdf
import androidx.compose.material.icons.rounded.Refresh
import androidx.compose.material.icons.rounded.StayCurrentPortrait
import androidx.compose.material.icons.rounded.Translate
import androidx.compose.material.icons.rounded.VerticalSplit
import androidx.compose.material.icons.rounded.ViewColumn
import androidx.compose.material.icons.rounded.WidthFull
import androidx.compose.material.icons.rounded.ZoomOutMap
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LocalTextStyle
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.MenuDefaults
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Slider
import androidx.compose.material3.SliderDefaults
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.VerticalDivider
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.saveable.Saver
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshotFlow
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.draw.drawWithContent
import androidx.compose.ui.draw.shadow
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.ColorFilter
import androidx.compose.ui.graphics.ColorMatrix
import androidx.compose.ui.graphics.FilterQuality
import androidx.compose.ui.graphics.RectangleShape
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.input.pointer.PointerEventPass
import androidx.compose.ui.input.pointer.PointerEventType
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.CustomAccessibilityAction
import androidx.compose.ui.semantics.ProgressBarRangeInfo
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.customActions
import androidx.compose.ui.semantics.progressBarRangeInfo
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.setProgress
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.rememberTextMeasurer
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.core.view.WindowCompat
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.viewmodel.compose.viewModel
import io.github.lionelsy.zoteroreader.R
import io.github.lionelsy.zoteroreader.data.db.AnnotationEntity
import io.github.lionelsy.zoteroreader.data.db.AttachmentEntity
import io.github.lionelsy.zoteroreader.data.db.BilingualPairEntity
import io.github.lionelsy.zoteroreader.data.db.NoteEntity
import io.github.lionelsy.zoteroreader.data.db.NoteSummaryRow
import io.github.lionelsy.zoteroreader.ui.PDF_PAGE_SAVE_DEBOUNCE_MS
import io.github.lionelsy.zoteroreader.ui.PdfPageProgressDebouncer
import io.github.lionelsy.zoteroreader.ui.shouldFlushViewPdfPageOnExit
import io.github.lionelsy.zoteroreader.ui.detail.NoteWebView
import io.github.lionelsy.zoteroreader.ui.detail.formatAnnotationTypeLabel
import io.github.lionelsy.zoteroreader.ui.detail.parseSafeHexColor
import io.github.lionelsy.zoteroreader.ui.detail.resolveSafeNoteHtml
import io.github.lionelsy.zoteroreader.ui.horizontalSafeDrawingPadding
import io.github.lionelsy.zoteroreader.ui.rememberAppStrings
import io.github.lionelsy.zoteroreader.ui.sidebar.UiCopy
import io.github.lionelsy.zoteroreader.ui.theme.DarkStudyExtendedColors
import io.github.lionelsy.zoteroreader.ui.theme.GazetteMastheadRule
import io.github.lionelsy.zoteroreader.ui.theme.GazetteHeader
import io.github.lionelsy.zoteroreader.ui.theme.GazetteMetrics
import io.github.lionelsy.zoteroreader.ui.theme.GazetteType
import io.github.lionelsy.zoteroreader.ui.theme.LightPdfReaderPalette
import io.github.lionelsy.zoteroreader.ui.theme.LightStudyExtendedColors
import io.github.lionelsy.zoteroreader.ui.theme.LocalDarkTheme
import io.github.lionelsy.zoteroreader.domain.reading.PdfPaperTint
import io.github.lionelsy.zoteroreader.domain.reading.PdfReadingComfort
import io.github.lionelsy.zoteroreader.domain.translation.PdfBilingualTargets
import io.github.lionelsy.zoteroreader.ui.theme.PdfReaderAccessibility
import io.github.lionelsy.zoteroreader.ui.theme.resolvePdfPickerStatusTextColor
import io.github.lionelsy.zoteroreader.ui.theme.resolvePdfReaderPalette
import java.util.EnumMap
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import java.io.File
import kotlin.math.abs
import kotlin.math.roundToInt
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull

private const val MIN_ZOOM = 1.0f
private const val MAX_ZOOM = 3.5f
private const val DOUBLE_TAP_ZOOM = 2.0f
private const val ZOOM_ACTIVE_EPSILON = 1.02f
private const val ZOOM_RERENDER_DEBOUNCE_MS = 220L
private const val PAGE_SAVE_DEBOUNCE_MS = PDF_PAGE_SAVE_DEBOUNCE_MS
private const val PREFETCH_START_DELAY_MS = 120L
private const val METRIC_PROBE_START_DELAY_MS = 120L
private const val ZOOM_VERTICAL_OVERFLOW_EPSILON_PX = 0.25f

/**
 * One zoomed single-finger pan step produced by [computeZoomedPanStep].
 *
 * [offsetX] and [offsetY] are the clamped `graphicsLayer` translation offsets in screen pixels.
 * [listScrollDelta] is the raw delta to pass to [LazyListState.dispatchRawDelta], expressed in
 * unscaled list-layout pixels: positive scrolls towards later pages/rows (the list content moves
 * up), negative towards earlier pages/rows.
 */
internal data class ZoomedPanStep(
    val offsetX: Float,
    val offsetY: Float,
    val listScrollDelta: Float
)

/**
 * Computes one zoomed single-finger pan step, including the vertical list-scroll forward.
 *
 * Coordinate and sign conventions:
 * - Screen coordinates start at the viewport's top-left corner, with +x to the right and +y down.
 * - [panX] and [panY] are this event's pointer delta in screen pixels: a finger moving up has
 *   `panY < 0`, a finger moving right has `panX > 0`.
 * - At `scale >= 1` the viewport is scaled about its centre, so the pan range is
 *   `viewport * (scale - 1) / 2` on each axis. The offsets follow the finger (`offset + pan`)
 *   and are clamped into `[-max, max]`.
 * - Horizontal overflow is clamped away only and never turns into list scrolling.
 * - Vertical overflow past the clamp means the finger is asking for content beyond the current
 *   page row. [LazyListState.dispatchRawDelta] delegates internally to `onScroll(-delta)` (the
 *   list's `scrollableState` applies the inverse of the raw delta), so a positive delta scrolls
 *   the list forward/down to later items and a negative delta scrolls it backward/up. The list
 *   is laid out in unscaled coordinates, hence `listScrollDelta = -overflowY / scale`, and it is
 *   only emitted when `abs(overflowY) > 0.25f` screen pixels (the small threshold absorbs finger
 *   noise at the clamp edge). A finger swiping up past the bottom boundary has `panY < 0`,
 *   giving `overflowY < 0` and a positive `listScrollDelta`; swiping down past the top boundary
 *   has `panY > 0`, giving `overflowY > 0` and a negative `listScrollDelta`.
 * - Robustness: non-finite [offsetX]/[offsetY]/[panX]/[panY] values are treated as 0, a
 *   non-finite or below-1 [scale] falls back to 1x, and a non-positive or non-finite viewport
 *   dimension is invalid and returns an all-zero step. Intermediates are computed in Double and
 *   every output is clamped to the finite Float range, so no input (including NaN, infinities and
 *   `Float.MAX_VALUE` dimensions/offsets) can produce NaN, Infinity or an exception.
 */
internal fun computeZoomedPanStep(
    scale: Float,
    viewportWidthPx: Float,
    viewportHeightPx: Float,
    offsetX: Float,
    offsetY: Float,
    panX: Float,
    panY: Float
): ZoomedPanStep {
    val vw = if (viewportWidthPx.isFinite() && viewportWidthPx > 0f) viewportWidthPx.toDouble() else 0.0
    val vh = if (viewportHeightPx.isFinite() && viewportHeightPx > 0f) viewportHeightPx.toDouble() else 0.0
    if (vw == 0.0 || vh == 0.0) return ZoomedPanStep(0f, 0f, 0f)
    val safeScale = if (scale.isFinite() && scale >= 1f) scale.toDouble() else 1.0
    val ox = if (offsetX.isFinite()) offsetX.toDouble() else 0.0
    val oy = if (offsetY.isFinite()) offsetY.toDouble() else 0.0
    val px = if (panX.isFinite()) panX.toDouble() else 0.0
    val py = if (panY.isFinite()) panY.toDouble() else 0.0
    val maxFinite = Float.MAX_VALUE.toDouble()

    val maxX = (vw * (safeScale - 1.0) / 2.0).coerceIn(0.0, maxFinite)
    val maxY = (vh * (safeScale - 1.0) / 2.0).coerceIn(0.0, maxFinite)

    val desiredX = ox + px
    val desiredY = oy + py
    val nextX = desiredX.coerceIn(-maxX, maxX)
    val nextY = desiredY.coerceIn(-maxY, maxY)
    val overflowY = desiredY - nextY
    val listScrollDelta = if (abs(overflowY) > ZOOM_VERTICAL_OVERFLOW_EPSILON_PX.toDouble()) {
        (-overflowY / safeScale).coerceIn(-maxFinite, maxFinite)
    } else {
        0.0
    }
    return ZoomedPanStep(
        offsetX = nextX.toFloat(),
        offsetY = nextY.toFloat(),
        listScrollDelta = listScrollDelta.toFloat()
    )
}

private suspend fun centerProgrammaticRow(
    listState: LazyListState,
    targetRow: Int,
    zoomScale: Float,
    zoomOffsetY: Float,
    beforeScrollLayout: LazyListLayoutInfo
): LazyListLayoutInfo? {
    val refreshed = listState.layoutInfo.takeIf { info ->
        isProgrammaticLayoutRefreshed(beforeScrollLayout, info, targetRow)
    } ?: withTimeoutOrNull(120) {
        snapshotFlow { listState.layoutInfo }
            .first { info -> isProgrammaticLayoutRefreshed(beforeScrollLayout, info, targetRow) }
    } ?: listState.layoutInfo.takeIf { info ->
        isProgrammaticLayoutRefreshed(beforeScrollLayout, info, targetRow)
    } ?: return null
    val delta = resolveProgrammaticCenterScrollDelta(
        targetRowIndex = targetRow,
        layoutInfo = refreshed,
        zoomScale = zoomScale,
        zoomOffsetY = zoomOffsetY
    )
    if (delta != 0f && delta.isFinite()) {
        listState.scrollBy(delta)
    }
    return refreshed
}

// Horizontal gutter of the single-page column; the smart-fit plan must use the same page width.
private val PdfPageGutterSingle = 10.dp

// Geometry of the reader top bar, shared by the composables below and by the width budget handed
// to resolvePdfTopBarLayout(paneWidthDp, isExpandedScreen, widths, controls, fontScale): changing
// a padding here changes the budget with it. Internal so the budget tests use the same numbers.
internal val PdfTopBarRowHorizontalPadding = 6.dp
internal val PdfTopBarTitleEndPadding = 8.dp
internal val PdfTopBarLabelFontSize = 12.sp
internal val PdfTopBarCapsuleBorder = 0.5.dp
internal val PdfTopBarCapsulePadding = 3.dp
internal val PdfTopBarCapsuleSegmentHorizontalPadding = 13.dp
internal val PdfTopBarCapsuleSpacer = 6.dp
internal val PdfTopBarCapsuleSpinnerSize = 12.dp
internal val PdfTopBarCapsuleSpinnerGap = 5.dp
internal val PdfTopBarToggleHorizontalPadding = 10.dp
internal val PdfTopBarToggleIconSize = 17.dp
internal val PdfTopBarToggleLabelGap = 4.dp
internal val PdfTopBarTwoPageToggleSpacer = 4.dp
internal val PdfTopBarNotesToggleSpacer = 2.dp

/**
 * Colour filters that put the page bitmap on a paper tint, created once per tint. The untouched
 * original page has none; the night page keeps the soft inversion the reader has always used
 * (white becomes #19191B, black becomes #E5E0D8; see `PdfPaperTint.colorMatrixArgb`).
 */
private val paperTintColorFilters = EnumMap<PdfPaperTint, ColorFilter?>(PdfPaperTint::class.java)

private fun paperTintColorFilter(tint: PdfPaperTint): ColorFilter? {
    if (paperTintColorFilters.containsKey(tint)) return paperTintColorFilters[tint]
    val filter = tint.colorMatrixArgb()?.let { ColorFilter.colorMatrix(ColorMatrix(it)) }
    paperTintColorFilters[tint] = filter
    return filter
}

/** Spoken name of each paper tint in the overflow menu. */
private val PdfPaperTint.labelRes: Int
    get() = when (this) {
        PdfPaperTint.ORIGINAL_WHITE -> R.string.reader_pdf_viewer_paper_tint_original_white
        PdfPaperTint.WARM_PAPER -> R.string.reader_pdf_viewer_paper_tint_warm_paper
        PdfPaperTint.SOFT_GRAY -> R.string.reader_pdf_viewer_paper_tint_soft_gray
        PdfPaperTint.NIGHT -> R.string.reader_pdf_viewer_paper_tint_night
    }

private sealed interface PdfDocumentLoadState {
    data object Loading : PdfDocumentLoadState
    data class Ready(val renderer: PdfPageRenderer) : PdfDocumentLoadState
    data class Error(val kind: PdfErrorKind, val detail: String) : PdfDocumentLoadState
}

/** Identity of one item's one PDF attachment for the split-notes selection memory. */
internal data class PdfSplitNoteSelectionKey(
    val itemKey: String,
    val attachmentKey: String
)

/**
 * Remembers which note summary the user selected in the PDF split-notes pane.
 *
 * The pane leaves composition when the fold narrows the window (the outer display has no split
 * layout) and its `notes` list gets a new identity on every sync emission, so local Compose state
 * used to fall back to the first note. Keying the choice by (itemKey, attachmentKey) lets a rebuilt
 * pane restore exactly the note the user was reading, while a note deleted in Zotero falls back to
 * the pane's normal first-note default.
 *
 * Pure Kotlin (no Compose/Android types) so the restore rules can be unit-tested on the JVM.
 */
internal data class PdfSplitNoteSelections(
    private val selections: Map<PdfSplitNoteSelectionKey, String> = emptyMap()
) {
    fun select(itemKey: String, attachmentKey: String, noteKey: String): PdfSplitNoteSelections {
        if (itemKey.isBlank() || attachmentKey.isBlank() || noteKey.isBlank()) return this
        return copy(
            selections = selections +
                (PdfSplitNoteSelectionKey(itemKey, attachmentKey) to noteKey)
        )
    }

    fun selectedNoteKey(itemKey: String, attachmentKey: String): String? =
        selections[PdfSplitNoteSelectionKey(itemKey, attachmentKey)]

    /** The remembered note only while it still exists in the pane's current summary list. */
    fun restore(
        itemKey: String,
        attachmentKey: String,
        availableNoteKeys: Collection<String>
    ): String? = selectedNoteKey(itemKey, attachmentKey)?.takeIf { it in availableNoteKeys }

    /** Flat [itemKey, attachmentKey, noteKey] triples for `rememberSaveable`. */
    fun encode(): List<String> = selections.entries.flatMap { (key, noteKey) ->
        listOf(key.itemKey, key.attachmentKey, noteKey)
    }

    companion object {
        fun decode(encoded: List<String>): PdfSplitNoteSelections {
            if (encoded.size % 3 != 0) return PdfSplitNoteSelections()
            var restored = PdfSplitNoteSelections()
            for (index in encoded.indices step 3) {
                restored = restored.select(
                    itemKey = encoded[index],
                    attachmentKey = encoded[index + 1],
                    noteKey = encoded[index + 2]
                )
            }
            return restored
        }
    }
}

internal val PdfSplitNoteSelectionsSaver: Saver<PdfSplitNoteSelections, List<String>> = Saver(
    save = { it.encode() },
    restore = { PdfSplitNoteSelections.decode(it) }
)

internal val PdfPaperTintSavedStateSaver: Saver<PdfPaperTint?, String> = Saver(
    save = { it?.name }, restore = { n -> PdfPaperTint.entries.firstOrNull { it.name == n } })
internal val PdfLightPaperTintSavedStateSaver: Saver<PdfPaperTint, String> = Saver(
    save = { it.name }, restore = { n -> PdfPaperTint.entries.firstOrNull { it.name == n } ?: PdfPaperTint.WARM_PAPER })

/**
 * Split-notes / two-page layout decisions for the reader.
 *
 * Two-page spread is a saved user preference, never a transient side effect of another toggle.
 * It only renders when the window is wide enough for two readable pages and the split notes pane
 * is not already consuming 42% of that width. Folding therefore suspends the mode without erasing
 * the choice, and unfolding brings it back.
 */
internal object PdfSplitLayoutPolicy {
    /** Material's expanded-window boundary; narrower windows cannot host two readable pages. */
    const val TWO_PAGE_SPREAD_MIN_WINDOW_WIDTH_DP = 840

    fun twoPageSpreadAvailable(windowWidthDp: Int): Boolean =
        windowWidthDp >= TWO_PAGE_SPREAD_MIN_WINDOW_WIDTH_DP

    fun effectiveTwoPageSpread(
        windowWidthDp: Int,
        userEnabled: Boolean,
        splitNotesVisible: Boolean
    ): Boolean = userEnabled &&
        !splitNotesVisible &&
        twoPageSpreadAvailable(windowWidthDp)

    /** Last scrollable row index: one row per page, or one row per two-page spread. */
    fun maxRowIndex(twoPageSpread: Boolean, totalPages: Int): Int {
        if (totalPages <= 0) return 0
        return if (twoPageSpread) {
            ((totalPages + 1) / 2 - 1).coerceAtLeast(0)
        } else {
            (totalPages - 1).coerceAtLeast(0)
        }
    }

    /**
     * Row to scroll to when the *effective* spread mode flips while the reader stays on the same
     * place (spread toggle, fold, or the split-notes pane opening/closing).
     *
     * The scroll row is the only mode-independent position: a page index is already expressed in
     * the mode current when it is read, so feeding it back into the mode change converts twice
     * (single-page row 10, page 11 -> page index 20 -> two-page row 10, pages 21-22). Convert the
     * old row with the mode it was scrolled in, then map that page onto a row of the new mode.
     */
    fun rowForModeSwitch(
        previousRowIndex: Int,
        wasTwoPageSpread: Boolean,
        nowTwoPageSpread: Boolean,
        totalPages: Int,
        anchorPageIndex: Int = -1
    ): Int {
        if (totalPages <= 0) return 0
        val leftPage = if (wasTwoPageSpread) previousRowIndex * 2 else previousRowIndex
        val anchoredPage = if (
            wasTwoPageSpread &&
            !nowTwoPageSpread &&
            anchorPageIndex in 0 until totalPages &&
            anchorPageIndex / 2 == previousRowIndex
        ) {
            anchorPageIndex
        } else {
            leftPage
        }
        val page = anchoredPage.coerceIn(0, totalPages - 1)
        return (if (nowTwoPageSpread) page / 2 else page)
            .coerceIn(0, maxRowIndex(nowTwoPageSpread, totalPages))
    }

    /** Target row and spread anchor carried across an effective spread-mode flip. */
    data class ModeSwitchPlan(
        val targetRow: Int,
        val anchorPageIndex: Int
    )

    /**
     * Plans the scroll and anchor for a mode flip. Entering the spread anchors the current
     * single-page row as a page so toggling at an odd page keeps that page; leaving the spread
     * converts the row (preferring the anchored right page when it belongs to the row) into the
     * single page row, which is also the new anchor. Staying in the same mode keeps the anchor.
     */
    fun planModeSwitch(
        previousRowIndex: Int,
        wasTwoPageSpread: Boolean,
        nowTwoPageSpread: Boolean,
        totalPages: Int,
        anchorPageIndex: Int = -1
    ): ModeSwitchPlan {
        if (totalPages <= 0) return ModeSwitchPlan(targetRow = 0, anchorPageIndex = -1)
        val targetRow = rowForModeSwitch(
            previousRowIndex = previousRowIndex,
            wasTwoPageSpread = wasTwoPageSpread,
            nowTwoPageSpread = nowTwoPageSpread,
            totalPages = totalPages,
            anchorPageIndex = anchorPageIndex
        )
        val nextAnchor = when {
            !wasTwoPageSpread && nowTwoPageSpread ->
                previousRowIndex.coerceIn(0, totalPages - 1)
            wasTwoPageSpread && !nowTwoPageSpread -> targetRow
            else -> anchorPageIndex
        }
        return ModeSwitchPlan(targetRow = targetRow, anchorPageIndex = nextAnchor)
    }

    /**
     * Scope of the split-notes selection memory. Notes belong to the parent item, so every
     * attachment of the same item shares one memory; an attachment without a parent falls back
     * to its own key.
     */
    fun splitNoteScopeKey(parentItemKey: String?, attachmentKey: String): String =
        parentItemKey?.takeIf { it.isNotBlank() } ?: attachmentKey
}

/**
 * Pure read-only, high-DPI, foldable-optimized native PDF viewer built on [android.graphics.pdf.PdfRenderer].
 *
 * Key capabilities:
 * - Continuous vertical pagination with accurate aspect-ratio placeholders and subtle paper elevation
 * - Pinch-to-zoom (1x..3.5x), double-tap (1x <-> 2x), pan with seamless cross-page vertical overflow,
 *   and debounced asynchronous high-DPI re-rendering for razor-sharp math formulas & footnotes
 * - Single-tap immersive hide/show of translucent glassmorphic top & bottom chrome; the top bar
 *   sheds low-frequency controls into an overflow menu when the pane is narrow (split or compact)
 * - One-tap proven original<->bilingual pair switcher with automatic page-progress continuity;
 *   every other PDF is picked explicitly from a filename list (no first-attachment guess)
 * - Vivo X Fold 6 expanded-screen optimizations: Two-Page Spread mode & 58%/42% PDF + Notes split pane
 * - Four eye-comfort paper tints (original white / warm paper / soft gray / night) chosen from
 *   swatches in the overflow menu; the night page is the soft OLED-friendly inversion
 * - Optional keep-screen-on, and a double-tap smart fit that trims wide margins
 * - Smooth page scrubber with live monospace readout and debounced reading progress persistence
 * - Four-way open-failure diagnosis (missing / empty / password-protected / corrupted) with a
 *   "重新下载" recovery path when the host supplies one and an "外部打开" fallback that is
 *   always available
 */
@Composable
fun PdfViewerScreen(
    paperTitle: String,
    siblingPdfAttachments: List<AttachmentEntity>,
    currentAttachment: AttachmentEntity,
    pdfFile: File,
    // CursorWindow-safe summaries only; no note body is carried in this list.
    notes: List<NoteSummaryRow> = emptyList(),
    annotations: List<AnnotationEntity> = emptyList(),
    isExpandedScreen: Boolean = false,
    initialPage: Int = currentAttachment.lastReadPage.coerceAtLeast(0),
    nightInvert: Boolean = false,
    initialShowSplitNotes: Boolean = false,
    initialTwoPageSpread: Boolean = false,
    reloadToken: Long = 0L,
    onSwitchAttachment: (AttachmentEntity) -> Unit,
    onPageChanged: (pageIndex: Int, totalPages: Int) -> Unit,
    onOpenExternal: (File) -> Unit,
    onBack: () -> Unit,
    onRedownload: ((AttachmentEntity) -> Unit)? = null,
    onToggleNightInvert: ((Boolean) -> Unit)? = null,
    onToggleSplitNotes: ((Boolean) -> Unit)? = null,
    onToggleTwoPageSpread: ((Boolean) -> Unit)? = null,
    onSwitchAttachmentWithPage: ((targetAttachment: AttachmentEntity, currentPageIndex: Int) -> Unit)? = null,
    onSwitchAttachmentToExplicitPage: ((targetAttachment: AttachmentEntity, pageIndex: Int) -> Unit)? = null,
    switchingAttachmentKey: String? = null,
    /** Targets whose most recent switch failed; the optimistic pending spinner must stop. */
    failedSwitchKeys: Set<String> = emptySet(),
    /** Attachments backed by a real readable cache file (for the "已离线" picker label). */
    offlineAttachmentKeys: Set<String> = emptySet(),
    onOpenExternalUrl: (String) -> Unit = {},
    // CursorWindow-safe body loader for the split pane. Called only when the user explicitly
    // expands one note; the summary list itself never carries htmlContent / plainText.
    onLoadNoteContent: suspend (noteKey: String) -> NoteEntity? = { null },
    /**
     * The user's stored manual original <-> translation pair for this item. Null (or a row that is
     * no longer effective) keeps the filename-based automatic rule exactly as before.
     */
    manualBilingualPair: BilingualPairEntity? = null,
    noteContentSlot: (@Composable (notes: List<NoteSummaryRow>, annotations: List<AnnotationEntity>) -> Unit)? = null,
    // v1.3.0 comfort controls. Every one of them falls back to state kept inside the reader, so a
    // host that passes none of them compiles and behaves exactly as before; the host wires its
    // persisted preferences through the callbacks later.
    /** Chosen paper tint, or null to derive it from [nightInvert] and the app theme. */
    paperTint: PdfPaperTint? = null,
    onPaperTintChange: ((PdfPaperTint) -> Unit)? = null,
    /** Keep the screen on while the reader is open; null falls back to the reader's own switch. */
    keepScreenOn: Boolean? = null,
    onKeepScreenOnChange: ((Boolean) -> Unit)? = null,
    /** Double-tap smart fit; null falls back to the reader's own switch (on by default). */
    smartFitEnabled: Boolean? = null,
    onSmartFitEnabledChange: ((Boolean) -> Unit)? = null,
    /** Last light paper remembered for the night toggle; null falls back to the theme default. */
    lastLightPaperTint: PdfPaperTint? = null,
    sessionGeneration: Long = 0L,
    modifier: Modifier = Modifier,
    /** Includes the status bar, the optional second row and the printed rule. */
    onTopBarHeightChanged: (Dp) -> Unit = {}
) {
    val coroutineScope = rememberCoroutineScope()
    val context = LocalContext.current
    val strings = rememberAppStrings()
    val density = LocalDensity.current

    // Track internal night-invert fallback if caller does not drive it externally.
    var localNightInvert by rememberSaveable { mutableStateOf(nightInvert) }
    LaunchedEffect(nightInvert) {
        localNightInvert = nightInvert
    }
    val effectiveNightInvert = if (onToggleNightInvert != null) nightInvert else localNightInvert

    // Paper tint (v1.3.0). The host's choice wins; otherwise the reader remembers its own, and a
    // missing choice migrates the legacy night-invert switch instead of resetting it.
    val appDarkTheme = LocalDarkTheme.current
    var localPaperTint by rememberSaveable(stateSaver = PdfPaperTintSavedStateSaver) { mutableStateOf<PdfPaperTint?>(null) }
    var lastNonNightTint by rememberSaveable(stateSaver = PdfLightPaperTintSavedStateSaver) {
        mutableStateOf(
            PdfReadingComfort.lastLightPaperTintFor(
                selectedTint = paperTint ?: localPaperTint,
                rememberedLightTint = lastLightPaperTint
            )
        )
    }
    val effectivePaperTint = PdfReadingComfort.resolvePaperTint(
        storedTint = paperTint ?: localPaperTint,
        legacyNightInvert = effectiveNightInvert,
        appDarkTheme = appDarkTheme
    )
    // Keep the night button's return paper in step with the host's persisted light choice and
    // remembered last light paper, so night on/off returns to the same paper as the Settings
    // night switch and never overwrites the remembered light paper with the theme default.
    LaunchedEffect(paperTint, lastLightPaperTint) {
        if (paperTint == null && lastLightPaperTint == null) return@LaunchedEffect
        lastNonNightTint = PdfReadingComfort.lastLightPaperTintFor(
            selectedTint = paperTint,
            rememberedLightTint = lastLightPaperTint
        )
    }
    // The reader's chrome is dark for the night page and in a dark-themed app, whatever the
    // paper: light text never sits on the light chrome and dark text never on the dark one.
    val chromeDark = effectivePaperTint.isNight || appDarkTheme

    // Keep screen on (v1.3.0): no permission; the window flag follows this composition only.
    var localKeepScreenOn by rememberSaveable {
        mutableStateOf(PdfReadingComfort.DEFAULT_KEEP_SCREEN_ON)
    }
    val effectiveKeepScreenOn = PdfReadingComfort.resolveKeepScreenOn(keepScreenOn ?: localKeepScreenOn)

    // Double-tap smart fit (v1.3.0), on by default.
    var localSmartFit by rememberSaveable {
        mutableStateOf(PdfReadingComfort.DEFAULT_SMART_FIT_ENABLED)
    }
    val effectiveSmartFit = PdfReadingComfort.resolveSmartFitEnabled(smartFitEnabled ?: localSmartFit)

    fun selectPaperTint(tint: PdfPaperTint) {
        localPaperTint = tint
        if (!tint.isNight) lastNonNightTint = tint
        onPaperTintChange?.invoke(tint)
        // The legacy night-invert preference stays coherent with the chosen paper.
        val night = PdfReadingComfort.legacyNightInvertValue(tint)
        localNightInvert = night
        onToggleNightInvert?.invoke(night)
    }

    // Keep system status/navigation bar icons legible against the reader's canvas, and restore
    // the app theme's appearance cleanly when closing the reader.
    PdfSystemBarAppearanceEffect(nightInvert = chromeDark)
    PdfKeepScreenOnEffect(enabled = effectiveKeepScreenOn)

    // Foldable expanded-screen modes: two-page spread & left-PDF/right-notes split pane.
    // isTwoPageSpread is the user's saved choice, not the rendered mode: a narrow window (folded
    // outer display) or an open notes pane suspends it for the current frame without overwriting
    // the choice, so unfolding restores the layout the user picked. The host seeds it from the
    // document session so closing and reopening the same PDF keeps the choice too.
    var isTwoPageSpread by rememberSaveable { mutableStateOf(initialTwoPageSpread) }
    var showSplitNotes by rememberSaveable { mutableStateOf(initialShowSplitNotes && isExpandedScreen) }
    LaunchedEffect(initialShowSplitNotes) {
        if (isExpandedScreen) {
            showSplitNotes = initialShowSplitNotes
        }
    }
    LaunchedEffect(isExpandedScreen) {
        if (!isExpandedScreen) {
            // Split panes only exist on the inner display; keep the host session unchanged so
            // unfolding can restore the reading layout instead of silently losing it.
            showSplitNotes = false
        } else if (initialShowSplitNotes) {
            showSplitNotes = true
        }
    }

    // The split pane leaves composition when the fold narrows the window or when the notes flow
    // re-emits; remember the selected summary per (item, attachment) so the rebuilt pane restores
    // it instead of silently jumping back to the first note.
    var splitNoteSelections by rememberSaveable(stateSaver = PdfSplitNoteSelectionsSaver) {
        mutableStateOf(PdfSplitNoteSelections())
    }
    val splitNoteItemKey = PdfSplitLayoutPolicy.splitNoteScopeKey(
        parentItemKey = currentAttachment.parentItemKey,
        attachmentKey = currentAttachment.key
    )

    // Controls visibility (single tap toggles immersive reading).
    var controlsVisible by rememberSaveable { mutableStateOf(true) }

    // Retry trigger for error recovery.
    var retryNonce by remember { mutableIntStateOf(0) }

    // Reading-session token (host Activity ViewModelStore scope, only a random UUID):
    // configuration recreation keeps the same ViewModel -> same token -> pendingPageTransfer can
    // be restored; non-configuration destroy or process death yields a new ViewModel -> new token
    // -> stale saved state is rejected. The pending value itself stays in the rememberSaveable
    // state below and is not hoisted into the ViewModel.
    val landingSessionToken: PdfViewerLandingSessionToken = viewModel(
        factory = PdfViewerLandingSessionToken.factory
    )

    // Preserve reading position across Original <-> Bilingual attachment switches during
    // configuration recreation within the same reading session (ViewModelStore). The saved value
    // carries the session token, so a value saved by another ViewModelStore (non-configuration
    // destroy) or a dead process is rejected instead of landing a fresh open on a stale page.
    var pendingPageTransfer by rememberSaveable(
        stateSaver = pendingPageTransferSaver(landingSessionToken.token)
    ) {
        mutableStateOf<PageTransferState?>(null)
    }

    // Optimistic switch indicator: a cached target still spends time in an MD5 check before the
    // ViewModel publishes switchingProgress, which used to look like a dead tap on big files.
    val switchUiState = remember { PdfAttachmentSwitchUiState() }
    val switchUi by switchUiState.state.collectAsState()
    val pendingSwitchKey = switchUi.pendingSwitchKey
    LaunchedEffect(currentAttachment.key) {
        switchUiState.onActiveAttachmentChanged()
    }
    LaunchedEffect(pendingSwitchKey, failedSwitchKeys) {
        switchUiState.onFailedKeysChanged(failedSwitchKeys)
    }
    LaunchedEffect(switchingAttachmentKey) {
        switchUiState.onSwitchingAttachmentChanged(switchingAttachmentKey)
    }
    LaunchedEffect(pendingSwitchKey) {
        val requestedKey = pendingSwitchKey ?: return@LaunchedEffect
        // Expire the optimistic spinner if the switch fails without a session change.
        delay(10_000L)
        switchUiState.expirePending(requestedKey)
    }
    val effectiveSwitchingKey = switchingAttachmentKey ?: pendingSwitchKey

    // Document loading state and lifecycle-safe PdfPageRenderer holder.
    var loadState by remember { mutableStateOf<PdfDocumentLoadState>(PdfDocumentLoadState.Loading) }
    val renderLifecycle = remember { PdfDocumentRenderLifecycle<PdfPageRenderer> { it.close() } }
    val activeRenderer = (loadState as? PdfDocumentLoadState.Ready)?.renderer
    // Renderer whose initial landing scroll has finished. Progress may only be written while this
    // is still the active renderer; every new renderer waits for its own scroll.
    var settledInitialScrollRenderer by remember { mutableStateOf<PdfPageRenderer?>(null) }

    // Sticky memory-pressure level (ComponentCallbacks2/onLowMemory) passed to PdfDocumentCanvas;
    // reset when a new renderer becomes ready and whenever the foreground lifecycle resumes.
    var memoryPressure by remember { mutableStateOf(PdfMemoryPressure.NONE) }
    val memoryPressureLifecycleOwner = LocalLifecycleOwner.current
    DisposableEffect(memoryPressureLifecycleOwner) {
        val observer = LifecycleEventObserver { _, event ->
            if (event == Lifecycle.Event.ON_RESUME) memoryPressure = PdfMemoryPressure.NONE
        }
        memoryPressureLifecycleOwner.lifecycle.addObserver(observer)
        onDispose { memoryPressureLifecycleOwner.lifecycle.removeObserver(observer) }
    }

    // Latest callbacks for safe flush in DisposableEffect.
    val latestOnPageChanged by rememberUpdatedState(onPageChanged)

    // Classify sibling PDFs for the Original / Bilingual capsule switcher.
    val pdfCandidates = remember(siblingPdfAttachments, currentAttachment) {
        resolvePdfCandidates(currentAttachment, siblingPdfAttachments)
    }
    val bilingualTargets = remember(pdfCandidates, currentAttachment, manualBilingualPair) {
        resolveBilingualTargets(currentAttachment, pdfCandidates, manualBilingualPair)
    }
    // The pair shown in the PDF list is independent of the active attachment: a third PDF (scan,
    // supplement, other edition) must not hide which two files the capsule/list are pairing.
    val pdfListPair = remember(pdfCandidates, manualBilingualPair) {
        resolveBilingualPair(pdfCandidates, manualBilingualPair)
    }
    // The capsule must follow the same pair: a manually designated translation is the bilingual
    // side even when its filename carries no marker; outside the pair the filename rule remains.
    val isCurrentBilingual = remember(currentAttachment, bilingualTargets) {
        if (bilingualTargets.canToggle) {
            bilingualTargets.bilingual?.key == currentAttachment.key
        } else {
            isBilingualPdf(currentAttachment)
        }
    }
    val originalPdf = bilingualTargets.original
    val bilingualPdf = bilingualTargets.bilingual
    val canToggleBilingual = bilingualTargets.canToggle

    // Open & close native PdfPageRenderer safely whenever file or attachment changes.
    LaunchedEffect(pdfFile.absolutePath, currentAttachment.key, retryNonce, reloadToken) {
        // Probe the restore/visible page first, then its nearest neighbours. A deep restore no
        // longer spends four openPage() calls on the cover before the first viewport gets exact
        // heights.
        openPdfDocumentProbingInitialPage(
            lifecycle = renderLifecycle,
            initialPage = initialPage,
            probeHandle = { opened -> PdfPageRendererMetricProbe(opened) },
            onLoading = { loadState = PdfDocumentLoadState.Loading },
            open = { PdfPageRenderer.open(pdfFile, strings) },
            isActive = { currentCoroutineContext().isActive },
            onError = { err ->
                val error = err
                    ?: PdfOpenException.CorruptedPdfException(
                        strings[R.string.reader_pdf_viewer_open_failed]
                    )
                loadState = PdfDocumentLoadState.Error(
                    kind = classifyPdfOpenException(error),
                    detail = error.message.orEmpty()
                )
            },
            onReady = { opened -> memoryPressure = PdfMemoryPressure.NONE; loadState = PdfDocumentLoadState.Ready(opened) }
        )
    }

    // Unconditionally close the active renderer the lifecycle still owns when the composition
    // leaves or the lifecycle identity changes. This must stay in its own
    // DisposableEffect(renderLifecycle): DisposableEffect(activeRenderer, context) is disposed on
    // every document switch/reload/ready (activeRenderer change), which would otherwise dispose
    // the lifecycle permanently on the first renderer change.
    DisposableEffect(renderLifecycle) {
        onDispose {
            renderLifecycle.dispose()
        }
    }

    // List state & zoom state.
    val listState = rememberLazyListState()
    var scale by remember { mutableFloatStateOf(MIN_ZOOM) }
    var offsetX by remember { mutableFloatStateOf(0f) }
    var offsetY by remember { mutableFloatStateOf(0f) }
    var settledZoom by remember { mutableFloatStateOf(MIN_ZOOM) }
    var viewportSize by remember { mutableStateOf(IntSize.Zero) }
    var zoomAnimJob by remember { mutableStateOf<Job?>(null) }
    var isZoomInteracting by remember { mutableStateOf(false) }
    // Explicit open/jump page inside a spread row. Deliberately not keyed by the attachment:
    // during the attachment-switch composition the old anchor must survive so the flush effect
    // still writes the old page, and the new renderer's landing overwrites it afterwards.
    var spreadAnchorPage by remember { mutableIntStateOf(-1) }
    var programmaticAnchorPage by remember { mutableIntStateOf(-1) }
    // Depth of in-flight programmatic list scrolls (landing/mode/jump scrollToItem + centerProgrammaticRow).
    // Non-zero suppresses the snapshotFlow release so programmatic moves never drop the anchor.
    var programmaticScrollDepth by remember { mutableIntStateOf(0) }
    // Final (firstVisibleItemIndex to scrollOffset) pairs produced by programmatic scrolls whose
    // delayed snapshotFlow emission has not been consumed yet. Programmatic moves never release the
    // anchor; the collector consumes them via resolveProgrammaticListMove.
    var programmaticSettledPositions by remember { mutableStateOf<List<Pair<Int, Int>>>(emptyList()) }
    // Last (firstVisibleItemIndex to scrollOffset) delivered by the snapshotFlow collector,
    // including emissions observed while a programmatic scroll is still in flight. Effects record
    // their settled position only when it differs from this observed position, so an emission that
    // was already consumed while in flight never leaves an unconsumable pending entry.
    var lastObservedListPosition by remember {
        mutableStateOf(listState.firstVisibleItemIndex to listState.firstVisibleItemScrollOffset)
    }

    // Debounce zoom settling to trigger high-DPI bitmap re-render. Tier upgrades are held back
    // while a pinch is still in flight so a continuous gesture never queues a render per frame.
    LaunchedEffect(scale, isZoomInteracting) {
        if (isZoomInteracting) return@LaunchedEffect
        if (abs(scale - settledZoom) < 0.01f) return@LaunchedEffect
        delay(ZOOM_RERENDER_DEBOUNCE_MS)
        settledZoom = scale
    }
    val targetRenderTier = remember(settledZoom) { PdfRenderTier.forZoom(settledZoom) }

    // Effective two-page spread: the saved preference applies only while the actual window is wide
    // enough and the split notes pane is not already taking 42% of it.
    val windowWidthDp = LocalConfiguration.current.screenWidthDp.coerceAtLeast(0)
    val canUseTwoPageSpread = PdfSplitLayoutPolicy.twoPageSpreadAvailable(windowWidthDp)
    val showNotesPane = isExpandedScreen && showSplitNotes
    val effectiveTwoPageSpread = PdfSplitLayoutPolicy.effectiveTwoPageSpread(
        windowWidthDp = windowWidthDp,
        userEnabled = isTwoPageSpread,
        splitNotesVisible = showNotesPane
    )
    // Single conversion state machine for landing, mode flips and explicit jumps.
    val scrollCoordinator = remember {
        PdfViewerScrollCoordinator<PdfPageRenderer>(initialMode = effectiveTwoPageSpread)
    }
    val releaseProgrammaticAnchorOnUserScroll = {
        scrollCoordinator.onUserScrollStarted()
        if (!effectiveTwoPageSpread) spreadAnchorPage = -1
        programmaticAnchorPage = -1
        programmaticSettledPositions = emptyList()
    }
    val latestReleaseProgrammaticAnchorOnUserScroll by rememberUpdatedState(releaseProgrammaticAnchorOnUserScroll)
    val latestEffectiveTwoPageSpread by rememberUpdatedState(effectiveTwoPageSpread)

    LaunchedEffect(listState) {
        var prevIndex = listState.firstVisibleItemIndex
        var prevOffset = listState.firstVisibleItemScrollOffset
        snapshotFlow { listState.firstVisibleItemIndex to listState.firstVisibleItemScrollOffset }
            .collect { (idx, offset) ->
                val outcome = resolveProgrammaticListMove(
                    programmaticScrollInFlight = programmaticScrollDepth > 0,
                    pendingSettledPositions = programmaticSettledPositions,
                    anchorActive = scrollCoordinator.hasActiveAnchor(),
                    oldIndex = prevIndex,
                    oldOffset = prevOffset,
                    newIndex = idx,
                    newOffset = offset
                )
                programmaticSettledPositions = outcome.pendingSettledPositions
                if (outcome.releaseAnchor) {
                    latestReleaseProgrammaticAnchorOnUserScroll()
                }
                prevIndex = idx
                prevOffset = offset
                lastObservedListPosition = idx to offset
            }
    }

    val pageCount = activeRenderer?.pageCount ?: 0
    val pageProgressPersistable = shouldPersistPdfProgress(
        pageCount = pageCount,
        activeRenderer = activeRenderer,
        settledRenderer = settledInitialScrollRenderer
    )

    // Row index under the vertical center: the page row in single-page mode, the spread row in
    // two-page mode. The row is mode-independent; only the mapping below depends on the spread.
    val centeredRowIndex by remember(listState) {
        derivedStateOf {
            resolveCenteredRowIndex(
                firstVisibleItemIndex = listState.firstVisibleItemIndex,
                layoutInfo = listState.layoutInfo,
                zoomScale = scale,
                zoomOffsetY = offsetY
            )
        }
    }

    // Derive current 0-based page index accurately from the item covering the vertical center.
    val currentPageIndex by remember(
        centeredRowIndex,
        pageCount,
        effectiveTwoPageSpread,
        spreadAnchorPage,
        programmaticAnchorPage
    ) {
        derivedStateOf {
            resolveCurrentPageIndex(
                centeredRowIndex = centeredRowIndex,
                pageCount = pageCount,
                isTwoPageSpread = effectiveTwoPageSpread,
                anchorPageIndex = spreadAnchorPage,
                programmaticAnchorPageIndex = programmaticAnchorPage
            )
        }
    }

    val latestMemoryPressurePageIndex by rememberUpdatedState(currentPageIndex)
    DisposableEffect(activeRenderer, context) {
        val appContext = context.applicationContext
        val memoryCallback = if (activeRenderer != null && appContext != null) {
            object : ComponentCallbacks2 {
                override fun onConfigurationChanged(newConfig: Configuration) = Unit

                override fun onLowMemory() {
                    activeRenderer.evictCachedBitmapsExcept { it.pageIndex == latestMemoryPressurePageIndex }
                    activeRenderer.trimMemoryCache(0f)
                    memoryPressure = memoryPressure.escalate(PdfMemoryPressure.CRITICAL)
                }

                @Suppress("DEPRECATION")
                override fun onTrimMemory(level: Int) {
                    val pressure = pdfMemoryPressureForTrimLevel(level)
                    when (pressure) {
                        PdfMemoryPressure.BACKGROUND, PdfMemoryPressure.CRITICAL -> {
                            activeRenderer.evictCachedBitmapsExcept { it.pageIndex == latestMemoryPressurePageIndex }
                            activeRenderer.trimMemoryCache(0f)
                        }
                        PdfMemoryPressure.LOW -> activeRenderer.trimMemoryCache(0.25f)
                        PdfMemoryPressure.MODERATE -> activeRenderer.trimMemoryCache(0.5f)
                        PdfMemoryPressure.NONE -> Unit
                    }
                    memoryPressure = memoryPressure.escalate(pressure)
                }
            }.also { appContext.registerComponentCallbacks(it) }
        } else {
            null
        }
        onDispose {
            if (memoryCallback != null) {
                runCatching { appContext?.unregisterComponentCallbacks(memoryCallback) }
            }
            renderLifecycle.closeIfCurrent(activeRenderer)
        }
    }

    // Warm page sizes for the page the reader is actually on and its nearest neighbours only.
    // Restarting the bounded window follows the visible page after a TOC/annotation/scrubber
    // jump; the short delay coalesces a fling so the budget is not spent on pages already
    // leaving the screen. Far-away pages are probed on demand by their own PdfPageSheet.
    LaunchedEffect(activeRenderer, currentPageIndex) {
        val renderer = activeRenderer ?: return@LaunchedEffect
        delay(METRIC_PROBE_START_DELAY_MS)
        probeNearbyMetricsForListState(
            listState = listState,
            pageCount = pageCount,
            isTwoPageSpread = effectiveTwoPageSpread,
            probeHandle = PdfPageRendererMetricProbe(renderer),
            zoomScale = scale,
            zoomOffsetY = offsetY,
            anchorPageIndex = spreadAnchorPage,
            programmaticAnchorPageIndex = programmaticAnchorPage
        )
    }

    var lastDispatchedPage by remember(currentAttachment.key, sessionGeneration) {
        mutableIntStateOf(currentAttachment.lastReadPage.coerceAtLeast(0))
    }
    var lastDispatchedTotal by remember(currentAttachment.key, sessionGeneration) {
        mutableIntStateOf(currentAttachment.totalPages.coerceAtLeast(0))
    }

    // Scroll to initial or transferred page whenever a new renderer becomes ready.
    // [initialPage] arrives already resolved by the host: the open-time page for a fresh
    // document, or the session's latest page when a rebuilt reader (Activity recreation) or a
    // redownload reopens a document the session has already landed on.
    // The landing row is computed once by the scroll coordinator, so a same-frame spread flip
    // reuses the landing record instead of converting the page a second time.
    LaunchedEffect(activeRenderer) {
        val renderer = activeRenderer
        if (renderer == null) {
            scrollCoordinator.onRendererCleared()
            return@LaunchedEffect
        }
        val total = renderer.pageCount
        val mode = effectiveTwoPageSpread
        if (total <= 0) {
            scrollCoordinator.onRendererReady(renderer, destinationPage = 0, pageCount = 0, mode = mode)
            return@LaunchedEffect
        }
        // Reset zoom cleanly on document switch.
        zoomAnimJob?.cancel()
        scale = MIN_ZOOM
        offsetX = 0f
        offsetY = 0f
        settledZoom = MIN_ZOOM

        val landing = resolvePdfViewerLanding(
            initialPage = initialPage,
            totalPages = total,
            pendingTransfer = pendingPageTransfer,
            targetAttachmentKey = currentAttachment.key
        )
        if (landing.transfer != null) {
            pendingPageTransfer = null
        }
        val plan = scrollCoordinator.onRendererReady(
            renderer = renderer,
            destinationPage = landing.pageIndex,
            pageCount = total,
            mode = mode
        ) ?: return@LaunchedEffect
        spreadAnchorPage = plan.anchorPage
        programmaticAnchorPage = scrollCoordinator.programmaticAnchorPageIndex()
        val beforeScrollLayout = listState.layoutInfo
        var completed = false
        programmaticScrollDepth += 1
        try {
            try {
                listState.scrollToItem(plan.targetRow)
                completed = true
            } finally {
                // Only a completed scroll marks the renderer as settled; cancellation inside
                // scrollToItem abandons the landing attempt and leaves progress persistence disabled.
                if (completed) {
                    scrollCoordinator.onLandingScrollCompleted(plan.attemptId)?.let { settled ->
                        settledInitialScrollRenderer = settled
                    }
                } else {
                    scrollCoordinator.onLandingScrollAbandoned(plan.attemptId)
                }
            }
            val centeredLayout = centerProgrammaticRow(listState, plan.targetRow, scale, offsetY, beforeScrollLayout)
            val settledLayout = centeredLayout ?: withTimeoutOrNull(120) {
                snapshotFlow { listState.layoutInfo }.first { layout -> layout !== beforeScrollLayout }
            }
            if (settledLayout != null) {
                val settledPosition = listState.firstVisibleItemIndex to listState.firstVisibleItemScrollOffset
                if (settledPosition != lastObservedListPosition) {
                    programmaticSettledPositions = programmaticSettledPositions + settledPosition
                }
            }
        } finally {
            programmaticScrollDepth -= 1
        }
    }

    // Preserve the page when the effective spread mode flips (toggle, fold, or the split notes
    // pane). The scroll coordinator owns the single conversion: a pending landing is converted
    // exactly once from its landing record, or skipped when it was already issued in the new
    // mode, and later flips convert the laid-out row plus the mode it was scrolled in.
    LaunchedEffect(effectiveTwoPageSpread, pageCount) {
        val plannedMode = effectiveTwoPageSpread
        val plan = scrollCoordinator.onModeChanged(
            newMode = effectiveTwoPageSpread,
            centeredRowIndex = resolveProgrammaticModeCenteredRow(centeredRowIndex, programmaticAnchorPage, pageCount, scrollCoordinator.layoutMode),
            pageCount = pageCount,
            anchorPage = spreadAnchorPage
        ) ?: return@LaunchedEffect
        spreadAnchorPage = plan.anchorPage
        programmaticAnchorPage = scrollCoordinator.programmaticAnchorPageIndex()
        val beforeScrollLayout = listState.layoutInfo
        programmaticScrollDepth += 1
        try {
            try {
                listState.scrollToItem(plan.targetRow)
            } catch (c: CancellationException) {
                if (latestEffectiveTwoPageSpread == plannedMode) {
                    scrollCoordinator.onModeScrollAbandoned(plan.requestId)
                }
                throw c
            }
            scrollCoordinator.onModeScrollCompleted(plan.requestId)?.let { settled ->
                settledInitialScrollRenderer = settled
            }
            val centeredLayout = centerProgrammaticRow(listState, plan.targetRow, scale, offsetY, beforeScrollLayout)
            val settledLayout = centeredLayout ?: withTimeoutOrNull(120) {
                snapshotFlow { listState.layoutInfo }.first { layout -> layout !== beforeScrollLayout }
            }
            if (settledLayout != null) {
                val settledPosition = listState.firstVisibleItemIndex to listState.firstVisibleItemScrollOffset
                if (settledPosition != lastObservedListPosition) {
                    programmaticSettledPositions = programmaticSettledPositions + settledPosition
                }
            }
        } finally {
            programmaticScrollDepth -= 1
        }
    }

    val latestCurrentPage by rememberUpdatedState(currentPageIndex)
    val latestPageCount by rememberUpdatedState(pageCount)
    val latestActiveRenderer by rememberUpdatedState(activeRenderer)
    val latestSettledRenderer by rememberUpdatedState(settledInitialScrollRenderer)
    val latestLastDispatchedPage by rememberUpdatedState(lastDispatchedPage)
    val latestLastDispatchedTotal by rememberUpdatedState(lastDispatchedTotal)
    val pageProgressDebouncer = remember(currentAttachment.key, sessionGeneration, coroutineScope) {
        PdfPageProgressDebouncer(coroutineScope, PAGE_SAVE_DEBOUNCE_MS) { page, total ->
            lastDispatchedPage = page
            lastDispatchedTotal = total
            latestOnPageChanged(page, total)
        }
    }
    LaunchedEffect(currentAttachment.key, sessionGeneration, currentPageIndex, pageCount, pageProgressPersistable) {
        pageProgressDebouncer.schedule(currentPageIndex, pageCount, pageProgressPersistable) {
            shouldPersistPdfProgress(latestPageCount, latestActiveRenderer, latestSettledRenderer)
        }
    }
    val flushCallbackForAttachment = remember(currentAttachment.key, sessionGeneration) { onPageChanged }
    DisposableEffect(PdfPageFlushKey(currentAttachment.key, pdfFile.absolutePath, reloadToken, sessionGeneration)) {
        onDispose {
            pageProgressDebouncer.cancel()
            if (shouldFlushViewPdfPageOnExit(latestCurrentPage, latestPageCount, latestLastDispatchedPage, latestLastDispatchedTotal)) {
                flushLivePdfPage(latestPageCount, latestCurrentPage, latestActiveRenderer, latestSettledRenderer, flushCallbackForAttachment)
            }
        }
    }

    // Helper: animated zoom helper for double-tap & reset. [centreOffsetX], when given, replaces
    // the tap-anchored horizontal pan (smart fit centres the content instead of the finger).
    fun animateZoomTo(targetScale: Float, tapPosition: Offset? = null, centreOffsetX: Float? = null) {
        zoomAnimJob?.cancel()
        val startScale = scale
        val startOffsetX = offsetX
        val startOffsetY = offsetY
        val clampedScale = targetScale.coerceIn(MIN_ZOOM, MAX_ZOOM)
        val (targetOffsetX, targetOffsetY) = if (clampedScale <= MIN_ZOOM || viewportSize == IntSize.Zero) {
            0f to 0f
        } else {
            val maxX = (viewportSize.width * (clampedScale - 1f)) / 2f
            val maxY = (viewportSize.height * (clampedScale - 1f)) / 2f
            if (tapPosition != null) {
                // Keep the tapped point stationary across the whole animation. The transform is
                // screen = centre + scale * (layout - centre) + offset, so zooming from
                // [startScale]/[startOffsetX]/[startOffsetY] to [clampedScale] needs
                // offset' = ratio * offset + (ratio - 1) * (centre - tap), which collapses to the
                // familiar (centre - tap) * (targetScale - 1) when starting from 1x at offset 0.
                val zoomRatio = if (startScale > 0f) clampedScale / startScale else 1f
                val anchoredX = startOffsetX * zoomRatio +
                    (viewportSize.width / 2f - tapPosition.x) * (zoomRatio - 1f)
                val dx = centreOffsetX ?: anchoredX
                val dy = startOffsetY * zoomRatio +
                    (viewportSize.height / 2f - tapPosition.y) * (zoomRatio - 1f)
                dx.coerceIn(-maxX, maxX) to dy.coerceIn(-maxY, maxY)
            } else {
                startOffsetX.coerceIn(-maxX, maxX) to startOffsetY.coerceIn(-maxY, maxY)
            }
        }

        zoomAnimJob = coroutineScope.launch {
            animate(
                initialValue = 0f,
                targetValue = 1f,
                animationSpec = androidx.compose.animation.core.tween(
                    durationMillis = 220,
                    easing = FastOutSlowInEasing
                )
            ) { fraction, _ ->
                scale = startScale + (clampedScale - startScale) * fraction
                offsetX = startOffsetX + (targetOffsetX - startOffsetX) * fraction
                offsetY = startOffsetY + (targetOffsetY - startOffsetY) * fraction
            }
            // The animation reached its target; upgrade the tier now instead of waiting for the
            // trailing debounce (a cancelled animation never reaches this line).
            settledZoom = clampedScale
        }
    }

    // Helper: the ordinary double-tap, back to the whole page when zoomed in and otherwise 2x at
    // the tapped point. Smart fit falls back to it for every page it cannot vouch for.
    fun legacyDoubleTap(tapPosition: Offset, zoomedBySmartFit: Boolean = false) {
        if (scale > 1.15f || zoomedBySmartFit) {
            animateZoomTo(MIN_ZOOM)
        } else {
            animateZoomTo(DOUBLE_TAP_ZOOM, tapPosition)
        }
    }

    // Smart-fit plans are sampled once per page for the life of the document, and again after
    // the viewport width changes (rotation, fold, split pane): a plan is in viewport pixels.
    val smartFitPlans = remember(activeRenderer, viewportSize.width) { mutableMapOf<Int, SmartFitPlan>() }
    // The page whose zoom came from smart fit, so the next double-tap returns to the whole page
    // even when the trimmed zoom is below the ordinary "zoomed in" threshold. It is forgotten as
    // soon as the reader is back on the whole page, so a later double-tap is the ordinary one.
    var smartFitPage by remember(activeRenderer) { mutableStateOf<Int?>(null) }
    LaunchedEffect(scale) {
        if (scale <= MIN_ZOOM + 0.001f) smartFitPage = null
    }

    // The smart-fit scan started by the last double-tap. A scan that is still running when the
    // reader moves on (another page, another document, another viewport width) is cancelled, so
    // it can never zoom into a plan computed for a page the reader has already left.
    var smartFitJob by remember { mutableStateOf<Job?>(null) }
    val latestRenderer by rememberUpdatedState(activeRenderer)
    val latestSmartFit by rememberUpdatedState(effectiveSmartFit)
    val latestTwoPageSpread by rememberUpdatedState(effectiveTwoPageSpread)
    LaunchedEffect(activeRenderer, currentPageIndex, viewportSize.width) {
        smartFitJob?.cancel()
    }

    // Helper: the smart-fit ("trim the margins") plan of a page, or null when the page must be
    // left to the ordinary zoom (no bitmap yet, blank, dark, full-bleed, asymmetric, tiny).
    // The bitmap is fetched on the main thread like every other renderer call; only the pixel
    // scan runs on a background dispatcher, so a double-tap never blocks a frame for long.
    suspend fun smartFitPlanFor(renderer: PdfPageRenderer, pageIndex: Int): SmartFitPlan? {
        if (pageIndex < 0 || pageIndex >= renderer.pageCount) return null
        smartFitPlans[pageIndex]?.let { return it }
        val viewportWidth = viewportSize.width.toFloat()
        val pageWidthPx = viewportWidth - with(density) { (PdfPageGutterSingle * 2).toPx() }
        if (viewportWidth <= 0f || pageWidthPx <= 0f) return null
        // The standard tier is the smallest cached render of the page and is plenty for a
        // hundred-cell raster; a bigger tier is used only when it is the one at hand.
        val bitmap = renderer.getBestAvailableCachedBitmap(
            pageIndex,
            pageWidthPx.roundToInt(),
            PdfRenderTier.STANDARD
        ) ?: return null
        val raster = withContext(Dispatchers.Default) { samplePageLuminance(bitmap) } ?: return null
        val bounds = (PdfPageMarginTrim.findContentBounds(raster) as? PageMarginResult.Content)?.bounds
            ?: return null
        val plan = PdfPageMarginTrim.smartFitPlan(
            bounds = bounds,
            viewportWidthPx = viewportWidth,
            pageWidthPx = pageWidthPx,
            maxScale = PdfReadingComfort.SMART_FIT_MAX_SCALE,
            safeMarginFraction = PdfReadingComfort.SMART_FIT_SAFE_MARGIN_FRACTION
        ) ?: return null
        smartFitPlans[pageIndex] = plan
        return plan
    }

    // Helper: jump immediately to a 0-based PDF page index.
    fun jumpToPage(pageIndex: Int) {
        if (pageCount <= 0) return
        val plan = scrollCoordinator.onJumpToPage(
            pageIndex = pageIndex,
            pageCount = pageCount,
            mode = effectiveTwoPageSpread,
            activeRenderer = activeRenderer
        ) ?: return
        spreadAnchorPage = plan.anchorPage
        programmaticAnchorPage = scrollCoordinator.programmaticAnchorPageIndex()
        coroutineScope.launch {
            val beforeScrollLayout = listState.layoutInfo
            programmaticScrollDepth += 1
            try {
                listState.scrollToItem(plan.targetRow)
                scrollCoordinator.onJumpScrollCompleted(plan.requestId)?.let { settled ->
                    settledInitialScrollRenderer = settled
                }
                val centeredLayout = centerProgrammaticRow(listState, plan.targetRow, scale, offsetY, beforeScrollLayout)
                val settledLayout = centeredLayout ?: withTimeoutOrNull(120) {
                    snapshotFlow { listState.layoutInfo }.first { layout -> layout !== beforeScrollLayout }
                }
                if (settledLayout != null) {
                    val settledPosition = listState.firstVisibleItemIndex to listState.firstVisibleItemScrollOffset
                    if (settledPosition != lastObservedListPosition) {
                        programmaticSettledPositions = programmaticSettledPositions + settledPosition
                    }
                }
            } finally {
                programmaticScrollDepth -= 1
            }
        }
    }

    // Helper: switch PDF attachments. Page continuity is only claimed for a proven
    // original<->bilingual pair (exactly one bilingual + one ordinary PDF, current is one side)
    // once the source renderer has reported its page count; unrelated PDFs (supplements, scans,
    // different editions) and a source whose count is still unknown open at their own saved page
    // instead of inheriting a meaningless page number.
    fun handleSwitchAttachment(target: AttachmentEntity) {
        if (target.key == currentAttachment.key) return
        if (target.key == switchingAttachmentKey) return
        // A failed target is retryable immediately; only an in-flight/in-progress tap is ignored.
        if (target.key == switchUiState.pendingSwitchKey && target.key !in failedSwitchKeys) return
        // Show the target capsule spinner immediately; the ViewModel may need a full-file MD5
        // check before it can publish switchingProgress.
        switchUiState.requestSwitch(target.key)
        val switchPlan = planPdfViewerAttachmentSwitch(
            current = currentAttachment,
            target = target,
            candidates = pdfCandidates,
            manualPair = manualBilingualPair,
            currentPageIndex = currentPageIndex,
            pageCount = pageCount,
            activeRenderer = activeRenderer,
            settledRenderer = settledInitialScrollRenderer
        )
        if (pageProgressPersistable &&
            shouldFlushViewPdfPageOnExit(currentPageIndex, pageCount, lastDispatchedPage, lastDispatchedTotal)
        ) {
            lastDispatchedPage = currentPageIndex
            lastDispatchedTotal = pageCount
            latestOnPageChanged(currentPageIndex, pageCount)
        }
        pendingPageTransfer = switchPlan.pendingPageTransfer
        if (switchPlan.switchPage.transfersPage && onSwitchAttachmentToExplicitPage != null) {
            onSwitchAttachmentToExplicitPage.invoke(target, switchPlan.switchPage.targetPageIndex)
        } else {
            onSwitchAttachmentWithPage?.invoke(target, switchPlan.switchPage.targetPageIndex)
            onSwitchAttachment(target)
        }
    }

    // Helper: open the attachment that owns a tapped annotation, then land on the annotation's
    // exact physical page. The page transfer mapping used by the bilingual capsule must not run
    // here: the page belongs to that specific PDF, not to a relative reading position.
    fun openAnnotationAttachment(target: AttachmentEntity, pageIndex: Int) {
        if (target.key == currentAttachment.key) {
            jumpToPage(pageIndex)
            return
        }
        if (target.key == switchingAttachmentKey) return
        // A failed target is retryable immediately; only an in-flight/in-progress tap is ignored.
        if (target.key == switchUiState.pendingSwitchKey && target.key !in failedSwitchKeys) return
        pendingPageTransfer = null
        switchUiState.requestSwitch(target.key)
        // Flush the current page into the ViewModel session first: switching persists the source
        // attachment's progress from the live session, and the tap may arrive inside the debounce.
        if (pageProgressPersistable &&
            shouldFlushViewPdfPageOnExit(currentPageIndex, pageCount, lastDispatchedPage, lastDispatchedTotal)
        ) {
            lastDispatchedPage = currentPageIndex
            lastDispatchedTotal = pageCount
            latestOnPageChanged(currentPageIndex, pageCount)
        }
        val explicit = onSwitchAttachmentToExplicitPage
        if (explicit != null) explicit(target, pageIndex.coerceAtLeast(0))
        else {
            onSwitchAttachmentWithPage?.invoke(target, pageIndex.coerceAtLeast(0))
            onSwitchAttachment(target)
        }
    }

    val palette = resolvePdfReaderPalette(effectivePaperTint, appDarkTheme)
    val canvasColor = palette.canvas

    // Resolve the remembered note against this frame's summary list; the pane itself only ever
    // shows a key that still exists, so a note deleted in Zotero falls back to its first note.
    val availableNoteKeys = remember(notes) { notes.map { it.key }.toSet() }
    val selectedSplitNoteKey = splitNoteSelections.restore(
        itemKey = splitNoteItemKey,
        attachmentKey = currentAttachment.key,
        availableNoteKeys = availableNoteKeys
    )

    // Measure actual overlay bar heights (including statusBars/navigationBars and optional
    // compact 2nd capsule row) so the first & last PDF pages are never occluded by translucent chrome.
    // The fallbacks below match the 48dp accessibility targets: a 48dp action row plus a 48dp
    // scrubber is taller than the old 36dp/34dp chrome, and the measured value only arrives after
    // the first layout.
    val statusBarTopDp = WindowInsets.statusBars.asPaddingValues().calculateTopPadding()
    val navBarBottomDp = WindowInsets.navigationBars.asPaddingValues().calculateBottomPadding()
    val defaultTopBarHeight = statusBarTopDp +
        if (!isExpandedScreen && canToggleBilingual) 130.dp else 68.dp
    val defaultBottomBarHeight = navBarBottomDp + 148.dp
    var measuredTopBarHeight by remember { mutableStateOf<Dp?>(null) }
    var measuredBottomBarHeight by remember { mutableStateOf<Dp?>(null) }
    val effectiveTopContentPadding = (measuredTopBarHeight ?: defaultTopBarHeight) + 8.dp
    val effectiveBottomContentPadding = (measuredBottomBarHeight ?: defaultBottomBarHeight) + 8.dp

    Row(
        modifier = modifier
            .fillMaxSize()
            .background(canvasColor)
            // Keep the canvas, overlay bars and split notes pane inside the safe horizontal area
            // so landscape cutouts and side navigation bars never cover the reader.
            .horizontalSafeDrawingPadding()
    ) {
        // Left (or full-width) PDF reading pane.
        Box(
            modifier = Modifier
                .weight(if (showNotesPane) 0.58f else 1f)
                .fillMaxHeight()
                .clipToBounds()
        ) {
            when (val state = loadState) {
                PdfDocumentLoadState.Loading -> {
                    PdfLoadingOverlay(
                        filename = currentAttachment.filename.ifBlank { paperTitle },
                        nightInvert = chromeDark
                    )
                }

                is PdfDocumentLoadState.Error -> {
                    PdfErrorOverlay(
                        presentation = resolvePdfErrorPresentation(
                            kind = state.kind,
                            rawDetail = state.detail,
                            canRedownload = onRedownload != null,
                            strings = strings
                        ),
                        nightInvert = chromeDark,
                        onRetryOpen = { retryNonce++ },
                        onRedownload = { onRedownload?.invoke(currentAttachment) },
                        onOpenExternal = { onOpenExternal(pdfFile) }
                    )
                }

                is PdfDocumentLoadState.Ready -> {
                    PdfDocumentCanvas(
                        renderer = state.renderer,
                        listState = listState,
                        currentPageIndex = currentPageIndex,
                        isTwoPageSpread = effectiveTwoPageSpread,
                        nightInvert = chromeDark,
                        paperTint = effectivePaperTint,
                        scale = scale,
                        offsetX = offsetX,
                        offsetY = offsetY,
                        targetRenderTier = targetRenderTier,
                        topContentPadding = effectiveTopContentPadding,
                        bottomContentPadding = effectiveBottomContentPadding,
                        onViewportSizeChanged = { newSize ->
                            viewportSize = newSize
                            if (newSize.width > 0 && newSize.height > 0) {
                                val maxX = (newSize.width * (scale - 1f)) / 2f
                                val maxY = (newSize.height * (scale - 1f)) / 2f
                                offsetX = offsetX.coerceIn(-maxX, maxX)
                                offsetY = offsetY.coerceIn(-maxY, maxY)
                            }
                        },
                        onPinchOrPan = { newScale, newOffsetX, newOffsetY ->
                            zoomAnimJob?.cancel()
                            scale = newScale
                            offsetX = newOffsetX
                            offsetY = newOffsetY
                        },
                        onZoomInteractionChanged = { interacting -> isZoomInteracting = interacting },
                        onSingleTap = { controlsVisible = !controlsVisible },
                        onDoubleTap = { tapOffset ->
                            // Smart fit only zooms in from the whole page (and only for one page per
                            // row); any zoomed state, a spread, or a page the scan rejects keeps the
                            // ordinary toggle. Pinch and fling never pass through here.
                            val tappedPage = currentPageIndex
                            val tappedWidth = viewportSize.width
                            val tappedRenderer = state.renderer
                            if (effectiveSmartFit && !effectiveTwoPageSpread && scale <= ZOOM_ACTIVE_EPSILON) {
                                zoomAnimJob?.cancel()
                                smartFitJob?.cancel()
                                smartFitJob = coroutineScope.launch {
                                    val plan = smartFitPlanFor(tappedRenderer, tappedPage)
                                    if (plan != null && latestRenderer === tappedRenderer &&
                                        currentPageIndex == tappedPage &&
                                        viewportSize.width == tappedWidth &&
                                        latestSmartFit && !latestTwoPageSpread &&
                                        scale <= ZOOM_ACTIVE_EPSILON
                                    ) {
                                        // The scan yielded to whatever ran meanwhile; the plan is
                                        // applied only while the reader is where the tap happened.
                                        smartFitPage = tappedPage
                                        animateZoomTo(plan.targetScale, tapOffset, plan.centreOffsetX)
                                    } else if (currentPageIndex == tappedPage && scale <= ZOOM_ACTIVE_EPSILON) {
                                        legacyDoubleTap(tapOffset)
                                    }
                                }
                            } else {
                                smartFitJob?.cancel()
                                val zoomedBySmartFit = smartFitPage == tappedPage
                                smartFitPage = null
                                legacyDoubleTap(tapOffset, zoomedBySmartFit)
                            }
                        },
                        onUserScrollStarted = {
                            releaseProgrammaticAnchorOnUserScroll()
                        },
                        memoryPressure = memoryPressure
                    )
                }
            }

            // Always show top bar during loading/error states so user can navigate back immediately.
            val topBarVisible = controlsVisible || loadState !is PdfDocumentLoadState.Ready
            // Fully-qualified top-level (non-extension) AnimatedVisibility: the only scoped overloads
            // are RowScope/ColumnScope, and the enclosing Row's RowScope is NOT the innermost
            // implicit receiver here (BoxScope is), which Kotlin 2.1 refuses to bind implicitly.
            // Modifier.align(...) below is a BoxScope member and resolves normally.
            androidx.compose.animation.AnimatedVisibility(
                visible = topBarVisible,
                enter = fadeIn() + slideInVertically { -it },
                exit = fadeOut() + slideOutVertically { -it },
                modifier = Modifier
                    .align(Alignment.TopCenter)
                    .onSizeChanged { size ->
                        if (size.height > 0) {
                            val height = with(density) { size.height.toDp() }
                            measuredTopBarHeight = height
                            onTopBarHeightChanged(height)
                        }
                    }
            ) {
                PdfTopOverlayBar(
                    paperTitle = paperTitle,
                    currentAttachment = currentAttachment,
                    siblingPdfAttachments = pdfCandidates,
                    pdfListPair = pdfListPair,
                    originalPdf = originalPdf,
                    bilingualPdf = bilingualPdf,
                    canToggleBilingual = canToggleBilingual,
                    isCurrentBilingual = isCurrentBilingual,
                    switchingAttachmentKey = effectiveSwitchingKey,
                    failedSwitchKeys = failedSwitchKeys,
                    offlineAttachmentKeys = offlineAttachmentKeys,
                    isExpandedScreen = isExpandedScreen,
                    canUseTwoPageSpread = canUseTwoPageSpread,
                    isTwoPageSpread = effectiveTwoPageSpread,
                    showSplitNotes = showNotesPane,
                    notesAndAnnotationsCount = notes.size + annotations.size,
                    nightInvert = chromeDark,
                    paperTint = effectivePaperTint,
                    keepScreenOn = effectiveKeepScreenOn,
                    smartFitEnabled = effectiveSmartFit,
                    onPaperTintChange = { tint -> selectPaperTint(tint) },
                    onKeepScreenOnChange = { on ->
                        localKeepScreenOn = on
                        onKeepScreenOnChange?.invoke(on)
                    },
                    onSmartFitEnabledChange = { on ->
                        localSmartFit = on
                        onSmartFitEnabledChange?.invoke(on)
                    },
                    isZoomed = scale > ZOOM_ACTIVE_EPSILON,
                    onBack = onBack,
                    onSwitchAttachment = ::handleSwitchAttachment,
                    onToggleTwoPageSpread = {
                        if (canUseTwoPageSpread) {
                            // Toggle the rendered state, not the saved preference: tapping the
                            // button while the split pane temporarily hides two-page mode must
                            // turn two-page mode on (and close the pane), not clear the choice.
                            val next = !effectiveTwoPageSpread
                            isTwoPageSpread = next
                            onToggleTwoPageSpread?.invoke(next)
                            if (next && showSplitNotes) {
                                showSplitNotes = false
                                onToggleSplitNotes?.invoke(false)
                            }
                        }
                    },
                    onToggleSplitNotes = {
                        // Opening the notes pane suspends (but never forgets) two-page mode.
                        val next = !showSplitNotes
                        showSplitNotes = next
                        onToggleSplitNotes?.invoke(next)
                    },
                    onToggleNightInvert = {
                        // The night button now means "night paper on / back to the last light paper".
                        selectPaperTint(PdfReadingComfort.toggledPaperTint(effectivePaperTint, lastNonNightTint))
                    },
                    onResetZoom = { animateZoomTo(MIN_ZOOM) },
                    onOpenExternal = { onOpenExternal(pdfFile) },
                    onRedownload = onRedownload?.let { cb -> { cb(currentAttachment) } }
                )
            }

            // Bottom page scrubber overlay (only when document is ready).
            val bottomBarVisible = controlsVisible && loadState is PdfDocumentLoadState.Ready && pageCount > 0
            // Fully-qualified top-level overload (see note above on the top bar).
            androidx.compose.animation.AnimatedVisibility(
                visible = bottomBarVisible,
                enter = fadeIn() + slideInVertically { it },
                exit = fadeOut() + slideOutVertically { it },
                modifier = Modifier
                    .align(Alignment.BottomCenter)
                    .onSizeChanged { size ->
                        if (size.height > 0) {
                            measuredBottomBarHeight = with(density) { size.height.toDp() }
                        }
                    }
            ) {
                PdfBottomScrubberBar(
                    currentPageIndex = currentPageIndex,
                    pageCount = pageCount,
                    isTwoPageSpread = effectiveTwoPageSpread,
                    scale = scale,
                    nightInvert = chromeDark,
                    onJumpToPage = ::jumpToPage,
                    onResetZoom = { animateZoomTo(MIN_ZOOM) }
                )
            }
        }

        // Right 42% study notes & highlights split pane on expanded foldable displays.
        if (showNotesPane) {
            VerticalDivider(
                thickness = 1.dp,
                color = palette.splitPaneDivider
            )
            Box(
                modifier = Modifier
                    .weight(0.42f)
                    .fillMaxHeight()
                    .background(palette.splitPaneBackground)
            ) {
                if (noteContentSlot != null) {
                    noteContentSlot(notes, annotations)
                } else {
                    DefaultSplitStudyNotesPane(
                        notes = notes,
                        annotations = annotations,
                        attachmentKey = currentAttachment.key,
                        selectedNoteKey = selectedSplitNoteKey,
                        onSelectNote = { noteKey ->
                            splitNoteSelections = splitNoteSelections.select(
                                itemKey = splitNoteItemKey,
                                attachmentKey = currentAttachment.key,
                                noteKey = noteKey
                            )
                        },
                        siblingPdfAttachments = pdfCandidates,
                        nightInvert = chromeDark,
                        onLoadNoteContent = onLoadNoteContent,
                        onJumpToPageIndex = ::jumpToPage,
                        onOpenAnnotationAttachment = ::openAnnotationAttachment,
                        onOpenExternalUrl = onOpenExternalUrl,
                        onCloseSplit = {
                            showSplitNotes = false
                            onToggleSplitNotes?.invoke(false)
                        }
                    )
                }
            }
        }
    }
}

/**
 * The scrollable, zoomable PDF page canvas: a [LazyColumn] of page or spread rows transformed by
 * a graphics layer, wrapped in the pinch/zoom and tap gesture layers.
 *
 * Internal so instrumented tests can drive the real gesture pipeline against the real
 * [LazyListState] and renderer instead of a replica of the gesture maths.
 */
@Composable
internal fun PdfDocumentCanvas(
    renderer: PdfPageRenderer,
    listState: LazyListState,
    currentPageIndex: Int,
    isTwoPageSpread: Boolean,
    /** True when the chrome around the pages is dark (night paper or dark app theme). */
    nightInvert: Boolean,
    paperTint: PdfPaperTint = if (nightInvert) PdfPaperTint.NIGHT else PdfPaperTint.ORIGINAL_WHITE,
    scale: Float,
    offsetX: Float,
    offsetY: Float,
    targetRenderTier: PdfRenderTier,
    topContentPadding: Dp,
    bottomContentPadding: Dp,
    onViewportSizeChanged: (IntSize) -> Unit,
    onPinchOrPan: (scale: Float, offsetX: Float, offsetY: Float) -> Unit,
    onZoomInteractionChanged: (Boolean) -> Unit,
    onSingleTap: () -> Unit,
    onDoubleTap: (Offset) -> Unit,
    onUserScrollStarted: () -> Unit = {},
    memoryPressure: PdfMemoryPressure = PdfMemoryPressure.NONE
) {
    val latestScale by rememberUpdatedState(scale)
    val latestOffsetX by rememberUpdatedState(offsetX)
    val latestOffsetY by rememberUpdatedState(offsetY)
    val latestOnPinchOrPan by rememberUpdatedState(onPinchOrPan)
    val latestOnZoomInteractionChanged by rememberUpdatedState(onZoomInteractionChanged)
    val latestOnSingleTap by rememberUpdatedState(onSingleTap)
    val latestOnDoubleTap by rememberUpdatedState(onDoubleTap)
    val latestOnUserScrollStarted by rememberUpdatedState(onUserScrollStarted)

    var viewportSize by remember { mutableStateOf(IntSize.Zero) }
    val density = LocalDensity.current

    BoxWithConstraints(
        modifier = Modifier
            .fillMaxSize()
            .onSizeChanged { size ->
                viewportSize = size
                onViewportSizeChanged(size)
            }
            // Pinch-to-zoom & zoomed-pan gesture layer (Initial pass only intercepts multi-touch or active zoom pan).
            .pointerInput(listState) {
                val touchSlop = viewConfiguration.touchSlop
                // Local mirror of the transform published to the parent. Several pointer events can
                // be delivered before the next recomposition, so re-reading the composable's
                // parameters would replay every event against a stale scale/offset (lagging drags
                // and jumps). The mirror is refreshed only when the parent's published state
                // changes to something we did not write ourselves (zoom animation, reset,
                // viewport clamp); a stale parent value is simply ignored.
                var mirroredScale = latestScale
                var mirroredOffsetX = latestOffsetX
                var mirroredOffsetY = latestOffsetY
                var observedParentScale = mirroredScale
                var observedParentOffsetX = mirroredOffsetX
                var observedParentOffsetY = mirroredOffsetY
                awaitEachGesture {
                    var userScrollNotified = false
                    fun notifyUserScrollStarted() {
                        if (!userScrollNotified) {
                            userScrollNotified = true
                            latestOnUserScrollStarted()
                        }
                    }
                    while (true) {
                        val firstEvent = awaitPointerEvent(pass = PointerEventPass.Initial)
                        if (firstEvent.type == PointerEventType.Scroll) notifyUserScrollStarted()
                        if (firstEvent.changes.any { !it.previousPressed && it.pressed }) break
                    }
                    var panLocked = false
                    var accumulatedPan = Offset.Zero
                    var multiTouchActive = false
                    // Set when a pinch ends at unit scale with one finger still down. The parent
                    // layer has to drive that remaining finger's scroll itself: LazyColumn's
                    // userScrollEnabled only flips back at the next recomposition, and its drag
                    // detector waits for a fresh down that the already-pressed finger never gives.
                    var pinchHandoffScroll = false
                    try {
                        while (true) {
                            val event = awaitPointerEvent(pass = PointerEventPass.Initial)
                            if (event.type == PointerEventType.Scroll) notifyUserScrollStarted()
                            val pressedChanges = event.changes.filter { it.pressed }
                            if (pressedChanges.isEmpty()) break

                            val parentScale = latestScale
                            val parentOffsetX = latestOffsetX
                            val parentOffsetY = latestOffsetY
                            if (parentScale != observedParentScale ||
                                parentOffsetX != observedParentOffsetX ||
                                parentOffsetY != observedParentOffsetY
                            ) {
                                observedParentScale = parentScale
                                observedParentOffsetX = parentOffsetX
                                observedParentOffsetY = parentOffsetY
                                mirroredScale = parentScale
                                mirroredOffsetX = parentOffsetX
                                mirroredOffsetY = parentOffsetY
                            }

                            val currentScale = mirroredScale
                            if (pressedChanges.size >= 2) {
                                if (!multiTouchActive) {
                                    multiTouchActive = true
                                    latestOnZoomInteractionChanged(true)
                                }
                                // A second finger landing mid-drag must not inherit the one-finger
                                // pan slop state, otherwise the finger left after a pinch makes the
                                // zoomed page jump on its first few pixels of movement.
                                panLocked = false
                                accumulatedPan = Offset.Zero
                                pinchHandoffScroll = false

                                val zoomChange = event.calculateZoom()
                                val panChange = event.calculatePan()
                                val centroid = event.calculateCentroid(useCurrent = true)

                                if (zoomChange.isFinite() &&
                                    panChange.x.isFinite() && panChange.y.isFinite() &&
                                    centroid.x.isFinite() && centroid.y.isFinite() &&
                                    (zoomChange != 1f || panChange != Offset.Zero)
                                ) {
                                    notifyUserScrollStarted()
                                    val nextScale = (currentScale * zoomChange).coerceIn(MIN_ZOOM, MAX_ZOOM)
                                    val vw = viewportSize.width.toFloat().coerceAtLeast(1f)
                                    val vh = viewportSize.height.toFloat().coerceAtLeast(1f)
                                    val maxX = (vw * (nextScale - 1f)) / 2f
                                    val maxY = (vh * (nextScale - 1f)) / 2f

                                    val zoomRatio = if (currentScale > 0f) nextScale / currentScale else 1f
                                    val centroidFromCenterX = centroid.x - vw / 2f
                                    val centroidFromCenterY = centroid.y - vh / 2f

                                    // For screen = centre + scale * (layout - centre) + offset and the
                                    // *current* centroid, keeping the content under the fingers fixed
                                    // requires offset' = ratio * offset + (1 - ratio) * (centroid -
                                    // centre) + ratio * pan; using the unscaled pan would drift by
                                    // (1 - ratio) * pan whenever a pinch zooms and pans together.
                                    val rawX = mirroredOffsetX * zoomRatio +
                                        centroidFromCenterX * (1f - zoomRatio) + panChange.x * zoomRatio
                                    val rawY = mirroredOffsetY * zoomRatio +
                                        centroidFromCenterY * (1f - zoomRatio) + panChange.y * zoomRatio

                                    val nextX = if (nextScale <= MIN_ZOOM || !rawX.isFinite()) 0f else rawX.coerceIn(-maxX, maxX)
                                    val nextY = if (nextScale <= MIN_ZOOM || !rawY.isFinite()) 0f else rawY.coerceIn(-maxY, maxY)
                                    mirroredScale = nextScale
                                    mirroredOffsetX = nextX
                                    mirroredOffsetY = nextY
                                    latestOnPinchOrPan(nextScale, nextX, nextY)
                                }
                                event.changes.forEach { it.consume() }
                            } else {
                                if (multiTouchActive) {
                                    multiTouchActive = false
                                    latestOnZoomInteractionChanged(false)
                                    // A pinch that ends at unit scale hands the remaining finger
                                    // straight to list scrolling (see pinchHandoffScroll above).
                                    pinchHandoffScroll = currentScale <= ZOOM_ACTIVE_EPSILON
                                }
                                if (pinchHandoffScroll && currentScale <= ZOOM_ACTIVE_EPSILON) {
                                    val panChange = event.calculatePan()
                                    if (!panChange.x.isFinite() || !panChange.y.isFinite()) continue
                                    // Same direction as the native LazyColumn drag: finger up
                                    // (panY < 0) scrolls forward/down through dispatchRawDelta.
                                    if (panChange.y != 0f) {
                                        notifyUserScrollStarted()
                                        val scaleDivisor = if (currentScale > 0f) currentScale else 1f
                                        listState.dispatchRawDelta(-panChange.y / scaleDivisor)
                                    }
                                    event.changes.forEach { it.consume() }
                                } else if (currentScale > ZOOM_ACTIVE_EPSILON) {
                                    val panChange = event.calculatePan()
                                    if (!panChange.x.isFinite() || !panChange.y.isFinite()) continue
                                    accumulatedPan += panChange
                                    if (!panLocked && accumulatedPan.getDistance() >= touchSlop * 0.8f) {
                                        panLocked = true
                                    }
                                    if (panLocked && panChange != Offset.Zero) {
                                        notifyUserScrollStarted()
                                        val step = computeZoomedPanStep(
                                            scale = currentScale,
                                            viewportWidthPx = viewportSize.width.toFloat(),
                                            viewportHeightPx = viewportSize.height.toFloat(),
                                            offsetX = mirroredOffsetX,
                                            offsetY = mirroredOffsetY,
                                            panX = panChange.x,
                                            panY = panChange.y
                                        )
                                        mirroredScale = currentScale
                                        mirroredOffsetX = step.offsetX
                                        mirroredOffsetY = step.offsetY
                                        latestOnPinchOrPan(currentScale, step.offsetX, step.offsetY)
                                        // Positive delta scrolls the list forward/down to later
                                        // pages; the helper already converts screen overflow with
                                        // the correct sign and divides by the zoom scale.
                                        if (step.listScrollDelta != 0f) {
                                            listState.dispatchRawDelta(step.listScrollDelta)
                                        }
                                        event.changes.forEach { it.consume() }
                                    }
                                }
                                else {
                                    val panChange = event.calculatePan()
                                    if (panChange.x.isFinite() && panChange.y.isFinite()) {
                                        accumulatedPan += panChange
                                        if (accumulatedPan.getDistance() >= touchSlop) notifyUserScrollStarted()
                                    }
                                }
                            }
                        }
                    } finally {
                        if (multiTouchActive) {
                            latestOnZoomInteractionChanged(false)
                        }
                    }
                }
            }
            // Tap / Double-tap layer (never blocks LazyColumn vertical fling or pinch).
            .pointerInput(Unit) {
                detectTapGestures(
                    onTap = { latestOnSingleTap() },
                    onDoubleTap = { tapOffset -> latestOnDoubleTap(tapOffset) }
                )
            }
    ) {
        val horizontalPadding = if (isTwoPageSpread) 14.dp else PdfPageGutterSingle
        val spreadGap = 6.dp
        val availableWidthPx = with(density) {
            (maxWidth - horizontalPadding * 2).toPx().roundToInt().coerceAtLeast(128)
        }
        val singlePageWidthPx = if (isTwoPageSpread) {
            ((availableWidthPx - with(density) { spreadGap.toPx().roundToInt() }) / 2).coerceAtLeast(128)
        } else {
            availableWidthPx
        }

        // Transform-aware budget + visibility plan; derivedStateOf reads listState.layoutInfo
        // so scrolling only recomposes the canvas when the plan changes.
        val bitmapBudgetPlan by remember(
            renderer, listState, isTwoPageSpread, singlePageWidthPx, targetRenderTier,
            currentPageIndex, memoryPressure, scale, offsetX, offsetY
        ) {
            derivedStateOf {
                val layoutInfo = listState.layoutInfo
                val horizontalPaddingPx = with(density) { horizontalPadding.toPx() }
                val spreadGapPx = with(density) { spreadGap.toPx() }
                val pageCount = renderer.pageCount
                val horizontalBounds = buildList {
                    for (row in layoutInfo.visibleItemsInfo) {
                        val pages = if (isTwoPageSpread) listOf(row.index * 2, row.index * 2 + 1)
                            else listOf(row.index)
                        for (page in pages) {
                            if (page !in 0 until pageCount) continue
                            val left = horizontalPaddingPx
                            val right = horizontalPaddingPx + singlePageWidthPx
                            if (isTwoPageSpread && page % 2 == 1) {
                                add(PdfPageHorizontalBounds(page, right + spreadGapPx, right + spreadGapPx + singlePageWidthPx))
                            } else {
                                add(PdfPageHorizontalBounds(page, left, right))
                            }
                        }
                    }
                }
                planPdfBitmapBudget(
                    rowBounds = layoutInfo.visibleItemsInfo.map {
                        PdfRowBounds(rowIndex = it.index, offsetY = it.offset, sizePx = it.size)
                    },
                    pageCount = pageCount, isTwoPageSpread = isTwoPageSpread,
                    transform = PdfViewportTransform(
                        scale = scale, offsetX = offsetX, offsetY = offsetY,
                        viewportWidthPx = viewportSize.width,
                        viewportStartOffsetPx = layoutInfo.viewportStartOffset,
                        viewportEndOffsetPx = layoutInfo.viewportEndOffset
                    ),
                    currentPageIndex = currentPageIndex, baseWidthPx = singlePageWidthPx,
                    targetTier = targetRenderTier,
                    estimatedBytes = { page, tier -> renderer.estimatedBitmapBytes(page, singlePageWidthPx, tier) },
                    memoryPressure = memoryPressure, pageHorizontalBounds = horizontalBounds
                )
            }
        }
        val latestBudgetPlan by rememberUpdatedState(bitmapBudgetPlan)
        // Under pressure trim the LRU selectively (demoted/released high-res entries do not stay
        // alive in the cache), then apply the pressure's capacity fraction.
        LaunchedEffect(
            renderer, bitmapBudgetPlan.memoryPressure, bitmapBudgetPlan.lruKeepHighResPages,
            bitmapBudgetPlan.lruKeepAnyTierPages, bitmapBudgetPlan.lruTrimFraction
        ) {
            val plan = bitmapBudgetPlan
            if (plan.memoryPressure == PdfMemoryPressure.NONE) return@LaunchedEffect
            renderer.evictCachedBitmapsExcept { key -> pdfLruShouldKeep(plan, key.pageIndex, key.tier) }
            if (plan.lruTrimFraction < 1f) renderer.trimMemoryCache(plan.lruTrimFraction)
        }

        // Warm neighbour pages at the currently displayed tier. The window is bounded by the
        // bitmap cache budget so prefetching cannot evict the page(s) on screen. Both sheets of
        // a spread (and the partially visible next sheet while scrolling) count as visible, and
        // the per-page estimate uses the largest of them so mixed page sizes do not over-fill
        // the cache. Because the renderer reuses near-identical tier bitmaps, warming at the
        // target tier costs the same memory as a standard-tier preview on large (clamped) pages,
        // while avoiding the two-render-per-page behaviour when zoomed in.
        val prefetchSession = remember(renderer, currentPageIndex) {
            PdfPageRenderSession<PdfPageRenderer, Unit>().apply {
                bind(
                    renderer = renderer,
                    pageIndex = currentPageIndex,
                    aspectRatio = 0f,
                    bitmap = null
                )
            }
        }
        DisposableEffect(prefetchSession) {
            onDispose { prefetchSession.release() }
        }
        LaunchedEffect(renderer, currentPageIndex, singlePageWidthPx, isTwoPageSpread, targetRenderTier, memoryPressure) {
            currentCoroutineContext()[Job]?.let { job ->
                prefetchSession.attachPrefetchJob(renderer, currentPageIndex, job)
            }
            // Let the visible page(s) enqueue their own render first: everything runs on the same
            // single-threaded renderer, so warming neighbours immediately would make a just-zoomed
            // page wait behind three prefetch renders.
            delay(PREFETCH_START_DELAY_MS)
            val actions = planPrefetchActions(
                currentPageIndex = currentPageIndex,
                pageCount = renderer.pageCount,
                isTwoPageSpread = isTwoPageSpread,
                cacheCapacityBytes = renderer.cacheCapacityBytes,
                estimatedBitmapBytes = { page ->
                    renderer.estimatedBitmapBytes(page, singlePageWidthPx, targetRenderTier)
                }
            )
            for (action in gatePrefetchActionsForBudget(actions, latestBudgetPlan, targetRenderTier)) {
                when (action) {
                    is PdfPrefetchAction.Touch -> renderer.touchPage(action.pageIndex)
                    is PdfPrefetchAction.Prefetch ->
                        renderer.prefetchPage(action.pageIndex, singlePageWidthPx, targetRenderTier)
                }
            }
        }

        val rowCount = if (isTwoPageSpread) {
            (renderer.pageCount + 1) / 2
        } else {
            renderer.pageCount
        }

        LazyColumn(
            state = listState,
            // While zoomed in, the zoomed-pan gesture layer owns single-finger drags and forwards
            // vertical overflow via listState.dispatchRawDelta; keeping LazyColumn's own drag and
            // fling enabled would let the two detectors compete for the same pointer stream.
            // dispatchRawDelta does not consult userScrollEnabled, so the same listState still
            // scrolls programmatically. At 1x the native list scroll stays enabled.
            userScrollEnabled = scale <= ZOOM_ACTIVE_EPSILON,
            contentPadding = PaddingValues(
                start = horizontalPadding,
                end = horizontalPadding,
                top = topContentPadding,
                bottom = bottomContentPadding
            ),
            verticalArrangement = Arrangement.spacedBy(if (isTwoPageSpread) 14.dp else 12.dp),
            modifier = Modifier
                .fillMaxSize()
                .graphicsLayer {
                    scaleX = scale
                    scaleY = scale
                    translationX = offsetX
                    translationY = offsetY
                }
        ) {
            items(
                count = rowCount,
                key = { rowIndex ->
                    if (isTwoPageSpread) "spread_${renderer.file.name}_$rowIndex"
                    else "page_${renderer.file.name}_$rowIndex"
                }
            ) { rowIndex ->
                if (isTwoPageSpread) {
                    val leftPage = rowIndex * 2
                    val rightPage = (leftPage + 1).takeIf { it < renderer.pageCount }
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.spacedBy(spreadGap),
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Box(modifier = Modifier.weight(1f)) {
                            PdfPageSheet(
                                renderer = renderer,
                                pageIndex = leftPage,
                                baseRenderWidthPx = singlePageWidthPx,
                                targetRenderTier = targetRenderTier,
                                renderMode = bitmapBudgetPlan.renderModeFor(leftPage),
                                nightInvert = nightInvert,
                                paperTint = paperTint
                            )
                        }
                        Box(modifier = Modifier.weight(1f)) {
                            if (rightPage != null) {
                                PdfPageSheet(
                                    renderer = renderer,
                                    pageIndex = rightPage,
                                    baseRenderWidthPx = singlePageWidthPx,
                                    targetRenderTier = targetRenderTier,
                                    renderMode = bitmapBudgetPlan.renderModeFor(rightPage),
                                    nightInvert = nightInvert,
                                    paperTint = paperTint
                                )
                            } else {
                                Spacer(modifier = Modifier.fillMaxWidth())
                            }
                        }
                    }
                } else {
                    PdfPageSheet(
                        renderer = renderer,
                        pageIndex = rowIndex,
                        baseRenderWidthPx = singlePageWidthPx,
                        targetRenderTier = targetRenderTier,
                        renderMode = bitmapBudgetPlan.renderModeFor(rowIndex),
                        nightInvert = nightInvert,
                        paperTint = paperTint
                    )
                }
            }
        }
    }
}

@Composable
private fun PdfPageSheet(
    renderer: PdfPageRenderer,
    pageIndex: Int,
    baseRenderWidthPx: Int,
    targetRenderTier: PdfRenderTier,
    renderMode: PdfPageRenderMode,
    nightInvert: Boolean,
    paperTint: PdfPaperTint = if (nightInvert) PdfPaperTint.NIGHT else PdfPaperTint.ORIGINAL_WHITE
) {
    val renderSession = remember(renderer, pageIndex) {
        PdfPageRenderSession<PdfPageRenderer, Bitmap>().apply {
            bind(
                renderer = renderer,
                pageIndex = pageIndex,
                aspectRatio = renderer.getPageAspectRatio(pageIndex),
                bitmap = when (renderMode) {
                    PdfPageRenderMode.RELEASE -> null
                    PdfPageRenderMode.HIGH_RES -> renderer.getBestAvailableCachedBitmap(pageIndex, baseRenderWidthPx, targetRenderTier)
                    PdfPageRenderMode.STANDARD_ONLY -> renderer.getBestAvailableCachedBitmap(pageIndex, baseRenderWidthPx, PdfRenderTier.STANDARD)
                }
            )
        }
    }
    val pageState by renderSession.state.collectAsState()
    DisposableEffect(renderSession) {
        onDispose { renderSession.release() }
    }

    // Progressive rendering: show standard resolution immediately, then upgrade to high-DPI tier.
    LaunchedEffect(renderer, pageIndex, baseRenderWidthPx, targetRenderTier, pageState.retryNonce, renderMode) {
        if (renderMode == PdfPageRenderMode.RELEASE) {
            // Off the transformed window: probe metrics to keep the unscaled list height exact
            // then drop the strong bitmap reference immediately.
            val metrics = renderer.ensurePageMetrics(pageIndex)
            if (metrics != null) renderSession.update(renderer, pageIndex) { it.copy(aspectRatio = metrics.aspectRatio) }
            renderSession.clearBitmap(renderer, pageIndex)
            return@LaunchedEffect
        }
        val renderJob = currentCoroutineContext()[Job] ?: return@LaunchedEffect
        renderSession.attachRenderJob(renderer, pageIndex, renderJob)
        renderSession.update(renderer, pageIndex) { it.copy(renderFailed = false) }
        val metrics = renderer.ensurePageMetrics(pageIndex)
        if (metrics != null) renderSession.update(renderer, pageIndex) { it.copy(aspectRatio = metrics.aspectRatio) }
        val displayedBitmap = renderSession.state.value.bitmap?.takeUnless { it.isRecycled }
        val displayedWidth = displayedBitmap?.width ?: 0
        if (renderMode == PdfPageRenderMode.STANDARD_ONLY) {
            // Keep an adequate STANDARD-sized bitmap: demote wider bitmaps through an exact
            // STANDARD preview first (a visible page never goes blank and a failed demotion render
            // keeps the existing bitmap), and upgrade undersized bitmaps.
            val standardSize = renderer.targetRenderSize(pageIndex, baseRenderWidthPx, PdfRenderTier.STANDARD)
            val standardAdequate = standardSize != null &&
                displayedWidth <= standardSize.first &&
                isCachedBitmapSufficient(displayedWidth, standardSize.first)
            if (displayedBitmap != null && (standardSize == null || standardAdequate)) return@LaunchedEffect
            val standard = renderer.getCachedBitmap(pageIndex, baseRenderWidthPx, PdfRenderTier.STANDARD)
                ?: renderer.renderPageWithoutReuse(pageIndex, baseRenderWidthPx, PdfRenderTier.STANDARD)
            if (standard != null && !standard.isRecycled) {
                renderSession.update(renderer, pageIndex) { it.copy(bitmap = standard, renderFailed = false) }
            } else if (displayedBitmap == null) renderSession.update(renderer, pageIndex) { it.copy(renderFailed = true) }
            return@LaunchedEffect
        }
        // HIGH_RES: never keep a bitmap larger than the current target tier (zoom-out between
        // tiers), then the existing progressive preview -> target tier flow.
        val targetSize = renderer.targetRenderSize(pageIndex, baseRenderWidthPx, targetRenderTier)
        val targetWidth = targetSize?.first ?: 0
        if (displayedBitmap != null && targetWidth > 0 && displayedWidth > targetWidth) {
            val exact = renderer.getCachedBitmap(pageIndex, baseRenderWidthPx, targetRenderTier)
                ?: renderer.renderPageWithoutReuse(pageIndex, baseRenderWidthPx, targetRenderTier)
            if (exact != null && !exact.isRecycled) renderSession.update(renderer, pageIndex) { it.copy(bitmap = exact, renderFailed = false) }
            return@LaunchedEffect
        }
        if (targetSize != null && isCachedBitmapSufficient(displayedWidth, targetSize.first)) return@LaunchedEffect
        if (displayedBitmap == null) {
            val preview = renderer.renderPage(pageIndex, baseRenderWidthPx, PdfRenderTier.STANDARD)
            if (preview != null && !preview.isRecycled) renderSession.update(renderer, pageIndex) { it.copy(bitmap = preview) }
        }
        val previewWidth = renderSession.state.value.bitmap?.takeUnless { it.isRecycled }?.width ?: 0
        if (targetSize != null && isCachedBitmapSufficient(previewWidth, targetSize.first)) return@LaunchedEffect
        val exact = renderer.getCachedBitmap(pageIndex, baseRenderWidthPx, targetRenderTier)
            ?: renderer.renderPage(pageIndex, baseRenderWidthPx, targetRenderTier)
        if (exact != null && !exact.isRecycled) {
            renderSession.update(renderer, pageIndex) { it.copy(bitmap = exact, renderFailed = false) }
        } else {
            val latestBitmap = renderSession.state.value.bitmap
            if (latestBitmap == null || latestBitmap.isRecycled) renderSession.update(renderer, pageIndex) { it.copy(renderFailed = true) }
        }
    }

    val safeAspectRatio = if (pageState.aspectRatio.isFinite() && pageState.aspectRatio > 0f) {
        pageState.aspectRatio.coerceIn(0.30f, 3.20f)
    } else {
        PdfPageMetrics.DEFAULT_A4_ASPECT_RATIO
    }
    val palette = resolvePdfReaderPalette(paperTint, appDarkTheme = nightInvert)
    val sheetShape = MaterialTheme.shapes.extraSmall
    val sheetBg = palette.pageSheetSurface
    val sheetBorder = palette.pageSheetBorder?.let { BorderStroke(0.5.dp, it) }
    // The sheet takes the tint's own paper colour, so a loading or failed page already looks
    // like the tinted bitmap that replaces it.
    val paperFilter = remember(paperTint) { paperTintColorFilter(paperTint) }

    Surface(
        shape = sheetShape,
        color = sheetBg,
        border = sheetBorder,
        modifier = Modifier
            .fillMaxWidth()
            .aspectRatio(safeAspectRatio)
            .shadow(
                elevation = if (nightInvert) 1.dp else 4.dp,
                shape = sheetShape,
                ambientColor = palette.pageSheetShadowAmbient,
                spotColor = palette.pageSheetShadowSpot
            )
    ) {
        val currentBitmap = pageState.bitmap?.takeUnless { it.isRecycled }
        if (currentBitmap != null) {
            Image(
                bitmap = currentBitmap.asImageBitmap(),
                contentDescription = stringResource(
                    R.string.reader_pdf_viewer_page_content_description,
                    pageIndex + 1
                ),
                contentScale = ContentScale.FillBounds,
                filterQuality = FilterQuality.High,
                colorFilter = paperFilter,
                modifier = Modifier.fillMaxSize()
            )
        } else if (renderMode == PdfPageRenderMode.RELEASE) {
            // Off the transformed visible window: a static placeholder keeps the sheet geometry
            // without a loading spinner or a clickable retry surface for a page outside that window.
            Box(modifier = Modifier.fillMaxSize())
        } else if (pageState.renderFailed) {
            val renderFailedDescription = stringResource(
                R.string.reader_pdf_viewer_page_render_failed_a11y,
                pageIndex + 1
            )
            Box(
                modifier = Modifier
                    .fillMaxSize()
                    .clickable { renderSession.retry(renderer, pageIndex) }
                    .semantics {
                        contentDescription = renderFailedDescription
                    },
                contentAlignment = Alignment.Center
            ) {
                Column(horizontalAlignment = Alignment.CenterHorizontally) {
                    Icon(
                        imageVector = Icons.Rounded.Refresh,
                        contentDescription = null,
                        tint = palette.pageSheetErrorContent,
                        modifier = Modifier.size(22.dp)
                    )
                    Spacer(modifier = Modifier.height(6.dp))
                    Text(
                        text = stringResource(
                            R.string.reader_pdf_viewer_page_render_failed_label,
                            pageIndex + 1
                        ),
                        fontSize = 12.sp,
                        color = palette.pageSheetErrorContent
                    )
                }
            }
        } else {
            val strings = rememberAppStrings()
            val loadingDescription = pdfPageLoadingAnnouncement(pageIndex, strings)
            Box(
                modifier = Modifier
                    .fillMaxSize()
                    .semantics {
                        contentDescription = loadingDescription
                    },
                contentAlignment = Alignment.Center
            ) {
                Column(horizontalAlignment = Alignment.CenterHorizontally) {
                    CircularProgressIndicator(
                        modifier = Modifier.size(20.dp),
                        strokeWidth = 2.dp,
                        color = palette.pagePlaceholderLabel
                    )
                    Spacer(modifier = Modifier.height(6.dp))
                    Text(
                        text = "${pageIndex + 1}",
                        fontFamily = FontFamily.Monospace,
                        fontSize = 11.sp,
                        color = palette.pagePlaceholderLabel
                    )
                }
            }
        }
    }
}

// The reader can be dark even when the app is light. Use the chrome flag for the rules too.
private fun readerRule(darkChrome: Boolean): Color =
    if (darkChrome) DarkStudyExtendedColors.gazetteRule else LightStudyExtendedColors.gazetteRule

@OptIn(ExperimentalLayoutApi::class)
@Composable
internal fun PdfTopOverlayBar(
    paperTitle: String,
    currentAttachment: AttachmentEntity,
    siblingPdfAttachments: List<AttachmentEntity>,
    /** The effective pair for the PDF list's 原版 / 双语译文 labels, independent of the active PDF. */
    pdfListPair: PdfBilingualTargets,
    originalPdf: AttachmentEntity?,
    bilingualPdf: AttachmentEntity?,
    canToggleBilingual: Boolean,
    isCurrentBilingual: Boolean,
    switchingAttachmentKey: String?,
    failedSwitchKeys: Set<String>,
    offlineAttachmentKeys: Set<String>,
    isExpandedScreen: Boolean,
    /** Width-gated: two-page spread is unavailable when the window cannot fit two pages. */
    canUseTwoPageSpread: Boolean,
    isTwoPageSpread: Boolean,
    showSplitNotes: Boolean,
    notesAndAnnotationsCount: Int,
    nightInvert: Boolean,
    isZoomed: Boolean,
    onBack: () -> Unit,
    onSwitchAttachment: (AttachmentEntity) -> Unit,
    onToggleTwoPageSpread: () -> Unit,
    onToggleSplitNotes: () -> Unit,
    onToggleNightInvert: () -> Unit,
    onResetZoom: () -> Unit,
    onOpenExternal: () -> Unit,
    onRedownload: (() -> Unit)?,
    // v1.3.0 comfort controls. They live in the overflow menu, so the top bar row keeps its
    // control order and width budget; a section is only offered when its callback is wired.
    paperTint: PdfPaperTint = if (nightInvert) PdfPaperTint.NIGHT else PdfPaperTint.ORIGINAL_WHITE,
    onPaperTintChange: ((PdfPaperTint) -> Unit)? = null,
    keepScreenOn: Boolean = false,
    onKeepScreenOnChange: ((Boolean) -> Unit)? = null,
    smartFitEnabled: Boolean = true,
    onSmartFitEnabledChange: ((Boolean) -> Unit)? = null
) {
    var overflowExpanded by remember { mutableStateOf(false) }
    val strings = rememberAppStrings()

    val palette = resolvePdfReaderPalette(nightInvert)
    // The night button and its menu entry speak about the page, not about the chrome: in a
    // dark-themed app the chrome is dark whatever the paper, and the button has to say whether
    // the night paper itself is showing.
    val nightPage = paperTint.isNight
    val menuContainerColor = palette.menuContainer
    val contentColor = palette.textPrimary
    val mutedColor = palette.chromeSecondaryText
    val accentColor = palette.accent
    val borderColor = palette.border
    val isLoadingOriginal = originalPdf != null && switchingAttachmentKey == originalPdf.key
    val isLoadingBilingual = bilingualPdf != null && switchingAttachmentKey == bilingualPdf.key
    // Every PDF is listed by its real filename (never the Zotero title), with its own state.
    // There is no "first odd attachment" row: with 3+ PDFs the user explicitly picks one.
    val pdfPickerEntries = buildPdfPickerEntries(
        currentAttachment = currentAttachment,
        candidates = siblingPdfAttachments,
        downloadingKeys = switchingAttachmentKey?.let { key -> setOf(key) } ?: emptySet(),
        failedKeys = failedSwitchKeys,
        offlineKeys = offlineAttachmentKeys,
        strings = strings,
        bilingualPair = pdfListPair
    )

    Surface(
        color = palette.glassSurface,
        contentColor = contentColor,
        shape = RectangleShape,
        tonalElevation = 0.dp,
        shadowElevation = 0.dp,
        modifier = Modifier.fillMaxWidth()
    ) {
        BoxWithConstraints(modifier = Modifier.fillMaxWidth()) {
            // In narrow split-pane mode (58% width on 840-960dp foldables) or compact screens,
            // move the Original/Bilingual capsule to the second row and shed low-frequency
            // controls into the overflow menu so the paper title stays legible. The same shedding
            // order keeps the title readable when large text or long English labels take the row.
            val density = LocalDensity.current
            // The proven Original / Bilingual pair the capsule switches between, when there is one.
            val bilingualPair: Pair<AttachmentEntity, AttachmentEntity>? =
                if (canToggleBilingual && originalPdf != null && bilingualPdf != null) {
                    originalPdf to bilingualPdf
                } else {
                    null
                }
            val hasBilingualCapsule = bilingualPair != null
            // Resolved once: the width budget measures these exact labels and the toggles paint them.
            val bilingualLabel = stringResource(R.string.reader_pdf_viewer_bilingual_capsule)
            val twoPageLabel = stringResource(R.string.reader_pdf_viewer_two_page_label)
            val notesToggleLabel = if (notesAndAnnotationsCount > 0) {
                // The split pane has separate 笔记 / 批注 tabs, so the combined badge must not
                // claim annotations are notes.
                stringResource(
                    R.string.reader_pdf_viewer_notes_and_annotations_with_count,
                    notesAndAnnotationsCount
                )
            } else {
                stringResource(R.string.reader_pdf_viewer_notes_and_annotations)
            }
            val topBarLayout = resolvePdfTopBarLayout(
                paneWidthDp = maxWidth.value.roundToInt(),
                isExpandedScreen = isExpandedScreen,
                widths = rememberPdfTopBarWidths(bilingualLabel, twoPageLabel, notesToggleLabel),
                controls = PdfTopBarControls(
                    bilingualCapsule = hasBilingualCapsule,
                    twoPageSpread = canUseTwoPageSpread,
                    splitNotes = isExpandedScreen
                ),
                fontScale = density.fontScale
            )
            val useInlineCapsule = topBarLayout.inlineBilingualCapsule
            val showToggleLabels = topBarLayout.showToggleLabels

            Column(modifier = Modifier.statusBarsPadding()) {
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(horizontal = PdfTopBarRowHorizontalPadding, vertical = 6.dp),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    IconButton(
                        onClick = onBack,
                        modifier = Modifier.size(48.dp)
                    ) {
                        Icon(
                            imageVector = Icons.AutoMirrored.Rounded.ArrowBack,
                            contentDescription = stringResource(R.string.reader_pdf_viewer_back),
                            tint = contentColor
                        )
                    }

                    val defaultDocumentTitle = stringResource(
                        R.string.reader_pdf_viewer_default_document_title
                    )
                    val documentKindLabel = if (isCurrentBilingual) {
                        stringResource(R.string.reader_pdf_viewer_bilingual_copy)
                    } else {
                        "PDF"
                    }
                    Column(
                        modifier = Modifier
                            .weight(1f)
                            .padding(end = PdfTopBarTitleEndPadding)
                    ) {
                        Text(
                            text = paperTitle.ifBlank {
                                currentAttachment.filename.ifBlank { defaultDocumentTitle }
                            },
                            style = GazetteType.section,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                            color = contentColor
                        )
                        Text(
                            text = buildString {
                                append(documentKindLabel)
                                if (currentAttachment.filename.isNotBlank()) {
                                    append(" · ")
                                    append(currentAttachment.filename)
                                }
                            },
                            style = GazetteType.metadata,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                            color = if (isCurrentBilingual) palette.bilingualAccent else mutedColor
                        )
                    }

                    // Show Original / Bilingual capsule inline only when the PDF pane is wide enough.
                    if (useInlineCapsule && bilingualPair != null) {
                        BilingualCapsuleSwitcher(
                            isBilingualSelected = isCurrentBilingual,
                            isLoadingOriginal = isLoadingOriginal,
                            isLoadingBilingual = isLoadingBilingual,
                            nightInvert = nightInvert,
                            onSelectOriginal = { onSwitchAttachment(bilingualPair.first) },
                            onSelectBilingual = { onSwitchAttachment(bilingualPair.second) }
                        )
                        Spacer(modifier = Modifier.width(PdfTopBarCapsuleSpacer))
                    }

                    // Foldable expanded-screen exclusive controls: Two-page spread & Split Notes.
                    // Each control follows its own width gate: two-page spread needs room for two
                    // readable pages even if the split-notes entry is unavailable for another reason.
                    if (topBarLayout.inlineModeToggles && (canUseTwoPageSpread || isExpandedScreen)) {
                        if (canUseTwoPageSpread) {
                            ToolbarModeToggleButton(
                                active = isTwoPageSpread,
                                icon = Icons.Rounded.ViewColumn,
                                label = if (showToggleLabels) twoPageLabel else null,
                                contentDescription = stringResource(R.string.reader_pdf_viewer_toggle_two_page),
                                nightInvert = nightInvert,
                                accentColor = accentColor,
                                onClick = onToggleTwoPageSpread
                            )
                            Spacer(modifier = Modifier.width(PdfTopBarTwoPageToggleSpacer))
                        }
                        if (isExpandedScreen) {
                            ToolbarModeToggleButton(
                                active = showSplitNotes,
                                icon = Icons.Rounded.VerticalSplit,
                                label = if (showToggleLabels) notesToggleLabel else null,
                                contentDescription = stringResource(R.string.reader_pdf_viewer_toggle_split_notes),
                                nightInvert = nightInvert,
                                accentColor = accentColor,
                                onClick = onToggleSplitNotes
                            )
                            Spacer(modifier = Modifier.width(PdfTopBarNotesToggleSpacer))
                        }
                    }

                    if (topBarLayout.inlineNightInvert) {
                        IconButton(
                            onClick = onToggleNightInvert,
                            modifier = Modifier.size(48.dp)
                        ) {
                            Icon(
                                imageVector = if (nightPage) Icons.Rounded.LightMode else Icons.Rounded.DarkMode,
                                contentDescription = if (nightPage) {
                                    stringResource(R.string.reader_pdf_viewer_night_invert_off)
                                } else {
                                    stringResource(R.string.reader_pdf_viewer_night_invert_on)
                                },
                                tint = if (nightPage) accentColor else contentColor
                            )
                        }
                    }

                    Box {
                        IconButton(
                            onClick = { overflowExpanded = true },
                            modifier = Modifier
                                .size(48.dp)
                                .testTag("pdf_more_actions")
                        ) {
                            Icon(
                                imageVector = Icons.Rounded.MoreVert,
                                contentDescription = stringResource(R.string.reader_pdf_viewer_more_actions),
                                tint = contentColor
                            )
                        }
                        val menuItemColors = MenuDefaults.itemColors(
                            textColor = contentColor,
                            leadingIconColor = mutedColor,
                            trailingIconColor = accentColor
                        )
                        DropdownMenu(
                            expanded = overflowExpanded,
                            onDismissRequest = { overflowExpanded = false },
                            shape = RoundedCornerShape(GazetteMetrics.chipRadius),
                            tonalElevation = 0.dp,
                            shadowElevation = 0.dp,
                            border = BorderStroke(1.dp, borderColor),
                            containerColor = menuContainerColor
                        ) {
                            // Low-frequency controls move here when the PDF pane is too narrow
                            // (compact screens or the 58% split pane) to keep a readable title.
                            // Each entry keeps its own width gate: two-page spread must not be
                            // offered when the window cannot fit two readable pages.
                            if (canUseTwoPageSpread && !topBarLayout.inlineModeToggles) {
                                DropdownMenuItem(
                                    text = {
                                        Text(stringResource(R.string.reader_pdf_viewer_two_page_spread))
                                    },
                                    leadingIcon = {
                                        Icon(Icons.Rounded.ViewColumn, contentDescription = null)
                                    },
                                    trailingIcon = if (isTwoPageSpread) {
                                        { Icon(Icons.Rounded.Check, contentDescription = null) }
                                    } else {
                                        null
                                    },
                                    modifier = Modifier.semantics {
                                        selected = isTwoPageSpread
                                    },
                                    colors = menuItemColors,
                                    onClick = {
                                        overflowExpanded = false
                                        onToggleTwoPageSpread()
                                    }
                                )
                            }
                            if (isExpandedScreen && !topBarLayout.inlineModeToggles) {
                                DropdownMenuItem(
                                    text = {
                                        Text(
                                            if (notesAndAnnotationsCount > 0) {
                                                stringResource(
                                                    R.string.reader_pdf_viewer_split_notes_with_count,
                                                    notesAndAnnotationsCount
                                                )
                                            } else {
                                                stringResource(R.string.reader_pdf_viewer_split_notes)
                                            }
                                        )
                                    },
                                    leadingIcon = {
                                        Icon(Icons.Rounded.VerticalSplit, contentDescription = null)
                                    },
                                    trailingIcon = if (showSplitNotes) {
                                        { Icon(Icons.Rounded.Check, contentDescription = null) }
                                    } else {
                                        null
                                    },
                                    modifier = Modifier.semantics {
                                        selected = showSplitNotes
                                    },
                                    colors = menuItemColors,
                                    onClick = {
                                        overflowExpanded = false
                                        onToggleSplitNotes()
                                    }
                                )
                            }
                            if (!topBarLayout.inlineModeToggles &&
                                (canUseTwoPageSpread || isExpandedScreen)
                            ) {
                                HorizontalDivider(
                                    modifier = Modifier.padding(vertical = 4.dp),
                                    color = borderColor
                                )
                            }
                            if (!topBarLayout.inlineNightInvert) {
                                DropdownMenuItem(
                                    text = {
                                        Text(
                                            if (nightPage) {
                                                stringResource(R.string.reader_pdf_viewer_night_invert_off_menu)
                                            } else {
                                                stringResource(R.string.reader_pdf_viewer_night_invert_on_menu)
                                            }
                                        )
                                    },
                                    leadingIcon = {
                                        Icon(
                                            imageVector = if (nightPage) {
                                                Icons.Rounded.LightMode
                                            } else {
                                                Icons.Rounded.DarkMode
                                            },
                                            contentDescription = null
                                        )
                                    },
                                    trailingIcon = if (nightPage) {
                                        { Icon(Icons.Rounded.Check, contentDescription = null) }
                                    } else {
                                        null
                                    },
                                    modifier = Modifier.semantics {
                                        selected = nightPage
                                    },
                                    colors = menuItemColors,
                                    onClick = {
                                        overflowExpanded = false
                                        onToggleNightInvert()
                                    }
                                )
                                HorizontalDivider(
                                    modifier = Modifier.padding(vertical = 4.dp),
                                    color = borderColor
                                )
                            }
                            // Deliberately kept for every readable PDF: the built-in renderer paints
                            // page bitmaps, so a PDF with a real text layer may still be better
                            // served by an external reader for selection, search and copy. Never
                            // gate this entry on the current reader's capabilities.
                            DropdownMenuItem(
                                text = { Text(stringResource(R.string.reader_pdf_viewer_open_external)) },
                                leadingIcon = {
                                    Icon(Icons.AutoMirrored.Rounded.OpenInNew, contentDescription = null)
                                },
                                colors = menuItemColors,
                                onClick = {
                                    overflowExpanded = false
                                    onOpenExternal()
                                }
                            )
                            if (onRedownload != null) {
                                DropdownMenuItem(
                                    text = { Text(stringResource(R.string.reader_pdf_viewer_redownload)) },
                                    leadingIcon = {
                                        Icon(Icons.Rounded.Download, contentDescription = null)
                                    },
                                    colors = menuItemColors,
                                    onClick = {
                                        overflowExpanded = false
                                        onRedownload()
                                    }
                                )
                            }
                            if (isZoomed) {
                                DropdownMenuItem(
                                    text = { Text(stringResource(R.string.reader_pdf_viewer_reset_zoom)) },
                                    leadingIcon = {
                                        Icon(Icons.Rounded.ZoomOutMap, contentDescription = null)
                                    },
                                    colors = menuItemColors,
                                    onClick = {
                                        overflowExpanded = false
                                        onResetZoom()
                                    }
                                )
                            }
                            if (pdfPickerEntries.size > 1) {
                                HorizontalDivider(
                                    modifier = Modifier.padding(vertical = 4.dp),
                                    color = borderColor
                                )
                                pdfPickerEntries.forEach { entry ->
                                    val entrySelected = entry.isCurrent
                                    DropdownMenuItem(
                                        text = {
                                            Column {
                                                Text(
                                                    text = entry.displayName,
                                                    maxLines = 1,
                                                    overflow = TextOverflow.Ellipsis,
                                                    fontWeight = if (entrySelected) FontWeight.SemiBold else FontWeight.Normal
                                                )
                                                val pairLabel = entry.pairSideLabel(strings)
                                                val status = entry.statusLabel(strings)
                                                if (pairLabel != null || status != null) {
                                                    FlowRow(
                                                        horizontalArrangement = Arrangement.spacedBy(6.dp),
                                                        verticalArrangement = Arrangement.spacedBy(2.dp)
                                                    ) {
                                                        if (pairLabel != null) {
                                                            Text(
                                                                text = pairLabel,
                                                                style = MaterialTheme.typography.labelSmall
                                                                    .copy(fontWeight = FontWeight.SemiBold),
                                                                color = if (entry.isBilingual) {
                                                                    palette.bilingualAccent
                                                                } else {
                                                                    accentColor
                                                                }
                                                            )
                                                        }
                                                        if (status != null) {
                                                            Text(
                                                                text = status,
                                                                style = MaterialTheme.typography.labelSmall,
                                                                color = resolvePdfPickerStatusTextColor(
                                                                    palette = palette,
                                                                    isFailed = entry.isFailed
                                                                )
                                                            )
                                                        }
                                                    }
                                                }
                                            }
                                        },
                                        leadingIcon = {
                                            Icon(
                                                imageVector = if (entry.isBilingual) {
                                                    Icons.Rounded.Translate
                                                } else {
                                                    Icons.Rounded.PictureAsPdf
                                                },
                                                contentDescription = null,
                                                tint = when {
                                                    entry.isFailed -> palette.menuErrorText
                                                    entry.isBilingual -> palette.bilingualAccent
                                                    else -> mutedColor
                                                }
                                            )
                                        },
                                        trailingIcon = when {
                                            entry.isDownloading -> {
                                                {
                                                    CircularProgressIndicator(
                                                        strokeWidth = 1.6.dp,
                                                        color = accentColor,
                                                        modifier = Modifier.size(14.dp)
                                                    )
                                                }
                                            }
                                            entrySelected -> {
                                                { Icon(Icons.Rounded.Check, contentDescription = null) }
                                            }
                                            else -> null
                                        },
                                        // Screen readers must hear which attachment owns the
                                        // current reading session, not just see the check mark.
                                        modifier = Modifier.semantics {
                                            selected = entrySelected
                                        },
                                        colors = menuItemColors,
                                        onClick = {
                                            overflowExpanded = false
                                            onSwitchAttachment(entry.attachment)
                                        }
                                    )
                                }
                            }
                            // Reading comfort (paper tint, keep screen on, smart fit) comes after
                            // the entries the menu has always had, so those keep their place.
                            if (onPaperTintChange != null || onKeepScreenOnChange != null || onSmartFitEnabledChange != null) {
                                HorizontalDivider(
                                    modifier = Modifier.padding(vertical = 4.dp),
                                    color = borderColor
                                )
                            }
                            val checkMark: @Composable () -> Unit = {
                                Icon(Icons.Rounded.Check, contentDescription = null)
                            }
                            if (onPaperTintChange != null) {
                                PaperTintMenuSection(
                                    paperTint = paperTint,
                                    textColor = contentColor,
                                    outlineColor = palette.border,
                                    accentColor = accentColor,
                                    onSelect = onPaperTintChange
                                )
                            }
                            if (onKeepScreenOnChange != null) {
                                DropdownMenuItem(
                                    text = {
                                        Text(stringResource(R.string.reader_pdf_viewer_keep_screen_on))
                                    },
                                    leadingIcon = {
                                        Icon(Icons.Rounded.StayCurrentPortrait, contentDescription = null)
                                    },
                                    trailingIcon = if (keepScreenOn) checkMark else null,
                                    modifier = Modifier
                                        .testTag("pdf_keep_screen_on")
                                        .semantics {
                                            selected = keepScreenOn
                                        },
                                    colors = menuItemColors,
                                    // The menu stays open: the reader behind it reacts at once.
                                    onClick = { onKeepScreenOnChange(!keepScreenOn) }
                                )
                            }
                            if (onSmartFitEnabledChange != null) {
                                DropdownMenuItem(
                                    text = {
                                        Column {
                                            Text(stringResource(R.string.reader_pdf_viewer_smart_fit))
                                            Text(
                                                text = stringResource(R.string.reader_pdf_viewer_smart_fit_hint),
                                                style = MaterialTheme.typography.labelSmall,
                                                color = mutedColor
                                            )
                                        }
                                    },
                                    leadingIcon = {
                                        Icon(Icons.Rounded.WidthFull, contentDescription = null)
                                    },
                                    trailingIcon = if (smartFitEnabled) checkMark else null,
                                    modifier = Modifier
                                        .testTag("pdf_smart_fit")
                                        .semantics {
                                            selected = smartFitEnabled
                                        },
                                    colors = menuItemColors,
                                    onClick = { onSmartFitEnabledChange(!smartFitEnabled) }
                                )
                            }
                        }
                    }
                }

                // On compact screens or narrow split-pane widths, place the Original / Bilingual capsule
                // cleanly below the title row so the paper title remains readable.
                if (!useInlineCapsule && bilingualPair != null) {
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(start = 16.dp, end = 16.dp, bottom = 8.dp),
                        horizontalArrangement = Arrangement.Center
                    ) {
                        BilingualCapsuleSwitcher(
                            isBilingualSelected = isCurrentBilingual,
                            isLoadingOriginal = isLoadingOriginal,
                            isLoadingBilingual = isLoadingBilingual,
                            nightInvert = nightInvert,
                            onSelectOriginal = { onSwitchAttachment(bilingualPair.first) },
                            onSelectBilingual = { onSwitchAttachment(bilingualPair.second) }
                        )
                    }
                }

                GazetteMastheadRule(color = readerRule(nightInvert))
            }
        }
    }
}

/**
 * Widths of the top-bar building blocks at the current font scale, locale and device font.
 *
 * Icon buttons and paddings are fixed dp; the label texts are laid out with the style the
 * capsule and the toggles paint them in (LocalTextStyle, which MaterialTheme sets to bodyLarge,
 * with the 12sp SemiBold overrides), so the title budget follows the real text instead of a
 * width threshold tuned for one language and one font scale. The capsule's loading spinner is
 * counted too: it appears inside a segment while a copy is being switched, and a capsule that
 * grows then would take the width from the title. Returns null if a label cannot be measured; the
 * caller then keeps the width-threshold layout.
 */
@Composable
private fun rememberPdfTopBarWidths(
    bilingualLabel: String,
    twoPageLabel: String,
    notesLabel: String
): PdfTopBarWidths? {
    val textMeasurer = rememberTextMeasurer()
    val density = LocalDensity.current
    val labelStyle = pdfTopBarMeasureLabelStyle(LocalTextStyle.current)
    return remember(textMeasurer, density, labelStyle, bilingualLabel, twoPageLabel, notesLabel) {
        pdfTopBarWidthsOrNull {
            with(density) {
                buildPdfTopBarWidths(
                    bilingualLabel = bilingualLabel,
                    twoPageLabel = twoPageLabel,
                    notesLabel = notesLabel,
                    labelWidthDp = { text ->
                        textMeasurer.measure(AnnotatedString(text), labelStyle).size.width.toDp().value
                    }
                )
            }
        }
    }
}

@Composable
private fun BilingualCapsuleSwitcher(
    isBilingualSelected: Boolean,
    isLoadingOriginal: Boolean,
    isLoadingBilingual: Boolean,
    nightInvert: Boolean,
    onSelectOriginal: () -> Unit,
    onSelectBilingual: () -> Unit
) {
    val palette = resolvePdfReaderPalette(nightInvert)
    val trackColor = palette.capsuleTrack
    val inactiveTextColor = palette.capsuleInactiveText
    // Ink on the selected segment. The edition label and picker carry translation gold.
    Surface(
        shape = RoundedCornerShape(GazetteMetrics.chipRadius),
        color = trackColor,
        border = BorderStroke(
            PdfTopBarCapsuleBorder,
            palette.capsuleTrackBorder
        )
    ) {
        Row(
            modifier = Modifier.padding(PdfTopBarCapsulePadding),
            verticalAlignment = Alignment.CenterVertically
        ) {
            CapsuleSegment(
                label = "PDF",
                selected = !isBilingualSelected,
                isLoading = isLoadingOriginal,
                activeBg = palette.textPrimary,
                activeTextColor = palette.glassSurface,
                inactiveTextColor = inactiveTextColor,
                onClick = onSelectOriginal
            )
            CapsuleSegment(
                label = stringResource(R.string.reader_pdf_viewer_bilingual_capsule),
                selected = isBilingualSelected,
                isLoading = isLoadingBilingual,
                activeBg = palette.textPrimary,
                activeTextColor = palette.glassSurface,
                inactiveTextColor = inactiveTextColor,
                onClick = onSelectBilingual
            )
        }
    }
}

@Composable
internal fun CapsuleSegment(
    label: String,
    selected: Boolean,
    isLoading: Boolean,
    activeBg: Color,
    activeTextColor: Color,
    inactiveTextColor: Color,
    onClick: () -> Unit
) {
    val containerBg = if (selected) activeBg else LightPdfReaderPalette.transparent
    val fgColor = when {
        selected -> activeTextColor
        isLoading -> activeBg
        else -> inactiveTextColor
    }
    Surface(
        shape = RoundedCornerShape(1.dp),
        color = containerBg,
        modifier = Modifier
            .heightIn(min = PdfReaderAccessibility.MIN_TOUCH_TARGET_DP.dp)
            .widthIn(min = PdfReaderAccessibility.MIN_TOUCH_TARGET_DP.dp)
            .clip(RoundedCornerShape(1.dp))
            // selectable() exposes both the tap action and the current selection to TalkBack;
            // a plain clickable() segment announced only its label and hid which side was active.
            .selectable(
                selected = selected,
                enabled = !isLoading,
                role = Role.Tab,
                onClick = onClick
            )
    ) {
        Row(
            modifier = Modifier.padding(horizontal = PdfTopBarCapsuleSegmentHorizontalPadding, vertical = 7.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = if (isLoading) {
                Arrangement.spacedBy(PdfTopBarCapsuleSpinnerGap)
            } else {
                Arrangement.Center
            }
        ) {
            if (isLoading) {
                CircularProgressIndicator(
                    strokeWidth = 1.6.dp,
                    color = fgColor,
                    modifier = Modifier.size(PdfTopBarCapsuleSpinnerSize)
                )
            }
            Text(
                text = label,
                style = pdfTopBarMeasureLabelStyle(LocalTextStyle.current),
                color = fgColor
            )
        }
    }
}

@Composable
internal fun ToolbarModeToggleButton(
    active: Boolean,
    icon: ImageVector,
    label: String?,
    contentDescription: String,
    nightInvert: Boolean,
    accentColor: Color,
    onClick: () -> Unit
) {
    val palette = resolvePdfReaderPalette(nightInvert)
    val bg = if (active) palette.capsuleTrack else palette.transparent
    val fg = when {
        active -> accentColor
        else -> palette.toolbarToggleForeground
    }

    Surface(
        shape = RoundedCornerShape(GazetteMetrics.chipRadius),
        color = bg,
        border = if (active) BorderStroke(1.dp, accentColor) else null,
        modifier = Modifier
            .heightIn(min = PdfReaderAccessibility.MIN_TOUCH_TARGET_DP.dp)
            .widthIn(min = PdfReaderAccessibility.MIN_TOUCH_TARGET_DP.dp)
            .clip(RoundedCornerShape(GazetteMetrics.chipRadius))
            // The toggle stays a button, but now reports "selected" so the active split mode is
            // announced instead of being conveyed only by the tinted background.
            .selectable(selected = active, role = Role.Button, onClick = onClick)
    ) {
        Row(
            modifier = Modifier.padding(
                horizontal = PdfTopBarToggleHorizontalPadding,
                vertical = 8.dp
            ),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = if (label == null) {
                Arrangement.Center
            } else {
                Arrangement.spacedBy(PdfTopBarToggleLabelGap)
            }
        ) {
            Icon(
                imageVector = icon,
                contentDescription = contentDescription,
                tint = fg,
                modifier = Modifier.size(PdfTopBarToggleIconSize)
            )
            if (label != null) {
                Text(
                    text = label,
                    style = pdfTopBarMeasureLabelStyle(LocalTextStyle.current),
                    color = fg
                )
            }
        }
    }
}

@OptIn(ExperimentalLayoutApi::class, ExperimentalMaterial3Api::class)
@Composable
private fun PdfBottomScrubberBar(
    currentPageIndex: Int,
    pageCount: Int,
    isTwoPageSpread: Boolean,
    scale: Float,
    nightInvert: Boolean,
    onJumpToPage: (Int) -> Unit,
    onResetZoom: () -> Unit
) {
    var isScrubbing by remember { mutableStateOf(false) }
    var scrubValue by remember(pageCount) { mutableFloatStateOf(currentPageIndex.toFloat()) }

    LaunchedEffect(currentPageIndex, isScrubbing) {
        if (!isScrubbing) {
            scrubValue = currentPageIndex.toFloat()
        }
    }

    val displayPageIndex = if (isScrubbing) {
        scrubValue.roundToInt().coerceIn(0, (pageCount - 1).coerceAtLeast(0))
    } else {
        currentPageIndex
    }

    val nav = resolvePdfScrubberNavigation(displayPageIndex, pageCount, isTwoPageSpread)
    val pageLabel = when {
        nav.pageCount <= 0 -> stringResource(R.string.reader_pdf_viewer_page_zero_of_zero)
        nav.pageWindow == null -> stringResource(
            R.string.reader_pdf_viewer_page_of_pages_current,
            nav.currentPage1Based,
            nav.pageCount
        )
        else -> {
            val window = nav.pageWindow
            if (window.leftPage1Based == window.rightPage1Based) {
                // Single-page last spread row in two-page mode: keep referencing
                // reader_pdf_viewer_page_of_pages (verbatim identical to _current in both
                // locales; no resource diff and the accessibility expectations are unchanged).
                stringResource(
                    R.string.reader_pdf_viewer_page_of_pages,
                    window.leftPage1Based,
                    nav.pageCount
                )
            } else {
                stringResource(
                    R.string.reader_pdf_viewer_page_range_of_pages,
                    window.leftPage1Based,
                    window.rightPage1Based,
                    nav.pageCount
                )
            }
        }
    }

    val palette = resolvePdfReaderPalette(nightInvert)
    // The chip is an icon-less "125% · 重置" label; without an explicit action label TalkBack
    // reads only the percentage and never says that activating it resets the zoom.
    val strings = rememberAppStrings()
    val resetZoomLabel = strings.format(R.string.reader_pdf_viewer_reset_zoom_to_100)
    val pageNavigationDescription = stringResource(R.string.reader_pdf_viewer_page_navigation)
    val textColor = palette.textPrimary
    val mutedColor = palette.chromeSecondaryText
    val accentColor = palette.accent
    val onAccentColor = palette.onAccent

    Column(
        modifier = Modifier.fillMaxWidth(),
        horizontalAlignment = Alignment.CenterHorizontally
    ) {
        // Live folio preview above the permanent navigation controls.
        AnimatedVisibility(
            visible = isScrubbing,
            enter = fadeIn(),
            exit = fadeOut()
        ) {
            Surface(
                shape = RoundedCornerShape(GazetteMetrics.chipRadius),
                color = accentColor,
                contentColor = onAccentColor,
                modifier = Modifier.padding(bottom = 8.dp)
            ) {
                Text(
                    text = pageLabel,
                    style = GazetteType.count.copy(fontSize = 13.sp),
                    modifier = Modifier.padding(horizontal = GazetteMetrics.margin, vertical = 6.dp)
                )
            }
        }

        Surface(
            shape = RectangleShape,
            color = palette.glassSurface,
            modifier = Modifier.fillMaxWidth()
        ) {
            Column(
                modifier = Modifier.navigationBarsPadding().padding(horizontal = GazetteMetrics.margin)
            ) {
                HorizontalDivider(thickness = GazetteMetrics.sectionRule, color = readerRule(nightInvert))
                val canGoPrevious = nav.canGoPrevious
                val canGoNext = nav.canGoNext
                val previousPageLabel = if (isTwoPageSpread) {
                    stringResource(R.string.reader_pdf_viewer_previous_spread)
                } else {
                    stringResource(R.string.reader_pdf_viewer_previous_page)
                }
                val nextPageLabel = if (isTwoPageSpread) {
                    stringResource(R.string.reader_pdf_viewer_next_spread)
                } else {
                    stringResource(R.string.reader_pdf_viewer_next_page)
                }

                Row(
                    modifier = Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    // Turn-page buttons: the slider alone is not operable by switch access, and
                    // TalkBack cannot drag it precisely. Each page step therefore gets an
                    // explicit >=48dp control with its own spoken label and disabled state.
                    IconButton(
                        onClick = { nav.previousTargetPage?.let(onJumpToPage) },
                        enabled = canGoPrevious,
                        modifier = Modifier.size(PdfReaderAccessibility.MIN_TOUCH_TARGET_DP.dp)
                    ) {
                        Icon(
                            imageVector = Icons.AutoMirrored.Rounded.KeyboardArrowLeft,
                            contentDescription = previousPageLabel,
                            tint = if (canGoPrevious) textColor else mutedColor
                        )
                    }

                    // Measure the centre independently of the two 48dp navigation buttons.
                    // A long page range and zoom reset can wrap without displacing either action.
                    FlowRow(
                        modifier = Modifier.weight(1f),
                        horizontalArrangement = Arrangement.spacedBy(12.dp, Alignment.CenterHorizontally),
                        verticalArrangement = Arrangement.spacedBy(2.dp)
                    ) {
                        Text(
                            text = pageLabel,
                            style = GazetteType.count.copy(fontSize = 13.sp),
                            color = textColor,
                            textAlign = TextAlign.Center,
                            modifier = Modifier.align(Alignment.CenterVertically)
                        )
                        if (scale > ZOOM_ACTIVE_EPSILON) {
                            Surface(
                                shape = RoundedCornerShape(GazetteMetrics.chipRadius),
                                color = palette.capsuleTrack,
                                modifier = Modifier
                                    .clip(RoundedCornerShape(GazetteMetrics.chipRadius))
                                    .clickable(
                                        role = Role.Button,
                                        onClickLabel = resetZoomLabel,
                                        onClick = onResetZoom
                                    )
                                    .widthIn(min = GazetteMetrics.touch)
                                    .heightIn(min = GazetteMetrics.touch)
                            ) {
                                Box(
                                    modifier = Modifier.padding(horizontal = 8.dp),
                                    contentAlignment = Alignment.Center
                                ) {
                                    Text(
                                        text = strings.format(
                                            R.string.reader_pdf_viewer_zoom_percent_reset,
                                            (scale * 100).roundToInt()
                                        ),
                                        style = GazetteType.folio,
                                        color = accentColor,
                                        textAlign = TextAlign.Center
                                    )
                                }
                            }
                        } else {
                            val progressPct = if (pageCount <= 1) {
                                100
                            } else {
                                ((displayPageIndex.toFloat() / (pageCount - 1).toFloat()) * 100f)
                                    .roundToInt()
                                    .coerceIn(0, 100)
                            }
                            Text(
                                text = "$progressPct%",
                                style = GazetteType.count,
                                color = mutedColor,
                                modifier = Modifier.align(Alignment.CenterVertically)
                            )
                        }
                    }

                    IconButton(
                        onClick = { nav.nextTargetPage?.let(onJumpToPage) },
                        enabled = canGoNext,
                        modifier = Modifier.size(PdfReaderAccessibility.MIN_TOUCH_TARGET_DP.dp)
                    ) {
                        Icon(
                            imageVector = Icons.AutoMirrored.Rounded.KeyboardArrowRight,
                            contentDescription = nextPageLabel,
                            tint = if (canGoNext) textColor else mutedColor
                        )
                    }
                }

                if (pageCount > 1) {
                    // Material3's Slider is a 44dp-high control with its own merged progress
                    // semantics, so it cannot sit inside a 48dp merged wrapper without either
                    // losing progress semantics or exposing a second node. Keep the Slider for
                    // layout/pointer/keyboard input and expose one 48dp accessibility node on
                    // this outer box with page semantics, progress, custom actions, and
                    // SetProgress wired to the same scrub state.
                    val maxPageIndex = (pageCount - 1).coerceAtLeast(0)
                    val maxPageValue = maxPageIndex.toFloat()
                    val a11y = pdfScrubberAccessibilityModel(pageCount, isTwoPageSpread)
                    val maxProgressValue = a11y.maxProgress
                    val currentProgressValue = pdfScrubberAccessibilityCurrent(
                        scrubValue,
                        pageCount,
                        isTwoPageSpread
                    )
                    Box(
                        modifier = Modifier
                            .fillMaxWidth()
                            .height(PdfReaderAccessibility.MIN_TOUCH_TARGET_DP.dp)
                            .clearAndSetSemantics {
                                contentDescription = pageNavigationDescription
                                stateDescription = pageLabel
                                // Spread mode steps by spread row and single-page mode by page,
                                // with discrete steps so accessibility scroll actions advance one
                                // unit instead of a fraction that rounds back to the same page.
                                progressBarRangeInfo = ProgressBarRangeInfo(
                                    current = currentProgressValue,
                                    range = 0f..maxProgressValue,
                                    steps = a11y.steps
                                )
                                setProgress { rawTarget ->
                                    val target = resolvePdfScrubberSetProgressTarget(
                                        rawTarget = rawTarget,
                                        currentPageIndex = currentPageIndex,
                                        pageCount = pageCount,
                                        isTwoPageSpread = isTwoPageSpread
                                    )
                                    if (target == null) {
                                        false
                                    } else {
                                        isScrubbing = false
                                        onJumpToPage(target)
                                        true
                                    }
                                }
                                customActions = listOf(
                                    CustomAccessibilityAction(previousPageLabel) {
                                        val target = nav.previousTargetPage
                                        if (target != null) {
                                            onJumpToPage(target)
                                            true
                                        } else {
                                            false
                                        }
                                    },
                                    CustomAccessibilityAction(nextPageLabel) {
                                        val target = nav.nextTargetPage
                                        if (target != null) {
                                            onJumpToPage(target)
                                            true
                                        } else {
                                            false
                                        }
                                    }
                                )
                            }
                    ) {
                        val interactions = remember { MutableInteractionSource() }
                        val sliderColors = SliderDefaults.colors(
                            thumbColor = accentColor,
                            activeTrackColor = accentColor,
                            inactiveTrackColor = palette.sliderInactiveTrack
                        )
                        Slider(
                            value = scrubValue.coerceIn(0f, maxPageValue),
                            onValueChange = { raw ->
                                isScrubbing = true
                                scrubValue = raw
                            },
                            onValueChangeFinished = {
                                val targetPage = resolvePdfScrubberReleaseTarget(
                                    scrubValue = scrubValue,
                                    pageCount = pageCount,
                                    isTwoPageSpread = isTwoPageSpread
                                )
                                isScrubbing = false
                                onJumpToPage(targetPage)
                            },
                            valueRange = 0f..maxPageValue,
                            interactionSource = interactions,
                            colors = sliderColors,
                            thumb = {
                                // Explicit paper halo keeps both rails off the moving thumb.
                                SliderDefaults.Thumb(
                                    interactionSource = interactions,
                                    colors = sliderColors,
                                    modifier = Modifier
                                        .background(palette.glassSurface, RoundedCornerShape(4.dp))
                                        .padding(2.dp)
                                )
                            },
                            modifier = Modifier.fillMaxSize()
                        )
                    }
                }
            }
        }
    }
}

@Composable
private fun PdfLoadingOverlay(
    filename: String,
    nightInvert: Boolean
) {
    val palette = resolvePdfReaderPalette(nightInvert)
    val textColor = palette.loadingPrimaryText
    val mutedColor = palette.loadingSecondaryText
    val accentColor = palette.accent

    Box(
        modifier = Modifier.fillMaxSize(),
        contentAlignment = Alignment.Center
    ) {
        Column(
            horizontalAlignment = Alignment.CenterHorizontally,
            modifier = Modifier.padding(horizontal = 32.dp)
        ) {
            CircularProgressIndicator(
                color = accentColor,
                strokeWidth = 3.dp,
                modifier = Modifier.size(34.dp)
            )
            Spacer(modifier = Modifier.height(14.dp))
            Text(
                text = stringResource(R.string.reader_pdf_viewer_opening),
                style = GazetteType.section,
                color = textColor
            )
            if (filename.isNotBlank()) {
                Spacer(modifier = Modifier.height(4.dp))
                Text(
                    text = filename,
                    style = GazetteType.metadata,
                    color = mutedColor,
                    maxLines = 2,
                    overflow = TextOverflow.Ellipsis,
                    textAlign = TextAlign.Center
                )
            }
        }
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
internal fun PdfErrorOverlay(
    presentation: PdfErrorPresentation,
    nightInvert: Boolean,
    onRetryOpen: () -> Unit,
    onRedownload: () -> Unit,
    onOpenExternal: () -> Unit
) {
    val palette = resolvePdfReaderPalette(nightInvert)
    val cardBg = palette.errorCard
    val titleColor = palette.textPrimary
    val detailColor = palette.errorCardDetailText
    val accentColor = palette.accent
    val borderColor = palette.errorCardBorder
    val secondaryActions = secondaryErrorActions(presentation)

    Box(
        modifier = Modifier
            .fillMaxSize()
            .padding(24.dp),
        contentAlignment = Alignment.Center
    ) {
        Surface(
            shape = RectangleShape,
            color = cardBg,
            border = BorderStroke(1.dp, borderColor),
            modifier = Modifier.fillMaxWidth(0.92f)
        ) {
            Column(
                // 200% font text or a short split-screen window can make title + detail +
                // recovery buttons taller than the viewport; scroll keeps every action reachable
                // instead of clipping the card's bottom.
                modifier = Modifier
                    .verticalScroll(rememberScrollState())
                    .padding(horizontal = 24.dp, vertical = 26.dp),
                horizontalAlignment = Alignment.CenterHorizontally
            ) {
                Icon(
                    imageVector = Icons.Rounded.ErrorOutline,
                    contentDescription = null,
                    tint = palette.menuErrorText,
                    modifier = Modifier.size(40.dp)
                )
                Spacer(modifier = Modifier.height(12.dp))
                Text(
                    text = presentation.title,
                    style = GazetteType.confirmTitle,
                    color = titleColor,
                    textAlign = TextAlign.Center
                )
                Spacer(modifier = Modifier.height(8.dp))
                Text(
                    text = presentation.detail,
                    style = MaterialTheme.typography.bodySmall,
                    color = detailColor,
                    textAlign = TextAlign.Center,
                    lineHeight = 19.sp
                )
                Spacer(modifier = Modifier.height(20.dp))

                // Vertical hierarchy: one primary action, the remaining recovery paths as text
                // buttons. This keeps three actions usable at any pane width / font scale.
                Column(
                    horizontalAlignment = Alignment.CenterHorizontally,
                    verticalArrangement = Arrangement.spacedBy(6.dp)
                ) {
                    when (presentation.primaryAction) {
                        PdfErrorPrimaryAction.REDOWNLOAD -> Button(
                            onClick = onRedownload,
                            shape = RoundedCornerShape(1.dp),
                            modifier = Modifier.heightIn(min = GazetteMetrics.touch),
                            colors = ButtonDefaults.buttonColors(
                                containerColor = palette.textPrimary,
                                contentColor = palette.glassSurface
                            )
                        ) {
                            Icon(
                                imageVector = Icons.Rounded.Download,
                                contentDescription = null,
                                modifier = Modifier.size(16.dp)
                            )
                            Spacer(modifier = Modifier.width(6.dp))
                            Text(stringResource(R.string.reader_pdf_viewer_error_redownload))
                        }

                        PdfErrorPrimaryAction.RETRY_OPEN -> Button(
                            onClick = onRetryOpen,
                            shape = RoundedCornerShape(1.dp),
                            modifier = Modifier.heightIn(min = GazetteMetrics.touch),
                            colors = ButtonDefaults.buttonColors(
                                containerColor = palette.textPrimary,
                                contentColor = palette.glassSurface
                            )
                        ) {
                            Icon(
                                imageVector = Icons.Rounded.Refresh,
                                contentDescription = null,
                                modifier = Modifier.size(16.dp)
                            )
                            Spacer(modifier = Modifier.width(6.dp))
                            Text(stringResource(R.string.reader_pdf_viewer_error_retry_open))
                        }

                        PdfErrorPrimaryAction.OPEN_EXTERNAL -> Button(
                            onClick = onOpenExternal,
                            shape = RoundedCornerShape(1.dp),
                            modifier = Modifier.heightIn(min = GazetteMetrics.touch),
                            colors = ButtonDefaults.buttonColors(
                                containerColor = palette.textPrimary,
                                contentColor = palette.glassSurface
                            )
                        ) {
                            Icon(
                                imageVector = Icons.AutoMirrored.Rounded.OpenInNew,
                                contentDescription = null,
                                modifier = Modifier.size(16.dp)
                            )
                            Spacer(modifier = Modifier.width(6.dp))
                            Text(stringResource(R.string.reader_pdf_viewer_error_open_external))
                        }
                    }

                    // A flow row, not a row: a Row measures the second button with only the width
                    // the first one left, so at large text on a narrow phone "Open externally" was
                    // squeezed until its label wrapped and "外部打开" broke mid-phrase. FlowRow
                    // measures every action with the full card width and moves the ones that do not
                    // fit to the next line; at Chinese 1x widths both still share one line.
                    if (secondaryActions.isNotEmpty()) {
                        FlowRow(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.spacedBy(4.dp, Alignment.CenterHorizontally),
                            verticalArrangement = Arrangement.spacedBy(2.dp)
                        ) {
                            secondaryActions.forEach { action ->
                                when (action) {
                                    PdfErrorSecondaryAction.RETRY_OPEN -> TextButton(
                                        modifier = Modifier.heightIn(min = GazetteMetrics.touch),
                                        shape = RoundedCornerShape(1.dp),
                                        onClick = onRetryOpen
                                    ) {
                                        Text(
                                            stringResource(action.labelRes),
                                            color = titleColor
                                        )
                                    }

                                    PdfErrorSecondaryAction.REDOWNLOAD -> TextButton(
                                        modifier = Modifier.heightIn(min = GazetteMetrics.touch),
                                        shape = RoundedCornerShape(1.dp),
                                        onClick = onRedownload
                                    ) {
                                        Text(
                                            stringResource(action.labelRes),
                                            color = accentColor
                                        )
                                    }

                                    PdfErrorSecondaryAction.OPEN_EXTERNAL -> TextButton(
                                        modifier = Modifier.heightIn(min = GazetteMetrics.touch),
                                        shape = RoundedCornerShape(1.dp),
                                        onClick = onOpenExternal
                                    ) {
                                        Text(
                                            stringResource(action.labelRes),
                                            color = titleColor
                                        )
                                    }
                                }
                            }
                        }
                    }
                }
            }
        }
    }
}

/**
 * Built-in safe read-only split-screen study panel displaying Zotero book-grade HTML notes
 * via [NoteWebView] (zero JavaScript, zero external network subresources) and PDF annotations.
 */
@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun DefaultSplitStudyNotesPane(
    notes: List<NoteSummaryRow>,
    annotations: List<AnnotationEntity>,
    attachmentKey: String,
    /** Restored by the host from [PdfSplitNoteSelections]; null means use the first note. */
    selectedNoteKey: String?,
    onSelectNote: (String) -> Unit,
    siblingPdfAttachments: List<AttachmentEntity>,
    nightInvert: Boolean,
    onLoadNoteContent: suspend (noteKey: String) -> NoteEntity?,
    onJumpToPageIndex: (Int) -> Unit,
    onOpenAnnotationAttachment: (AttachmentEntity, Int) -> Unit,
    onOpenExternalUrl: (String) -> Unit,
    onCloseSplit: () -> Unit
) {
    val activeNotes = remember(notes) { notes.distinctBy { it.key } }
    val activeAnnotations = remember(annotations) { annotations.filter { !it.isDeleted } }

    val latestLoadNoteContent = rememberUpdatedState(onLoadNoteContent)

    var selectedTab by rememberSaveable(activeNotes.isEmpty(), activeAnnotations.isEmpty()) {
        mutableIntStateOf(if (activeNotes.isEmpty() && activeAnnotations.isNotEmpty()) 1 else 0)
    }
    // The host owns the selection so it survives this pane leaving composition (fold / width
    // change) and notes-list re-emissions; a stale key falls back to the first available note.
    val selectedNote = remember(activeNotes, selectedNoteKey) {
        activeNotes.firstOrNull { it.key == selectedNoteKey } ?: activeNotes.firstOrNull()
    }
    // One fresh controller per attachment / selected note (and per note revision): switching the
    // attachment, picking another note or receiving an updated note drops the old body instead of
    // keeping a previous note's HTML alive. The controller itself reads only on explicit expand.
    val bodySession = remember {
        PdfSplitNoteBodySession<NoteEntity> { _, _, _ ->
            PdfSplitNoteBodyController<NoteEntity> { key -> latestLoadNoteContent.value(key) }
        }
    }
    val bodyController = bodySession.controllerFor(
        attachmentKey = attachmentKey,
        selectedNoteKey = selectedNote?.key,
        dateModified = selectedNote?.dateModified
    )
    val bodyState by bodyController.state.collectAsState()
    val paneScope = rememberCoroutineScope()

    // Selecting a different summary drops the old body but never reads the new one; only the
    // explicit expand action below calls onLoadNoteContent.
    LaunchedEffect(bodyController, selectedNote?.key) {
        val key = selectedNote?.key
        when {
            key == null -> bodyController.reset()
            bodyController.state.value.noteKey != key -> bodyController.select(key)
        }
    }
    // Leaving the split pane (or the reader) must release the only loaded note body.
    DisposableEffect(bodySession) {
        onDispose { bodySession.dispose() }
    }

    val palette = resolvePdfReaderPalette(nightInvert)
    val titleColor = palette.textPrimary
    val bodyColor = palette.splitPaneBodyText
    val mutedColor = palette.splitPaneSecondaryText
    val accentColor = palette.accent
    val cardBg = palette.splitPaneCard
    val borderColor = palette.border

    Column(
        modifier = Modifier
            .fillMaxSize()
            .statusBarsPadding()
            .navigationBarsPadding()
    ) {
        val bodyForSelected = bodyState.body.takeIf { selectedNote != null && bodyState.noteKey == selectedNote.key }
        // Keep the note selector reachable without measuring the body (or WebView) unbounded.
        GazetteHeader {
            // Panel header
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(start = 16.dp, end = 8.dp, top = 10.dp, bottom = 8.dp),
                verticalAlignment = Alignment.CenterVertically
            ) {
                Icon(
                    imageVector = Icons.Rounded.Description,
                    contentDescription = null,
                    tint = accentColor,
                    modifier = Modifier.size(18.dp)
                )
                Spacer(modifier = Modifier.width(8.dp))
                Text(
                    text = stringResource(R.string.reader_pdf_viewer_split_title),
                    style = GazetteType.section,
                    color = titleColor,
                    modifier = Modifier.weight(1f)
                )
                IconButton(onClick = onCloseSplit) {
                    Icon(
                        imageVector = Icons.Rounded.Close,
                        contentDescription = stringResource(R.string.reader_pdf_viewer_split_close),
                        tint = mutedColor,
                        modifier = Modifier.size(18.dp)
                    )
                }
            }

            // Keep both actions reachable when a translated label grows beyond half the pane.
            FlowRow(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = GazetteMetrics.margin, vertical = 4.dp),
                horizontalArrangement = Arrangement.spacedBy(8.dp),
                verticalArrangement = Arrangement.spacedBy(4.dp)
            ) {
                SplitPaneTabChip(
                    label = stringResource(
                        R.string.reader_pdf_viewer_notes_tab_with_count,
                        activeNotes.size
                    ),
                    selected = selectedTab == 0,
                    nightInvert = nightInvert,
                    accentColor = accentColor,
                    onClick = { selectedTab = 0 }
                )
                SplitPaneTabChip(
                    label = stringResource(
                        R.string.reader_pdf_viewer_annotations_tab_with_count,
                        activeAnnotations.size
                    ),
                    selected = selectedTab == 1,
                    nightInvert = nightInvert,
                    accentColor = accentColor,
                    onClick = { selectedTab = 1 }
                )
            }

            HorizontalDivider(
                thickness = GazetteMetrics.sectionRule,
                color = readerRule(nightInvert),
                modifier = Modifier.padding(top = 8.dp)
            )

            if (selectedTab == 0 && selectedNote != null) {
                val note = selectedNote
                if (activeNotes.size > 1) {
                    LazyRow(
                        contentPadding = PaddingValues(horizontal = 14.dp, vertical = 8.dp),
                        horizontalArrangement = Arrangement.spacedBy(6.dp),
                        modifier = Modifier.fillMaxWidth()
                    ) {
                        items(activeNotes.size, key = { idx -> activeNotes[idx].key }) { idx ->
                            val itemNote = activeNotes[idx]
                            val fallbackChipTitle = stringResource(
                                R.string.reader_pdf_viewer_note_chip_fallback,
                                idx + 1
                            )
                            val chipTitle = remember(
                                itemNote.key,
                                itemNote.title,
                                itemNote.dateModified,
                                fallbackChipTitle
                            ) {
                                itemNote.title.trim().ifBlank {
                                    itemNote.previewText.take(240).lineSequence()
                                        .firstOrNull { it.isNotBlank() }?.trim()?.take(18)
                                        ?: fallbackChipTitle
                                }
                            }
                            SplitPaneTabChip(
                                label = chipTitle,
                                selected = itemNote.key == note.key,
                                nightInvert = nightInvert,
                                accentColor = accentColor,
                                onClick = {
                                    onSelectNote(itemNote.key)
                                    // Drop the previous body immediately; no read happens here.
                                    bodyController.select(itemNote.key)
                                }
                            )
                        }
                    }
                    HorizontalDivider(thickness = GazetteMetrics.hairline, color = borderColor)
                }

                // Compact note meta strip (title + last modified) above the on-demand body.
                val noteTitle = remember(note.key, note.title, note.previewText) {
                    note.title.trim().ifBlank {
                        note.previewText.take(240).lineSequence()
                            .firstOrNull { it.isNotBlank() }?.trim()?.take(60) ?: ""
                    }
                }
                if (noteTitle.isNotBlank() || note.dateModified.isNotBlank() || bodyForSelected != null) {
                    FlowRow(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(start = 16.dp, end = 8.dp, top = 8.dp, bottom = 8.dp),
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                        verticalArrangement = Arrangement.spacedBy(4.dp)
                    ) {
                        if (noteTitle.isNotBlank()) {
                            Text(
                                text = noteTitle,
                                style = GazetteType.paperTitle,
                                color = titleColor,
                                maxLines = 2,
                                overflow = TextOverflow.Ellipsis,
                                modifier = Modifier.fillMaxWidth()
                            )
                        }
                        if (note.dateModified.isNotBlank()) {
                            Text(
                                text = UiCopy.dateLabel(
                                    note.dateModified,
                                    strings = rememberAppStrings()
                                ),
                                style = GazetteType.folio,
                                color = mutedColor,
                                modifier = Modifier.align(Alignment.CenterVertically)
                            )
                        }
                        if (bodyForSelected != null) {
                            TextButton(
                                onClick = { bodyController.collapse() },
                                shape = RoundedCornerShape(1.dp),
                                modifier = Modifier.heightIn(min = GazetteMetrics.touch)
                            ) {
                                Text(
                                    text = stringResource(R.string.reader_pdf_viewer_collapse_body),
                                    style = MaterialTheme.typography.labelSmall,
                                    color = accentColor
                                )
                            }
                        }
                    }
                    HorizontalDivider(thickness = GazetteMetrics.hairline, color = borderColor)
                }
            }
        }

        if (selectedTab == 0) {
            if (activeNotes.isEmpty()) {
                SplitPaneEmptyState(
                    title = stringResource(R.string.reader_pdf_viewer_notes_empty_title),
                    subtitle = stringResource(R.string.reader_pdf_viewer_notes_empty_subtitle),
                    mutedColor = mutedColor
                )
            } else if (selectedNote == null) {
                SplitPaneEmptyState(
                    title = stringResource(R.string.reader_pdf_viewer_notes_missing_title),
                    subtitle = stringResource(R.string.reader_pdf_viewer_notes_missing_subtitle),
                    mutedColor = mutedColor
                )
            } else {
                val note = selectedNote
                val isLoadingSelected = bodyState.isLoading && bodyState.noteKey == note.key
                val failedSelected = bodyState.loadFailed && bodyState.noteKey == note.key
                val previewSnippet = remember(note.key, note.previewText) {
                    note.previewText.take(480).trim()
                        .lineSequence()
                        .filter { it.isNotBlank() }
                        .joinToString(" ")
                }

                when {
                    bodyForSelected != null -> {
                        NoteWebView(
                            htmlContent = resolveSafeNoteHtml(bodyForSelected.htmlContent, bodyForSelected.plainText),
                            noteKey = note.key,
                            onOpenExternalUrl = onOpenExternalUrl,
                            isCompactPreview = false,
                            usePaperBackground = true,
                            darkThemeOverride = nightInvert,
                            modifier = Modifier
                                .weight(1f)
                                .fillMaxWidth()
                        )
                    }
                    isLoadingSelected -> {
                        Column(
                            modifier = Modifier
                                .weight(1f)
                                .fillMaxWidth()
                                .verticalScroll(rememberScrollState())
                                .padding(16.dp),
                            horizontalAlignment = Alignment.CenterHorizontally,
                            verticalArrangement = Arrangement.Center
                        ) {
                            CircularProgressIndicator(
                                modifier = Modifier.size(22.dp),
                                color = accentColor,
                                strokeWidth = 2.dp
                            )
                            Spacer(modifier = Modifier.height(10.dp))
                            Text(
                                text = stringResource(R.string.reader_pdf_viewer_note_loading),
                                style = MaterialTheme.typography.bodySmall,
                                color = mutedColor
                            )
                        }
                    }
                    failedSelected -> {
                        Column(
                            modifier = Modifier
                                .weight(1f)
                                .fillMaxWidth()
                                .verticalScroll(rememberScrollState())
                                .padding(16.dp),
                            horizontalAlignment = Alignment.CenterHorizontally,
                            verticalArrangement = Arrangement.Center
                        ) {
                            Text(
                                text = stringResource(R.string.reader_pdf_viewer_note_load_failed),
                                style = MaterialTheme.typography.bodySmall,
                                color = palette.menuErrorText,
                                textAlign = TextAlign.Center
                            )
                            Spacer(modifier = Modifier.height(8.dp))
                            TextButton(
                                modifier = Modifier.heightIn(min = GazetteMetrics.touch),
                                shape = RoundedCornerShape(1.dp),
                                onClick = { paneScope.launch { bodyController.expand(note.key) } }
                            ) {
                                Text(
                                    stringResource(R.string.reader_pdf_viewer_note_retry),
                                    color = accentColor
                                )
                            }
                        }
                    }
                    else -> {
                        // Summary-only state: title/date/preview above, 0 body reads.
                        val previewScroll = key(attachmentKey, note.key, note.dateModified) { rememberScrollState() }
                        Column(
                            modifier = Modifier
                                .weight(1f)
                                .fillMaxWidth()
                                .verticalScroll(previewScroll)
                                .padding(horizontal = GazetteMetrics.margin, vertical = 14.dp),
                            verticalArrangement = Arrangement.spacedBy(12.dp)
                        ) {
                            if (previewSnippet.isNotEmpty()) {
                                Text(
                                    text = previewSnippet,
                                    style = MaterialTheme.typography.bodySmall.copy(lineHeight = 20.sp),
                                    color = bodyColor,
                                    maxLines = 8,
                                    overflow = TextOverflow.Ellipsis
                                )
                            }
                            Button(
                                onClick = { paneScope.launch { bodyController.expand(note.key) } },
                                modifier = Modifier.heightIn(min = GazetteMetrics.touch),
                                shape = RoundedCornerShape(1.dp),
                                colors = ButtonDefaults.buttonColors(
                                    containerColor = palette.textPrimary,
                                    contentColor = palette.glassSurface
                                )
                            ) {
                                Text(stringResource(R.string.reader_pdf_viewer_expand_body))
                            }
                            Text(
                                text = stringResource(R.string.reader_pdf_viewer_body_lazy_note),
                                style = MaterialTheme.typography.labelSmall,
                                color = mutedColor
                            )
                        }
                    }
                }
            }
        } else {
            if (activeAnnotations.isEmpty()) {
                SplitPaneEmptyState(
                    title = stringResource(R.string.reader_pdf_viewer_annotations_empty_title),
                    subtitle = stringResource(R.string.reader_pdf_viewer_annotations_empty_subtitle),
                    mutedColor = mutedColor
                )
            } else {
                LazyColumn(
                    contentPadding = PaddingValues(GazetteMetrics.margin),
                    verticalArrangement = Arrangement.spacedBy(10.dp),
                    modifier = Modifier.fillMaxSize()
                ) {
                    items(activeAnnotations, key = { it.key }) { annotation ->
                        val highlightColor = remember(annotation.color, palette) {
                            parseAnnotationColor(annotation.color, palette.annotationHighlightFallback)
                        }
                        val targetPageIndex = remember(annotation.sortIndex, annotation.pageLabel) {
                            resolveAnnotationPageIndex(annotation.sortIndex, annotation.pageLabel)
                        }
                        // The card jumps to its own PDF: same document -> jump, sibling PDF ->
                        // switch first and open the annotation's exact page, missing parent ->
                        // explain. Never hand this page number to the current renderer as a guess.
                        val jumpTarget = remember(
                            annotation.parentAttachmentKey,
                            targetPageIndex,
                            attachmentKey,
                            siblingPdfAttachments
                        ) {
                            resolveAnnotationJumpTarget(
                                parentAttachmentKey = annotation.parentAttachmentKey,
                                pageIndex = targetPageIndex,
                                currentAttachmentKey = attachmentKey,
                                candidates = siblingPdfAttachments
                            )
                        }
                        val ownerAttachment = remember(annotation.parentAttachmentKey, siblingPdfAttachments) {
                            siblingPdfAttachments.firstOrNull {
                                it.key == annotation.parentAttachmentKey && !it.isDeleted && it.isPdf()
                            }
                        }
                        val ownerLabel = ownerAttachment?.filename?.takeIf { it.isNotBlank() }
                        val showOwnerLabel = ownerLabel != null &&
                            (jumpTarget is AnnotationJumpTarget.OtherAttachment ||
                                siblingPdfAttachments.count { !it.isDeleted && it.isPdf() } > 1)
                        val hasJumpableTarget = jumpTarget !is AnnotationJumpTarget.Unavailable
                        val tapAction = remember(jumpTarget, siblingPdfAttachments) {
                            annotationTapAction(jumpTarget, siblingPdfAttachments)
                        }
                        val parentUnavailable = targetPageIndex != null &&
                            annotation.parentAttachmentKey.isNotBlank() &&
                            ownerAttachment == null
                        Surface(
                            shape = RectangleShape,
                            color = cardBg,
                            border = BorderStroke(1.dp, borderColor),
                            modifier = Modifier
                                .fillMaxWidth()
                                .heightIn(min = GazetteMetrics.touch)
                                .clickable(enabled = hasJumpableTarget) {
                                    when (val action = tapAction) {
                                        is AnnotationTapAction.JumpToPage ->
                                            onJumpToPageIndex(action.pageIndex)
                                        is AnnotationTapAction.OpenOtherAttachment ->
                                            onOpenAnnotationAttachment(action.attachment, action.pageIndex)
                                        AnnotationTapAction.Ignore -> Unit
                                    }
                                }
                        ) {
                            Column(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .drawWithContent {
                                        drawContent()
                                        val barWidthPx = 3.5.dp.toPx()
                                        drawRect(
                                            color = highlightColor,
                                            topLeft = Offset.Zero,
                                            size = Size(barWidthPx, size.height)
                                        )
                                    }
                                    .padding(start = 15.5.dp, end = 12.dp, top = 12.dp, bottom = 12.dp)
                            ) {
                                FlowRow(
                                    modifier = Modifier.fillMaxWidth(),
                                    horizontalArrangement = Arrangement.SpaceBetween,
                                    verticalArrangement = Arrangement.spacedBy(4.dp)
                                ) {
                                    Row(verticalAlignment = Alignment.CenterVertically) {
                                        Icon(
                                            imageVector = Icons.Rounded.FormatQuote,
                                            contentDescription = null,
                                            // The rail preserves the author's original tint. Use ink for the glyph.
                                            tint = mutedColor,
                                            modifier = Modifier.size(14.dp)
                                        )
                                        Spacer(modifier = Modifier.width(4.dp))
                                        Text(
                                            text = formatAnnotationTypeLabel(
                                                annotation.type,
                                                rememberAppStrings()
                                            ),
                                            fontSize = 11.sp,
                                            fontWeight = FontWeight.Medium,
                                            color = mutedColor
                                        )
                                    }
                                    val pageText = when {
                                        annotation.pageLabel.isNotBlank() -> "p. ${annotation.pageLabel}"
                                        targetPageIndex != null -> stringResource(
                                            R.string.reader_pdf_viewer_annotation_page,
                                            targetPageIndex + 1
                                        )
                                        else -> ""
                                    }
                                    if (pageText.isNotEmpty()) {
                                        Text(
                                            text = pageText,
                                            style = GazetteType.folio,
                                            color = if (hasJumpableTarget) accentColor else mutedColor
                                        )
                                    }
                                }

                                if (parentUnavailable) {
                                    Spacer(modifier = Modifier.height(4.dp))
                                    Text(
                                        text = stringResource(R.string.reader_pdf_viewer_annotation_pdf_unavailable),
                                        style = MaterialTheme.typography.labelSmall,
                                        color = palette.menuErrorText
                                    )
                                } else if (showOwnerLabel) {
                                    Spacer(modifier = Modifier.height(4.dp))
                                    Text(
                                        text = stringResource(
                                            R.string.reader_pdf_viewer_annotation_owner,
                                            ownerLabel
                                        ),
                                        style = MaterialTheme.typography.labelSmall,
                                        color = mutedColor,
                                        maxLines = 1,
                                        overflow = TextOverflow.Ellipsis
                                    )
                                }

                                if (annotation.text.isNotBlank()) {
                                    Spacer(modifier = Modifier.height(6.dp))
                                    SelectionContainer {
                                        Text(
                                            text = annotation.text.trim(),
                                            style = MaterialTheme.typography.bodySmall.copy(
                                                lineHeight = 19.sp
                                            ),
                                            color = bodyColor
                                        )
                                    }
                                }
                                if (annotation.comment.isNotBlank()) {
                                    Spacer(modifier = Modifier.height(6.dp))
                                    SelectionContainer {
                                        Text(
                                            text = annotation.comment.trim(),
                                            style = MaterialTheme.typography.bodySmall.copy(
                                                fontWeight = FontWeight.Medium,
                                                lineHeight = 19.sp
                                            ),
                                            color = titleColor
                                        )
                                    }
                                }
                            }
                        }
                    }
                }
            }
        }
    }
}

@Composable
internal fun SplitPaneTabChip(
    label: String,
    selected: Boolean,
    nightInvert: Boolean,
    accentColor: Color,
    onClick: () -> Unit
) {
    val palette = resolvePdfReaderPalette(nightInvert)
    val bg = if (selected) palette.textPrimary else palette.splitTabInactiveBackground
    val fg = if (selected) palette.glassSurface else palette.splitTabInactiveForeground
    Surface(
        shape = RoundedCornerShape(GazetteMetrics.chipRadius),
        border = BorderStroke(1.dp, if (selected) accentColor else palette.border),
        color = bg,
        modifier = Modifier
            .heightIn(min = PdfReaderAccessibility.MIN_TOUCH_TARGET_DP.dp)
            .widthIn(min = PdfReaderAccessibility.MIN_TOUCH_TARGET_DP.dp)
            .clip(RoundedCornerShape(GazetteMetrics.chipRadius))
            // Notes/Annotations tabs and the note chips inside the split pane must announce which
            // tab or note is currently selected, and keep a >=48dp layout target.
            .selectable(selected = selected, role = Role.Tab, onClick = onClick)
    ) {
        Box(
            modifier = Modifier.padding(horizontal = 13.dp, vertical = 7.dp),
            contentAlignment = Alignment.Center
        ) {
            Text(
                text = label,
                fontSize = 12.sp,
                fontWeight = if (selected) FontWeight.SemiBold else FontWeight.Medium,
                color = fg,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis
            )
        }
    }
}

@Composable
private fun SplitPaneEmptyState(
    title: String,
    subtitle: String,
    mutedColor: Color
) {
    Box(
        modifier = Modifier
            .fillMaxSize()
            .verticalScroll(rememberScrollState())
            .padding(24.dp),
        contentAlignment = Alignment.Center
    ) {
        Column(horizontalAlignment = Alignment.CenterHorizontally) {
            Icon(
                imageVector = Icons.Rounded.Description,
                contentDescription = null,
                tint = mutedColor,
                modifier = Modifier.size(32.dp)
            )
            Spacer(modifier = Modifier.height(10.dp))
            Text(
                text = title,
                style = GazetteType.section,
                color = mutedColor,
                textAlign = TextAlign.Center
            )
            Spacer(modifier = Modifier.height(6.dp))
            Text(
                text = subtitle,
                style = MaterialTheme.typography.bodySmall,
                color = mutedColor,
                textAlign = TextAlign.Center,
                lineHeight = 18.sp
            )
        }
    }
}

/**
 * Backwards-compatible alias for [isBilingualPdf]; both rules must stay identical.
 */
internal fun isBilingualAttachment(attachment: AttachmentEntity): Boolean = isBilingualPdf(attachment)

/** Light/dark system-bar icon appearance while the PDF reader is visible and after it leaves. */
internal data class PdfSystemBarAppearance(
    val whileReaderVisible: Boolean,
    val afterReaderLeaves: Boolean
)

/**
 * The reader's night-invert surface owns the system-bar icons while it is open; closing it
 * restores the icon polarity of the active app theme rather than the system configuration.
 */
internal fun resolvePdfSystemBarAppearance(
    nightInvert: Boolean,
    darkTheme: Boolean
): PdfSystemBarAppearance = PdfSystemBarAppearance(
    whileReaderVisible = !nightInvert,
    afterReaderLeaves = !darkTheme
)

/**
 * Keeps system status/navigation bar icons legible against the PDF reader's nightInvert surface,
 * and restores the app theme's appearance cleanly when closing the reader.
 */
@Composable
internal fun PdfSystemBarAppearanceEffect(nightInvert: Boolean) {
    val view = LocalView.current
    val darkTheme = LocalDarkTheme.current
    val appearance = resolvePdfSystemBarAppearance(nightInvert, darkTheme)
    DisposableEffect(view, nightInvert, darkTheme) {
        val controller = view.context.findActivityWindow()?.let {
            WindowCompat.getInsetsController(it, view)
        }
        controller?.isAppearanceLightStatusBars = appearance.whileReaderVisible
        controller?.isAppearanceLightNavigationBars = appearance.whileReaderVisible
        onDispose {
            controller?.isAppearanceLightStatusBars = appearance.afterReaderLeaves
            controller?.isAppearanceLightNavigationBars = appearance.afterReaderLeaves
        }
    }
}

private fun Context.findActivityWindow(): Window? {
    var current: Context? = this
    while (current is ContextWrapper) {
        if (current is Activity) return current.window
        current = current.baseContext
    }
    return (current as? Activity)?.window
}

private fun parseAnnotationColor(hex: String, fallback: Color): Color {
    return parseSafeHexColor(hex, fallback = fallback)
}

/**
 * Keeps the window on while [enabled]. Uses the view's own keep-screen-on flag (no permission,
 * no wakelock) and restores whatever the flag was when the reader leaves the composition or the
 * switch is turned off.
 */
@Composable
private fun PdfKeepScreenOnEffect(enabled: Boolean) {
    val view = LocalView.current
    DisposableEffect(view, enabled) {
        val previous = view.keepScreenOn
        if (enabled) {
            view.keepScreenOn = true
        }
        onDispose {
            if (enabled) {
                view.keepScreenOn = previous
            }
        }
    }
}

/**
 * The four paper swatches of the overflow menu. Each swatch is a radio target of at least 48dp
 * in both directions, shows the paper colour with a glyph in the tint's ink, and carries the
 * tint's name for TalkBack. The menu stays open so the page behind it previews every choice.
 */
@Composable
private fun PaperTintMenuSection(
    paperTint: PdfPaperTint,
    textColor: Color,
    outlineColor: Color,
    accentColor: Color,
    onSelect: (PdfPaperTint) -> Unit
) {
    Column(
        // Four 48dp targets, three 8dp gaps and two 12dp edges.
        modifier = Modifier.widthIn(min = 240.dp).padding(horizontal = 12.dp, vertical = 4.dp)
    ) {
        Text(
            text = stringResource(R.string.reader_pdf_viewer_paper_tint),
            style = GazetteType.paperTitle,
            color = textColor,
            modifier = Modifier.padding(start = 4.dp, bottom = 4.dp)
        )
        // The four swatches share the menu's width equally (the menu is at most 280dp wide), so
        // the row never overflows on a narrow pane or under a large font scale.
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .selectableGroup(),
            horizontalArrangement = Arrangement.spacedBy(8.dp)
        ) {
            PdfPaperTint.entries.forEach { tint ->
                val selected = tint == paperTint
                val tintName = stringResource(tint.labelRes)
                val ink = Color(tint.inkArgb)
                Column(
                    modifier = Modifier
                        .weight(1f)
                        .heightIn(min = PdfReaderAccessibility.MIN_TOUCH_TARGET_DP.dp + 16.dp)
                        .clip(RoundedCornerShape(GazetteMetrics.chipRadius))
                        .selectable(
                            selected = selected,
                            role = Role.RadioButton,
                            onClick = { onSelect(tint) }
                        )
                        .testTag("pdf_paper_tint_" + tint.name.lowercase())
                        .padding(vertical = 4.dp),
                    horizontalAlignment = Alignment.CenterHorizontally
                ) {
                    Surface(
                        shape = CircleShape,
                        color = Color(tint.pageSheetSurfaceArgb),
                        border = BorderStroke(
                            width = if (selected) 2.dp else 1.dp,
                            color = if (selected) accentColor else outlineColor
                        ),
                        modifier = Modifier.size(40.dp)
                    ) {
                        Box(contentAlignment = Alignment.Center) {
                            if (selected) {
                                Icon(
                                    imageVector = Icons.Rounded.Check,
                                    contentDescription = null,
                                    tint = ink,
                                    modifier = Modifier.size(18.dp)
                                )
                            } else {
                                Text(
                                    text = "Aa",
                                    style = MaterialTheme.typography.labelMedium,
                                    color = ink
                                )
                            }
                        }
                    }
                    Spacer(modifier = Modifier.height(4.dp))
                    Text(
                        text = tintName,
                        style = MaterialTheme.typography.labelSmall,
                        color = if (selected) accentColor else textColor,
                        textAlign = TextAlign.Center
                    )
                }
            }
        }
    }
}
