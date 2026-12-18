package io.github.lionelsy.zoteroreader.ui.pdf

import io.github.lionelsy.zoteroreader.EnglishTestStrings
import io.github.lionelsy.zoteroreader.R
import io.github.lionelsy.zoteroreader.ResourceFileAppStrings
import io.github.lionelsy.zoteroreader.data.db.AttachmentEntity
import io.github.lionelsy.zoteroreader.data.db.BilingualPairEntity
import io.github.lionelsy.zoteroreader.data.onedrive.LocalMirrorStatus
import io.github.lionelsy.zoteroreader.data.onedrive.ScopedDownloadCanceller
import io.github.lionelsy.zoteroreader.domain.DownloadState
import io.github.lionelsy.zoteroreader.domain.OneDriveFileService
import io.github.lionelsy.zoteroreader.ui.ReaderRequestCoordinator
import io.github.lionelsy.zoteroreader.ui.ReaderRequestCoordinator.Kind
import io.github.lionelsy.zoteroreader.ui.cancelOwnedReaderRequestDownload
import io.github.lionelsy.zoteroreader.ui.clearOwnedPdfSwitchProgress
import io.github.lionelsy.zoteroreader.ui.localFolderUnavailableMessage
import io.github.lionelsy.zoteroreader.ui.offlineTruthKeySets
import io.github.lionelsy.zoteroreader.ui.ownerJobForReaderRequest
import io.github.lionelsy.zoteroreader.ui.publishOwnedPdfSwitchProgress
import io.github.lionelsy.zoteroreader.ui.resolvePdfSourceReadiness
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/**
 * Behaviour tests for the PDF switch lifecycle seams the ViewModel and the Compose screens call:
 * switch progress ownership, scoped cancellation of the request's own download, the multi-PDF
 * picker model, manual pair selection, probed PDF-source readiness, local-folder failure copy
 * and the probed offline key set.
 */
class PdfSwitchLifecycleContractTest {

    private val strings = ResourceFileAppStrings()

    private class ScopedCancelService(
        val events: MutableList<String>
    ) : OneDriveFileService, ScopedDownloadCanceller {
        override val downloadStates: StateFlow<Map<String, DownloadState>> =
            MutableStateFlow(emptyMap())

        override suspend fun ensureCachedAttachment(attachment: AttachmentEntity): Result<File> =
            Result.failure(UnsupportedOperationException("not used"))

        override suspend fun redownloadAttachment(attachment: AttachmentEntity): Result<File> =
            Result.failure(UnsupportedOperationException("not used"))

        override fun cancelDownload(attachmentKey: String) {
            events += "cancelDownload:$attachmentKey"
        }

        override fun cancelOperation(attachmentKey: String, ownerJob: Job): Boolean {
            events += "cancelOperation:$attachmentKey"
            return true
        }

        override fun cancelActiveDownload(attachmentKey: String): Boolean {
            events += "cancelActiveDownload:$attachmentKey"
            return true
        }

        override fun cancelOperationsOwnedBy(ownerJob: Job): Int {
            events += "cancelOperationsOwnedBy"
            return 1
        }
    }

    private class PlainCancelService(
        val events: MutableList<String>
    ) : OneDriveFileService {
        override val downloadStates: StateFlow<Map<String, DownloadState>> =
            MutableStateFlow(emptyMap())

        override suspend fun ensureCachedAttachment(attachment: AttachmentEntity): Result<File> =
            Result.failure(UnsupportedOperationException("not used"))

        override suspend fun redownloadAttachment(attachment: AttachmentEntity): Result<File> =
            Result.failure(UnsupportedOperationException("not used"))

        override fun cancelDownload(attachmentKey: String) {
            events += "cancelDownload:$attachmentKey"
        }
    }

    private fun pdfAttachment(
        key: String,
        filename: String = "$key.pdf",
        title: String = "",
        parentItemKey: String? = "ITEM",
        bilingual: Boolean = false,
        lastReadPage: Int = 0
    ): AttachmentEntity = AttachmentEntity(
        key = key,
        parentItemKey = parentItemKey,
        title = title,
        filename = filename,
        contentType = "application/pdf",
        isBilingualDual = bilingual,
        lastReadPage = lastReadPage
    )

