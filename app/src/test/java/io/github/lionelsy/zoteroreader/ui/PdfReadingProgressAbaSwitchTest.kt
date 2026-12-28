package io.github.lionelsy.zoteroreader.ui

import io.github.lionelsy.zoteroreader.data.db.AttachmentEntity
import io.github.lionelsy.zoteroreader.data.prefs.ContinueReadingSession
import io.github.lionelsy.zoteroreader.domain.PdfDocumentSession
import io.github.lionelsy.zoteroreader.ui.pdf.PdfSwitchPagePlan
import io.github.lionelsy.zoteroreader.ui.pdf.planPdfAttachmentSwitch
import io.github.lionelsy.zoteroreader.ui.pdf.resolvePdfViewerSwitchPage
import io.github.lionelsy.zoteroreader.ui.pdf.resolveSessionLandingPage
import io.github.lionelsy.zoteroreader.ui.pdf.switchedPdfSession
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.TestCoroutineScheduler
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Behaviour tests for the H3-02 reading-progress single source of truth across in-reader
 * attachment switches (A->B->A), stale reports, closed tombstones and the paired-switch
 * page fallback. These tests exercise [PdfReadingProgressCoordinator] and the pure H3-02
 * seams directly on the JVM, without Room, Compose or MainViewModel.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class PdfReadingProgressAbaSwitchTest {

    private fun attachment(key: String, lastReadPage: Int, totalPages: Int): AttachmentEntity =
        AttachmentEntity(
            key = key,
            filename = "$key.pdf",
            contentType = "application/pdf",
            lastReadPage = lastReadPage,
            totalPages = totalPages
        )

    private fun session(
        attachment: AttachmentEntity,
        generation: Long,
        initialPage: Int,
        hasLanded: Boolean,
        itemKey: String = "ITEM_A",
        itemTitle: String = "Paper",
        openVerified: Boolean = true
    ): PdfDocumentSession = PdfDocumentSession(
        itemKey = itemKey,
        itemTitle = itemTitle,
        activeAttachment = attachment,
        filePath = "/cache/${attachment.key}.pdf",
        initialPage = initialPage,
        hasLanded = hasLanded,
        sessionGeneration = generation,
        openVerified = openVerified
    )

    /**
     * Coordinator + FIFO serial writer wired exactly like production: the writer records every
     * accepted Room write, and a write failure releases the coordinator's dedup slot. Card
     * commits are recorded in [cards] the way the ViewModel applies continue-reading records.
     */
    private class Rig(
        scheduler: TestCoroutineScheduler,
        scope: CoroutineScope
    ) {
        val writes = mutableListOf<PdfProgressWrite>()
        val cards = mutableListOf<ContinueReadingSession>()
        val coordinator = PdfReadingProgressCoordinator(clock = { scheduler.currentTime + 1_000L })
        val writer = PdfProgressSerialWriter(
            launch = { block -> scope.launch { block() } },
            write = { writes += it },
            onWriteFailed = { failed -> coordinator.onProgressWriteFailed(failed) }
        )

        fun opened(session: PdfDocumentSession, epoch: Long = 1L): PdfProgressCommit =
            coordinator.onSessionOpened(session, epoch).also { record(it) }

        fun reported(
            epoch: Long,
            liveSession: PdfDocumentSession?,
            generation: Long,
            attachmentKey: String,
            pageIndex: Int,
            totalPages: Int,
            clearingAllData: Boolean = false
        ): PdfProgressCommit = coordinator.onPageReported(
            epoch, liveSession, generation, attachmentKey, pageIndex, totalPages, clearingAllData
        ).also { record(it) }

        fun closed(
            epoch: Long,
            liveSession: PdfDocumentSession?,
            clearingAllData: Boolean = false
        ): PdfProgressCommit =
            coordinator.onSessionClosed(epoch, liveSession, clearingAllData).also { record(it) }

        fun captured(
            epoch: Long,
            clearingAllData: Boolean,
            sourceSessionGeneration: Long,
            sourceAttachmentKey: String,
            capturedPageIndex: Int,
            capturedTotalPages: Int
        ): PdfProgressCommit = coordinator.onSwitchSourceCaptured(
            epoch, clearingAllData, sourceSessionGeneration, sourceAttachmentKey,
            capturedPageIndex, capturedTotalPages
        ).also { record(it) }

        private fun record(commit: PdfProgressCommit) {
            commit.continueReading?.let { cards += it }
        }
    }

    @Test
    fun unpairedAtoBtoAReopensTheSourceAtItsFlushedPageNotTheStaleSiblingSnapshot() = runTest {
        val rig = Rig(testScheduler, backgroundScope)
        val aStale = attachment("ATT_A", lastReadPage = 4, totalPages = 20)
        val b = attachment("ATT_B", lastReadPage = 0, totalPages = 10)
        val sessionA = session(aStale, generation = 1L, initialPage = 4, hasLanded = false)

        val openedA = rig.opened(sessionA, epoch = 1L)
        assertTrue(openedA.accepted)
        assertEquals(4, sessionA.initialPage)

        // Pre-switch flush: page 8 is reported before the switch capture and lands in Room/card.
        val preflush = rig.reported(1L, sessionA, 1L, "ATT_A", 8, 20)
        assertTrue(preflush.accepted)
        preflush.roomWrite?.let(rig.writer::enqueue)
        runCurrent()
        advanceUntilIdle()
        val liveA8 = requireNotNull(preflush.updatedSession)
        assertEquals(8, liveA8.activeAttachment.lastReadPage)
        assertTrue(liveA8.hasLanded)

        val capture = rig.captured(1L, false, 1L, "ATT_A", 8, 20)
        assertTrue(capture.accepted)
        assertNull(capture.roomWrite)

        // The unpaired A->B switch overlays coordinator truth onto the stale sibling snapshot.
        val overlay = rig.coordinator.withKnownPages(listOf(aStale, b), 1L)
        assertEquals(8, overlay.first { it.key == "ATT_A" }.lastReadPage)

        val switchPlan = planPdfAttachmentSwitch(liveA8.activeAttachment, 0)
        val switched = switchedPdfSession(
            latestSession = liveA8,
            targetAttachment = b,
            filePath = "/cache/B.pdf",
            alternateAttachments = overlay,
            pagePlan = switchPlan,
            sessionGeneration = 2L
        )
        val openedB = rig.opened(switched, epoch = 1L)
        assertTrue(openedB.accepted)

        // A late exit flush for the old A session must not write Room or move the B card.
        val oldAFlush = rig.reported(1L, switched, 1L, "ATT_A", 8, 20)
        assertTrue(oldAFlush.accepted)
        assertNull(oldAFlush.roomWrite)
        assertNull(oldAFlush.continueReading)
        assertNull(oldAFlush.updatedSession)
        assertNull(oldAFlush.settlePauseItemKey)

        // The target page resolves from coordinator truth (8), not the stale Room row (4).
        val targetPage = resolvePdfSwitchTargetPage(
            targetPageIsExplicit = false,
            requestedPageIndex = 4,
            coordinatorKnownPage = rig.coordinator.knownPageFor("ATT_A", 1L),
            freshRoomPage = 4
        )
        assertEquals(8, targetPage)

        // Returning to A opens afresh at the resolved page 8, not the stale sibling page 4.
        val freshTarget = attachment("ATT_A", lastReadPage = 4, totalPages = 20)
        val reopened = switchedPdfSession(
            latestSession = switched,
            targetAttachment = freshTarget,
            filePath = "/cache/A.pdf",
            alternateAttachments = listOf(freshTarget),
            pagePlan = PdfSwitchPagePlan(sourcePageIndex = 0, targetInitialPage = targetPage),
            sessionGeneration = 3L
        )
        assertEquals(8, reopened.initialPage)
        assertEquals(8, resolveSessionLandingPage(reopened))
        val openedA3 = rig.opened(reopened, epoch = 1L)
        assertTrue(openedA3.accepted)

        val landedA3 = rig.reported(1L, reopened, 3L, "ATT_A", 8, 20)
        assertTrue(landedA3.accepted)
        landedA3.roomWrite?.let(rig.writer::enqueue)
        runCurrent()
        advanceUntilIdle()

        // The five positions agree: entered 4 -> reported 8 -> Room 8 -> card 8 -> reopen 8.
        val aPageWrites = rig.writes.filter { it.attachmentKey == "ATT_A" }.map { it.lastReadPage }
        assertEquals(listOf(8, 8), aPageWrites)
        val lastWrite = rig.writes.last()
        assertEquals("ATT_A", lastWrite.attachmentKey)
        assertEquals(3L, lastWrite.sessionGeneration)
        assertEquals(8, lastWrite.lastReadPage)
        assertEquals(20, lastWrite.totalPages)
        assertTrue(rig.writes.none { it.lastReadPage == 4 })

        assertEquals("ATT_A", rig.cards.last().attachmentKey)
        assertEquals(8, rig.cards.last().pageIndex)
        val firstBCard = rig.cards.indexOfFirst { it.attachmentKey == "ATT_B" }
        assertTrue("the switched B session publishes its card", firstBCard >= 0)
        assertTrue(
            "no old A page card appears after the B card",
            rig.cards.drop(firstBCard).filter { it.attachmentKey == "ATT_A" }.all { it.pageIndex == 8 }
        )
    }

    @Test
    fun capturedSourcePageWriteCannotOvertakeALaterReportOnTheSerialWriter() = runTest {
        val rig = Rig(testScheduler, backgroundScope)
        val a = attachment("ATT_A", lastReadPage = 4, totalPages = 20)
        val sessionA = session(a, generation = 1L, initialPage = 4, hasLanded = false)
        assertTrue(rig.opened(sessionA, epoch = 1L).accepted)

        val capture = rig.captured(1L, false, 1L, "ATT_A", 4, 20)
        assertTrue(capture.accepted)
        capture.roomWrite?.let(rig.writer::enqueue)
        val report = rig.reported(1L, sessionA, 1L, "ATT_A", 8, 20)
        assertTrue(report.accepted)
        report.roomWrite?.let(rig.writer::enqueue)
        runCurrent()
        advanceUntilIdle()

        // The serial writer keeps FIFO order: the captured source page 4 lands before page 8.
        assertEquals(listOf(4, 8), rig.writes.map { it.lastReadPage })
        assertEquals(8, rig.writes.last().lastReadPage)
        assertEquals("ATT_A", rig.cards.last().attachmentKey)
        assertEquals(8, rig.cards.last().pageIndex)
    }

    @Test
    fun aCapturedSourcePageOlderThanAnAlreadyRecordedReportIsIgnored() = runTest {
        val rig = Rig(testScheduler, backgroundScope)
        val a = attachment("ATT_A", lastReadPage = 4, totalPages = 20)
        val sessionA = session(a, generation = 1L, initialPage = 4, hasLanded = false)
        assertTrue(rig.opened(sessionA, epoch = 1L).accepted)

        val report = rig.reported(1L, sessionA, 1L, "ATT_A", 8, 20)
        assertTrue(report.accepted)
        report.roomWrite?.let(rig.writer::enqueue)
        runCurrent()
        advanceUntilIdle()
        assertEquals(listOf(8), rig.writes.map { it.lastReadPage })

        val capture = rig.captured(1L, false, 1L, "ATT_A", 4, 20)
        capture.roomWrite?.let(rig.writer::enqueue)
        runCurrent()
        advanceUntilIdle()

        assertTrue(capture.accepted)
        assertNull(capture.roomWrite)
        assertEquals(8, rig.coordinator.knownPageFor("ATT_A", 1L))
        assertEquals(listOf("ATT_A" to 8), rig.writes.map { it.attachmentKey to it.lastReadPage })
        assertTrue(rig.writes.none { it.lastReadPage == 4 })
    }

    @Test
    fun staleGenerationReportFromAClosedOrReplacedSessionIsRejected() = runTest {
        val rig = Rig(testScheduler, backgroundScope)
        val a = attachment("ATT_A", lastReadPage = 4, totalPages = 20)
        val a1 = session(a, generation = 1L, initialPage = 4, hasLanded = false)
        val a2 = session(a, generation = 2L, initialPage = 4, hasLanded = false)

        rig.opened(a1, epoch = 1L)
        rig.closed(1L, a1, false)
        rig.opened(a2, epoch = 1L)
        val cardsAfterOpens = rig.cards.toList()

        val oldGeneration = rig.reported(1L, a2, 1L, "ATT_A", 8, 20)
        val unknownGeneration = rig.reported(1L, a2, 99L, "ATT_A", 8, 20)
        val unknownAttachment = rig.reported(1L, a2, 2L, "ATT_X", 8, 20)

        for (commit in listOf(oldGeneration, unknownGeneration, unknownAttachment)) {
            assertFalse(commit.accepted)
            assertNull(commit.roomWrite)
            assertNull(commit.continueReading)
            assertNull(commit.updatedSession)
        }
        assertEquals(PdfProgressRejection.STALE_SESSION, oldGeneration.rejection)
        assertEquals(PdfProgressRejection.STALE_SESSION, unknownGeneration.rejection)
        assertEquals(PdfProgressRejection.STALE_ATTACHMENT, unknownAttachment.rejection)
        assertTrue(rig.writes.isEmpty())
        assertEquals(cardsAfterOpens, rig.cards)

        // M1 (M3-02-2 killer): latest generation for ATT_A is 2 while a stale gen 1 report
        // arrives against a live verified B session; replacing `!=` with `<` would let it
        // fall through to acceptRoomOnlyReport and write/overwrite ATT_A truth with 8.
        val b = attachment("ATT_B", lastReadPage = 0, totalPages = 10)
        val b3 = session(b, generation = 3L, initialPage = 0, hasLanded = false)
        rig.opened(a1, epoch = 1L)
        rig.closed(1L, a1, false)
        rig.opened(a2, epoch = 1L)
        rig.opened(b3, epoch = 1L)
        val writesBefore = rig.writes.toList()
        val cardsBefore = rig.cards.toList()

        val m1Report = rig.reported(1L, b3, 1L, "ATT_A", 8, 20)
        m1Report.roomWrite?.let(rig.writer::enqueue)
        advanceUntilIdle()

        assertFalse(m1Report.accepted)
        assertEquals(PdfProgressRejection.STALE_SESSION, m1Report.rejection)
        assertNull(m1Report.roomWrite)
        assertNull(m1Report.continueReading)
        assertNull(m1Report.updatedSession)
        assertNotEquals(8, rig.coordinator.knownPageFor("ATT_A", 1L))
        assertEquals(4, rig.coordinator.knownPageFor("ATT_A", 1L))
        assertEquals(writesBefore, rig.writes)
        assertEquals(cardsBefore, rig.cards)
    }

    @Test
    fun oldAttachmentReportOnlyPersistsItsOwnRoomProgressAndNeverMovesTheCard() = runTest {
        val rig = Rig(testScheduler, backgroundScope)
        val a = attachment("ATT_A", lastReadPage = 4, totalPages = 20)
        val b = attachment("ATT_B", lastReadPage = 0, totalPages = 10)
        val sessionA = session(a, generation = 1L, initialPage = 4, hasLanded = false)
        val liveB = session(b, generation = 2L, initialPage = 0, hasLanded = false)
        assertTrue(rig.opened(sessionA, epoch = 1L).accepted)
        assertTrue(rig.opened(liveB, epoch = 1L).accepted)

        val aFlush = rig.reported(1L, liveB, 1L, "ATT_A", 8, 20)
        assertTrue(aFlush.accepted)
        val aWrite = requireNotNull(aFlush.roomWrite)
        assertEquals("ATT_A", aWrite.attachmentKey)
        assertEquals(8, aWrite.lastReadPage)
        assertEquals(20, aWrite.totalPages)
        assertNull(aFlush.continueReading)
        assertNull(aFlush.updatedSession)
        assertNull(aFlush.settlePauseItemKey)
        aFlush.roomWrite?.let(rig.writer::enqueue)
        runCurrent()
        advanceUntilIdle()

        val bReport = rig.reported(1L, liveB, 2L, "ATT_B", 3, 10)
        assertTrue(bReport.accepted)
        bReport.roomWrite?.let(rig.writer::enqueue)
        runCurrent()
        advanceUntilIdle()

        assertEquals("ATT_B", rig.cards.last().attachmentKey)
        assertEquals(3, rig.cards.last().pageIndex)
        val lastACard = rig.cards.indexOfLast { it.attachmentKey == "ATT_A" }
        val firstBCard = rig.cards.indexOfFirst { it.attachmentKey == "ATT_B" }
        assertTrue("the old A card only appears before the B card opens", lastACard >= 0 && lastACard < firstBCard)
        assertEquals(
            listOf("ATT_A" to 8, "ATT_B" to 3),
            rig.writes.map { it.attachmentKey to it.lastReadPage }
        )
    }

    @Test
    fun staleLibraryEpochReportAndAfterResetAreRejected() = runTest {
        val rig = Rig(testScheduler, backgroundScope)
        val a = attachment("ATT_A", lastReadPage = 4, totalPages = 20)
        val sessionA = session(a, generation = 1L, initialPage = 4, hasLanded = false)
        assertTrue(rig.opened(sessionA, epoch = 1L).accepted)

        val wrongEpoch = rig.reported(2L, sessionA, 1L, "ATT_A", 8, 20)
        assertFalse(wrongEpoch.accepted)
        assertEquals(PdfProgressRejection.STALE_LIBRARY, wrongEpoch.rejection)

        rig.coordinator.reset()
        val afterResetEpoch1 = rig.reported(1L, sessionA, 1L, "ATT_A", 8, 20)
        val afterResetEpoch2 = rig.reported(2L, sessionA, 1L, "ATT_A", 8, 20)
        for (commit in listOf(afterResetEpoch1, afterResetEpoch2)) {
            assertFalse(commit.accepted)
            assertEquals(PdfProgressRejection.STALE_SESSION, commit.rejection)
        }
        assertNull(rig.coordinator.knownPageFor("ATT_A", 2L))
        assertEquals(listOf(a), rig.coordinator.withKnownPages(listOf(a), 2L))
    }

    @Test
    fun savedPageSwitchPrefersCoordinatorTruthThenFreshRoomThenTheViewerSnapshot() {
        // Explicit annotation pages win over coordinator truth.
        assertEquals(3, resolvePdfSwitchTargetPage(true, 3, 8, 10))
        // A non-explicit target prefers coordinator truth, then the fresh Room row (clamped).
        assertEquals(8, resolvePdfSwitchTargetPage(false, 4, 8, 4))
        assertEquals(10, resolvePdfSwitchTargetPage(false, 4, null, 10))
        assertEquals(0, resolvePdfSwitchTargetPage(false, 4, null, -2))
        // Explicit pages are clamped at 0 and never replaced by a known page 0.
        assertEquals(0, resolvePdfSwitchTargetPage(true, -5, null, 10))
        assertEquals(40, resolvePdfSwitchTargetPage(true, 40, 0, 0))

        // M5: a proven-pair switch transfers page 40 and routes it as an explicit target page;
        // that explicit request is not overridden by a coordinator-known page 0 (M3-02-4).
        // Compose handleSwitchAttachment wiring itself is NOT-RUN-DEVICE; this pure composition
        // pins the explicit route contract.
        val plan = resolvePdfViewerSwitchPage(
            isProvenPair = true,
            sourcePageIndex = 40,
            sourceTotalPages = 25,
            activeRenderer = "R",
            settledRenderer = "R",
            targetSavedPage = 0
        )
        assertTrue(plan.transfersPage)
        assertEquals(40, plan.targetPageIndex)
        assertEquals(
            40,
            resolvePdfSwitchTargetPage(
                targetPageIsExplicit = plan.transfersPage,
                requestedPageIndex = plan.targetPageIndex,
                coordinatorKnownPage = 0,
                freshRoomPage = 0
            )
        )
    }

    @Test
    fun knownPagesOverlayRefreshesOnlyTheCurrentLibraryEpoch() = runTest {
        val coordinator = PdfReadingProgressCoordinator(clock = { testScheduler.currentTime + 1_000L })
        val a = attachment("ATT_A", lastReadPage = 4, totalPages = 20)
        val c = attachment("ATT_C", lastReadPage = 2, totalPages = 5)
        assertTrue(
            coordinator.onSessionOpened(
                session(a, generation = 1L, initialPage = 8, hasLanded = false),
                currentLibraryEpoch = 1L
            ).accepted
        )

        val epoch1 = coordinator.withKnownPages(listOf(a, c), 1L)
        assertEquals(2, epoch1.size)
        assertEquals("ATT_A", epoch1[0].key)
        assertEquals(8, epoch1[0].lastReadPage)
        assertEquals(20, epoch1[0].totalPages)
        assertSame(c, epoch1[1])

        val epoch2 = coordinator.withKnownPages(listOf(a), 2L)
        assertEquals(listOf(a), epoch2)
        assertEquals(4, epoch2.single().lastReadPage)
        assertEquals(20, epoch2.single().totalPages)
    }

    @Test
    fun closedTombstoneOwnsTheExitFlushOnlyForItsGenerationAndAttachment() = runTest {
        val rig = Rig(testScheduler, backgroundScope)
        val a = attachment("ATT_A", lastReadPage = 4, totalPages = 20)
        val sessionA = session(a, generation = 1L, initialPage = 4, hasLanded = false)
        assertTrue(rig.opened(sessionA, epoch = 1L).accepted)
        assertTrue(rig.closed(1L, sessionA, false).accepted)

        val aFlush = rig.reported(1L, null, 1L, "ATT_A", 8, 20)
        assertTrue(aFlush.accepted)

        val bFlush = rig.reported(1L, null, 1L, "ATT_B", 8, 10)
        assertFalse(bFlush.accepted)
        assertEquals(PdfProgressRejection.STALE_ATTACHMENT, bFlush.rejection)

        val secondClose = rig.closed(1L, null, false)
        assertFalse(secondClose.accepted)
        assertEquals(PdfProgressRejection.NO_ACTIVE_SESSION, secondClose.rejection)

        assertEquals(1L, rig.coordinator.ownerGenerationFor("ATT_A"))
        assertNull(rig.coordinator.ownerGenerationFor("ATT_B"))
    }

    @Test
    fun pairedSwitchBackWithinDebounceWindowDoesNotWriteZeroToTarget() = runTest {
        val rig = Rig(testScheduler, backgroundScope)
        val b = attachment("ATT_B", lastReadPage = 0, totalPages = 50)
        val a = attachment("ATT_A", lastReadPage = 4, totalPages = 20)
        val sessionA = session(a, generation = 1L, initialPage = 4, hasLanded = false)
        assertTrue(rig.opened(sessionA, epoch = 1L).accepted)

        val switched = switchedPdfSession(
            latestSession = sessionA,
            targetAttachment = b,
            filePath = "/cache/B.pdf",
            alternateAttachments = listOf(a, b),
            pagePlan = PdfSwitchPagePlan(sourcePageIndex = 8, targetInitialPage = 40),
            sessionGeneration = 2L
        )
        val openedB = rig.opened(switched, epoch = 1L)
        assertTrue(openedB.accepted)
        assertFalse(switched.hasLanded)
        assertEquals(0, switched.activeAttachment.lastReadPage)
        assertEquals(40, rig.coordinator.knownPageFor("ATT_B", 1L))
        assertEquals("ATT_B", rig.cards.last().attachmentKey)
        assertEquals(40, rig.cards.last().pageIndex)

        // A7: before the switched B session has landed, activePageFor falls back to the
        // coordinator truth/landing page 40, never to the stale Room row 0.
        val sourcePageIndex = rig.coordinator.activePageFor(switched)
        val capture = rig.captured(1L, false, 2L, "ATT_B", sourcePageIndex, 50)
        capture.roomWrite?.let(rig.writer::enqueue)
        runCurrent()
        advanceUntilIdle()

        assertEquals(40, sourcePageIndex)
        assertTrue(capture.accepted)
        val capturedWrite = requireNotNull(capture.roomWrite)
        assertEquals(40, capturedWrite.lastReadPage)
        assertEquals(1L, capturedWrite.libraryEpoch)
        assertEquals(2L, capturedWrite.sessionGeneration)
        assertEquals("ATT_B", capturedWrite.attachmentKey)
        assertEquals(50, capturedWrite.totalPages)
        assertEquals(1_000L, capturedWrite.lastOpenedAt)
        assertTrue(rig.writes.none { it.lastReadPage == 0 })
        val lastWrite = rig.writes.last()
        assertEquals("ATT_B", lastWrite.attachmentKey)
        assertEquals(40, lastWrite.lastReadPage)
        assertEquals(50, lastWrite.totalPages)
        assertEquals(40, rig.coordinator.knownPageFor("ATT_B", 1L))
        assertEquals(40, rig.coordinator.withKnownPages(listOf(b), 1L).single().lastReadPage)
    }
}
