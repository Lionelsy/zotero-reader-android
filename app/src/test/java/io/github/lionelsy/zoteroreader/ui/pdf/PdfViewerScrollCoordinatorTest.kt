package io.github.lionelsy.zoteroreader.ui.pdf

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * JVM behaviour tests for the reader's single-conversion scroll state machine (P2-20).
 *
 * Ready-landing, two-page/single-page mode flips and explicit jumps share one coordinator so a
 * row that was laid out in one mode is never converted again as if it belonged to the previous
 * mode. The tests drive the frozen state machine (DESIGN-A §2.4, §3.3, §3.5, §5.4) directly with
 * interned renderer tokens, and pair identity/settlement assertions with the existing production
 * persistence gates (`resolvePdfViewerLanding`, `shouldPersistPdfProgress`, `flushLivePdfPage`,
 * `resolveCurrentPageIndex`).
 */
class PdfViewerScrollCoordinatorTest {

    private companion object {
        const val N20 = 20
        const val D7 = 7
    }

    private fun coordinator(initialMode: Boolean = false): PdfViewerScrollCoordinator<String> =
        PdfViewerScrollCoordinator<String>(initialMode)

    private fun ready(
        c: PdfViewerScrollCoordinator<String>,
        renderer: String,
        destinationPage: Int,
        pageCount: Int,
        mode: Boolean
    ): PdfLandingScrollPlan<String> =
        c.onRendererReady(renderer, destinationPage, pageCount, mode)
            ?: error("expected a landing plan for renderer=$renderer destination=$destinationPage n=$pageCount mode=$mode")

    @Test
    fun firstLandingScrollsToDestinationRowAndSettlesOnlyAfterCompletion() {
        val c = coordinator(initialMode = false)
        val plan = ready(c, "R", D7, N20, mode = false)

        assertEquals("renderer token", "R", plan.rendererToken)
        assertEquals("destination page", D7, plan.destinationPage)
        assertEquals("target row", D7, plan.targetRow)
        assertEquals("anchor page", D7, plan.anchorPage)
        assertEquals("active renderer becomes the ready one", "R", c.activeRendererToken())
        assertNull("not settled before the landing scroll completes", c.settledRendererToken())
        assertFalse(
            "an unsettled renderer may not persist progress",
            shouldPersistPdfProgress(N20, c.activeRendererToken(), c.settledRendererToken())
        )

        assertEquals(
            "landing completion returns the settled renderer",
            "R",
            c.onLandingScrollCompleted(plan.attemptId)
        )
        assertEquals("settled renderer", "R", c.settledRendererToken())
        assertSame(
            "settled and active are the same renderer instance",
            c.activeRendererToken(),
            c.settledRendererToken()
        )
        assertTrue(
            "the settled renderer may persist progress",
            shouldPersistPdfProgress(N20, c.activeRendererToken(), c.settledRendererToken())
        )
    }

    @Test
    fun firstLandingInSpreadPreservesAnOddDestinationAnchor() {
        val c = coordinator(initialMode = true)
        val plan = ready(c, "R", D7, N20, mode = true)

        assertEquals("destination page", D7, plan.destinationPage)
        assertEquals("spread row of page 7", 3, plan.targetRow)
        assertEquals("odd anchor preserved", D7, plan.anchorPage)
        assertEquals("landing completion settles", "R", c.onLandingScrollCompleted(plan.attemptId))
        assertEquals("settled renderer", "R", c.settledRendererToken())
        assertEquals(
            "the odd anchor still resolves to page 7 in its spread row",
            D7,
            resolveCurrentPageIndex(
                centeredRowIndex = 3,
                pageCount = N20,
                isTwoPageSpread = true,
                anchorPageIndex = D7
            )
        )
    }

    @Test
    fun sameFrameReadyAndEnteringSpreadDoesNotConvertTheLandingRowAgain() {
        val c = coordinator(initialMode = false)
        // The landing is already computed in the new spread mode (same recomposition as Ready).
        val landing = ready(c, "R", D7, N20, mode = true)
        assertEquals("landing row in spread mode", 3, landing.targetRow)
        assertEquals("landing anchor", D7, landing.anchorPage)

        val modePlan = c.onModeChanged(
            newMode = true,
            centeredRowIndex = 3,
            pageCount = N20,
            anchorPage = D7
        )
        assertNull("same-frame mode event must not convert the landing row again", modePlan)
        assertTrue("layout mode is the landed spread mode", c.layoutMode)

        assertEquals("landing still settles", "R", c.onLandingScrollCompleted(landing.attemptId))
        assertEquals("settled renderer", "R", c.settledRendererToken())
        assertEquals(
            "destination page survives the same-frame flip",
            D7,
            resolveCurrentPageIndex(
                centeredRowIndex = landing.targetRow,
                pageCount = N20,
                isTwoPageSpread = true,
                anchorPageIndex = landing.anchorPage
            )
        )

        // A repeated same-mode event after landing completion is still a no-op.
        assertNull(
            "same-mode event after landing completion does not scroll",
            c.onModeChanged(
                newMode = true,
                centeredRowIndex = 3,
                pageCount = N20,
                anchorPage = D7
            )
        )
    }

