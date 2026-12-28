package io.github.lionelsy.zoteroreader.ui

import android.app.Activity
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.view.inputmethod.InputMethodManager
import androidx.activity.compose.LocalActivityResultRegistryOwner
import androidx.activity.result.ActivityResultRegistry
import androidx.activity.result.ActivityResultRegistryOwner
import androidx.activity.result.contract.ActivityResultContract
import androidx.compose.material3.windowsizeclass.WindowWidthSizeClass
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.hasAnyAncestor
import androidx.compose.ui.test.hasClickAction
import androidx.compose.ui.test.hasScrollToNodeAction
import androidx.compose.ui.test.hasSetTextAction
import androidx.compose.ui.platform.ViewRootForTest
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.isDialog
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onRoot
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performScrollToNode
import androidx.compose.ui.test.performTextReplacement
import androidx.core.app.ActivityOptionsCompat
import androidx.core.content.FileProvider
import androidx.lifecycle.viewModelScope
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import io.github.lionelsy.zoteroreader.R
import io.github.lionelsy.zoteroreader.ResourceAppStrings
import io.github.lionelsy.zoteroreader.ZoteroOdApplication
import io.github.lionelsy.zoteroreader.data.backup.ConfigBackupManager
import io.github.lionelsy.zoteroreader.data.db.AppDatabase
import io.github.lionelsy.zoteroreader.data.db.AttachmentEntity
import io.github.lionelsy.zoteroreader.data.prefs.AppPreferences
import io.github.lionelsy.zoteroreader.data.prefs.InMemorySecretStore
import io.github.lionelsy.zoteroreader.data.prefs.SecretStore
import io.github.lionelsy.zoteroreader.domain.AppDependencies
import io.github.lionelsy.zoteroreader.domain.AppStrings
import io.github.lionelsy.zoteroreader.domain.CacheStats
import io.github.lionelsy.zoteroreader.domain.DownloadState
import io.github.lionelsy.zoteroreader.domain.OneDriveFileService
import io.github.lionelsy.zoteroreader.domain.PdfCacheService
import io.github.lionelsy.zoteroreader.ui.theme.ZoteroStudyTheme
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File
import java.io.IOException
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

/**
 * Drives the real [MainScreen] and [MainViewModel] to verify the configuration-backup lifecycle
 * wiring the screen cannot own itself:
 *
 * - a backup export started from the Settings card runs through
 *   `onRunConfigBackupAction = viewModel::launchConfigBackupAction`, which marks
 *   [MainViewModel.configBackupBusy] while the suspended export is still writing; a composition
 *   fallback would leave the ViewModel busy flag false;
 * - while that export is busy, the Settings card receives `configBackupBusy` through MainScreen
 *   and its export/import actions are disabled, so a rebuild (language, dark mode, font size)
 *   cannot offer a second overlapping action.
 */
@RunWith(AndroidJUnit4::class)
class MainScreenConfigBackupScopeInstrumentedTest {

    @get:Rule
    val composeRule = createComposeRule()

    private val app: ZoteroOdApplication =
        ApplicationProvider.getApplicationContext<ZoteroOdApplication>()

    /** Wraps the in-memory secret store so a suspended credential read holds the export open. */
    private class GatedSecretStore(private val appStrings: AppStrings) : SecretStore {
        private val delegate = InMemorySecretStore(appStrings)

        @Volatile
        var gate: CountDownLatch? = null

        override val strings: AppStrings get() = delegate.strings
        // Model a healthy persistent store so H2-02's export completeness gate allows the
        // gated export to finish once [gate] is released.
        override val isHardwareBackedPersistent: Boolean = true

        override fun getString(key: String): String? {
            gate?.await(10, TimeUnit.SECONDS)
            return delegate.getString(key)
        }

        override fun putString(key: String, value: String?) = delegate.putString(key, value)

        override fun getLong(key: String, defaultValue: Long): Long =
            delegate.getLong(key, defaultValue)

