package io.github.lionelsy.zoteroreader.ui

import android.content.Context
import androidx.activity.compose.BackHandler
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.animation.Crossfade
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Close
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.DrawerValue
import androidx.compose.material3.Icon
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalDrawerSheet
import androidx.compose.material3.ModalNavigationDrawer
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Snackbar
import androidx.compose.material3.SnackbarHost
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.VerticalDivider
import androidx.compose.material3.rememberDrawerState
import androidx.compose.material3.windowsizeclass.WindowWidthSizeClass
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.saveable.rememberSaveableStateHolder
import androidx.compose.runtime.setValue
import androidx.compose.runtime.withFrameNanos
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.focus.focusTarget
import androidx.compose.ui.graphics.RectangleShape
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.isTraversalGroup
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.paneTitle
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import io.github.lionelsy.zoteroreader.R
import io.github.lionelsy.zoteroreader.data.db.ItemListRow
import io.github.lionelsy.zoteroreader.data.onedrive.DownloadWaitNotice
import io.github.lionelsy.zoteroreader.domain.AppStrings
import io.github.lionelsy.zoteroreader.domain.DownloadState
import io.github.lionelsy.zoteroreader.domain.PdfReaderUiCallbacks
import io.github.lionelsy.zoteroreader.sync.transfer.TransferQueueSnapshot
import io.github.lionelsy.zoteroreader.ui.detail.FullScreenNoteLoading
import io.github.lionelsy.zoteroreader.ui.detail.FullScreenNoteReader
import io.github.lionelsy.zoteroreader.ui.detail.ItemDetailPane
import io.github.lionelsy.zoteroreader.ui.list.ContinueReadingPolicy
import io.github.lionelsy.zoteroreader.ui.list.ItemListPane
import io.github.lionelsy.zoteroreader.ui.list.labelRes
import io.github.lionelsy.zoteroreader.ui.list.toDismissal
import io.github.lionelsy.zoteroreader.ui.list.toUiState
import io.github.lionelsy.zoteroreader.ui.pdf.PdfOverlayPalettePolicy
import io.github.lionelsy.zoteroreader.domain.translation.TranslationDownloadScope
import io.github.lionelsy.zoteroreader.domain.translation.TranslationFormatPreference
import io.github.lionelsy.zoteroreader.ui.reader.EmbeddedPdfReaderScreen
import io.github.lionelsy.zoteroreader.ui.settings.LocalFolderPickerResult
import io.github.lionelsy.zoteroreader.ui.settings.SettingsFocus
import io.github.lionelsy.zoteroreader.ui.settings.SettingsScreen
import io.github.lionelsy.zoteroreader.ui.settings.resolveLocalFolderPickerResult
import io.github.lionelsy.zoteroreader.ui.sidebar.LibrarySidebar
import io.github.lionelsy.zoteroreader.ui.transfer.BatchDownloadConfirmCard
import io.github.lionelsy.zoteroreader.ui.transfer.BatchDownloadConfirmState
import io.github.lionelsy.zoteroreader.ui.transfer.DockedBottomBarPolicy
import io.github.lionelsy.zoteroreader.ui.transfer.DockedBarSlot
import io.github.lionelsy.zoteroreader.ui.transfer.TransferQueueBar
import io.github.lionelsy.zoteroreader.ui.transfer.TransferQueueSheet
import io.github.lionelsy.zoteroreader.ui.transfer.canRetryFromQueueBar
import io.github.lionelsy.zoteroreader.ui.sidebar.UiCopy
import io.github.lionelsy.zoteroreader.ui.theme.LocalDarkTheme
import io.github.lionelsy.zoteroreader.domain.reading.PdfPaperTint
import io.github.lionelsy.zoteroreader.ui.theme.ZoteroStudyTheme
import io.github.lionelsy.zoteroreader.ui.theme.tabular
import kotlinx.coroutines.launch
import kotlin.math.roundToInt

/**
 * Width classes mirrored from `WindowWidthSizeClass` so the workspace policy below stays pure
 * Kotlin (no Compose/Android types) and can be exercised by a JVM unit test.
 */
internal enum class WorkspaceWidthClass { Compact, Medium, Expanded }

internal enum class WorkspaceMode { SinglePane, TwoPane, ThreePane }

/**
 * Resolved pane geometry for one composition.
 *
 * [detailWidthDp] is the width the detail column actually receives. It is the value the sidebar
 * decision is made from: a third inline column is only allowed when the detail keeps at least
 * [AdaptiveLayoutPolicy.MIN_THREE_PANE_DETAIL_WIDTH_DP].
 */
internal data class WorkspaceLayout(
    val mode: WorkspaceMode,
    /** Sidebar is the first inline column (three-pane workbench). */
    val inlineSidebar: Boolean,
    /** Sidebar, if opened, renders as a modal drawer instead of a column. */
    val sidebarAsDrawer: Boolean,
    val sidebarWidthDp: Int,
    val listWidthDp: Int,
    val detailWidthDp: Int,
    /** The list pane may offer the inline "expand sidebar" control. */
    val canExpandSidebarInline: Boolean
)

/**
 * Pure adaptive layout decisions for the list/detail workspace.
 *
 * The production bug this encodes: `WindowWidthSizeClass` flips to Expanded at 840dp, and the old
 * code always laid out sidebar(228) + list(316) + detail, leaving the detail only ~294dp — a
 * sudden ~184dp drop from the 839dp two-pane split (detail 478dp). Expanded must therefore be a
 * *candidate* for three panes, confirmed by the detail width that would remain, not assumed from
 * the size class alone.
 *
 * Compact keeps the single-pane list -> detail swap and Medium keeps the 48%-clamped list split.
 */
internal object AdaptiveLayoutPolicy {
    /** Material window size-class boundaries. */
    const val MEDIUM_MIN_WIDTH_DP = 600
    const val EXPANDED_MIN_WIDTH_DP = 840

    /** Hairline divider between two adjacent panes. */
    const val DIVIDER_WIDTH_DP = 1

    /** Existing three-pane column widths, kept so wide tablets look unchanged. */
    const val THREE_PANE_SIDEBAR_WIDTH_DP = 252
    const val THREE_PANE_LIST_WIDTH_DP = 348

    /** Two-pane list column: 48% of the window, clamped. Matches the Medium split exactly. */
    const val TWO_PANE_LIST_MIN_WIDTH_DP = 308
    const val TWO_PANE_LIST_MAX_WIDTH_DP = 360

    /**
     * Below this width the detail pane cannot show a comfortable reading measure (~360dp of
     * text), so a sidebar must not consume it. This is the floor that makes 840dp fall back to
     * the same two-pane geometry as 839dp.
     */
    const val MIN_THREE_PANE_DETAIL_WIDTH_DP = 400

    /**
     * Detail widths at or below this wrap the title row and the top action row instead of
     * squeezing them (Medium splits reach ~291dp on a 600dp window). [fontScale] stretches the
     * same budget: at 200% text the labels need roughly twice the width while icon buttons stay
     * fixed, so a 360dp phone and a 400dp three-pane detail must wrap too.
     */
    const val DETAIL_ROWS_WRAP_MAX_WIDTH_DP = 359

    fun twoPaneListWidth(availableWidthDp: Int): Int =
        (availableWidthDp * 0.48f).roundToInt()
            .coerceIn(TWO_PANE_LIST_MIN_WIDTH_DP, TWO_PANE_LIST_MAX_WIDTH_DP)

    fun threePaneDetailWidth(availableWidthDp: Int): Int =
        availableWidthDp -
            THREE_PANE_SIDEBAR_WIDTH_DP -
            THREE_PANE_LIST_WIDTH_DP -
            2 * DIVIDER_WIDTH_DP

    fun detailRowsMustWrap(detailWidthDp: Int, fontScale: Float = 1f): Boolean {
        val textScale = fontScale.coerceAtLeast(1f)
        return detailWidthDp <= DETAIL_ROWS_WRAP_MAX_WIDTH_DP * textScale
    }

    fun singlePane(availableWidthDp: Int = 0): WorkspaceLayout = WorkspaceLayout(
        mode = WorkspaceMode.SinglePane,
        inlineSidebar = false,
        sidebarAsDrawer = true,
        sidebarWidthDp = 0,
        listWidthDp = 0,
        detailWidthDp = availableWidthDp.coerceAtLeast(0),
        canExpandSidebarInline = false
    )

    fun resolve(
        availableWidthDp: Int,
        widthClass: WorkspaceWidthClass,
        sidebarRequested: Boolean
    ): WorkspaceLayout {
        val width = availableWidthDp.coerceAtLeast(0)
        // The size class describes the window, not the safe content area: a landscape cutout and
        // a side navigation bar can leave a Medium/Expanded window below the 600dp floor. Two
        // panes there would squeeze the detail, so fall back to the single-pane layout.
        if (width < MEDIUM_MIN_WIDTH_DP) return singlePane(width)
        return when (widthClass) {
            WorkspaceWidthClass.Compact -> singlePane(width)

            WorkspaceWidthClass.Medium -> {
                val listWidth = twoPaneListWidth(width)
                WorkspaceLayout(
                    mode = WorkspaceMode.TwoPane,
                    inlineSidebar = false,
                    sidebarAsDrawer = true,
                    sidebarWidthDp = 0,
                    listWidthDp = listWidth,
                    detailWidthDp = width - listWidth - DIVIDER_WIDTH_DP,
                    canExpandSidebarInline = false
                )
            }

            WorkspaceWidthClass.Expanded -> {
                val threePaneDetail = threePaneDetailWidth(width)
                val threePaneFits = threePaneDetail >= MIN_THREE_PANE_DETAIL_WIDTH_DP
                if (sidebarRequested && threePaneFits) {
                    WorkspaceLayout(
                        mode = WorkspaceMode.ThreePane,
                        inlineSidebar = true,
                        sidebarAsDrawer = false,
                        sidebarWidthDp = THREE_PANE_SIDEBAR_WIDTH_DP,
                        listWidthDp = THREE_PANE_LIST_WIDTH_DP,
                        detailWidthDp = threePaneDetail,
                        canExpandSidebarInline = true
                    )
                } else {
                    // Same split as Medium, so crossing 840dp no longer moves the detail.
                    // The sidebar stays reachable as an overlay drawer; the inline expand
                    // control is only offered when a third column actually fits.
                    val listWidth = twoPaneListWidth(width)
                    WorkspaceLayout(
                        mode = WorkspaceMode.TwoPane,
                        inlineSidebar = false,
                        sidebarAsDrawer = true,
                        sidebarWidthDp = 0,
                        listWidthDp = listWidth,
                        detailWidthDp = width - listWidth - DIVIDER_WIDTH_DP,
                        canExpandSidebarInline = threePaneFits
                    )
                }
            }
        }
    }
}

