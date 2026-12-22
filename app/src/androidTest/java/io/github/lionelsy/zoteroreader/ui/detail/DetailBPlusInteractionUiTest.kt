package io.github.lionelsy.zoteroreader.ui.detail

import android.content.Context
import android.content.res.Configuration
import android.os.LocaleList
import android.util.DisplayMetrics
import androidx.activity.ComponentActivity
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.requiredHeight
import androidx.compose.foundation.layout.requiredWidth
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.test.assertHeightIsAtLeast
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertWidthIsAtLeast
import androidx.compose.ui.test.getUnclippedBoundsInRoot
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performClick
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.DpRect
import androidx.compose.ui.unit.dp
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import io.github.lionelsy.zoteroreader.ZoteroOdApplication
import io.github.lionelsy.zoteroreader.data.db.AttachmentEntity
import io.github.lionelsy.zoteroreader.data.db.AttachmentWithAnnotations
import io.github.lionelsy.zoteroreader.data.db.ItemCoreDetails
import io.github.lionelsy.zoteroreader.data.db.ItemEntity
import io.github.lionelsy.zoteroreader.data.db.NoteSummaryRow
import io.github.lionelsy.zoteroreader.ui.DetailLookup
import io.github.lionelsy.zoteroreader.ui.ItemDetailsState
import io.github.lionelsy.zoteroreader.ui.theme.ZoteroStudyTheme
import java.util.Locale
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

/**
 * Guards the detail pane's B+ top-bar read toggle and PDF action touch targets and callbacks.
 *
 * Both cases render the real [ItemDetailPane]; the normal-text case fails when either top-bar
 * action loses its testTag, its 48dp target or its callback wiring, and the 200% text case fails
 * when the wrapped 360dp top bar squeezes, overflows, overlaps or reorders the two actions.
 */
@RunWith(AndroidJUnit4::class)
class DetailBPlusInteractionUiTest {

    @get:Rule
    val composeRule = createAndroidComposeRule<ComponentActivity>()

    private val app: ZoteroOdApplication =
        ApplicationProvider.getApplicationContext<ZoteroOdApplication>()

    private val englishContext: Context by lazy {
        val configuration = Configuration(app.resources.configuration).apply {
            setLocales(LocaleList(Locale.ENGLISH))
        }
        app.createConfigurationContext(configuration)
    }

    private fun attachment() = AttachmentEntity(
        key = ATTACHMENT_KEY,
        parentItemKey = ITEM_KEY,
        filename = "paper.pdf",
        contentType = "application/pdf"
    )

    private fun attachmentCore(attachment: AttachmentEntity) = ItemCoreDetails(
        item = ItemEntity(
            key = ITEM_KEY,
            itemType = "journalArticle",
            title = "Paper"
        ),
        attachments = listOf(
            AttachmentWithAnnotations(attachment = attachment, annotations = emptyList())
        ),
        tags = emptyList(),
        collections = emptyList()
    )

    private fun overlaps(first: DpRect, second: DpRect): Boolean =
        first.left < second.right &&
            second.left < first.right &&
            first.top < second.bottom &&
            second.top < first.bottom

