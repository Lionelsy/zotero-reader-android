package io.github.lionelsy.zoteroreader.ui.list

import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.core.LinearEasing
import androidx.compose.animation.core.RepeatMode
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.infiniteRepeatable
import androidx.compose.animation.core.rememberInfiniteTransition
import androidx.compose.animation.core.tween
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.border
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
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
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.MenuBook
import androidx.compose.material.icons.automirrored.rounded.Notes
import androidx.compose.material.icons.automirrored.rounded.Sort
import androidx.compose.material.icons.rounded.Check
import androidx.compose.material.icons.rounded.Close
import androidx.compose.material.icons.rounded.CloudDone
import androidx.compose.material.icons.rounded.CloudDownload
import androidx.compose.material.icons.rounded.Description
import androidx.compose.material.icons.rounded.Menu
import androidx.compose.material.icons.rounded.MoreVert
import androidx.compose.material.icons.rounded.Search
import androidx.compose.material.icons.rounded.Settings
import androidx.compose.material.icons.rounded.Sync
import androidx.compose.material.icons.rounded.ViewSidebar
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.State
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.Layout
import androidx.compose.ui.layout.Placeable
import androidx.compose.ui.platform.LocalSoftwareKeyboardController
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Constraints
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import io.github.lionelsy.zoteroreader.R
import io.github.lionelsy.zoteroreader.data.db.ItemListRow
import io.github.lionelsy.zoteroreader.data.db.NoteSummaryRow
import io.github.lionelsy.zoteroreader.data.db.SyncStateEntity
import io.github.lionelsy.zoteroreader.data.onedrive.LocalMirrorStatus
import io.github.lionelsy.zoteroreader.domain.ItemSortOrder
import io.github.lionelsy.zoteroreader.domain.SyncProgress
import io.github.lionelsy.zoteroreader.ui.CollectionPrefetchState
import io.github.lionelsy.zoteroreader.ui.NavigationFilter
import io.github.lionelsy.zoteroreader.ui.StartupRuntimeState
import io.github.lionelsy.zoteroreader.ui.rememberAppStrings
import io.github.lionelsy.zoteroreader.ui.sidebar.FirstRunGuideCard
import io.github.lionelsy.zoteroreader.ui.sidebar.SearchLimitNotice
import io.github.lionelsy.zoteroreader.ui.sidebar.UiCopy
import io.github.lionelsy.zoteroreader.ui.theme.ZoteroStudyTheme
import io.github.lionelsy.zoteroreader.ui.theme.tabular