/**
 * Keeps a navigation drawer from covering almost the whole compact phone screen. Material's
 * guidance leaves a scrim strip for "tap outside to close"; a fixed 284dp drawer on a 320dp
 * phone left only 36dp, which is both hard to hit and visually reads as a full-screen page.
 */
internal fun drawerWidthDp(windowWidthDp: Int): Int =
    minOf(284, (windowWidthDp - 56).coerceAtLeast(0))


/** The two full-screen reader overlays hosted by [MainScreen]. */
internal enum class ReaderOverlayKind { Note, Pdf }

/** The pane that contained the control which opened a reader overlay. */
internal enum class ReaderTriggerSurface { ListPane, DetailPane }

/**
 * The exact row/card that opened a reader, so closing the reader can return input focus to it
 * instead of to the pane container (whose `focusTarget()` is not focusable).
 */
internal data class ReaderReturnTarget(val surface: ReaderTriggerSurface, val key: String)

/**
 * Focus and accessibility policy for the full-screen note/PDF readers.
 *
 * Both readers are composed as siblings *above* the still-composed workspace, so without an
 * explicit boundary TalkBack keeps walking into the list/search field underneath and the search
 * field keeps ownership of input focus (the keyboard can reopen behind the reader). The policy is
 * pure Kotlin so a JVM test can pin the precedence and labels; the Compose wiring in [MainScreen]
 * applies it with `clearFocus`, `clearAndSetSemantics` and `isTraversalGroup`.
 */
internal object ReaderOverlayFocusPolicy {
    /**
     * The reader that owns accessibility traversal right now. The PDF reader is drawn after the
     * note reader, so it wins if both states are ever non-null (e.g. a PDF opened over a note).
     */
    fun topOverlay(noteOpen: Boolean, pdfOpen: Boolean): ReaderOverlayKind? = when {
        pdfOpen -> ReaderOverlayKind.Pdf
        noteOpen -> ReaderOverlayKind.Note
        else -> null
    }

    /** True while a reader overlay must remove the workspace from the accessibility tree. */
    fun hidesWorkspaceFromAccessibility(noteOpen: Boolean, pdfOpen: Boolean): Boolean =
        topOverlay(noteOpen, pdfOpen) != null

    /** TalkBack announcement for the traversal group that wraps the top-most reader. */
    fun paneTitle(kind: ReaderOverlayKind, strings: AppStrings): String = when (kind) {
        ReaderOverlayKind.Note -> strings[R.string.viewmodel_reader_pane_title_note]
        ReaderOverlayKind.Pdf -> strings[R.string.viewmodel_reader_pane_title_pdf]
    }

    /**
     * Maps the opening callback to the pane that owns the trigger. `true` means the row lived in
     * the list pane (the All-Notes list opens notes directly); every other entry is a detail-pane
     * card/action.
     */
    fun triggerSurface(openedFromList: Boolean): ReaderTriggerSurface =
        if (openedFromList) ReaderTriggerSurface.ListPane else ReaderTriggerSurface.DetailPane
}

/** What a reader open/close transition asks the host to do with focus. */
internal sealed interface ReaderFocusAction {
    /** Drop the workspace focus (search field + IME) before the reader is painted. */
    data object ClearWorkspace : ReaderFocusAction

    /** Return focus to the exact card/row that opened the reader. */
    data object ReturnToTriggerRow : ReaderFocusAction

    /** Return focus to the pane that contained the trigger when no row was recorded. */
    data class ReturnToPane(val surface: ReaderTriggerSurface) : ReaderFocusAction

    /** Leave focus alone (another reader or a loading placeholder still owns it). */
    data object None : ReaderFocusAction
}

/** The resulting open-state flag and focus action of one reader transition. */
internal data class ReaderFocusDecision(
    val wasOpenAfter: Boolean,
    val action: ReaderFocusAction
)

/**
 * Pure transition of one reader overlay's focus effect. Kept in Kotlin so the precedence
 * (clear on open, hold while a sibling loading placeholder occupies the reader, consume the
 * open flag even when another reader is above, restore the exact trigger row before the pane)
 * can be unit-tested without Compose.
 */
internal fun decideReaderFocusTransition(
    isOpen: Boolean,
    wasOpen: Boolean,
    siblingReaderActive: Boolean,
    otherReaderOpen: Boolean,
    hasReturnRow: Boolean,
    triggerSurface: ReaderTriggerSurface
): ReaderFocusDecision = when {
    isOpen -> ReaderFocusDecision(
        wasOpenAfter = true,
        action = ReaderFocusAction.ClearWorkspace
    )
    // Still showing the loading placeholder: the reader is still open and its own effect keeps
    // the focus cleared, so the recorded open state is preserved untouched.
    siblingReaderActive -> ReaderFocusDecision(
        wasOpenAfter = wasOpen,
        action = ReaderFocusAction.None
    )
    !wasOpen -> ReaderFocusDecision(
        wasOpenAfter = false,
        action = ReaderFocusAction.None
    )
    // Another reader sits above the workspace; consume the open flag but do not focus through it.
    otherReaderOpen -> ReaderFocusDecision(
        wasOpenAfter = false,
        action = ReaderFocusAction.None
    )
    hasReturnRow -> ReaderFocusDecision(
        wasOpenAfter = false,
        action = ReaderFocusAction.ReturnToTriggerRow
    )
    else -> ReaderFocusDecision(
        wasOpenAfter = false,
        action = ReaderFocusAction.ReturnToPane(triggerSurface)
    )
}

/**
 * Scrolls [state] to the top when the pane is given another list than the one its scroll position
 * belongs to, and never otherwise.
 *
 * [key] and the rows the list shows come from the same `DisplayedList` value, so they are in the
 * same composition this effect follows. A null key is no list yet (none has been loaded), and is
 * not a change. [LazyListState.requestScrollToItem] only records the
 * position and invalidates the layout: the new rows are measured at the top the first time they
 * are measured, and nothing waits. The suspending `scrollToItem` waits for the first layout of a
 * list, and a list that has never been laid out (the notes list before the notes view was first
 * opened) would keep the coroutine waiting until then. Rotation, a fold and a layout swap show
 * the same list, which is not a change here and keeps the restored position.
 */
@Composable
private fun ListScrollOnKeyChange(anchor: ListScrollAnchor, key: ListQueryKey?, state: LazyListState) {
    SideEffect {
        applyListScrollKeyChange(anchor, key, state)
    }
}

/**
 * Scrolls [state] to the top only when the pane is given a list (a non-null key) that is another
 * list than the one its scroll position belongs to. Split out of the composable so the trigger
 * condition itself can be driven by a JVM test.
 */
internal fun applyListScrollKeyChange(anchor: ListScrollAnchor, key: ListQueryKey?, state: LazyListState) {
    if (key != null && anchor.accept(key)) state.requestScrollToItem(0)
}

/**
 * Applies probed offline truth to the list rows on screen. The cached-offline filter only lists
 * items with a probed readable file; any other view clears a stale cached badge when no readable
 * file backs it.
 */
internal fun visibleItemsForOfflineTruth(
    displayedItems: List<ItemListRow>,
    offlineItemKeys: Set<String>,
    activeFilter: NavigationFilter
): List<ItemListRow> {
    // The "已缓存离线" DB query filters on the recorded pointer. If a file was deleted
    // outside the app, the pointer may still exist until the IO probe clears it (and
    // the probe may not have finished); never list an item whose offline truth is not
    // established.
    val rowsForFilter = if (activeFilter == NavigationFilter.CachedOffline) {
        displayedItems.filter { it.key in offlineItemKeys }
    } else {
        displayedItems
    }
    return rowsForFilter.map { row ->
        // The list row's cached flag is a DB OR over attachments; it may still be true
        // after the file was deleted. Only keep it when a real readable file backed it.
        if (row.hasCachedPdf && row.key !in offlineItemKeys) {
            row.copy(hasCachedPdf = false)
        } else {
            row
        }
    }
}

