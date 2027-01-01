package io.github.lionelsy.zoteroreader.ui.pdf

import io.github.lionelsy.zoteroreader.domain.reading.PdfPaperTint
import io.github.lionelsy.zoteroreader.domain.reading.PdfReadingComfort
import io.github.lionelsy.zoteroreader.ui.theme.PdfReaderPalette
import io.github.lionelsy.zoteroreader.ui.theme.resolvePdfReaderPalette

/** Chooses the reader palette used by overlays floating above the PDF page. */
internal object PdfOverlayPalettePolicy {
    fun paletteFor(
        storedTint: PdfPaperTint?,
        legacyNightInvert: Boolean,
        appDarkTheme: Boolean
    ): PdfReaderPalette = resolvePdfReaderPalette(
        tint = PdfReadingComfort.resolvePaperTint(
            storedTint = storedTint,
            legacyNightInvert = legacyNightInvert,
            appDarkTheme = appDarkTheme
        ),
        appDarkTheme = appDarkTheme
    )
}
