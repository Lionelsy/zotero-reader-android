package io.github.lionelsy.zoteroreader.sync.transfer

import io.github.lionelsy.zoteroreader.data.db.AttachmentEntity
import io.github.lionelsy.zoteroreader.data.onedrive.DownloadWaitNotice
import io.github.lionelsy.zoteroreader.data.onedrive.DownloadWaitNoticeSource
import io.github.lionelsy.zoteroreader.data.onedrive.KeyDownloadQuiescer
import io.github.lionelsy.zoteroreader.domain.DownloadState
import io.github.lionelsy.zoteroreader.domain.OneDriveFileService
import java.io.File
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow

/**
 * Baseline-only test support for the P2-5 red tests that need observable download progress/wait
 * notices (read through [DownloadWaitNoticeSource]) or the key-level cache-removal gate
 * ([KeyDownloadQuiescer]). References only production symbols that exist at f6f09ef.
 */
internal class P2_5BaselineFakeFileService :
    OneDriveFileService,
    DownloadWaitNoticeSource,
    KeyDownloadQuiescer {

    val states: MutableStateFlow<Map<String, DownloadState>> = MutableStateFlow(emptyMap())
    val waits: MutableStateFlow<Map<String, DownloadWaitNotice>> = MutableStateFlow(emptyMap())
    override val downloadStates: StateFlow<Map<String, DownloadState>> = states
    override val downloadWaitNotices: StateFlow<Map<String, DownloadWaitNotice>> = waits

    val keyEvents = mutableListOf<String>()
    val cancelledKeys = mutableListOf<String>()
    var ensureCalls = 0
    var redownloadCalls = 0

    override suspend fun ensureCachedAttachment(attachment: AttachmentEntity): Result<File> {
        ensureCalls++
        return Result.success(File("/tmp/${attachment.key}.pdf"))
    }

    override suspend fun redownloadAttachment(attachment: AttachmentEntity): Result<File> {
        redownloadCalls++
        return Result.success(File("/tmp/${attachment.key}.pdf"))
    }

    override fun cancelDownload(attachmentKey: String) {
        cancelledKeys += attachmentKey
    }

    override fun beginKeyClear(attachmentKey: String) {
        keyEvents += "begin:$attachmentKey"
    }

    override fun endKeyClear(attachmentKey: String) {
        keyEvents += "end:$attachmentKey"
    }

    override fun cancelKeyDownloadsForCacheWipe(attachmentKey: String) = Unit
}
