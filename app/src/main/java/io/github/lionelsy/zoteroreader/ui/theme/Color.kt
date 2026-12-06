package io.github.lionelsy.zoteroreader.ui.theme

import androidx.compose.runtime.Immutable
import androidx.compose.ui.graphics.Color

// =============================================================================
// Editorial Academic Color Palette
// Light: Warm Paper (宣纸暖白) | Dark: Graphite Study (护眼石墨)
// Strictly avoids harsh default Material purple; tuned for long academic reading.
// =============================================================================

// Light Theme — Warm Paper
val PaperBackground = Color(0xFFFAF9F6)
val PaperSurface = Color(0xFFFFFFFF)
val PaperSurfaceVariant = Color(0xFFF3F1EC)
val PaperSurfaceContainerLowest = Color(0xFFFFFFFF)
val PaperSurfaceContainerLow = Color(0xFFF7F5F0)
val PaperSurfaceContainer = Color(0xFFF2EFE9)
val PaperSurfaceContainerHigh = Color(0xFFECE8DF)
val PaperSurfaceContainerHighest = Color(0xFFE5E0D5)

// WCAG 1.4.11 (non-text contrast): >= 3:1 against every light surface it is drawn on.
// 3.82:1 on PaperBackground, 4.02:1 on PaperSurface, 3.06:1 on PaperSurfaceContainerHighest.
// The previous 0xFFC7C1B5 measured only 1.79:1 and made text-field / control outlines invisible
// to low-vision users.
val PaperOutline = Color(0xFF857E71)
val PaperOutlineVariant = Color(0xFFE6E2D8)
val PaperOnBackground = Color(0xFF181A1F)
val PaperOnSurface = Color(0xFF181A1F)
val PaperOnSurfaceVariant = Color(0xFF5D6470)

val AcademicNavyLight = Color(0xFF1E40AF)
val AcademicOnNavyLight = Color(0xFFFFFFFF)
val AcademicNavyContainerLight = Color(0xFFE8EEFC)
val AcademicOnNavyContainerLight = Color(0xFF142A73)

val CachedTealLight = Color(0xFF0F766E)
val CachedOnTealLight = Color(0xFFFFFFFF)
val CachedTealContainerLight = Color(0xFFE1F3F0)
val CachedOnTealContainerLight = Color(0xFF0A4A45)

val BilingualAmberLight = Color(0xFFB45309)
val BilingualOnAmberLight = Color(0xFFFFFFFF)
val BilingualAmberContainerLight = Color(0xFFFEF3DC)
val BilingualOnAmberContainerLight = Color(0xFF78350F)

val AcademicErrorLight = Color(0xFFB91C1C)
val AcademicOnErrorLight = Color(0xFFFFFFFF)
val AcademicErrorContainerLight = Color(0xFFFEE2E2)
val AcademicOnErrorContainerLight = Color(0xFF7F1D1D)

// Dark Theme — Graphite Study
val GraphiteBackground = Color(0xFF101216)
val GraphiteSurface = Color(0xFF171A20)
val GraphiteSurfaceVariant = Color(0xFF20242C)
val GraphiteSurfaceContainerLowest = Color(0xFF0D0F12)
val GraphiteSurfaceContainerLow = Color(0xFF14171C)
val GraphiteSurfaceContainer = Color(0xFF1B1F26)
val GraphiteSurfaceContainerHigh = Color(0xFF232831)
val GraphiteSurfaceContainerHighest = Color(0xFF2B313C)

// WCAG 1.4.11: 4.37:1 on GraphiteSurface, 3.28:1 on GraphiteSurfaceContainerHighest.
// The previous 0xFF474F5E measured 2.11:1 on GraphiteSurface.
val GraphiteOutline = Color(0xFF748095)
val GraphiteOutlineVariant = Color(0xFF2B303B)
val GraphiteOnBackground = Color(0xFFE7EAF0)
val GraphiteOnSurface = Color(0xFFE7EAF0)
val GraphiteOnSurfaceVariant = Color(0xFF949CA9)

val AcademicNavyDark = Color(0xFF6B9BFF)
val AcademicOnNavyDark = Color(0xFF0B1F4D)
val AcademicNavyContainerDark = Color(0xFF1D2D52)
val AcademicOnNavyContainerDark = Color(0xFFDCE7FF)