        override fun putLong(key: String, value: Long) = delegate.putLong(key, value)

        override fun removeKeys(vararg keys: String) = delegate.removeKeys(*keys)

        override fun clearAll() = delegate.clearAll()
    }

    private class FakeActivityResultRegistry : ActivityResultRegistry() {
        @Volatile
        var launched: Pair<Int, ActivityResultContract<*, *>>? = null

        override fun <I : Any?, O : Any?> onLaunch(
            requestCode: Int,
            contract: ActivityResultContract<I, O>,
            input: I,
            options: ActivityOptionsCompat?
        ) {
            launched = requestCode to contract
        }

        fun deliverDocument(uri: Uri?) {
            val pending = launched
                ?: error("no system document picker was launched")
            launched = null
            if (uri == null) {
                dispatchResult(pending.first, Activity.RESULT_CANCELED, null)
            } else {
                dispatchResult(pending.first, Activity.RESULT_OK, Intent().setData(uri))
            }
        }
    }

    private class EmptyPdfCache : PdfCacheService {
        override suspend fun getCacheStats(): CacheStats = CacheStats()
        override suspend fun evictIfNeeded(): Int = 0
        override suspend fun removeAttachmentCache(attachmentKey: String): Boolean = false
        override suspend fun clearAllCache(): Int = 0
        override suspend fun prefetchCollection(
            collectionKey: String,
            includeSubcollections: Boolean,
            onProgress: (completed: Int, total: Int) -> Unit
        ): Result<Int> = Result.success(0)
    }

    private class EmptyFileService : OneDriveFileService {
        override val downloadStates: StateFlow<Map<String, DownloadState>> =
            MutableStateFlow(emptyMap())

        override suspend fun ensureCachedAttachment(attachment: AttachmentEntity): Result<File> =
            Result.failure(IOException("no attachment is opened in this test"))

        override suspend fun redownloadAttachment(attachment: AttachmentEntity): Result<File> =
            ensureCachedAttachment(attachment)

        override fun cancelDownload(attachmentKey: String) = Unit
    }

    private class Dependencies(
        private val app: ZoteroOdApplication,
        override val database: AppDatabase,
        override val prefs: AppPreferences,
        override val strings: ResourceAppStrings,
        override val oneDriveFiles: OneDriveFileService,
        override val pdfCache: PdfCacheService
    ) : AppDependencies by app

    /** Hide the dialog IME so it cannot shrink the next density-compressed test host. */
    private fun hideSoftKeyboard() {
        val dialogRoot = runCatching {
            composeRule.onAllNodes(isDialog()).fetchSemanticsNodes().firstOrNull()?.root
        }.getOrNull()
        val view = (dialogRoot as? ViewRootForTest)?.view
            ?: (runCatching {
                composeRule.onRoot().fetchSemanticsNode().root as? ViewRootForTest
            }.getOrNull())?.view
            ?: return
        val imm = view.context.getSystemService(Context.INPUT_METHOD_SERVICE)
            as InputMethodManager
        composeRule.runOnIdle { imm.hideSoftInputFromWindow(view.windowToken, 0) }
        composeRule.waitForIdle()
    }

    private fun dialogNode(matcher: SemanticsMatcher): SemanticsMatcher =
        matcher and hasAnyAncestor(isDialog())

