package io.github.lionelsy.zoteroreader.ui.detail

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/**
 * JVM tests for the English layout of the detail pane (device checklist UI-45 #1, UI-46 #1/#5,
 * UI-48 #4; the "English layout risks" entry of the 2026-12-05 bilingual record).
 *
 * Compose layout itself needs a device, so the checks are split in two:
 *
 *  - [DetailSectionHeader]'s inline/stacked decision is a pure function, so it is exercised with
 *    real Roboto advance widths at the app's own text styles. The method (em widths from the font
 *    tables, plus the composables' paddings) is the one `PdfTopBarTitleBudgetTest` already uses;
 *    production measures the same strings at runtime, so these numbers only have to be
 *    representative near the decision.
 *  - The rest (scroll containers, an uncapped failure detail, a growable top-bar row) is a layout
 *    property a plain JVM cannot render; those are pinned at the source level, which fails if the
 *    behaviour is reverted.
 *
 * The English widths come from Roboto 2.001 (`hmtx`): a CJK ideograph is 1 em in the Android CJK
 * fallback, which is how the Chinese sentences are estimated. Text is painted in Medium/SemiBold,
 * estimated 3% wider than Regular.
 */
class DetailEnglishLayoutContractTest {

    // ------------------------------------------------------------------
    // The section-header decision: inline only when the parts fit
    // ------------------------------------------------------------------

    @Test
    fun theEnglishNotesSubtitleIsNotInlinedWhereItUsedToBeTruncated() {
        // 1002dp window -> 400dp three-pane detail -> 360dp content width;
        // 839dp window -> 478dp two-pane detail -> 438dp content width.
        // The old rule (content >= 340dp) inlined both and cut the subtitle to
        // "Tap a title to previ…" (device checklist UI-46 #1).
        for (contentWidthDp in floatArrayOf(360f, 438f)) {
            assertFalse(
                "the 69-character English Notes subtitle does not fit a ${contentWidthDp}dp row",
                inline(contentWidthDp, EN_NOTES, count = 3)
            )
        }
        // A detail wide enough for the whole sentence still shares one row.
        assertTrue(inline(700f, EN_NOTES, count = 3))
    }

    @Test
    fun chineseHeadersKeepTheLayoutTheOldThresholdGaveThem() {
        // The 340dp floor is kept as a floor, so every Chinese header stays exactly where it was:
        // inline at 340dp and above, stacked below.
        for (contentWidthDp in floatArrayOf(340f, 360f, 438f)) {
            assertTrue(
                "Chinese Notes header at ${contentWidthDp}dp must stay inline",
                inline(contentWidthDp, ZH_NOTES, count = 3)
            )
            assertTrue(
                "Chinese PDF header at ${contentWidthDp}dp must stay inline",
                inline(contentWidthDp, ZH_PDF, count = 2)
            )
            assertTrue(
                "Chinese Annotations header at ${contentWidthDp}dp must stay inline",
                inline(contentWidthDp, ZH_ANNOTATIONS, count = 12)
            )
        }
        for (contentWidthDp in floatArrayOf(320f, 300f)) {
            assertFalse(inline(contentWidthDp, ZH_NOTES, count = 3))
            assertFalse(inline(contentWidthDp, ZH_PDF, count = 2))
            assertFalse(inline(contentWidthDp, ZH_ANNOTATIONS, count = 12))
        }
    }

    @Test
    fun theShorterEnglishSectionHeadersStillInlineWhereTheyFit() {
        // These two were inline before and stay inline: measuring must not push every English
        // header onto its own line, only the ones that do not fit.
        assertTrue(inline(360f, EN_PDF, count = 2))
        assertTrue(inline(438f, EN_PDF, count = 2))
        assertTrue(inline(360f, EN_ANNOTATIONS, count = 12))
        assertTrue(inline(438f, EN_ANNOTATIONS, count = 12))
    }

    @Test
    fun theHeaderDecisionMeasuresEveryPartAtTheCurrentFontScale() {
        val header = blockBetween(
            HEADER_START,
            "@Composable\ninternal fun SectionTitleWithCount("
        )
        assertTrue(
            "the header must measure its parts, not decide from the width alone",
            header.contains("rememberTextMeasurer()")
        )
        assertTrue(
            "the measured widths must feed one decision function",
            header.contains("detailSectionHeaderFitsInline(")
        )
        assertTrue(
            "the subtitle width must be measured without wrapping",
            header.contains("softWrap = false")
        )
        assertFalse(
            "the old width-only threshold must no longer decide on its own",
            header.contains("maxWidth >= 340.dp")
        )
    }

    @Test
    fun aStackedSubtitleIsShownInFull() {
        val header = blockBetween(
            HEADER_START,
            "@Composable\ninternal fun SectionTitleWithCount("
        )
        assertFalse(
            "the stacked subtitle must not be capped at two lines: at 200% text the English " +
                "sentence needs three",
            header.contains("maxLines = 2")
        )
    }

    // ------------------------------------------------------------------
    // The PDF attachment card: status and failure text
    // ------------------------------------------------------------------

