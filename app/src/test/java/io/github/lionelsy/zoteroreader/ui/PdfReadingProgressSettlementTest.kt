package io.github.lionelsy.zoteroreader.ui

import io.github.lionelsy.zoteroreader.data.db.AttachmentEntity
import io.github.lionelsy.zoteroreader.data.db.ItemEntity
import io.github.lionelsy.zoteroreader.data.prefs.ContinueReadingSession
import io.github.lionelsy.zoteroreader.domain.PdfDocumentSession
import io.github.lionelsy.zoteroreader.ui.pdf.PdfPageFlushKey
import io.github.lionelsy.zoteroreader.ui.pdf.PdfSwitchPagePlan
import io.github.lionelsy.zoteroreader.ui.pdf.openedPdfSession
import io.github.lionelsy.zoteroreader.ui.pdf.pdfSessionAfterPageReport
import io.github.lionelsy.zoteroreader.ui.pdf.redownloadedPdfSession
import io.github.lionelsy.zoteroreader.ui.pdf.resolveSessionLandingPage
import io.github.lionelsy.zoteroreader.ui.pdf.switchedPdfSession
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.IOException

/**
 * H3-02 red-newapi behaviour tests for the single reading-progress truth source (DESIGN-A §5.2
 * T1b): debounced and close-flush progress both land on one coordinator commit that drives Room
 * and the continue-reading card, the serial writer keeps FIFO order and drops stale entries, a
 * closed tombstone owns the exit flush exactly once, unverified or zero-generation sessions never
 * register, failed writes retry the same tuple after the dedup key is cleared, and an external
 * progress restore invalidates known truth and the card.
 *
 * Every method references the frozen H3-02 new API (coordinator, serial writer, debouncer,
 * generation/verification session fields), so this file compiles only after the fix. All time is
 * virtual (`runTest` + `backgroundScope` + `advanceTimeBy`/`runCurrent`); no test sleeps, waits
 * unboundedly or reads source text.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class PdfReadingProgressSettlementTest {

    private class Rig(scope: TestScope) {
        val writes: MutableList<PdfProgressWrite> = mutableListOf()
        val cards: MutableList<ContinueReadingSession> = mutableListOf()
        val coordinator = PdfReadingProgressCoordinator(clock = { scope.testScheduler.currentTime + 1_000L })
        val writer = PdfProgressSerialWriter(
            launch = { block -> scope.backgroundScope.launch { block() } },
            write = { progress -> writes += progress },
            onWriteFailed = { failed -> coordinator.onProgressWriteFailed(failed) }
        )

        fun open(session: PdfDocumentSession, epoch: Long = 1L): PdfProgressCommit {
            val commit = coordinator.onSessionOpened(session, epoch)
            record(commit)
            return commit
        }

        fun report(
            epoch: Long,
            liveSession: PdfDocumentSession?,
            sessionGeneration: Long,
            attachmentKey: String,
            pageIndex: Int,
            totalPages: Int,
            clearingAllData: Boolean = false
        ): PdfProgressCommit {
            val commit = coordinator.onPageReported(
                epoch, liveSession, sessionGeneration, attachmentKey, pageIndex, totalPages, clearingAllData
            )
            record(commit)
            return commit
        }

        fun close(
            epoch: Long,
            liveSession: PdfDocumentSession?,
            clearingAllData: Boolean = false
        ): PdfProgressCommit {
            val commit = coordinator.onSessionClosed(epoch, liveSession, clearingAllData)
            record(commit)
            return commit
        }

        private fun record(commit: PdfProgressCommit) {
            commit.continueReading?.let { cards += it }
            commit.roomWrite?.let { writer.enqueue(it) }
        }
    }

    private fun attachment(key: String, lastReadPage: Int, totalPages: Int): AttachmentEntity =
        AttachmentEntity(
            key = key,
            title = "Paper $key",
            filename = "${key.lowercase()}.pdf",
            contentType = "application/pdf",
            lastReadPage = lastReadPage,
            totalPages = totalPages
        )

    private fun session(
        attachment: AttachmentEntity,
        generation: Long,
        initialPage: Int,
        hasLanded: Boolean = false,
        itemKey: String = "ITEM_${attachment.key.removePrefix("ATT_")}",
        itemTitle: String = "Paper ${attachment.key}",
        openVerified: Boolean = true
    ): PdfDocumentSession = PdfDocumentSession(
        itemKey = itemKey,
        itemTitle = itemTitle,
        activeAttachment = attachment,
        filePath = "/cache/${attachment.key}.pdf",
        alternateAttachments = listOf(attachment),
        initialPage = initialPage,
        hasLanded = hasLanded,
        sessionGeneration = generation,
        openVerified = openVerified
    )

    private fun progressWrite(
        epoch: Long,
        generation: Long,
        key: String,
        page: Int,
        total: Int,
        at: Long = 1_000L
    ): PdfProgressWrite = PdfProgressWrite(
        libraryEpoch = epoch,
        sessionGeneration = generation,
        attachmentKey = key,
        lastReadPage = page,
        totalPages = total,
        lastOpenedAt = at
    )

    @Test
    fun closeBeforeTheDebounceFlushesPageToRoomAndCardAndReopenLandsThere() = runTest {
        val rig = Rig(this)
        val a = attachment("ATT_A", 4, 20)
        val sessionA = session(a, 1L, initialPage = 4, hasLanded = false)
        rig.open(sessionA)
        assertEquals(listOf(4), rig.cards.map { it.pageIndex })

        val debouncer = PdfPageProgressDebouncer(
            scope = backgroundScope,
            delayMillis = PDF_PAGE_SAVE_DEBOUNCE_MS,
            onPersist = { page, total ->
                rig.report(1L, sessionA, 1L, "ATT_A", page, total, false)
            }
        )
        debouncer.schedule(4, 20, persistable = true, stillPersistable = { true })
        advanceTimeBy(100)
        debouncer.schedule(8, 20, persistable = true, stillPersistable = { true })
        advanceTimeBy(349)
        runCurrent()

        assertTrue("nothing may be written at 449 ms", rig.writes.isEmpty())
        assertTrue("no page-8 card may exist at 449 ms", rig.cards.none { it.pageIndex == 8 })

        val close = rig.close(1L, sessionA, false)
        assertTrue(close.accepted)
        assertNull(close.roomWrite)
        assertNull(close.continueReading)
        debouncer.cancel()

        val flush = rig.report(1L, null, 1L, "ATT_A", 8, 20, false)
        runCurrent()
        advanceUntilIdle()

        assertTrue("the exit flush is accepted by the closed tombstone", flush.accepted)
        assertEquals("the session opens on its landing page 4", 4, sessionA.initialPage)
        assertEquals("the flush returns page 8", 8, flush.roomWrite!!.lastReadPage)
        assertEquals("the flush updates the card to page 8", 8, flush.continueReading!!.pageIndex)

        assertEquals(1, rig.writes.size)
        val write = rig.writes.single()
        assertEquals("ATT_A", write.attachmentKey)
        assertEquals(8, write.lastReadPage)
        assertEquals(20, write.totalPages)
        assertEquals(1L, write.sessionGeneration)
        assertEquals(1L, write.libraryEpoch)

        assertEquals("ATT_A", rig.cards.last().attachmentKey)
        assertEquals(8, rig.cards.last().pageIndex)

        val item = ItemEntity(key = "ITEM_A", itemType = "journalArticle", title = "Paper ATT_A")
        val reopened = openedPdfSession(
            item = item,
            attachment = a,
            filePath = "/cache/ATT_A.pdf",
            alternateAttachments = listOf(a),
            landingPage = rig.cards.last().pageIndex,
            showTwoPageSpread = false,
            sessionGeneration = 2L
        )
        assertEquals("reopening from the card lands on page 8", 8, resolveSessionLandingPage(reopened))
        assertEquals(8, rig.coordinator.knownPageFor("ATT_A", 1L))
        assertEquals(1L, rig.coordinator.ownerGenerationFor("ATT_A"))
    }

    @Test
    fun debouncedSaveAt450msWritesOnceAndCloseFlushDoesNotDowngradeOrDuplicate() = runTest {
        val rig = Rig(this)
        val a = attachment("ATT_A", 4, 20)
        val sessionA = session(a, 1L, initialPage = 4, hasLanded = false)
        rig.open(sessionA)

        var persistedCommit: PdfProgressCommit? = null
        val debouncer = PdfPageProgressDebouncer(
            scope = backgroundScope,
            delayMillis = PDF_PAGE_SAVE_DEBOUNCE_MS,
            onPersist = { page, total ->
                persistedCommit = rig.report(1L, sessionA, 1L, "ATT_A", page, total, false)
            }
        )
        debouncer.schedule(8, 20, persistable = true, stillPersistable = { true })
        advanceTimeBy(450)
        runCurrent()
        advanceUntilIdle()

        assertEquals(listOf(4, 8), rig.cards.map { it.pageIndex })
        assertEquals(1, rig.writes.size)
        val debouncedWrite = rig.writes.single()
        assertEquals("ATT_A", debouncedWrite.attachmentKey)
        assertEquals(8, debouncedWrite.lastReadPage)
        assertEquals(20, debouncedWrite.totalPages)
        assertEquals(1L, debouncedWrite.sessionGeneration)
        assertEquals(1L, debouncedWrite.libraryEpoch)

        val committed = persistedCommit!!
        assertTrue(committed.accepted)
        val liveSession = committed.updatedSession!!
        assertTrue("the accepted report marks the live session landed", liveSession.hasLanded)
        assertEquals(8, liveSession.activeAttachment.lastReadPage)

        val close = rig.close(1L, liveSession, false)
        assertTrue(close.accepted)
        assertNull("close must not duplicate the debounced write", close.roomWrite)
        assertNull("close must not downgrade or re-emit the card", close.continueReading)

        val flush = rig.report(1L, null, 1L, "ATT_A", 8, 20, false)
        assertTrue(flush.accepted)
        assertNull("the exit flush dedups the same tuple", flush.roomWrite)
        assertNull("the exit flush dedups the same card identity", flush.continueReading)
        advanceUntilIdle()

        assertEquals("close/flush must not duplicate the debounced write", 1, rig.writes.size)
        assertEquals(listOf(4, 8), rig.cards.map { it.pageIndex })
    }

    @Test
    fun closeCapturesTheLandedLiveSessionTruthAndAtomicallyRefreshesRoomAndCard() = runTest {
        val rig = Rig(this)
        val a = attachment("ATT_A", 4, 20)
        val sessionA = session(a, 1L, initialPage = 4)
        rig.open(sessionA)
        assertEquals(listOf(4), rig.cards.map { it.pageIndex })

        val advanced = sessionA.copy(activeAttachment = a.copy(lastReadPage = 8), hasLanded = true)
        val close = rig.close(1L, advanced, false)
        runCurrent()
        advanceUntilIdle()

        assertTrue(close.accepted)
        assertNotNull("close commits the Room write in the same commit", close.roomWrite)
        assertNotNull("close commits the card in the same commit", close.continueReading)
        assertEquals("ATT_A", close.roomWrite!!.attachmentKey)
        assertEquals(8, close.roomWrite!!.lastReadPage)
        assertEquals(20, close.roomWrite!!.totalPages)
        assertEquals(1L, close.roomWrite!!.sessionGeneration)
        assertEquals(1L, close.roomWrite!!.libraryEpoch)
        assertEquals(8, close.continueReading!!.pageIndex)
        assertEquals(20, close.continueReading!!.totalPages)

        assertEquals(1, rig.writes.size)
        assertEquals(8, rig.writes.single().lastReadPage)
        assertEquals(listOf(4, 8), rig.cards.map { it.pageIndex })

        // A8-L1 clamp addendum: closing with a live session whose lastReadPage is negative clamps
        // through onSessionClosed's livePage.coerceAtLeast(0) (step 5 does not run).
        val clampRig = Rig(this)
        val clampAttachment = attachment("ATT_CLAMP", 4, 20)
        val clampSession = session(clampAttachment, 1L, initialPage = 4, hasLanded = false)
        clampRig.open(clampSession)
        val negativeLive = clampSession.copy(
            activeAttachment = clampAttachment.copy(lastReadPage = -1, totalPages = 20),
            hasLanded = true
        )
        val clampedClose = clampRig.close(1L, negativeLive, false)
        runCurrent()
        advanceUntilIdle()
        assertTrue(clampedClose.accepted)
        assertNotNull("the clamped close still writes page 0", clampedClose.roomWrite)
        assertEquals(0, clampedClose.roomWrite!!.lastReadPage)
        assertNotNull("the clamped close still emits the card at page 0", clampedClose.continueReading)
        assertEquals(0, clampedClose.continueReading!!.pageIndex)
        assertEquals(0, clampRig.coordinator.knownPageFor("ATT_CLAMP", 1L))
    }

    @Test
    fun closeWithoutLandedReportKeepsTheOpenPageCardAndWritesNothing() = runTest {
        val rig = Rig(this)
        val a = attachment("ATT_A", 4, 20)
        val sessionA = session(a, 1L, initialPage = 4, hasLanded = false)
        rig.open(sessionA)

        val close = rig.close(1L, sessionA, false)
        assertTrue(close.accepted)
        assertNull(close.roomWrite)
        assertNull(close.continueReading)
        assertTrue(rig.writes.isEmpty())
        assertEquals(listOf(4), rig.cards.map { it.pageIndex })

        val flush = rig.report(1L, null, 1L, "ATT_A", 4, 20, false)
        runCurrent()
        advanceUntilIdle()
        assertTrue(flush.accepted)
        assertEquals(1, rig.writes.size)
        val write = rig.writes.single()
        assertEquals("ATT_A", write.attachmentKey)
        assertEquals(4, write.lastReadPage)
        assertEquals(20, write.totalPages)
        assertEquals(1L, write.sessionGeneration)
        assertEquals(1L, write.libraryEpoch)
        assertNull("the same identity as the open card emits no duplicate", flush.continueReading)
        assertEquals("the open page card is kept", listOf(4), rig.cards.map { it.pageIndex })

        // A8-L1 negative-page addendum: step 4 clamps -3 to 0, then step 6 acceptClosedReport
        // stores and cards page 0.
        val clamped = rig.report(1L, null, 1L, "ATT_A", -3, 20, false)
        assertTrue(clamped.accepted)
        assertNull(clamped.updatedSession)
        assertEquals(0, clamped.roomWrite!!.lastReadPage)
        assertEquals(0, clamped.continueReading!!.pageIndex)
        assertEquals(0, rig.coordinator.knownPageFor("ATT_A", 1L))
    }

    @Test
    fun reopenedFromTheCardNeverWritesTheOldPageBackOverTheFlushedPage() = runTest {
        val rig = Rig(this)
        val item = ItemEntity(key = "ITEM_A", itemType = "journalArticle", title = "Paper ATT_A")
        val a = attachment("ATT_A", 4, 20)
        val sessionA = session(a, 1L, initialPage = 4)
        rig.open(sessionA)

        var reportCommit: PdfProgressCommit? = null
        val firstDebouncer = PdfPageProgressDebouncer(
            scope = backgroundScope,
            delayMillis = PDF_PAGE_SAVE_DEBOUNCE_MS,
            onPersist = { page, total ->
                reportCommit = rig.report(1L, sessionA, 1L, "ATT_A", page, total, false)
            }
        )
        firstDebouncer.schedule(8, 20, persistable = true, stillPersistable = { true })
        advanceTimeBy(450)
        runCurrent()
        advanceUntilIdle()

        val committed = reportCommit!!
        assertTrue(committed.accepted)
        val liveSession = committed.updatedSession!!
        assertTrue(liveSession.hasLanded)
        assertEquals(listOf(4, 8), rig.cards.map { it.pageIndex })
        assertEquals(listOf(8), rig.writes.map { it.lastReadPage })

        val close = rig.close(1L, liveSession, false)
        assertTrue(close.accepted)
        assertNull(close.roomWrite)
        assertNull(close.continueReading)
        val flush = rig.report(1L, null, 1L, "ATT_A", 8, 20, false)
        assertTrue(flush.accepted)
        assertNull(flush.roomWrite)
        assertNull(flush.continueReading)
        advanceUntilIdle()
        assertEquals(listOf(8), rig.writes.map { it.lastReadPage })

        assertEquals("the card exposes the flushed page 8", 8, rig.cards.last().pageIndex)
        val reopened = openedPdfSession(
            item = item,
            attachment = a,
            filePath = "/cache/ATT_A.pdf",
            alternateAttachments = listOf(a),
            landingPage = rig.cards.last().pageIndex,
            showTwoPageSpread = false,
            sessionGeneration = 2L
        )
        assertEquals("the reopened session lands on the card page", 8, resolveSessionLandingPage(reopened))

        rig.open(reopened, 1L)
        assertTrue(
            "every card emitted after reopening lands on page 8",
            rig.cards.drop(1).all { it.pageIndex == 8 }
        )

        val secondDebouncer = PdfPageProgressDebouncer(
            scope = backgroundScope,
            delayMillis = PDF_PAGE_SAVE_DEBOUNCE_MS,
            onPersist = { page, total ->
                rig.report(1L, reopened, 2L, "ATT_A", page, total, false)
            }
        )
        secondDebouncer.schedule(8, 20, persistable = true, stillPersistable = { true })
        advanceTimeBy(450)
        runCurrent()
        advanceUntilIdle()

        assertEquals("the final Room write is generation 2 page 8", 2, rig.writes.size)
        assertEquals(listOf(8, 8), rig.writes.map { it.lastReadPage })
        val lastWrite = rig.writes.last()
        assertEquals("ATT_A", lastWrite.attachmentKey)
        assertEquals(8, lastWrite.lastReadPage)
        assertEquals(20, lastWrite.totalPages)
        assertEquals(2L, lastWrite.sessionGeneration)
        assertEquals(1L, lastWrite.libraryEpoch)
        assertTrue("page 4 is never written back", rig.writes.none { it.lastReadPage == 4 })
    }

    @Test
    fun serialWriterAppliesAcceptedWritesInOrderAndDropsStaleQueuedEntries() = runTest {
        var currentEpoch = 1L
        val writes = mutableListOf<PdfProgressWrite>()
        val writer = PdfProgressSerialWriter(
            launch = { block -> backgroundScope.launch { block() } },
            write = { progress -> writes += progress },
            isStale = { progress -> progress.libraryEpoch != currentEpoch }
        )

        writer.enqueue(progressWrite(epoch = 1L, generation = 1L, key = "ATT_A", page = 4, total = 20))
        writer.enqueue(progressWrite(epoch = 1L, generation = 1L, key = "ATT_A", page = 8, total = 20))
        runCurrent()
        advanceUntilIdle()
        assertEquals("accepted writes keep FIFO order", listOf(4, 8), writes.map { it.lastReadPage })

        writer.enqueue(progressWrite(epoch = 1L, generation = 1L, key = "ATT_A", page = 9, total = 20))
        currentEpoch = 2L
        runCurrent()
        advanceUntilIdle()
        assertEquals(
            "a queued write from the old epoch is dropped before writing",
            listOf(4, 8),
            writes.map { it.lastReadPage }
        )

        writer.enqueue(progressWrite(epoch = 1L, generation = 1L, key = "ATT_A", page = 10, total = 20))
        advanceUntilIdle()
        assertEquals(
            "a stale write is dropped at enqueue time",
            listOf(4, 8),
            writes.map { it.lastReadPage }
        )
    }

    @Test
    fun clearingAllDataRejectsReportsAndClose() = runTest {
        val rig = Rig(this)
        val a = attachment("ATT_A", 4, 20)
        val sessionA = session(a, 1L, initialPage = 4)
        rig.open(sessionA)
        assertEquals(listOf(4), rig.cards.map { it.pageIndex })

        val clearingReport = rig.report(1L, sessionA, 1L, "ATT_A", 8, 20, clearingAllData = true)
        assertFalse(clearingReport.accepted)
        assertEquals(PdfProgressRejection.CLEAR_IN_PROGRESS, clearingReport.rejection)
        assertNull(clearingReport.roomWrite)
        assertNull(clearingReport.continueReading)
        assertNull(clearingReport.updatedSession)

        val clearingClose = rig.close(1L, sessionA, clearingAllData = true)
        assertFalse(clearingClose.accepted)
        assertEquals(PdfProgressRejection.CLEAR_IN_PROGRESS, clearingClose.rejection)
        assertNull(clearingClose.roomWrite)
        assertNull(clearingClose.continueReading)
        assertNull(clearingClose.updatedSession)
        assertNull(
            "clearing close clears the active session and sets no tombstone",
            rig.coordinator.ownerGenerationFor("ATT_A")
        )

        val laterReport = rig.report(1L, sessionA, 1L, "ATT_A", 8, 20, clearingAllData = false)
        assertFalse(laterReport.accepted)
        assertNull(laterReport.roomWrite)
        assertNull(laterReport.continueReading)
        assertNull(laterReport.updatedSession)

        assertTrue(rig.writes.isEmpty())
        assertEquals(listOf(4), rig.cards.map { it.pageIndex })
    }

    @Test
    fun sessionGenerationTravelsThroughOpenedSwitchedRedownloadedAndFlushKeys() {
        val item = ItemEntity(key = "ITEM_A", itemType = "journalArticle", title = "Paper ATT_A")
        val a = attachment("ATT_A", 2, 20)
        val b = attachment("ATT_B", 0, 30)

        val opened = openedPdfSession(
            item = item,
            attachment = a,
            filePath = "/cache/ATT_A.pdf",
            alternateAttachments = listOf(a, b),
            landingPage = 3,
            showTwoPageSpread = false,
            sessionGeneration = 7L
        )
        assertEquals(7L, opened.sessionGeneration)
        assertFalse(opened.hasLanded)
        assertEquals(3, opened.initialPage)

        val reported = pdfSessionAfterPageReport(opened, "ATT_A", 8, 20)!!
        assertEquals(7L, reported.sessionGeneration)
        assertTrue(reported.hasLanded)
        assertEquals(8, reported.activeAttachment.lastReadPage)

        val redownloaded = redownloadedPdfSession(reported, "ATT_A", "/cache/ATT_A_v2.pdf")!!
        assertEquals(7L, redownloaded.sessionGeneration)
        assertEquals(1L, redownloaded.reloadToken)
        assertEquals("/cache/ATT_A_v2.pdf", redownloaded.filePath)

        val pagePlan = PdfSwitchPagePlan(sourcePageIndex = 8, targetInitialPage = 12)
        val switched = switchedPdfSession(
            latestSession = reported,
            targetAttachment = b,
            filePath = "/cache/ATT_B.pdf",
            alternateAttachments = listOf(a, b),
            pagePlan = pagePlan,
            sessionGeneration = 8L
        )
        assertEquals(8L, switched.sessionGeneration)
        assertEquals(12, switched.initialPage)
        assertFalse(switched.hasLanded)
        assertEquals("ATT_B", switched.activeAttachment.key)
        assertEquals(12, resolveSessionLandingPage(switched))

        val switchedDefault = switchedPdfSession(
            latestSession = reported,
            targetAttachment = b,
            filePath = "/cache/ATT_B.pdf",
            alternateAttachments = listOf(a, b),
            pagePlan = pagePlan
        )
        assertEquals(
            "a 5-argument switch keeps the latest session generation",
            7L,
            switchedDefault.sessionGeneration
        )
        assertEquals(12, switchedDefault.initialPage)
        assertFalse(switchedDefault.hasLanded)

        val flushKeyWithGeneration = PdfPageFlushKey("ATT_A", "/cache/ATT_A.pdf", 0L, 7L)
        val flushKeyWithoutGeneration = PdfPageFlushKey("ATT_A", "/cache/ATT_A.pdf", 0L)
        assertEquals(0L, flushKeyWithoutGeneration.sessionGeneration)
        assertTrue(flushKeyWithGeneration != flushKeyWithoutGeneration)
        assertEquals(flushKeyWithGeneration, flushKeyWithGeneration.copy())
    }

    @Test
    fun viewExitFlushIsSuppressedWhenTheViewNeverDispatchedPastItsLandingPage() = runTest {
        assertFalse(shouldFlushViewPdfPageOnExit(0, 3, 0, 3))
        assertTrue(shouldFlushViewPdfPageOnExit(4, 3, 0, 3))
        assertTrue(shouldFlushViewPdfPageOnExit(0, 4, 0, 3))
        assertTrue(shouldFlushViewPdfPageOnExit(0, 3, -1, -1))
        assertFalse(shouldFlushViewPdfPageOnExit(1, 3, 1, 3))
        assertTrue(
            "explicit landing 40 vs persisted Room 0 must flush",
            shouldFlushViewPdfPageOnExit(40, 25, 0, 25)
        )

        val rig = Rig(this)
        val b = attachment("ATT_B", lastReadPage = 0, totalPages = 50)
        val sessionB = session(b, 1L, initialPage = 40, hasLanded = false)
        rig.open(sessionB)
        assertEquals(listOf(40), rig.cards.map { it.pageIndex })

        val close = rig.close(1L, null, false)
        assertTrue(close.accepted)
        assertNull(close.roomWrite)
        assertNull(close.continueReading)

        val exitFlush = rig.report(1L, null, 1L, "ATT_B", 40, 50, false)
        runCurrent()
        advanceUntilIdle()
        assertTrue(exitFlush.accepted)
        assertNotNull(exitFlush.roomWrite)
        assertEquals("ATT_B", exitFlush.roomWrite!!.attachmentKey)
        assertEquals(40, exitFlush.roomWrite!!.lastReadPage)
        assertEquals(50, exitFlush.roomWrite!!.totalPages)
        assertEquals(1L, exitFlush.roomWrite!!.sessionGeneration)
        assertEquals(1L, exitFlush.roomWrite!!.libraryEpoch)
        assertNull(
            "the opening card (gen1, ATT_B, 40, 50) already owns this identity",
            exitFlush.continueReading
        )
        assertEquals(40, rig.coordinator.knownPageFor("ATT_B", 1L))
        assertEquals(40, rig.cards.last().pageIndex)
        assertTrue(rig.cards.none { it.pageIndex == 0 })
        assertEquals(1, rig.writes.size)
        assertEquals(40, rig.writes.single().lastReadPage)
        assertTrue(rig.writes.none { it.lastReadPage == 0 })
    }

    @Test
    fun failedProgressWriteIsRetriedByALaterIdenticalReport() = runTest {
        val coordinator = PdfReadingProgressCoordinator(clock = { testScheduler.currentTime + 1_000L })
        val cards = mutableListOf<ContinueReadingSession>()
        val writes = mutableListOf<PdfProgressWrite>()
        val failures = mutableListOf<Throwable>()
        val failure = IOException("disk full")
        var failFirstWrite = true
        val writer = PdfProgressSerialWriter(
            launch = { block -> backgroundScope.launch { block() } },
            write = { progress ->
                if (failFirstWrite) {
                    failFirstWrite = false
                    throw failure
                }
                writes += progress
            },
            onFailure = { error -> failures += error },
            onWriteFailed = { progress -> coordinator.onProgressWriteFailed(progress) }
        )
        val a = attachment("ATT_A", 4, 20)
        val sessionA = session(a, 1L, initialPage = 4)
        val open = coordinator.onSessionOpened(sessionA, 1L)
        assertTrue(open.accepted)
        open.continueReading?.let { cards += it }

        val report = coordinator.onPageReported(1L, sessionA, 1L, "ATT_A", 8, 20, false)
        assertTrue(report.accepted)
        report.continueReading?.let { cards += it }
        writer.enqueue(report.roomWrite!!)
        runCurrent()
        advanceUntilIdle()

        assertEquals("the failure is reported exactly once", 1, failures.size)
        assertSame(failure, failures.single())
        assertTrue("the failed write is not recorded as success", writes.isEmpty())

        // The close retries the same tuple after onWriteFailed released lastEnqueued[ATT_A].
        val retryClose = coordinator.onSessionClosed(1L, report.updatedSession!!, false)
        assertTrue(retryClose.accepted)
        val retryWrite = retryClose.roomWrite!!
        writer.enqueue(retryWrite)
        runCurrent()
        advanceUntilIdle()

        assertEquals("only the retried write succeeds", 1, writes.size)
        val written = writes.single()
        assertEquals("ATT_A", written.attachmentKey)
        assertEquals(8, written.lastReadPage)
        assertEquals(20, written.totalPages)
        assertEquals(1L, written.sessionGeneration)
        assertEquals(1L, written.libraryEpoch)
        assertEquals("cards end on the reported page", 8, cards.last().pageIndex)

        val again = coordinator.onPageReported(1L, null, 1L, "ATT_A", 8, 20, false)
        assertTrue(again.accepted)
        assertNull("dedup is restored after the retry", again.roomWrite)
        assertNull(again.continueReading)
        advanceUntilIdle()
        assertEquals("a duplicate report must not write again", 1, writes.size)
    }

    @Test
    fun unverifiedOrZeroGenerationSessionNeverRegistersOrCards() = runTest {
        val rig = Rig(this)
        val a = attachment("ATT_A", 4, 20)
        val unverified = rig.open(session(a, 1L, initialPage = 4, openVerified = false))
        val zeroGeneration = rig.open(session(a, 0L, initialPage = 4, openVerified = true))

        assertFalse(unverified.accepted)
        assertEquals(PdfProgressRejection.STALE_SESSION, unverified.rejection)
        assertNull(unverified.continueReading)
        assertFalse(zeroGeneration.accepted)
        assertEquals(PdfProgressRejection.STALE_SESSION, zeroGeneration.rejection)
        assertNull(zeroGeneration.continueReading)
        assertTrue(rig.cards.isEmpty())
        assertTrue(rig.writes.isEmpty())
        assertNull(rig.coordinator.ownerGenerationFor("ATT_A"))
        assertNull(rig.coordinator.knownPageFor("ATT_A", 1L))
    }

    @Test
    fun reportAgainstAnUnverifiedLiveSessionIsRejectedEvenForTheActiveGeneration() = runTest {
        val rig = Rig(this)
        val a = attachment("ATT_A", 4, 20)
        val unverified = session(a, 1L, initialPage = 4, openVerified = false)
        val unregistered = rig.report(1L, unverified, 1L, "ATT_A", 8, 20, false)
        assertFalse(unregistered.accepted)
        assertEquals(PdfProgressRejection.STALE_SESSION, unregistered.rejection)
        assertNull(unregistered.roomWrite)
        assertNull(unregistered.continueReading)
        assertNull(unregistered.updatedSession)

        val sessionA = session(a, 1L, initialPage = 4)
        rig.open(sessionA)
        val rejected = rig.report(1L, sessionA.copy(openVerified = false), 1L, "ATT_A", 8, 20, false)
        assertFalse(rejected.accepted)
        assertEquals(PdfProgressRejection.STALE_SESSION, rejected.rejection)
        assertNull(rejected.roomWrite)
        assertNull(rejected.continueReading)
        assertNull(rejected.updatedSession)
        assertEquals("the accepted truth stays at the opening page", 4, rig.coordinator.knownPageFor("ATT_A", 1L))
        assertEquals("the active session was not modified", 4, rig.coordinator.activePageFor(sessionA))
        assertTrue(rig.writes.isEmpty())
        assertEquals(listOf(4), rig.cards.map { it.pageIndex })

        // A8-L1 negative-page report addendum: a verified live session for the active generation
        // reaches step 5, clamps -3 to 0 and writes the clamped page everywhere.
        val verifiedLive = session(a, 1L, initialPage = 4, openVerified = true)
        val clamped = rig.report(1L, verifiedLive, 1L, "ATT_A", -3, 20, false)
        assertTrue(clamped.accepted)
        assertEquals(0, clamped.updatedSession!!.activeAttachment.lastReadPage)
        assertEquals(0, clamped.roomWrite!!.lastReadPage)
        assertEquals(0, clamped.continueReading!!.pageIndex)
        assertEquals(0, rig.coordinator.knownPageFor("ATT_A", 1L))
    }

    @Test
    fun closingAnUnverifiedSessionLeavesActiveTruthAndCardUntouched() = runTest {
        val rig = Rig(this)
        val a = attachment("ATT_A", 4, 20)
        val sessionA = session(a, 1L, initialPage = 4)
        rig.open(sessionA)

        val unverifiedClose = rig.close(1L, sessionA.copy(openVerified = false), false)
        assertFalse(unverifiedClose.accepted)
        assertEquals(PdfProgressRejection.NO_ACTIVE_SESSION, unverifiedClose.rejection)
        assertNull(unverifiedClose.roomWrite)
        assertNull(unverifiedClose.continueReading)
        assertEquals("the active session is still registered", 1L, rig.coordinator.ownerGenerationFor("ATT_A"))
        assertEquals(4, rig.coordinator.knownPageFor("ATT_A", 1L))
        assertEquals(listOf(4), rig.cards.map { it.pageIndex })

        val report6 = rig.report(1L, sessionA, 1L, "ATT_A", 6, 20, false)
        assertTrue(report6.accepted)
        assertEquals(6, report6.roomWrite!!.lastReadPage)
        runCurrent()
        advanceUntilIdle()
        assertEquals(1, rig.writes.size)
        assertEquals(6, rig.writes.single().lastReadPage)
        assertEquals(listOf(4, 6), rig.cards.map { it.pageIndex })
        assertEquals(6, rig.coordinator.knownPageFor("ATT_A", 1L))

        val dedupClose = rig.close(1L, sessionA.copy(hasLanded = true), false)
        assertTrue(dedupClose.accepted)
        assertNull("the last close must not downgrade or duplicate the write", dedupClose.roomWrite)
        assertNull("the last close must not duplicate the card", dedupClose.continueReading)
        advanceUntilIdle()
        assertEquals(1, rig.writes.size)
        assertEquals(6, rig.writes.single().lastReadPage)
        assertEquals(listOf(4, 6), rig.cards.map { it.pageIndex })
        assertEquals(6, rig.cards.last().pageIndex)
        assertEquals(6, rig.coordinator.knownPageFor("ATT_A", 1L))
    }

    @Test
    fun serialWriterResetDropsQueuedWritesAndAcceptsLaterEnqueues() = runTest {
        val started = mutableListOf<PdfProgressWrite>()
        val written = mutableListOf<PdfProgressWrite>()
        val gate = CompletableDeferred<Unit>()
        val writer = PdfProgressSerialWriter(
            launch = { block -> backgroundScope.launch { block() } },
            write = { progress ->
                started += progress
                gate.await()
                written += progress
            }
        )
        writer.enqueue(progressWrite(epoch = 1L, generation = 1L, key = "ATT_A", page = 4, total = 20))
        runCurrent()
        writer.enqueue(progressWrite(epoch = 1L, generation = 1L, key = "ATT_A", page = 8, total = 20))
        runCurrent()
        assertEquals(
            "the first write started and is suspended on the gate",
            listOf(4),
            started.map { it.lastReadPage }
        )
        assertTrue(written.isEmpty())

        writer.reset()
        gate.complete(Unit)
        runCurrent()
        advanceUntilIdle()
        assertTrue("reset cancels the in-flight write and drops the queued one", written.isEmpty())
        assertEquals("the queued pre-reset write never starts", listOf(4), started.map { it.lastReadPage })

        writer.enqueue(progressWrite(epoch = 1L, generation = 1L, key = "ATT_A", page = 9, total = 20))
        runCurrent()
        advanceUntilIdle()
        assertEquals("only the post-reset write completes", listOf(9), written.map { it.lastReadPage })
        assertEquals(listOf(4, 9), started.map { it.lastReadPage })
    }

    @Test
    fun externalProgressRestoreInvalidatesKnownTruthAndCard() = runTest {
        val rig = Rig(this)

        // (1) Restoring external progress clears truth/lastEnqueued/lastCard; the same page report
        // then produces a fresh room write and card.
        val a = attachment("ATT_A", 4, 20)
        val sessionA = session(a, 1L, initialPage = 4)
        rig.open(sessionA)
        val report8 = rig.report(1L, sessionA, 1L, "ATT_A", 8, 20, false)
        assertTrue(report8.accepted)
        assertNotNull(report8.roomWrite)
        assertEquals(8, report8.continueReading!!.pageIndex)

        rig.coordinator.onExternalProgressRestored()
        assertNull("restore clears known truth for the current epoch", rig.coordinator.knownPageFor("ATT_A", 1L))
        val overlay = rig.coordinator.withKnownPages(listOf(a), 1L)
        assertEquals("ATT_A", overlay.single().key)
        assertEquals("the original attachment page survives an empty overlay", 4, overlay.single().lastReadPage)
        assertEquals(20, overlay.single().totalPages)

        val again8 = rig.report(1L, sessionA, 1L, "ATT_A", 8, 20, false)
        assertTrue(again8.accepted)
        assertNotNull("lastEnqueued was cleared, so the same report writes again", again8.roomWrite)
        assertEquals(8, again8.roomWrite!!.lastReadPage)
        assertNotNull("lastCard was cleared, so the same page emits a card again", again8.continueReading)
        assertEquals(8, again8.continueReading!!.pageIndex)
        advanceUntilIdle()

        // (2) Restoring while an active session exists keeps that session alive.
        val b = attachment("ATT_B", 0, 10)
        val sessionB = session(b, 2L, initialPage = 0)
        rig.open(sessionB, 1L)
        val reportB = rig.report(1L, sessionB, 2L, "ATT_B", 3, 10, false)
        assertTrue(reportB.accepted)
        assertNotNull(reportB.roomWrite)

        rig.coordinator.onExternalProgressRestored()
        assertNull(rig.coordinator.knownPageFor("ATT_B", 1L))
        assertEquals(2L, rig.coordinator.ownerGenerationFor("ATT_B"))

        val reportBAfterRestore = rig.report(1L, sessionB, 2L, "ATT_B", 4, 10, false)
        assertTrue("an active session survives an external restore", reportBAfterRestore.accepted)
        assertEquals(4, reportBAfterRestore.roomWrite!!.lastReadPage)
        assertEquals(4, reportBAfterRestore.continueReading!!.pageIndex)
        assertEquals(4, rig.coordinator.knownPageFor("ATT_B", 1L))
        advanceUntilIdle()

        // (3) With no active session, restore clears the closed tombstone; the closed generation's
        // report is rejected and produces no write or card.
        val c = attachment("ATT_C", 0, 30)
        val sessionC = session(c, 3L, initialPage = 0)
        rig.open(sessionC, 1L)
        val closeC = rig.close(1L, sessionC, false)
        assertTrue(closeC.accepted)
        assertNull(closeC.roomWrite)
        assertNull(closeC.continueReading)
        assertEquals(3L, rig.coordinator.ownerGenerationFor("ATT_C"))

        rig.coordinator.onExternalProgressRestored()
        assertNull("an idle restore clears the closed tombstone", rig.coordinator.ownerGenerationFor("ATT_C"))
        assertNull(rig.coordinator.knownPageFor("ATT_C", 1L))

        val writesBefore = rig.writes.size
        val cardsBefore = rig.cards.size
        val stale9 = rig.report(1L, null, 3L, "ATT_C", 9, 30, false)
        assertFalse(stale9.accepted)
        assertEquals(PdfProgressRejection.STALE_SESSION, stale9.rejection)
        assertNull(stale9.roomWrite)
        assertNull(stale9.continueReading)
        assertNull(stale9.updatedSession)
        advanceUntilIdle()
        assertEquals("the rejected old-generation report adds no write", writesBefore, rig.writes.size)
        assertEquals("the rejected old-generation report adds no card", cardsBefore, rig.cards.size)
        assertNull(rig.coordinator.knownPageFor("ATT_C", 1L))
    }

    @Test
    fun closedTombstoneAcceptsExitFlushWhileAnUnverifiedSessionIsLive() = runTest {
        val rig = Rig(this)
        val a = attachment("ATT_A", 4, 20)
        val sessionA = session(a, 1L, initialPage = 4)
        rig.open(sessionA)
        val liveA = sessionA.copy(hasLanded = true)
        val closeA = rig.close(1L, liveA, false)
        assertTrue(closeA.accepted)
        assertEquals("the closed tombstone owns ATT_A", 1L, rig.coordinator.ownerGenerationFor("ATT_A"))

        val b = attachment("ATT_B", 0, 10)
        val unverifiedB = session(b, 2L, initialPage = 0, openVerified = false)
        val oldAReport = rig.report(1L, unverifiedB, 1L, "ATT_A", 8, 20, false)
        assertTrue(
            "an unverified live session lets the closed tombstone accept the exit flush",
            oldAReport.accepted
        )
        assertNotNull(oldAReport.roomWrite)
        assertEquals("ATT_A", oldAReport.roomWrite!!.attachmentKey)
        assertEquals(8, oldAReport.roomWrite!!.lastReadPage)
        assertEquals(20, oldAReport.roomWrite!!.totalPages)
        assertEquals(1L, oldAReport.roomWrite!!.sessionGeneration)
        assertEquals(1L, oldAReport.roomWrite!!.libraryEpoch)
        assertNotNull(oldAReport.continueReading)
        assertEquals(8, oldAReport.continueReading!!.pageIndex)
        assertNull("the tombstone report does not resurrect a session", oldAReport.updatedSession)
        runCurrent()
        advanceUntilIdle()
        assertEquals(8, rig.writes.last().lastReadPage)
        assertEquals(8, rig.cards.last().pageIndex)

        val closeUnverified = rig.close(1L, unverifiedB, false)
        assertFalse(closeUnverified.accepted)
        assertEquals(PdfProgressRejection.NO_ACTIVE_SESSION, closeUnverified.rejection)
        assertNull(closeUnverified.roomWrite)
        assertNull(closeUnverified.continueReading)
        assertNull(
            "no active session is registered for the unverified live session",
            rig.coordinator.ownerGenerationFor("ATT_B")
        )
        assertEquals("the closed tombstone still owns ATT_A", 1L, rig.coordinator.ownerGenerationFor("ATT_A"))

        val writesBefore = rig.writes.size
        val cardsBefore = rig.cards.size

        val verifiedSameKeyLive = sessionA.copy(hasLanded = true)
        val rejectedSameKey = rig.report(1L, verifiedSameKeyLive, 1L, "ATT_A", 8, 20, false)
        assertFalse(rejectedSameKey.accepted)
        assertEquals(PdfProgressRejection.STALE_SESSION, rejectedSameKey.rejection)
        assertNull(rejectedSameKey.roomWrite)
        assertNull(rejectedSameKey.continueReading)
        assertNull(rejectedSameKey.updatedSession)

        val verifiedOtherKeyLive = session(b, 3L, initialPage = 0, openVerified = true)
        val rejectedOtherKey = rig.report(1L, verifiedOtherKeyLive, 1L, "ATT_A", 8, 20, false)
        assertFalse(rejectedOtherKey.accepted)
        assertEquals(PdfProgressRejection.STALE_SESSION, rejectedOtherKey.rejection)
        assertNull(rejectedOtherKey.roomWrite)
        assertNull(rejectedOtherKey.continueReading)
        assertNull(rejectedOtherKey.updatedSession)

        advanceUntilIdle()
        assertEquals(
            "verified live sessions reject the old tombstone report without writing",
            writesBefore,
            rig.writes.size
        )
        assertEquals(
            "verified live sessions reject the old tombstone report without cards",
            cardsBefore,
            rig.cards.size
        )
        assertEquals(8, rig.coordinator.knownPageFor("ATT_A", 1L))
    }
}
