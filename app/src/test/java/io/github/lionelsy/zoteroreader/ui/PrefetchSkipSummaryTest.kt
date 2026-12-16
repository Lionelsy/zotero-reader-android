package io.github.lionelsy.zoteroreader.ui

import io.github.lionelsy.zoteroreader.EnglishTestStrings
import io.github.lionelsy.zoteroreader.ResourceFileAppStrings
import io.github.lionelsy.zoteroreader.data.onedrive.PrefetchReport
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Test

/**
 * A prefetch that skipped files because of the cache budget must say so in its completion summary,
 * in both languages, without changing the wording when nothing was skipped.
 */
class PrefetchSkipSummaryTest {

    private val chinese = ResourceFileAppStrings()
    private val english = EnglishTestStrings()

    @Test
    fun chineseSummaryAppendsSkippedOverLimit() {
        val text = prefetchSummary(
            "机器学习",
            PrefetchReport(
                retainedCache = 2,
                mirrored = 0,
                evicted = 0,
                failed = 0,
                total = 5,
                skippedOverLimit = 3
            ),
            chinese
        )

        assertEquals(
            "「机器学习」离线可用 2 个（缓存 2 + 本地文件夹 0）；因缓存上限跳过 3 个",
            text
        )
        assertFalse("no raw placeholder may survive", text.contains('%'))
    }

    @Test
    fun englishSummaryUsesTheOneSkippedFormForOneFile() {
        val text = prefetchSummary(
            "ML",
            PrefetchReport(
                retainedCache = 1,
                mirrored = 0,
                evicted = 0,
                failed = 0,
                total = 2,
                skippedOverLimit = 1
            ),
            english
        )

        assertEquals(
            "\"ML\" 1 available offline (cache 1 + local folder 0); " +
                "1 skipped because of the cache limit",
            text
        )
    }
}
