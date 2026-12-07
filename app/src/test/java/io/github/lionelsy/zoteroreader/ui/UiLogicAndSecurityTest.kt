package io.github.lionelsy.zoteroreader.ui

import io.github.lionelsy.zoteroreader.ResourceFileAppStrings
import io.github.lionelsy.zoteroreader.data.db.CollectionEntity
import io.github.lionelsy.zoteroreader.data.db.CollectionItemMembership
import io.github.lionelsy.zoteroreader.data.db.CollectionWithCount
import io.github.lionelsy.zoteroreader.ui.detail.NOTE_MONO_FONT_STACK
import io.github.lionelsy.zoteroreader.ui.detail.NOTE_SANS_FONT_STACK
import io.github.lionelsy.zoteroreader.ui.detail.NOTE_SERIF_FONT_STACK
import io.github.lionelsy.zoteroreader.ui.detail.buildEditorialNoteHtml
import io.github.lionelsy.zoteroreader.ui.detail.compactPreviewOverflows
import io.github.lionelsy.zoteroreader.ui.detail.escapeHtml
import io.github.lionelsy.zoteroreader.ui.detail.filterSafeInlineStyle
import io.github.lionelsy.zoteroreader.ui.detail.formatAnnotationPageHint
import io.github.lionelsy.zoteroreader.ui.detail.formatAnnotationTypeLabel
import io.github.lionelsy.zoteroreader.ui.detail.isSafeNoteExternalNavigationUrl
import io.github.lionelsy.zoteroreader.ui.detail.sanitizeNoteHtml
import io.github.lionelsy.zoteroreader.ui.detail.shouldAllowNoteSubresource
import io.github.lionelsy.zoteroreader.ui.pdf.resolveAnnotationPageIndex
import io.github.lionelsy.zoteroreader.ui.sidebar.UiCopy
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.time.Instant
import java.time.ZoneId

class UiLogicAndSecurityTest {

    private val strings = ResourceFileAppStrings()

    @Test
    fun sanitizeNoteHtml_stripsMetaRefreshLinksImportsAndInlineHandlers() {
        val hostile = """
            <meta http-equiv="refresh" content="0;url=https://evil.example/phish">
            <link rel="stylesheet" href="https://evil.example/track.css">
            <base href="https://evil.example/">
            <style>@import url("https://evil.example/a.css"); body { background: url(https://evil.example/px.gif); }</style>
            <script>alert(1)</script>
            <p onclick="steal()">Valid academic note</p>
        """.trimIndent()

        val cleaned = sanitizeNoteHtml(hostile, strings = strings)
        assertFalse(cleaned.contains("<meta", ignoreCase = true))
        assertFalse(cleaned.contains("<link", ignoreCase = true))
        assertFalse(cleaned.contains("<base", ignoreCase = true))
        assertFalse(cleaned.contains("@import", ignoreCase = true))
        assertFalse(cleaned.contains("https://evil.example/px.gif", ignoreCase = true))
        assertFalse(cleaned.contains("<script", ignoreCase = true))
        assertFalse(cleaned.contains("onclick", ignoreCase = true))
        assertTrue(cleaned.contains("Valid academic note"))
    }

    @Test
    fun shouldAllowNoteSubresource_allowsMainFrameDataUrlButBlocksEveryRemoteSubresource() {
        // Regression: loadDataWithBaseURL surfaces the main frame as an internal `data:` URL on
        // several Chromium/WebView builds. An exact-match check against the synthetic base URL
        // returned HTTP 403 and the note rendered net::ERR_HTTP_RESPONSE_CODE_FAILURE instead.
        assertTrue(shouldAllowNoteSubresource("data:text/html;charset=utf-8;base64,PGh0bWw+", isForMainFrame = true))
        assertTrue(shouldAllowNoteSubresource("https://zoterood.local/", isForMainFrame = true))
        assertTrue(shouldAllowNoteSubresource("about:blank", isForMainFrame = true))

        // Subresources stay locked down: remote trackers, scripts, fonts and SVG are all blocked.
        assertFalse(shouldAllowNoteSubresource("https://evil.example/px.gif", isForMainFrame = false))
        assertFalse(shouldAllowNoteSubresource("https://zoterood.local/", isForMainFrame = false))
        assertFalse(shouldAllowNoteSubresource("data:text/html;charset=utf-8;base64,PGh0bWw+", isForMainFrame = false))
        assertFalse(shouldAllowNoteSubresource("data:image/svg+xml;base64,PHN2Zz4=", isForMainFrame = false))
        assertFalse(shouldAllowNoteSubresource("file:///sdcard/secret.pdf", isForMainFrame = false))
        assertFalse(shouldAllowNoteSubresource("javascript:alert(1)", isForMainFrame = false))
        assertFalse(shouldAllowNoteSubresource(null, isForMainFrame = false))
        // Only non-SVG inline images are permitted as subresources.
        assertTrue(shouldAllowNoteSubresource("data:image/png;base64,iVBORw0KGgo=", isForMainFrame = false))
    }