@Composable
fun MainScreen(
    viewModel: MainViewModel,
    windowWidthSizeClass: WindowWidthSizeClass,
    modifier: Modifier = Modifier
) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val snackbarHostState = remember { SnackbarHostState() }
    val strings = rememberAppStrings()

    // Only root-scope state is collected here. State used by a single pane is collected inside that
    // pane's lambda, so sync/list/detail updates recompose the smallest possible subtree instead of
    // MainScreen plus all three pane lambdas.
    val settings by viewModel.settings.collectAsStateWithLifecycle()
    val settingsLoaded by viewModel.settingsLoaded.collectAsStateWithLifecycle()
    val startupState by viewModel.startupRuntimeState.collectAsStateWithLifecycle()
    val activeFilter by viewModel.navigationFilter.collectAsStateWithLifecycle()
    val selectedItemKey by viewModel.selectedItemKey.collectAsStateWithLifecycle()
    val showSettings by viewModel.showSettings.collectAsStateWithLifecycle()
    val isSidebarVisibleOnExpanded by viewModel.isSidebarVisibleOnExpanded.collectAsStateWithLifecycle()
    val openNoteTarget by viewModel.openNoteTarget.collectAsStateWithLifecycle()
    val openNoteLoading by viewModel.openNoteLoading.collectAsStateWithLifecycle()
    val openPdfState by viewModel.openPdfState.collectAsStateWithLifecycle()
    val settingsFocus by viewModel.settingsFocus.collectAsStateWithLifecycle()
    // Real local-folder readability, probed on IO by the ViewModel. A non-blank path alone is not
    // a PDF source: a revoked SAF grant must not make the first-run copy or detail actions claim
    // the folder is connected.
    val localFolderStatus by viewModel.localFolderStatus.collectAsStateWithLifecycle()
    val offlineAttachmentKeys by viewModel.offlineAttachmentKeys.collectAsStateWithLifecycle()
    val offlineItemKeys by viewModel.offlineItemKeys.collectAsStateWithLifecycle()
    val failedPdfSwitchKeys by viewModel.failedPdfSwitchKeys.collectAsStateWithLifecycle()
    // A reader open whose local folder copy contradicts Zotero's checksum. The dialog lives here,
    // above the workspace and the reader overlay, because the open that failed has no reader yet.
    val localCopyMismatchPrompt by viewModel.localCopyMismatchPrompt.collectAsStateWithLifecycle()
    val selectionMode by viewModel.selectionMode.collectAsStateWithLifecycle()
    val selectedItemKeys by viewModel.selectedItemKeys.collectAsStateWithLifecycle()
    val batchConfirmState by viewModel.batchConfirmState.collectAsStateWithLifecycle()
    val transferQueue by viewModel.transferQueue.collectAsStateWithLifecycle()
    val continueReadingSession by viewModel.continueReadingSession.collectAsStateWithLifecycle()
    val continueReadingDismissal by viewModel.continueReadingDismissal.collectAsStateWithLifecycle()
    val continueReadingEditionLabel = continueReadingSession?.edition?.labelRes()?.let { strings[it] }
    val continueReadingUi = continueReadingSession
        ?.toUiState(continueReadingEditionLabel)
        ?.takeIf { ContinueReadingPolicy.isVisible(it, continueReadingDismissal?.toDismissal()) }
    var showQueueSheet by remember { mutableStateOf(false) }
    // Height of the docked bottom stack (queue bar, confirm card, snackbar), measured on its
    // inner content column and converted to the list's bottom content inset so the last row can
    // scroll fully above the bars instead of being covered by them.
    var dockedBarsHeightPx by remember { mutableIntStateOf(0) }
    val density = LocalDensity.current
    val listBottomInset = with(density) {
        DockedBottomBarPolicy.listBottomInsetDp(dockedBarsHeightPx, density.density).dp
    }

    val itemListState = rememberLazyListState()
    val noteListState = rememberLazyListState()
    val detailListState = rememberLazyListState()
    val sidebarListState = rememberLazyListState()
    // Which list each list scroll position belongs to (see [ListScrollAnchor]). Hoisted like the
    // states themselves and saved with them: a compact list<->detail or fold swap re-creates the
    // list pane's composition with the same list, which must neither look like a filter change nor
    // throw the restored position away. After process death the ViewModel resets the filter to the
    // default list, so the saved anchor carries the list the restored position belongs to and the
    // first list shown is a change that scrolls it to the top.
    val itemScrollAnchor = rememberSaveable(saver = ListScrollAnchorSaver) { ListScrollAnchor() }
    val noteScrollAnchor = rememberSaveable(saver = ListScrollAnchorSaver) { ListScrollAnchor() }
    val detailStateHolder = rememberSaveableStateHolder()
    var lastDetailItemKey by rememberSaveable { mutableStateOf<String?>(null) }
    val libraryResetGeneration by viewModel.libraryResetGeneration.collectAsStateWithLifecycle()
    val detailKeyTracker = rememberSaveable(saver = DetailStateKeyTrackerSaver) { DetailStateKeyTracker() }
    val detailRetention = remember(detailStateHolder, detailKeyTracker) {
        DetailStateRetentionCoordinator(detailKeyTracker) { providerKey ->
            detailStateHolder.removeState(providerKey)
        }
    }

    // ---------------------------------------------------------------------------------------------
    // Full-screen note / PDF reader focus contract
    //
    // Both readers are siblings drawn above a workspace that stays composed. Without explicit
    // handling the list's search field keeps input focus (keyboard reopens behind the reader) and
    // TalkBack keeps traversing the hidden list/detail. Entering clears the underlying focus and
    // removes the workspace from the accessibility tree; leaving returns focus to the pane that
    // owned the trigger. The pane-level requesters are the closest addressable target from this
    // file: the individual note card / attachment row lives inside ItemListPane/ItemDetailPane,
    // but their pane root participates in focus traversal and is where the trigger lives.
    // ---------------------------------------------------------------------------------------------
    val focusManager = LocalFocusManager.current
    val listPaneFocusRequester = remember { FocusRequester() }
    val detailPaneFocusRequester = remember { FocusRequester() }
    // Exact card/row that opened a reader. The pane containers stay as the fallback: their
    // `focusTarget()` is intentionally not focusable, so returning there restores neither keyboard
    // nor TalkBack focus. While a reader is open the triggering row carries one of these requesters.
    val noteReturnFocusRequester = remember { FocusRequester() }
    val pdfReturnFocusRequester = remember { FocusRequester() }
    var noteReturnTarget by remember { mutableStateOf<ReaderReturnTarget?>(null) }
    var pdfReturnAttachmentKey by remember { mutableStateOf<String?>(null) }
    // Saveable: rotating while a reader is open must not forget which pane opened it; the return
    // focus would otherwise default to the detail pane even for an All-Notes list entry.
    var noteTriggerSurface by rememberSaveable { mutableStateOf(ReaderTriggerSurface.DetailPane) }
    var pdfTriggerSurface by rememberSaveable { mutableStateOf(ReaderTriggerSurface.DetailPane) }
    var noteReaderWasOpen by remember { mutableStateOf(false) }
    var pdfReaderWasOpen by remember { mutableStateOf(false) }

    val noteTarget = openNoteTarget
    val noteLoading = openNoteLoading
    val noteOpen = noteTarget != null || noteLoading != null
    val pdfState = openPdfState
    val topReaderOverlay = ReaderOverlayFocusPolicy.topOverlay(
        noteOpen = noteOpen,
        pdfOpen = pdfState != null
    )

    fun focusPane(surface: ReaderTriggerSurface) {
        val requester = when (surface) {
            ReaderTriggerSurface.ListPane -> listPaneFocusRequester
            ReaderTriggerSurface.DetailPane -> detailPaneFocusRequester
        }
        // If the pane (and therefore its focusTarget) is not attached, the request is a no-op
        // instead of crashing the reader close path (e.g. the pane went away with a layout swap).
        runCatching { requester.requestFocus() }
    }

    LaunchedEffect(noteTarget != null) {
        val decision = decideReaderFocusTransition(
            isOpen = noteTarget != null,
            wasOpen = noteReaderWasOpen,
            siblingReaderActive = noteLoading != null,
            otherReaderOpen = pdfState != null,
            hasReturnRow = noteReturnTarget != null,
            triggerSurface = noteTriggerSurface
        )
        noteReaderWasOpen = decision.wasOpenAfter
        when (val action = decision.action) {
            ReaderFocusAction.ClearWorkspace -> {
                // Dismiss the IME and drop the search field's focus before the reader is painted.
                focusManager.clearFocus(force = true)
            }
            ReaderFocusAction.ReturnToTriggerRow -> {
                // Prefer the exact trigger card. The pane is only the fallback for a reader without
                // a recorded row (annotation jump, rotation, deleted card); its focusTarget is not
                // focusable, so it can only route into the pane's first child at best. The target is
                // cleared only after the request, so the requester is still attached to the card when
                // focus moves.
                withFrameNanos { }
                runCatching { noteReturnFocusRequester.requestFocus() }
                noteReturnTarget = null
            }
            is ReaderFocusAction.ReturnToPane -> {
                withFrameNanos { }
                focusPane(action.surface)
                noteReturnTarget = null
            }
            ReaderFocusAction.None -> Unit
        }
    }

    LaunchedEffect(noteLoading != null) {
        val decision = decideReaderFocusTransition(
            isOpen = noteLoading != null,
            wasOpen = noteReaderWasOpen,
            siblingReaderActive = noteTarget != null,
            otherReaderOpen = pdfState != null,
            hasReturnRow = noteReturnTarget != null,
            triggerSurface = noteTriggerSurface
        )
        noteReaderWasOpen = decision.wasOpenAfter
        when (val action = decision.action) {
            ReaderFocusAction.ClearWorkspace -> {
                // The loading placeholder is already the full-screen note overlay: drop the
                // workspace search focus and IME before it is painted.
                focusManager.clearFocus(force = true)
            }
            ReaderFocusAction.ReturnToTriggerRow -> {
                withFrameNanos { }
                runCatching { noteReturnFocusRequester.requestFocus() }
                noteReturnTarget = null
            }
            is ReaderFocusAction.ReturnToPane -> {
                withFrameNanos { }
                focusPane(action.surface)
                noteReturnTarget = null
            }
            ReaderFocusAction.None -> Unit
        }
    }

    LaunchedEffect(pdfState != null) {
        val decision = decideReaderFocusTransition(
            isOpen = pdfState != null,
            wasOpen = pdfReaderWasOpen,
            siblingReaderActive = false,
            otherReaderOpen = noteTarget != null || noteLoading != null,
            hasReturnRow = pdfReturnAttachmentKey != null,
            triggerSurface = pdfTriggerSurface
        )
        pdfReaderWasOpen = decision.wasOpenAfter
        when (val action = decision.action) {
            ReaderFocusAction.ClearWorkspace -> {
                focusManager.clearFocus(force = true)
            }
            ReaderFocusAction.ReturnToTriggerRow -> {
                withFrameNanos { }
                runCatching { pdfReturnFocusRequester.requestFocus() }
                pdfReturnAttachmentKey = null
            }
            is ReaderFocusAction.ReturnToPane -> {
                withFrameNanos { }
                focusPane(action.surface)
                pdfReturnAttachmentKey = null
            }
            ReaderFocusAction.None -> Unit
        }
    }

    // Settings is the third full-screen overlay. `clearAndSetSemantics` keeps TalkBack out of the
    // workspace, but it does not move input focus: without this the search field keeps focus (and
    // the IME) behind the settings screen. Closing returns focus to the pane the user came from.
    var settingsWasOpen by remember { mutableStateOf(false) }
    LaunchedEffect(showSettings) {
        if (showSettings) {
            settingsWasOpen = true
            focusManager.clearFocus(force = true)
            return@LaunchedEffect
        }
        if (!settingsWasOpen) return@LaunchedEffect
        settingsWasOpen = false
        if (topReaderOverlay != null) return@LaunchedEffect
        withFrameNanos { }
        focusPane(
            if (selectedItemKey != null) {
                ReaderTriggerSurface.DetailPane
            } else {
                ReaderTriggerSurface.ListPane
            }
        )
    }

    // SAF folder picker for the first-run guide's local-PDF path. It hands the tree URI to the
    // same ViewModel action as the Settings card (persistable read grant + confirmation), so
    // folder authorization keeps a single owner. Registered at the root: a compact list<->detail
    // swap while the system picker is open must not lose the pending result.
    val localFolderPicker = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.OpenDocumentTree()
    ) { treeUri ->
        when (val result = resolveLocalFolderPickerResult(
            treeUri = treeUri?.toString(),
            hasConfiguredPath = !viewModel.settings.value.localStorageMirrorPath.isBlank(),
            status = viewModel.localFolderStatus.value
        )) {
            is LocalFolderPickerResult.ApplyPath ->
                viewModel.updateLocalMirrorPath(result.path)
            is LocalFolderPickerResult.SetupHint ->
                viewModel.emitSetupHint(strings[result.messageRes], result.focus)
            is LocalFolderPickerResult.Snackbar ->
                viewModel.emitSnackbar(strings[result.messageRes])
        }
    }
    // Same write gate as the Settings card: no new folder grant may start while a sync, a
    // clear-all or a config-backup action is running (the clear-all also releases every grant, so
    // a late pick must not leave an OS permission behind).
    val pickLocalFolder: () -> Unit = {
        if (viewModel.syncProgress.value.isRunning || viewModel.isClearingAllData.value) {
            viewModel.emitSnackbar(strings[R.string.viewmodel_local_folder_busy])
        } else if (viewModel.configBackupBusy.value) {
            viewModel.emitSnackbar(strings[R.string.viewmodel_config_backup_in_progress])
        } else {
            when (launchSystemPicker { localFolderPicker.launch(null) }) {
                SystemPickerLaunchResult.Launched -> Unit
                SystemPickerLaunchResult.NoPickerAvailable ->
                    viewModel.emitSnackbar(strings[R.string.settings_file_picker_unavailable])
            }
        }
    }

    // Only reset the detail scroll when navigating to a DIFFERENT item. This effect lives in the
    // always-composed root, so compact list<->detail / expanded sidebar swaps no longer re-scroll
    // to the top (the old ItemDetailPane LaunchedEffect(item.key) restarted on every re-entry).
    LaunchedEffect(selectedItemKey) {
        val key = selectedItemKey ?: return@LaunchedEffect
        if (lastDetailItemKey != null && lastDetailItemKey != key) {
            detailListState.scrollToItem(0)
        }
        lastDetailItemKey = key
    }

    // Apply-后同步副作用：仅当成功组合完成后运行；协调器内部对未变化的 (key, generation) 早退，
    // 因此每次重组只做常数次比较。removeState 只对非当前 key 调用，绝不在组合函数体中调用。
    SideEffect {
        detailRetention.onState(selectedItemKey, libraryResetGeneration)
    }

    // Only the time on screen counts: a message shown when the app goes to the background is
    // shown again from the start on return, instead of timing out unseen.
    SnackbarQueueDisplay(
        current = viewModel.currentSnackbar,
        hostState = snackbarHostState,
        onShown = viewModel::onSnackbarShown,
        strings = strings
    )

    val isExpandedScreen = windowWidthSizeClass == WindowWidthSizeClass.Expanded

    val extended = ZoteroStudyTheme.extendedColors
    val colors = MaterialTheme.colorScheme

    Box(
        modifier = modifier
            .fillMaxSize()
            .background(colors.background)
    ) {
        // =====================================================================
        // Primary Adaptive Workspace (Compact / Medium / Expanded Foldable)
        // =====================================================================
        val drawerState = rememberDrawerState(initialValue = DrawerValue.Closed)
        // List/detail scroll states and the detail SaveableStateHolder are hoisted to the root so
        // compact list <-> detail and expanded sidebar swaps preserve both offset and pane state.

        // [closeDrawerOnSelect] is true whenever the sidebar is hosted by a ModalNavigationDrawer
        // (Compact, Medium, and Expanded when a third inline column does not fit); false for the
        // inline three-pane sidebar.
        val sidebarContent: @Composable (Boolean, Boolean) -> Unit = { showCollapseBtn, closeDrawerOnSelect ->
            val sidebarCounts by viewModel.sidebarCounts.collectAsStateWithLifecycle()
            val collections by viewModel.collectionTreeNodes.collectAsStateWithLifecycle()
            val visibleTags by viewModel.visibleTags.collectAsStateWithLifecycle()
            val tagFilterQuery by viewModel.tagFilterQuery.collectAsStateWithLifecycle()
            val syncProgress by viewModel.syncProgress.collectAsStateWithLifecycle()
            val syncState by viewModel.syncState.collectAsStateWithLifecycle()
            val prefetchState by viewModel.prefetchState.collectAsStateWithLifecycle()

            LibrarySidebar(
                activeFilter = activeFilter,
                counts = sidebarCounts,
                collections = collections,
                tags = visibleTags,
                showAutoTags = settings.showAutoTags,
                tagFilterQuery = tagFilterQuery,
                hasZoteroConfigured = settings.hasZoteroApiKey,
                syncProgress = syncProgress,
                syncState = syncState,
                prefetchState = prefetchState,
                showCollapseButton = showCollapseBtn,
                onCollapseSidebar = { viewModel.toggleExpandedSidebar() },
                onSelectFilter = { filter ->
                    viewModel.selectFilter(filter)
                    if (closeDrawerOnSelect) {
                        scope.launch { drawerState.close() }
                    }
                },
                onToggleCollectionExpand = viewModel::toggleCollectionExpanded,
                onPrefetchCollection = viewModel::prefetchCollection,
                onCancelPrefetch = viewModel::cancelCollectionPrefetch,
                onToggleShowAutoTags = viewModel::setShowAutoTags,
                onTagFilterQueryChange = viewModel::updateTagFilterQuery,
                // Retry the failed operation with its original type (full stays full).
                onRetrySync = viewModel::retryFailedSync,
                onOpenSettings = {
                    if (closeDrawerOnSelect) {
                        scope.launch { drawerState.close() }
                    }
                    viewModel.openSettings()
                },
                listState = sidebarListState,
                modifier = Modifier.fillMaxSize(),
                settingsLoaded = settingsLoaded,
                startupState = startupState,
                onRetryStartup = viewModel::retryStartupRuntime
            )
        }

        // [workspace] decides whether the list pane shows a drawer menu button, an inline
        // "expand sidebar" button, or neither (three-pane with the sidebar already inline).
        val listPaneContent: @Composable (Modifier, WorkspaceLayout) -> Unit = { paneModifier, workspace ->
            val searchQuery by viewModel.searchQuery.collectAsStateWithLifecycle()
            val appliedSearchQuery by viewModel.appliedSearchQuery.collectAsStateWithLifecycle()
            val searchMatchedAuthors by viewModel.searchMatchedAuthors.collectAsStateWithLifecycle()
            val sortOrder by viewModel.sortOrder.collectAsStateWithLifecycle()
            // Rows and the filter/search they were loaded for arrive in one value, and the scroll
            // reset below keys on that value: never on the filter alone, which changes before its
            // rows do.
            val displayedList by viewModel.displayedList.collectAsStateWithLifecycle()
            // Null until the first list has arrived: nothing to show, and nothing to key on.
            val displayedItems = displayedList?.rows.orEmpty()
            val displayedNoteList by viewModel.displayedNoteList.collectAsStateWithLifecycle()
            val displayedNotes = displayedNoteList?.rows.orEmpty()
            ListScrollOnKeyChange(anchor = itemScrollAnchor, key = displayedList?.key, state = itemListState)
            ListScrollOnKeyChange(anchor = noteScrollAnchor, key = displayedNoteList?.key, state = noteListState)
            val listContentLoaded by viewModel.listContentLoaded.collectAsStateWithLifecycle()
            val manualTagsByItem by viewModel.manualTagsByItem.collectAsStateWithLifecycle()
            val noteCountsByItem by viewModel.noteCountsByItem.collectAsStateWithLifecycle()
            val syncProgress by viewModel.syncProgress.collectAsStateWithLifecycle()
            val syncState by viewModel.syncState.collectAsStateWithLifecycle()
            val syncStateLoaded by viewModel.syncStateLoaded.collectAsStateWithLifecycle()
            val fullRefetchPending by viewModel.fullRefetchPending.collectAsStateWithLifecycle()
            val prefetchState by viewModel.prefetchState.collectAsStateWithLifecycle()
            val oneDriveAccount by viewModel.oneDriveAccount.collectAsStateWithLifecycle()
            val oneDriveSignInPending by viewModel.oneDriveSignInPending.collectAsStateWithLifecycle()
            val sourceReadiness = resolvePdfSourceReadiness(
                signedIn = oneDriveAccount.isSignedIn,
                hasOneDriveToken = settings.hasOneDriveToken,
                localFolderStatus = localFolderStatus
            )
            val isOneDriveReady = sourceReadiness.isOneDriveReady
            val visibleItems = remember(displayedItems, offlineItemKeys, activeFilter) {
                visibleItemsForOfflineTruth(displayedItems, offlineItemKeys, activeFilter)
            }

            ItemListPane(
                activeFilter = activeFilter,
                searchQuery = searchQuery,
                sortOrder = sortOrder,
                items = visibleItems,
                notes = displayedNotes,
                selectedItemKey = selectedItemKey,
                manualTagsByItem = manualTagsByItem,
                noteCountsByItem = noteCountsByItem,
                syncProgress = syncProgress,
                prefetchState = prefetchState,
                hasZoteroConfigured = settings.hasZoteroApiKey,
                isOneDriveReady = isOneDriveReady,
                // The first-run card judges each PDF source from its own inputs; the combined
                // isOneDriveReady flag above must never stand in for either one.
                localFolderStatus = localFolderStatus,
                oneDriveSignedIn = oneDriveAccount.isSignedIn,
                oneDriveClientIdConfigured = !settings.oneDriveClientId.isNullOrBlank(),
                oneDriveSignInPending = oneDriveSignInPending,
                showDrawerMenuButton = workspace.sidebarAsDrawer,
                // Only offer the inline expansion when a third column actually fits beside a
                // readable detail; otherwise the drawer button above is the sidebar route.
                showExpandSidebarButton = workspace.canExpandSidebarInline && !workspace.inlineSidebar,
                showSelectionIndicator = workspace.mode != WorkspaceMode.SinglePane,
                onOpenDrawerOrSidebar = {
                    if (workspace.canExpandSidebarInline && !workspace.inlineSidebar) {
                        viewModel.toggleExpandedSidebar()
                    } else {
                        scope.launch { drawerState.open() }
                    }
                },
                onSearchQueryChange = viewModel::updateSearchQuery,
                onSortOrderChange = viewModel::updateSortOrder,
                onSyncClick = { viewModel.syncLibrary(forceFullSync = false) },
                // The persistent error strip retries the FAILED run's mode, not a fresh
                // incremental pull; the top bar / empty state above stay incremental.
                onRetrySync = viewModel::retryFailedSync,
                onCancelSync = viewModel::cancelSync,
                // Offered only while the error on record is that of a "re-fetch everything" that
                // did not complete. A routine sync leaves it there, so this is the way to stop
                // the reminder short of retrying.
                onAbandonSync = syncAbandonAction(fullRefetchPending, viewModel::abandonFullRefetch),
                onOpenSettingsForZoteroKey = { viewModel.openSettingsFor(SettingsFocus.ZOTERO_KEY) },
                // Path 3 of the first-run guide. A ready PDF source (OneDrive token or a local
                // folder) means the card labels the button "去设置", so it opens the OneDrive
                // card; otherwise the missing Client ID is explained and lands on that card, and
                // a configured Client ID starts the real authorization flow directly. A sign-in
                // already waiting on the browser must not be replaced by a new PKCE session.
                onOpenSettingsForOneDrive = {
                    when {
                        // Read the pending flag at click time (not from a collected snapshot) so
                        // a quick second tap cannot replace the in-flight PKCE session.
                        isOneDriveReady || viewModel.oneDriveSignInPending.value ->
                            viewModel.openSettingsFor(SettingsFocus.ONEDRIVE)
                        // Mirrors the Settings card's write gate: no new OAuth session while a
                        // sync, a clear-all or a config-backup action is running.
                        viewModel.syncProgress.value.isRunning || viewModel.isClearingAllData.value ->
                            viewModel.emitSnackbar(strings[R.string.viewmodel_onedrive_busy_connect])
                        viewModel.configBackupBusy.value ->
                            viewModel.emitSnackbar(strings[R.string.viewmodel_config_backup_in_progress])
                        settings.oneDriveClientId.isNullOrBlank() -> {
                            viewModel.emitSnackbar(
                                strings[R.string.viewmodel_onedrive_client_id_missing]
                            )
                            viewModel.openSettingsFor(SettingsFocus.ONEDRIVE)
                        }
                        else -> launchOneDriveSignIn(
                            context = context,
                            viewModel = viewModel,
                            clientId = settings.oneDriveClientId.orEmpty(),
                            useChooser = false,
                            strings = strings
                        )
                    }
                },
                // Path 2: the SAF folder picker lives in the host so the button lands on the
                // system chooser; the ViewModel action is the same one Settings uses.
                onSelectLocalFolder = pickLocalFolder,
                // Closing the note reader returns input focus to the exact card that opened it.
                returnFocusNoteKey = noteReturnTarget
                    ?.takeIf { it.surface == ReaderTriggerSurface.ListPane }
                    ?.key,
                returnFocusNoteRequester = noteReturnFocusRequester,
                onOpenExternalUrl = { url -> viewModel.openExternalUrl(context, url) },
                onOpenSettings = viewModel::openSettings,
                onClearFilterToAll = viewModel::resetToAllItems,
                onSearchWholeLibrary = viewModel::searchWholeLibrary,
                onItemClick = { item ->
                    if (selectionMode) {
                        viewModel.toggleItemSelection(item.key)
                    } else {
                        viewModel.selectItem(item.key)
                    }
                },
                onNoteClick = { noteSummary ->
                    // Remember which pane owned the trigger and which exact card, so closing the
                    // reader can return focus to it (All-Notes rows open the reader directly from
                    // the list).
                    noteTriggerSurface = ReaderOverlayFocusPolicy.triggerSurface(openedFromList = true)
                    noteReturnTarget = ReaderReturnTarget(
                        surface = ReaderTriggerSurface.ListPane,
                        key = noteSummary.key
                    )
                    viewModel.openNoteByKey(noteSummary.key, noteSummary.parentItemTitle)
                },
                onCancelPrefetch = viewModel::cancelCollectionPrefetch,
                itemListState = itemListState,
                noteListState = noteListState,
                appliedSearchQuery = appliedSearchQuery,
                searchMatchedAuthors = searchMatchedAuthors,
                contentLoaded = listContentLoaded,
                syncState = syncState,
                syncStateLoaded = syncStateLoaded,
                settingsLoaded = settingsLoaded,
                startupState = startupState,
                onRetryStartup = viewModel::retryStartupRuntime,
                selectionMode = selectionMode,
                selectedItemKeys = selectedItemKeys,
                onOpenSelectionMode = { viewModel.enterSelectionMode() },
                onEnterSelectionMode = { key -> viewModel.enterSelectionMode(key) },
                onToggleItemSelection = viewModel::toggleItemSelection,
                onExitSelectionMode = viewModel::exitSelectionMode,
                onToggleSelectAllVisible = {
                    viewModel.toggleSelectAllVisible(visibleItems.map { it.key })
                },
                onDownloadSelected = viewModel::openTranslationBatchForSelection,
                continueReading = if (selectionMode) null else continueReadingUi,
                onContinueReading = viewModel::openContinueReading,
                onDismissContinueReading = viewModel::dismissContinueReading,
                bottomContentInset = listBottomInset,
                modifier = paneModifier
                    .focusRequester(listPaneFocusRequester)
                    // Focus the pane container itself, not its first focusable child. In the
                    // three-pane layout that child is the search BasicTextField, and requesting
                    // it when the reader closes would pop the IME over the list the user just
                    // returned to. focusTarget (not focusable) keeps the return target out of
                    // the screen-reader tree; the next Tab/D-pad press still enters the list.
                    .focusTarget()
            )
        }

        val detailPaneContent: @Composable (Boolean, Modifier) -> Unit = { showBack, paneModifier ->
            // One flow carries both: the aggregate of the selected item, and how its lookup ended
            // when there is none (still loading, no such item any more, or failed). Room keeps the
            // previous aggregate until the newly selected key's query emits, so the aggregate is
            // gated on the selected key: the pane then renders a targeted loading state instead of
            // the old item's core (and its read/PDF/annotation actions).
            val detailLookup = viewModel.selectedDetailLookup.collectAsStateWithLifecycle()
            val paneState = detailPaneHostState(
                selectedItemKey = selectedItemKey,
                lookup = detailLookup.value,
                onRetryDetails = { viewModel.retrySelectedItemDetails() }
            )
            val detailsForSelection = paneState.details
            val downloadStates by viewModel.downloadStates.collectAsStateWithLifecycle()
            val downloadWaitNotices by viewModel.downloadWaitNotices.collectAsStateWithLifecycle()
            val selectedBilingualPair by viewModel.selectedBilingualPair.collectAsStateWithLifecycle()
            val oneDriveAccount by viewModel.oneDriveAccount.collectAsStateWithLifecycle()
            // Mirror the list pane's first-run gate so the detail pane does not tell the user to
            // "pick a paper on the left" while the left pane is showing the guide card.
            val guideList by viewModel.displayedList.collectAsStateWithLifecycle()
            val guideNoteList by viewModel.displayedNoteList.collectAsStateWithLifecycle()
            val guideItems = guideList?.rows.orEmpty()
            val guideNotes = guideNoteList?.rows.orEmpty()
            val guideSearchQuery by viewModel.appliedSearchQuery.collectAsStateWithLifecycle()
            val guideSyncState by viewModel.syncState.collectAsStateWithLifecycle()
            val guideSyncStateLoaded by viewModel.syncStateLoaded.collectAsStateWithLifecycle()
            val firstRunGuideVisible = settingsLoaded && UiCopy.shouldShowFirstRunGuide(
                isLibraryEmpty = guideItems.isEmpty() && guideNotes.isEmpty(),
                isSearching = guideSearchQuery.isNotBlank(),
                hasZoteroConfigured = settings.hasZoteroApiKey,
                hasEverSynced = UiCopy.hasEverSynced(
                    syncStateLoaded = guideSyncStateLoaded,
                    lastSyncTimestamp = guideSyncState?.lastSyncTimestamp
                ),
                isAllItemsView = activeFilter == NavigationFilter.AllItems
            )
            val sourceReadiness = resolvePdfSourceReadiness(
                signedIn = oneDriveAccount.isSignedIn,
                hasOneDriveToken = settings.hasOneDriveToken,
                localFolderStatus = localFolderStatus
            )
            val isOneDriveReady = sourceReadiness.isOneDriveReady

            ItemDetailPane(
                itemDetails = detailsForSelection,
                downloadStates = downloadStates,
                downloadWaitNotices = downloadWaitNotices,
                showAutoTags = settings.showAutoTags,
                showBackButton = showBack,
                onBack = { viewModel.selectItem(null) },
                onToggleReadStatus = viewModel::toggleItemReadStatus,
                onSelectCollection = { collection ->
                    viewModel.selectCollectionByEntity(collection)
                    if (showBack) {
                        viewModel.selectItem(null)
                    }
                },
                onSelectTag = { tag ->
                    viewModel.selectTag(tag)
                    if (showBack) {
                        viewModel.selectItem(null)
                    }
                },
                onOpenUrl = { url -> viewModel.openExternalUrl(context, url) },
                onOpenAttachmentInReader = { item, attachment, allPdfs ->
                    pdfTriggerSurface = ReaderOverlayFocusPolicy.triggerSurface(openedFromList = false)
                    pdfReturnAttachmentKey = attachment.key
                    viewModel.openAttachmentInReader(item, attachment, allPdfs)
                },
                onOpenAttachmentExternal = { attachment, useChooser ->
                    viewModel.openAttachmentExternally(
                        context = context,
                        attachment = attachment,
                        title = detailsForSelection?.core?.item?.title,
                        useChooser = useChooser
                    )
                },
                onRedownloadAttachment = viewModel::redownloadAttachment,
                onRemoveAttachmentCache = viewModel::removeAttachmentCache,
                onCancelDownload = viewModel::cancelAttachmentDownload,
                bilingualPair = selectedBilingualPair,
                onAssignBilingualPairSide = { attachment, side ->
                    detailsForSelection?.core?.item?.let { item ->
                        viewModel.assignBilingualPairSide(item, attachment, side)
                    }
                },
                onClearBilingualPair = {
                    detailsForSelection?.core?.item?.let(viewModel::clearBilingualPair)
                },
                onOpenNoteFullScreen = { noteKey, parentTitle ->
                    noteTriggerSurface = ReaderOverlayFocusPolicy.triggerSurface(openedFromList = false)
                    noteReturnTarget = ReaderReturnTarget(
                        surface = ReaderTriggerSurface.DetailPane,
                        key = noteKey
                    )
                    viewModel.openNoteByKey(noteKey, parentTitle)
                },
                onLoadNoteContent = viewModel::loadNoteSafely,
                isOneDriveReady = isOneDriveReady,
                offlineAttachmentKeys = offlineAttachmentKeys,
                onOpenSettings = { viewModel.openSettingsFor(SettingsFocus.ONEDRIVE) },
                detailListState = detailListState,
                onOpenAnnotationInPdf = { annotation, pageIndex ->
                    pdfTriggerSurface = ReaderOverlayFocusPolicy.triggerSurface(openedFromList = false)
                    // An annotation card has no stable row of its own in the PDF list; fall back to
                    // the detail pane when the reader closes.
                    pdfReturnAttachmentKey = null
                    viewModel.openAnnotationInPdf(annotation, pageIndex)
                },
                selectedItemKey = selectedItemKey,
                detailLookup = paneState.lookup,
                onRetryDetails = paneState.onRetryDetails,
                firstRunGuideVisible = firstRunGuideVisible,
                // Focus return targets: the note card / PDF row that opened a reader. Only one row
                // matches each key, so each requester stays bound to a single focusable node.
                returnFocusNoteKey = noteReturnTarget
                    ?.takeIf { it.surface == ReaderTriggerSurface.DetailPane }
                    ?.key,
                returnFocusNoteRequester = noteReturnFocusRequester,
                returnFocusAttachmentKey = pdfReturnAttachmentKey,
                returnFocusAttachmentRequester = pdfReturnFocusRequester,
                modifier = paneModifier
                    .focusRequester(detailPaneFocusRequester)
                    // Same return contract as the list: focus the pane container rather than
                    // letting focus search scroll the detail LazyColumn to a child action.
                    .focusTarget()
            )
        }

        val workspaceWidthClass = when (windowWidthSizeClass) {
            WindowWidthSizeClass.Compact -> WorkspaceWidthClass.Compact
            WindowWidthSizeClass.Medium -> WorkspaceWidthClass.Medium
            else -> WorkspaceWidthClass.Expanded
        }

        BoxWithConstraints(
            modifier = Modifier
                .fillMaxSize()
                // Keep the whole workspace (panes, drawer, headers) inside the safe horizontal
                // area so landscape display cutouts and side navigation bars never cover it. The
                // background is painted by the root Box above and still fills the full screen.
                .horizontalSafeDrawingPadding()
                .then(
                    if (topReaderOverlay != null || showSettings) {
                        // An overlay is painted on top, but a still-composed workspace would remain
                        // in the accessibility tree (search field, list rows, detail cards).
                        // `clearAndSetSemantics {}` removes the whole subtree from TalkBack while
                        // leaving composition, state and scroll position intact for the return.
                        Modifier.clearAndSetSemantics { }
                    } else {
                        Modifier
                    }
                )
        ) {
            // The pane decision uses the width this workspace actually has, not the size class
            // alone: at 840dp (first Expanded frame) a sidebar+list+detail row would leave the
            // detail only ~294dp, so the policy falls back to the same two-pane split Medium
            // used a dp earlier and keeps the sidebar reachable as a drawer.
            val workspace = AdaptiveLayoutPolicy.resolve(
                availableWidthDp = maxWidth.value.roundToInt(),
                widthClass = workspaceWidthClass,
                sidebarRequested = isSidebarVisibleOnExpanded
            )
            // A drawer left open while the window widens into the inline three-pane layout has
            // no host any more; close it so a later narrowing does not reveal a stale drawer.
            LaunchedEffect(workspace.mode) {
                if (workspace.mode == WorkspaceMode.ThreePane) {
                    drawerState.close()
                }
            }

            when {
                // Wide enough for sidebar + list + detail (detail >= its readable floor).
                workspace.mode == WorkspaceMode.ThreePane -> {
                    Row(modifier = Modifier.fillMaxSize()) {
                        Box(
                            modifier = Modifier
                                .width(workspace.sidebarWidthDp.dp)
                                .fillMaxHeight()
                        ) {
                            sidebarContent(true, false)
                        }
                        VerticalDivider(thickness = 1.dp, color = extended.hairlineDivider)

                        listPaneContent(
                            Modifier
                                .width(workspace.listWidthDp.dp)
                                .fillMaxHeight(),
                            workspace
                        )

                        VerticalDivider(thickness = 1.dp, color = extended.hairlineDivider)

                        detailStateHolder.SaveableStateProvider(
                            detailStateProviderKey(selectedItemKey)
                        ) {
                            detailPaneContent(
                                false,
                                Modifier
                                    .weight(1f)
                                    .fillMaxHeight()
                            )
                        }
                    }
                }

                // Two-pane — Medium, and Expanded when three columns would squeeze the detail
                // or the safe width fell below the Medium floor. Same list/detail split; the
                // sidebar is a slide-over drawer.
                workspace.mode == WorkspaceMode.TwoPane -> {
                    ModalNavigationDrawer(
                        drawerState = drawerState,
                        drawerContent = {
                            ModalDrawerSheet(
                                drawerShape = RectangleShape,
                                drawerContainerColor = colors.background,
                                modifier = Modifier.width(
                                    drawerWidthDp(maxWidth.value.roundToInt()).dp
                                )
                            ) {
                                sidebarContent(false, true)
                            }
                        }
                    ) {
                        Row(modifier = Modifier.fillMaxSize()) {
                            listPaneContent(
                                Modifier
                                    .width(workspace.listWidthDp.dp)
                                    .fillMaxHeight(),
                                workspace
                            )
                            VerticalDivider(thickness = 1.dp, color = extended.hairlineDivider)
                            detailStateHolder.SaveableStateProvider(
                                detailStateProviderKey(selectedItemKey)
                            ) {
                                detailPaneContent(
                                    false,
                                    Modifier
                                        .weight(1f)
                                        .fillMaxHeight()
                                )
                            }
                        }
                    }
                }

                // Single pane — Compact (< 600dp), or any window whose safe width after cutouts
                // and side bars falls below the Medium floor. Slide-Over Drawer + List -> Detail.
                else -> {
                    val showCompactDetail = selectedItemKey != null && activeFilter !is NavigationFilter.AllNotes

                    BackHandler(enabled = showCompactDetail && !showSettings && !noteOpen && openPdfState == null) {
                        viewModel.selectItem(null)
                    }

                    ModalNavigationDrawer(
                        drawerState = drawerState,
                        gesturesEnabled = !showCompactDetail && !showSettings && !noteOpen && openPdfState == null,
                        drawerContent = {
                            ModalDrawerSheet(
                                drawerShape = RectangleShape,
                                drawerContainerColor = colors.background,
                                modifier = Modifier.width(
                                    drawerWidthDp(maxWidth.value.roundToInt()).dp
                                )
                            ) {
                                sidebarContent(false, true)
                            }
                        }
                    ) {
                        Crossfade(
                            targetState = showCompactDetail,
                            label = "compact_pane_transition"
                        ) { inDetail ->
                            if (inDetail) {
                                detailStateHolder.SaveableStateProvider(
                                    detailStateProviderKey(selectedItemKey)
                                ) {
                                    detailPaneContent(true, Modifier.fillMaxSize())
                                }
                            } else {
                                listPaneContent(
                                    Modifier.fillMaxSize(),
                                    workspace
                                )
                            }
                        }
                    }
                }
            }
        }

        // =====================================================================
        // Full-Screen Overlay 1: Book-Grade Note Reader
        // =====================================================================
        if (noteOpen) {
            BackHandler(enabled = openPdfState == null && !showSettings) {
                viewModel.closeNote()
            }
            ReaderOverlayFocusBoundary(
                kind = ReaderOverlayKind.Note,
                isTopOverlay = topReaderOverlay == ReaderOverlayKind.Note,
                modifier = Modifier.fillMaxSize()
            ) {
                when {
                    noteLoading != null -> FullScreenNoteLoading(
                        parentItemTitle = noteLoading.parentItemTitle,
                        onClose = viewModel::closeNote,
                        modifier = Modifier.fillMaxSize()
                    )
                    noteTarget != null -> FullScreenNoteReader(
                        note = noteTarget.note,
                        parentItemTitle = noteTarget.parentItemTitle,
                        onClose = viewModel::closeNote,
                        onOpenExternalUrl = { url -> viewModel.openExternalUrl(context, url) },
                        modifier = Modifier.fillMaxSize()
                    )
                }
            }
        }

        // =====================================================================
        // Full-Screen Overlay 2: Settings & Security Screen
        // =====================================================================
        if (showSettings) {
            BackHandler(enabled = openPdfState == null) {
                viewModel.closeSettings()
            }
            val syncProgress by viewModel.syncProgress.collectAsStateWithLifecycle()
            val syncState by viewModel.syncState.collectAsStateWithLifecycle()
            val oneDriveAccount by viewModel.oneDriveAccount.collectAsStateWithLifecycle()
            val cacheStats by viewModel.cacheStats.collectAsStateWithLifecycle()
            val keyValidationState by viewModel.zoteroKeyValidation.collectAsStateWithLifecycle()
            val oneDriveSignInPending by viewModel.oneDriveSignInPending.collectAsStateWithLifecycle()
            val oneDriveAuthBrowserLabel by viewModel.oneDriveAuthBrowserLabel.collectAsStateWithLifecycle()
            val isClearingAllData by viewModel.isClearingAllData.collectAsStateWithLifecycle()
            val updateCheck by viewModel.updateCheck.collectAsStateWithLifecycle()
            val configBackupBusy by viewModel.configBackupBusy.collectAsStateWithLifecycle()
            val settingsActions = remember(viewModel) {
                mainSettingsActions(viewModel.settingsAccountSwitchHost())
            }

            // Settings is the third full-screen overlay, so it needs the same boundary as the two
            // readers: TalkBack must not traverse the still-composed workspace behind it, and a
            // reader painted above Settings makes the settings subtree unreachable in turn.
            OverlayAccessibilityBoundary(
                paneTitleText = strings[R.string.viewmodel_pane_title_settings],
                isTopOverlay = topReaderOverlay == null,
                modifier = Modifier.fillMaxSize()
            ) {
                SettingsScreen(
                    settings = settings,
                    syncProgress = syncProgress,
                    syncState = syncState,
                    oneDriveAccount = oneDriveAccount,
                    cacheStats = cacheStats,
                    keyValidationState = keyValidationState,
                    onBack = viewModel::closeSettings,
                    onValidateAndSaveZoteroKey = viewModel::validateAndSaveZoteroApiKey,
                    onConfirmZoteroAccountSwitch = settingsActions.onConfirmZoteroAccountSwitch,
                    onCancelZoteroAccountSwitch = settingsActions.onCancelZoteroAccountSwitch,
                    onSyncIncremental = { viewModel.syncLibrary(forceFullSync = false) },
                    onSyncFull = { viewModel.syncLibrary(forceFullSync = true) },
                    onSaveOneDriveConfig = viewModel::saveOneDriveConfig,
                    onUpdateLocalMirrorPath = viewModel::updateLocalMirrorPath,
                    onSignInOneDrive = { clientId ->
                        launchOneDriveSignIn(
                            context = context,
                            viewModel = viewModel,
                            clientId = clientId,
                            useChooser = false,
                            strings = strings
                        )
                    },
                    onSignOutOneDrive = viewModel::signOutOneDrive,
                    onToggleShowAutoTags = viewModel::setShowAutoTags,
                    onTogglePdfNightInvert = viewModel::togglePdfNightInvert,
                    onUpdateCacheLimit = viewModel::setCacheLimitBytes,
                    onClearAllPdfCache = viewModel::clearAllPdfCache,
                    onClearAllCredentials = viewModel::clearAllCredentials,
                    onExportConfigBackup = viewModel::exportConfigBackup,
                    onInspectConfigBackup = settingsActions.onInspectConfigBackup,
                    onApplyConfigBackup = settingsActions.onApplyConfigBackup,
                    onCopyFeedback = viewModel::emitSnackbar,
                    onRunConfigBackupAction = viewModel::launchConfigBackupAction,
                    configBackupBusy = configBackupBusy,
                    onToggleAutoSync = viewModel::setAutoSyncEnabled,
                    onSelectThemeMode = viewModel::setThemeMode,
                    onSelectTranslationFormatPreference = viewModel::setTranslationPdfFormatPreference,
                    onPasteOneDriveCallback = viewModel::completeOneDriveSignInFromPastedUrl,
                    oneDriveSignInPending = oneDriveSignInPending,
                    oneDriveAuthBrowserLabel = oneDriveAuthBrowserLabel,
                    onCancelOneDriveSignIn = viewModel::cancelOneDriveSignIn,
                    onSwitchOneDriveBrowser = {
                        launchOneDriveSignIn(
                            context = context,
                            viewModel = viewModel,
                            clientId = viewModel.settings.value.oneDriveClientId.orEmpty(),
                            useChooser = true,
                            strings = strings
                        )
                    },
                    initialFocus = settingsFocus,
                    onSettingsFocusConsumed = viewModel::consumeSettingsFocus,
                    isSyncing = syncProgress.isRunning || isClearingAllData,
                    modifier = Modifier.fillMaxSize(),
                    updateCheck = updateCheck,
                    releasesPageUrl = viewModel.releasesPageUrl,
                    onCheckForUpdates = viewModel::checkForUpdates,
                    onSelectPaperTint = viewModel::setPdfPaperTint,
                    onToggleKeepScreenOn = viewModel::setPdfKeepScreenOn,
                    onToggleSmartFit = viewModel::setPdfSmartFitEnabled
                )
            }
        }

        // =====================================================================
        // Full-Screen Overlay 3: Embedded High-DPI PDF Reader (Module C Contract)
        // =====================================================================
        if (pdfState != null) {
            BackHandler {
                viewModel.closePdfReader()
            }
            ReaderOverlayFocusBoundary(
                kind = ReaderOverlayKind.Pdf,
                isTopOverlay = topReaderOverlay == ReaderOverlayKind.Pdf,
                modifier = Modifier.fillMaxSize()
            ) {
                val downloadStates by viewModel.downloadStates.collectAsStateWithLifecycle()
                val downloadWaitNotices by viewModel.downloadWaitNotices.collectAsStateWithLifecycle()

                val callbacks = remember(pdfState.session.itemKey, pdfState.session.itemTitle) {
                    PdfReaderUiCallbacks(
                        onClose = viewModel::closePdfReader,
                        onPageChanged = viewModel::onPdfPageChanged,
                        onPageChangedForSession = viewModel::onPdfPageChangedFromSession,
                        onSwitchAttachmentToExplicitPage = viewModel::switchPdfAttachmentInReaderToPage,
                        onSwitchAttachment = viewModel::switchPdfAttachmentInReader,
                        onOpenExternal = { file ->
                            viewModel.openFileExternally(
                                context = context,
                                file = file,
                                title = pdfState.session.itemTitle,
                                useChooser = false
                            )
                        },
                        onToggleNightInvert = viewModel::togglePdfNightInvert,
                        onToggleSplitNotes = viewModel::togglePdfSplitNotes,
                        // The session owns the saved choice so closing the reader and reopening
                        // the same PDF does not reset the two-page layout.
                        onToggleTwoPageSpread = viewModel::togglePdfTwoPageSpread
                    )
                }

                Box(modifier = Modifier.fillMaxSize()) {
                    val switching = pdfState.switchingProgress
                    // The measured toolbar includes status insets, the optional second row and
                    // both print rules. Its height can change at the same window width.
                    var readerTop by remember { mutableStateOf<Dp?>(null) }
                    EmbeddedPdfReaderScreen(
                        session = pdfState.session,
                        notes = pdfState.noteSummaries,
                        annotations = pdfState.annotations,
                        nightInvert = settings.pdfNightInvert,
                        isExpandedScreen = isExpandedScreen,
                        callbacks = callbacks,
                        switchingAttachmentKey = switching?.targetAttachment?.key,
                        failedSwitchKeys = failedPdfSwitchKeys,
                        offlineAttachmentKeys = offlineAttachmentKeys,
                        onOpenExternalUrl = { url -> viewModel.openExternalUrl(context, url) },
                        onRedownload = viewModel::redownloadAttachment,
                        onLoadNoteContent = viewModel::loadNoteSafely,
                        bilingualPair = pdfState.bilingualPair,
                        paperTint = settings.pdfPaperTint,
                        onPaperTintChange = viewModel::setPdfPaperTint,
                        keepScreenOn = settings.pdfKeepScreenOn,
                        onKeepScreenOnChange = viewModel::setPdfKeepScreenOn,
                        smartFitEnabled = settings.pdfSmartFitEnabled,
                        onSmartFitEnabledChange = viewModel::setPdfSmartFitEnabled,
                        lastLightPaperTint = settings.pdfLastLightPaperTint,
                        onTopBarHeightChanged = { readerTop = it },
                        modifier = Modifier.fillMaxSize()
                    )

                    // A compact transfer panel appears only while switching to an uncached PDF.
                    // The ViewModel only publishes progress for the current switch request; the extra
                    // key check prevents rendering an overlay for an attachment that already committed.
                    val switchingTarget = switching?.takeIf {
                        it.targetAttachment.key != pdfState.session.activeAttachment.key
                    }
                    if (switchingTarget != null) {
                        val dlState = downloadStates[switchingTarget.targetAttachment.key]
                        val measuredTop = readerTop
                        // Only the first frame before measurement needs an inset fallback.
                        val topSpacing = if (measuredTop != null) {
                            Modifier.padding(top = measuredTop + 8.dp)
                        } else {
                            Modifier.statusBarsPadding().padding(top = 138.dp)
                        }
                        PdfSwitchDownloadOverlay(
                            targetLabel = switchingTarget.targetAttachment.filename
                                .ifBlank { switchingTarget.targetAttachment.title }
                                .ifBlank { strings[R.string.viewmodel_pdf_switch_unnamed_target] },
                            targetAttachmentKey = switchingTarget.targetAttachment.key,
                            downloadState = dlState,
                            downloadWaitNotices = downloadWaitNotices,
                            fromLocalFolder = switchingTarget.fromLocalFolder,
                            onCancel = viewModel::cancelPdfAttachmentSwitch,
                            modifier = Modifier
                                .align(Alignment.TopCenter)
                                .then(topSpacing)
                                .horizontalSafeDrawingPadding()
                                .padding(horizontal = 13.dp),
                            paperTint = settings.pdfPaperTint,
                            nightInvert = settings.pdfNightInvert
                        )
                    }
                }
            }
        }

        // =====================================================================
        // Bottom stack: queue bar, shared confirm card, snackbar (never overlapping)
        // =====================================================================
        Column(
            modifier = Modifier
                .align(Alignment.BottomCenter)
                .fillMaxWidth()
                .statusBarsPadding()
                .navigationBarsPadding()
                .imePadding()
                .horizontalSafeDrawingPadding(),
            horizontalAlignment = Alignment.CenterHorizontally
        ) {
            // Capture the epoch that is actually on screen. A stale tap must not retry a
            // transfer from a subsequent account or maintenance generation.
            val displayedEpoch = transferQueue.maintenanceEpoch
            // Use the actual viewport below search/sync only when a dock bar is active.
            // Content padding changes the scroll range, never the viewport, so this cannot
            // feed back into the dock measurement, and staying unsubscribed when idle avoids
            // observing layoutInfo on every list measure.
            val dockLimit = if (batchConfirmState != null || DockedBottomBarPolicy.queueBarVisible(transferQueue)) {
                val visibleList = if (activeFilter is NavigationFilter.AllNotes) noteListState else itemListState
                val viewportPx by remember(visibleList) {
                    derivedStateOf { visibleList.layoutInfo.viewportSize.height }
                }
                DockedBottomBarPolicy.stackMaxHeightDp(viewportPx, density.density)
            } else null
            DockedBottomBarsHost(
                queue = transferQueue,
                confirmState = batchConfirmState,
                snackbarHostState = snackbarHostState,
                onOpenQueue = { showQueueSheet = true },
                onRetryItem = { id ->
                    if (canRetryFromQueueBar(viewModel.transferQueue.value, displayedEpoch, id)) {
                        viewModel.retryTransferItem(id)
                    } else {
                        showQueueSheet = true
                    }
                },
                onSelectScope = viewModel::updateBatchConfirmScope,
                onSelectFormatPreference = viewModel::updateBatchConfirmFormatPreference,
                onDismissConfirm = viewModel::dismissBatchConfirm,
                onConfirm = viewModel::confirmBatchDownload,
                onBarsHeightChanged = { dockedBarsHeightPx = it },
                modifier = if (dockLimit == null) Modifier else Modifier.heightIn(max = dockLimit.dp)
            )
        }

        if (showQueueSheet) {
            TransferQueueSheet(
                snapshot = transferQueue,
                onDismiss = { showQueueSheet = false },
                onCancelItem = viewModel::cancelTransferItem,
                onRetryItem = viewModel::retryTransferItem,
                onCancelBatch = viewModel::cancelTransferBatch,
                onCancelAll = viewModel::cancelAllTransfers,
                onClearFinished = viewModel::clearFinishedTransfers
            )
        }
    }

    localCopyMismatchPrompt?.let { prompt ->
        LocalCopyMismatchDialog(
            prompt = prompt,
            onOpenAnyway = viewModel::openUnverifiedLocalCopyAnyway,
            onRedownload = viewModel::redownloadLocalCopyMismatch,
            onDismiss = viewModel::dismissLocalCopyMismatch
        )
    }
}