    @Test
    fun sameFrameReadyAndLeavingSpreadDoesNotConvertTheLandingRowAgain() {
        val c = coordinator(initialMode = true)
        // The landing is already computed in the new single-page mode.
        val landing = ready(c, "R", D7, N20, mode = false)
        assertEquals("landing row in single-page mode", D7, landing.targetRow)
        assertEquals("landing anchor", D7, landing.anchorPage)

        assertNull(
            "same-frame event leaving spread must not double-convert the landing row",
            c.onModeChanged(
                newMode = false,
                centeredRowIndex = D7,
                pageCount = N20,
                anchorPage = D7
            )
        )
        assertFalse("layout mode is the landed single-page mode", c.layoutMode)
        assertEquals(
            "destination page survives the same-frame flip",
            D7,
            resolveCurrentPageIndex(
                centeredRowIndex = D7,
                pageCount = N20,
                isTwoPageSpread = false,
                anchorPageIndex = D7
            )
        )
        assertEquals("landing still settles", "R", c.onLandingScrollCompleted(landing.attemptId))
        assertEquals("settled renderer", "R", c.settledRendererToken())
    }

    @Test
    fun sameFrameReadyWithTransferredPageMapsAndLandsExactlyOnce() {
        val transfer = PageTransferState(
            targetAttachmentKey = "BI",
            sourcePageIndex = 5,
            sourceTotalPages = 10
        )
        val landing = resolvePdfViewerLanding(
            initialPage = 5,
            totalPages = N20,
            pendingTransfer = transfer,
            targetAttachmentKey = "BI"
        )
        assertEquals("transfer is consumed for its target", transfer, landing.transfer)
        assertEquals("mapped destination page", 11, landing.pageIndex)

        val c = coordinator(initialMode = false)
        val plan = ready(c, "R", landing.pageIndex, N20, mode = true)
        assertEquals("destination page", 11, plan.destinationPage)
        assertEquals("spread row", 5, plan.targetRow)
        assertEquals("anchor", 11, plan.anchorPage)

        assertNull(
            "same-frame mode event does not re-convert the mapped landing",
            c.onModeChanged(
                newMode = true,
                centeredRowIndex = 5,
                pageCount = N20,
                anchorPage = 11
            )
        )
        assertEquals(
            "the mapped page 11 is kept, not the unmapped source page 5",
            11,
            resolveCurrentPageIndex(
                centeredRowIndex = 5,
                pageCount = N20,
                isTwoPageSpread = true,
                anchorPageIndex = 11
            )
        )
        assertEquals("landing settles", "R", c.onLandingScrollCompleted(plan.attemptId))
        assertEquals("settled renderer", "R", c.settledRendererToken())
    }

    @Test
    fun everySameFrameLandingPreservesItsDestinationPageAcrossDocumentSizes() {
        for (n in 1..40) {
            for (d in 0 until n) {
                for (finalMode in listOf(false, true)) {
                    val c = coordinator(initialMode = finalMode)
                    val plan = ready(c, "R", d, n, mode = finalMode)
                    val label = "same-frame n=$n d=$d finalMode=$finalMode"
                    assertEquals("$label destination", d, plan.destinationPage)
                    assertEquals("$label anchor", d, plan.anchorPage)
                    assertEquals("$label target row", pdfRowForPage(d, n, finalMode), plan.targetRow)
                    assertNull(
                        "$label mode event is a no-op",
                        c.onModeChanged(
                            newMode = finalMode,
                            centeredRowIndex = plan.targetRow,
                            pageCount = n,
                            anchorPage = d
                        )
                    )
                    assertEquals(
                        "$label destination page preserved",
                        d,
                        resolveCurrentPageIndex(
                            centeredRowIndex = plan.targetRow,
                            pageCount = n,
                            isTwoPageSpread = finalMode,
                            anchorPageIndex = plan.anchorPage
                        )
                    )
                }
            }
        }
    }

