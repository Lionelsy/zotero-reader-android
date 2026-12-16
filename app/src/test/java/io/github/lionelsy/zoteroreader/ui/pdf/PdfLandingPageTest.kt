package io.github.lionelsy.zoteroreader.ui.pdf

import io.github.lionelsy.zoteroreader.data.db.AttachmentEntity
import io.github.lionelsy.zoteroreader.data.db.ItemEntity
import io.github.lionelsy.zoteroreader.domain.PdfDocumentSession
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/**
 * JVM tests for the page a (re)opened PDF lands on: backlog item lifecycle-1, merged reader-2.
 *
 * Production defect: `PdfViewerScreen` sent every new renderer to `initialPage`, the page the
 * session was opened on. After an Activity recreation (dark mode, font size, density or language
 * change) the rebuilt reader therefore jumped back to that page and wrote it back 450ms later,
 * silently discarding the pages read in the session; an in-reader "重新下载" did the same.
 *
 * Fix: the session records whether the reader has landed on it (`PdfDocumentSession.hasLanded`,
 * set by the reader's page reports). Only a session that has not landed yet opens at
 * `initialPage`; afterwards the reader bridge hands the viewer the session's latest page, and
 * the viewer's own landing code stays unchanged.
 *
 * The landing flag lives in the ViewModel session rather than in `rememberSaveable`: a saved
 * value is keyed by call site and would survive the process being killed while the reader is
 * open, so the next fresh open of the same attachment could resume instead of starting at its
 * own initial page (an annotation jump).
 *
 * `PdfViewerScreen` owns `android.graphics.pdf.PdfRenderer` and Compose effects and no JVM test
 * builds a `MainViewModel`, so the landing, session-transition and viewport decisions live in
 * pure Kotlin seams that production consumes and these tests drive directly.
 */
class PdfLandingPageTest {

    private fun pdfAttachment(
        key: String,
        lastReadPage: Int = 0,
        totalPages: Int = 0
    ) = AttachmentEntity(
        key = key,
        filename = "$key.pdf",
        contentType = "application/pdf",
        lastReadPage = lastReadPage,
        totalPages = totalPages
    )

    private fun session(
        attachment: AttachmentEntity,
        filePath: String = "/tmp/${attachment.key}.pdf",
        initialPage: Int = attachment.lastReadPage.coerceAtLeast(0),
        hasLanded: Boolean = false,
        showSplitNotes: Boolean = false,
        reloadToken: Long = 0L
    ) = PdfDocumentSession(
        itemKey = "ITEM",
        itemTitle = "Paper",
        activeAttachment = attachment,
        filePath = filePath,
        initialPage = initialPage,
        hasLanded = hasLanded,
        showSplitNotes = showSplitNotes,
        reloadToken = reloadToken
    )

    private fun item(
        key: String = "ITEM",
        title: String = "Paper"
    ) = ItemEntity(key = key, itemType = "journalArticle", title = title)

    private class RecordingProbe : PdfMetricProbeHandle {
        val initialPages = mutableListOf<Int>()

        override suspend fun probeInitialPageMetrics(target: PdfInitialProbeTarget) {
            initialPages += target.pageIndex
        }

        override suspend fun probeNearbyPageMetrics(start: PdfNearbyProbeStart) = Unit
    }

    // ------------------------------------------------------------------
    // Behaviour: resolvePdfLandingPage
    // ------------------------------------------------------------------

    @Test
    fun firstOpenOfAnAttachmentLandsOnInitialPage() {
        // initialPage may be an annotation jump (page 39) that differs from the saved page (4).
        assertEquals(39, resolvePdfLandingPage(initialPage = 39, latestSessionPage = 4, resumes = false))
    }

    @Test
    fun recreatedReaderResumesTheLatestSessionPageInsteadOfTheOpenTimePage() {
        // First read of the paper (opened at page 0), the user reached page 40, then switched
        // the system dark mode: the Activity is rebuilt, the ViewModel session survives.
        assertEquals(40, resolvePdfLandingPage(initialPage = 0, latestSessionPage = 40, resumes = true))
    }

