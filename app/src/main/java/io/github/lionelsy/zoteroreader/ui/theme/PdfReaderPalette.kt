package io.github.lionelsy.zoteroreader.ui.theme

import androidx.compose.runtime.Immutable
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.toArgb
import io.github.lionelsy.zoteroreader.domain.reading.PdfPaperTint

/**
 * Semantic colour palette for the built-in PDF reader.
 *
 * The reader owns its palettes: they follow the selected [PdfPaperTint] and, through it, the
 * reader's own dark chrome — never the app's `LocalDarkTheme` unless the caller says so through
 * [resolvePdfReaderPalette]. ARGB integers and float alphas are the single testable source of
 * truth so plain JVM tests can verify exact values and WCAG contrast without a Compose runtime,
 * while the matching [Color] properties are what composables paint.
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
    // Historical API name. The bar is now opaque on every paper tint.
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

/** Gazette paper and ink on the controls surrounding the original white page. */
val LightPdfReaderPalette: PdfReaderPalette = PdfReaderPalette(
    canvasArgb = PaperSurface.toArgb(),
    pageSheetSurfaceArgb = PdfReaderAccessibility.pagePlaceholderSurfaceLightArgb,
    pageSheetBorderArgb = null,
    pageSheetShadowBaseArgb = 0xFF000000.toInt(),
    pageSheetShadowAmbientAlpha = 0.14f,
    pageSheetShadowSpotAlpha = 0.18f,
    glassSurfaceArgb = PaperBackground.toArgb(),
    menuContainerArgb = PaperSurface.toArgb(),
    splitPaneBackgroundArgb = PaperBackground.toArgb(),
    splitPaneDividerArgb = PaperOutline.toArgb(),
    splitPaneCardArgb = PaperSurface.toArgb(),
    borderArgb = PaperOutline.toArgb(),
    errorCardArgb = PaperSurface.toArgb(),
    errorCardBorderArgb = BrickLight.toArgb(),
    capsuleTrackArgb = PaperSurface.toArgb(),
    capsuleTrackBorderArgb = PaperOutline.toArgb(),
    sliderInactiveTrackArgb = PaperOutline.toArgb(),
    splitTabInactiveBackgroundArgb = PaperSurfaceVariant.toArgb(),
    transparentArgb = 0x00000000,
    textPrimaryArgb = PaperOnSurface.toArgb(),
    chromeSecondaryTextArgb = PaperOnSurfaceVariant.toArgb(),
    menuErrorTextArgb = BrickLight.toArgb(),
    pageSheetErrorContentArgb = PdfPaperTint.ORIGINAL_WHITE.pageSheetErrorContentArgb,
    pagePlaceholderLabelArgb = PdfReaderAccessibility.pagePlaceholderLabelLightArgb,
    loadingPrimaryTextArgb = PaperOnSurface.toArgb(),
    loadingSecondaryTextArgb = PaperOnSurfaceVariant.toArgb(),
    errorCardDetailTextArgb = PaperOnSurfaceVariant.toArgb(),
    splitPaneBodyTextArgb = PaperOnSurface.toArgb(),
    splitPaneSecondaryTextArgb = PaperOnSurfaceVariant.toArgb(),
    capsuleInactiveTextArgb = PaperOnSurfaceVariant.toArgb(),
    toolbarToggleForegroundArgb = PaperOnSurface.toArgb(),
    splitTabInactiveForegroundArgb = PaperOnSurfaceVariant.toArgb(),
    accentArgb = OxbloodLight.toArgb(),
    onAccentArgb = OnOxbloodLight.toArgb(),
    bilingualAccentArgb = HoneyLight.toArgb(),
    onBilingualAccentArgb = OnHoneyLight.toArgb(),
    annotationHighlightFallbackArgb = 0xFFE8B931.toInt()
)

