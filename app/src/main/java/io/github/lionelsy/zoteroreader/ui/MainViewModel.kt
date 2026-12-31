package io.github.lionelsy.zoteroreader.ui

import android.content.Context
import android.content.Intent
import android.net.Uri
import androidx.compose.runtime.saveable.Saver
import androidx.lifecycle.ViewModel
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.viewModelScope
import androidx.sqlite.db.SimpleSQLiteQuery
import io.github.lionelsy.zoteroreader.OAuthCallbackStatus
import io.github.lionelsy.zoteroreader.R
import io.github.lionelsy.zoteroreader.OAuthPasteResult
import io.github.lionelsy.zoteroreader.ZoteroOdApplication
import io.github.lionelsy.zoteroreader.userMessageForOAuthCallbackRejection
import io.github.lionelsy.zoteroreader.data.db.AnnotationEntity
import io.github.lionelsy.zoteroreader.data.db.AttachmentEntity
import io.github.lionelsy.zoteroreader.data.db.BilingualPairEntity
import io.github.lionelsy.zoteroreader.data.db.CollectionEntity
import io.github.lionelsy.zoteroreader.data.db.CollectionItemMembership
import io.github.lionelsy.zoteroreader.data.db.CollectionWithCount
import io.github.lionelsy.zoteroreader.data.db.CreatorNames
import io.github.lionelsy.zoteroreader.data.db.ItemCoreDetails
import io.github.lionelsy.zoteroreader.data.db.ItemEntity
import io.github.lionelsy.zoteroreader.data.db.ItemListRow
import io.github.lionelsy.zoteroreader.data.db.ItemListMetaRow
import io.github.lionelsy.zoteroreader.data.db.LastReadAtWriteCoalescer
import io.github.lionelsy.zoteroreader.data.db.LibraryDao
import io.github.lionelsy.zoteroreader.data.db.LibraryQueryHelpers
import io.github.lionelsy.zoteroreader.data.db.MultiTermSearchSql
import io.github.lionelsy.zoteroreader.data.db.NoteEntity
import io.github.lionelsy.zoteroreader.data.db.NoteLoadResult
import io.github.lionelsy.zoteroreader.data.db.NoteSummaryRow
import io.github.lionelsy.zoteroreader.data.db.ReadingProgressAttachmentRow
import io.github.lionelsy.zoteroreader.data.db.ReadingProgressItemRow
import io.github.lionelsy.zoteroreader.data.db.SyncStateEntity
import io.github.lionelsy.zoteroreader.data.db.TagWithCount
import io.github.lionelsy.zoteroreader.data.backup.ConfigBackupException
import io.github.lionelsy.zoteroreader.data.backup.ConfigBackupImportOutcome
import io.github.lionelsy.zoteroreader.data.backup.ConfigBackupImportPlan
import io.github.lionelsy.zoteroreader.data.backup.ConfigBackupManager
import io.github.lionelsy.zoteroreader.data.backup.ReadingProgressAttachment
import io.github.lionelsy.zoteroreader.data.backup.ReadingProgressGroups
import io.github.lionelsy.zoteroreader.data.backup.ReadingProgressItem
import io.github.lionelsy.zoteroreader.data.backup.ReadingProgressRestore
import io.github.lionelsy.zoteroreader.data.backup.ReadingProgressStore
import io.github.lionelsy.zoteroreader.data.onedrive.DetachedDownloadFailurePublisher
import io.github.lionelsy.zoteroreader.data.onedrive.DownloadQuiescer
import io.github.lionelsy.zoteroreader.data.onedrive.DownloadStateSynchronizer
import io.github.lionelsy.zoteroreader.data.onedrive.DownloadWaitNotice
import io.github.lionelsy.zoteroreader.data.onedrive.GraphUnauthorizedException
import io.github.lionelsy.zoteroreader.data.onedrive.LocalMirrorAttachmentMissingException
import io.github.lionelsy.zoteroreader.data.onedrive.LocalMirrorCopyMismatchException
import io.github.lionelsy.zoteroreader.data.onedrive.LocalMirrorPermissionRevokedException
import io.github.lionelsy.zoteroreader.data.onedrive.LocalMirrorProbeGate
import io.github.lionelsy.zoteroreader.data.onedrive.LocalMirrorStatus
import io.github.lionelsy.zoteroreader.data.onedrive.LocalMirrorUnavailableException
import io.github.lionelsy.zoteroreader.data.onedrive.LocalMirrorUpdateRunner
import io.github.lionelsy.zoteroreader.data.onedrive.LocalMirrorUpdateSnackbar
import io.github.lionelsy.zoteroreader.data.onedrive.OneDriveAuthException
import io.github.lionelsy.zoteroreader.data.onedrive.OneDriveFileManager
import io.github.lionelsy.zoteroreader.data.onedrive.OfflineCacheProbe
import io.github.lionelsy.zoteroreader.data.onedrive.PrefetchPlan
import io.github.lionelsy.zoteroreader.data.onedrive.PrefetchPreflightService
import io.github.lionelsy.zoteroreader.data.onedrive.PrefetchReport
import io.github.lionelsy.zoteroreader.data.onedrive.PrefetchReportService
import io.github.lionelsy.zoteroreader.data.onedrive.SafeDownloadException
import io.github.lionelsy.zoteroreader.data.onedrive.ScopedDownloadCanceller
import io.github.lionelsy.zoteroreader.data.onedrive.TranslationBatchExecutionRequest
import io.github.lionelsy.zoteroreader.data.onedrive.TranslationBatchPrefetchService
import io.github.lionelsy.zoteroreader.data.onedrive.TranslationBatchRequest
import io.github.lionelsy.zoteroreader.data.onedrive.TranslationPaperInput
import io.github.lionelsy.zoteroreader.data.onedrive.isOfflineTruth
import io.github.lionelsy.zoteroreader.data.prefs.AppPreferences
import io.github.lionelsy.zoteroreader.data.prefs.AppSettingsSnapshot
import io.github.lionelsy.zoteroreader.data.prefs.ContinueReadingSession
import io.github.lionelsy.zoteroreader.data.prefs.StartupUiSeed
import io.github.lionelsy.zoteroreader.data.prefs.StoredContinueReadingDismissal
import io.github.lionelsy.zoteroreader.data.zotero.ZoteroAccountSwitchCopy
import io.github.lionelsy.zoteroreader.domain.AccountSwitchCleanupReport
import io.github.lionelsy.zoteroreader.domain.AppDependencies
import io.github.lionelsy.zoteroreader.domain.AppStrings
import io.github.lionelsy.zoteroreader.domain.AppUpdateCheckFailure
import io.github.lionelsy.zoteroreader.domain.AppUpdateCheckResult
import io.github.lionelsy.zoteroreader.domain.CacheNoticeSource
import io.github.lionelsy.zoteroreader.domain.CacheStats
import io.github.lionelsy.zoteroreader.domain.DownloadState
import io.github.lionelsy.zoteroreader.domain.ItemSortOrder
import io.github.lionelsy.zoteroreader.domain.OneDriveAccountInfo
import io.github.lionelsy.zoteroreader.domain.OneDriveAuthService
import io.github.lionelsy.zoteroreader.domain.OneDriveClientIdUpdate
import io.github.lionelsy.zoteroreader.domain.OneDriveFileService
import io.github.lionelsy.zoteroreader.domain.OneDriveSignOut
import io.github.lionelsy.zoteroreader.domain.PdfCacheService
import io.github.lionelsy.zoteroreader.domain.PdfDocumentSession
import io.github.lionelsy.zoteroreader.domain.SyncProgress
import io.github.lionelsy.zoteroreader.domain.ZoteroSyncService
import io.github.lionelsy.zoteroreader.domain.ThemeMode
import io.github.lionelsy.zoteroreader.domain.UNLIMITED_CACHE_LIMIT_BYTES
import io.github.lionelsy.zoteroreader.domain.ZoteroKeyInfo
import io.github.lionelsy.zoteroreader.ui.detail.formatBytes
import io.github.lionelsy.zoteroreader.ui.list.ContinueReadingPolicy
import io.github.lionelsy.zoteroreader.ui.list.ListLoadGate
import io.github.lionelsy.zoteroreader.ui.list.ListRowsScope
import io.github.lionelsy.zoteroreader.ui.list.ListSource
import io.github.lionelsy.zoteroreader.ui.list.Preordered
import io.github.lionelsy.zoteroreader.ui.list.RowsSnapshot
import io.github.lionelsy.zoteroreader.ui.list.applySearchDebounce
import io.github.lionelsy.zoteroreader.ui.list.applyShowAutoTagsPreference
import io.github.lionelsy.zoteroreader.ui.list.asSnapshot
import io.github.lionelsy.zoteroreader.ui.list.intersectSearchWithView
import io.github.lionelsy.zoteroreader.ui.list.isSearchScopedToView
import io.github.lionelsy.zoteroreader.ui.list.itemListRowsFlow
import io.github.lionelsy.zoteroreader.ui.list.itemListRowsFor
import io.github.lionelsy.zoteroreader.ui.list.resolveListSource
import io.github.lionelsy.zoteroreader.ui.list.sampleWhileRunning
import io.github.lionelsy.zoteroreader.ui.list.toDismissal
import io.github.lionelsy.zoteroreader.ui.list.toUiState
import io.github.lionelsy.zoteroreader.ui.pdf.BilingualPairSide
import io.github.lionelsy.zoteroreader.ui.pdf.AndroidPdfOpenVerifier
import io.github.lionelsy.zoteroreader.ui.pdf.PdfOpenVerifier
import android.os.Looper
import io.github.lionelsy.zoteroreader.ui.pdf.PdfSwitchPagePlan
import io.github.lionelsy.zoteroreader.domain.translation.TranslationDownloadScope
import io.github.lionelsy.zoteroreader.domain.translation.TranslationFormatPreference
import io.github.lionelsy.zoteroreader.domain.translation.TranslationSelectionPolicy
import io.github.lionelsy.zoteroreader.ui.pdf.openedPdfSession
import io.github.lionelsy.zoteroreader.ui.pdf.pdfNoteSummariesFlow
import io.github.lionelsy.zoteroreader.ui.pdf.pdfSessionAfterPageReport
import io.github.lionelsy.zoteroreader.ui.pdf.planPdfAttachmentSwitch
import io.github.lionelsy.zoteroreader.ui.pdf.redownloadedPdfSession
import io.github.lionelsy.zoteroreader.ui.pdf.resolveAnnotationAttachment
import io.github.lionelsy.zoteroreader.ui.pdf.resolveContinueReadingEdition
import io.github.lionelsy.zoteroreader.ui.pdf.switchedPdfSession
import io.github.lionelsy.zoteroreader.ui.sidebar.CollectionExpansion
import io.github.lionelsy.zoteroreader.ui.sidebar.SyncCopy
import io.github.lionelsy.zoteroreader.ui.settings.ConfigBackupActionRunner
import io.github.lionelsy.zoteroreader.ui.settings.OneDriveConfigSaveResult
import io.github.lionelsy.zoteroreader.ui.settings.SettingsFocus
import io.github.lionelsy.zoteroreader.ui.settings.SettingsFocusState
import io.github.lionelsy.zoteroreader.ui.settings.applyOneDriveConfigSave
import io.github.lionelsy.zoteroreader.ui.settings.planOneDriveConfigSave
import io.github.lionelsy.zoteroreader.domain.reading.PdfPaperTint
import io.github.lionelsy.zoteroreader.ui.transfer.BatchDownloadConfirmState
import io.github.lionelsy.zoteroreader.ui.transfer.translationBatchSummary
import io.github.lionelsy.zoteroreader.sync.MaintenanceGate
import io.github.lionelsy.zoteroreader.sync.ClearAllDataController
import io.github.lionelsy.zoteroreader.sync.ClearAllDataOwner
import io.github.lionelsy.zoteroreader.sync.ClearAllPendingMarker
import io.github.lionelsy.zoteroreader.sync.ClearAllWipeOutcome
import io.github.lionelsy.zoteroreader.sync.SyncController
import io.github.lionelsy.zoteroreader.sync.SyncStartResult
import io.github.lionelsy.zoteroreader.sync.SyncTrigger
import io.github.lionelsy.zoteroreader.sync.transfer.ForegroundLeaseReservation
import io.github.lionelsy.zoteroreader.sync.transfer.ForegroundReservationScope
import io.github.lionelsy.zoteroreader.sync.transfer.ForegroundWorkTracker
import io.github.lionelsy.zoteroreader.sync.transfer.PdfTransferCoordinator
import io.github.lionelsy.zoteroreader.sync.transfer.TransferCancelReason
import io.github.lionelsy.zoteroreader.sync.transfer.TransferHandle
import io.github.lionelsy.zoteroreader.sync.transfer.TransferItemSnapshot
import io.github.lionelsy.zoteroreader.sync.transfer.TransferItemState
import io.github.lionelsy.zoteroreader.sync.transfer.TransferKind
import io.github.lionelsy.zoteroreader.sync.transfer.TransferMaintenanceReason
import io.github.lionelsy.zoteroreader.sync.transfer.TransferMaintenanceToken
import io.github.lionelsy.zoteroreader.sync.transfer.TransferQueueSnapshot
import io.github.lionelsy.zoteroreader.sync.asClearAllDataOwner
import io.github.lionelsy.zoteroreader.sync.releasePersistedSafGrant
import io.github.lionelsy.zoteroreader.util.ExternalPdfOpener
import io.github.lionelsy.zoteroreader.util.SafeCrashRecorder
import io.github.lionelsy.zoteroreader.util.SecretRedactor
import io.github.lionelsy.zoteroreader.util.perfTraceFirstEmission
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineExceptionHandler
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.FlowPreview
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.catch
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.emitAll
import kotlinx.coroutines.flow.filterNotNull
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flatMapLatest
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.flowOn
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.onEach
import kotlinx.coroutines.flow.retryWhen
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import java.io.File
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong
import kotlin.coroutines.coroutineContext

sealed interface NavigationFilter {
    data object AllItems : NavigationFilter
    data object Unread : NavigationFilter
    data object RecentlyRead : NavigationFilter
    data object CachedOffline : NavigationFilter
    data object AllNotes : NavigationFilter
    data class Collection(val collectionKey: String, val collectionName: String) : NavigationFilter
    data class Tag(val tag: String) : NavigationFilter

    fun displayTitle(strings: AppStrings): String = when (this) {
        AllItems -> strings[R.string.viewmodel_navigation_all_items]
        Unread -> strings[R.string.viewmodel_navigation_unread]
        RecentlyRead -> strings[R.string.viewmodel_navigation_recently_read]
        CachedOffline -> strings[R.string.viewmodel_navigation_cached_offline]
        AllNotes -> strings[R.string.viewmodel_navigation_all_notes]
        is Collection -> collectionName
        is Tag -> "#$tag"
    }
}

/** Where a list view was picked; the rule for the search term depends on it. */
internal enum class FilterSelectionOrigin {
    /** A view in the sidebar: the term stays, to apply to the view selected next. */
    SIDEBAR,

    /** A collection or tag chip on the detail pane: the term goes with the jump. */
    DETAIL_PANE_CHIP
}

/**
 * What the list pane is showing or is about to show: the view that backs the list, the search
 * term as typed into the box, and the item selected in the detail pane.
 *
 * Only the typed term is held here: the applied one is derived from it (`appliedSearchQuery`), so
 * there is a single term to change when the list moves to another view.
 */
internal data class ListSelection(
    val filter: NavigationFilter,
    val searchQuery: String,
    val selectedItemKey: String?
)

/**
 * Pure, so both rules are unit-tested.
 *
 * A jump from the detail pane's collection or tag chips starts the tapped list with no search
 * term. The list applies any non-empty applied term (`resolveListSource` returns
 * [ListSource.SEARCH], narrowed to the view when [isSearchScopedToView]), so a jump that kept the
 * term showed a search of the tapped collection or tag instead of its whole list. Clearing the
 * typed term is enough for both search values: the applied one follows it, and an empty term
 * skips the debounce (`applySearchDebounce`), so a term still waiting to be applied cannot arrive
 * after the jump.
 *
 * A sidebar view switch keeps the term: it is meant to apply to the view selected next. Both
 * kinds of selection drop the selected item, which only makes sense while it is in the list beside
 * it; a sidebar switch to the view already shown is the same list and keeps everything.
 */
internal fun ListSelection.afterSelectingFilter(
    filter: NavigationFilter,
    origin: FilterSelectionOrigin
): ListSelection = when (origin) {
    FilterSelectionOrigin.DETAIL_PANE_CHIP ->
        copy(filter = filter, searchQuery = "", selectedItemKey = null)

    FilterSelectionOrigin.SIDEBAR ->
        if (this.filter == filter) this else copy(filter = filter, selectedItemKey = null)
}

/**
 * What a list was loaded for: the filter, the applied search and, for a list that follows the
 * sort order, that order. Another one of these is another list (another collection, tag or
 * built-in view, another search term, or the same selection in another order), and another list
 * starts at its top.
 *
 * [sort] is null for a list that is shown in its own order whatever the user picked (the notes
 * list): the sort order cannot be changed while that list is on screen, and were it to change,
 * there would be nothing in that list to start at the top of.
 */
data class ListQueryKey(
    val filter: NavigationFilter,
    val query: String,
    val sort: ItemSortOrder? = null
)

/**
 * List rows together with the [ListQueryKey] they were loaded for, in one value. The key must not
 * travel beside the rows in a second flow: the list is scrolled to the top when the key changes,
 * and a key that arrives before its rows would scroll against the previous rows, after which the
 * list follows its previous first item to wherever that item sits in the new list.
 */
data class DisplayedList<out T>(val key: ListQueryKey, val rows: List<T>)

/**
 * Pure, so the rule is unit-tested. Remembers which list a scroll position belongs to.
 *
 * [accept] is true exactly when [key] is another list than the remembered one. The first key is
 * only remembered, never a change: a composition that is created or recreated showing the same
 * list (cold start, rotation, a fold, a layout swap, a pane that comes back) keeps its restored
 * or current scroll position. A restored anchor carries the [initialKey] saved with the scroll
 * position, so the first list shown after restoration is only a change when its key differs.
 */
internal class ListScrollAnchor(initialKey: ListQueryKey? = null) {
    private var key: ListQueryKey? = initialKey

    /** The list key a saved anchor carries, if any. */
    internal fun savedKey(): ListQueryKey? = key

    /** Remembers [key]; returns whether it is a different list than the one remembered before. */
    fun accept(key: ListQueryKey): Boolean {
        val previous = this.key
        this.key = key
        return previous != null && previous != key
    }
}

internal fun encodeListQueryKey(key: ListQueryKey): List<String> {
    val (kind, arg1, arg2) = when (val filter = key.filter) {
        NavigationFilter.AllItems -> Triple("all_items", "", "")
        NavigationFilter.Unread -> Triple("unread", "", "")
        NavigationFilter.RecentlyRead -> Triple("recently_read", "", "")
        NavigationFilter.CachedOffline -> Triple("cached_offline", "", "")
        NavigationFilter.AllNotes -> Triple("all_notes", "", "")
        is NavigationFilter.Collection ->
            Triple("collection", filter.collectionKey, filter.collectionName)
        is NavigationFilter.Tag -> Triple("tag", filter.tag, "")
    }
    return listOf("1", kind, arg1, arg2, key.query, key.sort?.name.orEmpty())
}

internal fun decodeListQueryKey(encoded: List<String>): ListQueryKey? {
    if (encoded.size != 6 || encoded[0] != "1") return null
    val filter = when (encoded[1]) {
        "all_items" -> NavigationFilter.AllItems
        "unread" -> NavigationFilter.Unread
        "recently_read" -> NavigationFilter.RecentlyRead
        "cached_offline" -> NavigationFilter.CachedOffline
        "all_notes" -> NavigationFilter.AllNotes
        "collection" -> NavigationFilter.Collection(encoded[2], encoded[3])
        "tag" -> NavigationFilter.Tag(encoded[2])
        else -> return null
    }
    val sortToken = encoded[5]
    val sort = if (sortToken.isEmpty()) {
        null
    } else {
        ItemSortOrder.entries.firstOrNull { it.name == sortToken } ?: return null
    }
    return ListQueryKey(filter, encoded[4], sort)
}

internal val ListScrollAnchorSaver: Saver<ListScrollAnchor, List<String>> = Saver(
    save = { anchor -> anchor.savedKey()?.let(::encodeListQueryKey).orEmpty() },
    restore = { saved ->
        ListScrollAnchor(saved.takeIf { it.isNotEmpty() }?.let(::decodeListQueryKey))
    }
)

data class SidebarCounts(
    val allItems: Int = 0,
    val unread: Int = 0,
    val recentlyRead: Int = 0,
    val cached: Int = 0,
    val allNotes: Int = 0
)

data class CollectionTreeNode(
    val collection: CollectionEntity,
    val directItemCount: Int,
    val recursiveItemCount: Int,
    val depth: Int,
    val hasChildren: Boolean,
    val isExpanded: Boolean
)

data class NoteViewerTarget(
    val note: NoteEntity,
    val parentItemTitle: String?
)

/**
 * CursorWindow-safe detail aggregate combining lightweight [ItemCoreDetails] (without full
 * note blobs) and [NoteSummaryRow] previews; full HTML note bodies are fetched on demand
 * via [MainViewModel.loadNoteSafely].
 */
data class ItemDetailsState(
    val core: ItemCoreDetails,
    val noteSummaries: List<NoteSummaryRow>
)

/**
 * What became of the lookup for the selected item [itemKey].
 *
 * [DetailLookup.Loading] is emitted as soon as an item is selected, before Room has answered.
 * [DetailLookup.Ready] carries the aggregate. [DetailLookup.Missing] means the query answered and
 * there is no active item with that key any more (deleted, or in the trash). [DetailLookup.Failed]
 * means the query threw.
 *
 * Before these existed the last three were all a `null` aggregate, so the detail pane showed an
 * endless "正在加载所选文献…" for a selection that was never going to arrive, with no way back on
 * a phone. Every value names the key it answers for, because the key and the lookup reach the UI
 * through two flows: a lookup for the previous key says nothing about the new selection.
 */
sealed interface DetailLookup<out CORE, out NOTES> {
    val itemKey: String?

    data class Loading(override val itemKey: String?) : DetailLookup<Nothing, Nothing>

    data class Ready<CORE, NOTES>(
        override val itemKey: String,
        val core: CORE,
        val noteSummaries: NOTES
    ) : DetailLookup<CORE, NOTES>

    data class Missing(override val itemKey: String?) : DetailLookup<Nothing, Nothing>

    data class Failed(override val itemKey: String?) : DetailLookup<Nothing, Nothing>
}

/** What [core] answered for one key: a row, "no such active item", or an error. */
private sealed interface CoreAnswer<out CORE> {
    data class Found<CORE>(val core: CORE) : CoreAnswer<CORE>
    data object Missing : CoreAnswer<Nothing>
    data object Failed : CoreAnswer<Nothing>
}

/**
 * The lookup for each selected key in turn: [DetailLookup.Loading] first, then what [core] and
 * [notes] answer for it. A new key starts over, so nothing of the previous selection survives; so
 * does collecting the same key again, which is what a retry does.
 *
 * [core] decides: `null` is [DetailLookup.Missing], a thrown error is [DetailLookup.Failed]. A
 * failed [notes] query only leaves the notes out ([emptyNotes]): the item itself is still worth
 * showing. A failure that is neither query's own (building the lookup threw before either could
 * report, or a failure handler did) ends the lookup of that one key the same way, through
 * [onLookupFailure]: the flow of lookups itself goes on, so another selection, and a retry of this
 * one, start over. Flows and lambdas only, so it runs on the JVM against fakes.
 */
@OptIn(ExperimentalCoroutinesApi::class)
internal fun <CORE, NOTES> Flow<String?>.detailLookups(
    core: (String) -> Flow<CORE?>,
    notes: (String) -> Flow<NOTES>,
    emptyNotes: () -> NOTES,
    onCoreFailure: (Throwable) -> Unit,
    onNotesFailure: (Throwable) -> Unit,
    onLookupFailure: (Throwable) -> Unit
): Flow<DetailLookup<CORE, NOTES>> = flatMapLatest { key ->
    if (key.isNullOrBlank()) {
        flowOf(DetailLookup.Missing(key))
    } else {
        flow<DetailLookup<CORE, NOTES>> {
            emit(DetailLookup.Loading(key))
            emitAll(
                combine(
                    core(key)
                        .map<CORE?, CoreAnswer<CORE>> { found ->
                            if (found == null) CoreAnswer.Missing else CoreAnswer.Found(found)
                        }
                        .catch { failure ->
                            onCoreFailure(failure)
                            emit(CoreAnswer.Failed)
                        },
                    notes(key).catch { failure ->
                        onNotesFailure(failure)
                        emit(emptyNotes())
                    }
                ) { answer, noteSummaries ->
                    when (answer) {
                        is CoreAnswer.Found -> DetailLookup.Ready(key, answer.core, noteSummaries)
                        CoreAnswer.Missing -> DetailLookup.Missing(key)
                        CoreAnswer.Failed -> DetailLookup.Failed(key)
                    }
                }
            )
        }.catch { failure ->
            // Only this key's lookup ends here. A `catch` around the whole flow would end that
            // too, after which another selection showed "loading" for good and "重试" did nothing.
            onLookupFailure(failure)
            emit(DetailLookup.Failed(key))
        }
    }
}

/**
 * Drives the pure part of the selected item's detail lookup: the selected key and retry count are
 * combined and handed to [detailLookups]. The ViewModel keeps only the dispatcher, retryWhen and
 * stateIn wiring and the crash reporting around it.
 */
@OptIn(ExperimentalCoroutinesApi::class)
internal class SelectedDetailLookupController<CORE, NOTES>(
    private val selectedItemKey: StateFlow<String?>,
    private val core: (String) -> Flow<CORE?>,
    private val notes: (String) -> Flow<NOTES>,
    private val emptyNotes: () -> NOTES,
    private val onCoreFailure: (Throwable) -> Unit,
    private val onNotesFailure: (Throwable) -> Unit,
    private val onLookupFailure: (Throwable) -> Unit
) {
    private val mutableRetryCount = MutableStateFlow(0L)
    val retryCount: StateFlow<Long> = mutableRetryCount

    fun lookupFlow(): Flow<DetailLookup<CORE, NOTES>> =
        combine(selectedItemKey, mutableRetryCount) { key, _ -> key }
            .detailLookups(
                core = core,
                notes = notes,
                emptyNotes = emptyNotes,
                onCoreFailure = onCoreFailure,
                onNotesFailure = onNotesFailure,
                onLookupFailure = onLookupFailure
            )

    /** Runs the lookup for the selected key again. */
    fun retry() {
        mutableRetryCount.value = mutableRetryCount.value + 1L
    }

    /** Waits until the selection changes or another retry runs after the failed attempt. */
    suspend fun awaitNextAttempt(afterKey: String?, afterAttempt: Long) {
        combine(selectedItemKey, mutableRetryCount) { key, attempt -> key to attempt }
            .first { (key, attempt) -> key != afterKey || attempt != afterAttempt }
    }
}

/** What the detail pane shows for a selection whose aggregate is not on screen. */
internal enum class DetailPlaceholder { EMPTY, LOADING, MISSING, FAILED }

/**
 * Pure, so it is unit-tested. A blank selection is the empty pane whatever a leftover lookup says.
 * A lookup that answers for another key is still loading as far as this selection is concerned.
 * Only a lookup that ended *for this key* may end the loading state: "gone" or "failed", each with
 * its own wording and its own way out.
 */
internal fun detailPlaceholder(selectedItemKey: String?, lookup: DetailLookup<*, *>): DetailPlaceholder = when {
    selectedItemKey.isNullOrBlank() -> DetailPlaceholder.EMPTY
    lookup.itemKey != selectedItemKey -> DetailPlaceholder.LOADING
    lookup is DetailLookup.Missing -> DetailPlaceholder.MISSING
    lookup is DetailLookup.Failed -> DetailPlaceholder.FAILED
    else -> DetailPlaceholder.LOADING
}

/**
 * Selection gate for the detail pane and every detail action.
 *
 * Room keeps the previous item's aggregate in the state flow until the newly selected key's
 * query emits. A card rendered for item A must never act while [selectedItemKey] is B (or
 * while nothing is selected): the entity captured by its click callback still carries A's
 * core, and opening A's PDF / toggling A's read flag / jumping to A's annotation would be
 * attributed to B. Callers pass the key of the aggregate they are about to act on; a `null`
 * key (no selection yet, or aggregate still loading) is never current.
 */
internal fun isDetailKeyCurrent(detailsItemKey: String?, selectedItemKey: String?): Boolean {
    val selected = selectedItemKey?.takeIf { it.isNotBlank() } ?: return false
    return detailsItemKey == selected
}

/**
 * Selection-gated passthrough for a value that carries the item key it was loaded for.
 *
 * Returns null when [valueKey] is not the currently selected key, which is exactly the
 * "aggregate for the previous paper is still cached" window: the detail pane renders its targeted
 * loading state instead of the stale value, and detail actions see no core to act on.
 */
internal fun <T> valueForSelectedItem(selectedItemKey: String?, valueKey: String?, value: T?): T? =
    value?.takeIf { isDetailKeyCurrent(valueKey, selectedItemKey) }

/** Outcome of the selection gate that guards every detail action. */
internal sealed interface DetailActionGate {
    data object Proceed : DetailActionGate
    data class Rejected(val messageRes: Int) : DetailActionGate
}

/**
 * Single selection gate for every detail action: the action may only run while the key captured
 * by its card is still the selected one. Every rejection explains itself with the same copy.
 */
internal fun detailActionGate(targetKey: String?, selectedKey: String?): DetailActionGate =
    if (isDetailKeyCurrent(targetKey, selectedKey)) {
        DetailActionGate.Proceed
    } else {
        DetailActionGate.Rejected(R.string.viewmodel_detail_selection_loading)
    }

/** Returns whether the action may run, reporting the shared rejection copy when it may not. */
internal fun detailActionGateAllows(
    targetKey: String?,
    selectedKey: String?,
    onRejected: (Int) -> Unit
): Boolean = when (val gate = detailActionGate(targetKey, selectedKey)) {
    DetailActionGate.Proceed -> true
    is DetailActionGate.Rejected -> {
        onRejected(gate.messageRes)
        false
    }
}

/** Runs [action] only when [targetKey] is current; otherwise reports the shared rejection copy. */
internal fun runGatedDetailAction(
    targetKey: String?,
    selectedKey: String?,
    onRejected: (Int) -> Unit,
    action: () -> Unit
): Boolean {
    if (!detailActionGateAllows(targetKey, selectedKey, onRejected)) return false
    action()
    return true
}

/** A ready aggregate whose core still belongs to the selected key. */
internal data class ReadySelectedDetail<CORE>(val core: CORE, val key: String)

/**
 * Returns only a [DetailLookup.Ready] aggregate whose core key is still the selected key.
 * Loading, missing, failed and stale aggregates all answer null.
 */
internal fun <CORE> readySelectedDetailForItem(
    selectedItemKey: String?,
    lookup: DetailLookup<*, *>,
    coreItemKey: (CORE) -> String?
): ReadySelectedDetail<CORE>? {
    val core = (lookup as? DetailLookup.Ready<CORE, *>)?.core ?: return null
    val key = coreItemKey(core) ?: return null
    return ReadySelectedDetail<CORE>(core, key)
        .takeIf { isDetailKeyCurrent(key, selectedItemKey) }
}

/** What opening an annotation's PDF decided: open the owning attachment, or explain a refusal. */
internal sealed interface DetailAnnotationOpenResult<out CORE> {
    data class Open<CORE>(
        val core: CORE,
        val attachment: AttachmentEntity,
        val allPdfAttachments: List<AttachmentEntity>,
        val pageIndex: Int
    ) : DetailAnnotationOpenResult<CORE>

    data class Refused(val messageRes: Int) : DetailAnnotationOpenResult<Nothing>
}

/**
 * Decides the detail pane's annotation jump: only a ready core still selected may act, and the
 * owning PDF comes exclusively from [resolveAnnotationAttachment] by `parentAttachmentKey`.
 */
internal fun <CORE> resolveDetailAnnotationOpen(
    selectedItemKey: String?,
    detailLookup: DetailLookup<*, *>,
    annotation: AnnotationEntity,
    pageIndex: Int,
    coreItemKey: (CORE) -> String?,
    corePdfAttachments: (CORE) -> List<AttachmentEntity>
): DetailAnnotationOpenResult<CORE> {
    val ready = readySelectedDetailForItem(selectedItemKey, detailLookup, coreItemKey)
    if (ready == null) {
        return when (val gate = detailActionGate(targetKey = null, selectedKey = selectedItemKey)) {
            is DetailActionGate.Rejected -> DetailAnnotationOpenResult.Refused(gate.messageRes)
            DetailActionGate.Proceed -> error("a missing core can never pass the detail gate")
        }
    }
    val gate = detailActionGate(targetKey = ready.key, selectedKey = selectedItemKey)
    if (gate is DetailActionGate.Rejected) {
        return DetailAnnotationOpenResult.Refused(gate.messageRes)
    }
    val pdfAttachments = corePdfAttachments(ready.core)
    val attachment = resolveAnnotationAttachment(annotation.parentAttachmentKey, pdfAttachments)
        ?: return DetailAnnotationOpenResult.Refused(R.string.viewmodel_annotation_attachment_unavailable)
    return DetailAnnotationOpenResult.Open(
        core = ready.core,
        attachment = attachment,
        allPdfAttachments = pdfAttachments,
        pageIndex = pageIndex.coerceAtLeast(0)
    )
}

