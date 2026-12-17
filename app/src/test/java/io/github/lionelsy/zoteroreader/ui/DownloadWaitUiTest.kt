package io.github.lionelsy.zoteroreader.ui

import io.github.lionelsy.zoteroreader.EnglishTestStrings
import io.github.lionelsy.zoteroreader.R
import io.github.lionelsy.zoteroreader.ResourceFileAppStrings
import io.github.lionelsy.zoteroreader.data.db.AttachmentEntity
import io.github.lionelsy.zoteroreader.data.onedrive.DownloadWaitNotice
import io.github.lionelsy.zoteroreader.data.onedrive.DownloadWaitNoticeSource
import io.github.lionelsy.zoteroreader.data.onedrive.DownloadWaitReason
import io.github.lionelsy.zoteroreader.domain.DownloadState
import io.github.lionelsy.zoteroreader.domain.OneDriveFileService
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Test
import java.io.File

class DownloadWaitUiTest {

    private val chinese = ResourceFileAppStrings()
    private val english = EnglishTestStrings()

    private class WaitNoticeService : OneDriveFileService, DownloadWaitNoticeSource {
        val notices = MutableStateFlow<Map<String, DownloadWaitNotice>>(emptyMap())
        override val downloadWaitNotices: StateFlow<Map<String, DownloadWaitNotice>> = notices
        override val downloadStates: StateFlow<Map<String, DownloadState>> =
            MutableStateFlow<Map<String, DownloadState>>(emptyMap())

        override suspend fun ensureCachedAttachment(attachment: AttachmentEntity): Result<File> =
            Result.failure(UnsupportedOperationException("not used"))

        override suspend fun redownloadAttachment(attachment: AttachmentEntity): Result<File> =
            Result.failure(UnsupportedOperationException("not used"))

        override fun cancelDownload(attachmentKey: String) = Unit
    }

    private class PlainFileService : OneDriveFileService {
        override val downloadStates: StateFlow<Map<String, DownloadState>> =
            MutableStateFlow<Map<String, DownloadState>>(emptyMap())

        override suspend fun ensureCachedAttachment(attachment: AttachmentEntity): Result<File> =
            Result.failure(UnsupportedOperationException("not used"))

        override suspend fun redownloadAttachment(attachment: AttachmentEntity): Result<File> =
            Result.failure(UnsupportedOperationException("not used"))

        override fun cancelDownload(attachmentKey: String) = Unit
    }

    private fun notice(
        key: String = "ATT1",
        reason: DownloadWaitReason = DownloadWaitReason.THROTTLED,
        remainingMillis: Long = 1_000L,
        attempt: Int = 1,
        totalMillis: Long = 1_000L
    ) = DownloadWaitNotice(
        attachmentKey = key,
        reason = reason,
        attempt = attempt,
        totalMillis = totalMillis,
        remainingMillis = remainingMillis
    )

    @Test
    fun downloadWaitNoticesOf_returnsSameFlowForWaitNoticeSourceAndEmptyForPlainService() {
        val source = WaitNoticeService()
        val shared = downloadWaitNoticesOf(source)
        assertSame(
            "A service implementing DownloadWaitNoticeSource must expose its live wait flow",
            source.downloadWaitNotices,
            shared
        )
        val published = mapOf("ATT1" to notice(remainingMillis = 1_500L))
        source.notices.value = published
        assertEquals(
            "Pushing a wait notice must be visible through the returned flow",
            published,
            shared.value
        )

        val plain = PlainFileService()
        assertEquals(
            "A plain OneDriveFileService has no wait notices",
            emptyMap<String, DownloadWaitNotice>(),
            downloadWaitNoticesOf(plain).value
        )
    }

