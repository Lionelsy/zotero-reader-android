package io.github.lionelsy.zoteroreader.ui

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.ContextWrapper
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.SemanticsNodeInteraction
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.hasScrollToNodeAction
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.onRoot
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performTextInput
import androidx.compose.ui.unit.dp
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import io.github.lionelsy.zoteroreader.R
import io.github.lionelsy.zoteroreader.ZoteroOdApplication
import io.github.lionelsy.zoteroreader.data.db.AppDatabase
import io.github.lionelsy.zoteroreader.data.db.AttachmentEntity
import io.github.lionelsy.zoteroreader.data.db.ItemEntity
import io.github.lionelsy.zoteroreader.data.onedrive.OneDriveFileManager
import io.github.lionelsy.zoteroreader.data.prefs.AppSettingsSnapshot
import io.github.lionelsy.zoteroreader.domain.CacheStats
import io.github.lionelsy.zoteroreader.domain.DownloadState
import io.github.lionelsy.zoteroreader.domain.ItemSortOrder
import io.github.lionelsy.zoteroreader.domain.OneDriveAccountInfo
import io.github.lionelsy.zoteroreader.domain.SyncProgress
import io.github.lionelsy.zoteroreader.ui.list.ItemListPane
import io.github.lionelsy.zoteroreader.ui.settings.SettingsScreen
import io.github.lionelsy.zoteroreader.ui.sidebar.FirstRunGuideCopy
import io.github.lionelsy.zoteroreader.ui.theme.ZoteroStudyTheme
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import java.io.ByteArrayOutputStream
import java.io.File
import java.util.Locale

/**
 * Onboarding smoke tests, authored for a connected device/emulator.
 *
 * Scope:
 * 1. The empty first-run list pane renders the three-path guide (Zotero key / local folder /
 *    OneDrive) with its three actions.
 * 2. The settings entry is reachable: the list top-bar settings icon and the guide's
 *    "去粘贴 Key" action both land on the real [SettingsScreen], and back returns to the guide.
 * 3. A sanitized in-memory Room sample plus a real one-page test PDF stored inside
 *    `files/pdf_cache/<KEY>/` is resolved as a local file by the production
 *    [OneDriveFileManager] (mode 2 of `ensureCachedAttachment`), without any network call.
 *
 * Deliberately NOT covered here (left to a real device, see needsHuman):
 * - The SAF `OpenDocumentTree` grant flow. It needs the system picker and a persistable
 *   `content://` grant, which cannot be produced by an instrumentation test.
 * - The PDF reader surface itself (`PdfRenderer`); test 3 stops at the file-resolution boundary
 *   that the reader consumes, so it does not assert rendering or screenshots.
 */
@RunWith(AndroidJUnit4::class)
class OnboardingSmokeTest {

    @get:Rule
    val composeRule = createComposeRule()

    private val app: ZoteroOdApplication =
        ApplicationProvider.getApplicationContext<ZoteroOdApplication>()

    private fun text(resId: Int): String = app.getString(resId)

    @Test
    fun emptyFirstRunShowsThreePathGuide() {
        composeRule.setContent {
            ZoteroStudyTheme(darkTheme = false) {
                EmptyLibraryPane(onOpenSettings = {})
            }
        }

        // The guide title only exists on the first-run card, not in the plain empty-list copy.
        composeRule.onNodeWithText(text(R.string.guide_title)).assertIsDisplayed()

        // Three paths, each with its own title.
        composeRule.onNodeWithText(text(R.string.first_run_path_zotero_title))
            .performScrollTo()
            .assertIsDisplayed()
        composeRule.onNodeWithText(text(R.string.first_run_path_local_title))
            .performScrollTo()
            .assertIsDisplayed()
        composeRule.onNodeWithText(text(R.string.first_run_path_onedrive_title))
            .performScrollTo()
            .assertIsDisplayed()

        // Every path stays actionable: no "configured elsewhere" dead end.
        composeRule.onNodeWithText(text(R.string.guide_step1_action))
            .performScrollTo()
            .assertIsDisplayed()
        composeRule.onNodeWithText(text(R.string.sidebar_first_run_guide_local_action_choose))
            .performScrollTo()
            .assertIsDisplayed()
        composeRule.onNodeWithText(text(FirstRunGuideCopy.ONEDRIVE_ACTION_CONNECT))
            .performScrollTo()
            .assertIsDisplayed()
    }

