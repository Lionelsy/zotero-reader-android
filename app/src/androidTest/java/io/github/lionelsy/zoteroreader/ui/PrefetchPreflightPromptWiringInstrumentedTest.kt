package io.github.lionelsy.zoteroreader.ui

import androidx.lifecycle.viewModelScope
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import io.github.lionelsy.zoteroreader.R
import io.github.lionelsy.zoteroreader.ZoteroOdApplication
import io.github.lionelsy.zoteroreader.data.onedrive.PrefetchPlan
import io.github.lionelsy.zoteroreader.data.onedrive.PrefetchPreflightService
import io.github.lionelsy.zoteroreader.data.onedrive.PrefetchReport
import io.github.lionelsy.zoteroreader.data.onedrive.PrefetchReportService
import io.github.lionelsy.zoteroreader.domain.AppDependencies
import io.github.lionelsy.zoteroreader.domain.OneDriveAccountInfo
import io.github.lionelsy.zoteroreader.domain.OneDriveAuthService
import io.github.lionelsy.zoteroreader.domain.PdfCacheService
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.filterNotNull
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import java.util.concurrent.CopyOnWriteArrayList

/**
 * Wires the over-limit prefetch prompt through a real [MainViewModel]: the preflight plans an
 * over-limit batch, the user is prompted before anything downloads, and only tapping the continue
 * action starts the prefetch, carrying the plan's remaining cache budget.
 */
@RunWith(AndroidJUnit4::class)
class PrefetchPreflightPromptWiringInstrumentedTest {

    private val app: ZoteroOdApplication =
        ApplicationProvider.getApplicationContext<ZoteroOdApplication>()

    private class SignedInAuthService(delegate: OneDriveAuthService) : OneDriveAuthService by delegate {
        override val accountState: StateFlow<OneDriveAccountInfo> = MutableStateFlow(
            OneDriveAccountInfo(
                isSignedIn = true,
                displayName = "Test Researcher",
                email = "researcher@example.com",
                expiresAtMillis = Long.MAX_VALUE
            )
        )
    }

    private class RecordingPrefetchCache(delegate: PdfCacheService) :
        PdfCacheService by delegate, PrefetchPreflightService, PrefetchReportService {

        val preflightCalls = CopyOnWriteArrayList<String>()
        val prefetchBudgets = CopyOnWriteArrayList<Long?>()

        override suspend fun planPrefetch(
            collectionKey: String,
            includeSubcollections: Boolean,
            localOnly: Boolean
        ): Result<PrefetchPlan> {
            preflightCalls.add(collectionKey)
            return Result.success(
                PrefetchPlan(
                    totalCount = 5,
                    alreadyCachedCount = 1,
                    toCacheCount = 3,
                    estimatedDownloadBytes = 300L * 1024L * 1024L,
                    currentCacheBytes = 300L * 1024L * 1024L,
                    cacheLimitBytes = 500L * 1024L * 1024L,
                    availableCacheBytes = 200L * 1024L * 1024L,
                    exceedsCacheLimit = true,
                    downloadBudgetBytes = 200L * 1024L * 1024L
                )
            )
        }

        override suspend fun prefetchCollectionWithReport(
            collectionKey: String,
            includeSubcollections: Boolean,
            protectedAttachmentKey: String?,
            localOnly: Boolean,
            maxNewCacheBytes: Long?,
            onProgress: (completed: Int, total: Int) -> Unit
        ): Result<PrefetchReport> {
            prefetchBudgets.add(maxNewCacheBytes)
            onProgress(3, 5)
            return Result.success(
                PrefetchReport(
                    retainedCache = 2,
                    mirrored = 0,
                    evicted = 0,
                    failed = 0,
                    total = 5,
                    skippedOverLimit = 3
                )
            )
        }
    }

    private class Dependencies(
        private val app: ZoteroOdApplication,
        override val pdfCache: PdfCacheService,
        override val oneDriveAuth: OneDriveAuthService
    ) : AppDependencies by app

    private suspend fun awaitSnackbar(
        viewModel: MainViewModel,
        predicate: (QueuedSnackbar) -> Boolean
    ): QueuedSnackbar = withTimeout(5_000L) {
        var found: QueuedSnackbar? = null
        while (found == null) {
            val entry = viewModel.currentSnackbar.filterNotNull().first()
            if (predicate(entry)) {
                found = entry
            } else {
                viewModel.onSnackbarShown(entry.id)
                delay(20L)
            }
        }
        found!!
    }

    @Test
    fun overLimitPrefetchPromptsBeforeDownloadingAndStartsWithThePlanBudgetOnConfirm() =
        runBlocking<Unit> {
            val cache = RecordingPrefetchCache(app.pdfCache)
            val auth = SignedInAuthService(app.oneDriveAuth)
            val viewModel = MainViewModel(Dependencies(app, cache, auth), app)
            try {
                viewModel.prefetchCollection("COL_LIMIT", "机器学习")

                val prompt = awaitSnackbar(viewModel) {
                    it.snackbar.topic == "prefetch-limit-prompt"
                }
                assertTrue(
                    "prompt must name the collection, got ${prompt.snackbar.message}",
                    prompt.snackbar.message.contains("机器学习")
                )
                assertFalse(
                    "no raw placeholder may survive",
                    prompt.snackbar.message.contains('%')
                )
                assertEquals(
                    app.getString(R.string.viewmodel_prefetch_limit_continue),
                    prompt.snackbar.actionLabel
                )
                assertTrue("prompt stays until answered or dismissed", prompt.snackbar.persistent)
                assertTrue("prompt is a report the user must see", prompt.snackbar.mustRead)
                assertTrue(
                    "no download may start before the user confirms",
                    cache.prefetchBudgets.isEmpty()
                )
                assertEquals(listOf("COL_LIMIT"), cache.preflightCalls.toList())

                // Let the preflight job finish clearing its active-job handle before confirming.
                delay(50L)
                viewModel.onSnackbarShown(prompt.id)
                val action = prompt.snackbar.action
                    ?: throw AssertionError("the prompt must offer the continue action")
                action()

                val skippedPhrase = app.resources.getQuantityString(
                    R.plurals.viewmodel_prefetch_summary_skipped_limit,
                    3,
                    3
                )
                val summary = awaitSnackbar(viewModel) {
                    it.snackbar.message.contains(skippedPhrase)
                }
                assertTrue(
                    "summary must name the skipped files, got ${summary.snackbar.message}",
                    summary.snackbar.message.contains("机器学习")
                )
                assertEquals(
                    "the confirmed prefetch must carry the plan's remaining cache budget",
                    listOf(200L * 1024L * 1024L),
                    cache.prefetchBudgets.toList()
                )
                assertEquals(
                    "the prefetch runs once, after confirmation",
                    listOf("COL_LIMIT"),
                    cache.preflightCalls.toList()
                )
                viewModel.onSnackbarShown(summary.id)
            } finally {
                viewModel.viewModelScope.cancel()
            }
        }
}
