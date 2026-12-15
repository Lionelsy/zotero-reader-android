package io.github.lionelsy.zoteroreader.ui.pdf

import io.github.lionelsy.zoteroreader.data.db.NoteSummaryRow
import io.github.lionelsy.zoteroreader.domain.PdfDocumentSession
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.catch
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.flatMapLatest
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.map

/**
 * Summary-only projection for the PDF split pane: the flow has no body-loading entry point and
 * only asks [observeSummaries] for the active item, retrying from empty on a query failure.
 * Opening a 75-note paper therefore never reads an `htmlContent`/`plainText` body.
 */
@OptIn(ExperimentalCoroutinesApi::class)
internal fun pdfNoteSummariesFlow(
    pdfSession: Flow<PdfDocumentSession?>,
    observeSummaries: (String) -> Flow<List<NoteSummaryRow>>,
    onError: (Throwable) -> Unit
): Flow<List<NoteSummaryRow>> = pdfSession
    .map { it?.itemKey }
    .distinctUntilChanged()
    .flatMapLatest { itemKey ->
        if (itemKey == null) {
            flowOf(emptyList<NoteSummaryRow>())
        } else {
            observeSummaries(itemKey).catch { e ->
                onError(e)
                emit(emptyList<NoteSummaryRow>())
            }
        }
    }
