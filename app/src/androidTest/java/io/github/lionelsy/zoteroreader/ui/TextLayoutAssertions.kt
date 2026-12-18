package io.github.lionelsy.zoteroreader.ui

import androidx.compose.ui.text.TextLayoutResult
import org.junit.Assert.assertTrue

/**
 * Asserts that [layout] shows all its lines without horizontal or vertical clipping or ellipsis.
 *
 * [TextLayoutResult.hasVisualOverflow] compares the node width with the paragraph's constraint
 * width, so a short single-line label measured under loose constraints reports overflow even when
 * every glyph fits. Checking the laid-out line bounds and ellipsis flags measures the rendered
 * result itself.
 */
fun assertTextNotClipped(layout: TextLayoutResult, message: String) {
    assertTrue("$message (no lines laid out)", layout.lineCount > 0)
    for (line in 0 until layout.lineCount) {
        assertTrue(
            "$message (line $line is ellipsized, size=${layout.size}, " +
                "lineRight=${layout.getLineRight(line)})",
            !layout.isLineEllipsized(line)
        )
        val left = layout.getLineLeft(line)
        val right = layout.getLineRight(line)
        assertTrue(
            "$message (line $line is clipped horizontally, size=${layout.size}, " +
                "lineLeft=$left, lineRight=$right, constraints=${layout.layoutInput.constraints})",
            left >= -1f && right <= layout.size.width + 1f
        )
    }
    val lastLine = layout.lineCount - 1
    assertTrue(
        "$message (last line is clipped vertically, size=${layout.size}, " +
            "lineBottom=${layout.getLineBottom(lastLine)})",
        layout.getLineBottom(lastLine) <= layout.size.height + 1f
    )
}
