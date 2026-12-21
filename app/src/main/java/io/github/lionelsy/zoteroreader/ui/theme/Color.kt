package io.github.lionelsy.zoteroreader.ui.theme

import androidx.compose.runtime.Immutable
import androidx.compose.ui.graphics.Color

// =============================================================================
// Warm Study Color Palette (v1.3.0 "B+"): light = Oat & Cream paper, dark = Cocoa.
// One hue family for actions (terracotta), low-saturation sage / honey for state,
// and a warm neutral ramp for text. Deliberately no wallpaper dynamic colors.
// Every text/background pair below is held to WCAG AA by ThemeContrastTest, which
// also checks the full text-token x surface cross product (see this file's tokens).
// =============================================================================

// Light Theme — Oat canvas (#F5EEE3) with cream cards (#FDF8F0).
val PaperBackground = Color(0xFFF5EEE3)
val PaperSurface = Color(0xFFFDF8F0)
val PaperSurfaceVariant = Color(0xFFECE3D5)
val PaperSurfaceContainerLowest = Color(0xFFFFFCF7)
val PaperSurfaceContainerLow = Color(0xFFFBF5EB)
val PaperSurfaceContainer = Color(0xFFF1E9DC)
val PaperSurfaceContainerHigh = Color(0xFFECE3D5)
val PaperSurfaceContainerHighest = Color(0xFFE7DDCE)

// WCAG 1.4.11 (non-text contrast): >= 3:1 against every surface it is drawn on.
// 3.71:1 on PaperBackground, 4.04:1 on PaperSurface, 3.18:1 on PaperSurfaceContainerHighest,
// 3.15:1 on the selected card tint.
val PaperOutline = Color(0xFF8A7767)
val PaperOutlineVariant = Color(0xFFE4D9C9)
val PaperOnBackground = Color(0xFF2F2721)
val PaperOnSurface = Color(0xFF2F2721)
val PaperOnSurfaceVariant = Color(0xFF6A5C4E)

// Terracotta: the single action hue (primary buttons, links, unread dot, selection).
val TerracottaLight = Color(0xFF974B29)
val OnTerracottaLight = Color(0xFFFFF6EE)
val TerracottaContainerLight = Color(0xFFF0D9CA)
val OnTerracottaContainerLight = Color(0xFF6E3116)

// Sage: "available offline" state.
val SageLight = Color(0xFF4B6743)
val OnSageLight = Color(0xFFFFFFFF)
val SageContainerLight = Color(0xFFDCE5D2)
val OnSageContainerLight = Color(0xFF2F4529)

// Honey: translated / bilingual edition state.
val HoneyLight = Color(0xFF7D5410)
val OnHoneyLight = Color(0xFFFFFFFF)
val HoneyContainerLight = Color(0xFFF1E2BF)
val OnHoneyContainerLight = Color(0xFF5A3A08)

// Brick: errors only. Never used for decoration.
val BrickLight = Color(0xFFA33A2E)
val OnBrickLight = Color(0xFFFFFFFF)
val BrickContainerLight = Color(0xFFF5DCD5)
val OnBrickContainerLight = Color(0xFF6E221A)

// Dark Theme — Cocoa Study
val CocoaBackground = Color(0xFF171311)
val CocoaSurface = Color(0xFF211B17)
val CocoaSurfaceVariant = Color(0xFF2E2620)
val CocoaSurfaceContainerLowest = Color(0xFF100D0B)
val CocoaSurfaceContainerLow = Color(0xFF1C1714)
val CocoaSurfaceContainer = Color(0xFF27201B)
val CocoaSurfaceContainerHigh = Color(0xFF2E2620)
val CocoaSurfaceContainerHighest = Color(0xFF362C25)

// WCAG 1.4.11: 6.34:1 on CocoaSurface, 5.07:1 on CocoaSurfaceContainerHighest.
val CocoaOutline = Color(0xFFA99C8D)
val CocoaOutlineVariant = Color(0xFF332A24)
val CocoaOnBackground = Color(0xFFF3EADF)
val CocoaOnSurface = Color(0xFFF3EADF)
val CocoaOnSurfaceVariant = Color(0xFFC3B3A1)

val TerracottaDark = Color(0xFFEBA986)
val OnTerracottaDark = Color(0xFF3B1A0B)
val TerracottaContainerDark = Color(0xFF4A2A1D)
val OnTerracottaContainerDark = Color(0xFFF3CDB8)

val SageDark = Color(0xFFA7C598)
val OnSageDark = Color(0xFF1B2A16)
val SageContainerDark = Color(0xFF2C3828)
val OnSageContainerDark = Color(0xFFCFE3C0)

val HoneyDark = Color(0xFFE2BE7A)
val OnHoneyDark = Color(0xFF3B2A08)
val HoneyContainerDark = Color(0xFF3E3220)
val OnHoneyContainerDark = Color(0xFFF0D49A)

