package io.github.lionelsy.zoteroreader.ui.list

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.progressSemantics
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Close
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.Immutable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.drawWithCache
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.drawscope.clipRect
import androidx.compose.ui.graphics.drawscope.scale
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import io.github.lionelsy.zoteroreader.R
import io.github.lionelsy.zoteroreader.ui.theme.GazetteMetrics
import io.github.lionelsy.zoteroreader.ui.theme.GazetteType
import io.github.lionelsy.zoteroreader.ui.theme.ZoteroStudyTheme

/** `testTag` values of the continue-reading card, for device tests that must not match on text. */
object ContinueReadingCardTestTags {
    const val CARD = "continue_reading_card"
    const val DISMISS = "continue_reading_dismiss"
}

/**
 * What the list-top "continue reading" card shows: the item the reader last left, which of its
 * PDFs, and where. Plain data so the visibility rule below is unit-tested on the JVM; the host
 * resolves [editionLabel] from string resources (null for the plain original PDF).
 */
@Immutable
data class ContinueReadingUiState(
    val itemKey: String,
    val title: String,
    val attachmentKey: String,
    /** Last read page, 0-based. */
    val pageIndex: Int,
    /** Pages in the document, or 0 when unknown. */
    val totalPages: Int,
    /** When the reader last left that page (epoch milliseconds); 0 means "no record". */
    val lastReadAtEpochMillis: Long,
    val editionLabel: String? = null
)

/**
 * One closed card. It hides only the exact reading record the user closed; as soon as the same
 * item is read again (a new [ContinueReadingUiState.lastReadAtEpochMillis]) the card returns.
 */
data class ContinueReadingDismissal(
    val itemKey: String,
    val lastReadAtEpochMillis: Long
) {
    fun hides(state: ContinueReadingUiState): Boolean =
        state.itemKey == itemKey && state.lastReadAtEpochMillis == lastReadAtEpochMillis
}

/** Visibility and progress rules of the continue-reading card. Pure Kotlin. */
object ContinueReadingPolicy {
    /** Share of the document read, 0..1; 0 while the page count is unknown. */
    fun progressFraction(state: ContinueReadingUiState): Float {
        if (state.totalPages <= 0 || state.pageIndex < 0) return 0f
        return ((state.pageIndex + 1).toFloat() / state.totalPages).coerceIn(0f, 1f)
    }

    /**
     * The card shows for a real reading record of a named item and stays hidden after the user
     * closed it, until the item is read again or the record moves to another item.
     */
    fun isVisible(state: ContinueReadingUiState?, dismissal: ContinueReadingDismissal?): Boolean {
        if (state == null) return false
        if (state.itemKey.isBlank() || state.title.isBlank()) return false
        if (state.lastReadAtEpochMillis <= 0L || state.pageIndex < 0) return false
        return dismissal?.hides(state) != true
    }
}

