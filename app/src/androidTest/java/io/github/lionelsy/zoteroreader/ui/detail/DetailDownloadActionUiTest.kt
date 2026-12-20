package io.github.lionelsy.zoteroreader.ui.detail

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.requiredHeight
import androidx.compose.foundation.layout.requiredWidth
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.State
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.hasAnyAncestor
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.isPopup
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.dp
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import io.github.lionelsy.zoteroreader.R
import io.github.lionelsy.zoteroreader.ZoteroOdApplication
import io.github.lionelsy.zoteroreader.data.db.AttachmentEntity
import io.github.lionelsy.zoteroreader.data.db.AttachmentWithAnnotations
import io.github.lionelsy.zoteroreader.data.db.ItemCoreDetails
import io.github.lionelsy.zoteroreader.data.db.ItemEntity
import io.github.lionelsy.zoteroreader.data.db.NoteSummaryRow
import io.github.lionelsy.zoteroreader.domain.DownloadState
import io.github.lionelsy.zoteroreader.ui.DetailLookup
import io.github.lionelsy.zoteroreader.ui.ItemDetailsState
import io.github.lionelsy.zoteroreader.ui.theme.ZoteroStudyTheme
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File

/**
 * Instrumented checks for the detail pane's PDF download actions:
 *
 * - while the only PDF is downloading, the top-bar action shows the live percent and a tap asks
 *   for that PDF (the ViewModel only moves the open intent to the running download); once the
 *   state is cached the same action opens the PDF in the reader exactly once;
 * - with several PDFs the top bar never guesses a primary target: it opens the picker listing
 *   every filename, a downloading row takes the same tap as any other row, and the attachment
 *   card below follows its picker row.
 *
 * The pane is rendered at half density in a tall box so the top bar, the PDF cards and the picker
 * rows all fit one phone-sized test window; dp geometry and font scale stay unchanged.
 */
@RunWith(AndroidJUnit4::class)
class DetailDownloadActionUiTest {

    @get:Rule
    val composeRule = createComposeRule()

    private val app: ZoteroOdApplication =
        ApplicationProvider.getApplicationContext<ZoteroOdApplication>()

    private fun attachment(key: String, filename: String) = AttachmentEntity(
        key = key,
        parentItemKey = "ITEM_1",
        title = filename.removeSuffix(".pdf"),
        filename = filename,
        contentType = "application/pdf"
    )

    private fun show(
        attachments: List<AttachmentEntity>,
        downloadStates: State<Map<String, DownloadState>>,
        onOpen: (AttachmentEntity, List<AttachmentEntity>) -> Unit
    ) {
        val core = ItemCoreDetails(
            item = ItemEntity(
                key = "ITEM_1",
                itemType = "journalArticle",
                title = "Attention is all you need"
            ),
            attachments = attachments.map {
                AttachmentWithAnnotations(attachment = it, annotations = emptyList())
            },
            tags = emptyList(),
            collections = emptyList()
        )
        composeRule.setContent {
            ZoteroStudyTheme(darkTheme = false) {
                CompositionLocalProvider(
                    LocalDensity provides Density(density = 0.5f, fontScale = 1f)
                ) {
                    Box(
                        modifier = Modifier
                            .requiredWidth(600.dp)
                            .requiredHeight(1000.dp)
                    ) {
                        ItemDetailPane(
                            itemDetails = ItemDetailsState(
                                core = core,
                                noteSummaries = emptyList()
                            ),
                            downloadStates = downloadStates.value,
                            downloadWaitNotices = emptyMap(),
                            showAutoTags = false,
                            showBackButton = true,
                            onBack = {},
                            onToggleReadStatus = {},
                            onSelectCollection = {},
                            onSelectTag = {},
                            onOpenUrl = {},
                            onOpenAttachmentInReader = { _, attachment, allPdfs ->
                                onOpen(attachment, allPdfs)
                            },
                            onOpenAttachmentExternal = { _, _ -> },
                            onRedownloadAttachment = {},
                            onRemoveAttachmentCache = {},
                            onCancelDownload = {},
                            onOpenNoteFullScreen = { _, _ -> },
                            onLoadNoteContent = { null },
                            modifier = Modifier.fillMaxSize(),
                            selectedItemKey = "ITEM_1",
                            detailLookup = DetailLookup.Ready(
                                "ITEM_1",
                                core,
                                emptyList<NoteSummaryRow>()
                            )
                        )
                    }
                }
            }
        }
        composeRule.waitForIdle()
    }