    @Test
    fun subsequentRealModeFlipAfterLandingConvertsExactlyOnceAndRoundTrips() {
        val c = coordinator(initialMode = false)
        val landing = ready(c, "R", D7, N20, mode = false)
        assertEquals("landing settles", "R", c.onLandingScrollCompleted(landing.attemptId))

        val enterSpread = c.onModeChanged(
            newMode = true,
            centeredRowIndex = D7,
            pageCount = N20,
            anchorPage = D7
        ) ?: error("a real mode flip after landing must emit a plan")
        assertEquals("single-page row 7 -> spread row 3", 3, enterSpread.targetRow)
        assertEquals("odd page 7 stays anchored", D7, enterSpread.anchorPage)
        assertNull("a real flip does not settle a new renderer", enterSpread.settlesRenderer)
        assertEquals(
            "converted destination page is still 7",
            D7,
            resolveCurrentPageIndex(
                centeredRowIndex = enterSpread.targetRow,
                pageCount = N20,
                isTwoPageSpread = true,
                anchorPageIndex = enterSpread.anchorPage
            )
        )
        assertNull(
            "a plain mode scroll does not return a renderer to settle",
            c.onModeScrollCompleted(enterSpread.requestId)
        )
        assertTrue("layout mode committed to spread", c.layoutMode)
        assertEquals("settled renderer is unchanged", "R", c.settledRendererToken())

        val leaveSpread = c.onModeChanged(
            newMode = false,
            centeredRowIndex = 3,
            pageCount = N20,
            anchorPage = D7
        ) ?: error("flipping back must emit a plan")
        assertEquals("spread row 3 -> single-page row 7", D7, leaveSpread.targetRow)
        assertEquals("anchor stays 7", D7, leaveSpread.anchorPage)
        assertNull("a real flip does not settle a new renderer", leaveSpread.settlesRenderer)
        assertEquals(
            "converted destination page is still 7",
            D7,
            resolveCurrentPageIndex(
                centeredRowIndex = leaveSpread.targetRow,
                pageCount = N20,
                isTwoPageSpread = false,
                anchorPageIndex = leaveSpread.anchorPage
            )
        )
        assertNull(c.onModeScrollCompleted(leaveSpread.requestId))
        assertFalse("layout mode committed to single-page", c.layoutMode)
        assertEquals("settled renderer is unchanged", "R", c.settledRendererToken())
    }

    @Test
    fun modeFlipAfterLandingWasIssuedInTheOldModeConvertsTheLandingRowOnce() {
        val c = coordinator(initialMode = false)
        val landing = ready(c, "R", D7, N20, mode = false)
        assertEquals("landing starts in single-page mode", D7, landing.targetRow)

        val plan = c.onModeChanged(
            newMode = true,
            centeredRowIndex = D7,
            pageCount = N20,
            anchorPage = D7
        ) ?: error("a mode flip after an in-flight landing must issue a plan")
        assertEquals("landing row converted once: single 7 -> spread 3", 3, plan.targetRow)
        assertEquals("anchor page", D7, plan.anchorPage)
        assertEquals(
            "the mode scroll takes over settlement of the landing renderer",
            "R",
            plan.settlesRenderer
        )

        assertNull(
            "the old landing attempt was replaced by the mode plan",
            c.onLandingScrollCompleted(landing.attemptId)
        )
        c.onLandingScrollAbandoned(landing.attemptId)
        assertEquals(
            "mode scroll completion settles the renderer even after the cancelled old landing abandons",
            "R",
            c.onModeScrollCompleted(plan.requestId)
        )
        assertEquals("settled renderer", "R", c.settledRendererToken())
        assertEquals("active renderer", "R", c.activeRendererToken())
        assertTrue("layout mode is spread", c.layoutMode)
        assertEquals(
            "the taken-over landing resolves to destination page 7",
            D7,
            resolveCurrentPageIndex(
                centeredRowIndex = plan.targetRow,
                pageCount = N20,
                isTwoPageSpread = true,
                anchorPageIndex = plan.anchorPage
            )
        )
        assertNull(
            "same-mode event after the taken-over landing completed is a no-op",
            c.onModeChanged(
                newMode = true,
                centeredRowIndex = 3,
                pageCount = N20,
                anchorPage = D7
            )
        )
    }

    @Test
    fun modeFlipWhileLoadingIsAbsorbedAndTheLaterLandingUsesTheNewMode() {
        val c = coordinator(initialMode = false)
        assertNull(
            "a mode flip while loading is absorbed",
            c.onModeChanged(
                newMode = true,
                centeredRowIndex = 0,
                pageCount = 0,
                anchorPage = -1
            )
        )
        assertTrue("absorbed mode becomes the layout mode", c.layoutMode)

        val plan = ready(c, "R", D7, N20, mode = true)
        assertEquals("later landing uses the new spread mode", 3, plan.targetRow)
        assertEquals("landing anchor", D7, plan.anchorPage)
        assertNull(
            "the matching mode event after loading is a no-op",
            c.onModeChanged(
                newMode = true,
                centeredRowIndex = 3,
                pageCount = N20,
                anchorPage = D7
            )
        )
    }

