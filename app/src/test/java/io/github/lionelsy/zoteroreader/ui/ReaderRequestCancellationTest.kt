package io.github.lionelsy.zoteroreader.ui

import io.github.lionelsy.zoteroreader.data.db.AttachmentEntity
import io.github.lionelsy.zoteroreader.domain.PdfDocumentSession
import io.github.lionelsy.zoteroreader.ui.ReaderRequestCoordinator.Kind
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Regression tests for the *cancelled* switch/open attempt.
 *
 * The failing sequence this pins: the user starts switching A->B, cancels, then starts A->C. B's
 * blocking download may still return later. That stale attempt must not
 * - clear C's overlay (`clearProgress`/`finish` of B must be rejected),
 * - publish B's own progress,
 * - commit B's session.
 *
 * The first half drives [ReaderRequestCoordinator] (the production single-owner token). The second
 * half drives the production cancellation, switch, commit and open-publication flows with
 * callbacks, proving the ViewModel re-checks the token and clear epoch around the IO hop and
 * before writing the session rather than relying on `Job.cancel()` alone.
 */
class ReaderRequestCancellationTest {

    private fun attachment(key: String, lastReadPage: Int = 0): AttachmentEntity = AttachmentEntity(
        key = key,
        filename = "$key.pdf",
        contentType = "application/pdf",
        lastReadPage = lastReadPage
    )

    private fun session(
        itemKey: String = "ITEM_A",
        active: AttachmentEntity
    ): PdfDocumentSession = PdfDocumentSession(
        itemKey = itemKey,
        itemTitle = "Paper",
        activeAttachment = active,
        filePath = "/${active.key}.pdf"
    )

    // ------------------------------------------------------------------
    // Pure coordinator semantics
    // ------------------------------------------------------------------

    @Test
    fun cancelledSwitchCannotClearTheReplacementProgress() {
        val coordinator = ReaderRequestCoordinator()
        val b = coordinator.begin(Kind.SWITCH, "B")
        assertTrue(coordinator.publishProgress(b, "B"))

        // cancelPdfAttachmentSwitch(): invalidate first, then clear the overlay.
        assertEquals(b, coordinator.reset())
        assertNull(coordinator.snapshot().progressTargetKey)

        val c = coordinator.begin(Kind.SWITCH, "C")
        assertTrue(coordinator.publishProgress(c, "C"))

        assertFalse("cancelled B may not publish progress", coordinator.publishProgress(b, "B"))
        assertFalse("cancelled B may not clear C's progress", coordinator.clearProgress(b))
        assertFalse("cancelled B may not finish C's attempt", coordinator.finish(b))
        assertEquals("C", coordinator.snapshot().progressTargetKey)
        assertTrue(coordinator.isCurrent(c))
    }

    @Test
    fun cancelledOpenCannotCommitALateSession() {
        val coordinator = ReaderRequestCoordinator()
        val cancelledOpen = coordinator.begin(Kind.OPEN, "A")

        coordinator.reset()
        val nextOpen = coordinator.begin(Kind.OPEN, "B")

        assertFalse("closing the reader invalidates the old open", coordinator.isCurrent(cancelledOpen))
        assertTrue(coordinator.isCurrent(nextOpen))
        assertFalse(
            "a late return from the cancelled open must be discarded",
            coordinator.finish(cancelledOpen)
        )
        assertTrue("the replacement open must stay current", coordinator.isCurrent(nextOpen))
    }

    @Test
    fun cancelledSwitchCannotPublishProgressAfterTheReplacementBegan() {
        val coordinator = ReaderRequestCoordinator()
        val b = coordinator.begin(Kind.SWITCH, "B")
        coordinator.reset()
        coordinator.begin(Kind.SWITCH, "C")

        assertFalse(coordinator.publishProgress(b, "B"))
        assertNull("the cancelled attempt must not recreate an overlay", coordinator.snapshot().progressTargetKey)
    }