/**
 * Docked bottom stack host: queue bar, batch confirm card and snackbar share one column in a
 * fixed order (queue bar -> confirm card -> snackbar), fill the width with no side margin or
 * floating shadow, and report their combined measured height so the list can reserve bottom
 * content padding and never have its last row hidden under the bars.
 */
@Composable
internal fun DockedBottomBarsHost(
    queue: TransferQueueSnapshot,
    confirmState: BatchDownloadConfirmState?,
    snackbarHostState: SnackbarHostState,
    onOpenQueue: () -> Unit,
    onSelectScope: (TranslationDownloadScope) -> Unit,
    onSelectFormatPreference: (TranslationFormatPreference) -> Unit,
    onDismissConfirm: () -> Unit,
    onConfirm: () -> Unit,
    onBarsHeightChanged: (Int) -> Unit,
    modifier: Modifier = Modifier,
    onRetryItem: ((String) -> Unit)? = null
) {
    val colors = MaterialTheme.colorScheme
    val snackbar = snackbarHostState.currentSnackbarData
    val snackbarVisible = snackbar != null
    val slots = DockedBottomBarPolicy.orderedSlots(
        queueVisible = DockedBottomBarPolicy.queueBarVisible(queue),
        confirmVisible = DockedBottomBarPolicy.confirmCardVisible(confirmState),
        snackbarVisible = snackbarVisible
    )
    BoxWithConstraints(modifier = modifier.fillMaxWidth()) {
        // At extreme font scales or in a short split window, even the fixed controls plus
        // snackbar may exceed the cap. Scroll the stack in this case, measuring only the visible
        // extent for the inset. Give the nested estimate scroller a finite constraint.
        val minimum = ((if (confirmState != null) 184 else 0) +
            (if (DockedBarSlot.QUEUE_BAR in slots) 160 else 0) +
            (if (snackbarVisible) 112 else 0)).dp * LocalDensity.current.fontScale.coerceAtLeast(1f)
        val overflow = if (maxHeight < minimum) {
            // A timed undo must start in view, even when a tall estimate precedes it.
            // Give each new snackbar a bottom origin, preserving the order of the slots.
            val position = key(snackbar) { rememberScrollState() }
            val scroll = Modifier.verticalScroll(position, reverseScrolling = snackbarVisible)
            if (confirmState != null) scroll.heightIn(max = minimum) else scroll
        } else Modifier
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .onSizeChanged { onBarsHeightChanged(it.height) }
                .then(overflow)
        ) {
            slots.forEach { slot ->
                when (slot) {
                    DockedBarSlot.QUEUE_BAR -> TransferQueueBar(
                        snapshot = queue,
                        onOpen = onOpenQueue,
                        onRetryItem = onRetryItem
                    )
                    DockedBarSlot.CONFIRM_CARD -> confirmState?.let { confirm ->
                        BatchDownloadConfirmCard(
                            state = confirm,
                            onSelectScope = onSelectScope,
                            onSelectFormatPreference = onSelectFormatPreference,
                            onDismiss = onDismissConfirm,
                            onConfirm = onConfirm,
                            // Reserve measured queue and snackbar space before sizing the
                            // scrollable confirmation body, without filling unused space.
                            modifier = Modifier.fillMaxWidth().weight(1f, fill = false)
                        )
                    }
                    DockedBarSlot.SNACKBAR -> SnackbarHost(
                        hostState = snackbarHostState,
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(horizontal = 16.dp, vertical = 12.dp)
                    ) { data ->
                        Snackbar(
                            snackbarData = data,
                            shape = RectangleShape,
                            containerColor = colors.inverseSurface,
                            contentColor = colors.inverseOnSurface,
                            actionColor = colors.inversePrimary,
                            modifier = Modifier.testTag("docked_snackbar")
                        )
                    }
                }
            }
        }
    }
}