    @Test
    fun switchProgressIsOwnedByTheCurrentReaderRequest() {
        val coordinator = ReaderRequestCoordinator()
        val request = coordinator.begin(Kind.SWITCH, "TARGET")
        val published = mutableListOf<String>()

        assertTrue(
            publishOwnedPdfSwitchProgress(coordinator, request, "TARGET") {
                published += "TARGET"
            }
        )
        assertEquals(listOf("TARGET"), published)
        assertEquals("TARGET", coordinator.snapshot().progressTargetKey)

        assertTrue(clearOwnedPdfSwitchProgress(coordinator, request) { published += "cleared" })
        assertEquals(listOf("TARGET", "cleared"), published)
        assertEquals(null, coordinator.snapshot().progressTargetKey)
        assertFalse(
            "clearing twice must not run the overlay clear again",
            clearOwnedPdfSwitchProgress(coordinator, request) { published += "again" }
        )
        assertEquals(listOf("TARGET", "cleared"), published)

        val replacement = coordinator.begin(Kind.SWITCH, "NEW")
        assertTrue(publishOwnedPdfSwitchProgress(coordinator, replacement, "NEW") { published += "NEW" })

        assertFalse(
            "a superseded switch may not publish its late progress",
            publishOwnedPdfSwitchProgress(coordinator, request, "TARGET") { published += "stale" }
        )
        assertFalse(
            "a superseded switch may not clear the newer attempt's progress",
            clearOwnedPdfSwitchProgress(coordinator, request) { published += "stale-clear" }
        )
        assertEquals(listOf("TARGET", "cleared", "NEW"), published)
        assertEquals("NEW", coordinator.snapshot().progressTargetKey)

        val open = coordinator.begin(Kind.OPEN, "DOC")
        assertFalse(
            "an open request never owns switch progress",
            publishOwnedPdfSwitchProgress(coordinator, open, "DOC") { published += "open" }
        )
        assertFalse(clearOwnedPdfSwitchProgress(coordinator, open) { published += "open-clear" })
        assertEquals(listOf("TARGET", "cleared", "NEW"), published)
        assertEquals(null, coordinator.snapshot().progressTargetKey)
    }

    @Test
    fun cancelCancelsOnlyTheRequestsOwnedDownloadAndRefreshesAfterIt() {
        val scopedEvents = mutableListOf<String>()
        val scoped = ScopedCancelService(scopedEvents)
        val refreshEvents = mutableListOf<String>()
        val openJob = Job()
        val otherOpenJob = Job()
        val switchJob = Job()
        val openJobs = mapOf("OPEN_KEY" to openJob, "OTHER_KEY" to otherOpenJob)
        val openRequest = ReaderRequestCoordinator.Request(1L, Kind.OPEN, "OPEN_KEY")
        val switchRequest = ReaderRequestCoordinator.Request(2L, Kind.SWITCH, "SWITCH_KEY")

        cancelOwnedReaderRequestDownload(
            request = openRequest,
            ownerJobFor = { ownerJobForReaderRequest(it, openJobs, switchJob) },
            files = scoped,
            refreshAfterAbort = { job, key ->
                refreshEvents += "${if (job === openJob) "openJob" else "other"}:$key"
            }
        )
        assertEquals(listOf("cancelOperation:OPEN_KEY"), scopedEvents)
        assertEquals(listOf("openJob:OPEN_KEY"), refreshEvents)

        scopedEvents.clear()
        refreshEvents.clear()
        cancelOwnedReaderRequestDownload(
            request = switchRequest,
            ownerJobFor = { ownerJobForReaderRequest(it, openJobs, switchJob) },
            files = scoped,
            refreshAfterAbort = { job, key ->
                refreshEvents += "${if (job === switchJob) "switchJob" else "other"}:$key"
            }
        )
        assertEquals(listOf("cancelOperation:SWITCH_KEY"), scopedEvents)
        assertEquals(listOf("switchJob:SWITCH_KEY"), refreshEvents)

        // With no owner job a scoped service cancels only the active transfer for that key.
        scopedEvents.clear()
        refreshEvents.clear()
        val ownerless = openRequest.copy(attachmentKey = "NO_OWNER")
        cancelOwnedReaderRequestDownload(
            request = ownerless,
            ownerJobFor = { ownerJobForReaderRequest(it, openJobs, switchJob) },
            files = scoped,
            refreshAfterAbort = { job, key ->
                refreshEvents += "${if (job == null) "noJob" else "job"}:$key"
            }
        )
        assertEquals(listOf("cancelActiveDownload:NO_OWNER"), scopedEvents)
        assertEquals(listOf("noJob:NO_OWNER"), refreshEvents)
        assertFalse(
            "cancellation must never whole-key cancel the request's attachment",
            scopedEvents.any { it.startsWith("cancelDownload:") }
        )

        // A non-scoped service falls back to its whole-key cancel boundary.
        val plainEvents = mutableListOf<String>()
        val plain = PlainCancelService(plainEvents)
        cancelOwnedReaderRequestDownload(
            request = openRequest,
            ownerJobFor = { ownerJobForReaderRequest(it, openJobs, switchJob) },
            files = plain,
            refreshAfterAbort = { _, _ -> }
        )
        assertEquals(listOf("cancelDownload:OPEN_KEY"), plainEvents)

        // No active request: nothing is cancelled and no offline refresh is scheduled.
        scopedEvents.clear()
        refreshEvents.clear()
        cancelOwnedReaderRequestDownload(
            request = null,
            ownerJobFor = { ownerJobForReaderRequest(it, openJobs, switchJob) },
            files = scoped,
            refreshAfterAbort = { job, key -> refreshEvents += "refresh:$key" }
        )
        assertTrue(scopedEvents.isEmpty())
        assertTrue(refreshEvents.isEmpty())
    }