    @Test
    fun escapeHtml_neutralizesHtmlTagsAndQuotes() {
        val raw = """<script>x & "y" 'z'</script>"""
        val escaped = escapeHtml(raw)
        assertFalse(escaped.contains("<script>"))
        assertTrue(escaped.contains("&lt;script&gt;"))
        assertTrue(escaped.contains("&amp;"))
        assertTrue(escaped.contains("&quot;y&quot;"))
        assertTrue(escaped.contains("&#39;z&#39;"))
    }

    @Test
    fun buildEditorialNoteHtml_allowsZoomInFullReaderAndUsesAndroidFontStacks() {
        val fullDoc = buildEditorialNoteHtml(
            rawHtml = "<h1>Title</h1><p>Body</p>",
            isDarkTheme = false,
            isCompactPreview = false,
            usePaperBackground = true,
            strings = strings
        )
        assertTrue(fullDoc.contains("user-scalable=yes"))
        assertTrue(fullDoc.contains("Noto Serif"))
        assertTrue(fullDoc.contains("Noto Sans CJK SC"))

        val compactDoc = buildEditorialNoteHtml(
            rawHtml = "<p>Preview</p>",
            isDarkTheme = true,
            isCompactPreview = true,
            usePaperBackground = false,
            strings = strings
        )
        assertTrue(compactDoc.contains("user-scalable=no"))
    }

    @Test
    fun compactPreviewOverflows_reportsOnlyNotesTallerThanTheInlineCap() {
        // 0 means "not measured yet" and must not flash the overflow affordance.
        assertFalse(compactPreviewOverflows(0))
        // 412 + 8 == 420 fits the cap exactly; 413 is the first pixel that clips.
        assertFalse(compactPreviewOverflows(412))
        assertTrue(compactPreviewOverflows(413))
        assertTrue(compactPreviewOverflows(2_000))
    }

    @Test
    fun resolveAnnotationPageIndex_prefersPhysicalSortIndexOverJournalOrRomanPageLabel() {
        // Journal page 1248 on physical page index 2 (3rd page of PDF)
        assertEquals(2, resolveAnnotationPageIndex("00002|000120|00045", "1248"))
        // Roman numeral page label "iv" on physical page index 3
        assertEquals(3, resolveAnnotationPageIndex("00003|000010|00001", "iv"))
        // Physical page 0 (cover / page 1)
        assertEquals(0, resolveAnnotationPageIndex("00000|000000|00000", "i"))
        // Empty sortIndex falls back to pageLabel 1-based -> 0-based
        assertEquals(4, resolveAnnotationPageIndex("", "5"))
        // Both invalid -> null
        assertNull(resolveAnnotationPageIndex("", "iv"))
    }

    @Test
    fun formatAnnotationTypeLabel_localizesAllZoteroAnnotationTypes() {
        assertEquals("高亮摘录", formatAnnotationTypeLabel("highlight", strings))
        assertEquals("下划线", formatAnnotationTypeLabel("underline", strings))
        assertEquals("便签", formatAnnotationTypeLabel("note", strings))
        assertEquals("区域截图", formatAnnotationTypeLabel("image", strings))
        assertEquals("手写墨迹", formatAnnotationTypeLabel("ink", strings))
        assertEquals("文本注释", formatAnnotationTypeLabel("text", strings))
        assertEquals("批注", formatAnnotationTypeLabel("unknown_future_type", strings))
    }