    @Test
    fun inReaderRedownloadResumesThePageTheUserReadTo() {
        // Opened at the saved page 12, read on to page 55, then tapped 重新下载 in the reader.
        assertEquals(55, resolvePdfLandingPage(initialPage = 12, latestSessionPage = 55, resumes = true))
    }

    @Test
    fun aNegativePageFallsBackToTheCover() {
        assertEquals(0, resolvePdfLandingPage(initialPage = 5, latestSessionPage = -1, resumes = true))
        assertEquals(0, resolvePdfLandingPage(initialPage = -3, latestSessionPage = 7, resumes = false))
    }

    // ------------------------------------------------------------------
    // Behaviour: the session owns the flag, the bridge applies it
    // ------------------------------------------------------------------

    @Test
    fun sessionStartsUnlandedAndIsMarkedByTheReadersPageReports() {
        val attachment = pdfAttachment("ATT", lastReadPage = 4, totalPages = 50)
        val fresh = PdfDocumentSession(
            itemKey = "ITEM",
            itemTitle = "Paper",
            activeAttachment = attachment,
            filePath = "/tmp/ATT.pdf"
        )
        assertFalse("a new session must open at initialPage", fresh.hasLanded)
        assertEquals(4, fresh.initialPage)

        val opened = openedPdfSession(
            item = item(),
            attachment = attachment,
            filePath = "/tmp/ATT.pdf",
            alternateAttachments = listOf(attachment),
            landingPage = 39,
            showTwoPageSpread = true
        )
        assertFalse("the open path must leave the new session unlanded", opened.hasLanded)
        assertEquals("an annotation jump opens at its own page", 39, opened.initialPage)
        assertTrue(opened.showTwoPageSpread)

        val reported = pdfSessionAfterPageReport(
            session = opened,
            attachmentKey = "ATT",
            pageIndex = 12,
            totalPages = 50
        )
        assertNotNull(reported)
        val reportedSession = reported!!
        assertTrue(
            "a page report for the active attachment means the reader is showing it",
            reportedSession.hasLanded
        )
        assertEquals(12, reportedSession.activeAttachment.lastReadPage)
        assertEquals(50, reportedSession.activeAttachment.totalPages)

        val missingTotal = pdfSessionAfterPageReport(
            reportedSession,
            "ATT",
            pageIndex = 13,
            totalPages = 0
        )
        assertNotNull(missingTotal)
        val missingSession = missingTotal!!
        assertEquals(
            "a zero total keeps the known page count",
            50,
            missingSession.activeAttachment.totalPages
        )
        assertEquals(13, missingSession.activeAttachment.lastReadPage)
        assertNull(
            "a report for another attachment must not touch the session",
            pdfSessionAfterPageReport(reportedSession, "OTHER", pageIndex = 70, totalPages = 90)
        )
        assertEquals(
            "a landed session resumes the latest session page",
            13,
            resolvePdfLandingPage(
                initialPage = reportedSession.initialPage,
                latestSessionPage = missingSession.activeAttachment.lastReadPage,
                resumes = missingSession.hasLanded
            )
        )
    }

