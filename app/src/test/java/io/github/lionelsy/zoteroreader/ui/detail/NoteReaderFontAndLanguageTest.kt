package io.github.lionelsy.zoteroreader.ui.detail

import io.github.lionelsy.zoteroreader.ResourceFileAppStrings
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.util.Locale

/**
 * JVM regression tests for the full-screen note reader's font-scale and `<html lang>` handling.
 *
 * The production bug this pins (docs/reviews/codex-ui-performance-2026-12-03.md, item "全屏阅读需
 * 验证焦点、字号和读音"): the note HTML hard-coded `lang="zh-CN"` and authored text in CSS px with
 * no explicit hand-off of the system font scale, so a 200% font setting and a multilingual library
 * were both untested. The helpers under test are pure Kotlin; the actual WebView rendering at
 * font_scale=2.0 still needs a device and is reported as not run in the change summary.
 */
class NoteReaderFontAndLanguageTest {

    private val strings = ResourceFileAppStrings()

    private fun noteWebViewSource(): String {
        val file = File("src/main/java/io/github/lionelsy/zoteroreader/ui/detail/NoteWebView.kt")
        assertTrue("missing source file: ${file.absolutePath}", file.exists())
        return file.readText().replace("\r\n", "\n")
    }

    @Test
    fun textZoomFollowsTheSystemFontScale() {
        assertEquals(100, noteWebViewTextZoomPercent(1f))
        assertEquals(115, noteWebViewTextZoomPercent(1.15f))
        assertEquals(200, noteWebViewTextZoomPercent(2f))
        assertEquals(85, noteWebViewTextZoomPercent(0.85f))
    }

    @Test
    fun textZoomClampsMissingOrOutOfRangeScales() {
        // NaN/0/negative come from broken Density overrides or previews, never from a real device
        // setting; they must render as the default 100% rather than crash or collapse the text.
        assertEquals(100, noteWebViewTextZoomPercent(Float.NaN))
        assertEquals(100, noteWebViewTextZoomPercent(Float.POSITIVE_INFINITY))
        assertEquals(100, noteWebViewTextZoomPercent(0f))
        assertEquals(100, noteWebViewTextZoomPercent(-2f))
        assertEquals(
            MIN_NOTE_TEXT_ZOOM_PERCENT,
            noteWebViewTextZoomPercent(0.01f)
        )
        assertEquals(
            MAX_NOTE_TEXT_ZOOM_PERCENT,
            noteWebViewTextZoomPercent(10f)
        )
    }

    @Test
    fun previewHeightCacheKeyIncludesTextZoom() {
        val at100 = notePreviewHeightCacheKey(
            documentHash = 42,
            documentLength = 300,
            textZoomPercent = 100
        )
        val at200 = notePreviewHeightCacheKey(
            documentHash = 42,
            documentLength = 300,
            textZoomPercent = 200
        )

        assertNotEquals(
            "a height measured at 100% must not be reused for 200% text",
            at100,
            at200
        )
        assertEquals(
            at100,
            notePreviewHeightCacheKey(documentHash = 42, documentLength = 300, textZoomPercent = 100)
        )
        assertNotEquals(
            at100,
            notePreviewHeightCacheKey(documentHash = 42, documentLength = 301, textZoomPercent = 100)
        )
    }

    @Test
    fun documentLanguageFollowsTheDominantScript() {
        assertEquals(
            "en",
            resolveNoteDocumentLanguage(
                "<p>Hello world, this is an English note.</p>",
                Locale.SIMPLIFIED_CHINESE
            )
        )
        assertEquals(
            "zh-CN",
            resolveNoteDocumentLanguage("<p>这是一条中文笔记，包含学术摘录。</p>", Locale.US)
        )
        assertEquals(
            "zh-Hant",
            resolveNoteDocumentLanguage("<p>這是一條中文筆記。</p>", Locale.TRADITIONAL_CHINESE)
        )
        assertEquals(
            "ja",
            resolveNoteDocumentLanguage("<p>日本語の研究ノートです。</p>", Locale.US)
        )
        assertEquals(
            "ko",
            resolveNoteDocumentLanguage("<p>한국어 연구 노트입니다.</p>", Locale.US)
        )
    }

    @Test
    fun ambiguousOrEmptyContentFallsBackToTheSystemLocale() {
        assertEquals("en-US", resolveNoteDocumentLanguage("", Locale.US))
        assertEquals("en-US", resolveNoteDocumentLanguage("<p>12345 + 6 = 51</p>", Locale.US))
        // Locale.ROOT has no language; the reader falls back to the app's reading default rather
        // than emitting lang="und".
        assertEquals("zh-CN", resolveNoteDocumentLanguage("", Locale.ROOT))
        assertEquals("de-DE", resolveNoteDocumentLanguage("<p>123</p>", Locale.GERMANY))
    }

