package io.github.lionelsy.zoteroreader.ui.detail

import io.github.lionelsy.zoteroreader.R
import io.github.lionelsy.zoteroreader.ResourceFileAppStrings
import org.junit.Assert.assertEquals
import org.junit.Test

/**
 * Word-for-word assertions for the reader/detail resources.
 *
 * These pin the expanded sentences (numbered placeholders, literal `%`, plurals and the quoted
 * leading space of `" 等"`): `MigratedResourceValuesTest` freezes each resource's text, and this
 * test proves that expanding the placeholders yields the sentence the screen shows.
 */
class DetailAndViewerCopyTest {

    private val strings = ResourceFileAppStrings()

    @Test
    fun authorsEtAlKeepsItsLeadingSpace() {
        assertEquals(" 等", strings[R.string.reader_item_detail_authors_et_al])
    }

    @Test
    fun authorAndPdfCountSentencesExpandWithTheirCount() {
        assertEquals(
            "展开全部 3 位作者",
            strings.plural(R.plurals.reader_item_detail_expand_authors, 3, 3)
        )
        assertEquals(
            "共 2 个 PDF，可在阅读器里切换",
            strings.plural(R.plurals.reader_item_detail_pdf_multiple_subtitle, 2, 2)
        )
        assertEquals(
            "+4 自动标签",
            strings.plural(R.plurals.reader_item_detail_show_auto_tags, 4, 4)
        )
    }

    @Test
    fun positionalSentencesExpandInTheOriginalOrder() {
        assertEquals(
            "继续读 · 第 7 页",
            strings.format(R.string.reader_item_detail_continue_reading_page, 7)
        )
        assertEquals(
            "上次读到第 12 / 40 页",
            strings.format(R.string.reader_item_detail_last_read_of_pages, 12, 40)
        )
        assertEquals(
            "第 4-5 / 20 页",
            strings.format(R.string.reader_pdf_viewer_page_range_of_pages, 4, 5, 20)
        )
        assertEquals(
            "PDF 第 3 页 · 页标 1248",
            strings.format(R.string.reader_item_detail_physical_page_and_label, 3, "1248")
        )
    }

    @Test
    fun literalPercentLabelsUseTheEscapedPercent() {
        assertEquals(
            "125% · 重置",
            strings.format(R.string.reader_pdf_viewer_zoom_percent_reset, 125)
        )
        assertEquals(
            "重置缩放到 100%",
            strings.format(R.string.reader_pdf_viewer_reset_zoom_to_100)
        )
    }

    @Test
    fun viewerPageSentencesKeepTheirWording() {
        assertEquals(
            "第 0 / 0 页",
            strings[R.string.reader_pdf_viewer_page_zero_of_zero]
        )
        assertEquals(
            "第 3 页，正在加载",
            strings.format(R.string.reader_pdf_viewer_page_loading, 3)
        )
        assertEquals(
            "第 9 页渲染失败 · 点击重试",
            strings.format(R.string.reader_pdf_viewer_page_render_failed_label, 9)
        )
        assertEquals(
            "笔记与批注 6",
            strings.format(R.string.reader_pdf_viewer_notes_and_annotations_with_count, 6)
        )
        assertEquals(
            "来自 paper.pdf",
            strings.format(R.string.reader_pdf_viewer_annotation_owner, "paper.pdf")
        )
    }
}