    @Test
    fun doubleModeFlipBeforeTheFirstScrollCompletesBuildsOnTheInFlightPlan() {
        val c = coordinator(initialMode = false)
        val landing = ready(c, "R", D7, N20, mode = false)
        assertEquals("landing settles", "R", c.onLandingScrollCompleted(landing.attemptId))

        val p1 = c.onModeChanged(
            newMode = true,
            centeredRowIndex = D7,
            pageCount = N20,
            anchorPage = D7
        ) ?: error("first flip must emit a plan")
        assertEquals("p1 target row", 3, p1.targetRow)
        assertEquals("p1 anchor", D7, p1.anchorPage)
        assertNull("p1 settles nothing", p1.settlesRenderer)

        val p1b = c.onModeChanged(
            newMode = true,
            centeredRowIndex = D7,
            pageCount = N20,
            anchorPage = D7
        ) ?: error("a same-mode in-flight re-dispatch must re-issue the identity plan")
        assertTrue("p1b replaces the request id", p1b.requestId != p1.requestId)
        assertEquals(
            "p1b recomputes from the in-flight spread row, not centeredRowIndex 7",
            3,
            p1b.targetRow
        )
        assertEquals("p1b anchor", D7, p1b.anchorPage)
        assertNull("p1b settles nothing", p1b.settlesRenderer)

        val p2 = c.onModeChanged(
            newMode = false,
            centeredRowIndex = D7,
            pageCount = N20,
            anchorPage = D7
        ) ?: error("second flip must emit a plan built on the in-flight plan")
        assertTrue("p2 replaces the request id", p2.requestId != p1b.requestId)
        assertEquals(
            "p2 round-trips the in-flight spread row to single-page row 7",
            D7,
            p2.targetRow
        )
        assertEquals("p2 anchor", D7, p2.anchorPage)
        assertNull("p2 settles nothing", p2.settlesRenderer)

        assertNull("p1 was replaced", c.onModeScrollCompleted(p1.requestId))
        assertNull("p1b was replaced", c.onModeScrollCompleted(p1b.requestId))
        assertNull("p2 does not replace a landing", c.onModeScrollCompleted(p2.requestId))
        assertFalse("layout mode follows the last flip", c.layoutMode)
        assertEquals("settled renderer stays R", "R", c.settledRendererToken())
        assertNull(
            "same-mode event after completion is a no-op",
            c.onModeChanged(
                newMode = false,
                centeredRowIndex = D7,
                pageCount = N20,
                anchorPage = D7
            )
        )
    }

    @Test
    fun jumpToPageDuringLandingCancelsThePendingConversionAndSettlesAfterItsOwnScroll() {
        val c = coordinator(initialMode = false)
        val landing = ready(c, "R", D7, N20, mode = false)

        val jump = c.onJumpToPage(12, N20, false, "R")
            ?: error("jump must emit a plan with pages")
        assertEquals("jump target row", 12, jump.targetRow)
        assertEquals("jump anchor page", 12, jump.anchorPage)
        assertEquals("jump settles the active renderer after its own scroll", "R", jump.settlesRenderer)

        assertNull("the cancelled landing completion is ignored", c.onLandingScrollCompleted(landing.attemptId))
        assertEquals("jump completion settles the renderer", "R", c.onJumpScrollCompleted(jump.requestId))
        assertEquals("settled renderer", "R", c.settledRendererToken())

        val m1 = c.onModeChanged(
            newMode = true,
            centeredRowIndex = 12,
            pageCount = N20,
            anchorPage = 12
        ) ?: error("mode change after the jump must emit a plan from the jumped row")
        assertEquals("m1 converts from the jumped page 12, not the old landing 7", 6, m1.targetRow)
        assertEquals("m1 anchor", 12, m1.anchorPage)
        assertNull("m1 settles nothing", m1.settlesRenderer)

        // Second half: a mode flip while a jump is still in flight drops the pending jump.
        val jump2 = c.onJumpToPage(4, N20, true, "R2")
            ?: error("second jump must emit a plan")
        assertEquals("jump2 spread row", 2, jump2.targetRow)
        assertEquals("jump2 anchor", 4, jump2.anchorPage)
        assertEquals("jump2 would settle R2 after its own scroll", "R2", jump2.settlesRenderer)

        val m2 = c.onModeChanged(
            newMode = false,
            centeredRowIndex = 9,
            pageCount = N20,
            anchorPage = 4
        ) ?: error("mode change during the jump must build on layoutMode and centeredRowIndex")
        assertEquals("m2 converts centeredRow 9 in spread mode", 18, m2.targetRow)
        assertEquals("m2 anchor", 18, m2.anchorPage)
        assertNull("m2 settles nothing", m2.settlesRenderer)

        assertNull("the pending jump was cleared by the mode change", c.onJumpScrollCompleted(jump2.requestId))
        assertEquals("late jump completion does not settle R2", "R", c.settledRendererToken())
        assertNull("m2 does not replace a landing", c.onModeScrollCompleted(m2.requestId))
        assertFalse("layout mode committed to single-page", c.layoutMode)
    }

