package io.github.lionelsy.zoteroreader.ui.list

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import io.github.lionelsy.zoteroreader.R
import io.github.lionelsy.zoteroreader.domain.AppStrings
import io.github.lionelsy.zoteroreader.domain.SyncProgress
import io.github.lionelsy.zoteroreader.ui.sidebar.SyncCopy
import io.github.lionelsy.zoteroreader.ui.theme.GazetteMetrics
import io.github.lionelsy.zoteroreader.ui.theme.ZoteroStudyTheme
import io.github.lionelsy.zoteroreader.ui.theme.tabular

/**
 * Everything the list-pane sync strip needs, derived from structured [SyncProgress] fields only.
 *
 * The wording itself is owned by the shared vocabulary ([SyncCopy] in `ui/sidebar`), so the strip
 * and the sidebar can never disagree. [SyncProgress.message] is deliberately never read: the sync
 * engine's own sentence embeds raw batch counts ("正在同步文献与附件 (40/83)…") and the old banner
 * appended `currentCount/totalCount` a second time, which is why a 1,575-paper library looked like
 * "6,200+ articles".
 */
internal data class ListSyncBannerState(
    val isRunning: Boolean,
    val text: String,
    val fraction: Float?
)

/**
 * Pure mapper for the strip. `hasSyncedBefore` decides the first-sync wording;
 * [SyncProgress.isFullSync] (set by the sync engine for explicit/first full pulls) decides the
 * "re-pulling the whole library" wording.
 */
internal fun resolveListSyncBanner(
    progress: SyncProgress,
    hasSyncedBefore: Boolean,
    strings: AppStrings
): ListSyncBannerState = ListSyncBannerState(
    isRunning = progress.isRunning,
    text = if (progress.isRunning) {
        SyncCopy.progressLine(
            progress = progress,
            hasSyncedBefore = hasSyncedBefore,
            fullSyncRequested = progress.isFullSync,
            strings = strings
        )
    } else {
        // No strip content when idle: callers must be able to trust `text.isNotEmpty()`.
        ""
    },
    fraction = if (progress.isRunning) SyncCopy.progressFraction(progress) else null
)

/** 2dp determinate/indeterminate bar in the primary colour role. */
@Composable
private fun SyncProgressBar(
    fraction: Float?,
    modifier: Modifier = Modifier
) {
    val colors = MaterialTheme.colorScheme
    if (fraction != null) {
        LinearProgressIndicator(
            progress = { fraction },
            modifier = modifier,
            color = colors.primary,
            trackColor = colors.primaryContainer
        )
    } else {
        LinearProgressIndicator(
            modifier = modifier,
            color = colors.primary,
            trackColor = colors.primaryContainer
        )
    }
}

/** Slim sync strip under the filter breadcrumb: bar plus a status line with a cancel action. */
@Composable
internal fun ListSyncStrip(
    state: ListSyncBannerState,
    onCancelSync: () -> Unit,
    modifier: Modifier = Modifier
) {
    if (!state.isRunning) return
    val colors = MaterialTheme.colorScheme
    val extended = ZoteroStudyTheme.extendedColors
    Column(
        modifier = modifier
            .fillMaxWidth()
            .background(colors.background)
            .padding(horizontal = GazetteMetrics.margin)
    ) {
        SyncProgressBar(
            fraction = state.fraction,
            modifier = Modifier
                .fillMaxWidth()
                .height(2.dp)
        )
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(vertical = 2.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            Text(
                text = state.text,
                style = MaterialTheme.typography.bodySmall.tabular(),
                color = extended.gazetteMeta,
                maxLines = 3,
                overflow = TextOverflow.Ellipsis,
                // The line changes as the sync advances; making it a polite live region lets
                // TalkBack announce the new stage without the user swiping back to the strip.
                modifier = Modifier
                    .weight(1f)
                    .semantics { liveRegion = LiveRegionMode.Polite }
            )
            SyncStripAction(
                label = stringResource(R.string.sidebar_list_action_cancel_sync),
                onClick = onCancelSync,
                color = colors.primary
            )
        }
        HorizontalDivider(thickness = GazetteMetrics.hairline, color = extended.hairlineDivider)
    }
}
