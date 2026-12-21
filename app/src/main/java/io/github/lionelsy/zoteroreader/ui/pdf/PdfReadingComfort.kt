package io.github.lionelsy.zoteroreader.ui.pdf

import io.github.lionelsy.zoteroreader.ui.theme.PdfPaperTint
import io.github.lionelsy.zoteroreader.ui.theme.mapSolidColorArgb

/**
 * Reading-comfort policy for the built-in PDF reader: which paper tint the reader opens with,
 * what the legacy night button and the legacy `pdfNightInvert` preference mean now that there
 * are four tints, and the defaults of the v1.3.0 comfort switches.
 *
 * Pure Kotlin on purpose (no Compose, no Android graphics) so the policy is unit-tested on the
 * JVM; the colour matrices themselves live with [PdfPaperTint] and are produced here through
 * [paperTintColorMatrix] and checked with [solidColorOnPaper].
 */
object PdfReadingComfort {
    /** Double-tap smart fit is on until the user turns it off. */
    const val DEFAULT_SMART_FIT_ENABLED: Boolean = true

    /** The screen keeps its normal timeout until the user asks otherwise. */
    const val DEFAULT_KEEP_SCREEN_ON: Boolean = false

    /** Smart fit never zooms further than this; the pinch limit stays higher. */
    const val SMART_FIT_MAX_SCALE: Float = 2.6f

    /** Share of the viewport kept free on each side of the trimmed content. */
    const val SMART_FIT_SAFE_MARGIN_FRACTION: Float = 0.03f

    /**
     * The tint a reader opens with when the user has not chosen one: warm paper in a light app,
     * night the first time a dark-themed app opens a PDF.
     */
    fun defaultPaperTint(appDarkTheme: Boolean): PdfPaperTint =
        if (appDarkTheme) PdfPaperTint.NIGHT else PdfPaperTint.WARM_PAPER

    /**
     * The tint in effect. A stored choice always wins. Without one, a user who had the old
     * night-invert switch on keeps the night page (the legacy preference migrates by itself);
     * everybody else starts from [defaultPaperTint] for the current app theme.
     */
    fun resolvePaperTint(
        storedTint: PdfPaperTint?,
        legacyNightInvert: Boolean,
        appDarkTheme: Boolean
    ): PdfPaperTint = when {
        storedTint != null -> storedTint
        legacyNightInvert -> PdfPaperTint.NIGHT
        else -> defaultPaperTint(appDarkTheme)
    }

    /**
     * The light paper the night button returns to for [selectedTint]: a selected light paper
     * itself, otherwise the host's [rememberedLightTint] when it is light, otherwise warm paper
     * (the light-theme default). Never a night tint.
     */
    fun lastLightPaperTintFor(
        selectedTint: PdfPaperTint?,
        rememberedLightTint: PdfPaperTint? = null
    ): PdfPaperTint =
        selectedTint?.takeIf { !it.isNight }
            ?: rememberedLightTint?.takeIf { !it.isNight }
            ?: PdfPaperTint.WARM_PAPER

    /**
     * What the night button does: night swaps back to the last light paper the reader showed
     * (the theme default if that one is unknown or was itself night), anything else goes to
     * night. The result is never the tint that was already showing.
     */
    fun toggledPaperTint(current: PdfPaperTint, lastNonNightTint: PdfPaperTint): PdfPaperTint = when {
        !current.isNight -> PdfPaperTint.NIGHT
        !lastNonNightTint.isNight -> lastNonNightTint
        else -> PdfPaperTint.WARM_PAPER
    }

    /** The value the legacy night-invert preference must hold so the old setting stays in sync. */
    fun legacyNightInvertValue(tint: PdfPaperTint): Boolean = tint.isNight

    fun resolveKeepScreenOn(requested: Boolean?): Boolean =
        requested ?: DEFAULT_KEEP_SCREEN_ON

    fun resolveSmartFitEnabled(requested: Boolean?): Boolean =
        requested ?: DEFAULT_SMART_FIT_ENABLED

    /**
     * The 4x5 colour matrix that puts the page bitmap on [tint] (row-major, the
     * `android.graphics.ColorMatrix` layout), or null for the untouched page.
     */
    fun paperTintColorMatrix(tint: PdfPaperTint): FloatArray? = tint.colorMatrixArgb()

    /** Where [argb] lands on [tint]: the pure-colour check of the paper matrix. */
    fun solidColorOnPaper(tint: PdfPaperTint, argb: Int): Int =
        tint.colorMatrixArgb()?.let { matrix -> mapSolidColorArgb(matrix, argb) } ?: argb
}