@Composable
fun ItemListPane(
    activeFilter: NavigationFilter,
    searchQuery: String,
    sortOrder: ItemSortOrder,
    items: List<ItemListRow>,
    notes: List<NoteSummaryRow>,
    selectedItemKey: String?,
    manualTagsByItem: Map<String, List<String>>,
    noteCountsByItem: Map<String, Int>,
    syncProgress: SyncProgress,
    prefetchState: CollectionPrefetchState?,
    hasZoteroConfigured: Boolean,
    showDrawerMenuButton: Boolean,
    showExpandSidebarButton: Boolean,
    showSelectionIndicator: Boolean,
    onOpenDrawerOrSidebar: () -> Unit,
    onSearchQueryChange: (String) -> Unit,
    onSortOrderChange: (ItemSortOrder) -> Unit,
    onSyncClick: () -> Unit,
    // Retries the FAILED run with its original type (full stays full); the top-bar action above
    // stays incremental. Required so no caller can silently degrade retry to incremental.
    onRetrySync: () -> Unit,
    // Stops the running sync from the progress strip. Required so no host can drop the action.
    onCancelSync: () -> Unit,
    // Drops the reminder of a "re-fetch everything" that did not complete. Non-null only while
    // that is what the error on record is (`MainViewModel.fullRefetchPending`): a routine sync
    // does not finish such a pull. Required (hosts with none pass null) to keep `modifier` first.
    onAbandonSync: (() -> Unit)?,
    onOpenSettings: () -> Unit,
    onClearFilterToAll: () -> Unit,
    // The scoped search bar's one-off "search the whole library" action: the host switches to
    // All Items and keeps the term (see MainViewModel.searchWholeLibrary).
    onSearchWholeLibrary: () -> Unit,
    onItemClick: (ItemListRow) -> Unit,
    onNoteClick: (NoteSummaryRow) -> Unit,
    onCancelPrefetch: () -> Unit,
    modifier: Modifier = Modifier,
    // Host-resolved first-run inputs. All defaulted so existing previews/tests keep compiling;
    // MainScreen supplies the real values.
    isOneDriveReady: Boolean = false,
    // Per-source truth for the first-run card. Null means the host did not resolve that source,
    // so the card must not infer it from the combined [isOneDriveReady] flag.
    localFolderStatus: LocalMirrorStatus? = null,
    oneDriveSignedIn: Boolean? = null,
    oneDriveClientIdConfigured: Boolean? = null,
    oneDriveSignInPending: Boolean = false,
    onOpenSettingsForZoteroKey: (() -> Unit)? = null,
    onOpenSettingsForOneDrive: (() -> Unit)? = null,
    // The first-run guide has a single "open settings" slot for its local-PDF path. Hosts pass
    // the direct SAF folder picker here so that button lands on the system chooser (the same
    // grant + ViewModel action as the Settings card) instead of the generic Settings root. Null
    // keeps the old generic Settings action for previews/tests.
    onSelectLocalFolder: (() -> Unit)? = null,
    onOpenExternalUrl: (String) -> Unit = {},
    itemListState: LazyListState = rememberLazyListState(),
    noteListState: LazyListState = rememberLazyListState(),
    // Debounced query used for the breadcrumb and empty-state wording, so the title does not
    // flicker on every keystroke. Defaults to the raw query for callers that do not debounce.
    appliedSearchQuery: String = searchQuery,
    // Authors a search hit matched that `creatorsSummary` cannot show, keyed by item key (see
    // `CreatorNames.matchedHiddenAuthor`). Hosts that do not compute it pass nothing.
    searchMatchedAuthors: Map<String, String> = emptyMap(),
    // False until the projection backing the current view has emitted once (cold-start skeleton).
    contentLoaded: Boolean = true,
    // Persisted sync state for wording such as "first sync" / "last synced"; see SyncCopy.
    syncState: SyncStateEntity? = null,
    // False until the first sync_state emission; distinguishes "still reading" from "no row yet".
    syncStateLoaded: Boolean = true,
    // Closing a note reader returns input focus to the exact card that opened it. The host sets
    // the key while the reader is open; null keeps the pane-level fallback for previews/tests.
    returnFocusNoteKey: String? = null,
    returnFocusNoteRequester: FocusRequester? = null,
    // False until settings/account binding lands: keeps credential-derived guide and empty states
    // off the first frames without changing the list projection's own contentLoaded contract.
    settingsLoaded: Boolean = true,
    // W3 list multi-select mode. Defaults keep previews and older hosts on the single-click path.
    selectionMode: Boolean = false,
    selectedItemKeys: Set<String> = emptySet(),
    onOpenSelectionMode: (() -> Unit)? = null,
    onEnterSelectionMode: ((String) -> Unit)? = null,
    onToggleItemSelection: (String) -> Unit = {},
    onExitSelectionMode: () -> Unit = {},
    onToggleSelectAllVisible: () -> Unit = {},
    onDownloadSelected: () -> Unit = {},
    // List-top continue-reading card (v1.3.0). Defaults keep previews/tests without the record
    // on the old layout; the host hides it in multi-select mode by passing null.
    continueReading: ContinueReadingUiState? = null,
    onContinueReading: () -> Unit = {},
    onDismissContinueReading: () -> Unit = {},
    // Bottom inset reserved for the docked transfer bars so the last list row can scroll clear
    // of them. Only scrollable content padding grows; the viewport itself is not squeezed.
    bottomContentInset: Dp = 0.dp,
    startupState: StartupRuntimeState = StartupRuntimeState.READY,
    onRetryStartup: (() -> Unit)? = null
) {
    val colors = MaterialTheme.colorScheme
    val extended = ZoteroStudyTheme.extendedColors
    val strings = rememberAppStrings()
    val isNotesView = activeFilter is NavigationFilter.AllNotes
    val searchLimit = UiCopy.searchLimitNotice(appliedSearchQuery)
    // The label belongs to a search only: rows from the previous term can still be on screen for
    // a frame after the query is cleared, so the query gates the map instead of the map alone.
    val matchedAuthors = if (appliedSearchQuery.isBlank() || searchLimit != SearchLimitNotice.None) {
        emptyMap()
    } else {
        searchMatchedAuthors
    }
    // "Recently Read" is preordered by recency and applyOrder never re-sorts it: a sort menu there
    // would only move the list to its top. Search results are sorted, so the choice comes back.
    val sortChoiceAvailable = offersSortChoice(activeFilter, appliedSearchQuery)
    val hasEverSynced: Boolean? = UiCopy.hasEverSynced(
        syncStateLoaded = syncStateLoaded,
        lastSyncTimestamp = syncState?.lastSyncTimestamp
    )
    val emptyCopy = UiCopy.emptyState(
        filter = activeFilter,
        isSearching = appliedSearchQuery.isNotBlank(),
        hasZoteroConfigured = hasZoteroConfigured,
        hasEverSynced = hasEverSynced,
        strings = strings,
        searchLimit = searchLimit
    )

    Column(
        modifier = modifier
            .fillMaxSize()
            .background(colors.background)
            .statusBarsPadding()
            .imePadding()
    ) {
        // Top Toolbar (uniform 58dp height aligned with Sidebar and Detail top bars)
        ListTopBar(
            searchQuery = searchQuery,
            sortOrder = sortOrder,
            isNotesView = isNotesView,
            sortChoiceAvailable = sortChoiceAvailable,
            isSyncing = syncProgress.isRunning,
            showDrawerMenuButton = showDrawerMenuButton,
            showExpandSidebarButton = showExpandSidebarButton,
            onOpenDrawerOrSidebar = onOpenDrawerOrSidebar,
            onSearchQueryChange = onSearchQueryChange,
            onSortOrderChange = onSortOrderChange,
            onSyncClick = onSyncClick,
            onOpenSettings = onOpenSettings,
            selectionMode = selectionMode,
            selectedCount = items.count { it.key in selectedItemKeys },
            allVisibleSelected = items.isNotEmpty() &&
                items.distinctBy { it.key }.all { it.key in selectedItemKeys },
            onOpenSelectionMode = onOpenSelectionMode,
            onExitSelectionMode = onExitSelectionMode,
            onToggleSelectAllVisible = onToggleSelectAllVisible,
            onDownloadSelected = onDownloadSelected
        )

        // Primary top-bar hairline aligned horizontally across all 3 panes on expanded screens.
        HorizontalDivider(thickness = 1.dp, color = extended.hairlineDivider)

        // Active Filter Breadcrumb + Count
        FilterContextBar(
            activeFilter = activeFilter,
            searchQuery = appliedSearchQuery,
            resultCount = if (contentLoaded && searchLimit == SearchLimitNotice.None) (if (isNotesView) notes.size else items.size) else null,
            onClearFilter = onClearFilterToAll,
            onSearchWholeLibrary = onSearchWholeLibrary
        )

        // Slim Sync / Prefetch Progress Strip
        // Hidden while startup failed: the strip also carries the persisted-error retry, and the
        // list pane must offer exactly one startup retry (StartupFailureBody) in that state.
        if (startupState != StartupRuntimeState.FAILED) {
            SyncBannerHost(
                syncProgress = syncProgress,
                syncState = syncState,
                prefetchState = prefetchState,
                onCancelPrefetch = onCancelPrefetch,
                onRetrySync = onRetrySync,
                onCancelSync = onCancelSync,
                onAbandonSync = onAbandonSync
            )
        }

        HorizontalDivider(thickness = 0.5.dp, color = extended.hairlineDivider)

        // Main Content Area
        when {
            startupState == StartupRuntimeState.FAILED && onRetryStartup != null -> {
                StartupFailureBody(
                    message = stringResource(R.string.viewmodel_startup_load_failed),
                    retryLabel = stringResource(R.string.viewmodel_action_retry),
                    onRetry = onRetryStartup,
                    modifier = Modifier.weight(1f).fillMaxWidth()
                )
            }
            // Cold start: show a static skeleton until the projection backing this view has
            // emitted once, so the first frame never flashes "welcome"/"no items yet". The same
            // skeleton covers the short gap before settings/account binding lands, because the
            // empty-state copy is credential-derived until then.
            !contentLoaded || (!settingsLoaded && items.isEmpty() && notes.isEmpty()) -> {
                ListSkeleton(
                    modifier = Modifier
                        .weight(1f)
                        .fillMaxWidth()
                )
            }

            // First run: the three-step guide replaces the library until the first successful
            // sync lands. It also covers "configured but never synced", where step 2 (sync now)
            // is the actionable next move; once `hasEverSynced` turns true the caller falls
            // through to the normal (possibly empty) library view.
            settingsLoaded && UiCopy.shouldShowFirstRunGuide(
                isLibraryEmpty = items.isEmpty() && notes.isEmpty(),
                isSearching = appliedSearchQuery.isNotBlank(),
                hasZoteroConfigured = hasZoteroConfigured,
                hasEverSynced = hasEverSynced,
                isAllItemsView = activeFilter == NavigationFilter.AllItems
            ) -> {
                FirstRunGuideCard(
                    hasZoteroConfigured = hasZoteroConfigured,
                    isOneDriveReady = isOneDriveReady,
                    syncProgress = syncProgress,
                    onSyncClick = onSyncClick,
                    onOpenSettingsForZoteroKey = onOpenSettingsForZoteroKey,
                    onOpenSettingsForOneDrive = onOpenSettingsForOneDrive,
                    onOpenExternalUrl = onOpenExternalUrl,
                    // The card's local-folder path reuses this slot. MainScreen passes the SAF
                    // picker (`onSelectLocalFolder`); path 1/3 always carry their dedicated
                    // callbacks there, so this only changes where the local-folder button lands.
                    onOpenSettings = onSelectLocalFolder ?: onOpenSettings,
                    hasEverSynced = hasEverSynced == true,
                    localFolderStatus = localFolderStatus,
                    oneDriveSignedIn = oneDriveSignedIn,
                    oneDriveClientIdConfigured = oneDriveClientIdConfigured,
                    oneDriveSignInPending = oneDriveSignInPending,
                    modifier = Modifier
                        .weight(1f)
                        .fillMaxWidth()
                )
            }

            isNotesView -> {
                if (notes.isEmpty()) {
                    EmptyListState(
                        title = emptyCopy.title,
                        subtitle = emptyCopy.subtitle,
                        modifier = Modifier
                            .weight(1f)
                            .fillMaxWidth()
                    )
                } else {
                    val uniqueNotes = remember(notes) { notes.distinctBy { it.key } }
                    LazyColumn(
                        state = noteListState,
                        modifier = Modifier
                            .weight(1f)
                            .fillMaxWidth()
                            .navigationBarsPadding()
                            .testTag("note_list"),
                        contentPadding = PaddingValues(start = 12.dp, top = 10.dp, end = 12.dp, bottom = 10.dp + bottomContentInset),
                        verticalArrangement = Arrangement.spacedBy(8.dp)
                    ) {
                        items(
                            items = uniqueNotes,
                            key = { "note_${it.key}" }
                        ) { entry ->
                            NoteListCard(
                                entry = entry,
                                onClick = { onNoteClick(entry) },
                                focusRequester = returnFocusNoteRequester
                                    ?.takeIf { entry.key == returnFocusNoteKey }
                            )
                        }
                    }
                }
            }

            items.isEmpty() -> {
                EmptyListState(
                    title = emptyCopy.title,
                    subtitle = emptyCopy.subtitle,
                    modifier = Modifier
                        .weight(1f)
                        .fillMaxWidth()
                )
            }

            else -> {
                val uniqueItems = remember(items) { items.distinctBy { it.key } }
                LazyColumn(
                    state = itemListState,
                    modifier = Modifier
                        .weight(1f)
                        .fillMaxWidth()
                        .navigationBarsPadding()
                        .testTag("item_list"),
                    contentPadding = PaddingValues(start = 12.dp, top = 10.dp, end = 12.dp, bottom = 10.dp + bottomContentInset),
                    verticalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    if (continueReading != null && !selectionMode) {
                        item(key = "continue_reading_card") {
                            ContinueReadingCard(
                                state = continueReading,
                                onContinue = onContinueReading,
                                onDismiss = onDismissContinueReading,
                                modifier = Modifier.fillMaxWidth()
                            )
                        }
                    }
                    items(
                        items = uniqueItems,
                        key = { "item_${it.key}" }
                    ) { item ->
                        // `null` when this host has no selection to show (the single-pane phone
                        // list): the card then stays a plain clickable instead of telling
                        // TalkBack "not selected" for every row.
                        val isSelected = if (showSelectionIndicator) selectedItemKey == item.key else null
                        // Cache on the looked-up value, never on the whole 1.5k/10k-entry map:
                        // `remember` compares keys with `==`, so a Map key would deep-compare the
                        // entire map for every visible card on every recomposition. Reusing the
                        // previous List instance lets strong skipping compare PaperListCard's
                        // unstable `List<String>` parameter by identity and skip the card.
                        val tags = manualTagsByItem[item.key].orEmpty()
                        val stableTags = remember(item.key, tags) { tags }
                        PaperListCard(
                            item = item,
                            manualTags = stableTags,
                            noteCount = noteCountsByItem[item.key] ?: 0,
                            matchedAuthor = matchedAuthors[item.key],
                            selected = if (selectionMode) null else isSelected,
                            batchSelected = if (selectionMode) item.key in selectedItemKeys else null,
                            onClick = { onItemClick(item) },
                            onToggleBatchSelection = { onToggleItemSelection(item.key) },
                            onLongClick = if (!selectionMode && onEnterSelectionMode != null) {
                                { onEnterSelectionMode(item.key) }
                            } else {
                                null
                            }
                        )
                    }
                }
            }
        }
    }
}

