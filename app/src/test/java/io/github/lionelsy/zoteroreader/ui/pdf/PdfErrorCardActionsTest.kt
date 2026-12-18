package io.github.lionelsy.zoteroreader.ui.pdf

import io.github.lionelsy.zoteroreader.R
import io.github.lionelsy.zoteroreader.ResourceFileAppStrings
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * JVM tests for the recovery actions of the PDF error card.
 *
 * The card offers one primary action and lists the remaining enabled recovery paths as secondary
 * actions in a fixed order. The pure decision of which secondary actions to show is driven here;
 * the rendered FlowRow wrapping and the button callbacks are checked on the device by
 * `PdfErrorCardUiTest`.
 */
class PdfErrorCardActionsTest {

    private val strings = ResourceFileAppStrings()

    private fun presentation(
        primaryAction: PdfErrorPrimaryAction,
        showRetryOpen: Boolean,
        showRedownload: Boolean,
        showOpenExternal: Boolean
    ) = PdfErrorPresentation(
        title = "title",
        detail = "detail",
        primaryAction = primaryAction,
        showRetryOpen = showRetryOpen,
        showRedownload = showRedownload,
        showOpenExternal = showOpenExternal
    )

    private fun actions(
        primaryAction: PdfErrorPrimaryAction,
        showRetryOpen: Boolean,
        showRedownload: Boolean,
        showOpenExternal: Boolean
    ): List<PdfErrorSecondaryAction> = secondaryErrorActions(
        presentation(primaryAction, showRetryOpen, showRedownload, showOpenExternal)
    )

    private fun assertEveryCombination(
        primaryAction: PdfErrorPrimaryAction,
        expected: Map<Triple<Boolean, Boolean, Boolean>, List<PdfErrorSecondaryAction>>
    ) {
        assertEquals("every show-flag combination must be covered", 8, expected.size)
        for ((shown, expectedActions) in expected) {
            val (showRetryOpen, showRedownload, showOpenExternal) = shown
            assertEquals(
                "primary=$primaryAction flags=$shown",
                expectedActions,
                actions(primaryAction, showRetryOpen, showRedownload, showOpenExternal)
            )
        }
    }

    @Test
    fun secondaryErrorActions_keepEnabledNonPrimaryActionsInOrder() {
        assertEveryCombination(
            PdfErrorPrimaryAction.REDOWNLOAD,
            mapOf(
                Triple(false, false, false) to emptyList(),
                Triple(true, false, false) to listOf(PdfErrorSecondaryAction.RETRY_OPEN),
                Triple(false, true, false) to emptyList(),
                Triple(false, false, true) to listOf(PdfErrorSecondaryAction.OPEN_EXTERNAL),
                Triple(true, true, false) to listOf(PdfErrorSecondaryAction.RETRY_OPEN),
                Triple(true, false, true) to
                    listOf(PdfErrorSecondaryAction.RETRY_OPEN, PdfErrorSecondaryAction.OPEN_EXTERNAL),
                Triple(false, true, true) to listOf(PdfErrorSecondaryAction.OPEN_EXTERNAL),
                Triple(true, true, true) to
                    listOf(PdfErrorSecondaryAction.RETRY_OPEN, PdfErrorSecondaryAction.OPEN_EXTERNAL)
            )
        )
        assertEveryCombination(
            PdfErrorPrimaryAction.RETRY_OPEN,
            mapOf(
                Triple(false, false, false) to emptyList(),
                Triple(true, false, false) to emptyList(),
                Triple(false, true, false) to listOf(PdfErrorSecondaryAction.REDOWNLOAD),
                Triple(false, false, true) to listOf(PdfErrorSecondaryAction.OPEN_EXTERNAL),
                Triple(true, true, false) to listOf(PdfErrorSecondaryAction.REDOWNLOAD),
                Triple(true, false, true) to listOf(PdfErrorSecondaryAction.OPEN_EXTERNAL),
                Triple(false, true, true) to
                    listOf(PdfErrorSecondaryAction.REDOWNLOAD, PdfErrorSecondaryAction.OPEN_EXTERNAL),
                Triple(true, true, true) to
                    listOf(PdfErrorSecondaryAction.REDOWNLOAD, PdfErrorSecondaryAction.OPEN_EXTERNAL)
            )
        )
        assertEveryCombination(
            PdfErrorPrimaryAction.OPEN_EXTERNAL,
            mapOf(
                Triple(false, false, false) to emptyList(),
                Triple(true, false, false) to listOf(PdfErrorSecondaryAction.RETRY_OPEN),
                Triple(false, true, false) to listOf(PdfErrorSecondaryAction.REDOWNLOAD),
                Triple(false, false, true) to emptyList(),
                Triple(true, true, false) to
                    listOf(PdfErrorSecondaryAction.RETRY_OPEN, PdfErrorSecondaryAction.REDOWNLOAD),
                Triple(true, false, true) to listOf(PdfErrorSecondaryAction.RETRY_OPEN),
                Triple(false, true, true) to listOf(PdfErrorSecondaryAction.REDOWNLOAD),
                Triple(true, true, true) to
                    listOf(PdfErrorSecondaryAction.RETRY_OPEN, PdfErrorSecondaryAction.REDOWNLOAD)
            )
        )
        assertTrue(
            "a password-protected presentation offers no secondary action",
            secondaryErrorActions(
                resolvePdfErrorPresentation(
                    kind = PdfErrorKind.PASSWORD_PROTECTED,
                    rawDetail = null,
                    canRedownload = true,
                    strings = strings
                )
            ).isEmpty()
        )
    }