/** Charcoal controls surrounding the soft-inverted night page. */
val DarkPdfReaderPalette: PdfReaderPalette = PdfReaderPalette(
    canvasArgb = CocoaSurfaceContainerLowest.toArgb(),
    pageSheetSurfaceArgb = PdfReaderAccessibility.pagePlaceholderSurfaceNightArgb,
    pageSheetBorderArgb = CocoaOutlineVariant.toArgb(),
    pageSheetShadowBaseArgb = 0xFF000000.toInt(),
    pageSheetShadowAmbientAlpha = 0.14f,
    pageSheetShadowSpotAlpha = 0.18f,
    glassSurfaceArgb = CocoaBackground.toArgb(),
    menuContainerArgb = CocoaSurface.toArgb(),
    splitPaneBackgroundArgb = CocoaBackground.toArgb(),
    splitPaneDividerArgb = CocoaOutline.toArgb(),
    splitPaneCardArgb = CocoaSurface.toArgb(),
    borderArgb = CocoaOutline.toArgb(),
    errorCardArgb = CocoaSurface.toArgb(),
    errorCardBorderArgb = BrickDark.toArgb(),
    capsuleTrackArgb = CocoaSurface.toArgb(),
    capsuleTrackBorderArgb = CocoaOutline.toArgb(),
    sliderInactiveTrackArgb = CocoaOutline.toArgb(),
    splitTabInactiveBackgroundArgb = CocoaSurfaceVariant.toArgb(),
    transparentArgb = 0x00000000,
    textPrimaryArgb = CocoaOnSurface.toArgb(),
    chromeSecondaryTextArgb = CocoaOnSurfaceVariant.toArgb(),
    menuErrorTextArgb = BrickDark.toArgb(),
    pageSheetErrorContentArgb = PdfPaperTint.NIGHT.pageSheetErrorContentArgb,
    pagePlaceholderLabelArgb = PdfReaderAccessibility.pagePlaceholderLabelNightArgb,
    loadingPrimaryTextArgb = CocoaOnSurface.toArgb(),
    loadingSecondaryTextArgb = CocoaOnSurfaceVariant.toArgb(),
    errorCardDetailTextArgb = CocoaOnSurfaceVariant.toArgb(),
    splitPaneBodyTextArgb = CocoaOnSurface.toArgb(),
    splitPaneSecondaryTextArgb = CocoaOnSurfaceVariant.toArgb(),
    capsuleInactiveTextArgb = CocoaOnSurfaceVariant.toArgb(),
    toolbarToggleForegroundArgb = CocoaOnSurface.toArgb(),
    splitTabInactiveForegroundArgb = CocoaOnSurfaceVariant.toArgb(),
    accentArgb = OxbloodDark.toArgb(),
    onAccentArgb = OnOxbloodDark.toArgb(),
    bilingualAccentArgb = HoneyDark.toArgb(),
    onBilingualAccentArgb = OnHoneyDark.toArgb(),
    annotationHighlightFallbackArgb = 0xFFE8B931.toInt()
)

/** The same light chrome around the warm paper. */
val WarmPaperPdfReaderPalette: PdfReaderPalette = LightPdfReaderPalette.withPaperTint(PdfPaperTint.WARM_PAPER)

/** The same light chrome around the soft gray paper. */
val SoftGrayPdfReaderPalette: PdfReaderPalette = LightPdfReaderPalette.withPaperTint(PdfPaperTint.SOFT_GRAY)

/**
 * Dark chrome around a light paper: the app is in its dark theme while the reader shows a light
 * tint, so the canvas and the tool bars stay dark around the bright page.
 */
private val darkChromePaperPalettes: Map<PdfPaperTint, PdfReaderPalette> = mapOf(
    PdfPaperTint.ORIGINAL_WHITE to DarkPdfReaderPalette.withPaperTint(PdfPaperTint.ORIGINAL_WHITE),
    PdfPaperTint.WARM_PAPER to DarkPdfReaderPalette.withPaperTint(PdfPaperTint.WARM_PAPER),
    PdfPaperTint.SOFT_GRAY to DarkPdfReaderPalette.withPaperTint(PdfPaperTint.SOFT_GRAY)
)

/**
 * Keeps the chrome of this palette and swaps only the three page-sheet tokens for [tint], so a
 * warm page never carries placeholder or error text mixed for white paper.
 */
private fun PdfReaderPalette.withPaperTint(tint: PdfPaperTint): PdfReaderPalette = copy(
    pageSheetSurfaceArgb = tint.pageSheetSurfaceArgb,
    pagePlaceholderLabelArgb = tint.pagePlaceholderLabelArgb,
    pageSheetErrorContentArgb = tint.pageSheetErrorContentArgb
)

/**
 * Selects the reader palette solely from the reader's own night-invert state.
 *
 * Kept for the callers that still only know that flag: `false` is the untouched white page on the
 * light chrome, `true` the night page on the dark chrome.
 */
fun resolvePdfReaderPalette(nightInvert: Boolean): PdfReaderPalette =
    if (nightInvert) DarkPdfReaderPalette else LightPdfReaderPalette

/**
 * Selects the reader palette for a paper tint.
 *
 * Night paper or [appDarkTheme] selects dark chrome. The sheet, placeholder and error
 * labels follow [tint] alone. Each combination returns a shared instance.
 */
fun resolvePdfReaderPalette(tint: PdfPaperTint, appDarkTheme: Boolean): PdfReaderPalette = when {
    tint == PdfPaperTint.NIGHT -> DarkPdfReaderPalette
    appDarkTheme -> darkChromePaperPalettes.getValue(tint)
    tint == PdfPaperTint.WARM_PAPER -> WarmPaperPdfReaderPalette
    tint == PdfPaperTint.SOFT_GRAY -> SoftGrayPdfReaderPalette
    else -> LightPdfReaderPalette
}

/**
 * Status label colour for a PDF picker row drawn on [PdfReaderPalette.menuContainer].
 * Failed attachments keep the error treatment inside the reader palette so the label never
 * follows the app theme while the menu surface follows the reader chrome.
 */
fun resolvePdfPickerStatusTextColor(palette: PdfReaderPalette, isFailed: Boolean): Color =
    if (isFailed) palette.menuErrorText else palette.chromeSecondaryText