    @Test
    fun resolveDownloadWaitLabel_rendersThrottledAndTransientWithCorrectPluralInBothLanguages() {
        val downloading = DownloadState.Downloading("ATT1", 0L, -1L)
        val throttled = notice(reason = DownloadWaitReason.THROTTLED, remainingMillis = 1_000L)
        val transient = notice(reason = DownloadWaitReason.TRANSIENT, remainingMillis = 2_000L)

        assertEquals(
            "OneDrive 请求过于频繁，约 1 秒后自动重试",
            resolveDownloadWaitLabel(downloading, throttled, chinese)
        )
        assertEquals(
            "OneDrive is receiving too many requests; retrying automatically in about 1 second",
            resolveDownloadWaitLabel(downloading, throttled, english)
        )
        assertEquals(
            "OneDrive 传输中断，约 2 秒后自动重试",
            resolveDownloadWaitLabel(downloading, transient, chinese)
        )
        assertEquals(
            "OneDrive transfer interrupted; retrying automatically in about 2 seconds",
            resolveDownloadWaitLabel(downloading, transient, english)
        )
    }

    @Test
    fun resolveDownloadWaitLabel_acceptsUnknownStateAndCountsDownAsRemainingMillisDrops() {
        val downloading = DownloadState.Downloading("ATT1", 0L, -1L)
        val atThreeSeconds = notice(
            reason = DownloadWaitReason.THROTTLED,
            remainingMillis = 3_000L
        )
        val atTwoSeconds = atThreeSeconds.copy(remainingMillis = 2_000L)
        val atOneSecond = atThreeSeconds.copy(remainingMillis = 900L)

        assertEquals(
            "OneDrive 请求过于频繁，约 3 秒后自动重试",
            resolveDownloadWaitLabel(null, atThreeSeconds, chinese)
        )
        assertEquals(
            "OneDrive 请求过于频繁，约 2 秒后自动重试",
            resolveDownloadWaitLabel(downloading, atTwoSeconds, chinese)
        )
        assertEquals(
            "OneDrive 请求过于频繁，约 1 秒后自动重试",
            resolveDownloadWaitLabel(downloading, atOneSecond, chinese)
        )
        assertEquals(
            "OneDrive is receiving too many requests; retrying automatically in about 3 seconds",
            resolveDownloadWaitLabel(downloading, atThreeSeconds, english)
        )
        assertEquals(
            "OneDrive is receiving too many requests; retrying automatically in about 1 second",
            resolveDownloadWaitLabel(downloading, atOneSecond, english)
        )
    }

    @Test
    fun resolveDownloadWaitLabel_returnsNullForTerminalStatesAndMissingNotice() {
        val downloading = DownloadState.Downloading("ATT1", 0L, -1L)
        val waitNotice = notice(remainingMillis = 1_000L)
        val cached = DownloadState.Cached("ATT1", File("/tmp/att1.pdf"), 123L)
        val failed = DownloadState.Failed("ATT1", "offline")

        assertNull(resolveDownloadWaitLabel(cached, waitNotice, chinese))
        assertNull(resolveDownloadWaitLabel(failed, waitNotice, chinese))
        assertNull(resolveDownloadWaitLabel(DownloadState.Idle, waitNotice, chinese))
        assertNull(resolveDownloadWaitLabel(downloading, null, chinese))
        assertNull(resolveDownloadWaitLabel(null, null, chinese))
    }

    @Test
    fun pdfSwitchDownloadStatusText_prefersWaitNoticeInBothLanguages() {
        val targetLabel = "PDF 2"
        val unknownProgress = DownloadState.Downloading("ATT2", 0L, -1L)
        val knownProgress = DownloadState.Downloading("ATT2", 1_024L, 4_096L)
        val throttled = notice(
            key = "ATT2",
            reason = DownloadWaitReason.THROTTLED,
            remainingMillis = 1_000L
        )
        val transient = notice(
            key = "ATT2",
            reason = DownloadWaitReason.TRANSIENT,
            remainingMillis = 2_000L
        )

        assertEquals(
            "OneDrive 请求过于频繁，约 1 秒后自动重试",
            pdfSwitchDownloadStatusText(targetLabel, unknownProgress, throttled, false, chinese)
        )
        assertEquals(
            "OneDrive 请求过于频繁，约 1 秒后自动重试",
            pdfSwitchDownloadStatusText(targetLabel, knownProgress, throttled, true, chinese)
        )
        assertEquals(
            "OneDrive transfer interrupted; retrying automatically in about 2 seconds",
            pdfSwitchDownloadStatusText(targetLabel, null, transient, true, english)
        )
    }