@Composable
private fun ListTopBar(
    searchQuery: String,
    sortOrder: ItemSortOrder,
    isNotesView: Boolean,
    sortChoiceAvailable: Boolean,
    isSyncing: Boolean,
    showDrawerMenuButton: Boolean,
    showExpandSidebarButton: Boolean,
    onOpenDrawerOrSidebar: () -> Unit,
    onSearchQueryChange: (String) -> Unit,
    onSortOrderChange: (ItemSortOrder) -> Unit,
    onSyncClick: () -> Unit,
    onOpenSettings: () -> Unit,
    selectionMode: Boolean,
    selectedCount: Int,
    allVisibleSelected: Boolean,
    onOpenSelectionMode: (() -> Unit)?,
    onExitSelectionMode: () -> Unit,
    onToggleSelectAllVisible: () -> Unit,
    onDownloadSelected: () -> Unit
) {
    val colors = MaterialTheme.colorScheme
    val strings = rememberAppStrings()
    if (selectionMode) {
        SelectionTopBar(
            selectedCount = selectedCount,
            allVisibleSelected = allVisibleSelected,
            onExitSelectionMode = onExitSelectionMode,
            onToggleSelectAllVisible = onToggleSelectAllVisible,
            onDownloadSelected = onDownloadSelected
        )
        return
    }
    // Search applies as the user types (debounced); the IME action only needs to dismiss the
    // keyboard so the results are not covered.
    val keyboardController = LocalSoftwareKeyboardController.current
    // The hint can be taller than the single-line field at large text, so a tap on the pill may
    // land outside the field. Request the field's focus from the pill's own hit area instead.
    val searchFocusRequester = remember { FocusRequester() }
    // Hoisted out of the semantics lambda: it is not a composable scope.
    val searchAccessibilityLabel = if (isNotesView) {
        stringResource(R.string.sidebar_list_search_accessibility_notes)
    } else {
        stringResource(R.string.sidebar_list_search_accessibility_items)
    }
    var sortMenuExpanded by remember { mutableStateOf(false) }
    var compactOverflowExpanded by remember { mutableStateOf(false) }

    // Hold the animation State instead of reading `.value` in composition: the angle is consumed
    // in the graphics layer (draw phase), so the top bar no longer recomposes every frame while a
    // sync is running.
    val syncAngle: State<Float>? = if (isSyncing) {
        val infiniteTransition = rememberInfiniteTransition(label = "sync_spin")
        infiniteTransition.animateFloat(
            initialValue = 0f,
            targetValue = 360f,
            animationSpec = infiniteRepeatable(
                animation = tween(durationMillis = 1000, easing = LinearEasing),
                repeatMode = RepeatMode.Restart
            ),
            label = "sync_angle"
        )
    } else {
        null
    }

    BoxWithConstraints(modifier = Modifier.fillMaxWidth()) {
        // When the list pane is narrow (e.g. Medium 2-pane split with menu button), fold
        // Sort + Settings into a single overflow button so the search box stays spacious.
        val foldSecondaryActions = maxWidth < 360.dp && (showDrawerMenuButton || showExpandSidebarButton)

        Row(
            modifier = Modifier
                .fillMaxWidth()
                // Grows with 200% font text instead of clipping the search line at a fixed 58dp.
                .heightIn(min = 58.dp)
                .padding(start = 8.dp, end = 6.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            if (showDrawerMenuButton || showExpandSidebarButton) {
                IconButton(
                    onClick = onOpenDrawerOrSidebar,
                    modifier = Modifier.size(48.dp)
                ) {
                    Icon(
                        imageVector = if (showExpandSidebarButton) Icons.Rounded.ViewSidebar else Icons.Rounded.Menu,
                        contentDescription = if (showExpandSidebarButton) {
                            stringResource(R.string.sidebar_list_action_expand_sidebar)
                        } else {
                            stringResource(R.string.sidebar_list_action_open_menu)
                        },
                        tint = colors.onSurface,
                        modifier = Modifier.size(21.dp)
                    )
                }
                Spacer(modifier = Modifier.width(2.dp))
            }

            // Rounded Pill Search Bar
            Surface(
                modifier = Modifier
                    .weight(1f)
                    // bodyMedium's line height doubles at 200% font scale; a fixed 48dp capsule
                    // would clip it, so 48dp stays only as the minimum touch height.
                    .heightIn(min = 48.dp)
                    // The hint may wrap to three lines while the field stays one line, so a tap on
                    // the hint's upper or lower line used to land on no input node. The field and
                    // the clear button consume their own taps; everything else in the pill focuses
                    // the field.
                    .pointerInput(searchFocusRequester) {
                        detectTapGestures { searchFocusRequester.requestFocus() }
                    },
                shape = CircleShape,
                color = colors.surfaceVariant
            ) {
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(start = 12.dp, end = 4.dp),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Icon(
                        imageVector = Icons.Rounded.Search,
                        contentDescription = null,
                        tint = colors.onSurfaceVariant,
                        modifier = Modifier.size(17.dp)
                    )
                    Spacer(modifier = Modifier.width(8.dp))
                    Box(
                        modifier = Modifier.weight(1f),
                        // The hint may wrap, so keep the one-line field centered in the taller
                        // box instead of leaving it at the top.
                        contentAlignment = Alignment.CenterStart
                    ) {
                        if (searchQuery.isEmpty()) {
                            Text(
                                text = if (isNotesView) {
                                    stringResource(R.string.sidebar_list_search_hint_notes)
                                } else {
                                    stringResource(R.string.sidebar_list_search_hint_items)
                                },
                                style = MaterialTheme.typography.bodySmall,
                                color = colors.onSurfaceVariant,
                                // Wraps instead of being cut off: at 200% text the whole hint no
                                // longer fits beside the 48dp actions, and the shortened string is
                                // meant to be read whole wherever it fits. Three lines hold it on
                                // the panes from 320dp up; in the 308dp two-pane list the third
                                // line is still ellipsized at 200% text.
                                maxLines = 3,
                                overflow = TextOverflow.Ellipsis
                            )
                        }
                        BasicTextField(
                            value = searchQuery,
                            onValueChange = onSearchQueryChange,
                            singleLine = true,
                            keyboardOptions = KeyboardOptions(imeAction = ImeAction.Search),
                            keyboardActions = KeyboardActions(
                                onSearch = { keyboardController?.hide() }
                            ),
                            textStyle = MaterialTheme.typography.bodyMedium.copy(color = colors.onSurface),
                            cursorBrush = SolidColor(colors.primary),
                            modifier = Modifier
                                .fillMaxWidth()
                                .focusRequester(searchFocusRequester)
                                // The placeholder is a sibling Text, not part of the field, so
                                // TalkBack announced only "文本输入框". Name the field explicitly.
                                .semantics { contentDescription = searchAccessibilityLabel }
                        )
                    }
                    if (searchQuery.isNotEmpty()) {
                        Box(
                            modifier = Modifier
                                .size(48.dp)
                                .clip(CircleShape)
                                .clickable { onSearchQueryChange("") },
                            contentAlignment = Alignment.Center
                        ) {
                            Icon(
                                imageVector = Icons.Rounded.Close,
                                contentDescription = stringResource(R.string.sidebar_list_action_clear_search),
                                tint = colors.onSurfaceVariant,
                                modifier = Modifier.size(17.dp)
                            )
                        }
                    } else {
                        Spacer(modifier = Modifier.width(8.dp))
                    }
                }
            }

            Spacer(modifier = Modifier.width(2.dp))

            if (foldSecondaryActions) {
                // Sync Button
                IconButton(
                    onClick = onSyncClick,
                    enabled = !isSyncing,
                    modifier = Modifier.size(48.dp)
                ) {
                    Icon(
                        imageVector = Icons.Rounded.Sync,
                        contentDescription = if (isSyncing) {
                            stringResource(R.string.sidebar_list_action_sync_running_compact)
                        } else {
                            stringResource(R.string.sidebar_list_action_sync_compact)
                        },
                        tint = if (isSyncing) colors.primary else colors.onSurfaceVariant,
                        modifier = Modifier
                            .size(20.dp)
                            .graphicsLayer { rotationZ = syncAngle?.value ?: 0f }
                    )
                }

                // Overflow combining Sort & Settings
                Box {
                    IconButton(
                        onClick = { compactOverflowExpanded = true },
                        modifier = Modifier.size(48.dp)
                    ) {
                        Icon(
                            imageVector = Icons.Rounded.MoreVert,
                            // Name what the menu actually holds: without a sort entry it is Settings.
                            contentDescription = if (sortChoiceAvailable) {
                                stringResource(R.string.sidebar_list_action_sort_and_settings)
                            } else {
                                stringResource(R.string.sidebar_list_action_settings_compact)
                            },
                            tint = colors.onSurfaceVariant,
                            modifier = Modifier.size(20.dp)
                        )
                    }
                    DropdownMenu(
                        expanded = compactOverflowExpanded,
                        onDismissRequest = { compactOverflowExpanded = false }
                    ) {
                        if (sortChoiceAvailable) {
                            ItemSortOrder.entries.forEach { order ->
                                DropdownMenuItem(
                                    text = {
                                        Text(
                                            text = stringResource(
                                                R.string.sidebar_list_sort_menu_title,
                                                order.label(strings)
                                            ),
                                            style = MaterialTheme.typography.bodyMedium,
                                            fontWeight = if (order == sortOrder) FontWeight.SemiBold else FontWeight.Normal,
                                            color = if (order == sortOrder) colors.primary else colors.onSurface
                                        )
                                    },
                                    trailingIcon = if (order == sortOrder) {
                                        {
                                            Icon(
                                                imageVector = Icons.Rounded.Check,
                                                contentDescription = null,
                                                tint = colors.primary,
                                                modifier = Modifier.size(16.dp)
                                            )
                                        }
                                    } else null,
                                    onClick = {
                                        compactOverflowExpanded = false
                                        onSortOrderChange(order)
                                    }
                                )
                            }
                            HorizontalDivider(modifier = Modifier.padding(vertical = 4.dp))
                        }
                        if (!isNotesView && onOpenSelectionMode != null) {
                            DropdownMenuItem(
                                text = {
                                    Text(
                                        text = stringResource(R.string.list_batch_action_enter),
                                        style = MaterialTheme.typography.bodyMedium
                                    )
                                },
                                leadingIcon = {
                                    Icon(
                                        imageVector = Icons.Rounded.CloudDownload,
                                        contentDescription = null,
                                        modifier = Modifier.size(18.dp)
                                    )
                                },
                                onClick = {
                                    compactOverflowExpanded = false
                                    onOpenSelectionMode()
                                }
                            )
                        }
                        DropdownMenuItem(
                            text = {
                                Text(
                                    text = stringResource(R.string.sidebar_list_action_settings_compact),
                                    style = MaterialTheme.typography.bodyMedium
                                )
                            },
                            leadingIcon = {
                                Icon(
                                    imageVector = Icons.Rounded.Settings,
                                    contentDescription = null,
                                    modifier = Modifier.size(18.dp)
                                )
                            },
                            onClick = {
                                compactOverflowExpanded = false
                                onOpenSettings()
                            }
                        )
                    }
                }
            } else {
                // Sort Button. It exists only where there is something to sort, so the remaining
                // Settings button keeps its own description and never has to speak for a menu.
                if (sortChoiceAvailable) {
                    Box {
                        IconButton(
                            onClick = { sortMenuExpanded = true },
                            modifier = Modifier.size(48.dp)
                        ) {
                            Icon(
                                imageVector = Icons.AutoMirrored.Rounded.Sort,
                                contentDescription = stringResource(R.string.sidebar_list_action_sort),
                                tint = colors.onSurfaceVariant,
                                modifier = Modifier.size(20.dp)
                            )
                        }
                        DropdownMenu(
                            expanded = sortMenuExpanded,
                            onDismissRequest = { sortMenuExpanded = false }
                        ) {
                            ItemSortOrder.entries.forEach { order ->
                                DropdownMenuItem(
                                    text = {
                                        Text(
                                            text = order.label(strings),
                                            style = MaterialTheme.typography.bodyMedium,
                                            fontWeight = if (order == sortOrder) FontWeight.SemiBold else FontWeight.Normal,
                                            color = if (order == sortOrder) colors.primary else colors.onSurface
                                        )
                                    },
                                    trailingIcon = if (order == sortOrder) {
                                        {
                                            Icon(
                                                imageVector = Icons.Rounded.Check,
                                                contentDescription = null,
                                                tint = colors.primary,
                                                modifier = Modifier.size(16.dp)
                                            )
                                        }
                                    } else null,
                                    onClick = {
                                        sortMenuExpanded = false
                                        onSortOrderChange(order)
                                    }
                                )
                            }
                        }
                    }
                }

                // Sync Button with smooth rotation
                IconButton(
                    onClick = onSyncClick,
                    enabled = !isSyncing,
                    modifier = Modifier.size(48.dp)
                ) {
                    Icon(
                        imageVector = Icons.Rounded.Sync,
                        contentDescription = if (isSyncing) {
                            stringResource(R.string.sidebar_list_action_sync_running)
                        } else {
                            stringResource(R.string.sidebar_list_action_sync)
                        },
                        tint = if (isSyncing) colors.primary else colors.onSurfaceVariant,
                        modifier = Modifier
                            .size(20.dp)
                            .graphicsLayer { rotationZ = syncAngle?.value ?: 0f }
                    )
                }

                // Batch selection entry (also available through long press on any row)
                if (!isNotesView && onOpenSelectionMode != null) {
                    IconButton(
                        onClick = onOpenSelectionMode,
                        modifier = Modifier.size(48.dp)
                    ) {
                        Icon(
                            imageVector = Icons.Rounded.CloudDownload,
                            contentDescription = stringResource(R.string.list_batch_action_enter),
                            tint = colors.onSurfaceVariant,
                            modifier = Modifier.size(20.dp)
                        )
                    }
                }

                // Settings Button
                IconButton(
                    onClick = onOpenSettings,
                    modifier = Modifier.size(48.dp)
                ) {
                    Icon(
                        imageVector = Icons.Rounded.Settings,
                        contentDescription = stringResource(R.string.sidebar_list_action_settings),
                        tint = colors.onSurfaceVariant,
                        modifier = Modifier.size(20.dp)
                    )
                }
            }
        }
    }
}

