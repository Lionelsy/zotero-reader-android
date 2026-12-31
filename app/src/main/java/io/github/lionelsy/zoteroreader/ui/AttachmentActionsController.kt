package io.github.lionelsy.zoteroreader.ui

import android.content.Context
import io.github.lionelsy.zoteroreader.R
import io.github.lionelsy.zoteroreader.data.db.AttachmentEntity
import io.github.lionelsy.zoteroreader.data.db.ItemEntity
import io.github.lionelsy.zoteroreader.data.db.LibraryDao
import io.github.lionelsy.zoteroreader.data.onedrive.LocalMirrorStatus
import io.github.lionelsy.zoteroreader.data.onedrive.LocalMirrorUnavailableException
import io.github.lionelsy.zoteroreader.data.onedrive.OneDriveFileManager
import io.github.lionelsy.zoteroreader.data.prefs.AppSettingsSnapshot
import io.github.lionelsy.zoteroreader.domain.AppStrings
import io.github.lionelsy.zoteroreader.domain.ExternalPdfOpenerService
import io.github.lionelsy.zoteroreader.domain.OneDriveFileService
import io.github.lionelsy.zoteroreader.domain.PdfCacheService
import io.github.lionelsy.zoteroreader.domain.PdfDocumentSession
import io.github.lionelsy.zoteroreader.sync.transfer.PdfTransferCoordinator
import io.github.lionelsy.zoteroreader.sync.transfer.TransferKind
import io.github.lionelsy.zoteroreader.ui.pdf.BilingualPairSide
import io.github.lionelsy.zoteroreader.ui.pdf.redownloadedPdfSession
import io.github.lionelsy.zoteroreader.util.ExternalPdfOpener
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.withContext
import java.io.File

/**
 * Attachment actions outside the reader session itself: opening through an external reader or
 * link, redownloading and removing cached copies, the manual bilingual pair, and cancelling a
 * download. Every dependency is a value, flow or lambda resolved by the ViewModel; the constructor
 * touches no preference, database or string resource.
 */
