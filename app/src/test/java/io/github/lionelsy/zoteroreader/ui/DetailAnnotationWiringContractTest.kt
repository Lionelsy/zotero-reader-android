package io.github.lionelsy.zoteroreader.ui

import io.github.lionelsy.zoteroreader.R
import io.github.lionelsy.zoteroreader.ResourceFileAppStrings
import io.github.lionelsy.zoteroreader.data.db.AnnotationEntity
import io.github.lionelsy.zoteroreader.data.db.AttachmentEntity
import io.github.lionelsy.zoteroreader.data.db.ItemCoreDetails
import io.github.lionelsy.zoteroreader.data.db.ItemEntity
import io.github.lionelsy.zoteroreader.data.db.NoteSummaryRow
import io.github.lionelsy.zoteroreader.ui.detail.annotationCardTarget
import io.github.lionelsy.zoteroreader.ui.pdf.AnnotationJumpTarget
import io.github.lionelsy.zoteroreader.ui.pdf.AnnotationTapAction
import io.github.lionelsy.zoteroreader.ui.pdf.annotationTapAction
import io.github.lionelsy.zoteroreader.ui.pdf.planPdfAttachmentSwitch
import io.github.lionelsy.zoteroreader.ui.pdf.resolveAnnotationJumpTarget
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Behaviour tests for the two data-correctness fixes that drive the detail pane and split reader:
 *
 * 1. An annotation card or detail action may only open the PDF named by `parentAttachmentKey`.
 *    The detail action must not fall back to another/first PDF, a missing parent keeps "定位"
 *    disabled with the unavailable reason, and the split pane routes cross-attachment taps through
 *    the switch callback with the annotation's exact page.
 * 2. Detail rendering and every detail action are gated by the currently selected key, so the
 *    previously cached core cannot be shown or acted on while the new key's query is in flight.
 *
 * The pure halves live in production as testable Kotlin functions:
 * [resolveDetailAnnotationOpen], [annotationCardTarget], [annotationTapAction],
 * [planPdfAttachmentSwitch], [detailActionGate] and [detailPaneState].
 */
class DetailAnnotationWiringContractTest {

    private val strings = ResourceFileAppStrings()

    private data class FakeCore(
        val itemKey: String,
        val attachments: List<AttachmentEntity> = emptyList()
    )

    private fun pdf(
        key: String,
        filename: String = "$key.pdf",
        deleted: Boolean = false
    ): AttachmentEntity = AttachmentEntity(
        key = key,
        filename = filename,
        contentType = "application/pdf",
        isDeleted = deleted
    )

    private fun core(key: String): ItemCoreDetails = ItemCoreDetails(
        item = ItemEntity(key = key, itemType = "journalArticle", title = "Paper $key"),
        attachments = emptyList(),
        tags = emptyList(),
        collections = emptyList()
    )

    @Test
    fun detailAnnotationActionNeverFallsBackToAnotherPdf() {
        val first = pdf("FIRST")
        val owner = pdf("OWNER")
        val core = FakeCore("ITEM_A", listOf(first, owner))
        val lookup = DetailLookup.Ready("ITEM_A", core, emptyList<String>())

        val result = resolveDetailAnnotationOpen(
            selectedItemKey = "ITEM_A",
            detailLookup = lookup,
            annotation = AnnotationEntity(key = "ANN", parentAttachmentKey = "OWNER"),
            pageIndex = 4,
            coreItemKey = FakeCore::itemKey,
            corePdfAttachments = FakeCore::attachments
        )
        assertTrue("expected an open decision, was $result", result is DetailAnnotationOpenResult.Open)
        val open = result as DetailAnnotationOpenResult.Open<FakeCore>
        assertEquals(
            "the annotation's own attachment must be resolved by key, never the first PDF",
            owner,
            open.attachment
        )
        assertEquals(4, open.pageIndex)
        assertEquals(listOf(first, owner), open.allPdfAttachments)

        val missing = resolveDetailAnnotationOpen(
            selectedItemKey = "ITEM_A",
            detailLookup = lookup,
            annotation = AnnotationEntity(key = "ANN2", parentAttachmentKey = "GONE"),
            pageIndex = 4,
            coreItemKey = FakeCore::itemKey,
            corePdfAttachments = FakeCore::attachments
        )
        assertEquals(
            "a missing parent must be reported as unavailable instead of opening another PDF",
            DetailAnnotationOpenResult.Refused(R.string.viewmodel_annotation_attachment_unavailable),
            missing
        )
        assertEquals(
            "the unavailable copy is fixed so UI tests and users see the same sentence",
            "批注所属 PDF 不可用",
            strings[R.string.viewmodel_annotation_attachment_unavailable]
        )
    }