    @Test
    fun cancellationReturnsTheAttachmentKeyNeededToStopTheBlockingDownload() {
        val coordinator = ReaderRequestCoordinator()
        coordinator.begin(Kind.SWITCH, "TARGET_KEY")

        val cancelled = coordinator.reset()
        assertNotNull(cancelled)
        assertEquals("TARGET_KEY", cancelled?.attachmentKey)
        assertNull(coordinator.currentRequest())

        // Cancelling again (e.g. close after cancel) is safe and performs no download cancel.
        assertNull(coordinator.reset())
    }

    @Test
    fun cancelledAttemptCannotBeResurrectedByANewTokenOfTheSameTarget() {
        val coordinator = ReaderRequestCoordinator()
        val first = coordinator.begin(Kind.SWITCH, "B")
        coordinator.reset()

        val retry = coordinator.begin(Kind.SWITCH, "B")
        assertFalse(coordinator.isCurrent(first))
        assertTrue(coordinator.isCurrent(retry))
        assertTrue("a retry must be a distinct attempt", retry.id > first.id)
    }

    // ------------------------------------------------------------------
    // Cancellation / commit / open publication flows
    // ------------------------------------------------------------------

    @Test
    fun cancelInvalidatesTheAttemptBeforeClearingTheOverlayAndCancelsTheDownload() {
        val coordinator = ReaderRequestCoordinator()
        val request = coordinator.begin(Kind.SWITCH, "TARGET_KEY")
        assertTrue(coordinator.publishProgress(request, "TARGET_KEY"))

        val events = mutableListOf<String>()
        var cancelledKey: String? = null
        var oldStillCurrentWhenJobCancelled = true
        var oldStillCurrentWhenDownloadCancelled = true

        cancelPdfSwitchRequest(
            readerCoordinator = coordinator,
            cancelJob = {
                events += "cancelJob"
                oldStillCurrentWhenJobCancelled = coordinator.isCurrent(request)
            },
            cancelDownload = { cancelled ->
                events += "cancelDownload"
                cancelledKey = cancelled?.attachmentKey
                oldStillCurrentWhenDownloadCancelled = coordinator.isCurrent(request)
            },
            clearOverlay = {
                events += "clearOverlay"
                assertFalse(
                    "a late attempt cannot clear progress after invalidation",
                    coordinator.clearProgress(request)
                )
            }
        )

        assertEquals(listOf("cancelJob", "cancelDownload", "clearOverlay"), events)
        assertEquals("the download is cancelled by the superseded request's key", "TARGET_KEY", cancelledKey)
        assertFalse("the token is invalidated before the job is cancelled", oldStillCurrentWhenJobCancelled)
        assertFalse("the token is invalidated before the download is cancelled", oldStillCurrentWhenDownloadCancelled)
        assertNull(coordinator.currentRequest())
        assertNull(coordinator.snapshot().progressTargetKey)

        val replacement = coordinator.begin(Kind.SWITCH, "C")
        assertTrue(coordinator.publishProgress(replacement, "C"))
        assertFalse("the invalidated switch cannot touch the replacement's progress", coordinator.clearProgress(request))
        assertFalse("the invalidated switch cannot finish the replacement", coordinator.finish(request))
        assertEquals("C", coordinator.snapshot().progressTargetKey)
        assertTrue(coordinator.isCurrent(replacement))
    }