    @Test
    fun cancelledLandingScrollNeverSettlesOrAllowsWrongPersistence() {
        val c = coordinator(initialMode = false)
        val plan = ready(c, "R", D7, N20, mode = false)
        c.onLandingScrollAbandoned(plan.attemptId)

        assertNull("a cancelled landing never settles", c.settledRendererToken())
        assertFalse(
            "persistence stays disabled until the landing completes",
            shouldPersistPdfProgress(N20, "R", c.settledRendererToken())
        )
        assertNull(
            "the abandoned attempt cannot settle later",
            c.onLandingScrollCompleted(plan.attemptId)
        )
        val flushed = mutableListOf<Pair<Int, Int>>()
        flushLivePdfPage(N20, 0, "R", null) { page, total -> flushed += page to total }
        assertTrue("flush does not persist an unsettled renderer", flushed.isEmpty())

        val flip = c.onModeChanged(newMode = true, centeredRowIndex = 3, pageCount = N20, anchorPage = D7)
            ?: error("a real flip after an abandoned landing uses the user's current row")
        assertEquals("uses the current single-page row 3 -> spread row 1", 1, flip.targetRow)
        assertEquals("anchor follows the real row, not the stale landing row", 3, flip.anchorPage)
        assertNull("flip settles nothing", flip.settlesRenderer)
    }

    @Test
    fun newRendererAndReloadWaitForTheirOwnLandingSettlement() {
        val c = coordinator(initialMode = false)
        val r1 = ready(c, "R1", D7, N20, mode = false)
        assertEquals("R1 landing settles", "R1", c.onLandingScrollCompleted(r1.attemptId))
        assertEquals("settled R1", "R1", c.settledRendererToken())

        c.onRendererCleared()
        assertNull("clearing removes the active renderer", c.activeRendererToken())
        assertEquals(
            "but keeps the settled identity for the old renderer",
            "R1",
            c.settledRendererToken()
        )

        val r2 = ready(c, "R2", 2, 10, mode = false)
        assertEquals("R2 row", 2, r2.targetRow)
        assertEquals("R2 anchor", 2, r2.anchorPage)
        assertEquals("active becomes R2", "R2", c.activeRendererToken())
        assertEquals("settled is still R1 until R2 lands", "R1", c.settledRendererToken())
        assertFalse(
            "R2 must not persist before its own landing completes",
            shouldPersistPdfProgress(10, "R2", c.settledRendererToken())
        )

        assertEquals("R2 landing completes", "R2", c.onLandingScrollCompleted(r2.attemptId))
        assertEquals("settled R2", "R2", c.settledRendererToken())
        assertTrue(
            "R2 may persist after its landing",
            shouldPersistPdfProgress(10, "R2", c.settledRendererToken())
        )
    }