    @Test
    fun settingsEntryFromListAndFromGuideOpensSettingsScreen() {
        var settingsOpen by mutableStateOf(false)
        composeRule.setContent {
            val density = LocalDensity.current
            val landscapeCutoutAndSideBar = with(density) {
                WindowInsets(
                    left = 44.dp.roundToPx(),
                    top = 120.dp.roundToPx(),
                    right = 48.dp.roundToPx(),
                    bottom = 60.dp.roundToPx()
                )
            }
            CompositionLocalProvider(
                LocalHorizontalSafeDrawingInsets provides landscapeCutoutAndSideBar
            ) {
                ZoteroStudyTheme(darkTheme = false) {
                    if (settingsOpen) {
                        SampleSettingsScreen(onBack = { settingsOpen = false })
                    } else {
                        EmptyLibraryPane(onOpenSettings = { settingsOpen = true })
                    }
                }
            }
        }

        // The labels come from the resources, so the test follows the device language like the
        // rest of this file: the app displays whichever of its two languages is configured.
        val settingsEntry = text(R.string.sidebar_list_action_settings)
        val back = text(R.string.settings_back_content_description)

        // Entry 1: the list top bar's settings icon.
        composeRule.onNodeWithContentDescription(settingsEntry).performClick()
        composeRule.onNodeWithContentDescription(back).assertIsDisplayed()
        composeRule.onAllNodesWithText(text(R.string.settings_title))[0].assertIsDisplayed()

        // With a 44dp cutout on the left and a 48dp side navigation bar on the right, the real
        // settings page keeps its header and list inside the horizontal safe area.
        val rootNode = composeRule.onRoot().fetchSemanticsNode()
        val density = rootNode.layoutInfo.density.density
        val backLeftDp = composeRule.onNodeWithContentDescription(back)
            .fetchSemanticsNode().boundsInRoot.left / density
        val listBounds = composeRule.onNode(hasScrollToNodeAction())
            .fetchSemanticsNode().boundsInRoot
        val rightInsetDp = (rootNode.boundsInRoot.right - listBounds.right) / density
        assertTrue(
            "the settings header must stay right of the left display cutout, got ${backLeftDp}dp",
            backLeftDp >= 44f - 0.5f
        )
        assertTrue(
            "the settings list must stay right of the left display cutout, got ${listBounds.left / density}dp",
            listBounds.left / density >= 44f - 0.5f
        )
        assertTrue(
            "the settings list must stay left of the right side navigation bar, got ${rightInsetDp}dp",
            rightInsetDp >= 48f - 0.5f
        )

        composeRule.onNodeWithContentDescription(back).performClick()
        composeRule.onNodeWithText(text(R.string.first_run_path_zotero_title))
            .performScrollTo()
            .assertIsDisplayed()

        // Entry 2: the guide's required path ("去粘贴 Key") routes to the real settings screen.
        composeRule.onNodeWithText(text(R.string.guide_step1_action))
            .performScrollTo()
            .performClick()
        composeRule.onNodeWithContentDescription(back).assertIsDisplayed()
    }