    @Test
    fun commitRechecksOwnershipBeforeDuringAndAfterTheIoHop() = runTest {
        val source = session(active = attachment("SOURCE", lastReadPage = 12))
        val alternates = listOf(attachment("ALT"))

        // A token already superseded before the IO hop never even reads or refreshes.
        val staleCoordinator = ReaderRequestCoordinator()
        val staleRequest = staleCoordinator.begin(Kind.SWITCH, "TARGET")
        staleCoordinator.begin(Kind.SWITCH, "NEWER")
        var reads = 0
        var refreshes = 0
        var clears = 0
        var writes = 0
        val staleResult = commitSwitchedSessionWhenStillCurrent(
            readerCoordinator = staleCoordinator,
            request = staleRequest,
            sourceSession = source,
            refreshAlternates = { refreshes++; alternates },
            readSession = { reads++; source },
            clearProgress = { clears++ },
            writeSession = { _, _ -> writes++ }
        )
        assertFalse(staleResult)
        assertEquals(0, reads)
        assertEquals(0, refreshes)
        assertEquals(0, clears)
        assertEquals(0, writes)

        // The live session changed to another source before the IO hop.
        val changedCoordinator = ReaderRequestCoordinator()
        val changedRequest = changedCoordinator.begin(Kind.SWITCH, "TARGET")
        var changedRefreshes = 0
        var changedClears = 0
        var changedWrites = 0
        val changedBeforeIo = commitSwitchedSessionWhenStillCurrent(
            readerCoordinator = changedCoordinator,
            request = changedRequest,
            sourceSession = source,
            refreshAlternates = { changedRefreshes++; alternates },
            readSession = { session(active = attachment("OTHER")) },
            clearProgress = { changedClears++ },
            writeSession = { _, _ -> changedWrites++ }
        )
        assertFalse(changedBeforeIo)
        assertEquals(0, changedRefreshes)
        assertEquals(0, changedClears)
        assertEquals(0, changedWrites)

        // A newer request won while the IO hop was running.
        val supersededCoordinator = ReaderRequestCoordinator()
        val supersededRequest = supersededCoordinator.begin(Kind.SWITCH, "TARGET")
        var supersededClears = 0
        var supersededWrites = 0
        val supersededDuringIo = commitSwitchedSessionWhenStillCurrent(
            readerCoordinator = supersededCoordinator,
            request = supersededRequest,
            sourceSession = source,
            refreshAlternates = {
                supersededCoordinator.begin(Kind.SWITCH, "NEWER")
                alternates
            },
            readSession = { source },
            clearProgress = { supersededClears++ },
            writeSession = { _, _ -> supersededWrites++ }
        )
        assertFalse(supersededDuringIo)
        assertEquals(0, supersededClears)
        assertEquals(0, supersededWrites)

        // The source attachment changed while the IO hop was running.
        val replacedCoordinator = ReaderRequestCoordinator()
        val replacedRequest = replacedCoordinator.begin(Kind.SWITCH, "TARGET")
        var liveAfterIo = source
        var replacedClears = 0
        var replacedWrites = 0
        val sourceChangedDuringIo = commitSwitchedSessionWhenStillCurrent(
            readerCoordinator = replacedCoordinator,
            request = replacedRequest,
            sourceSession = source,
            refreshAlternates = {
                liveAfterIo = session(active = attachment("OTHER"))
                alternates
            },
            readSession = { liveAfterIo },
            clearProgress = { replacedClears++ },
            writeSession = { _, _ -> replacedWrites++ }
        )
        assertFalse(sourceChangedDuringIo)
        assertEquals(0, replacedClears)
        assertEquals(0, replacedWrites)

        // The still-current request clears its progress and only then writes the session.
        val coordinator = ReaderRequestCoordinator()
        val request = coordinator.begin(Kind.SWITCH, "TARGET")
        val events = mutableListOf<String>()
        var writtenSession: PdfDocumentSession? = null
        var writtenAlternates: List<AttachmentEntity>? = null
        val committed = commitSwitchedSessionWhenStillCurrent(
            readerCoordinator = coordinator,
            request = request,
            sourceSession = source,
            refreshAlternates = { events += "refresh"; alternates },
            readSession = { source },
            clearProgress = { events += "clear" },
            writeSession = { latest, refreshed ->
                events += "write"
                writtenSession = latest
                writtenAlternates = refreshed
            }
        )
        assertTrue(committed)
        assertEquals(listOf("refresh", "clear", "write"), events)
        assertSame(source, writtenSession)
        assertEquals(alternates, writtenAlternates)
    }

