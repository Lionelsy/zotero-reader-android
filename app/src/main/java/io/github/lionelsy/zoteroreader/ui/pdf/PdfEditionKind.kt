package io.github.lionelsy.zoteroreader.ui.pdf

import io.github.lionelsy.zoteroreader.data.db.AttachmentEntity
import io.github.lionelsy.zoteroreader.data.prefs.ContinueReadingEdition
import io.github.lionelsy.zoteroreader.domain.translation.TranslationFormat
import io.github.lionelsy.zoteroreader.domain.translation.TranslationPdfSelector

/** Classifies the PDF layout of an attachment for the stored continue-reading record. */
internal fun resolveContinueReadingEdition(attachment: AttachmentEntity): ContinueReadingEdition {
    if (isBilingualPdf(attachment)) return ContinueReadingEdition.BILINGUAL_DUAL
    return when (TranslationPdfSelector.classifyFilename(attachment.filename).format) {
        TranslationFormat.MONO -> ContinueReadingEdition.SINGLE_COLUMN
        TranslationFormat.DUAL -> ContinueReadingEdition.BILINGUAL_DUAL
        TranslationFormat.UNSPECIFIED -> ContinueReadingEdition.ORIGINAL
    }
}