    @Test
    fun aRejectedKeyStaysInTheFieldAndTheMatchingClipboardCopyIsDropped() {
        val clipboard = app.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
        var validation by mutableStateOf<ZoteroKeyValidationUiState>(ZoteroKeyValidationUiState.Idle)
        val submittedKeys = mutableListOf<String>()
        composeRule.setContent {
            ZoteroStudyTheme(darkTheme = false) {
                SampleSettingsScreen(
                    onBack = {},
                    keyValidationState = validation,
                    onValidateAndSaveZoteroKey = { submitted ->
                        submittedKeys += submitted
                        validation = ZoteroKeyValidationUiState.Error("rejected by the test")
                    }
                )
            }
        }

        val key = "device-test-key"
        clipboard.setPrimaryClip(ClipData.newPlainText("test key", key))
        // The pasted-callback field and the backup passphrase fields are not composed until
        // their section/dialog opens, so this is the only password field on the default screen.
        val keyField = composeRule.onNode(
            SemanticsMatcher.keyIsDefined(SemanticsProperties.Password)
        )
        keyField.performScrollTo().performClick()
        keyField.performTextInput(key)

        val verify = composeRule.onNodeWithText(text(R.string.settings_zotero_key_verify_action))
        verify.performScrollTo().performClick()
        composeRule.waitForIdle()

        // A password field exposes only its mask, one bullet per character: the rejection must
        // leave every character of the Key where it can be corrected.
        assertEquals(
            "a rejected Key must stay in the field for correction",
            key.length,
            editableText(keyField).length
        )
        val clipboardText = clipboard.primaryClip
            ?.getItemAt(0)
            ?.coerceToText(app)
            ?.toString()
            .orEmpty()
        assertFalse("the submitted Key must be dropped from the clipboard", clipboardText == key)

        // The length alone would also pass for an altered Key, so prove the content: nothing is
        // typed after the rejection, and a retry must hand over the same Key again.
        verify.performScrollTo().performClick()
        composeRule.waitForIdle()
        assertEquals(
            "a retry must submit the Key that stayed in the field",
            listOf(key, key),
            submittedKeys
        )
    }

    @Test
    fun aSavedKeyEmptiesTheFieldEvenWhenNoValidatingFrameIsObserved() {
        var validation by mutableStateOf<ZoteroKeyValidationUiState>(ZoteroKeyValidationUiState.Idle)
        var submitted = ""
        composeRule.setContent {
            ZoteroStudyTheme(darkTheme = false) {
                SampleSettingsScreen(
                    onBack = {},
                    keyValidationState = validation,
                    onValidateAndSaveZoteroKey = { key ->
                        submitted = key
                        // The ViewModel writes Validating first, but a fast result may reach the
                        // screen only as Success. The field must clear without that frame.
                        validation = verifiedKeyState()
                    }
                )
            }
        }

        val key = "device-test-key"
        // The pasted-callback field and the backup passphrase fields are not composed until
        // their section/dialog opens, so this is the only password field on the default screen.
        val keyField = composeRule.onNode(
            SemanticsMatcher.keyIsDefined(SemanticsProperties.Password)
        )
        keyField.performScrollTo().performClick()
        keyField.performTextInput(key)

        composeRule.onNodeWithText(text(R.string.settings_zotero_key_verify_action))
            .performScrollTo()
            .performClick()
        composeRule.waitForIdle()

        assertEquals("the submitted Key must reach the ViewModel", key, submitted)
        assertEquals("a saved Key must empty the field", "", editableText(keyField))
    }