@Composable
private fun SelectionTopBar(
    selectedCount: Int,
    allVisibleSelected: Boolean,
    onExitSelectionMode: () -> Unit,
    onToggleSelectAllVisible: () -> Unit,
    onDownloadSelected: () -> Unit
) {
    val colors = MaterialTheme.colorScheme
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .heightIn(min = 58.dp)
            .padding(start = 4.dp, end = 6.dp),
        verticalAlignment = Alignment.CenterVertically
    ) {
        IconButton(
            onClick = onExitSelectionMode,
            modifier = Modifier.size(48.dp)
        ) {
            Icon(
                imageVector = Icons.Rounded.Close,
                contentDescription = stringResource(R.string.list_batch_action_exit_selection),
                tint = colors.onSurface,
                modifier = Modifier.size(21.dp)
            )
        }
        Text(
            text = stringResource(R.string.list_batch_selection_count, selectedCount),
            style = MaterialTheme.typography.titleSmall,
            color = colors.onSurface,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
            modifier = Modifier
                .weight(1f)
                .padding(horizontal = 4.dp)
        )
        IconButton(
            onClick = onToggleSelectAllVisible,
            modifier = Modifier.size(48.dp)
        ) {
            Icon(
                imageVector = Icons.Rounded.Check,
                contentDescription = if (allVisibleSelected) {
                    stringResource(R.string.list_batch_action_deselect_all)
                } else {
                    stringResource(R.string.list_batch_action_select_all)
                },
                tint = if (allVisibleSelected) colors.primary else colors.onSurfaceVariant,
                modifier = Modifier.size(20.dp)
            )
        }
        TextButton(
            onClick = onDownloadSelected,
            enabled = selectedCount > 0,
            modifier = Modifier.heightIn(min = 48.dp)
        ) {
            Text(stringResource(R.string.list_batch_action_download))
        }
    }
}