internal class AttachmentActionsController(
    private val strings: () -> AppStrings,
    private val libraryDao: () -> LibraryDao,
    private val oneDriveFiles: () -> OneDriveFileService,
    private val pdfCache: () -> PdfCacheService,
    private val externalOpener: () -> ExternalPdfOpenerService,
    private val settings: StateFlow<AppSettingsSnapshot>,
    private val localFolderStatus: StateFlow<LocalMirrorStatus>,
    private val pdfSession: MutableStateFlow<PdfDocumentSession?>,
    private val selectedItemKey: StateFlow<String?>,
    private val libraryEpoch: () -> Long,
    private val isStaleClearEpoch: (Long) -> Boolean,
    private val launchWriter: (name: String, attachmentKey: String?, block: suspend () -> Unit) -> Job,
    private val emitSnackbar: (String) -> Unit,
    private val showAttachmentFailure: (String?, Throwable) -> Unit,
    private val showOneDriveNotReady: () -> Unit,
    private val refreshCacheStats: () -> Unit,
    private val rejectWhileBusy: () -> Boolean,
    private val hasOneDriveSource: () -> Boolean,
    private val hasLocalFolderSource: () -> Boolean,
    private val isAttachmentReallyOffline: (AttachmentEntity) -> Boolean,
    private val runtimeCoordinator: () -> PdfTransferCoordinator?,
    private val resolveViaCoordinator: suspend (AttachmentEntity, TransferKind, Boolean, suspend () -> Result<File>) -> Result<File>,
    private val resolveAttachmentFile: suspend (AttachmentEntity, AttachmentResolutionEntry) -> Result<File>,
    private val showLocalFolderUnavailable: (LocalMirrorStatus) -> Unit,
    private val isAnyPdfSourceUsable: () -> Boolean,
    private val pdfTasks: PdfFileTaskCoordinator
) {
    private fun launchClearableWriter(
        name: String,
        attachmentKey: String? = null,
        block: suspend () -> Unit
    ): Job = launchWriter(name, attachmentKey, block)

    fun openAttachmentExternally(
        context: Context,
        attachment: AttachmentEntity,
        title: String? = null,
        useChooser: Boolean = false
    ) {
        if (rejectWhileBusy()) return
        // Same stale-selection gate as opening in the built-in reader: the attachment card may
        // have been rendered for the previous paper.
        if (!detailActionGateAllows(
                targetKey = attachment.parentItemKey,
                selectedKey = selectedItemKey.value,
                onRejected = { emitSnackbar(strings()[it]) }
            )
        ) {
            return
        }
        if (!isAttachmentReallyOffline(attachment) && !isAnyPdfSourceUsable()) {
            return
        }
        val startedEpoch = libraryEpoch()
        launchClearableWriter(
            name = "pdf-external:${attachment.key}",
            attachmentKey = attachment.key
        ) {
            val result = resolveAttachmentFile(
                attachment,
                AttachmentResolutionEntry.EXTERNAL
            )
            result.onSuccess { file ->
                if (isStaleClearEpoch(startedEpoch)) return@onSuccess
                openFileExternally(context, file, title ?: attachment.filename, useChooser)
                refreshCacheStats()
            }.onFailure { error ->
                if (error !is CancellationException && !isStaleClearEpoch(startedEpoch)) {
                    showAttachmentFailure(null, error)
                }
            }
        }
    }

    fun openFileExternally(
        context: Context,
        file: File,
        title: String? = null,
        useChooser: Boolean = false
    ) {
        if (rejectWhileBusy()) return
        val startedEpoch = libraryEpoch()
        launchClearableWriter(name = "external-preview") {
            // Stage external mirror files inside files/pdf_cache/external_preview/ on Dispatchers.IO
            // so main-thread startActivity never blocks on large PDF file copies.
            val stagedResult = withContext(Dispatchers.IO) {
                runCatching {
                    val opener = externalOpener()
                    if (opener is ExternalPdfOpener) {
                        opener.prepareShareableFile(context, file)
                    } else {
                        file
                    }
                }
            }
            // A clear may have wiped pdf_cache while the blocking copy was running; never launch
            // an external viewer for a file the wipe was supposed to remove.
            if (isStaleClearEpoch(startedEpoch)) return@launchClearableWriter
            val shareableFile = stagedResult.getOrElse { error ->
                emitSnackbar(
                    error.message?.takeIf { it.isNotBlank() }
                        ?: strings()[R.string.viewmodel_external_pdf_prepare_failed]
                )
                return@launchClearableWriter
            }
            val openResult = if (useChooser) {
                externalOpener().openPdfWithChooser(context, shareableFile, title)
            } else {
                externalOpener().openPdf(context, shareableFile, title)
            }
            openResult.onFailure { error ->
                emitSnackbar(
                    error.message?.takeIf { it.isNotBlank() }
                        ?: strings()[R.string.viewmodel_external_pdf_reader_not_found]
                )
            }
            refreshCacheStats()
        }
    }

    fun redownloadAttachment(attachment: AttachmentEntity) {
        if (rejectWhileBusy()) return
        val oneDriveSource = hasOneDriveSource()
        val localSource = hasLocalFolderSource()
        if (!oneDriveSource && !localSource) {
            if (settings.value.localStorageMirrorPath.isNotBlank()) {
                showLocalFolderUnavailable(localFolderStatus.value)
            } else {
                showOneDriveNotReady()
            }
            return
        }
        // "重新下载" is an explicit request for a fresh copy. When OneDrive is configured it must
        // reach the OneDrive copy even if the local folder holds a readable-but-corrupt/incomplete
        // file (a local re-read would just re-open the same broken bytes). A folder-only setup
        // still re-reads the folder and never calls Graph.
        val startedEpoch = libraryEpoch()
        launchClearableWriter(
            name = "pdf-redownload:${attachment.key}",
            attachmentKey = attachment.key
        ) {
            var sourceLabel: String? = null
            val result = resolveViaCoordinator(attachment, TransferKind.REDOWNLOAD, true) {
                redownloadAttachmentFromConfiguredSources(
                    attachment = attachment,
                    oneDriveSource = oneDriveSource,
                    localSource = localSource,
                    redownloadFromOneDrive = { target ->
                        oneDriveFiles().redownloadAttachment(target)
                    },
                    ensureLocalMirror = { target -> ensureLocalMirrorForRedownload(target) },
                    strings = strings()
                ).let { outcome ->
                    sourceLabel = outcome.sourceLabel
                    outcome.result
                }
            }
            val fallbackLabel = if (oneDriveSource) {
                "OneDrive"
            } else {
                strings()[R.string.viewmodel_attachment_source_local_folder_mirror]
            }
            val resolvedSourceLabel = sourceLabel ?: fallbackLabel
            result.onSuccess { file ->
                if (isStaleClearEpoch(startedEpoch)) return@onSuccess
                // Re-open the document in the active reader. The returned File is authoritative:
                // a redownload may land under a different name/path, so the session must follow
                // it (keeping the current page) instead of reopening the old path via reloadToken.
                val updated = redownloadedPdfSession(
                    session = pdfSession.value,
                    attachmentKey = attachment.key,
                    filePath = file.absolutePath
                )
                if (updated != null) {
                    pdfSession.value = updated
                }
                emitSnackbar(
                    strings().format(
                        R.string.viewmodel_attachment_reloaded,
                        resolvedSourceLabel,
                        attachment.filename.ifBlank { attachment.title }
                    )
                )
                refreshCacheStats()
            }.onFailure { error ->
                if (error !is CancellationException && !isStaleClearEpoch(startedEpoch)) {
                    showAttachmentFailure(
                        strings().format(R.string.viewmodel_attachment_reload_failed, resolvedSourceLabel),
                        error
                    )
                }
            }
        }
    }

    internal suspend fun ensureLocalMirrorForRedownload(target: AttachmentEntity): Result<File> {
        val manager = oneDriveFiles() as? OneDriveFileManager
        return manager?.ensureLocalMirrorAttachment(target)
            ?: Result.failure(
                LocalMirrorUnavailableException(
                    settings.value.localStorageMirrorPath,
                    strings()
                )
            )
    }

    fun removeAttachmentCache(attachment: AttachmentEntity) {
        if (rejectWhileBusy()) return
        val startedEpoch = libraryEpoch()
        launchClearableWriter(
            name = "remove-attachment-cache:${attachment.key}",
            attachmentKey = attachment.key
        ) {
            // Key-level maintenance rejects and cancels this attachment's queued/running transfers
            // and closes the file-service per-key gate before PdfCacheManager deletes anything.
            val coordinator = runtimeCoordinator()
            val token = coordinator?.beginKeyMaintenance(attachment.key)
            try {
                val removed = pdfCache().removeAttachmentCache(attachment.key)
                if (isStaleClearEpoch(startedEpoch)) return@launchClearableWriter
                if (removed) {
                    emitSnackbar(strings()[R.string.viewmodel_pdf_cache_removed])
                } else {
                    emitSnackbar(strings()[R.string.viewmodel_pdf_cache_absent])
                }
            } finally {
                token?.close()
            }
            if (!isStaleClearEpoch(startedEpoch)) {
                refreshCacheStats()
            }
        }
    }

    /**
     * Stores [attachment] as one side of [item]'s manual original <-> translation pair. The other
     * side, if any, is kept so the user can complete the pair in either order. Choosing the file
     * that is already the other side is rejected with an explanation instead of silently dropping
     * one of the two choices.
     */
    fun assignBilingualPairSide(
        item: ItemEntity,
        attachment: AttachmentEntity,
        side: BilingualPairSide
    ) {
        if (rejectWhileBusy()) return
        if (attachment.isDeleted || !attachment.isPdf() || attachment.parentItemKey != item.key) return
        val startedEpoch = libraryEpoch()
        // A pairing write can repopulate the library after a wipe, so it goes through the same
        // clear-aware registry as every other database writer (clear-all stops and joins it before
        // deleting anything) and re-checks the generation before it stores.
        launchClearableWriter(name = "bilingual-pair:${item.key}") {
            val outcome = withContext(Dispatchers.IO) {
                persistBilingualPairAssignment(
                    itemKey = item.key,
                    attachmentKey = attachment.key,
                    side = side,
                    startedEpoch = startedEpoch,
                    liveAttachments = { libraryDao().getAttachmentsForItem(item.key) },
                    readCurrent = { libraryDao().getBilingualPair(item.key) },
                    isStaleEpoch = isStaleClearEpoch,
                    writeIfLive = { pair ->
                        libraryDao().upsertBilingualPairIfAttachmentsLive(pair)
                    }
                )
            }
            if (outcome != null) {
                emitSnackbar(strings()[bilingualPairSnackbar(outcome)])
            }
        }
    }

    /** Removes the item's manual pair so the filename-based automatic rule applies again. */
    fun clearBilingualPair(item: ItemEntity) {
        if (rejectWhileBusy()) return
        val startedEpoch = libraryEpoch()
        launchClearableWriter(name = "bilingual-pair-clear:${item.key}") {
            val hadPair = withContext(Dispatchers.IO) {
                clearStoredBilingualPair(
                    startedEpoch = startedEpoch,
                    isStaleEpoch = isStaleClearEpoch,
                    readCurrent = { libraryDao().getBilingualPair(item.key) },
                    deleteStored = { libraryDao().deleteBilingualPair(item.key) }
                )
            }
            if (hadPair != null) {
                emitSnackbar(
                    strings()[
                        if (hadPair) {
                            R.string.reader_bilingual_pair_cleared_notice
                        } else {
                            R.string.reader_bilingual_pair_none_to_clear
                        }
                    ]
                )
            }
        }
    }

    fun cancelAttachmentDownload(attachmentKey: String) {
        // The one explicit stop. `pdfTasks.cancel` always calls `host.cancelTask`, which schedules
        // the immediate and post-stop refresh through [scheduleOfflineTruthRefresh]; no second
        // refresh here. Other PDFs keep downloading.
        pdfTasks.cancel(attachmentKey)
    }
}