    @Test
    fun pdfSwitchDownloadStatusText_keepsLegacyBranchesWithoutWaitNotice() {
        val targetLabel = "PDF 2"

        assertEquals(
            chinese.format(R.string.viewmodel_pdf_switch_downloading, targetLabel, "0 B"),
            pdfSwitchDownloadStatusText(
                targetLabel,
                DownloadState.Downloading("ATT2", 0L, -1L),
                null,
                false,
                chinese
            )
        )
        assertEquals(
            chinese.format(
                R.string.viewmodel_pdf_switch_downloading_total,
                targetLabel,
                "1 KB",
                "4 KB"
            ),
            pdfSwitchDownloadStatusText(
                targetLabel,
                DownloadState.Downloading("ATT2", 1_024L, 4_096L),
                null,
                false,
                chinese
            )
        )
        assertEquals(
            chinese.format(R.string.viewmodel_pdf_switch_reading_local, targetLabel),
            pdfSwitchDownloadStatusText(targetLabel, null, null, true, chinese)
        )
        assertEquals(
            chinese.format(R.string.viewmodel_pdf_switch_fetching_onedrive, targetLabel),
            pdfSwitchDownloadStatusText(targetLabel, null, null, false, chinese)
        )
    }

    @Test
    fun pdfSwitchDownloadStatusText_usesLocalCopyWordingForKnownAndUnknownTotalsInBothLanguages() {
        val targetLabel = "PDF 2"
        val known = DownloadState.Downloading("ATT2", 1_024L, 4_096L, isLocalCopy = true)
        val unknown = DownloadState.Downloading("ATT2", 1_024L, -1L, isLocalCopy = true)

        assertEquals(
            "正在复制PDF 2到本地 · 1 KB / 4 KB",
            pdfSwitchDownloadStatusText(targetLabel, known, null, false, chinese)
        )
        assertEquals(
            "正在复制PDF 2到本地 · 1 KB",
            pdfSwitchDownloadStatusText(targetLabel, unknown, null, true, chinese)
        )
        assertEquals(
            "Copying PDF 2 locally · 1 KB / 4 KB",
            pdfSwitchDownloadStatusText(targetLabel, known, null, false, english)
        )
        assertEquals(
            "Copying PDF 2 locally · 1 KB",
            pdfSwitchDownloadStatusText(targetLabel, unknown, null, true, english)
        )
    }

    @Test
    fun attachmentDownloadingStatusText_distinguishesLocalCopyFromRemoteDownloadInBothLanguages() {
        val localKnown = DownloadState.Downloading("ATT2", 1_024L, 4_096L, isLocalCopy = true)
        val localUnknown = DownloadState.Downloading("ATT2", 1_024L, -1L, isLocalCopy = true)
        val remoteKnown = DownloadState.Downloading("ATT2", 1_024L, 4_096L, isLocalCopy = false)
        val remoteUnknown = DownloadState.Downloading("ATT2", 1_024L, -1L, isLocalCopy = false)

        assertEquals(
            "正在复制本地文件 1 KB / 4 KB",
            attachmentDownloadingStatusText(localKnown, chinese)
        )
        assertEquals(
            "正在复制本地文件 1 KB…",
            attachmentDownloadingStatusText(localUnknown, chinese)
        )
        assertEquals(
            "Copying local file 1 KB / 4 KB",
            attachmentDownloadingStatusText(localKnown, english)
        )
        assertEquals(
            "Copying local file 1 KB…",
            attachmentDownloadingStatusText(localUnknown, english)
        )
        assertEquals(
            "正在下载 1 KB / 4 KB",
            attachmentDownloadingStatusText(remoteKnown, chinese)
        )
        assertEquals(
            "正在下载 1 KB…",
            attachmentDownloadingStatusText(remoteUnknown, chinese)
        )
        assertEquals(
            "Downloading 1 KB / 4 KB",
            attachmentDownloadingStatusText(remoteKnown, english)
        )
        assertEquals(
            "Downloading 1 KB…",
            attachmentDownloadingStatusText(remoteUnknown, english)
        )
    }

