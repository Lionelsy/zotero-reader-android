package io.github.lionelsy.zoteroreader.ui

import io.github.lionelsy.zoteroreader.R
import io.github.lionelsy.zoteroreader.ResourceFileAppStrings
import io.github.lionelsy.zoteroreader.data.db.AttachmentEntity
import io.github.lionelsy.zoteroreader.data.db.ItemEntity
import io.github.lionelsy.zoteroreader.data.db.ItemListRow
import io.github.lionelsy.zoteroreader.data.onedrive.ActiveOperation
import io.github.lionelsy.zoteroreader.data.onedrive.DownloadCancelledException
import io.github.lionelsy.zoteroreader.data.onedrive.FakeAttachmentCacheMetadataStore
import io.github.lionelsy.zoteroreader.data.onedrive.FakeOneDriveAuthService
import io.github.lionelsy.zoteroreader.data.onedrive.LocalMirrorCopyMismatchException
import io.github.lionelsy.zoteroreader.data.onedrive.OneDriveFileManager
import io.github.lionelsy.zoteroreader.data.onedrive.OrphanPartSweeper
import io.github.lionelsy.zoteroreader.data.onedrive.SafMirrorDocument
import io.github.lionelsy.zoteroreader.data.onedrive.SafMirrorDocumentAccess
import io.github.lionelsy.zoteroreader.data.prefs.AppPreferences
import io.github.lionelsy.zoteroreader.domain.DownloadState
import io.github.lionelsy.zoteroreader.domain.OneDriveFileService
import io.github.lionelsy.zoteroreader.ui.ReaderRequestCoordinator.Kind
import io.github.lionelsy.zoteroreader.ui.pdf.PdfAttachmentSwitchUiState
import io.github.lionelsy.zoteroreader.ui.pdf.buildPdfPickerEntries
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlin.coroutines.coroutineContext
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.runTest
import okhttp3.Dns
import okhttp3.OkHttpClient
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.ByteArrayInputStream
import java.io.File
import java.io.IOException
import java.io.InputStream
import java.net.InetAddress
import java.net.UnknownHostException

/**
 * Behaviour tests for the attachment-source wiring seams:
 *
 * - the reader-switch cache fast path goes through the manager's full reuse contract;
 * - source-page writes are owned by the switch request and never overwrite a newer live page;
 * - configured-source redownload prefers OneDrive, falls back only on non-cancelled failures;
 * - failed switch keys and progress updates settle the optimistic switch state;
 * - the offline filter/probe never lists a stale cache pointer;
 * - a local checksum mismatch is surfaced only by the reader's primary open;
 * - the app-start orphan sweep and the temporary "still open" directory live outside the cache.
 *
 * The broader regression halves live in `OneDriveFileManagerAttachmentMatchTest`,
 * `ClearAllDataFlowTest`, `LocalCopyMismatchRedownloadTest`, `OfflineCacheTruthRegressionTest`,
 * `CacheStateInvalidationTest`, `DownloadWaitUiTest`, `LocalMirrorGrantPolicyTest`,
 * `PdfAttachmentSwitchDiscardContractTest`, `PdfReaderLogicTest`, `MixedSourceMirrorMatchFailureTest`,
 * `SafMirrorStagingTest`, `UnverifiedLocalCopyTest`, `OrphanPartSweepTest`,
 * `AppPreferencesDiagnosticsSecretsTest`, `SafeCrashRecorderTest` and `PdfCacheManagerTest`.
 */
class AttachmentSourceWiringTest {

    private val strings = ResourceFileAppStrings()

    @get:Rule
    val tempFolder = TemporaryFolder()

    private class PlainFileService(
        private val failure: Throwable? = null
    ) : OneDriveFileService {
        var ensureCalls = 0
        var redownloadCalls = 0
        var cancelledKeys = mutableListOf<String>()
        override val downloadStates: StateFlow<Map<String, DownloadState>> =
            MutableStateFlow(emptyMap())

        override suspend fun ensureCachedAttachment(attachment: AttachmentEntity): Result<File> {
            ensureCalls++
            return failure?.let { Result.failure(it) } ?: Result.failure(IllegalStateException("unused"))
        }

        override suspend fun redownloadAttachment(attachment: AttachmentEntity): Result<File> {
            redownloadCalls++
            return failure?.let { Result.failure(it) } ?: Result.failure(IllegalStateException("unused"))
        }

        override fun cancelDownload(attachmentKey: String) {
            cancelledKeys += attachmentKey
        }
    }

