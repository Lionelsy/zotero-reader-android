package io.github.lionelsy.zoteroreader.ui.theme

import androidx.compose.material3.Typography
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.sp

val EditorialSans = FontFamily.SansSerif
val EditorialSerif = FontFamily.Serif
val EditorialMono = FontFamily.Monospace

// System families keep font scaling and Android language fallback intact.
val ZoteroStudyTypography = Typography(
    displayLarge = TextStyle(
        fontFamily = EditorialSerif,
        fontWeight = FontWeight.SemiBold,
        fontSize = 34.sp,
        lineHeight = 42.sp,
        letterSpacing = 0.sp
    ),
    displayMedium = TextStyle(
        fontFamily = EditorialSerif,
        fontWeight = FontWeight.SemiBold,
        fontSize = 30.sp,
        lineHeight = 38.sp,
        letterSpacing = 0.sp
    ),
    displaySmall = TextStyle(
        fontFamily = EditorialSerif,
        fontWeight = FontWeight.SemiBold,
        fontSize = 26.sp,
        lineHeight = 34.sp,
        letterSpacing = 0.sp
    ),
    headlineLarge = TextStyle(
        fontFamily = EditorialSerif,
        fontWeight = FontWeight.ExtraBold,
        fontSize = 26.sp,
        lineHeight = 33.sp,
        letterSpacing = 0.sp
    ),
    headlineMedium = TextStyle(
        fontFamily = EditorialSerif,
        fontWeight = FontWeight.SemiBold,
        fontSize = 21.sp,
        lineHeight = 29.sp,
        letterSpacing = 0.sp
    ),
    headlineSmall = TextStyle(
        fontFamily = EditorialSerif,
        fontWeight = FontWeight.SemiBold,
        fontSize = 18.sp,
        lineHeight = 25.sp,
        letterSpacing = 0.sp
    ),
    titleLarge = TextStyle(
        fontFamily = EditorialSans,
        fontWeight = FontWeight.SemiBold,
        fontSize = 17.sp,
        lineHeight = 23.sp,
        letterSpacing = 0.sp
    ),
    titleMedium = TextStyle(
        fontFamily = EditorialSans,
        fontWeight = FontWeight.SemiBold,
        fontSize = 15.sp,
        lineHeight = 21.sp,
        letterSpacing = 0.sp
    ),
    titleSmall = TextStyle(
        fontFamily = EditorialSans,
        fontWeight = FontWeight.Medium,
        fontSize = 13.5.sp,
        lineHeight = 19.sp,
        letterSpacing = 0.sp
    ),
    bodyLarge = TextStyle(
        fontFamily = EditorialSans,
        fontWeight = FontWeight.Normal,
        fontSize = 15.sp,
        lineHeight = 24.sp,
        letterSpacing = 0.1.sp
    ),
    bodyMedium = TextStyle(
        fontFamily = EditorialSans,
        fontWeight = FontWeight.Normal,
        fontSize = 13.5.sp,
        lineHeight = 20.sp,
        letterSpacing = 0.1.sp
    ),
    bodySmall = TextStyle(
        fontFamily = EditorialSans,
        fontWeight = FontWeight.Normal,
        fontSize = 12.sp,
        lineHeight = 17.sp,
        letterSpacing = 0.15.sp,
        fontFeatureSettings = "tnum"
    ),
    labelLarge = TextStyle(
        fontFamily = EditorialSans,
        fontWeight = FontWeight.Medium,
        fontSize = 13.sp,
        lineHeight = 18.sp,
        letterSpacing = 0.1.sp,
        fontFeatureSettings = "tnum"
    ),
    labelMedium = TextStyle(
        fontFamily = EditorialSans,
        fontWeight = FontWeight.Medium,
        fontSize = 11.sp,
        lineHeight = 15.sp,
        letterSpacing = 0.2.sp,
        fontFeatureSettings = "tnum"
    ),
    labelSmall = TextStyle(
        fontFamily = EditorialSans,
        fontWeight = FontWeight.Medium,
        fontSize = 11.sp,
        lineHeight = 15.sp,
        letterSpacing = 0.2.sp,
        fontFeatureSettings = "tnum"
    )
)

/**
 * Helper to apply tabular numerals (`tnum`) to any TextStyle for clean column alignment
 * of publication years, page progress, item counts, and file sizes.
 */
fun TextStyle.tabular(): TextStyle = copy(fontFeatureSettings = "tnum")

/** Fixed roles, computed once. Keep measured Material control styles separate from the masthead. */
internal object GazetteType {
    private fun style(family: FontFamily, weight: FontWeight, size: Int, leading: Int) =
        TextStyle(fontFamily = family, fontWeight = weight, fontSize = size.sp, lineHeight = leading.sp, letterSpacing = 0.sp)

    val masthead = style(EditorialSerif, FontWeight.Black, 22, 28)
    val narrowMasthead = style(EditorialSerif, FontWeight.Black, 19, 25)
    val section = style(EditorialSerif, FontWeight.ExtraBold, 17, 22)
    val paperTitle = style(EditorialSerif, FontWeight.Bold, 16, 22)
    val ordinal = style(EditorialSerif, FontWeight.ExtraBold, 25, 27).tabular()
    val metadata = style(EditorialSans, FontWeight.Medium, 12, 17).tabular()
    val match = style(EditorialSans, FontWeight.SemiBold, 12, 17)
    val leadTitle = style(EditorialSerif, FontWeight.Bold, 20, 23)
    val narrowLeadTitle = style(EditorialSerif, FontWeight.Bold, 19, 22)
    val kicker = style(EditorialSans, FontWeight.Bold, 11, 15)
    val folio = style(EditorialMono, FontWeight.SemiBold, 11, 16).tabular()
    val detailTitle = ZoteroStudyTypography.headlineLarge
    val narrowDetailTitle = style(EditorialSerif, FontWeight.ExtraBold, 24, 31)
    val source = style(EditorialSerif, FontWeight.Medium, 14, 18).tabular()
    val byline = style(EditorialSans, FontWeight.SemiBold, 13, 19)
    val abstractBody = style(EditorialSerif, FontWeight.Medium, 16, 27)
    val doi = style(EditorialMono, FontWeight.Medium, 12, 18).tabular()
    val count = style(EditorialMono, FontWeight.SemiBold, 12, 17).tabular()
    val queueTitle = style(EditorialSerif, FontWeight.ExtraBold, 15, 20).tabular()
    val confirmTitle = style(EditorialSerif, FontWeight.ExtraBold, 19, 25)
}
