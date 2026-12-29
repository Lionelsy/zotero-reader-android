package io.github.lionelsy.zoteroreader.ui.theme

import androidx.compose.runtime.Immutable
import androidx.compose.ui.graphics.Color

// Oxblood Gazette. The broadsheet uses background, with surface reserved for inset panels.
val PaperBackground = Color(0xFFF3ECDD)
val PaperSurface = Color(0xFFE8DEC9)
val PaperSurfaceVariant = PaperSurface
val PaperSurfaceContainerLowest = Color(0xFFFCF7EE)
val PaperSurfaceContainerLow = Color(0xFFF6EFE1)
val PaperSurfaceContainer = Color(0xFFEFE5D3)
val PaperSurfaceContainerHigh = Color(0xFFEBE0CE)
val PaperSurfaceContainerHighest = PaperSurface

val PaperOutline = Color(0xFF796B5A)
val PaperOutlineVariant = Color(0xFFC4BAAA)
val PaperOnBackground = Color(0xFF1D1A16)
val PaperOnSurface = PaperOnBackground
val PaperOnSurfaceVariant = Color(0xFF5B5144)

val OxbloodLight = Color(0xFF8A1F24)
val OnOxbloodLight = Color(0xFFFFF6E8)
val OxbloodContainerLight = Color(0xFFEDDFCD)
val OnOxbloodContainerLight = Color(0xFF5A141A)

// Sage indicates offline availability. Honey indicates the bilingual edition or a warning.
val SageLight = Color(0xFF4B6743)
val OnSageLight = Color(0xFFFFFFFF)
val SageContainerLight = Color(0xFFDCE5D2)
val OnSageContainerLight = Color(0xFF2F4529)

val HoneyLight = Color(0xFF7D5410)
val OnHoneyLight = Color(0xFFFFFFFF)
val HoneyContainerLight = Color(0xFFF1E2BF)
val OnHoneyContainerLight = Color(0xFF5A3A08)

// Brick is reserved for destructive actions and errors.
val BrickLight = Color(0xFF9B2A14)
val OnBrickLight = Color(0xFFFFFFFF)
val BrickContainerLight = Color(0xFFFCE3DD)
val OnBrickContainerLight = Color(0xFF721F0F)

val CocoaBackground = Color(0xFF1B1715)
val CocoaSurface = Color(0xFF28221F)
val CocoaSurfaceVariant = Color(0xFF302925)
val CocoaSurfaceContainerLowest = Color(0xFF130F0D)
val CocoaSurfaceContainerLow = Color(0xFF201B18)
val CocoaSurfaceContainer = CocoaSurface
val CocoaSurfaceContainerHigh = CocoaSurfaceVariant
val CocoaSurfaceContainerHighest = Color(0xFF392F2A)

val CocoaOutline = Color(0xFF998C7D)
val CocoaOutlineVariant = Color(0xFF554940)
val CocoaOnBackground = Color(0xFFF4EBDD)
val CocoaOnSurface = CocoaOnBackground
val CocoaOnSurfaceVariant = Color(0xFFC7B7A3)

val OxbloodDark = Color(0xFFEAA09A)
val OnOxbloodDark = Color(0xFF2E1917)
val OxbloodContainerDark = Color(0xFF392521)
val OnOxbloodContainerDark = Color(0xFFF8DBD7)

val SageDark = Color(0xFFA7C598)
val OnSageDark = Color(0xFF1B2A16)
val SageContainerDark = Color(0xFF2C3828)
val OnSageContainerDark = Color(0xFFCFE3C0)

val HoneyDark = Color(0xFFE2BE7A)
val OnHoneyDark = Color(0xFF3B2A08)
val HoneyContainerDark = Color(0xFF3E3220)
val OnHoneyContainerDark = Color(0xFFF0D49A)

val BrickDark = Color(0xFFFFAC89)
val OnBrickDark = Color(0xFF441707)
val BrickContainerDark = Color(0xFF48251E)
val OnBrickContainerDark = Color(0xFFFFDAD1)

// The highContrast flag is supplied explicitly to ZoteroStudyTheme.
val PaperOnSurfaceVariantHighContrast = Color(0xFF372D25)
val PaperOutlineHighContrast = PaperOnSurfaceVariant
val CocoaOnSurfaceVariantHighContrast = Color(0xFFF0E6D9)
val CocoaOutlineHighContrast = CocoaOnSurfaceVariant

