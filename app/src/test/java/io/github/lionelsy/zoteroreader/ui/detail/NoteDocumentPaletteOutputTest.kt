package io.github.lionelsy.zoteroreader.ui.detail

import io.github.lionelsy.zoteroreader.ResourceFileAppStrings
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Behaviour tests for the note HTML/CSS palette output.
 *
 * The document and its loading placeholder must keep producing the exact Gazette colours in every
 * light/dark and paper/non-paper combination, share the same restrictive CSP, and keep the
 * sanitizer's forced dark-theme contrast colours unchanged.
 */
class NoteDocumentPaletteOutputTest {

    private val strings = ResourceFileAppStrings()

    private data class ExpectedNoteColors(
        val documentBackground: String,
        val paperBackground: String,
        val textPrimary: String,
        val textSecondary: String,
        val accent: String,
        val border: String,
        val quoteBackground: String,
        val codeBackground: String,
        val tableHeaderBackground: String,
        val markBackground: String,
        val markText: String
    ) {
        fun background(usePaperBackground: Boolean): String =
            if (usePaperBackground) paperBackground else documentBackground
    }

    private val lightColors = ExpectedNoteColors(
        documentBackground = "#E8DEC9",
        paperBackground = "#F3ECDD",
        textPrimary = "#1D1A16",
        textSecondary = "#5B5144",
        accent = "#8A1F24",
        border = "#C4BAAA",
        quoteBackground = "#E8DEC9",
        codeBackground = "#E8DEC9",
        tableHeaderBackground = "#EFE5D3",
        markBackground = "#F7E3A8",
        markText = "#5A3A08"
    )

    private val darkColors = ExpectedNoteColors(
        documentBackground = "#28221F",
        paperBackground = "#1B1715",
        textPrimary = "#F4EBDD",
        textSecondary = "#C7B7A3",
        accent = "#EAA09A",
        border = "#554940",
        quoteBackground = "#28221F",
        codeBackground = "#302925",
        tableHeaderBackground = "#28221F",
        markBackground = "#4A3B1A",
        markText = "#F5DFA6"
    )

    private fun colorsFor(isDarkTheme: Boolean): ExpectedNoteColors =
        if (isDarkTheme) darkColors else lightColors

    private fun buildDocument(
        rawHtml: String,
        isDarkTheme: Boolean,
        usePaperBackground: Boolean,
        isCompactPreview: Boolean = false
    ): String = buildEditorialNoteHtml(
        rawHtml = rawHtml,
        isDarkTheme = isDarkTheme,
        isCompactPreview = isCompactPreview,
        usePaperBackground = usePaperBackground,
        strings = strings
    )

    private fun extractCssRules(document: String): Map<String, Map<String, String>> {
        val style = document.substringAfter("<style>", "").substringBefore("</style>", "")
        assertTrue("document must contain a style block", style.isNotEmpty())
        val rules = LinkedHashMap<String, Map<String, String>>()
        val ruleRegex = Regex("""([^{}]+)\{([^{}]*)\}""")
        for (match in ruleRegex.findAll(style)) {
            val selector = match.groupValues[1].trim().replace(Regex("""\s+"""), " ")
            val declarations = LinkedHashMap<String, String>()
            for (entry in match.groupValues[2].split(';')) {
                val trimmed = entry.trim()
                if (trimmed.isEmpty()) continue
                val colon = trimmed.indexOf(':')
                assertTrue("malformed CSS declaration: $trimmed", colon > 0)
                val property = trimmed.substring(0, colon).trim()
                val value = trimmed.substring(colon + 1).trim()
                declarations[property] = value
            }
            assertTrue("duplicate CSS selector $selector", rules.put(selector, declarations) == null)
        }
        return rules
    }

    private fun declaration(
        css: Map<String, Map<String, String>>,
        selector: String,
        property: String
    ): String {
        val rule = css[selector] ?: error("missing CSS rule for selector '$selector'")
        return rule[property] ?: error("missing '$property' in CSS rule '$selector'")
    }

