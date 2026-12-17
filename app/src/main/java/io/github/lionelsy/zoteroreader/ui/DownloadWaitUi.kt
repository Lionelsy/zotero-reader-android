package io.github.lionelsy.zoteroreader.ui

import io.github.lionelsy.zoteroreader.R
import io.github.lionelsy.zoteroreader.data.onedrive.DownloadWaitNotice
import io.github.lionelsy.zoteroreader.data.onedrive.DownloadWaitNoticeSource
import io.github.lionelsy.zoteroreader.domain.AppStrings
import io.github.lionelsy.zoteroreader.domain.DownloadState
import io.github.lionelsy.zoteroreader.domain.OneDriveFileService
import io.github.lionelsy.zoteroreader.ui.detail.formatBytes
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow

internal fun downloadWaitNoticesOf(
    files: OneDriveFileService
): StateFlow<Map<String, DownloadWaitNotice>> =
    (files as? DownloadWaitNoticeSource)?.downloadWaitNotices
        ?: MutableStateFlow<Map<String, DownloadWaitNotice>>(emptyMap())

internal fun resolveDownloadWaitLabel(
    downloadState: DownloadState?,
    waitNotice: DownloadWaitNotice?,
    strings: AppStrings
): String? {
    if (waitNotice == null) return null
    // A missing snapshot (null) may simply mean the state flow has not emitted yet; terminal
    // states must not keep showing a stale wait notice after the download finished or failed.
    val stillWaiting = downloadState == null || downloadState is DownloadState.Downloading
    return if (stillWaiting) waitNotice.label(strings) else null
}

/**
 * Detail-row wait label for [attachmentKey], looked up from the host's wait-notice map. Returns
 * null when that attachment has no active wait notice or is in a terminal state.
 */
internal fun detailDownloadWaitLabel(
    attachmentKey: String,
    downloadState: DownloadState?,
    waitNotices: Map<String, DownloadWaitNotice>,
    strings: AppStrings
): String? = resolveDownloadWaitLabel(
    downloadState,
    waitNotices[attachmentKey],
    strings
)

/**
 * Reader switch-overlay status for [targetAttachmentKey], looked up from the host's wait-notice
 * map. A wait notice wins over byte progress while the download state is unknown or still
 * [DownloadState.Downloading]; terminal states ignore any stale wait notice.
 */
internal fun pdfSwitchDownloadWaitStatus(
    targetAttachmentKey: String,
    targetLabel: String,
    downloadState: DownloadState?,
    waitNotices: Map<String, DownloadWaitNotice>,
    fromLocalFolder: Boolean,
    strings: AppStrings
): String = pdfSwitchDownloadStatusText(
    targetLabel = targetLabel,
    downloadState = downloadState,
    waitNotice = waitNotices[targetAttachmentKey],
    fromLocalFolder = fromLocalFolder,
    strings = strings
)

internal fun pdfSwitchDownloadStatusText(
    targetLabel: String,
    downloadState: DownloadState?,
    waitNotice: DownloadWaitNotice?,
    fromLocalFolder: Boolean,
    strings: AppStrings
): String {
    resolveDownloadWaitLabel(downloadState, waitNotice, strings)?.let { return it }
    val dl = downloadState as? DownloadState.Downloading
    return when {
        dl != null && dl.isLocalCopy && dl.totalBytes > 0L -> strings.format(
            R.string.viewmodel_pdf_switch_copying_local_total,
            targetLabel,
            formatBytes(dl.bytesRead),
            formatBytes(dl.totalBytes)
        )
        dl != null && dl.isLocalCopy -> strings.format(
            R.string.viewmodel_pdf_switch_copying_local,
            targetLabel,
            formatBytes(dl.bytesRead)
        )
        dl != null && dl.totalBytes > 0L -> strings.format(
            R.string.viewmodel_pdf_switch_downloading_total,
            targetLabel,
            formatBytes(dl.bytesRead),
            formatBytes(dl.totalBytes)
        )
        dl != null -> strings.format(
            R.string.viewmodel_pdf_switch_downloading,
            targetLabel,
            formatBytes(dl.bytesRead)
        )
        fromLocalFolder -> strings.format(R.string.viewmodel_pdf_switch_reading_local, targetLabel)
        else -> strings.format(R.string.viewmodel_pdf_switch_fetching_onedrive, targetLabel)
    }
}

internal fun attachmentDownloadingStatusText(
    downloadState: DownloadState.Downloading,
    strings: AppStrings
): String = when {
    downloadState.isLocalCopy && downloadState.totalBytes > 0L -> strings.format(
        R.string.reader_item_detail_copying_local_total,
        formatBytes(downloadState.bytesRead),
        formatBytes(downloadState.totalBytes)
    )
    downloadState.isLocalCopy -> strings.format(
        R.string.reader_item_detail_copying_local,
        formatBytes(downloadState.bytesRead)
    )
    downloadState.totalBytes > 0L -> strings.format(
        R.string.reader_item_detail_downloading_total,
        formatBytes(downloadState.bytesRead),
        formatBytes(downloadState.totalBytes)
    )
    else -> strings.format(
        R.string.reader_item_detail_downloading,
        formatBytes(downloadState.bytesRead)
    )
}
