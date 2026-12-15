package io.github.lionelsy.zoteroreader.ui.detail

import io.github.lionelsy.zoteroreader.ResourceFileAppStrings
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/** Guards against regex backtracking on note-sized hostile inputs. */
class NoteSanitizerPerformanceTest {

    private val strings = ResourceFileAppStrings()

    @Test
    fun oneMegabyteHostileInputsStayLinear() {
        val hugeStyleValue = "url(" + "url(".repeat(200_000)
        val html = "<p style=\"$hugeStyleValue\">" + "a".repeat(240_000) + "</p>"
        val hugeStyle = "color:" + "url(".repeat(249_999)
        assertTrue(html.length in 1_000_000..1_048_576)
        assertTrue(hugeStyle.length in 1_000_000..1_048_576)

        val startedAt = System.nanoTime()
        val cleaned = sanitizeNoteHtml(html, strings = strings)
        val filteredStyle = filterSafeInlineStyle(hugeStyle)
        val elapsedMs = (System.nanoTime() - startedAt) / 1_000_000L

        assertTrue("sanitizing and filtering about 1MB must stay linear; took ${elapsedMs}ms", elapsedMs < 5_000L)
        assertEquals("", filteredStyle)
        assertTrue(cleaned.contains("<p>"))
        assertTrue(cleaned.contains("a".repeat(240_000)))
        assertTrue(!cleaned.contains("url(", ignoreCase = true))
    }
}