    private class SweepService : OneDriveFileService, OrphanPartSweeper {
        var sweepCalls = 0
        var failure: Throwable? = null
        override val downloadStates: StateFlow<Map<String, DownloadState>> =
            MutableStateFlow(emptyMap())

        override suspend fun ensureCachedAttachment(attachment: AttachmentEntity): Result<File> =
            Result.failure(IllegalStateException("unused"))

        override suspend fun redownloadAttachment(attachment: AttachmentEntity): Result<File> =
            Result.failure(IllegalStateException("unused"))

        override fun cancelDownload(attachmentKey: String) = Unit

        override suspend fun sweepOrphanPartFiles(): Int {
            sweepCalls++
            failure?.let { throw it }
            return 1
        }
    }

    private fun pdfAttachment(
        key: String,
        filename: String = "$key.pdf",
        localCachePath: String? = null,
        md5: String? = null,
        page: Int = 0
    ) = AttachmentEntity(
        key = key,
        parentItemKey = "ITEM_$key",
        filename = filename,
        contentType = "application/pdf",
        localCachePath = localCachePath,
        md5 = md5,
        lastReadPage = page
    )

    private fun newManager(
        cacheDir: File,
        prefs: AppPreferences = AppPreferences.createForTesting(strings = strings),
        metadata: FakeAttachmentCacheMetadataStore = FakeAttachmentCacheMetadataStore(),
        auth: FakeOneDriveAuthService = FakeOneDriveAuthService()
    ) = OneDriveFileManager(
        cacheRootDir = cacheDir,
        metadataStore = metadata,
        prefs = prefs,
        authService = auth,
        okHttpClient = OkHttpClient.Builder()
            .dns(object : Dns {
                override fun lookup(hostname: String): List<InetAddress> {
                    throw UnknownHostException("network disabled in test")
                }
            })
            .build(),
        strings = strings
    )

    @Test
    fun readerSwitchFastPathUsesTheSharedCacheReuseContract() = runBlocking {
        val cacheDir = tempFolder.newFolder("switch_cache")
        val metadata = FakeAttachmentCacheMetadataStore()
        val manager = newManager(cacheDir, metadata = metadata)
        val key = "SWITCH01"
        val wrongFile = File(File(cacheDir, key).apply { mkdirs() }, "UnrelatedArticle.pdf")
            .apply { writeBytes("%PDF-1.7 wrong cache".toByteArray()) }
        val wrongAttachment = pdfAttachment(
            key = key,
            filename = "Paper.pdf",
            localCachePath = wrongFile.absolutePath
        ).copy(cachedSizeBytes = wrongFile.length(), lastReadPage = 3)
        metadata.putAttachment(wrongAttachment)

        assertNull(
            "the switch fast path must apply the same name/key cache contract",
            resolveSwitchReusableCache(manager, wrongAttachment, Dispatchers.Unconfined)
        )
        assertFalse("the wrong-named cache file is invalidated", wrongFile.exists())
        val stored = requireNotNull(metadata.getAttachmentByKey(key))
        assertNull(stored.localCachePath)
        assertEquals("targeted invalidation keeps reading progress", 3, stored.lastReadPage)

        val expectedFile = File(File(cacheDir, key).apply { mkdirs() }, "Paper.pdf")
            .apply { writeBytes("%PDF-1.7 right cache".toByteArray()) }
        metadata.putAttachment(
            stored.copy(
                localCachePath = expectedFile.absolutePath,
                cachedSizeBytes = expectedFile.length()
            )
        )
        val reused = resolveSwitchReusableCache(
            files = manager,
            target = requireNotNull(metadata.getAttachmentByKey(key)),
            ioDispatcher = Dispatchers.Unconfined
        )
        assertEquals(
            "a matching cache file is still reusable without a network call",
            expectedFile.canonicalPath,
            reused?.canonicalPath
        )

        // A plain service has no manager fast path; the switch falls through to the normal open.
        assertNull(
            resolveSwitchReusableCache(
                files = PlainFileService(),
                target = wrongAttachment,
                ioDispatcher = Dispatchers.Unconfined
            )
        )
    }