    @Test
    fun aSinglePdfDownloadingShowsProgressAndATapAsksForThatPdf() {
        val pdf = attachment("ATT_1", "paper.pdf")
        val states = mutableStateOf<Map<String, DownloadState>>(
            mapOf("ATT_1" to DownloadState.Downloading("ATT_1", bytesRead = 25L, totalBytes = 100L))
        )
        val opened = mutableListOf<Pair<String, List<String>>>()
        show(listOf(pdf), states) { attachment, allPdfs ->
            opened += attachment.key to allPdfs.map { it.key }
        }

        val downloadingLabel = app.getString(R.string.reader_item_detail_downloading_percent, "25")
        // A tap while downloading is the request to open this PDF once it is there. It never
        // restarts the download, so the action stays enabled.
        composeRule.onNodeWithText(downloadingLabel).assertIsDisplayed().assertIsEnabled().performClick()
        composeRule.waitForIdle()
        assertEquals(
            "a tap on the downloading action asks for that PDF once",
            listOf("ATT_1" to listOf("ATT_1")),
            opened
        )

        composeRule.runOnIdle {
            states.value = mapOf(
                "ATT_1" to DownloadState.Cached(
                    attachmentKey = "ATT_1",
                    localFile = File("/tmp/paper.pdf"),
                    sizeBytes = 100L
                )
            )
        }
        composeRule.waitForIdle()

        composeRule.onNodeWithText(downloadingLabel).assertDoesNotExist()
        composeRule
            .onNodeWithText(app.getString(R.string.reader_item_detail_read_pdf))
            .assertIsDisplayed()
            .assertIsEnabled()
            .performClick()
        composeRule.waitForIdle()

        assertEquals(
            "the cached single PDF opens again from the same action",
            listOf("ATT_1" to listOf("ATT_1"), "ATT_1" to listOf("ATT_1")),
            opened
        )
    }

    @Test
    fun multiplePdfsListEveryFilenameAndLetDownloadingRowsAndCardsAskForTheirPdf() {
        val alpha = attachment("ATT_ALPHA", "alpha.pdf")
        val beta = attachment("ATT_BETA", "beta.pdf")
        val states = mutableStateOf<Map<String, DownloadState>>(
            mapOf(
                "ATT_ALPHA" to DownloadState.Downloading(
                    "ATT_ALPHA",
                    bytesRead = 50L,
                    totalBytes = 100L
                )
            )
        )
        val opened = mutableListOf<Pair<String, List<String>>>()
        show(listOf(alpha, beta), states) { attachment, allPdfs ->
            opened += attachment.key to allPdfs.map { it.key }
        }

        val all = listOf("ATT_ALPHA", "ATT_BETA")

        // The attachment cards follow the same rule as their picker rows: a tap asks for that
        // PDF, it does not restart the download.
        composeRule.onNodeWithText("alpha.pdf").assertIsDisplayed().assertIsEnabled().performClick()
        composeRule.onNodeWithText("beta.pdf").assertIsDisplayed().assertIsEnabled().performClick()
        composeRule.waitForIdle()
        assertEquals(
            "a card asks for its PDF with every candidate listed, downloading or not",
            listOf("ATT_ALPHA" to all, "ATT_BETA" to all),
            opened
        )

        val pickerLabel = app.getString(R.string.reader_item_detail_select_pdf, 2)
        val alphaRow = hasText("alpha.pdf") and hasAnyAncestor(isPopup())
        val betaRow = hasText("beta.pdf") and hasAnyAncestor(isPopup())

        composeRule.onNodeWithText(pickerLabel).assertIsDisplayed().performClick()
        composeRule.waitForIdle()
        composeRule.onNode(alphaRow).assertIsDisplayed().assertIsEnabled().performClick()
        composeRule.waitForIdle()
        assertEquals(
            "the downloading row asks for its PDF too",
            listOf("ATT_ALPHA" to all),
            opened.drop(2)
        )
        // Picking a row closes the picker, as it always did.
        composeRule.onNode(hasAnyAncestor(isPopup()) and hasText("alpha.pdf")).assertDoesNotExist()

        composeRule.onNodeWithText(pickerLabel).assertIsDisplayed().performClick()
        composeRule.waitForIdle()
        composeRule.onNode(betaRow).assertIsDisplayed().assertIsEnabled().performClick()
        composeRule.waitForIdle()
        assertEquals(
            "so does the other row, from the picker opened again",
            listOf("ATT_BETA" to all),
            opened.drop(3)
        )
        composeRule.onNode(hasAnyAncestor(isPopup()) and hasText("beta.pdf")).assertDoesNotExist()
    }
}
