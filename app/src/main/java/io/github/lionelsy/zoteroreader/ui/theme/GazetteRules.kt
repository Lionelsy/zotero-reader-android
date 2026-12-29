package io.github.lionelsy.zoteroreader.ui.theme

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.HorizontalDivider
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.drawscope.DrawScope
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.dp

/** Single semantic-free ornament per visible pane. A reader may supply its own chrome colour. */
@Composable
internal fun GazetteMastheadRule(
    modifier: Modifier = Modifier,
    inset: Dp = GazetteMetrics.margin,
    color: Color = ZoteroStudyTheme.extendedColors.gazetteRule
) {
    val height = with(LocalDensity.current) { GazetteMetrics.ruleHeightPx(density).toDp() }
    Canvas(modifier.fillMaxWidth().padding(horizontal = inset).height(height)) {
        drawRect(color, size = Size(size.width, GazetteMetrics.HEAVY_DP * density))
        drawRect(
            color,
            topLeft = Offset(0f, GazetteMetrics.LIGHT_START_DP * density),
            size = Size(size.width, GazetteMetrics.LIGHT_DP * density)
        )
    }
}

@Composable
internal fun GazetteSectionRule(modifier: Modifier = Modifier) {
    HorizontalDivider(modifier, GazetteMetrics.sectionRule, ZoteroStudyTheme.extendedColors.gazetteRule)
}

/** A dotted leader occupies only the space the adjacent text can spare. */
@Composable
internal fun GazetteLeader(modifier: Modifier = Modifier) {
    val color = ZoteroStudyTheme.extendedColors.gazetteRail
    Canvas(modifier.height(2.dp)) {
        drawGazetteLeader(
            color = color,
            startX = 0f,
            endX = size.width,
            centerY = center.y
        )
    }
}

internal fun DrawScope.drawGazetteLeader(
    color: Color,
    startX: Float,
    endX: Float,
    centerY: Float
) {
    val step = 4.dp.toPx()
    var x = startX + step / 2f
    while (x < endX) {
        drawCircle(color, 0.6.dp.toPx(), Offset(x, centerY))
        x += step
    }
}

/** Paint inside the paper, so opening a row cannot move a title or its hit area. */
internal fun Modifier.gazetteEdge(color: Color): Modifier = drawBehind {
    val width = GazetteMetrics.edge.toPx()
    val left = if (layoutDirection == LayoutDirection.Ltr) 0f else size.width - width
    drawRect(color, Offset(left, 0f), Size(width, size.height))
}