    @Test
    fun theAttachmentStatusLineNeverHardClipsItsEnglishLabel() {
        val card = pdfAttachmentCard()
        for (id in listOf(
            "R.string.reader_item_detail_cached_with_size",
            "R.string.reader_item_detail_not_cached_download_on_open",
            "R.string.reader_item_detail_pdf_source_required"
        )) {
            val call = textCallAround(card, id)
            assertFalse(
                "$id used to be softWrap = false with no overflow, which slices the glyphs",
                call.contains("softWrap = false")
            )
            assertTrue(
                "$id must be allowed a second line at large font scales",
                call.contains("maxLines = 2")
            )
            assertTrue(
                "$id must ellipsize when even two lines are not enough",
                call.contains("overflow = TextOverflow.Ellipsis")
            )
        }
    }

    @Test
    fun theDownloadFailureDetailIsNotCutAfterTwoLines() {
        val card = pdfAttachmentCard()
        val detail = textCallAround(card, "R.string.reader_item_detail_failure_detail")
        assertFalse(
            "the 310-character English failure (data_onedrive_auth_scope_too_broad) carries its " +
                "recovery advice after the second line; maxLines = 2 dropped it",
            detail.contains("maxLines")
        )
        assertFalse(detail.contains("TextOverflow.Ellipsis"))
    }

    // ------------------------------------------------------------------
    // Scrollable bodies and the growable top-bar row
    // ------------------------------------------------------------------

    @Test
    fun thePdfSourcePromptBodyScrollsWhileBothButtonsStayWired() {
        val dialog = blockBetween("if (showSourcePrompt) {", "@Composable\nprivate fun DetailTopBar(")
        assertTrue(dialog.contains("R.string.pdf_source_prompt_text"))
        assertTrue(
            "183 characters at 200% text in landscape need a scrollable body",
            dialog.contains("verticalScroll(rememberScrollState())")
        )
        assertTrue(dialog.contains("R.string.action_go_to_settings"))
        assertTrue(dialog.contains("R.string.action_not_now"))
    }

    @Test
    fun theEmptyDetailScrollsInsteadOfClippingAtTheTopAndBottom() {
        val empty = blockAfter("fun EmptyDetailPane(", maxChars = 3_000)
        assertTrue(
            "the empty state must scroll at 200% text in landscape",
            empty.contains("verticalScroll(rememberScrollState())")
        )
        assertTrue(
            "the content must keep filling the pane so it stays vertically centred at 1x",
            empty.contains("heightIn(min = maxHeight)")
        )
        assertTrue(empty.contains("verticalArrangement = Arrangement.Center"))
    }

    @Test
    fun theTopBarRowGrowsWhenItsEnglishPdfActionWraps() {
        val bar = blockBetween("private fun DetailTopBar(", "@Composable\nprivate fun MetadataSummaryCard(")
        assertFalse(
            "a fixed 58dp row clips a PDF action that needs two lines",
            bar.contains(".height(58.dp)")
        )
        assertTrue(
            "the row must keep 58dp as a minimum, not as a fixed height",
            bar.contains(".heightIn(min = 58.dp)")
        )
        assertTrue(
            "the 200% wrap branch is unchanged",
            bar.contains("if (wrapRows)")
        )
    }

    // ------------------------------------------------------------------
    // Width model
    // ------------------------------------------------------------------

    /**
     * The four parts [DetailSectionHeader] lays out, as advance widths in em (Roboto `hmtx`) and
     * character counts for the letter-spacing term. [actionEm] = 0 means the header has no action.
     */
    private data class HeaderLabel(
        val titleEm: Float,
        val titleChars: Int,
        val subtitleEm: Float,
        val subtitleChars: Int,
        val actionEm: Float,
        val actionChars: Int
    )

    private fun inline(contentWidthDp: Float, label: HeaderLabel, count: Int): Boolean {
        val countText = count.toString()
        val countEm = if (countText.length == 1) 0.563f else 1.122f
        return detailSectionHeaderFitsInline(
            availableWidthDp = contentWidthDp,
            titleWidthDp = advanceDp(label.titleEm, label.titleChars, TITLE_SIZE_SP, TITLE_LETTER_SPACING),
            countBadgeWidthDp = advanceDp(countEm, countText.length, LABEL_SIZE_SP, LABEL_LETTER_SPACING) +
                COUNT_BADGE_PADDING_DP,
            subtitleWidthDp = if (label.subtitleEm > 0f) {
                advanceDp(label.subtitleEm, label.subtitleChars, LABEL_SIZE_SP, LABEL_LETTER_SPACING)
            } else {
                0f
            },
            actionWidthDp = if (label.actionEm > 0f) {
                maxOf(
                    ACTION_MIN_WIDTH_DP,
                    advanceDp(label.actionEm, label.actionChars, ACTION_SIZE_SP, ACTION_LETTER_SPACING) +
                        ACTION_PADDING_DP
                )
            } else {
                0f
            }
        )
    }

