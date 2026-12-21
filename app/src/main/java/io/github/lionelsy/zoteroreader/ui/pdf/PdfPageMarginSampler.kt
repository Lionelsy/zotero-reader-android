package io.github.lionelsy.zoteroreader.ui.pdf

import android.graphics.Bitmap

/**
 * Turns a rendered page bitmap into the small luminance raster the margin scan works on.
 *
 * Every cell keeps the darkest pixel inside it, so a glyph stem one pixel wide is still seen as
 * ink when the page is reduced to about a hundred cells per side. The bitmap is read one row at
 * a time into a single `IntArray`, so memory never depends on the page size. A recycled or
 * hardware bitmap, or a bitmap recycled while it is read, yields null and the reader keeps its
 * ordinary double-tap zoom.
 */
internal fun samplePageLuminance(bitmap: Bitmap, targetWidth: Int = 96): PageLuminanceRaster? {
    if (targetWidth <= 0 || bitmap.isRecycled || bitmap.width <= 0 || bitmap.height <= 0) return null
    return try {
        val sourceWidth = bitmap.width
        val sourceHeight = bitmap.height
        val sampleWidth = targetWidth.coerceAtMost(sourceWidth)
        val sampleHeight = (sampleWidth.toLong() * sourceHeight / sourceWidth).coerceIn(1L, 192L).toInt()
        val row = IntArray(sourceWidth)
        val values = FloatArray(sampleWidth * sampleHeight) { 1f }
        for (y in 0 until sourceHeight) {
            bitmap.getPixels(row, 0, sourceWidth, 0, y, sourceWidth, 1)
            val sampleY = (y.toLong() * sampleHeight / sourceHeight).toInt().coerceIn(0, sampleHeight - 1)
            val rowOffset = sampleY * sampleWidth
            for (x in 0 until sourceWidth) {
                val sampleX = (x.toLong() * sampleWidth / sourceWidth).toInt().coerceIn(0, sampleWidth - 1)
                val value = pagePixelLuminanceOverWhite(row[x])
                val index = rowOffset + sampleX
                if (value < values[index]) values[index] = value
            }
        }
        PageLuminanceRaster.of(sampleWidth, sampleHeight, values)
    } catch (recycled: IllegalStateException) {
        null
    } catch (badBounds: IllegalArgumentException) {
        null
    }
}