    @Test
    fun zeroPageModeEventClearsPendingRecordsAndOutOfRangeJumpIsClamped() {
        // Zero-page ready / jump / mode event are all inert but still track the mode.
        val zero = coordinator(initialMode = true)
        assertNull("zero-page ready has no landing", zero.onRendererReady("R", 0, 0, true))
        assertEquals("zero-page ready still becomes active", "R", zero.activeRendererToken())
        assertTrue("zero-page ready records the mode", zero.layoutMode)
        assertNull("zero-page jump is ignored", zero.onJumpToPage(0, 0, true, "R"))
        assertNull("zero-page mode event is absorbed", zero.onModeChanged(false, 0, 0, -1))
        assertFalse("absorbed mode is recorded", zero.layoutMode)

        // A: a pending landing is cleared by a zero-page mode event.
        val cA = coordinator(initialMode = false)
        val la = ready(cA, "R", D7, N20, mode = false)
        assertNull(cA.onModeChanged(false, 0, 0, -1))
        assertFalse(cA.layoutMode)
        assertNull("cleared landing cannot complete", cA.onLandingScrollCompleted(la.attemptId))
        val probeA = cA.onModeChanged(newMode = true, centeredRowIndex = 9, pageCount = 10, anchorPage = 9)
            ?: error("probe A must emit a plan")
        assertEquals("probe A uses layoutMode=false and centeredRow 9", 4, probeA.targetRow)
        assertEquals("probe A anchor", 9, probeA.anchorPage)

        // B: a pending mode scroll is cleared by a zero-page mode event.
        val cB = coordinator(initialMode = false)
        val rb = ready(cB, "R", D7, N20, mode = false)
        assertEquals("R", cB.onLandingScrollCompleted(rb.attemptId))
        val pB = cB.onModeChanged(newMode = true, centeredRowIndex = D7, pageCount = N20, anchorPage = D7)
            ?: error("B setup mode plan expected")
        assertEquals("B setup target row", 3, pB.targetRow)
        assertNull(cB.onModeChanged(false, 0, 0, -1))
        assertFalse(cB.layoutMode)
        val probeB = cB.onModeChanged(newMode = true, centeredRowIndex = 9, pageCount = 10, anchorPage = 9)
            ?: error("probe B must emit a plan")
        assertEquals(
            "probe B builds on layoutMode=false, not the cleared in-flight spread plan",
            4,
            probeB.targetRow
        )
        assertEquals("probe B anchor", 9, probeB.anchorPage)
        assertNull("probe B settles nothing", probeB.settlesRenderer)

        // C: a pending jump is cleared by a zero-page mode event.
        val cC = coordinator(initialMode = false)
        val r0 = ready(cC, "R0", D7, N20, mode = false)
        assertEquals("R0", cC.onLandingScrollCompleted(r0.attemptId))
        val j = cC.onJumpToPage(4, N20, true, "R1") ?: error("jump C must emit a plan")
        assertEquals("jump C spread row", 2, j.targetRow)
        assertEquals("jump C anchor", 4, j.anchorPage)
        assertEquals("jump C would settle R1", "R1", j.settlesRenderer)
        assertNull(cC.onModeChanged(false, 0, 0, -1))
        assertNull("cleared jump cannot complete", cC.onJumpScrollCompleted(j.requestId))
        assertEquals("settled stays R0", "R0", cC.settledRendererToken())
        val j2 = cC.onJumpToPage(4, N20, false, "R1") ?: error("second jump C must emit a plan")
        assertEquals("second jump single-page row", 4, j2.targetRow)
        assertEquals("second jump anchor", 4, j2.anchorPage)
        assertEquals("second jump still settles R1", "R1", j2.settlesRenderer)
        assertEquals("settled is still R0 before any completion", "R0", cC.settledRendererToken())

        // D: out-of-range jumps are clamped.
        val cD = coordinator(initialMode = false)
        val rd = ready(cD, "R", 0, 5, mode = false)
        assertEquals("landing row", 0, rd.targetRow)
        assertEquals("landing anchor", 0, rd.anchorPage)
        val over = cD.onJumpToPage(99, 5, true, "R") ?: error("over-range jump must emit a plan")
        assertEquals("99 clamps to page 4 -> spread row 2", 2, over.targetRow)
        assertEquals("clamped anchor 4", 4, over.anchorPage)
        val under = cD.onJumpToPage(-4, 5, false, "R") ?: error("under-range jump must emit a plan")
        assertEquals("under-range clamps to page 0", 0, under.targetRow)
        assertEquals("clamped anchor 0", 0, under.anchorPage)
        assertNull("nothing completed yet", cD.settledRendererToken())
    }