/** Only the single lead story owns an engraving. At large type, yield its width to the text. */
internal fun leadPlateWidthDp(contentWidthDp: Float, fontScale: Float): Int {
    val narrow = contentWidthDp <= (GazetteMetrics.narrowWidth - GazetteMetrics.margin * 2).value
    val plate = if (narrow) 58 else 74
    val gap = if (narrow) 10 else 13
    return if (contentWidthDp - plate - gap >= 164f * fontScale.coerceAtLeast(1f)) plate else 0
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
fun ContinueReadingCard(
    state: ContinueReadingUiState,
    onContinue: () -> Unit,
    onDismiss: () -> Unit,
    modifier: Modifier = Modifier
) {
    val colors = MaterialTheme.colorScheme
    val label = stringResource(R.string.reader_continue_reading_label)
    val pageText = if (state.totalPages > 0) {
        stringResource(R.string.reader_continue_reading_page_of_total, state.pageIndex + 1, state.totalPages)
    } else {
        stringResource(R.string.reader_continue_reading_page, state.pageIndex + 1)
    }
    val progress = ContinueReadingPolicy.progressFraction(state)
    val extended = ZoteroStudyTheme.extendedColors
    BoxWithConstraints(modifier.fillMaxWidth().background(colors.background)) {
        val narrow = maxWidth <= GazetteMetrics.narrowWidth - GazetteMetrics.margin * 2
        val plate = leadPlateWidthDp(maxWidth.value, LocalDensity.current.fontScale)
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .heightIn(min = GazetteMetrics.touch)
                .clickable(onClickLabel = label, role = Role.Button, onClick = onContinue)
                .testTag(ContinueReadingCardTestTags.CARD)
                .padding(top = 14.dp, bottom = 15.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            if (plate > 0) {
                LeadEngraving(Modifier.width(plate.dp).aspectRatio(74f / 96f))
                Spacer(Modifier.width(if (narrow) 10.dp else 13.dp))
            }
            Column(Modifier.weight(1f)) {
                Row(
                    modifier = Modifier.fillMaxWidth().padding(end = GazetteMetrics.touch),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Text(
                        text = label,
                        style = GazetteType.kicker,
                        color = colors.onPrimary,
                        modifier = Modifier.background(colors.primary).padding(horizontal = 6.dp, vertical = 3.dp)
                    )
                    Spacer(Modifier.width(9.dp))
                    HorizontalDivider(Modifier.weight(1f), color = extended.hairlineDivider)
                }
                Text(
                    text = state.title,
                    modifier = Modifier.padding(vertical = 9.dp),
                    style = if (narrow) GazetteType.narrowLeadTitle else GazetteType.leadTitle,
                    color = colors.onBackground,
                    maxLines = 2,
                    overflow = TextOverflow.Ellipsis
                )
                FlowRow(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(5.dp, Alignment.End),
                    verticalArrangement = Arrangement.spacedBy(4.dp)
                ) {
                    state.editionLabel?.takeIf { it.isNotBlank() }?.let { edition ->
                        Text(
                            text = edition,
                            style = MaterialTheme.typography.labelSmall,
                            color = extended.bilingualBadgeText,
                            modifier = Modifier
                                .background(extended.bilingualBadgeBg, RoundedCornerShape(GazetteMetrics.chipRadius))
                                .padding(horizontal = 6.dp, vertical = 2.dp)
                        )
                    }
                    Text(
                        text = pageText,
                        style = GazetteType.folio,
                        color = colors.onSurfaceVariant,
                        modifier = Modifier.padding(vertical = 2.dp)
                    )
                }
                if (progress > 0f) {
                    Spacer(Modifier.height(7.dp))
                    Box(
                        Modifier.fillMaxWidth().height(3.dp)
                            .background(extended.hairlineDivider)
                            .progressSemantics(progress)
                    ) {
                        Spacer(Modifier.fillMaxHeight().fillMaxWidth(progress).background(colors.primary))
                    }
                }
            }
        }
        // Sibling rather than a second action merged into the resume target.
        IconButton(
            onClick = onDismiss,
            modifier = Modifier
                .align(Alignment.TopEnd)
                .size(GazetteMetrics.touch)
                .testTag(ContinueReadingCardTestTags.DISMISS)
        ) {
            Icon(
                imageVector = Icons.Rounded.Close,
                contentDescription = stringResource(R.string.reader_continue_reading_dismiss),
                tint = colors.onBackground,
                modifier = Modifier.size(18.dp)
            )
        }
    }
}

/** The two-ink plate is cached at its measured size and never touches the PDF renderer. */
@Composable
private fun LeadEngraving(modifier: Modifier) {
    val colors = MaterialTheme.colorScheme
    val ink = colors.onBackground
    val accent = colors.primary
    val outline = ZoteroStudyTheme.extendedColors.gazetteRule
    Spacer(
        modifier.background(colors.surface).border(1.dp, outline).drawWithCache {
            val bird = Path().apply {
                moveTo(9f, 40f)
                cubicTo(13f, 39.3f, 16.7f, 40.7f, 20f, 44f)
                lineTo(24f, 39f)
                lineTo(28f, 39.6f)
                lineTo(25f, 40.8f)
                lineTo(22f, 47.8f)
                cubicTo(21.3f, 49.8f, 18.3f, 51.5f, 13f, 52.8f)
                lineTo(17f, 46.8f)
                cubicTo(13f, 45.5f, 10.3f, 43.2f, 9f, 40f)
                close()
            }
            val hillside = Path().apply {
                moveTo(0f, 63f)
                cubicTo(24f, 89f, 50f, 45f, 75f, 52f)
                lineTo(75f, 96f)
                lineTo(0f, 96f)
                close()
            }
            val ridge = Path().apply {
                moveTo(0f, 85f)
                cubicTo(23f, 84f, 42f, 60f, 75f, 82f)
                lineTo(75f, 96f)
                lineTo(0f, 96f)
                close()
            }
            val orbit = Stroke(width = 0.52f)
            val centerSun = Offset(47f, 34f)
            onDrawBehind {
                clipRect {
                    scale(size.width / 74f, size.height / 96f, pivot = Offset.Zero) {
                        repeat(32) { index ->
                            val y = index * 3f + 2f
                            drawLine(ink, Offset(0f, y), Offset(74f, y), strokeWidth = 0.44f, alpha = 0.28f)
                        }
                        repeat(4) { index ->
                            drawCircle(accent, 22f + 4f * index, centerSun, alpha = 0.72f, style = orbit)
                        }
                        drawCircle(accent, 18f, centerSun)
                        drawPath(bird, ink)
                        drawPath(hillside, ink)
                        drawPath(ridge, colors.background)
                    }
                }
            }
        }
    )
}