    @Test
    fun detailAnnotationCardDisablesLocateWhenTheParentAttachmentIsGone() {
        val first = pdf("FIRST")
        val owner = pdf("OWNER")
        val attachments = listOf(first, owner)

        val resolved = annotationCardTarget(
            AnnotationEntity(key = "ANN", parentAttachmentKey = "OWNER"),
            attachments,
            targetPageIndex = 7
        )
        assertEquals("the card resolves the exact owning attachment", owner, resolved.attachment)
        assertTrue("a present parent is locatable at the annotation page", resolved.canOpen)
        assertEquals(7, resolved.targetPageIndex)
        assertNull("a present parent must not show the unavailable reason", resolved.unavailableReasonRes)

        val gone = annotationCardTarget(
            AnnotationEntity(key = "ANN2", parentAttachmentKey = "GONE"),
            attachments,
            targetPageIndex = 7
        )
        assertNull("a missing parent must not fall back to another PDF", gone.attachment)
        assertFalse("a missing parent disables 定位", gone.canOpen)
        assertEquals(
            R.string.reader_item_detail_annotation_pdf_unavailable,
            gone.unavailableReasonRes
        )
        assertEquals(
            "批注所属 PDF 不可用",
            strings[R.string.reader_item_detail_annotation_pdf_unavailable]
        )

        val noPage = annotationCardTarget(
            AnnotationEntity(key = "ANN3", parentAttachmentKey = "OWNER"),
            attachments,
            targetPageIndex = null
        )
        assertFalse("an annotation without a page cannot be located", noPage.canOpen)
        assertNull(noPage.unavailableReasonRes)
    }

    @Test
    fun splitPaneRoutesCrossAttachmentAnnotationTapsThroughSwitch() {
        val current = pdf("CURRENT")
        val first = pdf("FIRST")
        val supplement = pdf("SUPP", filename = "paper_supplement.pdf")
        val candidates = listOf(current, first, supplement)

        val same = resolveAnnotationJumpTarget("CURRENT", 12, "CURRENT", candidates)
        assertEquals(
            "a same-document tap jumps the current renderer to the annotation page",
            AnnotationTapAction.JumpToPage(12),
            annotationTapAction(same, candidates)
        )

        val other = resolveAnnotationJumpTarget("SUPP", 37, "CURRENT", candidates)
        assertEquals(
            "a cross-attachment tap opens the owning attachment at the annotation's exact page",
            AnnotationTapAction.OpenOtherAttachment(supplement, 37),
            annotationTapAction(other, candidates)
        )

        val missing = resolveAnnotationJumpTarget("GONE", 3, "CURRENT", candidates)
        assertEquals(
            "a missing parent attachment ignores the tap",
            AnnotationTapAction.Ignore,
            annotationTapAction(missing, candidates)
        )

        assertEquals(
            "a stale candidate list cannot resolve the owning attachment",
            AnnotationTapAction.Ignore,
            annotationTapAction(AnnotationJumpTarget.OtherAttachment("SUPP", 37), listOf(current))
        )
    }

