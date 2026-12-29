package io.github.lionelsy.zoteroreader.ui

import io.github.lionelsy.zoteroreader.data.db.AttachmentEntity
import io.github.lionelsy.zoteroreader.data.prefs.ContinueReadingSession
import io.github.lionelsy.zoteroreader.domain.PdfDocumentSession
import io.github.lionelsy.zoteroreader.ui.pdf.resolveContinueReadingEdition
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

internal const val PDF_PAGE_SAVE_DEBOUNCE_MS: Long = 450L
internal data class PdfProgressWrite(
    val libraryEpoch: Long, val sessionGeneration: Long, val attachmentKey: String,
    val lastReadPage: Int, val totalPages: Int, val lastOpenedAt: Long
)
internal enum class PdfProgressRejection {
    ACCEPTED, CLEAR_IN_PROGRESS, STALE_LIBRARY, STALE_SESSION, STALE_ATTACHMENT, NO_ACTIVE_SESSION
}
internal data class PdfProgressCommit(
    val accepted: Boolean, val rejection: PdfProgressRejection = PdfProgressRejection.ACCEPTED,
    val updatedSession: PdfDocumentSession? = null, val settlePauseItemKey: String? = null,
    val continueReading: ContinueReadingSession? = null, val roomWrite: PdfProgressWrite? = null
) { companion object { internal fun rejected(rejection: PdfProgressRejection) = PdfProgressCommit(false, rejection) } }
internal fun shouldFlushViewPdfPageOnExit(
    currentPageIndex: Int,
    pageCount: Int,
    lastDispatchedPage: Int,
    lastDispatchedTotal: Int
): Boolean = currentPageIndex != lastDispatchedPage || pageCount != lastDispatchedTotal
internal fun resolvePdfSwitchTargetPage(
    targetPageIsExplicit: Boolean, requestedPageIndex: Int, coordinatorKnownPage: Int?, freshRoomPage: Int
): Int {
    if (targetPageIsExplicit) return requestedPageIndex.coerceAtLeast(0)
    coordinatorKnownPage?.let { return it.coerceAtLeast(0) }
    return freshRoomPage.coerceAtLeast(0)
}
internal fun buildContinueReadingSession(
    itemKey: String, itemTitle: String, attachment: AttachmentEntity,
    pageIndex: Int, totalPages: Int, updatedAtEpochMillis: Long
): ContinueReadingSession = ContinueReadingSession(
    itemKey = itemKey, attachmentKey = attachment.key,
    title = itemTitle.ifBlank { attachment.title }.ifBlank { attachment.filename },
    pageIndex = pageIndex, totalPages = totalPages,
    edition = resolveContinueReadingEdition(attachment),   // ui.pdf 既有纯函数
    updatedAtEpochMillis = updatedAtEpochMillis
)

/**
 * Single source of truth for PDF reading progress across open, page reports, attachment switches
 * and reader close. Main-thread only (same convention as ReaderRequestCoordinator): no locks, no
 * suspend functions, no callbacks while holding state.
 */
internal class PdfReadingProgressCoordinator(private val clock: () -> Long) {
    private data class ActiveProgress(
        val generation: Long,
        val libraryEpoch: Long,
        val itemKey: String,
        val itemTitle: String,
        val attachmentKey: String,
        val attachment: AttachmentEntity,
        val initialPage: Int,
        val totalPages: Int,
        val latestReportedPage: Int? = null,
        val latestTotalPages: Int = totalPages
    )

    private data class ClosedProgress(
        val generation: Long,
        val libraryEpoch: Long,
        val itemKey: String,
        val itemTitle: String,
        val attachmentKey: String,
        val attachment: AttachmentEntity,
        val pageIndex: Int,
        val totalPages: Int
    )

    private data class AttachmentTruth(
        val generation: Long,
        val libraryEpoch: Long,
        val pageIndex: Int,
        val totalPages: Int
    )

    private data class EnqueuedProgress(
        val generation: Long,
        val pageIndex: Int,
        val totalPages: Int
    )