    private fun assertDocumentUsesExpectedColors(
        isDarkTheme: Boolean,
        usePaperBackground: Boolean,
        isCompactPreview: Boolean,
        expected: ExpectedNoteColors
    ) {
        val label = "dark=$isDarkTheme paper=$usePaperBackground compact=$isCompactPreview"
        val document = buildDocument(
            rawHtml = "<p>Note body</p>",
            isDarkTheme = isDarkTheme,
            usePaperBackground = usePaperBackground,
            isCompactPreview = isCompactPreview
        )
        assertTrue(label, document.contains(EXPECTED_CSP_META))
        val css = extractCssRules(document)
        val background = expected.background(usePaperBackground)

        assertEquals(label, if (isCompactPreview) "14.5px" else "16px", declaration(css, "html, body", "font-size"))
        assertEquals(label, "1.78", declaration(css, "html, body", "line-height"))
        assertEquals(label, if (isCompactPreview) "100%" else "720px", declaration(css, ".editorial-root", "max-width"))
        assertEquals(label, background, declaration(css, "html, body", "background-color"))
        assertEquals(label, expected.textPrimary, declaration(css, "html, body", "color"))
        assertEquals(label, expected.textPrimary, declaration(css, "h1, h2, h3, h4", "color"))
        assertEquals(label, "1px solid ${expected.border}", declaration(css, "h1", "border-bottom"))
        assertEquals(label, "1px solid ${expected.border}", declaration(css, "h2", "border-bottom"))
        assertEquals(label, expected.accent, declaration(css, "a", "color"))
        assertEquals(
            label,
            "1px solid ${expected.accent}55",
            declaration(css, "a", "border-bottom")
        )
        assertEquals(
            label,
            "3px solid ${expected.accent}",
            declaration(css, "blockquote", "border-left")
        )
        assertEquals(
            label,
            expected.quoteBackground,
            declaration(css, "blockquote", "background-color")
        )
        assertEquals(label, "normal", declaration(css, "h1, h2, h3, h4", "letter-spacing"))
        assertEquals(label, "700", declaration(css, "h1, h2, h3, h4", "font-weight"))
        assertEquals(label, "8px 1em", declaration(css, "blockquote", "padding"))
        assertEquals(label, "0", declaration(css, "blockquote", "border-radius"))
        assertEquals(label, "0", declaration(css, "pre", "border-radius"))
        assertEquals(label, "2px", declaration(css, "code", "border-radius"))
        assertEquals(label, expected.textSecondary, declaration(css, "blockquote", "color"))
        assertEquals(label, expected.codeBackground, declaration(css, "code", "background-color"))
        assertEquals(label, "1px solid ${expected.border}", declaration(css, "code", "border"))
        assertEquals(label, expected.codeBackground, declaration(css, "pre", "background-color"))
        assertEquals(label, "1px solid ${expected.border}", declaration(css, "pre", "border"))
        assertEquals(label, "1px solid ${expected.border}", declaration(css, "th, td", "border"))
        assertEquals(
            label,
            expected.tableHeaderBackground,
            declaration(css, "th", "background-color")
        )
        assertEquals(label, expected.textSecondary, declaration(css, "caption", "color"))
        assertEquals(label, "1px solid ${expected.border}", declaration(css, "hr", "border-top"))
        assertEquals(label, expected.markBackground, declaration(css, "mark", "background-color"))
        assertEquals(label, expected.markText, declaration(css, "mark", "color"))
        assertEquals(label, expected.textSecondary, declaration(css, ".citation", "color"))
        assertEquals(label, expected.codeBackground, declaration(css, "span.math", "background-color"))
        assertEquals(
            label,
            expected.quoteBackground,
            declaration(css, "pre.math", "background-color")
        )
        assertEquals(label, expected.textPrimary, declaration(css, "pre.math", "color"))
        assertEquals(label, "1px solid ${expected.border}", declaration(css, "pre.math", "border"))
    }

    @Test
    fun editorialDocumentUsesGazetteColorsInEveryThemeAndPaperCombination() {
        for ((isDarkTheme, usePaperBackground) in listOf(
            false to false,
            false to true,
            true to false,
            true to true
        )) {
            for (isCompactPreview in listOf(false, true)) {
                assertDocumentUsesExpectedColors(
                    isDarkTheme = isDarkTheme,
                    usePaperBackground = usePaperBackground,
                    isCompactPreview = isCompactPreview,
                    expected = colorsFor(isDarkTheme)
                )
            }
        }
    }

    @Test
    fun linkUnderlinesKeepTheLegacyAlphaSuffix() {
        val lightCss = extractCssRules(
            buildDocument("<p><a href=\"https://example.com\">link</a></p>", false, true)
        )
        // Only the underline uses one-third alpha. The link text keeps the full accent.
        assertEquals("1px solid #8A1F2455", declaration(lightCss, "a", "border-bottom"))

        val darkCss = extractCssRules(
            buildDocument("<p><a href=\"https://example.com\">link</a></p>", true, false)
        )
        assertEquals("1px solid #EAA09A55", declaration(darkCss, "a", "border-bottom"))
    }

    @Test
    fun editorialDocumentKeepsTheExactRestrictiveCsp() {
        for ((isDarkTheme, usePaperBackground) in listOf(
            false to false,
            false to true,
            true to false,
            true to true
        )) {
            val document = buildDocument("<p>Body</p>", isDarkTheme, usePaperBackground)
            assertTrue(
                "dark=$isDarkTheme paper=$usePaperBackground must contain the exact CSP",
                document.contains(EXPECTED_CSP_META)
            )
            assertTrue(document.contains("<meta name=\"referrer\" content=\"no-referrer\" />"))
            assertFalse(document.contains("allow-scripts"))
            assertFalse(document.contains("unsafe-eval"))
        }
    }

