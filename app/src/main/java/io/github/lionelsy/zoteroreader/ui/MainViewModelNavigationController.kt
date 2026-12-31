package io.github.lionelsy.zoteroreader.ui

import android.content.Context
import io.github.lionelsy.zoteroreader.R
import io.github.lionelsy.zoteroreader.data.db.AttachmentEntity
import io.github.lionelsy.zoteroreader.data.db.CollectionEntity
import io.github.lionelsy.zoteroreader.data.db.ItemEntity
import io.github.lionelsy.zoteroreader.data.db.LibraryDao
import io.github.lionelsy.zoteroreader.data.db.NoteEntity
import io.github.lionelsy.zoteroreader.data.db.NoteLoadResult
import io.github.lionelsy.zoteroreader.data.onedrive.LocalMirrorStatus
import io.github.lionelsy.zoteroreader.data.prefs.AppPreferences
import io.github.lionelsy.zoteroreader.data.prefs.AppSettingsSnapshot
import io.github.lionelsy.zoteroreader.domain.AppStrings
import io.github.lionelsy.zoteroreader.domain.ExternalPdfOpenerService
import io.github.lionelsy.zoteroreader.domain.ItemSortOrder
import io.github.lionelsy.zoteroreader.domain.OneDriveAccountInfo
import io.github.lionelsy.zoteroreader.ui.settings.SettingsFocus
import io.github.lionelsy.zoteroreader.ui.settings.SettingsFocusState
import io.github.lionelsy.zoteroreader.ui.sidebar.CollectionExpansion
import io.github.lionelsy.zoteroreader.util.SafeCrashRecorder
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineExceptionHandler
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * Library navigation, filtering, search, list selection, the Settings entry points, the note
 * open/load/close paths, external links and the PDF source predicates. Every dependency is a
 * value, flow or lambda resolved by the ViewModel; the constructor touches no preference,
 * database or string resource.
 */
