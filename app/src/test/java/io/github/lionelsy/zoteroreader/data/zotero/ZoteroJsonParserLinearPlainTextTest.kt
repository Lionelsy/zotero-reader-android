package io.github.lionelsy.zoteroreader.data.zotero

import kotlinx.serialization.builtins.serializer
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertSame
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Wave 2a red-existing + green-guard tests for the linear note-HTML plain-text scanner (P2-28).
 *
 * Baseline-compilable on purpose: only baseline `ZoteroJsonParser` symbols are referenced
 * (`htmlToPlainText(String)`, `plainTextOfNoteHtml(String)`, `parseItemsBatch(String)`,
 * `parseItemsBatch(String, (String) -> String)`, `stripInlineBase64DataUris(String)`, `json`).
 * Methods marked RED in DESIGN-A §6.2.1 fail on baseline and pass after the linear scanner lands;
 * the rest are green-guards that must stay green.
 */
class ZoteroJsonParserLinearPlainTextTest {

    private fun assertPlainText(input: String, expected: String) {
        assertEquals("htmlToPlainText mismatch for input", expected, ZoteroJsonParser.htmlToPlainText(input))
        assertEquals("plainTextOfNoteHtml mismatch for input", expected, ZoteroJsonParser.plainTextOfNoteHtml(input))
    }

    private fun noteRecordJson(key: String, html: String): String =
        "{\"key\":\"$key\",\"version\":1,\"data\":{\"key\":\"$key\",\"version\":1,\"itemType\":\"note\",\"note\":${ZoteroJsonParser.json.encodeToString(String.serializer(), html)}}}"

    private fun noteJson(key: String, html: String): String = "[" + noteRecordJson(key, html) + "]"

    @Test
    fun r1BareLessThan() {
        val inputs = listOf(
            "x < 0.05 and y > 2",
            "a<3 and b>4",
            "a < b > c",
            "1 < 2 > 0"
        )
        for (input in inputs) {
            assertPlainText(input, input)
        }
    }

    @Test
    fun r2UnclosedScript() {
        assertPlainText("<p>a</p><script>alert(1)", "a")
        assertPlainText("a<script>never closed</scriptx>", "a")
    }

    @Test
    fun r3UnclosedStyle() {
        assertPlainText("<p>a</p><style>.x{color:red}", "a")
        assertPlainText("a<style>.x", "a")
    }

    @Test
    fun r4UnclosedComment() {
        assertPlainText("a<!-- hidden > b", "a")
        assertPlainText("a<!-- hidden", "a")
        assertPlainText("<!--", "")
        assertPlainText("<!-- x -->", "")
        assertPlainText("a<!-", "a<!-")
    }

    @Test
    fun r5LooseScriptEndTag() {
        assertPlainText("a<script>x</script >b", "ab")
        assertPlainText("a<style>x</style >b", "ab")
        assertPlainText("a<script>x</script\t>b", "ab")
        assertPlainText("a<script>x</script\n>b", "ab")
        assertPlainText("a<script>x</scripty>b", "a")
    }

    @Test
    fun r6QuotedGreaterThan() {
        assertPlainText("<a title=\"x>y\">T</a>", "T")
        assertPlainText("<p title=\"x>y\">T</p>", "T")
        assertPlainText("<a title='x>y<z'>T</a>", "T")
        assertPlainText("<div data-a='1>2' data-b=\"3>4\">Z</div>", "Z")
    }

    @Test
    fun r7UnclosedQuotedTag() {
        assertPlainText("x<a href=\"q>y", "x<a href=\"q>y")
        assertPlainText("<a title=\"unterminated>after", "<a title=\"unterminated>after")
        assertPlainText("a <b attr='x>y", "a <b attr='x>y")
    }

    @Test
    fun d9BareLtFrozenForms() {
        assertPlainText("a< >b", "a< >b")
        assertPlainText("a</1>b", "a</1>b")
        assertPlainText("a</>b", "a</>b")
        assertPlainText("a<中>b", "a<中>b")
    }

    @Test
    fun d4RawTextNameBoundaries() {
        assertPlainText("<script-defer>a</script>b", "ab")
        assertPlainText("<script=1>a</script>b", "ab")
        assertPlainText("<style-defer>a</style>b", "ab")
        assertPlainText("<scriptx>a</script>b", "ab")
        assertPlainText("<script\t>a</script>b", "b")
        assertPlainText("<scriptx>a</scriptx>b", "ab")
    }