    @Test
    fun switchWritesSourcePageFromTheLiveSessionNotTheAnnotationPage() {
        val source = AttachmentEntity(
            key = "SOURCE",
            filename = "source.pdf",
            contentType = "application/pdf",
            lastReadPage = 12
        )

        val plan = planPdfAttachmentSwitch(source, targetPageIndex = 37)
        assertEquals(
            "the previous attachment's saved page must come from the live session",
            12,
            plan.sourcePageIndex
        )
        assertEquals(
            "the target opens at the callback's target page",
            37,
            plan.targetInitialPage
        )

        val clamped = planPdfAttachmentSwitch(
            source.copy(lastReadPage = -4),
            targetPageIndex = -2
        )
        assertEquals(0, clamped.sourcePageIndex)
        assertEquals(0, clamped.targetInitialPage)
    }

    @Test
    fun detailPaneAndActionsAreGatedByTheSelectedItemKey() {
        assertEquals(
            DetailActionGate.Rejected(R.string.viewmodel_detail_selection_loading),
            detailActionGate("ITEM_A", "ITEM_B")
        )
        assertEquals(
            DetailActionGate.Rejected(R.string.viewmodel_detail_selection_loading),
            detailActionGate("ITEM_A", null)
        )
        assertEquals(DetailActionGate.Proceed, detailActionGate("ITEM_A", "ITEM_A"))

        val staleAnnotation = resolveDetailAnnotationOpen(
            selectedItemKey = "ITEM_B",
            detailLookup = DetailLookup.Ready("ITEM_A", FakeCore("ITEM_A"), emptyList<String>()),
            annotation = AnnotationEntity(key = "ANN", parentAttachmentKey = "ATT"),
            pageIndex = 1,
            coreItemKey = FakeCore::itemKey,
            corePdfAttachments = FakeCore::attachments
        )
        assertEquals(
            "an annotation jump for the previous selection is rejected with the loading copy",
            DetailAnnotationOpenResult.Refused(R.string.viewmodel_detail_selection_loading),
            staleAnnotation
        )

        val detailsA = ItemDetailsState(core = core("ITEM_A"), noteSummaries = emptyList())
        val detailsB = ItemDetailsState(core = core("ITEM_B"), noteSummaries = emptyList())
        val staleWithLoading = detailPaneState(
            selectedItemKey = "ITEM_B",
            detailsKey = detailsA.core.item.key,
            details = detailsA,
            lookup = DetailLookup.Loading("ITEM_B")
        )
        assertEquals(
            "the previous aggregate must not render while the new key is loading",
            DetailPaneState.Loading,
            staleWithLoading
        )
        val staleWithOldLookup = detailPaneState(
            selectedItemKey = "ITEM_B",
            detailsKey = detailsA.core.item.key,
            details = detailsA,
            lookup = DetailLookup.Ready("ITEM_A", detailsA.core, emptyList<NoteSummaryRow>())
        )
        assertEquals(DetailPaneState.Loading, staleWithOldLookup)

        val loadedB = detailPaneState(
            selectedItemKey = "ITEM_B",
            detailsKey = detailsB.core.item.key,
            details = detailsB,
            lookup = DetailLookup.Ready("ITEM_B", detailsB.core, emptyList<NoteSummaryRow>())
        )
        assertEquals(DetailPaneState.Loaded(detailsB), loadedB)
        assertEquals(
            DetailPaneState.Empty,
            detailPaneState(null, detailsA.core.item.key, detailsA, DetailLookup.Loading(null))
        )
        assertEquals(
            DetailPaneState.Missing,
            detailPaneState("ITEM_B", detailsA.core.item.key, detailsA, DetailLookup.Missing("ITEM_B"))
        )
        assertEquals(
            DetailPaneState.Failed,
            detailPaneState("ITEM_B", detailsA.core.item.key, detailsA, DetailLookup.Failed("ITEM_B"))
        )
        assertEquals(
            "the targeted loading state has its own copy",
            "正在加载所选文献…",
            strings[R.string.reader_item_detail_loading_title]
        )
    }
}