    @Test
    fun supersededSwitchCannotClearProgressBeforeCommitting() = runTest {
        val staleEpochCoordinator = ReaderRequestCoordinator()
        val staleEpochRequest = staleEpochCoordinator.begin(Kind.SWITCH, "B")
        assertTrue(staleEpochCoordinator.publishProgress(staleEpochRequest, "B"))
        var staleClears = 0
        var staleCommits = 0
        val staleEpochResult = afterSwitchDownloadReturns(
            isStaleEpoch = { true },
            readerCoordinator = staleEpochCoordinator,
            request = staleEpochRequest,
            clearProgress = { staleClears++ },
            onCurrent = { staleCommits++ }
        )
        assertFalse(staleEpochResult)
        assertEquals("a stale clear epoch must not clear the overlay", 0, staleClears)
        assertEquals("a stale clear epoch must not commit the session", 0, staleCommits)

        val coordinator = ReaderRequestCoordinator()
        val old = coordinator.begin(Kind.SWITCH, "B")
        assertTrue(coordinator.publishProgress(old, "B"))
        val replacement = coordinator.begin(Kind.SWITCH, "C")
        assertTrue(coordinator.publishProgress(replacement, "C"))
        var oldClears = 0
        var oldCommits = 0
        val supersededResult = afterSwitchDownloadReturns(
            isStaleEpoch = { false },
            readerCoordinator = coordinator,
            request = old,
            clearProgress = { oldClears++ },
            onCurrent = { oldCommits++ }
        )
        assertFalse(supersededResult)
        assertEquals("a superseded switch must not touch the new attempt's progress", 0, oldClears)
        assertEquals("a superseded switch must not commit", 0, oldCommits)
        assertEquals("C", coordinator.snapshot().progressTargetKey)

        val currentCoordinator = ReaderRequestCoordinator()
        val current = currentCoordinator.begin(Kind.SWITCH, "B")
        assertTrue(currentCoordinator.publishProgress(current, "B"))
        val events = mutableListOf<String>()
        val currentResult = afterSwitchDownloadReturns(
            isStaleEpoch = { false },
            readerCoordinator = currentCoordinator,
            request = current,
            clearProgress = {
                events += "clear"
                assertTrue(currentCoordinator.clearProgress(current))
            },
            onCurrent = { events += "commit" }
        )
        assertTrue(currentResult)
        assertEquals(
            "the current switch clears its progress before committing",
            listOf("clear", "commit"),
            events
        )
        assertNull(currentCoordinator.snapshot().progressTargetKey)
    }

    @Test
    fun beginningARequestAbortsThePreviousDownloadBeforeTakingOwnership() {
        val coordinator = ReaderRequestCoordinator()
        val previous = coordinator.begin(Kind.SWITCH, "OLD_KEY")
        val events = mutableListOf<String>()
        var oldStillCurrentDuringCancel = false
        var oldStillCurrentBeforeBegin = false

        val request = beginReaderRequestWithAbort(
            readerCoordinator = coordinator,
            kind = Kind.OPEN,
            attachmentKey = "NEW_KEY",
            cancelPreviousDownload = { cancelled ->
                events += "cancel:${cancelled.attachmentKey}"
                oldStillCurrentDuringCancel = coordinator.isCurrent(previous) && cancelled == previous
            },
            beforeBegin = {
                events += "cleanup"
                oldStillCurrentBeforeBegin = coordinator.isCurrent(previous)
            }
        )

        assertEquals(listOf("cancel:OLD_KEY", "cleanup"), events)
        assertTrue("the old download is cancelled before a new owner begins", oldStillCurrentDuringCancel)
        assertTrue("ownership changes only after cleanup", oldStillCurrentBeforeBegin)
        assertFalse(coordinator.isCurrent(previous))
        assertTrue("the returned token is the new current request", coordinator.isCurrent(request))
        assertEquals("NEW_KEY", request.attachmentKey)
        assertEquals(Kind.OPEN, request.kind)

        val freshCoordinator = ReaderRequestCoordinator()
        var cancellations = 0
        val fresh = beginReaderRequestWithAbort(
            readerCoordinator = freshCoordinator,
            kind = Kind.SWITCH,
            attachmentKey = "FIRST",
            cancelPreviousDownload = { cancellations++ }
        )
        assertEquals("no previous request means no download cancel", 0, cancellations)
        assertTrue(freshCoordinator.isCurrent(fresh))
        assertEquals("FIRST", fresh.attachmentKey)
    }