    @Test
    fun sourcePageWriteIsOwnedByTheSwitchRequestAndTrackedForClearAll() {
        val plan = planSwitchSourcePageWrite(
            sourceAttachmentKey = "SRC",
            sourceLastReadPage = -4,
            targetPageIndex = -1,
            staleClearEpoch = false,
            requestIsCurrent = true
        )
        assertTrue("a current request in the same clear epoch writes the source page", plan.shouldWrite)
        assertEquals("pdf-switch-progress:SRC", plan.writerName)
        assertEquals("negative pages are coerced to the first page", 0, plan.sourcePageIndex)
        assertEquals(0, plan.targetLastReadPage)

        assertFalse(
            "a stale clear epoch must not write the source page",
            planSwitchSourcePageWrite(
                sourceAttachmentKey = "SRC",
                sourceLastReadPage = 5,
                targetPageIndex = 1,
                staleClearEpoch = true,
                requestIsCurrent = true
            ).shouldWrite
        )
        assertFalse(
            "a superseded switch request must not write the source page",
            planSwitchSourcePageWrite(
                sourceAttachmentKey = "SRC",
                sourceLastReadPage = 5,
                targetPageIndex = 1,
                staleClearEpoch = false,
                requestIsCurrent = false
            ).shouldWrite
        )

        assertTrue(
            "a closed or switched-away live session still receives the captured source page",
            shouldPersistCapturedSourcePage(null, null, "SRC", 5)
        )
        assertTrue(
            "a committed switch to another attachment still receives the captured source page",
            shouldPersistCapturedSourcePage("TARGET", 0, "SRC", 5)
        )
        assertTrue(
            "the captured page is written when the live session still shows it",
            shouldPersistCapturedSourcePage("SRC", 5, "SRC", 5)
        )
        assertFalse(
            "a newer live page wins over the captured switch-start page",
            shouldPersistCapturedSourcePage("SRC", 6, "SRC", 5)
        )
    }

    @Test
    fun configuredRedownloadPrefersOneDriveAndNeverFallsBackOnCancel() = runTest {
        val attachment = pdfAttachment("REDOWNLOAD_SRC")
        val remoteFile = File("/cache/remote/Paper.pdf")
        val localFile = File("/cache/local/Paper.pdf")
        val remoteFailure = IOException("OneDrive unavailable")
        val localFailure = IOException("local folder unreadable")
        val calls = mutableListOf<String>()

        val oneDriveSuccess = redownloadAttachmentFromConfiguredSources(
            attachment = attachment,
            oneDriveSource = true,
            localSource = true,
            redownloadFromOneDrive = {
                calls += "oneDrive"
                Result.success(remoteFile)
            },
            ensureLocalMirror = {
                calls += "local"
                Result.success(localFile)
            },
            strings = strings
        )
        assertEquals(listOf("oneDrive"), calls)
        assertEquals(remoteFile, oneDriveSuccess.result.getOrThrow())
        assertEquals("OneDrive", oneDriveSuccess.sourceLabel)

        calls.clear()
        val localFallback = redownloadAttachmentFromConfiguredSources(
            attachment = attachment,
            oneDriveSource = true,
            localSource = true,
            redownloadFromOneDrive = {
                calls += "oneDrive"
                Result.failure(remoteFailure)
            },
            ensureLocalMirror = {
                calls += "local"
                Result.success(localFile)
            },
            strings = strings
        )
        assertEquals(listOf("oneDrive", "local"), calls)
        assertEquals(localFile, localFallback.result.getOrThrow())
        assertEquals(
            strings[R.string.viewmodel_attachment_source_local_folder],
            localFallback.sourceLabel
        )

        calls.clear()
        val bothFailed = redownloadAttachmentFromConfiguredSources(
            attachment = attachment,
            oneDriveSource = true,
            localSource = true,
            redownloadFromOneDrive = {
                calls += "oneDrive"
                Result.failure(remoteFailure)
            },
            ensureLocalMirror = {
                calls += "local"
                Result.failure(localFailure)
            },
            strings = strings
        )
        assertEquals(listOf("oneDrive", "local"), calls)
        assertSame(remoteFailure, bothFailed.result.exceptionOrNull())
        assertEquals("OneDrive", bothFailed.sourceLabel)

        calls.clear()
        val cancelled = DownloadCancelledException(attachment.key)
        val cancelledOutcome = redownloadAttachmentFromConfiguredSources(
            attachment = attachment,
            oneDriveSource = true,
            localSource = true,
            redownloadFromOneDrive = {
                calls += "oneDrive"
                Result.failure(cancelled)
            },
            ensureLocalMirror = {
                calls += "local"
                Result.success(localFile)
            },
            strings = strings
        )
        assertEquals("a cancelled OneDrive download must never fall back to local", listOf("oneDrive"), calls)
        assertSame(cancelled, cancelledOutcome.result.exceptionOrNull())
        assertEquals("OneDrive", cancelledOutcome.sourceLabel)

        calls.clear()
        val directoryFailure = IOException("local mirror missing")
        val localOnly = redownloadAttachmentFromConfiguredSources(
            attachment = attachment,
            oneDriveSource = false,
            localSource = true,
            redownloadFromOneDrive = {
                calls += "oneDrive"
                Result.success(remoteFile)
            },
            ensureLocalMirror = {
                calls += "local"
                Result.failure(directoryFailure)
            },
            strings = strings
        )
        assertEquals(listOf("local"), calls)
        assertSame(directoryFailure, localOnly.result.exceptionOrNull())
        assertEquals(
            "a folder-only setup keeps the mirror label",
            strings[R.string.viewmodel_attachment_source_local_folder_mirror],
            localOnly.sourceLabel
        )
    }