    @Test
    fun sanitizedRoomSampleAndTestPdfResolveAsLocalFile() {
        val sandbox = File(app.cacheDir, "onboarding-smoke-${System.currentTimeMillis()}")
        val filesRoot = File(sandbox, "files")
        val keyDir = File(filesRoot, "pdf_cache/$ATTACHMENT_KEY")
        keyDir.mkdirs()
        assertTrue("测试缓存目录应已创建：$keyDir", keyDir.isDirectory)

        // A real (structurally valid) one-page PDF, written where the production resolver looks.
        val pdf = File(keyDir, ATTACHMENT_FILENAME)
        pdf.writeBytes(minimalTestPdf())

        val db = AppDatabase.createInMemory(app)
        try {
            // Scoped context: OneDriveFileManager derives pdf_cache from filesDir, so the fixture
            // never touches the installed app's real cache directory.
            val manager = OneDriveFileManager(
                context = ScopedFilesContext(app, filesRoot),
                database = db,
                prefs = app.prefs,
                authService = app.oneDriveAuth,
                strings = app.strings
            )
            // Sanitized sample: invented key, author, title and dates; no real library data.
            val item = ItemEntity(
                key = ITEM_KEY,
                itemType = "journalArticle",
                title = "脱敏样例：本地 PDF 冒烟文献",
                creatorsSummary = "样例作者",
                date = "2026",
                year = "2026",
                dateAdded = "2026-01-01 00:00:00",
                dateModified = "2026-01-01 00:00:00"
            )
            val attachment = AttachmentEntity(
                key = ATTACHMENT_KEY,
                parentItemKey = ITEM_KEY,
                title = "样例 PDF",
                filename = ATTACHMENT_FILENAME,
                contentType = "application/pdf",
                linkMode = "imported_file",
                localCachePath = pdf.absolutePath
            )
            assertTrue("样例附件必须被识别为 PDF", attachment.isPdf())

            runBlocking {
                db.libraryDao().upsertItems(listOf(item))
                db.libraryDao().upsertAttachments(listOf(attachment))
                assertEquals(
                    pdf.absolutePath,
                    db.libraryDao().getAttachmentByKey(ATTACHMENT_KEY)?.localCachePath
                )

                // Mode 2 of ensureCachedAttachment: existing validated app-private cache copy.
                // No token/network involved; if this ever reached mode 3 it would fail here.
                val resolved = manager.ensureCachedAttachment(attachment)
                assertTrue("本地测试 PDF 应能被解析，实际：$resolved", resolved.isSuccess)
                val file = resolved.getOrThrow()
                assertEquals(pdf.canonicalPath, file.canonicalPath)
                assertTrue("解析出的文件必须是可读 PDF", file.isFile && file.canRead() && file.length() > 0L)
                assertEquals(
                    "%PDF-",
                    String(file.readBytes().copyOfRange(0, 5), Charsets.US_ASCII)
                )

                val stored = db.libraryDao().getAttachmentByKey(ATTACHMENT_KEY)
                assertEquals(file.absolutePath, stored?.localCachePath)
                assertTrue(
                    "打开后应记录 lastOpenedAt，实际：${stored?.lastOpenedAt}",
                    (stored?.lastOpenedAt ?: 0L) > 0L
                )
                assertTrue(
                    "解析成功后应发布 Cached 下载状态",
                    manager.downloadStates.value[ATTACHMENT_KEY] is DownloadState.Cached
                )
            }
        } finally {
            db.close()
            sandbox.deleteRecursively()
        }
    }

    private companion object {
        // 8-char-style Zotero attachment key, invented for the fixture.
        const val ITEM_KEY = "SMPLITEM"
        const val ATTACHMENT_KEY = "SMPLPDF1"
        const val ATTACHMENT_FILENAME = "sample-paper.pdf"
    }
}

/**
 * Immutable point-in-time files directory for [OneDriveFileManager], so the local-file test writes
 * its fixture under a disposable sandbox instead of `filesDir/pdf_cache` of the installed app.
 */
private class ScopedFilesContext(
    base: Context,
    private val scopedFilesDir: File
) : ContextWrapper(base) {
    override fun getFilesDir(): File = scopedFilesDir

    // OneDriveFileManager reads `context.applicationContext ?: context`; keep the scope.
    override fun getApplicationContext(): Context = this
}

/**
 * The real list pane in its empty, never-synced, All-Items state. `hasZoteroConfigured = false`
 * and `syncState = null` with `syncStateLoaded = true` are exactly the "空态首启" inputs, so the
 * production `UiCopy.shouldShowFirstRunGuide` gate decides what is rendered here.
 */
@Composable
private fun EmptyLibraryPane(onOpenSettings: () -> Unit) {
    ItemListPane(
        activeFilter = NavigationFilter.AllItems,
        searchQuery = "",
        sortOrder = ItemSortOrder.DATE_ADDED_DESC,
        items = emptyList(),
        notes = emptyList(),
        selectedItemKey = null,
        manualTagsByItem = emptyMap(),
        noteCountsByItem = emptyMap(),
        syncProgress = SyncProgress(),
        prefetchState = null,
        hasZoteroConfigured = false,
        // Expanded-with-sidebar configuration: keeps the settings icon inline instead of folding
        // it into the compact "排序与设置" overflow (that fold needs maxWidth < 360dp AND a
        // drawer/expand button, so it cannot hide the entry on a normal-width device).
        showDrawerMenuButton = false,
        showExpandSidebarButton = false,
        showSelectionIndicator = false,
        onOpenDrawerOrSidebar = {},
        onSearchQueryChange = {},
        onSortOrderChange = {},
        onSyncClick = {},
        onRetrySync = {},
        onCancelSync = {},
        onAbandonSync = null,
        onOpenSettings = onOpenSettings,
        onClearFilterToAll = {},
        onSearchWholeLibrary = {},
        onItemClick = {},
        onNoteClick = {},
        onCancelPrefetch = {},
        // Explicit first-run inputs: one loaded, empty, never-synced All-Items projection.
        contentLoaded = true,
        syncState = null,
        syncStateLoaded = true,
        isOneDriveReady = false,
        onOpenSettingsForZoteroKey = onOpenSettings,
        onOpenSettingsForOneDrive = onOpenSettings
    )
}

