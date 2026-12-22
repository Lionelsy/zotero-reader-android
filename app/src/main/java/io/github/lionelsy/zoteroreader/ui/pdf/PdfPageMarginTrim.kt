package io.github.lionelsy.zoteroreader.ui.pdf

import kotlin.math.abs
import kotlin.math.max
import kotlin.math.roundToInt

/**
 * A downsampled luminance copy of a rendered page, 0 = black and 1 = white. The reader samples a
 * page to about a hundred cells per side, so every scan below is a few thousand operations and
 * never allocates in proportion to the real bitmap.
 */
class PageLuminanceRaster private constructor(
    val width: Int,
    val height: Int,
    private val values: FloatArray
) {
    operator fun get(x: Int, y: Int): Float = values[y * width + x]

    companion object {
        /** Smallest raster the scan accepts; anything below is an abnormally small image. */
        const val MIN_DIMENSION: Int = 24

        /**
         * Wraps [values] (row-major, `width * height` entries). Non-finite entries count as
         * paper white and everything is clamped to 0..1. Returns null for a shape that cannot
         * be a page raster.
         */
        fun of(width: Int, height: Int, values: FloatArray): PageLuminanceRaster? {
            if (width <= 0 || height <= 0 || values.size != width * height) return null
            val clean = FloatArray(values.size) { index ->
                val value = values[index]
                if (value.isNaN()) 1f else value.coerceIn(0f, 1f)
            }
            return PageLuminanceRaster(width, height, clean)
        }
    }
}

/** Fractional (0..1) box of the ink on a page, measured from the page's top-left corner. */
data class PageContentBounds(
    val left: Float,
    val top: Float,
    val right: Float,
    val bottom: Float
) {
    val width: Float get() = right - left
    val height: Float get() = bottom - top
    val centerX: Float get() = (left + right) / 2f
}

/** Why a page is left alone and the reader falls back to its ordinary double-tap zoom. */
enum class PageMarginFallback {
    /** The raster is null, too small or has the wrong shape. */
    UNDERSIZED_RASTER,

    /** No ink, a few specks, or a lone page number: nothing worth zooming into. */
    BLANK_PAGE,

    /** The page itself is dark (dark slides); the scan assumes light paper. */
    DARK_BACKGROUND,

    /** Ink runs edge to edge: a full-page figure or bleed page with no margin to trim. */
    FULL_BLEED,

    /** Two blocks separated by an off-centre gutter (text plus a narrow side column). */
    ASYMMETRIC_COLUMNS
}

sealed interface PageMarginResult {
    data class Content(val bounds: PageContentBounds) : PageMarginResult
    data class Fallback(val reason: PageMarginFallback) : PageMarginResult
}

/** The zoom a smart-fit double-tap animates to: a scale and a horizontal pan in pixels. */
data class SmartFitPlan(
    val targetScale: Float,
    val centreOffsetX: Float
)

/**
 * Double-tap smart fit (trim the margins, then fit the width): finds the content box of a page
 * from its luminance and turns it into the zoom that makes the content span the viewport width.
 *
 * Everything here is pure Kotlin over a [PageLuminanceRaster]; the reader supplies the raster
 * from the rendered bitmap (see `samplePageLuminance`). Every page the scan cannot vouch for —
 * blank, dark, full-bleed, asymmetric two-column or abnormally small — is reported as a
 * [PageMarginResult.Fallback] instead of a guess, and nothing in here can throw on odd input.
 */
object PdfPageMarginTrim {
    /** How much darker than the paper a cell must be to count as ink. */
    private const val INK_DELTA = 0.16f

    /** Below this luminance the paper itself is dark and the light-paper scan does not apply. */
    private const val DARK_BACKGROUND_LUMINANCE = 0.5f

    /** A page with less ink than this share of its cells has nothing worth zooming into. */
    private const val MIN_INK_FRACTION = 0.004f

    /** …and its ink must also span at least this share of the page height. */
    private const val MIN_CONTENT_HEIGHT_FRACTION = 0.2f

    /** Content closer than this to both side edges is a bleed page. */
    private const val FULL_BLEED_EDGE_FRACTION = 0.015f

    /** Each column of a two-column page must be at least this wide to count as a column. */
    private const val MIN_COLUMN_FRACTION = 0.12f

    /** A gutter narrower than this is a word space, not a column gap. */
    private const val MIN_GUTTER_WIDTH_FRACTION = 0.012f