    @Test
    fun detailTopBarReadToggleAndPdfActionMeet48DpAndForwardClicks() {
        val attachment = attachment()
        val core = attachmentCore(attachment)
        var toggledItem: ItemEntity? = null
        var openedItem: ItemEntity? = null
        var openedAttachment: AttachmentEntity? = null
        var openedAllPdfs: List<AttachmentEntity>? = null

        composeRule.setContent {
            ZoteroStudyTheme(darkTheme = false) {
                ItemDetailPane(
                    itemDetails = ItemDetailsState(core = core, noteSummaries = emptyList()),
                    downloadStates = emptyMap(),
                    downloadWaitNotices = emptyMap(),
                    showAutoTags = false,
                    showBackButton = true,
                    onBack = {},
                    onToggleReadStatus = { item -> toggledItem = item },
                    onSelectCollection = {},
                    onSelectTag = {},
                    onOpenUrl = {},
                    onOpenAttachmentInReader = { item, chosen, allPdfs ->
                        openedItem = item
                        openedAttachment = chosen
                        openedAllPdfs = allPdfs
                    },
                    onOpenAttachmentExternal = { _, _ -> },
                    onRedownloadAttachment = {},
                    onRemoveAttachmentCache = {},
                    onCancelDownload = {},
                    onOpenNoteFullScreen = { _, _ -> },
                    onLoadNoteContent = { null },
                    modifier = Modifier.fillMaxSize(),
                    selectedItemKey = ITEM_KEY,
                    detailLookup = DetailLookup.Ready(ITEM_KEY, core, emptyList<NoteSummaryRow>())
                )
            }
        }
        composeRule.waitForIdle()

        composeRule.onNodeWithTag(DETAIL_TOP_BAR_TEST_TAG).assertIsDisplayed()
        composeRule.onNodeWithTag("detail_read_toggle")
            .assertIsDisplayed()
            .assertWidthIsAtLeast(48.dp)
            .assertHeightIsAtLeast(48.dp)
        composeRule.onNodeWithTag("detail_pdf_action")
            .assertIsDisplayed()
            .assertWidthIsAtLeast(48.dp)
            .assertHeightIsAtLeast(48.dp)

        composeRule.onNodeWithTag("detail_read_toggle").performClick()
        composeRule.onNodeWithTag("detail_pdf_action").performClick()
        composeRule.runOnIdle {
            assertEquals(
                "the read toggle must forward the detail item",
                ITEM_KEY,
                toggledItem?.key
            )
            assertEquals(
                "the PDF action must forward the detail item",
                ITEM_KEY,
                openedItem?.key
            )
            assertEquals(
                "the PDF action must forward the only PDF attachment",
                ATTACHMENT_KEY,
                openedAttachment?.key
            )
            assertEquals(listOf(attachment), openedAllPdfs)
        }
    }