    @Test
    fun detailAndOverlayLookUpWaitNoticesByAttachmentAndShowCountdownFromLiveMap() {
        val source = WaitNoticeService()
        val notices = downloadWaitNoticesOf(source)
        val downloading = DownloadState.Downloading("ATT1", 0L, -1L)
        val overlayTarget = "PDF 2"

        source.notices.value = mapOf(
            "ATT1" to notice(
                key = "ATT1",
                reason = DownloadWaitReason.THROTTLED,
                remainingMillis = 3_000L
            )
        )

        assertEquals(
            "OneDrive 请求过于频繁，约 3 秒后自动重试",
            detailDownloadWaitLabel("ATT1", downloading, notices.value, chinese)
        )
        assertEquals(
            "OneDrive is receiving too many requests; retrying automatically in about 3 seconds",
            pdfSwitchDownloadWaitStatus(
                targetAttachmentKey = "ATT1",
                targetLabel = overlayTarget,
                downloadState = downloading,
                waitNotices = notices.value,
                fromLocalFolder = false,
                strings = english
            )
        )

        source.notices.value = mapOf(
            "ATT1" to notice(
                key = "ATT1",
                reason = DownloadWaitReason.THROTTLED,
                remainingMillis = 1_000L
            )
        )
        assertEquals(
            "OneDrive 请求过于频繁，约 1 秒后自动重试",
            detailDownloadWaitLabel("ATT1", downloading, notices.value, chinese)
        )
        assertEquals(
            "OneDrive 请求过于频繁，约 1 秒后自动重试",
            pdfSwitchDownloadWaitStatus(
                targetAttachmentKey = "ATT1",
                targetLabel = overlayTarget,
                downloadState = downloading,
                waitNotices = notices.value,
                fromLocalFolder = true,
                strings = chinese
            )
        )

        source.notices.value = mapOf(
            "ATT1" to notice(
                key = "ATT1",
                reason = DownloadWaitReason.TRANSIENT,
                remainingMillis = 2_000L
            )
        )
        assertEquals(
            "OneDrive 传输中断，约 2 秒后自动重试",
            detailDownloadWaitLabel("ATT1", downloading, notices.value, chinese)
        )
        assertEquals(
            "OneDrive transfer interrupted; retrying automatically in about 2 seconds",
            pdfSwitchDownloadWaitStatus(
                targetAttachmentKey = "ATT1",
                targetLabel = overlayTarget,
                downloadState = downloading,
                waitNotices = notices.value,
                fromLocalFolder = false,
                strings = english
            )
        )

        // Another attachment ignores ATT1's notice and keeps its own progress / local wording.
        assertNull(detailDownloadWaitLabel("ATT2", downloading, notices.value, chinese))
        assertEquals(
            chinese.format(R.string.viewmodel_pdf_switch_downloading, overlayTarget, "0 B"),
            pdfSwitchDownloadWaitStatus(
                targetAttachmentKey = "ATT2",
                targetLabel = overlayTarget,
                downloadState = DownloadState.Downloading("ATT2", 0L, -1L),
                waitNotices = notices.value,
                fromLocalFolder = false,
                strings = chinese
            )
        )
        assertEquals(
            chinese.format(R.string.viewmodel_pdf_switch_reading_local, overlayTarget),
            pdfSwitchDownloadWaitStatus(
                targetAttachmentKey = "ATT2",
                targetLabel = overlayTarget,
                downloadState = null,
                waitNotices = notices.value,
                fromLocalFolder = true,
                strings = chinese
            )
        )
        assertNull(
            detailDownloadWaitLabel(
                "ATT1",
                DownloadState.Cached("ATT1", File("/tmp/att1.pdf"), 123L),
                notices.value,
                chinese
            )
        )
    }