/** The real settings surface with inert callbacks and a sanitized, unconfigured snapshot. */
@Composable
private fun SampleSettingsScreen(
    onBack: () -> Unit,
    keyValidationState: ZoteroKeyValidationUiState = ZoteroKeyValidationUiState.Idle,
    onValidateAndSaveZoteroKey: (String) -> Unit = {}
) {
    SettingsScreen(
        settings = AppSettingsSnapshot(
            zoteroUserId = "1000000",
            zoteroUsername = "sample-user",
            hasZoteroApiKey = false,
            maskedZoteroApiKey = "",
            zoteroReadOnlyVerified = false,
            oneDriveClientId = null,
            oneDriveBasePath = "ZoteroOneDrive",
            localStorageMirrorPath = "",
            oneDriveAccountEmail = null,
            oneDriveAccountDisplayName = null,
            hasOneDriveToken = false,
            cacheLimitBytes = 512L * 1024L * 1024L,
            showAutoTags = false,
            pdfNightInvert = false,
            isSecureStorageAvailable = true,
            secureStorageError = null
        ),
        syncProgress = SyncProgress(),
        syncState = null,
        oneDriveAccount = OneDriveAccountInfo(),
        cacheStats = CacheStats(),
        keyValidationState = keyValidationState,
        onBack = onBack,
        onValidateAndSaveZoteroKey = onValidateAndSaveZoteroKey,
        onSyncIncremental = {},
        onSyncFull = {},
        onSaveOneDriveConfig = { _, _, _ -> },
        onSignInOneDrive = {},
        onSignOutOneDrive = {},
        onToggleShowAutoTags = {},
        onTogglePdfNightInvert = {},
        onUpdateCacheLimit = {},
        onClearAllPdfCache = {},
        onClearAllCredentials = {},
        onCopyFeedback = {}
    )
}

/**
 * The text a text field shows, as semantics report it. A password transform applies before that,
 * so this is the mask for a password field: its length is all that can be checked there.
 */
private fun editableText(node: SemanticsNodeInteraction): String =
    node.fetchSemanticsNode().config[SemanticsProperties.EditableText].text

private fun verifiedKeyState(): ZoteroKeyValidationUiState.Success =
    ZoteroKeyValidationUiState.Success(
        userId = "1000000",
        username = "sample-user",
        canReadLibrary = true,
        canReadNotes = true,
        hasWriteAccess = false,
        readOnlyVerified = true
    )

/**
 * Builds a minimal but structurally valid one-page PDF 1.4:
 * catalog -> page tree -> page (200x200, Helvetica) -> content stream, with a correct xref table.
 * Kept dependency-free on purpose; the app has no PDF-writing library.
 */
private fun minimalTestPdf(): ByteArray {
    val content = "BT /F1 12 Tf 20 100 Td (Onboarding smoke test PDF) Tj ET"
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
        out.write(String.format(Locale.US, "%010d 00000 n \n", offset).toByteArray(Charsets.US_ASCII))
    }
    // Keep the trailer concatenation in its own String: appending a ByteArray to a String would
    // silently produce a String (String.plus(Any?)), which ByteArrayOutputStream.write rejects.
    val trailer = "trailer\n<< /Size ${objects.size + 1} /Root 1 0 R >>\n" +
        "startxref\n$xrefOffset\n%%EOF\n"
    out.write(trailer.toByteArray(Charsets.US_ASCII))
    return out.toByteArray()
}
