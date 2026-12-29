package io.github.lionelsy.zoteroreader.data.onedrive

import io.github.lionelsy.zoteroreader.data.db.AttachmentEntity
import io.github.lionelsy.zoteroreader.domain.NoteImageLimits
import io.github.lionelsy.zoteroreader.domain.NoteImageLocalFileSource
import io.github.lionelsy.zoteroreader.domain.NoteImageLocalSource
import io.github.lionelsy.zoteroreader.domain.NoteImageLocalSourceFailure
import io.github.lionelsy.zoteroreader.domain.NoteImageLocalSourceResult
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.runTest
import okhttp3.OkHttpClient
import okhttp3.mockwebserver.Dispatcher
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.RecordedRequest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.util.concurrent.TimeUnit

/**
 * Behaviour tests for SAF scan-scope invalidation and shutdown.
 *
 * A scope is bound to the configured tree URI, account token, cache generation and clear epoch.
 * Each case drives the real [OneDriveFileManager] over the counting tree fake and checks when the
 * root is rescanned, which key directory is queried, that a revoked grant produces the typed
 * failure with zero Graph requests, and that a cancelled operation or a closed scope never reuses
 * the cached index.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class SafMirrorScanScopeInvalidationTest {

    @get:Rule
    val tempFolder = TemporaryFolder()

    private fun mirrorPdf(key: String): AttachmentEntity =
        AttachmentEntity(
            key = key,
            parentItemKey = "ITEM_$key",
            filename = "Paper.pdf",
            contentType = "application/pdf"
        )

    private fun startedGraphServer(): MockWebServer {
        val server = MockWebServer()
        server.start()
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse =
                MockResponse().setResponseCode(500).setBody("{}")
        }
        return server
    }

    @Test
    fun mirrorPathSwitchInvalidatesScopeAndRescansNewTree() = runTest {
        val cacheDir = tempFolder.newFolder("pdf_cache")
        val dispatcher = StandardTestDispatcher(testScheduler)
        val tree = CountingSafTreeQuery()
        val treeA = "content://test/tree/a"
        val treeB = "content://test/tree/b"
        tree.seedPdf(treeA, "K1", filename = "Paper.pdf")
        tree.seedPdf(treeB, "K2", filename = "Paper.pdf")
        val harness = SafMirrorTestHarness(
            cacheDir = cacheDir,
            dispatcher = dispatcher,
            treeUri = treeA,
            tree = tree
        )
        val scope = harness.openScanScope(listOf("K1", "K2"))
        try {
            assertTrue(scope.run { harness.manager.hasLocalMirrorCopyForPrefetch(mirrorPdf("K1")) })

            harness.prefs.localStorageMirrorPath = treeB

            assertTrue(scope.run { harness.manager.hasLocalMirrorCopyForPrefetch(mirrorPdf("K2")) })
            assertEquals(1, tree.rootCalls.count { it == treeA })
            assertEquals(1, tree.rootCalls.count { it == treeB })
            assertTrue(tree.keyDirCalls.contains(treeB to "dir-K2"))
            assertFalse(tree.keyDirCalls.contains(treeA to "dir-K2"))
            assertTrue(tree.keyDirCalls.contains(treeA to "dir-K1"))
        } finally {
            scope.close()
        }
    }

    @Test
    fun clearEpochChangeInvalidatesScopeAndRescans() = runTest {
        val cacheDir = tempFolder.newFolder("pdf_cache")
        val dispatcher = StandardTestDispatcher(testScheduler)
        val tree = CountingSafTreeQuery()
        val treeUri = SAF_TEST_TREE_URI
        tree.seedPdf(treeUri, "K1", filename = "Paper.pdf")
        tree.seedPdf(treeUri, "K2", filename = "Paper.pdf")
        val harness = SafMirrorTestHarness(cacheDir = cacheDir, dispatcher = dispatcher, tree = tree)
        val scope = harness.openScanScope(listOf("K1", "K2"))
        try {
            assertTrue(scope.run { harness.manager.hasLocalMirrorCopyForPrefetch(mirrorPdf("K1")) })

            tree.retargetKeyDir(treeUri, "K2", "dir-K2-new")
            tree.seedDocument(treeUri, "dir-K2-new", "doc-K2-new", "Paper.pdf", safPdfDocumentBytes())
            harness.manager.beginClear()
            harness.manager.endClear()

            val afterClear = scope.run { harness.manager.hasLocalMirrorCopyForPrefetch(mirrorPdf("K2")) }
            assertTrue(afterClear)
            assertEquals(2, tree.rootCalls.size)
            assertTrue(tree.keyDirCalls.contains(treeUri to "dir-K2-new"))
            assertFalse(tree.keyDirCalls.contains(treeUri to "dir-K2"))
        } finally {
            scope.close()
        }
    }

    @Test
    fun accountSwitchInvalidatesScopeAndRescans() = runTest {
        val cacheDir = tempFolder.newFolder("pdf_cache")
        val dispatcher = StandardTestDispatcher(testScheduler)
        val tree = CountingSafTreeQuery()
        val treeUri = SAF_TEST_TREE_URI
        tree.seedPdf(treeUri, "K1", filename = "Paper.pdf")
        tree.seedPdf(treeUri, "K2", filename = "Paper.pdf")
        val harness = SafMirrorTestHarness(cacheDir = cacheDir, dispatcher = dispatcher, tree = tree)
        harness.prefs.zoteroUserId = "user-1"
        val scope = harness.openScanScope(listOf("K1", "K2"))
        try {
            assertTrue(scope.run { harness.manager.hasLocalMirrorCopyForPrefetch(mirrorPdf("K1")) })

            tree.retargetKeyDir(treeUri, "K2", "dir-K2-new")
            tree.seedDocument(treeUri, "dir-K2-new", "doc-K2-new", "Paper.pdf", safPdfDocumentBytes())
            harness.prefs.zoteroUserId = "user-2"

            val afterSwitch = scope.run { harness.manager.hasLocalMirrorCopyForPrefetch(mirrorPdf("K2")) }
            assertTrue(afterSwitch)
            assertEquals(2, tree.rootCalls.size)
            assertTrue(tree.keyDirCalls.contains(treeUri to "dir-K2-new"))
            assertFalse(tree.keyDirCalls.contains(treeUri to "dir-K2"))
        } finally {
            scope.close()
        }
    }

    @Test
    fun cacheGenerationChangeInvalidatesScopeAndRescans() = runTest {
        val cacheDir = tempFolder.newFolder("pdf_cache")
        val dispatcher = StandardTestDispatcher(testScheduler)
        val tree = CountingSafTreeQuery()
        val treeUri = SAF_TEST_TREE_URI
        tree.seedPdf(treeUri, "K1", filename = "Paper.pdf")
        tree.seedPdf(treeUri, "K2", filename = "Paper.pdf")
        val harness = SafMirrorTestHarness(cacheDir = cacheDir, dispatcher = dispatcher, tree = tree)
        val scope = harness.openScanScope(listOf("K1", "K2"))
        try {
            assertTrue(scope.run { harness.manager.hasLocalMirrorCopyForPrefetch(mirrorPdf("K1")) })

            harness.prefs.cacheGeneration += 1L

            assertTrue(scope.run { harness.manager.hasLocalMirrorCopyForPrefetch(mirrorPdf("K2")) })
            assertEquals(2, tree.rootCalls.size)
        } finally {
            scope.close()
        }
    }

    @Test
    fun rebuildAfterIdentityChangeUsesExactlyOneNewRootScan() = runTest {
        val cacheDir = tempFolder.newFolder("pdf_cache")
        val dispatcher = StandardTestDispatcher(testScheduler)
        val tree = CountingSafTreeQuery()
        val treeUri = SAF_TEST_TREE_URI
        listOf("K1", "K2", "K3", "K4").forEach { tree.seedPdf(treeUri, it, filename = "Paper.pdf") }
        val harness = SafMirrorTestHarness(cacheDir = cacheDir, dispatcher = dispatcher, tree = tree)
        val scope = harness.openScanScope(listOf("K1", "K2", "K3", "K4"))
        try {
            assertTrue(scope.run { harness.manager.hasLocalMirrorCopyForPrefetch(mirrorPdf("K1")) })

            harness.prefs.cacheGeneration += 1L

            assertTrue(scope.run { harness.manager.hasLocalMirrorCopyForPrefetch(mirrorPdf("K2")) })
            assertTrue(scope.run { harness.manager.hasLocalMirrorCopyForPrefetch(mirrorPdf("K3")) })
            assertTrue(scope.run { harness.manager.hasLocalMirrorCopyForPrefetch(mirrorPdf("K4")) })
            assertEquals(2, tree.rootCalls.size)
            assertEquals(4, tree.keyDirCalls.size)
        } finally {
            scope.close()
        }
    }

    @Test
    fun revokedPermissionThrowsTypedFailureWithZeroGraphRequests() = runTest {
        val server = startedGraphServer()
        try {
            val cacheDir = tempFolder.newFolder("pdf_cache")
            val dispatcher = StandardTestDispatcher(testScheduler)
            val tree = CountingSafTreeQuery().apply { readGrant = { false } }
            val harness = SafMirrorTestHarness(
                cacheDir = cacheDir,
                dispatcher = dispatcher,
                tree = tree,
                okHttpClient = OkHttpClient.Builder()
                    .connectTimeout(2, TimeUnit.SECONDS)
                    .readTimeout(2, TimeUnit.SECONDS)
                    .build(),
                graphBaseUrl = server.url("/").toString()
            )
            val row = mirrorPdf("KEYREVOKED")
            harness.metadata.putAttachment(row)
            val scope = harness.openScanScope(listOf("KEYREVOKED"))
            try {
                val result = scope.run { harness.manager.ensureCachedAttachment(row) }

                assertTrue("ensureCachedAttachment must fail on a revoked grant", result.isFailure)
                assertTrue(
                    "expected LocalMirrorPermissionRevokedException, was ${result.exceptionOrNull()}",
                    result.exceptionOrNull() is LocalMirrorPermissionRevokedException
                )
                assertEquals(0, server.requestCount)
                assertTrue("a revoked grant must not scan the root", tree.rootCalls.isEmpty())
                assertTrue("a revoked grant must not query key directories", tree.keyDirCalls.isEmpty())
            } finally {
                scope.close()
            }
        } finally {
            server.shutdown()
        }
    }

    @Test
    fun revokedPermissionDuringProbeReturnsUnavailableWithoutRescanning() = runTest {
        val cacheDir = tempFolder.newFolder("pdf_cache")
        val dispatcher = StandardTestDispatcher(testScheduler)
        val tree = CountingSafTreeQuery()
        val treeUri = SAF_TEST_TREE_URI
        tree.seedPdf(treeUri, "K1", filename = "Paper.pdf")
        tree.seedPdf(treeUri, "K2", filename = "Paper.pdf")
        val harness = SafMirrorTestHarness(cacheDir = cacheDir, dispatcher = dispatcher, tree = tree)
        val imageAttachment = safTestNoteImageAttachment(key = "K2")
        harness.metadata.putAttachment(imageAttachment)
        val scope = harness.openScanScope(listOf("K1", "K2"))
        try {
            assertTrue(scope.run { harness.manager.hasLocalMirrorCopyForPrefetch(mirrorPdf("K1")) })

            tree.readGrant = { false }
            val secondProbe = scope.run { harness.manager.hasLocalMirrorCopyForPrefetch(mirrorPdf("K2")) }
            assertFalse("a revoked grant must make the probe report unavailable", secondProbe)
            assertEquals(1, tree.rootCalls.size)
            assertFalse(
                "a revoked grant must not query the second key directory",
                tree.keyDirCalls.contains(treeUri to "dir-K2")
            )

            val maxBytes = NoteImageLimits().maxBytesPerImage
            val result = scope.run {
                (harness.manager as NoteImageLocalFileSource).readMirrorImage(imageAttachment, "K2", maxBytes)
            }
            assertEquals(
                NoteImageLocalSourceResult.Unavailable(
                    NoteImageLocalSource.SAF_MIRROR,
                    NoteImageLocalSourceFailure.SAF_PERMISSION_REVOKED
                ),
                result
            )
            assertEquals(1, tree.rootCalls.size)
            assertFalse(tree.keyDirCalls.contains(treeUri to "dir-K2"))
        } finally {
            scope.close()
        }
    }

    @Test
    fun cancelledOperationAndClosedScopeNeverUseTheIndex() = runTest {
        val cacheDir = tempFolder.newFolder("pdf_cache")
        val dispatcher = StandardTestDispatcher(testScheduler)
        val tree = CountingSafTreeQuery()
        val treeUri = SAF_TEST_TREE_URI
        tree.seedPdf(treeUri, "K1", filename = "Paper.pdf")
        tree.seedPdf(treeUri, "K2", filename = "Paper.pdf")
        val harness = SafMirrorTestHarness(cacheDir = cacheDir, dispatcher = dispatcher, tree = tree)
        val first = mirrorPdf("K1")
        val second = mirrorPdf("K2")
        val scope = harness.openScanScope(listOf("K1", "K2"))
        try {
            val cancelledOperation = ActiveOperation("K1", null).apply { cancel() }
            var thrown: Throwable? = null
            try {
                harness.manager.safDocumentAccess.selectDocument("K1", first, treeUri, cancelledOperation)
            } catch (error: Throwable) {
                thrown = error
            }
            assertTrue(
                "a cancelled operation must fail with DownloadCancelledException, was $thrown",
                thrown is DownloadCancelledException
            )
            assertTrue("a cancelled operation must not scan the root", tree.rootCalls.isEmpty())

            assertTrue(scope.run { harness.manager.hasLocalMirrorCopyForPrefetch(first) })
            assertEquals(2, scope.retainedKeyDirectoryCount)

            scope.close()
            scope.close()
            assertEquals(0, scope.retainedKeyDirectoryCount)

            val foundAfterClose = scope.run { harness.manager.hasLocalMirrorCopyForPrefetch(second) }
            assertTrue("a closed scope must fall back to an unscoped rescan", foundAfterClose)
            assertEquals(2, tree.rootCalls.size)
            assertTrue(tree.keyDirCalls.contains(treeUri to "dir-K2"))
        } finally {
            scope.close()
        }
    }
}