/**
 * The reader entry's copy-mismatch question: the configured local folder holds this PDF, but
 * Zotero's checksum says it is not the recorded copy.
 *
 * The buttons are decided by [localCopyMismatchActions], so a folder-only setup never sees the
 * OneDrive action. All three are 48dp tall here: the dialog is modal, so a mis-tap is the only
 * way to leave it, and the standard Material buttons are shorter than that target.
 */
@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun LocalCopyMismatchDialog(
    prompt: LocalCopyMismatchPrompt,
    onOpenAnyway: () -> Unit,
    onRedownload: () -> Unit,
    onDismiss: () -> Unit
) {
    val strings = rememberAppStrings()
    val colors = MaterialTheme.colorScheme
    val actions = localCopyMismatchActions(prompt.hasOneDriveSource)
    AlertDialog(
        onDismissRequest = onDismiss,
        title = {
            Text(
                text = strings[R.string.viewmodel_local_copy_mismatch_title],
                style = MaterialTheme.typography.titleMedium
            )
        },
        text = {
            // At 200% text the explanation is taller than an AlertDialog body; a scrollable body
            // keeps the three actions on screen while the whole text stays reachable.
            Box(
                modifier = Modifier
                    .heightIn(max = 320.dp)
                    .verticalScroll(rememberScrollState())
            ) {
                Text(
                    text = strings[R.string.viewmodel_local_copy_mismatch_body],
                    style = MaterialTheme.typography.bodySmall,
                    color = colors.onSurfaceVariant
                )
            }
        },
        confirmButton = {
            // One FlowRow rather than one Material button slot per action: three slots do not
            // exist, and this layout wraps instead of squeezing "改从 OneDrive 重新下载".
            FlowRow(
                horizontalArrangement = Arrangement.spacedBy(8.dp),
                verticalArrangement = Arrangement.spacedBy(4.dp)
            ) {
                TextButton(
                    onClick = onDismiss,
                    modifier = Modifier.heightIn(min = 48.dp)
                ) {
                    Text(strings[R.string.viewmodel_local_copy_mismatch_cancel])
                }
                if (LocalCopyMismatchAction.REDOWNLOAD_FROM_ONEDRIVE in actions) {
                    OutlinedButton(
                        onClick = onRedownload,
                        modifier = Modifier.heightIn(min = 48.dp)
                    ) {
                        Text(strings[R.string.viewmodel_local_copy_mismatch_redownload])
                    }
                }
                Button(
                    onClick = onOpenAnyway,
                    modifier = Modifier.heightIn(min = 48.dp)
                ) {
                    Text(strings[R.string.viewmodel_local_copy_mismatch_open_anyway])
                }
            }
        }
    )
}