    @Test
    fun cancelledOpenCannotClearProgressOrWriteASessionAfterTheDownload() = runTest {
        val freshAttachment = attachment("FRESH")
        val alternates = listOf(attachment("ALT"))

        // The open was superseded before the download returned.
        val supersededCoordinator = ReaderRequestCoordinator()
        val supersededRequest = supersededCoordinator.begin(Kind.OPEN, "A")
        supersededCoordinator.begin(Kind.OPEN, "B")
        var supersededRefreshes = 0
        var supersededClears = 0
        var supersededWrites = 0
        val superseded = publishOpenedPdfSessionFlow(
            readerCoordinator = supersededCoordinator,
            request = supersededRequest,
            isStaleEpoch = { false },
            refreshAttachment = { supersededRefreshes++; freshAttachment },
            refreshAlternates = { alternates },
            clearProgress = { supersededClears++ },
            markFailedKey = {},
            writeSession = { _, _ -> supersededWrites++ }
        )
        assertFalse(superseded)
        assertEquals(0, supersededRefreshes)
        assertEquals("a superseded open must not clear the overlay", 0, supersededClears)
        assertEquals("a superseded open must not write a session", 0, supersededWrites)

        // A clear started before the download returned.
        val staleEpochCoordinator = ReaderRequestCoordinator()
        val staleEpochRequest = staleEpochCoordinator.begin(Kind.OPEN, "A")
        var staleEpochRefreshes = 0
        var staleEpochClears = 0
        var staleEpochWrites = 0
        val staleEpoch = publishOpenedPdfSessionFlow(
            readerCoordinator = staleEpochCoordinator,
            request = staleEpochRequest,
            isStaleEpoch = { true },
            refreshAttachment = { staleEpochRefreshes++; freshAttachment },
            refreshAlternates = { alternates },
            clearProgress = { staleEpochClears++ },
            markFailedKey = {},
            writeSession = { _, _ -> staleEpochWrites++ }
        )
        assertFalse(staleEpoch)
        assertEquals(0, staleEpochRefreshes)
        assertEquals("a stale clear epoch must not clear the overlay", 0, staleEpochClears)
        assertEquals("a stale clear epoch must not write a session", 0, staleEpochWrites)

        // The clear epoch expires while the blocking refresh runs.
        val expiringCoordinator = ReaderRequestCoordinator()
        val expiringRequest = expiringCoordinator.begin(Kind.OPEN, "A")
        var expired = false
        var expiredClears = 0
        var expiredWrites = 0
        val expiredDuringRefresh = publishOpenedPdfSessionFlow(
            readerCoordinator = expiringCoordinator,
            request = expiringRequest,
            isStaleEpoch = { expired },
            refreshAttachment = {
                expired = true
                freshAttachment
            },
            refreshAlternates = { alternates },
            clearProgress = { expiredClears++ },
            markFailedKey = {},
            writeSession = { _, _ -> expiredWrites++ }
        )
        assertFalse(expiredDuringRefresh)
        assertEquals(0, expiredClears)
        assertEquals(0, expiredWrites)

        // A newer request starts while the blocking refresh runs.
        val replacedCoordinator = ReaderRequestCoordinator()
        val replacedRequest = replacedCoordinator.begin(Kind.OPEN, "A")
        var replacedClears = 0
        var replacedWrites = 0
        val replacedDuringRefresh = publishOpenedPdfSessionFlow(
            readerCoordinator = replacedCoordinator,
            request = replacedRequest,
            isStaleEpoch = { false },
            refreshAttachment = {
                replacedCoordinator.begin(Kind.OPEN, "B")
                freshAttachment
            },
            refreshAlternates = { alternates },
            clearProgress = { replacedClears++ },
            markFailedKey = {},
            writeSession = { _, _ -> replacedWrites++ }
        )
        assertFalse(replacedDuringRefresh)
        assertEquals(0, replacedClears)
        assertEquals(0, replacedWrites)

        // The still-current open clears progress, marks the target, then writes the session.
        val coordinator = ReaderRequestCoordinator()
        val request = coordinator.begin(Kind.OPEN, "A")
        val events = mutableListOf<String>()
        var writtenAttachment: AttachmentEntity? = null
        var writtenAlternates: List<AttachmentEntity>? = null
        val published = publishOpenedPdfSessionFlow(
            readerCoordinator = coordinator,
            request = request,
            isStaleEpoch = { false },
            refreshAttachment = {
                events += "refreshAttachment"
                freshAttachment
            },
            refreshAlternates = {
                events += "refreshAlternates"
                alternates
            },
            clearProgress = { events += "clearProgress" },
            markFailedKey = { key -> events += "markFailed:$key" },
            writeSession = { attachmentValue, alternatesValue ->
                events += "write:${attachmentValue.key}"
                writtenAttachment = attachmentValue
                writtenAlternates = alternatesValue
            }
        )
        assertTrue(published)
        assertEquals(
            listOf(
                "refreshAttachment",
                "refreshAlternates",
                "clearProgress",
                "markFailed:FRESH",
                "write:FRESH"
            ),
            events
        )
        assertSame(freshAttachment, writtenAttachment)
        assertEquals(alternates, writtenAlternates)
    }

