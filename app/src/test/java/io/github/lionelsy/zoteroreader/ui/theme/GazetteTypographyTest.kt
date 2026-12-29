package io.github.lionelsy.zoteroreader.ui.theme

import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.unit.sp
import org.junit.Assert.assertEquals
import org.junit.Test

class GazetteTypographyTest {
    private fun checkRole(
        style: TextStyle,
        family: FontFamily,
        weight: Int,
        size: Float,
        line: Int,
        spacing: Float = 0f,
        numbers: Boolean = false
    ) {
        assertEquals(family, style.fontFamily)
        assertEquals(weight, style.fontWeight?.weight)
        assertEquals(size.sp, style.fontSize)
        assertEquals(line.sp, style.lineHeight)
        assertEquals(spacing.sp, style.letterSpacing)
        assertEquals(if (numbers) "tnum" else null, style.fontFeatureSettings)
    }

    @Test
    fun materialRolesKeepTheirSystemFamiliesAndMeasurementContracts() = with(ZoteroStudyTypography) {
        val serif = FontFamily.Serif
        val sans = FontFamily.SansSerif
        checkRole(displayLarge, serif, 600, 34f, 42)
        checkRole(displayMedium, serif, 600, 30f, 38)
        checkRole(displaySmall, serif, 600, 26f, 34)
        checkRole(headlineLarge, serif, 800, 26f, 33)
        checkRole(headlineMedium, serif, 600, 21f, 29)
        checkRole(headlineSmall, serif, 600, 18f, 25)
        checkRole(titleLarge, sans, 600, 17f, 23)
        checkRole(titleMedium, sans, 600, 15f, 21)
        checkRole(titleSmall, sans, 500, 13.5f, 19)
        checkRole(bodyLarge, sans, 400, 15f, 24, 0.1f)
        checkRole(bodyMedium, sans, 400, 13.5f, 20, 0.1f)
        checkRole(bodySmall, sans, 400, 12f, 17, 0.15f, true)
        checkRole(labelLarge, sans, 500, 13f, 18, 0.1f, true)
        checkRole(labelMedium, sans, 500, 11f, 15, 0.2f, true)
        checkRole(labelSmall, sans, 500, 11f, 15, 0.2f, true)
    }

    @Test
    fun editorialRolesKeepNumericAlignmentSeparateFromProse() = with(GazetteType) {
        val serif = FontFamily.Serif
        val sans = FontFamily.SansSerif
        val mono = FontFamily.Monospace
        checkRole(masthead, serif, 900, 22f, 28)
        checkRole(narrowMasthead, serif, 900, 19f, 25)
        checkRole(section, serif, 800, 17f, 22)
        checkRole(paperTitle, serif, 700, 16f, 22)
        checkRole(ordinal, serif, 800, 25f, 27, numbers = true)
        checkRole(metadata, sans, 500, 12f, 17, numbers = true)
        checkRole(match, sans, 600, 12f, 17)
        checkRole(leadTitle, serif, 700, 20f, 23)
        checkRole(narrowLeadTitle, serif, 700, 19f, 22)
        checkRole(kicker, sans, 700, 11f, 15)
        checkRole(folio, mono, 600, 11f, 16, numbers = true)
        checkRole(detailTitle, serif, 800, 26f, 33)
        checkRole(narrowDetailTitle, serif, 800, 24f, 31)
        checkRole(source, serif, 500, 14f, 18, numbers = true)
        checkRole(byline, sans, 600, 13f, 19)
        checkRole(abstractBody, serif, 500, 16f, 27)
        checkRole(doi, mono, 500, 12f, 18, numbers = true)
        checkRole(count, mono, 600, 12f, 17, numbers = true)
        checkRole(queueTitle, serif, 800, 15f, 20, numbers = true)
        checkRole(confirmTitle, serif, 800, 19f, 25)
    }
}