    private data class CardIdentity(
        val generation: Long,
        val attachmentKey: String,
        val pageIndex: Int,
        val totalPages: Int
    )

    private var active: ActiveProgress? = null
    private var closed: ClosedProgress? = null
    private val generationEpochs = LinkedHashMap<Long, Long>()
    private val latestGenerationByAttachment = HashMap<String, Long>()
    private val truthByAttachment = HashMap<String, AttachmentTruth>()
    private val lastEnqueued = HashMap<String, EnqueuedProgress>()
    private var lastCard: CardIdentity? = null

    /**
     * Registers a newly published verified session, its library epoch and initial truth, and
     * returns the continue-reading card when it differs from the last emitted card. An unverified
     * session or an unassigned generation is rejected with [PdfProgressRejection.STALE_SESSION]
     * without touching state. Never writes the database.
     */
    fun onSessionOpened(session: PdfDocumentSession, currentLibraryEpoch: Long): PdfProgressCommit {
        if (!session.openVerified || session.sessionGeneration <= 0L) {
            return PdfProgressCommit.rejected(PdfProgressRejection.STALE_SESSION)
        }
        val generation = session.sessionGeneration
        val attachment = session.activeAttachment
        val key = attachment.key
        val initialPage = session.initialPage.coerceAtLeast(0)
        val total = attachment.totalPages.coerceAtLeast(0)
        active = ActiveProgress(
            generation = generation,
            libraryEpoch = currentLibraryEpoch,
            itemKey = session.itemKey,
            itemTitle = session.itemTitle,
            attachmentKey = key,
            attachment = attachment,
            initialPage = initialPage,
            totalPages = total
        )
        closed = null
        rememberGeneration(generation, currentLibraryEpoch)
        latestGenerationByAttachment[key] = generation
        truthByAttachment[key] = AttachmentTruth(generation, currentLibraryEpoch, initialPage, total)
        val card = continueReadingIfNew(generation, session.itemKey, session.itemTitle, attachment, initialPage, total)
        return PdfProgressCommit(true, continueReading = card)
    }

    /** Generation owning [attachmentKey]: the active session first, then the closed tombstone. */
    fun ownerGenerationFor(attachmentKey: String): Long? {
        active?.takeIf { it.attachmentKey == attachmentKey }?.let { return it.generation }
        closed?.takeIf { it.attachmentKey == attachmentKey }?.let { return it.generation }
        return null
    }

    /**
     * 最新已接受报告优先；否则同代次/同库真值；否则未落定用会话落点页 `initialPage`，绝不回退附件陈旧 Room 行。
     */
    fun activePageFor(session: PdfDocumentSession): Int {
        val sameActive = active?.takeIf {
            it.generation == session.sessionGeneration && it.attachmentKey == session.activeAttachment.key
        } ?: return session.activeAttachment.lastReadPage.coerceAtLeast(0)
        val truth = truthByAttachment[sameActive.attachmentKey]?.takeIf {
            it.generation == sameActive.generation && it.libraryEpoch == sameActive.libraryEpoch
        }
        return (sameActive.latestReportedPage
            ?: truth?.pageIndex
            ?: if (session.hasLanded) session.activeAttachment.lastReadPage else session.initialPage
        ).coerceAtLeast(0)
    }

    /** Known page of [attachmentKey] for [currentLibraryEpoch], or null when absent or from another epoch. */
    fun knownPageFor(attachmentKey: String, currentLibraryEpoch: Long): Int? =
        truthByAttachment[attachmentKey]?.takeIf { it.libraryEpoch == currentLibraryEpoch }?.pageIndex

    /** Overlays known truth onto a sibling attachment snapshot; other epochs and unknown keys stay as-is. */
    fun withKnownPages(attachments: List<AttachmentEntity>, currentLibraryEpoch: Long): List<AttachmentEntity> {
        if (attachments.isEmpty()) return attachments
        return attachments.map { attachment ->
            val truth = truthByAttachment[attachment.key]?.takeIf { it.libraryEpoch == currentLibraryEpoch }
            if (truth != null) {
                attachment.copy(
                    lastReadPage = truth.pageIndex,
                    totalPages = if (truth.totalPages > 0) truth.totalPages else attachment.totalPages
                )
            } else {
                attachment
            }
        }
    }