    @Test
    fun htmlTagsAndEntitiesDoNotConfuseScriptDetection() {
        val chineseWithAttributes =
            """<p style="color: rgb(16, 24, 40); font-weight: 600;">&#20013;&#25991;正文</p>"""

        assertEquals("zh-CN", resolveNoteDocumentLanguage(chineseWithAttributes, Locale.US))
        assertEquals("en-US", normalizeNoteLanguageTag("en-US"))
        assertEquals("zh-Hant", normalizeNoteLanguageTag("zh-Hant"))
        assertEquals(null, normalizeNoteLanguageTag("en; script"))
        assertEquals(null, normalizeNoteLanguageTag(""))
        assertEquals(null, normalizeNoteLanguageTag("  "))
    }

    @Test
    fun buildEditorialNoteHtmlUsesContentLanguageInsteadOfHardcodingZhCn() {
        val english = buildEditorialNoteHtml(
            rawHtml = "<p>An English note body.</p>",
            isDarkTheme = false,
            isCompactPreview = false,
            usePaperBackground = true,
            strings = strings,
            systemLocale = Locale.SIMPLIFIED_CHINESE
        )
        assertTrue(
            "an English note must not claim lang=\"zh-CN\" just because the device is Chinese",
            english.contains("<html lang=\"en\">")
        )
        assertFalse(english.contains("lang=\"zh-CN\""))

        val chinese = buildEditorialNoteHtml(
            rawHtml = "<p>中文正文内容。</p>",
            isDarkTheme = false,
            isCompactPreview = false,
            usePaperBackground = true,
            strings = strings,
            systemLocale = Locale.US
        )
        assertTrue(chinese.contains("<html lang=\"zh-CN\">"))

        // An empty note is Chinese only by placeholder text; the placeholder must not decide the
        // document language.
        val emptyOnEnglish = buildEditorialNoteHtml(
            rawHtml = "",
            isDarkTheme = false,
            isCompactPreview = false,
            usePaperBackground = true,
            strings = strings,
            systemLocale = Locale.US
        )
        assertTrue(emptyOnEnglish.contains("<html lang=\"en-US\">"))
    }

    @Test
    fun explicitDocumentLanguageOverrideIsValidatedBeforeItReachesTheAttribute() {
        val french = buildEditorialNoteHtml(
            rawHtml = "<p>Bonjour tout le monde.</p>",
            isDarkTheme = false,
            isCompactPreview = false,
            usePaperBackground = true,
            strings = strings,
            documentLanguage = "fr"
        )
        assertTrue(french.contains("<html lang=\"fr\">"))

        // A tag that could break out of the attribute is ignored; content detection takes over.
        val rejected = buildEditorialNoteHtml(
            rawHtml = "<p>Hello world.</p>",
            isDarkTheme = false,
            isCompactPreview = false,
            usePaperBackground = true,
            strings = strings,
            documentLanguage = "en\"><script>alert(1)</script>",
            systemLocale = Locale.US
        )
        assertTrue(rejected.contains("<html lang=\"en\">"))
        assertFalse(rejected.contains("<script"))
    }

    @Test
    fun twoHundredPercentScalesTextWithoutAddingClippingCss() {
        assertEquals(
            "200% is the highest scale current Android releases expose",
            200,
            noteWebViewTextZoomPercent(2f)
        )

        val doc = buildEditorialNoteHtml(
            rawHtml = "<h1>标题</h1><p>正文 with a very long " +
                "https://example.com/an/unbroken/url/segment/that/needs/wrapping</p>" +
                "<pre><code>val x = 1</code></pre><table><tr><td>1</td></tr></table>",
            isDarkTheme = false,
            isCompactPreview = false,
            usePaperBackground = true,
            strings = strings
        )

        // Text zoom doubles the glyphs while the viewport width stays device-width. The template
        // must not pin, clip, nowrap or ellipsize the body; tables and code scroll horizontally
        // and prose wraps instead of disappearing at 200%.
        assertFalse(doc.contains("overflow: hidden"))
        assertFalse(doc.contains("text-overflow"))
        assertFalse(doc.contains("max-height"))
        assertFalse(doc.contains("white-space: nowrap"))
        assertTrue(doc.contains("overflow-wrap: break-word"))
        assertTrue(doc.contains("overflow-x: auto"))
        assertTrue(doc.contains("user-scalable=yes"))
    }

    @Test
    fun mixedScriptNotesFollowTheDominantScript() {
        // A Zotero library routinely mixes Chinese annotations with English source titles; the
        // dominant script decides, so a short English title does not flip a Chinese note to `en`.
        assertEquals(
            "zh-CN",
            resolveNoteDocumentLanguage(
                "<p>Transformer 架构的注意力机制研究。</p>",
                Locale.US
            )
        )
        assertEquals(
            "en",
            resolveNoteDocumentLanguage(
                "<p>This paper studies attention 注意力.</p>",
                Locale.US
            )
        )
        assertEquals(
            "ja",
            resolveNoteDocumentLanguage(
                "<p>日本語の研究ノートです。Transformer</p>",
                Locale.US
            )
        )
        assertEquals(
            "ko",
            resolveNoteDocumentLanguage(
                "<p>한국어 연구 노트입니다. Transformer</p>",
                Locale.US
            )
        )
    }

