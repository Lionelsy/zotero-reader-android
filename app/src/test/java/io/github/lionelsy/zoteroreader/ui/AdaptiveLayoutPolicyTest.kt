package io.github.lionelsy.zoteroreader.ui

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/**
 * JVM regression tests for [AdaptiveLayoutPolicy].
 *
 * The production bug: `WindowWidthSizeClass` flips to Expanded at 840dp, where the old fixed
 * sidebar(228) + list(316) + detail row left the detail only ~294dp — a sudden ~184dp collapse
 * from the 478dp two-pane detail at 839dp. The policy must decide the pane count from the detail
 * width that would remain, never from the size class alone.
 *
 * Pure Kotlin: no Compose or Android types are referenced, so these are plain JVM tests.
 */
class AdaptiveLayoutPolicyTest {

    private fun layout(
        width: Int,
        widthClass: WorkspaceWidthClass,
        sidebarRequested: Boolean = true
    ): WorkspaceLayout = AdaptiveLayoutPolicy.resolve(width, widthClass, sidebarRequested)

    @Test
    fun compactDrawerAlwaysLeavesATappableScrim() {
        assertEquals("320dp phone should not get a 284dp drawer", 264, drawerWidthDp(320))
        assertEquals("360dp phone keeps the standard width", 284, drawerWidthDp(360))
        assertEquals(284, drawerWidthDp(600))
        assertEquals(284, drawerWidthDp(1200))
    }

    @Test
    fun crossingIntoExpandedDoesNotCollapseTheDetail() {
        val at839 = layout(AdaptiveLayoutPolicy.EXPANDED_MIN_WIDTH_DP - 1, WorkspaceWidthClass.Medium)
        val at840 = layout(AdaptiveLayoutPolicy.EXPANDED_MIN_WIDTH_DP, WorkspaceWidthClass.Expanded)

        assertEquals(478, at839.detailWidthDp)
        assertTrue(
            "detail at 840dp (${at840.detailWidthDp}dp) must not be narrower than " +
                "at 839dp (${at839.detailWidthDp}dp)",
            at840.detailWidthDp >= at839.detailWidthDp
        )
    }

    @Test
    fun expandedAtTheWindowClassBoundaryFallsBackToTheTwoPaneSplit() {
        val at840 = layout(AdaptiveLayoutPolicy.EXPANDED_MIN_WIDTH_DP, WorkspaceWidthClass.Expanded)

        assertEquals(WorkspaceMode.TwoPane, at840.mode)
        assertFalse("840dp cannot host three readable columns", at840.inlineSidebar)
        assertTrue("the sidebar must stay reachable as a drawer", at840.sidebarAsDrawer)
        assertEquals(360, at840.listWidthDp)
        assertEquals(479, at840.detailWidthDp)
        assertFalse(
            "a third column does not fit, so no inline expand control may be offered",
            at840.canExpandSidebarInline
        )
    }

    @Test
    fun sidebarIsInlineOnlyWhenTheRemainingDetailIsReadable() {
        for (width in 840..2000) {
            val resolved = layout(width, WorkspaceWidthClass.Expanded)
            when (resolved.mode) {
                WorkspaceMode.ThreePane -> {
                    assertTrue(resolved.inlineSidebar)
                    assertFalse(resolved.sidebarAsDrawer)
                    assertTrue(
                        "three-pane detail at ${width}dp is ${resolved.detailWidthDp}dp",
                        resolved.detailWidthDp >= AdaptiveLayoutPolicy.MIN_THREE_PANE_DETAIL_WIDTH_DP
                    )
                }

                WorkspaceMode.TwoPane -> {
                    assertFalse(resolved.inlineSidebar)
                    assertTrue(resolved.sidebarAsDrawer)
                }

                WorkspaceMode.SinglePane ->
                    throw AssertionError("Expanded must never resolve to a single pane (width ${width}dp)")
            }
        }
    }