@Composable
private fun FilterContextBar(
    activeFilter: NavigationFilter,
    searchQuery: String,
    resultCount: Int?,
    onClearFilter: () -> Unit,
    onSearchWholeLibrary: () -> Unit
) {
    val colors = MaterialTheme.colorScheme
    val strings = rememberAppStrings()
    val isSearching = searchQuery.isNotBlank()
    val hasNonRootFilter = activeFilter != NavigationFilter.AllItems
    // The title says what the search currently covers. Every searched non-root view can widen
    // to All Items; All Items itself is already the whole library and has nothing to widen to.
    val scopedSearch = isSearching && isSearchScopedToView(activeFilter)
    val showsWholeLibraryAction = shouldOfferWholeLibraryAction(activeFilter, searchQuery)
    val titleText = when {
        isSearching && activeFilter is NavigationFilter.AllNotes ->
            stringResource(R.string.sidebar_list_search_title_notes, searchQuery.trim())
        scopedSearch ->
            stringResource(
                R.string.sidebar_list_search_title_with_filter,
                searchQuery.trim(),
                activeFilter.displayTitle(strings)
            )
        isSearching ->
            stringResource(R.string.sidebar_list_search_title, searchQuery.trim())
        else ->
            activeFilter.displayTitle(strings)
    }
    val showReset = hasNonRootFilter

    Row(
        modifier = Modifier
            .fillMaxWidth()
            .heightIn(min = 38.dp)
            .padding(start = 14.dp, end = 8.dp, top = 2.dp, bottom = 2.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.SpaceBetween
    ) {
        Row(
            verticalAlignment = Alignment.CenterVertically,
            modifier = Modifier.weight(1f)
        ) {
            Text(
                text = titleText,
                style = MaterialTheme.typography.titleSmall.copy(fontWeight = FontWeight.SemiBold),
                color = colors.onBackground,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
                modifier = Modifier.weight(1f, fill = false)
            )
            if (resultCount != null) {
                Spacer(modifier = Modifier.width(8.dp))
                Text(
                    text = "$resultCount",
                    style = MaterialTheme.typography.labelMedium.tabular(),
                    color = colors.onSurfaceVariant
                )
            }
        }

        Row(
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(2.dp)
        ) {
            if (showsWholeLibraryAction) {
                FilterContextAction(
                    text = stringResource(R.string.sidebar_list_action_search_whole_library),
                    onClick = onSearchWholeLibrary
                )
            }
            if (showReset) {
                FilterContextAction(
                    text = stringResource(R.string.sidebar_list_action_back_to_all),
                    onClick = onClearFilter
                )
            }
        }
    }
}

@Composable
private fun FilterContextAction(text: String, onClick: () -> Unit) {
    val colors = MaterialTheme.colorScheme
    Box(
        modifier = Modifier
            .heightIn(min = 48.dp)
            .clip(RoundedCornerShape(8.dp))
            .clickable(onClick = onClick)
            .padding(horizontal = 10.dp, vertical = 6.dp),
        contentAlignment = Alignment.Center
    ) {
        Text(
            text = text,
            style = MaterialTheme.typography.labelMedium,
            color = colors.primary
        )
    }
}

@Composable
private fun SyncBannerHost(
    syncProgress: SyncProgress,
    syncState: SyncStateEntity?,
    prefetchState: CollectionPrefetchState?,
    onCancelPrefetch: () -> Unit,
    onRetrySync: () -> Unit,
    onCancelSync: () -> Unit,
    onAbandonSync: (() -> Unit)?
) {
    val colors = MaterialTheme.colorScheme
    val strings = rememberAppStrings()
    val running = syncProgress.isRunning
    // A failed sync keeps its sanitized lastError until a run clears it. Surface it in the list
    // pane too (not only in a transient snackbar / the sidebar drawer). The error of an
    // unfinished "re-fetch everything" survives a routine sync that succeeds; only a retry that
    // completes the pull or dropping it takes it off.
    val persistedError = syncState?.lastError?.takeIf { it.isNotBlank() }
    AnimatedVisibility(visible = running || prefetchState != null || persistedError != null) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .background(colors.surfaceContainerLow)
        ) {
            if (running) {
                // Wording comes from the shared vocabulary (SyncCopy); this strip only picks the
                // first-sync wording, which depends on whether a successful sync is on record.
                val hasSyncedBefore = (syncState?.lastSyncTimestamp ?: 0L) > 0L
                val banner = remember(syncProgress, hasSyncedBefore, strings) {
                    resolveListSyncBanner(syncProgress, hasSyncedBefore, strings)
                }
                ListSyncStrip(state = banner, onCancelSync = onCancelSync)
            } else if (persistedError != null) {
                SyncErrorStrip(message = persistedError, onRetry = onRetrySync, onAbandon = onAbandonSync)
            }
            if (prefetchState != null) {
                PrefetchProgressRow(
                    prefetchState = prefetchState,
                    onCancelPrefetch = onCancelPrefetch
                )
            }
        }
    }
}

/**
 * Persistent error strip with an explicit retry action.
 *
 * With [onAbandon] the error is that of a "re-fetch everything" that did not complete, which no
 * routine sync finishes: the user then has a way to stop being reminded of it. The message takes
 * the whole width and the actions go under it, "Retry" last as the primary one. Without it the
 * message and "Retry" share one line, as before.
 */