    @Test
    fun switchingToAnotherAttachmentClearsTheLandedFlag() {
        val source = pdfAttachment("SOURCE", lastReadPage = 20, totalPages = 40)
        val target = pdfAttachment("TARGET", lastReadPage = 3, totalPages = 30)
        val latest = session(
            attachment = source,
            initialPage = 12,
            hasLanded = true,
            showSplitNotes = true,
            reloadToken = 2L
        )
        val switched = switchedPdfSession(
            latestSession = latest,
            targetAttachment = target,
            filePath = "/tmp/TARGET.pdf",
            alternateAttachments = listOf(source, target),
            pagePlan = planPdfAttachmentSwitch(source, targetPageIndex = 37)
        )

        assertEquals(target, switched.activeAttachment)
        assertEquals("/tmp/TARGET.pdf", switched.filePath)
        assertEquals(listOf(source, target), switched.alternateAttachments)
        assertEquals("the target opens at the planned page", 37, switched.initialPage)
        assertFalse("the target has not been shown yet", switched.hasLanded)
        assertTrue("toggles made during the download survive", switched.showSplitNotes)
        assertEquals(2L, switched.reloadToken)
        assertEquals(
            "a switched session opens at its own initial page, not the source's page",
            37,
            resolveSessionLandingPage(switched)
        )

        val clamped = switchedPdfSession(
            latestSession = latest,
            targetAttachment = target,
            filePath = "/tmp/TARGET.pdf",
            alternateAttachments = emptyList(),
            pagePlan = planPdfAttachmentSwitch(source, targetPageIndex = -5)
        )
        assertEquals(0, clamped.initialPage)
        assertFalse(clamped.hasLanded)
    }

    @Test
    fun redownloadKeepsTheLandedSessionSoTheReopenedDocumentResumes() {
        val attachment = pdfAttachment("ATT", lastReadPage = 55, totalPages = 60)
        val landed = session(
            attachment = attachment,
            initialPage = 12,
            hasLanded = true,
            showSplitNotes = true,
            reloadToken = 4L
        )

        val redownloaded = redownloadedPdfSession(
            session = landed,
            attachmentKey = "ATT",
            filePath = "/tmp/redownloaded.pdf"
        )
        assertNotNull(redownloaded)
        val updated = redownloaded!!
        assertEquals("/tmp/redownloaded.pdf", updated.filePath)
        assertEquals("the reload token is bumped so the renderer reopens", 5L, updated.reloadToken)
        assertEquals("initialPage is not rewritten", 12, updated.initialPage)
        assertTrue("the landed flag survives the redownload", updated.hasLanded)
        assertEquals(55, updated.activeAttachment.lastReadPage)
        assertTrue(updated.showSplitNotes)
        assertEquals(
            "the reopened document resumes the page the user read to",
            55,
            resolveSessionLandingPage(updated)
        )
        assertNull(
            "a redownload of another attachment leaves the session alone",
            redownloadedPdfSession(landed, attachmentKey = "OTHER", filePath = "/tmp/other.pdf")
        )
    }

    @Test
    fun readerBridgeResolvesTheLandingPageFromTheSession() {
        val attachment = pdfAttachment("ATT", lastReadPage = 55, totalPages = 60)
        val unlanded = session(attachment, initialPage = 39, hasLanded = false)
        assertEquals(
            "a session that has not landed opens at its initial page",
            39,
            resolveSessionLandingPage(unlanded)
        )

        val landed = unlanded.copy(
            activeAttachment = attachment.copy(lastReadPage = 55),
            hasLanded = true
        )
        assertEquals(
            "a landed session resumes the active attachment's latest page",
            55,
            resolveSessionLandingPage(landed)
        )

        val annotationJump = session(
            pdfAttachment("ATT2", lastReadPage = 4, totalPages = 10),
            initialPage = 39,
            hasLanded = false
        )
        assertEquals(39, resolveSessionLandingPage(annotationJump))
    }

    // ------------------------------------------------------------------
    // Behaviour: the viewer
    // ------------------------------------------------------------------

