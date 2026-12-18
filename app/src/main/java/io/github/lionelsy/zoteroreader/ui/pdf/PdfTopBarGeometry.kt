package io.github.lionelsy.zoteroreader.ui.pdf

import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontWeight
import io.github.lionelsy.zoteroreader.ui.theme.PdfReaderAccessibility

/** The style the top-bar labels are painted in, used for their width measurement too. */
internal fun pdfTopBarMeasureLabelStyle(base: TextStyle): TextStyle = base.copy(
    fontSize = PdfTopBarLabelFontSize,
    fontWeight = FontWeight.SemiBold
)

/** Runs a label measurement, falling back to the threshold layout when measurement fails. */
internal fun pdfTopBarWidthsOrNull(measure: () -> PdfTopBarWidths): PdfTopBarWidths? =
    runCatching { measure() }.getOrNull()

/**
 * Widths of the top-bar building blocks from the measured widths of the labels actually painted.
 * Fixed chrome uses the shared geometry constants and every control keeps at least the 48dp touch
 * target.
 */
internal fun buildPdfTopBarWidths(
    bilingualLabel: String,
    twoPageLabel: String,
    notesLabel: String,
    labelWidthDp: (String) -> Float
): PdfTopBarWidths {
    val iconButton = PdfReaderAccessibility.MIN_TOUCH_TARGET_DP.toFloat()
    val segment = 2 * PdfTopBarCapsuleSegmentHorizontalPadding.value
    val capsule = 2 * PdfTopBarCapsuleBorder.value + 2 * PdfTopBarCapsulePadding.value +
        maxOf(segment + labelWidthDp("PDF"), iconButton) +
        maxOf(segment + labelWidthDp(bilingualLabel), iconButton) +
        PdfTopBarCapsuleSpacer.value +
        // One segment shows a spinner at a time: the copy being switched to.
        PdfTopBarCapsuleSpinnerSize.value + PdfTopBarCapsuleSpinnerGap.value
    val toggleFixed = 2 * PdfTopBarToggleHorizontalPadding.value +
        PdfTopBarToggleIconSize.value
    val toggleIconOnly = maxOf(toggleFixed, iconButton)
    return PdfTopBarWidths(
        chromeDp = 2 * PdfTopBarRowHorizontalPadding.value + 2 * iconButton +
            PdfTopBarTitleEndPadding.value,
        nightInvertDp = iconButton,
        bilingualCapsuleDp = capsule,
        twoPageToggleLabeledDp = maxOf(
            toggleFixed + PdfTopBarToggleLabelGap.value + labelWidthDp(twoPageLabel),
            iconButton
        ) + PdfTopBarTwoPageToggleSpacer.value,
        twoPageToggleIconOnlyDp = toggleIconOnly + PdfTopBarTwoPageToggleSpacer.value,
        notesToggleLabeledDp = maxOf(
            toggleFixed + PdfTopBarToggleLabelGap.value + labelWidthDp(notesLabel),
            iconButton
        ) + PdfTopBarNotesToggleSpacer.value,
        notesToggleIconOnlyDp = toggleIconOnly + PdfTopBarNotesToggleSpacer.value
    )
}