    @Test
    fun attachmentSwitchUiStateClearsPendingForFailedKeysAndMatchingProgressOnly() {
        val switchUi = PdfAttachmentSwitchUiState()
        switchUi.requestSwitch("TARGET")
        switchUi.onFailedKeysChanged(setOf("OTHER"))
        assertEquals("an unrelated failed key leaves the pending target", "TARGET", switchUi.pendingSwitchKey)
        switchUi.onFailedKeysChanged(setOf("TARGET"))
        assertNull("a failed target clears the optimistic pending state immediately", switchUi.pendingSwitchKey)

        switchUi.requestSwitch("TARGET")
        switchUi.onSwitchingAttachmentChanged("TARGET")
        assertEquals("TARGET", switchUi.progressShownForKey)
        assertEquals("TARGET", switchUi.pendingSwitchKey)
        switchUi.onSwitchingAttachmentChanged(null)
        assertNull(switchUi.progressShownForKey)
        assertNull("progress disappearing for the matching pending target clears pending", switchUi.pendingSwitchKey)

        switchUi.requestSwitch("TARGET")
        switchUi.onSwitchingAttachmentChanged("OTHER")
        switchUi.onSwitchingAttachmentChanged(null)
        assertNull(switchUi.progressShownForKey)
        assertEquals(
            "progress disappearing for another key leaves the pending target",
            "TARGET",
            switchUi.pendingSwitchKey
        )

        val current = pdfAttachment("CURRENT", filename = "Paper.pdf")
        val downloading = pdfAttachment("DOWNLOADING", filename = "Scan.pdf")
        val failed = pdfAttachment("FAILED", filename = "Old.pdf")
        val entries = buildPdfPickerEntries(
            currentAttachment = current,
            candidates = listOf(current, downloading, failed),
            downloadingKeys = setOf(downloading.key),
            failedKeys = setOf(failed.key),
            offlineKeys = setOf(current.key),
            strings = strings
        ).associateBy { it.attachment.key }
        assertTrue(entries.getValue("CURRENT").isOffline)
        assertTrue(entries.getValue("DOWNLOADING").isDownloading)
        assertTrue(entries.getValue("FAILED").isFailed)
        assertFalse(entries.getValue("DOWNLOADING").isFailed)
        assertEquals("Paper.pdf", entries.getValue("CURRENT").displayName)
    }