    @Test
    fun secondaryErrorActions_mapToSecondaryLabelResources() {
        assertEquals(
            R.string.reader_pdf_viewer_error_retry_open_secondary,
            PdfErrorSecondaryAction.RETRY_OPEN.labelRes
        )
        assertEquals(
            R.string.reader_pdf_viewer_error_redownload_secondary,
            PdfErrorSecondaryAction.REDOWNLOAD.labelRes
        )
        assertEquals(
            R.string.reader_pdf_viewer_error_open_external_secondary,
            PdfErrorSecondaryAction.OPEN_EXTERNAL.labelRes
        )
        assertEquals(
            setOf(
                R.string.reader_pdf_viewer_error_retry_open_secondary,
                R.string.reader_pdf_viewer_error_redownload_secondary,
                R.string.reader_pdf_viewer_error_open_external_secondary
            ),
            PdfErrorSecondaryAction.values().map { it.labelRes }.toSet()
        )
    }

    @Test
    fun resolvedPresentations_exposeExpectedSecondaryActions() {
        val empty = resolvePdfErrorPresentation(
            kind = PdfErrorKind.EMPTY,
            rawDetail = null,
            canRedownload = true,
            strings = strings
        )
        assertEquals(PdfErrorPrimaryAction.REDOWNLOAD, empty.primaryAction)
        assertEquals(
            listOf(PdfErrorSecondaryAction.RETRY_OPEN, PdfErrorSecondaryAction.OPEN_EXTERNAL),
            secondaryErrorActions(empty)
        )

        val password = resolvePdfErrorPresentation(
            kind = PdfErrorKind.PASSWORD_PROTECTED,
            rawDetail = null,
            canRedownload = true,
            strings = strings
        )
        assertEquals(PdfErrorPrimaryAction.OPEN_EXTERNAL, password.primaryAction)
        assertTrue(secondaryErrorActions(password).isEmpty())

        val corrupted = resolvePdfErrorPresentation(
            kind = PdfErrorKind.CORRUPTED,
            rawDetail = null,
            canRedownload = false,
            strings = strings
        )
        assertEquals(PdfErrorPrimaryAction.RETRY_OPEN, corrupted.primaryAction)
        assertEquals(
            listOf(PdfErrorSecondaryAction.OPEN_EXTERNAL),
            secondaryErrorActions(corrupted)
        )
    }
}
