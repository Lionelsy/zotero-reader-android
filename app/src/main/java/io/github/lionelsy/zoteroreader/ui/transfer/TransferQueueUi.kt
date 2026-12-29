package io.github.lionelsy.zoteroreader.ui.transfer

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Close
import androidx.compose.material.icons.rounded.Download
import androidx.compose.material.icons.rounded.ErrorOutline
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.rememberModalBottomSheetState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.RectangleShape
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import io.github.lionelsy.zoteroreader.R
import io.github.lionelsy.zoteroreader.data.onedrive.DownloadWaitReason
import io.github.lionelsy.zoteroreader.data.onedrive.formatDownloadWaitLabel
import io.github.lionelsy.zoteroreader.domain.AppStrings
import io.github.lionelsy.zoteroreader.sync.transfer.TransferBatchSnapshot
import io.github.lionelsy.zoteroreader.sync.transfer.TransferItemSnapshot
import io.github.lionelsy.zoteroreader.sync.transfer.TransferItemState
import io.github.lionelsy.zoteroreader.sync.transfer.TransferQueueSnapshot
import io.github.lionelsy.zoteroreader.ui.detail.formatBytes
import io.github.lionelsy.zoteroreader.ui.rememberAppStrings
import io.github.lionelsy.zoteroreader.ui.theme.GazetteMetrics
import io.github.lionelsy.zoteroreader.ui.theme.GazetteSectionRule
import io.github.lionelsy.zoteroreader.ui.theme.GazetteType
import io.github.lionelsy.zoteroreader.ui.theme.ZoteroStudyTheme

internal fun localizedTransferWaitReason(
    reason: String?,
    remainingMillis: Long,
    strings: AppStrings
): String? {
    if (reason.isNullOrBlank()) return null
    val parsed = DownloadWaitReason.entries.firstOrNull { it.name == reason } ?: return reason
    return if (parsed == DownloadWaitReason.QUEUED) {
        parsed.label(strings)
    } else {
        formatDownloadWaitLabel(parsed, remainingMillis, strings)
    }
}

/** The structural divider and the ink strip below it are both part of the measured dock. */
@Composable
internal fun TransferDockRule() {
    val ink = ZoteroStudyTheme.extendedColors.gazetteRule
    HorizontalDivider(thickness = DockedBottomBarPolicy.TOP_DIVIDER_DP.dp, color = ink)
    HorizontalDivider(thickness = GazetteMetrics.hairline, color = ink)
}