    @Test
    fun e1NonOomErrorPropagatesFromStripLambda() {
        val boom = AssertionError("boom")
        val json = noteJson("K1", "<p>x</p>")
        val thrown = assertThrows(AssertionError::class.java) {
            ZoteroJsonParser.parseItemsBatch(json) { throw boom }
        }
        assertSame(boom, thrown)
    }

    @Test
    fun r9ScriptRealCloseTagGuard() {
        assertPlainText("a<script>var s=\"</script>\";x()</script>b", "a\";x()b")
        assertPlainText("a<script>1</scriptx>2</script>b", "ab")
        assertPlainText("a<script/>b</script>c", "ac")
        assertPlainText("a<script>1</script>2</script>3", "a23")
    }

    @Test
    fun scriptStyleCommentClosedGuard() {
        assertPlainText("<p>a</p><script>alert(1)</script><p>b</p>", "a\nb")
        assertPlainText("a<style>x{}</style>b", "ab")
        assertPlainText("a<script type=\"text/javascript\">x</script>b", "ab")
        assertPlainText("a<SCRIPT>x</SCRIPT>b", "ab")
    }

    @Test
    fun commentEdgeForms() {
        assertPlainText("a<!-- x -->b", "ab")
        assertPlainText("a<!-- x --!>b", "ab")
        assertPlainText("a<!---->b", "ab")
        assertPlainText("a<!-->b", "ab")
        assertPlainText("a<!--->b", "ab")
        assertPlainText("a<!----!>b", "ab")
        assertPlainText("a<!-- x -- y -->b", "ab")
        assertPlainText("a<!-- x -- y", "a")
    }

    @Test
    fun brHrShapeBoundaries() {
        assertPlainText("a<br>b", "a\nb")
        assertPlainText("a<br/>b", "a\nb")
        assertPlainText("a<br />b", "a\nb")
        assertPlainText("a<BR>b", "a\nb")
        assertPlainText("a<br\t/>b", "a\nb")
        assertPlainText("a<br\n>b", "a\nb")
        assertPlainText("a<br\u000B>b", "a\nb")
        assertPlainText("a<br\u000C>b", "a\nb")
        assertPlainText("a<hr>b", "a\nb")
        assertPlainText("a<hr />b", "a\nb")
        assertPlainText("a<br class=\"x\">b", "ab")
        assertPlainText("a<hr class=\"x\">b", "ab")
        assertPlainText("a<br/ >b", "ab")
        assertPlainText("a<br//>b", "ab")
        assertPlainText("a<br-x>b", "ab")
        assertPlainText("a<br><br>b", "a\nb")
        assertPlainText("a<hr/><hr/>b", "a\nb")
        assertPlainText("a<br\u00A0>b", "ab")
    }

    @Test
    fun blockAndTableGuard() {
        assertPlainText("<p>a</p><p>b</p>", "a\nb")
        assertPlainText("<ul><li>one</li><li>two</li></ul>", "one\ntwo")
        assertPlainText("<h2>t</h2><blockquote>q</blockquote><table><tr><td>c</td></tr></table>", "t\nq\nc")
        assertPlainText("<table><tr><td>a</td><td>b</td></tr></table>", "a b")
        assertPlainText("<td>a</td></td><td>b</td>", "a b")
        assertPlainText("<td>a<td>b", "ab")
        assertPlainText("<th>a</th><th>b</th>", "a b")
        assertPlainText("<tr><td>a</td></tr>", "a")
    }