    /**
     * Applies one page report through the frozen validation chain (clear-in-progress, generation
     * epoch, latest attachment generation, owner match) and returns the single commit that drives
     * the session update, pause flush, card and Room write. Rejected reports have no side effect.
     */
    fun onPageReported(
        currentLibraryEpoch: Long,
        liveSession: PdfDocumentSession?,
        sessionGeneration: Long,
        attachmentKey: String,
        pageIndex: Int,
        totalPages: Int,
        clearingAllData: Boolean
    ): PdfProgressCommit {
        if (clearingAllData) {
            return PdfProgressCommit.rejected(PdfProgressRejection.CLEAR_IN_PROGRESS)
        }
        val generationEpoch = generationEpochs[sessionGeneration]
            ?: return PdfProgressCommit.rejected(PdfProgressRejection.STALE_SESSION)
        if (generationEpoch != currentLibraryEpoch) {
            return PdfProgressCommit.rejected(PdfProgressRejection.STALE_LIBRARY)
        }
        val latestGeneration = latestGenerationByAttachment[attachmentKey]
            ?: return PdfProgressCommit.rejected(PdfProgressRejection.STALE_ATTACHMENT)
        if (latestGeneration != sessionGeneration) {
            return PdfProgressCommit.rejected(PdfProgressRejection.STALE_SESSION)
        }
        val page = pageIndex.coerceAtLeast(0)
        val plan = planPdfPageChange(liveSession, attachmentKey, pageIndex, totalPages, clearingAllData = false)
        val currentActive = active
        val ownerIsActive = currentActive != null &&
            currentActive.generation == sessionGeneration &&
            currentActive.attachmentKey == attachmentKey
        if (ownerIsActive) {
            val updated = plan.updatedSession
                ?: return PdfProgressCommit.rejected(PdfProgressRejection.STALE_SESSION)
            if (liveSession == null || !liveSession.openVerified || liveSession.sessionGeneration != sessionGeneration) {
                return PdfProgressCommit.rejected(PdfProgressRejection.STALE_SESSION)
            }
            return acceptActiveReport(updated, sessionGeneration, generationEpoch, plan)
        }
        val currentClosed = closed
        val ownerIsClosed = active == null && currentClosed != null &&
            currentClosed.generation == sessionGeneration &&
            currentClosed.attachmentKey == attachmentKey
        if (ownerIsClosed) {
            if (plan.proceed && liveSession?.openVerified == true) {
                return PdfProgressCommit.rejected(PdfProgressRejection.STALE_SESSION)
            }
            return acceptClosedReport(currentClosed!!, sessionGeneration, generationEpoch, page, totalPages)
        }
        if (!plan.proceed || plan.updatedSession != null) {
            return PdfProgressCommit.rejected(PdfProgressRejection.STALE_SESSION)
        }
        return acceptRoomOnlyReport(sessionGeneration, generationEpoch, attachmentKey, page, totalPages)
    }