    @Test
    fun directRendererReplacementDropsThePreviousRenderersModePlanAndJump() {
        val c = coordinator(initialMode = false)
        val l1 = ready(c, "R1", D7, N20, mode = false)
        val m1 = c.onModeChanged(newMode = true, centeredRowIndex = D7, pageCount = N20, anchorPage = D7)
            ?: error("mode plan after R1 landing expected")
        assertEquals("m1 target row", 3, m1.targetRow)
        assertEquals("m1 anchor", D7, m1.anchorPage)
        assertEquals("m1 settles R1", "R1", m1.settlesRenderer)

        // Direct replacement without an observed Loading state.
        val l2 = ready(c, "R2", 2, 10, mode = false)
        assertEquals("R2 token", "R2", l2.rendererToken)
        assertEquals("R2 destination", 2, l2.destinationPage)
        assertEquals("R2 target row", 2, l2.targetRow)
        assertEquals("R2 anchor", 2, l2.anchorPage)
        assertEquals("active is R2", "R2", c.activeRendererToken())
        assertNull("settled was not transferred to R2", c.settledRendererToken())
        assertFalse(
            "R2 is not persistable before its own landing",
            shouldPersistPdfProgress(10, "R2", c.settledRendererToken())
        )

        assertNull("old landing attempt is ignored", c.onLandingScrollCompleted(l1.attemptId))
        c.onLandingScrollAbandoned(l1.attemptId)
        assertNull("old mode plan is ignored", c.onModeScrollCompleted(m1.requestId))
        assertFalse("old mode plan cannot change the layout mode", c.layoutMode)
        assertNull("old mode plan cannot settle a renderer", c.settledRendererToken())

        assertEquals("R2 landing completes", "R2", c.onLandingScrollCompleted(l2.attemptId))
        assertEquals("settled is R2", "R2", c.settledRendererToken())
        assertFalse("layout mode remains single-page", c.layoutMode)
        c.onLandingScrollAbandoned(l2.attemptId)
        assertEquals("a completed landing abandon is a no-op", "R2", c.settledRendererToken())
        assertFalse("a completed landing abandon does not change layout mode", c.layoutMode)

        val l3 = ready(c, "R3", 1, 10, mode = false)
        assertEquals("R3 landing row", 1, l3.targetRow)
        assertEquals("R3 landing anchor", 1, l3.anchorPage)
        assertEquals("settled is retained as R2 before R3 lands", "R2", c.settledRendererToken())

        val j = c.onJumpToPage(5, 10, false, "R3") ?: error("jump must emit a plan")
        assertTrue("jump request id differs from the landing attempt id", j.requestId != l3.attemptId)
        assertEquals("jump target row", 5, j.targetRow)
        assertEquals("jump anchor", 5, j.anchorPage)
        assertEquals("jump settles R3 after its own scroll", "R3", j.settlesRenderer)

        // Same-token reload observed without an intervening Loading state.
        val l4 = ready(c, "R3", 1, 10, mode = false)
        assertEquals("R3 reload target row", 1, l4.targetRow)
        assertEquals("R3 reload anchor", 1, l4.anchorPage)
        assertEquals("R3 reload token", "R3", l4.rendererToken)

        assertNull("the dropped jump cannot complete", c.onJumpScrollCompleted(j.requestId))
        assertEquals("the dropped jump cannot settle R3 early", "R2", c.settledRendererToken())
        assertEquals("R3 reload landing completes", "R3", c.onLandingScrollCompleted(l4.attemptId))
        assertEquals("settled R3", "R3", c.settledRendererToken())

        val m2 = c.onModeChanged(newMode = true, centeredRowIndex = 1, pageCount = 10, anchorPage = 1)
            ?: error("mode plan after R3 landing expected")
        assertEquals("m2 target row", 0, m2.targetRow)
        assertEquals("m2 anchor", 1, m2.anchorPage)
        assertNull("m2 settles nothing", m2.settlesRenderer)

        assertNull("zero-page R4 ready has no landing", c.onRendererReady("R4", 0, 0, false))
        assertEquals("active is R4", "R4", c.activeRendererToken())
        assertFalse("layout mode follows R4 ready", c.layoutMode)
        assertEquals("settled is still R3", "R3", c.settledRendererToken())

        assertNull("m2 was cleared by the direct replacement", c.onModeScrollCompleted(m2.requestId))
        assertFalse("cleared m2 cannot change the layout mode", c.layoutMode)
        assertNull("l4 was cleared by the direct replacement", c.onLandingScrollCompleted(l4.attemptId))
    }

