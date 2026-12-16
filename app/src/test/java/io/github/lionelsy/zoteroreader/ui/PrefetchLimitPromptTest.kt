package io.github.lionelsy.zoteroreader.ui

import io.github.lionelsy.zoteroreader.EnglishTestStrings
import io.github.lionelsy.zoteroreader.ResourceFileAppStrings
import io.github.lionelsy.zoteroreader.data.onedrive.PrefetchPlan
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * The over-limit prefetch prompt must tell the user, in both languages, how much is to be
 * downloaded versus how much cache space is available, with every placeholder filled.
 */
class PrefetchLimitPromptTest {

    private val chinese = ResourceFileAppStrings()
    private val english = EnglishTestStrings()

    private val plan = PrefetchPlan(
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

    @Test
    fun chinesePromptFillsEveryPlaceholder() {
        val message = prefetchLimitPromptMessage("机器学习", plan, chinese)

        assertEquals(
            "「机器学习」有 3 份 PDF 待下载，预计需要 300.0 MB，超过当前缓存可用空间 200.0 MB；" +
                "将只缓存能放下的文件，其余会跳过",
            message
        )
        assertFalse("no raw placeholder may survive", message.contains('%'))
        assertTrue(message.contains("机器学习"))
        assertTrue(message.contains("3"))
        assertTrue(message.contains("300.0 MB"))
        assertTrue(message.contains("200.0 MB"))
    }

    @Test
    fun englishPromptFillsEveryPlaceholder() {
        val message = prefetchLimitPromptMessage("Machine Learning", plan, english)

        assertEquals(
            "\"Machine Learning\" has PDF files to download: 3 (about 300.0 MB), which exceeds " +
                "the available cache space of 200.0 MB. Only files that fit will be cached; " +
                "the rest will be skipped.",
            message
        )
        assertFalse("no raw placeholder may survive", message.contains('%'))
        assertTrue(message.contains("Machine Learning"))
        assertTrue(message.contains("3"))
        assertTrue(message.contains("300.0 MB"))
        assertTrue(message.contains("200.0 MB"))
    }
}