@Composable
@OptIn(ExperimentalLayoutApi::class)
private fun SyncErrorStrip(
    message: String,
    onRetry: () -> Unit,
    onAbandon: (() -> Unit)? = null
) {
    val colors = MaterialTheme.colorScheme
    if (onAbandon == null) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 14.dp, vertical = 6.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(8.dp)
        ) {
            Text(
                text = message,
                style = MaterialTheme.typography.labelSmall,
                color = colors.error,
                maxLines = 2,
                overflow = TextOverflow.Ellipsis,
                modifier = Modifier.weight(1f)
            )
            SyncStripAction(
                label = stringResource(R.string.sidebar_list_action_retry),
                onClick = onRetry,
                color = colors.primary
            )
        }
        return
    }
    Column(
        modifier = Modifier
            .fillMaxWidth()
            .padding(horizontal = 14.dp, vertical = 6.dp)
    ) {
        Text(
            text = message,
            style = MaterialTheme.typography.labelSmall,
            color = colors.error,
            maxLines = 3,
            overflow = TextOverflow.Ellipsis
        )
        // FlowRow, not Row: at a large font scale in a narrow list pane the two labels do not
        // fit on one line, and a Row would hand the first label the whole width.
        FlowRow(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(4.dp, Alignment.End)
        ) {
            SyncStripAction(
                label = stringResource(R.string.sidebar_list_action_abandon_refetch),
                onClick = onAbandon,
                color = colors.onSurfaceVariant
            )
            SyncStripAction(
                label = stringResource(R.string.sidebar_list_action_retry),
                onClick = onRetry,
                color = colors.primary
            )
        }
    }
}

/** Text action of a strip under the list's top bar: a 48dp touch target around a short label. */
@Composable
internal fun SyncStripAction(
    label: String,
    onClick: () -> Unit,
    color: Color
) {
    Box(
        modifier = Modifier
            .heightIn(min = 48.dp)
            .clip(RoundedCornerShape(6.dp))
            .clickable(onClick = onClick)
            .padding(horizontal = 10.dp, vertical = 6.dp),
        contentAlignment = Alignment.Center
    ) {
        Text(
            text = label,
            style = MaterialTheme.typography.labelMedium,
            color = color
        )
    }
}

/** Offline prefetch progress (secondary/teal role, never used for Zotero sync). */
@Composable
private fun PrefetchProgressRow(
    prefetchState: CollectionPrefetchState,
    onCancelPrefetch: () -> Unit
) {
    val colors = MaterialTheme.colorScheme
    val fraction = if (prefetchState.total > 0) {
        (prefetchState.completed.toFloat() / prefetchState.total.toFloat()).coerceIn(0f, 1f)
    } else null

    if (fraction != null) {
        LinearProgressIndicator(
            progress = { fraction },
            modifier = Modifier
                .fillMaxWidth()
                .height(2.dp),
            color = colors.secondary,
            trackColor = colors.secondaryContainer
        )
    } else {
        LinearProgressIndicator(
            modifier = Modifier
                .fillMaxWidth()
                .height(2.dp),
            color = colors.secondary,
            trackColor = colors.secondaryContainer
        )
    }

    Row(
        modifier = Modifier
            .fillMaxWidth()
            .padding(horizontal = 14.dp, vertical = 5.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.SpaceBetween
    ) {
        Text(
            text = stringResource(
                R.string.sidebar_list_prefetch_progress,
                prefetchState.collectionName,
                prefetchState.completed,
                prefetchState.total
            ),
            style = MaterialTheme.typography.labelSmall.tabular(),
            color = colors.secondary,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
            modifier = Modifier.weight(1f)
        )
        Box(
            modifier = Modifier
                .heightIn(min = 48.dp)
                .clip(RoundedCornerShape(6.dp))
                .clickable(onClick = onCancelPrefetch)
                .padding(horizontal = 10.dp, vertical = 6.dp),
            contentAlignment = Alignment.Center
        ) {
            Text(
                text = stringResource(R.string.sidebar_list_action_cancel_prefetch),
                style = MaterialTheme.typography.labelMedium,
                color = colors.onSurfaceVariant
            )
        }
    }
}

@OptIn(ExperimentalFoundationApi::class)
@Composable
private fun PaperListCard(
    item: ItemListRow,
    manualTags: List<String>,
    noteCount: Int,
    matchedAuthor: String?,
    // Whether this card is the one open in the detail pane. Null in a host that highlights
    // nothing (the single-pane list), which is what keeps the card free of a selection state.
    selected: Boolean?,
    onClick: () -> Unit,
    // Non-null only while batch multi-select mode is active; then the card is a Checkbox toggle
    // and never opens the detail pane.
    batchSelected: Boolean? = null,
    onToggleBatchSelection: () -> Unit = onClick,
    onLongClick: (() -> Unit)? = null
) {
    val colors = MaterialTheme.colorScheme
    val extended = ZoteroStudyTheme.extendedColors
    val untitledLabel = stringResource(R.string.sidebar_list_item_untitled)
    val longClickLabel = stringResource(R.string.list_batch_item_long_click)
    // Hoisted: the semantics blocks below are not composable scopes.
    val unreadDescription = stringResource(R.string.sidebar_list_item_unread)
    val cachedPdfDescription = stringResource(R.string.sidebar_list_cached_pdf_accessibility)
    val matchedAuthorLabel = matchedAuthor?.let {
        stringResource(R.string.sidebar_list_search_matched_author, it)
    }

    val isOpen = selected == true && batchSelected == null
    val isSelectedVisual = isOpen || batchSelected == true
    val cardBg = if (isSelectedVisual) extended.selectedCardBackground else colors.surface
    val cardShape = MaterialTheme.shapes.large

    val interactionModifier = when {
        batchSelected != null -> Modifier.selectable(
            selected = batchSelected,
            role = Role.Checkbox,
            onClick = onToggleBatchSelection
        )
        selected != null -> Modifier
            .combinedClickable(
                onClick = onClick,
                onLongClick = onLongClick,
                onLongClickLabel = if (onLongClick != null) longClickLabel else null
            )
            .semantics { this.selected = selected }
        else -> Modifier.combinedClickable(
            onClick = onClick,
            onLongClick = onLongClick,
            onLongClickLabel = if (onLongClick != null) longClickLabel else null
        )
    }

    Surface(
        modifier = Modifier
            .fillMaxWidth()
            .testTag("item_card_${item.key}")
            .clip(cardShape)
            .then(interactionModifier),
        shape = cardShape,
        color = cardBg,
        shadowElevation = 0.dp
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .padding(
                    start = 14.dp,
                    end = 14.dp,
                    top = 12.dp,
                    bottom = 11.dp
                )
        ) {
            // Title Row with subtle unread indicator dot
            Row(
                verticalAlignment = Alignment.Top,
                modifier = Modifier.fillMaxWidth()
            ) {
                if (!item.isRead) {
                    Box(
                        modifier = Modifier
                            .padding(top = 7.dp, end = 7.dp)
                            .size(6.dp)
                            .clip(CircleShape)
                            .background(extended.unreadDot)
                            .semantics { contentDescription = unreadDescription }
                    )
                }
                Text(
                    text = item.title.ifBlank { untitledLabel },
                    style = MaterialTheme.typography.titleMedium,
                    color = colors.onSurface,
                    maxLines = 2,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.weight(1f)
                )
                if (batchSelected != null) {
                    Spacer(modifier = Modifier.width(8.dp))
                    Box(
                        modifier = Modifier
                            .padding(top = 2.dp)
                            .size(22.dp)
                            .clip(CircleShape)
                            .background(
                                if (batchSelected) colors.primary else Color.Transparent
                            )
                            .border(
                                width = 1.5.dp,
                                color = if (batchSelected) colors.primary else colors.outline,
                                shape = CircleShape
                            ),
                        contentAlignment = Alignment.Center
                    ) {
                        if (batchSelected) {
                            Icon(
                                imageVector = Icons.Rounded.Check,
                                contentDescription = null,
                                tint = colors.onPrimary,
                                modifier = Modifier.size(14.dp)
                            )
                        }
                    }
                }
            }

            // Metadata Line: First Author · Year · Venue/Publication · matched author (search only)
            val metaLine = buildMetadataLine(item, matchedAuthorLabel)
            if (metaLine.isNotEmpty()) {
                Spacer(modifier = Modifier.height(5.dp))
                Text(
                    text = metaLine,
                    style = MaterialTheme.typography.bodySmall.tabular(),
                    color = colors.onSurfaceVariant,
                    // A second line keeps the matched author visible when the summary and venue
                    // already fill the first one; without a search it stays a single line.
                    maxLines = if (matchedAuthorLabel == null) 1 else 2,
                    overflow = TextOverflow.Ellipsis
                )
            }

            // Footer: up to 3 manual tags + compact status badges (Bilingual, Cached, Notes)
            val displayedTags = manualTags.take(3)
            val hasStatusBadges = item.hasBilingualDualPdf || item.hasCachedPdf || noteCount > 0 || item.hasPdfAttachment

            if (displayedTags.isNotEmpty() || hasStatusBadges) {
                Spacer(modifier = Modifier.height(9.dp))
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.SpaceBetween
                ) {
                    // Left: Manual Tag Micro-Chips (single-pass Layout, never SubcomposeLayout)
                    if (displayedTags.isNotEmpty()) {
                        BoundedTagChipRow(
                            manualTags = manualTags,
                            modifier = Modifier.weight(1f)
                        )
                    } else {
                        Spacer(modifier = Modifier.weight(1f))
                    }

                    Spacer(modifier = Modifier.width(8.dp))

                    // Right: Minimal Editorial Status Indicators
                    Row(
                        horizontalArrangement = Arrangement.spacedBy(6.dp),
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        if (item.hasBilingualDualPdf) {
                            Surface(
                                shape = CircleShape,
                                color = extended.bilingualBadgeBg
                            ) {
                                Text(
                                    text = stringResource(R.string.sidebar_list_badge_bilingual),
                                    style = MaterialTheme.typography.labelSmall.copy(fontWeight = FontWeight.SemiBold),
                                    color = extended.bilingualBadgeText,
                                    modifier = Modifier.padding(horizontal = 6.dp, vertical = 1.5.dp)
                                )
                            }
                        }

                        if (noteCount > 0) {
                            Row(
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.spacedBy(2.dp)
                            ) {
                                Icon(
                                    imageVector = Icons.AutoMirrored.Rounded.Notes,
                                    contentDescription = pluralStringResource(
                                        R.plurals.sidebar_list_note_count,
                                        noteCount,
                                        noteCount
                                    ),
                                    tint = colors.onSurfaceVariant,
                                    modifier = Modifier.size(13.dp)
                                )
                                Text(
                                    text = noteCount.toString(),
                                    style = MaterialTheme.typography.labelSmall.tabular(),
                                    color = colors.onSurfaceVariant
                                )
                            }
                        }

                        if (item.hasCachedPdf) {
                            Surface(
                                shape = RoundedCornerShape(6.dp),
                                color = extended.cachedBadgeBg,
                                modifier = Modifier.semantics {
                                    contentDescription = cachedPdfDescription
                                }
                            ) {
                                Row(
                                    modifier = Modifier.padding(horizontal = 5.dp, vertical = 1.5.dp),
                                    verticalAlignment = Alignment.CenterVertically,
                                    horizontalArrangement = Arrangement.spacedBy(2.dp)
                                ) {
                                    Icon(
                                        imageVector = Icons.Rounded.CloudDone,
                                        contentDescription = null,
                                        tint = extended.cachedBadgeIcon,
                                        modifier = Modifier.size(11.dp)
                                    )
                                    Text(
                                        text = stringResource(R.string.sidebar_list_badge_offline),
                                        style = MaterialTheme.typography.labelSmall.copy(fontWeight = FontWeight.Medium),
                                        color = extended.cachedBadgeText
                                    )
                                }
                            }
                        } else if (item.hasPdfAttachment) {
                            Icon(
                                imageVector = Icons.Rounded.Description,
                                contentDescription = stringResource(
                                    R.string.sidebar_list_pdf_not_cached_accessibility
                                ),
                                tint = colors.onSurfaceVariant,
                                modifier = Modifier.size(14.dp)
                            )
                        }
                    }
                }
            }
        }
    }
}