@Composable
private fun ReaderOverlayFocusBoundary(
    kind: ReaderOverlayKind,
    isTopOverlay: Boolean,
    modifier: Modifier = Modifier,
    content: @Composable () -> Unit
) {
    val strings = rememberAppStrings()
    val paneTitle = ReaderOverlayFocusPolicy.paneTitle(kind, strings)
    OverlayAccessibilityBoundary(
        paneTitleText = paneTitle,
        isTopOverlay = isTopOverlay,
        modifier = modifier,
        content = content
    )
}

/**
 * Accessibility boundary shared by every full-screen overlay (both readers and Settings).
 *
 * The workspace stays composed underneath an overlay, so without this boundary TalkBack keeps
 * walking into the list/search field behind it. [isTopOverlay] is false when another overlay is
 * painted above this one: that subtree must leave the accessibility tree entirely.
 */
@Composable
private fun OverlayAccessibilityBoundary(
    paneTitleText: String,
    isTopOverlay: Boolean,
    modifier: Modifier = Modifier,
    content: @Composable () -> Unit
) {
    Box(
        modifier = modifier.then(
            if (isTopOverlay) {
                // One traversal group with an announced pane title is the explicit accessibility
                // boundary for the overlay: TalkBack enters/leaves it as a unit instead of walking
                // into the (semantically removed) workspace below.
                Modifier.semantics {
                    isTraversalGroup = true
                    paneTitle = paneTitleText
                }
            } else {
                // An overlay covered by another overlay must not stay reachable.
                Modifier.clearAndSetSemantics { }
            }
        )
    ) {
        content()
    }
}