/** What the detail pane renders for the selected item: details for that key or a placeholder. */
internal sealed interface DetailPaneState<out T> {
    data object Empty : DetailPaneState<Nothing>
    data object Loading : DetailPaneState<Nothing>
    data object Missing : DetailPaneState<Nothing>
    data object Failed : DetailPaneState<Nothing>
    data class Loaded<T>(val details: T) : DetailPaneState<T>
}

/** Pane content gated by the selected key: a stale aggregate is never [Loaded]. */
internal fun <T> detailPaneState(
    selectedItemKey: String?,
    detailsKey: String?,
    details: T?,
    lookup: DetailLookup<*, *>
): DetailPaneState<T> {
    val current = valueForSelectedItem(selectedItemKey, detailsKey, details)
    if (current != null) return DetailPaneState.Loaded(current)
    return when (detailPlaceholder(selectedItemKey, lookup)) {
        DetailPlaceholder.EMPTY -> DetailPaneState.Empty
        DetailPlaceholder.LOADING -> DetailPaneState.Loading
        DetailPlaceholder.MISSING -> DetailPaneState.Missing
        DetailPlaceholder.FAILED -> DetailPaneState.Failed
    }
}

/** State the host hands to the detail pane from one lookup snapshot. */
internal data class DetailPaneHostState(
    val details: ItemDetailsState?,
    val lookup: DetailLookup<ItemCoreDetails, List<NoteSummaryRow>>,
    val onRetryDetails: () -> Unit
)

/** Gates the aggregate for [selectedItemKey] and forwards the lookup and retry action. */
internal fun detailPaneHostState(
    selectedItemKey: String?,
    lookup: DetailLookup<ItemCoreDetails, List<NoteSummaryRow>>,
    onRetryDetails: () -> Unit
): DetailPaneHostState {
    val ready = lookup as? DetailLookup.Ready<ItemCoreDetails, List<NoteSummaryRow>>
    val detailsForSelection = valueForSelectedItem(
        selectedItemKey = selectedItemKey,
        valueKey = ready?.core?.item?.key,
        value = ready?.let { readyValue ->
            ItemDetailsState(core = readyValue.core, noteSummaries = readyValue.noteSummaries)
        }
    )
    return DetailPaneHostState(
        details = detailsForSelection,
        lookup = lookup,
        onRetryDetails = onRetryDetails
    )
}

/**
 * Pure, so it is unit-tested: whether the only remedy for an attachment failure is on the
 * Settings → OneDrive card, which is what puts "去设置" on the snackbar.
 *
 * Decided by the type of the failure and its typed state, never by its wording. The user-facing
 * text used to be searched for three keywords, which made the action depend on how a message is
 * spelled in each language.
 *
 *  - [OneDriveAuthException]: the sign-in has to be done again ([OneDriveAuthException.requiresReauth]),
 *    or OneDrive is not configured at all. A network or server failure while a token is refreshed
 *    has neither, and Settings cannot fix it.
 *  - [SafeDownloadException]: a download failure reduced to allowlisted text. A Graph 401 that
 *    survived a token refresh, or a failure that tells the user to correct the OneDrive base path,
 *    is a case only Settings can fix; the flags say so.
 *  - [GraphUnauthorizedException]: that same refusal before it was sanitized.
 *
 * A local-folder failure is not decided here: it always routes to the folder picker instead.
 */
internal fun attachmentFailureNeedsOneDriveSettings(error: Throwable?): Boolean = when (error) {
    is OneDriveAuthException -> error.requiresReauth || error.oauthError == "not_configured"
    is SafeDownloadException -> error.requiresOneDriveSignIn || error.requiresOneDrivePathSettings
    is GraphUnauthorizedException -> true
    else -> false
}

/**
 * Whether [error] says the configured local folder is the problem. Such a failure always routes
 * to the folder picker ("重新选择文件夹"), never to the OneDrive settings card, whatever its text
 * says. [LocalMirrorCopyMismatchException] belongs here too: the folder holds the attachment but
 * contradicts Zotero's checksum, and only the user can replace that copy.
 *
 * The reader's primary open handles that one type before this decision, to offer "仍打开" /
 * "改从 OneDrive 重新下载". External open and in-reader switch never let it reach this decision:
 * their resolver ignores an unverified mirror copy and falls back to the verified cache or
 * Graph, so this branch is left to the folder-only path, which has no fallback.
 */
internal fun attachmentFailureIsLocalFolderProblem(error: Throwable?): Boolean = when (error) {
    is LocalMirrorPermissionRevokedException,
    is LocalMirrorUnavailableException,
    is LocalMirrorAttachmentMissingException,
    is LocalMirrorCopyMismatchException -> true
    else -> false
}

/** Which actionable snackbar [showAttachmentFailure] shows, decided only by the failure type. */
internal enum class AttachmentFailureActionType { NONE, RESELECT_FOLDER, OPEN_SETTINGS }

internal data class AttachmentFailureSnackbar(
    val message: String,
    val action: AttachmentFailureActionType,
    val actionLabelRes: Int? = null
)

internal fun formatAttachmentErrorMessage(error: Throwable, strings: AppStrings): String =
    SecretRedactor.userFacing(
        t = error,
        fallback = strings[R.string.viewmodel_attachment_load_failed]
    )

/**
 * The full snackbar description for an attachment failure: SecretRedactor-sanitized message plus
 * the action chosen by type. A local-folder problem always offers the folder picker, ahead of the
 * OneDrive settings card, whatever the wording says.
 */
internal fun attachmentFailureSnackbar(
    prefix: String?,
    error: Throwable,
    strings: AppStrings
): AttachmentFailureSnackbar = attachmentFailureSnackbar(
    prefix = prefix,
    detail = formatAttachmentErrorMessage(error, strings),
    error = error,
    strings = strings
)

internal fun attachmentFailureSnackbar(
    prefix: String?,
    detail: String,
    error: Throwable,
    strings: AppStrings
): AttachmentFailureSnackbar {
    val message = if (prefix.isNullOrBlank()) {
        detail
    } else {
        strings.format(R.string.viewmodel_attachment_failure_with_prefix, prefix, detail)
    }
    return when {
        attachmentFailureIsLocalFolderProblem(error) -> AttachmentFailureSnackbar(
            message = message,
            action = AttachmentFailureActionType.RESELECT_FOLDER,
            actionLabelRes = R.string.viewmodel_action_reselect_folder_attachment
        )
        attachmentFailureNeedsOneDriveSettings(error) -> AttachmentFailureSnackbar(
            message = message,
            action = AttachmentFailureActionType.OPEN_SETTINGS,
            actionLabelRes = R.string.viewmodel_action_open_settings_attachment
        )
        else -> AttachmentFailureSnackbar(
            message = message,
            action = AttachmentFailureActionType.NONE
        )
    }
}

/**
 * Whether the active PDF sources are folder-only: no OneDrive source is configured and the
 * probed local folder is accessible. Shared by the reader open and the collection prefetch.
 */
internal fun prefetchLocalOnly(hasOneDriveSource: Boolean, hasLocalFolderSource: Boolean): Boolean =
    !hasOneDriveSource && hasLocalFolderSource

/** One action the copy-mismatch dialog can offer. */
internal enum class LocalCopyMismatchAction {
    OPEN_ANYWAY,

    /** Only offered when OneDrive is configured; it bypasses the local folder. */
    REDOWNLOAD_FROM_ONEDRIVE,
    CANCEL
}

/**
 * The buttons of the copy-mismatch dialog. "仍打开" and "取消" always exist; "改从 OneDrive
 * 重新下载" only makes sense when that source is configured, so a folder-only setup never sees
 * a button that cannot work.
 */
internal fun localCopyMismatchActions(hasOneDriveSource: Boolean): List<LocalCopyMismatchAction> =
    if (hasOneDriveSource) {
        listOf(
            LocalCopyMismatchAction.OPEN_ANYWAY,
            LocalCopyMismatchAction.REDOWNLOAD_FROM_ONEDRIVE,
            LocalCopyMismatchAction.CANCEL
        )
    } else {
        listOf(LocalCopyMismatchAction.OPEN_ANYWAY, LocalCopyMismatchAction.CANCEL)
    }

/**
 * A reader open that failed because the local folder holds a copy contradicting Zotero's
 * checksum, waiting for the user's decision. It carries everything the retry needs, so "仍打开"
 * can publish the same reader session an ordinary open would have.
 */
data class LocalCopyMismatchPrompt(
    val attachment: AttachmentEntity,
    val item: ItemEntity,
    val allPdfAttachments: List<AttachmentEntity>,
    val initialPageOverride: Int?,
    /** Captured when the failure is reported: decides whether "改从 OneDrive 重新下载" is shown. */
    val hasOneDriveSource: Boolean
)

data class PdfSwitchProgress(
    val targetAttachment: AttachmentEntity,
    val targetPageIndex: Int,
    /**
     * True when a readable local folder is configured, so the switch may be served by the mirror
     * or the app cache. The overlay must not describe that as a OneDrive download.
     */
    val fromLocalFolder: Boolean = false
)

data class OpenPdfReaderState(
    val session: PdfDocumentSession,
    /**
     * CursorWindow-safe note summaries (`key` / `title` / `dateModified` plus a bounded
     * preview), never full `htmlContent` / `plainText`. The PDF split pane reads a single body
     * on demand via [MainViewModel.loadNoteSafely] when the user expands that note.
     */
    val noteSummaries: List<NoteSummaryRow>,
    val annotations: List<AnnotationEntity>,
    val switchingProgress: PdfSwitchProgress? = null,
    /**
     * The user's stored manual original <-> translation pair for the session's item. Null means
     * automatic detection, so a reader opened before this feature (or after "清除双语配对")
     * behaves exactly as it always did.
     */
    val bilingualPair: BilingualPairEntity? = null
)

data class CollectionPrefetchState(
    val collectionKey: String,
    val collectionName: String,
    val completed: Int,
    val total: Int
)

sealed interface ZoteroKeyValidationUiState {
    data object Idle : ZoteroKeyValidationUiState
    /**
     * Work is in flight and the button is busy. [label] is what the button says: verifying a Key
     * and storing a confirmed account switch are both reported as what they actually are.
     * [accountSwitch] is true only while a confirmed switch is waiting or storing its Key, so a
     * reader that does not show [label] can still tell the two apart.
     */
    data class Validating(
        val label: String,
        val accountSwitch: Boolean = false
    ) : ZoteroKeyValidationUiState
    /**
     * The Key is valid but belongs to another Zotero account than the configured one. Nothing has
     * been saved and the library is intact; [keyInfo] is held only until the user confirms the
     * switch ([MainViewModel.confirmZoteroAccountSwitch]) or cancels it
     * ([MainViewModel.cancelZoteroAccountSwitch]).
     *
     * [currentUserId] / [currentUsername] are the account the confirmation names as the one being
     * replaced. The consent given for them is only honoured while that is still the configured
     * account, so it can never clear the local data of an account the user was not told about.
     */
    data class AwaitingAccountSwitchConfirmation(
        val keyInfo: ZoteroKeyInfo,
        val currentUserId: String,
        val currentUsername: String?
    ) : ZoteroKeyValidationUiState
    data class Success(
        val userId: String,
        val username: String,
        val canReadLibrary: Boolean,
        val canReadNotes: Boolean,
        val hasWriteAccess: Boolean,
        val readOnlyVerified: Boolean
    ) : ZoteroKeyValidationUiState
    data class Error(val message: String) : ZoteroKeyValidationUiState
}

/**
 * What the Settings card says about the manual update check. The check runs only on an explicit
 * tap, and this state is held in memory only:
 * nothing is persisted, and a new process starts at [Idle].
 */
sealed interface UpdateCheckUiState {
    /** No check has run in this process. */
    data object Idle : UpdateCheckUiState

    data object Checking : UpdateCheckUiState

    data class UpToDate(val version: String) : UpdateCheckUiState

    data class Available(val version: String, val releasePageUrl: String) : UpdateCheckUiState

    data class Failed(val reason: AppUpdateCheckFailure, val detail: String) : UpdateCheckUiState
}

/**
 * Snackbar payload with an optional action. Plain [String] feedback still goes through
 * [MainViewModel.emitSnackbar]; actionable feedback (e.g. "retry sync") uses the same channel so
 * MainScreen owns a single SnackbarHost and action callbacks always run on the main dispatcher.
 *
 * Localizable messages carry structured [content] and are resolved in the language active when
 * displayed; the [message] constructor keeps literal callers unchanged.
 */
data class UiSnackbar(
    val content: SnackbarContent,
    val actionLabel: String? = null,
    val action: (() -> Unit)? = null,
    /** Stays on screen until dismissed: a result that must be read, not glanced at. */
    val persistent: Boolean = false,
    /**
     * A report the user has to see: it goes ahead of other waiting messages and stays until
     * dismissed. Set it together with [persistent], which is what the timing rule reads.
     */
    val mustRead: Boolean = false,
    /** Messages sharing a topic can be withdrawn together once they are out of date. */
    val topic: String? = null
) {
    constructor(
        message: String,
        actionLabel: String? = null,
        action: (() -> Unit)? = null,
        persistent: Boolean = false,
        mustRead: Boolean = false,
        topic: String? = null
    ) : this(
        content = SnackbarContent.Literal(message),
        actionLabel = actionLabel,
        action = action,
        persistent = persistent,
        mustRead = mustRead,
        topic = topic
    )

    /**
     * Text of a literal message. Structured content has no language-independent text; resolve it
     * with [snackbarPresentation] instead, so the display language is always respected.
     */
    val message: String
        get() = when (val payload = content) {
            is SnackbarContent.Literal -> payload.text
            is SnackbarContent.CacheNotice -> error(
                "Structured snackbar content must be resolved in the display language"
            )
        }
}

/** Topic of the "finishing OneDrive sign-in" message, withdrawn once the sign-in has a result. */
private const val OAUTH_PROCESSING_TOPIC = "oauth-processing"

/** Topic of the over-limit prefetch prompt, withdrawn when a library reset or new prefetch starts. */
private const val PREFETCH_LIMIT_PROMPT_TOPIC = "prefetch-limit-prompt"
internal const val BATCH_CONFIRM_DEBOUNCE_MS = 1_000L

/** Longer than this is not read within the short snackbar duration, in any language. */
const val SNACKBAR_LONG_MESSAGE_CHARACTERS = 120

/** How long a snackbar stays on screen. */
enum class SnackbarTiming {
    /** About four seconds. */
    SHORT,

    /** About ten seconds. */
    LONG,

    /** Until the user dismisses it. */
    UNTIL_DISMISSED
}

/**
 * Pure, so the rule is unit-tested. A [UiSnackbar.persistent] message stays until dismissed. A
 * message with an action to tap, or a text too long to read in four seconds (more than
 * [SNACKBAR_LONG_MESSAGE_CHARACTERS] characters, or more than one line), gets the long duration.
 * The length rule matters most in English, where the same notice is several times longer than
 * the Chinese one.
 */
fun snackbarTiming(message: UiSnackbar, text: String = message.message): SnackbarTiming = when {
    message.persistent -> SnackbarTiming.UNTIL_DISMISSED
    message.actionLabel != null ||
        text.length > SNACKBAR_LONG_MESSAGE_CHARACTERS ||
        text.indexOf('\n') >= 0 -> SnackbarTiming.LONG
    else -> SnackbarTiming.SHORT
}

/**
 * Pure staleness policy shared by every async write-back guard.
 *
 * A result may only write credentials/cache pointers/reader state when it belongs to the current
 * clear generation and no clear is running. `startedWhileClearing` covers a writer that was
 * started after the generation was bumped but during the clear window (e.g. a browser OAuth
 * callback that arrived while the wipe was in progress).
 *
 * Kept free of Android and coroutine types so the policy itself can be unit-tested on the JVM.
 */
internal fun isStaleClearResult(
    resultEpoch: Long,
    currentEpoch: Long,
    startedWhileClearing: Boolean = false,
    clearingNow: Boolean = false
): Boolean = startedWhileClearing || clearingNow || resultEpoch != currentEpoch

/** One in-flight ViewModel writer: a named task plus the attachment whose download it owns. */
internal data class ClearableWriter(
    val name: String,
    val job: Job,
    val attachmentKey: String?
)

/**
 * Registry of every ViewModel coroutine that can write credentials, cache pointers, the library
 * database or the PDF reader state.
 *
 * "Clear all" must stop these writers *before* wiping data. Cancelling alone is not enough: a
 * blocking OkHttp call or a SAF `InputStream.read` cannot be interrupted mid-block, so the
 * coroutine may still run its write after `cancel()`. [stopAll] therefore cancels first and then
 * joins; once it returns, every writer has finished and any write it made has landed on disk/db
 * before the wipe, so the wipe removes it instead of racing it.
 *
 * Deliberately free of Android types so the order (cancel all, then join all, including jobs that
 * are already cancelling) can be exercised by a plain JVM test.
 */
internal class ClearAllWriters {

    private data class Entry(val name: String, val attachmentKey: String?)

    private val entries = LinkedHashMap<Job, Entry>()

    @Synchronized
    fun track(name: String, job: Job, attachmentKey: String? = null) {
        entries[job] = Entry(name, attachmentKey)
    }

    @Synchronized
    fun untrack(job: Job) {
        entries.remove(job)
    }

    @Synchronized
    fun size(): Int = entries.size

    /**
     * Cancels every tracked writer, asks the file service to abort the downloads they own, then
     * joins them all. Jobs that are already cancelling are joined too: `isActive == false` only
     * means cancellation was requested, not that the blocking section returned.
     *
     * The join is bounded: a SAF `InputStream.read` against a stuck DocumentsProvider cannot be
     * interrupted, and an unbounded join would freeze "clear all" (and its UI lock) forever. After
     * [joinTimeoutMillis] the wipe proceeds anyway; a late writer is then rejected by the clear
     * epoch, and anything it wrote before that is removed by the wipe.
     *
     * Returns the names of the writers that were still running, for the clear-all diagnostics
     * breadcrumb (and for a JVM test that asserts every writer was cancelled and joined).
     */
    suspend fun stopAll(
        joinTimeoutMillis: Long = DEFAULT_JOIN_TIMEOUT_MS,
        except: Job? = null,
        cancelAttachmentDownload: (String) -> Unit
    ): List<String> {
        val pending = synchronized(this) {
            entries
                .filterKeys { !it.isCompleted && it !== except }
                .map { (job, entry) -> ClearableWriter(entry.name, job, entry.attachmentKey) }
        }
        // A cooperative download loop checks its handle at the next chunk. Signal it before
        // `cancel()` so a coroutine that ignores cancellation stops copying as early as possible.
        pending.mapNotNull { it.attachmentKey }.distinct().forEach(cancelAttachmentDownload)
        pending.forEach { it.job.cancel() }
        pending.forEach { writer ->
            withTimeoutOrNull(joinTimeoutMillis) { writer.job.join() }
        }
        synchronized(this) { pending.forEach { entries.remove(it.job) } }
        return pending.map { it.name }
    }

    companion object {
        /** Upper bound for one writer join; generous enough for a slow disk, bounded for a hang. */
        internal const val DEFAULT_JOIN_TIMEOUT_MS = 5_000L
    }
}

/**
 * Single-owner coordinator for the one PDF open/switch request that may commit a reader session.
 *
 * Every new open or switch call [begin]s a new request, which immediately supersedes the previous
 * one: the previous coroutine may still be finishing a blocking download/hash, but
 * [isCurrent] is false, so it must not write the session, clear the download overlay, or show its
 * own failure. The progress target is owned by the same request, so an older switch can never
 * clear a newer switch's progress.
 *
 * All methods are called from the main dispatcher only; the class is free of Android/coroutine
 * types so the A→B→C ordering can be unit-tested on the JVM.
 */
internal class ReaderRequestCoordinator {

    enum class Kind { OPEN, SWITCH }

    data class Request(val id: Long, val kind: Kind, val attachmentKey: String)

    data class Snapshot(val current: Request?, val progressTargetKey: String?)

    private var nextId: Long = 0L
    private var current: Request? = null
    private var progressTargetKey: String? = null

    /** Starts a new request and invalidates every older one. Clears the old progress target. */
    fun begin(kind: Kind, attachmentKey: String): Request {
        val request = Request(++nextId, kind, attachmentKey)
        current = request
        progressTargetKey = null
        return request
    }

    fun currentRequest(): Request? = current

    /**
     * The request still in flight for [attachmentKey], or null. A second tap on the PDF that has
     * the intent keeps that request (it only refines where the reader lands); the download is not
     * the request's to stop, see [PdfFileTaskCoordinator].
     */
    fun inFlightFor(attachmentKey: String): Request? =
        current?.takeIf { it.attachmentKey == attachmentKey }

    /** True only for the most recently begun request. */
    fun isCurrent(request: Request?): Boolean = request != null && current == request

    /**
     * Publishes the download overlay only for the owning switch request. Returns false when
     * [request] was superseded (or is an open request, which never owns switch progress).
     */
    fun publishProgress(request: Request, targetAttachmentKey: String): Boolean {
        if (!isCurrent(request) || request.kind != Kind.SWITCH) return false
        progressTargetKey = targetAttachmentKey
        return true
    }

    /** Clears progress only when [request] still owns it; never touches a newer attempt's progress. */
    fun clearProgress(request: Request): Boolean {
        if (!isCurrent(request)) return false
        if (progressTargetKey == null) return false
        progressTargetKey = null
        return true
    }

    /**
     * Ends [request] if it is current. Returns false for a superseded request so its late
     * completion cannot clear the active progress.
     */
    fun finish(request: Request): Boolean {
        if (!isCurrent(request)) return false
        current = null
        progressTargetKey = null
        return true
    }

    /** Invalidates whatever is in flight (closing the reader). Returns the request that was active. */
    fun reset(): Request? {
        val previous = current
        current = null
        progressTargetKey = null
        return previous
    }

    fun snapshot(): Snapshot = Snapshot(current, progressTargetKey)
}

/**
 * Guards the switch after the download returned: a stale clear epoch or a superseded request
 * returns false without touching progress or the session. Only the current request clears its
 * own overlay and runs [onCurrent].
 */
internal suspend fun afterSwitchDownloadReturns(
    isStaleEpoch: () -> Boolean,
    readerCoordinator: ReaderRequestCoordinator,
    request: ReaderRequestCoordinator.Request,
    clearProgress: () -> Unit,
    onCurrent: suspend () -> Unit
): Boolean {
    if (isStaleEpoch() || !readerCoordinator.isCurrent(request)) return false
    clearProgress()
    onCurrent()
    return true
}

/**
 * Commits a switched session only while [request] still owns the reader and the live session
 * still shows [sourceSession]'s attachment, both before and after refreshing the alternates.
 */
internal suspend fun commitSwitchedSessionWhenStillCurrent(
    readerCoordinator: ReaderRequestCoordinator,
    request: ReaderRequestCoordinator.Request,
    sourceSession: PdfDocumentSession,
    refreshAlternates: suspend () -> List<AttachmentEntity>,
    readSession: () -> PdfDocumentSession?,
    clearProgress: () -> Unit,
    writeSession: (PdfDocumentSession, List<AttachmentEntity>) -> Unit
): Boolean {
    if (!readerCoordinator.isCurrent(request)) return false
    val beforeIo = readSession() ?: return false
    if (beforeIo.activeAttachment.key != sourceSession.activeAttachment.key) return false

    val refreshedAlternates = refreshAlternates()

    // Re-check after the IO hop: the reader may have closed or another request may have won.
    if (!readerCoordinator.isCurrent(request)) return false
    val latestSession = readSession() ?: return false
    if (latestSession.activeAttachment.key != sourceSession.activeAttachment.key) return false

    clearProgress()
    writeSession(latestSession, refreshedAlternates)
    return true
}

/**
 * Cancels the download for [attachmentKey] owned by [ownerJob] without touching other operations
 * queued or running for the same attachment. A non-scoped service (test double or legacy
 * implementation) falls back to the whole-key [OneDriveFileService.cancelDownload].
 */
internal fun cancelOwnedDownloadOperation(
    files: OneDriveFileService,
    attachmentKey: String,
    ownerJob: Job?
): Boolean {
    val scoped = files as? ScopedDownloadCanceller
    if (scoped == null) {
        files.cancelDownload(attachmentKey)
        return true
    }
    return if (ownerJob != null) {
        scoped.cancelOperation(attachmentKey, ownerJob)
    } else {
        scoped.cancelActiveDownload(attachmentKey)
    }
}

/**
 * Refreshes offline truth once the cancelled download for [attachmentKey] has actually stopped:
 * waits for [ownerJob] to finish (including any commit-window cleanup), or falls back to a bounded
 * [DownloadQuiescer.awaitDownloadIdle] wait, and then invokes [refresh] exactly once.
 */
internal suspend fun refreshOfflineTruthAfterDownloadStops(
    ownerJob: Job?,
    quiescer: DownloadQuiescer?,
    attachmentKey: String?,
    timeoutMillis: Long = 2_000L,
    refresh: () -> Unit
) {
    when {
        ownerJob != null -> ownerJob.join()
        quiescer != null && attachmentKey != null -> {
            withTimeoutOrNull(timeoutMillis) {
                quiescer.awaitDownloadIdle(attachmentKey, timeoutMillis)
            }
        }
    }
    refresh()
}

/**
 * Publishes an opened PDF's session only while [request] is current and no clear started, both
 * before and after the blocking refresh. A stale open leaves the overlay and session untouched.
 */
internal suspend fun publishOpenedPdfSessionFlow(
    readerCoordinator: ReaderRequestCoordinator,
    request: ReaderRequestCoordinator.Request,
    isStaleEpoch: () -> Boolean,
    refreshAttachment: suspend () -> AttachmentEntity,
    refreshAlternates: suspend () -> List<AttachmentEntity>,
    clearProgress: () -> Unit,
    markFailedKey: (String) -> Unit,
    writeSession: (AttachmentEntity, List<AttachmentEntity>) -> Unit
): Boolean = publishPdfSessionAfterVerify(
    readerCoordinator = readerCoordinator, request = request, isStaleEpoch = isStaleEpoch,
    attemptGeneration = 0L, currentSessionGeneration = { 0L },
    refreshAttachment = refreshAttachment, refreshAlternates = refreshAlternates,
    verifyOpen = { Result.success(Unit) }, clearProgress = clearProgress,
    markFailedKey = markFailedKey, markReadOnOpen = {},
    writeSession = { attachment, alternates, openVerified ->
        if (openVerified) writeSession(attachment, alternates)
    }
) == PdfOpenPublishOutcome.Verified

/**
 * Result of the copy-mismatch redownload source selection: the winning result and the label shown
 * in the reload success/failure copy.
 */
internal data class RedownloadSourceOutcome(
    val result: Result<File>,
    val sourceLabel: String
)

/**
 * Picks the source for "改从 OneDrive 重新下载" without touching Android state: when OneDrive is
 * configured it is tried first; a non-cancelled OneDrive failure may fall back to a readable
 * local mirror, while local-only setups never contact OneDrive.
 */
internal suspend fun redownloadAttachmentFromSources(
    attachment: AttachmentEntity,
    oneDriveSource: Boolean,
    localSource: Boolean,
    redownloadFromOneDrive: suspend (AttachmentEntity) -> Result<File>,
    ensureLocalMirror: suspend (AttachmentEntity) -> Result<File>,
    strings: AppStrings
): RedownloadSourceOutcome {
    if (oneDriveSource) {
        val remoteResult = redownloadFromOneDrive(attachment)
        val remoteFailure = remoteResult.exceptionOrNull()
        if (remoteResult.isSuccess) {
            return RedownloadSourceOutcome(remoteResult, "OneDrive")
        }
        if (localSource && remoteFailure !is CancellationException) {
            val localResult = ensureLocalMirror(attachment)
            if (localResult.isSuccess) {
                return RedownloadSourceOutcome(
                    localResult,
                    strings[R.string.viewmodel_attachment_source_local_folder]
                )
            }
        }
        return RedownloadSourceOutcome(remoteResult, "OneDrive")
    }
    val localResult = ensureLocalMirror(attachment)
    return RedownloadSourceOutcome(
        localResult,
        strings[R.string.viewmodel_attachment_source_local_folder_mirror]
    )
}

/**
 * Where the open of one file task will land (see [PdfFileTaskCoordinator]). A later request for
 * the same attachment never restarts that task; one that names a page (an annotation's "定位")
 * only refines this value, so the reader lands on the annotation instead of on the page the first
 * tap asked for. Free of Android and coroutine types, so the rule is unit-tested; the one in
 * production is only touched on the main dispatcher.
 */
internal class OpenLandingPage(initialPage: Int?) {
    var page: Int? = initialPage
        private set

    /** A request without a page (a plain tap on the action) leaves a page another request named. */
    fun refine(requestedPage: Int?) {
        if (requestedPage != null) page = requestedPage
    }
}

internal fun transferCancelNoticeMessage(
    notice: io.github.lionelsy.zoteroreader.sync.transfer.TransferNotice,
    strings: AppStrings
): String = when (notice.reason) {
    TransferCancelReason.SYSTEM_TIMEOUT -> strings[R.string.transfer_system_timeout_notice]
    else -> strings[R.string.viewmodel_prefetch_cancelled]
}

/** User-facing summary of a completed prefetch; testable without Android/Room. */
internal fun prefetchSummary(collectionName: String, report: PrefetchReport, strings: AppStrings): String {
    val parts = buildList {
        add(
            strings.plural(
                R.plurals.viewmodel_prefetch_summary_available,
                report.available,
                report.available,
                report.retainedCache,
                report.mirrored
            )
        )
        if (report.evicted > 0) {
            add(strings.plural(R.plurals.viewmodel_prefetch_summary_evicted, report.evicted, report.evicted))
        }
        if (report.failed > 0) {
            add(strings.plural(R.plurals.viewmodel_prefetch_summary_failed, report.failed, report.failed))
        }
        if (report.skippedOverLimit > 0) {
            add(
                strings.plural(
                    R.plurals.viewmodel_prefetch_summary_skipped_limit,
                    report.skippedOverLimit,
                    report.skippedOverLimit
                )
            )
        }
    }
    return strings.format(
        R.string.viewmodel_prefetch_summary_header,
        collectionName,
        parts.joinToString(strings[R.string.viewmodel_prefetch_summary_separator])
    )
}

/**
 * User-facing prompt shown before a prefetch whose estimated download volume exceeds the cache
 * budget; the completed message fills R.string.viewmodel_prefetch_limit_prompt with the
 * collection name, [PrefetchPlan.toCacheCount], and the formatted estimated and available sizes.
 */
internal fun prefetchLimitPromptMessage(
    collectionName: String,
    plan: PrefetchPlan,
    strings: AppStrings
): String = strings.format(
    R.string.viewmodel_prefetch_limit_prompt,
    collectionName,
    plan.toCacheCount,
    formatBytes(plan.estimatedDownloadBytes),
    formatBytes(plan.availableCacheBytes)
)

/**
 * The user's own sign-out of OneDrive, and what to tell them about it.
 *
 * This goes through [OneDriveAuthService.signOutForGood], never through plain `signOut()`: only
 * the button in Settings is a deletion the user asked for, and only that one may cost the saved
 * credentials when the secure store cannot write it. The plain confirmation is the whole truth
 * while the store kept persisting, and when it was not persisting and nothing readable was left
 * behind by an earlier launch: then this sign-out changed nothing a later launch could read.
 * When it had to give that up, the Zotero Key will be asked for again, the sign-out may even come
 * back with the next launch, and the notice stays on screen until it is dismissed, ahead of
 * whatever else is waiting: it is the only place that says so at the moment, and the storage
 * diagnostics in Settings do not survive a restart.
 */
internal suspend fun signOutOneDriveFromSettings(
    auth: OneDriveAuthService,
    strings: AppStrings
): UiSnackbar {
    val outcome = auth.signOutForGood()
    val template = when (outcome) {
        OneDriveSignOut.SIGNED_OUT -> return UiSnackbar(strings[R.string.viewmodel_onedrive_signed_out])
        OneDriveSignOut.SAVED_CREDENTIALS_CLEARED -> R.string.viewmodel_onedrive_signed_out_storage_cleared
        OneDriveSignOut.SAVED_CREDENTIALS_LEFT_BEHIND -> R.string.viewmodel_onedrive_signed_out_storage_left_behind
        OneDriveSignOut.SAVED_CREDENTIALS_LEFT_UNRECORDED ->
            R.string.viewmodel_onedrive_signed_out_storage_left_unrecorded
    }
    // The last two differ only in what the next launch will do, which is whether the disk took the
    // record of the wipe. A retry is promised only while that is known to be on the disk.
    val retry = when (outcome) {
        OneDriveSignOut.SAVED_CREDENTIALS_LEFT_BEHIND -> R.string.viewmodel_onedrive_sign_out_retry_promised
        OneDriveSignOut.SAVED_CREDENTIALS_LEFT_UNRECORDED -> R.string.viewmodel_onedrive_sign_out_retry_not_promised
        else -> null
    }
    val message = if (retry != null) strings.format(template, strings[retry]) else strings[template]
    return UiSnackbar(message = message, persistent = true, mustRead = true)
}

