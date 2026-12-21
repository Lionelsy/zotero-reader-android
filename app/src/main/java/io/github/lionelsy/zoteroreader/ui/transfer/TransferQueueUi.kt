package io.github.lionelsy.zoteroreader.ui.transfer

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Close
import androidx.compose.material3.Button
import androidx.compose.material3.ExperimentalMaterial3Api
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
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.res.stringResource
import io.github.lionelsy.zoteroreader.R
import io.github.lionelsy.zoteroreader.data.onedrive.DownloadWaitReason
import io.github.lionelsy.zoteroreader.data.onedrive.formatDownloadWaitLabel
import io.github.lionelsy.zoteroreader.domain.AppStrings
import io.github.lionelsy.zoteroreader.sync.transfer.TransferBatchSnapshot
import io.github.lionelsy.zoteroreader.sync.transfer.TransferItemSnapshot
import io.github.lionelsy.zoteroreader.sync.transfer.TransferItemState
import io.github.lionelsy.zoteroreader.sync.transfer.TransferKind
import io.github.lionelsy.zoteroreader.sync.transfer.TransferQueueSnapshot
import io.github.lionelsy.zoteroreader.ui.detail.formatBytes
import io.github.lionelsy.zoteroreader.ui.rememberAppStrings
import io.github.lionelsy.zoteroreader.ui.theme.ZoteroStudyTheme

/**
 * Slim bottom queue bar shown while PDF transfers are queued or running. "Cancel all" cancels
 * only PDF transfers; it never touches an in-progress sync.
 */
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