    /**
     * Closes the active session: captures the landed live page when available, keeps a closed
     * tombstone for the view's exit flush and commits the Room write and card together. An
     * unverified live session is rejected without touching state. Never touches read timestamps.
     */
    fun onSessionClosed(
        currentLibraryEpoch: Long,
        liveSession: PdfDocumentSession?,
        clearingAllData: Boolean
    ): PdfProgressCommit {
        if (liveSession != null && !liveSession.openVerified) {
            return PdfProgressCommit.rejected(PdfProgressRejection.NO_ACTIVE_SESSION)
        }
        val closing = active ?: return PdfProgressCommit.rejected(PdfProgressRejection.NO_ACTIVE_SESSION)
        active = null
        if (clearingAllData) {
            return PdfProgressCommit.rejected(PdfProgressRejection.CLEAR_IN_PROGRESS)
        }
        if (closing.libraryEpoch != currentLibraryEpoch) {
            return PdfProgressCommit.rejected(PdfProgressRejection.STALE_LIBRARY)
        }
        val liveMatches = liveSession != null &&
            liveSession.sessionGeneration == closing.generation &&
            liveSession.activeAttachment.key == closing.attachmentKey &&
            liveSession.hasLanded
        val livePage = if (liveMatches) liveSession!!.activeAttachment.lastReadPage.coerceAtLeast(0) else null
        val liveTotal = if (liveMatches) {
            liveSession!!.activeAttachment.totalPages.takeIf { it > 0 } ?: closing.totalPages
        } else {
            null
        }
        val page = closing.latestReportedPage ?: livePage
        val total = if (closing.latestReportedPage != null) closing.latestTotalPages else (liveTotal ?: closing.totalPages)
        closed = ClosedProgress(
            generation = closing.generation,
            libraryEpoch = closing.libraryEpoch,
            itemKey = closing.itemKey,
            itemTitle = closing.itemTitle,
            attachmentKey = closing.attachmentKey,
            attachment = closing.attachment,
            pageIndex = page ?: closing.initialPage,
            totalPages = total
        )
        if (page == null) return PdfProgressCommit(true)
        val write = progressWriteIfNew(closing.libraryEpoch, closing.generation, closing.attachmentKey, page, total)
        val card = continueReadingIfNew(
            closing.generation, closing.itemKey, closing.itemTitle, closing.attachment, page, total
        )
        if (write != null || card != null) {
            truthByAttachment[closing.attachmentKey] = AttachmentTruth(
                closing.generation, closing.libraryEpoch, page, total
            )
        }
        return PdfProgressCommit(true, continueReading = card, roomWrite = write)
    }

    /**
     * Records the source page captured before an attachment switch: only the attachment's own
     * Room progress is written (no card/session/pause), and a capture older than an already
     * recorded report of the same generation is acknowledged without writing.
     */
    fun onSwitchSourceCaptured(
        currentLibraryEpoch: Long,
        clearingAllData: Boolean,
        sourceSessionGeneration: Long,
        sourceAttachmentKey: String,
        capturedPageIndex: Int,
        capturedTotalPages: Int
    ): PdfProgressCommit {
        if (clearingAllData) {
            return PdfProgressCommit.rejected(PdfProgressRejection.CLEAR_IN_PROGRESS)
        }
        val generationEpoch = generationEpochs[sourceSessionGeneration]
            ?: return PdfProgressCommit.rejected(PdfProgressRejection.STALE_SESSION)
        if (generationEpoch != currentLibraryEpoch) {
            return PdfProgressCommit.rejected(PdfProgressRejection.STALE_LIBRARY)
        }
        val latestSourceGeneration = latestGenerationByAttachment[sourceAttachmentKey]
            ?: return PdfProgressCommit.rejected(PdfProgressRejection.STALE_ATTACHMENT)
        if (latestSourceGeneration != sourceSessionGeneration) {
            return PdfProgressCommit.rejected(PdfProgressRejection.STALE_SESSION)
        }
        val page = capturedPageIndex.coerceAtLeast(0)
        val total = normalizedTotalPages(sourceAttachmentKey, capturedTotalPages)
        if (isSupersededCapture(sourceAttachmentKey, sourceSessionGeneration, page, total)) {
            return PdfProgressCommit(true)
        }
        val write = progressWriteIfNew(generationEpoch, sourceSessionGeneration, sourceAttachmentKey, page, total)
        truthByAttachment[sourceAttachmentKey] = AttachmentTruth(
            sourceSessionGeneration, generationEpoch, page, total
        )
        return PdfProgressCommit(true, roomWrite = write)
    }

    /** A failed write releases the dedup slot so the same (generation, page, total) can retry later. */
    fun onProgressWriteFailed(progress: PdfProgressWrite) {
        val key = progress.attachmentKey
        val enqueued = lastEnqueued[key] ?: return
        if (enqueued.generation == progress.sessionGeneration &&
            enqueued.pageIndex == progress.lastReadPage &&
            enqueued.totalPages == progress.totalPages
        ) {
            lastEnqueued.remove(key)
        }
    }