/**
 * Hands the Settings sign-out report to the snackbar queue. Kept apart from [MainViewModel] so the
 * hand-off can run on the plain JVM, where the ViewModel cannot be built.
 */
internal suspend fun enqueueOneDriveSignOutNotice(
    auth: OneDriveAuthService,
    strings: AppStrings,
    queue: SnackbarQueue
) {
    queue.enqueue(signOutOneDriveFromSettings(auth, strings))
}

/**
 * Where [MainViewModel.openExternalUrl] sends one address, decided before any Intent is built.
 *
 * A note's `mailto:` link must keep its scheme: prefixing it with `https://` produced
 * `https://mailto:…`, which no app can open. It is only accepted after the mail-specific
 * validation in [ExternalPdfOpener.openEmail]. Everything without an `http(s)` scheme is accepted
 * only as a bare DOI, a `doi:` value or a bare domain, which the opener resolves to `https://`;
 * every other scheme is rejected without being rewritten.
 */
internal sealed interface ExternalUrlOpenPlan {
    data class Web(val url: String) : ExternalUrlOpenPlan
    data class Email(val mailtoUrl: String) : ExternalUrlOpenPlan
    data object Unsupported : ExternalUrlOpenPlan
}

internal fun resolveExternalUrlOpenPlan(raw: String): ExternalUrlOpenPlan {
    val trimmed = raw.trim()
    if (trimmed.isEmpty()) return ExternalUrlOpenPlan.Unsupported
    val mailto = ExternalPdfOpener.normalizeSafeMailtoUrl(trimmed)
    if (mailto != null) return ExternalUrlOpenPlan.Email(mailto)
    if (trimmed.startsWith("http://", ignoreCase = true) ||
        trimmed.startsWith("https://", ignoreCase = true)
    ) {
        return ExternalUrlOpenPlan.Web(trimmed)
    }
    val normalized = ExternalPdfOpener.normalizeSafeExternalUrl(trimmed)
        ?: return ExternalUrlOpenPlan.Unsupported
    return ExternalUrlOpenPlan.Web(normalized)
}

