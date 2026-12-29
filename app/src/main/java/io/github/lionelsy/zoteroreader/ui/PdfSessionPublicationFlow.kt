package io.github.lionelsy.zoteroreader.ui
import io.github.lionelsy.zoteroreader.data.db.AttachmentEntity
import io.github.lionelsy.zoteroreader.domain.PdfDocumentSession
import kotlinx.coroutines.CancellationException
/** Monotonic generation source shared by open/switch publication (main dispatcher only). */
internal class PdfSessionGenerationSource {
    private var latest: Long = 0L
    fun allocate(): Long = ++latest
    fun current(): Long = latest
}
internal sealed interface PdfOpenPublishOutcome {
    data object Verified : PdfOpenPublishOutcome
    data object Unverified : PdfOpenPublishOutcome
    data object Abandoned : PdfOpenPublishOutcome
}
internal sealed interface PdfSwitchCommitOutcome {
    data object Committed : PdfSwitchCommitOutcome
    data class VerificationFailed(val error: Throwable) : PdfSwitchCommitOutcome
    data object Abandoned : PdfSwitchCommitOutcome
}
/** Frozen order: check1 -> refresh -> refreshAlternates -> check2 -> verifyOpen -> error -> CancellationException rethrow -> check3 -> (verified only) clearProgress -> markFailedKey -> markReadOnOpen -> check4 -> writeSession(true). */
internal suspend fun publishPdfSessionAfterVerify(
    readerCoordinator: ReaderRequestCoordinator, request: ReaderRequestCoordinator.Request,
    isStaleEpoch: () -> Boolean, attemptGeneration: Long, currentSessionGeneration: () -> Long,
    refreshAttachment: suspend () -> AttachmentEntity,
    refreshAlternates: suspend () -> List<AttachmentEntity>,
    verifyOpen: suspend () -> Result<Unit>, clearProgress: () -> Unit,
    markFailedKey: (String) -> Unit, markReadOnOpen: suspend () -> Unit,
    writeSession: (AttachmentEntity, List<AttachmentEntity>, Boolean) -> Unit
): PdfOpenPublishOutcome {
    fun stillOwns(): Boolean =
        !isStaleEpoch() && readerCoordinator.isCurrent(request) &&
            currentSessionGeneration() == attemptGeneration
    if (!stillOwns()) return PdfOpenPublishOutcome.Abandoned
    val freshAttachment = refreshAttachment()
    val refreshedAlternates = refreshAlternates()
    if (!stillOwns()) return PdfOpenPublishOutcome.Abandoned
    val verification = verifyOpen()
    val error = verification.exceptionOrNull()
    if (error is CancellationException) throw error
    if (!stillOwns()) return PdfOpenPublishOutcome.Abandoned
    if (error != null) {
        writeSession(freshAttachment, refreshedAlternates, false)
        return PdfOpenPublishOutcome.Unverified
    }
    clearProgress()
    markFailedKey(freshAttachment.key)
    markReadOnOpen()
    if (!stillOwns()) return PdfOpenPublishOutcome.Abandoned
    writeSession(freshAttachment, refreshedAlternates, true)
    return PdfOpenPublishOutcome.Verified
}
/**
 * Switch counterpart; verification failure keeps the source session and reports the error.
 * Frozen order: liveSource -> refreshAlternates -> liveSource -> verifyOpen -> error ->
 * CancellationException rethrow -> failure branch -> latestSession -> clearProgress ->
 * markReadOnOpen -> confirmedSession = liveSource() -> writeSession(confirmedSession, refreshedAlternates) -> Committed.
 */
internal suspend fun commitSwitchedSessionAfterVerify(
    readerCoordinator: ReaderRequestCoordinator, request: ReaderRequestCoordinator.Request,
    sourceSession: PdfDocumentSession, attemptGeneration: Long, isStaleEpoch: () -> Boolean,
    currentSessionGeneration: () -> Long, refreshAlternates: suspend () -> List<AttachmentEntity>,
    verifyOpen: suspend () -> Result<Unit>, readSession: () -> PdfDocumentSession?,
    clearProgress: () -> Unit, markReadOnOpen: suspend () -> Unit,
    writeSession: (PdfDocumentSession, List<AttachmentEntity>) -> Unit
): PdfSwitchCommitOutcome {
    fun liveSource(): PdfDocumentSession? {
        if (isStaleEpoch() || !readerCoordinator.isCurrent(request)) return null
        if (currentSessionGeneration() != attemptGeneration) return null
        val live = readSession() ?: return null
        if (live.activeAttachment.key != sourceSession.activeAttachment.key) return null
        if (live.sessionGeneration != sourceSession.sessionGeneration) return null
        return live
    }
    if (liveSource() == null) return PdfSwitchCommitOutcome.Abandoned
    val refreshedAlternates = refreshAlternates()
    if (liveSource() == null) return PdfSwitchCommitOutcome.Abandoned
    val verification = verifyOpen()
    val error = verification.exceptionOrNull()
    if (error is CancellationException) throw error
    if (error != null) {
        if (liveSource() == null) return PdfSwitchCommitOutcome.Abandoned
        return PdfSwitchCommitOutcome.VerificationFailed(error)
    }
    val latestSession = liveSource() ?: return PdfSwitchCommitOutcome.Abandoned
    clearProgress()
    markReadOnOpen()
    val confirmedSession = liveSource() ?: return PdfSwitchCommitOutcome.Abandoned
    writeSession(confirmedSession, refreshedAlternates)
    return PdfSwitchCommitOutcome.Committed
}

/** Runs an open-publication attempt and triggers the cache/offline refresh exactly once for every
 * published session: Verified runs [onVerified] then [refreshCache]; Unverified runs only
 * [refreshCache]; Abandoned runs neither. Returns whether a session was published. */
internal suspend fun publishOpenedPdfOutcome(
    publish: suspend () -> PdfOpenPublishOutcome, onVerified: () -> Unit, refreshCache: () -> Unit
): Boolean = when (publish()) {
    PdfOpenPublishOutcome.Abandoned -> false
    PdfOpenPublishOutcome.Unverified -> { refreshCache(); true }
    PdfOpenPublishOutcome.Verified -> { onVerified(); refreshCache(); true }
}