    /**
     * Same-account config backup restore completed: known truth, dedup slots and the last card are
     * invalidated so the next report/close rebuilds them; active session and generation tables stay.
     */
    fun onExternalProgressRestored() {
        truthByAttachment.clear()
        lastEnqueued.clear()
        lastCard = null
        if (active == null) closed = null
    }

    /** Library reset: drops the active session, tombstone, generation tables, truth and dedup state. */
    fun reset() {
        active = null
        closed = null
        generationEpochs.clear()
        latestGenerationByAttachment.clear()
        truthByAttachment.clear()
        lastEnqueued.clear()
        lastCard = null
    }

    private fun acceptActiveReport(
        updatedInput: PdfDocumentSession,
        sessionGeneration: Long,
        generationEpoch: Long,
        plan: PdfPageChangePlan
    ): PdfProgressCommit {
        var updated = updatedInput
        val page = updated.activeAttachment.lastReadPage.coerceAtLeast(0)
        val total = updated.activeAttachment.totalPages
        updated = updated.copy(activeAttachment = updated.activeAttachment.copy(lastReadPage = page))
        val key = updated.activeAttachment.key
        val write = progressWriteIfNew(generationEpoch, sessionGeneration, key, page, total)
        truthByAttachment[key] = AttachmentTruth(sessionGeneration, generationEpoch, page, total)
        active = active?.copy(latestReportedPage = page, latestTotalPages = total)
        val card = continueReadingIfNew(
            sessionGeneration, updated.itemKey, updated.itemTitle, updated.activeAttachment, page, total
        )
        return PdfProgressCommit(
            accepted = true,
            updatedSession = updated,
            settlePauseItemKey = plan.pauseItemKey,
            continueReading = card,
            roomWrite = write
        )
    }

    private fun acceptClosedReport(
        closedInput: ClosedProgress,
        sessionGeneration: Long,
        generationEpoch: Long,
        page: Int,
        totalPages: Int
    ): PdfProgressCommit {
        val key = closedInput.attachmentKey
        val total = normalizedTotalPages(key, totalPages).takeIf { it > 0 } ?: closedInput.totalPages
        val write = progressWriteIfNew(generationEpoch, sessionGeneration, key, page, total)
        truthByAttachment[key] = AttachmentTruth(sessionGeneration, generationEpoch, page, total)
        closed = closedInput.copy(pageIndex = page, totalPages = total)
        val card = continueReadingIfNew(
            sessionGeneration, closedInput.itemKey, closedInput.itemTitle, closedInput.attachment, page, total
        )
        return PdfProgressCommit(
            accepted = true,
            updatedSession = null,
            settlePauseItemKey = null,
            continueReading = card,
            roomWrite = write
        )
    }

    private fun acceptRoomOnlyReport(
        sessionGeneration: Long,
        generationEpoch: Long,
        attachmentKey: String,
        page: Int,
        totalPages: Int
    ): PdfProgressCommit {
        val total = normalizedTotalPages(attachmentKey, totalPages)
        val write = progressWriteIfNew(generationEpoch, sessionGeneration, attachmentKey, page, total)
        truthByAttachment[attachmentKey] = AttachmentTruth(sessionGeneration, generationEpoch, page, total)
        return PdfProgressCommit(true, roomWrite = write)
    }

    private fun progressWriteIfNew(
        libraryEpoch: Long,
        generation: Long,
        attachmentKey: String,
        pageIndex: Int,
        totalPages: Int
    ): PdfProgressWrite? {
        val existing = lastEnqueued[attachmentKey]
        if (existing != null &&
            existing.generation == generation &&
            existing.pageIndex == pageIndex &&
            existing.totalPages == totalPages
        ) {
            return null
        }
        lastEnqueued[attachmentKey] = EnqueuedProgress(generation, pageIndex, totalPages)
        return PdfProgressWrite(
            libraryEpoch = libraryEpoch,
            sessionGeneration = generation,
            attachmentKey = attachmentKey,
            lastReadPage = pageIndex,
            totalPages = totalPages,
            lastOpenedAt = clock()
        )
    }