    @Test
    fun multiPdfEntryListsEveryRealFilenameInsteadOfGuessing() {
        val original = pdfAttachment("AAAA1111", filename = "alpha.pdf", title = "Zotero Title Alpha")
        val blankName = pdfAttachment("BBBB2222", filename = "   ", title = "Zotero Title Fallback")
        val translation = pdfAttachment(
            "CCCC3333",
            filename = "beta_zh-CN_dual.pdf",
            title = "Zotero Title Beta",
            lastReadPage = 4
        )
        val candidates = listOf(original, blankName, translation)
        val manualPair = BilingualPairEntity(
            itemKey = "ITEM",
            originalAttachmentKey = original.key,
            bilingualAttachmentKey = translation.key
        )

        val entries = buildPdfPickerEntries(
            currentAttachment = translation,
            candidates = candidates,
            downloadingKeys = setOf(original.key),
            failedKeys = setOf(blankName.key),
            offlineKeys = setOf(translation.key),
            strings = strings,
            bilingualPair = resolveBilingualPair(candidates, manualPair)
        ).associateBy { it.attachment.key }

        assertEquals(setOf(original.key, blankName.key, translation.key), entries.keys)
        val originalEntry = entries.getValue(original.key)
        val blankEntry = entries.getValue(blankName.key)
        val translationEntry = entries.getValue(translation.key)

        assertEquals("alpha.pdf", originalEntry.displayName)
        assertEquals(
            "a blank filename keeps the missing-filename placeholder instead of the title",
            strings.format(R.string.reader_pdf_picker_missing_filename, blankName.key),
            blankEntry.displayName
        )
        assertFalse(blankEntry.displayName.contains(blankName.title))
        assertFalse(originalEntry.displayName.contains(original.title))
        assertFalse(translationEntry.displayName.contains(translation.title))
        assertEquals("beta_zh-CN_dual.pdf", translationEntry.displayName)

        assertTrue(originalEntry.isDownloading)
        assertFalse(originalEntry.isFailed)
        assertFalse(originalEntry.isOffline)
        assertEquals(
            strings[R.string.reader_pdf_picker_status_downloading],
            originalEntry.statusLabel(strings)
        )
        assertTrue(blankEntry.isFailed)
        assertFalse(blankEntry.isDownloading)
        assertFalse(blankEntry.isOffline)
        assertEquals(strings[R.string.reader_pdf_picker_status_failed], blankEntry.statusLabel(strings))
        assertTrue(translationEntry.isCurrent)
        assertTrue(translationEntry.isOffline)
        assertTrue(translationEntry.isBilingual)
        assertFalse(originalEntry.isBilingual)
        assertEquals(strings[R.string.reader_pdf_picker_status_current], translationEntry.statusLabel(strings))
        assertEquals(4, translationEntry.lastReadPage)

        assertEquals(PdfPairSide.ORIGINAL, originalEntry.pairSide)
        assertEquals(null, blankEntry.pairSide)
        assertEquals(PdfPairSide.TRANSLATION, translationEntry.pairSide)
        assertEquals(
            strings[R.string.reader_pdf_picker_pair_original],
            originalEntry.pairSideLabel(strings)
        )
        assertEquals(
            strings[R.string.reader_pdf_picker_pair_translation],
            translationEntry.pairSideLabel(strings)
        )
        assertEquals(null, blankEntry.pairSideLabel(strings))
    }