    @Test
    fun threePaneStartsExactlyAtTheDetailFloor() {
        val below = layout(1001, WorkspaceWidthClass.Expanded)
        val atFloor = layout(1002, WorkspaceWidthClass.Expanded)

        assertEquals(399, AdaptiveLayoutPolicy.threePaneDetailWidth(1001))
        assertEquals(WorkspaceMode.TwoPane, below.mode)
        assertEquals(640, below.detailWidthDp)
        // 399dp is one dp short of the floor, so the inline expand control must stay hidden;
        // the drawer button remains the sidebar route.
        assertFalse(below.canExpandSidebarInline)

        assertEquals(400, AdaptiveLayoutPolicy.threePaneDetailWidth(1002))
        assertEquals(WorkspaceMode.ThreePane, atFloor.mode)
        assertEquals(400, atFloor.detailWidthDp)
        assertEquals(252, atFloor.sidebarWidthDp)
        assertEquals(348, atFloor.listWidthDp)
    }

    @Test
    fun collapsedSidebarStillOffersTheInlineExpandOnWideScreens() {
        val collapsed = layout(1280, WorkspaceWidthClass.Expanded, sidebarRequested = false)

        assertEquals(WorkspaceMode.TwoPane, collapsed.mode)
        assertTrue(collapsed.sidebarAsDrawer)
        assertTrue(collapsed.canExpandSidebarInline)
        assertEquals(1280 - 360 - 1, collapsed.detailWidthDp)

        val opened = layout(1280, WorkspaceWidthClass.Expanded, sidebarRequested = true)

        assertEquals(WorkspaceMode.ThreePane, opened.mode)
        assertTrue(opened.inlineSidebar)
        assertEquals(252, opened.sidebarWidthDp)
        assertEquals(348, opened.listWidthDp)
        assertEquals(1280 - 252 - 348 - 2, opened.detailWidthDp)
    }

    @Test
    fun narrowExpandedSidebarStaysReachableAsADrawer() {
        // Sidebar requested but the inline third column cannot fit: the list pane must offer the
        // drawer route, and must not offer an expand toggle that would immediately be refused.
        val resolved = layout(900, WorkspaceWidthClass.Expanded)

        assertEquals(WorkspaceMode.TwoPane, resolved.mode)
        assertTrue(resolved.sidebarAsDrawer)
        assertFalse(resolved.canExpandSidebarInline)
    }

    @Test
    fun mediumKeepsIts48PercentClampedListAndTwoPaneSplit() {
        assertEquals(
            308 to 291,
            widthsOf(layout(AdaptiveLayoutPolicy.MEDIUM_MIN_WIDTH_DP, WorkspaceWidthClass.Medium))
        )
        assertEquals(336 to 363, widthsOf(layout(700, WorkspaceWidthClass.Medium)))
        assertEquals(
            360 to 478,
            widthsOf(
                layout(
                    AdaptiveLayoutPolicy.EXPANDED_MIN_WIDTH_DP - 1,
                    WorkspaceWidthClass.Medium
                )
            )
        )

        val medium = layout(839, WorkspaceWidthClass.Medium)
        assertEquals(WorkspaceMode.TwoPane, medium.mode)
        assertFalse(medium.inlineSidebar)
        assertTrue(medium.sidebarAsDrawer)
        assertFalse(medium.canExpandSidebarInline)
    }

    @Test
    fun compactStaysSinglePaneWithTheSidebarInADrawer() {
        for (width in 0..599) {
            val resolved = layout(width, WorkspaceWidthClass.Compact)
            assertEquals(WorkspaceMode.SinglePane, resolved.mode)
            assertFalse(resolved.inlineSidebar)
            assertTrue(resolved.sidebarAsDrawer)
            assertEquals(0, resolved.listWidthDp)
            assertEquals(width, resolved.detailWidthDp)
            assertFalse(resolved.canExpandSidebarInline)
        }
    }

