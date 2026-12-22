package io.github.lionelsy.zoteroreader.ui.list

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.MenuBook
import androidx.compose.material.icons.rounded.Close
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.Immutable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import io.github.lionelsy.zoteroreader.R
import io.github.lionelsy.zoteroreader.ui.theme.PdfReaderAccessibility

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

/**
 * The list-top "continue reading" card (v1.3.0): a B+ terracotta-tinted card that reopens the
 * last read PDF at its last page. Self-contained on purpose: the host passes a
 * [ContinueReadingUiState] and two callbacks, and owns persistence (Part 2 wires it to the
 * ViewModel and the list).
 */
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
    val metaText = listOfNotNull(state.editionLabel?.takeIf { it.isNotBlank() }, pageText)
        .joinToString(" · ")
    val progress = ContinueReadingPolicy.progressFraction(state)

    Surface(
        shape = MaterialTheme.shapes.large,
        color = colors.primaryContainer,
        modifier = modifier.fillMaxWidth()
    ) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .heightIn(min = PdfReaderAccessibility.MIN_TOUCH_TARGET_DP.dp + 8.dp)
                .clickable(onClickLabel = label, role = Role.Button, onClick = onContinue)
                .testTag(ContinueReadingCardTestTags.CARD)
                .padding(start = 16.dp, top = 12.dp, bottom = 12.dp, end = 4.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            Box(
                modifier = Modifier
                    .size(44.dp)
                    .clip(CircleShape)
                    .background(colors.surface),
                contentAlignment = Alignment.Center
            ) {
                Icon(
                    imageVector = Icons.AutoMirrored.Rounded.MenuBook,
                    contentDescription = null,
                    tint = colors.primary
                )
            }
            Spacer(modifier = Modifier.width(12.dp))
            Column(modifier = Modifier.weight(1f)) {
                Text(
                    text = label,
                    style = MaterialTheme.typography.labelSmall.copy(fontWeight = FontWeight.SemiBold),
                    color = colors.primary,
                    maxLines = 1
                )
                Spacer(modifier = Modifier.height(2.dp))
                Text(
                    text = state.title,
                    style = MaterialTheme.typography.titleMedium,
                    color = colors.onPrimaryContainer,
                    maxLines = 2,
                    overflow = TextOverflow.Ellipsis
                )
                Spacer(modifier = Modifier.height(4.dp))
                Text(
                    text = metaText,
                    style = MaterialTheme.typography.labelSmall,
                    color = colors.onSurfaceVariant,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis
                )
                if (progress > 0f) {
                    Spacer(modifier = Modifier.height(8.dp))
                    LinearProgressIndicator(
                        progress = { progress },
                        modifier = Modifier
                            .fillMaxWidth()
                            .height(4.dp)
                            .clip(CircleShape),
                        color = colors.primary,
                        trackColor = colors.onPrimaryContainer.copy(alpha = 0.18f)
                    )
                }
            }
            IconButton(
                onClick = onDismiss,
                modifier = Modifier
                    .size(PdfReaderAccessibility.MIN_TOUCH_TARGET_DP.dp)
                    .testTag(ContinueReadingCardTestTags.DISMISS)
            ) {
                Icon(
                    imageVector = Icons.Rounded.Close,
                    contentDescription = stringResource(R.string.reader_continue_reading_dismiss),
                    tint = colors.onPrimaryContainer
                )
            }
        }
    }
}
