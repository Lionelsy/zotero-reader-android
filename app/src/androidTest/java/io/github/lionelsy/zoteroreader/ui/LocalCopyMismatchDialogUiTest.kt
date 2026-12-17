package io.github.lionelsy.zoteroreader.ui

import android.content.Context
import android.content.ContextWrapper
import android.content.Intent
import android.net.Uri
import androidx.compose.material3.windowsizeclass.WindowWidthSizeClass
import androidx.compose.ui.test.assertHeightIsAtLeast
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.unit.dp
import androidx.lifecycle.viewModelScope
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import io.github.lionelsy.zoteroreader.R
import io.github.lionelsy.zoteroreader.ResourceAppStrings
import io.github.lionelsy.zoteroreader.ZoteroOdApplication
import io.github.lionelsy.zoteroreader.data.db.AppDatabase
import io.github.lionelsy.zoteroreader.data.db.AttachmentEntity
import io.github.lionelsy.zoteroreader.data.db.ItemEntity
import io.github.lionelsy.zoteroreader.data.onedrive.ActiveOperation
import io.github.lionelsy.zoteroreader.data.onedrive.OneDriveFileManager
import io.github.lionelsy.zoteroreader.data.onedrive.PdfCacheManager
import io.github.lionelsy.zoteroreader.data.onedrive.SafMirrorDocument
import io.github.lionelsy.zoteroreader.data.onedrive.SafMirrorDocumentAccess
import io.github.lionelsy.zoteroreader.data.prefs.AppPreferences
import io.github.lionelsy.zoteroreader.data.prefs.InMemoryGeneralPrefsStore
import io.github.lionelsy.zoteroreader.domain.AppDependencies
import io.github.lionelsy.zoteroreader.domain.OneDriveAccountInfo
import io.github.lionelsy.zoteroreader.domain.OneDriveAuthService
import io.github.lionelsy.zoteroreader.domain.OAuthCallbackRejection
import io.github.lionelsy.zoteroreader.ui.theme.ZoteroStudyTheme
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.filterNotNull
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import okhttp3.Dns
import okhttp3.OkHttpClient
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.InputStream
import java.net.InetAddress
import java.net.UnknownHostException
import java.util.Locale

/**
 * Drives the real copy-mismatch dialog hosted by [MainScreen] through a real [MainViewModel],
 * a real [OneDriveFileManager] with a fake SAF document source, and an in-memory database.
 *
 * The local folder holds a valid PDF whose bytes differ from Zotero's recorded MD5. The dialog
 * must lead with the explanation, offer all three 48dp actions when OneDrive is configured, let
 * Cancel clear the prompt, let "Open anyway" stage the local bytes outside `files/pdf_cache/`
 * and publish the reader session, and let "Redownload from OneDrive" report its network failure
 * through the snackbar path with the reload-failure prefix.
 */
@RunWith(AndroidJUnit4::class)
class LocalCopyMismatchDialogUiTest {

    @get:Rule
    val composeRule = createComposeRule()

    private val app: ZoteroOdApplication =
        ApplicationProvider.getApplicationContext<ZoteroOdApplication>()

    private class ScopedContext(
        base: Context,
        private val scopedFilesDir: File,
        private val scopedCacheDir: File
    ) : ContextWrapper(base) {
        override fun getFilesDir(): File = scopedFilesDir
        override fun getCacheDir(): File = scopedCacheDir
        override fun getApplicationContext(): Context = this
    }

    private class SignedInAuthService : OneDriveAuthService {
        private val state = MutableStateFlow(
            OneDriveAccountInfo(
                isSignedIn = true,
                displayName = "Test Researcher",
                email = "researcher@example.com",
                expiresAtMillis = Long.MAX_VALUE
            )
        )
        override val accountState: StateFlow<OneDriveAccountInfo> = state

        override fun buildAuthorizeIntent(clientId: String): Result<Intent> =
            Result.failure(UnsupportedOperationException("not used in test"))

        override fun hasActiveOAuthSession(): Boolean = false

        override suspend fun handleAuthCallback(redirectUri: Uri): Result<OneDriveAccountInfo> =
            Result.failure(UnsupportedOperationException("not used in test"))

        override suspend fun getValidAccessToken(): Result<String> = Result.success("test-access-token")

        override suspend fun forceRefreshAccessToken(): Result<String> = getValidAccessToken()

        override suspend fun signOut() {
            state.value = OneDriveAccountInfo(isSignedIn = false)
        }

        override suspend fun <T> adoptRestoredSession(restore: () -> T): T = restore()

        override suspend fun handlePastedCallbackUrl(raw: String): Result<OneDriveAccountInfo> =
            Result.failure(UnsupportedOperationException("not used in test"))

        override fun oauthCallbackRejection(redirectUri: Uri): OAuthCallbackRejection? = null

        override fun cancelPendingOAuthSession() = Unit
    }

