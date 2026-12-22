package io.github.lionelsy.zoteroreader.ui.pdf

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.requiredSize
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.MutableFloatState
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.test.SemanticsNodeInteraction
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performTouchInput
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.dp
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import io.github.lionelsy.zoteroreader.ResourceAppStrings
import io.github.lionelsy.zoteroreader.ZoteroOdApplication
import io.github.lionelsy.zoteroreader.ui.theme.ZoteroStudyTheme
import java.io.ByteArrayOutputStream
import java.io.File
import java.util.Locale
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

/**
 * Instrumented regression tests for the real [PdfDocumentCanvas] gesture pipeline on a real
 * multi-page PDF, a real [PdfPageRenderer] and a real [LazyListState].
 *
 * At 2x zoom the canvas's LazyColumn disables native user scrolling (`userScrollEnabled = false`)
 * and the pinch/pan gesture layer owns single-finger drags. These tests dispatch real touch
 * streams and pin:
 * - swiping up past the bottom pan boundary scrolls the LazyColumn forward to later pages;
 * - swiping down past the top pan boundary scrolls the LazyColumn backward to earlier pages;
 * - the zoomed canvas isolates native rolling, while `dispatchRawDelta` on the same list state
 *   still scrolls it and horizontal drags move `offsetX` with the finger without touching the list;
 * - pinching back to 1x and lifting one finger hands the remaining finger to list scrolling
 *   instead of dropping it into a dead zone until all fingers are lifted.
 */
@RunWith(AndroidJUnit4::class)
class PdfZoomPanUiTest {

    @get:Rule
    val composeRule = createComposeRule()

    private val app: ZoteroOdApplication =
        ApplicationProvider.getApplicationContext<ZoteroOdApplication>()

    private lateinit var pdfFile: File
    private lateinit var renderer: PdfPageRenderer

    @Before
    fun openDocument() {
        pdfFile = File(app.cacheDir, "zoom-pan-${System.nanoTime()}.pdf").apply {
            writeBytes(multiPagePdf(PAGE_COUNT))
        }
        renderer = runBlocking {
            PdfPageRenderer.open(pdfFile, ResourceAppStrings(app.resources))
        }.getOrThrow()
    }

    @After
    fun closeDocument() {
        if (::renderer.isInitialized) renderer.close()
        if (::pdfFile.isInitialized) pdfFile.delete()
    }

    private class CanvasHandle(
        val listState: LazyListState,
        val scale: MutableFloatState,
        val offsetX: MutableFloatState,
        val offsetY: MutableFloatState
    )

    private fun positionOf(listState: LazyListState): Pair<Int, Int> =
        listState.firstVisibleItemIndex to listState.firstVisibleItemScrollOffset

    /**
     * Renders [initialItem] at the tier the 2x canvas asks for before composing, so the visible
     * page shows its bitmap immediately instead of an indeterminate loading spinner that would
     * keep the Compose test clock busy.
     */
    private fun launchCanvas(initialItem: Int): CanvasHandle {
        val tier = PdfRenderTier.forZoom(INITIAL_SCALE)
        val preview = runBlocking {
            renderer.renderPage(initialItem, BASE_RENDER_WIDTH_PX, tier)
        }
        assertNotNull("the real PDF page must render before the canvas is shown", preview)

        val scaleState = mutableFloatStateOf(INITIAL_SCALE)
        val offsetXState = mutableFloatStateOf(0f)
        val offsetYState = mutableFloatStateOf(0f)
        var listState: LazyListState? = null

        composeRule.setContent {
            ZoteroStudyTheme(darkTheme = false) {
                CompositionLocalProvider(LocalDensity provides Density(density = 1f, fontScale = 1f)) {
                    Box(
                        modifier = Modifier
                            .requiredSize(CANVAS_WIDTH_DP.dp, CANVAS_HEIGHT_DP.dp)
                            .testTag(CANVAS_TAG)
                    ) {
                        val rememberedListState = rememberLazyListState(
                            initialFirstVisibleItemIndex = initialItem
                        )
                        listState = rememberedListState
                        PdfDocumentCanvas(
                            renderer = renderer,
                            listState = rememberedListState,
                            currentPageIndex = initialItem,
                            isTwoPageSpread = false,
                            nightInvert = false,
                            scale = scaleState.floatValue,
                            offsetX = offsetXState.floatValue,
                            offsetY = offsetYState.floatValue,
                            targetRenderTier = tier,
                            topContentPadding = 0.dp,
                            bottomContentPadding = 0.dp,
                            onViewportSizeChanged = {},
                            onPinchOrPan = { newScale, newOffsetX, newOffsetY ->
                                scaleState.floatValue = newScale
                                offsetXState.floatValue = newOffsetX
                                offsetYState.floatValue = newOffsetY
                            },
                            onZoomInteractionChanged = {},
                            onSingleTap = {},
                            onDoubleTap = {}
                        )
                    }
                }
            }
        }
        composeRule.waitForIdle()
        var resolvedListState: LazyListState? = null
        composeRule.runOnIdle {
            val state = requireNotNull(listState) { "PdfDocumentCanvas did not compose" }
            assertEquals(
                "the LazyColumn must start on the requested page row",
                initialItem,
                state.firstVisibleItemIndex
            )
            assertEquals(0, state.firstVisibleItemScrollOffset)
            resolvedListState = state
        }
        return CanvasHandle(
            requireNotNull(resolvedListState),
            scaleState,
            offsetXState,
            offsetYState
        )
    }

