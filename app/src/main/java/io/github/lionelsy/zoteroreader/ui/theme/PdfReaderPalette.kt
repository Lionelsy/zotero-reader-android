package io.github.lionelsy.zoteroreader.ui.theme

import androidx.compose.runtime.Immutable
import androidx.compose.ui.graphics.Color

/**
 * Semantic colour palette for the built-in PDF reader.
 *
 * The reader owns its light/dark pair selected only by the reader's night-invert switch; it does
 * not follow `LocalDarkTheme` or the app high-contrast preference. ARGB integers and float alphas
 * are the single testable source of truth so plain JVM tests can verify exact values and WCAG
 * contrast without a Compose runtime, while the matching [Color] properties are what composables
 * paint. The accent values mirror the Academic Navy / Bilingual Amber constants in Color.kt; they
 * are kept here as plain ints so the complete reader palette is one testable table.
 */
@Immutable
data class PdfReaderPalette(
    // Surfaces, chrome layers and dividers
    val canvasArgb: Int,
    val pageSheetSurfaceArgb: Int,
    val pageSheetBorderArgb: Int?,
    val pageSheetShadowBaseArgb: Int,
    val pageSheetShadowAmbientAlpha: Float,
    val pageSheetShadowSpotAlpha: Float,
    val glassSurfaceArgb: Int,
    val menuContainerArgb: Int,
    val splitPaneBackgroundArgb: Int,
    val splitPaneDividerArgb: Int,
    val splitPaneCardArgb: Int,
    val borderArgb: Int,
    val errorCardArgb: Int,
    val errorCardBorderArgb: Int,
    val capsuleTrackArgb: Int,
    val capsuleTrackBorderArgb: Int,
    val sliderInactiveTrackArgb: Int,
    val splitTabInactiveBackgroundArgb: Int,
    val transparentArgb: Int,
    // Text tokens
    val textPrimaryArgb: Int,
    val chromeSecondaryTextArgb: Int,
    val menuErrorTextArgb: Int,
    val pageSheetErrorContentArgb: Int,
    val pagePlaceholderLabelArgb: Int,
    val loadingPrimaryTextArgb: Int,
    val loadingSecondaryTextArgb: Int,
    val errorCardDetailTextArgb: Int,
    val splitPaneBodyTextArgb: Int,
    val splitPaneSecondaryTextArgb: Int,
    val capsuleInactiveTextArgb: Int,
    val toolbarToggleForegroundArgb: Int,
    val splitTabInactiveForegroundArgb: Int,
    // Accents and annotation data fallback
    val accentArgb: Int,
    val onAccentArgb: Int,
    val bilingualAccentArgb: Int,
    val onBilingualAccentArgb: Int,
    val annotationHighlightFallbackArgb: Int
) {
    val canvas: Color get() = Color(canvasArgb)
    val pageSheetSurface: Color get() = Color(pageSheetSurfaceArgb)
    val pageSheetBorder: Color? get() = pageSheetBorderArgb?.let { Color(it) }
    val pageSheetShadowAmbient: Color
        get() = Color(pageSheetShadowBaseArgb).copy(alpha = pageSheetShadowAmbientAlpha)
    val pageSheetShadowSpot: Color
        get() = Color(pageSheetShadowBaseArgb).copy(alpha = pageSheetShadowSpotAlpha)
    val glassSurface: Color get() = Color(glassSurfaceArgb)
    val menuContainer: Color get() = Color(menuContainerArgb)
    val splitPaneBackground: Color get() = Color(splitPaneBackgroundArgb)
    val splitPaneDivider: Color get() = Color(splitPaneDividerArgb)
    val splitPaneCard: Color get() = Color(splitPaneCardArgb)
    val border: Color get() = Color(borderArgb)
    val errorCard: Color get() = Color(errorCardArgb)
    val errorCardBorder: Color get() = Color(errorCardBorderArgb)
    val capsuleTrack: Color get() = Color(capsuleTrackArgb)
    val capsuleTrackBorder: Color get() = Color(capsuleTrackBorderArgb)
    val sliderInactiveTrack: Color get() = Color(sliderInactiveTrackArgb)
    val splitTabInactiveBackground: Color get() = Color(splitTabInactiveBackgroundArgb)
    val transparent: Color get() = Color(transparentArgb)
    val textPrimary: Color get() = Color(textPrimaryArgb)
    val chromeSecondaryText: Color get() = Color(chromeSecondaryTextArgb)
    val menuErrorText: Color get() = Color(menuErrorTextArgb)
    val pageSheetErrorContent: Color get() = Color(pageSheetErrorContentArgb)
    val pagePlaceholderLabel: Color get() = Color(pagePlaceholderLabelArgb)
    val loadingPrimaryText: Color get() = Color(loadingPrimaryTextArgb)
    val loadingSecondaryText: Color get() = Color(loadingSecondaryTextArgb)
    val errorCardDetailText: Color get() = Color(errorCardDetailTextArgb)
    val splitPaneBodyText: Color get() = Color(splitPaneBodyTextArgb)
    val splitPaneSecondaryText: Color get() = Color(splitPaneSecondaryTextArgb)
    val capsuleInactiveText: Color get() = Color(capsuleInactiveTextArgb)
    val toolbarToggleForeground: Color get() = Color(toolbarToggleForegroundArgb)
    val splitTabInactiveForeground: Color get() = Color(splitTabInactiveForegroundArgb)
    val accent: Color get() = Color(accentArgb)
    val onAccent: Color get() = Color(onAccentArgb)
    val bilingualAccent: Color get() = Color(bilingualAccentArgb)
    val onBilingualAccent: Color get() = Color(onBilingualAccentArgb)
    val annotationHighlightFallback: Color get() = Color(annotationHighlightFallbackArgb)
}

