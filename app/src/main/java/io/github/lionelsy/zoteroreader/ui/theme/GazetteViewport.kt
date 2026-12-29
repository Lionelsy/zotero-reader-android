package io.github.lionelsy.zoteroreader.ui.theme

import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.layout.layout
import androidx.compose.ui.unit.dp

/**
 * Only the chrome may overflow here. Keep the lazy list, HTML body or PDF outside this scroll
 * container. Use the parent's remaining height after system insets and any fixed controls.
 */
@Composable
internal fun GazetteHeader(content: @Composable ColumnScope.() -> Unit) {
    Column(
        modifier = Modifier
            .fillMaxWidth()
            .layout { measurable, constraints ->
                val bounded = if (constraints.hasBoundedHeight) {
                    val cap = gazetteHeaderCapPx(constraints.maxHeight, 192.dp.roundToPx())
                    constraints.copy(maxHeight = cap.coerceAtLeast(constraints.minHeight))
                } else constraints
                val child = measurable.measure(bounded)
                layout(child.width, child.height) { child.placeRelative(0, 0) }
            }
            .verticalScroll(rememberScrollState()),
        content = content
    )
}

// Leave half a short window, or up to 192dp on a tall one, for actual content.
internal fun gazetteHeaderCapPx(availablePx: Int, bodyReservePx: Int): Int =
    availablePx - minOf(availablePx / 2, bodyReservePx)