val CachedTealDark = Color(0xFF4FD1C5)
val CachedOnTealDark = Color(0xFF072F2C)
val CachedTealContainerDark = Color(0xFF133836)
val CachedOnTealContainerDark = Color(0xFFC6F6F1)

val BilingualAmberDark = Color(0xFFF5B056)
val BilingualOnAmberDark = Color(0xFF3B2102)
val BilingualAmberContainerDark = Color(0xFF3A2912)
val BilingualOnAmberContainerDark = Color(0xFFFDE3BC)

val AcademicErrorDark = Color(0xFFF87171)
val AcademicOnErrorDark = Color(0xFF450A0A)
val AcademicErrorContainerDark = Color(0xFF3E181B)
val AcademicOnErrorContainerDark = Color(0xFFFECACA)

// =============================================================================
// High-contrast variants
// Applied only when the system "high contrast text" accessibility setting is on.
// Text targets WCAG AAA (>= 7:1); non-text outlines target >= 4.5:1.
// =============================================================================

val PaperOnSurfaceVariantHighContrast = Color(0xFF3A3F49) // 10.0:1 on PaperBackground
val PaperOutlineHighContrast = Color(0xFF6F6A60) // 5.11:1 on PaperBackground, 4.08:1 on highest container

val GraphiteOnSurfaceVariantHighContrast = Color(0xFFBBC2CD) // 9.72:1 on GraphiteSurface
val GraphiteOutlineHighContrast = Color(0xFF8A94A8) // 5.71:1 on GraphiteSurface, 4.28:1 on highest container

/**
 * Semantic accent & surface tokens tailored for Editorial Academic cards,
 * reading status dots, and subtle borders.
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
    val quoteTint: Color
)

val LightStudyExtendedColors = StudyExtendedColors(
    hairlineDivider = Color(0xFFE6E2D8),
    inputBorder = Color(0xFF948D80),
    selectedCardBackground = Color(0xFFF0F4FD),
    selectedCardBorder = Color(0xFFBACDF7),
    unreadDot = AcademicNavyLight,
    cachedBadgeText = CachedTealLight,
    cachedBadgeBg = CachedTealContainerLight,
    bilingualBadgeText = BilingualAmberLight,
    bilingualBadgeBg = BilingualAmberContainerLight,
    bilingualBadgeBorder = Color(0xFFF0D39A),
    warningBg = Color(0xFFFFF8EB),
    warningBorder = Color(0xFFF2D29B),
    warningText = Color(0xFF92400E),
    notePaperSurface = Color(0xFFFFFEFB),
    quoteTint = Color(0xFFF6F4EE)
)

val DarkStudyExtendedColors = StudyExtendedColors(
    hairlineDivider = Color(0xFF2B303B),
    inputBorder = Color(0xFF646E80),
    selectedCardBackground = Color(0xFF1A253D),
    selectedCardBorder = Color(0xFF334E85),
    unreadDot = AcademicNavyDark,
    cachedBadgeText = CachedTealDark,
    cachedBadgeBg = CachedTealContainerDark,
    bilingualBadgeText = BilingualAmberDark,
    bilingualBadgeBg = BilingualAmberContainerDark,
    bilingualBadgeBorder = Color(0xFF66481F),
    warningBg = Color(0xFF2B2112),
    warningBorder = Color(0xFF664B21),
    warningText = Color(0xFFF8C677),
    notePaperSurface = Color(0xFF15181E),
    quoteTint = Color(0xFF1C2028)
)

/**
 * Extended tokens for the system high-contrast mode. Selection, warning and input boundaries are
 * raised to >= 3:1 so state is not conveyed by tint alone. Base-palette borders stay softer.
 */
val LightHighContrastStudyExtendedColors = LightStudyExtendedColors.copy(
    hairlineDivider = PaperOutlineHighContrast,
    inputBorder = PaperOutlineHighContrast,
    selectedCardBorder = AcademicNavyLight, // 7.9:1 on selectedCardBackground
    warningBorder = BilingualAmberLight, // 4.8:1 on warningBg
    bilingualBadgeBorder = BilingualAmberLight
)

val DarkHighContrastStudyExtendedColors = DarkStudyExtendedColors.copy(
    hairlineDivider = GraphiteOutlineHighContrast,
    inputBorder = GraphiteOutlineHighContrast,
    selectedCardBorder = AcademicNavyDark, // 5.6:1 on selectedCardBackground
    warningBorder = BilingualAmberDark, // 10.0:1 on warningBg
    bilingualBadgeBorder = BilingualAmberDark
)