    private fun normalizedTotalPages(attachmentKey: String, totalPages: Int): Int {
        if (totalPages > 0) return totalPages
        lastEnqueued[attachmentKey]?.let { return it.totalPages }
        truthByAttachment[attachmentKey]?.let { return it.totalPages }
        return 0
    }

    private fun continueReadingIfNew(
        generation: Long,
        itemKey: String,
        itemTitle: String,
        attachment: AttachmentEntity,
        pageIndex: Int,
        totalPages: Int
    ): ContinueReadingSession? {
        val identity = CardIdentity(generation, attachment.key, pageIndex, totalPages)
        if (lastCard == identity) return null
        val record = buildContinueReadingSession(
            itemKey = itemKey,
            itemTitle = itemTitle,
            attachment = attachment,
            pageIndex = pageIndex,
            totalPages = totalPages,
            updatedAtEpochMillis = clock()
        )
        if (!record.isValid()) return null
        lastCard = identity
        return record
    }

    private fun isSupersededCapture(
        attachmentKey: String,
        generation: Long,
        pageIndex: Int,
        totalPages: Int
    ): Boolean {
        val enqueued = lastEnqueued[attachmentKey] ?: return false
        return enqueued.generation == generation &&
            (enqueued.pageIndex != pageIndex || enqueued.totalPages != totalPages)
    }

    private fun rememberGeneration(generation: Long, epoch: Long) {
        generationEpochs[generation] = epoch
        while (generationEpochs.size > MAX_REMEMBERED_PDF_GENERATIONS) {
            val oldest = generationEpochs.keys.firstOrNull { key ->
                key != active?.generation && key != closed?.generation
            } ?: return
            generationEpochs.remove(oldest)
        }
    }

    private companion object {
        const val MAX_REMEMBERED_PDF_GENERATIONS = 64
    }
}

internal class PdfProgressSerialWriter(
    private val launch: (suspend () -> Unit) -> Job,
    private val write: suspend (PdfProgressWrite) -> Unit,
    private val isStale: (PdfProgressWrite) -> Boolean = { false },
    private val onFailure: (Throwable) -> Unit = {},
    private val onWriteFailed: (PdfProgressWrite) -> Unit = {}
) {
    private val queue = Channel<PdfProgressWrite>(Channel.UNLIMITED)
    private var drainJob: Job? = null
    fun enqueue(progress: PdfProgressWrite) {
        if (isStale(progress)) return
        queue.trySend(progress)
        if (drainJob?.isActive != true) drainJob = launch { drain() }
    }
    fun reset() {
        drainJob?.cancel(); drainJob = null
        while (queue.tryReceive().isSuccess) { /* drop pre-reset writes */ }
    }
    private suspend fun drain() {
        for (progress in queue) {
            if (isStale(progress)) continue
            try { write(progress) } catch (c: CancellationException) { throw c } catch (t: Throwable) { onFailure(t); onWriteFailed(progress) }
        }
    }
}
internal class PdfPageProgressDebouncer(
    private val scope: CoroutineScope,
    private val delayMillis: Long = PDF_PAGE_SAVE_DEBOUNCE_MS,
    private val onPersist: (pageIndex: Int, totalPages: Int) -> Unit
) {
    private var lastPersistedPage: Int = -1
    private var lastPersistedTotal: Int = -1
    private var pending: Job? = null
    fun schedule(pageIndex: Int, totalPages: Int, persistable: Boolean, stillPersistable: () -> Boolean) {
        pending?.cancel(); pending = null
        if (!persistable) return
        pending = scope.launch {
            delay(delayMillis)
            if (!stillPersistable()) return@launch
            if (pageIndex == lastPersistedPage && totalPages == lastPersistedTotal) return@launch
            lastPersistedPage = pageIndex; lastPersistedTotal = totalPages
            onPersist(pageIndex, totalPages)
        }
    }
    fun cancel() { pending?.cancel(); pending = null }
}