    @Test
    fun closingTheReaderInvalidatesTheAttemptAndDropsTheSession() {
        val coordinator = ReaderRequestCoordinator()
        val active = coordinator.begin(Kind.OPEN, "TARGET_KEY")
        val events = mutableListOf<String>()
        var oldStillCurrentWhenJobsCancelled = true
        var cancelledRequest: ReaderRequestCoordinator.Request? = null
        var sessionCleared = false

        closePdfReaderRequest(
            readerCoordinator = coordinator,
            cancelJobs = {
                events += "cancelJobs"
                oldStillCurrentWhenJobsCancelled = coordinator.isCurrent(active)
            },
            cancelDownload = { request ->
                events += "cancelDownload"
                cancelledRequest = request
            },
            clearSession = {
                events += "clearSession"
                sessionCleared = true
                assertNull("the token is gone before the session is cleared", coordinator.currentRequest())
            }
        )

        assertEquals(listOf("cancelJobs", "cancelDownload", "clearSession"), events)
        assertFalse("the token is invalidated first", oldStillCurrentWhenJobsCancelled)
        assertEquals(
            "the download is cancelled by the active request's attachment key",
            "TARGET_KEY",
            cancelledRequest?.attachmentKey
        )
        assertTrue(sessionCleared)
        assertNull(coordinator.currentRequest())
        assertNull(coordinator.snapshot().progressTargetKey)
        assertFalse("a late completion cannot resurrect the closed reader", coordinator.isCurrent(active))
        assertFalse(coordinator.finish(active))
        assertFalse(coordinator.clearProgress(active))

        val noRequestCoordinator = ReaderRequestCoordinator()
        var noRequestCancelledWrongly = false
        var noRequestSessionCleared = false
        closePdfReaderRequest(
            readerCoordinator = noRequestCoordinator,
            cancelJobs = {},
            cancelDownload = { request -> noRequestCancelledWrongly = request != null },
            clearSession = { noRequestSessionCleared = true }
        )
        assertFalse(noRequestCancelledWrongly)
        assertTrue(noRequestSessionCleared)
    }
}
