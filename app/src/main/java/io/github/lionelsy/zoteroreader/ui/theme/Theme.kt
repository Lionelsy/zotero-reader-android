package io.github.lionelsy.zoteroreader.ui.theme

import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.ColorScheme
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Shapes
import androidx.compose.material3.darkColorScheme
import androidx.compose.material3.lightColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.ReadOnlyComposable
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.ui.unit.dp
import io.github.lionelsy.zoteroreader.domain.ThemeMode
import kotlin.math.pow

internal val EditorialLightColorScheme = lightColorScheme(
    primary = TerracottaLight,
    onPrimary = OnTerracottaLight,
    primaryContainer = TerracottaContainerLight,
    onPrimaryContainer = OnTerracottaContainerLight,
    secondary = SageLight,
    onSecondary = OnSageLight,
    secondaryContainer = SageContainerLight,
    onSecondaryContainer = OnSageContainerLight,
    tertiary = HoneyLight,
    onTertiary = OnHoneyLight,
    tertiaryContainer = HoneyContainerLight,
    onTertiaryContainer = OnHoneyContainerLight,
    error = BrickLight,
    onError = OnBrickLight,
    errorContainer = BrickContainerLight,
    onErrorContainer = OnBrickContainerLight,
    background = PaperBackground,
    onBackground = PaperOnBackground,
    surface = PaperSurface,
    onSurface = PaperOnSurface,
    surfaceVariant = PaperSurfaceVariant,
    onSurfaceVariant = PaperOnSurfaceVariant,
    surfaceContainerLowest = PaperSurfaceContainerLowest,
    surfaceContainerLow = PaperSurfaceContainerLow,
    surfaceContainer = PaperSurfaceContainer,
    surfaceContainerHigh = PaperSurfaceContainerHigh,
    surfaceContainerHighest = PaperSurfaceContainerHighest,
    outline = PaperOutline,
    outlineVariant = PaperOutlineVariant,
    surfaceDim = PaperSurfaceContainerHighest,
    surfaceBright = PaperSurfaceContainerLowest,
    // Snackbar / inverse surfaces: without these Material3 falls back to baseline purple tokens.
    inverseSurface = PaperOnBackground, // 13.9:1 with inverseOnSurface
    inverseOnSurface = PaperBackground,
    inversePrimary = TerracottaDark, // 5.3:1 on inverseSurface
)

internal val EditorialDarkColorScheme = darkColorScheme(
    primary = TerracottaDark,
    onPrimary = OnTerracottaDark,
    primaryContainer = TerracottaContainerDark,
    onPrimaryContainer = OnTerracottaContainerDark,
    secondary = SageDark,
    onSecondary = OnSageDark,
    secondaryContainer = SageContainerDark,
    onSecondaryContainer = OnSageContainerDark,
    tertiary = HoneyDark,
    onTertiary = OnHoneyDark,
    tertiaryContainer = HoneyContainerDark,
    onTertiaryContainer = OnHoneyContainerDark,
    error = BrickDark,
    onError = OnBrickDark,
    errorContainer = BrickContainerDark,
    onErrorContainer = OnBrickContainerDark,
    background = CocoaBackground,
    onBackground = CocoaOnBackground,
    surface = CocoaSurface,
    onSurface = CocoaOnSurface,
    surfaceVariant = CocoaSurfaceVariant,
    onSurfaceVariant = CocoaOnSurfaceVariant,
    surfaceContainerLowest = CocoaSurfaceContainerLowest,
    surfaceContainerLow = CocoaSurfaceContainerLow,
    surfaceContainer = CocoaSurfaceContainer,
    surfaceContainerHigh = CocoaSurfaceContainerHigh,
    surfaceContainerHighest = CocoaSurfaceContainerHighest,
    outline = CocoaOutline,
    outlineVariant = CocoaOutlineVariant,
    surfaceDim = CocoaSurfaceContainerLowest,
    surfaceBright = CocoaSurfaceContainerHighest,
    // Inverse of the dark scheme is the warm-paper light surface.
    inverseSurface = PaperSurface, // 12.9:1 with inverseOnSurface
    inverseOnSurface = PaperOnBackground,
    inversePrimary = TerracottaLight, // 5.9:1 on inverseSurface
)

/**
 * Four corner tiers, read through `MaterialTheme.shapes` by the B+ components:
 * 8dp for small tiles and tags (extraSmall), 14dp for buttons and blocks inside a card
 * (small / medium), 20dp for cards (large) and 28dp for sheets and dialogs (extraLarge).
 * Pills use [androidx.compose.foundation.shape.CircleShape] directly.
 */
private val EditorialShapes = Shapes(
    extraSmall = RoundedCornerShape(8.dp),
    small = RoundedCornerShape(14.dp),
    medium = RoundedCornerShape(14.dp),
    large = RoundedCornerShape(20.dp),
    extraLarge = RoundedCornerShape(28.dp)
)

val LocalStudyColors = staticCompositionLocalOf { LightStudyExtendedColors }

/**
 * Mirrors the [ZoteroStudyTheme] `highContrast` flag. Exposed so screens can strengthen
 * non-color cues (selected markers, state icons) when a high-contrast variant is active.
 */
val LocalHighContrast = staticCompositionLocalOf { false }

/**
 * Mirrors the resolved [ZoteroStudyTheme] dark-theme flag. Screens, notes, the PDF reader and the
 * system bars read the active app theme from here instead of querying the system directly; the
 * user's [ThemeMode] is resolved once in [ZoteroStudyTheme]. Defaults to `false` to match the
 * light fallback of [LocalStudyColors] / [LocalHighContrast].
 */
