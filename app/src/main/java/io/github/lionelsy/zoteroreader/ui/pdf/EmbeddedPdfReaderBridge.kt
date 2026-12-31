package io.github.lionelsy.zoteroreader.ui.reader

import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.Dp
import io.github.lionelsy.zoteroreader.data.db.AnnotationEntity
import io.github.lionelsy.zoteroreader.data.db.AttachmentEntity
import io.github.lionelsy.zoteroreader.data.db.BilingualPairEntity
import io.github.lionelsy.zoteroreader.data.db.NoteEntity
import io.github.lionelsy.zoteroreader.data.db.NoteSummaryRow
import io.github.lionelsy.zoteroreader.domain.PdfDocumentSession
import io.github.lionelsy.zoteroreader.domain.PdfReaderUiCallbacks
import io.github.lionelsy.zoteroreader.ui.pdf.PdfViewerScreen
import io.github.lionelsy.zoteroreader.ui.pdf.resolveSessionLandingPage
import io.github.lionelsy.zoteroreader.domain.reading.PdfPaperTint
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
    bilingualPair: BilingualPairEntity? = null,
    /** Chosen paper tint, or null to derive it from [nightInvert] and the app theme. */
    paperTint: PdfPaperTint? = null,
    onPaperTintChange: ((PdfPaperTint) -> Unit)? = null,
    /** Keep the screen on while the reader is open; null falls back to the reader's own switch. */
    keepScreenOn: Boolean? = null,
    onKeepScreenOnChange: ((Boolean) -> Unit)? = null,
    /** Double-tap smart fit; null falls back to the reader's own switch. */
    smartFitEnabled: Boolean? = null,
    onSmartFitEnabledChange: ((Boolean) -> Unit)? = null,
    /** Last light paper remembered for the night toggle; null falls back to the theme default. */
    lastLightPaperTint: PdfPaperTint? = null,
    onTopBarHeightChanged: (Dp) -> Unit = {}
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
        initialPage = resolveSessionLandingPage(session),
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
            callbacks.onPageChangedForSession?.invoke(session.sessionGeneration, session.activeAttachment.key, pageIndex, totalPages)
                ?: callbacks.onPageChanged(session.activeAttachment.key, pageIndex, totalPages)
        },
        onOpenExternal = callbacks.onOpenExternal,
        onRedownload = onRedownload,
        onBack = callbacks.onClose,
        onToggleNightInvert = callbacks.onToggleNightInvert,
        onToggleSplitNotes = callbacks.onToggleSplitNotes,
        onToggleTwoPageSpread = callbacks.onToggleTwoPageSpread,
        sessionGeneration = session.sessionGeneration,
        onSwitchAttachmentToExplicitPage = callbacks.onSwitchAttachmentToExplicitPage,
        onLoadNoteContent = onLoadNoteContent,
        manualBilingualPair = bilingualPair,
        paperTint = paperTint,
        onPaperTintChange = onPaperTintChange,
        keepScreenOn = keepScreenOn,
        onKeepScreenOnChange = onKeepScreenOnChange,
        smartFitEnabled = smartFitEnabled,
        onSmartFitEnabledChange = onSmartFitEnabledChange,
        lastLightPaperTint = lastLightPaperTint,
        onTopBarHeightChanged = onTopBarHeightChanged,
        modifier = modifier
    )
}