    /** Injects a real single-finger drag as [steps] moves of [step] pixels each. */
    private fun drag(node: SemanticsNodeInteraction, start: Offset, step: Offset, steps: Int) {
        node.performTouchInput {
            down(0, start)
            repeat(steps) {
                moveBy(0, step, 16L)
            }
            up(0)
        }
    }

    @Test
    fun zoomedSwipeUpPastTheBottomBoundaryAdvancesTheRealList() {
        val canvas = launchCanvas(initialItem = 0)
        val before = composeRule.runOnIdle { positionOf(canvas.listState) }
        assertEquals(0, before.first)
        assertEquals(0, before.second)

        // 2x on a 360x640 px viewport -> maxY = 320. 20 steps of 24 px = 480 px upward:
        // 320 px pan the offset to -maxY and the remaining overflow becomes positive raw delta.
        drag(
            node = composeRule.onNodeWithTag(CANVAS_TAG),
            start = Offset(180f, 560f),
            step = Offset(0f, -24f),
            steps = 20
        )
        composeRule.waitForIdle()

        composeRule.runOnIdle {
            assertEquals("scale must stay at 2x", 2f, canvas.scale.floatValue, 1e-4f)
            assertTrue("offsetX must be finite", canvas.offsetX.floatValue.isFinite())
            val offsetY = canvas.offsetY.floatValue
            assertTrue("offsetY must be finite", offsetY.isFinite())
            assertEquals(
                "offsetY must clamp at the bottom boundary -maxY",
                -320f,
                offsetY,
                1f
            )
            val after = positionOf(canvas.listState)
            assertTrue(
                "a zoomed swipe up past the bottom boundary must scroll the real LazyColumn " +
                    "forward (before=$before, after=$after)",
                after.first > before.first ||
                    (after.first == before.first && after.second > before.second)
            )
        }
    }

    @Test
    fun zoomedSwipeDownPastTheTopBoundaryMovesTheRealListBackward() {
        val canvas = launchCanvas(initialItem = 2)
        val before = composeRule.runOnIdle { positionOf(canvas.listState) }
        assertEquals(2, before.first)
        assertEquals(0, before.second)

        // 20 steps of 24 px = 480 px downward past maxY = 320 -> positive overflow becomes a
        // negative raw delta that must move the list back to earlier rows.
        drag(
            node = composeRule.onNodeWithTag(CANVAS_TAG),
            start = Offset(180f, 80f),
            step = Offset(0f, 24f),
            steps = 20
        )
        composeRule.waitForIdle()

        composeRule.runOnIdle {
            assertEquals("scale must stay at 2x", 2f, canvas.scale.floatValue, 1e-4f)
            val offsetY = canvas.offsetY.floatValue
            assertTrue("offsetY must be finite", offsetY.isFinite())
            assertEquals(
                "offsetY must clamp at the top boundary +maxY",
                320f,
                offsetY,
                1f
            )
            val after = positionOf(canvas.listState)
            assertTrue(
                "a zoomed swipe down past the top boundary must scroll the real LazyColumn " +
                    "backward (before=$before, after=$after)",
                after.first < before.first ||
                    (after.first == before.first && after.second < before.second)
            )
        }
    }