    @Test
    fun offlineFilterAndProbeCannotListAStalePointer() {
        val stale = ItemListRow(key = "A", itemType = "journalArticle", title = "A", hasCachedPdf = true)
        val offline = ItemListRow(key = "B", itemType = "journalArticle", title = "B", hasCachedPdf = true)
        val notCached = ItemListRow(key = "C", itemType = "journalArticle", title = "C")
        val rows = listOf(stale, offline, notCached)

        val normal = visibleItemsForOfflineTruth(rows, offlineItemKeys = setOf("B"), activeFilter = NavigationFilter.AllItems)
        assertEquals(listOf("A", "B", "C"), normal.map { it.key })
        assertFalse("a stale DB cached flag is cleared when no readable file backs it", normal[0].hasCachedPdf)
        assertTrue("a probed offline row keeps its badge", normal[1].hasCachedPdf)
        assertFalse(normal[2].hasCachedPdf)

        val cachedOnly = visibleItemsForOfflineTruth(
            rows,
            offlineItemKeys = setOf("B"),
            activeFilter = NavigationFilter.CachedOffline
        )
        assertEquals(
            "the cached-offline filter intersects with the probed item keys",
            listOf("B"),
            cachedOnly.map { it.key }
        )

        assertTrue(offlineTruthProbeIsCurrent(probeId = 7, currentProbeId = 7))
        assertFalse("only the newest probe may publish", offlineTruthProbeIsCurrent(probeId = 7, currentProbeId = 8))
        assertTrue(
            "a pointer that still matches the current path and is not offline is cleared",
            shouldClearStaleCachePointer("/cache/ATT/Paper.pdf", "/cache/ATT/Paper.pdf", currentRowOffline = false)
        )
        assertFalse(
            "a row that is offline now is not cleared",
            shouldClearStaleCachePointer("/cache/ATT/Paper.pdf", "/cache/ATT/Paper.pdf", currentRowOffline = true)
        )
        assertFalse(
            "a pointer changed by another operation is not cleared",
            shouldClearStaleCachePointer("/cache/ATT/New.pdf", "/cache/ATT/Paper.pdf", currentRowOffline = false)
        )
        assertFalse(
            "a null stale path clears nothing",
            shouldClearStaleCachePointer("/cache/ATT/Paper.pdf", null, currentRowOffline = false)
        )
    }

