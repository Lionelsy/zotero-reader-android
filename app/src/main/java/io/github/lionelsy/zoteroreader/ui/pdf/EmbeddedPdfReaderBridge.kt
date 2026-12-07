package io.github.lionelsy.zoteroreader.ui.reader

import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import io.github.lionelsy.zoteroreader.data.db.AnnotationEntity
import io.github.lionelsy.zoteroreader.data.db.AttachmentEntity
import io.github.lionelsy.zoteroreader.data.db.BilingualPairEntity
import io.github.lionelsy.zoteroreader.data.db.NoteEntity
import io.github.lionelsy.zoteroreader.data.db.NoteSummaryRow
import io.github.lionelsy.zoteroreader.domain.PdfDocumentSession
import io.github.lionelsy.zoteroreader.domain.PdfReaderUiCallbacks
import io.github.lionelsy.zoteroreader.ui.pdf.PdfViewerScreen
import io.github.lionelsy.zoteroreader.ui.pdf.resolvePdfLandingPage
import java.io.File

/**
 * Contract bridge implementing the shared Module C entry point declared in
 * `domain/Contracts.kt` (`io.github.lionelsy.zoteroreader.ui.reader.EmbeddedPdfReaderScreen`),
 * delegating directly to [PdfViewerScreen].
 *
 * [onRedownload] is optional so the signature stays backward compatible; wire it to
 * `MainViewModel.redownloadAttachment` from the host screen so the error state can offer
 * "重新下载" for corrupted / empty / incomplete cached PDFs.
 */
@Composable
fun EmbeddedPdfReaderScreen(
    session: PdfDocumentSession,
    notes: List<NoteSummaryRow>,
    annotations: List<AnnotationEntity>,
    nightInvert: Boolean,
    isExpandedScreen: Boolean,
    callbacks: PdfReaderUiCallbacks,
    modifier: Modifier = Modifier,
    switchingAttachmentKey: String? = null,
    failedSwitchKeys: Set<String> = emptySet(),
    offlineAttachmentKeys: Set<String> = emptySet(),
    onOpenExternalUrl: (String) -> Unit = {},
    onRedownload: ((AttachmentEntity) -> Unit)? = null,
    onLoadNoteContent: suspend (noteKey: String) -> NoteEntity? = { null },
    /** Stored manual original <-> translation pair for this session's item; null = automatic. */
    bilingualPair: BilingualPairEntity? = null
) {
    val pdfFile = remember(session.filePath) { File(session.filePath) }
    val siblingAttachments = remember(session.activeAttachment, session.alternateAttachments) {
        (listOf(session.activeAttachment) + session.alternateAttachments).distinctBy { it.key }
    }

    PdfViewerScreen(
        paperTitle = session.itemTitle,
        siblingPdfAttachments = siblingAttachments,
        currentAttachment = session.activeAttachment,
        pdfFile = pdfFile,
        notes = notes,
        annotations = annotations,
        isExpandedScreen = isExpandedScreen,
        // A session that has not landed yet opens at initialPage (the saved page, or the
        // annotation page it was opened from). After an Activity recreation or an in-reader
        // redownload the session has already been landed on, and the reader resumes the
        // session's latest page instead of jumping back to the open-time page.
        initialPage = resolvePdfLandingPage(
            initialPage = session.initialPage,
            latestSessionPage = session.activeAttachment.lastReadPage,
            resumes = session.hasLanded
        ),
        nightInvert = nightInvert,
        initialShowSplitNotes = session.showSplitNotes,
        initialTwoPageSpread = session.showTwoPageSpread,
        reloadToken = session.reloadToken,
        onSwitchAttachment = { /* forwarded with page index via onSwitchAttachmentWithPage */ },
        onSwitchAttachmentWithPage = { targetAttachment, currentPageIndex ->
            callbacks.onSwitchAttachment(targetAttachment, currentPageIndex)
        },
        switchingAttachmentKey = switchingAttachmentKey,
        failedSwitchKeys = failedSwitchKeys,
        offlineAttachmentKeys = offlineAttachmentKeys,
        onOpenExternalUrl = onOpenExternalUrl,
        onPageChanged = { pageIndex, totalPages ->
            callbacks.onPageChanged(session.activeAttachment.key, pageIndex, totalPages)
        },
        onOpenExternal = callbacks.onOpenExternal,
        onRedownload = onRedownload,
        onBack = callbacks.onClose,
        onToggleNightInvert = callbacks.onToggleNightInvert,
        onToggleSplitNotes = callbacks.onToggleSplitNotes,
        onToggleTwoPageSpread = callbacks.onToggleTwoPageSpread,
        onLoadNoteContent = onLoadNoteContent,
        manualBilingualPair = bilingualPair,
        modifier = modifier
    )
}