    /** A gutter whose centre is further than this from the content centre marks asymmetry. */
    private const val MAX_GUTTER_OFFSET_FRACTION = 0.04f

    /** Column gaps are looked for below this share of the content: titles span the full width. */
    private const val BODY_START_FRACTION = 0.35f

    /** Trimming that magnifies the content by less than this is not worth the jump. */
    private const val MIN_GAIN = 1.04f

    /**
     * Scans [raster] for the content box. Returns [PageMarginResult.Content] only for a light
     * page whose margins can be trimmed with confidence.
     */
    fun findContentBounds(raster: PageLuminanceRaster?): PageMarginResult {
        raster ?: return PageMarginResult.Fallback(PageMarginFallback.UNDERSIZED_RASTER)
        val width = raster.width
        val height = raster.height
        if (width < PageLuminanceRaster.MIN_DIMENSION || height < PageLuminanceRaster.MIN_DIMENSION) {
            return PageMarginResult.Fallback(PageMarginFallback.UNDERSIZED_RASTER)
        }

        // The paper colour is the median of the frame around the page; a page number or a
        // running head touches only a few frame cells and does not move it.
        val frame = max(1, minOf(width, height) / 50)
        val frameValues = ArrayList<Float>(2 * (width + height) * frame)
        for (y in 0 until height) {
            val onHorizontalEdge = y < frame || y >= height - frame
            for (x in 0 until width) {
                if (onHorizontalEdge || x < frame || x >= width - frame) {
                    frameValues.add(raster[x, y])
                }
            }
        }
        frameValues.sort()
        val background = frameValues[frameValues.size / 2]
        if (background < DARK_BACKGROUND_LUMINANCE) {
            return PageMarginResult.Fallback(PageMarginFallback.DARK_BACKGROUND)
        }

        val inkLevel = background - INK_DELTA
        val columnInk = IntArray(width)
        val rowInk = IntArray(height)
        var inkCells = 0
        for (y in 0 until height) {
            for (x in 0 until width) {
                if (raster[x, y] < inkLevel) {
                    columnInk[x]++
                    rowInk[y]++
                    inkCells++
                }
            }
        }
        val minInkCells = max(3, (width * height * MIN_INK_FRACTION).roundToInt())
        if (inkCells < minInkCells) {
            return PageMarginResult.Fallback(PageMarginFallback.BLANK_PAGE)
        }

        // A column or row carries content only when a few of its cells are ink: a stray speck or
        // a hairline in the margin never widens the box.
        val columnMinimum = max(2, (height * 0.02f).roundToInt())
        val rowMinimum = max(2, (width * 0.02f).roundToInt())
        val leftColumn = columnInk.indexOfFirst { it >= columnMinimum }
        val rightColumn = columnInk.indexOfLast { it >= columnMinimum }
        val topRow = rowInk.indexOfFirst { it >= rowMinimum }
        val bottomRow = rowInk.indexOfLast { it >= rowMinimum }
        if (leftColumn < 0 || rightColumn < leftColumn || topRow < 0 || bottomRow < topRow) {
            return PageMarginResult.Fallback(PageMarginFallback.BLANK_PAGE)
        }

        val bounds = PageContentBounds(
            left = leftColumn.toFloat() / width,
            top = topRow.toFloat() / height,
            right = (rightColumn + 1).toFloat() / width,
            bottom = (bottomRow + 1).toFloat() / height
        )
        if (bounds.height < MIN_CONTENT_HEIGHT_FRACTION) {
            return PageMarginResult.Fallback(PageMarginFallback.BLANK_PAGE)
        }
        val edgeCells = (width * FULL_BLEED_EDGE_FRACTION).toFloat()
        if (leftColumn <= edgeCells && (width - 1 - rightColumn) <= edgeCells) {
            return PageMarginResult.Fallback(PageMarginFallback.FULL_BLEED)
        }
        val bodyStartRow = topRow + ((bottomRow - topRow) * BODY_START_FRACTION).roundToInt()
        val bodyColumnInk = IntArray(width)
        for (y in bodyStartRow..bottomRow) {
            for (x in leftColumn..rightColumn) {
                if (raster[x, y] < inkLevel) bodyColumnInk[x]++
            }
        }
        return if (hasOffCentreGutter(bodyColumnInk, columnMinimum, leftColumn, rightColumn, bounds.centerX)) {
            PageMarginResult.Fallback(PageMarginFallback.ASYMMETRIC_COLUMNS)
        } else {
            PageMarginResult.Content(bounds)
        }
    }