    @Test
    fun buildVisibleCollectionTree_breaksMutualCycleSoBothCollectionsStayVisible() {
        val cyclicEntries = listOf(
            CollectionWithCount(
                collection = CollectionEntity(key = "CYC_A", name = "Alpha", parentKey = "CYC_B"),
                directItemCount = 3
            ),
            CollectionWithCount(
                collection = CollectionEntity(key = "CYC_B", name = "Beta", parentKey = "CYC_A"),
                directItemCount = 5
            )
        )

        val cyclicMemberships = listOf(
            CollectionItemMembership("CYC_A", "A_1"),
            CollectionItemMembership("CYC_A", "A_2"),
            CollectionItemMembership("CYC_A", "A_3"),
            CollectionItemMembership("CYC_B", "B_1"),
            CollectionItemMembership("CYC_B", "B_2"),
            CollectionItemMembership("CYC_B", "B_3"),
            CollectionItemMembership("CYC_B", "B_4"),
            CollectionItemMembership("CYC_B", "B_5")
        )

        val collapsedNodes = MainViewModel.buildVisibleCollectionTree(
            entries = cyclicEntries,
            expandedKeys = emptySet(),
            memberships = cyclicMemberships
        )
        assertEquals("Cycle root must become visible at top level", 1, collapsedNodes.size)
        assertEquals(8, collapsedNodes.single().recursiveItemCount)
        assertTrue(collapsedNodes.single().hasChildren)

        val expandedNodes = MainViewModel.buildVisibleCollectionTree(
            entries = cyclicEntries,
            expandedKeys = setOf("CYC_A", "CYC_B"),
            memberships = cyclicMemberships
        )
        assertEquals("Both cyclic collections must be visible when expanded", setOf("CYC_A", "CYC_B"), expandedNodes.map { it.collection.key }.toSet())
    }

    @Test
    fun buildVisibleCollectionTree_countsPapersSharedByParentAndChildOnce() {
        val entries = listOf(
            CollectionWithCount(
                collection = CollectionEntity(key = "OVL_A", name = "Alpha"),
                directItemCount = 5
            ),
            CollectionWithCount(
                collection = CollectionEntity(key = "OVL_B", name = "Beta", parentKey = "OVL_A"),
                directItemCount = 7
            )
        )
        // A holds three papers of its own and the two it shares with B; B holds those two plus
        // five of its own. A's badge is the union (3 + 2 + 5 = 10), not the sum 5 + 7 = 12.
        val memberships = listOf(
            CollectionItemMembership("OVL_A", "A_1"),
            CollectionItemMembership("OVL_A", "A_2"),
            CollectionItemMembership("OVL_A", "A_3"),
            CollectionItemMembership("OVL_A", "SHARED_1"),
            CollectionItemMembership("OVL_A", "SHARED_2"),
            CollectionItemMembership("OVL_B", "SHARED_1"),
            CollectionItemMembership("OVL_B", "SHARED_2"),
            CollectionItemMembership("OVL_B", "B_1"),
            CollectionItemMembership("OVL_B", "B_2"),
            CollectionItemMembership("OVL_B", "B_3"),
            CollectionItemMembership("OVL_B", "B_4"),
            CollectionItemMembership("OVL_B", "B_5")
        )

        val nodes = MainViewModel.buildVisibleCollectionTree(
            entries = entries,
            expandedKeys = setOf("OVL_A"),
            memberships = memberships
        )

        val parent = nodes.single { it.collection.key == "OVL_A" }
        val child = nodes.single { it.collection.key == "OVL_B" }
        assertEquals(5, parent.directItemCount)
        assertEquals(10, parent.recursiveItemCount)
        assertEquals(7, child.directItemCount)
        assertEquals(7, child.recursiveItemCount)
    }