    @Test
    fun compactToMediumBoundaryKeepsTheMediumSplit() {
        assertEquals(WorkspaceMode.SinglePane, layout(599, WorkspaceWidthClass.Compact).mode)
        assertEquals(WorkspaceMode.TwoPane, layout(600, WorkspaceWidthClass.Medium).mode)
    }

    @Test
    fun expandedTwoPaneDetailIsMonotonicUntilTheThirdColumnFits() {
        var previousDetailWidth = Int.MIN_VALUE
        for (width in 840..1001) {
            val resolved = layout(width, WorkspaceWidthClass.Expanded)
            assertEquals(WorkspaceMode.TwoPane, resolved.mode)
            assertTrue(
                "detail shrank from ${previousDetailWidth}dp to ${resolved.detailWidthDp}dp at ${width}dp",
                resolved.detailWidthDp >= previousDetailWidth
            )
            previousDetailWidth = resolved.detailWidthDp
        }
    }

    @Test
    fun detailRowsWrapOnlyBelowTheReadableThreshold() {
        assertTrue(AdaptiveLayoutPolicy.detailRowsMustWrap(0))
        assertTrue(AdaptiveLayoutPolicy.detailRowsMustWrap(291))
        assertTrue(AdaptiveLayoutPolicy.detailRowsMustWrap(359))
        assertFalse(AdaptiveLayoutPolicy.detailRowsMustWrap(360))
        assertFalse(AdaptiveLayoutPolicy.detailRowsMustWrap(478))
    }

    @Test
    fun detailRowsAlsoWrapWhenLargeFontScaleLeavesTooLittleWidth() {
        // A 200% font scale roughly doubles the label widths while icons/padding stay fixed, so
        // the single 58dp row no longer fits on phones (360dp) or a three-pane detail (400dp).
        assertTrue(AdaptiveLayoutPolicy.detailRowsMustWrap(360, fontScale = 2f))
        assertTrue(AdaptiveLayoutPolicy.detailRowsMustWrap(400, fontScale = 2f))
        assertTrue(AdaptiveLayoutPolicy.detailRowsMustWrap(478, fontScale = 2f))
        assertFalse(AdaptiveLayoutPolicy.detailRowsMustWrap(720, fontScale = 2f))
        // Smaller-than-default scales must not shrink the budget.
        assertFalse(AdaptiveLayoutPolicy.detailRowsMustWrap(360, fontScale = 0.85f))
    }

    @Test
    fun twoPaneListColumnIsClampedInBothDirections() {
        assertEquals(308, AdaptiveLayoutPolicy.twoPaneListWidth(600))
        assertEquals(360, AdaptiveLayoutPolicy.twoPaneListWidth(839))
        assertEquals(360, AdaptiveLayoutPolicy.twoPaneListWidth(1280))
    }

    @Test
    fun threePaneColumnsExactlyConsumeTheWindow() {
        // The detail is the remainder (`weight(1f)` in MainScreen), so the arithmetic must not
        // drift as the window grows: sidebar + list + both dividers + detail == window.
        for (width in AdaptiveLayoutPolicy.EXPANDED_MIN_WIDTH_DP..2000) {
            val resolved = layout(width, WorkspaceWidthClass.Expanded)
            if (resolved.mode != WorkspaceMode.ThreePane) continue
            assertEquals(
                "columns do not add up at ${width}dp",
                width,
                resolved.sidebarWidthDp +
                    resolved.listWidthDp +
                    resolved.detailWidthDp +
                    2 * AdaptiveLayoutPolicy.DIVIDER_WIDTH_DP
            )
        }
    }

