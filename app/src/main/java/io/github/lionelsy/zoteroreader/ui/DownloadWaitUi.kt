package io.github.lionelsy.zoteroreader.ui

import io.github.lionelsy.zoteroreader.R
import io.github.lionelsy.zoteroreader.data.onedrive.DownloadWaitNotice
import io.github.lionelsy.zoteroreader.domain.AppStrings
import io.github.lionelsy.zoteroreader.domain.DownloadState
import io.github.lionelsy.zoteroreader.domain.OneDriveFileService
import io.github.lionelsy.zoteroreader.ui.detail.formatBytes
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow

internal fun downloadWaitNoticesOf(
    files: OneDriveFileService
): StateFlow<Map<String, DownloadWaitNotice>> =
    MutableStateFlow<Map<String, DownloadWaitNotice>>(emptyMap())

internal fun resolveDownloadWaitLabel(
    downloadState: DownloadState?,
    waitNotice: DownloadWaitNotice?,
    strings: AppStrings
): String? = null

internal fun pdfSwitchDownloadStatusText(
    targetLabel: String,
    downloadState: DownloadState?,
    waitNotice: DownloadWaitNotice?,
    fromLocalFolder: Boolean,
    strings: AppStrings
): String {
    val dl = downloadState as? DownloadState.Downloading
    return if (dl != null && dl.totalBytes > 0L) {
        strings.format(
            R.string.viewmodel_pdf_switch_downloading_total,
            targetLabel,
            formatBytes(dl.bytesRead),
            formatBytes(dl.totalBytes)
        )
    } else if (dl != null) {
        strings.format(
            R.string.viewmodel_pdf_switch_downloading,
            targetLabel,
            formatBytes(dl.bytesRead)
        )
    } else if (fromLocalFolder) {
        strings.format(R.string.viewmodel_pdf_switch_reading_local, targetLabel)
    } else {
        strings.format(R.string.viewmodel_pdf_switch_fetching_onedrive, targetLabel)
    }
}