/** Cancel-all remains in the sheet. The failure shortcut, if present, is a sibling of the summary. */
@Composable
fun TransferQueueBar(
    snapshot: TransferQueueSnapshot,
    onOpen: () -> Unit,
    modifier: Modifier = Modifier,
    onRetryItem: ((String) -> Unit)? = null
) {
    val bar = queueBarPresentation(snapshot) ?: return
    val colors = MaterialTheme.colorScheme
    Surface(
        modifier = modifier.fillMaxWidth().testTag("transfer_queue_bar"),
        shape = RectangleShape,
        color = colors.surface,
        tonalElevation = 0.dp
    ) {
        Column(modifier = Modifier.fillMaxWidth()) {
            TransferDockRule()
            if (bar.showProgress) {
                LinearProgressIndicator(
                    modifier = Modifier.fillMaxWidth().height(2.dp),
                    color = colors.primary,
                    trackColor = colors.outlineVariant
                )
            }
            Row(
                modifier = Modifier.fillMaxWidth().padding(horizontal = GazetteMetrics.margin),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                Row(
                    modifier = Modifier
                        .weight(1f)
                        .heightIn(min = GazetteMetrics.touch)
                        .clickable(
                            role = Role.Button,
                            onClick = onOpen,
                            onClickLabel = stringResource(R.string.transfer_queue_bar_action_open)
                        )
                        .padding(vertical = 8.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    Icon(
                        imageVector = if (bar.showProgress) Icons.Rounded.Download else Icons.Rounded.ErrorOutline,
                        contentDescription = null,
                        modifier = Modifier.size(20.dp),
                        tint = if (bar.showProgress) colors.primary else colors.error
                    )
                    Text(
                        text = if (bar.showProgress) {
                            stringResource(R.string.transfer_queue_bar_summary, bar.running, bar.activeTotal, bar.queued)
                        } else {
                            stringResource(R.string.transfer_queue_bar_failed_summary, bar.failed)
                        },
                        style = GazetteType.queueTitle,
                        color = if (bar.showProgress) colors.onSurface else colors.error
                    )
                }
                if (bar.retryId != null && onRetryItem != null) {
                    TextButton(
                        onClick = { onRetryItem(bar.retryId) },
                        shape = RoundedCornerShape(1.dp),
                        colors = ButtonDefaults.textButtonColors(contentColor = colors.error),
                        contentPadding = PaddingValues(horizontal = 8.dp),
                        modifier = Modifier.heightIn(min = GazetteMetrics.touch)
                    ) {
                        Text(stringResource(R.string.transfer_queue_action_retry))
                    }
                }
            }
        }
    }
}

/**
 * In-app download queue sheet grouped by batch and single-item tasks. Every action is a 48dp+
 * target; failures can be retried individually and batches can be cancelled without cancelling
 * unrelated sync or interactive transfers.
 */
@OptIn(ExperimentalMaterial3Api::class, ExperimentalLayoutApi::class)
@Composable
fun TransferQueueSheet(
    snapshot: TransferQueueSnapshot,
    onDismiss: () -> Unit,
    onCancelItem: (String) -> Unit,
    onRetryItem: (String) -> Unit,
    onCancelBatch: (String) -> Unit,
    onCancelAll: () -> Unit,
    onClearFinished: () -> Unit
) {
    val colors = MaterialTheme.colorScheme
    val sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true)
    ModalBottomSheet(
        onDismissRequest = onDismiss,
        sheetState = sheetState,
        containerColor = colors.background,
        shape = RectangleShape
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .navigationBarsPadding()
                .padding(horizontal = GazetteMetrics.margin, vertical = 8.dp)
                .testTag("transfer_queue_sheet")
        ) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically
            ) {
                Text(
                    text = stringResource(R.string.transfer_queue_title),
                    style = GazetteType.confirmTitle,
                    color = colors.onBackground,
                    modifier = Modifier
                        .weight(1f)
                        .semantics { heading() }
                )
                IconButton(
                    onClick = onDismiss,
                    modifier = Modifier.size(48.dp)
                ) {
                    Icon(
                        imageVector = Icons.Rounded.Close,
                        contentDescription = stringResource(R.string.transfer_queue_action_close)
                    )
                }
            }
            val rows = remember(snapshot) { buildTransferQueueSheetRows(snapshot) }
            LazyColumn(modifier = Modifier.fillMaxWidth().weight(1f, fill = false)) {
                items(items = rows, key = { it.key }) { row ->
                    when (row) {
                        TransferQueueSheetRow.Empty -> Text(
                            text = stringResource(R.string.transfer_queue_empty),
                            style = MaterialTheme.typography.bodyMedium,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                            modifier = Modifier.padding(vertical = 16.dp)
                        )
                        TransferQueueSheetRow.BatchesSectionTitle ->
                            QueueSectionTitle(stringResource(R.string.transfer_queue_batches_title))
                        is TransferQueueSheetRow.BatchHeader -> BatchQueueHeader(
                            batch = row.batch,
                            onCancel = { onCancelBatch(row.batch.id) }
                        )
                        TransferQueueSheetRow.SinglesSectionTitle ->
                            QueueSectionTitle(stringResource(R.string.transfer_queue_singles_title))
                        is TransferQueueSheetRow.Item -> QueueItemRow(
                            item = row.item,
                            onCancel = { onCancelItem(row.item.id) },
                            onRetry = { onRetryItem(row.item.id) }
                        )
                    }
                }
            }
            Spacer(modifier = Modifier.height(8.dp))
            FlowRow(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalArrangement = Arrangement.spacedBy(4.dp)
            ) {
                TextButton(
                    shape = RoundedCornerShape(1.dp),
                    onClick = onClearFinished,
                    modifier = Modifier.heightIn(min = 48.dp)
                ) {
                    Text(stringResource(R.string.transfer_queue_action_clear_finished))
                }
                Button(
                    onClick = onCancelAll,
                    enabled = snapshot.hasActiveWork,
                    shape = RoundedCornerShape(1.dp),
                    colors = ButtonDefaults.buttonColors(
                        containerColor = colors.onSurface,
                        contentColor = colors.background,
                        disabledContainerColor = colors.surfaceVariant,
                        disabledContentColor = colors.onSurfaceVariant
                    ),
                    modifier = Modifier
                        .heightIn(min = 48.dp)
                        .testTag("transfer_queue_sheet_cancel_all")
                ) {
                    Text(stringResource(R.string.transfer_queue_bar_action_cancel_all))
                }
            }
        }
    }
}

@Composable
private fun QueueSectionTitle(text: String) {
    GazetteSectionRule(Modifier.padding(top = 10.dp))
    Text(
        text = text,
        style = GazetteType.section,
        color = MaterialTheme.colorScheme.onBackground,
        modifier = Modifier
            .padding(top = 10.dp, bottom = 4.dp)
            .semantics { heading() }
    )
}