internal class MainViewModelNavigationController(
    private val scope: CoroutineScope,
    private val safeHandler: CoroutineExceptionHandler,
    private val strings: () -> AppStrings,
    private val prefs: () -> AppPreferences,
    private val libraryDao: () -> LibraryDao,
    private val pointers: LibraryUiPointers,
    private val collapsedCollectionKeys: MutableStateFlow<Set<String>>,
    private val pinnedCollectionKeys: MutableStateFlow<Set<String>>,
    private val expandedCollectionKeys: MutableStateFlow<Set<String>>,
    private val showSettings: MutableStateFlow<Boolean>,
    private val isSidebarVisibleOnExpanded: MutableStateFlow<Boolean>,
    private val collectionTreeNodes: StateFlow<List<CollectionTreeNode>>,
    private val selectionWriteback: SelectionWritebackGate,
    private val settingsFocusState: SettingsFocusState,
    private val settingsLoaded: StateFlow<Boolean>,
    private val startupRuntimeState: StateFlow<StartupRuntimeState>,
    private val deferredRuntime: Boolean,
    private val runtimeReady: StateFlow<Boolean>,
    private val keyValidationState: MutableStateFlow<ZoteroKeyValidationUiState>,
    private val noteOpenSession: NoteOpenSession,
    private val dismissBatchConfirm: () -> Unit,
    private val closePdfReader: () -> Unit,
    private val refreshCacheStats: () -> Unit,
    private val emitSnackbar: (String) -> Unit,
    private val emitStartupFailureNotice: () -> Unit,
    private val externalOpener: () -> ExternalPdfOpenerService,
    private val oneDriveAccount: StateFlow<OneDriveAccountInfo>,
    private val settings: StateFlow<AppSettingsSnapshot>,
    private val localFolderStatus: StateFlow<LocalMirrorStatus>,
    private val offlineAttachmentKeys: StateFlow<Set<String>>
) {
    private fun listSelection(): ListSelection = ListSelection(
        filter = pointers.navigationFilter.value,
        searchQuery = pointers.searchQuery.value,
        selectedItemKey = pointers.selectedItemKey.value
    )

    private fun applyListSelection(selection: ListSelection) {
        val previous = listSelection()
        // The term goes first: no list may be loaded for the new view with the previous search
        // term still applied. For a chip jump this is what makes the tapped collection or tag
        // show its whole list instead of the search results on screen before.
        applyListSelectionState(
            selection = selection,
            updateSearchQuery = { pointers.searchQuery.value = it },
            updateFilter = { pointers.navigationFilter.value = it },
            updateSelectedItemKey = { pointers.selectedItemKey.value = it }
        )
        if (previous.filter != selection.filter || previous.searchQuery != selection.searchQuery) {
            pointers.listSelection.clear()
            dismissBatchConfirm()
        }
    }

    fun selectFilter(filter: NavigationFilter) {
        // The sidebar keeps the search term: it applies to the view selected next.
        applyListSelection(listSelection().afterSelectingFilter(filter, FilterSelectionOrigin.SIDEBAR))
    }

    fun resetToAllItems() {
        pointers.searchQuery.value = ""
        pointers.navigationFilter.value = NavigationFilter.AllItems
        pointers.selectedItemKey.value = null
        pointers.listSelection.clear()
        dismissBatchConfirm()
    }

    /**
     * The scoped search bar's one-off "search the whole library" action: the term stays and the
     * view becomes All Items. A sidebar origin, because the term is meant to apply to the view
     * selected next. Nothing is remembered: picking another view later searches that view again.
     */
    fun searchWholeLibrary() {
        applyListSelection(
            listSelection().afterSelectingFilter(
                filter = NavigationFilter.AllItems,
                origin = FilterSelectionOrigin.SIDEBAR
            )
        )
    }

    fun selectCollectionByEntity(collection: CollectionEntity) {
        // A jump from the detail pane's collection chip: another list, without the old search.
        applyListSelection(
            listSelection().afterSelectingFilter(
                filter = NavigationFilter.Collection(
                    collectionKey = collection.key,
                    collectionName = collection.name
                ),
                origin = FilterSelectionOrigin.DETAIL_PANE_CHIP
            )
        )
        // Jumping to a nested collection reveals its ancestor chain; a reset while the lookup is
        // in flight makes the expansion stale, so it must not write the old account's keys into
        // the preserved collapsed/pinned preferences.
        val startedGeneration = selectionWriteback.capture()
        scope.launch(safeHandler) {
            val allCollections = runCatching { libraryDao().getAllCollections() }
                .getOrDefault(emptyList())
            if (!selectionWriteback.canCommit(startedGeneration)) return@launch
            if (allCollections.isEmpty()) return@launch
            val ancestors = resolveCollectionAncestors(collection, allCollections)
            if (ancestors.isNotEmpty()) {
                applyExpansionChange(
                    CollectionExpansion.expand(
                        keys = ancestors,
                        collapsed = collapsedCollectionKeys.value,
                        pinned = pinnedCollectionKeys.value
                    )
                )
            }
        }
    }

    fun selectTag(tag: String) {
        // A jump from the detail pane's tag chip: another list, without the old search.
        applyListSelection(
            listSelection().afterSelectingFilter(
                filter = NavigationFilter.Tag(tag),
                origin = FilterSelectionOrigin.DETAIL_PANE_CHIP
            )
        )
    }

    fun toggleCollectionExpanded(collectionKey: String) {
        val expandedNow = collectionTreeNodes.value
            .firstOrNull { it.collection.key == collectionKey }
            ?.isExpanded
            ?: (collectionKey in expandedCollectionKeys.value)
        applyExpansionChange(
            CollectionExpansion.toggle(
                expandedNow = expandedNow,
                collapsed = collapsedCollectionKeys.value,
                pinned = pinnedCollectionKeys.value,
                key = collectionKey
            )
        )
    }

    /** Persists one expansion change and lets [collectionTreeNodes] recompute the visible tree. */
    private fun applyExpansionChange(change: CollectionExpansion.Change) {
        collapsedCollectionKeys.value = change.collapsed
        pinnedCollectionKeys.value = change.pinned
        prefs().collapsedCollectionKeys = change.collapsed
        prefs().pinnedCollectionKeys = change.pinned
    }

    fun updateSearchQuery(query: String) {
        if (pointers.searchQuery.value != query) {
            pointers.listSelection.clear()
            dismissBatchConfirm()
        }
        pointers.searchQuery.value = query
    }

    fun updateTagFilterQuery(query: String) {
        pointers.tagFilterQuery.value = query
    }

    fun updateSortOrder(order: ItemSortOrder) {
        if (deferredRuntime && !runtimeReady.value) return
        pointers.sortOrderState.update(order)
    }

    fun selectItem(itemKey: String?) {
        dismissBatchConfirm()
        pointers.selectedItemKey.value = itemKey
    }

    fun enterSelectionMode(initialItemKey: String? = null) {
        if (deferredRuntime && !settingsLoaded.value) return
        dismissBatchConfirm()
        pointers.listSelection.enterSelection(initialItemKey)
    }

    fun toggleItemSelection(itemKey: String) {
        dismissBatchConfirm()
        pointers.listSelection.toggle(itemKey)
    }

    fun exitSelectionMode() {
        dismissBatchConfirm()
        pointers.listSelection.exit()
    }

    fun toggleSelectAllVisible(visibleItemKeys: Collection<String>) {
        dismissBatchConfirm()
        pointers.listSelection.toggleAllVisible(visibleItemKeys)
    }

    fun toggleExpandedSidebar() {
        isSidebarVisibleOnExpanded.value = !isSidebarVisibleOnExpanded.value
    }

    fun openSettings() {
        openSettingsFor(SettingsFocus.NONE)
    }

    /** Opens Settings and asks it to reveal the relevant card/field (key guide, OneDrive, …). */
    fun openSettingsFor(focus: SettingsFocus) {
        when (StartupGatePolicy.settingsDecision(
            deferred = deferredRuntime,
            settingsLoaded = settingsLoaded.value,
            state = startupRuntimeState.value
        )) {
            StartupSettingsDecision.OPEN -> Unit
            StartupSettingsDecision.WAIT -> return
            StartupSettingsDecision.SHOW_FAILURE -> {
                emitStartupFailureNotice()
                return
            }
        }
        // Settings is drawn below the full-screen PDF overlay; close the reader first so a
        // "go to settings" action from an attachment error is actually visible.
        dismissBatchConfirm()
        closePdfReader()
        refreshCacheStats()
        settingsFocusState.openSettingsFor(focus)
        showSettings.value = true
    }

    fun closeSettings() {
        showSettings.value = false
        settingsFocusState.closeSettings()
        keyValidationState.value = ZoteroKeyValidationUiState.Idle
    }

    /** The requested card has been revealed; a rebuilt Settings must not scroll to it again. */
    fun consumeSettingsFocus() {
        settingsFocusState.consumeSettingsFocus()
    }

    fun openNote(note: NoteEntity, parentItemTitle: String?) {
        dismissBatchConfirm()
        noteOpenSession.showDirect(note, parentItemTitle)
    }

    /**
     * Loads a single note via [io.github.lionelsy.zoteroreader.data.db.LibraryDao.loadNoteSafely] (chunked
     * `SUBSTR` for >350 KB rows) before opening the full-screen note reader. A newer call cancels
     * the previous load and discards its result, so rapid taps only open the last requested note.
     */
    fun openNoteByKey(noteKey: String, parentItemTitle: String?) {
        dismissBatchConfirm()
        noteOpenSession.open(noteKey, parentItemTitle)
    }

    /**
     * CursorWindow-safe single-note loader for on-demand inline preview expansion and
     * full-screen note reading.
     */
    suspend fun loadNoteSafely(noteKey: String): NoteEntity? {
        if (noteKey.isBlank()) return null
        return withContext(Dispatchers.IO) {
            val result = runCatching { libraryDao().loadNoteSafelyOutcome(noteKey, strings()) }
                .onFailure { error ->
                    if (error is CancellationException) throw error
                    SafeCrashRecorder.recordNonFatal("load_note_safely", error)
                }
                .getOrNull()
            when (result) {
                is NoteLoadResult.Loaded -> result.note
                NoteLoadResult.MissingOrDeleted -> null
                NoteLoadResult.RetryExhausted -> {
                    SafeCrashRecorder.recordNonFatal(
                        "load_note_safely_retry_exhausted",
                        IllegalStateException("note snapshot retry exhausted")
                    )
                    null
                }
                null -> null
            }
        }
    }

    fun closeNote() {
        noteOpenSession.close()
    }

    fun toggleItemReadStatus(item: ItemEntity) {
        // The detail card that emitted this click may belong to the previous selection while the
        // new key's aggregate is still loading: never toggle the old item's read flag.
        runGatedDetailAction(
            targetKey = item.key,
            selectedKey = pointers.selectedItemKey.value,
            onRejected = { emitSnackbar(strings()[it]) }
        ) {
            // `item.isRead` is what the pane last rendered and can lag a write the user has not
            // seen; flipping it makes two rapid taps write the same target value and swallow one.
            scope.launch(Dispatchers.IO + safeHandler) {
                libraryDao().toggleItemRead(item.key, System.currentTimeMillis())
            }
        }
    }

    fun openExternalUrl(context: Context, url: String) {
        if (url.isBlank()) return
        when (val plan = resolveExternalUrlOpenPlan(url)) {
            is ExternalUrlOpenPlan.Web ->
                externalOpener().openUrl(context, plan.url).onFailure(::showExternalOpenFailure)
            is ExternalUrlOpenPlan.Email ->
                externalOpener().openEmail(context, plan.mailtoUrl)
                    .onFailure(::showExternalOpenFailure)
            ExternalUrlOpenPlan.Unsupported ->
                emitSnackbar(strings()[R.string.reader_external_url_unsupported])
        }
    }

    private fun showExternalOpenFailure(error: Throwable) {
        emitSnackbar(
            error.message?.takeIf { it.isNotBlank() }
                ?: strings()[R.string.viewmodel_external_link_failed]
        )
    }

    fun isOneDriveOrMirrorConfigured(): Boolean = hasOneDriveSource() || hasLocalFolderSource()

    /** A signed-in account or a persisted refresh token: the only thing that may trigger Graph. */
    fun hasOneDriveSource(): Boolean =
        oneDriveAccount.value.isSignedIn || settings.value.hasOneDriveToken

    /** True only when the persisted local folder was probed readable (never just "path non-blank"). */
    fun hasLocalFolderSource(): Boolean = localFolderStatus.value.isAccessible

    fun isAttachmentReallyOffline(attachment: AttachmentEntity): Boolean =
        attachment.key in offlineAttachmentKeys.value
}

/** Ancestor keys of [collection] within [allCollections], bounded by [MAX_COLLECTION_TREE_DEPTH]. */
internal fun resolveCollectionAncestors(
    collection: CollectionEntity,
    allCollections: List<CollectionEntity>
): Set<String> {
    val byKey = allCollections.associateBy { it.key }
    val ancestors = LinkedHashSet<String>()
    var parent = collection.parentKey
    var guard = 0
    while (!parent.isNullOrBlank() && guard < MAX_COLLECTION_TREE_DEPTH) {
        ancestors.add(parent)
        parent = byKey[parent]?.parentKey
        guard++
    }
    return ancestors
}