    @Test
    fun blockTagBoundaries() {
        assertPlainText("<p-x>a</p>", "a")
        assertPlainText("<p.x>a</p>", "a")
        assertPlainText("<p:foo>a</p>", "a")
        assertPlainText("<p中文>a</p>", "a")
        assertPlainText("<p1>a</p1>b", "ab")
        assertPlainText("<table2>a</table2>b", "ab")
        assertPlainText("<table>a</table>b", "a\nb")
        assertPlainText("<p_x>a</p>", "a")
        assertPlainText("<p_x>a</p1>b", "ab")
        assertPlainText("<p/>a", "a")
        assertPlainText("</p >a", "a")
        assertPlainText("<div id=\"x\">a</div>b", "a\nb")
        assertPlainText("<pre>a</pre>b", "a\nb")
        assertPlainText("<section>a</section>b", "a\nb")
        assertPlainText("<article>a</article>", "a")
        assertPlainText("<header>a</header><footer>b</footer>", "a\nb")
        assertPlainText("<ol><li>x</li></ol>", "x")
        assertPlainText("<blockquote>q</blockquote>", "q")
        assertPlainText("<tr>a</tr>", "a")
    }

    @Test
    fun g1Blocks() {
        assertPlainText("<p>a</p><p>b</p>", "a\nb")
        assertPlainText("<ul><li>one</li><li>two</li></ul>", "one\ntwo")
        assertPlainText("<h2>t</h2><blockquote>q</blockquote><table><tr><td>c</td></tr></table>", "t\nq\nc")
    }

    @Test
    fun g2BrHrGuard() {
        assertPlainText("a<br>b<br/>c<br />d<BR>e", "a\nb\nc\nd\ne")
        assertPlainText("a<hr>b", "a\nb")
        assertPlainText("a<br class=\"x\">b", "ab")
        assertPlainText("a<hr class=\"x\">b", "ab")
        assertPlainText("a<br/ >b", "ab")
        assertPlainText("a<br//>b", "ab")
        assertPlainText("a<br\t/>b", "a\nb")
        assertPlainText("a<br><br>b", "a\nb")
    }

    @Test
    fun g4Newlines() {
        assertPlainText("<pre>a\n\n\nb</pre>", "a\nb")
        assertPlainText("a\r\nb\rc", "a\nb\nc")
        assertPlainText("a&#13;&#10;b", "a\nb")
    }

    @Test
    fun g5Entities() {
        val loneHighSurrogate = String(charArrayOf(0xD800.toChar()))
        assertPlainText(
            "&ge; &alpha; &amp;lt; &unknown; &#x2728; &#xD800; &#99999999999999;",
            "≥ α &lt; &unknown; ✨ $loneHighSurrogate &#99999999999999;"
        )
        assertPlainText("&lt;p&gt;x&lt;/p&gt;", "<p>x</p>")
        assertPlainText("a&nbsp;b", "a b")
        assertPlainText("a&#160;b", "a b")
        assertPlainText("a&#8203;b", "a b")
        assertPlainText("a&#65279;b", "a b")
        assertPlainText("&nbsp;", "")
    }

    @Test
    fun g6ScanLimit() {
        assertPlainText(" ".repeat(500_000) + "a", "")
        assertPlainText(" ".repeat(499_999) + "a", "a")
        assertPlainText("a".repeat(500_000), "a".repeat(200_000))
        // Surrogate-pair boundary: the 500,000-code-unit scan window ends after the high
        // surrogate, which must be preserved as-is rather than completed or dropped.
        assertEquals(
            "a\uD83D",
            ZoteroJsonParser.plainTextOfNoteHtml("<x>".repeat(166_666) + "a\uD83D\uDE00z")
        )
    }

    @Test
    fun g7Utf8ByteTruncation() {
        val outputs = listOf(
            "a".repeat(200_001) to "a".repeat(200_000),
            "世".repeat(70_000) to "世".repeat(66_666),
            "😀".repeat(60_000) to "😀".repeat(50_000),
            "a".repeat(199_999) + "😀" to "a".repeat(199_999)
        )
        for ((input, expected) in outputs) {
            val fromHtml = ZoteroJsonParser.htmlToPlainText(input)
            val fromStripped = ZoteroJsonParser.plainTextOfNoteHtml(input)
            assertEquals(expected, fromHtml)
            assertEquals(expected, fromStripped)
            assertFalse("truncation must not emit U+FFFD", fromHtml.contains('\uFFFD'))
            assertFalse("truncation must not emit U+FFFD", fromStripped.contains('\uFFFD'))
        }
    }

    @Test
    fun g8BareLtGuards() {
        assertPlainText("a<>b", "a<>b")
        assertPlainText("a < b", "a < b")
        assertPlainText("a<b>", "a")
        assertPlainText("a<b c", "a<b c")
        assertPlainText("a<", "a<")
        assertPlainText("<b>a</b>", "a")
        assertPlainText("a<b >c</b>", "ac")
    }

