package io.github.lionelsy.zoteroreader.ui

import io.github.lionelsy.zoteroreader.R
import io.github.lionelsy.zoteroreader.data.db.AnnotationEntity
import io.github.lionelsy.zoteroreader.data.db.AttachmentEntity
import io.github.lionelsy.zoteroreader.data.db.ItemCoreDetails
import io.github.lionelsy.zoteroreader.data.db.NoteSummaryRow
import io.github.lionelsy.zoteroreader.ui.pdf.resolveAnnotationAttachment
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.catch
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.emitAll
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flatMapLatest
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.map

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