/**
 * Single-pass custom [Layout] for manual tag micro-chips.
 * Replaces [BoxWithConstraints] (SubcomposeLayout) so intrinsic measurements from any ancestor
 * can never trigger IllegalStateException.
 */
@Composable
private fun BoundedTagChipRow(
    manualTags: List<String>,
    modifier: Modifier = Modifier
) {
    val colors = MaterialTheme.colorScheme
    val displayedTags = manualTags.take(3)
    if (displayedTags.isEmpty()) return

    // Pre-emit up to 3 tag chips plus up to 3 candidate overflow labels (+N for visible=1,2,3)
    val overflowCounts = remember(manualTags.size, displayedTags.size) {
        (1..displayedTags.size).map { visible -> (manualTags.size - visible).coerceAtLeast(0) }
    }

    Layout(
        modifier = modifier,
        content = {
            displayedTags.forEach { tag ->
                Surface(
                    shape = MaterialTheme.shapes.extraSmall,
                    color = colors.surfaceVariant
                ) {
                    Text(
                        text = tag,
                        style = MaterialTheme.typography.labelSmall,
                        color = colors.onSurfaceVariant,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                        modifier = Modifier.padding(horizontal = 6.dp, vertical = 2.dp)
                    )
                }
            }
            overflowCounts.forEach { overflow ->
                Text(
                    text = if (overflow > 0) "+$overflow" else "",
                    style = MaterialTheme.typography.labelSmall.tabular(),
                    color = colors.onSurfaceVariant,
                    maxLines = 1
                )
            }
        }
    ) { measurables, constraints ->
        val tagCount = displayedTags.size
        val maxWidthPx = if (constraints.hasBoundedWidth) constraints.maxWidth else 600.dp.roundToPx()
        val gapPx = 5.dp.roundToPx()
        val minChipPx = 44.dp.roundToPx()
        val slotPx = 62.dp.roundToPx().coerceAtLeast(1)
        val reserveOverflowPx = 34.dp.roundToPx()

        val maxVisible = ((maxWidthPx + gapPx) / slotPx).coerceIn(1, tagCount)
        val overflowCount = (manualTags.size - maxVisible).coerceAtLeast(0)
        val hasOverflow = overflowCount > 0
        val totalGapsPx = gapPx * (maxVisible - 1 + if (hasOverflow) 1 else 0)
        val perChipMaxPx = ((maxWidthPx - (if (hasOverflow) reserveOverflowPx else 0) - totalGapsPx) / maxVisible)
            .coerceAtLeast(minChipPx)
            .coerceAtMost(maxWidthPx.coerceAtLeast(1))

        val chipConstraints = Constraints(
            minWidth = 0,
            maxWidth = perChipMaxPx,
            minHeight = 0,
            maxHeight = constraints.maxHeight
        )

        val chipPlaceables = ArrayList<Placeable>(maxVisible)
        for (i in 0 until maxVisible) {
            chipPlaceables.add(measurables[i].measure(chipConstraints))
        }

        val overflowPlaceable = if (hasOverflow && tagCount + (maxVisible - 1) < measurables.size) {
            measurables[tagCount + (maxVisible - 1)].measure(
                Constraints(
                    minWidth = 0,
                    maxWidth = maxWidthPx.coerceAtLeast(0),
                    minHeight = 0,
                    maxHeight = constraints.maxHeight
                )
            )
        } else {
            null
        }

        val contentHeight = maxOf(
            chipPlaceables.maxOfOrNull { it.height } ?: 0,
            overflowPlaceable?.height ?: 0
        ).coerceIn(constraints.minHeight, constraints.maxHeight)

        val layoutWidth = if (constraints.hasBoundedWidth) {
            constraints.maxWidth
        } else {
            val chipsW = chipPlaceables.sumOf { it.width } + gapPx * (chipPlaceables.size - 1).coerceAtLeast(0)
            val totalW = chipsW + if (overflowPlaceable != null) gapPx + overflowPlaceable.width else 0
            totalW.coerceIn(constraints.minWidth, constraints.maxWidth)
        }

        layout(layoutWidth, contentHeight) {
            var x = 0
            chipPlaceables.forEach { placeable ->
                val y = (contentHeight - placeable.height) / 2
                placeable.placeRelative(x, y)
                x += placeable.width + gapPx
            }
            if (overflowPlaceable != null && x + overflowPlaceable.width <= layoutWidth + 2) {
                val y = (contentHeight - overflowPlaceable.height) / 2
                overflowPlaceable.placeRelative(x, y)
            }
        }
    }
}