    @Test
    fun copyMismatchPromptAndUnverifiedOpenStayGatedByRequestAndEpoch() = runTest {
        val attachment = pdfAttachment("PROMPT_ATT", filename = "Paper.pdf", page = 3)
        val alternate = pdfAttachment("PROMPT_ALT", filename = "Supplement.pdf", page = 1)
        val item = ItemEntity(key = "PROMPT_ITEM", itemType = "journalArticle", title = "Paper Title")
        val mismatch = LocalMirrorCopyMismatchException(strings)

        val prompt = localCopyMismatchPromptForFailure(
            error = mismatch,
            attachment = attachment,
            item = item,
            allPdfAttachments = listOf(attachment, alternate),
            initialPageOverride = 9,
            hasOneDriveSource = true
        )
        assertEquals(
            LocalCopyMismatchPrompt(
                attachment = attachment,
                item = item,
                allPdfAttachments = listOf(attachment, alternate),
                initialPageOverride = 9,
                hasOneDriveSource = true
            ),
            prompt
        )
        assertNull(
            "other open failures stay on the snackbar path",
            localCopyMismatchPromptForFailure(
                error = IOException("network"),
                attachment = attachment,
                item = item,
                allPdfAttachments = listOf(attachment),
                initialPageOverride = null,
                hasOneDriveSource = true
            )
        )

        val promptState = MutableStateFlow<LocalCopyMismatchPrompt?>(prompt)
        assertEquals("consume returns the pending prompt once", prompt, consumeLocalCopyMismatchPrompt(promptState))
        assertNull(promptState.value)
        assertNull(consumeLocalCopyMismatchPrompt(promptState))
        promptState.value = prompt
        clearLocalCopyMismatchPrompt(promptState)
        assertNull("cancel/back clears the prompt", promptState.value)

        assertEquals(
            strings.format(R.string.viewmodel_attachment_reload_failed, "OneDrive"),
            mismatchRedownloadFailurePrefix("OneDrive", strings)
        )

        suspend fun complete(
            result: Result<File>,
            staleEpoch: Boolean = false,
            supersede: Boolean = false
        ): Pair<List<File>, List<Throwable>> {
            val coordinator = ReaderRequestCoordinator()
            val request = coordinator.begin(Kind.OPEN, attachment.key)
            if (supersede) coordinator.begin(Kind.OPEN, "OTHER")
            val published = mutableListOf<File>()
            val failures = mutableListOf<Throwable>()
            completeUnverifiedLocalCopyOpen(
                openUnverified = { result },
                isStaleEpoch = { staleEpoch },
                readerCoordinator = coordinator,
                request = request,
                publishOpened = { file -> published += file },
                reportFailure = { error -> failures += error }
            )
            return published to failures
        }

        val opened = File("/tmp/unverified/PROMPT_ATT/Paper.pdf")
        assertEquals(listOf(opened) to emptyList<Throwable>(), complete(Result.success(opened)))
        assertEquals(emptyList<File>() to emptyList<Throwable>(), complete(Result.success(opened), staleEpoch = true))
        assertEquals(emptyList<File>() to emptyList<Throwable>(), complete(Result.success(opened), supersede = true))

        val failure = IOException("read failed")
        val failedCompletion = complete(Result.failure(failure))
        assertTrue("a failed still-open attempt publishes no session", failedCompletion.first.isEmpty())
        assertEquals(listOf(failure), failedCompletion.second)
        val staleFailure = complete(Result.failure(failure), staleEpoch = true)
        assertTrue(staleFailure.first.isEmpty())
        assertTrue(staleFailure.second.isEmpty())
        val supersededFailure = complete(Result.failure(failure), supersede = true)
        assertTrue(supersededFailure.first.isEmpty())
        assertTrue(supersededFailure.second.isEmpty())
        val cancellation = complete(Result.failure(CancellationException("cancelled")))
        assertTrue(cancellation.first.isEmpty())
        assertTrue("a cancellation is not reported as a failure", cancellation.second.isEmpty())
    }

    @Test
    fun onlyTheReadersPrimaryOpenSurfacesAChecksumMismatch() = runBlocking {
        assertTrue(surfacesLocalCopyMismatchOnOpen(AttachmentResolutionEntry.PRIMARY_READER_OPEN))
        assertFalse(surfacesLocalCopyMismatchOnOpen(AttachmentResolutionEntry.EXTERNAL))
        assertFalse(surfacesLocalCopyMismatchOnOpen(AttachmentResolutionEntry.IN_READER_SWITCH))

        val cacheDir = tempFolder.newFolder("mismatch_cache")
        val prefs = AppPreferences.createForTesting(strings = strings).apply {
            localStorageMirrorPath = "content://test/tree/root"
            oneDriveBasePath = "Zotero/storage"
        }
        val metadata = FakeAttachmentCacheMetadataStore()
        val auth = FakeOneDriveAuthService()
        val manager = newManager(cacheDir, prefs = prefs, metadata = metadata, auth = auth)
        val expectedBytes = "%PDF-1.7 expected copy".toByteArray()
        val wrongBytes = "%PDF-1.7 a different local copy".toByteArray()
        val reference = tempFolder.newFile("md5-ref.pdf").apply { writeBytes(expectedBytes) }
        val attachment = pdfAttachment(
            key = "MISMATCH_SRC",
            filename = "Paper.pdf",
            md5 = OneDriveFileManager.computeFileMd5Hex(reference)
        )
        metadata.putAttachment(attachment)
        manager.safDocumentAccess = object : SafMirrorDocumentAccess {
            override suspend fun selectDocument(
                safeKey: String,
                attachment: AttachmentEntity,
                treeUriString: String,
                operation: ActiveOperation?
            ): SafMirrorDocument = SafMirrorDocument(
                docId = "doc-$safeKey",
                displayName = attachment.filename,
                sizeBytes = wrongBytes.size.toLong(),
                lastModified = 1_700_000_000_000L
            )

            override fun openStream(treeUriString: String, document: SafMirrorDocument): InputStream =
                ByteArrayInputStream(wrongBytes)
        }

        val primary = resolveAttachmentForEntry(
            entry = AttachmentResolutionEntry.PRIMARY_READER_OPEN,
            files = manager,
            localOnly = false,
            attachment = attachment,
            localOnlyFailure = { AssertionError("unused") }
        )
        assertTrue(
            "primary reader open must surface the typed mismatch: ${primary.exceptionOrNull()}",
            primary.exceptionOrNull() is LocalMirrorCopyMismatchException
        )

        for (entry in listOf(AttachmentResolutionEntry.EXTERNAL, AttachmentResolutionEntry.IN_READER_SWITCH)) {
            val fallback = resolveAttachmentForEntry(
                entry = entry,
                files = manager,
                localOnly = false,
                attachment = attachment,
                localOnlyFailure = { AssertionError("unused") }
            )
            assertTrue(fallback.isFailure)
            assertFalse(
                "$entry must keep the cache-or-Graph fallback instead of surfacing the mismatch",
                fallback.exceptionOrNull() is LocalMirrorCopyMismatchException
            )
        }

        val plain = PlainFileService(failure = IOException("plain failure"))
        val localOnlyFailure = IOException("local folder unavailable")
        val localOnly = resolveAttachmentForEntry(
            entry = AttachmentResolutionEntry.PRIMARY_READER_OPEN,
            files = plain,
            localOnly = true,
            attachment = attachment,
            localOnlyFailure = { localOnlyFailure }
        )
        assertSame(localOnlyFailure, localOnly.exceptionOrNull())
        assertEquals("folder-only resolution never reaches the generic service", 0, plain.ensureCalls)
    }