    private class Dependencies(
        private val app: ZoteroOdApplication,
        override val database: AppDatabase,
        override val prefs: AppPreferences,
        override val strings: ResourceAppStrings,
        override val oneDriveAuth: OneDriveAuthService,
        override val oneDriveFiles: OneDriveFileManager,
        override val pdfCache: PdfCacheManager
    ) : AppDependencies by app

    private fun contentPdf(label: String): ByteArray {
        val content = "BT /F1 12 Tf 20 100 Td ($label) Tj ET"
        val objects = listOf(
            "<< /Type /Catalog /Pages 2 0 R >>",
            "<< /Type /Pages /Kids [3 0 R] /Count 1 >>",
            "<< /Type /Page /Parent 2 0 R /MediaBox [0 0 200 200] " +
                "/Resources << /Font << /F1 5 0 R >> >> /Contents 4 0 R >>",
            "<< /Length ${content.length} >>\nstream\n$content\nendstream",
            "<< /Type /Font /Subtype /Type1 /BaseFont /Helvetica >>"
        )
        val out = ByteArrayOutputStream()
        out.write("%PDF-1.4\n".toByteArray(Charsets.US_ASCII))
        val offsets = IntArray(objects.size)
        objects.forEachIndexed { index, body ->
            offsets[index] = out.size()
            out.write("${index + 1} 0 obj\n$body\nendobj\n".toByteArray(Charsets.US_ASCII))
        }
        val xrefOffset = out.size()
        out.write("xref\n0 ${objects.size + 1}\n".toByteArray(Charsets.US_ASCII))
        out.write("0000000000 65535 f \n".toByteArray(Charsets.US_ASCII))
        offsets.forEach { offset ->
            out.write(
                String.format(Locale.US, "%010d 00000 n \n", offset).toByteArray(Charsets.US_ASCII)
            )
        }
        val trailer = "trailer\n<< /Size ${objects.size + 1} /Root 1 0 R >>\n" +
            "startxref\n$xrefOffset\n%%EOF\n"
        out.write(trailer.toByteArray(Charsets.US_ASCII))
        return out.toByteArray()
    }

    private fun text(resId: Int, vararg args: Any): String = app.getString(resId, *args)