    /** [em] is the string's advance width in em; CJK glyphs count 1 em (see the class comment). */
    private fun advanceDp(em: Float, chars: Int, sizeSp: Float, letterSpacingSp: Float): Float =
        em * sizeSp * 1.03f + chars * letterSpacingSp

    // ------------------------------------------------------------------
    // Source helpers
    // ------------------------------------------------------------------

    private val pane: String by lazy {
        val file = File("src/main/java/io/github/lionelsy/zoteroreader/ui/detail/ItemDetailPane.kt")
        assertTrue("missing source file: ${file.absolutePath}", file.exists())
        file.readText().replace("\r\n", "\n")
    }

    private fun pdfAttachmentCard(): String = blockBetween(
        "private fun PdfAttachmentCard(",
        "@Composable\nprivate fun AbstractSectionCard("
    )

    private fun blockBetween(startMarker: String, endMarker: String): String {
        val start = pane.indexOf(startMarker)
        assertTrue("missing source marker: $startMarker", start >= 0)
        val end = pane.indexOf(endMarker, start + startMarker.length)
        assertTrue("missing end marker after $startMarker: $endMarker", end > start)
        return pane.substring(start, end)
    }

    private fun blockAfter(marker: String, maxChars: Int): String {
        val start = pane.indexOf(marker)
        assertTrue("missing source marker: $marker", start >= 0)
        return pane.substring(start, minOf(pane.length, start + maxChars))
    }

    /**
     * The complete `Text(...)` call that renders the resource named [marker]: the nearest
     * `Text(` before it, up to the matching `)`. A fixed-size window either missed the text
     * modifiers behind the long indentation or ran into the next call.
     */
    private fun textCallAround(source: String, marker: String): String {
        val markerIndex = source.indexOf(marker)
        assertTrue("missing source marker: $marker", markerIndex >= 0)
        val start = source.lastIndexOf("Text(", markerIndex)
        assertTrue("no Text( before $marker", start >= 0)
        var depth = 0
        var index = start + "Text".length
        while (index < source.length) {
            when (source[index]) {
                '(' -> depth++
                ')' -> {
                    depth--
                    if (depth == 0) return source.substring(start, index + 1)
                }
            }
            index++
        }
        throw AssertionError("unbalanced Text( call for $marker")
    }

    private companion object {
        const val HEADER_START = "private fun DetailSectionHeader("

        // Theme.Type.kt: titleSmall 13.5sp / 0sp, labelSmall 11sp / 0.2sp,
        // labelMedium 11.5sp / 0.2sp.
        const val TITLE_SIZE_SP = 13.5f
        const val TITLE_LETTER_SPACING = 0f
        const val LABEL_SIZE_SP = 11f
        const val LABEL_LETTER_SPACING = 0.2f
        const val ACTION_SIZE_SP = 11.5f
        const val ACTION_LETTER_SPACING = 0.2f

        // DetailSectionHeader / SectionTitleWithCount: 6dp title-count gap, 8dp before the
        // subtitle, 6dp count-badge padding per side. TextButton defaults: 58dp min width and
        // 12dp horizontal content padding per side (material3 1.3.1 ButtonDefaults).
        const val COUNT_BADGE_PADDING_DP = 12f
        const val ACTION_MIN_WIDTH_DP = 58f
        const val ACTION_PADDING_DP = 24f

        // Roboto 2.001 advance widths (em) of the strings this pane shows.
        val EN_NOTES = HeaderLabel(
            titleEm = 2.652f, titleChars = 5,          // Notes
            subtitleEm = 28.727f, subtitleChars = 69,  // values-en reader_item_detail_notes_subtitle
            actionEm = 4.555f, actionChars = 10        // Expand all
        )
        val ZH_NOTES = HeaderLabel(
            titleEm = 2f, titleChars = 2,              // 笔记
            subtitleEm = 17f, subtitleChars = 17,      // 点标题展开预览，点「全屏」沉浸阅读
            actionEm = 4f, actionChars = 4             // 全部展开
        )
        val EN_PDF = HeaderLabel(
            titleEm = 1.837f, titleChars = 3,          // PDF
            subtitleEm = 22.549f, subtitleChars = 53,  // Tap to read. It downloads…
            actionEm = 0f, actionChars = 0
        )
        val ZH_PDF = HeaderLabel(
            titleEm = 1.837f, titleChars = 3,          // PDF
            subtitleEm = 14f, subtitleChars = 14,      // 点开即可阅读，首次打开时下载
            actionEm = 0f, actionChars = 0
        )
        val EN_ANNOTATIONS = HeaderLabel(
            titleEm = 5.397f, titleChars = 11,         // Annotations
            subtitleEm = 11.374f, subtitleChars = 24,  // From Zotero's PDF reader
            actionEm = 0f, actionChars = 0
        )
        val ZH_ANNOTATIONS = HeaderLabel(
            titleEm = 2f, titleChars = 2,              // 批注
            subtitleEm = 11.756f, subtitleChars = 19,  // 来自 Zotero 的 PDF 阅读器
            actionEm = 0f, actionChars = 0
        )
    }
}