val BrickDark = Color(0xFFF2A08E)
val OnBrickDark = Color(0xFF4A150C)
val BrickContainerDark = Color(0xFF44231D)
val OnBrickContainerDark = Color(0xFFFFDAD1)

// =============================================================================
// High-contrast variants
// Applied only when the system "high contrast text" accessibility setting is on.
// Text targets WCAG AAA (>= 7:1); non-text outlines target >= 4.5:1.
// =============================================================================

val PaperOnSurfaceVariantHighContrast = Color(0xFF3A2F27) // 11.28:1 on PaperBackground
val PaperOutlineHighContrast = Color(0xFF6B5A49) // 5.72:1 on PaperBackground, 4.91:1 on highest container

val CocoaOnSurfaceVariantHighContrast = Color(0xFFEEE4D7) // 14.69:1 on CocoaBackground
val CocoaOutlineHighContrast = Color(0xFFC9BCAD) // 9.92:1 on CocoaBackground, 7.31:1 on highest container

/**
 * Semantic accent & surface tokens tailored for study cards, reading status chips
 * and subtle dividers.
 *
 * Status chips follow the "B+" rule: their text is always a neutral on-surface colour
 * ([cachedBadgeText], [bilingualBadgeText], [queuedBadgeText]); the hue lives only in the
 * chip background and in the icon tint, so a list of chips reads as text, not as noise.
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
    val queuedBadgeIcon: Color
)

val LightStudyExtendedColors = StudyExtendedColors(
    hairlineDivider = PaperOutlineVariant,
    inputBorder = PaperOutline,
    selectedCardBackground = TerracottaContainerLight,
    selectedCardBorder = TerracottaLight,
    unreadDot = TerracottaLight,
    cachedBadgeText = Color(0xFF4A3F36),
    cachedBadgeBg = SageContainerLight,
    bilingualBadgeText = PaperOnSurface,
    bilingualBadgeBg = HoneyContainerLight,
    bilingualBadgeBorder = Color(0xFFE4D0A0),
    warningBg = Color(0xFFF7EBD0),
    warningBorder = Color(0xFFE4D0A0),
    warningText = HoneyLight,
    notePaperSurface = Color(0xFFF8F0E2),
    quoteTint = PaperSurfaceVariant,
    cachedBadgeIcon = SageLight,
    bilingualBadgeIcon = HoneyLight,
    queuedBadgeText = Color(0xFF4A3F36),
    queuedBadgeBg = PaperSurfaceVariant,
    queuedBadgeIcon = PaperOnSurfaceVariant
)

val DarkStudyExtendedColors = StudyExtendedColors(
    hairlineDivider = CocoaOutlineVariant,
    inputBorder = CocoaOutline,
    selectedCardBackground = TerracottaContainerDark,
    selectedCardBorder = TerracottaDark,
    unreadDot = TerracottaDark,
    cachedBadgeText = Color(0xFFD9CCC0),
    cachedBadgeBg = SageContainerDark,
    bilingualBadgeText = CocoaOnSurface,
    bilingualBadgeBg = HoneyContainerDark,
    bilingualBadgeBorder = Color(0xFF5C4A2A),
    warningBg = HoneyContainerDark,
    warningBorder = Color(0xFF5C4A2A),
    warningText = HoneyDark,
    notePaperSurface = Color(0xFF27201B),
    quoteTint = CocoaSurfaceVariant,
    cachedBadgeIcon = SageDark,
    bilingualBadgeIcon = HoneyDark,
    queuedBadgeText = Color(0xFFD9CCC0),
    queuedBadgeBg = CocoaSurfaceVariant,
    queuedBadgeIcon = CocoaOnSurfaceVariant
)

/**
 * Extended tokens for the system high-contrast mode. Selection, warning and input boundaries are
 * raised to >= 3:1 so state is not conveyed by tint alone. Base-palette borders stay softer.
 */
val LightHighContrastStudyExtendedColors = LightStudyExtendedColors.copy(
    hairlineDivider = PaperOutlineHighContrast,
    inputBorder = PaperOutlineHighContrast,
    selectedCardBorder = TerracottaLight, // 4.62:1 on selectedCardBackground
    warningBorder = HoneyLight, // 5.29:1 on warningBg
    bilingualBadgeBorder = HoneyLight
)

val DarkHighContrastStudyExtendedColors = DarkStudyExtendedColors.copy(
    hairlineDivider = CocoaOutlineHighContrast,
    inputBorder = CocoaOutlineHighContrast,
    selectedCardBorder = TerracottaDark, // 6.43:1 on selectedCardBackground
    warningBorder = HoneyDark, // 7.06:1 on warningBg
    bilingualBadgeBorder = HoneyDark
)
