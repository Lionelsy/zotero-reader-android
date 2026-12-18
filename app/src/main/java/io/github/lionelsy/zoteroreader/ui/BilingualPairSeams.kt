package io.github.lionelsy.zoteroreader.ui

import io.github.lionelsy.zoteroreader.R
import io.github.lionelsy.zoteroreader.data.db.AnnotationEntity
import io.github.lionelsy.zoteroreader.data.db.AttachmentEntity
import io.github.lionelsy.zoteroreader.data.db.BilingualPairEntity
import io.github.lionelsy.zoteroreader.data.db.NoteSummaryRow
import io.github.lionelsy.zoteroreader.domain.PdfDocumentSession
import io.github.lionelsy.zoteroreader.ui.pdf.BilingualPairAssignOutcome
import io.github.lionelsy.zoteroreader.ui.pdf.BilingualPairSide
import io.github.lionelsy.zoteroreader.ui.pdf.assignBilingualPairSide
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.catch
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.flatMapLatest
import kotlinx.coroutines.flow.flowOf

/**
 * Observes the stored manual pair for the latest non-null item key. The previous row is dropped
 * on a key change, and a failing observation falls back to "no manual pair" after reporting.
 */
@OptIn(ExperimentalCoroutinesApi::class)
internal fun bilingualPairForItemKeys(
    itemKeys: Flow<String?>,
    observe: (String) -> Flow<BilingualPairEntity?>,
    onError: (String, Throwable) -> Unit
): Flow<BilingualPairEntity?> = itemKeys
    .distinctUntilChanged()
    .flatMapLatest { itemKey ->
        if (itemKey == null) {
            flowOf<BilingualPairEntity?>(null)
        } else {
            observe(itemKey).catch { e ->
                onError(itemKey, e)
                emit(null)
            }
        }
    }

/** Reader state for an open session, carrying the same stored pair the detail list reads. */
internal fun openPdfReaderStateFor(
    session: PdfDocumentSession?,
    noteSummaries: List<NoteSummaryRow>,
    annotations: List<AnnotationEntity>,
    switchProgress: PdfSwitchProgress?,
    bilingualPair: BilingualPairEntity?
): OpenPdfReaderState? = session?.let {
    OpenPdfReaderState(
        session = it,
        noteSummaries = noteSummaries,
        annotations = annotations,
        switchingProgress = switchProgress,
        bilingualPair = bilingualPair
    )
}

/**
 * Applies one menu choice to the stored manual pair: the other side survives, a side whose file
 * is no longer a live PDF of the item is dropped, and the row is written only while the clear
 * epoch is still live before and after the transactional liveness check.
 */
internal suspend fun persistBilingualPairAssignment(
    itemKey: String,
    attachmentKey: String,
    side: BilingualPairSide,
    startedEpoch: Long,
    liveAttachments: suspend () -> List<AttachmentEntity>,
    readCurrent: suspend () -> BilingualPairEntity?,
    isStaleEpoch: (Long) -> Boolean,
    writeIfLive: suspend (BilingualPairEntity) -> Boolean
): BilingualPairAssignOutcome? {
    val livePdfKeys = liveAttachments()
        .filter { it.isPdf() && !it.isDeleted }
        .mapTo(HashSet()) { it.key }
    if (attachmentKey !in livePdfKeys) return null
    val current = readCurrent()?.let { stored ->
        stored.copy(
            originalAttachmentKey = stored.originalAttachmentKey?.takeIf { it in livePdfKeys },
            bilingualAttachmentKey = stored.bilingualAttachmentKey?.takeIf { it in livePdfKeys }
        )
    }
    val assignment = assignBilingualPairSide(
        itemKey = itemKey,
        attachmentKey = attachmentKey,
        side = side,
        current = current
    )
    assignment.persist?.let { pair ->
        if (isStaleEpoch(startedEpoch)) return null
        if (!writeIfLive(pair)) return null
        if (isStaleEpoch(startedEpoch)) return null
    }
    return assignment.outcome
}

/** Removes the item's stored pair; returns null when a clear started, else whether one existed. */
internal suspend fun clearStoredBilingualPair(
    startedEpoch: Long,
    isStaleEpoch: (Long) -> Boolean,
    readCurrent: suspend () -> BilingualPairEntity?,
    deleteStored: suspend () -> Unit
): Boolean? {
    if (isStaleEpoch(startedEpoch)) return null
    val existed = readCurrent() != null
    if (existed) deleteStored()
    return existed
}

/** Snackbar resource for one manual-pair assignment outcome. */
internal fun bilingualPairSnackbar(outcome: BilingualPairAssignOutcome): Int = when (outcome) {
    BilingualPairAssignOutcome.PAIRED -> R.string.reader_bilingual_pair_active_notice
    BilingualPairAssignOutcome.ORIGINAL_ONLY -> R.string.reader_bilingual_pair_original_only_hint
    BilingualPairAssignOutcome.BILINGUAL_ONLY -> R.string.reader_bilingual_pair_translation_only_hint
    BilingualPairAssignOutcome.REJECTED_SAME_ATTACHMENT ->
        R.string.reader_bilingual_pair_same_file_rejected
}
