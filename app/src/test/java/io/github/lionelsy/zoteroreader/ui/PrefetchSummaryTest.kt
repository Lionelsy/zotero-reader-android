package io.github.lionelsy.zoteroreader.ui

import io.github.lionelsy.zoteroreader.R
import io.github.lionelsy.zoteroreader.ResourceFileAppStrings
import io.github.lionelsy.zoteroreader.data.onedrive.PrefetchReport
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.IOException

/**
 * The prefetch completion snackbar must describe the terminal result (available + evicted), not
 * the number of successful downloads during the loop.
 *
 * The wording lives in `res/values/strings_viewmodel.xml`; [ResourceFileAppStrings] resolves it
 * with the same decoding a device applies, so the assertions stay on the user-visible Chinese.
 */
class PrefetchSummaryTest {

    private val strings = ResourceFileAppStrings()

    @Test
    fun summaryReportsAvailableAndEvictedAndFailed() {
        val text = prefetchSummary(
            "机器学习",
            PrefetchReport(retainedCache = 2, mirrored = 1, evicted = 2, failed = 0, total = 5),
            strings
        )
        assertEquals(
            "the whole snackbar must read as one sentence",
            "「机器学习」离线可用 3 个（缓存 2 + 本地文件夹 1）；已按缓存上限淘汰 2 个",
            text
        )
        assertTrue("must report the real available count", text.contains("离线可用 3 个"))
        assertTrue("must break down cache vs mirror", text.contains("缓存 2"))
        assertTrue(text.contains("本地文件夹 1"))
        assertTrue("must report LRU evictions", text.contains("淘汰 2 个"))
        assertFalse("zero failures are not mentioned", text.contains("失败"))
    }

    @Test
    fun summaryMentionsFailuresWhenPresent() {
        val text = prefetchSummary(
            "论文",
            PrefetchReport(retainedCache = 1, mirrored = 0, evicted = 0, failed = 4, total = 5),
            strings
        )
        assertEquals(
            "failures must be appended after the available count",
            "「论文」离线可用 1 个（缓存 1 + 本地文件夹 0）；失败 4 个",
            text
        )
        assertTrue(text.contains("离线可用 1 个"))
        assertTrue(text.contains("失败 4 个"))
    }

    @Test
    fun completePrefetchRunReportsFinalSummaryAndTriggersRefreshes() = runTest {
        val report = PrefetchReport(retainedCache = 2, mirrored = 1, evicted = 2, failed = 3, total = 8)
        val snacks = mutableListOf<String>()
        var successes = 0
        val failures = mutableListOf<Pair<String, Throwable>>()

        completePrefetchRun(
            collectionName = "机器学习",
            result = Result.success(report),
            isStaleEpoch = { false },
            strings = strings,
            emitSnackbar = { snacks += it },
            onSuccess = { successes++ },
            onFailure = { prefix, error -> failures += prefix to error }
        )

        assertEquals(
            listOf(prefetchSummary("机器学习", report, strings)),
            snacks
        )
        assertTrue("the summary must include retained and evicted counts", snacks.single().contains("淘汰 2 个"))
        assertEquals(1, successes)
        assertTrue(failures.isEmpty())
    }

    @Test
    fun stalePrefetchRunEmitsNoSummaryAndReportsNoFailure() = runTest {
        val report = PrefetchReport(retainedCache = 1, mirrored = 0, evicted = 0, failed = 0, total = 1)
        val snacks = mutableListOf<String>()
        var successes = 0
        val failures = mutableListOf<Pair<String, Throwable>>()

        completePrefetchRun(
            collectionName = "论文",
            result = Result.success(report),
            isStaleEpoch = { true },
            strings = strings,
            emitSnackbar = { snacks += it },
            onSuccess = { successes++ },
            onFailure = { prefix, error -> failures += prefix to error }
        )
        completePrefetchRun(
            collectionName = "论文",
            result = Result.failure(IOException("download failed")),
            isStaleEpoch = { true },
            strings = strings,
            emitSnackbar = { snacks += it },
            onSuccess = { successes++ },
            onFailure = { prefix, error -> failures += prefix to error }
        )
        assertTrue(snacks.isEmpty())
        assertEquals(0, successes)
        assertTrue(failures.isEmpty())

        // The clear epoch can also expire while the result is being handled.
        var epochs = 0
        completePrefetchRun(
            collectionName = "论文",
            result = Result.success(report),
            isStaleEpoch = {
                epochs++
                epochs > 1
            },
            strings = strings,
            emitSnackbar = { snacks += it },
            onSuccess = { successes++ },
            onFailure = { prefix, error -> failures += prefix to error }
        )
        assertTrue("a run that went stale after starting must not post a summary", snacks.isEmpty())
        assertEquals(0, successes)
    }

    @Test
    fun failedPrefetchUsesTheFailurePrefixAndCancellationIsIgnored() = runTest {
        val error = IOException("network down")
        val snacks = mutableListOf<String>()
        var successes = 0
        val failures = mutableListOf<Pair<String, Throwable>>()
        val handler: suspend (Result<PrefetchReport>, () -> Boolean) -> Unit = { result, stale ->
            completePrefetchRun(
                collectionName = "论文",
                result = result,
                isStaleEpoch = stale,
                strings = strings,
                emitSnackbar = { snacks += it },
                onSuccess = { successes++ },
                onFailure = { prefix, failure -> failures += prefix to failure }
            )
        }

        handler(Result.failure(error)) { false }
        assertEquals(1, failures.size)
        assertEquals(strings[R.string.viewmodel_prefetch_failed], failures.single().first)
        assertEquals(error, failures.single().second)
        assertTrue(snacks.isEmpty())
        assertEquals(0, successes)

        failures.clear()
        handler(Result.failure(CancellationException("cancelled"))) { false }
        assertTrue("cancellation is not a user-facing prefetch failure", failures.isEmpty())
        assertTrue(snacks.isEmpty())
        assertEquals(0, successes)

        failures.clear()
        handler(Result.failure(IOException("stale failure"))) { true }
        assertTrue("a stale failure is not reported", failures.isEmpty())
    }
}
