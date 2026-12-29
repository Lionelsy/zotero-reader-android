package io.github.lionelsy.zoteroreader.ui.theme

import androidx.compose.runtime.Immutable
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.toArgb
import kotlin.math.roundToInt

/**
 * The four paper looks of the built-in reader (v1.3.0 eye-comfort tints).
 *
 * [paperArgb] is what the page's white becomes and [inkArgb] what its black becomes; the three
 * page-sheet tokens are what the reader paints behind / over the bitmap while it loads or fails,
 * so the sheet and the tinted page always agree. The values are plain ARGB ints so JVM tests can
 * recompute the WCAG contrast and the colour matrix of exactly what the UI paints.
 */
enum class PdfPaperTint(
    val paperArgb: Int,
    val inkArgb: Int,
    val pageSheetSurfaceArgb: Int,
    val pagePlaceholderLabelArgb: Int,
    val pageSheetErrorContentArgb: Int
) {
    /** The page untouched. */
    ORIGINAL_WHITE(
        paperArgb = 0xFFFFFFFF.toInt(),
        inkArgb = 0xFF000000.toInt(),
        pageSheetSurfaceArgb = PdfReaderAccessibility.pagePlaceholderSurfaceLightArgb,
        pagePlaceholderLabelArgb = PdfReaderAccessibility.pagePlaceholderLabelLightArgb,
        pageSheetErrorContentArgb = 0xFF6B655B.toInt()
    ),
    /** Warm paper: white becomes #F3E4CC, black becomes #33261B. */
    WARM_PAPER(
        paperArgb = 0xFFF3E4CC.toInt(),
        inkArgb = 0xFF33261B.toInt(),
        pageSheetSurfaceArgb = 0xFFF3E4CC.toInt(),
        pagePlaceholderLabelArgb = 0xFF5F584F.toInt(),
        pageSheetErrorContentArgb = 0xFF625A50.toInt()
    ),
    /** Soft gray: white becomes #E0DCD5, black becomes #262320. */
    SOFT_GRAY(
        paperArgb = 0xFFE0DCD5.toInt(),
        inkArgb = 0xFF262320.toInt(),
        pageSheetSurfaceArgb = 0xFFE0DCD5.toInt(),
        pagePlaceholderLabelArgb = 0xFF57534C.toInt(),
        pageSheetErrorContentArgb = 0xFF5A554D.toInt()
    ),
    /** Night: the soft inversion, white becomes #19191B and black becomes #E5E0D8. */
    NIGHT(
        paperArgb = 0xFF19191B.toInt(),
        inkArgb = 0xFFE5E0D8.toInt(),
        pageSheetSurfaceArgb = PdfReaderAccessibility.pagePlaceholderSurfaceNightArgb,
        pagePlaceholderLabelArgb = PdfReaderAccessibility.pagePlaceholderLabelNightArgb,
        pageSheetErrorContentArgb = 0xFF9AA4B2.toInt()
    );

    val isNight: Boolean get() = this == NIGHT

    /**
     * Row-major 4x5 colour matrix in the `android.graphics.ColorMatrix` layout that maps the page
     * bitmap onto this paper, or null when the bitmap must stay untouched ([ORIGINAL_WHITE]).
     *
     * [WARM_PAPER] and [SOFT_GRAY] map every channel linearly from white to the paper colour and
     * from black to the ink colour: a pure red, blue or green moves by at most 11 degrees of hue
     * (cyan on warm paper), so charts keep their colours while the page takes the paper tone.
     * [NIGHT] keeps the soft inversion the reader has always used.
     */
    fun colorMatrixArgb(): FloatArray? = when (this) {
        ORIGINAL_WHITE -> null
        NIGHT -> SOFT_NIGHT_INVERT_COLOR_MATRIX.copyOf()
        WARM_PAPER, SOFT_GRAY -> linearPaperTintMatrix(paperArgb = paperArgb, inkArgb = inkArgb)
    }
}

/**
 * Soft OLED-friendly eye-care inversion matrix:
 * - Pure white paper (#FFFFFF) maps to soft charcoal (#19191B) instead of harsh #000000
 * - Pure black ink (#000000) maps to warm off-white (#E5E0D8) instead of glaring #FFFFFF
 */
internal val SOFT_NIGHT_INVERT_COLOR_MATRIX: FloatArray = floatArrayOf(
    -0.80f, 0f, 0f, 0f, 229f,
    0f, -0.78f, 0f, 0f, 224f,
    0f, 0f, -0.74f, 0f, 216f,
    0f, 0f, 0f, 1f, 0f
)

/**
 * Per-channel linear map: `out = ink + (paper - ink) * in / 255` for each of R, G and B; alpha is
 * passed through. White lands exactly on the paper colour and black exactly on the ink colour.
 */
internal fun linearPaperTintMatrix(paperArgb: Int, inkArgb: Int): FloatArray {
    fun channel(argb: Int, shift: Int): Float = ((argb shr shift) and 0xFF).toFloat()
    fun scale(shift: Int): Float = (channel(paperArgb, shift) - channel(inkArgb, shift)) / 255f
    return floatArrayOf(
        scale(16), 0f, 0f, 0f, channel(inkArgb, 16),
        0f, scale(8), 0f, 0f, channel(inkArgb, 8),
        0f, 0f, scale(0), 0f, channel(inkArgb, 0),
        0f, 0f, 0f, 1f, 0f
    )
}

/**
 * Applies a row-major 4x5 matrix in the `android.graphics.ColorMatrix` layout to one opaque ARGB
 * colour and returns the clamped, rounded result. Pure Kotlin so tests can check where a matrix
 * sends a colour without a graphics runtime.
 */
internal fun mapSolidColorArgb(matrix: FloatArray, argb: Int): Int {
    val r = (argb shr 16) and 0xFF
    val g = (argb shr 8) and 0xFF
    val b = argb and 0xFF
    fun row(index: Int): Int = (matrix[index] * r + matrix[index + 1] * g + matrix[index + 2] * b +
        matrix[index + 3] * 255f + matrix[index + 4]).roundToInt().coerceIn(0, 255)
    return (0xFF shl 24) or (row(0) shl 16) or (row(5) shl 8) or row(10)
}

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