    @Test
    fun expandedClassBelowTheBoundaryStillUsesTheMediumSplit() {
        // A host can report Expanded while the measured content width is still sub-840dp (for
        // example a window that includes a display cutout or a split-screen task). The policy
        // must not turn that into a narrower detail than the Medium formula would.
        for (width in AdaptiveLayoutPolicy.MEDIUM_MIN_WIDTH_DP until
            AdaptiveLayoutPolicy.EXPANDED_MIN_WIDTH_DP) {
            val resolved = layout(width, WorkspaceWidthClass.Expanded)
            val expectedList = AdaptiveLayoutPolicy.twoPaneListWidth(width)

            assertEquals("width ${width}dp", WorkspaceMode.TwoPane, resolved.mode)
            assertTrue("width ${width}dp", resolved.sidebarAsDrawer)
            assertFalse("width ${width}dp", resolved.inlineSidebar)
            assertEquals("width ${width}dp", expectedList, resolved.listWidthDp)
            assertEquals("width ${width}dp", width - expectedList - 1, resolved.detailWidthDp)
            // Below 1002dp no third column can keep a 400dp detail.
            assertFalse("width ${width}dp", resolved.canExpandSidebarInline)
        }
    }

    @Test
    fun inlineExpandControlAppearsExactlyWhenAThirdColumnFits() {
        val belowFloor = layout(
            AdaptiveLayoutPolicy.EXPANDED_MIN_WIDTH_DP,
            WorkspaceWidthClass.Expanded,
            sidebarRequested = false
        )
        // 840dp two-pane has a 479dp detail, but opening the sidebar would leave 238dp.
        assertEquals(WorkspaceMode.TwoPane, belowFloor.mode)
        assertTrue(belowFloor.sidebarAsDrawer)
        assertFalse(belowFloor.canExpandSidebarInline)

        val atFloor = layout(1002, WorkspaceWidthClass.Expanded, sidebarRequested = false)
        assertEquals(WorkspaceMode.TwoPane, atFloor.mode)
        assertTrue(
            "1002dp can host a third column, so the collapsed sidebar must be expandable",
            atFloor.canExpandSidebarInline
        )
        assertEquals(1002 - AdaptiveLayoutPolicy.TWO_PANE_LIST_MAX_WIDTH_DP - 1, atFloor.detailWidthDp)
    }

    @Test
    fun detailWrappingThresholdCoversTheNarrowMediumSplits() {
        // 600dp is the narrowest Medium split (detail 291dp), where the fixed 58dp action row
        // cannot fit the read toggle and PDF action side by side.
        assertTrue(AdaptiveLayoutPolicy.detailRowsMustWrap(layout(600, WorkspaceWidthClass.Medium).detailWidthDp))
        assertTrue(AdaptiveLayoutPolicy.detailRowsMustWrap(layout(650, WorkspaceWidthClass.Medium).detailWidthDp))
        assertFalse(AdaptiveLayoutPolicy.detailRowsMustWrap(layout(700, WorkspaceWidthClass.Medium).detailWidthDp))
        assertFalse(
            AdaptiveLayoutPolicy.detailRowsMustWrap(
                layout(
                    AdaptiveLayoutPolicy.EXPANDED_MIN_WIDTH_DP,
                    WorkspaceWidthClass.Expanded
                ).detailWidthDp
            )
        )
    }

    @Test
    fun mainScreenResolvesFromTheMeasuredWidthAndTheDetailPaneWrapsItsOwnRows() {
        fun source(relativePath: String): String {
            val file = File("src/main/java/io/github/lionelsy/zoteroreader/$relativePath")
            assertTrue("missing source file: ${file.absolutePath}", file.exists())
            return file.readText().replace("\r\n", "\n")
        }

        val main = source("ui/MainScreen.kt")
        assertTrue(
            "the policy must receive the measured content width, not the window size class alone",
            main.contains("availableWidthDp = maxWidth.value.roundToInt()")
        )
        assertTrue(
            "only the ThreePane result may lay out an inline sidebar column",
            main.contains("workspace.mode == WorkspaceMode.ThreePane")
        )
        assertTrue(
            "the list pane must keep a drawer route whenever the sidebar is not inline",
            main.contains("showDrawerMenuButton = workspace.sidebarAsDrawer")
        )
        assertTrue(
            "the inline expand control must follow the policy, not a size class",
            main.contains(
                "showExpandSidebarButton = workspace.canExpandSidebarInline && !workspace.inlineSidebar"
            )
        )

        val detail = source("ui/detail/ItemDetailPane.kt")
        assertTrue(
            "the detail top bar must measure its own width",
            detail.contains("AdaptiveLayoutPolicy.detailRowsMustWrap(")
        )
        assertTrue(
            "the detail top bar must feed the system font scale into the wrap decision",
            detail.contains("maxWidth.value.roundToInt(),") && detail.contains("fontScale")
        )
        assertTrue("the detail top bar must have a wrapped branch", detail.contains("if (wrapRows)"))
        assertTrue(
            "long title rows must wrap instead of overflowing",
            detail.contains("FlowRow(")
        )
    }