    @Test
    fun viewerClampsTheResolvedPageAndProbesIt() {
        assertEquals(
            "the landing page is clamped to the document",
            4,
            resolvePdfViewerLanding(
                initialPage = 99,
                totalPages = 5,
                pendingTransfer = null,
                targetAttachmentKey = "ATT"
            ).pageIndex
        )
        assertEquals(
            0,
            resolvePdfViewerLanding(
                initialPage = -3,
                totalPages = 5,
                pendingTransfer = null,
                targetAttachmentKey = "ATT"
            ).pageIndex
        )

        // A proven original<->bilingual transfer keeps its mapped page.
        val transfer = PageTransferState(
            targetAttachmentKey = "TARGET",
            sourcePageIndex = 7,
            sourceTotalPages = 10
        )
        val transferred = resolvePdfViewerLanding(
            initialPage = 12,
            totalPages = 5,
            pendingTransfer = transfer,
            targetAttachmentKey = "TARGET"
        )
        assertSame(transfer, transferred.transfer)
        assertEquals(3, transferred.pageIndex)

        // A transfer recorded for another attachment is ignored in favour of the clamped page.
        val otherTarget = resolvePdfViewerLanding(
            initialPage = 12,
            totalPages = 5,
            pendingTransfer = transfer,
            targetAttachmentKey = "OTHER"
        )
        assertNull(otherTarget.transfer)
        assertEquals(4, otherTarget.pageIndex)

        // The open probe targets the resolved landing page, never the cover.
        val resolvedLanding = resolvePdfLandingPage(
            initialPage = 12,
            latestSessionPage = 55,
            resumes = true
        )
        val probe = RecordingProbe()
        val lifecycle = PdfDocumentRenderLifecycle<String> { }
        runBlocking {
            openPdfDocumentProbingInitialPage(
                lifecycle = lifecycle,
                initialPage = resolvedLanding,
                probeHandle = { probe },
                onLoading = {},
                open = { Result.success("renderer") },
                isActive = { true },
                onError = { throw AssertionError("unexpected open failure: $it") },
                onReady = {}
            )
        }
        assertEquals(listOf(55), probe.initialPages)
        assertFalse(
            "the open probe must not fall back to the cover",
            probe.initialPages.contains(0)
        )
    }

    @Test
    fun reloadFlushesTheLivePageBeforeTheOldRendererIsDropped() {
        val before = PdfPageFlushKey(
            attachmentKey = "ATT",
            filePath = "/tmp/ATT.pdf",
            reloadToken = 3L
        )
        assertEquals(before, before.copy())
        assertNotEquals(
            "an in-reader reload changes the flush key so the live page is flushed",
            before,
            before.copy(reloadToken = 4L)
        )
        assertNotEquals(
            "a file path change changes the flush key",
            before,
            before.copy(filePath = "/tmp/redownloaded.pdf")
        )
        assertNotEquals(
            "a switch to another attachment changes the flush key",
            before,
            before.copy(attachmentKey = "OTHER")
        )

        val renderer = Any()
        val flushed = mutableListOf<Pair<Int, Int>>()
        flushLivePdfPage(
            pageCount = 10,
            currentPageIndex = 7,
            activeRenderer = renderer,
            settledRenderer = renderer,
            onPageChanged = { page, total -> flushed += page to total }
        )
        assertEquals(listOf(7 to 10), flushed)

        flushed.clear()
        flushLivePdfPage(
            pageCount = 0,
            currentPageIndex = 7,
            activeRenderer = renderer,
            settledRenderer = renderer,
            onPageChanged = { page, total -> flushed += page to total }
        )
        assertTrue("a renderer with no pages has nothing to flush", flushed.isEmpty())
    }

    @Test
    fun darkModeAndFontChangesStillRecreateTheActivity() {
        // The fix restores the reading position across the recreation; it must not be bought by
        // swallowing uiMode in configChanges, which would stop values-night theme resources from
        // reloading (the reviewer's note on the original suggestion).
        val manifest = File("src/main/AndroidManifest.xml")
        assertTrue("missing ${manifest.absolutePath}", manifest.exists())
        val text = manifest.readText()
        assertTrue(
            "configChanges must stay limited to orientation|screenSize|screenLayout|smallestScreenSize|keyboardHidden",
            text.contains("android:configChanges=\"orientation|screenSize|screenLayout|smallestScreenSize|keyboardHidden\"")
        )
        assertFalse(
            "uiMode must not be swallowed by configChanges",
            Regex("configChanges=\"[^\"]*uiMode").containsMatchIn(text)
        )
    }
}