/** Reader palette with night-invert off (the warm paper surfaces). */
val LightPdfReaderPalette: PdfReaderPalette = PdfReaderPalette(
    canvasArgb = 0xFFEAE6DF.toInt(),
    pageSheetSurfaceArgb = PdfReaderAccessibility.pagePlaceholderSurfaceLightArgb,
    pageSheetBorderArgb = null,
    pageSheetShadowBaseArgb = 0xFF000000.toInt(),
    pageSheetShadowAmbientAlpha = 0.14f,
    pageSheetShadowSpotAlpha = 0.18f,
    glassSurfaceArgb = 0xEBFAF9F6.toInt(),
    menuContainerArgb = 0xFFFAF9F6.toInt(),
    splitPaneBackgroundArgb = 0xFFFAF8F4.toInt(),
    splitPaneDividerArgb = 0xFFD6D0C4.toInt(),
    splitPaneCardArgb = 0xFFFFFFFF.toInt(),
    borderArgb = 0xFFE6E2D8.toInt(),
    errorCardArgb = 0xFFFAF9F6.toInt(),
    errorCardBorderArgb = 0xFFE6E2D8.toInt(),
    capsuleTrackArgb = 0xFFEBE5DA.toInt(),
    capsuleTrackBorderArgb = 0xFFD9D1C3.toInt(),
    sliderInactiveTrackArgb = 0xFFDCD5C9.toInt(),
    splitTabInactiveBackgroundArgb = 0xFFEFEAE1.toInt(),
    transparentArgb = 0x00000000,
    textPrimaryArgb = 0xFF181A1F.toInt(),
    chromeSecondaryTextArgb = 0xFF5D6470.toInt(),
    menuErrorTextArgb = 0xFFB91C1C.toInt(),
    pageSheetErrorContentArgb = 0xFF6B655B.toInt(),
    pagePlaceholderLabelArgb = PdfReaderAccessibility.pagePlaceholderLabelLightArgb,
    loadingPrimaryTextArgb = 0xFF2D2A26.toInt(),
    loadingSecondaryTextArgb = 0xFF5D6470.toInt(),
    errorCardDetailTextArgb = 0xFF5D6470.toInt(),
    splitPaneBodyTextArgb = 0xFF33302B.toInt(),
    splitPaneSecondaryTextArgb = 0xFF5D6470.toInt(),
    capsuleInactiveTextArgb = 0xFF5D574E.toInt(),
    toolbarToggleForegroundArgb = 0xFF3D3933.toInt(),
    splitTabInactiveForegroundArgb = 0xFF5D574E.toInt(),
    accentArgb = 0xFF1E40AF.toInt(),
    onAccentArgb = 0xFFFFFFFF.toInt(),
    bilingualAccentArgb = 0xFFB45309.toInt(),
    onBilingualAccentArgb = 0xFFFFFFFF.toInt(),
    annotationHighlightFallbackArgb = 0xFFE8B931.toInt()
)