    @Test
    fun pinchDownToUnitScaleHandsTheRemainingFingerToRealListScrolling() {
        val canvas = launchCanvas(initialItem = 0)
        val node = composeRule.onNodeWithTag(CANVAS_TAG)
        val before = composeRule.runOnIdle { positionOf(canvas.listState) }
        assertEquals(0, before.first)
        assertEquals(0, before.second)

        node.performTouchInput {
            // Two fingers start 80 px apart at 2x and pinch together to 32 px over 6 pairs of
            // 4 px moves, clamping the scale back to 1x (<= ZOOM_ACTIVE_EPSILON).
            down(0, Offset(140f, 320f))
            down(1, Offset(220f, 320f))
            repeat(6) {
                moveBy(0, Offset(4f, 0f), 16L)
                moveBy(1, Offset(-4f, 0f), 16L)
            }
            // Lift one finger and keep sliding the remaining finger upward in the same gesture:
            // the list must scroll instead of falling into a dead zone until all fingers lift.
            up(1)
            repeat(10) {
                moveBy(0, Offset(0f, -12f), 16L)
            }
            up(0)
        }
        composeRule.waitForIdle()

        composeRule.runOnIdle {
            assertTrue(
                "the pinch must end at or below the zoom-active epsilon, was ${canvas.scale.floatValue}",
                canvas.scale.floatValue <= 1.02f
            )
            assertTrue("offsetX must be finite", canvas.offsetX.floatValue.isFinite())
            assertTrue("offsetY must be finite", canvas.offsetY.floatValue.isFinite())
            val after = positionOf(canvas.listState)
            assertTrue(
                "the remaining finger after a pinch to 1x must scroll the real list forward " +
                    "through most of its 120 px drag (before=$before, after=$after)",
                after.first > before.first ||
                    (after.first == before.first && after.second >= before.second + 60)
            )
        }
    }

    @Test
    fun zoomedCanvasIsolatesNativeScrollYetRawDeltaAndHorizontalPanWork() {
        val canvas = launchCanvas(initialItem = 0)
        val node = composeRule.onNodeWithTag(CANVAS_TAG)
        val startPosition = composeRule.runOnIdle { positionOf(canvas.listState) }

        // 1) An in-bounds vertical drag only pans the zoom layer: the zoomed LazyColumn has
        // userScrollEnabled = false, so the real list must not move at all.
        drag(node, start = Offset(180f, 380f), step = Offset(0f, -10f), steps = 12)
        composeRule.waitForIdle()
        composeRule.runOnIdle {
            val offsetY = canvas.offsetY.floatValue
            assertTrue("offsetY must be finite", offsetY.isFinite())
            assertTrue("offsetY must follow the upward drag, was $offsetY", offsetY < 0f)
            assertTrue("offsetY must stay inside -maxY, was $offsetY", offsetY >= -320.5f)
            assertEquals(
                "an in-bounds zoomed pan must not move the real list",
                startPosition,
                positionOf(canvas.listState)
            )
        }

        // 2) Even with userScrollEnabled = false, dispatchRawDelta on the same real LazyListState
        // must still scroll it: positive forward, negative back.
        composeRule.runOnIdle {
            canvas.listState.dispatchRawDelta(50f)
        }
        composeRule.waitForIdle()
        val afterForward = composeRule.runOnIdle {
            val position = positionOf(canvas.listState)
            assertTrue(
                "dispatchRawDelta(+50) must scroll the userScrollEnabled=false list forward " +
                    "(before=$startPosition, after=$position)",
                position.first > startPosition.first ||
                    (position.first == startPosition.first && position.second > startPosition.second)
            )
            position
        }
        composeRule.runOnIdle {
            canvas.listState.dispatchRawDelta(-20f)
        }
        composeRule.waitForIdle()
        composeRule.runOnIdle {
            val afterBackward = positionOf(canvas.listState)
            assertTrue(
                "dispatchRawDelta(-20) must move the list back (before=$afterForward, after=$afterBackward)",
                afterBackward.first < afterForward.first ||
                    (afterBackward.first == afterForward.first && afterBackward.second < afterForward.second)
            )
        }

        // 3) Horizontal drags move offsetX with the finger and never scroll the list.
        val listBeforeHorizontal = composeRule.runOnIdle { positionOf(canvas.listState) }
        val offsetXBefore = composeRule.runOnIdle { canvas.offsetX.floatValue }
        drag(node, start = Offset(140f, 320f), step = Offset(12f, 0f), steps = 10)
        composeRule.waitForIdle()
        composeRule.runOnIdle {
            val offsetX = canvas.offsetX.floatValue
            assertTrue("offsetX must be finite", offsetX.isFinite())
            assertTrue(
                "dragging right must increase offsetX (before=$offsetXBefore, after=$offsetX)",
                offsetX > offsetXBefore
            )
            assertTrue("offsetX must stay inside maxX=180, was $offsetX", offsetX <= 180.5f)
            assertEquals(
                "horizontal pan must not scroll the real list",
                listBeforeHorizontal,
                positionOf(canvas.listState)
            )
        }
        val offsetXAfterRight = composeRule.runOnIdle { canvas.offsetX.floatValue }

        drag(node, start = Offset(300f, 320f), step = Offset(-16f, 0f), steps = 10)
        composeRule.waitForIdle()
        composeRule.runOnIdle {
            val offsetX = canvas.offsetX.floatValue
            assertTrue("offsetX must be finite", offsetX.isFinite())
            assertTrue(
                "dragging left must decrease offsetX (before=$offsetXAfterRight, after=$offsetX)",
                offsetX < offsetXAfterRight
            )
            assertTrue("offsetX must stay inside -maxX=-180, was $offsetX", offsetX >= -180.5f)
            assertEquals(
                "horizontal pan must not scroll the real list",
                listBeforeHorizontal,
                positionOf(canvas.listState)
            )
        }
    }