    @Test
    fun orphanPartSweepRunsAtStartupAndBeforeCacheStats() = runTest {
        val swept = SweepService()
        val sweepFailures = mutableListOf<Throwable>()
        launchOrphanPartSweep(
            scope = this,
            files = { swept },
            onFailure = { sweepFailures += it }
        )
        coroutineContext[Job]?.children?.forEach { it.join() }
        assertEquals("startup must invoke the orphan .part sweep", 1, swept.sweepCalls)
        assertTrue(sweepFailures.isEmpty())

        val boom = IOException("sweep failed")
        val failing = SweepService().apply { failure = boom }
        val failures = mutableListOf<Throwable>()
        launchOrphanPartSweep(
            scope = this,
            files = { failing },
            onFailure = { failures += it }
        )
        coroutineContext[Job]?.children?.forEach { it.join() }
        assertEquals(1, failing.sweepCalls)
        assertSame("a failed sweep is reported, not thrown out of the startup scope", boom, failures.single())

        // The cache-stats half runs the same sweep before measuring; OrphanPartSweepTest proves the
        // ordering and real directory cleanup.
        val nonSweeper = PlainFileService()
        var providerCalls = 0
        val nonSweeperFailures = mutableListOf<Throwable>()
        launchOrphanPartSweep(
            scope = this,
            files = {
                providerCalls++
                nonSweeper
            },
            onFailure = { nonSweeperFailures += it }
        )
        assertEquals(
            "the service provider must not be evaluated on the caller thread before the launch runs",
            0,
            providerCalls
        )
        coroutineContext[Job]?.children?.forEach { it.join() }
        assertEquals("a plain service is accepted without a sweep hook", 1, providerCalls)
        assertTrue("a plain service produces no sweep failure", nonSweeperFailures.isEmpty())
    }

    @Test
    fun theProductionManagerStagesTheStillOpenCopyInCacheDir_notInThePdfCache() {
        val cacheDir = tempFolder.newFolder("app_cache")
        val unverifiedDir = OneDriveFileManager.defaultUnverifiedCopyDir(cacheDir)
        assertEquals(
            File(cacheDir, OneDriveFileManager.UNVERIFIED_LOCAL_COPY_DIR_NAME),
            unverifiedDir
        )
        assertEquals("the still-open directory sits directly under cacheDir", cacheDir, unverifiedDir.parentFile)
        assertFalse(
            "the temporary copy must stay out of files/pdf_cache",
            unverifiedDir.canonicalPath.startsWith(File(cacheDir, "pdf_cache").canonicalPath)
        )
        assertEquals("unverified_local_copies", unverifiedDir.name)
    }
}