    @Test
    fun availableWidthBelowTheMediumFloorFallsBackToSinglePane() {
        // A 600dp/840dp window can report Medium/Expanded while a display cutout and a landscape
        // side navigation bar leave only 556dp of safe content width. Below the 600dp floor the
        // two-pane split would squeeze the detail to 247dp, so the workspace must fall back to a
        // single pane whose detail fills the safe width.
        val medium = layout(556, WorkspaceWidthClass.Medium)
        assertEquals(WorkspaceMode.SinglePane, medium.mode)
        assertEquals(556, medium.detailWidthDp)
        assertEquals(0, medium.listWidthDp)
        assertEquals(0, medium.sidebarWidthDp)
        assertTrue(medium.sidebarAsDrawer)
        assertFalse(medium.inlineSidebar)
        assertFalse(medium.canExpandSidebarInline)

        val expanded = layout(556, WorkspaceWidthClass.Expanded)
        assertEquals(WorkspaceMode.SinglePane, expanded.mode)
        assertEquals(556, expanded.detailWidthDp)
        assertEquals(0, expanded.listWidthDp)
        assertTrue(expanded.sidebarAsDrawer)
        assertFalse(expanded.inlineSidebar)
        assertFalse(expanded.canExpandSidebarInline)

        // The floor itself stays two-pane: 599dp falls back, 600dp keeps list 308 / detail 291.
        assertEquals(WorkspaceMode.SinglePane, layout(599, WorkspaceWidthClass.Medium).mode)
        val atFloor = layout(600, WorkspaceWidthClass.Medium)
        assertEquals(WorkspaceMode.TwoPane, atFloor.mode)
        assertEquals(308, atFloor.listWidthDp)
        assertEquals(291, atFloor.detailWidthDp)
    }

    @Test
    fun safeWidthAfterCutoutAndSideNavFallsBackFromThreePaneWithoutSqueezingDetail() {
        // A 1002dp landscape window (the exact three-pane floor) loses 44dp to a left cutout and
        // 48dp to a right side navigation bar, leaving 910dp of safe content width. Three columns
        // would give the detail only 308dp, below the readable floor, so the workspace must use
        // the two-pane split and keep the detail at 549dp (>= 400dp).
        val safeWidth = 1002 - 44 - 48
        val resolved = layout(safeWidth, WorkspaceWidthClass.Expanded)

        assertEquals(WorkspaceMode.TwoPane, resolved.mode)
        assertEquals(360, resolved.listWidthDp)
        assertEquals(549, resolved.detailWidthDp)
        assertTrue(
            "the safe two-pane detail must stay readable",
            resolved.detailWidthDp >= AdaptiveLayoutPolicy.MIN_THREE_PANE_DETAIL_WIDTH_DP
        )
        assertFalse(resolved.inlineSidebar)
        assertTrue(resolved.sidebarAsDrawer)
        assertFalse("three columns do not fit in the safe width", resolved.canExpandSidebarInline)
    }

    private fun widthsOf(resolved: WorkspaceLayout): Pair<Int, Int> =
        resolved.listWidthDp to resolved.detailWidthDp
}