val LocalDarkTheme = staticCompositionLocalOf { false }

object ZoteroStudyTheme {
    val extendedColors: StudyExtendedColors
        @Composable
        @ReadOnlyComposable
        get() = LocalStudyColors.current

    val isHighContrast: Boolean
        @Composable
        @ReadOnlyComposable
        get() = LocalHighContrast.current
}

/**
 * Editorial Academic theme — deliberately preserves our curated Warm Paper & Cocoa
 * palette rather than overriding it with volatile wallpaper dynamic colors.
 *
 * [themeMode] selects the app appearance: [ThemeMode.SYSTEM] follows the device dark-theme
 * configuration, [ThemeMode.LIGHT] forces the light editorial palette, and [ThemeMode.DARK]
 * forces the dark one. The resolved flag drives Material colors, study extended colors and
 * [LocalDarkTheme] for every screen. [darkTheme] can still be passed explicitly by tests and
 * previews to override the resolved mode.
 *
 * [highContrast] is opt-in and only strengthens outlines / secondary text / state borders;
 * the editorial hue identity is unchanged. It is not auto-detected yet: the public system query
 * (`AccessibilityManager.isHighContrastTextEnabled`) is API 36 while this app compiles against
 * API 35, so a future settings toggle (or a compileSdk bump) must pass this flag explicitly.
 */
@Composable
fun ZoteroStudyTheme(
    themeMode: ThemeMode = ThemeMode.SYSTEM,
    highContrast: Boolean = false,
    darkTheme: Boolean = themeMode.resolveDarkTheme(isSystemInDarkTheme()),
    content: @Composable () -> Unit
) {
    val colorScheme = if (darkTheme) {
        EditorialDarkColorScheme.forContrast(highContrast, dark = true)
    } else {
        EditorialLightColorScheme.forContrast(highContrast, dark = false)
    }
    val extended = when {
        highContrast && darkTheme -> DarkHighContrastStudyExtendedColors
        highContrast -> LightHighContrastStudyExtendedColors
        darkTheme -> DarkStudyExtendedColors
        else -> LightStudyExtendedColors
    }

    CompositionLocalProvider(
        LocalStudyColors provides extended,
        LocalHighContrast provides highContrast,
        LocalDarkTheme provides darkTheme
    ) {
        MaterialTheme(
            colorScheme = colorScheme,
            typography = ZoteroStudyTypography,
            shapes = EditorialShapes,
            content = content
        )
    }
}

private fun ColorScheme.forContrast(highContrast: Boolean, dark: Boolean): ColorScheme {
    if (!highContrast) return this
    val strongOutline = if (dark) CocoaOutlineHighContrast else PaperOutlineHighContrast
    return copy(
        onSurfaceVariant = if (dark) {
            CocoaOnSurfaceVariantHighContrast
        } else {
            PaperOnSurfaceVariantHighContrast
        },
        outline = strongOutline,
        // Material dividers also become visibly stronger instead of hairline-only.
        outlineVariant = strongOutline
    )
}

/**
 * Accessibility tokens for the built-in PDF reader.
 *
 * The values are plain ARGB ints (no Compose types) so JVM unit tests can recompute the WCAG
 * contrast of exactly what the UI paints instead of re-declaring the palette in a test.
 */
object PdfReaderAccessibility {
    /** Android/Material minimum touch and layout target for interactive controls, in dp. */
    const val MIN_TOUCH_TARGET_DP: Int = 48

    /** WCAG 2.x AA minimum contrast for normal-size text (this includes 11sp placeholders). */
    const val MIN_TEXT_CONTRAST_RATIO: Double = 4.5

    /**
     * 11sp page-number placeholder label on the white light page sheet.
     * #6F6A61 measures 5.37:1; the previous #9A9388 measured only 3.04:1.
     */
    val pagePlaceholderLabelLightArgb: Int = 0xFF6F6A61.toInt()

    /**
     * 11sp page-number placeholder label on the #19191B night page sheet.
     * #9EA8B8 measures 7.31:1; the previous #778191 measured only 4.46:1.
     */
    val pagePlaceholderLabelNightArgb: Int = 0xFF9EA8B8.toInt()

    /** Actual page-sheet surfaces the placeholder label is drawn on. */
    val pagePlaceholderSurfaceLightArgb: Int = 0xFFFFFFFF.toInt()
    val pagePlaceholderSurfaceNightArgb: Int = 0xFF19191B.toInt()

    /** WCAG 2.x relative-luminance contrast ratio of two opaque ARGB colors. */
    fun contrastRatio(foregroundArgb: Int, backgroundArgb: Int): Double {
        val foreground = relativeLuminance(foregroundArgb)
        val background = relativeLuminance(backgroundArgb)
        return (maxOf(foreground, background) + 0.05) / (minOf(foreground, background) + 0.05)
    }

    fun meetsMinimumTextContrast(foregroundArgb: Int, backgroundArgb: Int): Boolean =
        contrastRatio(foregroundArgb, backgroundArgb) >= MIN_TEXT_CONTRAST_RATIO

    private fun relativeLuminance(argb: Int): Double {
        fun linearized(channel: Int): Double {
            val srgb = channel / 255.0
            return if (srgb <= 0.04045) srgb / 12.92 else ((srgb + 0.055) / 1.055).pow(2.4)
        }
        return 0.2126 * linearized((argb shr 16) and 0xFF) +
            0.7152 * linearized((argb shr 8) and 0xFF) +
            0.0722 * linearized(argb and 0xFF)
    }
}