@Composable
private fun BatchQueueHeader(
    batch: TransferBatchSnapshot,
    onCancel: () -> Unit
) {
    val colors = MaterialTheme.colorScheme
    Surface(
        modifier = Modifier
            .fillMaxWidth()
            .padding(vertical = 4.dp),
        shape = RectangleShape,
        color = colors.surfaceVariant
    ) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(start = 12.dp, end = 4.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            Column(modifier = Modifier.weight(1f)) {
                Text(
                    text = batch.label,
                    style = MaterialTheme.typography.bodyMedium,
                    fontWeight = FontWeight.Medium,
                    maxLines = 2,
                    overflow = TextOverflow.Ellipsis
                )
                Text(
                    text = "${batch.completedCount}/${batch.totalCount}",
                    style = GazetteType.count,
                    color = colors.onSurfaceVariant
                )
            }
            val active = batch.state == io.github.lionelsy.zoteroreader.sync.transfer.TransferBatchState.RUNNING ||
                batch.state == io.github.lionelsy.zoteroreader.sync.transfer.TransferBatchState.PLANNING
            if (active) {
                TextButton(
                    onClick = onCancel,
                    modifier = Modifier.heightIn(min = 48.dp)
                ) {
                    Text(stringResource(R.string.transfer_queue_batch_cancel))
                }
            }
        }
    }
}

@Composable
private fun QueueItemRow(
    item: TransferItemSnapshot,
    onCancel: () -> Unit,
    onRetry: () -> Unit
) {
    val colors = MaterialTheme.colorScheme
    val extended = ZoteroStudyTheme.extendedColors
    Column(modifier = Modifier.fillMaxWidth()) {
        HorizontalDivider(thickness = GazetteMetrics.hairline, color = extended.hairlineDivider)
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(vertical = 8.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            Column(modifier = Modifier.weight(1f)) {
                Text(
                    text = item.displayName,
                    style = MaterialTheme.typography.bodyMedium,
                    maxLines = 2,
                    overflow = TextOverflow.Ellipsis
                )
                val queued = item.state == TransferItemState.QUEUED
                val failed = item.state == TransferItemState.FAILED
                Surface(
                    shape = RoundedCornerShape(GazetteMetrics.chipRadius),
                    color = when {
                        queued -> extended.queuedBadgeBg
                        failed -> colors.errorContainer
                        else -> colors.background
                    }
                ) {
                    Row(
                        modifier = if (queued || failed) Modifier.padding(horizontal = 5.dp, vertical = 2.dp) else Modifier,
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(4.dp)
                    ) {
                        if (failed) {
                            Icon(
                                Icons.Rounded.ErrorOutline,
                                contentDescription = null,
                                tint = colors.error,
                                modifier = Modifier.size(14.dp)
                            )
                        }
                        Text(
                            text = queueItemStateText(item),
                            style = MaterialTheme.typography.labelSmall,
                            color = when {
                                failed -> colors.onErrorContainer
                                queued -> extended.queuedBadgeText
                                else -> colors.onSurfaceVariant
                            }
                        )
                    }
                }
                val strings = rememberAppStrings()
                localizedTransferWaitReason(
                    reason = item.waitReason,
                    remainingMillis = item.waitRemainingMillis,
                    strings = strings
                )?.let { waitText ->
                    Text(
                        text = stringResource(R.string.transfer_item_waiting, waitText),
                        style = MaterialTheme.typography.labelSmall,
                        color = colors.onSurfaceVariant
                    )
                }
                item.failureMessage?.takeIf {
                    it.isNotBlank() && item.state == TransferItemState.FAILED
                }?.let { message ->
                    Text(
                        text = message,
                        style = MaterialTheme.typography.labelSmall,
                        color = colors.error
                    )
                }
            }
            when {
                item.state == TransferItemState.QUEUED || item.state == TransferItemState.RUNNING -> {
                    TextButton(
                        onClick = onCancel,
                        modifier = Modifier.heightIn(min = 48.dp)
                    ) {
                        Text(stringResource(R.string.transfer_queue_action_cancel))
                    }
                }
                item.state == TransferItemState.FAILED && item.retryable -> {
                    TextButton(
                        onClick = onRetry,
                        modifier = Modifier.align(Alignment.Top).heightIn(min = 48.dp)
                    ) {
                        Text(stringResource(R.string.transfer_queue_action_retry))
                    }
                }
            }
        }
    }
}

@Composable
private fun queueItemStateText(item: TransferItemSnapshot): String = when (item.state) {
    TransferItemState.QUEUED -> stringResource(
        R.string.transfer_item_state_queued,
        item.queuePosition ?: 0
    )
    TransferItemState.RUNNING -> if (item.bytesTotal != null && item.bytesTotal > 0L) {
        stringResource(
            R.string.transfer_item_state_running_bytes,
            formatBytes(item.bytesDownloaded),
            formatBytes(item.bytesTotal)
        )
    } else {
        stringResource(R.string.transfer_item_state_running)
    }
    TransferItemState.SUCCEEDED -> stringResource(R.string.transfer_item_state_succeeded)
    TransferItemState.FAILED -> stringResource(R.string.transfer_item_state_failed)
    TransferItemState.CANCELLED -> stringResource(R.string.transfer_item_state_cancelled)
    TransferItemState.SKIPPED -> stringResource(R.string.transfer_item_state_skipped)
}
