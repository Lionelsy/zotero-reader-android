package io.github.lionelsy.zoteroreader.ui.pdf

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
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
 * builds a `MainViewModel`, so the decision is a pure function tested behaviourally here and the
 * wiring is pinned by source contracts.
 */
class PdfLandingPageTest {

    private fun source(relativePath: String): String {
        val file = File("src/main/java/io/github/lionelsy/zoteroreader/$relativePath")
        assertTrue("missing source file: ${file.absolutePath}", file.exists())
        return file.readText().replace("\r\n", "\n")
    }

    private fun blockBetween(source: String, startMarker: String, endMarker: String): String {
        val start = source.indexOf(startMarker)
        assertTrue("missing source marker: $startMarker", start >= 0)
        val end = source.indexOf(endMarker, start + startMarker.length)
        assertTrue("missing end marker after $startMarker: $endMarker", end > start)
        return source.substring(start, end)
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
    // Source contracts: the session owns the flag, the bridge applies it
    // ------------------------------------------------------------------

    @Test
    fun sessionStartsUnlandedAndIsMarkedByTheReadersPageReports() {
        val contracts = source("domain/Contracts.kt")
        assertTrue(
            "a new session must open at initialPage",
            contracts.contains("val hasLanded: Boolean = false")
        )

        val viewModel = source("ui/MainViewModel.kt")
        val open = blockBetween(viewModel, "_pdfSession.value = PdfDocumentSession(", "lastReadAtWrites.onOpened(")
        assertFalse(
            "the open path must leave the new session unlanded (the constructor default)",
            open.contains("hasLanded")
        )

        val pageReport = blockBetween(
            viewModel,
            "fun onPdfPageChanged(attachmentKey: String, pageIndex: Int, totalPages: Int) {",
            "fun togglePdfNightInvert("
        )
        val activeCopy = pageReport.indexOf("_pdfSession.value = current.copy(")
        assertTrue(activeCopy >= 0)
        assertTrue(
            "a page report for the active attachment means the reader is showing it",
            pageReport.indexOf("hasLanded = true", activeCopy) >= 0
        )
    }

    @Test
    fun switchingToAnotherAttachmentClearsTheLandedFlag() {
        val viewModel = source("ui/MainViewModel.kt")
        val commit = blockBetween(
            viewModel,
            "private suspend fun commitSwitchedPdfSession(",
            "fun cancelPdfAttachmentSwitch()"
        )
        val sessionWrite = commit.indexOf("_pdfSession.value = latestSession.copy(")
        assertTrue(sessionWrite >= 0)
        val initialPage = commit.indexOf("initialPage = pageIndex.coerceAtLeast(0)", sessionWrite)
        assertTrue("the target must keep opening at its own page", initialPage > sessionWrite)
        assertTrue(
            "the target has not been shown yet, so it must not resume the previous attachment's page",
            commit.indexOf("hasLanded = false", initialPage) >= 0
        )
    }

    @Test
    fun redownloadKeepsTheLandedSessionSoTheReopenedDocumentResumes() {
        val viewModel = source("ui/MainViewModel.kt")
        val redownload = blockBetween(
            viewModel,
            "fun redownloadAttachment(attachment: AttachmentEntity) {",
            "fun removeAttachmentCache("
        )
        val sessionWrite = redownload.indexOf("_pdfSession.value = session.copy(")
        assertTrue("a redownload of the open attachment must update its session", sessionWrite >= 0)
        val copyArgs = redownload.substring(sessionWrite, minOf(redownload.length, sessionWrite + 400))
        assertTrue(copyArgs.contains("filePath = file.absolutePath"))
        assertTrue(copyArgs.contains("reloadToken = session.reloadToken + 1L"))
        assertFalse(
            "the redownload must neither rewrite initialPage nor reset hasLanded: the reader resumes",
            copyArgs.contains("initialPage") || copyArgs.contains("hasLanded")
        )
    }

    @Test
    fun readerBridgeResolvesTheLandingPageFromTheSession() {
        val bridge = source("ui/pdf/EmbeddedPdfReaderBridge.kt")
        val call = bridge.indexOf("initialPage = resolvePdfLandingPage(")
        assertTrue("the bridge must resolve the landing page through resolvePdfLandingPage", call >= 0)
        val arguments = bridge.substring(call, minOf(bridge.length, call + 400))
        assertTrue(arguments.contains("initialPage = session.initialPage"))
        assertTrue(arguments.contains("latestSessionPage = session.activeAttachment.lastReadPage"))
        assertTrue(arguments.contains("resumes = session.hasLanded"))
        assertTrue(
            "the raw open-time page must only feed resolvePdfLandingPage, never the viewer directly",
            call < bridge.indexOf("initialPage = session.initialPage")
        )
    }

    // ------------------------------------------------------------------
    // Source contracts: the viewer
    // ------------------------------------------------------------------

    private val viewer: String by lazy { source("ui/pdf/PdfViewerScreen.kt") }

    @Test
    fun viewerClampsTheResolvedPageAndProbesIt() {
        val landing = blockBetween(
            viewer,
            "LaunchedEffect(activeRenderer) {",
            "// Preserve the page when the effective spread mode flips"
        )
        assertTrue(
            "the viewer lands on the resolved page, clamped to the document",
            landing.contains("initialPage.coerceIn(0, total - 1)")
        )
        assertTrue(
            "a proven original<->bilingual transfer keeps its mapped page",
            landing.contains("mapTransferredPage(")
        )
        val open = blockBetween(
            viewer,
            "LaunchedEffect(pdfFile.absolutePath, currentAttachment.key, retryNonce, reloadToken) {",
            "DisposableEffect(activeRenderer, context)"
        )
        assertTrue(
            "the metrics probe must target the resolved landing page as well",
            open.contains("opened.probeInitialPageMetrics(initialPage)")
        )
    }

    @Test
    fun reloadFlushesTheLivePageBeforeTheOldRendererIsDropped() {
        assertTrue(
            "the exit/switch flush must also fire on an in-reader reload (file path or " +
                "reloadToken change), otherwise a page read inside the 450ms debounce is lost " +
                "and the reopened document resumes one page early",
            viewer.contains("DisposableEffect(currentAttachment.key, pdfFile.absolutePath, reloadToken) {")
        )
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