@OptIn(ExperimentalCoroutinesApi::class, FlowPreview::class)
class MainViewModel(
    private val deps: AppDependencies,
    private val application: ZoteroOdApplication,
    private val startupSeed: StartupUiSeed? = null,
    private val deferredRuntime: Boolean = false,
    private val runtimeServices: MainViewModelRuntimeServices? = null
) : ViewModel() {

    init {
        require(!deferredRuntime || startupSeed != null) {
            "deferred startup requires a general-preferences seed"
        }
        require(runtimeServices == null || !deferredRuntime) {
            "runtimeServices cannot be combined with deferredRuntime"
        }
    }

    private val runtimeWiring: MainViewModelRuntimeWiring by lazy(LazyThreadSafetyMode.NONE) { MainViewModelRuntimeWiring(deferredRuntime, runtimeServices, boundCoordinator = { boundTransferCoordinator }, boundGate = { boundMaintenanceGate }, boundClearAllOwner = { boundClearAllOwner }, boundSyncController = { boundSyncController }, applicationCoordinator = { application.transferCoordinator }, applicationClearAllOwner = { application.clearAllData.asClearAllDataOwner() }, applicationSyncController = { application.syncController }) }

    @Volatile
    private var boundPrefs: AppPreferences? = null

    @Volatile
    private var boundZoteroSync: ZoteroSyncService? = null

    @Volatile
    private var boundOneDriveAuth: OneDriveAuthService? = null

    @Volatile
    private var boundOneDriveFiles: OneDriveFileService? = null

    @Volatile
    private var boundPdfCache: PdfCacheService? = null

    @Volatile
    private var boundClearAllOwner: ClearAllDataOwner? = null

    @Volatile
    private var boundSyncController: SyncController? = null

    @Volatile
    private var boundTransferCoordinator: PdfTransferCoordinator? = null

    @Volatile
    private var boundMaintenanceGate: MaintenanceGate? = null

    private val libraryDaoSlot = MutableStateFlow<LibraryDao?>(
        if (deferredRuntime) null else deps.database.libraryDao()
    )

    private val libraryDao: LibraryDao
        get() = libraryDaoSlot.value ?: error("Library database is not bound yet")

    private val prefs: AppPreferences
        get() = boundPrefs ?: if (deferredRuntime) {
            error("Preferences are not bound yet")
        } else {
            deps.prefs
        }

    private val zoteroSync: ZoteroSyncService
        get() = boundZoteroSync ?: if (deferredRuntime) {
            error("Zotero sync is not bound yet")
        } else {
            deps.zoteroSync
        }

    private val oneDriveAuth: OneDriveAuthService
        get() = boundOneDriveAuth ?: if (deferredRuntime) {
            error("OneDrive auth is not bound yet")
        } else {
            deps.oneDriveAuth
        }

    private val oneDriveFiles: OneDriveFileService
        get() = boundOneDriveFiles ?: if (deferredRuntime) {
            error("OneDrive files are not bound yet")
        } else {
            deps.oneDriveFiles
        }

    private val pdfCache: PdfCacheService
        get() = boundPdfCache ?: if (deferredRuntime) {
            error("PDF cache is not bound yet")
        } else {
            deps.pdfCache
        }

    private val syncController: SyncController
        get() = runtimeWiring.syncControllerOrNull ?: if (deferredRuntime) {
            error("Sync controller is not bound yet")
        } else {
            error("Sync controller is not wired")
        }

    private val transferCoordinator: PdfTransferCoordinator?
        get() = runtimeWiring.apiCoordinator

    private val isolatedReadingProgressRestore: ReadingProgressRestore by lazy {
        ReadingProgressRestore(
            pendingFile = File(application.cacheDir, "isolated-imported-reading-progress.json"),
            currentUserId = { prefs.zoteroUserId },
            library = object : ReadingProgressStore {
                override suspend fun itemRows(keys: List<String>): Map<String, ReadingProgressItemRow> = emptyMap()
                override suspend fun attachmentRows(keys: List<String>): Map<String, ReadingProgressAttachmentRow> = emptyMap()
                override suspend fun writeItem(item: ReadingProgressItem) = Unit
                override suspend fun writeAttachment(attachment: ReadingProgressAttachment) = Unit
            },
            groups = ReadingProgressGroups(
                collapsed = { prefs.collapsedCollectionKeys },
                pinned = { prefs.pinnedCollectionKeys },
                save = { collapsed, pinned -> prefs.collapsedCollectionKeys = collapsed; prefs.pinnedCollectionKeys = pinned }
            )
        )
    }

    private fun runtimeCancelOAuthCallbacks() {
        val services = runtimeServices
        if (services == null) {
            application.cancelOAuthCallbacks()
        } else {
            services.oauthCallbacks?.cancelCallbacks()
        }
    }

    private fun runtimeBeginAuxiliaryMaintenance(): () -> Unit = runtimeServices?.let { it.beginAuxiliaryMaintenance?.invoke() ?: {} } ?: application.beginAuxiliaryMaintenance()

    private fun runtimeReadingProgressRestore(): ReadingProgressRestore? = runtimeServices?.let { it.readingProgress } ?: if (runtimeServices == null) application.readingProgressRestore else null

    /**
     * Runs one interactive transfer through the explicit coordinator when one is wired.
     * Cancelling the caller's waiter coroutine never cancels the physical transfer; only an
     * explicit [TransferHandle.cancelItem] or maintenance cancellation does. Legacy
     * direct-construction tests keep the synchronous file-service path.
     */
    private suspend fun resolveViaCoordinator(
        attachment: AttachmentEntity,
        kind: TransferKind,
        redownload: Boolean = false,
        resolver: suspend () -> Result<File>
    ): Result<File> = resolveInteractiveTransfer(
        runtimeWiring.explicitCoordinator,
        attachment,
        kind,
        redownload,
        resolver
    )

    private val _runtimeReady = MutableStateFlow(!deferredRuntime)
    private val _settingsLoaded = MutableStateFlow(!deferredRuntime)
    val settingsLoaded: StateFlow<Boolean> = _settingsLoaded.asStateFlow()

    private val transferQueueSlot: MutableStateFlow<TransferQueueSnapshot> =
        MutableStateFlow(TransferQueueSnapshot())
    val transferQueue: StateFlow<TransferQueueSnapshot> = transferQueueSlot.asStateFlow()
    val transferNotices: StateFlow<List<io.github.lionelsy.zoteroreader.sync.transfer.TransferNotice>> =
        if (deferredRuntime || runtimeServices != null) {
            MutableStateFlow(emptyList())
        } else {
            application.transferCoordinator.notices
        }

    private val _batchConfirmState = MutableStateFlow<BatchDownloadConfirmState?>(null)
    val batchConfirmState: StateFlow<BatchDownloadConfirmState?> = _batchConfirmState.asStateFlow()

    private var batchConfirmRequest: TranslationBatchRequest? = null
    private var batchConfirmToken = 0L
    private var batchConfirmDebounceJob: Job? = null
    private var activeTranslationBatchJob: Job? = null
    private var activeTranslationBatchId: String? = null
    private var activeCollectionBatchId: String? = null
    private val collectionBatchIds = HashMap<String, String>()

    private var startupSettingsArrived = !deferredRuntime
    private var startupOwnerBound = !deferredRuntime
    private var startupAccountArrived = !deferredRuntime
    private val startupObserverGate = StartupObserverGate()

    private data class BoundRuntime(
        val prefs: AppPreferences,
        val libraryDao: LibraryDao,
        val zoteroSync: ZoteroSyncService,
        val oneDriveAuth: OneDriveAuthService,
        val oneDriveFiles: OneDriveFileService,
        val pdfCache: PdfCacheService,
        val clearAllOwner: ClearAllDataOwner,
        val syncController: SyncController,
        val transferCoordinator: PdfTransferCoordinator,
        val maintenanceGate: MaintenanceGate
    )

    private val safeCoroutineHandler = CoroutineExceptionHandler { _, throwable ->
        if (throwable !is CancellationException) {
            SafeCrashRecorder.recordNonFatal("viewmodel_coroutine", throwable)
            emitSnackbar(deps.strings[R.string.viewmodel_coroutine_recovered])
        }
    }

    /** Monotonic per-attempt generation for open/switch publication (main dispatcher only). */
    private val pdfSessionGenerations = PdfSessionGenerationSource()
    /** Real opening probe; lazy so deferred startup does not resolve app strings early. */
    private val pdfOpenVerifier: PdfOpenVerifier by lazy(LazyThreadSafetyMode.NONE) {
        AndroidPdfOpenVerifier(deps.strings)
    }

    /**
     * Owns `items.lastReadAt` during a reading session. Page changes persist only
     * `attachments.lastReadPage`; the list-level timestamp is written on open (in
     * [openAttachmentInReader]), after a reading pause, and on close. This keeps a page flip from
     * invalidating every list/sidebar projection just to refresh "Recently Read".
     */
    private val readTimestampOwner = ReaderReadTimestampOwner(
        coalescer = LastReadAtWriteCoalescer(
            scope = viewModelScope,
            write = { itemKey, timestamp -> persistItemLastReadAt(itemKey, timestamp) },
            errorHandler = safeCoroutineHandler
        ),
        clock = { System.currentTimeMillis() },
        markItemRead = { itemKey, isRead, lastReadAt ->
            libraryDao.markItemRead(itemKey, isRead = isRead, lastReadAt = lastReadAt)
        },
        updateAttachmentLastOpened = { attachmentKey, lastReadAt ->
            libraryDao.updateAttachmentLastOpened(attachmentKey, lastReadAt)
        }
    )

    /**
     * Single owner of the in-flight open/switch request. Only the request returned by
     * [ReaderRequestCoordinator.begin] may commit a session or write [PdfSwitchProgress].
     */
    private val readerCoordinator = ReaderRequestCoordinator()

    private val pdfProgressCoordinator = PdfReadingProgressCoordinator(clock = { System.currentTimeMillis() })
    private val pdfProgressWriter = PdfProgressSerialWriter(
        launch = { block -> launchClearableWriter(name = "pdf-progress-writer", block = block) },
        write = { w -> withContext(Dispatchers.IO) { if (!isStaleClearEpoch(w.libraryEpoch) && !isClearingAllData.value) libraryDao.updateReadProgress(w.attachmentKey, w.lastReadPage, w.totalPages, w.lastOpenedAt) } },
        isStale = { w -> isStaleClearEpoch(w.libraryEpoch) || isClearingAllData.value },
        onFailure = { error -> SafeCrashRecorder.recordNonFatal("pdf_progress_write", error) },
        onWriteFailed = { progress -> pdfProgressCoordinator.onProgressWriteFailed(progress) }
    )

    /** Every UI value that points into the current library; reset by both clear paths. */
    private val pointers = LibraryUiPointers(
        readerCoordinator = readerCoordinator,
        cancelLastReadAtWrites = readTimestampOwner::cancel,
        cancelAttachmentDownload = { attachmentKey -> oneDriveFiles.cancelDownload(attachmentKey) },
        initialSortOrder = if (deferredRuntime) {
            requireNotNull(startupSeed).itemSortOrder
        } else {
            prefs.itemSortOrder
        },
        persistSortOrder = { order -> prefs.itemSortOrder = order }
    )

    // -------------------------------------------------------------------------
    // Core Navigation, Filter, Search & UI Overlay State
    // -------------------------------------------------------------------------

    private val _navigationFilter: MutableStateFlow<NavigationFilter> get() = pointers.navigationFilter
    val navigationFilter: StateFlow<NavigationFilter> = pointers.navigationFilter.asStateFlow()

    private val _searchQuery: MutableStateFlow<String> get() = pointers.searchQuery
    val searchQuery: StateFlow<String> = pointers.searchQuery.asStateFlow()

    // The order the user picked survives process death; the preference reads back the default
    // when nothing is stored or the stored name is unknown.
    private val _sortOrder: MutableStateFlow<ItemSortOrder> get() = pointers.sortOrder
    val sortOrder: StateFlow<ItemSortOrder> = pointers.sortOrder.asStateFlow()

    private val _tagFilterQuery: MutableStateFlow<String> get() = pointers.tagFilterQuery
    val tagFilterQuery: StateFlow<String> = pointers.tagFilterQuery.asStateFlow()

    // Effective expansion is derived from the persisted collapsed/pinned sets plus the tree's
    // default top-level expansion, so the sidebar survives process death and newly synced
    // top-level collections start visible.
    private val _collapsedCollectionKeys = MutableStateFlow(
        if (deferredRuntime) requireNotNull(startupSeed).collapsedCollectionKeys else prefs.collapsedCollectionKeys
    )
    private val _pinnedCollectionKeys = MutableStateFlow(
        if (deferredRuntime) requireNotNull(startupSeed).pinnedCollectionKeys else prefs.pinnedCollectionKeys
    )
    private val _expandedCollectionKeys = MutableStateFlow<Set<String>>(emptySet())
    val expandedCollectionKeys: StateFlow<Set<String>> = _expandedCollectionKeys.asStateFlow()

    private val _selectedItemKey: MutableStateFlow<String?> get() = pointers.selectedItemKey
    val selectedItemKey: StateFlow<String?> = pointers.selectedItemKey.asStateFlow()
    /** Monotonic library-reset signal for bounded detail saved-state clean-up (P2-10). */
    val libraryResetGeneration: StateFlow<Long> = pointers.resetGeneration
    val selectionMode: StateFlow<Boolean> = pointers.listSelection.selectionMode
    val selectedItemKeys: StateFlow<Set<String>> = pointers.listSelection.selectedItemKeys

    private val _showSettings = MutableStateFlow(false)
    val showSettings: StateFlow<Boolean> = _showSettings.asStateFlow()

    private val _isSidebarVisibleOnExpanded = MutableStateFlow(true)
    val isSidebarVisibleOnExpanded: StateFlow<Boolean> = _isSidebarVisibleOnExpanded.asStateFlow()

    private val _openNoteTarget: MutableStateFlow<NoteViewerTarget?> get() = pointers.openNoteTarget
    val openNoteTarget: StateFlow<NoteViewerTarget?> = pointers.openNoteTarget.asStateFlow()
    private val _openNoteLoading: MutableStateFlow<NoteLoadingTarget?> get() = pointers.openNoteLoading
    val openNoteLoading: StateFlow<NoteLoadingTarget?> = pointers.openNoteLoading.asStateFlow()

    private val _pdfSession: MutableStateFlow<PdfDocumentSession?> get() = pointers.pdfSession
    private val _pdfSwitchProgress: MutableStateFlow<PdfSwitchProgress?> get() = pointers.pdfSwitchProgress

    /**
     * The list-top "continue reading" record and the closed-card record, mirrored from general
     * preferences. Never part of `AppSettingsSnapshot`: a page flip only updates these flows and
     * one ordinary preference key, so it does not re-read or re-emit the settings snapshot.
     */
    private val _continueReadingSession = MutableStateFlow<ContinueReadingSession?>(null)
    val continueReadingSession: StateFlow<ContinueReadingSession?> = _continueReadingSession.asStateFlow()
    private val _continueReadingDismissal = MutableStateFlow<StoredContinueReadingDismissal?>(null)
    val continueReadingDismissal: StateFlow<StoredContinueReadingDismissal?> =
        _continueReadingDismissal.asStateFlow()
    private var continueReadingValidityStarted = false

    /**
     * The local-copy mismatch the reader's open is waiting on. Null unless a reader open just
     * failed with [LocalMirrorCopyMismatchException]; the dialog is the only thing that consumes
     * it, so prefetch and cache paths can never trigger the prompt.
     */
    private val _localCopyMismatchPrompt: MutableStateFlow<LocalCopyMismatchPrompt?>
        get() = pointers.localCopyMismatchPrompt
    val localCopyMismatchPrompt: StateFlow<LocalCopyMismatchPrompt?> =
        _localCopyMismatchPrompt.asStateFlow()

    /**
     * Saved two-page-spread choice per item. The reader's `rememberSaveable` only survives while
     * that composition exists; closing the reader destroys it, so the host remembers the user's
     * pick and seeds the next session for the same item.
     */
    private val pdfTwoPageSpreadByItem = mutableMapOf<String, Boolean>()

    /**
     * Attachment keys whose most recent in-reader switch failed. The reader clears its optimistic
     * "下载中" pending state immediately, and the PDF list can show "下载失败" instead of leaving
     * the row non-selectable until the 10-second timeout.
     */
    private val _failedPdfSwitchKeys: MutableStateFlow<Set<String>> get() = pointers.failedPdfSwitchKeys
    val failedPdfSwitchKeys: StateFlow<Set<String>> = pointers.failedPdfSwitchKeys.asStateFlow()

    /**
     * Real local-folder readability, probed on IO. `Checking` is the honest state while the probe
     * runs: no UI may claim "已连接" or treat the folder as a PDF source before it resolves.
     */
    private val _localFolderStatus = MutableStateFlow<LocalMirrorStatus>(LocalMirrorStatus.Checking)
    val localFolderStatus: StateFlow<LocalMirrorStatus> = _localFolderStatus.asStateFlow()

    /**
     * Attachment keys whose recorded cache path passed the full offline-truth probe on IO
     * (readable cache file inside the attachment's own key directory with name evidence). This is
     * the only source of the "已离线" badge; a `DownloadState.Cached` alone is never enough. Empty
     * until the first IO probe completes.
     */
    private val _offlineAttachmentKeys = MutableStateFlow<Set<String>>(emptySet())
    val offlineAttachmentKeys: StateFlow<Set<String>> = _offlineAttachmentKeys.asStateFlow()

    /**
     * Item-level mirror of [offlineAttachmentKeys] for the list badge: an item counts as cached
     * only when at least one of its attachments was probed readable. A stale DB pointer for every
     * attachment clears the badge on the same frame instead of keeping a false "已离线".
     */
    private val _offlineItemKeys = MutableStateFlow<Set<String>>(emptySet())
    val offlineItemKeys: StateFlow<Set<String>> = _offlineItemKeys.asStateFlow()

    private val _prefetchState: MutableStateFlow<CollectionPrefetchState?> get() = pointers.prefetchState
    val prefetchState: StateFlow<CollectionPrefetchState?> = pointers.prefetchState.asStateFlow()

    private val _zoteroKeyValidation: MutableStateFlow<ZoteroKeyValidationUiState> get() = pointers.keyValidation
    val zoteroKeyValidation: StateFlow<ZoteroKeyValidationUiState> = pointers.keyValidation.asStateFlow()

    // Starts from defaults instead of reading `deps.prefs` during construction: the ViewModel is
    // created before the first frame and the Keystore-backed prefs are warmed up on an IO thread.
    // The real cache limit arrives via openSettings()/refreshCacheStats().
    private val _cacheStats = MutableStateFlow(CacheStats())
    val cacheStats: StateFlow<CacheStats> = _cacheStats.asStateFlow()

    // Owned here, not by the screen: messages wait through an Activity recreation or the app being
    // in the background, and leave only when the screen says it has finished showing them.
    private val snackbarQueue = SnackbarQueue()

    /** The message to show now (null when none); the screen reports back through [onSnackbarShown]. */
    val currentSnackbar: Flow<QueuedSnackbar?> = snackbarQueue.current

    fun onSnackbarShown(id: Long) = snackbarQueue.onShown(id)

    // -------------------------------------------------------------------------
    // OneDrive sign-in waiting state (browser hand-back is asynchronous)
    // -------------------------------------------------------------------------

    private val _oneDriveSignInPending = MutableStateFlow(false)
    val oneDriveSignInPending: StateFlow<Boolean> = _oneDriveSignInPending.asStateFlow()

    private val _oneDriveAuthBrowserLabel: MutableStateFlow<String?> get() = pointers.oneDriveAuthBrowserLabel
    val oneDriveAuthBrowserLabel: StateFlow<String?> = pointers.oneDriveAuthBrowserLabel.asStateFlow()

    private var signInExpiryPollJob: Job? = null

    /** Serialises the encrypted sign-in-attempt marker writes off the main thread. */
    private val oneDriveSignInAttemptWriteMutex = Mutex()

    /** Supersedes earlier attempt-marker writes when a newer start/cancel/clear takes over. */
    private val oneDriveSignInAttemptEpoch = AtomicLong(0L)

    /** Prevents two taps while the authorize intent is being built off the main thread. */
    private val oneDriveSignInIntentInFlight = AtomicBoolean(false)

    /**
     * Clear-generation captured when the app-level OAuth exchange reported `Processing`, and
     * whether that report arrived while a clear-all was already running. Both are read only on the
     * main dispatcher (StateFlow collector); they let [observeOAuthCallbackResults] recognize a
     * `Success` that belongs to a sign-in started before/at the wipe even though the exchange
     * itself lives in the Application scope and cannot be cancelled from here.
     */
    private var oauthCallbackEpoch: Long? = null
    private var oauthCallbackStartedWhileClearing = false

    private val settingsFocusState = SettingsFocusState()
    val settingsFocus: StateFlow<SettingsFocus> = settingsFocusState.focus

    /**
     * Every coroutine this ViewModel starts that can write data (sync waiters, Key validation,
     * PDF open/switch/redownload/external open, prefetch). "Clear all" stops all of them in one
     * place before wiping anything; the application-scoped sync itself is cancelled separately
     * through [ZoteroOdApplication.syncController].
     */
    private val clearableWriters = ClearAllWriters()

    /**
     * Monotonic generation for "clear all". A coroutine captures the epoch when it starts and may
     * only write UI state while that epoch is still current. Clearing bumps it, so a writer that
     * escaped cancellation (blocking network/SAF call) still cannot repopulate the reader, a
     * success badge or a cached credential snapshot afterwards.
     */
    private val clearAllEpoch = AtomicLong(0L)
    private val zoteroAccountEpoch = AtomicLong(0L)
    private val oneDriveOAuthEpoch = AtomicLong(0L)

    /**
     * Composite library generation for asynchronous UI/cache callbacks. It advances on clear-all
     * and on a confirmed Zotero account switch/config-import switch (never in the shared pointer
     * reset), so a switch operation has to capture it after advancing its own account epoch.
     */
    private fun libraryEpoch(): Long =
        (clearAllEpoch.get() shl 32) or (zoteroAccountEpoch.get() and 0xffffffffL)

    /** Monotonic id for local-folder probes so an older IO result cannot overwrite a newer one. */
    private val localFolderProbe = LocalMirrorProbeGate()

    /**
     * Stages a SAF folder pick that arrives before the deferred startup runtime is bound and
     * replays it once settingsLoaded turns true; every effect is thin wiring onto existing
     * ViewModel helpers so the staging/replay decisions stay JVM-testable.
     */
    private val localMirrorStartup = LocalMirrorStartupCoordinator(
        strings = deps.strings,
        registerSafRequest = { path -> localFolderProbe.begin(path) },
        takeSafGrant = ::takeLocalMirrorSafGrant,
        releaseSafGrant = ::releasePersistedSafPermission,
        launchPick = { path, grantAlreadyTaken ->
            localMirrorUpdateRunner.update(path, grantAlreadyTaken)
        },
        emitReject = { message -> emitSnackbar(message) }
    )

    /** Single coordinator for cache statistics and offline truth: every refresh takes a new
     * generation, one request = one optional stats traversal + one single-pass offline scan, and
     * only the newest generation may clear stale pointers, publish keys or drop states. The three
     * startup/mirror-path call sites request offline-only refreshes. */
    private val cacheRefreshCoordinator: CacheRefreshCoordinator by lazy(LazyThreadSafetyMode.NONE) {
        CacheRefreshCoordinator(
            scope = viewModelScope, ioDispatcher = Dispatchers.IO,
            loadCacheStats = { pdfCache.getCacheStats() },
            loadCachedRows = { runCatching { libraryDao.getCachedAttachmentsOrderByLru() }.getOrDefault(emptyList()) },
            loadCachedStates = { oneDriveFiles.downloadStates.value.values.filterIsInstance<DownloadState.Cached>() },
            rowReadable = { row -> (pdfCache as? OfflineCacheProbe)?.isCachedFileUsable(row) ?: isOfflineTruth(row.localCachePath) },
            cachedFileReadable = { state -> OneDriveFileManager.isReadableLocalFile(state.localFile) },
            loadParentItemKeys = { chunk ->
                runCatching { libraryDao.getAttachmentsByKeys(chunk) }.getOrDefault(emptyList())
                    .associate { row -> row.key to row.parentItemKey }
            },
            reReadRow = { key -> libraryDao.getAttachmentByKey(key) },
            clearStalePointerIfPathMatches = { key, path -> libraryDao.clearAttachmentCacheIfPathMatches(key, path) },
            refreshParentAttachmentFlags = { parentKey -> libraryDao.refreshItemAttachmentFlags(parentKey) },
            publishCacheStats = { stats -> _cacheStats.value = stats },
            publishOfflineKeys = { keys -> _offlineAttachmentKeys.value = keys.attachmentKeys; _offlineItemKeys.value = keys.itemKeys },
            dropUnreadableStates = { states -> (oneDriveFiles as? DownloadStateSynchronizer)?.dropCachedStates(states) },
            onError = { error -> SafeCrashRecorder.recordNonFatal("viewmodel_cache_refresh", error) }
        )
    }

    /**
     * The mode the most recent sync attempt actually asked for, or null when this ViewModel has
     * not started one yet (e.g. a persisted error survived a process restart). Every retry entry
     * point reads this through [nextSyncRetryMode] so a failed full pull is retried as a full
     * pull and a failed routine pull stays incremental. After a process restart it is null, and
     * the repository's persisted record is what keeps a full pull a full pull.
     */
    private var lastRequestedFullSync: Boolean?
        get() = pointers.lastRequestedFullSync
        set(value) { pointers.lastRequestedFullSync = value }

    private var activePrefetchJob: Job?
        get() = pointers.activePrefetchJob
        set(value) { pointers.activePrefetchJob = value }

    /** Jobs of the file tasks by attachment key; the library resets cancel them wholesale. */
    private val activeOpenAttachmentJobs: HashMap<String, Job>
        get() = pointers.activeOpenAttachmentJobs

    /**
     * One download per attachment, kept apart from the intent to open it (see
     * [PdfFileTaskCoordinator]). Opening another PDF, closing the reader or switching attachments
     * moves the intent only; a download ends when it finishes or when the user cancels it.
     */
    private val pdfTasks = PdfFileTaskCoordinator(
        readerCoordinator = readerCoordinator,
        host = pdfFileTaskHost(),
        clearEpoch = { libraryEpoch() },
        isStaleEpoch = { epoch -> isStaleClearEpoch(epoch) },
        launch = { name, attachmentKey, block -> launchClearableWriter(name, attachmentKey, block) },
        taskJobs = activeOpenAttachmentJobs,
        onNewIntent = {
            // A newer intent supersedes the switch overlay and an unanswered mismatch question.
            _pdfSwitchProgress.value = null
            _localCopyMismatchPrompt.value = null
        }
    )

    private val clearAllHandoff = ClearAllHandoff(
        owner = runtimeWiring.handoffOwner,
        clearableWriters = clearableWriters,
        cancelDownload = { attachmentKey ->
            val coordinator = runtimeWiring.explicitCoordinator
            if (coordinator != null) {
                coordinator.cancelActiveForKey(attachmentKey, TransferCancelReason.USER)
            } else {
                oneDriveFiles.cancelDownload(attachmentKey)
            }
        },
        onWritersStopped = { stoppedWriters ->
            runCatching {
                SafeCrashRecorder.leaveBreadcrumb("clear_all_stopped=${stoppedWriters.size}")
            }
        },
        forgetStoppedWriters = { pointers.forgetStoppedWriters() },
        refusedMessage = { deps.strings[R.string.viewmodel_clear_start_refused] },
        inProgressMessage = { deps.strings[R.string.viewmodel_clearing_in_progress] },
        maintenanceBusyMessage = { deps.strings[R.string.viewmodel_clear_aborted_maintenance] },
        bumpClearEpoch = {
            clearAllEpoch.incrementAndGet()
            // Clear-all also ends any in-flight OneDrive sign-in callback generation.
            oneDriveOAuthEpoch.incrementAndGet()
        },
        endOneDriveSignIn = { endOneDriveSignInPendingForClearAll() },
        cancelOAuthCallbacks = { runtimeCancelOAuthCallbacks() },
        resetLibraryPointers = { resetLibraryPointersForClearAll() },
        emitSnackbar = { message -> emitSnackbar(message) },
        ownerProvider = if (deferredRuntime) {
            { application.clearAllData.asClearAllDataOwner() }
        } else {
            null
        }
    )

    private val keyChange = ZoteroKeyChangeController(
        state = { _zoteroKeyValidation.value },
        setState = { _zoteroKeyValidation.value = it },
        verifyApiKey = { key -> zoteroSync.verifyApiKey(key) },
        saveVerifiedApiKey = { info, confirmedSwitchFromUserId ->
            zoteroSync.saveVerifiedApiKey(info, confirmedSwitchFromUserId)
        },
        resetSelectionAndReaderSession = { resetSelectionAndReaderSession() },
        isStaleEpoch = { startedEpoch -> isStaleClearEpoch(startedEpoch) },
        strings = deps.strings,
        onSaved = { info, switchedAccount -> onZoteroApiKeySaved(info, switchedAccount) },
        onError = { error -> showZoteroKeyError(error) }
    )

    /**
     * True from the moment "clear all" starts until the database/vault wipe completes. The sync
     * button is disabled during this window so a new run cannot start after the application-scoped
     * sync is cancelled and joined but before the old watermarks/data are gone.
     *
     * It is the application's flag (see `ZoteroOdApplication.clearAllData`), not this ViewModel's:
     * the wipe outlives the Activity that asked for it, so a ViewModel recreated mid-wipe is locked
     * too.
     */
    val isClearingAllData: StateFlow<Boolean> = clearAllHandoff.isClearingAllData

    /**
     * True while the note of an unfinished wipe stays on disk: the next launch wipes again, so
     * config imports and library syncs are refused until it is gone.
     */
    private val clearAllNoteUnresolved: StateFlow<Boolean> = clearAllHandoff.pendingNoteUnresolved

    /** Drops a selection write-back captured under a stale reset generation or during a clear. */
    private val selectionWriteback = SelectionWritebackGate(
        currentResetGeneration = { pointers.resetGeneration.value },
        clearingNow = { isClearingAllData.value }
    )

    /**
     * Owns the full-screen note open path: a newer request invalidates and cancels the previous
     * read, and only the newest request may publish loading state, a note target or the
     * unavailable notice. Main dispatcher only.
     */
    private val noteOpenSession = NoteOpenSession(
        launch = { block -> viewModelScope.launch(safeCoroutineHandler) { block() } },
        loadNote = ::loadNoteSafely,
        currentEpoch = { libraryEpoch() },
        isStaleEpoch = ::isStaleClearEpoch,
        isBlocked = { isClearingAllData.value },
        publishLoading = { _openNoteLoading.value = it },
        publishTarget = { _openNoteTarget.value = it },
        publishUnavailable = { emitSnackbar(deps.strings[R.string.viewmodel_note_unavailable]) }
    )

    // -------------------------------------------------------------------------
    // Reactive Flows from Preferences, Services & Room
    // -------------------------------------------------------------------------

    private val settingsSlot: MutableStateFlow<AppSettingsSnapshot>? = if (deferredRuntime) {
        MutableStateFlow(requireNotNull(startupSeed).toPlaceholderSettings())
    } else {
        null
    }
    val settings: StateFlow<AppSettingsSnapshot> = settingsSlot ?: prefs.settingsFlow

    private val syncProgressSlot: MutableStateFlow<SyncProgress>? = if (deferredRuntime) {
        MutableStateFlow(SyncProgress())
    } else {
        null
    }
    val syncProgress: StateFlow<SyncProgress> = syncProgressSlot ?: zoteroSync.syncProgress

    private val oneDriveAccountSlot: MutableStateFlow<OneDriveAccountInfo>? = if (deferredRuntime) {
        MutableStateFlow(requireNotNull(startupSeed).toPlaceholderAccount())
    } else {
        null
    }
    val oneDriveAccount: StateFlow<OneDriveAccountInfo> =
        oneDriveAccountSlot ?: oneDriveAuth.accountState

    private val downloadStatesSlot: MutableStateFlow<Map<String, DownloadState>>? = if (deferredRuntime) {
        MutableStateFlow(emptyMap())
    } else {
        null
    }
    val downloadStates: StateFlow<Map<String, DownloadState>> =
        downloadStatesSlot ?: oneDriveFiles.downloadStates

    private val downloadWaitNoticesSlot: MutableStateFlow<Map<String, DownloadWaitNotice>>? = if (deferredRuntime) {
        MutableStateFlow(emptyMap())
    } else {
        null
    }
    val downloadWaitNotices: StateFlow<Map<String, DownloadWaitNotice>> =
        downloadWaitNoticesSlot ?: downloadWaitNoticesOf(oneDriveFiles)

    /**
     * Boolean sync gate used to `sample` the list projections only while a sync is running, so a
     * long sync does not rebuild the 10k-row tag map / 1.2k-row note-count map on every batch.
     */
    private val syncRunning: Flow<Boolean> = syncProgress
        .map { it.isRunning }
        .distinctUntilChanged()

    /**
     * Emits nothing until the deferred runtime publishes the DAO, then switches to each query.
     * Legacy/tests already start with the slot filled, so their flows behave as before.
     */
    private fun <T> daoFlow(block: (LibraryDao) -> Flow<T>): Flow<T> =
        libraryDaoSlot.filterNotNull().flatMapLatest(block)

    /**
     * DAO flow for read-only list/metadata projections whose output is a pure function of the
     * current DB snapshot: [daoProjectionFlow] puts the sync-burst coalescing inside the DAO
     * branch, right on the Room flow, so a burst backpressures the query instead of buffering
     * behind `flatMapLatest`'s internal channel.
     */
    private fun <T> coalescedDaoFlow(block: (LibraryDao) -> Flow<T>): Flow<T> =
        libraryDaoSlot.daoProjectionFlow<LibraryDao, T>(syncRunning, block)

    private val syncStateUpdates: Flow<SyncStateEntity?> = daoFlow { it.observeSyncState() }
        .catch { e ->
            SafeCrashRecorder.recordNonFatal("flow_sync_state", e)
            emit(null)
        }

    val syncState: StateFlow<SyncStateEntity?> = syncStateUpdates
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), null)

    /**
     * False until the first `sync_state` emission (including "no row" as null). Without this a
     * just-saved API Key with no successful sync yet was indistinguishable from a cold start:
     * `syncState == null` rendered "正在读取文库…" forever and suppressed the first-run guide.
     */
    val syncStateLoaded: StateFlow<Boolean> = syncStateUpdates
        .map { true }
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), false)

    /**
     * True while the persisted sync error is the error of a "re-fetch everything" that did not
     * complete. A routine sync does not finish that pull: it runs incrementally and leaves the
     * reminder in place. The ways out are a retry that completes the pull and the user dropping
     * it ([abandonFullRefetch]), so the list pane's error strip offers that action only while
     * this is true.
     *
     * The error is a Room row and the kind of run that left it is a preference; the repository
     * writes the row first and the preference right after. Reading the preference on either
     * change keeps the two halves together: a run reports that it stopped running only after both
     * are written, and dropping the pull rewrites the row.
     */
    val fullRefetchPending: StateFlow<Boolean> = fullRefetchPendingFlow(
        syncStateUpdates = syncStateUpdates,
        syncRunning = syncRunning,
        persistedFailureIsFullRefetch = { prefs.lastSyncFailureWasFullRefetch }
    ).stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), false)

    // One SQL snapshot instead of five independent COUNT flows: one items/attachments/notes
    // invalidation now runs a single query, and the five badges can never disagree mid-frame.
    // The projection is coalesced during sync bursts like the list projections, so a batch that
    // rewrites items does not republish the same five counters into Compose for every write.
    val sidebarCounts: StateFlow<SidebarCounts> = projectSidebarCounts(
        source = coalescedDaoFlow { it.observeSidebarCounts(limit = 50) },
        onError = { tag, e -> SafeCrashRecorder.recordNonFatal(tag, e) }
    ).stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), SidebarCounts())

    val collectionTreeNodes: StateFlow<List<CollectionTreeNode>> = projectCollectionTree(
        collectionsSource = coalescedDaoFlow { it.observeCollectionsWithCount() },
        membershipsSource = coalescedDaoFlow { it.observeActiveCollectionItemMemberships() },
        collapsed = _collapsedCollectionKeys,
        pinned = _pinnedCollectionKeys,
        onExpanded = { expanded -> _expandedCollectionKeys.value = expanded },
        onError = { tag, e -> SafeCrashRecorder.recordNonFatal(tag, e) }
    ).stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), emptyList())

    val visibleTags: StateFlow<List<TagWithCount>> = projectVisibleTags(
        showAutoTags = settings.map { it.showAutoTags },
        tagSource = { includeAuto -> coalescedDaoFlow { it.observeTags(includeAutomatic = includeAuto) } },
        filterQuery = _tagFilterQuery,
        onError = { tag, e -> SafeCrashRecorder.recordNonFatal(tag, e) }
    ).stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), emptyList())

    /**
     * The sidebar "show automatic tags" switch as a distinct stream, so the tag list is
     * re-subscribed exactly when it flips and not on every unrelated settings snapshot (A2).
     */
    private val showAutoTagsFlow: Flow<Boolean> =
        settings.map { it.showAutoTags }.distinctUntilChanged()

    // One per-item metadata query feeds both list badges. Previously the note-count map and the
    // manual-tag map each ran their own full-table scan, so a sync batch invalidated both and the
    // two projections could briefly disagree within a frame.
    private val itemListMeta: StateFlow<List<ItemListMetaRow>> = projectItemListMeta(
        source = coalescedDaoFlow { it.observeListItemMeta() },
        onError = { tag, e -> SafeCrashRecorder.recordNonFatal(tag, e) }
    ).stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), emptyList())

    val noteCountsByItem: StateFlow<Map<String, Int>> = itemListMeta
        .map { rows ->
            val counts = HashMap<String, Int>(rows.size)
            for (row in rows) {
                if (row.itemKey.isNotBlank()) {
                    counts[row.itemKey] = row.noteCount
                }
            }
            counts as Map<String, Int>
        }
        .flowOn(Dispatchers.Default)
        .catch { e ->
            SafeCrashRecorder.recordNonFatal("flow_note_counts", e)
            emit(emptyMap())
        }
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), emptyMap())

    val manualTagsByItem: StateFlow<Map<String, List<String>>> = itemListMeta
        .map { rows ->
            val grouped = HashMap<String, MutableList<String>>()
            for (row in rows) {
                if (row.itemKey.isBlank()) continue
                // `CHAR(10)`-separated by the SQL projection; real Zotero tag names never
                // contain a newline, so no escaping is needed.
                row.manualTagsText.split('\n')
                    .filter { it.isNotBlank() }
                    .forEach { tag ->
                        grouped.getOrPut(row.itemKey) { mutableListOf() }.add(tag)
                    }
            }
            grouped.mapValues { (_, list) ->
                list.distinct().sortedBy { it.lowercase() }
            }
        }
        .flowOn(Dispatchers.Default)
        .catch { e ->
            SafeCrashRecorder.recordNonFatal("flow_manual_tags", e)
            emit(emptyMap())
        }
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), emptyMap())

    /**
     * Debounced, trimmed search term (full length: length and word limits are classified by
     * LibraryQueryHelpers.classifySearchQuery, never silently truncated). Empty queries bypass
     * the debounce so the first frame and the "clear search" action take effect immediately.
     */
    private val debouncedSearchQueryFlow: Flow<String> = _searchQuery.applySearchDebounce()

    /**
     * Search term actually applied to the list (used for the breadcrumb/empty-state wording).
     * Carries the full trimmed query; over-limit queries are classified by the list pane's
     * UiCopy.searchLimitNotice from this same value and show the explicit limit state instead of rows.
     */
    val appliedSearchQuery: StateFlow<String> = debouncedSearchQueryFlow
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), "")

    /** The query [byItemKey] was computed for, so a late emission cannot label another search. */
    private data class SearchAuthorHits(val query: String, val byItemKey: Map<String, String>)

    private val _searchAuthorHits = MutableStateFlow<SearchAuthorHits?>(null)

    /**
     * For the rows currently found by search: the author a hit matched that `creatorsSummary`
     * cannot show ([CreatorNames.matchedHiddenAuthor]), keyed by item key. Empty outside a
     * search and while the results still belong to the previous term.
     */
    val searchMatchedAuthors: StateFlow<Map<String, String>> =
        combine(_searchAuthorHits, appliedSearchQuery) { hits, query ->
            hits?.takeIf { it.query == query && it.byItemKey.isNotEmpty() }?.byItemKey
                ?: emptyMap()
        }.stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), emptyMap())

    private val _itemsLoaded = MutableStateFlow(false)
    private val _notesLoaded = MutableStateFlow(false)

    /**
     * The list key each pane last started loading for. A subscriber that reconnects to the same
     * list (a rotation, a fold, coming back from settings) is not a new query, so it must not put
     * the pane back behind the skeleton; a real filter/search change is and does.
     */
    private val lastItemsQueryKey = ListLoadResetTracker<ListRowsScope>()
    private val lastNotesQueryKey = ListLoadResetTracker<ListQueryKey>()

    /**
     * Every emission pairs the rows with the [ListQueryKey] they were loaded for, so the two can
     * never reach the UI apart (see [DisplayedList]). [ListRowsScope] is the load-gate key so
     * flipping "show automatic tags" on a tag view shows the skeleton once; the saved key and
     * scroll anchor stay on the same list. [ListRowsScope.includeAutomatic] is the effective
     * value, so the switch only restarts rows in tag views. Any effective flip fires
     * `onAutoTagScopeChanged`, which drops the list selection and pending batch confirmation —
     * also when the preference is changed outside [setShowAutoTags] (e.g. a config backup
     * restore); [setShowAutoTags] keeps its synchronous clear, idempotent with this callback.
     */
    private val keyedFilteredItems: Flow<Pair<ListQueryKey, RowsSnapshot>> = itemListRowsFlow(
        navigationFilter = _navigationFilter,
        debouncedQuery = debouncedSearchQueryFlow,
        showAutoTags = showAutoTagsFlow,
        onScopeStart = { scope -> lastItemsQueryKey.begin(scope) { _itemsLoaded.value = false } },
        rowsFor = { scope ->
            listRowsFor(
                source = resolveListSource(scope.key.filter, scope.key.query),
                filter = scope.key.filter,
                query = scope.key.query,
                includeAutomatic = scope.includeAutomatic
            )
        },
        onError = { e ->
            SafeCrashRecorder.recordNonFatal("flow_filtered_items", e)
            emitSnackbar(deps.strings[R.string.viewmodel_library_load_failed])
        },
        onAutoTagScopeChanged = {
            viewModelScope.launch(safeCoroutineHandler) {
                pointers.listSelection.clear()
                dismissBatchConfirm()
            }
        }
    )

    private fun listRowsFor(
        source: ListSource,
        filter: NavigationFilter,
        query: String,
        includeAutomatic: Boolean
    ): Flow<RowsSnapshot> = daoFlow { dao ->
        itemListRowsFor(
            dao = dao,
            source = source,
            filter = filter,
            query = query,
            includeAutomatic = includeAutomatic,
            syncRunning = syncRunning,
            searchItems = { searchTerm -> searchItemsCombined(dao, searchTerm) }
        )
    }

    /**
     * Null until a list has arrived, and again when something outside the list query failed: an
     * empty list is shown, but no key, so the scroll anchor is never asked about a list that was
     * not loaded.
     *
     * Shared while subscribed, as the list was before its rows travelled with a key. The first
     * value a subscriber gets is null and not another list's key, so the anchor only ever sees
     * lists that were really loaded; and the Room query does not run again while no pane shows
     * the list (a phone in the reader, the settings screen), which it would if the flow were
     * shared for the whole life of the ViewModel.
     */
    val displayedList: StateFlow<DisplayedList<ItemListRow>?> = displayedItemsFlow(
        keyedItems = keyedFilteredItems,
        sortOrder = _sortOrder,
        scope = viewModelScope,
        onError = { e -> SafeCrashRecorder.recordNonFatal("flow_displayed_items", e) },
        // After catch, so a failed query still marks the list as "loaded" and the skeleton stops.
        onLoaded = { _itemsLoaded.value = true }
    )

    // On-demand CursorWindow-safe projection: never selects full htmlContent for the notes list.
    // Keyed like the item list (see [DisplayedList]): the notes list is scrolled to the top when
    // its key changes, which for this list means another search term, or coming back to the notes
    // view from another one. The key carries no sort order: this list keeps its own order.
    val displayedNoteList: StateFlow<DisplayedList<NoteSummaryRow>?> = projectDisplayedNotes(
        navigationFilter = _navigationFilter,
        debouncedQuery = debouncedSearchQueryFlow,
        noteSummaries = { query -> noteSummariesForQuery(query) },
        resetTracker = lastNotesQueryKey,
        onReset = { _notesLoaded.value = false },
        onError = { tag, e -> SafeCrashRecorder.recordNonFatal(tag, e) }
    )
        .onEach { _notesLoaded.value = true }
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), null)

    /**
     * Notes-list search must look at the whole note body, but the list itself may only receive the
     * bounded preview projection. The old implementation filtered [NoteSummaryRow.previewText] in
     * Kotlin, which is `SUBSTR(plainText, 1, 500)`, so a keyword after character 500 was silently
     * unreachable. A non-empty query now runs [LibraryDao.searchNoteSummariesByTerms], one
     * combined SQL statement built by [MultiTermSearchSql.noteSearchSql] that matches
     * `notes.plainText` (plus note title / parent item title) in SQLite across every word and
     * still selects only the 500-character preview. A query over
     * [LibraryQueryHelpers.classifySearchQuery]'s limits (more than 200 trimmed chars or more than
     * [LibraryQueryHelpers.MAX_FTS_TOKENS] words) shows no rows and runs no SQL; the list pane
     * shows the shared limit notice.
     */
    private fun noteSummariesForQuery(query: String): Flow<List<NoteSummaryRow>> =
        daoFlow { dao ->
            // Coalesce each DAO source before noteSummariesForQueryFlow collects it, so the
            // sample delay backpressures the multi-term Room query instead of the collector
            // draining it eagerly.
            val sources = coalescedNoteSources(
                allNotes = { dao.observeAllNoteSummaries() },
                searchNotes = { terms ->
                    val bound = MultiTermSearchSql.noteSearchSql(terms)
                    dao.searchNoteSummariesByTerms(
                        SimpleSQLiteQuery(bound.sql, bound.args.toTypedArray<Any?>())
                    ).perfTraceFirstEmission("vm.search.notes")
                },
                syncRunning = syncRunning
            )
            noteSummariesForQueryFlow(
                query = query,
                allNotes = sources.allNotes,
                searchNotes = sources.searchNotes,
                onError = { tag, e -> SafeCrashRecorder.recordNonFatal(tag, e) }
            )
        }

    /**
     * Cold-start gate for the list area: false until the projection backing the *current* view has
     * emitted once, so the first frame shows a skeleton instead of the "no items yet" empty state.
     * Eagerly shared because it is a single boolean that sinks with the navigation filter.
     */
    val listContentLoaded: StateFlow<Boolean> = combine(
        _navigationFilter.map { it is NavigationFilter.AllNotes }.distinctUntilChanged(),
        _itemsLoaded,
        _notesLoaded
    ) { notesView, itemsLoaded, notesLoaded ->
        ListLoadGate.isLoaded(notesView, itemsLoaded, notesLoaded)
    }
        .stateIn(viewModelScope, SharingStarted.Eagerly, false)

    /**
     * The aggregate behind the right-hand pane: loading, ready, gone (deleted or in the trash
     * since the selection was made) or failed. Shared only while the pane is on screen, like the
     * projection it replaces; every value names the key it answers for ([DetailLookup]).
     */
    private val detailLookupController =
        SelectedDetailLookupController<ItemCoreDetails, List<NoteSummaryRow>>(
            selectedItemKey = _selectedItemKey,
            core = { key -> daoFlow { it.observeItemCoreDetails(key) } },
            notes = { key -> daoFlow { it.observeNoteSummariesForItem(key) } },
            emptyNotes = { emptyList() },
            onCoreFailure = { e ->
                SafeCrashRecorder.recordNonFatal("flow_item_details", e)
                emitSnackbar(deps.strings[R.string.viewmodel_item_details_unavailable])
            },
            onNotesFailure = { e ->
                SafeCrashRecorder.recordNonFatal("flow_item_note_summaries", e)
            },
            onLookupFailure = { e ->
                SafeCrashRecorder.recordNonFatal("flow_selected_item_details", e)
            }
        )

    val selectedDetailLookup: StateFlow<DetailLookup<ItemCoreDetails, List<NoteSummaryRow>>> =
        detailLookupController.lookupFlow()
            .flowOn(Dispatchers.Default)
            .retryWhen { failure, _ ->
                // Nothing that belongs to one lookup gets this far (`detailLookups` answers that
                // for its own key): this is a fault outside them. Say the lookup failed, then
                // start the flow again once the selection changes or the user retries, instead of
                // ending it with a "重试" that could never work.
                SafeCrashRecorder.recordNonFatal("flow_selected_item_details_outside", failure)
                val failedKey = _selectedItemKey.value
                val failedAttempt = detailLookupController.retryCount.value
                emit(DetailLookup.Failed(failedKey))
                detailLookupController.awaitNextAttempt(failedKey, failedAttempt)
                true
            }
            .stateIn(
                viewModelScope,
                SharingStarted.WhileSubscribed(5_000),
                DetailLookup.Loading(_selectedItemKey.value)
            )

    /** Runs the lookup for the selected item again; the detail pane offers this after a failure. */
    fun retrySelectedItemDetails() {
        detailLookupController.retry()
    }

    // Summary-only projection for the PDF split pane: opening a 75-note paper must not read a
    // single htmlContent/plainText body. `observeNoteSummariesForItem` selects key/title/dates
    // and only a bounded SUBSTR preview; bodies are fetched one at a time in the split pane.
    private val activePdfNoteSummaries: Flow<List<NoteSummaryRow>> = pdfNoteSummariesFlow(
        pdfSession = _pdfSession,
        observeSummaries = { key -> daoFlow { it.observeNoteSummariesForItem(key) } },
        onError = { e -> SafeCrashRecorder.recordNonFatal("flow_pdf_note_summaries", e) }
    )

    private val activePdfAnnotations: Flow<List<AnnotationEntity>> = _pdfSession
        .map { it?.itemKey }
        .distinctUntilChanged()
        .flatMapLatest { itemKey ->
            if (itemKey == null) {
                flowOf(emptyList())
            } else {
                daoFlow { it.observeAnnotationsForItem(itemKey) }.catch { e ->
                    SafeCrashRecorder.recordNonFatal("flow_pdf_annotations", e)
                    emit(emptyList())
                }
            }
        }

    /**
     * The manual pair of the item the reader currently has open. Keyed by the session rather than
     * the selection so a reader opened from the list (where nothing is selected in the detail
     * pane) still reads the same stored row as the detail entry.
     */
    private val activePdfBilingualPair: Flow<BilingualPairEntity?> = bilingualPairForItemKeys(
        itemKeys = _pdfSession.map { it?.itemKey },
        observe = { itemKey -> daoFlow { it.observeBilingualPair(itemKey) } },
        onError = { _, e -> SafeCrashRecorder.recordNonFatal("flow_pdf_bilingual_pair", e) }
    )

    /**
     * The stored manual original <-> translation choice of the selected item. The detail pane uses
     * it for the attachment-menu state and the PDF picker labels; the pure pair rules treat a
     * half-filled row as "not effective" and fall back to automatic detection.
     */
    val selectedBilingualPair: StateFlow<BilingualPairEntity?> = bilingualPairForItemKeys(
        itemKeys = _selectedItemKey,
        observe = { itemKey -> daoFlow { it.observeBilingualPair(itemKey) } },
        onError = { _, e -> SafeCrashRecorder.recordNonFatal("flow_selected_bilingual_pair", e) }
    )
        .flowOn(Dispatchers.Default)
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), null)

    val openPdfState: StateFlow<OpenPdfReaderState?> = combine(
        _pdfSession,
        activePdfNoteSummaries,
        activePdfAnnotations,
        _pdfSwitchProgress,
        activePdfBilingualPair
    ) { session, noteSummaries, annotations, switchProgress, bilingualPair ->
        openPdfReaderStateFor(
            session = session,
            noteSummaries = noteSummaries,
            annotations = annotations,
            switchProgress = switchProgress,
            bilingualPair = bilingualPair
        )
    }
        .flowOn(Dispatchers.Default)
        .catch { e ->
            SafeCrashRecorder.recordNonFatal("flow_open_pdf_state", e)
            emit(null)
        }
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), null)

    private val runtimeBinder = StartupRuntimeBinder<BoundRuntime>(
        scope = viewModelScope,
        load = {
            BoundRuntime(
                prefs = deps.prefs,
                libraryDao = deps.database.libraryDao(),
                zoteroSync = deps.zoteroSync,
                oneDriveAuth = deps.oneDriveAuth,
                oneDriveFiles = deps.oneDriveFiles,
                pdfCache = deps.pdfCache,
                clearAllOwner = application.clearAllData.asClearAllDataOwner(),
                syncController = application.syncController,
                transferCoordinator = application.transferCoordinator,
                maintenanceGate = application.maintenanceGate
            )
        },
        onLoaded = { result ->
            result.fold(
                onSuccess = { bound ->
                    try {
                        bindStartupRuntime(bound)
                    } catch (c: CancellationException) {
                        throw c
                    } catch (error: Throwable) {
                        handleStartupRuntimeFailure(error)
                        throw error
                    }
                },
                onFailure = { error -> handleStartupRuntimeFailure(error) }
            )
        }
    )

    val startupRuntimeState: StateFlow<StartupRuntimeState> =
        if (deferredRuntime) runtimeBinder.state
        else MutableStateFlow(StartupRuntimeState.READY).asStateFlow()

    init {
        if (deferredRuntime) {
            // Nothing heavy is read on the constructor thread; the binder resolves preferences,
            // Room, auth and file services on IO and switches the slots on the main dispatcher.
            runtimeBinder.start()
        } else {
            observeCacheNotices()
            observeSyncCancellationNotices()
            observeOAuthCallbackResults()
            observeClearAllWipe()
            restoreOneDriveSignInPendingState()
            refreshLocalFolderStatus()
            refreshOfflineTruth()
            observeMirrorPathChanges(prefs)
            hydrateContinueReadingFromPrefs(prefs)
            observeContinueReadingValidity()
            runtimeServices?.transferCoordinator?.let { coordinator ->
                collectTransferQueue(coordinator)
                collectTransferNotices(coordinator)
            }
        }
    }

    private fun bindStartupRuntime(bound: BoundRuntime) {
        boundPrefs = bound.prefs
        boundZoteroSync = bound.zoteroSync
        boundOneDriveAuth = bound.oneDriveAuth
        boundOneDriveFiles = bound.oneDriveFiles
        boundPdfCache = bound.pdfCache
        boundClearAllOwner = bound.clearAllOwner
        boundSyncController = bound.syncController
        boundTransferCoordinator = bound.transferCoordinator
        boundMaintenanceGate = bound.maintenanceGate
        // Publish the DAO last so DAO-backed projections observe a fully bound prefs/auth graph.
        libraryDaoSlot.value = bound.libraryDao
        _runtimeReady.value = true
        hydrateContinueReadingFromPrefs(bound.prefs)
        val registrationComplete = startupObserverGate.runSteps(startupObserverSteps(bound))
        check(registrationComplete && startupObserverGate.isComplete) {
            "startup observers incomplete"
        }
        snackbarQueue.removeTopic(STARTUP_FAILURE_TOPIC)
        maybeFinishStartup()
    }

    private fun startupObserverSteps(bound: BoundRuntime): List<Pair<String, () -> Unit>> = listOf(
        "bind-owner" to {
            clearAllHandoff.bindOwner(bound.clearAllOwner, viewModelScope)
            startupOwnerBound = true
        },
        "continue-reading-validity" to { observeContinueReadingValidity() },
        "collect-settings" to {
            viewModelScope.launch(safeCoroutineHandler) {
                bound.prefs.settingsFlow.collect { snapshot ->
                    settingsSlot?.value = snapshot
                    if (!startupSettingsArrived) {
                        startupSettingsArrived = true
                        hydrateStartupPreferences(bound.prefs)
                    }
                    maybeFinishStartup()
                }
            }
        },
        "collect-sync-progress" to {
            viewModelScope.launch(safeCoroutineHandler) {
                bound.zoteroSync.syncProgress.collect { progress ->
                    syncProgressSlot?.value = progress
                }
            }
        },
        "collect-account-state" to {
            viewModelScope.launch(safeCoroutineHandler) {
                bound.oneDriveAuth.accountState.collect { account ->
                    oneDriveAccountSlot?.value = account
                    if (!startupAccountArrived) {
                        startupAccountArrived = true
                        maybeFinishStartup()
                    }
                }
            }
        },
        "collect-download-states" to {
            viewModelScope.launch(safeCoroutineHandler) {
                bound.oneDriveFiles.downloadStates.collect { states ->
                    downloadStatesSlot?.value = states
                }
            }
        },
        "collect-download-wait-notices" to {
            viewModelScope.launch(safeCoroutineHandler) {
                downloadWaitNoticesOf(bound.oneDriveFiles).collect { notices ->
                    downloadWaitNoticesSlot?.value = notices
                }
            }
        },
        "collect-transfer-queue" to { collectTransferQueue(bound.transferCoordinator) },
        "collect-transfer-notices" to { collectTransferNotices(bound.transferCoordinator) },
        "auto-sync-arm" to { application.onAppStartupReadyForAutoSync() },
        "cache-notices" to { observeCacheNotices() },
        "sync-cancellation-notices" to { observeSyncCancellationNotices() },
        "oauth-callback-results" to { observeOAuthCallbackResults() },
        "clear-all-wipe" to { observeClearAllWipe() },
        "restore-onedrive-sign-in" to { restoreOneDriveSignInPendingState() },
        "refresh-local-folder-status" to { refreshLocalFolderStatus() },
        "refresh-offline-truth" to { refreshOfflineTruth() },
        "mirror-path-changes" to { observeMirrorPathChanges(bound.prefs) }
    )

    private fun collectTransferQueue(coordinator: PdfTransferCoordinator) {
        viewModelScope.launch(safeCoroutineHandler) {
            coordinator.queue.collect { snapshot ->
                transferQueueSlot.value = snapshot
            }
        }
    }

    private fun collectTransferNotices(coordinator: PdfTransferCoordinator) {
        viewModelScope.launch(safeCoroutineHandler) {
            coordinator.notices.collect { notices ->
                if (notices.isNotEmpty()) {
                    notices.forEach { notice ->
                        if (coordinator.consumeNotice(notice.id)) {
                            emitSnackbar(transferCancelNoticeMessage(notice, deps.strings))
                        }
                    }
                }
            }
        }
    }

    private fun handleStartupRuntimeFailure(error: Throwable) {
        SafeCrashRecorder.recordNonFatal("viewmodel_startup_runtime", error)
        // The binder publishes FAILED only after onLoaded returns, so pass FAILED explicitly:
        // a staged cold-start pick is dropped now and never replayed after a retry.
        localMirrorStartup.onLifecycle(
            localMirrorStartupSnapshot(startupStateOverride = StartupRuntimeState.FAILED)
        )
        emitStartupFailureNotice()
    }

    private fun emitStartupFailureNotice() {
        snackbarQueue.removeTopic(STARTUP_FAILURE_TOPIC)
        snackbarQueue.enqueue(
            StartupGatePolicy.startupFailureNotice(
                message = deps.strings[R.string.viewmodel_startup_load_failed],
                retryLabel = deps.strings[R.string.viewmodel_action_retry],
                onRetry = ::retryStartupRuntime
            )
        )
    }

    fun retryStartupRuntime() {
        if (!StartupGatePolicy.canRetryStartup(deferredRuntime, runtimeBinder.state.value)) return
        runtimeBinder.retry()
    }

    private fun hydrateStartupPreferences(prefs: AppPreferences) {
        pointers.hydrateSortOrder(prefs.itemSortOrder)
        _collapsedCollectionKeys.value = prefs.collapsedCollectionKeys
        _pinnedCollectionKeys.value = prefs.pinnedCollectionKeys
    }

    /**
     * Preferences for continue-reading writes without touching the throwing [prefs] getter before
     * the deferred runtime is bound. Returns null while nothing is bound yet, so early calls just
     * skip persistence.
     */
    private fun prefsForContinueReading(): AppPreferences? =
        boundPrefs ?: if (!deferredRuntime) deps.prefs else null

    private fun hydrateContinueReadingFromPrefs(prefs: AppPreferences) {
        val session = prefs.readContinueReadingSession()
        val dismissal = prefs.readContinueReadingDismissal()
        _continueReadingSession.value = session
        _continueReadingDismissal.value = dismissal
        if (session != null && !session.isValid()) {
            clearContinueReadingForLibraryReset()
        }
    }

    /**
     * Applies a continue-reading record for the list-top "continue reading" card. Writes only the
     * memory flows and one ordinary preference key, never `emitSnapshot()`, so a page flip does
     * not re-read or re-emit the whole settings snapshot.
     */
    private fun applyContinueReadingRecord(record: ContinueReadingSession) {
        if (!record.isValid()) return
        // Update the session flow before clearing a dismissal of the same item: a newer reading
        // record brings the closed card back.
        _continueReadingSession.value = record
        prefsForContinueReading()?.writeContinueReadingSession(record)
        val dismissal = _continueReadingDismissal.value
        if (dismissal != null &&
            dismissal.itemKey == record.itemKey &&
            dismissal.lastReadAtEpochMillis <= record.updatedAtEpochMillis
        ) {
            _continueReadingDismissal.value = null
            prefsForContinueReading()?.writeContinueReadingDismissal(null)
        }
    }

    /** Drops the in-memory and persisted continue-reading records (clear-all, account switch, invalid record). */
    private fun clearContinueReadingForLibraryReset() {
        _continueReadingSession.value = null
        _continueReadingDismissal.value = null
        prefsForContinueReading()?.clearContinueReading()
    }

    /**
     * Hides and clears the stored continue-reading record when its item disappears from the
     * current library (deleted, trashed or removed by sync) or its recorded PDF attachment is gone.
     * Starts after the DAO slot is filled, so the deferred runtime simply waits for the binding.
     */
    private fun observeContinueReadingValidity() {
        if (continueReadingValidityStarted) return
        continueReadingValidityStarted = true
        viewModelScope.launch(safeCoroutineHandler) {
            daoFlow { dao ->
                continueReadingValidityUpdates(
                    dao = dao,
                    sessions = _continueReadingSession,
                    currentSession = { _continueReadingSession.value },
                    onClear = { clearContinueReadingForLibraryReset() }
                )
            }.collect { }
        }
    }

    /** Reopens the recorded PDF at its recorded page; missing items/attachments clear the record. */
    fun openContinueReading() {
        if (rejectWhileBusy()) return
        val session = _continueReadingSession.value ?: return
        if (!ContinueReadingPolicy.isVisible(
                session.toUiState(null),
                _continueReadingDismissal.value?.toDismissal()
            )
        ) {
            return
        }
        val dao = libraryDaoSlot.value ?: return
        val startedGeneration = selectionWriteback.capture()
        viewModelScope.launch(safeCoroutineHandler) {
            selectionWriteback.run(
                startedGeneration = startedGeneration,
                read = {
                    withContext(Dispatchers.IO) {
                        runCatching { dao.getItemCoreDetails(session.itemKey) }.getOrNull()
                    }
                },
                commit = { core ->
                    withContext(Dispatchers.Main.immediate) {
                        // Re-check inside the main continuation: admission and the write must be one
                        // main-thread step even if a caller's read resumes on another dispatcher.
                        if (!selectionWriteback.canCommit(startedGeneration)) return@withContext
                        if (_continueReadingSession.value != session) {
                            return@withContext
                        }
                        if (core == null) {
                            clearContinueReadingForLibraryReset()
                            return@withContext
                        }
                        selectItem(session.itemKey)
                        val pdfs = pdfAttachmentsForCore(core)
                        val attachment = pdfs.firstOrNull { it.key == session.attachmentKey }
                        if (attachment == null) {
                            clearContinueReadingForLibraryReset()
                            return@withContext
                        }
                        openAttachmentInReader(
                            item = core.item,
                            attachment = attachment,
                            allPdfAttachments = pdfs,
                            initialPageOverride = session.pageIndex
                        )
                    }
                }
            )
        }
    }

    /** Closes the list-top continue-reading card until the same item is read again. */
    fun dismissContinueReading() {
        val session = _continueReadingSession.value ?: return
        val dismissal = StoredContinueReadingDismissal(
            itemKey = session.itemKey,
            lastReadAtEpochMillis = session.updatedAtEpochMillis
        )
        _continueReadingDismissal.value = dismissal
        prefsForContinueReading()?.writeContinueReadingDismissal(dismissal)
    }

    private fun maybeFinishStartup() {
        if (!deferredRuntime) return
        if (startupRuntimeState.value == StartupRuntimeState.FAILED) {
            localMirrorStartup.onLifecycle(localMirrorStartupSnapshot())
            return
        }
        if (!StartupGatePolicy.canMarkSettingsLoaded(
                settingsArrived = startupSettingsArrived,
                ownerBound = startupOwnerBound,
                accountArrived = startupAccountArrived,
                isClearing = isClearingAllData.value,
                registrationComplete = startupObserverGate.isComplete,
                state = startupRuntimeState.value
            )
        ) {
            localMirrorStartup.onLifecycle(localMirrorStartupSnapshot())
            return
        }
        _settingsLoaded.value = true
        // Same main-thread step as settingsLoaded turning true: replay a staged cold-start SAF
        // pick once (the staging machine clears its slot before returning Replay; a clear,
        // failure, startup-resume clear or epoch change observed here drops it instead).
        localMirrorStartup.onLifecycle(localMirrorStartupSnapshot())
    }

    private fun observeMirrorPathChanges(prefs: AppPreferences) {
        // A folder change (picker, config import, clear-all) must re-probe the real permission and
        // recompute which attachments are actually offline, instead of trusting the stored path.
        viewModelScope.launch(safeCoroutineHandler) {
            prefs.settingsFlow
                .map { it.localStorageMirrorPath }
                .distinctUntilChanged()
                .collect {
                    refreshLocalFolderStatus()
                    refreshOfflineTruth()
                }
        }
    }

    private fun observeCacheNotices() {
        val source = oneDriveFiles as? CacheNoticeSource ?: return
        viewModelScope.launch(safeCoroutineHandler) {
            relayCacheNotices(source, snackbarQueue)
        }
    }

    private fun observeSyncCancellationNotices() {
        val source = runtimeWiring.syncControllerOrNull ?: return
        viewModelScope.launch(safeCoroutineHandler) {
            relaySyncCancellationNotices(
                source = source,
                queue = snackbarQueue,
                strings = deps.strings,
                isClearingAllData = { isClearingAllData.value }
            )
        }
    }

    private fun observeOAuthCallbackResults() {
        val host = runtimeServices?.oauthCallbacks
        val statuses = host?.status
            ?: if (runtimeServices == null) application.oauthCallbackStatus else return
        viewModelScope.launch(safeCoroutineHandler) {
            statuses.collect { status ->
                when (status) {
                    OAuthCallbackStatus.Idle -> Unit
                    OAuthCallbackStatus.Processing -> {
                        // The exchange runs in the Application scope and has no cancellation
                        // handle this ViewModel can reach. Remember which clear generation it
                        // belongs to so a late Success can be recognized and discarded instead of
                        // resurrecting a signed-in UI after the wipe.
                        oauthCallbackEpoch = oneDriveOAuthEpoch.get()
                        oauthCallbackStartedWhileClearing = isClearingAllData.value
                        snackbarQueue.enqueue(
                            UiSnackbar(
                                deps.strings[R.string.viewmodel_onedrive_finishing_sign_in],
                                topic = OAUTH_PROCESSING_TOPIC
                            )
                        )
                    }
                    is OAuthCallbackStatus.Success -> {
                        snackbarQueue.removeTopic(OAUTH_PROCESSING_TOPIC)
                        val stale = consumeOAuthGeneration()
                        if (stale) {
                            if (host != null) host.consumeStatus() else application.consumeOAuthCallbackStatus()
                            // The exchange wrote tokens/profile after the wipe. It cannot be
                            // cancelled from here, so erase its result again rather than showing
                            // "connected" over an empty credential store.
                            viewModelScope.launch(safeCoroutineHandler) {
                                try {
                                    oneDriveAuth.signOut()
                                } catch (c: CancellationException) {
                                    throw c
                                } catch (t: Throwable) {
                                    SafeCrashRecorder.recordNonFatal("clear_all_stale_oauth", t)
                                }
                            }
                            emitSnackbar(deps.strings[R.string.viewmodel_onedrive_stale_result_cleared])
                        } else {
                            endOneDriveSignInPendingNow()
                            val identity = status.account.email
                                ?: status.account.displayName
                                ?: deps.strings[R.string.viewmodel_microsoft_account]
                            emitSnackbar(
                                deps.strings.format(R.string.viewmodel_onedrive_connected, identity)
                            )
                            if (host != null) host.consumeStatus() else application.consumeOAuthCallbackStatus()
                        }
                    }
                    is OAuthCallbackStatus.Failure -> {
                        snackbarQueue.removeTopic(OAUTH_PROCESSING_TOPIC)
                        val stale = consumeOAuthGeneration()
                        if (stale) {
                            if (host != null) host.consumeStatus() else application.consumeOAuthCallbackStatus()
                            emitSnackbar(deps.strings[R.string.viewmodel_onedrive_stale_result_ignored])
                        } else {
                            endOneDriveSignInPendingNow()
                            emitSnackbar(status.message)
                            if (host != null) host.consumeStatus() else application.consumeOAuthCallbackStatus()
                        }
                    }
                }
            }
        }
    }

    /**
     * True when the currently reported OAuth result belongs to a sign-in that started before (or
     * during) a clear-all: the generation differs, the exchange began while clearing, or the clear
     * is still running. Resets the per-exchange markers so the next `Processing` starts clean.
     */
    private fun consumeOAuthGeneration(): Boolean {
        val startedEpoch = oauthCallbackEpoch
        oauthCallbackEpoch = null
        val startedWhileClearing = oauthCallbackStartedWhileClearing
        oauthCallbackStartedWhileClearing = false
        if (startedEpoch == null) {
            // No `Processing` was observed (e.g. the result predates this ViewModel). It is only
            // stale if a clear is running right now.
            return startedWhileClearing || isClearingAllData.value
        }
        return isStaleClearResult(
            resultEpoch = startedEpoch,
            currentEpoch = oneDriveOAuthEpoch.get(),
            startedWhileClearing = startedWhileClearing,
            clearingNow = isClearingAllData.value
        )
    }

    /**
     * Restores the "waiting for browser" panel after process death while a PKCE session is still
     * inside its 10-minute TTL. Browser label is unknown in that case (harmless).
     */
    private fun restoreOneDriveSignInPendingState() {
        viewModelScope.launch(safeCoroutineHandler) {
            val active = withContext(Dispatchers.IO) {
                runCatching { oneDriveAuth.hasActiveOAuthSession() }.getOrDefault(false)
            }
            if (active) {
                startOneDriveSignInExpiryPolling()
            }
        }
    }

    /** Clears the waiting-for-browser UI state; the encrypted marker is written off the main thread. */
    private fun clearOneDriveSignInPendingUi() {
        signInExpiryPollJob?.cancel()
        signInExpiryPollJob = null
        _oneDriveSignInPending.value = false
    }

    /** Supersedes any earlier attempt-marker write that has not reached the encrypted store yet. */
    private fun nextOneDriveSignInAttemptEpoch(): Long =
        oneDriveSignInAttemptEpoch.incrementAndGet()

    /**
     * Writes the sign-in attempt marker through the encrypted store off the main thread. The write
     * is serialised so a late "attempt started" write can never overwrite a newer clear, and the
     * snapshot summary is refreshed because this bookkeeping setter does not publish by itself.
     */
    private suspend fun writeOneDriveSignInAttemptAt(value: Long, expectedEpoch: Long) {
        oneDriveSignInAttemptWriteMutex.withLock {
            withContext(Dispatchers.IO) {
                if (oneDriveSignInAttemptEpoch.get() != expectedEpoch) return@withContext
                prefs.oneDriveSignInAttemptAt = value
                prefs.publishSnapshotAfterBookkeeping()
            }
        }
    }

    /** Called after the authorize intent was successfully handed to a browser. */
    fun onOneDriveAuthorizeLaunched(browserLabel: String?) {
        // The browser hand-off may race a clear-all or a config-backup action: do not re-arm the
        // pending-sign-in state (and its 15-minute forged-callback window) after the credentials
        // were wiped or while an import may replace them.
        if (writeBlockReason() != null) return
        _oneDriveAuthBrowserLabel.value = browserLabel?.takeIf { it.isNotBlank() }
        // Lets the exported redirect activity distinguish a genuine late/expired callback from a
        // forged custom-scheme intent launched by another app while no sign-in was attempted. The
        // marker lives in the encrypted store, so the write runs off the main thread.
        val attemptEpoch = nextOneDriveSignInAttemptEpoch()
        viewModelScope.launch(safeCoroutineHandler) {
            writeOneDriveSignInAttemptAt(System.currentTimeMillis(), attemptEpoch)
        }
        startOneDriveSignInExpiryPolling(attemptEpoch)
    }

    private fun startOneDriveSignInExpiryPolling(
        attemptEpoch: Long = oneDriveSignInAttemptEpoch.get()
    ) {
        _oneDriveSignInPending.value = true
        signInExpiryPollJob?.cancel()
        signInExpiryPollJob = viewModelScope.launch(safeCoroutineHandler) {
            while (isActive) {
                delay(ONE_DRIVE_SIGN_IN_POLL_INTERVAL_MS)
                val active = withContext(Dispatchers.IO) {
                    runCatching { oneDriveAuth.hasActiveOAuthSession() }.getOrDefault(false)
                }
                if (!active) {
                    // A newer sign-in or cancel superseded this poll; leave its state alone.
                    if (attemptEpoch == oneDriveSignInAttemptEpoch.get()) {
                        _oneDriveSignInPending.value = false
                        // The PKCE session expired naturally; close the exported-callback window
                        // too, otherwise a forged/late redirect can toast for the rest of the
                        // 15-minute attempt window after the 10-minute PKCE TTL.
                        writeOneDriveSignInAttemptAt(0L, attemptEpoch)
                        signInExpiryPollJob = null
                    }
                    break
                }
            }
        }
    }

    /** Coroutine callers: clears the UI state and waits for the marker clear off the main thread. */
    private suspend fun endOneDriveSignInPendingNow() {
        clearOneDriveSignInPendingUi()
        val attemptEpoch = nextOneDriveSignInAttemptEpoch()
        writeOneDriveSignInAttemptAt(0L, attemptEpoch)
    }

    /**
     * Clear-all removes the marker as part of [AppPreferences.clearAllSecrets]'s secret wipe. A
     * separate write here could race the container destruction, so only the UI state is cleared
     * now and any in-flight attempt write is superseded.
     */
    private fun endOneDriveSignInPendingForClearAll() {
        clearOneDriveSignInPendingUi()
        nextOneDriveSignInAttemptEpoch()
    }

    /** User-initiated cancel; keeps tokens of an already signed-in account. */
    fun cancelOneDriveSignIn() {
        // Capture the pending attempt id and clear the waiting UI synchronously, before anything
        // can suspend: a cancel resuming after a newer sign-in began must not cancel that newer
        // attempt, and only a cancel that actually matched shows "cancelled".
        OneDriveSignInCancel.begin(
            scope = viewModelScope,
            auth = oneDriveAuth,
            clearPendingUi = { clearOneDriveSignInPendingUi() },
            nextAttemptEpoch = { nextOneDriveSignInAttemptEpoch() },
            writeAttemptMarker = { value, expectedEpoch -> writeOneDriveSignInAttemptAt(value, expectedEpoch) },
            onCancelled = { emitSnackbar(deps.strings[R.string.viewmodel_onedrive_sign_in_cancelled]) },
            coroutineContext = safeCoroutineHandler
        )
    }

    /**
     * Pasted-callback channel: the browser stayed on the result page and the `zoterood://` hand
     * back never arrived. Everything is validated inside the auth manager with the same PKCE
     * state/TTL/one-time rules as a real redirect. The pasted text itself never leaves the app.
     */
    fun completeOneDriveSignInFromPastedUrl(raw: String) {
        if (rejectWhileBusy()) return
        if (raw.isBlank()) {
            emitSnackbar(deps.strings[R.string.viewmodel_onedrive_paste_link_hint])
            return
        }
        viewModelScope.launch(safeCoroutineHandler) {
            // Validation reads the pending OAuth state and may clear expired PKCE state in the
            // encrypted container, so the application hand-off runs off the main thread.
            val outcome = withContext(Dispatchers.IO) {
                val services = runtimeServices
                if (services == null) {
                    application.handlePastedOAuthCallback(raw)
                } else {
                    services.oauthCallbacks?.handlePastedCallback(raw)
                        ?: OAuthPasteResult.NotCallbackLink
                }
            }
            when (outcome) {
                OAuthPasteResult.Accepted -> Unit // Result arrives via oauthCallbackStatus.
                OAuthPasteResult.Busy -> emitSnackbar(deps.strings[R.string.viewmodel_onedrive_busy])
                is OAuthPasteResult.Rejected ->
                    emitSnackbar(userMessageForOAuthCallbackRejection(outcome.rejection, deps.strings))
                OAuthPasteResult.NotCallbackLink ->
                    emitSnackbar(deps.strings[R.string.viewmodel_onedrive_not_callback_link])
            }
        }
    }

    /** Alias kept so both blueprinted names (`…FromPastedUrl` / `…WithPastedUrl`) resolve. */
    fun completeOneDriveSignInWithPastedUrl(raw: String) {
        completeOneDriveSignInFromPastedUrl(raw)
    }

    // -------------------------------------------------------------------------
    // Navigation, Filtering & Search Actions
    // -------------------------------------------------------------------------

    private fun listSelection(): ListSelection = ListSelection(
        filter = _navigationFilter.value,
        searchQuery = _searchQuery.value,
        selectedItemKey = _selectedItemKey.value
    )

    private fun applyListSelection(selection: ListSelection) {
        val previous = listSelection()
        // The term goes first: no list may be loaded for the new view with the previous search
        // term still applied. For a chip jump this is what makes the tapped collection or tag
        // show its whole list instead of the search results on screen before.
        applyListSelectionState(
            selection = selection,
            updateSearchQuery = { _searchQuery.value = it },
            updateFilter = { _navigationFilter.value = it },
            updateSelectedItemKey = { _selectedItemKey.value = it }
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
        _searchQuery.value = ""
        _navigationFilter.value = NavigationFilter.AllItems
        _selectedItemKey.value = null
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
        viewModelScope.launch(safeCoroutineHandler) {
            val allCollections = runCatching { libraryDao.getAllCollections() }
                .getOrDefault(emptyList())
            if (!selectionWriteback.canCommit(startedGeneration)) return@launch
            if (allCollections.isEmpty()) return@launch
            val byKey = allCollections.associateBy { it.key }
            val ancestors = LinkedHashSet<String>()
            var parent = collection.parentKey
            var guard = 0
            while (!parent.isNullOrBlank() && guard < MAX_COLLECTION_TREE_DEPTH) {
                ancestors.add(parent)
                parent = byKey[parent]?.parentKey
                guard++
            }
            if (ancestors.isNotEmpty()) {
                applyExpansionChange(
                    CollectionExpansion.expand(
                        keys = ancestors,
                        collapsed = _collapsedCollectionKeys.value,
                        pinned = _pinnedCollectionKeys.value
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
            ?: (collectionKey in _expandedCollectionKeys.value)
        applyExpansionChange(
            CollectionExpansion.toggle(
                expandedNow = expandedNow,
                collapsed = _collapsedCollectionKeys.value,
                pinned = _pinnedCollectionKeys.value,
                key = collectionKey
            )
        )
    }

    /** Persists one expansion change and lets [collectionTreeNodes] recompute the visible tree. */
    private fun applyExpansionChange(change: CollectionExpansion.Change) {
        _collapsedCollectionKeys.value = change.collapsed
        _pinnedCollectionKeys.value = change.pinned
        prefs.collapsedCollectionKeys = change.collapsed
        prefs.pinnedCollectionKeys = change.pinned
    }

    fun updateSearchQuery(query: String) {
        if (_searchQuery.value != query) {
            pointers.listSelection.clear()
            dismissBatchConfirm()
        }
        _searchQuery.value = query
    }

    fun updateTagFilterQuery(query: String) {
        _tagFilterQuery.value = query
    }

    fun updateSortOrder(order: ItemSortOrder) {
        if (deferredRuntime && !_runtimeReady.value) return
        pointers.sortOrderState.update(order)
    }

    fun selectItem(itemKey: String?) {
        dismissBatchConfirm()
        _selectedItemKey.value = itemKey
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

    fun dismissBatchConfirm() {
        batchConfirmToken++
        batchConfirmDebounceJob?.cancel()
        batchConfirmDebounceJob = null
        batchConfirmRequest = null
        _batchConfirmState.value = null
    }

    fun toggleExpandedSidebar() {
        _isSidebarVisibleOnExpanded.value = !_isSidebarVisibleOnExpanded.value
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
        _showSettings.value = true
    }

    fun closeSettings() {
        _showSettings.value = false
        settingsFocusState.closeSettings()
        _zoteroKeyValidation.value = ZoteroKeyValidationUiState.Idle
    }

    /** The requested card has been revealed; a rebuilt Settings must not scroll to it again. */
    fun consumeSettingsFocus() {
        settingsFocusState.consumeSettingsFocus()
    }

    private val configBackupActions = ConfigBackupActionRunner(viewModelScope)

    /** True while an action started by [launchConfigBackupAction] is still running. */
    val configBackupBusy: StateFlow<Boolean> = configBackupActions.busy

    /**
     * Runs a config-backup action outside the Settings composition. An import clears the previous
     * account's local data before it writes, so an Activity rebuild (language, dark mode, font
     * size) must not cancel the coroutine halfway through.
     *
     * The action then outlives the card's own `working` state, which a rebuild discards. The gate
     * keeps a second import or export from overlapping the one still running: it refuses the new
     * action, and [configBackupBusy] lets a rebuilt card keep its actions disabled until the first
     * one has ended.
     */
    fun launchConfigBackupAction(action: suspend () -> Unit) = configBackupActions.launch(action)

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
            val result = runCatching { libraryDao.loadNoteSafelyOutcome(noteKey, deps.strings) }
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
            selectedKey = _selectedItemKey.value,
            onRejected = { emitSnackbar(deps.strings[it]) }
        ) {
            // `item.isRead` is what the pane last rendered and can lag a write the user has not
            // seen; flipping it makes two rapid taps write the same target value and swallow one.
            viewModelScope.launch(Dispatchers.IO + safeCoroutineHandler) {
                libraryDao.toggleItemRead(item.key, System.currentTimeMillis())
            }
        }
    }

    // -------------------------------------------------------------------------
    // Built-in PDF Reader & Attachment Management
    // -------------------------------------------------------------------------

    fun isOneDriveOrMirrorConfigured(): Boolean = hasOneDriveSource() || hasLocalFolderSource()

    /** A signed-in account or a persisted refresh token: the only thing that may trigger Graph. */
    private fun hasOneDriveSource(): Boolean =
        oneDriveAccount.value.isSignedIn || settings.value.hasOneDriveToken

    /** True only when the persisted local folder was probed readable (never just "path non-blank"). */
    private fun hasLocalFolderSource(): Boolean = localFolderStatus.value.isAccessible

    private fun isAttachmentReallyOffline(attachment: AttachmentEntity): Boolean =
        attachment.key in _offlineAttachmentKeys.value

    fun openAttachmentInReader(
        item: ItemEntity,
        attachment: AttachmentEntity,
        allPdfAttachments: List<AttachmentEntity>
    ) {
        // A detail callback captured before a selection change still carries the old item; the
        // reader must not open that item's PDF while another key is selected (or a query is in
        // flight). The gated detail pane normally prevents this, but click dispatch can race
        // recomposition on compact screens.
        runGatedDetailAction(
            targetKey = item.key,
            selectedKey = _selectedItemKey.value,
            onRejected = { emitSnackbar(deps.strings[it]) }
        ) {
            openAttachmentInReader(item, attachment, allPdfAttachments, initialPageOverride = null)
        }
    }

    /**
     * Opens the PDF that owns [annotation] at the annotation's page. Called from the detail pane's
     * annotation cards.
     *
     * The annotation's `parentAttachmentKey` is authoritative: a deleted/missing/non-PDF parent
     * produces a "批注所属 PDF 不可用" message and opens nothing. Falling back to another PDF
     * would jump to a page number that belongs to a different document.
     */
    fun openAnnotationInPdf(annotation: AnnotationEntity, pageIndex: Int) {
        when (val result = resolveDetailAnnotationOpen<ItemCoreDetails>(
            selectedItemKey = _selectedItemKey.value,
            detailLookup = selectedDetailLookup.value,
            annotation = annotation,
            pageIndex = pageIndex,
            coreItemKey = { it.item.key },
            corePdfAttachments = ::pdfAttachmentsForCore
        )) {
            is DetailAnnotationOpenResult.Open -> openAttachmentInReader(
                item = result.core.item,
                attachment = result.attachment,
                allPdfAttachments = result.allPdfAttachments,
                initialPageOverride = result.pageIndex
            )
            is DetailAnnotationOpenResult.Refused ->
                emitSnackbar(deps.strings[result.messageRes])
        }
    }

    private fun pdfAttachmentsForCore(core: ItemCoreDetails): List<AttachmentEntity> =
        core.activeAttachments
            .map { it.attachment }
            .filter { it.isPdf() && !it.isDeleted }

    private fun openAttachmentInReader(
        item: ItemEntity,
        attachment: AttachmentEntity,
        allPdfAttachments: List<AttachmentEntity>,
        initialPageOverride: Int?
    ) {
        if (rejectWhileBusy()) return
        dismissBatchConfirm()
        if (!isAttachmentReallyOffline(attachment) && !isAnyPdfSourceUsable()) {
            return
        }
        // A tap on a PDF that is still downloading never restarts it: the task coordinator only
        // refines where the reader lands, or moves the intent back to a download the user had left
        // for another PDF. The download itself is not the intent's to stop.
        pdfTasks.requestOpen(
            PdfOpenIntent(
                item = item,
                attachment = attachment,
                allPdfAttachments = allPdfAttachments,
                initialPage = initialPageOverride
            )
        )
    }

    /**
     * Publishes the reader session for a resolved [file], once [request] still owns the open and
     * no clear started meanwhile. Shared by an ordinary open, the copy-mismatch dialog's "仍打开"
     * and its "改从 OneDrive 重新下载", which differ only in how [file] was obtained. Returns
     * false, without touching anything, when the intent moved on or a clear started on the way.
     */
    private suspend fun publishOpenedPdfSession(
        request: ReaderRequestCoordinator.Request, startedEpoch: Long, item: ItemEntity,
        attachment: AttachmentEntity, allPdfAttachments: List<AttachmentEntity>, file: File, landingPage: () -> Int?
    ): Boolean {
        val attemptGeneration = pdfSessionGenerations.allocate()
        return publishOpenedPdfOutcome(
            publish = {
                publishPdfSessionAfterVerify(
                    readerCoordinator = readerCoordinator, request = request,
                    isStaleEpoch = { isStaleClearEpoch(startedEpoch) }, attemptGeneration = attemptGeneration,
                    currentSessionGeneration = pdfSessionGenerations::current,
                    refreshAttachment = { withContext(Dispatchers.IO) {
                        readTimestampOwner.stampCacheAccess(attachment.key) // LRU only, never marks read
                        libraryDao.getAttachmentByKey(attachment.key) ?: attachment } },
                    refreshAlternates = { withContext(Dispatchers.IO) {
                        libraryDao.getAttachmentsForItem(item.key).filter { it.isPdf() } }.ifEmpty { allPdfAttachments } },
                    verifyOpen = { pdfOpenVerifier.verify(file) },
                    clearProgress = { _pdfSwitchProgress.value = null },
                    markFailedKey = { key -> _failedPdfSwitchKeys.value = _failedPdfSwitchKeys.value - key },
                    markReadOnOpen = { withContext(Dispatchers.IO) { readTimestampOwner.markItemReadOnOpen(item.key) } },
                    writeSession = { freshAttachment, refreshedAlternates, openVerified ->
                        val epoch = libraryEpoch()
                        val effectiveLanding = landingPage() ?: pdfProgressCoordinator.knownPageFor(freshAttachment.key, epoch)
                        val session = openedPdfSession(
                            item = item, attachment = freshAttachment, filePath = file.absolutePath,
                            alternateAttachments = pdfProgressCoordinator.withKnownPages(refreshedAlternates, epoch),
                            landingPage = effectiveLanding, showTwoPageSpread = pdfTwoPageSpreadByItem[item.key] == true,
                            sessionGeneration = attemptGeneration, openVerified = openVerified
                        )
                        if (openVerified) {
                            pdfProgressCoordinator.onSessionOpened(session, epoch).continueReading?.let(::applyContinueReadingRecord)
                        } else {
                            val previous = _pdfSession.value
                            if (previous != null && previous.openVerified) {
                                pdfProgressCoordinator.onSessionClosed(epoch, previous, isClearingAllData.value).also { closed ->
                                    closed.continueReading?.let(::applyContinueReadingRecord)
                                    closed.roomWrite?.let(pdfProgressWriter::enqueue)
                                }
                            }
                        }
                        _pdfSession.value = session
                    }
                )
            },
            onVerified = { readTimestampOwner.onOpened(item.key) },
            refreshCache = { refreshCacheStats() }
        )
    }

    /** What the file tasks of [pdfTasks] need from this ViewModel; every call is on the main thread. */
    private fun pdfFileTaskHost(): PdfFileTaskHost = object : PdfFileTaskHost {
        override suspend fun resolve(
            attachment: AttachmentEntity,
            entry: AttachmentResolutionEntry
        ): Result<File> = resolveAttachmentFile(attachment, entry)

        override fun currentEpoch(): Long = libraryEpoch()

        override fun isStaleEpoch(startedEpoch: Long): Boolean = isStaleClearEpoch(startedEpoch)

        override suspend fun publishOpen(
            request: ReaderRequestCoordinator.Request,
            intent: PdfOpenIntent,
            startedEpoch: Long,
            file: File,
            landingPage: () -> Int?
        ): Boolean = publishOpenedPdfSession(
            request = request,
            startedEpoch = startedEpoch,
            item = intent.item,
            attachment = intent.attachment,
            allPdfAttachments = intent.allPdfAttachments,
            file = file,
            landingPage = landingPage
        )

        override fun reportOpenFailure(
            request: ReaderRequestCoordinator.Request,
            intent: PdfOpenIntent,
            error: Throwable,
            landingPage: Int?
        ) {
            intent.reportFailure?.let { report ->
                report(error)
                return
            }
            val prompt = if (intent.surfaceLocalCopyMismatch) {
                localCopyMismatchPromptForFailure(
                    error = error,
                    attachment = intent.attachment,
                    item = intent.item,
                    allPdfAttachments = intent.allPdfAttachments,
                    initialPageOverride = landingPage,
                    hasOneDriveSource = hasOneDriveSource()
                )
            } else {
                null
            }
            if (prompt != null) {
                // The local folder holds a copy, but not the recorded one. Ask before
                // either reading those bytes or downloading over the local source.
                _localCopyMismatchPrompt.value = prompt
            } else {
                showAttachmentFailure(prefix = null, error = error)
            }
        }

        override suspend fun latestAttachment(attachment: AttachmentEntity): AttachmentEntity =
            withContext(Dispatchers.IO) {
                libraryDao.getAttachmentByKey(attachment.key) ?: attachment
            }

        override suspend fun reusableCachedFile(attachment: AttachmentEntity): File? =
            resolveSwitchReusableCache(files = oneDriveFiles, target = attachment)

        override suspend fun commitSwitch(request: ReaderRequestCoordinator.Request, intent: PdfSwitchIntent, startedEpoch: Long, file: File): Boolean {
            if (isStaleClearEpoch(startedEpoch)) return false
            val freshTarget = withContext(Dispatchers.IO) { libraryDao.getAttachmentByKey(intent.target.key) ?: intent.target }
            if (isStaleClearEpoch(startedEpoch) || !readerCoordinator.isCurrent(request)) return false
            val pagePlan = intent.pagePlan.copy(targetInitialPage = resolvePdfSwitchTargetPage(
                targetPageIsExplicit = intent.targetPageIsExplicit, requestedPageIndex = intent.targetPageIndex,
                coordinatorKnownPage = pdfProgressCoordinator.knownPageFor(freshTarget.key, libraryEpoch()),
                freshRoomPage = freshTarget.lastReadPage
            ))
            return when (val outcome = commitSwitchedPdfSession(request, intent.sourceSession, freshTarget, file, pagePlan, startedEpoch)) {
                is PdfSwitchCommitOutcome.Committed -> {
                    _failedPdfSwitchKeys.value = _failedPdfSwitchKeys.value - freshTarget.key
                    readTimestampOwner.onOpened(intent.sourceSession.itemKey)
                    refreshCacheStats(); true
                }
                is PdfSwitchCommitOutcome.VerificationFailed -> {
                    clearSwitchProgress(request); reportSwitchFailure(request, intent, outcome.error); true
                }
                PdfSwitchCommitOutcome.Abandoned -> false
            }
        }

        override fun publishSwitchProgress(
            request: ReaderRequestCoordinator.Request,
            intent: PdfSwitchIntent
        ) {
            this@MainViewModel.publishSwitchProgress(
                request,
                intent.target,
                intent.targetPageIndex
            )
        }

        override fun clearSwitchProgress(request: ReaderRequestCoordinator.Request) {
            this@MainViewModel.clearSwitchProgress(request)
        }

        override fun reportSwitchFailure(
            request: ReaderRequestCoordinator.Request,
            intent: PdfSwitchIntent,
            error: Throwable
        ) {
            _failedPdfSwitchKeys.value = _failedPdfSwitchKeys.value + intent.target.key
            showAttachmentFailure(
                prefix = deps.strings[R.string.viewmodel_attachment_switch_failed],
                error = error
            )
        }

        override fun onDetachedResult(attachmentKey: String, result: Result<File>) {
            // The file (or its failure) is back on the library's radar: sizes, badges and the
            // offline lists catch up. Nothing is opened and nothing is reported.
            refreshCacheStats()
            val error = result.exceptionOrNull() ?: return
            if (error is CancellationException) return
            // The transfer already published `Failed` for its own failures; a local copy that
            // contradicts Zotero's checksum is the exception (a focused open turns it into a
            // dialog), so that one is put on the card here.
            if (oneDriveFiles.downloadStates.value[attachmentKey] !is DownloadState.Failed) {
                (oneDriveFiles as? DetachedDownloadFailurePublisher)
                    ?.publishDetachedFailure(attachmentKey, error)
            }
        }

        override fun cancelTask(job: Job?, attachmentKey: String) {
            val coordinator = runtimeWiring.explicitCoordinator
            if (coordinator != null) {
                // The physical transfer lives in the application scope, not in the waiter job.
                coordinator.cancelActiveForKey(attachmentKey, TransferCancelReason.USER)
                job?.cancel()
                // Wait on the underlying file operation rather than the cancelled waiter coroutine.
                scheduleOfflineTruthRefresh(null, attachmentKey)
                return
            }
            job?.cancel()
            // Only this task's owned operation (or, with no task, the transfer currently on the
            // wire) stops; another operation queued for the same attachment keeps running.
            cancelOwnedDownloadOperation(
                files = oneDriveFiles,
                attachmentKey = attachmentKey,
                ownerJob = job
            )
            scheduleOfflineTruthRefresh(job, attachmentKey)
        }
    }

    /**
     * "仍打开" on the copy-mismatch dialog: opens the local file despite Zotero's checksum.
     *
     * The copy comes from [OneDriveFileManager.openUnverifiedLocalCopy] and lives outside
     * `files/pdf_cache/`; it is not cache state, so the attachment row, the offline list and the
     * LRU order stay untouched. The file is published through the same request/clear-epoch gates
     * as an ordinary open, so a superseded open or a clear-all still wins.
     */
    fun openUnverifiedLocalCopyAnyway() {
        val prompt = consumeLocalCopyMismatchPrompt(_localCopyMismatchPrompt) ?: return
        if (rejectWhileBusy()) return
        val manager = oneDriveFiles as? OneDriveFileManager
        if (manager == null) {
            showAttachmentFailure(
                prefix = null,
                error = LocalMirrorUnavailableException(
                    settings.value.localStorageMirrorPath,
                    deps.strings
                )
            )
            return
        }
        pdfTasks.requestOpenWith(
            intent = PdfOpenIntent(
                item = prompt.item,
                attachment = prompt.attachment,
                allPdfAttachments = prompt.allPdfAttachments,
                initialPage = prompt.initialPageOverride,
                // These bytes were read on purpose, despite the checksum; a failure is a message.
                surfaceLocalCopyMismatch = false
            ),
            resolver = { target, _ ->
                resolveViaCoordinator(target, TransferKind.READER_OPEN) {
                    manager.openUnverifiedLocalCopy(target)
                }
            }
        )
    }

    /**
     * "改从 OneDrive 重新下载" on the copy-mismatch dialog. Downloads the attachment through the
     * configured sources and, on success, opens the target PDF directly through the reader's own
     * request and clear-epoch gates instead of only showing the reloaded hint. Failure keeps the
     * reload-failure report; cancelling the download neither opens the PDF nor reports a failure.
     */
    fun redownloadLocalCopyMismatch() {
        val prompt = consumeLocalCopyMismatchPrompt(_localCopyMismatchPrompt) ?: return
        if (rejectWhileBusy()) return
        val oneDriveSource = hasOneDriveSource()
        val localSource = hasLocalFolderSource()
        if (!oneDriveSource && !localSource) {
            if (settings.value.localStorageMirrorPath.isNotBlank()) {
                showLocalFolderUnavailable(localFolderStatus.value)
            } else {
                showOneDriveNotReady()
            }
            return
        }
        // The failure message names the source that was tried, which only the resolver learns.
        var triedSource: String? = null
        pdfTasks.requestOpenWith(
            intent = PdfOpenIntent(
                item = prompt.item,
                attachment = prompt.attachment,
                allPdfAttachments = prompt.allPdfAttachments,
                initialPage = prompt.initialPageOverride,
                surfaceLocalCopyMismatch = false,
                reportFailure = { error ->
                    showAttachmentFailure(
                        prefix = mismatchRedownloadFailurePrefix(
                            triedSource ?: "OneDrive",
                            deps.strings
                        ),
                        error = error
                    )
                }
            ),
            resolver = { target, _ ->
                resolveViaCoordinator(target, TransferKind.REDOWNLOAD, redownload = true) {
                    redownloadAttachmentFromConfiguredSources(
                        attachment = target,
                        oneDriveSource = oneDriveSource,
                        localSource = localSource,
                        redownloadFromOneDrive = { oneDriveFiles.redownloadAttachment(it) },
                        ensureLocalMirror = { ensureLocalMirrorForRedownload(it) },
                        strings = deps.strings
                    ).let { outcome ->
                        triedSource = outcome.sourceLabel
                        outcome.result
                    }
                }
            }
        )
    }

    fun dismissLocalCopyMismatch() {
        clearLocalCopyMismatchPrompt(_localCopyMismatchPrompt)
    }

    /**
     * Gate for every PDF action: either a real offline copy exists, a probed local folder is
     * readable, or OneDrive is configured. A revoked SAF grant must never be treated as "configured"
     * (that would route the action to Graph or show a misleading "not configured" hint).
     */
    private fun isAnyPdfSourceUsable(): Boolean {
        if (hasOneDriveSource()) return true
        val status = localFolderStatus.value
        if (status.isAccessible) return true
        if (settings.value.localStorageMirrorPath.isNotBlank()) {
            showLocalFolderUnavailable(status)
        } else {
            showOneDriveNotReady()
        }
        return false
    }

    /** Recomputes cache statistics and offline truth now and once more after the cancelled
     * download stops (commit-window cancel: post-stop probe turns the badge offline). */
    private fun scheduleOfflineTruthRefresh(ownerJob: Job?, attachmentKey: String?) {
        refreshCacheStats()
        scheduleOfflineTruthRefreshAfterStops(ownerJob, attachmentKey)
    }

    /** Post-stop half: waits for [ownerJob]/quiesce then requests exactly one combined refresh. */
    private fun scheduleOfflineTruthRefreshAfterStops(ownerJob: Job?, attachmentKey: String?) {
        viewModelScope.launch(safeCoroutineHandler) {
            refreshOfflineTruthAfterDownloadStops(
                ownerJob = ownerJob, quiescer = oneDriveFiles as? DownloadQuiescer,
                attachmentKey = attachmentKey
            ) { refreshCacheStats() }
        }
    }

    /** Publishes the overlay only when [request] still owns the switch. */
    private fun publishSwitchProgress(
        request: ReaderRequestCoordinator.Request,
        target: AttachmentEntity,
        targetPageIndex: Int
    ) {
        publishOwnedPdfSwitchProgress(readerCoordinator, request, target.key) {
            _pdfSwitchProgress.value = PdfSwitchProgress(
                targetAttachment = target,
                targetPageIndex = targetPageIndex,
                fromLocalFolder = hasLocalFolderSource()
            )
        }
    }

    /** Clears the overlay only when [request] still owns it (a superseded request is a no-op). */
    private fun clearSwitchProgress(request: ReaderRequestCoordinator.Request) {
        clearOwnedPdfSwitchProgress(readerCoordinator, request) {
            _pdfSwitchProgress.value = null
        }
    }

    /**
     * Resolves the attachment from the source the user actually configured. A folder-only setup
     * (no OneDrive token/account) must never fall through to a Graph download.
     *
     * [reportLocalCopyMismatch] is set only by the reader's primary open, which turns a
     * [LocalMirrorCopyMismatchException] into the "仍打开" / "改从 OneDrive 重新下载" dialog. The
     * external-reader and in-reader-switch entry points keep their previous behavior: a copy that
     * contradicts Zotero's checksum is ignored and the verified cache or Graph serves the file.
     */
    private suspend fun resolveAttachmentFile(
        attachment: AttachmentEntity,
        entry: AttachmentResolutionEntry = AttachmentResolutionEntry.EXTERNAL
    ): Result<File> {
        val localOnly = prefetchLocalOnly(hasOneDriveSource(), hasLocalFolderSource())
        val resolver: suspend () -> Result<File> = {
            resolveAttachmentForEntry(
                entry = entry,
                files = oneDriveFiles,
                localOnly = localOnly,
                attachment = attachment,
                localOnlyFailure = {
                    LocalMirrorUnavailableException(settings.value.localStorageMirrorPath, deps.strings)
                }
            )
        }
        val kind = when (entry) {
            AttachmentResolutionEntry.PRIMARY_READER_OPEN,
            AttachmentResolutionEntry.IN_READER_SWITCH -> TransferKind.READER_OPEN
            AttachmentResolutionEntry.EXTERNAL -> TransferKind.EXTERNAL_OPEN
        }
        return resolveViaCoordinator(attachment, kind, resolver = resolver)
    }

    /** Local-source failure copy: always points at the folder, never at OneDrive sign-in. */
    private fun showLocalFolderUnavailable(status: LocalMirrorStatus) {
        emitSnackbar(
            message = localFolderUnavailableMessage(status, deps.strings),
            actionLabel = deps.strings[R.string.viewmodel_action_open_settings],
            action = { openSettingsFor(SettingsFocus.ONEDRIVE) }
        )
    }

    /**
     * Switches the reader to [targetAttachment], opening it on [targetPageIndex].
     *
     * The parameter is the *target* page only. The previous attachment's saved page is taken from
     * the live session (`activeAttachment.lastReadPage`, kept current by [onPdfPageChanged]), so
     * annotation jumps can open a sibling PDF at the annotation's exact page without overwriting
     * the page the user was reading with the annotation's page number.
     *
     * The download the switch needs is a file task like any other: when an earlier open already
     * started it, the switch adopts that download instead of starting it over.
     */
    fun switchPdfAttachmentInReader(targetAttachment: AttachmentEntity, targetPageIndex: Int) =
        switchPdfAttachmentInReaderInternal(targetAttachment, targetPageIndex, targetPageIsExplicit = false)
    fun switchPdfAttachmentInReaderToPage(targetAttachment: AttachmentEntity, pageIndex: Int) =
        switchPdfAttachmentInReaderInternal(targetAttachment, pageIndex, targetPageIsExplicit = true)
    private fun switchPdfAttachmentInReaderInternal(
        targetAttachment: AttachmentEntity, targetPageIndex: Int, targetPageIsExplicit: Boolean
    ) {
        if (rejectWhileBusy()) return
        val currentSession = _pdfSession.value ?: return
        if (currentSession.activeAttachment.key == targetAttachment.key) return
        if (readerCoordinator.inFlightFor(targetAttachment.key)?.kind == ReaderRequestCoordinator.Kind.SWITCH) return
        _failedPdfSwitchKeys.value = _failedPdfSwitchKeys.value - targetAttachment.key
        val startedEpoch = libraryEpoch()
        val sourcePageIndex = pdfProgressCoordinator.activePageFor(currentSession)
        val effectiveTargetPage = resolvePdfSwitchTargetPage(targetPageIsExplicit, targetPageIndex,
            pdfProgressCoordinator.knownPageFor(targetAttachment.key, startedEpoch), targetAttachment.lastReadPage)
        val prevAttachment = currentSession.activeAttachment.copy(lastReadPage = sourcePageIndex)
        val pagePlan = planPdfAttachmentSwitch(prevAttachment, effectiveTargetPage)
        pdfTasks.requestSwitch(PdfSwitchIntent(targetAttachment, effectiveTargetPage, currentSession, pagePlan, targetPageIsExplicit))
        pdfProgressCoordinator.onSwitchSourceCaptured(startedEpoch, isClearingAllData.value, currentSession.sessionGeneration,
            prevAttachment.key, sourcePageIndex, prevAttachment.totalPages).roomWrite?.let(pdfProgressWriter::enqueue)
    }

    /**
     * Commits the switched session only if [request] is still current and the reader still shows
     * the same source attachment. Uses the latest session snapshot (so `showSplitNotes` toggled
     * during the download is preserved) and never resurrects a session after the reader closed.
     */
    private suspend fun commitSwitchedPdfSession(
        request: ReaderRequestCoordinator.Request, sourceSession: PdfDocumentSession,
        targetAttachment: AttachmentEntity, file: File, pagePlan: PdfSwitchPagePlan, startedEpoch: Long
    ): PdfSwitchCommitOutcome {
        val attemptGeneration = pdfSessionGenerations.allocate()
        return commitSwitchedSessionAfterVerify(
            readerCoordinator = readerCoordinator, request = request, sourceSession = sourceSession,
            attemptGeneration = attemptGeneration, isStaleEpoch = { isStaleClearEpoch(startedEpoch) },
            currentSessionGeneration = pdfSessionGenerations::current,
            refreshAlternates = { withContext(Dispatchers.IO) {
                libraryDao.updateAttachmentLastOpened(targetAttachment.key, System.currentTimeMillis())
                libraryDao.getAttachmentsForItem(sourceSession.itemKey).filter { it.isPdf() } }.ifEmpty { sourceSession.alternateAttachments } },
            verifyOpen = { pdfOpenVerifier.verify(file) }, readSession = { _pdfSession.value },
            clearProgress = { clearSwitchProgress(request) },
            markReadOnOpen = { withContext(Dispatchers.IO) { readTimestampOwner.markItemReadOnOpen(sourceSession.itemKey) } },
            writeSession = { latestSession, refreshedAlternates ->
                val epoch = libraryEpoch()
                val session = switchedPdfSession(
                    latestSession = latestSession, targetAttachment = targetAttachment, filePath = file.absolutePath,
                    alternateAttachments = pdfProgressCoordinator.withKnownPages(refreshedAlternates, epoch), pagePlan = pagePlan
                ).copy(sessionGeneration = attemptGeneration, openVerified = true)
                pdfProgressCoordinator.onSessionOpened(session, epoch).continueReading?.let(::applyContinueReadingRecord)
                _pdfSession.value = session
            }
        )
    }

    fun cancelPdfAttachmentSwitch() {
        // Invalidate the attempt before cancelling anything: any late return from the download
        // sees a stale token, so it can neither publish the target session nor clear a newer
        // attempt's progress. Stopping the file task is what actually stops the blocking copy;
        // it is the user's explicit cancel, so this download ends here while every other goes on.
        readerCoordinator.currentRequest()
            ?.takeIf { it.kind == ReaderRequestCoordinator.Kind.SWITCH }
            ?.let { pdfTasks.cancel(it.attachmentKey) }
        _pdfSwitchProgress.value = null
    }

    fun onPdfPageChanged(attachmentKey: String, pageIndex: Int, totalPages: Int) {
        if (Looper.myLooper() == Looper.getMainLooper()) {
            onPdfPageChangedOnMain(attachmentKey, pageIndex, totalPages)
        } else {
            viewModelScope.launch(safeCoroutineHandler) { onPdfPageChangedOnMain(attachmentKey, pageIndex, totalPages) }
        }
    }
    private fun onPdfPageChangedOnMain(attachmentKey: String, pageIndex: Int, totalPages: Int) {
        val generation = pdfProgressCoordinator.ownerGenerationFor(attachmentKey) ?: return
        onPdfPageChangedFromSessionOnMain(generation, attachmentKey, pageIndex, totalPages)
    }
    fun onPdfPageChangedFromSession(sessionGeneration: Long, attachmentKey: String, pageIndex: Int, totalPages: Int) {
        if (Looper.myLooper() == Looper.getMainLooper()) {
            onPdfPageChangedFromSessionOnMain(sessionGeneration, attachmentKey, pageIndex, totalPages)
        } else {
            viewModelScope.launch(safeCoroutineHandler) {
                onPdfPageChangedFromSessionOnMain(sessionGeneration, attachmentKey, pageIndex, totalPages)
            }
        }
    }
    private fun onPdfPageChangedFromSessionOnMain(sessionGeneration: Long, attachmentKey: String, pageIndex: Int, totalPages: Int) {
        val commit = pdfProgressCoordinator.onPageReported(libraryEpoch(), _pdfSession.value, sessionGeneration,
            attachmentKey, pageIndex, totalPages, isClearingAllData.value)
        if (!commit.accepted) return
        commit.updatedSession?.let { updated -> if (_pdfSession.value?.sessionGeneration == updated.sessionGeneration) _pdfSession.value = updated }
        commit.settlePauseItemKey?.let { readTimestampOwner.onPageSettled(it) }
        commit.continueReading?.let(::applyContinueReadingRecord)
        commit.roomWrite?.let(pdfProgressWriter::enqueue)
    }

    fun togglePdfNightInvert(enabled: Boolean) {
        if (rejectWhileBusy()) return
        prefs.pdfNightInvert = enabled
    }

    fun setPdfPaperTint(tint: PdfPaperTint) {
        if (rejectWhileBusy()) return
        prefs.pdfPaperTint = tint
    }

    fun setPdfKeepScreenOn(enabled: Boolean) {
        if (rejectWhileBusy()) return
        prefs.pdfKeepScreenOn = enabled
    }

    fun setPdfSmartFitEnabled(enabled: Boolean) {
        if (rejectWhileBusy()) return
        prefs.pdfSmartFitEnabled = enabled
    }

    fun togglePdfSplitNotes(enabled: Boolean) {
        val current = _pdfSession.value ?: return
        _pdfSession.value = current.copy(showSplitNotes = enabled)
    }

    fun togglePdfTwoPageSpread(enabled: Boolean) {
        val current = _pdfSession.value ?: return
        pdfTwoPageSpreadByItem[current.itemKey] = enabled
        _pdfSession.value = current.copy(showTwoPageSpread = enabled)
    }

    fun closePdfReader() {
        val closingSession = _pdfSession.value
        val closingItemKey = closingSession?.itemKey
        if (closingSession != null) {
            val commit = pdfProgressCoordinator.onSessionClosed(libraryEpoch(), closingSession, isClearingAllData.value)
            commit.continueReading?.let(::applyContinueReadingRecord)
            commit.roomWrite?.let(pdfProgressWriter::enqueue)
        }
        pdfTasks.withdrawAll(); _pdfSwitchProgress.value = null; _pdfSession.value = null; _failedPdfSwitchKeys.value = emptySet()
        val verifiedItemKey = closingItemKey?.takeIf { closingSession?.openVerified == true }
        if (verifiedItemKey != null && !isClearingAllData.value) readTimestampOwner.onLeft(verifiedItemKey) else readTimestampOwner.cancel()
    }

    fun openAttachmentExternally(
        context: Context,
        attachment: AttachmentEntity,
        title: String? = null,
        useChooser: Boolean = false
    ) {
        if (rejectWhileBusy()) return
        // Same stale-selection gate as opening in the built-in reader: the attachment card may
        // have been rendered for the previous paper.
        if (!detailActionGateAllows(
                targetKey = attachment.parentItemKey,
                selectedKey = _selectedItemKey.value,
                onRejected = { emitSnackbar(deps.strings[it]) }
            )
        ) {
            return
        }
        if (!isAttachmentReallyOffline(attachment) && !isAnyPdfSourceUsable()) {
            return
        }
        val startedEpoch = libraryEpoch()
        launchClearableWriter(
            name = "pdf-external:${attachment.key}",
            attachmentKey = attachment.key
        ) {
            val result = resolveAttachmentFile(
                attachment,
                entry = AttachmentResolutionEntry.EXTERNAL
            )
            result.onSuccess { file ->
                if (isStaleClearEpoch(startedEpoch)) return@onSuccess
                openFileExternally(context, file, title ?: attachment.filename, useChooser)
                refreshCacheStats()
            }.onFailure { error ->
                if (error !is CancellationException && !isStaleClearEpoch(startedEpoch)) {
                    showAttachmentFailure(prefix = null, error = error)
                }
            }
        }
    }

    fun openFileExternally(
        context: Context,
        file: File,
        title: String? = null,
        useChooser: Boolean = false
    ) {
        if (rejectWhileBusy()) return
        val startedEpoch = libraryEpoch()
        launchClearableWriter(name = "external-preview") {
            // Stage external mirror files inside files/pdf_cache/external_preview/ on Dispatchers.IO
            // so main-thread startActivity never blocks on large PDF file copies.
            val stagedResult = withContext(Dispatchers.IO) {
                runCatching {
                    val opener = deps.externalOpener
                    if (opener is ExternalPdfOpener) {
                        opener.prepareShareableFile(context, file)
                    } else {
                        file
                    }
                }
            }
            // A clear may have wiped pdf_cache while the blocking copy was running; never launch
            // an external viewer for a file the wipe was supposed to remove.
            if (isStaleClearEpoch(startedEpoch)) return@launchClearableWriter
            val shareableFile = stagedResult.getOrElse { error ->
                emitSnackbar(
                    error.message?.takeIf { it.isNotBlank() }
                        ?: deps.strings[R.string.viewmodel_external_pdf_prepare_failed]
                )
                return@launchClearableWriter
            }
            val openResult = if (useChooser) {
                deps.externalOpener.openPdfWithChooser(context, shareableFile, title)
            } else {
                deps.externalOpener.openPdf(context, shareableFile, title)
            }
            openResult.onFailure { error ->
                emitSnackbar(
                    error.message?.takeIf { it.isNotBlank() }
                        ?: deps.strings[R.string.viewmodel_external_pdf_reader_not_found]
                )
            }
            refreshCacheStats()
        }
    }

    fun redownloadAttachment(attachment: AttachmentEntity) {
        if (rejectWhileBusy()) return
        val oneDriveSource = hasOneDriveSource()
        val localSource = hasLocalFolderSource()
        if (!oneDriveSource && !localSource) {
            if (settings.value.localStorageMirrorPath.isNotBlank()) {
                showLocalFolderUnavailable(localFolderStatus.value)
            } else {
                showOneDriveNotReady()
            }
            return
        }
        // "重新下载" is an explicit request for a fresh copy. When OneDrive is configured it must
        // reach the OneDrive copy even if the local folder holds a readable-but-corrupt/incomplete
        // file (a local re-read would just re-open the same broken bytes). A folder-only setup
        // still re-reads the folder and never calls Graph.
        val startedEpoch = libraryEpoch()
        launchClearableWriter(
            name = "pdf-redownload:${attachment.key}",
            attachmentKey = attachment.key
        ) {
            var sourceLabel: String? = null
            val result = resolveViaCoordinator(attachment, TransferKind.REDOWNLOAD, redownload = true) {
                redownloadAttachmentFromConfiguredSources(
                    attachment = attachment,
                    oneDriveSource = oneDriveSource,
                    localSource = localSource,
                    redownloadFromOneDrive = { target ->
                        oneDriveFiles.redownloadAttachment(target)
                    },
                    ensureLocalMirror = { target -> ensureLocalMirrorForRedownload(target) },
                    strings = deps.strings
                ).let { outcome ->
                    sourceLabel = outcome.sourceLabel
                    outcome.result
                }
            }
            val fallbackLabel = if (oneDriveSource) {
                "OneDrive"
            } else {
                deps.strings[R.string.viewmodel_attachment_source_local_folder_mirror]
            }
            val resolvedSourceLabel = sourceLabel ?: fallbackLabel
            result.onSuccess { file ->
                if (isStaleClearEpoch(startedEpoch)) return@onSuccess
                // Re-open the document in the active reader. The returned File is authoritative:
                // a redownload may land under a different name/path, so the session must follow
                // it (keeping the current page) instead of reopening the old path via reloadToken.
                val updated = redownloadedPdfSession(
                    session = _pdfSession.value,
                    attachmentKey = attachment.key,
                    filePath = file.absolutePath
                )
                if (updated != null) {
                    _pdfSession.value = updated
                }
                emitSnackbar(
                    deps.strings.format(
                        R.string.viewmodel_attachment_reloaded,
                        resolvedSourceLabel,
                        attachment.filename.ifBlank { attachment.title }
                    )
                )
                refreshCacheStats()
            }.onFailure { error ->
                if (error !is CancellationException && !isStaleClearEpoch(startedEpoch)) {
                    showAttachmentFailure(
                        prefix = deps.strings.format(R.string.viewmodel_attachment_reload_failed, resolvedSourceLabel),
                        error = error
                    )
                }
            }
        }
    }

    private suspend fun ensureLocalMirrorForRedownload(target: AttachmentEntity): Result<File> {
        val manager = oneDriveFiles as? OneDriveFileManager
        return manager?.ensureLocalMirrorAttachment(target)
            ?: Result.failure(
                LocalMirrorUnavailableException(
                    settings.value.localStorageMirrorPath,
                    deps.strings
                )
            )
    }

    fun removeAttachmentCache(attachment: AttachmentEntity) {
        if (rejectWhileBusy()) return
        val startedEpoch = libraryEpoch()
        launchClearableWriter(
            name = "remove-attachment-cache:${attachment.key}",
            attachmentKey = attachment.key
        ) {
            // Key-level maintenance rejects and cancels this attachment's queued/running transfers
            // and closes the file-service per-key gate before PdfCacheManager deletes anything.
            val coordinator = runtimeWiring.explicitCoordinator
            val token = coordinator?.beginKeyMaintenance(attachment.key)
            try {
                val removed = pdfCache.removeAttachmentCache(attachment.key)
                if (isStaleClearEpoch(startedEpoch)) return@launchClearableWriter
                if (removed) {
                    emitSnackbar(deps.strings[R.string.viewmodel_pdf_cache_removed])
                } else {
                    emitSnackbar(deps.strings[R.string.viewmodel_pdf_cache_absent])
                }
            } finally {
                token?.close()
            }
            if (!isStaleClearEpoch(startedEpoch)) {
                refreshCacheStats()
            }
        }
    }

    /**
     * Stores [attachment] as one side of [item]'s manual original <-> translation pair. The other
     * side, if any, is kept so the user can complete the pair in either order. Choosing the file
     * that is already the other side is rejected with an explanation instead of silently dropping
     * one of the two choices.
     */
    fun assignBilingualPairSide(
        item: ItemEntity,
        attachment: AttachmentEntity,
        side: BilingualPairSide
    ) {
        if (rejectWhileBusy()) return
        if (attachment.isDeleted || !attachment.isPdf() || attachment.parentItemKey != item.key) return
        val startedEpoch = libraryEpoch()
        // A pairing write can repopulate the library after a wipe, so it goes through the same
        // clear-aware registry as every other database writer (clear-all stops and joins it before
        // deleting anything) and re-checks the generation before it stores.
        launchClearableWriter(name = "bilingual-pair:${item.key}") {
            val outcome = withContext(Dispatchers.IO) {
                persistBilingualPairAssignment(
                    itemKey = item.key,
                    attachmentKey = attachment.key,
                    side = side,
                    startedEpoch = startedEpoch,
                    liveAttachments = { libraryDao.getAttachmentsForItem(item.key) },
                    readCurrent = { libraryDao.getBilingualPair(item.key) },
                    isStaleEpoch = ::isStaleClearEpoch,
                    writeIfLive = { pair ->
                        libraryDao.upsertBilingualPairIfAttachmentsLive(pair)
                    }
                )
            }
            if (outcome != null) {
                emitSnackbar(deps.strings[bilingualPairSnackbar(outcome)])
            }
        }
    }

    /** Removes the item's manual pair so the filename-based automatic rule applies again. */
    fun clearBilingualPair(item: ItemEntity) {
        if (rejectWhileBusy()) return
        val startedEpoch = libraryEpoch()
        launchClearableWriter(name = "bilingual-pair-clear:${item.key}") {
            val hadPair = withContext(Dispatchers.IO) {
                clearStoredBilingualPair(
                    startedEpoch = startedEpoch,
                    isStaleEpoch = ::isStaleClearEpoch,
                    readCurrent = { libraryDao.getBilingualPair(item.key) },
                    deleteStored = { libraryDao.deleteBilingualPair(item.key) }
                )
            }
            if (hadPair != null) {
                emitSnackbar(
                    deps.strings[
                        if (hadPair) {
                            R.string.reader_bilingual_pair_cleared_notice
                        } else {
                            R.string.reader_bilingual_pair_none_to_clear
                        }
                    ]
                )
            }
        }
    }

    fun cancelAttachmentDownload(attachmentKey: String) {
        // The one explicit stop. `pdfTasks.cancel` always calls `host.cancelTask`, which schedules
        // the immediate and post-stop refresh through [scheduleOfflineTruthRefresh]; no second
        // refresh here. Other PDFs keep downloading.
        pdfTasks.cancel(attachmentKey)
    }

    // -------------------------------------------------------------------------
    // Manual update check (Settings only; nothing triggers it on its own)
    // -------------------------------------------------------------------------

    private val updateCheckHolder = UpdateCheckStateHolder()
    val updateCheck: StateFlow<UpdateCheckUiState> = updateCheckHolder.updateCheck

    /** The page that lists the releases; safe to open whether or not a check has run. */
    val releasesPageUrl: String
        get() = deps.appUpdates.releasesPageUrl

    /**
     * Runs one check. Its only caller is the "Check for updates" button in Settings (pinned by
     * `AppUpdateContractTest`), so each tap costs at most one request of GitHub's anonymous hourly
     * quota: a second tap while one is running does nothing.
     */
    fun checkForUpdates() {
        if (!updateCheckHolder.tryStart()) return
        viewModelScope.launch(safeCoroutineHandler) {
            try {
                updateCheckHolder.complete(deps.appUpdates.checkForUpdate())
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (unexpected: Exception) {
                // The card must never be left saying "checking": whatever this was, it is a failed check.
                updateCheckHolder.failUnexpected(unexpected.javaClass.simpleName)
            }
        }
    }

    fun openExternalUrl(context: Context, url: String) {
        if (url.isBlank()) return
        when (val plan = resolveExternalUrlOpenPlan(url)) {
            is ExternalUrlOpenPlan.Web ->
                deps.externalOpener.openUrl(context, plan.url).onFailure(::showExternalOpenFailure)
            is ExternalUrlOpenPlan.Email ->
                deps.externalOpener.openEmail(context, plan.mailtoUrl)
                    .onFailure(::showExternalOpenFailure)
            ExternalUrlOpenPlan.Unsupported ->
                emitSnackbar(deps.strings[R.string.reader_external_url_unsupported])
        }
    }

    private fun showExternalOpenFailure(error: Throwable) {
        emitSnackbar(
            error.message?.takeIf { it.isNotBlank() }
                ?: deps.strings[R.string.viewmodel_external_link_failed]
        )
    }

    fun prefetchCollection(collectionKey: String, collectionName: String) {
        if (rejectWhileBusy()) return
        if (!isOneDriveOrMirrorConfigured()) {
            showPrefetchSourceUnavailable()
            return
        }
        val service = pdfCache as? TranslationBatchPrefetchService
        if (service == null) {
            legacyPrefetchCollection(collectionKey, collectionName)
            return
        }
        if (isTranslationBatchRunning()) {
            emitSnackbar(deps.strings[R.string.viewmodel_prefetch_already_running])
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
        val service = pdfCache as? TranslationBatchPrefetchService
        if (service == null) {
            emitSnackbar(deps.strings[R.string.translation_batch_failed_prefix])
            return
        }
        if (isTranslationBatchRunning()) {
            emitSnackbar(deps.strings[R.string.viewmodel_prefetch_already_running])
            return
        }
        dismissBatchConfirm()
        val requestId = ++batchConfirmToken
        val startedEpoch = libraryEpoch()
        val sourceLabel = deps.strings.format(R.string.transfer_batch_label_selected, keys.size.toString())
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
        val requestId = ++batchConfirmToken
        val startedEpoch = libraryEpoch()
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
        viewModelScope.launch(safeCoroutineHandler) {
            try {
                val request = withContext(Dispatchers.IO) { loadRequest() }
                if (isStaleClearEpoch(startedEpoch) || requestId != batchConfirmToken) return@launch
                val planResult = withContext(Dispatchers.IO) {
                    service.planTranslationBatch(request, localOnly)
                }
                if (isStaleClearEpoch(startedEpoch) || requestId != batchConfirmToken) return@launch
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
                            deps.strings.format(
                                R.string.batch_confirm_plan_failed,
                                formatAttachmentError(error)
                            )
                        )
                    }
                )
            } catch (ce: CancellationException) {
                throw ce
            } catch (t: Throwable) {
                if (!isStaleClearEpoch(startedEpoch) && requestId == batchConfirmToken) {
                    batchConfirmRequest = null
                    _batchConfirmState.value = null
                    emitSnackbar(
                        deps.strings.format(
                            R.string.batch_confirm_plan_failed,
                            formatAttachmentError(t)
                        )
                    )
                }
            }
        }
    }

    private suspend fun loadSelectedBatchRequest(keys: List<String>): TranslationBatchRequest {
        val itemsByKey = libraryDao.getItemsByKeysChunked(keys).associateBy { it.key }
        val orderedItems = keys.map { key ->
            itemsByKey[key] ?: ItemEntity(
                key = key,
                itemType = "",
                title = "",
                deleted = true
            )
        }
        val attachmentsByItem = libraryDao
            .getAttachmentsForItemsChunked(keys)
            .groupBy { it.parentItemKey.orEmpty() }
        val pairsByItem = libraryDao
            .getBilingualPairsForItemsChunked(keys)
            .associateBy { it.itemKey }
        val preference = prefs.translationPdfFormatPreference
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
        val collectionKeys = libraryDao.getCollectionTreeKeys(collectionKey)
            .ifEmpty { listOf(collectionKey) }
        val attachmentsByItem = libraryDao
            .getPdfAttachmentsInCollections(collectionKeys)
            .filter { !it.isDeleted && it.isPdf() && !it.parentItemKey.isNullOrBlank() }
            .groupBy { it.parentItemKey.orEmpty() }
        val orderedKeys = attachmentsByItem.keys.toList()
        val itemsByKey = libraryDao.getItemsByKeysChunked(orderedKeys).associateBy { it.key }
        val pairsByItem = libraryDao
            .getBilingualPairsForItemsChunked(orderedKeys)
            .associateBy { it.itemKey }
        val preference = prefs.translationPdfFormatPreference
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
        val service = pdfCache as? TranslationBatchPrefetchService ?: return
        val updatedRequest = request.copy(
            policy = TranslationSelectionPolicy(
                formatPreference = formatPreference,
                scope = scope
            )
        )
        val requestId = ++batchConfirmToken
        batchConfirmDebounceJob?.cancel()
        val startedEpoch = libraryEpoch()
        val localOnly = prefetchLocalOnly(hasOneDriveSource(), hasLocalFolderSource())
        _batchConfirmState.value = current.copy(
            requestId = requestId,
            scope = scope,
            formatPreference = formatPreference,
            updating = true,
            errorMessage = null
        )
        batchConfirmDebounceJob = viewModelScope.launch(safeCoroutineHandler) {
            delay(BATCH_CONFIRM_DEBOUNCE_MS)
            if (isStaleClearEpoch(startedEpoch) || requestId != batchConfirmToken) return@launch
            val planResult = try {
                withContext(Dispatchers.IO) {
                    service.planTranslationBatch(updatedRequest, localOnly)
                }
            } catch (ce: CancellationException) {
                throw ce
            } catch (t: Throwable) {
                Result.failure(t)
            }
            if (isStaleClearEpoch(startedEpoch) || requestId != batchConfirmToken) return@launch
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
                            errorMessage = deps.strings.format(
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
        if (state.requestId != batchConfirmToken) return
        if (!state.canStart) return
        val request = batchConfirmRequest ?: return
        val service = pdfCache as? TranslationBatchPrefetchService ?: return
        if (isTranslationBatchRunning()) {
            emitSnackbar(deps.strings[R.string.viewmodel_prefetch_already_running])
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
            protectedAttachmentKey = _pdfSession.value?.activeAttachment?.key,
            protectedAttachmentKeyProvider = { _pdfSession.value?.activeAttachment?.key },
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
            pointers.listSelection.exit()
        }
        val reservation: ForegroundLeaseReservation? = if (execution.targets.isNotEmpty()) {
            transferCoordinator?.reserveForegroundLease()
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
                    _prefetchState.value = CollectionPrefetchState(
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
                            _prefetchState.value = CollectionPrefetchState(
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
                if (originCollectionKey != null) _prefetchState.value = null
                result.onSuccess { report ->
                    emitSnackbar(translationBatchSummary(sourceLabel, report, deps.strings))
                    refreshCacheStats()
                }.onFailure { error ->
                    if (error !is CancellationException) {
                        showAttachmentFailure(
                            prefix = deps.strings[R.string.translation_batch_failed_prefix],
                            error = error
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
        activePrefetchJob = job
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
            if (activePrefetchJob === job) activePrefetchJob = null
        }
    }

    private fun isTranslationBatchRunning(): Boolean {
        if (activeTranslationBatchJob?.isActive == true) return true
        val queue = runtimeWiring.explicitCoordinator?.queue?.value ?: transferQueueSlot.value
        return queue.items.any { item ->
            (item.kind == TransferKind.TRANSLATION_BATCH ||
                item.kind == TransferKind.COLLECTION_PREFETCH) &&
                (item.state == io.github.lionelsy.zoteroreader.sync.transfer.TransferItemState.QUEUED ||
                    item.state == io.github.lionelsy.zoteroreader.sync.transfer.TransferItemState.RUNNING)
        }
    }

    private fun legacyPrefetchCollection(collectionKey: String, collectionName: String) {
        if (isPrefetchBusy()) {
            emitSnackbar(deps.strings[R.string.viewmodel_prefetch_already_running])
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
                        message = prefetchLimitPromptMessage(collectionName, plan, deps.strings),
                        actionLabel = deps.strings[R.string.viewmodel_prefetch_limit_continue],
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
        activePrefetchJob = job
        job.invokeOnCompletion {
            if (activePrefetchJob === job) activePrefetchJob = null
        }
    }

    private fun isPrefetchBusy(): Boolean =
        _prefetchState.value != null ||
            activePrefetchJob?.isActive == true ||
            activeTranslationBatchJob?.isActive == true

    private fun showPrefetchSourceUnavailable() {
        if (settings.value.localStorageMirrorPath.isNotBlank()) {
            showLocalFolderUnavailable(localFolderStatus.value)
        } else {
            showOneDriveNotReady()
        }
    }

    private suspend fun planPrefetchOrNull(collectionKey: String): PrefetchPlan? {
        val preflight = pdfCache as? PrefetchPreflightService ?: return null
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
            emitSnackbar(deps.strings[R.string.viewmodel_prefetch_already_running])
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
        activePrefetchJob = job
        job.invokeOnCompletion {
            if (activePrefetchJob === job) activePrefetchJob = null
        }
    }

    private suspend fun runPrefetchCollection(
        collectionKey: String,
        collectionName: String,
        startedEpoch: Long,
        maxNewCacheBytes: Long?
    ) {
        val protectedKey = _pdfSession.value?.activeAttachment?.key
        _prefetchState.value = CollectionPrefetchState(
            collectionKey = collectionKey,
            collectionName = collectionName,
            completed = 0,
            total = 0
        )
        val onProgress: (Int, Int) -> Unit = { completed, total ->
            // A cancelled prefetch can still be finishing its current attachment; never
            // let that late callback put the progress card back after the wipe.
            if (!isStaleClearEpoch(startedEpoch)) {
                _prefetchState.value = CollectionPrefetchState(
                    collectionKey = collectionKey,
                    collectionName = collectionName,
                    completed = completed,
                    total = total
                )
            }
        }
        val reportService = pdfCache as? PrefetchReportService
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
            pdfCache.prefetchCollection(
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
        _prefetchState.value = null
        completePrefetchRun(
            collectionName = collectionName,
            result = result,
            isStaleEpoch = { isStaleClearEpoch(startedEpoch) },
            strings = deps.strings,
            emitSnackbar = ::emitSnackbar,
            onSuccess = {
                refreshCacheStats()
            },
            onFailure = { prefix, error ->
                showAttachmentFailure(prefix = prefix, error = error)
            }
        )
    }

    fun cancelCollectionPrefetch() {
        val job = activePrefetchJob
        val collectionBatchId = activeCollectionBatchId
        val coordinator = transferCoordinator
        if (collectionBatchId != null && coordinator != null) {
            coordinator.cancelBatch(collectionBatchId)
        } else if (job != null) {
            // Stop only the operations owned by this prefetch job; a reader open queued behind one
            // of its downloads for the same attachment stays alive.
            (oneDriveFiles as? ScopedDownloadCanceller)?.cancelOperationsOwnedBy(job)
        }
        job?.cancel()
        if (job != null && activePrefetchJob === job) activePrefetchJob = null
        if (collectionBatchId != null) activeCollectionBatchId = null
        _prefetchState.value = null
        refreshCacheStats()
        if (job != null) {
            scheduleOfflineTruthRefreshAfterStops(ownerJob = job, attachmentKey = null)
        }
        emitSnackbar(deps.strings[R.string.viewmodel_prefetch_cancelled])
    }

    fun cancelTransferBatch(batchId: String) {
        transferCoordinator?.cancelBatch(batchId)
    }

    // -------------------------------------------------------------------------
    // Zotero Sync, OneDrive OAuth & Settings Actions
    // -------------------------------------------------------------------------

    fun validateAndSaveZoteroApiKey(rawApiKey: String) {
        if (rejectWhileBusy()) return
        if (syncProgress.value.isRunning) {
            emitSnackbar(deps.strings[R.string.viewmodel_zotero_key_change_blocked_sync])
            return
        }
        val key = rawApiKey.trim()
        if (key.isEmpty()) {
            _zoteroKeyValidation.value =
                ZoteroKeyValidationUiState.Error(deps.strings[R.string.viewmodel_zotero_key_paste_hint])
            return
        }
        val startedEpoch = libraryEpoch()
        launchClearableWriter(name = "zotero-key-validation") {
            // Step 1 only asks Zotero whose Key this is; it writes nothing. The repository persists
            // a Key inside the save call (a clear joins this writer before wiping, so the Key
            // is deleted even if a result is discarded), never during the check. Auto-sync must
            // not start while the account key is being validated/saved.
            val releaseKeyMaintenance = runtimeBeginAuxiliaryMaintenance()
            try {
                keyChange.verifyAndSave(key, startedEpoch)
            } finally {
                releaseKeyMaintenance()
            }
        }
    }

    /**
     * Step 2 of a Key change: stores a Key [ZoteroSyncService.verifyApiKey] accepted.
     *
     * [ZoteroKeyValidationUiState.AwaitingAccountSwitchConfirmation.currentUserId] is the account
     * the user agreed to replace, or null when they have not agreed to anything. The repository
     * honours the consent only while that is still the configured account, so it can only ever
     * apply to the switch the user was shown.
     */
    private fun onZoteroApiKeySaved(info: ZoteroKeyInfo, switchedAccount: Boolean) {
        _zoteroKeyValidation.value = ZoteroKeyValidationUiState.Success(
            userId = info.userId,
            username = info.username,
            canReadLibrary = info.canReadLibrary,
            canReadNotes = info.canReadNotes,
            hasWriteAccess = info.hasWriteAccess,
            readOnlyVerified = info.readOnlyVerified
        )
        refreshCacheStats()
        val statusLabel = if (info.readOnlyVerified) {
            deps.strings[R.string.viewmodel_zotero_key_read_only_verified]
        } else {
            deps.strings[R.string.viewmodel_zotero_key_saved_with_write_access]
        }
        // A switch deleted the previous account's local library, read marks and reading positions
        // (the repository did that before storing the Key): say so instead of a plain "connected",
        // and keep it on screen until dismissed: it is the only report of that clearing.
        if (switchedAccount) {
            snackbarQueue.enqueue(
                UiSnackbar(
                    message = ZoteroAccountSwitchCopy.keySavedAfterSwitch(info, statusLabel, deps.strings),
                    persistent = true,
                    mustRead = true
                )
            )
        } else {
            emitSnackbar(
                deps.strings.format(R.string.viewmodel_zotero_connected, info.username, statusLabel)
            )
        }
    }

    private fun showZoteroKeyError(error: Throwable) {
        val msg = error.message?.takeIf { it.isNotBlank() }
            ?: deps.strings[R.string.viewmodel_zotero_key_validation_failed]
        _zoteroKeyValidation.value = ZoteroKeyValidationUiState.Error(msg)
    }

    /**
     * The user agreed to switch to the Zotero account the pending Key belongs to, after reading what
     * that deletes. The repository stores the Key and clears the previous account's local library;
     * the two waits, the pointer reset and the store all run in
     * [ZoteroKeyChangeController.confirmSwitch]. That call claims the pending question before
     * it waits.
     *
     * The consent names the account the dialog showed as the one being replaced
     * ([ZoteroKeyValidationUiState.AwaitingAccountSwitchConfirmation.currentUserId]). If another
     * account is configured by the time the repository decides, the consent is not spent: nothing
     * is cleared, and nothing is stored unless the Key turns out to belong to the account
     * configured right then. A tap with no pending question does nothing. One the maintenance gate
     * refuses replaces the question with an error, so the Key has to be verified again.
     */
    fun confirmZoteroAccountSwitch() {
        if (_zoteroKeyValidation.value !is ZoteroKeyValidationUiState.AwaitingAccountSwitchConfirmation) {
            return
        }
        if (rejectWhileBusy()) return
        if (syncProgress.value.isRunning) {
            // The library cannot be cleared under a running sync; the confirmation is dropped so a
            // later tap cannot apply it to a library a sync has since rewritten.
            _zoteroKeyValidation.value =
                ZoteroKeyValidationUiState.Error(deps.strings[R.string.viewmodel_zotero_key_switch_blocked_sync])
            return
        }
        launchClearableWriter(name = "zotero-key-save") {
            val coordinator = runtimeWiring.explicitCoordinator
            val gate = runtimeWiring.maintenanceGate
            val lease = if (gate != null) gate.tryAcquireExclusive() else null
            if (gate != null && lease == null) {
                _zoteroKeyValidation.value = ZoteroKeyValidationUiState.Error(
                    deps.strings[R.string.viewmodel_maintenance_in_progress]
                )
                return@launchClearableWriter
            }
            var token: TransferMaintenanceToken? = null
            try {
                keyChange.confirmSwitch(
                    waitForWriters = {
                        // A confirmed account switch begins a new Zotero library generation only once the
                        // maintenance lease is actually held, so a refused switch leaves old callbacks intact.
                        zoteroAccountEpoch.incrementAndGet()
                        val startedEpoch = libraryEpoch()
                        val currentJob = coroutineContext[Job]
                        // Stop ViewModel writers other than this key-save coroutine.
                        clearableWriters.stopAll(except = currentJob) { attachmentKey ->
                            cancelOwnedDownloadOperation(
                                files = oneDriveFiles,
                                attachmentKey = attachmentKey,
                                ownerJob = null
                            )
                        }
                        startedEpoch
                    },
                    stopTransfers = {
                        // The app queue, stopped only once the controller has not stepped aside.
                        if (coordinator != null) {
                            token = coordinator.beginMaintenance(TransferMaintenanceReason.ACCOUNT_SWITCH)
                            if (!coordinator.cancelAllAndAwait()) {
                                SafeCrashRecorder.recordNonFatal(
                                    "account_switch_transfer_timeout",
                                    IllegalStateException("PDF transfers did not become idle")
                                )
                            }
                        }
                    }
                )
            } finally {
                token?.close()
                lease?.close()
            }
        }
    }

    /**
     * The user backed out of an account switch. The new Key was never stored, so dropping the
     * pending state is all it takes: the previous Key, its account and the local data stay as they
     * were. Once the switch is confirmed the question is off screen and nothing here reaches it.
     * It comes back, with its cancel, only while nothing has been cleared: when a wait of the
     * switch fails or is cancelled, or the library generation moved on while it waited, and the
     * form still shows that switch.
     */
    fun cancelZoteroAccountSwitch() {
        if (keyChange.cancelSwitch()) {
            emitSnackbar(deps.strings[R.string.data_zotero_account_switch_key_change_cancelled])
        }
    }

    fun syncLibrary(forceFullSync: Boolean = false) {
        if (rejectWhileBusyForSync()) return
        if (syncProgress.value.isRunning) return
        if (!settings.value.hasZoteroApiKey) {
            emitSnackbar(deps.strings[R.string.viewmodel_zotero_key_missing])
            openSettingsFor(SettingsFocus.ZOTERO_KEY)
            return
        }
        // Capture the pre-run timestamp: `syncState` is a Room flow and may not have re-emitted
        // the completed row by the time the success snackbar is built.
        val hasSyncedBefore = (syncState.value?.lastSyncTimestamp ?: 0L) > 0L
        val deferred = when (
            val started = syncController.start(forceFullSync, SyncTrigger.MANUAL)
        ) {
            is SyncStartResult.Started -> started.job
            SyncStartResult.Maintenance -> {
                emitSnackbar(deps.strings[R.string.viewmodel_maintenance_in_progress])
                return
            }
            SyncStartResult.AlreadyRunning,
            SyncStartResult.AutoFullSyncNotAllowed -> return
        }
        // Record the requested mode only once the controller accepted the run: a blocked or
        // duplicate attempt never becomes the "failed operation" a retry should replay.
        lastRequestedFullSync = forceFullSync
        val startedEpoch = libraryEpoch()
        // Built before the wait (without reading prefs): the record is read only when a failure
        // arrives, and the action captures the mode read at that moment.
        val failureFeedback = SyncFailureFeedback(
            forceFullSync = forceFullSync,
            readPersistedFailureIsFullRefetch = { prefs.lastSyncFailureWasFullRefetch },
            fallbackMessage = { deps.strings[R.string.viewmodel_zotero_sync_failed] },
            retryLabel = { deps.strings[R.string.viewmodel_action_retry] }
        )
        // The sync job itself lives in the application scope. This coroutine only waits for its
        // result to show the in-app snackbar; leaving the Activity cancels the waiter, not the
        // sync (the foreground service keeps the process alive and the repository checkpoints).
        viewModelScope.launch(safeCoroutineHandler) {
            val result = try {
                deferred.await()
            } catch (e: CancellationException) {
                throw e
            } catch (t: Throwable) {
                Result.failure(t)
            }
            handleSyncRunResult(
                result = result,
                isStaleEpoch = { isStaleClearEpoch(startedEpoch) },
                onSuccess = {
                    emitSnackbar(
                        SyncCopy.completionMessage(
                            progress = zoteroSync.syncProgress.value,
                            forceFullSync = forceFullSync,
                            hasSyncedBefore = hasSyncedBefore,
                            strings = deps.strings
                        )
                    )
                    refreshCacheStats()
                },
                failureFeedback = failureFeedback,
                emitFailure = { snackbar ->
                    emitSnackbar(
                        message = snackbar.message,
                        actionLabel = snackbar.actionLabel,
                        action = snackbar.action
                    )
                },
                retry = { replayAsFullRefetch ->
                    syncLibrary(forceFullSync = replayAsFullRefetch)
                }
            )
        }
    }

    /**
     * Stops the running sync from the in-app strip or the notification action. Refused while a
     * clear-all is in progress, because the wipe already cancels and joins the sync itself. Not a
     * write, so this deliberately does not pass through [WriteOperationGate].
     */
    fun cancelSync() {
        if (isClearingAllData.value) return
        syncController.cancel()
    }

    /**
     * Retry the sync operation that failed, preserving its type: a failed full pull re-runs with
     * `forceFullSync = true`, while a failed routine pull stays incremental.
     *
     * Used by the persistent error strip (list pane) and the sidebar footer, so it also has to
     * work for an error that outlived the process: neither the requested mode nor the progress
     * of that run is in memory any more, and the repository's record next to the persisted error
     * is what says which run left it. The failure snackbar captures its own run's mode directly.
     * The decision itself lives in [nextSyncRetryMode] so it can be unit-tested without an
     * Android runtime.
     */
    fun retryFailedSync() {
        if (deferredRuntime && boundPrefs == null) return
        syncLibrary(
            forceFullSync = resolveSyncRetryMode(
                lastRequestedFullSync = lastRequestedFullSync,
                progress = syncProgress.value,
                persistedFailureIsFullRefetch = prefs.lastSyncFailureWasFullRefetch
            )
        )
    }

    /**
     * The user gives up on a "re-fetch everything" that did not complete. Its error stops being
     * shown and later failures are reported as their own. Nothing is rolled back, and
     * "Re-fetch everything" in Settings starts the pull over whenever they want it back.
     *
     * The entry point sits on the list pane's error strip, which is offered only while
     * [fullRefetchPending] is true; the repository decides once more, against what is on record
     * when it gets the turn, and reports whether anything was dropped. The snackbar is shown only
     * then, so a tap that found nothing to drop promises nothing.
     */
    fun abandonFullRefetch() {
        abandonFullRefetchIfAllowed(
            rejectWhileBusy = ::rejectWhileBusy,
            // The strip is not on screen while a sync runs; this also covers a tap that raced one.
            isSyncRunning = { syncProgress.value.isRunning },
            currentEpoch = { libraryEpoch() },
            // A writer like any other: clear-all stops and waits for it before wiping, so no sync
            // state can be written after the wipe.
            launchWriter = { name, block -> launchClearableWriter(name = name) { block() } },
            abandonPendingFullRefetch = { zoteroSync.abandonPendingFullRefetch() },
            isStaleEpoch = ::isStaleClearEpoch,
            strings = deps.strings,
            emitSnackbar = { message -> emitSnackbar(message) }
        )
    }

    fun saveOneDriveConfig(clientId: String, basePath: String, localMirrorPath: String) {
        if (rejectWhileBusy()) return
        launchClearableWriter(name = "onedrive-config-save") {
            if (rejectWhileBusy()) return@launchClearableWriter
            when (val result = applyOneDriveConfigSave(oneDriveAuth, prefs, clientId, basePath, localMirrorPath)) {
                is OneDriveConfigSaveResult.Saved -> {
                    result.plan.folderHandOff?.let { updateLocalMirrorPath(it) }
                    emitSnackbar(deps.strings[result.plan.ownFeedbackRes])
                }
                is OneDriveConfigSaveResult.Failed -> when (result.outcome) {
                    OneDriveClientIdUpdate.NOT_SUPPORTED -> SafeCrashRecorder.recordNonFatal(
                        "onedrive_config_save",
                        UnsupportedOperationException("configured client id updates are not supported")
                    )
                    else -> emitSnackbar(deps.strings[R.string.settings_onedrive_client_id_change_clear_failed])
                }
            }
        }
    }

    /**
     * Applies a user-selected local folder. Entry goes through [LocalMirrorStartupCoordinator]:
     * a pick that arrives while the deferred startup runtime is still binding (the sole block is
     * deferred && !settingsLoaded) is staged with its SAF grant taken synchronously and never
     * rejected as preparing or clearing; clearing / config-backup busy / FAILED still get the
     * existing gate wording. [LocalMirrorUpdateRunner] stays the single probe/persist flow and
     * is shared with replay.
     */
    fun updateLocalMirrorPath(mirrorPathOrTreeUri: String) {
        localMirrorStartup.onPick(mirrorPathOrTreeUri, localMirrorStartupSnapshot())
    }

    private val localMirrorUpdateRunner: LocalMirrorUpdateRunner by lazy(LazyThreadSafetyMode.NONE) {
        LocalMirrorUpdateRunner(
            gate = localFolderProbe,
            currentEpoch = { libraryEpoch() },
            isStaleEpoch = { epoch -> isStaleClearEpoch(epoch) },
            isClearing = { isClearingAllData.value },
            launchWriter = { name, block -> launchClearableWriter(name) { block() } },
            configuredPath = { prefs.localStorageMirrorPath },
            takeSafGrant = ::takeLocalMirrorSafGrant,
            persistPath = { path -> prefs.localStorageMirrorPath = path },
            releasePreviousPath = { path ->
                withContext(Dispatchers.IO) { releasePersistedSafPermission(path) }
            },
            releaseSafGrantNow = { path -> releasePersistedSafPermission(path) },
            releaseSafGrant = { path ->
                withContext(Dispatchers.IO) { releasePersistedSafPermission(path) }
            },
            probeStatus = { path ->
                withContext(Dispatchers.IO) {
                    OneDriveFileManager.checkLocalMirrorStatus(application, path, deps.strings)
                }
            },
            emitSnackbar = { snackbar -> emitLocalMirrorSnackbar(snackbar) },
            refreshStatus = { refreshLocalFolderStatus() },
            strings = deps.strings
        )
    }

    private fun emitLocalMirrorSnackbar(snackbar: LocalMirrorUpdateSnackbar) {
        when (snackbar) {
            is LocalMirrorUpdateSnackbar.Rejected -> {
                // Keep the previous path; never persist a folder we could not verify.
                SafeCrashRecorder.leaveBreadcrumb("saf_grant_rejected")
                emitSnackbar(
                    message = snackbar.message,
                    actionLabel = deps.strings[snackbar.actionLabelRes],
                    action = { openSettingsFor(SettingsFocus.ONEDRIVE) }
                )
            }
            is LocalMirrorUpdateSnackbar.Connected ->
                emitSnackbar(deps.strings[snackbar.messageRes])
            is LocalMirrorUpdateSnackbar.Disabled ->
                emitSnackbar(deps.strings[snackbar.messageRes])
        }
    }

    /**
     * Snapshot for [LocalMirrorStartupCoordinator]. Reads no unbound [prefs]: while the deferred
     * runtime is loading the configured path is the startup-seed value exposed by [settings].
     * The clear-all flags come from the already-started application controller so clearing and
     * an owed note are visible before the deferred owner is bound; a completed startup resume
     * (result present but nothing running or pending) no longer taints a later pick.
     * [startupStateOverride] lets [handleStartupRuntimeFailure] pass FAILED because the binder
     * publishes FAILED only after `onLoaded` returns (StartupRuntimeBinder.kt:65-89).
     */
    private fun localMirrorStartupSnapshot(
        startupStateOverride: StartupRuntimeState? = null
    ): LocalMirrorStartupSnapshot {
        val clearAll = runtimeWiring.clearAllOwnerOrNull
        return LocalMirrorStartupSnapshot(
            deferred = deferredRuntime,
            settingsLoaded = _settingsLoaded.value,
            startupState = startupStateOverride ?: startupRuntimeState.value,
            isClearing = clearAll?.isRunning?.value ?: false,
            configBackupBusy = configBackupBusy.value,
            currentEpoch = libraryEpoch(),
            clearEpoch = clearAllEpoch.get(),
            configuredPath = boundPrefs?.localStorageMirrorPath ?: settings.value.localStorageMirrorPath,
            pendingNoteUnresolved = clearAll?.pendingNoteUnresolved?.value ?: false,
            startupResumePresent = clearAll?.startupResumeResult?.value != null &&
                (clearAll?.isRunning?.value == true || clearAll?.pendingNoteUnresolved?.value == true)
        )
    }

    /** Takes the persistable read grant for a SAF tree and records a non-fatal diagnostic on failure. */
    private fun takeLocalMirrorSafGrant(path: String) {
        runCatching {
            application.contentResolver.takePersistableUriPermission(
                Uri.parse(path),
                Intent.FLAG_GRANT_READ_URI_PERMISSION
            )
        }.onFailure {
            SafeCrashRecorder.recordNonFatal("saf_take_permission", it)
        }
    }

    /**
     * Builds the authorize intent off the main thread and delivers the result on the main thread.
     * Building it reads and rewrites the encrypted credential container (client binding and
     * pending PKCE state), so UI callers must not invoke [buildOneDriveSignInIntent] directly.
     *
     * Registered as a clearable writer so a clear-all cancels and joins it before wiping, and the
     * write gate is checked again after the write: a clear-all or config-backup action that starts
     * while the container is being rewritten must never receive a usable browser intent.
     */
    fun buildOneDriveSignInIntentAsync(clientId: String, onResult: (Result<Intent>) -> Unit) {
        if (!oneDriveSignInIntentInFlight.compareAndSet(false, true)) return
        val startedEpoch = libraryEpoch()
        val job = launchClearableWriter(name = "onedrive-sign-in-intent") {
            val result = withContext(Dispatchers.IO) {
                try {
                    buildOneDriveSignInIntent(clientId, startedEpoch)
                } catch (c: CancellationException) {
                    throw c
                } catch (t: Throwable) {
                    Result.failure(t)
                }
            }
            // Re-check on the main thread after the IO write too: a clear-all or backup action
            // can start between the IO gate check and the callback below.
            onResult(signInIntentBlockedFailure(startedEpoch) ?: result)
        }
        // Also covers a job cancelled before its body ever starts.
        job.invokeOnCompletion { oneDriveSignInIntentInFlight.set(false) }
    }

    /**
     * Reads and rewrites the encrypted credential container; production callers go through
     * [buildOneDriveSignInIntentAsync] so this never runs on the main thread.
     */
    fun buildOneDriveSignInIntent(clientId: String): Result<Intent> =
        buildOneDriveSignInIntent(clientId, libraryEpoch())

    private fun buildOneDriveSignInIntent(
        clientId: String,
        startedEpoch: Long
    ): Result<Intent> {
        // Return the reason instead of also emitting a snackbar: the caller already surfaces
        // `Result.failure` messages, and a double snackbar would be noise.
        signInIntentBlockedFailure(startedEpoch)?.let { return it }
        val trimmed = clientId.trim()
        if (trimmed.isEmpty()) {
            return Result.failure(
                IllegalArgumentException(deps.strings[R.string.viewmodel_onedrive_client_id_required])
            )
        }
        // First sign-in: no `prompt` so the sole signed-in Microsoft account is reused without
        // an extra account picker. Re-authorization keeps `prompt=select_account` so switching
        // accounts is explicit instead of silently reusing the browser's current session.
        val reauthorizing = oneDriveAccount.value.isSignedIn || settings.value.hasOneDriveToken
        val result = if (reauthorizing) {
            oneDriveAuth.buildReauthorizeIntent(trimmed)
        } else {
            oneDriveAuth.buildAuthorizeIntent(trimmed)
        }
        if (result.isFailure) return result
        // The client-id, PKCE and issued-client writes above are made by auth.applyAuthorize and
        // are only useful for a sign-in that may still run: a clear-all or config-backup action
        // that started meanwhile must not get this intent.
        return signInIntentBlockedFailure(startedEpoch) ?: result
    }

    /**
     * Why an authorize intent must not be handed to the browser any more, or null. The write gate
     * covers a clear-all/config-backup action running right now; the epoch catches one that
     * started and ended (or switched the Zotero account) while the container was rewritten.
     */
    private fun signInIntentBlockedFailure(startedEpoch: Long): Result<Intent>? {
        writeBlockReason()?.let { reason ->
            return Result.failure(IllegalStateException(reason))
        }
        if (isStaleClearEpoch(startedEpoch)) {
            return Result.failure(
                IllegalStateException(deps.strings[R.string.viewmodel_clearing_in_progress])
            )
        }
        return null
    }

    fun signOutOneDrive() {
        if (rejectWhileBusy()) return
        clearOneDriveSignInPendingUi()
        val attemptEpoch = nextOneDriveSignInAttemptEpoch()
        viewModelScope.launch(safeCoroutineHandler) {
            writeOneDriveSignInAttemptAt(0L, attemptEpoch)
            enqueueOneDriveSignOutNotice(oneDriveAuth, deps.strings, snackbarQueue)
        }
    }

    /**
     * Portable config backup: Zotero Key, OneDrive app ID + refresh token, reading preferences and
     * — when [includeReadingProgress] is true — the local reading progress, encrypted with a user
     * passphrase. The library and PDF cache stay local; they can be re-synced or re-downloaded.
     * Runs off the main thread because PBKDF2 is intentionally expensive.
     *
     * A failed progress read fails the export instead of writing a backup without the progress the
     * user asked for; the dialog reports that failure and no file is written.
     */
    suspend fun exportConfigBackup(
        passphrase: CharArray,
        includeReadingProgress: Boolean
    ): Result<ByteArray> {
        val gate = runtimeWiring.maintenanceGate
        val lease = gate?.tryAcquireShared()
        val blocked = ConfigExportGate.blockReason(
            isClearing = isClearingAllData.value,
            maintenanceBusy = gate != null && lease == null,
            strings = deps.strings
        )
        if (blocked != null) {
            lease?.close()
            return Result.failure(IllegalStateException(blocked))
        }
        return try {
            val export = ConfigBackupExport(
                capture = { progress ->
                    ConfigBackupManager.capture(prefs, progress = progress)
                },
                encode = { payload ->
                    ConfigBackupManager.encode(payload, passphrase, deps.strings)
                },
                readProgress = {
                    val restore = runtimeReadingProgressRestore()
                    if (restore != null) {
                        restore.exportProgress(
                            items = { libraryDao.getItemsWithReadTimestamps() },
                            attachments = { libraryDao.getAttachmentsWithReadingPosition() },
                            collapsedCollectionKeys = prefs.collapsedCollectionKeys,
                            pinnedCollectionKeys = prefs.pinnedCollectionKeys
                        )
                    } else {
                        ConfigBackupManager.mergeReadingProgress(
                            items = libraryDao.getItemsWithReadTimestamps(),
                            attachments = libraryDao.getAttachmentsWithReadingPosition(),
                            collapsedCollectionKeys = prefs.collapsedCollectionKeys,
                            pinnedCollectionKeys = prefs.pinnedCollectionKeys,
                            pending = null
                        )
                    }
                },
                strings = deps.strings
            )
            export.export(includeReadingProgress)
        } finally {
            lease?.close()
        }
    }

    /**
     * Step 1 of an import: decrypts the backup and works out what applying it would do, compared
     * with the Zotero account configured on this device. Writes nothing, so backing out at the
     * confirmation that follows leaves no trace: no cleared library, no signed-out OneDrive
     * session, no half-written preference.
     *
     * A backup from another Zotero account clears the previous account's local library — including
     * read marks and reading positions, which exist only in those rows — so that case comes back
     * with [ConfigBackupImportPlan.accountSwitchConfirmation] for the user to agree to.
     */
    suspend fun inspectConfigBackup(bytes: ByteArray, passphrase: CharArray): Result<ConfigBackupImportPlan> {
        configImportBlockReason()?.let { return Result.failure(IllegalStateException(it)) }
        return withContext(Dispatchers.Default) {
            runCatching {
                configBackupImportFlow().inspect(bytes, passphrase)
            }
        }
    }

    /** The ViewModel's listener/effect wiring for an import, bound to this instance's state. */
    private fun configBackupImportFlow(): ConfigBackupImportFlow = ConfigBackupImportFlow(
        currentUserId = { prefs.zoteroUserId },
        currentUsername = { prefs.zoteroUsername },
        prefs = this.prefs,
        oneDriveAuth = this.oneDriveAuth,
        readingProgressRestore = runtimeReadingProgressRestore() ?: isolatedReadingProgressRestore,
        onGroupsApplied = { collapsed, pinned ->
            // The preferences are already written; the sidebar must show the union without
            // waiting for the next process start.
            _collapsedCollectionKeys.value = collapsed
            _pinnedCollectionKeys.value = pinned
        },
        signOutOneDrive = {
            endOneDriveSignInPendingNow()
            oneDriveAuth.signOut()
        },
        clearPreviousAccountData = { val report = dropPreviousAccountLocalData(); if (!report.isComplete) throw ConfigBackupException(importCleanupIncompleteMessage(report, deps.strings)) },
        strings = deps.strings
    )

    /**
     * Step 2 of an import: applies a plan from [inspectConfigBackup]. [confirmedAccountSwitch] must
     * be true only after the user agreed to [ConfigBackupImportPlan.accountSwitchConfirmation]; the
     * account comparison is made again here, against the account configured right now, and the
     * consent only counts while the plan still describes that account. Anything else is refused
     * before anything is cleared or written.
     */
    suspend fun applyConfigBackup(
        plan: ConfigBackupImportPlan,
        confirmedAccountSwitch: Boolean
    ): Result<String> {
        configImportBlockReason()?.let { return Result.failure(IllegalStateException(it)) }
        val switchingAccount = plan.switchesZoteroAccount
        val coordinator = runtimeWiring.explicitCoordinator
        val gate = runtimeWiring.maintenanceGate
        val lease = if (gate != null) gate.tryAcquireExclusive() else null
        if (gate != null && lease == null) {
            return Result.failure(IllegalStateException(deps.strings[R.string.viewmodel_maintenance_in_progress]))
        }
        if (switchingAccount) zoteroAccountEpoch.incrementAndGet()
        val startedEpoch = libraryEpoch()
        // Clearing the previous account's library and deleting its PDFs can take a while; a
        // clear-all started meanwhile must either wait for this write or prevent it. Registering
        // the caller's job makes `clearAllCredentials` cancel-and-join the import before it wipes,
        // instead of letting the import write credentials back afterwards.
        val callerJob = coroutineContext[Job]
        if (callerJob != null) clearableWriters.track("config-backup-import", callerJob)
        var token: TransferMaintenanceToken? = null
        try {
            if (coordinator != null) {
                // No withSyncLock/syncMutex is held here: the maintenance lease is acquired first
                // so lock order stays MaintenanceGate -> writers -> sync lock. Every import can
                // restore OneDrive credentials and cache limits, so even a non-switch import stops
                // and excludes concurrent sync/PDF transfers for its whole window.
                token = coordinator.beginMaintenance(
                    if (switchingAccount) TransferMaintenanceReason.ACCOUNT_SWITCH
                    else TransferMaintenanceReason.CONFIG_BACKUP
                )
                if (!coordinator.cancelAllAndAwait()) {
                    SafeCrashRecorder.recordNonFatal(
                        "config_import_transfer_timeout",
                        IllegalStateException("PDF transfers did not become idle")
                    )
                }
            }
            val result = withContext(Dispatchers.Default) {
                runCatching {
                    val outcome = configBackupImportFlow().apply(plan, confirmedAccountSwitch)
                    if (isStaleClearEpoch(startedEpoch)) error(deps.strings[R.string.viewmodel_clearing_in_progress])
                    val report = when (outcome) {
                        // Shown when the apply step finds an account switch nobody agreed to: the
                        // device's Zotero account is not the one the plan (and any confirmation the
                        // user gave for it) described. The normal UI never gets here (it asks
                        // first, and refuses to start under a pending Key confirmation); it guards
                        // an account that changed between the two steps.
                        ConfigBackupImportOutcome.NeedsAccountSwitchConfirmation ->
                            error(deps.strings[R.string.viewmodel_config_import_account_mismatch])
                        is ConfigBackupImportOutcome.Applied -> outcome.report
                    }
                    _zoteroKeyValidation.value = ZoteroKeyValidationUiState.Idle
                    if (report.restoredOneDrive) {
                        _oneDriveAuthBrowserLabel.value = null
                    }
                    if (report.restoredCacheLimit) {
                        pdfCache.evictIfNeeded()
                    }
                    // The cache was either wiped (account switch) or re-limited: do not leave the
                    // previous numbers on screen.
                    refreshCacheStats()
                    report.summary(deps.strings)
                }
            }
            if (result.isSuccess) {
                withContext(Dispatchers.Main.immediate) {
                    pdfProgressCoordinator.onExternalProgressRestored()
                    pdfProgressWriter.reset()
                }
            }
            return result
        } finally {
            token?.close()
            lease?.close()
            if (callerJob != null) clearableWriters.untrack(callerJob)
        }
    }

    /** Why an import cannot start right now, or null. Both steps ask, so a confirmation is never requested for an import that is then refused. */
    private fun configImportBlockReason(): String? = ConfigImportGate.blockReason(
        isClearing = isClearingAllData.value,
        syncRunning = syncProgress.value.isRunning,
        keyValidation = _zoteroKeyValidation.value,
        oneDriveSignInPending = _oneDriveSignInPending.value,
        strings = deps.strings,
        // A sign-in whose authorize intent is being built off the main thread is still pending:
        // it is rewriting the client id and PKCE state and will hand the browser intent to the UI.
        oneDriveSignInBuilding = oneDriveSignInIntentInFlight.get(),
        // Credential writes must be able to reach disk; pure-preference backups are refused too
        // for one uniform, pre-decrypt entry decision.
        credentialsPersistable = { prefs.canPersistCredentials },
        clearAllNoteUnresolved = clearAllNoteUnresolved.value
    )

    /**
     * Drops the previous account's local library, its sync watermark and its downloaded PDFs before
     * a backup from another Zotero account is applied. Runs only after the user confirmed the
     * switch, and mirrors what the repository does when a foreign Key is saved.
     */
    private suspend fun dropPreviousAccountLocalData(): AccountSwitchCleanupReport {
        // Hold the sync repository's mutex for the whole wipe: a sync already in flight finishes
        // first, so its watermark and rows cannot land after the clear, and no sync can start from
        // this ViewModel while the config-backup action is busy.
        return zoteroSync.withSyncLock {
            // The user has agreed to the wipe: drop every pointer into the old library before its rows
            // go, on the main dispatcher the reader coordinator is documented for, so no frame shows a
            // selection whose item is gone and no late reader request republishes a deleted file.
            dropPreviousAccountLocalDataForImport(
                mainDispatcher = Dispatchers.Main.immediate,
                resetSelectionAndReaderSession = ::resetSelectionAndReaderSession,
                clearLibraryRows = { libraryDao.clearAllLibraryData() },
                // Staged imported progress describes rows of the library that just went; the account
                // check before every use is the real guard, this only keeps the file from lingering.
                discardStagedProgress = { (runtimeReadingProgressRestore() ?: isolatedReadingProgressRestore).discardPending() },
                clearParseFailureCounts = {
                    prefs.parseFailureCounts = emptyMap()
                    prefs.parseFailureAppliedThroughVersion = 0L
                },
                // The sync state row is gone, and with it the error this record described.
                clearPendingFullRefetch = { prefs.lastSyncFailureWasFullRefetch = false },
                clearPdfCache = { pdfCache.clearAllCacheWithReport() }
            )
        }
    }

    /**
     * Drops every pointer into the current library: the selected item, the reader session, the
     * open note, the collection prefetch and the shared list filters (navigation filter, search
     * term and sidebar tag filter go back to All Items and empty strings; `resetGeneration`
     * advances so in-flight selection write-backs are dropped). For an account switch, which
     * has no clear-all generation of its own, this is the equivalent of the pointer resets in [clearAllCredentials]
     * plus the in-flight teardown of [closePdfReader]: `readerCoordinator.reset()` is what keeps an
     * open or switch that is still running from publishing a session for a file that is about to be
     * deleted.
     *
     * The prefetch is cancelled instead of being left to end by itself: it keeps downloading files
     * for rows that are about to be deleted, and its progress card and summary would describe a
     * collection of the account the user has just left.
     *
     * Main dispatcher only (the coordinator and the job maps are not thread-safe).
     */
    private fun resetSelectionAndReaderSession() {
        noteOpenSession.reset()
        snackbarQueue.removeTopic(PREFETCH_LIMIT_PROMPT_TOPIC)
        dismissBatchConfirm()
        pointers.resetSelectionAndReaderSession()
        pdfProgressCoordinator.reset(); pdfProgressWriter.reset()
        clearContinueReadingForLibraryReset()
    }

    /** Same shared-pointer drop for "clear all data"; the list filters go back to defaults too. */
    private fun resetLibraryPointersForClearAll() {
        noteOpenSession.reset()
        snackbarQueue.removeTopic(PREFETCH_LIMIT_PROMPT_TOPIC)
        dismissBatchConfirm()
        pointers.resetForClearAll()
        pdfProgressCoordinator.reset(); pdfProgressWriter.reset()
        clearContinueReadingForLibraryReset()
    }

    fun setShowAutoTags(enabled: Boolean) {
        if (rejectWhileBusy()) return
        applyShowAutoTagsPreference(
            previous = prefs.showAutoTags,
            requested = enabled,
            writePreference = { prefs.showAutoTags = it },
            onScopeChanged = {
                pointers.listSelection.clear()
                dismissBatchConfirm()
            }
        )
    }

    /** Optional A-tier silent incremental sync switch; default off. */
    fun setAutoSyncEnabled(enabled: Boolean) {
        if (rejectWhileBusy()) return
        prefs.autoSyncEnabled = enabled
    }

    fun cancelAllTransfers() {
        transferCoordinator?.cancelAll(TransferCancelReason.USER)
    }

    fun cancelTransferItem(transferId: String) {
        transferCoordinator?.cancelItem(transferId, TransferCancelReason.USER)
    }

    fun retryTransferItem(transferId: String) {
        transferCoordinator?.retryItem(transferId)
    }

    fun clearFinishedTransfers() {
        transferCoordinator?.clearFinished()
    }

    fun consumeTransferNotice(id: Long): Boolean =
        runtimeWiring.explicitCoordinator?.consumeNotice(id) ?: false

    fun setThemeMode(mode: ThemeMode) {
        prefs.themeMode = mode
    }

    fun setTranslationPdfFormatPreference(preference: io.github.lionelsy.zoteroreader.domain.translation.TranslationFormatPreference) {
        if (rejectWhileBusy()) return
        prefs.translationPdfFormatPreference = preference
    }

    fun setCacheLimitBytes(limitBytes: Long) {
        if (rejectWhileBusy()) return
        viewModelScope.launch(safeCoroutineHandler) {
            prefs.cacheLimitBytes = limitBytes
            val evicted = pdfCache.evictIfNeeded()
            refreshCacheStats()
            if (evicted > 0) {
                emitSnackbar(
                    deps.strings.plural(
                        R.plurals.viewmodel_cache_limit_updated,
                        evicted,
                        evicted
                    )
                )
            }
        }
    }

    fun clearAllPdfCache() {
        if (rejectWhileBusy()) return
        viewModelScope.launch(safeCoroutineHandler) {
            val coordinator = runtimeWiring.explicitCoordinator
            val gate = runtimeWiring.maintenanceGate
            val lease = if (gate != null) gate.tryAcquireExclusive() else null
            if (gate != null && lease == null) {
                emitSnackbar(deps.strings[R.string.viewmodel_maintenance_in_progress])
                return@launch
            }
            var token: TransferMaintenanceToken? = null
            try {
                if (coordinator != null) {
                    token = coordinator.beginMaintenance(TransferMaintenanceReason.CLEAR_PDF_CACHE)
                    if (!coordinator.cancelAllAndAwait()) {
                        SafeCrashRecorder.recordNonFatal(
                            "clear_pdf_cache_transfer_timeout",
                            IllegalStateException("PDF transfers did not become idle")
                        )
                    }
                }
                val report = pdfCache.clearAllCacheWithReport()
                refreshCacheStats()
                if (report.isComplete) {
                    emitSnackbar(
                        deps.strings.plural(R.plurals.viewmodel_pdf_cache_cleared, report.deletedFileCount, report.deletedFileCount)
                    )
                } else {
                    emitSnackbar(deps.strings[R.string.viewmodel_pdf_cache_clear_failed])
                }
            } finally {
                token?.close()
                lease?.close()
            }
        }
    }

    /**
     * "Clear all data": drops this ViewModel's own pointers and hands the wipe to the
     * application-scoped owner.
     *
     * The wipe does not run here. It runs in the application scope
     * (`ZoteroOdApplication.clearAllData`), so it survives this ViewModel, and a note on disk has
     * the next launch finish it if the process dies first; `ClearAllDataController` owns both and
     * `runClearAllWipe` owns the order of the steps. What stays here is what only this ViewModel
     * knows: which coroutines of its own have to stop before anything is wiped, and the state it
     * shows. The result, of a wipe this ViewModel started and of one it did not, is reported in
     * [reportClearAllOutcome].
     *
     * The owner is asked first, and nothing is touched until it has answered. A start that is
     * refused (the note that lets the next launch finish an interrupted wipe could not be
     * written) must leave the user exactly where they were, reader open and sign-in still in
     * flight, and only say why. That order is safe because the wipe cannot reach anything that
     * persists before this function returns: on the main dispatcher it runs inline only up to its
     * first real wait (it joins this ViewModel's writers, the sync and the sign-in callbacks, and
     * the first step that touches storage is dispatched to IO behind them). Everything reset
     * below is therefore reset while the wipe is still waiting, and a writer that finishes later
     * finds the generation already bumped.
     */
    fun clearAllCredentials() {
        if (rejectWhileBusy()) return
        // An import/export is writing credentials and configuration; let it finish before a wipe
        // can start. A wipe already in progress keeps the handoff's own silent return below.
        if (configBackupBusy.value) {
            emitSnackbar(deps.strings[R.string.viewmodel_config_backup_in_progress])
            return
        }
        // The handoff resets every library pointer through LibraryUiPointers.resetForClearAll(),
        // which calls lastReadAtWrites.cancel() so no pending pause write races the wipe.
        clearAllHandoff.clearAllCredentials()
    }

    /** Turns the outcome of a wipe into what the user sees. One place for every wipe, whether this
     * ViewModel started it, another one did, or an earlier process did and this one finished it.
     *
     * A wipe that was aborted touched nothing and a failed step is named, so neither is ever shown
     * as a success: the user may be left with a credential-free but non-empty library, or with
     * credentials still on disk.
     */
    private fun reportClearAllOutcome(outcome: ClearAllWipeOutcome) {
        val notice = clearAllOutcomeNotice(outcome, deps.strings)
        if (notice.refreshStats) refreshCacheStats()
        enqueueClearAllNotice(notice)
    }

    /**
     * Shows [notice]. Any older note-remains warning is withdrawn first, so a stale "the next launch
     * wipes again" line can neither outlive a successful retry nor stand in front of its result.
     */
    private fun enqueueClearAllNotice(notice: ClearAllOutcomeNotice) {
        snackbarQueue.removeTopic(CLEAR_ALL_NOTE_REMAINS_TOPIC)
        snackbarQueue.enqueue(
            UiSnackbar(
                message = notice.message,
                persistent = notice.persistent,
                mustRead = notice.mustRead,
                topic = notice.topic
            )
        )
    }

    /**
     * Reports each wipe once, when it ends.
     *
     * The owner keeps the outcome of a wipe that ended with nobody watching. That is the one
     * resumed at start-up (it can be over before the first screen exists) and one that outlived
     * the ViewModel that started it; both are picked up here, and handed out only once.
     */
    private fun observeClearAllWipe() {
        viewModelScope.launch(safeCoroutineHandler) {
            // The queue keeps what is reported before the UI observes it, so there is nothing to wait for.
            val outcome = clearAllHandoff.takeUnreportedOutcome()
            if (outcome != null) {
                reportClearAllOutcome(outcome)
            } else if (clearAllHandoff.startupResumeRefused && clearAllHandoff.pendingNoteUnresolved.value) {
                // The start-up resume was refused and produced no outcome: without this persistent
                // warning the user would never learn the next launch wipes again.
                enqueueClearAllNotice(clearAllUnsettledNoteNotice(deps.strings))
            }
            var wasRunning = clearAllHandoff.isClearingAllData.value
            var wasNoteUnresolved = clearAllHandoff.pendingNoteUnresolved.value
            maybeFinishStartup()
            launch {
                clearAllHandoff.isClearingAllData.collect { running ->
                    if (wasRunning && !running) {
                        clearAllHandoff.takeUnreportedOutcome()?.let(::reportClearAllOutcome)
                    }
                    wasRunning = running
                    maybeFinishStartup()
                }
            }
            launch {
                clearAllHandoff.pendingNoteUnresolved.collect { unresolved ->
                    if (wasNoteUnresolved && !unresolved) {
                        snackbarQueue.removeTopic(CLEAR_ALL_NOTE_REMAINS_TOPIC)
                    }
                    wasNoteUnresolved = unresolved
                }
            }
        }
    }

    private fun releasePersistedSafPermission(uriString: String) {
        val resolver = runCatching { application.contentResolver }.getOrNull() ?: return
        releasePersistedSafGrant(resolver, uriString)
    }

    /**
     * Entry-point gate for every action that can start a writer: a clear-all, an owed wipe note
     * (only when [blockOnUnresolvedClearNote] asks; config imports ask via [configImportBlockReason]),
     * a running config-backup action, or a start-up runtime that failed or is still loading.
     */
    private fun writeBlockReason(blockOnUnresolvedClearNote: Boolean = false): String? =
        StartupGatePolicy.writeBlockReason(
            deferred = deferredRuntime,
            settingsLoaded = settingsLoaded.value,
            state = startupRuntimeState.value,
            isClearing = isClearingAllData.value,
            configBackupBusy = configBackupBusy.value,
            strings = deps.strings,
            clearAllNoteUnresolved = blockOnUnresolvedClearNote && clearAllNoteUnresolved.value
        )

    private fun rejectWhileBusy(): Boolean {
        val reason = writeBlockReason() ?: return false
        emitSnackbar(reason)
        return true
    }

    /** Same gate for starting a library sync, also refused while a wipe note is owed. */
    private fun rejectWhileBusyForSync(): Boolean {
        val reason = writeBlockReason(blockOnUnresolvedClearNote = true) ?: return false
        emitSnackbar(reason)
        return true
    }

    /**
     * Registers a ViewModel writer with [clearableWriters] and removes it on completion. The
     * registration happens right after `launch`, on the main thread, before any suspension can
     * expose the job to a clear-all running on the same dispatcher.
     */
    private fun launchClearableWriter(
        name: String,
        attachmentKey: String? = null,
        block: suspend () -> Unit
    ): Job {
        val job = viewModelScope.launch(safeCoroutineHandler) { block() }
        clearableWriters.track(name, job, attachmentKey)
        job.invokeOnCompletion { clearableWriters.untrack(job) }
        return job
    }

    /** True when the clear generation changed after [startedEpoch] was captured. */
    private fun isStaleClearEpoch(startedEpoch: Long): Boolean =
        isStaleClearResult(resultEpoch = startedEpoch, currentEpoch = libraryEpoch())

    /** Refreshes cache statistics and offline truth in one generation of [cacheRefreshCoordinator]:
     * one stats traversal + one single-pass offline scan, replacing every paired call. */
    fun refreshCacheStats() {
        if (deferredRuntime && !_runtimeReady.value) return
        cacheRefreshCoordinator.request(includeStats = true)
    }

    /**
     * Probes the persisted local folder on IO. `checkLocalMirrorStatus` touches
     * `ContentResolver.persistedUriPermissions` and the filesystem, so it must never run during
     * composition or on the main thread.
     */
    private fun refreshLocalFolderStatus() {
        val path = settings.value.localStorageMirrorPath
        val probeId = localFolderProbe.begin()
        if (path.isBlank()) {
            _localFolderStatus.value = LocalMirrorStatus.Disabled
            return
        }
        _localFolderStatus.value = LocalMirrorStatus.Checking
        viewModelScope.launch(safeCoroutineHandler) {
            val status = withContext(Dispatchers.IO) {
                OneDriveFileManager.checkLocalMirrorStatus(application, path, deps.strings)
            }
            // A newer probe (folder changed again) wins; an older result must not overwrite it.
            if (localFolderProbe.current() == probeId) {
                _localFolderStatus.value = status
            }
        }
    }

    /** Offline-only refresh (no stats scan) for the three startup/mirror-path points; shares
     * [cacheRefreshCoordinator]'s generation with stats refreshes so a newer request always wins. */
    private fun refreshOfflineTruth() {
        if (deferredRuntime && !_runtimeReady.value) return
        cacheRefreshCoordinator.request(includeStats = false)
    }

    fun emitSnackbar(message: String) {
        snackbarQueue.enqueue(UiSnackbar(message))
    }

    /**
     * First-run guidance that stays actionable: the message names the missing prerequisite and
     * carries a "去设置" action that lands on the exact Settings card which fixes it. The guide
     * itself stays where it is, so the user can dismiss the hint and pick another path instead of
     * being silently navigated away from the first screen.
     */
    fun emitSetupHint(message: String, focus: SettingsFocus) {
        emitSnackbar(
            message = message,
            actionLabel = deps.strings[R.string.viewmodel_action_open_settings_hint],
            action = { openSettingsFor(focus) }
        )
    }

    private fun emitSnackbar(message: String, actionLabel: String, action: () -> Unit) {
        snackbarQueue.enqueue(
            UiSnackbar(message = message, actionLabel = actionLabel, action = action)
        )
    }

    // -------------------------------------------------------------------------
    // Internal Query & Sorting Helpers
    // -------------------------------------------------------------------------

    /**
     * Single write path for `items.lastReadAt` outside the explicit read toggle/open. Runs on IO
     * and is skipped while a clear-all wipe owns the database.
     */
    private suspend fun persistItemLastReadAt(itemKey: String, timestamp: Long) {
        if (isClearingAllData.value) return
        withContext(Dispatchers.IO) {
            if (isClearingAllData.value) return@withContext
            libraryDao.markItemRead(itemKey, isRead = true, lastReadAt = timestamp)
        }
    }

    /**
     * FTS stays one MATCH query on the full query (its tokenizer already requires every word),
     * unless the query needs more tokens than one MATCH may carry: then the single multi-word
     * LIKE statement is the whole search. The shared classification
     * ([LibraryQueryHelpers.classifySearchQuery]) is checked once, before either side runs;
     * over-limit queries run neither FTS nor LIKE.
     */
    private fun searchItemsCombined(
        dao: LibraryDao,
        query: String
    ): Flow<List<ItemListRow>> =
        searchItemsCombinedFlow(
            query = query,
            searchFts = { ftsQuery ->
                dao.searchItemListRowsFts(ftsQuery).perfTraceFirstEmission("vm.search.fts")
            },
            searchLike = { terms ->
                val bound = MultiTermSearchSql.itemLikeSearchSql(terms)
                dao.searchItemListRowsLikeTerms(
                    SimpleSQLiteQuery(bound.sql, bound.args.toTypedArray<Any?>())
                ).perfTraceFirstEmission("vm.search.like")
            },
            onError = { tag, e -> SafeCrashRecorder.recordNonFatal(tag, e) },
            onAuthorHits = { safeQuery, matchedAuthors ->
                _searchAuthorHits.value = SearchAuthorHits(safeQuery, matchedAuthors)
            }
        )

    private fun formatAttachmentError(error: Throwable): String =
        formatAttachmentErrorMessage(error, deps.strings)

    /**
     * Guidance when a PDF source is not usable yet. Wording follows the shared UI vocabulary
     * ("PDF 来源"), and tells the user whether they still have to fill in the Client ID.
     */
    private fun showOneDriveNotReady() {
        val hasClientId = !settings.value.oneDriveClientId.isNullOrBlank()
        // Every attachment entry point (including annotation "定位") used to emit a message that
        // told the user to go to Settings but offered no action. Keep the guidance actionable.
        emitSnackbar(
            message = oneDriveNotReadyMessage(hasClientId, deps.strings),
            actionLabel = deps.strings[R.string.viewmodel_action_open_settings_onedrive],
            action = { openSettingsFor(SettingsFocus.ONEDRIVE) }
        )
    }

    /**
     * Central attachment failure reporting so every entry point gets the same
     * SecretRedactor-sanitized message (OneDriveAuthException keeps its "去「设置」" guidance).
     *
     * Whether the snackbar offers "去设置" is [attachmentFailureNeedsOneDriveSettings]: the type of
     * the failure decides, in either language. A local-folder failure offers the folder picker
     * instead, whatever its text says.
     */
    private fun showAttachmentFailure(prefix: String?, error: Throwable) {
        val snackbar = attachmentFailureSnackbar(
            prefix = prefix,
            detail = formatAttachmentError(error),
            error = error,
            strings = deps.strings
        )
        when (snackbar.action) {
            // A local-folder problem offers the folder picker, never a generic OneDrive path.
            AttachmentFailureActionType.RESELECT_FOLDER,
            AttachmentFailureActionType.OPEN_SETTINGS -> {
                val labelRes = checkNotNull(snackbar.actionLabelRes) {
                    "Attachment failure action ${snackbar.action} must carry a label"
                }
                emitSnackbar(
                    message = snackbar.message,
                    actionLabel = deps.strings[labelRes],
                    action = { openSettingsFor(SettingsFocus.ONEDRIVE) }
                )
            }
            AttachmentFailureActionType.NONE -> emitSnackbar(snackbar.message)
        }
    }

    internal fun debugMaintenanceExclusiveHeld(): Boolean = runtimeWiring.maintenanceGate?.isExclusiveHeld ?: false
    internal fun debugMaintenanceSharedCount(): Int = runtimeWiring.maintenanceGate?.activeSharedCount ?: 0
    internal fun debugTryAcquireExclusiveLease(): AutoCloseable? = runtimeWiring.maintenanceGate?.tryAcquireExclusive()
    internal fun debugTryAcquireSharedLease(): AutoCloseable? = runtimeWiring.maintenanceGate?.tryAcquireShared()
    internal fun debugTransferActiveCount(): Int = (runtimeWiring.explicitCoordinator?.queue?.value ?: transferQueueSlot.value).activeCount
    internal fun debugTransferMaintenanceEpoch(): Long = (runtimeWiring.explicitCoordinator?.queue?.value ?: transferQueueSlot.value).maintenanceEpoch
    internal fun debugTransferItemStateName(attachmentKey: String): String? {
        val queue = runtimeWiring.explicitCoordinator?.queue?.value ?: transferQueueSlot.value
        val state = queue.items.firstOrNull { it.attachmentKey == attachmentKey }?.state ?: return null
        return when (state) {
            TransferItemState.QUEUED -> "QUEUED"
            TransferItemState.RUNNING -> "RUNNING"
            TransferItemState.SUCCEEDED -> "SUCCEEDED"
            TransferItemState.FAILED -> "FAILED"
            TransferItemState.CANCELLED -> "CANCELLED"
            TransferItemState.SKIPPED -> "SKIPPED"
        }
    }

    class Factory(
        private val application: ZoteroOdApplication
    ) : ViewModelProvider.Factory {
        @Suppress("UNCHECKED_CAST")
        override fun <T : ViewModel> create(modelClass: Class<T>): T {
            require(modelClass.isAssignableFrom(MainViewModel::class.java)) {
                "Unsupported ViewModel class: ${modelClass.name}"
            }
            return MainViewModel(
                deps = application,
                application = application,
                startupSeed = application.startupUiSeed,
                deferredRuntime = true
            ) as T
        }
    }

    companion object {
        private const val MAX_COLLECTION_TREE_DEPTH = 32
        private const val ONE_DRIVE_SIGN_IN_POLL_INTERVAL_MS = 5_000L
        const val UNLIMITED_CACHE_BYTES: Long = UNLIMITED_CACHE_LIMIT_BYTES // 1 TB sentinel

        @JvmStatic
        internal fun isolatedRuntimeServicesForTests(fileService: OneDriveFileService, scope: CoroutineScope): MainViewModelRuntimeServices {
            val gate = MaintenanceGate()
            val coordinator = PdfTransferCoordinator(scope, { fileService }, gate, ForegroundWorkTracker(), Dispatchers.IO)
            val clearAllData = ClearAllDataController(
                scope,
                object : ClearAllPendingMarker {
                    override val isSet: Boolean = false
                    override fun mark(): Boolean = true
                    override fun clear(): Boolean = true
                },
                wipe = { stopWriters -> stopWriters(); ClearAllWipeOutcome() },
                acquireStartLease = { gate.tryAcquireExclusive()?.let { lease -> { lease.close() } } }
            )
            return MainViewModelRuntimeServices(coordinator, gate, clearAllData)
        }

        /**
         * Guidance shown when a PDF action needs OneDrive but no usable source is configured.
         * Distinguishes "Client ID missing" from "configured but not signed in" so the user knows
         * which Settings field to act on; metadata and notes never depend on this.
         */
        internal fun oneDriveNotReadyMessage(hasClientId: Boolean, strings: AppStrings): String =
            if (hasClientId) {
                strings[R.string.viewmodel_onedrive_not_signed_in]
            } else {
                strings[R.string.viewmodel_onedrive_source_not_configured]
            }

        /**
         * Pure decision used by the persistent retry entry points (list-pane error strip and
         * sidebar footer); the failure snackbar replays what its own run's sentence says.
         *
         * A retry must replay the operation that failed: a failed full pull has to run with
         * `forceFullSync = true`, while a failed routine pull must stay incremental. The evidence,
         * strongest first:
         *
         *  - [persistedFailureIsFullRefetch]: the sync repository's record, kept next to the error
         *    it persists, that this error was left by a "re-fetch everything" that did not
         *    complete. It is the only evidence that survives the process, and it describes the
         *    very error the entry point sits on, so it also settles the case of a later run that
         *    was cancelled before it reported anything, or completed without finishing the pull.
         *  - [lastRequestedFullSync]: the mode this ViewModel last asked for. Null when it
         *    observed no attempt (a recreated ViewModel, or a process restart).
         *  - [failedProgressIsFullSync]: the failed run's own [SyncProgress.isFullSync] report,
         *    still readable from the app-scoped progress by a ViewModel that observed nothing.
         *
         * With no evidence at all the retry is incremental, so it is never broader than the
         * failed request. A failed *first* sync reports isFullSync but is requested
         * incrementally; its retry is still a full pull on the server.
         */
        internal fun nextSyncRetryMode(
            lastRequestedFullSync: Boolean?,
            failedProgressIsFullSync: Boolean,
            persistedFailureIsFullRefetch: Boolean
        ): Boolean = when {
            persistedFailureIsFullRefetch -> true
            lastRequestedFullSync == true -> true
            lastRequestedFullSync == false -> false
            failedProgressIsFullSync -> true
            else -> false
        }

        /**
         * Pure decision behind [fullRefetchPending]: the error on record and the repository's note
         * of which kind of run left it are one fact in two places, and both are needed. Without
         * the note the error is a routine failure's, which a routine sync clears. Without an
         * error there is nothing to be reminded of, whatever an old note says.
         */
        internal fun isFullRefetchPending(
            persistedError: String?,
            persistedFailureIsFullRefetch: Boolean
        ): Boolean = !persistedError.isNullOrBlank() && persistedFailureIsFullRefetch

        /**
         * Pure mapping behind [checkForUpdates]. A version reaches the card in its canonical text
         * (`1.0.2`, `1.0.2-rc.1`), built from the parsed number and never echoed from the response.
         */
        internal fun toUpdateCheckUiState(result: AppUpdateCheckResult): UpdateCheckUiState = when (result) {
            is AppUpdateCheckResult.UpToDate -> UpdateCheckUiState.UpToDate(result.latestVersion.toString())
            is AppUpdateCheckResult.Available ->
                UpdateCheckUiState.Available(result.version.toString(), result.releasePageUrl)
            is AppUpdateCheckResult.Failed -> UpdateCheckUiState.Failed(result.reason, result.detail)
        }

        internal fun buildVisibleCollectionTree(
            entries: List<CollectionWithCount>,
            expandedKeys: Set<String>,
            memberships: List<CollectionItemMembership>
        ): List<CollectionTreeNode> {
            if (entries.isEmpty()) return emptyList()

            // Break any cyclic parent chains (e.g. A <-> B) so every collection remains visible
            // in the sidebar tree rather than becoming orphaned from the root DFS traversal.
            val countByKey = entries.associate { it.collection.key to it.directItemCount }
            val acyclicCollections = LibraryQueryHelpers.breakCollectionParentCycles(
                entries.map { it.collection }
            )
            val sanitizedEntries = acyclicCollections.map { col ->
                CollectionWithCount(
                    collection = col,
                    directItemCount = countByKey[col.key] ?: 0
                )
            }

            val activeKeys = sanitizedEntries.mapTo(HashSet()) { it.collection.key }
            val childrenByParent = HashMap<String?, MutableList<CollectionWithCount>>()

            sanitizedEntries.forEach { entry ->
                val parent = entry.collection.parentKey?.takeIf { it in activeKeys && it != entry.collection.key }
                childrenByParent.getOrPut(parent) { mutableListOf() }.add(entry)
            }
            childrenByParent.values.forEach { list ->
                list.sortBy { it.collection.name.lowercase() }
            }

            val itemKeysByCollection = HashMap<String, MutableSet<String>>()
            memberships.forEach { membership ->
                itemKeysByCollection.getOrPut(membership.collectionKey) { HashSet() }
                    .add(membership.itemKey)
            }

            // A paper filed in both a parent and a child collection appears in both direct counts;
            // the badge counts the union of item keys in the subtree so it is counted once.
            val recursiveKeysCache = HashMap<String, Set<String>>()
            fun recursiveItemKeys(key: String, visiting: MutableSet<String>, depth: Int): Set<String> {
                if (depth > MAX_COLLECTION_TREE_DEPTH) return emptySet()
                recursiveKeysCache[key]?.let { return it }
                if (!visiting.add(key)) return emptySet()
                val keys = HashSet(itemKeysByCollection[key].orEmpty())
                childrenByParent[key].orEmpty().forEach { child ->
                    keys.addAll(recursiveItemKeys(child.collection.key, visiting, depth + 1))
                }
                visiting.remove(key)
                recursiveKeysCache[key] = keys
                return keys
            }

            val result = ArrayList<CollectionTreeNode>(sanitizedEntries.size)
            val visitedInTraversal = HashSet<String>()

            fun dfs(parentKey: String?, depth: Int) {
                if (depth > MAX_COLLECTION_TREE_DEPTH) return
                val children = childrenByParent[parentKey].orEmpty()
                for (child in children) {
                    val key = child.collection.key
                    if (!visitedInTraversal.add(key)) continue
                    val grandChildren = childrenByParent[key].orEmpty()
                    val hasChildren = grandChildren.isNotEmpty()
                    val isExpanded = key in expandedKeys
                    result.add(
                        CollectionTreeNode(
                            collection = child.collection,
                            directItemCount = child.directItemCount,
                            recursiveItemCount = recursiveItemKeys(key, HashSet(), 0).size,
                            depth = depth,
                            hasChildren = hasChildren,
                            isExpanded = isExpanded
                        )
                    )
                    if (hasChildren && isExpanded) {
                        dfs(key, depth + 1)
                    }
                }
            }

            dfs(parentKey = null, depth = 0)
            return result
        }
    }
}