    @Test
    fun theMismatchDialogExplainsBothChoicesAndKeepsUnverifiedCopiesOutOfCache() {
        val sandbox = File(app.cacheDir, "mismatch-dialog-${System.currentTimeMillis()}")
        val filesRoot = File(sandbox, "files")
        val cacheRoot = File(sandbox, "cache")
        filesRoot.mkdirs()
        cacheRoot.mkdirs()
        val db = AppDatabase.createInMemory(app)
        val strings = ResourceAppStrings(app.resources)
        val prefs = AppPreferences.createForTesting(
            generalStore = InMemoryGeneralPrefsStore(),
            strings = strings
        ).apply {
            localStorageMirrorPath = "content://test/tree/root"
            oneDriveBasePath = "Zotero/storage"
        }
        val expectedBytes = contentPdf("Expected Zotero copy")
        val wrongBytes = contentPdf("A different local copy")
        val reference = File(sandbox, "md5-reference.pdf").apply { writeBytes(expectedBytes) }
        val expectedMd5 = OneDriveFileManager.computeFileMd5Hex(reference)
        val auth = SignedInAuthService()
        val scoped = ScopedContext(app, filesRoot, cacheRoot)
        val manager = OneDriveFileManager(
            context = scoped,
            database = db,
            prefs = prefs,
            authService = auth,
            okHttpClient = OkHttpClient.Builder()
                .dns(
                    object : Dns {
                        override fun lookup(hostname: String): List<InetAddress> =
                            throw UnknownHostException(hostname)
                    }
                )
                .build(),
            graphBaseUrl = "https://graph.invalid/v1.0/",
            strings = strings
        )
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
        val pdfCache = PdfCacheManager(
            context = scoped,
            database = db,
            prefs = prefs,
            fileService = manager,
            strings = strings
        )
        val deps = Dependencies(
            app = app,
            database = db,
            prefs = prefs,
            strings = strings,
            oneDriveAuth = auth,
            oneDriveFiles = manager,
            pdfCache = pdfCache
        )
        val itemKey = "MISMATCH_ITEM"
        val attachmentKey = "MISMATCH_ATT"
        val item = ItemEntity(
            key = itemKey,
            itemType = "journalArticle",
            title = "Attention is all you need"
        )
        val attachment = AttachmentEntity(
            key = attachmentKey,
            parentItemKey = itemKey,
            title = "Paper",
            filename = "Paper.pdf",
            contentType = "application/pdf",
            md5 = expectedMd5
        )
        runBlocking {
            db.libraryDao().upsertItems(listOf(item))
            db.libraryDao().upsertAttachments(listOf(attachment))
        }
        val viewModel = MainViewModel(deps, app)
        val cacheRootDir = File(filesRoot, "pdf_cache")
        val unverifiedDir = OneDriveFileManager.defaultUnverifiedCopyDir(cacheRoot)
        try {
            composeRule.setContent {
                ZoteroStudyTheme(darkTheme = false) {
                    MainScreen(
                        viewModel = viewModel,
                        windowWidthSizeClass = WindowWidthSizeClass.Compact
                    )
                }
            }
            composeRule.waitForIdle()

            fun openMismatchingPdf() {
                composeRule.runOnIdle {
                    viewModel.selectItem(itemKey)
                    viewModel.openAttachmentInReader(item, attachment, listOf(attachment))
                }
                composeRule.waitUntil(10_000) {
                    viewModel.localCopyMismatchPrompt.value != null
                }
                composeRule.waitForIdle()
            }

            // First open: the dialog explains the mismatch and offers every configured action.
            openMismatchingPdf()
            val title = text(R.string.viewmodel_local_copy_mismatch_title)
            val body = text(R.string.viewmodel_local_copy_mismatch_body)
            val cancelLabel = text(R.string.viewmodel_local_copy_mismatch_cancel)
            val redownloadLabel = text(R.string.viewmodel_local_copy_mismatch_redownload)
            val openAnywayLabel = text(R.string.viewmodel_local_copy_mismatch_open_anyway)

            composeRule.onNodeWithText(title).assertIsDisplayed()
            composeRule.onNodeWithText(body).assertIsDisplayed()
            composeRule
                .onNodeWithText(cancelLabel)
                .assertIsDisplayed()
                .assertHeightIsAtLeast(48.dp)
            composeRule
                .onNodeWithText(redownloadLabel)
                .assertIsDisplayed()
                .assertHeightIsAtLeast(48.dp)
            composeRule
                .onNodeWithText(openAnywayLabel)
                .assertIsDisplayed()
                .assertHeightIsAtLeast(48.dp)

            // Cancel clears the prompt and closes the dialog without opening anything.
            composeRule.onNodeWithText(cancelLabel).performClick()
            composeRule.waitUntil(5_000) { viewModel.localCopyMismatchPrompt.value == null }
            composeRule.waitForIdle()
            composeRule.onNodeWithText(title).assertDoesNotExist()
            assertNull("cancelling must leave no reader session", viewModel.openPdfState.value)

            // "Open anyway" stages the local bytes outside files/pdf_cache and opens them.
            openMismatchingPdf()
            composeRule.onNodeWithText(openAnywayLabel).performClick()
            composeRule.waitUntil(10_000) { viewModel.openPdfState.value != null }
            val session = viewModel.openPdfState.value?.session
            assertNotNull("still-open must publish a reader session", session)
            val staged = File(session!!.filePath)
            assertTrue("the staged copy must exist", staged.isFile && staged.canRead())
            assertTrue(
                "still-open must stage under cacheDir/unverified_local_copies, got ${staged.canonicalPath}",
                staged.canonicalPath.startsWith(unverifiedDir.canonicalPath)
            )
            assertFalse(
                "still-open must never stage into files/pdf_cache",
                staged.canonicalPath.startsWith(cacheRootDir.canonicalPath)
            )
            val storedAttachment = runBlocking {
                db.libraryDao().getAttachmentByKey(attachmentKey)
            }
            assertNull(
                "still-open must not write a cache pointer into the attachment row",
                storedAttachment?.localCachePath
            )
            assertTrue(
                "still-open must not leave cached files in files/pdf_cache",
                cacheRootDir.walkTopDown().none { it.isFile && !it.name.endsWith(".part") }
            )

            composeRule.runOnIdle { viewModel.closePdfReader() }
            composeRule.waitUntil(5_000) { viewModel.openPdfState.value == null }
            composeRule.waitForIdle()

            // "Redownload from OneDrive" with no network reports the reload failure with prefix.
            openMismatchingPdf()
            composeRule.onNodeWithText(redownloadLabel).performClick()
            composeRule.waitUntil(5_000) { viewModel.localCopyMismatchPrompt.value == null }
            val expectedSnackbar = text(
                R.string.viewmodel_attachment_failure_with_prefix,
                text(R.string.viewmodel_attachment_reload_failed, "OneDrive"),
                text(R.string.data_onedrive_file_network_failed)
            )
            val queued = runBlocking {
                withTimeout(15_000) {
                    viewModel.currentSnackbar.filterNotNull().first {
                        it.snackbar.message == expectedSnackbar
                    }
                }
            }
            assertEquals(expectedSnackbar, queued.snackbar.message)
            assertNull("a failed redownload must not open a reader session", viewModel.openPdfState.value)
            composeRule.waitForIdle()
            composeRule.onNodeWithText(title).assertDoesNotExist()
        } finally {
            viewModel.viewModelScope.cancel()
            db.close()
            sandbox.deleteRecursively()
        }
    }
}