@Composable
fun TransferQueueBar(
    snapshot: TransferQueueSnapshot,
    onOpen: () -> Unit,
    onCancelAll: () -> Unit,
    modifier: Modifier = Modifier
) {
    if (!snapshot.hasVisibleEntry) return
    val colors = MaterialTheme.colorScheme
    val extended = ZoteroStudyTheme.extendedColors
    val running = snapshot.activeCount
    val queued = snapshot.queuedCount
    val total = running + queued
    Surface(
        modifier = modifier
            .fillMaxWidth()
            .padding(horizontal = 12.dp, vertical = 6.dp),
        shape = RoundedCornerShape(12.dp),
        color = colors.surface,
        border = BorderStroke(1.dp, extended.hairlineDivider),
        shadowElevation = 4.dp
    ) {
        Column(modifier = Modifier.fillMaxWidth()) {
            LinearProgressIndicator(
                modifier = Modifier
                    .fillMaxWidth()
                    .height(2.dp),
                color = colors.primary,
                trackColor = colors.surfaceVariant
            )
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(start = 12.dp, end = 4.dp),
                verticalAlignment = Alignment.CenterVertically
            ) {
                Text(
                    text = if (snapshot.hasActiveWork) {
                        stringResource(
                            R.string.transfer_queue_bar_summary,
                            running,
                            total,
                            queued
                        )
                    } else {
                        stringResource(
                            R.string.transfer_queue_bar_failed_summary,
                            snapshot.failedCount
                        )
                    },
                    style = MaterialTheme.typography.bodySmall,
                    color = colors.onSurface,
                    maxLines = 2,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier
                        .weight(1f)
                        .heightIn(min = 48.dp)
                        .clickable(
                            onClick = onOpen,
                            onClickLabel = stringResource(R.string.transfer_queue_bar_action_open)
                        )
                        .padding(vertical = 12.dp)
                )
                if (snapshot.hasActiveWork) {
                    TextButton(
                        onClick = onCancelAll,
                        modifier = Modifier.heightIn(min = 48.dp)
                    ) {
                        Text(stringResource(R.string.transfer_queue_bar_action_cancel_all))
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
@OptIn(ExperimentalMaterial3Api::class)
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
    val sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true)
    ModalBottomSheet(
        onDismissRequest = onDismiss,
        sheetState = sheetState
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .navigationBarsPadding()
                .padding(horizontal = 16.dp, vertical = 8.dp)
                .verticalScroll(rememberScrollState())
        ) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically
            ) {
                Text(
                    text = stringResource(R.string.transfer_queue_title),
                    style = MaterialTheme.typography.titleMedium,
                    fontWeight = FontWeight.SemiBold,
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
            if (snapshot.items.isEmpty()) {
                Text(
                    text = stringResource(R.string.transfer_queue_empty),
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.padding(vertical = 16.dp)
                )
            }
            val batchItems = snapshot.items.filter { it.batchIds.isNotEmpty() || it.batchId != null }
            val singleItems = snapshot.items.filter { it.batchIds.isEmpty() && it.batchId == null }
            if (batchItems.isNotEmpty()) {
                QueueSectionTitle(stringResource(R.string.transfer_queue_batches_title))
                snapshot.batches.forEach { batch ->
                    val items = batchItems.filter { it.belongsToBatch(batch.id) }
                    if (items.isNotEmpty()) {
                        BatchQueueHeader(
                            batch = batch,
                            onCancel = { onCancelBatch(batch.id) }
                        )
                        items.forEach { item ->
                            QueueItemRow(
                                item = item,
                                onCancel = { onCancelItem(item.id) },
                                onRetry = { onRetryItem(item.id) }
                            )
                        }
                    }
                }
            }
            if (singleItems.isNotEmpty()) {
                QueueSectionTitle(stringResource(R.string.transfer_queue_singles_title))
                singleItems.forEach { item ->
                    QueueItemRow(
                        item = item,
                        onCancel = { onCancelItem(item.id) },
                        onRetry = { onRetryItem(item.id) }
                    )
                }
            }
            Spacer(modifier = Modifier.height(8.dp))
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically
            ) {
                TextButton(
                    onClick = onClearFinished,
                    modifier = Modifier.heightIn(min = 48.dp)
                ) {
                    Text(stringResource(R.string.transfer_queue_action_clear_finished))
                }
                Button(
                    onClick = onCancelAll,
                    enabled = snapshot.hasActiveWork,
                    modifier = Modifier.heightIn(min = 48.dp)
                ) {
                    Text(stringResource(R.string.transfer_queue_bar_action_cancel_all))
                }
            }
        }
    }
}

@Composable
private fun QueueSectionTitle(text: String) {
    Text(
        text = text,
        style = MaterialTheme.typography.labelLarge,
        fontWeight = FontWeight.SemiBold,
        color = MaterialTheme.colorScheme.primary,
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
    val extended = ZoteroStudyTheme.extendedColors
    Surface(
        modifier = Modifier
            .fillMaxWidth()
            .padding(vertical = 4.dp),
        shape = RoundedCornerShape(10.dp),
        color = colors.surfaceVariant,
        border = BorderStroke(1.dp, extended.hairlineDivider)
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
                    style = MaterialTheme.typography.labelSmall,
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
    Column(
        modifier = Modifier
            .fillMaxWidth()
            .padding(vertical = 4.dp)
            .padding(start = 8.dp)
    ) {
        Surface(
            shape = RoundedCornerShape(10.dp),
            color = colors.surface,
            border = BorderStroke(1.dp, extended.hairlineDivider)
        ) {
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(start = 12.dp, end = 4.dp, top = 4.dp, bottom = 4.dp),
                verticalAlignment = Alignment.CenterVertically
            ) {
                Column(modifier = Modifier.weight(1f)) {
                    Text(
                        text = item.displayName,
                        style = MaterialTheme.typography.bodyMedium,
                        maxLines = 2,
                        overflow = TextOverflow.Ellipsis
                    )
                    Text(
                        text = queueItemStateText(item),
                        style = MaterialTheme.typography.labelSmall,
                        color = if (item.state == TransferItemState.FAILED) {
                            colors.error
                        } else {
                            colors.onSurfaceVariant
                        },
                        maxLines = 2,
                        overflow = TextOverflow.Ellipsis
                    )
                    val strings = rememberAppStrings()
                    localizedTransferWaitReason(
                        reason = item.waitReason,
                        remainingMillis = item.waitRemainingMillis,
                        strings = strings
                    )?.let { waitText ->
                        Text(
                            text = stringResource(R.string.transfer_item_waiting, waitText),
                            style = MaterialTheme.typography.labelSmall,
                            color = colors.onSurfaceVariant,
                            maxLines = 2,
                            overflow = TextOverflow.Ellipsis
                        )
                    }
                    item.failureMessage?.takeIf {
                        it.isNotBlank() && item.state == TransferItemState.FAILED
                    }?.let { message ->
                        Text(
                            text = message,
                            style = MaterialTheme.typography.labelSmall,
                            color = colors.error,
                            maxLines = 3,
                            overflow = TextOverflow.Ellipsis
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
                            modifier = Modifier.heightIn(min = 48.dp)
                        ) {
                            Text(stringResource(R.string.transfer_queue_action_retry))
                        }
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