    @Test
    fun buildVisibleCollectionTree_withoutMemberships_countsNoBadgeItems() {
        val entries = listOf(
            CollectionWithCount(
                collection = CollectionEntity(key = "EMPTY_A", name = "Alpha"),
                directItemCount = 5
            ),
            CollectionWithCount(
                collection = CollectionEntity(key = "EMPTY_B", name = "Beta", parentKey = "EMPTY_A"),
                directItemCount = 7
            )
        )

        // The membership flow can emit before the pair rows are read (or fail); the tree must
        // still render, with no recursive badge instead of reusing the direct counts.
        val nodes = MainViewModel.buildVisibleCollectionTree(
            entries = entries,
            expandedKeys = setOf("EMPTY_A"),
            memberships = emptyList()
        )

        val parent = nodes.single { it.collection.key == "EMPTY_A" }
        val child = nodes.single { it.collection.key == "EMPTY_B" }
        assertEquals(5, parent.directItemCount)
        assertEquals(0, parent.recursiveItemCount)
        assertEquals(7, child.directItemCount)
        assertEquals(0, child.recursiveItemCount)
    }

    @Test
    fun sanitizeNoteHtml_preservesAcademicTablesHighlightColorsLinksAndCodeBlocks() {
        val academicNote = """
            <h2>Methods</h2>
            <table>
                <thead><tr><th>Model</th><th>Score</th></tr></thead>
                <tbody><tr><td style="background-color: rgb(255, 243, 176);">BERT</td><td>0.91</td></tr></tbody>
            </table>
            <blockquote><p>Key insight</p></blockquote>
            <pre><code class="language-python">def f(x):
    return x &lt; 2</code></pre>
            <img alt="" data-attachment-key="ABCD1234" width="1265" height="365">
            <p><span class="math">x</span></p>
            <pre class="math">y</pre>
            <p>See <a href="https://example.org/paper">the paper</a> or <a href="mailto:author@example.org">email</a>.</p>
            <p><span style="color: rgb(31, 31, 31); background-color: rgb(255, 243, 176);">highlight</span></p>
        """.trimIndent()

        val cleaned = sanitizeNoteHtml(academicNote, strings = strings)
        assertEquals("Sanitization must converge in one pass for second runs", cleaned, sanitizeNoteHtml(cleaned, strings = strings))
        assertTrue(cleaned.contains("<table>"))
        assertTrue(cleaned.contains("<th>Model</th>"))
        assertTrue(cleaned.contains("background-color:rgb(255, 243, 176)"))
        assertTrue(cleaned.contains("<blockquote>"))
        assertTrue(cleaned.contains("<code class=\"language-python\">"))
        assertTrue(cleaned.contains("return x &lt; 2"))
        assertTrue(cleaned.contains("data-attachment-key=\"ABCD1234\""))
        assertTrue(cleaned.contains("class=\"math\""))
        assertTrue(cleaned.contains("href=\"https://example.org/paper\""))
        assertTrue(cleaned.contains("href=\"mailto:author@example.org\""))
        assertTrue(cleaned.contains("color:rgb(31, 31, 31)"))

        // Table layout declarations that real Zotero notes carry inline survive; positioning
        // tricks that could be abused for clickjacking do not.
        val tableStyle = filterSafeInlineStyle(
            "border-collapse: collapse; margin-left: 1em; position: fixed; opacity: 0.4; color: red"
        )
        assertTrue(tableStyle.contains("border-collapse:collapse"))
        assertTrue(tableStyle.contains("margin-left:1em"))
        assertTrue(tableStyle.contains("color:red"))
        assertFalse(tableStyle.contains("position"))
        assertFalse(tableStyle.contains("opacity"))
    }

    @Test
    fun sanitizeNoteHtml_writesTheNormalizedHrefAndDropsEncodedHeaderInjections() {
        val cleaned = sanitizeNoteHtml(
            """
            <p><a href="mailto:author @example.org">spaced address</a></p>
            <p><a href="mailto:a%0d%0aBcc:evil@example.org">injected header</a></p>
            <p><a href="mailto:author@example.org?subject=Paper%20request">encoded subject</a></p>
            """.trimIndent(),
            strings = strings
        )
        assertTrue(
            "the stored href must be the normalized one the click gate validated",
            cleaned.contains("href=\"mailto:author@example.org\"")
        )
        assertFalse(
            "an encoded CRLF in the address must not reach the mail intent",
            cleaned.contains("Bcc")
        )
        assertTrue(
            "an encoded space in a subject is legitimate and stays",
            cleaned.contains("href=\"mailto:author@example.org?subject=Paper%20request\"")
        )
    }