    @Test
    fun detailLocalCopyProgressAndCancelLabelsRenderInBothLanguages() {
        assertEquals(
            "复制中 42%",
            chinese.format(R.string.reader_item_detail_copying_local_percent, "42")
        )
        assertEquals(
            "Copying 42%",
            english.format(R.string.reader_item_detail_copying_local_percent, "42")
        )
        assertEquals("复制中", chinese[R.string.reader_pdf_picker_status_copying])
        assertEquals("Copying", english[R.string.reader_pdf_picker_status_copying])
        assertEquals("取消复制", chinese[R.string.reader_item_detail_cancel_copy])
        assertEquals("Cancel copy", english[R.string.reader_item_detail_cancel_copy])
    }

    @Test
    fun pdfSwitchDownloadStatusText_ignoresWaitNoticeWhenStateIsTerminal() {
        val targetLabel = "PDF 2"
        val cached = DownloadState.Cached("ATT2", File("/tmp/att2.pdf"), 123L)
        val failed = DownloadState.Failed("ATT2", "offline")
        val idle = DownloadState.Idle
        val throttled = notice(
            key = "ATT2",
            reason = DownloadWaitReason.THROTTLED,
            remainingMillis = 1_000L
        )
        val transient = notice(
            key = "ATT2",
            reason = DownloadWaitReason.TRANSIENT,
            remainingMillis = 2_000L
        )

        assertEquals(
            chinese.format(R.string.viewmodel_pdf_switch_fetching_onedrive, targetLabel),
            pdfSwitchDownloadStatusText(targetLabel, cached, throttled, false, chinese)
        )
        assertNotEquals(
            throttled.label(chinese),
            pdfSwitchDownloadStatusText(targetLabel, cached, throttled, false, chinese)
        )
        assertEquals(
            english.format(R.string.viewmodel_pdf_switch_reading_local, targetLabel),
            pdfSwitchDownloadStatusText(targetLabel, failed, transient, true, english)
        )
        assertNotEquals(
            transient.label(english),
            pdfSwitchDownloadStatusText(targetLabel, failed, transient, true, english)
        )
        assertEquals(
            english.format(R.string.viewmodel_pdf_switch_fetching_onedrive, targetLabel),
            pdfSwitchDownloadStatusText(targetLabel, idle, throttled, false, english)
        )
        assertNotEquals(
            throttled.label(english),
            pdfSwitchDownloadStatusText(targetLabel, idle, throttled, false, english)
        )

        val terminalStates = listOf(cached, failed, idle)
        val waitNotices = listOf(throttled, transient)
        for (state in terminalStates) {
            for (waitNotice in waitNotices) {
                for (strings in listOf(chinese, english)) {
                    for (fromLocalFolder in listOf(false, true)) {
                        val expected = if (fromLocalFolder) {
                            strings.format(
                                R.string.viewmodel_pdf_switch_reading_local,
                                targetLabel
                            )
                        } else {
                            strings.format(
                                R.string.viewmodel_pdf_switch_fetching_onedrive,
                                targetLabel
                            )
                        }
                        val actual = pdfSwitchDownloadStatusText(
                            targetLabel,
                            state,
                            waitNotice,
                            fromLocalFolder,
                            strings
                        )
                        assertEquals(expected, actual)
                        assertNotEquals(waitNotice.label(strings), actual)
                    }
                }
            }
        }
    }