    @Test
    fun mainScreenRunsTheBackupExportInTheViewModelScopeAndGatesTheCardWhileBusy() {
        val strings = ResourceAppStrings(app.resources)
        val gatedStore = GatedSecretStore(strings)
        val prefs = AppPreferences.createForTesting(secretStore = gatedStore, strings = strings)
        val db = AppDatabase.createInMemory(app)
        val cacheDir = File(app.filesDir, "pdf_cache").apply { mkdirs() }
        val exportFile = File(cacheDir, "main-backup-scope-${System.nanoTime()}.zoterood")
            .apply { createNewFile() }
        val exportUri = FileProvider.getUriForFile(
            app,
            "${app.packageName}.fileprovider",
            exportFile
        )
        val registry = FakeActivityResultRegistry()
        val registryOwner = object : ActivityResultRegistryOwner {
            override val activityResultRegistry: ActivityResultRegistry = registry
        }
        val viewModel = MainViewModel(
            Dependencies(
                app = app,
                database = db,
                prefs = prefs,
                strings = strings,
                oneDriveFiles = EmptyFileService(),
                pdfCache = EmptyPdfCache()
            ),
            app
        )
        val release = CountDownLatch(1)
        try {
            composeRule.setContent {
                CompositionLocalProvider(LocalActivityResultRegistryOwner provides registryOwner) {
                    ZoteroStudyTheme(darkTheme = false) {
                        MainScreen(
                            viewModel = viewModel,
                            windowWidthSizeClass = WindowWidthSizeClass.Compact
                        )
                    }
                }
            }
            composeRule.waitForIdle()
            composeRule.runOnIdle { viewModel.openSettings() }
            val settingsPaneTitle = app.getString(R.string.viewmodel_pane_title_settings)
            val boundaryMatcher = SemanticsMatcher.expectValue(
                SemanticsProperties.PaneTitle,
                settingsPaneTitle
            )
            composeRule.waitUntil(10_000L) {
                composeRule.onAllNodes(boundaryMatcher).fetchSemanticsNodes().isNotEmpty()
            }
            composeRule.waitForIdle()

            val exportLabel = app.getString(R.string.settings_backup_export_action)
            val exportText = hasText(exportLabel)
            val exportButton = exportText and hasClickAction()
            composeRule.onNode(hasScrollToNodeAction()).performScrollToNode(exportButton)
            composeRule.waitForIdle()
            composeRule.onNode(exportButton).performClick()
            composeRule.waitForIdle()

            val pass = "Correct-Horse-Battery-9!"
            val passphraseField = dialogNode(
                hasSetTextAction() and hasText(
                    app.getString(
                        R.string.settings_backup_passphrase_label,
                        ConfigBackupManager.EXPORT_MIN_PASSPHRASE_LENGTH
                    )
                )
            )
            composeRule.onNode(passphraseField).performScrollTo().performTextReplacement(pass)
            val confirmField = dialogNode(
                hasSetTextAction() and hasText(
                    app.getString(R.string.settings_backup_passphrase_confirm_label)
                )
            )
            composeRule.onNode(confirmField).performScrollTo().performTextReplacement(pass)
            composeRule.waitForIdle()
            val chooseLocation = dialogNode(
                hasText(app.getString(R.string.settings_backup_choose_location)) and hasClickAction()
            )
            composeRule.onNode(chooseLocation).performClick()
            composeRule.waitForIdle()
            composeRule.waitUntil(5_000L) { registry.launched != null }

            // Hold the export at its first credential read, then return the picked document.
            gatedStore.gate = release
            composeRule.runOnIdle { registry.deliverDocument(exportUri) }
            composeRule.waitUntil(5_000L) { viewModel.configBackupBusy.value }
            composeRule.waitForIdle()
            val disabledExportButton = exportText and
                SemanticsMatcher.keyIsDefined(SemanticsProperties.Disabled)
            composeRule.waitUntil(5_000L) {
                composeRule.onAllNodes(disabledExportButton)
                    .fetchSemanticsNodes().isNotEmpty()
            }
            composeRule.onNode(disabledExportButton).assertIsNotEnabled()

            release.countDown()
            composeRule.waitUntil(20_000L) { !viewModel.configBackupBusy.value }
            composeRule.waitForIdle()
            assertTrue(
                "the export started through the ViewModel scope must write the picked file",
                exportFile.length() > 0L
            )
        } finally {
            runCatching { hideSoftKeyboard() }
            release.countDown()
            viewModel.viewModelScope.cancel()
            db.close()
            exportFile.delete()
        }
    }
}