    @Test
    fun doubleModeFlipWhileLandingIsPendingRoundTripsToTheDestinationPage() {
        val c = coordinator(initialMode = false)
        val landing = ready(c, "R", D7, N20, mode = false)

        val p1 = c.onModeChanged(newMode = true, centeredRowIndex = D7, pageCount = N20, anchorPage = D7)
            ?: error("first flip must emit a plan")
        assertEquals("p1 target row", 3, p1.targetRow)
        assertEquals("p1 anchor", D7, p1.anchorPage)
        assertEquals("p1 settles R", "R", p1.settlesRenderer)

        val p2 = c.onModeChanged(newMode = false, centeredRowIndex = D7, pageCount = N20, anchorPage = D7)
            ?: error("second flip must emit a plan")
        assertTrue("p2 replaces p1", p2.requestId != p1.requestId)
        assertEquals(
            "p2 converts the pending landing record (spread row 3, anchor 7), not stale centeredRow 7",
            D7,
            p2.targetRow
        )
        assertEquals("p2 anchor", D7, p2.anchorPage)
        assertEquals("p2 still settles R", "R", p2.settlesRenderer)
        assertFalse("layout mode follows the second flip", c.layoutMode)

        assertNull("the original landing attempt was replaced", c.onLandingScrollCompleted(landing.attemptId))
        c.onLandingScrollAbandoned(landing.attemptId)
        assertNull("p1 was replaced", c.onModeScrollCompleted(p1.requestId))
        assertEquals("p2 settles R", "R", c.onModeScrollCompleted(p2.requestId))
        assertEquals("settled R", "R", c.settledRendererToken())
        assertEquals("active R", "R", c.activeRendererToken())
        assertFalse("layout mode is single-page", c.layoutMode)
        assertEquals(
            "round trip target page in spread",
            D7,
            resolveCurrentPageIndex(
                centeredRowIndex = 3,
                pageCount = N20,
                isTwoPageSpread = true,
                anchorPageIndex = D7
            )
        )
        assertEquals(
            "round trip target page in single-page",
            D7,
            resolveCurrentPageIndex(
                centeredRowIndex = D7,
                pageCount = N20,
                isTwoPageSpread = false,
                anchorPageIndex = D7
            )
        )

        val m3 = c.onModeChanged(newMode = true, centeredRowIndex = D7, pageCount = N20, anchorPage = D7)
            ?: error("real flip after the round trip must emit a plan")
        assertEquals("m3 target row", 3, m3.targetRow)
        assertEquals("m3 anchor", D7, m3.anchorPage)
        assertNull("m3 settles nothing", m3.settlesRenderer)
        assertNull("m3 does not replace a landing", c.onModeScrollCompleted(m3.requestId))
        assertTrue("layout mode is spread", c.layoutMode)
        assertEquals("settled still R", "R", c.settledRendererToken())
    }

    @Test
    fun clearingWhileAnyRecordPendingResetsEverything() {
        val c = coordinator(initialMode = false)
        val r0 = ready(c, "R0", D7, N20, mode = false)
        assertEquals("R0", c.onLandingScrollCompleted(r0.attemptId))
        assertEquals("settled R0", "R0", c.settledRendererToken())

        // A: pending landing.
        val l = ready(c, "R0", D7, N20, mode = false)
        c.onRendererCleared()
        assertNull("active cleared", c.activeRendererToken())
        assertEquals("settled identity retained", "R0", c.settledRendererToken())
        assertNull("cleared landing cannot complete", c.onLandingScrollCompleted(l.attemptId))

        // B: pending mode scroll.
        val r1 = ready(c, "R0", D7, N20, mode = false)
        assertEquals("R0", c.onLandingScrollCompleted(r1.attemptId))
        val p = c.onModeChanged(newMode = true, centeredRowIndex = D7, pageCount = N20, anchorPage = D7)
            ?: error("mode plan expected")
        assertEquals("mode plan target row", 3, p.targetRow)
        assertTrue("mode scroll switches layout mode to spread", c.layoutMode)
        c.onRendererCleared()
        assertNull("active cleared", c.activeRendererToken())
        assertEquals("settled identity retained", "R0", c.settledRendererToken())
        val probe = c.onModeChanged(newMode = false, centeredRowIndex = 9, pageCount = N20, anchorPage = 9)
            ?: error("probe must emit a plan")
        assertEquals("probe builds on the retained layoutMode=true and centeredRow 9", 18, probe.targetRow)
        assertEquals("probe anchor", 18, probe.anchorPage)
        assertNull("probe settles nothing", probe.settlesRenderer)
        assertNull("cleared mode plan cannot complete", c.onModeScrollCompleted(p.requestId))

        // C: pending jump with a settled renderer different from the active one.
        c.onRendererCleared()
        ready(c, "R1", D7, N20, mode = false)
        assertEquals("R1 has not landed yet", "R0", c.settledRendererToken())
        assertEquals("active is R1", "R1", c.activeRendererToken())
        val j = c.onJumpToPage(4, N20, true, "R1") ?: error("jump must emit a plan")
        assertEquals("jump spread row", 2, j.targetRow)
        assertEquals("jump anchor", 4, j.anchorPage)
        assertEquals("jump would settle R1", "R1", j.settlesRenderer)
        assertEquals("jump itself does not settle R1", "R0", c.settledRendererToken())
        c.onRendererCleared()
        assertNull("active cleared", c.activeRendererToken())
        assertNull("cleared jump cannot complete", c.onJumpScrollCompleted(j.requestId))
        assertEquals("settled never becomes R1", "R0", c.settledRendererToken())
    }
}