@Composable
internal fun PdfSwitchDownloadOverlay(
    targetLabel: String,
    targetAttachmentKey: String,
    downloadState: DownloadState?,
    downloadWaitNotices: Map<String, DownloadWaitNotice>,
    fromLocalFolder: Boolean,
    onCancel: () -> Unit,
    modifier: Modifier = Modifier,
    paperTint: PdfPaperTint? = null,
    nightInvert: Boolean = false
) {
    val palette = PdfOverlayPalettePolicy.paletteFor(
        storedTint = paperTint,
        legacyNightInvert = nightInvert,
        appDarkTheme = LocalDarkTheme.current
    )
    val strings = rememberAppStrings()

    Surface(
        modifier = modifier.widthIn(max = 360.dp),
        shape = RectangleShape,
        color = palette.glassSurface,
        border = BorderStroke(1.dp, palette.border),
        shadowElevation = 0.dp
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 14.dp, vertical = 10.dp)
        ) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.SpaceBetween
            ) {
                val statusText = pdfSwitchDownloadWaitStatus(
                    targetAttachmentKey = targetAttachmentKey,
                    targetLabel = targetLabel,
                    downloadState = downloadState,
                    waitNotices = downloadWaitNotices,
                    fromLocalFolder = fromLocalFolder,
                    strings = strings
                )
                Text(
                    text = statusText,
                    style = MaterialTheme.typography.labelMedium.tabular(),
                    color = palette.textPrimary,
                    // The overlay appears over the reader without moving focus, so the transfer
                    // state/cancel recovery would otherwise never reach TalkBack. A polite live
                    // region announces the start, the progress bucket changes and cancellation.
                    modifier = Modifier
                        .weight(1f)
                        .semantics { liveRegion = LiveRegionMode.Polite }
                )
                Spacer(modifier = Modifier.width(8.dp))
                Box(
                    modifier = Modifier
                        // 48dp, not 36dp: the floating overlay is the only cancel affordance while
                        // a switch is downloading, and it must meet the touch-target minimum.
                        .size(48.dp)
                        .clip(RoundedCornerShape(2.dp))
                        .clickable(role = Role.Button, onClick = onCancel),
                    contentAlignment = Alignment.Center
                ) {
                    Icon(
                        imageVector = Icons.Rounded.Close,
                        contentDescription = strings[R.string.viewmodel_pdf_switch_cancel],
                        tint = palette.chromeSecondaryText,
                        modifier = Modifier.size(20.dp)
                    )
                }
            }

            Spacer(modifier = Modifier.height(7.dp))

            val progress = (downloadState as? DownloadState.Downloading)?.progress
            if (progress != null) {
                LinearProgressIndicator(
                    progress = { progress },
                    modifier = Modifier
                        .fillMaxWidth()
                        .height(3.dp),
                    color = palette.accent,
                    trackColor = palette.capsuleTrack
                )
            } else {
                LinearProgressIndicator(
                    modifier = Modifier
                        .fillMaxWidth()
                        .height(3.dp),
                    color = palette.accent,
                    trackColor = palette.capsuleTrack
                )
            }
        }
    }
}

private fun launchOneDriveSignIn(
    context: Context,
    viewModel: MainViewModel,
    clientId: String,
    useChooser: Boolean,
    strings: AppStrings
) {
    viewModel.buildOneDriveSignInIntentAsync(clientId) { prepared ->
        prepared.onSuccess { authIntent ->
            when (val result = OAuthBrowserLauncher.launch(context, authIntent, useChooser)) {
                is OAuthBrowserLauncher.LaunchResult.Launched ->
                    viewModel.onOneDriveAuthorizeLaunched(result.label)
                OAuthBrowserLauncher.LaunchResult.NoBrowser ->
                    viewModel.emitSnackbar(strings[R.string.viewmodel_onedrive_no_browser])
            }
        }.onFailure { err ->
            viewModel.emitSnackbar(err.message ?: strings[R.string.viewmodel_onedrive_launch_failed])
        }
    }
}
