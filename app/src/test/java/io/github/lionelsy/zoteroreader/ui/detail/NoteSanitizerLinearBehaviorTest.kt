package io.github.lionelsy.zoteroreader.ui.detail

import io.github.lionelsy.zoteroreader.ResourceFileAppStrings
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** Behaviour tests for the linear whitelist sanitizer and its anchor/attribute policy. */
class NoteSanitizerLinearBehaviorTest {

    private val strings = ResourceFileAppStrings()

    @Test
    fun unclosedStyleAfterSplitPrefixesDropsTheRestOfTheNote() {
        val hostile = "<sty".repeat(6) +
            "<style>" +
            "le>".repeat(6) +
            "body{position:fixed;inset:0}"
        val cleaned = sanitizeNoteHtml(hostile, strings = strings)
        assertTrue("the whole unclosed danger block must be dropped: $cleaned", cleaned.isEmpty())
    }

    @Test
    fun html5BangCommentTerminatorEndsTheComment() {
        val cleaned = sanitizeNoteHtml("<!-- hidden --!><p>visible</p>", strings = strings)
        assertFalse(cleaned.contains("hidden"))
        assertTrue(cleaned.contains("<p>visible</p>"))
    }

    @Test
    fun dangerousBlocksDropTheirBodiesButStrippedFormsKeepText() {
        val hostile = """
            <p>before</p>
            <script>alert('secret')</script>
            <style>.x{position:fixed}</style>
            <svg><circle /></svg>
            <p>after</p>
            <form><input value="x">kept</form>
        """.trimIndent()
        val cleaned = sanitizeNoteHtml(hostile, strings = strings)
        assertFalse(cleaned.contains("secret"))
        assertFalse(cleaned.contains("position:fixed"))
        assertFalse(cleaned.contains("<script", ignoreCase = true))
        assertFalse(cleaned.contains("<style", ignoreCase = true))
        assertFalse(cleaned.contains("<svg", ignoreCase = true))
        assertFalse(cleaned.contains("<form", ignoreCase = true))
        assertFalse(cleaned.contains("<input", ignoreCase = true))
        assertTrue(cleaned.contains("<p>before</p>"))
        assertTrue(cleaned.contains("<p>after</p>"))
        assertTrue(cleaned.contains("kept"))
    }

    @Test
    fun selfClosingForeignDangerousTagsDoNotDropFollowingContent() {
        val cleaned = sanitizeNoteHtml(
            "<p>a</p><svg/>b<math/>c<svg><svg/></svg>d",
            strings = strings
        )
        assertEquals("<p>a</p>bcd", cleaned)
    }

    @Test
    fun anUnclosedAttributeQuoteDropsTheTagAndAllFollowingContent() {
        val cleaned = sanitizeNoteHtml(
            """<p>before</p><a title="unterminated>after""",
            strings = strings
        )
        assertEquals("<p>before</p>", cleaned)
    }

    @Test
    fun uppercaseHexCharacterReferencesAreDecodedBeforeUrlAndImageChecks() {
        val img = sanitizeNoteHtml(
            """<img src="data:image/&#X73;vg+xml;base64,PHN2Zz4=" alt="diagram">""",
            strings = strings
        )
        assertFalse(img.contains("data:image", ignoreCase = true))
        assertTrue(img.contains("alt=\"diagram\""))

        val link = sanitizeNoteHtml(
            """<a href="https://example.org/&#X70;aper">paper</a>""",
            strings = strings
        )
        assertTrue(link.contains("href=\"https://example.org/paper\""))
    }

    @Test
    fun pureFragmentHrefsAreNormalizedAndUnsafeOnesAreDropped() {
        val longFragment = "a".repeat(129)
        val cleaned = sanitizeNoteHtml(
            """<p><a href="&#35;fn-1">ok</a> <a href="#bad frag">a</a> <a href="#<script>">b</a> <a href="#//evil">c</a> <a href="#a?b">d</a> <a href="#a/b">e</a> <a href="#">f</a> <a href="#$longFragment">g</a></p>""",
            strings = strings
        )
        assertTrue(cleaned.contains("href=\"#fn-1\""))
        assertEquals(1, Regex("href=").findAll(cleaned).count())
        for (suffix in listOf(">a<", ">b<", ">c<", ">d<", ">e<", ">f<", ">g<")) {
            assertTrue(cleaned.contains(suffix))
        }
    }

    @Test
    fun anchorTargetsKeepSafeIdsAndDropUnsafeAttributesWithoutLosingTheTag() {
        val cleaned = sanitizeNoteHtml(
            """
            <h2 id="fn-1">Foot</h2>
            <a name="ref">back</a>
            <p id="bad value" style="color:red" onclick="x">t</p>
            <a href="https://example.org/paper" target="_blank" rel="noopener">paper</a>
            """.trimIndent(),
            strings = strings
        )
        assertTrue(cleaned.contains("<h2 id=\"fn-1\">Foot</h2>"))
        assertTrue(cleaned.contains("<a name=\"ref\">back</a>"))
        assertTrue(cleaned.contains("<p style=\"color:red\">t</p>"))
        assertTrue(cleaned.contains("<a href=\"https://example.org/paper\">paper</a>"))
        assertFalse(cleaned.contains("onclick"))
        assertFalse(cleaned.contains("target="))
        assertFalse(cleaned.contains("rel="))
    }
}