    @Test
    fun sanitizeNoteHtml_doesNotTreatProseThatLooksLikeAttributesAsMarkup() {
        // Regression: the attribute regexes used to run on the whole document, so a note whose
        // text said "action = verify" lost that fragment as if it were an HTML attribute.
        val prose = """
            <p>Please action = verify and background = none before you submit.</p>
            <p>src = dataset.csv; poster = figure.png</p>
            <p>Compare a < b and action = c > d in the results.</p>
        """.trimIndent()

        val cleaned = sanitizeNoteHtml(prose, strings = strings)
        assertTrue(cleaned.contains("action = verify"))
        assertTrue(cleaned.contains("background = none"))
        assertTrue(cleaned.contains("src = dataset.csv"))
        assertTrue(cleaned.contains("poster = figure.png"))
        assertTrue(cleaned.contains("a < b and action = c > d"))
    }

    @Test
    fun sanitizeNoteHtml_stillStripsDangerousAttributesAndUrlsInsideRealTags() {
        val hostile = """
            <p>action = keep me</p>
            <img src="https://track.example/x.png" onerror="alert(1)" style="position:fixed;color:red">
            <a href="javascript:alert(1)">x</a>
            <svg onload="alert(1)"></svg>
        """.trimIndent()

        val cleaned = sanitizeNoteHtml(hostile, strings = strings)
        assertTrue(cleaned.contains("action = keep me"))
        assertFalse(cleaned.contains("onerror", ignoreCase = true))
        assertFalse(cleaned.contains("track.example", ignoreCase = true))
        assertFalse(cleaned.contains("javascript:", ignoreCase = true))
        assertFalse(cleaned.contains("position", ignoreCase = true))
        assertFalse(cleaned.contains("<svg", ignoreCase = true))
        assertTrue(cleaned.contains("color:red"))
    }

    @Test
    fun sanitizeNoteHtml_darkThemeRepairsInvisibleAuthorColorsButKeepsHighlightTints() {
        val note = """
            <p><span style="color: rgb(16, 24, 40);">dark prose</span></p>
            <p><span style="background-color: rgb(255, 243, 176); color: rgb(31, 31, 31);">highlight</span></p>
            <p><span style="background-color: rgb(255, 255, 255); color: rgb(31, 31, 31);">white block</span></p>
        """.trimIndent()

        val dark = sanitizeNoteHtml(note, darkTheme = true, strings = strings)
        assertFalse(dark.contains("rgb(16, 24, 40)"))
        assertTrue(dark.contains("background-color:rgb(255, 243, 176)"))
        assertTrue(dark.contains("color:#181A1F"))
        assertFalse(dark.contains("background-color:rgb(255, 255, 255)"))
        assertFalse(dark.contains("color:rgb(31, 31, 31)"))

        // Light mode keeps the author's colors exactly as Zotero stored them.
        val light = sanitizeNoteHtml(note, strings = strings)
        assertTrue(light.contains("color:rgb(16, 24, 40)"))
        assertTrue(light.contains("color:rgb(31, 31, 31)"))
        assertTrue(light.contains("background-color:rgb(255, 255, 255)"))
    }

    @Test
    fun buildEditorialNoteHtml_usesAndroidResolvableFontStacksAndTableRules() {
        val doc = buildEditorialNoteHtml(
            rawHtml = """<table><tr><td>1</td></tr></table><pre><code>x</code></pre><span class="math">x</span>""",
            isDarkTheme = false,
            isCompactPreview = false,
            usePaperBackground = true,
            strings = strings
        )
        assertTrue(doc.contains(NOTE_SANS_FONT_STACK))
        assertTrue(doc.contains(NOTE_SERIF_FONT_STACK))
        assertTrue(doc.contains(NOTE_MONO_FONT_STACK))
        assertTrue(doc.contains("border-collapse: collapse"))
        assertTrue(doc.contains("span.math"))
        assertTrue(doc.contains("pre.math"))

        // Chromium only resolves registered families; the generic anchor must stay last.
        assertTrue(NOTE_SANS_FONT_STACK.endsWith("sans-serif"))
        assertTrue(NOTE_SERIF_FONT_STACK.endsWith("serif"))
        assertTrue(NOTE_MONO_FONT_STACK.endsWith("monospace"))
    }