/** Reader palette with night-invert on (the soft graphite surfaces). */
val DarkPdfReaderPalette: PdfReaderPalette = PdfReaderPalette(
    canvasArgb = 0xFF0E1116.toInt(),
    pageSheetSurfaceArgb = PdfReaderAccessibility.pagePlaceholderSurfaceNightArgb,
    pageSheetBorderArgb = 0xFF2B313C.toInt(),
    pageSheetShadowBaseArgb = 0xFF000000.toInt(),
    pageSheetShadowAmbientAlpha = 0.14f,
    pageSheetShadowSpotAlpha = 0.18f,
    glassSurfaceArgb = 0xE8161B24.toInt(),
    menuContainerArgb = 0xFF1C222D.toInt(),
    splitPaneBackgroundArgb = 0xFF141820.toInt(),
    splitPaneDividerArgb = 0xFF28303D.toInt(),
    splitPaneCardArgb = 0xFF1C222D.toInt(),
    borderArgb = 0xFF2B3340.toInt(),
    errorCardArgb = 0xFF1A202B.toInt(),
    errorCardBorderArgb = 0xFF2C3442.toInt(),
    capsuleTrackArgb = 0xFF232934.toInt(),
    capsuleTrackBorderArgb = 0xFF343D4D.toInt(),
    sliderInactiveTrackArgb = 0xFF2D3542.toInt(),
    splitTabInactiveBackgroundArgb = 0xFF1D232E.toInt(),
    transparentArgb = 0x00000000,
    textPrimaryArgb = 0xFFECEAE4.toInt(),
    chromeSecondaryTextArgb = 0xFF9EA6B4.toInt(),
    menuErrorTextArgb = 0xFFF87171.toInt(),
    pageSheetErrorContentArgb = 0xFF9AA4B2.toInt(),
    pagePlaceholderLabelArgb = PdfReaderAccessibility.pagePlaceholderLabelNightArgb,
    loadingPrimaryTextArgb = 0xFFDFDCD5.toInt(),
    loadingSecondaryTextArgb = 0xFF939CAB.toInt(),
    errorCardDetailTextArgb = 0xFFA0A9B6.toInt(),
    splitPaneBodyTextArgb = 0xFFD2D5DC.toInt(),
    splitPaneSecondaryTextArgb = 0xFF949CA9.toInt(),
    capsuleInactiveTextArgb = 0xFFA2ABB8.toInt(),
    toolbarToggleForegroundArgb = 0xFFDAD7D0.toInt(),
    splitTabInactiveForegroundArgb = 0xFFA7B0BE.toInt(),
    accentArgb = 0xFF6B9BFF.toInt(),
    onAccentArgb = 0xFF0B1F4D.toInt(),
    bilingualAccentArgb = 0xFFF5B056.toInt(),
    onBilingualAccentArgb = 0xFF3B2102.toInt(),
    annotationHighlightFallbackArgb = 0xFFE8B931.toInt()
)

/** Selects the reader palette solely from the reader's own night-invert state. */
fun resolvePdfReaderPalette(nightInvert: Boolean): PdfReaderPalette =
    if (nightInvert) DarkPdfReaderPalette else LightPdfReaderPalette

/**
 * Status label colour for a PDF picker row drawn on [PdfReaderPalette.menuContainer].
 * Failed attachments keep the error treatment inside the reader palette so the label never
 * follows the app theme while the menu surface follows night-invert.
 */
fun resolvePdfPickerStatusTextColor(palette: PdfReaderPalette, isFailed: Boolean): Color =
    if (isFailed) palette.menuErrorText else palette.chromeSecondaryText