    @Test
    fun manualBilingualPairIsStoredAndReadByTheCapsuleSwitchAndLists() {
        val original = pdfAttachment("AAAA1111", filename = "alpha.pdf")
        val translation = pdfAttachment("CCCC3333", filename = "beta.pdf", bilingual = false)
        val third = pdfAttachment("DDDD4444", filename = "gamma.pdf")
        val candidates = listOf(original, translation, third)
        val manualPair = BilingualPairEntity(
            itemKey = "ITEM",
            originalAttachmentKey = original.key,
            bilingualAttachmentKey = translation.key
        )

        assertFalse(
            "ordinary filenames do not automatically prove a pair",
            resolveBilingualTargets(original, candidates).canToggle
        )

        val targets = resolveBilingualTargets(original, candidates, manualPair)
        assertTrue(targets.canToggle)
        assertEquals(original.key, targets.original?.key)
        assertEquals(translation.key, targets.bilingual?.key)
        assertTrue(
            "the capsule can switch between the two stored sides from the translation too",
            resolveBilingualTargets(translation, candidates, manualPair).canToggle
        )
        assertFalse(
            "a third PDF never inherits the manual pair",
            resolveBilingualTargets(third, candidates, manualPair).canToggle
        )

        val entries = buildPdfPickerEntries(
            currentAttachment = original,
            candidates = candidates,
            strings = strings,
            bilingualPair = resolveBilingualPair(candidates, manualPair)
        ).associateBy { it.attachment.key }
        assertEquals(PdfPairSide.ORIGINAL, entries.getValue(original.key).pairSide)
        assertEquals(PdfPairSide.TRANSLATION, entries.getValue(translation.key).pairSide)
        assertEquals(null, entries.getValue(third.key).pairSide)
    }

