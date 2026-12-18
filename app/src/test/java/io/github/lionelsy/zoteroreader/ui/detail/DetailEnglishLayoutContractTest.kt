package io.github.lionelsy.zoteroreader.ui.detail

import io.github.lionelsy.zoteroreader.ui.theme.ZoteroStudyTypography
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * JVM tests for the English layout decisions of the detail pane (device checklist UI-45 #1,
 * UI-46 #1/#5, UI-48 #4; the "English layout risks" entry of the 2026-12-05 bilingual record).
 *
 * [DetailSectionHeader]'s inline/stacked decision is a pure function, exercised here with real
 * Roboto advance widths at the app's own text styles. The method (em widths from the font tables,
 * plus the composables' paddings) is the one `PdfTopBarTitleBudgetTest` already uses; production
 * measures the same strings at runtime, so these numbers only have to be representative near the
 * decision. The sizes, letter spacing and paddings come from [ZoteroStudyTypography] and the
 * production `DETAIL_SECTION_*` constants, not copies.
 *
 * The rendered Compose layout (real measurement at 200% text, the attachment cards, the source
 * prompt dialog, the top bar and the empty pane) is driven on a device by
 * `DetailSectionHeadingUiTest` and `DetailLargeTextLayoutUiTest`.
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
        val titleStyle = ZoteroStudyTypography.titleSmall
        val labelStyle = ZoteroStudyTypography.labelSmall
        val actionStyle = ZoteroStudyTypography.labelMedium
        return detailSectionHeaderFitsInline(
            availableWidthDp = contentWidthDp,
            titleWidthDp = advanceDp(
                label.titleEm,
                label.titleChars,
                titleStyle.fontSize.value,
                titleStyle.letterSpacing.value
            ),
            countBadgeWidthDp = advanceDp(
                countEm,
                countText.length,
                labelStyle.fontSize.value,
                labelStyle.letterSpacing.value
            ) + DETAIL_SECTION_COUNT_BADGE_PADDING_DP,
            subtitleWidthDp = if (label.subtitleEm > 0f) {
                advanceDp(
                    label.subtitleEm,
                    label.subtitleChars,
                    labelStyle.fontSize.value,
                    labelStyle.letterSpacing.value
                )
            } else {
                0f
            },
            actionWidthDp = if (label.actionEm > 0f) {
                maxOf(
                    DETAIL_SECTION_ACTION_MIN_WIDTH_DP,
                    advanceDp(
                        label.actionEm,
                        label.actionChars,
                        actionStyle.fontSize.value,
                        actionStyle.letterSpacing.value
                    ) + DETAIL_SECTION_ACTION_PADDING_DP
                )
            } else {
                0f
            }
        )
    }

    /** [em] is the string's advance width in em; CJK glyphs count 1 em (see the class comment). */
    private fun advanceDp(em: Float, chars: Int, sizeSp: Float, letterSpacingSp: Float): Float =
        em * sizeSp * 1.03f + chars * letterSpacingSp

    private companion object {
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