    private fun multiPagePdf(pageCount: Int): ByteArray {
        val objects = mutableListOf<String>()
        objects += "<< /Type /Catalog /Pages 2 0 R >>"
        val pageObjects = (0 until pageCount).map { 3 + it * 2 }
        val contentObjects = (0 until pageCount).map { 4 + it * 2 }
        val fontObject = 3 + pageCount * 2
        objects += "<< /Type /Pages /Kids [${pageObjects.joinToString(" ") { "$it 0 R" }}] " +
            "/Count $pageCount >>"
        for (index in 0 until pageCount) {
            val content = "BT /F1 12 Tf 20 100 Td (Page ${index + 1}) Tj ET"
            objects += "<< /Type /Page /Parent 2 0 R /MediaBox [0 0 100 300] " +
                "/Resources << /Font << /F1 $fontObject 0 R >> >> " +
                "/Contents ${contentObjects[index]} 0 R >>"
            objects += "<< /Length ${content.length} >>\nstream\n$content\nendstream"
        }
        objects += "<< /Type /Font /Subtype /Type1 /BaseFont /Helvetica >>"
        val out = ByteArrayOutputStream()
        out.write("%PDF-1.4\n".toByteArray(Charsets.US_ASCII))
        val offsets = IntArray(objects.size)
        objects.forEachIndexed { index, body ->
            offsets[index] = out.size()
            out.write("${index + 1} 0 obj\n$body\nendobj\n".toByteArray(Charsets.US_ASCII))
        }
        val xrefOffset = out.size()
        out.write("xref\n0 ${objects.size + 1}\n".toByteArray(Charsets.US_ASCII))
        out.write("0000000000 65535 f \n".toByteArray(Charsets.US_ASCII))
        offsets.forEach { offset ->
            out.write(
                String.format(Locale.US, "%010d 00000 n \n", offset)
                    .toByteArray(Charsets.US_ASCII)
            )
        }
        val trailer = "trailer\n<< /Size ${objects.size + 1} /Root 1 0 R >>\n" +
            "startxref\n$xrefOffset\n%%EOF\n"
        out.write(trailer.toByteArray(Charsets.US_ASCII))
        return out.toByteArray()
    }

    private companion object {
        const val PAGE_COUNT = 6
        const val INITIAL_SCALE = 2f
        const val CANVAS_WIDTH_DP = 360
        const val CANVAS_HEIGHT_DP = 640
        const val BASE_RENDER_WIDTH_PX = 340
        const val CANVAS_TAG = "pdf_zoom_pan_canvas"
    }
}