    @Test
    fun detailTopBarReadToggleAndPdfActionStayInsideA360DpPaneAtTwoHundredPercentText() =
        withActivityResources(fontScaleValue = 2f, densityScale = 5f) {
            val attachment = attachment()
            val core = attachmentCore(attachment)
            var readClicks = 0
            var pdfClicks = 0
            composeRule.setContent {
                ZoteroStudyTheme(darkTheme = false) {
                    CompositionLocalProvider(
                        LocalContext provides englishContext,
                        LocalDensity provides Density(density = 0.5f, fontScale = 2f)
                    ) {
                        Box(
                            modifier = Modifier
                                .requiredWidth(360.dp)
                                .requiredHeight(900.dp)
                        ) {
                            ItemDetailPane(
                                itemDetails = ItemDetailsState(
                                    core = core,
                                    noteSummaries = emptyList()
                                ),
                                downloadStates = emptyMap(),
                                downloadWaitNotices = emptyMap(),
                                showAutoTags = false,
                                showBackButton = true,
                                onBack = {},
                                onToggleReadStatus = { readClicks++ },
                                onSelectCollection = {},
                                onSelectTag = {},
                                onOpenUrl = {},
                                onOpenAttachmentInReader = { _, _, _ -> pdfClicks++ },
                                onOpenAttachmentExternal = { _, _ -> },
                                onRedownloadAttachment = {},
                                onRemoveAttachmentCache = {},
                                onCancelDownload = {},
                                onOpenNoteFullScreen = { _, _ -> },
                                onLoadNoteContent = { null },
                                modifier = Modifier.fillMaxSize(),
                                selectedItemKey = ITEM_KEY,
                                detailLookup = DetailLookup.Ready(
                                    ITEM_KEY,
                                    core,
                                    emptyList<NoteSummaryRow>()
                                )
                            )
                        }
                    }
                }
            }
            composeRule.waitForIdle()

            composeRule.onNodeWithTag(DETAIL_TOP_BAR_TEST_TAG).assertIsDisplayed()
            composeRule.onNodeWithTag("detail_read_toggle")
                .assertIsDisplayed()
                .assertWidthIsAtLeast(48.dp)
                .assertHeightIsAtLeast(48.dp)
            composeRule.onNodeWithTag("detail_pdf_action")
                .assertIsDisplayed()
                .assertWidthIsAtLeast(48.dp)
                .assertHeightIsAtLeast(48.dp)

            val readBounds =
                composeRule.onNodeWithTag("detail_read_toggle").getUnclippedBoundsInRoot()
            val pdfBounds =
                composeRule.onNodeWithTag("detail_pdf_action").getUnclippedBoundsInRoot()
            assertTrue(
                "the read toggle must keep a non-zero width",
                readBounds.right > readBounds.left
            )
            assertTrue(
                "the read toggle must keep a non-zero height",
                readBounds.bottom > readBounds.top
            )
            assertTrue(
                "the PDF action must keep a non-zero width",
                pdfBounds.right > pdfBounds.left
            )
            assertTrue(
                "the PDF action must keep a non-zero height",
                pdfBounds.bottom > pdfBounds.top
            )
            assertTrue(
                "the read toggle must stay inside the 360dp pane (bounds=$readBounds)",
                readBounds.left.value >= -1f &&
                    readBounds.right.value <= 360f + 1f &&
                    readBounds.top.value >= -1f &&
                    readBounds.bottom.value <= 900f + 1f
            )
            assertTrue(
                "the PDF action must stay inside the 360dp pane (bounds=$pdfBounds)",
                pdfBounds.left.value >= -1f &&
                    pdfBounds.right.value <= 360f + 1f &&
                    pdfBounds.top.value >= -1f &&
                    pdfBounds.bottom.value <= 900f + 1f
            )
            assertTrue(
                "the read toggle and the PDF action must not overlap " +
                    "(read=$readBounds, pdf=$pdfBounds)",
                !overlaps(readBounds, pdfBounds)
            )
            assertTrue(
                "the wrapped top bar must stack the PDF action below the read toggle " +
                    "(read=$readBounds, pdf=$pdfBounds)",
                readBounds.bottom.value <= pdfBounds.top.value + 1f
            )

            composeRule.onNodeWithTag("detail_read_toggle").performClick()
            composeRule.onNodeWithTag("detail_pdf_action").performClick()
            composeRule.runOnIdle {
                assertEquals("the read toggle must reach its callback once", 1, readClicks)
                assertEquals("the PDF action must reach its callback once", 1, pdfClicks)
            }
        }

    @Suppress("DEPRECATION")
    private fun withActivityResources(
        fontScaleValue: Float,
        densityScale: Float?,
        block: () -> Unit
    ) {
        val resources = composeRule.activity.resources
        val originalConfiguration = Configuration(resources.configuration)
        val originalMetrics = DisplayMetrics().apply { setTo(resources.displayMetrics) }
        val overrideConfiguration = Configuration(originalConfiguration).apply {
            setLocales(LocaleList(Locale.ENGLISH))
            fontScale = fontScaleValue
            if (densityScale != null) {
                densityDpi = (densityScale * 160f).toInt()
                val widthDp = (originalMetrics.widthPixels / densityScale).toInt()
                val heightDp = (originalMetrics.heightPixels / densityScale).toInt()
                screenWidthDp = widthDp
                screenHeightDp = heightDp
                smallestScreenWidthDp = minOf(widthDp, heightDp)
            }
        }
        val overrideMetrics = DisplayMetrics().apply {
            setTo(originalMetrics)
            if (densityScale != null) {
                densityDpi = (densityScale * 160f).toInt()
                density = densityScale
            }
            scaledDensity = density * fontScaleValue
        }
        resources.updateConfiguration(overrideConfiguration, overrideMetrics)
        try {
            block()
        } finally {
            resources.updateConfiguration(originalConfiguration, originalMetrics)
        }
    }

    private companion object {
        const val ITEM_KEY = "ITEM_1"
        const val ATTACHMENT_KEY = "ATT_1"
    }
}