    @Test
    fun g9Declarations() {
        assertPlainText("a<!DOCTYPE html>b", "ab")
        assertPlainText("a<![CDATA[x > y]]>b", "a y]]>b")
        assertPlainText("a<?xml version=\"1.0\"?>b", "ab")
        assertPlainText("a<!doctype html>b", "ab")
    }

    @Test
    fun declarationUnclosedLiteral() {
        assertPlainText("a<!DOCTYPE html", "a<!DOCTYPE html")
        assertPlainText("a<?xml version=\"1.0\"", "a<?xml version=\"1.0\"")
        assertPlainText("a<![CDATA[x", "a<![CDATA[x")
    }

    @Test
    fun d3QuoteAwareBoundaries() {
        // GUARD rows: baseline already green.
        assertPlainText("<a title=\"a'b\">T</a>", "T")
        assertPlainText("<a title='a\"b'>T</a>", "T")
        assertPlainText("<a title=\"\">T</a>", "T")
        assertPlainText("<a title=\"a\" data-x=\"b\">T</a>", "T")
        // RED rows: baseline keeps the quoted '>' fragment.
        assertPlainText("<p title=\"a>b\">T</p>", "T")
        assertPlainText("<a title=\"x>y\">T</a>tail", "Ttail")
        assertPlainText("<a title=\"x>y\">T", "T")
        assertPlainText("<a title=\"x>y", "<a title=\"x>y")
    }

    @Test
    fun parseItemsBatchClaudeNoteGuard() {
        val noteHtml = "<div data-schema-version=\"9\">" +
            "<h1>Claude 论文精读：Adaptive Notes</h1>" +
            "<p><strong>核心亮点</strong>：单遍扫描 &amp; 实体 &lt;tag&gt; 保留。</p>" +
            "<p>收录&nbsp;提示</p>" +
            "<script>alert('ignore')</script>" +
            "<style>.hidden { color: red; }</style>" +
            "<!-- comment to hide -->" +
            "<pre><code>code &lt;loop&gt;\nline2</code></pre>" +
            "<ul><li>第一点</li><li>第二点<br>续行</li></ul>" +
            "<img src=\"data:image/png;base64," + "A".repeat(64) + "\" alt=\"diagram\" />" +
            "</div>"
        val expectedPlainText = listOf(
            "Claude 论文精读：Adaptive Notes",
            "核心亮点：单遍扫描 & 实体 <tag> 保留。",
            "收录 提示",
            "code <loop>",
            "line2",
            "第一点",
            "第二点",
            "续行"
        ).joinToString("\n")
        val json = noteJson("CLAUDE1", noteHtml)
        var stripCalls = 0
        val batch = ZoteroJsonParser.parseItemsBatch(json) { html ->
            stripCalls++
            ZoteroJsonParser.stripInlineBase64DataUris(html)
        }
        assertTrue("failed: ${batch.failedParseKeys}", batch.failedParseKeys.isEmpty())
        val note = batch.notes.single()
        assertEquals(expectedPlainText, note.plainText)
        assertEquals("Claude 论文精读：Adaptive Notes", note.title)
        assertFalse(note.plainText.contains("AAAA".repeat(16)))
        assertEquals("parseNote must call the injected strip exactly once", 1, stripCalls)
    }

    @Test
    fun r10EndToEndBatch() {
        val json = "[" +
            noteRecordJson("K1", "<p>a</p><script>alert(1)") + "," +
            noteRecordJson("K2", "<p>x < 0.05 and y > 2</p>") +
            "]"
        val batch = ZoteroJsonParser.parseItemsBatch(json, ZoteroJsonParser::stripInlineBase64DataUris)
        assertTrue("failed: ${batch.failedParseKeys}", batch.failedParseKeys.isEmpty())
        assertEquals(2, batch.notes.size)
        val byKey = batch.notes.associateBy { it.key }
        val k1 = byKey.getValue("K1")
        val k2 = byKey.getValue("K2")
        assertEquals("a", k1.plainText)
        assertFalse(k1.plainText.contains("alert"))
        assertEquals("x < 0.05 and y > 2", k2.plainText)
    }
}