    @Test
    fun chineseContentFollowsTheSystemChineseVariant() {
        val chinese = "<p>这是一条中文笔记。</p>"

        assertEquals("zh-Hant", resolveNoteDocumentLanguage(chinese, Locale.forLanguageTag("zh-TW")))
        assertEquals("zh-Hant", resolveNoteDocumentLanguage(chinese, Locale.forLanguageTag("zh-HK")))
        assertEquals("zh-Hant", resolveNoteDocumentLanguage(chinese, Locale.forLanguageTag("zh-MO")))
        assertEquals("zh-CN", resolveNoteDocumentLanguage(chinese, Locale.forLanguageTag("zh-SG")))
        assertEquals("zh-CN", resolveNoteDocumentLanguage(chinese, Locale.forLanguageTag("zh-CN")))
        // A non-Chinese device still gets simplified Chinese for Chinese content, not the device
        // language.
        assertEquals("zh-CN", resolveNoteDocumentLanguage(chinese, Locale.US))
    }

    @Test
    fun unreadableSystemLocalesFallBackToTheChineseReadingDefault() {
        val neutral = "<p>123 — …</p>"

        assertEquals("zh-CN", resolveNoteDocumentLanguage(neutral, Locale.ROOT))
        assertEquals("zh-CN", resolveNoteDocumentLanguage(neutral, Locale.forLanguageTag("und")))
        assertEquals("zh-CN", resolveNoteDocumentLanguage(neutral, Locale.forLanguageTag("zxx")))
        assertEquals("zh-CN", resolveNoteDocumentLanguage(null, Locale.ROOT))
    }

    @Test
    fun strippedScriptBodiesCannotDecideTheDocumentLanguage() {
        val doc = buildEditorialNoteHtml(
            rawHtml = "<script>中文中文中文中文</script><p>Hello world.</p>",
            isDarkTheme = false,
            isCompactPreview = false,
            usePaperBackground = true,
            strings = strings,
            systemLocale = Locale.US
        )

        assertTrue(
            "sanitized script content must not make an English note claim zh-CN",
            doc.contains("<html lang=\"en\">")
        )
        assertFalse(doc.contains("lang=\"zh-CN\""))
        assertFalse(doc.contains("<script"))
    }

    @Test
    fun languageDetectionSamplesOnlyTheFirstFortyThousandCharacters() {
        val longEnglishWithJapaneseTail =
            "<p>" + "a".repeat(MAX_NOTE_LANGUAGE_SAMPLE_CHARS) + " 日本語のノート</p>"

        assertEquals(
            "the documented 40k sample cap must keep a huge body from scanning every script",
            "en",
            resolveNoteDocumentLanguage(longEnglishWithJapaneseTail, Locale.US)
        )
    }

    @Test
    fun explicitDocumentLanguageWinsOverContentDetection() {
        val doc = buildEditorialNoteHtml(
            rawHtml = "<p>Bonjour tout le monde.</p>",
            isDarkTheme = false,
            isCompactPreview = false,
            usePaperBackground = true,
            strings = strings,
            documentLanguage = "ja",
            systemLocale = Locale.US
        )

        assertTrue(doc.contains("<html lang=\"ja\">"))
        assertFalse(doc.contains("<html lang=\"en\">"))
    }

    @Test
    fun fontScaleClampsAtBothEndsOfTheSupportedRange() {
        assertEquals(50, noteWebViewTextZoomPercent(0.4f))
        assertEquals(50, noteWebViewTextZoomPercent(0.01f))
        assertEquals(150, noteWebViewTextZoomPercent(1.5f))
        assertEquals(300, noteWebViewTextZoomPercent(3.5f))
        assertEquals(300, noteWebViewTextZoomPercent(10f))
    }

    @Test
    fun languageTagValidationAcceptsScriptSubtagsAndRejectsMalformedOnes() {
        assertEquals("zh-Hans-CN", normalizeNoteLanguageTag("zh-Hans-CN"))
        assertEquals("sr-Latn-RS", normalizeNoteLanguageTag("sr-Latn-RS"))
        assertEquals("de-DE", normalizeNoteLanguageTag(" de-DE "))
        assertEquals(null, normalizeNoteLanguageTag("x-private"))
        assertEquals(null, normalizeNoteLanguageTag("en--US"))
        assertEquals(null, normalizeNoteLanguageTag("zh_CN"))
    }

    @Test
    fun webViewAppliesTheResolvedTextZoomAndFullReaderPassesTheScale() {
        val source = noteWebViewSource()

        assertTrue(
            "the factory must seed WebSettings.textZoom from the resolved scale",
            source.contains("textZoom = textZoomPercent")
        )
        assertTrue(
            "the factory must remember the zoom it seeded so update() does not re-apply it",
            source.contains("holder.lastTextZoomPercent = textZoomPercent")
        )
        assertTrue(
            "a font-scale change while the WebView lives must re-apply the zoom",
            source.contains("webView.settings.textZoom = textZoomPercent")
        )
        assertTrue(
            "NoteWebView reads the system scale when the host does not pass one",
            source.contains("fontScale ?: LocalDensity.current.fontScale")
        )
        assertTrue(
            "the full-screen reader must pass its system font scale explicitly",
            source.contains("fontScale = fontScale")
        )
    }
}
