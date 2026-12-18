package io.github.lionelsy.zoteroreader.ui.pdf

import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.sp
import io.github.lionelsy.zoteroreader.ui.theme.PdfReaderAccessibility
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * JVM tests for the paper-title budget of the reader top bar (device checklist UI-49 #4).
 *
 * Production defect: the first top-bar row is `Back | title(weight) | capsule | toggles | Night
 * | More` and which controls are inline was decided by width thresholds alone (600 / 520 / 440dp),
 * tuned for Chinese labels at font scale 1. A Row measures its non-weighted children first and
 * gives the weighted title only what is left, so at 840dp with 200% text and a bilingual PDF the
 * English controls (capsule 207dp + `Two-page` 155dp + `Notes & annotations 75` 305dp, plus row
 * and title paddings and three 48dp icon buttons, 164dp: 831dp of 840dp) left the title about 9dp.
 *
 * The budget below keeps the thresholds as the first decision and only sheds controls when they
 * would push the title under [PDF_TOPBAR_MIN_TITLE_WIDTH_DP] x font scale. So every layout that
 * leaves a readable title today, including all Chinese ones on an expanded screen, is unchanged.
 *
 * The label widths come from Roboto's font tables (see [labelDp]); production measures the real
 * labels at runtime, so these numbers only have to be representative.
 */
class PdfTopBarTitleBudgetTest {

    /**
     * Width (dp) of a 12sp top-bar label. [em] is the string's advance width in em, read from
     * Roboto Regular's `hmtx` table (a CJK ideograph is 1 em in every Android CJK fallback). The
     * labels are painted in Roboto Medium / SemiBold, estimated 3% wider than Regular, and
     * bodyLarge's 0.1sp letter spacing is added per character.
     */
    private fun labelDp(em: Float, chars: Int, fontScale: Float): Float =
        em * PdfTopBarLabelFontSize.value * fontScale * 1.03f + chars * 0.1f * fontScale

    private val iconButton = PdfReaderAccessibility.MIN_TOUCH_TARGET_DP.toFloat()

    /** [PdfTopBarWidths] for the given labels, mirroring the paddings of the composables. */
    private fun widths(
        bilingual: Pair<Float, Int>,
        twoPage: Pair<Float, Int>,
        notes: Pair<Float, Int>,
        fontScale: Float
    ): PdfTopBarWidths {
        val segment = 2 * PdfTopBarCapsuleSegmentHorizontalPadding.value
        val capsule = 2 * PdfTopBarCapsuleBorder.value + 2 * PdfTopBarCapsulePadding.value +
            maxOf(segment + labelDp(PDF.first, PDF.second, fontScale), iconButton) +
            maxOf(segment + labelDp(bilingual.first, bilingual.second, fontScale), iconButton) +
            PdfTopBarCapsuleSpacer.value +
            // The capsule is as wide as it is while one segment shows its loading spinner.
            PdfTopBarCapsuleSpinnerSize.value + PdfTopBarCapsuleSpinnerGap.value
        val toggleFixed = 2 * PdfTopBarToggleHorizontalPadding.value + PdfTopBarToggleIconSize.value
        val toggleIconOnly = maxOf(toggleFixed, iconButton)
        return PdfTopBarWidths(
            chromeDp = 2 * PdfTopBarRowHorizontalPadding.value + 2 * iconButton + PdfTopBarTitleEndPadding.value,
            nightInvertDp = iconButton,
            bilingualCapsuleDp = capsule,
            twoPageToggleLabeledDp = maxOf(
                toggleFixed + PdfTopBarToggleLabelGap.value +
                    labelDp(twoPage.first, twoPage.second, fontScale),
                iconButton
            ) + PdfTopBarTwoPageToggleSpacer.value,
            twoPageToggleIconOnlyDp = toggleIconOnly + PdfTopBarTwoPageToggleSpacer.value,
            notesToggleLabeledDp = maxOf(
                toggleFixed + PdfTopBarToggleLabelGap.value +
                    labelDp(notes.first, notes.second, fontScale),
                iconButton
            ) + PdfTopBarNotesToggleSpacer.value,
            notesToggleIconOnlyDp = toggleIconOnly + PdfTopBarNotesToggleSpacer.value
        )
    }

    private fun english(fontScale: Float): PdfTopBarWidths {
        val (bilingual, twoPage, notes) = ENGLISH
        return widths(bilingual, twoPage, notes, fontScale)
    }

    private fun chinese(fontScale: Float): PdfTopBarWidths {
        val (bilingual, twoPage, notes) = CHINESE
        return widths(bilingual, twoPage, notes, fontScale)
    }

    private companion object {
        // (advance width in em, number of characters)
        val PDF = 1.839f to 3
        // values-en/strings_reader.xml: Bilingual / Two-page / Notes & annotations 75
        val ENGLISH = listOf(3.801f to 9, 4.390f to 8, 10.438f to 22)
        // values/strings_reader.xml: 双语 / 双页 / 笔记与批注 75
        val CHINESE = listOf(2f to 2, 2f to 2, (5f + 0.248f + 2 * 0.562f) to 10)
        val ALL_CONTROLS = PdfTopBarControls(bilingualCapsule = true, twoPageSpread = true, splitNotes = true)
        const val EXPANDED = true
    }

    private fun floor(fontScale: Float): Float = PDF_TOPBAR_MIN_TITLE_WIDTH_DP * fontScale

    // ------------------------------------------------------------------
    // Behaviour: the title budget
    // ------------------------------------------------------------------

    @Test
    fun eightFortyDpAtDoubleFontKeepsATitleNextToTheInlineEnglishControls() {
        val widths = english(fontScale = 2f)

        // The defect: thresholds alone leave 840 - (164 + 207 + 155 + 305) = 9dp for the title.
        assertTrue(
            "premise of this test: the unbudgeted layout squeezes the title",
            resolvePdfTopBarLayout(840, EXPANDED).titleWidthDp(840, widths, ALL_CONTROLS) < floor(2f)
        )

        val layout = resolvePdfTopBarLayout(840, EXPANDED, widths, ALL_CONTROLS, fontScale = 2f)

        val title = layout.titleWidthDp(840, widths, ALL_CONTROLS)
        assertTrue("the title must keep at least ${floor(2f)}dp, got $title", title >= floor(2f))
        assertFalse("the toggle labels are the first thing to go", layout.showToggleLabels)
        assertTrue("the Original / Bilingual switch stays on the first row", layout.inlineBilingualCapsule)
        assertTrue("the mode toggles stay inline as icons", layout.inlineModeToggles)
        assertTrue("night inversion stays inline", layout.inlineNightInvert)
    }

    @Test
    fun chineseLayoutOnAnExpandedScreenIsNotShedAtAnyFontScale() {
        for (fontScale in floatArrayOf(1f, 1.15f, 1.3f, 1.5f, 1.8f, 2f)) {
            for (pane in intArrayOf(840, 960)) {
                assertEquals(
                    "Chinese labels on a ${pane}dp pane at font scale $fontScale must keep today's layout",
                    resolvePdfTopBarLayout(pane, EXPANDED),
                    resolvePdfTopBarLayout(pane, EXPANDED, chinese(fontScale), ALL_CONTROLS, fontScale)
                )
            }
        }
    }

    @Test
    fun layoutIsUntouchedWhenTheTitleAlreadyFits() {
        // English on 840dp: 266dp of title at 1x, 189dp at 1.3x; both keep every inline control.
        for (fontScale in floatArrayOf(1f, 1.3f)) {
            assertEquals(
                "English labels at font scale $fontScale",
                resolvePdfTopBarLayout(840, EXPANDED),
                resolvePdfTopBarLayout(840, EXPANDED, english(fontScale), ALL_CONTROLS, fontScale)
            )
        }
    }

    @Test
    fun smallFontSegmentsAndIconOnlyTogglesBudgetTheirFortyEightDpMinimum() {
        val widths = chinese(fontScale = 0.85f)
        val touchTarget = PdfReaderAccessibility.MIN_TOUCH_TARGET_DP.toFloat()
        val capsuleChrome = 2 * PdfTopBarCapsuleBorder.value + 2 * PdfTopBarCapsulePadding.value +
            PdfTopBarCapsuleSpacer.value + PdfTopBarCapsuleSpinnerSize.value +
            PdfTopBarCapsuleSpinnerGap.value
        assertEquals(
            "each capsule segment keeps the 48dp touch target when its label is narrower",
            capsuleChrome + 2 * touchTarget,
            widths.bilingualCapsuleDp,
            0.01f
        )
        assertEquals(
            "an icon-only two-page toggle keeps the 48dp touch target",
            touchTarget + PdfTopBarTwoPageToggleSpacer.value,
            widths.twoPageToggleIconOnlyDp,
            0.01f
        )
        assertEquals(
            "an icon-only notes toggle keeps the 48dp touch target",
            touchTarget + PdfTopBarNotesToggleSpacer.value,
            widths.notesToggleIconOnlyDp,
            0.01f
        )
    }

    @Test
    fun largeEnglishFontsShedTheLabelsFirstAndMoveTheCapsuleToTheSecondRowSecond() {
        // 58% of a 1034dp window with the notes pane open, 200% text.
        val widths = english(fontScale = 2f)

        val layout = resolvePdfTopBarLayout(600, EXPANDED, widths, ALL_CONTROLS, fontScale = 2f)

        assertFalse(layout.showToggleLabels)
        assertFalse("the capsule moves to its second row before any toggle is hidden", layout.inlineBilingualCapsule)
        assertTrue(layout.inlineModeToggles)
        assertTrue(layout.inlineNightInvert)
        assertTrue(layout.titleWidthDp(600, widths, ALL_CONTROLS) >= floor(2f))
    }

    @Test
    fun theTogglesAndThenNightInversionMoveToTheOverflowMenuWhenNothingElseIsLeft() {
        // Synthetic oversized controls: every earlier step is exhausted before these two.
        val widths = PdfTopBarWidths(
            chromeDp = 116f,
            nightInvertDp = 800f,
            bilingualCapsuleDp = 400f,
            twoPageToggleLabeledDp = 500f,
            twoPageToggleIconOnlyDp = 400f,
            notesToggleLabeledDp = 500f,
            notesToggleIconOnlyDp = 400f
        )

        val layout = resolvePdfTopBarLayout(900, EXPANDED, widths, ALL_CONTROLS)

        assertEquals(
            PdfTopBarLayout(
                inlineBilingualCapsule = false,
                showToggleLabels = false,
                inlineModeToggles = false,
                inlineNightInvert = false
            ),
            layout
        )
        assertEquals("Back and More always stay", 900f - 116f, layout.titleWidthDp(900, widths, ALL_CONTROLS), 0f)
    }

    @Test
    fun controlsThatDoNotExistConsumeNoWidth() {
        val widths = english(fontScale = 2f)
        val noBilingualPair = PdfTopBarControls(twoPageSpread = true, splitNotes = true)

        val layout = resolvePdfTopBarLayout(840, EXPANDED, widths, noBilingualPair, fontScale = 2f)

        assertTrue(
            "without a pair the capsule is not drawn, so its width must not count",
            layout.showToggleLabels && layout.inlineModeToggles && layout.inlineNightInvert
        )
        assertEquals(840f - 116f - 155.1f - 305.4f - 48f, layout.titleWidthDp(840, widths, noBilingualPair), 0.5f)
    }

    @Test
    fun titleFloorGrowsWithTheFontScale() {
        // One toggle (labeled 240dp / icon-only 40dp) on a 600dp pane: 196dp of title with the label.
        val widths = PdfTopBarWidths(
            chromeDp = 116f,
            nightInvertDp = 48f,
            bilingualCapsuleDp = 0f,
            twoPageToggleLabeledDp = 240f,
            twoPageToggleIconOnlyDp = 40f,
            notesToggleLabeledDp = 0f,
            notesToggleIconOnlyDp = 0f
        )
        val controls = PdfTopBarControls(twoPageSpread = true)

        assertTrue("196dp clears the 2x floor of 192dp", resolvePdfTopBarLayout(600, EXPANDED, widths, controls, 2f).showToggleLabels)
        assertFalse("196dp is under the 2.1x floor of 201.6dp", resolvePdfTopBarLayout(600, EXPANDED, widths, controls, 2.1f).showToggleLabels)
    }

    @Test
    fun unmeasurableWidthsKeepTheThresholdLayout() {
        assertEquals(
            resolvePdfTopBarLayout(840, EXPANDED),
            resolvePdfTopBarLayout(840, EXPANDED, null, ALL_CONTROLS, fontScale = 2f)
        )
    }

    // ------------------------------------------------------------------
    // Measured geometry seams used by the Compose top bar
    // ------------------------------------------------------------------

    private fun englishLabels(): List<String> =
        listOf("Bilingual", "Two-page", "Notes & annotations 75")

    private fun chineseLabels(): List<String> =
        listOf("双语", "双页", "笔记与批注 75")

    private fun modelLabelWidths(
        language: List<Pair<Float, Int>>,
        labels: List<String>,
        fontScale: Float
    ): Map<String, Float> = mapOf(
        "PDF" to labelDp(PDF.first, PDF.second, fontScale),
        labels[0] to labelDp(language[0].first, language[0].second, fontScale),
        labels[1] to labelDp(language[1].first, language[1].second, fontScale),
        labels[2] to labelDp(language[2].first, language[2].second, fontScale)
    )

    @Test
    fun measuredWidthsDriveEveryBudgetWidthAndShareTheChromeConstants() {
        val labels = listOf("bilingual", "two", "notes")
        val requested = mutableListOf<String>()
        val measured = mapOf(
            "PDF" to 30f,
            labels[0] to 70f,
            labels[1] to 50f,
            labels[2] to 90f
        )

        val widths = buildPdfTopBarWidths(
            bilingualLabel = labels[0],
            twoPageLabel = labels[1],
            notesLabel = labels[2],
            labelWidthDp = { text ->
                requested += text
                measured.getValue(text)
            }
        )

        assertEquals(setOf("PDF", labels[0], labels[1], labels[2]), requested.toSet())
        assertEquals(4, requested.size)
        val iconButton = PdfReaderAccessibility.MIN_TOUCH_TARGET_DP.toFloat()
        val segment = 2 * PdfTopBarCapsuleSegmentHorizontalPadding.value
        val toggleFixed = 2 * PdfTopBarToggleHorizontalPadding.value + PdfTopBarToggleIconSize.value
        assertEquals(
            2 * PdfTopBarRowHorizontalPadding.value + 2 * iconButton + PdfTopBarTitleEndPadding.value,
            widths.chromeDp,
            0.01f
        )
        assertEquals(iconButton, widths.nightInvertDp, 0.01f)
        assertEquals(
            2 * PdfTopBarCapsuleBorder.value + 2 * PdfTopBarCapsulePadding.value +
                maxOf(segment + 30f, iconButton) +
                maxOf(segment + 70f, iconButton) +
                PdfTopBarCapsuleSpacer.value + PdfTopBarCapsuleSpinnerSize.value +
                PdfTopBarCapsuleSpinnerGap.value,
            widths.bilingualCapsuleDp,
            0.01f
        )
        assertEquals(
            maxOf(toggleFixed + PdfTopBarToggleLabelGap.value + 50f, iconButton) +
                PdfTopBarTwoPageToggleSpacer.value,
            widths.twoPageToggleLabeledDp,
            0.01f
        )
        assertEquals(
            maxOf(toggleFixed, iconButton) + PdfTopBarTwoPageToggleSpacer.value,
            widths.twoPageToggleIconOnlyDp,
            0.01f
        )
        assertEquals(
            maxOf(toggleFixed + PdfTopBarToggleLabelGap.value + 90f, iconButton) +
                PdfTopBarNotesToggleSpacer.value,
            widths.notesToggleLabeledDp,
            0.01f
        )
        assertEquals(
            maxOf(toggleFixed, iconButton) + PdfTopBarNotesToggleSpacer.value,
            widths.notesToggleIconOnlyDp,
            0.01f
        )
    }

    @Test
    fun measuredWidthsMatchTheBudgetModelForEnglishAndChineseScales() {
        for (fontScale in floatArrayOf(1f, 1.5f, 2f)) {
            val enLabels = englishLabels()
            val englishMeasured = modelLabelWidths(ENGLISH, enLabels, fontScale)
            val englishWidths = buildPdfTopBarWidths(
                bilingualLabel = enLabels[0],
                twoPageLabel = enLabels[1],
                notesLabel = enLabels[2],
                labelWidthDp = { englishMeasured.getValue(it) }
            )
            assertEquals(
                "English top-bar widths at font scale $fontScale",
                english(fontScale),
                englishWidths
            )

            val zhLabels = chineseLabels()
            val chineseMeasured = modelLabelWidths(CHINESE, zhLabels, fontScale)
            val chineseWidths = buildPdfTopBarWidths(
                bilingualLabel = zhLabels[0],
                twoPageLabel = zhLabels[1],
                notesLabel = zhLabels[2],
                labelWidthDp = { chineseMeasured.getValue(it) }
            )
            assertEquals(
                "Chinese top-bar widths at font scale $fontScale",
                chinese(fontScale),
                chineseWidths
            )
        }
    }

    @Test
    fun narrowLabelsAndIconOnlyTogglesKeepTheFortyEightDpFloor() {
        val labels = chineseLabels()
        val widths = buildPdfTopBarWidths(
            bilingualLabel = labels[0],
            twoPageLabel = labels[1],
            notesLabel = labels[2],
            labelWidthDp = { 0f }
        )
        val touchTarget = PdfReaderAccessibility.MIN_TOUCH_TARGET_DP.toFloat()
        val capsuleChrome = 2 * PdfTopBarCapsuleBorder.value + 2 * PdfTopBarCapsulePadding.value +
            PdfTopBarCapsuleSpacer.value + PdfTopBarCapsuleSpinnerSize.value +
            PdfTopBarCapsuleSpinnerGap.value

        assertEquals(capsuleChrome + 2 * touchTarget, widths.bilingualCapsuleDp, 0.01f)
        assertEquals(touchTarget + PdfTopBarTwoPageToggleSpacer.value, widths.twoPageToggleIconOnlyDp, 0.01f)
        assertEquals(touchTarget + PdfTopBarNotesToggleSpacer.value, widths.notesToggleIconOnlyDp, 0.01f)
        assertEquals(
            "a labeled toggle never budgets below the touch target",
            touchTarget + PdfTopBarTwoPageToggleSpacer.value,
            widths.twoPageToggleLabeledDp,
            0.01f
        )
        assertEquals(
            touchTarget + PdfTopBarNotesToggleSpacer.value,
            widths.notesToggleLabeledDp,
            0.01f
        )
    }

    @Test
    fun measuredWidthsFeedTheTitleBudgetLikeTheSharedModel() {
        val labels = englishLabels()
        val fontScale = 2f
        val measured = modelLabelWidths(ENGLISH, labels, fontScale)
        val widths = buildPdfTopBarWidths(
            bilingualLabel = labels[0],
            twoPageLabel = labels[1],
            notesLabel = labels[2],
            labelWidthDp = { text -> measured.getValue(text) }
        )

        val layout = resolvePdfTopBarLayout(840, EXPANDED, widths, ALL_CONTROLS, fontScale = fontScale)

        assertEquals(
            resolvePdfTopBarLayout(840, EXPANDED, english(fontScale), ALL_CONTROLS, fontScale),
            layout
        )
        assertTrue(layout.titleWidthDp(840, widths, ALL_CONTROLS) >= floor(fontScale))
        assertFalse(layout.showToggleLabels)
        assertTrue(layout.inlineBilingualCapsule)
        assertTrue(layout.inlineModeToggles)
        assertTrue(layout.inlineNightInvert)
    }

    @Test
    fun unmeasurableLabelWidthsFallBackToTheThresholdLayout() {
        val labels = englishLabels()
        val widths = pdfTopBarWidthsOrNull {
            buildPdfTopBarWidths(
                bilingualLabel = labels[0],
                twoPageLabel = labels[1],
                notesLabel = labels[2],
                labelWidthDp = { if (it == "PDF") 20f else throw IllegalStateException("unmeasurable") }
            )
        }
        assertNull("a failed label measurement must not crash or invent widths", widths)
        assertNotNull(
            pdfTopBarWidthsOrNull {
                buildPdfTopBarWidths(
                    bilingualLabel = labels[0],
                    twoPageLabel = labels[1],
                    notesLabel = labels[2],
                    labelWidthDp = { 20f }
                )
            }
        )
        assertEquals(
            resolvePdfTopBarLayout(840, EXPANDED),
            resolvePdfTopBarLayout(840, EXPANDED, widths, ALL_CONTROLS, fontScale = 2f)
        )
    }

    @Test
    fun measurementStyleUsesThePaintedTwelveSpSemiBoldLabelStyle() {
        val base = TextStyle(fontSize = 16.sp, fontWeight = FontWeight.Normal)

        val style = pdfTopBarMeasureLabelStyle(base)

        assertTrue("font size must match the painted 12sp", style.fontSize == PdfTopBarLabelFontSize)
        assertTrue("font size value must be 12", style.fontSize.value == 12f)
        assertTrue("labels are painted SemiBold", style.fontWeight == FontWeight.SemiBold)
    }
}
