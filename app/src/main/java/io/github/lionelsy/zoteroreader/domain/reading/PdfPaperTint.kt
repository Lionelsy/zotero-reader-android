package io.github.lionelsy.zoteroreader.domain.reading

import kotlin.math.roundToInt

internal val PAGE_PLACEHOLDER_SURFACE_LIGHT_ARGB: Int = 0xFFFFFFFF.toInt()
internal val PAGE_PLACEHOLDER_LABEL_LIGHT_ARGB: Int = 0xFF6F6A61.toInt()
internal val PAGE_PLACEHOLDER_SURFACE_NIGHT_ARGB: Int = 0xFF19191B.toInt()
internal val PAGE_PLACEHOLDER_LABEL_NIGHT_ARGB: Int = 0xFF9EA8B8.toInt()

/**
 * The four paper looks of the built-in reader (v1.3.0 eye-comfort tints).
 *
 * [paperArgb] is what the page's white becomes and [inkArgb] what its black becomes; the three
 * page-sheet tokens are what the reader paints behind / over the bitmap while it loads or fails,
 * so the sheet and the tinted page always agree. The values are plain ARGB ints so JVM tests can
 * recompute the WCAG contrast and the colour matrix of exactly what the UI paints.
 */
enum class PdfPaperTint(
    val paperArgb: Int,
    val inkArgb: Int,
    val pageSheetSurfaceArgb: Int,
    val pagePlaceholderLabelArgb: Int,
    val pageSheetErrorContentArgb: Int
) {
    /** The page untouched. */
    ORIGINAL_WHITE(
        paperArgb = 0xFFFFFFFF.toInt(),
        inkArgb = 0xFF000000.toInt(),
        pageSheetSurfaceArgb = PAGE_PLACEHOLDER_SURFACE_LIGHT_ARGB,
        pagePlaceholderLabelArgb = PAGE_PLACEHOLDER_LABEL_LIGHT_ARGB,
        pageSheetErrorContentArgb = 0xFF6B655B.toInt()
    ),
    /** Warm paper: white becomes #F3E4CC, black becomes #33261B. */
    WARM_PAPER(
        paperArgb = 0xFFF3E4CC.toInt(),
        inkArgb = 0xFF33261B.toInt(),
        pageSheetSurfaceArgb = 0xFFF3E4CC.toInt(),
        pagePlaceholderLabelArgb = 0xFF5F584F.toInt(),
        pageSheetErrorContentArgb = 0xFF625A50.toInt()
    ),
    /** Soft gray: white becomes #E0DCD5, black becomes #262320. */
    SOFT_GRAY(
        paperArgb = 0xFFE0DCD5.toInt(),
        inkArgb = 0xFF262320.toInt(),
        pageSheetSurfaceArgb = 0xFFE0DCD5.toInt(),
        pagePlaceholderLabelArgb = 0xFF57534C.toInt(),
        pageSheetErrorContentArgb = 0xFF5A554D.toInt()
    ),
    /** Night: the soft inversion, white becomes #19191B and black becomes #E5E0D8. */
    NIGHT(
        paperArgb = 0xFF19191B.toInt(),
        inkArgb = 0xFFE5E0D8.toInt(),
        pageSheetSurfaceArgb = PAGE_PLACEHOLDER_SURFACE_NIGHT_ARGB,
        pagePlaceholderLabelArgb = PAGE_PLACEHOLDER_LABEL_NIGHT_ARGB,
        pageSheetErrorContentArgb = 0xFF9AA4B2.toInt()
    );

    val isNight: Boolean get() = this == NIGHT

    /**
     * Row-major 4x5 colour matrix in the `android.graphics.ColorMatrix` layout that maps the page
     * bitmap onto this paper, or null when the bitmap must stay untouched ([ORIGINAL_WHITE]).
     *
     * [WARM_PAPER] and [SOFT_GRAY] map every channel linearly from white to the paper colour and
     * from black to the ink colour: a pure red, blue or green moves by at most 11 degrees of hue
     * (cyan on warm paper), so charts keep their colours while the page takes the paper tone.
     * [NIGHT] keeps the soft inversion the reader has always used.
     */
    fun colorMatrixArgb(): FloatArray? = when (this) {
        ORIGINAL_WHITE -> null
        NIGHT -> SOFT_NIGHT_INVERT_COLOR_MATRIX.copyOf()
        WARM_PAPER, SOFT_GRAY -> linearPaperTintMatrix(paperArgb = paperArgb, inkArgb = inkArgb)
    }
}

/**
 * Soft OLED-friendly eye-care inversion matrix:
 * - Pure white paper (#FFFFFF) maps to soft charcoal (#19191B) instead of harsh #000000
 * - Pure black ink (#000000) maps to warm off-white (#E5E0D8) instead of glaring #FFFFFF
 */
internal val SOFT_NIGHT_INVERT_COLOR_MATRIX: FloatArray = floatArrayOf(
    -0.80f, 0f, 0f, 0f, 229f,
    0f, -0.78f, 0f, 0f, 224f,
    0f, 0f, -0.74f, 0f, 216f,
    0f, 0f, 0f, 1f, 0f
)

/**
 * Per-channel linear map: `out = ink + (paper - ink) * in / 255` for each of R, G and B; alpha is
 * passed through. White lands exactly on the paper colour and black exactly on the ink colour.
 */
internal fun linearPaperTintMatrix(paperArgb: Int, inkArgb: Int): FloatArray {
    fun channel(argb: Int, shift: Int): Float = ((argb shr shift) and 0xFF).toFloat()
    fun scale(shift: Int): Float = (channel(paperArgb, shift) - channel(inkArgb, shift)) / 255f
    return floatArrayOf(
        scale(16), 0f, 0f, 0f, channel(inkArgb, 16),
        0f, scale(8), 0f, 0f, channel(inkArgb, 8),
        0f, 0f, scale(0), 0f, channel(inkArgb, 0),
        0f, 0f, 0f, 1f, 0f
    )
}

/**
 * Applies a row-major 4x5 matrix in the `android.graphics.ColorMatrix` layout to one opaque ARGB
 * colour and returns the clamped, rounded result. Pure Kotlin so tests can check where a matrix
 * sends a colour without a graphics runtime.
 */
internal fun mapSolidColorArgb(matrix: FloatArray, argb: Int): Int {
    val r = (argb shr 16) and 0xFF
    val g = (argb shr 8) and 0xFF
    val b = argb and 0xFF
    fun row(index: Int): Int = (matrix[index] * r + matrix[index + 1] * g + matrix[index + 2] * b +
        matrix[index + 3] * 255f + matrix[index + 4]).roundToInt().coerceIn(0, 255)
    return (0xFF shl 24) or (row(0) shl 16) or (row(5) shl 8) or row(10)
}