    @Test
    fun pdfSwitchDownloadWaitStatus_ignoresStaleNoticeForTerminalState() {
        val targetAttachmentKey = "ATT2"
        val targetLabel = "PDF 2"
        val cached = DownloadState.Cached("ATT2", File("/tmp/att2.pdf"), 123L)
        val failed = DownloadState.Failed("ATT2", "offline")
        val idle = DownloadState.Idle
        val throttled = notice(
            key = targetAttachmentKey,
            reason = DownloadWaitReason.THROTTLED,
            remainingMillis = 1_000L
        )
        val transient = notice(
            key = targetAttachmentKey,
            reason = DownloadWaitReason.TRANSIENT,
            remainingMillis = 2_000L
        )
        val throttledNotices = mapOf(targetAttachmentKey to throttled)
        val transientNotices = mapOf(targetAttachmentKey to transient)

        assertEquals(
            chinese.format(R.string.viewmodel_pdf_switch_fetching_onedrive, targetLabel),
            pdfSwitchDownloadWaitStatus(
                targetAttachmentKey = targetAttachmentKey,
                targetLabel = targetLabel,
                downloadState = cached,
                waitNotices = throttledNotices,
                fromLocalFolder = false,
                strings = chinese
            )
        )
        assertNotEquals(
            throttled.label(chinese),
            pdfSwitchDownloadWaitStatus(
                targetAttachmentKey = targetAttachmentKey,
                targetLabel = targetLabel,
                downloadState = cached,
                waitNotices = throttledNotices,
                fromLocalFolder = false,
                strings = chinese
            )
        )
        assertEquals(
            english.format(R.string.viewmodel_pdf_switch_reading_local, targetLabel),
            pdfSwitchDownloadWaitStatus(
                targetAttachmentKey = targetAttachmentKey,
                targetLabel = targetLabel,
                downloadState = failed,
                waitNotices = transientNotices,
                fromLocalFolder = true,
                strings = english
            )
        )
        assertNotEquals(
            transient.label(english),
            pdfSwitchDownloadWaitStatus(
                targetAttachmentKey = targetAttachmentKey,
                targetLabel = targetLabel,
                downloadState = failed,
                waitNotices = transientNotices,
                fromLocalFolder = true,
                strings = english
            )
        )
        assertEquals(
            english.format(R.string.viewmodel_pdf_switch_fetching_onedrive, targetLabel),
            pdfSwitchDownloadWaitStatus(
                targetAttachmentKey = targetAttachmentKey,
                targetLabel = targetLabel,
                downloadState = idle,
                waitNotices = throttledNotices,
                fromLocalFolder = false,
                strings = english
            )
        )
        assertNotEquals(
            throttled.label(english),
            pdfSwitchDownloadWaitStatus(
                targetAttachmentKey = targetAttachmentKey,
                targetLabel = targetLabel,
                downloadState = idle,
                waitNotices = throttledNotices,
                fromLocalFolder = false,
                strings = english
            )
        )

        val staleCases = listOf(
            Triple(cached, throttledNotices, throttled),
            Triple(failed, transientNotices, transient),
            Triple(idle, throttledNotices, throttled)
        )
        for ((state, noticesForState, waitNotice) in staleCases) {
            for (strings in listOf(chinese, english)) {
                for (fromLocalFolder in listOf(false, true)) {
                    val expected = if (fromLocalFolder) {
                        strings.format(R.string.viewmodel_pdf_switch_reading_local, targetLabel)
                    } else {
                        strings.format(
                            R.string.viewmodel_pdf_switch_fetching_onedrive,
                            targetLabel
                        )
                    }
                    val actual = pdfSwitchDownloadWaitStatus(
                        targetAttachmentKey = targetAttachmentKey,
                        targetLabel = targetLabel,
                        downloadState = state,
                        waitNotices = noticesForState,
                        fromLocalFolder = fromLocalFolder,
                        strings = strings
                    )
                    assertEquals(expected, actual)
                    assertNotEquals(waitNotice.label(strings), actual)
                }
            }
        }
    }
}