    @Test
    fun formatAnnotationPageHint_mapsPhysicalPageAndKeepsJournalPageLabel() {
        assertEquals("PDF 第 3 页 · 页标 1248", formatAnnotationPageHint("00002|000120|00045", "1248", strings))
        assertEquals("PDF 第 1 页 · 页标 i", formatAnnotationPageHint("00000|000000|00000", "i", strings))
        assertEquals("PDF 第 5 页", formatAnnotationPageHint("", "5", strings))
        assertEquals("PDF 第 2 页", formatAnnotationPageHint("00001", "2", strings))
        assertEquals("页标 iv", formatAnnotationPageHint("", "iv", strings))
        assertNull(formatAnnotationPageHint("", "", strings))
    }

    @Test
    fun dateLabel_convertsZoteroUtcNoteTimestampToLocalCalendarDay() {
        val shanghai = ZoneId.of("Asia/Shanghai")
        val now = Instant.parse("2026-12-02T04:00:00Z").toEpochMilli() // 12:00 in Shanghai
        assertEquals("今天", UiCopy.dateLabel("2026-12-01T20:30:00Z", shanghai, now, strings))
        assertEquals("昨天", UiCopy.dateLabel("2026-11-30T20:30:00Z", shanghai, now, strings))
        assertEquals(
            "2025-12-02",
            UiCopy.dateLabel("2025-12-02T01:00:00Z", shanghai, now, strings)
        )
    }

    @Test
    fun externalUrlPlanKeepsMailtoAndRejectsEveryOtherNonHttpScheme() {
        assertEquals(
            ExternalUrlOpenPlan.Email("mailto:author@example.org"),
            resolveExternalUrlOpenPlan("  mailto:author@example.org  ")
        )
        assertEquals(ExternalUrlOpenPlan.Unsupported, resolveExternalUrlOpenPlan("mailto:"))
        assertEquals(
            ExternalUrlOpenPlan.Unsupported,
            resolveExternalUrlOpenPlan("mailto:author@example.org\nBcc:x@example.org")
        )
        assertEquals(
            ExternalUrlOpenPlan.Web("https://example.org/paper"),
            resolveExternalUrlOpenPlan("https://example.org/paper")
        )
        assertEquals(
            ExternalUrlOpenPlan.Web("https://doi.org/10.1000/x"),
            resolveExternalUrlOpenPlan("10.1000/x")
        )
        assertEquals(
            ExternalUrlOpenPlan.Web("https://doi.org/10.1000/x"),
            resolveExternalUrlOpenPlan("doi:10.1000/x")
        )
        assertEquals(ExternalUrlOpenPlan.Unsupported, resolveExternalUrlOpenPlan("ftp://example.org/paper"))
        assertEquals(ExternalUrlOpenPlan.Unsupported, resolveExternalUrlOpenPlan("javascript:alert(1)"))
        assertEquals(ExternalUrlOpenPlan.Unsupported, resolveExternalUrlOpenPlan("   "))
    }

    @Test
    fun noteClickGateAcceptsMailtoButNoOtherNonHttpScheme() {
        assertTrue(isSafeNoteExternalNavigationUrl("mailto:author@example.org"))
        assertFalse(isSafeNoteExternalNavigationUrl("mailto:"))
        assertFalse(isSafeNoteExternalNavigationUrl("mailto:author@example.org\nBcc:x@example.org"))
        assertFalse(isSafeNoteExternalNavigationUrl("mailto:a%0d%0aBcc:evil@example.org"))
        assertFalse(isSafeNoteExternalNavigationUrl("mailto:a%20@example.org"))
        assertFalse(isSafeNoteExternalNavigationUrl("ftp://example.org/paper"))
        assertFalse(isSafeNoteExternalNavigationUrl("javascript:alert(1)"))
    }
}