    @Test
    fun loadingPlaceholderSharesPaletteAndCspWithEditorialDocument() {
        for ((isDarkTheme, usePaperBackground) in listOf(
            false to false,
            false to true,
            true to false,
            true to true
        )) {
            val expected = colorsFor(isDarkTheme)
            val background = expected.background(usePaperBackground)
            val label = "dark=$isDarkTheme paper=$usePaperBackground"

            val placeholder = buildNoteLoadingPlaceholderHtml(
                isDarkTheme = isDarkTheme,
                isCompactPreview = false,
                usePaperBackground = usePaperBackground,
                loadingText = "Loading note…"
            )
            assertTrue(label, placeholder.startsWith("<!DOCTYPE html>"))
            assertTrue(label, placeholder.contains(EXPECTED_CSP_META))
            assertTrue(label, placeholder.contains("background-color:$background;"))
            assertTrue(label, placeholder.contains("color:${expected.textSecondary};"))
            assertFalse(label, placeholder.contains("editorial-root"))
            assertFalse(label, placeholder.contains("<script"))

            val emptyPlaceholder = buildNoteLoadingPlaceholderHtml(
                isDarkTheme = isDarkTheme,
                isCompactPreview = true,
                usePaperBackground = usePaperBackground
            )
            assertTrue(label, emptyPlaceholder.contains("background-color:$background;"))
            assertFalse(label, emptyPlaceholder.contains("text-align:center"))

            val editorial = buildDocument("<p>Body</p>", isDarkTheme, usePaperBackground)
            val css = extractCssRules(editorial)
            assertEquals(
                "$label placeholder background must match the editorial body",
                declaration(css, "html, body", "background-color"),
                background
            )
            assertEquals(
                "$label placeholder text must match the editorial secondary text",
                declaration(css, "caption", "color"),
                expected.textSecondary
            )
        }
    }

    @Test
    fun editorialDocumentStillStripsScriptsAndDangerousAttributes() {
        val hostile =
            "<script>alert(1)</script><p onclick=\"evil()\">Safe</p>" +
                "<img src=\"https://evil.example/pixel.png\" onerror=\"evil()\">"
        val document = buildDocument(hostile, isDarkTheme = false, usePaperBackground = false)
        assertTrue(document.contains("<p>Safe</p>"))
        assertFalse(document.contains("<script"))
        assertFalse(document.contains("alert(1)"))
        assertFalse(document.contains("onclick"))
        assertFalse(document.contains("onerror"))
        assertFalse(document.contains("evil.example"))
        assertTrue(document.contains(EXPECTED_CSP_META))
    }

    @Test
    fun darkThemeForcedTextColorForHighlightStaysUnchanged() {
        val highlightNote =
            "<p><span style=\"background-color: rgb(255, 243, 176); color: rgb(31, 31, 31);\">" +
                "highlight</span></p>"

        val sanitizedDark = sanitizeNoteHtml(highlightNote, darkTheme = true, strings = strings)
        assertTrue(sanitizedDark.contains("background-color:rgb(255, 243, 176)"))
        assertTrue(sanitizedDark.contains("color:#181A1F"))
        assertFalse(sanitizedDark.contains("rgb(31, 31, 31)"))

        val darkDocument = buildDocument(highlightNote, isDarkTheme = true, usePaperBackground = false)
        assertTrue(darkDocument.contains("background-color:rgb(255, 243, 176)"))
        assertTrue(darkDocument.contains("color:#181A1F"))
        assertFalse(darkDocument.contains("rgb(31, 31, 31)"))

        val lightDocument = buildDocument(highlightNote, isDarkTheme = false, usePaperBackground = false)
        assertTrue(lightDocument.contains("background-color:rgb(255, 243, 176)"))
        assertTrue(lightDocument.contains("color:rgb(31, 31, 31)"))
        assertFalse(lightDocument.contains("color:#181A1F"))
    }

    @Test
    fun darkThemeForcedLightTextColorForDarkOnDarkStaysUnchanged() {
        val darkOnDarkNote =
            "<p><span style=\"background-color: rgb(10, 10, 10); color: rgb(20, 20, 20);\">" +
                "low contrast</span></p>"

        val sanitizedDark = sanitizeNoteHtml(darkOnDarkNote, darkTheme = true, strings = strings)
        assertTrue(sanitizedDark.contains("background-color:rgb(10, 10, 10)"))
        assertTrue(sanitizedDark.contains("color:#F5F7FA"))
        assertFalse(sanitizedDark.contains("rgb(20, 20, 20)"))

        val darkDocument = buildDocument(darkOnDarkNote, isDarkTheme = true, usePaperBackground = false)
        assertTrue(darkDocument.contains("color:#F5F7FA"))
        assertFalse(darkDocument.contains("rgb(20, 20, 20)"))

        val sanitizedLight = sanitizeNoteHtml(darkOnDarkNote, darkTheme = false, strings = strings)
        assertTrue(sanitizedLight.contains("color:rgb(20, 20, 20)"))
        assertFalse(sanitizedLight.contains("#F5F7FA"))
    }

    private companion object {
        const val EXPECTED_CSP =
            "default-src 'none'; img-src data:; style-src 'unsafe-inline'; form-action 'none'; base-uri 'none'; frame-src 'none'; object-src 'none'"
        val EXPECTED_CSP_META =
            "<meta http-equiv=\"Content-Security-Policy\" content=\"$EXPECTED_CSP\" />"
    }
}
