package io.github.lionelsy.zoteroreader.ui

import io.github.lionelsy.zoteroreader.ResourceFileAppStrings
import io.github.lionelsy.zoteroreader.data.onedrive.PrefetchReport
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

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
}
