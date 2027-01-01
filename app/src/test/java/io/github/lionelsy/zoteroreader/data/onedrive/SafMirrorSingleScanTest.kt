package io.github.lionelsy.zoteroreader.data.onedrive

import io.github.lionelsy.zoteroreader.data.db.AttachmentEntity
import io.github.lionelsy.zoteroreader.data.db.ItemEntity
import io.github.lionelsy.zoteroreader.sync.transfer.TransferItemState
import io.github.lionelsy.zoteroreader.domain.translation.TranslationEvidence
import io.github.lionelsy.zoteroreader.domain.translation.TranslationFormat
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.async
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

/**
 * Behaviour tests for a single SAF root enumeration per batch operation.
 *
 * Each case drives the real [OneDriveFileManager] and [PdfCacheManager] over the counting tree
 * fake: a translation batch precheck, direct and coordinator-backed batch execution, a
 * single-flight concurrent probe, an already-offline batch, scoped directory retention, baseline
 * refusal semantics, probe-only selection and two independent operations. All assertions are
 * observable tree calls, plan or report counts, staged bytes and queue state.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class SafMirrorSingleScanTest {

    @get:Rule
    val tempFolder = TemporaryFolder()

    private fun mirrorAttachment(key: String, filename: String = "Paper.pdf"): AttachmentEntity =
        AttachmentEntity(
            key = key,
            parentItemKey = "ITEM_$key",
            filename = filename,
            contentType = "application/pdf"
        )

    private fun attachmentRow(key: String, itemKey: String, filename: String, size: Long): AttachmentEntity =
        AttachmentEntity(
            key = key,
            parentItemKey = itemKey,
            title = "Paper $itemKey",
            filename = filename,
            contentType = "application/pdf",
            cachedSizeBytes = size
        )

    private fun itemRow(key: String): ItemEntity =
        ItemEntity(key = key, itemType = "journalArticle", title = "Paper $key")

    private fun keyAt(index: Int): String = "KEY" + index.toString().padStart(5, '0')

    private fun itemKeyAt(index: Int): String = "ITEM" + index.toString().padStart(5, '0')

    private fun seedCandidateTree(
        tree: CountingSafTreeQuery,
        treeUri: String,
        count: Int = CANDIDATE_COUNT,
        decoyDirs: Int = 0
    ) {
        for (index in 0 until count) {
            tree.seedPdf(treeUri, keyAt(index), filename = MONO_FILENAME)
        }
        if (decoyDirs > 0) {
            tree.seedDecoyDirs(treeUri, decoyDirs)
        }
    }

    private fun thousandMonoPapers(): List<TranslationPaperInput> =
        (0 until CANDIDATE_COUNT).map { index ->
            val itemKey = itemKeyAt(index)
            TranslationPaperInput(
                item = itemRow(itemKey),
                attachments = listOf(attachmentRow(keyAt(index), itemKey, MONO_FILENAME, PDF_SIZE))
            )
        }

    private fun thousandExecutionTargets(): List<TranslationAttachmentTarget> =
        (0 until CANDIDATE_COUNT).map { index ->
            val itemKey = itemKeyAt(index)
            val attachment = attachmentRow(keyAt(index), itemKey, MONO_FILENAME, PDF_SIZE)
            TranslationAttachmentTarget(
                itemKey = itemKey,
                itemTitle = "Paper $itemKey",
                attachment = attachment,
                evidence = TranslationEvidence.FILENAME_MARKER,
                format = TranslationFormat.MONO
            )
        }

    private fun clearTreeCounters(tree: CountingSafTreeQuery) {
        tree.rootCalls.clear()
        tree.rootRowsVisited.clear()
        tree.keyDirCalls.clear()
        tree.metadataCalls.clear()
        tree.openCalls.clear()
    }

    @Test
    fun batchPrecheckScansRootOnceForThousandCandidates() = runTest {
        val cacheDir = tempFolder.newFolder("pdf_cache")
        val dispatcher = StandardTestDispatcher(testScheduler)
        val tree = CountingSafTreeQuery()
        seedCandidateTree(tree, SAF_TEST_TREE_URI, decoyDirs = DECOY_DIR_COUNT)
        val harness = SafMirrorTestHarness(cacheDir = cacheDir, dispatcher = dispatcher, tree = tree)

        val plan = harness.cacheManager.planTranslationBatch(
            TranslationBatchRequest(thousandMonoPapers()),
            localOnly = true
        ).getOrThrow()

        assertEquals("the root directory must be enumerated exactly once", 1, tree.rootCalls.size)
        assertEquals(CANDIDATE_COUNT, tree.keyDirCalls.size)
        assertEquals(0, plan.unavailableInLocalFolder)
        assertEquals(CANDIDATE_COUNT, plan.filesToDownload)
    }

    @Test
    fun batchPrecheckRowAndKeyDirectoryBoundsAreLinearInRootAndCandidates() = runTest {
        val cacheDir = tempFolder.newFolder("pdf_cache")
        val dispatcher = StandardTestDispatcher(testScheduler)
        val tree = CountingSafTreeQuery()
        seedCandidateTree(tree, SAF_TEST_TREE_URI, decoyDirs = DECOY_DIR_COUNT)
        val harness = SafMirrorTestHarness(cacheDir = cacheDir, dispatcher = dispatcher, tree = tree)

        harness.cacheManager.planTranslationBatch(
            TranslationBatchRequest(thousandMonoPapers()),
            localOnly = true
        ).getOrThrow()

        assertEquals(ROOT_ROW_COUNT, tree.rootRowsVisited.sum())
        assertEquals(listOf(ROOT_ROW_COUNT), tree.rootRowsVisited)
        val visitsPerKeyDirectory = tree.keyDirCalls.groupingBy { it.second }.eachCount()
        assertEquals(CANDIDATE_COUNT, visitsPerKeyDirectory.size)
        assertTrue(
            "every target key directory must be queried exactly once",
            visitsPerKeyDirectory.values.all { it == 1 }
        )
    }

    @Test
    fun batchExecutionDirectScansRootOncePerOperation() = runTest {
        val cacheDir = tempFolder.newFolder("pdf_cache")
        val dispatcher = StandardTestDispatcher(testScheduler)
        val tree = CountingSafTreeQuery()
        seedCandidateTree(tree, SAF_TEST_TREE_URI)
        val harness = SafMirrorTestHarness(cacheDir = cacheDir, dispatcher = dispatcher, tree = tree)
        val targets = thousandExecutionTargets()
        targets.forEach { harness.metadata.putAttachment(it.attachment) }

        val report = harness.cacheManager.prefetchTranslationBatch(
            request = TranslationBatchExecutionRequest(
                targets = targets,
                batchId = "batch-direct"
            ),
            onProgress = { _, _, _ -> },
            onItemState = {}
        ).getOrThrow()

        assertEquals("the root directory must be enumerated exactly once", 1, tree.rootCalls.size)
        assertEquals(CANDIDATE_COUNT, tree.keyDirCalls.size)
        assertEquals(CANDIDATE_COUNT, tree.metadataCalls.size)
        assertEquals(CANDIDATE_COUNT, tree.openCalls.size)
        assertEquals(CANDIDATE_COUNT, report.mirrored)
        assertEquals(0, report.failed)
        assertEquals(
            "each mirrored target must leave one staged cache file",
            CANDIDATE_COUNT,
            cacheDir.walkTopDown().filter { it.isFile }.count()
        )
    }

    @Test
    fun batchExecutionCoordinatorScansRootOnceWithConcurrentResolvers() = runTest {
        val cacheDir = tempFolder.newFolder("pdf_cache")
        val dispatcher = StandardTestDispatcher(testScheduler)
        val tree = CountingSafTreeQuery()
        seedCandidateTree(tree, SAF_TEST_TREE_URI)
        val harness = SafMirrorTestHarness(cacheDir = cacheDir, dispatcher = dispatcher, tree = tree)
        val targets = thousandExecutionTargets()
        targets.forEach { harness.metadata.putAttachment(it.attachment) }
        val coordinator = harness.coordinator(backgroundScope)
        val cacheManager = harness.cacheManagerWithCoordinator(coordinator)

        val deferred = async {
            cacheManager.prefetchTranslationBatch(
                request = TranslationBatchExecutionRequest(
                    targets = targets,
                    batchId = "batch-single-scan"
                ),
                onProgress = { _, _, _ -> },
                onItemState = {}
            )
        }
        runCurrent()
        val report = deferred.await().getOrThrow()

        assertEquals("concurrent resolvers must share one root scan", 1, tree.rootCalls.size)
        assertEquals(CANDIDATE_COUNT, tree.keyDirCalls.size)
        val queuedItems = coordinator.queue.value.items
        assertTrue("the queue must expose terminal items", queuedItems.isNotEmpty())
        assertTrue(
            "every queued item must have succeeded",
            queuedItems.all { it.state == TransferItemState.SUCCEEDED }
        )
        assertEquals(CANDIDATE_COUNT, report.mirrored)
    }

    @Test
    fun concurrentResolversSingleFlightShareOneRootScan() = runBlocking {
        val cacheDir = tempFolder.newFolder("pdf_cache")
        val tree = CountingSafTreeQuery()
        val treeUri = SAF_TEST_TREE_URI
        tree.seedPdf(treeUri, "KEYA", filename = "Paper.pdf")
        tree.seedPdf(treeUri, "KEYB", filename = "Paper.pdf")
        val firstRootEntered = CountDownLatch(1)
        val releaseSecondRoot = CountDownLatch(1)
        tree.onRootChildren = {
            if (tree.rootCalls.size == 1) {
                firstRootEntered.countDown()
                assertTrue(releaseSecondRoot.await(5, TimeUnit.SECONDS))
            } else {
                releaseSecondRoot.countDown()
            }
        }
        val harness = SafMirrorTestHarness(cacheDir = cacheDir, dispatcher = Dispatchers.Default, tree = tree)
        val scope = harness.openScanScope(listOf("KEYA", "KEYB"))
        try {
            withTimeout(15_000L) {
                val first = async(Dispatchers.Default) {
                    scope.run { harness.manager.hasLocalMirrorCopyForPrefetch(mirrorAttachment("KEYA")) }
                }
                assertTrue(
                    "the first resolver must enter the root query",
                    firstRootEntered.await(5, TimeUnit.SECONDS)
                )
                val second = async(Dispatchers.Default) {
                    scope.run { harness.manager.hasLocalMirrorCopyForPrefetch(mirrorAttachment("KEYB")) }
                }
                releaseSecondRoot.countDown()
                assertTrue(first.await())
                assertTrue(second.await())
            }
        } finally {
            scope.close()
        }
        assertEquals("overlapping resolvers must share one root scan", 1, tree.rootCalls.size)
        assertEquals(2, tree.keyDirCalls.size)
    }

    @Test
    fun offlineBatchDoesNotEnumerateTheSafTree() = runTest {
        val cacheDir = tempFolder.newFolder("pdf_cache")
        val dispatcher = StandardTestDispatcher(testScheduler)
        val tree = CountingSafTreeQuery()
        seedCandidateTree(tree, SAF_TEST_TREE_URI)
        val harness = SafMirrorTestHarness(cacheDir = cacheDir, dispatcher = dispatcher, tree = tree)
        val papers = (0 until CANDIDATE_COUNT).map { index ->
            val itemKey = itemKeyAt(index)
            val key = keyAt(index)
            val cached = harness.metadata.seedCachedCopy(
                cacheDir = cacheDir,
                key = key,
                openedAt = 1_000L + index,
                bytes = PDF_SIZE.toInt(),
                filename = MONO_FILENAME
            )
            TranslationPaperInput(
                item = itemRow(itemKey),
                attachments = listOf(
                    attachmentRow(key, itemKey, MONO_FILENAME, PDF_SIZE).copy(
                        localCachePath = cached.absolutePath
                    )
                )
            )
        }

        harness.cacheManager.planTranslationBatch(
            TranslationBatchRequest(papers),
            localOnly = true
        ).getOrThrow()

        assertTrue("an offline batch must not scan the SAF root", tree.rootCalls.isEmpty())
        assertTrue("an offline batch must not query key directories", tree.keyDirCalls.isEmpty())
        assertTrue("an offline batch must not revalidate documents", tree.metadataCalls.isEmpty())
    }

    @Test
    fun scopeRetainsOnlyTargetKeyDirectoriesAndMatchesExactDirectoryName() = runTest {
        val cacheDir = tempFolder.newFolder("pdf_cache")
        val dispatcher = StandardTestDispatcher(testScheduler)
        val tree = CountingSafTreeQuery()
        val treeUri = SAF_TEST_TREE_URI
        val targetBytes = ByteArray(59) { 0x41 }
        val duplicateBytes = ByteArray(59) { 0x42 }
        tree.seedRootDir(treeUri, "KEY00001_extra", "dir-DECOY")
        tree.seedPdf(treeUri, "KEY00001", filename = MONO_FILENAME, bytes = targetBytes)
        tree.seedRootDir(treeUri, "KEY00001", "dir-DUP")
        tree.seedDocument(treeUri, "dir-DUP", "doc-DUP", MONO_FILENAME, duplicateBytes)
        tree.seedPdf(treeUri, "KEY00002", filename = MONO_FILENAME)
        tree.seedDecoyDirs(treeUri, 9000)
        val harness = SafMirrorTestHarness(cacheDir = cacheDir, dispatcher = dispatcher, tree = tree)
        val targetKey = "KEY00001"
        val attachment = attachmentRow(targetKey, "ITEM00001", MONO_FILENAME, 59L)
        harness.metadata.putAttachment(attachment)
        val scope = harness.openScanScope(listOf("KEY00001", "KEY00002"))
        try {
            val probe = scope.run { harness.manager.hasLocalMirrorCopyForPrefetch(attachment) }
            assertTrue("the exact target directory must resolve the document", probe)
            assertEquals(2, scope.retainedKeyDirectoryCount)
            assertTrue(tree.keyDirCalls.contains(treeUri to "dir-KEY00001"))
            assertFalse(tree.keyDirCalls.contains(treeUri to "dir-DECOY"))
            assertFalse(tree.keyDirCalls.contains(treeUri to "dir-DUP"))

            val staged = scope.run {
                harness.manager.ensureLocalMirrorForPrefetch(attachment, emptySet())
            }.getOrThrow()
            assertArrayEquals(targetBytes, staged.readBytes())
            assertEquals(treeUri to "doc-KEY00001", tree.openCalls.last())
            assertFalse(tree.keyDirCalls.contains(treeUri to "dir-DECOY"))
            assertFalse(tree.keyDirCalls.contains(treeUri to "dir-DUP"))
        } finally {
            scope.close()
        }
    }

    @Test
    fun missingTargetKeyAndRefusedMatchKeepBaselineSemantics() = runTest {
        val cacheDir = tempFolder.newFolder("pdf_cache")
        val dispatcher = StandardTestDispatcher(testScheduler)
        val tree = CountingSafTreeQuery()
        val treeUri = SAF_TEST_TREE_URI
        tree.seedPdf(treeUri, "KEYPRESENT", filename = "Paper.pdf")
        val harness = SafMirrorTestHarness(cacheDir = cacheDir, dispatcher = dispatcher, tree = tree)

        val missingAttachment = attachmentRow("KEYMISSING", "ITEM_MISSING", "Paper.pdf", 59L)
        val missingScope = harness.openScanScope(listOf("KEYMISSING"))
        try {
            val probe = missingScope.run { harness.manager.hasLocalMirrorCopyForPrefetch(missingAttachment) }
            assertFalse("a key absent from the root must not be found", probe)
            assertTrue("a missing target key must not query any key directory", tree.keyDirCalls.isEmpty())
        } finally {
            missingScope.close()
        }

        clearTreeCounters(tree)
        val refusedKey = "KEYREFUSED"
        tree.seedKeyDir(treeUri, refusedKey)
        tree.seedDocument(treeUri, "dir-$refusedKey", "doc-refused", "Other.pdf")
        val refusedAttachment = attachmentRow(refusedKey, "ITEM_REFUSED", "Wanted.pdf", 59L)
        harness.metadata.putAttachment(refusedAttachment)
        val refusedScope = harness.openScanScope(listOf(refusedKey))
        try {
            val result = refusedScope.run {
                harness.manager.ensureLocalMirrorForPrefetch(refusedAttachment, emptySet())
            }
            assertTrue("a wrong-name candidate must fail the local resolution", result.isFailure)
            val failure = result.exceptionOrNull()
            assertTrue("expected LocalMirrorMatchException, was $failure", failure is LocalMirrorMatchException)
            val matchFailure = failure as LocalMirrorMatchException
            assertEquals(AttachmentMatchFailureReason.WRONG_NAME_ONLY, matchFailure.reason)
            assertEquals(listOf("Other.pdf"), matchFailure.candidateNames)
        } finally {
            refusedScope.close()
        }

        clearTreeCounters(tree)
        val zeroKey = "KEYZERO"
        tree.seedKeyDir(treeUri, zeroKey)
        tree.seedDocument(treeUri, "dir-$zeroKey", "doc-zero", "Paper.pdf", bytes = ByteArray(0))
        val zeroAttachment = attachmentRow(zeroKey, "ITEM_ZERO", "Paper.pdf", 0L)
        harness.metadata.putAttachment(zeroAttachment)
        val zeroScope = harness.openScanScope(listOf(zeroKey))
        try {
            val result = zeroScope.run {
                harness.manager.ensureLocalMirrorForPrefetch(zeroAttachment, emptySet())
            }
            assertTrue("a zero-byte candidate must fail the local resolution", result.isFailure)
            val failure = result.exceptionOrNull()
            assertTrue("expected LocalMirrorMatchException, was $failure", failure is LocalMirrorMatchException)
            assertTrue(
                "a zero-byte candidate must not write a cache file",
                cacheDir.walkTopDown().filter { it.isFile }.toList().isEmpty()
            )
        } finally {
            zeroScope.close()
        }

        clearTreeCounters(tree)
        tree.uriParsable = { false }
        val unparsableAttachment = attachmentRow("KEYUNPARSABLE", "ITEM_UNPARSABLE", "Paper.pdf", 59L)
        val unparsableScope = harness.openScanScope(listOf("KEYUNPARSABLE"))
        try {
            val probe = unparsableScope.run {
                harness.manager.hasLocalMirrorCopyForPrefetch(unparsableAttachment)
            }
            assertFalse("an unparsable tree URI must resolve as unavailable", probe)
            assertTrue("an unparsable tree URI must not scan the root", tree.rootCalls.isEmpty())
        } finally {
            unparsableScope.close()
        }
    }

    @Test
    fun probeOnlyNeverRevalidatesOrOpensDocument() = runTest {
        val cacheDir = tempFolder.newFolder("pdf_cache")
        val dispatcher = StandardTestDispatcher(testScheduler)
        val tree = CountingSafTreeQuery()
        val treeUri = SAF_TEST_TREE_URI
        tree.seedPdf(treeUri, "KEYPROBE1", filename = "Paper.pdf")
        tree.seedPdf(treeUri, "KEYPROBE2", filename = "Paper.pdf")
        val harness = SafMirrorTestHarness(cacheDir = cacheDir, dispatcher = dispatcher, tree = tree)
        val first = mirrorAttachment("KEYPROBE1")
        val second = mirrorAttachment("KEYPROBE2")
        val scope = harness.openScanScope(listOf("KEYPROBE1", "KEYPROBE2"))
        try {
            val firstFound = scope.run { harness.manager.hasLocalMirrorCopyForPrefetch(first) }
            val secondFound = scope.run { harness.manager.hasLocalMirrorCopyForPrefetch(second) }
            assertTrue(firstFound)
            assertTrue(secondFound)
            assertTrue("probes must not revalidate document metadata", tree.metadataCalls.isEmpty())
            assertTrue("probes must not open document streams", tree.openCalls.isEmpty())
            assertEquals(1, tree.rootCalls.size)
        } finally {
            scope.close()
        }
    }

    @Test
    fun twoOperationsNeverShareTheRootIndex() = runTest {
        val cacheDir = tempFolder.newFolder("pdf_cache")
        val dispatcher = StandardTestDispatcher(testScheduler)
        val tree = CountingSafTreeQuery()
        val candidateCount = 4
        seedCandidateTree(tree, SAF_TEST_TREE_URI, count = candidateCount)
        val harness = SafMirrorTestHarness(cacheDir = cacheDir, dispatcher = dispatcher, tree = tree)
        val papers = (0 until candidateCount).map { index ->
            val itemKey = itemKeyAt(index)
            TranslationPaperInput(
                item = itemRow(itemKey),
                attachments = listOf(attachmentRow(keyAt(index), itemKey, MONO_FILENAME, PDF_SIZE))
            )
        }

        harness.cacheManager.planTranslationBatch(
            TranslationBatchRequest(papers),
            localOnly = true
        ).getOrThrow()
        harness.cacheManager.planTranslationBatch(
            TranslationBatchRequest(papers),
            localOnly = true
        ).getOrThrow()

        assertEquals("each operation must enumerate the root once", 2, tree.rootCalls.size)
        assertEquals(2 * candidateCount, tree.keyDirCalls.size)
    }

    private companion object {
        const val CANDIDATE_COUNT = 1000
        const val DECOY_DIR_COUNT = 9000
        const val ROOT_ROW_COUNT = 10_000
        const val PDF_SIZE = 59L
        const val MONO_FILENAME = "Paper_zh-CN_mono.pdf"
    }
}
