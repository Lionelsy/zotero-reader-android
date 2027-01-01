package io.github.lionelsy.zoteroreader.ui

import io.github.lionelsy.zoteroreader.R
import io.github.lionelsy.zoteroreader.data.db.AttachmentEntity
import io.github.lionelsy.zoteroreader.data.onedrive.DownloadQuiescer
import io.github.lionelsy.zoteroreader.data.onedrive.ScopedDownloadCanceller
import io.github.lionelsy.zoteroreader.domain.AppStrings
import io.github.lionelsy.zoteroreader.domain.OneDriveFileService
import io.github.lionelsy.zoteroreader.domain.PdfDocumentSession
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Job
import kotlinx.coroutines.withTimeoutOrNull
import java.io.File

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
