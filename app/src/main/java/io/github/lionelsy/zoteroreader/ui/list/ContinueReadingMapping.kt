package io.github.lionelsy.zoteroreader.ui.list

import io.github.lionelsy.zoteroreader.R
import io.github.lionelsy.zoteroreader.data.prefs.ContinueReadingEdition
import io.github.lionelsy.zoteroreader.data.prefs.ContinueReadingSession
import io.github.lionelsy.zoteroreader.data.prefs.StoredContinueReadingDismissal

/** Maps the stored continue-reading record onto what the list card displays. */
internal fun ContinueReadingSession.toUiState(editionLabel: String?): ContinueReadingUiState =
    ContinueReadingUiState(
        itemKey = itemKey,
        title = title,
        attachmentKey = attachmentKey,
        pageIndex = pageIndex,
        totalPages = totalPages,
        lastReadAtEpochMillis = updatedAtEpochMillis,
        editionLabel = editionLabel
    )

internal fun StoredContinueReadingDismissal.toDismissal(): ContinueReadingDismissal =
    ContinueReadingDismissal(itemKey = itemKey, lastReadAtEpochMillis = lastReadAtEpochMillis)

/** String resource of the edition label, or null for the plain original PDF. */
internal fun ContinueReadingEdition.labelRes(): Int? = when (this) {
    ContinueReadingEdition.ORIGINAL -> null
    ContinueReadingEdition.SINGLE_COLUMN -> R.string.reader_continue_reading_edition_single_column
    ContinueReadingEdition.BILINGUAL_DUAL -> R.string.reader_continue_reading_edition_bilingual
}

internal fun ContinueReadingSession.visibleAgainst(
    dismissal: StoredContinueReadingDismissal?,
    editionLabel: String?
): Boolean = ContinueReadingPolicy.isVisible(toUiState(editionLabel), dismissal?.toDismissal())