    /**
     * Looks for one blank column run in the body of the page that has content of at least
     * [MIN_COLUMN_FRACTION] on both sides (a column gutter) and whose centre sits away from the
     * content's centre. A centred gutter is the ordinary two-column page and is fine.
     */
    private fun hasOffCentreGutter(
        bodyColumnInk: IntArray,
        columnMinimum: Int,
        leftColumn: Int,
        rightColumn: Int,
        contentCentreX: Float
    ): Boolean {
        val width = bodyColumnInk.size
        val minColumnCells = max(2, (width * MIN_COLUMN_FRACTION).roundToInt())
        val minGutterCells = max(2, (width * MIN_GUTTER_WIDTH_FRACTION).roundToInt())
        var widestStart = -1
        var widestLength = 0
        var runStart = -1
        for (x in leftColumn..rightColumn + 1) {
            val blank = x <= rightColumn && bodyColumnInk[x] < columnMinimum
            if (blank) {
                if (runStart < 0) runStart = x
            } else if (runStart >= 0) {
                val length = x - runStart
                val leftBlock = runStart - leftColumn
                val rightBlock = rightColumn - x + 1
                if (length >= minGutterCells && leftBlock >= minColumnCells && rightBlock >= minColumnCells &&
                    length > widestLength
                ) {
                    widestStart = runStart
                    widestLength = length
                }
                runStart = -1
            }
        }
        if (widestStart < 0) return false
        val gutterCentreX = (widestStart + widestLength / 2f) / width
        return abs(gutterCentreX - contentCentreX) > MAX_GUTTER_OFFSET_FRACTION
    }

    /**
     * The zoom that makes [bounds] span the viewport width, keeping [safeMarginFraction] of the
     * viewport free on each side, or null when there is too little to gain or an input is
     * unusable.
     *
     * [pageWidthPx] is the page's laid-out width at scale 1 (the reader already fits the page to
     * the viewport minus its gutters). The plan is expressed in the reader's own coordinates: the
     * page column is scaled about its centre and then panned by [SmartFitPlan.centreOffsetX] to
     * bring the content's centre under the viewport's.
     */
    fun smartFitPlan(
        bounds: PageContentBounds,
        viewportWidthPx: Float,
        pageWidthPx: Float,
        maxScale: Float = 2.6f,
        safeMarginFraction: Float = 0.03f
    ): SmartFitPlan? {
        if (!viewportWidthPx.isFinite() || !pageWidthPx.isFinite() ||
            viewportWidthPx <= 0f || pageWidthPx <= 0f ||
            !bounds.left.isFinite() || !bounds.right.isFinite() ||
            bounds.left < 0f || bounds.right > 1f
        ) {
            return null
        }
        val contentWidth = bounds.width
        if (contentWidth <= 0f) return null
        val safe = if (safeMarginFraction.isFinite()) safeMarginFraction.coerceIn(0f, 0.25f) else 0f
        val usableWidth = viewportWidthPx * (1f - 2f * safe)
        if (usableWidth <= 0f) return null
        val contentScale = usableWidth / (contentWidth * pageWidthPx)
        if (!contentScale.isFinite() || contentScale < MIN_GAIN) return null
        val ceiling = if (maxScale.isFinite() && maxScale >= MIN_GAIN) maxScale else Float.MAX_VALUE
        val scale = contentScale.coerceAtMost(ceiling)
        val maxOffset = viewportWidthPx * (scale - 1f) / 2f
        val centreOffsetX = (-(bounds.centerX - 0.5f) * pageWidthPx * scale).coerceIn(-maxOffset, maxOffset)
        if (!centreOffsetX.isFinite()) return null
        return SmartFitPlan(targetScale = scale, centreOffsetX = centreOffsetX)
    }
}

/**
 * Luminance (0..1) of one `Bitmap.getPixels` colour composited over white, the way the reader
 * draws a page on its white sheet. Transparent pixels are paper.
 */
internal fun pagePixelLuminanceOverWhite(argb: Int): Float {
    val alpha = (argb ushr 24) and 0xFF
    val coverage = alpha / 255f
    fun overWhite(shift: Int): Float {
        val channel = ((argb shr shift) and 0xFF) / 255f
        return channel * coverage + (1f - coverage)
    }
    val red = overWhite(16)
    val green = overWhite(8)
    val blue = overWhite(0)
    return (0.2126f * red + 0.7152f * green + 0.0722f * blue).coerceIn(0f, 1f)
}
