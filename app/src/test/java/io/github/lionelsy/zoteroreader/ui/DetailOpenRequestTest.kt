package io.github.lionelsy.zoteroreader.ui

import io.github.lionelsy.zoteroreader.ui.ReaderRequestCoordinator.Kind
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * JVM tests for the rule behind a repeated tap on "阅读 PDF / 继续读" (or on a row of the PDF
 * picker) while that PDF is still being opened (quality backlog `detail-settings-2`).
 *
 * The bug: every open began a new request, and beginning a request aborts the download of the one
 * it supersedes. So the second tap for the *same* attachment cancelled the download in flight and
 * started it over from byte zero.
 *
 * The rule is split in two pieces that are free of Android types: the coordinator answers which
 * request is in flight for an attachment ([ReaderRequestCoordinator.inFlightFor]), and
 * [OpenLandingPage] says where that open lands once a repeat request comes in. That the private
 * open in `MainViewModel` asks the coordinator *before* it begins anything is pinned by reading
 * the source in `DetailOpenRequestContractTest`; the abort itself is `ReaderRequestCancellationTest`.
 */
class DetailOpenRequestTest {

    @Test
    fun theOpenInFlightForAnAttachmentIsTheRepeatRequest_theDownloadKeepsRunning() {
        val coordinator = ReaderRequestCoordinator()
        val open = coordinator.begin(Kind.OPEN, "ATTACH")

        val inFlight = coordinator.inFlightFor("ATTACH")

        assertSame("a second tap for the same PDF must be answered by the open already running", open, inFlight)
        assertTrue("that open is still the current request, so nothing was superseded", coordinator.isCurrent(open))
    }

    @Test
    fun nothingIsInFlightForAnotherAttachment_orForNone() {
        val coordinator = ReaderRequestCoordinator()
        coordinator.begin(Kind.OPEN, "ATTACH")

        assertNull("an open for another PDF is not in flight for this one", coordinator.inFlightFor("OTHER"))
        coordinator.reset()
        assertNull("after the reader closed, a tap must start a real open", coordinator.inFlightFor("ATTACH"))
    }

    @Test
    fun anOpenThatSupersededAnotherForTheSameAttachmentIsTheOneInFlight() {
        val coordinator = ReaderRequestCoordinator()
        val first = coordinator.begin(Kind.OPEN, "ATTACH")
        val second = coordinator.begin(Kind.SWITCH, "ATTACH")

        assertSame(coordinator.inFlightFor("ATTACH"), second)
        assertTrue("only the newest request for the attachment is in flight", coordinator.isCurrent(second))
        assertTrue(!coordinator.isCurrent(first))
    }

    @Test
    fun aFinishedOpenIsNotInFlightAnyMore() {
        val coordinator = ReaderRequestCoordinator()
        val open = coordinator.begin(Kind.OPEN, "ATTACH")
        assertTrue(coordinator.finish(open))

        assertNull("a coroutine that has ended is not in flight; the next tap must open again", coordinator.inFlightFor("ATTACH"))
    }

    @Test
    fun aPlainRepeatTapLeavesTheLandingWhereItWas() {
        val landing = OpenLandingPage(initialPage = null)

        landing.refine(null)

        assertNull("no request named a page: the reader lands where the item was last read", landing.page)
    }

    @Test
    fun aRepeatTapThatNamesAPageMovesTheLandingThere() {
        val landing = OpenLandingPage(initialPage = null)

        // "定位" on an annotation tapped while the PDF is still downloading.
        landing.refine(12)

        assertEquals(12, landing.page)
    }

    @Test
    fun aPlainTapAfterANamedOneDoesNotUndoTheNamedPage() {
        val landing = OpenLandingPage(initialPage = null)
        landing.refine(12)

        landing.refine(null)

        assertEquals("the request that named a page keeps it", 12, landing.page)
    }

    @Test
    fun anOpenEndedByCancelIsNotInFlightFromThatMoment_andCanStillPublishNothing() {
        val coordinator = ReaderRequestCoordinator()
        val cancelled = coordinator.begin(Kind.OPEN, "ATTACH")

        // What `cancelAttachmentDownload` does next to cancelling the coroutine: the open is over
        // now, not when a coroutine that is stuck in a blocking read gets round to its `finally`.
        coordinator.inFlightFor("ATTACH")?.let { coordinator.finish(it) }

        assertNull("a tap right after the cancel must not be taken for the cancelled open", coordinator.inFlightFor("ATTACH"))
        assertFalse("and the cancelled coroutine must not publish a session when it does return", coordinator.isCurrent(cancelled))
        val again = coordinator.begin(Kind.OPEN, "ATTACH")
        assertTrue(coordinator.isCurrent(again))
    }

    @Test
    fun theLatestNamedPageWins() {
        val landing = OpenLandingPage(initialPage = 3)

        landing.refine(40)

        assertEquals("the last request the user made is where the reader lands", 40, landing.page)
    }
}