@Composable
private fun NoteListCard(
    entry: NoteSummaryRow,
    onClick: () -> Unit,
    focusRequester: FocusRequester? = null
) {
    val colors = MaterialTheme.colorScheme
    val extended = ZoteroStudyTheme.extendedColors
    val untitledLabel = stringResource(R.string.sidebar_list_note_untitled)
    val noteTitle = entry.title.ifBlank {
        entry.previewText.lineSequence().firstOrNull { it.isNotBlank() }?.take(60) ?: untitledLabel
    }
    val previewText = entry.previewText.take(400).trim().replace(WHITESPACE_REGEX, " ")
    val modifiedShort = UiCopy.dateLabel(
        entry.dateModified,
        strings = rememberAppStrings()
    )

    Surface(
        modifier = Modifier
            .fillMaxWidth()
            .then(
                if (focusRequester != null) Modifier.focusRequester(focusRequester) else Modifier
            )
            .clip(RoundedCornerShape(12.dp))
            .clickable(onClick = onClick),
        shape = RoundedCornerShape(12.dp),
        color = colors.surface,
        border = BorderStroke(1.dp, extended.hairlineDivider),
        shadowElevation = 0.dp
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 14.dp, vertical = 12.dp)
        ) {
            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.SpaceBetween,
                modifier = Modifier.fillMaxWidth()
            ) {
                Text(
                    text = noteTitle,
                    style = MaterialTheme.typography.titleMedium,
                    color = colors.onSurface,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.weight(1f)
                )
                if (modifiedShort.isNotEmpty()) {
                    Spacer(modifier = Modifier.width(8.dp))
                    Text(
                        text = modifiedShort,
                        style = MaterialTheme.typography.labelSmall.tabular(),
                        color = colors.onSurfaceVariant
                    )
                }
            }

            if (!entry.parentItemTitle.isNullOrBlank()) {
                Spacer(modifier = Modifier.height(4.dp))
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(5.dp)
                ) {
                    Icon(
                        imageVector = Icons.AutoMirrored.Rounded.MenuBook,
                        contentDescription = null,
                        tint = colors.primary.copy(alpha = 0.8f),
                        modifier = Modifier.size(13.dp)
                    )
                    Text(
                        text = entry.parentItemTitle,
                        style = MaterialTheme.typography.labelMedium,
                        color = colors.primary,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis
                    )
                }
            }

            if (previewText.isNotEmpty()) {
                Spacer(modifier = Modifier.height(6.dp))
                Text(
                    text = previewText,
                    style = MaterialTheme.typography.bodySmall,
                    color = colors.onSurfaceVariant,
                    maxLines = 2,
                    overflow = TextOverflow.Ellipsis
                )
            }
        }
    }
}

@Composable
private fun EmptyListState(
    title: String,
    subtitle: String?,
    modifier: Modifier = Modifier
) {
    val colors = MaterialTheme.colorScheme
    // At 200% text in landscape the centred column is taller than the pane and lost its top and
    // bottom. Scroll it, keeping the pane height as the minimum so it stays centred at 1x.
    BoxWithConstraints(modifier = modifier) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .verticalScroll(rememberScrollState())
                .heightIn(min = maxHeight)
                .padding(horizontal = 32.dp),
            horizontalAlignment = Alignment.CenterHorizontally,
            verticalArrangement = Arrangement.Center
        ) {
            Icon(
                imageVector = Icons.AutoMirrored.Rounded.MenuBook,
                contentDescription = null,
                tint = colors.outline,
                modifier = Modifier.size(34.dp)
            )
            Spacer(modifier = Modifier.height(12.dp))
            Text(
                text = title,
                style = MaterialTheme.typography.titleMedium,
                color = colors.onSurface,
                textAlign = TextAlign.Center
            )
            if (!subtitle.isNullOrBlank()) {
                Spacer(modifier = Modifier.height(6.dp))
                Text(
                    text = subtitle,
                    style = MaterialTheme.typography.bodySmall,
                    color = colors.onSurfaceVariant,
                    textAlign = TextAlign.Center
                )
            }
        }
    }
}

@Composable
private fun StartupFailureBody(
    message: String,
    retryLabel: String,
    onRetry: () -> Unit,
    modifier: Modifier = Modifier
) {
    val colors = MaterialTheme.colorScheme
    Column(
        modifier = modifier.padding(horizontal = 24.dp, vertical = 24.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.Center
    ) {
        Text(
            text = message,
            color = colors.error,
            style = MaterialTheme.typography.titleMedium,
            textAlign = TextAlign.Center
        )
        Spacer(modifier = Modifier.height(12.dp))
        TextButton(onClick = onRetry) { Text(retryLabel) }
    }
}

/**
 * Static cold-start skeleton: six card outlines, no LazyColumn, no intrinsic measurement and no
 * infinite animation, so the first frame is stable and cheap while Room opens.
 */
@Composable
private fun ListSkeleton(modifier: Modifier = Modifier) {
    val colors = MaterialTheme.colorScheme
    val extended = ZoteroStudyTheme.extendedColors
    Column(
        modifier = modifier.padding(horizontal = 12.dp, vertical = 10.dp),
        verticalArrangement = Arrangement.spacedBy(8.dp)
    ) {
        repeat(6) {
            Surface(
                shape = RoundedCornerShape(12.dp),
                color = colors.surface,
                border = BorderStroke(1.dp, extended.hairlineDivider),
                modifier = Modifier.fillMaxWidth()
            ) {
                Column(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(14.dp)
                ) {
                    Box(
                        modifier = Modifier
                            .fillMaxWidth(0.85f)
                            .height(16.dp)
                            .clip(RoundedCornerShape(4.dp))
                            .background(colors.surfaceVariant.copy(alpha = 0.5f))
                    )
                    Spacer(modifier = Modifier.height(8.dp))
                    Box(
                        modifier = Modifier
                            .fillMaxWidth(0.45f)
                            .height(12.dp)
                            .clip(RoundedCornerShape(4.dp))
                            .background(colors.surfaceVariant.copy(alpha = 0.35f))
                    )
                }
            }
        }
    }
}

private fun buildMetadataLine(item: ItemListRow, matchedAuthorLabel: String?): String {
    val parts = ArrayList<String>(4)
    val shortAuthor = item.creatorsSummary.trim()
    if (shortAuthor.isNotEmpty()) {
        parts.add(shortAuthor)
    }
    val year = item.year.trim().ifEmpty {
        YEAR_IN_DATE_REGEX.find(item.date)?.value.orEmpty()
    }
    if (year.isNotEmpty()) {
        parts.add(year)
    }
    val venue = item.publicationTitle.trim()
    if (venue.isNotEmpty()) {
        parts.add(venue)
    }
    // The label is passed in built so the format placeholder stays in the string resources.
    if (!matchedAuthorLabel.isNullOrEmpty()) {
        parts.add(matchedAuthorLabel)
    }
    return parts.joinToString(" · ")
}

// Hoisted out of composition: building a Regex on every recomposition is pure overhead.
private val YEAR_IN_DATE_REGEX = Regex("""\b(19|20)\d{2}\b""")
private val WHITESPACE_REGEX = Regex("\\s+")