    @Test
    fun pdfSourceReadinessUsesProbedStatusNotNonBlankPath() {
        val accessibleSaf = LocalMirrorStatus.SafAccessible("内部存储/Zotero")
        val accessibleDirect = LocalMirrorStatus.DirectAccessible("/storage/Zotero")

        assertTrue(
            "a probed SAF folder is a usable source on its own",
            resolvePdfSourceReadiness(false, false, accessibleSaf).let {
                it.localFolderReady && it.isOneDriveReady
            }
        )
        assertTrue(
            "a probed direct folder is a usable source on its own",
            resolvePdfSourceReadiness(false, false, accessibleDirect).let {
                it.localFolderReady && it.isOneDriveReady
            }
        )
        assertTrue(
            "a saved OneDrive token is a source even without a local folder",
            resolvePdfSourceReadiness(false, true, LocalMirrorStatus.Disabled).let {
                !it.localFolderReady && it.isOneDriveReady
            }
        )
        assertTrue(
            "a signed-in account is a source even while the local folder is unreadable",
            resolvePdfSourceReadiness(true, false, LocalMirrorStatus.SafPermissionRevoked("Zotero")).let {
                !it.localFolderReady && it.isOneDriveReady
            }
        )
        val unusable = listOf(
            LocalMirrorStatus.SafPermissionRevoked("内部存储/Zotero"),
            LocalMirrorStatus.SafUnavailable("内部存储/Zotero"),
            LocalMirrorStatus.DirectUnreadable("/storage/Zotero"),
            LocalMirrorStatus.Checking,
            LocalMirrorStatus.Disabled
        )
        for (status in unusable) {
            val readiness = resolvePdfSourceReadiness(false, false, status)
            assertFalse("$status must not count as a ready local folder", readiness.localFolderReady)
            assertFalse("$status must not make OneDrive ready", readiness.isOneDriveReady)
        }

        val english = EnglishTestStrings()
        val revoked = LocalMirrorStatus.SafPermissionRevoked("内部存储/Zotero")
        assertEquals(
            strings.format(R.string.viewmodel_local_folder_permission_revoked, revoked.displayLabel),
            localFolderUnavailableMessage(revoked, strings)
        )
        assertEquals(
            english.format(R.string.viewmodel_local_folder_permission_revoked, revoked.displayLabel),
            localFolderUnavailableMessage(revoked, english)
        )
        val unavailable = LocalMirrorStatus.SafUnavailable("内部存储/Zotero")
        assertEquals(
            strings.format(R.string.viewmodel_local_folder_unavailable, unavailable.displayLabel),
            localFolderUnavailableMessage(unavailable, strings)
        )
        assertEquals(
            english.format(R.string.viewmodel_local_folder_unavailable, unavailable.displayLabel),
            localFolderUnavailableMessage(unavailable, english)
        )
        val directUnreadable = LocalMirrorStatus.DirectUnreadable("/storage/Zotero")
        assertEquals(
            strings.format(R.string.viewmodel_local_folder_direct_unreadable, directUnreadable.path),
            localFolderUnavailableMessage(directUnreadable, strings)
        )
        assertEquals(
            english.format(R.string.viewmodel_local_folder_direct_unreadable, directUnreadable.path),
            localFolderUnavailableMessage(directUnreadable, english)
        )
        assertEquals(
            strings[R.string.viewmodel_local_folder_checking],
            localFolderUnavailableMessage(LocalMirrorStatus.Checking, strings)
        )
        assertEquals(
            english[R.string.viewmodel_local_folder_checking],
            localFolderUnavailableMessage(LocalMirrorStatus.Checking, english)
        )
        assertEquals(
            strings[R.string.viewmodel_local_folder_temporarily_unavailable],
            localFolderUnavailableMessage(LocalMirrorStatus.Disabled, strings)
        )
        assertEquals(
            english[R.string.viewmodel_local_folder_temporarily_unavailable],
            localFolderUnavailableMessage(LocalMirrorStatus.Disabled, english)
        )
    }

    @Test
    fun offlineBadgesRequireAProbedReadableFile() = runTest {
        val readableRow = pdfAttachment("ROW_OK", parentItemKey = "ITEM_1")
        val unreadableRow = pdfAttachment("ROW_BAD", parentItemKey = "ITEM_2")
        val parentlessRow = pdfAttachment("ROW_SOLO", parentItemKey = null)
        val readableState = DownloadState.Cached("STATE_OK", File("/cache/STATE_OK/paper.pdf"), 10L)
        val unreadableState = DownloadState.Cached("STATE_BAD", File("/cache/STATE_BAD/paper.pdf"), 10L)
        val orphanState = DownloadState.Cached("STATE_ORPHAN", File("/cache/STATE_ORPHAN/paper.pdf"), 10L)
        val parentLookup = mutableListOf<String>()

        val keys = offlineTruthKeySets(
            rows = listOf(readableRow, unreadableRow, parentlessRow),
            cachedStates = listOf(readableState, unreadableState, orphanState),
            rowReadable = { it.key != "ROW_BAD" },
            cachedFileReadable = { it.attachmentKey != "STATE_BAD" },
            parentItemKeyFor = { key ->
                parentLookup += key
                when (key) {
                    "STATE_OK" -> "ITEM_3"
                    else -> null
                }
            }
        )

        assertEquals(
            setOf("ROW_OK", "ROW_SOLO", "STATE_OK", "STATE_ORPHAN"),
            keys.attachmentKeys
        )
        assertEquals(setOf("ITEM_1", "ITEM_3"), keys.itemKeys)
        assertEquals(listOf("STATE_OK", "STATE_ORPHAN"), parentLookup)
        assertFalse(
            "a row rejected by the probe is not offline even with a recorded path",
            "ROW_BAD" in keys.attachmentKeys
        )
        assertFalse(
            "a Cached state with an unreadable file is not offline",
            "STATE_BAD" in keys.attachmentKeys
        )
        assertTrue(
            "a readable Cached state without a parent row still contributes its attachment key",
            "STATE_ORPHAN" in keys.attachmentKeys
        )
        assertFalse("no parent row means no item key", "ITEM_2" in keys.itemKeys)
    }
}
