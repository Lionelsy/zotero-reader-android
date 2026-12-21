package io.github.lionelsy.zoteroreader.ui.pdf

import io.github.lionelsy.zoteroreader.data.db.AttachmentEntity
import io.github.lionelsy.zoteroreader.data.prefs.ContinueReadingEdition
import org.junit.Assert.assertEquals
import org.junit.Test

/** Which layout edition a PDF attachment records for the continue-reading card. */
class PdfEditionKindTest {

    private fun pdf(
        filename: String = "paper.pdf",
        isBilingualDual: Boolean = false
    ) = AttachmentEntity(
        key = "ATT1",
        parentItemKey = "ITEM1",
        filename = filename,
        contentType = "application/pdf",
        isBilingualDual = isBilingualDual
    )

    @Test
    fun editionKindComesFromTheBilingualFlagOrFilenameMarker() {
        assertEquals(
            ContinueReadingEdition.BILINGUAL_DUAL,
            resolveContinueReadingEdition(pdf(isBilingualDual = true))
        )
        assertEquals(
            ContinueReadingEdition.SINGLE_COLUMN,
            resolveContinueReadingEdition(pdf("paper_zh-CN-mono.pdf"))
        )
        assertEquals(
            ContinueReadingEdition.SINGLE_COLUMN,
            resolveContinueReadingEdition(pdf("paper_mono.pdf"))
        )
        assertEquals(
            ContinueReadingEdition.BILINGUAL_DUAL,
            resolveContinueReadingEdition(pdf("paper_zh-CN-dual.pdf"))
        )
        assertEquals(
            ContinueReadingEdition.BILINGUAL_DUAL,
            resolveContinueReadingEdition(pdf("paper_dual.pdf"))
        )
        assertEquals(
            "the bilingual flag wins over a mono filename marker",
            ContinueReadingEdition.BILINGUAL_DUAL,
            resolveContinueReadingEdition(pdf("paper_zh-CN-mono.pdf", isBilingualDual = true))
        )
    }

    @Test
    fun plainPdfAndUnknownMarkerStayOriginal() {
        assertEquals(ContinueReadingEdition.ORIGINAL, resolveContinueReadingEdition(pdf("paper.pdf")))
        assertEquals(ContinueReadingEdition.ORIGINAL, resolveContinueReadingEdition(pdf("")))
        assertEquals(ContinueReadingEdition.ORIGINAL, resolveContinueReadingEdition(pdf("non-mono.pdf")))
        assertEquals(ContinueReadingEdition.ORIGINAL, resolveContinueReadingEdition(pdf("monograph.pdf")))
    }
}