// Badge text stays neutral and independent of both the page ink and the selected-row tint.
private val StatusTextLight = Color(0xFF4A3F36)
private val StatusTextDark = Color(0xFFD9CCC0)

/**
 * [gazetteMeta] is limited to plain background paper. Use Material onSurfaceVariant on
 * panels and selected rows. [gazetteRule] draws the masthead and section rules.
 * [gazetteRail] is decorative. Interactive boundaries use [inputBorder] or [selectedCardBorder].
 */
@Immutable
data class StudyExtendedColors(
    val hairlineDivider: Color,
    val inputBorder: Color,
    val selectedCardBackground: Color,
    val selectedCardBorder: Color,
    val unreadDot: Color,
    val cachedBadgeText: Color,
    val cachedBadgeBg: Color,
    val bilingualBadgeText: Color,
    val bilingualBadgeBg: Color,
    val bilingualBadgeBorder: Color,
    val warningBg: Color,
    val warningBorder: Color,
    val warningText: Color,
    val notePaperSurface: Color,
    val quoteTint: Color,
    val cachedBadgeIcon: Color,
    val bilingualBadgeIcon: Color,
    val queuedBadgeText: Color,
    val queuedBadgeBg: Color,
    val queuedBadgeIcon: Color,
    val gazetteMeta: Color,
    val gazetteRule: Color,
    val gazetteRail: Color
)

val LightStudyExtendedColors = StudyExtendedColors(
    hairlineDivider = PaperOutlineVariant,
    inputBorder = PaperOutline,
    selectedCardBackground = OxbloodContainerLight,
    selectedCardBorder = OxbloodLight,
    unreadDot = OxbloodLight,
    cachedBadgeText = StatusTextLight,
    cachedBadgeBg = SageContainerLight,
    bilingualBadgeText = Color(0xFF2F2721),
    bilingualBadgeBg = HoneyContainerLight,
    bilingualBadgeBorder = HoneyLight,
    warningBg = Color(0xFFF7EBD0),
    warningBorder = HoneyLight,
    warningText = HoneyLight,
    notePaperSurface = PaperBackground,
    quoteTint = PaperSurface,
    cachedBadgeIcon = SageLight,
    bilingualBadgeIcon = HoneyLight,
    queuedBadgeText = StatusTextLight,
    queuedBadgeBg = Color(0xFFECE3D5),
    queuedBadgeIcon = PaperOnSurfaceVariant,
    gazetteMeta = Color(0xFF6E6557),
    gazetteRule = PaperOnBackground,
    gazetteRail = Color(0xFF998D7A)
)

val DarkStudyExtendedColors = StudyExtendedColors(
    hairlineDivider = CocoaOutlineVariant,
    inputBorder = CocoaOutline,
    selectedCardBackground = OxbloodContainerDark,
    selectedCardBorder = OxbloodDark,
    unreadDot = OxbloodDark,
    cachedBadgeText = StatusTextDark,
    cachedBadgeBg = SageContainerDark,
    bilingualBadgeText = Color(0xFFF3EADF),
    bilingualBadgeBg = HoneyContainerDark,
    bilingualBadgeBorder = HoneyDark,
    warningBg = HoneyContainerDark,
    warningBorder = HoneyDark,
    warningText = HoneyDark,
    notePaperSurface = CocoaBackground,
    quoteTint = CocoaSurface,
    cachedBadgeIcon = SageDark,
    bilingualBadgeIcon = HoneyDark,
    queuedBadgeText = StatusTextDark,
    queuedBadgeBg = Color(0xFF2E2620),
    queuedBadgeIcon = CocoaOnSurfaceVariant,
    gazetteMeta = CocoaOnSurfaceVariant,
    gazetteRule = Color(0xFFCEBEAD),
    gazetteRail = Color(0xFF8C8074)
)

val LightHighContrastStudyExtendedColors = LightStudyExtendedColors.copy(
    hairlineDivider = PaperOutlineHighContrast,
    inputBorder = PaperOutlineHighContrast,
    gazetteMeta = PaperOnSurfaceVariantHighContrast,
    gazetteRail = PaperOutlineHighContrast
)

val DarkHighContrastStudyExtendedColors = DarkStudyExtendedColors.copy(
    hairlineDivider = CocoaOutlineHighContrast,
    inputBorder = CocoaOutlineHighContrast,
    gazetteMeta = CocoaOnSurfaceVariantHighContrast,
    gazetteRail = CocoaOutlineHighContrast
)
